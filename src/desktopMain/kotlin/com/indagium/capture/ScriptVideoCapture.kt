package com.indagium.capture

import com.indagium.process.ProcessDescendants
import com.indagium.process.sanitizeAppImageRuntimeForChild
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ScheduledThreadPoolExecutor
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

// How long a Windows video nobody wrote after its script exited is quiet before the Video tile says the script ended.
internal const val VIDEO_ENDED_QUIET_MS = 5_000L

// The Windows launcher's status line: a decimal DWORD and a newline.
private const val LAUNCHER_STATUS_MAX_BYTES = 32

/** What a video stopped at the session storage limit while it finished says. */
internal const val STORAGE_LIMIT_VIDEO_MESSAGE =
    "The video script was stopped at the storage limit while it finished: the video may be incomplete."

/** What a video that reached a storage limit only as the script finished it (its last write was larger than any before) says. */
internal const val STORAGE_LIMIT_PASSED_VIDEO_MESSAGE =
    "Video saved. It reached the session storage limit or the free-space reserve as the script finished it."

/**
 * What Stop says when its script exited and no look could tell whether a process it started still writes the video (the lookup timed
 * out or failed every time): the video is left in the folder, never added, as one still being written would be.
 */
internal fun videoWritersUncheckedMessage(fileName: String): String =
    "Whether a process the video script started still writes the video could not be checked, so it was not added. " +
        "Check $fileName in the capture folder."

/** What a Stop at the storage limit says when no look could tell whether a process the script started still writes the video. */
internal fun storageLimitWritersUncheckedMessage(fileName: String): String =
    "The video script was stopped at the storage limit, but whether a process it started still writes the video could not be " +
        "checked, so it was not added. Check $fileName in the capture folder."

// How long a background thread waits for the group's id once the script started (the wrapper writes it at once).
private const val GROUP_ID_WAIT_MS = 2_000L

private const val WRITER_SWEEP_INITIAL_INTERVAL_MS = 1_000L
private const val WRITER_SWEEP_MAX_INTERVAL_MS = 30_000L
private const val WRITER_SWEEP_WINDOW_SECONDS = 60L
private val writerSweeps by lazy {
    ScheduledThreadPoolExecutor(2) { task -> Thread(task, "capture-video-writers-after-stop").apply { isDaemon = true } }
}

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
    /** The process group the script leads (macOS and Linux): Stop stops all of it, found by no look or not. */
    private val group: ScriptProcessGroup? = null,
    /** The Windows launcher holds an owned job until every script process exits. */
    private val windowsJob: Boolean = false,
) {
    private val diagnostics = ByteArrayOutputStream()

    // Every process the script started, so one it leaves running when it exits (an encoder in the background) is stopped at Stop too.
    private val descendants = ProcessDescendants(process.toHandle()).apply {
        if (!windowsJob) followWhileAlive()
    }

    private fun sampleDescendants() {
        if (!windowsJob) descendants.sample()
    }

    // Writers of the video the script left behind that were never seen as its descendants (see [writersOfFile]); found at Stop.
    @Volatile private var strays: List<ProcessHandle> = emptyList()

    private fun captureDescendants(scriptExited: Boolean = !process.isAlive): List<ProcessHandle> {
        // A short script can exit before the background group watcher has identified the anchor.
        group?.id()
        return descendants.handles().filter { it.isAlive && group?.isControlProcess(it, scriptExited) != true }
    }

    private fun knownProcesses(): List<ProcessHandle> = (captureDescendants() + strays.filter { it.isAlive }).distinct()

    /** How [writersOfFile] asks which candidates write the file (null: no answer); tests replace it. */
    @Volatile internal var writerLookup: (File, List<ProcessHandle>) -> List<ProcessHandle>? = { file, candidates ->
        val scan = processesWritingFile(file, candidates)
        if (!scan.complete) rememberStrays(scan.writers)
        scan.writers.takeIf { scan.complete }
    }

    /** Whether this system can tell which processes write the file ([canFindFileWriters]); tests replace it. */
    internal var writersFindable: Boolean = canFindFileWriters()

    // Whether a look after the script exited answered which processes still write the video ([strays] then holds them all).
    @Volatile private var writersAfterExitKnown = false

    /**
     * Looks for writers the script left ([writersOfFile]) and adds them to those found before: a later look that finds fewer (it ran
     * while a writer briefly closed the file) never forgets one, so Stop still stops it. False when the look had no answer.
     */
    private fun lookForStrays(): Boolean {
        val started = System.nanoTime()
        val found = runCatching { writersOfFile() }.getOrNull() ?: return false
        rememberStrays(found, started)
        return true
    }

    private fun rememberStrays(found: List<ProcessHandle>, started: Long? = null) {
        // A look may run on the lookup thread while Stop looks too: neither loses what the other found.
        val stopNow = synchronized(strayLock) {
            val fresh = found - strays.toSet()
            strays = (strays + fresh).filter { it.isAlive }
            val previous = answeredLookStartedNanos
            if (started != null && (previous == null || started - previous > 0)) answeredLookStartedNanos = started
            fresh.takeIf { cleanedUp }
        }
        // Stop already stopped what it knew: a writer only this look found is stopped here, or nothing would stop it.
        if (!stopNow.isNullOrEmpty()) stopScriptProcess(process, stopNow)
    }

    /** Called by [finish] right after it stopped every process it knew; tests replace it to finish a look then. */
    internal var afterStopStoppedKnownProcesses: () -> Unit = {}

    // Set (under strayLock) once Stop stops what it knows: a look that finds a writer after that stops it itself.
    @Volatile private var cleanedUp = false

    /** Stops the group once and any processes discovered individually. */
    private fun stopEverything() {
        // Terminating the Windows launcher closes the job even when none of its children were sampled.
        if (windowsJob && process.isAlive) process.destroyForcibly()
        group?.terminate()
        stopScriptProcess(process, knownProcesses())
    }

    private val strayLock = Any()
    private val lookupRunning = AtomicBoolean(false)

    // Stop's own looks run one at a time apart from the monitor's (lookupRunning): a look the monitor started before the script was
    // gone (it does not count for Stop) never holds Stop's back.
    private val stopLookupRunning = AtomicBoolean(false)

    // When the latest look that answered started (System.nanoTime()); null: none answered yet.
    @Volatile private var answeredLookStartedNanos: Long? = null

    // When the script was seen gone at Stop (exited, or stopped at the storage limit): only a look started since then says who writes
    // the video now.
    @Volatile private var scriptGoneNanos: Long? = null

    /** Whether a look that started at or after [nanos] has answered. */
    private fun answeredSince(nanos: Long): Boolean = answeredLookStartedNanos?.let { it - nanos >= 0 } == true

    private data class OutputState(val bytes: Long, val modified: FileTime, val key: Any?)

    private fun outputState(): OutputState? = try {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (attrs.isRegularFile) OutputState(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey()) else null
    } catch (_: IOException) {
        null
    }

    private fun knownWriterAlive(): Boolean = strays.any { it.isAlive } || (!writersFindable && captureDescendants().isNotEmpty())

    /** One look ([lookForStrays]) on a lookup thread, unless one guarded by [running] runs already; it may take the lookup's whole timeout. */
    private fun lookInBackground(running: AtomicBoolean = lookupRunning) {
        if (!running.compareAndSet(false, true)) return
        thread(name = "capture-video-writers", isDaemon = true) {
            try {
                if (!process.isAlive && lookForStrays()) writersAfterExitKnown = true
            } finally {
                running.set(false)
            }
        }
    }

    /**
     * [lookForWritersAfterExit] on its own thread, never on the caller's: the capture's storage monitor asks every look, and a lookup
     * can take its whole timeout (`lsof`), which must never hold the storage check back. One at a time; until one answers, the video
     * may still be written ([stillWriting]).
     */
    fun requestWriterLookupAfterExit() {
        grewRecently()
        if (process.isAlive || writersAfterExitKnown || !writersFindable) return
        lookInBackground()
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

    @Volatile private var windowsScriptExited = false

    // The script's own exit status, which the Windows launcher reports as soon as the script exits (null: not yet, or not reported).
    @Volatile private var windowsScriptExitCode: Int? = null

    init {
        if (windowsJob) thread(name = "capture-video-script-exit", isDaemon = true) {
            // The launcher writes the script's status and closes its stdout pipe when the script exits, even while the job still runs.
            val status = runCatching { process.inputStream.use { it.readNBytes(LAUNCHER_STATUS_MAX_BYTES) } }.getOrNull()
            // A DWORD status, as Java's exitValue reads one (an NTSTATUS such as 0xC0000005 is negative).
            windowsScriptExitCode = status?.decodeToString()?.trim()?.toLongOrNull()?.toInt()
            synchronized(growthLock) {
                // Subsequent growth can come from a background encoder. The script's last write is already on disk.
                seenBytes = file.length()
                seenGrowthNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(FINISH_QUIET_MS)
                windowsScriptExited = true
            }
        }
    }

    /** Whether the file changed size within the last [FINISH_QUIET_MS], as far as this and earlier calls saw (the monitor calls often). */
    private fun grewRecently(quietMs: Long = FINISH_QUIET_MS): Boolean = synchronized(growthLock) {
        val bytes = file.length()
        val now = System.nanoTime()
        if (bytes != seenBytes) {
            seenBytes = bytes
            seenGrowthNanos = now
        }
        now - seenGrowthNanos < TimeUnit.MILLISECONDS.toNanos(quietMs)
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
        else -> captureDescendants().isNotEmpty() && (!writersFindable || grewRecently())
    }

    /**
     * Whether the video is surely still written now (its picture is the screen): the script runs, a writer it left runs, or a process it
     * started runs while the file grows. Unlike [stillWriting], what is not known is not taken as still running.
     */
    fun writingNow(): Boolean {
        if (windowsJob) return process.isAlive && (!windowsScriptExited || grewRecently())
        // The Unix wrapper can still be waiting to relay the script's exit. Neither it nor the anchor's polling
        // helpers are writers, even if the last frame was written just before the script exited.
        if (process.isAlive && group?.scriptHasExited() != true) return true
        return strays.any { it.isAlive } || (captureDescendants(scriptExited = true).isNotEmpty() && grewRecently())
    }

    /**
     * Queries confirmed capture processes, including reparented members of the script's group. Null (no answer) when the group's
     * members are not known: one of them may be a writer nobody saw.
     */
    private fun writersOfFile(): List<ProcessHandle>? {
        if (!file.isFile) return null
        val members = if (group != null) group.members() ?: return null else emptyList()
        val candidates = (knownProcesses() + members).distinct()
        return writerLookup(file, candidates)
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
     * The script's exit status once it has ended and nothing has written the video for a while, for the Video tile's health; null while
     * it runs. Unlike [exitCodeIfExited], on Windows it does not wait for the launcher: a helper the script left (an adb server) keeps
     * the job, and so the launcher, running until Stop. A writer the script left that wrote in the last [VIDEO_ENDED_QUIET_MS] keeps the
     * video live, and one that writes again after that makes this null again: only [exitCodeIfExited] is final.
     */
    fun scriptEndedCode(): Int? {
        if (!windowsJob) return exitCodeIfExited()
        exitCodeIfExited()?.let { return it }
        val code = windowsScriptExitCode ?: return null
        return code.takeUnless { grewRecently(VIDEO_ENDED_QUIET_MS) }
    }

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
        val attempt = runCatching { finishAndCleanUp(overLimit) }.getOrElse { failure ->
            if (writersFindable) keepStoppingWritersAfterStop()
            throw failure
        }
        val result = attempt.result
        if (attempt.output != null && attempt.output == outputState() && !knownWriterAlive()) return result
        if (writersFindable) keepStoppingWritersAfterStop()
        if (result.video == null) return result
        val message = if (result.message == STORAGE_LIMIT_VIDEO_MESSAGE) storageLimitWritersUncheckedMessage(file.name)
        else videoWritersUncheckedMessage(file.name)
        return Result(null, message)
    }

    private data class FinishAttempt(val result: Result, val output: OutputState? = null)

    private fun finishAndCleanUp(overLimit: ((Long) -> Boolean)?): FinishAttempt = try {
        finishRecording(overLimit)
    } finally {
        synchronized(strayLock) { cleanedUp = true }
        stopEverything()
        afterStopStoppedKnownProcesses()
        group?.close()
        firstFrameTimeFile.delete()
    }

    private fun finishRecording(overLimit: ((Long) -> Boolean)?): FinishAttempt {
        runCatching {
            process.outputStream.use { input ->
                if (stopInput.isNotEmpty()) input.write("$stopInput\n".toByteArray(Charsets.UTF_8))
            }
        }
        val wait = awaitExit(overLimit)
        return when (wait.exit) {
            ScriptExit.TIMED_OUT -> FinishAttempt(
                Result(null, "The video script did not finish after Stop. Check ${file.name} in the capture folder."),
            )
            ScriptExit.OVER_LIMIT -> stopAtTheLimit()
            else -> completedRecording(wait, overLimit)
        }
    }

    private fun completedRecording(wait: StopWait, overLimit: ((Long) -> Boolean)?): FinishAttempt {
        if (process.exitValue() != 0) {
            stderr.join(STDERR_DRAIN_JOIN_MS)
            val detail = synchronized(diagnostics) { diagnostics.toString(Charsets.UTF_8).trim() }
            return FinishAttempt(Result(null, "Video script exited with code ${process.exitValue()}. $detail".trimEnd()))
        }
        if (wait.exit == ScriptExit.UNCHECKED) return FinishAttempt(Result(null, videoWritersUncheckedMessage(file.name)))
        if (wait.output == null || wait.output.bytes == 0L) {
            return FinishAttempt(Result(null, "The video script produced no recording."))
        }
        val message = if (overLimit?.invoke(0L) == true) STORAGE_LIMIT_PASSED_VIDEO_MESSAGE else "Video saved"
        return FinishAttempt(Result(file, message, currentStartEpochMs()), wait.output)
    }

    /** Retries while the output is absent or the lookup cannot answer, with backoff when there is no new activity. */
    private fun keepStoppingWritersAfterStop() {
        if (!sweepRunning.compareAndSet(false, true)) return
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WRITER_SWEEP_WINDOW_SECONDS)
        scheduleWriterSweep(0L, deadline)
    }

    private fun scheduleWriterSweep(delayMs: Long, deadline: Long) {
        writerSweeps.schedule({
            var retryDelay: Long? = null
            try {
                if (System.nanoTime() - deadline < 0L && file.parentFile.isDirectory) {
                    val before = outputState()
                    val answered = before != null && lookForStrays()
                    if (answered) stopScriptProcess(process, knownProcesses())
                    val changed = before != outputState()
                    if (!answered || changed || grewRecently() || knownWriterAlive()) {
                        retryDelay = if (changed) WRITER_SWEEP_INITIAL_INTERVAL_MS
                        else (delayMs * 2L).coerceIn(WRITER_SWEEP_INITIAL_INTERVAL_MS, WRITER_SWEEP_MAX_INTERVAL_MS)
                    }
                }
            } finally {
                val timeLeft = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (retryDelay == null || retryDelay >= timeLeft) sweepRunning.set(false)
                else scheduleWriterSweep(retryDelay, deadline)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private val sweepRunning = AtomicBoolean(false)

    /** Stop known writers immediately and stop any new writer as soon as a lookup finds it. */
    private fun stopAtTheLimit(): FinishAttempt {
        synchronized(strayLock) { cleanedUp = true }
        val forceWindowsJob = windowsJob && process.isAlive
        stopEverything()
        if (forceWindowsJob) {
            // A forced launcher exit doesn't report that the job finished normally. Keep any partial
            // recording in the capture folder without attaching it as a completed video.
            val message = if ((outputState()?.bytes ?: 0L) == 0L) {
                STORAGE_LIMIT_NO_VIDEO_MESSAGE
            } else {
                "The video script was stopped at the storage limit. Check ${file.name} in the capture folder."
            }
            return FinishAttempt(Result(null, message))
        }
        scriptGoneNanos = System.nanoTime()
        val wait = awaitExit(overLimit = null)
        return when {
            wait.exit == ScriptExit.NO_OUTPUT || wait.output?.bytes == 0L -> FinishAttempt(Result(null, STORAGE_LIMIT_NO_VIDEO_MESSAGE))
            wait.exit != ScriptExit.EXITED -> FinishAttempt(Result(null, storageLimitWritersUncheckedMessage(file.name)))
            else -> FinishAttempt(Result(file, STORAGE_LIMIT_VIDEO_MESSAGE, currentStartEpochMs()), wait.output)
        }
    }

    private enum class ScriptExit { EXITED, NO_OUTPUT, TIMED_OUT, OVER_LIMIT, UNCHECKED }

    private data class StopWait(val exit: ScriptExit, val output: OutputState? = null)

    /**
     * Waits up to [SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS] for the script, and every process it started, to exit, asking [overLimit]
     * meanwhile: a child still running after the script exited may still be finishing the file. Once the script has exited, the
     * processes it left that write the video ([writersOfFile]) are waited for too; a look that has no answer is tried again every poll,
     * and until one answers the wait goes on (a writer nobody found is never taken as gone). Once a look answered, a process the script
     * started that does not write the video (a daemon) does not hold the wait. At the deadline the video is still being finished (timed
     * out) when the script, or a writer it left, still runs or the file grew within the last [FINISH_QUIET_MS]: so a writer no look
     * could find, still writing, makes the video unfinished rather than saved. [finish] stops whatever still runs.
     */
    private fun awaitExit(overLimit: ((Long) -> Boolean)?): StopWait {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS)
        sampleDescendants()
        var output = outputState()
        var lastGrowthNanos = System.nanoTime()
        var headroom = 0L
        while (true) {
            val current = outputState()
            val changed = current != output
            if (changed) {
                headroom = maxOf(headroom, (current?.bytes ?: 0L) - (output?.bytes ?: 0L))
                output = current
                lastGrowthNanos = System.nanoTime()
            }
            val scriptAlive = process.isAlive
            val answered = if (scriptAlive) {
                sampleDescendants()
                false
            } else {
                checkWritersAtStop(output, lastGrowthNanos)
            }
            val quiet = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastGrowthNanos) >= FINISH_QUIET_MS
            val stillWriting = scriptAlive || !quiet || knownWriterAlive()
            if (!stillWriting && output == null) return StopWait(ScriptExit.NO_OUTPUT)
            if (!stillWriting && answered) return StopWait(ScriptExit.EXITED, output)
            // Growth is foreseen while something may still write: the script, a writer found, a process it started while the file
            // grows, or anything once the file grew after the script was gone. A quiet file after the script exited waits for a look's
            // answer instead, and is then judged as it is ([finish]), as a finished one is.
            if (shouldForceStop(overLimit, headroom, scriptAlive, quiet, lastGrowthNanos)) {
                return StopWait(ScriptExit.OVER_LIMIT)
            }
            val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMs <= 0L) return StopWait(if (stillWriting) ScriptExit.TIMED_OUT else ScriptExit.UNCHECKED)
            // The script's exit ends the wait at once; after it, what it left is looked at again a poll later (never a busy loop).
            if (scriptAlive) process.waitFor(minOf(leftMs, FINISH_SIZE_POLL_MS), TimeUnit.MILLISECONDS) else Thread.sleep(minOf(leftMs, FINISH_SIZE_POLL_MS))
        }
    }

    private fun shouldForceStop(
        overLimit: ((Long) -> Boolean)?,
        headroom: Long,
        scriptAlive: Boolean,
        quiet: Boolean,
        lastGrowthNanos: Long,
    ): Boolean {
        if (overLimit == null || !mayStillGrow(scriptAlive, quiet, lastGrowthNanos) || !overLimit(headroom)) return false
        // The wrapper may still be relaying the status of a script that finished its final write.
        return !scriptAlive || group?.scriptHasExited() != true
    }

    private fun checkWritersAtStop(output: OutputState?, lastGrowthNanos: Long): Boolean {
        val gone = scriptGoneNanos ?: System.nanoTime().also { scriptGoneNanos = it }
        if (!writersFindable) return true
        val freshSince = if (gone - lastGrowthNanos > 0) gone else lastGrowthNanos
        if (answeredSince(freshSince)) return true
        if (output != null) lookInBackground(stopLookupRunning)
        return false
    }

    /** Whether something may still write the video while Stop waits (see [awaitExit]); the file last grew at [lastGrowthNanos]. */
    private fun mayStillGrow(scriptAlive: Boolean, quiet: Boolean, lastGrowthNanos: Long): Boolean {
        val grewSinceGone = scriptGoneNanos?.let { lastGrowthNanos - it > 0 } == true
        return scriptAlive || strays.any { it.isAlive } || (captureDescendants().isNotEmpty() && !quiet) || grewSinceGone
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
            val launchedAtEpochMs = System.currentTimeMillis()
            // The launcher anchors a private process group through Stop, even when the script has already returned.
            val groupFile = if (ScriptProcessGroup.supported) Files.createTempFile("indagium-video-", ".group").toFile() else null
            val (argv, group) = groupFile?.let { ScriptProcessGroup.wrap(command.argv, it) }
                ?: (command.argv to null)
            val windowsJob = WindowsCaptureJob.supported
            val builder = (if (windowsJob) WindowsCaptureJob.processBuilder(argv) else ProcessBuilder(argv))
                .directory(command.workingDirectory)
                .redirectOutput(if (windowsJob) ProcessBuilder.Redirect.PIPE else ProcessBuilder.Redirect.DISCARD)
            sanitizeAppImageRuntimeForChild(builder.environment())
            builder.environment()["INDAGIUM_VIDEO_START_TIME_FILE"] = firstFrameTimeFile.path
            val process = try {
                builder.start()
            } catch (failure: IOException) {
                groupFile?.delete()
                throw failure
            }
            // The group's id and its leader's start, read while the leader is surely the script.
            group?.let { thread(name = "capture-video-group", isDaemon = true) { it.id(GROUP_ID_WAIT_MS) } }
            return ScriptVideoCapture(process, file, configuration.stopInput, firstFrameTimeFile, launchedAtEpochMs, group, windowsJob)
        }
    }
}
