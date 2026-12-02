package com.indagium.ui

import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.utils.logFormatProfileJson
import java.io.File

internal const val FIXTURE_STARTED_EPOCH_MS = 1_700_000_000_000L
internal const val FIXTURE_DURATION_MS = 90_000L

/**
 * A recording named [name] under `<root>/<folder>` with a hand-written manifest beside it, for tests of what the launcher lists and
 * what the strip shows. [folder] is `dlt` or `scripts`, like the capture's own folders. Returns the recording.
 */
@Suppress("LongParameterList")
internal fun seedStreamRecording(
    root: File,
    folder: String,
    name: String,
    bytes: ByteArray,
    kind: StreamCaptureKind,
    title: String,
    profileId: String,
    endpoint: String? = null,
    state: StreamCaptureState = StreamCaptureState.STOPPED,
    startedEpochMs: Long = FIXTURE_STARTED_EPOCH_MS,
    videoFileName: String? = null,
    videoStartEpochMs: Long? = null,
    lineTimingFileName: String? = null,
): File {
    val recording = File(root, "$folder/$name").apply {
        parentFile.mkdirs()
        writeBytes(bytes)
    }
    val profile = BUILTIN_LOG_FORMAT_PROFILES.first { it.id == profileId }
    StreamCaptureManifest(
        kind = kind, title = title, endpoint = endpoint, profileJson = logFormatProfileJson(profile),
        recordingFileName = name, startedEpochMs = startedEpochMs,
        endedEpochMs = if (state == StreamCaptureState.STOPPED) startedEpochMs + FIXTURE_DURATION_MS else null,
        state = state, videoFileName = videoFileName, videoStartEpochMs = videoStartEpochMs, lineTimingFileName = lineTimingFileName,
    ).write(StreamCaptureManifest.fileFor(recording))
    return recording
}
