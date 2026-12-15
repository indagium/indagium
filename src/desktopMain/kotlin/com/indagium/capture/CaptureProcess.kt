package com.indagium.capture

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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

data class CaptureProcessSpec(
    val command: List<String>,
    val environment: Map<String, String> = emptyMap(),
    val redirectErrorStream: Boolean = false,
)

data class CaptureCommandResult(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: ByteArray,
    val timedOut: Boolean = false,
) {
    fun stdoutText(): String = stdout.toString(Charsets.UTF_8)

    fun stderrText(): String = stderr.toString(Charsets.UTF_8)
}

interface RunningCaptureProcess : Closeable {
    val inputStream: InputStream
    val errorStream: InputStream
    val isAlive: Boolean

    fun waitFor(timeout: Duration): Boolean

    fun exitCode(): Int?

    fun terminate(grace: Duration = Duration.ofSeconds(2))
}

fun interface CaptureProcessRunner {
    fun start(spec: CaptureProcessSpec): RunningCaptureProcess

    fun run(
        spec: CaptureProcessSpec,
        timeout: Duration = Duration.ofSeconds(5),
        outputLimitBytes: Int = DEFAULT_CAPTURE_COMMAND_OUTPUT_LIMIT,
    ): CaptureCommandResult {
        require(outputLimitBytes > 0)
        val process = start(spec)
        val stdout = BoundedCaptureOutput(outputLimitBytes)
        val stderr = BoundedCaptureOutput(outputLimitBytes)
        val stdoutThread = thread(name = "capture-command-stdout", isDaemon = true) {
            process.inputStream.use { it.copyBoundedTo(stdout) }
        }
        val stderrThread = thread(name = "capture-command-stderr", isDaemon = true) {
            process.errorStream.use { it.copyBoundedTo(stderr) }
        }
        return try {
            val finished = process.waitFor(timeout)
            if (!finished) process.terminate()
            stdoutThread.join(PROCESS_OUTPUT_JOIN_TIMEOUT_MS)
            stderrThread.join(PROCESS_OUTPUT_JOIN_TIMEOUT_MS)
            CaptureCommandResult(
                exitCode = process.exitCode() ?: -1,
                stdout = stdout.toByteArray(),
                stderr = stderr.toByteArray(),
                timedOut = !finished,
            )
        } finally {
            process.close()
        }
    }
}

class ProcessBuilderCaptureRunner : CaptureProcessRunner {
    override fun start(spec: CaptureProcessSpec): RunningCaptureProcess {
        require(spec.command.isNotEmpty()) { "Capture command cannot be empty" }
        val builder = ProcessBuilder(spec.command)
            .redirectErrorStream(spec.redirectErrorStream)
        sanitizeAppImageRuntimeForChild(builder.environment())
        builder.environment().putAll(spec.environment)
        return JvmRunningCaptureProcess(builder.start())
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
 * after [grace]. Shared by [JvmRunningCaptureProcess] and the test-suite HostCommandRunner so both use one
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

private class JvmRunningCaptureProcess(private val process: Process) : RunningCaptureProcess {
    override val inputStream: InputStream get() = process.inputStream
    override val errorStream: InputStream get() = process.errorStream
    override val isAlive: Boolean get() = process.isAlive

    override fun waitFor(timeout: Duration): Boolean =
        process.waitFor(timeout.toMillis().coerceAtLeast(0), TimeUnit.MILLISECONDS)

    override fun exitCode(): Int? = if (process.isAlive) null else process.exitValue()

    override fun terminate(grace: Duration) = process.terminateProcessTree(grace)

    override fun close() {
        if (process.isAlive) terminate()
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}

private class BoundedCaptureOutput(private val limit: Int) :
    ByteArrayOutputStream(minOf(limit, BOUNDED_OUTPUT_INITIAL_CAPACITY_BYTES)) {
    override fun write(value: Int) {
        if (count < limit) super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val accepted = minOf(length, limit - count)
        if (accepted > 0) super.write(bytes, offset, accepted)
    }
}

private fun InputStream.copyBoundedTo(destination: BoundedCaptureOutput) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) return
        destination.write(buffer, 0, count)
    }
}

const val DEFAULT_CAPTURE_COMMAND_OUTPUT_LIMIT: Int = 256 * 1024

private const val BOUNDED_OUTPUT_INITIAL_CAPACITY_BYTES = 8 * 1024
private const val PROCESS_OUTPUT_JOIN_TIMEOUT_MS = 1_000L
private const val PROCESS_TREE_POLL_MS = 10L
private const val APPIMAGE_APPDIR_ENV = "APPDIR"
private const val APPIMAGE_EXECUTABLE_ENV = "APPIMAGE"
private const val APPIMAGE_ORIGINAL_WORKDIR_ENV = "OWD"
private const val APPIMAGE_ARGV0_ENV = "ARGV0"
private const val APPIMAGE_LIBRARY_PATH_ENV = "LD_LIBRARY_PATH"
