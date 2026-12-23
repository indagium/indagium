package com.indagium.capture

import com.indagium.process.ProcessDescendants
import com.indagium.process.sanitizeAppImageRuntimeForChild
import com.indagium.process.terminateProcessTree
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

private const val SCRIPT_DIAGNOSTIC_BYTES = 2_048
private const val SCRIPT_EXIT_GRACE_MS = 750L
private const val SCRIPT_POLL_MS = 50L
private const val SCRIPT_FLUSH_SECONDS = 5L
private const val STDOUT_BLOCKS = 8
private const val FREE_SPACE_CHECK_INTERVAL_BYTES = 1_048_576L

// The most a pipe can hold (Linux's default limit for pipes of ordinary users): all a script can have left unread when it exits.
private const val MAX_UNREAD_AT_EXIT_BYTES = 1_048_576L

/**
 * Copies only stdout to the log file. Stderr is drained separately and used for start/exit diagnostics. The output callback returns how
 * many bytes it wrote beside the log (the receipt timing), which count toward the session storage limit with the log's own.
 */
internal class ScriptLogCapture(writesReceipts: Boolean) : Closeable {
    // Complete-file captures also report the first output time, but never write a receipt.
    private val sidecarReserve = if (writesReceipts) RECEIPT_EVENT_BYTES else 0L
    private val gate = ReentrantLock()
    private val progress = gate.newCondition()
    private var publishedBytes = 0L
    private var finished = false

    @Volatile var receivedBytes = 0L
        private set

    @Volatile var isStopping = false
        private set

    /** Freeze the raw boundary before waiting for the writer and its receipt callback. Later output cannot move the deadline. */
    fun flush(): Long = gate.withLock {
        val boundary = receivedBytes
        var remaining = TimeUnit.SECONDS.toNanos(SCRIPT_FLUSH_SECONDS)
        while (publishedBytes < boundary && !finished && remaining > 0) remaining = progress.awaitNanos(remaining)
        if (publishedBytes < boundary) throw IOException("Could not save all script output through the log check boundary.")
        boundary
    }

    fun record(
        command: CaptureScriptCommand,
        directory: File,
        extension: String,
        limits: CaptureSettings,
        onStarted: (File) -> Unit,
        onOutput: ((ByteArray, Int, Long) -> Long)?,
        otherBytes: () -> Long = { 0L },
        shouldStopForMemory: () -> Boolean,
    ): String? {
        Files.createDirectories(directory.toPath())
        val file = Files.createTempFile(directory.toPath(), "capture-script-", ".$extension").toFile()
        try {
            if (isStopping) return null
            startLogScript(command).use { script ->
                val child = script.child
                child.outputStream.close()
                if (isStopping) return null
                val diagnostics = ByteArrayOutputStream(SCRIPT_DIAGNOSTIC_BYTES)
                val stderr = thread(name = "capture-script-stderr", isDaemon = true) {
                    runCatching { child.errorStream.use { it.drainDiagnostic(diagnostics) } }
                }
                onStarted(file)
                val reason = LogOutput(script).use { copyLog(it, file, limits, onOutput, otherBytes, shouldStopForMemory) }
                if (reason != null || isStopping) return reason
                if (!child.waitFor(SCRIPT_EXIT_GRACE_MS, TimeUnit.MILLISECONDS)) return "The capture script closed stdout."
                if (child.exitValue() == 0) return null
                script.group?.terminate()
                stderr.join(SCRIPT_EXIT_GRACE_MS)
                val detail = synchronized(diagnostics) { diagnostics.toString(Charsets.UTF_8).trim() }
                return listOf("Capture script exited with code ${child.exitValue()}.", detail).filter(String::isNotEmpty).joinToString(" ")
            }
        } finally {
            gate.withLock {
                finished = true
                progress.signalAll()
            }
            if (file.length() == 0L) file.delete()
        }
    }

    private fun copyLog(
        input: LogOutput,
        file: File,
        limits: CaptureSettings,
        onOutput: ((ByteArray, Int, Long) -> Long)?,
        otherBytes: () -> Long,
        shouldStopForMemory: () -> Boolean,
    ): String? {
        var written = 0L
        var nextSpaceCheck = 0L
        file.outputStream().use { output ->
            while (true) {
                val block = input.next() ?: break
                val count = block.count
                // The receipt file the output callback keeps beside the log counts too (at most one event per read), and so do the
                // capture's other files (a video).
                if (limits.sessionLimitBytes > 0 && written + count + sidecarReserve + otherBytes() > limits.sessionLimitBytes) {
                    return "Capture reached the session storage limit."
                }
                if (written >= nextSpaceCheck && limits.freeSpaceReserveBytes > 0) {
                    if (file.usableSpace - count <= limits.freeSpaceReserveBytes) return "Capture reached the free-space reserve."
                    nextSpaceCheck = written + FREE_SPACE_CHECK_INTERVAL_BYTES
                }
                output.write(block.bytes, 0, count)
                written += count + (onOutput?.invoke(block.bytes, count, block.receivedMs) ?: 0L)
                input.release(block)
                if (shouldStopForMemory()) return "Capture stopped because memory is low. The output was saved to disk."
            }
        }
        return null
    }

    override fun close() {
        // Freeze intake atomically with the timestamp and enqueue. The writer drains accepted blocks without waiting for EOF.
        gate.withLock { isStopping = true }
    }

    /** Only this thread can block on an inherited pipe. The recording thread owns all files and callbacks. */
    private inner class LogOutput(private val script: LogScript) : Closeable {
        private val free = ArrayBlockingQueue<LogBlock>(STDOUT_BLOCKS).apply { repeat(STDOUT_BLOCKS) { add(LogBlock()) } }
        private val ready = ArrayBlockingQueue<LogBlock>(STDOUT_BLOCKS)
        private var exitSeen = false
        private var receivedAtExit = 0L
        private var waitedAfterExitNanos = 0L

        @Volatile private var readFailure: IOException? = null

        private val reader = thread(name = "capture-script-stdout", isDaemon = true) {
            try {
                script.child.inputStream.use { input ->
                    while (!Thread.currentThread().isInterrupted) {
                        val block = free.take()
                        block.count = input.read(block.bytes)
                        if (block.count < 0) break
                        gate.withLock {
                            if (isStopping || Thread.currentThread().isInterrupted) return@thread
                            block.receivedMs = System.currentTimeMillis()
                            // Holding a block from the fixed pool guarantees one slot in ready.
                            ready.add(block)
                            receivedBytes += block.count
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // The recording stopped while waiting for a free buffer.
            } catch (failure: IOException) {
                readFailure = failure
            }
        }

        fun next(): LogBlock? {
            while (!isStopping) {
                if (!exitSeen && !script.child.isAlive) {
                    script.group?.terminate()
                    receivedAtExit = receivedBytes
                    exitSeen = true
                }
                // An escaped helper may still hold the pipe. Stop accepting new blocks but keep those already received.
                if (exitSeen && lastOutputIsIn()) {
                    close()
                    return ready.poll()
                }
                val waitStarted = System.nanoTime()
                val block = ready.poll(SCRIPT_POLL_MS, TimeUnit.MILLISECONDS)
                if (exitSeen) waitedAfterExitNanos += System.nanoTime() - waitStarted
                if (block != null) return block
                if (!reader.isAlive && ready.isEmpty()) break
            }
            if (isStopping) return ready.poll()
            readFailure?.let { throw it }
            return null
        }

        /**
         * True once everything the exited script wrote must have arrived although its pipe is still open. Only the time spent waiting
         * for output counts, never the time spent writing it: a slow disk must not cost the end of the log.
         */
        private fun lastOutputIsIn(): Boolean =
            waitedAfterExitNanos >= TimeUnit.MILLISECONDS.toNanos(SCRIPT_EXIT_GRACE_MS) ||
                receivedBytes - receivedAtExit > MAX_UNREAD_AT_EXIT_BYTES

        fun release(block: LogBlock) {
            gate.withLock {
                publishedBytes += block.count
                progress.signalAll()
            }
            free.add(block)
        }

        override fun close() = gate.withLock { reader.interrupt() }
    }
}

private class LogBlock {
    val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
    var count = 0
    var receivedMs = 0L
}

/** Own the group even when a script exits before the descendant sampler's first look. */
private fun startLogScript(command: CaptureScriptCommand): LogScript {
    val groupFile = if (ScriptProcessGroup.supported) Files.createTempFile("indagium-log-", ".group").toFile() else null
    val (argv, group) = groupFile?.let { ScriptProcessGroup.wrap(command.argv, it) } ?: (command.argv to null)
    val builder = if (WindowsCaptureJob.supported) WindowsCaptureJob.processBuilder(argv, logCapture = true) else ProcessBuilder(argv)
    builder.directory(command.workingDirectory)
    sanitizeAppImageRuntimeForChild(builder.environment())
    try {
        return LogScript(builder.start(), group)
    } catch (failure: IOException) {
        group?.close()
        throw failure
    }
}

private class LogScript(val child: Process, val group: ScriptProcessGroup?) : Closeable {
    private val descendants = if (WindowsCaptureJob.supported) null else ProcessDescendants(child.toHandle()).followWhileAlive()

    override fun close() {
        try {
            group?.terminate()
            stopScriptProcess(child, descendants?.handles().orEmpty())
        } finally {
            group?.close()
        }
    }
}

internal fun InputStream.drainDiagnostic(destination: ByteArrayOutputStream) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) return
        synchronized(destination) {
            val accepted = minOf(count, SCRIPT_DIAGNOSTIC_BYTES - destination.size())
            if (accepted > 0) destination.write(buffer, 0, accepted)
        }
    }
}

/**
 * Stops [process] and its descendants, also [knownDescendants] (sampled while it ran, see [ProcessDescendants]): a child the script
 * left running when it exited is stopped too, even though it is no longer the script's descendant.
 */
internal fun stopScriptProcess(process: Process, knownDescendants: Collection<ProcessHandle> = emptyList()) {
    if (process.isAlive || knownDescendants.any { it.isAlive }) {
        runCatching { process.terminateProcessTree(Duration.ofMillis(SCRIPT_EXIT_GRACE_MS), knownDescendants) }
            .onFailure {
                process.destroyForcibly()
                knownDescendants.forEach { child -> runCatching { child.destroyForcibly() } }
            }
    }
    runCatching { process.inputStream.close() }
    runCatching { process.errorStream.close() }
    runCatching { process.outputStream.close() }
}
