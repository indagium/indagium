package com.indagium.capture

import java.io.File

private const val DLT_FOLDER = "dlt"
private const val SCRIPTS_FOLDER = "scripts"
private const val MANIFEST_SUFFIX = ".capture.json"
private const val START_TIME_SUFFIX = ".start-time"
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
 * captured right now. A manifest that names a file outside its folder is ignored. Blocking directory and file reads: run it on IO.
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
    return StreamRecordingEntry(recording, manifest, interrupted = manifest.state == StreamCaptureState.RECORDING)
}

/**
 * The files that belong to [entry] besides the recording and its manifest: the receipt timing, the video its manifest names (and
 * the file the video script writes its first-frame time to), and, for a recording that never got its video named, the video the
 * script would have written beside it. Never anything else in the folder.
 */
internal fun streamRecordingSidecars(entry: StreamRecordingEntry): List<File> {
    val recording = entry.recording
    val directory = recording.absoluteFile.parentFile
    val videoNames = buildSet {
        entry.manifest.videoFileName?.takeIf { File(it).name == it }?.let(::add)
        VIDEO_CONTAINER_EXTENSIONS.forEach { add("${recording.nameWithoutExtension}-video.$it") }
    }
    return buildList {
        add(ScriptLogReceiptTiming.fileFor(recording))
        entry.manifest.lineTimingFileName?.takeIf { File(it).name == it }?.let { add(File(directory, it)) }
        videoNames.forEach { name ->
            add(File(directory, name))
            add(File(directory, name + START_TIME_SUFFIX))
        }
    }.distinct()
}

/**
 * Deletes the recording, its manifest and its sidecars ([streamRecordingSidecars]). The sidecars go first and the manifest last,
 * so a recording that could not be deleted stays listed and can be discarded again. True when the recording and the manifest are
 * both gone. Blocking: run it on IO.
 */
fun discardStreamRecording(entry: StreamRecordingEntry): Boolean {
    streamRecordingSidecars(entry).forEach { it.delete() }
    val recordingGone = !entry.recording.exists() || entry.recording.delete()
    if (!recordingGone) return false
    val manifest = StreamCaptureManifest.fileFor(entry.recording)
    return !manifest.exists() || manifest.delete()
}
