package com.indagium.capture

import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val BASH = "/bin/bash"
private const val ANCHOR_NAME = "indagium-video-group"
private const val GROUP_POLL_MS = 50L
private const val GROUP_FILE_WAIT_MS = 500L
private const val GROUP_COMMAND_TIMEOUT_SECONDS = 2L

// The outer wrapper returns the script result while the group leader stays alive to guard the group ID.
private val GROUP_WRAPPER = """
    file=${'$'}1; shift
    mkfifo -m 600 "${'$'}file.status" || exit 1
    set -m
    # The FIFO open delays exec until the wrapper has finished creating the child's process group.
    ( exec 4>"${'$'}file.status"; exec "${'$'}@" ) &
    # Only the script may keep the log pipe open. The wrapper reports status through its exit code.
    exec >/dev/null
    echo ${'$'}! > "${'$'}file"
    set +m
    IFS= read -r status < "${'$'}file.status" && exit "${'$'}status"
    exit 1
""".trimIndent()

// A Bash builtin sends each group signal from inside the group. Its PID anchors the group until the final signal.
private val GROUP_ANCHOR = """
    file=${'$'}1; owner=${'$'}2; shift 2
    # Linux: the kernel's own start ticks. Its ps derives the start from the boot time, which moves whenever the clock is corrected.
    owner_stat="/proc/${'$'}owner/stat"
    [[ -r "${'$'}owner_stat" ]] || owner_stat=
    owner_info() {
        if [[ -n "${'$'}owner_stat" ]]; then
            local line fields
            { IFS= read -r line < "${'$'}owner_stat"; } 2>/dev/null || return 0
            # The process name may hold spaces and parentheses. State and start time are fields 3 and 22 of the line.
            read -r -a fields <<< "${'$'}{line##*) }"
            printf '%s %s\n' "${'$'}{fields[0]}" "${'$'}{fields[19]}"
            return 0
        fi
        TZ=UTC LC_ALL=C ps -p "${'$'}owner" -o stat= -o lstart= 2>/dev/null
    }
    owner_is_alive() {
        local state started
        kill -0 "${'$'}owner" 2>/dev/null || return 1
        read -r state started <<< "${'$'}(owner_info)"
        [[ "${'$'}state" != Z* && ( -z "${'$'}owner_started" || -z "${'$'}started" || "${'$'}started" == "${'$'}owner_started" ) ]]
    }
    has_live_members() {
        ps -ax -o pid= -o pgid= -o stat= > "${'$'}file.members" || return 0
        while read -r pid pgid state; do
            if [[ "${'$'}pgid" == "${'$'}${'$'}" && "${'$'}pid" != "${'$'}${'$'}" && "${'$'}state" != Z* ]] && kill -0 "${'$'}pid" 2>/dev/null; then
                return 0
            fi
        done < "${'$'}file.members"
        return 1
    }
    stop_group() {
        trap '' TERM
        kill -TERM -- "-${'$'}${'$'}"
        for check in {1..15}; do
            has_live_members || break
            sleep 0.05
        done
        # The last word before the group ends: without it, a dead anchor says nothing about the processes it guarded.
        { : > "${'$'}file.ended"; } 2>/dev/null
        kill -KILL -- "-${'$'}${'$'}"
    }
    trap stop_group TERM
    read -r _ owner_started <<< "${'$'}(owner_info)"
    owner_is_alive || stop_group
    exec 3<&0
    "${'$'}@" <&3 3<&- 4>&- &
    child=${'$'}!
    printf '%s\n' "${'$'}child" > "${'$'}file.child"
    exec 3<&- >/dev/null
    # Keep the check in the leader so Stop and owner death use the same cleanup and no watcher outlives the group.
    # Signal 0 costs nothing and sees an ordinary death at once. Only owner_info tells a zombie or a reused PID apart, but it forks.
    checks=0
    while [[ ${'$'}'\n'${'$'}(jobs -p)${'$'}'\n' == *${'$'}'\n'"${'$'}child"${'$'}'\n'* ]]; do
        if (( ++checks % 20 )); then
            kill -0 "${'$'}owner" 2>/dev/null || stop_group
        else
            owner_is_alive || stop_group
        fi
        sleep 0.25 &
        wait ${'$'}!
    done
    wait "${'$'}child"
    status=${'$'}?
    exec </dev/null >/dev/null 2>&1
    printf '%s\n' "${'$'}status" >&4
    exec 4>&-

    # The script can leave writers behind after the wrapper returned its exit code.
    while owner_is_alive; do
        sleep 1 &
        wait ${'$'}!
    done
    stop_group
""".trimIndent()

/**
 * The private process group for a Unix capture script. Its leader is an independently lived Bash
 * process, identified by its arguments and the capture's unique file path. Only that leader can
 * signal the group, so an old numeric group ID never authorizes signaling another group.
 */
internal class ScriptProcessGroup private constructor(private val groupFile: File) {
    @Volatile private var leader: ProcessHandle? = null

    @Volatile private var scriptPid: Long? = null
    private val terminationStarted = AtomicBoolean()

    // Remembered, since [close] deletes the file that says it.
    @Volatile private var ended = false

    /** Finds and remembers the leader while it is alive. A recycled PID is never accepted as a replacement. */
    fun id(waitMs: Long = 0L): Long? {
        leader?.let { return it.pid() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (true) {
            val pid = runCatching { groupFile.readText().trim().toLongOrNull() }.getOrNull()
            val handle = pid?.takeIf { it > 0L }?.let { ProcessHandle.of(it).orElse(null) }
            if (handle != null && identifiesAnchor(handle)) {
                leader = handle
                return handle.pid()
            }
            if (System.nanoTime() - deadline >= 0) return null
            Thread.sleep(GROUP_POLL_MS)
        }
    }

    private fun identifiesAnchor(process: ProcessHandle): Boolean {
        val arguments = process.info().arguments().orElse(emptyArray())
        return process.isAlive && arguments.asList().windowed(2).any { it[0] == ANCHOR_NAME && it[1] == groupFile.absolutePath }
    }

    fun isControlProcess(process: ProcessHandle, scriptExited: Boolean): Boolean =
        leader?.let { anchor -> process == anchor || (scriptExited && process.parent().orElse(null) == anchor) } == true

    /** The script can finish its final write before the outer wrapper has relayed its exit status. */
    fun scriptHasExited(): Boolean {
        id()
        val anchor = leader?.takeIf { it.isAlive } ?: return false
        // The anchor starts one script. Live screen checks can reuse its PID without reading the sidecar on every gesture.
        val pid = scriptPid ?: runCatching { sidecar("child").readText().trim().toLongOrNull() }.getOrNull()?.also { scriptPid = it }
            ?: return false
        val script = ProcessHandle.of(pid).orElse(null)
        return script == null || !script.isAlive || script.parent().orElse(null) != anchor
    }

    /** Asks the verified leader to terminate its own group. */
    fun terminate() {
        if (!terminationStarted.compareAndSet(false, true)) return
        id(GROUP_FILE_WAIT_MS)
        val anchor = leader?.takeIf { it.isAlive } ?: return
        if (!anchor.destroy()) return
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GROUP_COMMAND_TIMEOUT_SECONDS)
        while (anchor.isAlive && System.nanoTime() - deadline < 0L) {
            Thread.sleep(GROUP_POLL_MS)
        }
    }

    /**
     * Whether the leader stopped the whole group, as [terminate] asks it to. A leader that died any other way (killed from outside)
     * left the processes it guarded running.
     */
    private fun hasEnded(): Boolean {
        if (!ended && sidecar("ended").exists()) ended = true
        return ended
    }

    /**
     * Live members of this capture's group: none once the leader stopped it. Null means they are not known: the snapshot could not be
     * taken, or the leader is gone without having stopped the group.
     */
    fun members(): List<ProcessHandle>? {
        val id = id()
        val anchor = leader?.takeIf { it.isAlive }
        if (id == null || anchor == null) return membersWithoutLeader()
        val ps = listOf("/bin/ps", "/usr/bin/ps").firstOrNull { File(it).canExecute() } ?: return null
        val snapshot = File.createTempFile("indagium-capture-group", ".txt")
        val observedAt = Instant.now()
        try {
            val listing = ProcessBuilder(ps, "-ax", "-o", "pid=", "-o", "pgid=")
                .redirectOutput(snapshot)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!listing.waitFor(GROUP_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                listing.destroyForcibly()
                return null
            }
            if (listing.exitValue() != 0) return null
            val members = snapshot.useLines { lines -> lines.mapNotNull { line -> member(line, id, observedAt) }.toList() }
            // Ownership is continuous only if the same leader lived throughout the snapshot.
            return if (anchor.isAlive) members else membersWithoutLeader()
        } finally {
            snapshot.delete()
        }
    }

    private fun membersWithoutLeader(): List<ProcessHandle>? = if (hasEnded()) emptyList() else null

    private fun member(line: String, id: Long, observedAt: Instant): ProcessHandle? {
        val fields = line.trim()
        val separator = fields.indexOfFirst(Char::isWhitespace)
        if (separator < 0 || fields.substring(separator).trim().toLongOrNull() != id) return null
        val pid = fields.substring(0, separator).toLongOrNull() ?: return null
        if (pid == id) return null
        return ProcessHandle.of(pid).orElse(null)?.takeIf { handle ->
            // Reject a PID that was recycled between the snapshot and the handle lookup.
            handle.isAlive && handle.info().startInstant().map { !it.isAfter(observedAt) }.orElse(false)
        }
    }

    fun close() {
        hasEnded()
        sidecar("ended").delete()
        sidecar("status").delete()
        sidecar("child").delete()
        sidecar("members").delete()
        groupFile.delete()
    }

    private fun sidecar(suffix: String): File = groupFile.resolveSibling("${groupFile.name}.$suffix")

    companion object {
        val supported: Boolean by lazy { File.separatorChar == '/' && File(BASH).canExecute() }

        fun wrap(argv: List<String>, groupFile: File): Pair<List<String>, ScriptProcessGroup?> {
            if (!supported) return argv to null
            val groupPath = groupFile.absolutePath
            val launch = listOf(
                BASH, "-c", GROUP_WRAPPER, "indagium-video-script", groupPath,
                BASH, "-c", GROUP_ANCHOR, ANCHOR_NAME, groupPath, ProcessHandle.current().pid().toString(),
            )
            return launch + argv to ScriptProcessGroup(groupFile)
        }
    }
}
