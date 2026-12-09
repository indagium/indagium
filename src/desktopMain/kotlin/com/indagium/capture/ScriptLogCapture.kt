package com.indagium.capture

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val SCRIPT_DIAGNOSTIC_BYTES = 2_048
private const val SCRIPT_EXIT_GRACE_MS = 750L
private const val FREE_SPACE_CHECK_INTERVAL_BYTES = 1_048_576L

/** The most the output callback writes beside the log for one read: one receipt event ([ScriptLogReceiptWriter.record]). */
private const val MAX_SIDECAR_BYTES_PER_READ = RECEIPT_EVENT_BYTES

/**
 * Copies only stdout to the log file. Stderr is drained separately and used for start/exit diagnostics. The output callback returns how
 * many bytes it wrote beside the log (the receipt timing), which count toward the session storage limit with the log's own.
 */
internal class ScriptLogCapture : Closeable {
    private val process = AtomicReference<Process?>()
    private val processDescendants = AtomicReference<ProcessDescendants?>()
    private val stopping = AtomicBoolean(false)
    val isStopping: Boolean get() = stopping.get()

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
            val builder = ProcessBuilder(command.argv).directory(command.workingDirectory)
            sanitizeAppImageRuntimeForChild(builder.environment())
            val child = builder.start()
            val descendants = ProcessDescendants(child.toHandle()).followWhileAlive()
            process.set(child)
            processDescendants.set(descendants)
            try {
                child.outputStream.close()
                if (isStopping) return null
                val diagnostics = ByteArrayOutputStream(SCRIPT_DIAGNOSTIC_BYTES)
                val stderr = thread(name = "capture-script-stderr", isDaemon = true) {
                    runCatching { child.errorStream.use { it.drainDiagnostic(diagnostics) } }
                }
                onStarted(file)
                val reason = copyLog(child.inputStream, file, limits, onOutput, otherBytes, shouldStopForMemory)
                if (reason != null || isStopping) return reason
                if (!child.waitFor(SCRIPT_EXIT_GRACE_MS, TimeUnit.MILLISECONDS)) return "The capture script closed stdout."
                stderr.join(SCRIPT_EXIT_GRACE_MS)
                if (child.exitValue() == 0) return null
                val detail = synchronized(diagnostics) { diagnostics.toString(Charsets.UTF_8).trim() }
                return listOf("Capture script exited with code ${child.exitValue()}.", detail).filter(String::isNotEmpty).joinToString(" ")
            } finally {
                process.compareAndSet(child, null)
                // Also a child that outlived the script (an encoder it left running): it would go on writing after the capture.
                stopScriptProcess(child, descendants.handles())
            }
        } finally {
            if (file.length() == 0L) file.delete()
        }
    }

    private fun copyLog(
        input: InputStream,
        file: File,
        limits: CaptureSettings,
        onOutput: ((ByteArray, Int, Long) -> Long)?,
        otherBytes: () -> Long,
        shouldStopForMemory: () -> Boolean,
    ): String? {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var written = 0L
        var nextSpaceCheck = 0L
        file.outputStream().use { output ->
            while (!isStopping) {
                val count = input.read(buffer)
                if (count < 0) break
                // The receipt file the output callback keeps beside the log counts too (at most one event per read), and so do the
                // capture's other files (a video).
                val sidecarReserve = if (onOutput != null) MAX_SIDECAR_BYTES_PER_READ else 0L
                if (limits.sessionLimitBytes > 0 && written + count + sidecarReserve + otherBytes() > limits.sessionLimitBytes) {
                    return "Capture reached the session storage limit."
                }
                if (written >= nextSpaceCheck && limits.freeSpaceReserveBytes > 0) {
                    if (file.usableSpace - count <= limits.freeSpaceReserveBytes) return "Capture reached the free-space reserve."
                    nextSpaceCheck = written + FREE_SPACE_CHECK_INTERVAL_BYTES
                }
                output.write(buffer, 0, count)
                written += count + (onOutput?.invoke(buffer, count, System.currentTimeMillis()) ?: 0L)
                if (shouldStopForMemory()) return "Capture stopped because memory is low. The output was saved to disk."
            }
        }
        return null
    }

    override fun close() {
        if (!stopping.compareAndSet(false, true)) return
        process.get()?.let { child ->
            val known = processDescendants.get()?.handles().orEmpty()
            thread(name = "capture-script-stop", isDaemon = true) { stopScriptProcess(child, known) }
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
