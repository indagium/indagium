package com.indagium.capture

import java.io.File
import java.nio.file.Files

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
 * captured right now, and a recording whose lease ([streamRecordingLeaseFile]) is held or cannot be checked.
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
    if (recordingState && streamRecordingLeaseFailure(recording) != null) return null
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

/**
 * Whether the recorder's lease is held or inaccessible. A lock file that a crash left in a folder this user cannot write to cannot be
 * opened there, and nothing needs it: the recording can only be read and copied. Never waits.
 */
private fun streamRecordingLeaseFailure(recording: File): StreamRecordingLockFailure? =
    when (val attempt = CaptureRecordingLease.tryTakeOverFile(streamRecordingLeaseFile(recording))) {
        CaptureRecordingLease.Attempt.Held -> StreamRecordingLockFailure.HELD
        CaptureRecordingLease.Attempt.Unavailable -> StreamRecordingLockFailure.UNAVAILABLE.takeUnless { inReadOnlyFolder(recording) }
        is CaptureRecordingLease.Attempt.Acquired -> null.also { attempt.lease.close() }
        CaptureRecordingLease.Attempt.Absent -> null
    }

internal const val STREAM_RECORDING_LEASE_HELD_MESSAGE = "This recording is still being written. Save it after the capture stops."

internal fun streamRecordingLeaseError(recording: File): String? = when (val failure = streamRecordingLeaseFailure(recording)) {
    StreamRecordingLockFailure.HELD -> STREAM_RECORDING_LEASE_HELD_MESSAGE
    StreamRecordingLockFailure.UNAVAILABLE -> failure.message
    null -> null
}

internal enum class StreamRecordingLockFailure(val message: String) {
    HELD("Another operation is using this recording. Try again when it finishes."),
    UNAVAILABLE("Could not lock the recording. Check access to the recording folder and its lock file."),
}

/**
 * The stable file a save or discard locks while using [recording]'s files. It stays in place as long as the recording does, so a process
 * that has opened it always locks the same inode, and goes with the recording. The separate recording lease
 * ([streamRecordingLeaseFile]) tracks the recorder's own lifetime.
 */
internal fun streamRecordingUseLeaseFile(recording: File): File {
    val absolute = recording.absoluteFile
    return File(absolute.parentFile, ".${absolute.name}$USE_LEASE_SUFFIX")
}

/**
 * Runs [block] while this process alone uses [recording]'s files for a save or a discard, across app processes sharing the capture
 * folder. Calls [onFailure] if the lock cannot be acquired. On a volume without file locks only this process is kept out: recording works
 * there, so saving must too. In a folder this user cannot write to, [block] runs without the lock: the recording can be read and copied
 * there, but not deleted. Never waits.
 */
internal fun <T> useStreamRecording(recording: File, onFailure: (StreamRecordingLockFailure) -> T, block: () -> T): T =
    when (val attempt = CaptureRecordingLease.tryCreateForFile(streamRecordingUseLeaseFile(recording))) {
        is CaptureRecordingLease.Attempt.Acquired -> try {
            block()
        } finally {
            // Gone with a discarded recording: whoever still waits for the lock on the deleted file finds nothing to save or discard.
            if (recording.exists()) attempt.lease.close() else attempt.lease.closeDeletingFile()
        }
        CaptureRecordingLease.Attempt.Held -> onFailure(StreamRecordingLockFailure.HELD)
        CaptureRecordingLease.Attempt.Absent, CaptureRecordingLease.Attempt.Unavailable ->
            if (inReadOnlyFolder(recording)) block() else onFailure(StreamRecordingLockFailure.UNAVAILABLE)
    }

private fun inReadOnlyFolder(recording: File): Boolean =
    recording.absoluteFile.parentFile.toPath().let { Files.isDirectory(it) && !Files.isWritable(it) }

private const val LEASE_POLL_MS = 100L

/**
 * Waits up to [waitMs] for the capture writing [recording] (in this process or another) to finish its files: its lease is held until
 * the video is finalized and the manifest says STOPPED, so a copy taken before then can hold a half-written video. False when the
 * lease is still held at the end. Throws when the lease cannot be checked. Blocking and interruptible: call on IO.
 */
internal fun awaitStreamRecordingFinished(recording: File, waitMs: Long): Boolean {
    val deadline = System.nanoTime() + waitMs * NANOS_PER_MILLI
    while (true) {
        when (val failure = streamRecordingLeaseFailure(recording)) {
            null -> return true
            StreamRecordingLockFailure.UNAVAILABLE -> error(failure.message)
            StreamRecordingLockFailure.HELD -> {
                if (System.nanoTime() - deadline >= 0) return false
                Thread.sleep(LEASE_POLL_MS)
            }
        }
    }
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
 * the recording's lease or either lock cannot be acquired, or when the manifest says RECORDING on a volume without file locks, where
 * nothing tells a live recording from an interrupted one. An acquired lease is held while deleting. Blocking: run it on IO.
 */
fun discardStreamRecording(entry: StreamRecordingEntry): Boolean = discardUnlessLive(entry) == StreamRecordingDiscard.DELETED

/** What [discardUnlessLive] did. */
internal enum class StreamRecordingDiscard { DELETED, LIVE, IN_USE, LOCK_UNAVAILABLE, NOT_DELETED }

/**
 * [discardStreamRecording], distinguishing recordings that are live, in use or cannot be locked from incomplete deletion.
 */
internal fun discardUnlessLive(entry: StreamRecordingEntry): StreamRecordingDiscard =
    useStreamRecording(entry.recording, onFailure = { failure ->
        when (failure) {
            StreamRecordingLockFailure.HELD -> StreamRecordingDiscard.IN_USE
            StreamRecordingLockFailure.UNAVAILABLE -> StreamRecordingDiscard.LOCK_UNAVAILABLE
        }
    }) { discardUnlessRecorded(entry) }

private fun discardUnlessRecorded(entry: StreamRecordingEntry): StreamRecordingDiscard {
    val leaseFile = streamRecordingLeaseFile(entry.recording)
    return when (val attempt = CaptureRecordingLease.tryTakeOverFile(leaseFile)) {
        CaptureRecordingLease.Attempt.Held -> StreamRecordingDiscard.LIVE
        is CaptureRecordingLease.Attempt.Acquired -> attempt.lease.let { lease ->
            if (lease.thisProcessOnly && StreamCaptureManifest.read(StreamCaptureManifest.fileFor(entry.recording))?.state != StreamCaptureState.STOPPED) {
                lease.close()
                return StreamRecordingDiscard.LOCK_UNAVAILABLE
            }
            try {
                deleteRecordingFiles(entry)
            } finally {
                lease.closeDeletingFile()
            }
        }
        // Older builds and finished recordings may have no recorder lease.
        CaptureRecordingLease.Attempt.Absent -> deleteRecordingFiles(entry)
        CaptureRecordingLease.Attempt.Unavailable -> StreamRecordingDiscard.LOCK_UNAVAILABLE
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
