package com.indagium.capture

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS = 5L
private const val STDERR_DRAIN_JOIN_MS = 250L
private const val STDERR_TAIL_KEEP_BYTES = 4_096
private const val STDERR_TAIL_COMPACT_BYTES = 16_384

private const val DEFAULT_DIAGNOSTICS_TAIL_CHARS = 600

internal class ScriptVideoCapture private constructor(
    private val process: Process,
    /** The video file the script writes; it exists once the script has started writing. */
    val file: File,
    private val stopInput: String,
    private val firstFrameTimeFile: File,
    /** Host time the script was launched: the video's provisional start until the first frame time is known. */
    val launchedAtEpochMs: Long,
) {
    private val diagnostics = ByteArrayOutputStream()

    // The newest stderr bytes; [diagnostics] keeps the first ones. A banner such as FFmpeg's can fill the first kilobytes, and the
    // reason the script stopped comes after it.
    private val tail = ByteArrayOutputStream()
    private val stderr = thread(name = "capture-video-stderr", isDaemon = true) {
        runCatching { TailingInputStream(process.errorStream).use { it.drainDiagnostic(diagnostics) } }
    }

    private inner class TailingInputStream(source: InputStream) : FilterInputStream(source) {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, length)
            if (count > 0) {
                synchronized(tail) {
                    tail.write(buffer, offset, count)
                    if (tail.size() > STDERR_TAIL_COMPACT_BYTES) {
                        val kept = tail.toByteArray().copyOfRange(tail.size() - STDERR_TAIL_KEEP_BYTES, tail.size())
                        tail.reset()
                        tail.write(kept)
                    }
                }
            }
            return count
        }
    }

    /** The script's exit code, or null while it is still running. Safe from any thread. */
    fun exitCodeIfExited(): Int? = if (process.isAlive) null else process.exitValue()

    /**
     * The newest text the script wrote to stderr, trimmed and at most [maxChars] long (its end, when it is longer). Once the script
     * has exited this first waits briefly for the last of it. Safe from any thread; blocks at most a fraction of a second.
     */
    fun diagnosticsTail(maxChars: Int = DEFAULT_DIAGNOSTICS_TAIL_CHARS): String {
        if (!process.isAlive) stderr.join(STDERR_DRAIN_JOIN_MS)
        val text = synchronized(tail) { tail.toString(Charsets.UTF_8) }.replace('\r', '\n').trim()
        return if (text.length > maxChars) text.takeLast(maxChars).trim() else text
    }

    @Volatile private var reportedFirstFrameEpochMs: Long? = null

    /** True once the script has reported its first-frame time (and [currentStartEpochMs] has read it). */
    val firstFrameReported: Boolean get() = reportedFirstFrameEpochMs != null

    /**
     * Where the video's clock starts as far as is known now: the time the script reported for its first frame, else the launch time
     * ([launchedAtEpochMs]). A report is read once and kept, so a later call still answers it after the file is gone; a partly
     * written file reads as a time before the launch and is ignored until it is complete. Safe from any thread.
     */
    fun currentStartEpochMs(): Long = reportedFirstFrameEpochMs ?: readFirstFrameEpochMs()?.also { reportedFirstFrameEpochMs = it } ?: launchedAtEpochMs

    data class Result(val video: File?, val message: String, val videoStartEpochMs: Long? = null)

    /** Why the capture must stop now, or null: the video and [otherBytes] (the log and its receipts) together reach the session limit. */
    fun storageLimitMessage(otherBytes: Long, limits: CaptureSettings): String? = when {
        limits.sessionLimitBytes > 0 && file.length() >= limits.sessionLimitBytes - otherBytes ->
            "Capture reached the session storage limit."
        limits.freeSpaceReserveBytes > 0 && file.parentFile.usableSpace <= limits.freeSpaceReserveBytes ->
            "Capture reached the free-space reserve."
        else -> null
    }

    fun finish(): Result {
        try {
            if (process.isAlive) {
                runCatching {
                    process.outputStream.use { input ->
                        if (stopInput.isNotEmpty()) input.write("$stopInput\n".toByteArray(Charsets.UTF_8))
                    }
                }
                if (!process.waitFor(SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    return Result(null, "The video script did not finish after Stop. Check ${file.name} in the capture folder.")
                }
            }
            stderr.join(STDERR_DRAIN_JOIN_MS)
            if (process.exitValue() != 0) {
                val detail = synchronized(diagnostics) { diagnostics.toString(Charsets.UTF_8).trim() }
                return Result(null, "Video script exited with code ${process.exitValue()}. $detail".trimEnd())
            }
            if (!file.isFile || file.length() == 0L) return Result(null, "The video script produced no recording.")
            return Result(file, "Video saved", currentStartEpochMs())
        } finally {
            stopScriptProcess(process)
            firstFrameTimeFile.delete()
            if (file.isFile && file.length() == 0L) file.delete()
        }
    }

    private fun readFirstFrameEpochMs(): Long? = try {
        firstFrameTimeFile.inputStream().use { it.readNBytes(32).decodeToString().trim().toLongOrNull() }
            ?.takeIf { it in launchedAtEpochMs..System.currentTimeMillis() }
    } catch (_: IOException) {
        null
    }

    companion object {
        fun start(configuration: ScriptVideoConfiguration, logFile: File): ScriptVideoCapture {
            val file = logFile.resolveSibling("${logFile.nameWithoutExtension}-video.${configuration.container.extension}").absoluteFile
            val firstFrameTimeFile = file.resolveSibling("${file.name}.start-time")
            val command = configuration.script.command(configuration.parameters + CaptureScriptParameter("output", file.path))
            val builder = ProcessBuilder(command.argv)
                .directory(command.workingDirectory)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            sanitizeAppImageRuntimeForChild(builder.environment())
            builder.environment()["INDAGIUM_VIDEO_START_TIME_FILE"] = firstFrameTimeFile.path
            val launchedAtEpochMs = System.currentTimeMillis()
            return ScriptVideoCapture(builder.start(), file, configuration.stopInput, firstFrameTimeFile, launchedAtEpochMs)
        }
    }
}
