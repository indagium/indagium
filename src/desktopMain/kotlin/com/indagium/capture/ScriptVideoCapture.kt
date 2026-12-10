package com.indagium.capture

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal const val SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS = 5L
private const val STDERR_DRAIN_JOIN_MS = 250L
private const val STDERR_TAIL_KEEP_BYTES = 4_096
private const val STDERR_TAIL_COMPACT_BYTES = 16_384

private const val DEFAULT_DIAGNOSTICS_TAIL_CHARS = 600
private const val FINISH_SIZE_POLL_MS = 100L

// A video file that grew this recently is still being written: a process the script left behind has not finished it.
private const val FINISH_QUIET_MS = 1_000L

// A process started this long before the launch can still be the script's (clocks round its start time).
private const val STRAY_START_SLACK_MS = 1_000L

/** What a video stopped at the session storage limit while it finished says. */
internal const val STORAGE_LIMIT_VIDEO_MESSAGE =
    "The video script was stopped at the storage limit while it finished: the video may be incomplete."

/** What a video that reached a storage limit only as the script finished it (its last write was larger than any before) says. */
internal const val STORAGE_LIMIT_PASSED_VIDEO_MESSAGE =
    "Video saved. It reached the session storage limit or the free-space reserve as the script finished it."

/**
 * What a video says when its script exited at Stop and no look could tell whether a process it started still writes the file (the
 * lookup timed out or failed every time) while the file was quiet: kept, never reported as surely finished.
 */
internal fun videoWritersUncheckedMessage(fileName: String): String =
    "Video kept, but whether a process the video script started still writes it could not be checked. Check $fileName in the capture folder."

/** What a video script stopped at the limit before it wrote anything says. */
internal const val STORAGE_LIMIT_NO_VIDEO_MESSAGE = "The video script was stopped at the storage limit before it wrote any video."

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

    // Every process the script started, so one it leaves running when it exits (an encoder in the background) is stopped at Stop too.
    private val descendants = ProcessDescendants(process.toHandle()).followWhileAlive()

    // Writers of the video the script left behind that were never seen as its descendants (see [writersOfFile]); found at Stop.
    @Volatile private var strays: List<ProcessHandle> = emptyList()

    private fun knownProcesses(): List<ProcessHandle> = (descendants.handles() + strays).distinctBy { it.pid() }

    /** How [writersOfFile] asks which candidates write the file (null: no answer); tests replace it. */
    internal var writerLookup: (File, List<ProcessHandle>) -> List<ProcessHandle>? = ::processesWritingFile

    /** Whether this system can tell which processes write the file ([canFindFileWriters]); tests replace it. */
    internal var writersFindable: Boolean = canFindFileWriters()

    // Whether a look after the script exited answered which processes still write the video ([strays] then holds them all).
    @Volatile private var writersAfterExitKnown = false

    /**
     * Looks for writers the script left ([writersOfFile]) and adds them to those found before: a later look that finds fewer (it ran
     * while a writer briefly closed the file) never forgets one, so Stop still stops it. False when the look had no answer.
     */
    private fun lookForStrays(): Boolean {
        val found = writersOfFile() ?: return false
        // A look may run on the monitor's lookup thread while Stop looks too: neither loses what the other found.
        synchronized(strayLock) { strays = (strays + found).distinctBy { it.pid() } }
        return true
    }

    private val strayLock = Any()
    private val lookupRunning = AtomicBoolean(false)

    /**
     * [lookForWritersAfterExit] on its own thread, never on the caller's: the capture's storage monitor asks every look, and a lookup
     * can take its whole timeout (`lsof`), which must never hold the storage check back. One at a time; until one answers, the video
     * may still be written ([stillWriting]).
     */
    fun requestWriterLookupAfterExit() {
        grewRecently()
        if (process.isAlive || writersAfterExitKnown || !writersFindable) return
        if (!lookupRunning.compareAndSet(false, true)) return
        thread(name = "capture-video-writers", isDaemon = true) {
            try {
                lookForWritersAfterExit()
            } finally {
                lookupRunning.set(false)
            }
        }
    }

    /**
     * Once the script has exited: asks, until a look answers, which processes still write the video. After that only those count as
     * writing it ([stillWriting]); a helper the script started that never writes it (a daemon) no longer does. Each look costs at most
     * the lookup's timeout: call it off the UI thread.
     */
    fun lookForWritersAfterExit() {
        grewRecently()
        if (process.isAlive || writersAfterExitKnown || !writersFindable) return
        if (lookForStrays()) writersAfterExitKnown = true
    }

    private val growthLock = Any()
    private var seenBytes = -1L
    private var seenGrowthNanos = System.nanoTime()

    /** Whether the file changed size within the last [FINISH_QUIET_MS], as far as this and earlier calls saw (the monitor calls often). */
    private fun grewRecently(): Boolean = synchronized(growthLock) {
        val bytes = file.length()
        val now = System.nanoTime()
        if (bytes != seenBytes) {
            seenBytes = bytes
            seenGrowthNanos = now
        }
        now - seenGrowthNanos < TimeUnit.MILLISECONDS.toNanos(FINISH_QUIET_MS)
    }

    /**
     * Whether the video may still be written: the script runs, or a process it left writes the file. After the script exited and
     * before a look answered which processes write it ([lookForWritersAfterExit]), it may: what is not known is not taken as stopped.
     * A process the script started that a look does not find writing counts while the file still grows (one that opens the file for
     * each write is seen only then); a helper that never writes it does not. Where writers cannot be found, every such process counts.
     */
    fun stillWriting(): Boolean = when {
        process.isAlive || strays.any { it.isAlive } -> true
        writersFindable && !writersAfterExitKnown -> true
        else -> descendants.anyAlive() && (!writersFindable || grewRecently())
    }

    /**
     * Whether the video is surely still written now (its picture is the screen): the script runs, a writer it left runs, or a process it
     * started runs while the file grows. Unlike [stillWriting], what is not known is not taken as still running.
     */
    fun writingNow(): Boolean = process.isAlive || strays.any { it.isAlive } || (descendants.anyAlive() && grewRecently())

    /**
     * Processes of this user, started since the launch, that hold the video file open for writing ([processesWritingFile]): an encoder a
     * wrapper script started in the background and then exited before it was ever sampled as a descendant (an exited process's children
     * are re-parented, so they cannot be found from it any more), also one that writes through a redirected stdout and never names the
     * file. A process that only reads the file (a player, `tail -f`) is never one, nor the script itself or this app. macOS and Linux;
     * elsewhere only the sampled descendants are known.
     */
    private fun writersOfFile(): List<ProcessHandle>? {
        val launched = Instant.ofEpochMilli(launchedAtEpochMs - STRAY_START_SLACK_MS)
        val self = ProcessHandle.current()
        val user = self.info().user().orElse(null) ?: return null
        val candidates = runCatching {
            ProcessHandle.allProcesses().use { all ->
                all.filter { handle ->
                    val info = handle.info()
                    handle.pid() != self.pid() && handle.pid() != process.pid() && handle.isAlive &&
                        info.user().orElse(null) == user &&
                        info.startInstant().map { !it.isBefore(launched) }.orElse(false)
                }.toList()
            }
        }.getOrNull() ?: return null
        // No file yet: nobody writes it now, but a writer may still create it, so that is no answer (a later look, Stop's own, asks again).
        return if (file.isFile) writerLookup(file, candidates) else null
    }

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

    /**
     * What the video may write before the next look, for [storageLimitMessage]: what it wrote between holding [lastBytes] and [bytes],
     * while something may still write it: the script or a process it started runs ([stillWriting]), or the file grew although the script
     * had already exited at the last look ([exitedAtLastLook]: a writer it left that was never seen). Otherwise nothing: the script's
     * own last write is in [bytes] already.
     */
    fun pendingGrowth(lastBytes: Long, bytes: Long, exitedAtLastLook: Boolean): Long {
        val growth = (bytes - lastBytes).coerceAtLeast(0L)
        return if (stillWriting() || exitedAtLastLook) growth else 0L
    }

    /**
     * Why the capture must stop now, or null: the video and [otherBytes] (the log and its receipts) together reach the session limit, or
     * the disk's free space reaches the reserve, or either would before the next look, [headroomBytes] (what the video wrote since the
     * last one) from now. The script writes the file itself, so the capture stops a look early rather than one late, which also leaves
     * the script about that much room to finish its file at Stop.
     */
    fun storageLimitMessage(otherBytes: Long, limits: CaptureSettings, headroomBytes: Long = 0L): String? {
        val headroom = headroomBytes.coerceAtLeast(0L)
        return when {
            limits.sessionLimitBytes > 0 && file.length() + headroom >= limits.sessionLimitBytes - otherBytes ->
                "Capture reached the session storage limit."
            limits.freeSpaceReserveBytes > 0 && file.parentFile.usableSpace - headroom <= limits.freeSpaceReserveBytes ->
                "Capture reached the free-space reserve."
            else -> null
        }
    }

    /**
     * Asks the script to stop and waits for it. With [overLimit] (the session limit or the free-space reserve is reached, see
     * [storageLimitMessage]), a script that keeps writing while it finishes is stopped as soon as it answers true: the video so far is
     * kept (when there is any). While something still writes, it is given the most the video grew between two looks so far, so the
     * script is stopped a look before it would reach a limit, not a look after; once nothing runs any more the video is judged as it is
     * (headroom 0). A last write larger than any before can still pass a limit: the video is then kept and its message says so
     * ([STORAGE_LIMIT_PASSED_VIDEO_MESSAGE]).
     */
    fun finish(overLimit: ((headroomBytes: Long) -> Boolean)? = null): Result {
        try {
            stopAndAwait(overLimit)?.let { return it }
            stderr.join(STDERR_DRAIN_JOIN_MS)
            if (process.exitValue() != 0) {
                val detail = synchronized(diagnostics) { diagnostics.toString(Charsets.UTF_8).trim() }
                return Result(null, "Video script exited with code ${process.exitValue()}. $detail".trimEnd())
            }
            if (!file.isFile || file.length() == 0L) return Result(null, "The video script produced no recording.")
            val message = if (overLimit?.invoke(0L) == true) STORAGE_LIMIT_PASSED_VIDEO_MESSAGE else "Video saved"
            return Result(file, message, currentStartEpochMs())
        } finally {
            stopScriptProcess(process, knownProcesses())
            firstFrameTimeFile.delete()
            if (file.isFile && file.length() == 0L) file.delete()
        }
    }

    /**
     * Asks the script to stop and waits for it and what it left ([awaitExit]): the result when that decides it (unfinished, stopped at
     * a limit, unchecked), null when the video is judged as it is.
     */
    private fun stopAndAwait(overLimit: ((headroomBytes: Long) -> Boolean)?): Result? {
        // A script that already exited may have left an encoder still writing the video: Stop waits for that one too. Stop always
        // looks for it itself (awaitExit), never trusting an earlier look: one made before the encoder opened the file found none.
        if (!(process.isAlive || descendants.anyAlive() || strays.any { it.isAlive } || writersFindable)) return null
        runCatching {
            process.outputStream.use { input ->
                if (stopInput.isNotEmpty()) input.write("$stopInput\n".toByteArray(Charsets.UTF_8))
            }
        }
        when (awaitExit(overLimit)) {
            ScriptExit.TIMED_OUT -> {
                // Stopped below with everything known: a writer the script left while it still ran is looked for first.
                lookForStrays()
                return Result(null, "The video script did not finish after Stop. Check ${file.name} in the capture folder.")
            }
            ScriptExit.OVER_LIMIT -> {
                // Everything known stops at once (it writes while a lookup runs); a script stopped while it still ran may have
                // detached writers never looked for: they are looked for then, and stopped too.
                stopScriptProcess(process, knownProcesses())
                lookForStrays()
                stopScriptProcess(process, knownProcesses())
                // A script stopped before it wrote anything leaves no video: its empty file is deleted below.
                if (!file.isFile || file.length() == 0L) return Result(null, STORAGE_LIMIT_NO_VIDEO_MESSAGE)
                return Result(file, STORAGE_LIMIT_VIDEO_MESSAGE, currentStartEpochMs())
            }
            ScriptExit.UNCHECKED -> {
                stderr.join(STDERR_DRAIN_JOIN_MS)
                if (process.exitValue() == 0 && file.isFile && file.length() > 0L) {
                    return Result(file, videoWritersUncheckedMessage(file.name), currentStartEpochMs())
                }
            }
            ScriptExit.EXITED -> Unit
        }
        return null
    }

    private enum class ScriptExit { EXITED, TIMED_OUT, OVER_LIMIT, UNCHECKED }

    /**
     * Waits up to [SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS] for the script, and every process it started, to exit, asking [overLimit]
     * meanwhile: a child still running after the script exited may still be finishing the file. Once the script has exited, the
     * processes it left that write the video ([writersOfFile]) are waited for too; a look that has no answer is tried again every poll,
     * and until one answers the wait goes on (a writer nobody found is never taken as gone). Once a look answered, a process the script
     * started that does not write the video (a daemon) does not hold the wait. At the deadline the video is still being finished (timed
     * out) when the script, or a writer it left, still runs or the file grew within the last [FINISH_QUIET_MS]: so a writer no look
     * could find, still writing, makes the video unfinished rather than saved. [finish] stops whatever still runs.
     */
    private fun awaitExit(overLimit: ((Long) -> Boolean)?): ScriptExit {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS)
        descendants.sample()
        var lastBytes = file.length()
        var lastGrowthNanos = System.nanoTime()
        var headroom = 0L
        // Whether one of Stop's own looks (after the script exited) answered who writes the file: an earlier look may have run before a
        // writer opened it.
        var answeredAtStop = false
        while (true) {
            val bytes = file.length()
            if (bytes != lastBytes) {
                headroom = maxOf(headroom, bytes - lastBytes)
                lastBytes = bytes
                lastGrowthNanos = System.nanoTime()
            }
            val scriptAlive = process.isAlive
            if (scriptAlive) descendants.sample() else answeredAtStop = lookAtStop(answeredAtStop)
            // Nothing writes any more: the file is as it will stay, and finish judges it as it is. Growth is foreseen only while it can
            // happen. Where writers can be found, an answer is needed first; then a process the script started that no look found
            // writing holds the wait only while the file still grows (it may open the file for each write), never a quiet helper.
            val quiet = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastGrowthNanos) >= FINISH_QUIET_MS
            // No file at all (this poll): nothing writes it, so there is nothing to look for; one that appears is looked for then. An
            // encoder that has not opened it yet by the deadline is a known limit.
            val answered = answeredAtStop || !writersFindable || !file.isFile
            val othersDone = !descendants.anyAlive() || (writersFindable && quiet)
            if (!scriptAlive && answered && othersDone && strays.none { it.isAlive }) return ScriptExit.EXITED
            if (overLimit != null && overLimit(headroom)) return ScriptExit.OVER_LIMIT
            val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMs <= 0L) return deadlineExit(scriptAlive, lastGrowthNanos, answered)
            // The script's exit ends the wait at once; after it, what it left is looked at again a poll later (never a busy loop).
            if (scriptAlive) process.waitFor(minOf(leftMs, FINISH_SIZE_POLL_MS), TimeUnit.MILLISECONDS) else Thread.sleep(minOf(leftMs, FINISH_SIZE_POLL_MS))
        }
    }

    /** One of Stop's own looks once the script exited (see [awaitExit]): whether one has answered who writes the file, now or before. */
    private fun lookAtStop(answered: Boolean): Boolean {
        if (answered || !writersFindable || !file.isFile || !lookForStrays()) return answered
        writersAfterExitKnown = true
        return true
    }

    /**
     * What Stop's wait ends in at its deadline: unfinished while the script or a writer it left runs, or the file grew within the last
     * [FINISH_QUIET_MS] (since [lastGrowthNanos]); quiet but [answered] by no look, the video is kept and never reported as surely
     * finished; otherwise finished.
     */
    private fun deadlineExit(scriptAlive: Boolean, lastGrowthNanos: Long, answered: Boolean): ScriptExit {
        val stillWriting = scriptAlive || strays.any { it.isAlive } ||
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastGrowthNanos) < FINISH_QUIET_MS
        return when {
            stillWriting -> ScriptExit.TIMED_OUT
            !answered -> ScriptExit.UNCHECKED
            else -> ScriptExit.EXITED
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
