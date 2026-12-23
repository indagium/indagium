package com.indagium.process

import java.io.File
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Following and stopping a child process and everything it started.

private const val DESCENDANT_FOLLOW_INTERVAL_MS = 250L

// A wrapper script usually starts its real process at once and may exit soon after: the first second is sampled often.
private const val DESCENDANT_EARLY_INTERVAL_MS = 10L
private const val DESCENDANT_EARLY_WINDOW_MS = 1_000L

/**
 * Remembers every descendant of [root] seen so far, so ones that outlive it can still be found and stopped: a descendant re-parented
 * when its parent exits is no longer among its descendants. Shared by the capture scripts and the test-suite HostCommandRunner.
 * Finished ones are dropped at each look: a script's group leader alone starts four short `sleep` processes a second, so a recording of
 * hours would otherwise keep tens of thousands and check each of them at Stop.
 */
internal class ProcessDescendants(private val root: ProcessHandle) {
    private val seen = ConcurrentHashMap<Long, ProcessHandle>()

    fun sample() {
        // First, so that a new process that got a finished one's id is remembered below.
        seen.values.removeIf { !it.isAlive }
        runCatching { root.descendants().forEach { seen.putIfAbsent(it.pid(), it) } }
    }

    fun handles(): List<ProcessHandle> = seen.values.toList()

    fun anyAlive(): Boolean = seen.values.any { it.isAlive }

    /**
     * Samples on a daemon thread for as long as [root] lives (a long-running capture script): every [DESCENDANT_EARLY_INTERVAL_MS] in
     * its first second, when a wrapper starts its real process and may exit soon after, then every [intervalMs]. A child started and
     * left by a wrapper that exits between two samples is not seen here; a caller that knows what such a child writes looks for it
     * by that (ScriptVideoCapture.writersOfFile).
     */
    fun followWhileAlive(intervalMs: Long = DESCENDANT_FOLLOW_INTERVAL_MS): ProcessDescendants = also {
        thread(name = "process-descendants", isDaemon = true) {
            val started = System.nanoTime()
            while (root.isAlive) {
                sample()
                val early = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < DESCENDANT_EARLY_WINDOW_MS
                try {
                    Thread.sleep(if (early) DESCENDANT_EARLY_INTERVAL_MS else intervalMs)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }
}

/** AppImage prepends its private usr/lib directory to LD_LIBRARY_PATH. That is needed by the
 * packaged JVM process, but must not leak into separately launched host tools such as adb/scrcpy:
 * private bundled libraries can prevent a host binary from opening its own window. */
internal fun sanitizeAppImageRuntimeForChild(environment: MutableMap<String, String>) {
    val appDir = environment[APPIMAGE_APPDIR_ENV]?.takeIf(String::isNotBlank) ?: return
    val normalizedAppDir = normalizePath(appDir)
    val remainingLibraryPaths = environment[APPIMAGE_LIBRARY_PATH_ENV]
        ?.split(File.pathSeparatorChar)
        .orEmpty()
        .filter(String::isNotBlank)
        .filterNot { entry ->
            val normalizedEntry = normalizePath(entry)
            normalizedEntry == normalizedAppDir || normalizedEntry.startsWith("$normalizedAppDir/")
        }
    if (remainingLibraryPaths.isEmpty()) {
        environment.remove(APPIMAGE_LIBRARY_PATH_ENV)
    } else {
        environment[APPIMAGE_LIBRARY_PATH_ENV] = remainingLibraryPaths.joinToString(File.pathSeparator)
    }
    environment.remove(APPIMAGE_APPDIR_ENV)
    environment.remove(APPIMAGE_EXECUTABLE_ENV)
    environment.remove(APPIMAGE_ORIGINAL_WORKDIR_ENV)
    environment.remove(APPIMAGE_ARGV0_ENV)
}

private fun normalizePath(path: String): String =
    runCatching { File(path).canonicalFile.path }
        .getOrDefault(File(path).absoluteFile.toPath().normalize().toString())
        .trimEnd('/')

/** The descendants that [this] process and those of [listed] that are still alive have now. */
private fun Process.startedSince(listed: List<ProcessHandle>): List<ProcessHandle> =
    (listed + toHandle()).filter { it.isAlive }.flatMap { handle -> runCatching { handle.descendants().toList() }.getOrDefault(emptyList()) }

/**
 * Politely stops [this] process and every descendant (children first), then force-kills whatever is still alive
 * after [grace]. Shared by `JvmRunningCaptureProcess` and the test-suite HostCommandRunner so both use one
 * descendant-kill implementation. [knownDescendants] are handles sampled earlier (a descendant re-parented away
 * from this process is no longer found by a fresh snapshot) that are stopped together with the fresh ones. What
 * a process that ignored the polite stop started during [grace] is force-killed with it.
 */
internal fun Process.terminateProcessTree(grace: Duration, knownDescendants: Collection<ProcessHandle> = emptyList()) {
    val interruptedBeforeCleanup = Thread.interrupted()
    var interruptedDuringCleanup = false
    try {
        val fresh = toHandle().descendants().toList().asReversed()
        var descendants = (fresh + knownDescendants).distinctBy { it.pid() }
        descendants.forEach { child -> runCatching { child.destroy() } }
        runCatching { destroy() }
        val deadline = System.nanoTime() + grace.toNanos().coerceAtLeast(0L)
        while ((isAlive || descendants.any { it.isAlive }) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(PROCESS_TREE_POLL_MS)
            } catch (_: InterruptedException) {
                interruptedDuringCleanup = true
            }
        }
        // The parent may exit while a resistant or detached child keeps running. Always force-kill
        // every captured descendant after the grace period, independently of the parent's state. Listed once more
        // before that: killing a process hides the children it started since the first list.
        descendants = (descendants + startedSince(descendants)).distinctBy { it.pid() }
        descendants.forEach { child -> if (child.isAlive) runCatching { child.destroyForcibly() } }
        if (isAlive) runCatching { destroyForcibly() }
        val forcedExitDeadline = System.nanoTime() + Duration.ofSeconds(1).toNanos()
        while ((isAlive || descendants.any { it.isAlive }) && System.nanoTime() < forcedExitDeadline) {
            try {
                Thread.sleep(PROCESS_TREE_POLL_MS)
            } catch (_: InterruptedException) {
                interruptedDuringCleanup = true
            }
        }
        try {
            waitForExit(Duration.ofSeconds(1))
        } catch (_: InterruptedException) {
            interruptedDuringCleanup = true
        }
    } finally {
        if (interruptedBeforeCleanup || interruptedDuringCleanup) Thread.currentThread().interrupt()
    }
}

private fun Process.waitForExit(timeout: Duration): Boolean =
    waitFor(timeout.toMillis().coerceAtLeast(0), TimeUnit.MILLISECONDS)

private const val PROCESS_TREE_POLL_MS = 10L
private const val APPIMAGE_APPDIR_ENV = "APPDIR"
private const val APPIMAGE_EXECUTABLE_ENV = "APPIMAGE"
private const val APPIMAGE_ORIGINAL_WORKDIR_ENV = "OWD"
private const val APPIMAGE_ARGV0_ENV = "ARGV0"
private const val APPIMAGE_LIBRARY_PATH_ENV = "LD_LIBRARY_PATH"
