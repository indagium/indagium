package com.indagium.capture

import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val BASH = "/bin/bash"
private const val GROUP_POLL_MS = 50L
private const val GROUP_FILE_WAIT_MS = 500L
private const val KILL_COMMAND_TIMEOUT_SECONDS = 2L
private const val GROUP_LIST_TIMEOUT_SECONDS = 2L

// A leader that started this long after the launch is not the script: its pid was taken again by another process.
private const val LEADER_START_WINDOW_MS = 10_000L

/**
 * Runs `"$@"` as a job of its own (job control, `set -m`, makes it the leader of a new process group), writes its pid (the group's id)
 * to the file named by the first argument and waits for it, exiting with its status. Its stdin, stdout and stderr are the job's, and
 * it prints nothing of its own (job control is off again before the wait, and the wait's note on a killed job goes nowhere).
 */
private const val GROUP_WRAPPER = "f=\$1; shift; set -m; \"\$@\" & echo \$! > \"\$f\"; set +m; wait \$! 2>/dev/null"

/**
 * The process group a video script runs in, so Stop can stop everything it started without asking who writes the video: on macOS and
 * Linux the script starts as the leader of a group of its own ([wrap]), and every process it starts stays in that group, also one it
 * leaves running in the background (`&`, `nohup`) after it exits, found by no look (`lsof`). Only a process that starts a session of
 * its own (`setsid`, a daemon) leaves it. Those descendants are also tracked when observed before detaching.
 *
 * A group's id is its leader's pid. A pid is never given again while a group with that id has a member, so the id names this group
 * as long as anything it started runs; once all of it has exited, another process may get the pid and lead a group of the same id: a
 * group whose leader runs but is not the script ([belongsToScript]) is never signalled.
 */
internal class ScriptProcessGroup private constructor(private val groupFile: File, private val launchedAt: Instant) {
    @Volatile private var groupId: Long? = null

    @Volatile private var leaderStart: Instant? = null
    private val terminationStarted = AtomicBoolean()

    /** The group's id, once the wrapper wrote it (it does at once); waits at most [waitMs] for it. */
    fun id(waitMs: Long = 0L): Long? {
        groupId?.let { return it }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (true) {
            val read = runCatching { groupFile.readText().trim().toLongOrNull() }.getOrNull()
            if (read != null && read > 0L) {
                // Its leader's start, taken while it is surely the script (read at once): a leader seen later with another start is not.
                leaderStart = ProcessHandle.of(read).orElse(null)?.let(::startOf)?.takeIf(::startedAtLaunch)
                groupId = read
                return read
            }
            if (System.nanoTime() - deadline >= 0) return null
            Thread.sleep(GROUP_POLL_MS)
        }
    }

    /**
     * Whether the group with the id [id] is still this script's: its leader (the script) runs with the start it had, or has exited, so
     * whatever has the id is what the script started. A leader that runs with another start, or (its start never seen) one that started
     * long after the launch, took the pid again: never this script's.
     */
    private fun belongsToScript(id: Long): Boolean {
        val leader = ProcessHandle.of(id).orElse(null)?.takeIf { it.isAlive } ?: return true
        val start = startOf(leader) ?: return false
        leaderStart?.let { return it == start }
        return startedAtLaunch(start)
    }

    private fun startedAtLaunch(start: Instant): Boolean =
        !start.isBefore(launchedAt.minusMillis(LEADER_START_WINDOW_MS)) && start.isBefore(launchedAt.plusMillis(LEADER_START_WINDOW_MS))

    private fun startOf(leader: ProcessHandle): Instant? = runCatching { leader.info().startInstant().orElse(null) }.getOrNull()

    /**
     * Stops every process in the group: asks them to end (SIGTERM), then kills what still runs after [grace] (SIGKILL). Nothing when
     * the group has no member left, or is no longer the script's. Blocks up to [grace] and a moment more; never on the UI thread.
     */
    fun terminate(grace: Duration) {
        if (!terminationStarted.compareAndSet(false, true)) return
        val id = id(GROUP_FILE_WAIT_MS) ?: return
        if (!belongsToScript(id) || !signal(id, "TERM")) return
        val deadline = System.nanoTime() + grace.toNanos()
        while (System.nanoTime() - deadline < 0) {
            if (!belongsToScript(id) || !signal(id, "0")) return
            Thread.sleep(GROUP_POLL_MS)
        }
        if (belongsToScript(id)) signal(id, "KILL")
    }

    /** Whether any process in the group still runs. */
    fun anyAlive(): Boolean = !terminationStarted.get() && id()?.let { belongsToScript(it) && signal(it, "0") } == true

    /** Live members of this capture's group. Null means the snapshot could not be taken. */
    fun members(): List<ProcessHandle>? {
        val id = id() ?: return null
        if (!belongsToScript(id)) return emptyList()
        val ps = listOf("/bin/ps", "/usr/bin/ps").firstOrNull { File(it).canExecute() } ?: return null
        val snapshot = File.createTempFile("indagium-capture-group", ".txt")
        val observedAt = Instant.now()
        try {
            val listing = ProcessBuilder(ps, "-ax", "-o", "pid=", "-o", "pgid=")
                .redirectOutput(snapshot)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!listing.waitFor(GROUP_LIST_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                listing.destroyForcibly()
                return null
            }
            if (listing.exitValue() != 0) return null
            return if (belongsToScript(id)) {
                snapshot.useLines { lines -> lines.mapNotNull { line -> member(line, id, observedAt) }.toList() }
            } else {
                emptyList()
            }
        } finally {
            snapshot.delete()
        }
    }

    private fun member(line: String, id: Long, observedAt: Instant): ProcessHandle? {
        val fields = line.trim()
        val separator = fields.indexOfFirst(Char::isWhitespace)
        if (separator < 0 || fields.substring(separator).trim().toLongOrNull() != id) return null
        val pid = fields.substring(0, separator).toLongOrNull() ?: return null
        return ProcessHandle.of(pid).orElse(null)?.takeIf { handle ->
            // The listed process may have exited and its PID been reused before we obtained a handle.
            handle.isAlive && startOf(handle)?.let { !it.isAfter(observedAt) } == true
        }
    }

    /** Deletes the file the wrapper wrote the id to; the id is kept. */
    fun close() {
        id()
        groupFile.delete()
    }

    companion object {
        /** Whether scripts can be started in a group of their own here (macOS and Linux, with `bash`). */
        val supported: Boolean by lazy { File.separatorChar == '/' && File(BASH).canExecute() && killCommand() != null }

        /**
         * [argv] started as the leader of a process group of its own, and the group, where [supported]; otherwise [argv] as it is and
         * no group. [groupFile] receives the group's id; [launchedAt] is when the script is started.
         */
        fun wrap(argv: List<String>, groupFile: File, launchedAt: Instant): Pair<List<String>, ScriptProcessGroup?> {
            if (!supported) return argv to null
            return listOf(BASH, "-c", GROUP_WRAPPER, "indagium-video-script", groupFile.path) + argv to
                ScriptProcessGroup(groupFile, launchedAt)
        }

        private fun killCommand(): String? = listOf("/bin/kill", "/usr/bin/kill").firstOrNull { File(it).canExecute() }

        /** Sends [signal] to every process in group [id]; true when one was there to get it. */
        private fun signal(id: Long, signal: String): Boolean {
            val kill = killCommand() ?: return false
            return runCatching {
                val process = ProcessBuilder(kill, "-$signal", "--", "-$id")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                if (!process.waitFor(KILL_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    false
                } else {
                    process.exitValue() == 0
                }
            }.getOrDefault(false)
        }
    }
}
