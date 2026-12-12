package com.indagium.capture

import java.io.File

private const val DLT_FOLDER = "dlt"
private const val SCRIPTS_FOLDER = "scripts"
private const val MANIFEST_SUFFIX = ".capture.json"
private const val START_TIME_SUFFIX = ".start-time"
private const val LEASE_SUFFIX = ".lock"
private const val USE_LEASE_SUFFIX = ".in-use"
private val VIDEO_CONTAINER_EXTENSIONS = CaptureVideoContainer.entries.map { it.extension }

/**
 * A DLT or script recording kept on disk with its manifest: what the launcher lists under "Unfinished sessions" and offers to open,
 * save or discard. [interrupted] is a recording whose manifest still says it was being recorded although no capture writes it.
 */
data class StreamRecordingEntry(
    val recording: File,
    val manifest: StreamCaptureManifest,
    val interrupted: Boolean,
) {
    /** The id the entry is selected and reported under; the recording's absolute path. */
    val id: String get() = recording.absolutePath
}

/**
 * Every valid manifest under `<sessionsRoot>/dlt` and `<sessionsRoot>/scripts` whose recording file exists, newest first. A STOPPED
 * recording is listed as it is; one still marked RECORDING is listed as interrupted, except [activeRecording], the file being
 * captured right now, and a recording whose lease ([streamRecordingLeaseFile]) another app process holds: it is being recorded there.
 * A manifest that names a file outside its folder is ignored. Blocking directory and file reads: run it on IO.
 */
fun scanStreamRecordings(sessionsRoot: File, activeRecording: File?): List<StreamRecordingEntry> {
    val active = activeRecording?.absoluteFile
    return listOf(DLT_FOLDER, SCRIPTS_FOLDER).flatMap { folder ->
        val directory = File(sessionsRoot, folder)
        directory.listFiles { file -> file.isFile && file.name.endsWith(MANIFEST_SUFFIX) }.orEmpty().mapNotNull { entryOf(it, directory, active) }
    }.sortedWith(compareByDescending<StreamRecordingEntry> { it.manifest.startedEpochMs }.thenBy { it.id })
}

private fun entryOf(manifestFile: File, directory: File, active: File?): StreamRecordingEntry? {
    val manifest = StreamCaptureManifest.read(manifestFile) ?: return null
    if (File(manifest.recordingFileName).name != manifest.recordingFileName) return null
    val recording = File(directory, manifest.recordingFileName).absoluteFile
    // The manifest must be the one that sits beside this recording, not a copy that points at another file.
    if (!recording.isFile || StreamCaptureManifest.fileFor(recording).name != manifestFile.name) return null
    if (recording == active) return null
    val recordingState = manifest.state == StreamCaptureState.RECORDING
    if (recordingState && streamRecordingLeaseHeld(recording)) return null
    return StreamRecordingEntry(recording, manifest, interrupted = recordingState)
}

/**
 * The lease file of a DLT or script [recording]: `.<name>.lock` beside it. The capture that writes the recording holds an OS lock on it
 * from before the manifest first says RECORDING until the manifest says STOPPED (see [CaptureRecordingLease.createForFile]), so another
 * app process sharing the folder can tell a live recording from one a crash left behind.
 */
internal fun streamRecordingLeaseFile(recording: File): File {
    val absolute = recording.absoluteFile
    return File(absolute.parentFile, ".${absolute.name}$LEASE_SUFFIX")
}

/** True when another capture (in this process or another) holds [recording]'s lease: it is being recorded right now. Never waits. */
internal fun streamRecordingLeaseHeld(recording: File): Boolean =
    when (val attempt = CaptureRecordingLease.tryTakeOverFile(streamRecordingLeaseFile(recording))) {
        CaptureRecordingLease.Attempt.Held -> true
        is CaptureRecordingLease.Attempt.Acquired -> false.also { attempt.lease.close() }
        CaptureRecordingLease.Attempt.Absent, CaptureRecordingLease.Attempt.Unavailable -> false
    }

internal const val STREAM_RECORDING_LEASE_HELD_MESSAGE = "This recording is still being written. Save it after the capture stops."

internal const val STREAM_RECORDING_IN_USE_MESSAGE = "Another Indagium window is saving or discarding this recording. Try again after it ends."

/**
 * The file a save or a discard of a stopped DLT or script [recording] locks while it uses the recording's files: `.<name>.in-use` beside
 * it, there only while one runs. Apart from the recording lease ([streamRecordingLeaseFile]), which says the recording is being written
 * and which the exporter refuses while anyone holds it.
 */
internal fun streamRecordingUseLeaseFile(recording: File): File {
    val absolute = recording.absoluteFile
    return File(absolute.parentFile, ".${absolute.name}$USE_LEASE_SUFFIX")
}

/**
 * Runs [block] while this process alone uses [recording]'s files for a save or a discard, across app processes sharing the capture
 * folder: [busy] when another process does (its OS lock on [streamRecordingUseLeaseFile] is held). Never waits. Without file locks
 * (or when the lock file cannot be made) [block] runs unprotected, as a recording without a lease is discarded. Within one process
 * saves and discards of one recording are already one at a time (`StreamCaptureSaves`), so a lock this process holds is never asked
 * for again here.
 */
internal fun <T> useStreamRecording(recording: File, busy: () -> T, block: () -> T): T {
    val file = streamRecordingUseLeaseFile(recording)
    val lease = CaptureRecordingLease.createForFile(file) ?: when (val attempt = CaptureRecordingLease.tryTakeOverFile(file)) {
        CaptureRecordingLease.Attempt.Held -> return busy()
        is CaptureRecordingLease.Attempt.Acquired -> attempt.lease
        CaptureRecordingLease.Attempt.Absent, CaptureRecordingLease.Attempt.Unavailable -> return block()
    }
    return try {
        block()
    } finally {
        lease.closeDeletingFile()
    }
}

private const val LEASE_POLL_MS = 100L

/**
 * Waits up to [waitMs] for the capture writing [recording] (in this process or another) to finish its files: its lease is held until
 * the video is finalized and the manifest says STOPPED, so a copy taken before then can hold a half-written video. False when the
 * lease is still held at the end. Blocking and interruptible: call on IO.
 */
internal fun awaitStreamRecordingFinished(recording: File, waitMs: Long): Boolean {
    val deadline = System.nanoTime() + waitMs * NANOS_PER_MILLI
    while (streamRecordingLeaseHeld(recording)) {
        if (System.nanoTime() - deadline >= 0) return false
        Thread.sleep(LEASE_POLL_MS)
    }
    return true
}

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * Sidecar paths generated for [entry]'s recording: receipt timing, possible video outputs, and their first-frame time files.
 * The same paths cover interrupted captures whose manifest never recorded the video.
 */
internal fun streamRecordingSidecars(entry: StreamRecordingEntry): List<File> {
    val recording = entry.recording
    val directory = recording.absoluteFile.parentFile
    return buildList {
        add(ScriptLogReceiptTiming.fileFor(recording))
        for (extension in VIDEO_CONTAINER_EXTENSIONS) {
            val name = "${recording.nameWithoutExtension}-video.$extension"
            add(File(directory, name))
            add(File(directory, name + START_TIME_SUFFIX))
        }
    }
}

/**
 * Deletes the recording, its manifest and its sidecars ([streamRecordingSidecars]). The sidecars go first and the manifest last,
 * so a recording whose files could not all be deleted (a sidecar included) stays listed and can be discarded again. True when
 * the recording and the manifest are both gone; false, with nothing deleted, when another capture (another app process) holds
 * the recording's lease (it is being recorded) or is saving it ([useStreamRecording]). The lease is held while deleting, so no
 * capture can take the recording back meanwhile. Blocking: run it on IO.
 */
fun discardStreamRecording(entry: StreamRecordingEntry): Boolean = discardUnlessLive(entry) == StreamRecordingDiscard.DELETED

/** What [discardUnlessLive] did. */
internal enum class StreamRecordingDiscard { DELETED, LIVE, IN_USE, NOT_DELETED }

/**
 * [discardStreamRecording], telling a recording that is live elsewhere or that another app process is saving (both left untouched)
 * from one whose files could not all go.
 */
internal fun discardUnlessLive(entry: StreamRecordingEntry): StreamRecordingDiscard =
    useStreamRecording(entry.recording, busy = { StreamRecordingDiscard.IN_USE }) { discardUnlessRecorded(entry) }

private fun discardUnlessRecorded(entry: StreamRecordingEntry): StreamRecordingDiscard {
    val leaseFile = streamRecordingLeaseFile(entry.recording)
    return when (val attempt = CaptureRecordingLease.tryTakeOverFile(leaseFile)) {
        CaptureRecordingLease.Attempt.Held -> StreamRecordingDiscard.LIVE
        is CaptureRecordingLease.Attempt.Acquired -> attempt.lease.let { lease ->
            try {
                deleteRecordingFiles(entry)
            } finally {
                lease.closeDeletingFile()
            }
        }
        // No lease (an older build's recording) or one that cannot be tested (no file locks): discarded as before.
        CaptureRecordingLease.Attempt.Absent, CaptureRecordingLease.Attempt.Unavailable -> deleteRecordingFiles(entry).also { leaseFile.delete() }
    }
}

private fun deleteRecordingFiles(entry: StreamRecordingEntry): StreamRecordingDiscard {
    // A sidecar that stays (a video another program still has open on Windows, a read-only file) keeps the recording and its manifest,
    // so the launcher still lists it and Discard can be tried again; deleting them would leave that file behind with nothing to find it.
    val sidecarsLeft = streamRecordingSidecars(entry).count { it.exists() && !it.delete() && it.exists() }
    if (sidecarsLeft > 0) return StreamRecordingDiscard.NOT_DELETED
    val recordingGone = !entry.recording.exists() || entry.recording.delete()
    if (!recordingGone) return StreamRecordingDiscard.NOT_DELETED
    val manifest = StreamCaptureManifest.fileFor(entry.recording)
    return if (!manifest.exists() || manifest.delete()) StreamRecordingDiscard.DELETED else StreamRecordingDiscard.NOT_DELETED
}
