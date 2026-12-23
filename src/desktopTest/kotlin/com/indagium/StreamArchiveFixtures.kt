package com.indagium

import com.indagium.capture.CAPTURE_DESCRIPTOR_NAME
import com.indagium.capture.CAPTURE_STREAM_ARCHIVE_VERSION
import com.indagium.capture.CaptureArchiveAsset
import com.indagium.capture.CaptureArchiveDescriptor
import com.indagium.capture.CaptureArchiveDevice
import com.indagium.capture.CaptureArchiveKind
import com.indagium.capture.CaptureArchiveStreamSource
import com.indagium.capture.CaptureRange
import com.indagium.capture.toJson
import com.indagium.codec.annotationsToken
import com.indagium.model.Annotations
import com.indagium.model.LogFormatProfile
import com.indagium.utils.dltTcpStorageHeader
import com.indagium.utils.logFormatProfileJson
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val STREAM_FIXTURE_LOG_ASSET_PREFIX = "logs/"
internal const val STREAM_FIXTURE_PROFILE_ASSET = "profile.json"
internal const val STREAM_FIXTURE_TIMING_ASSET = "timing/lines.bin"
internal const val STREAM_FIXTURE_NOTES_ASSET = "notes.ann"
internal const val STREAM_FIXTURE_VIDEO_ASSET = "video/screen.mkv"
private const val FIXTURE_SESSION_STARTED_MS = 1_700_000_000_000L

/**
 * Writes a v6 "stream" capture folder by hand: `capture.indagium.json`, `logs/<logName>`, `profile.json` and, when given,
 * `timing/lines.bin`, `video/screen.mkv` (from a test resource) and `notes.ann`, with correct sha256s through
 * [CaptureArchiveDescriptor.toJson]. [profileText] defaults to the profile's own JSON; a test passes broken text to check
 * the reader. [transform] edits the descriptor before it is written.
 */
@Suppress("LongParameterList")
internal fun writeStreamArchiveFolder(
    folder: File,
    logName: String,
    log: ByteArray,
    profile: LogFormatProfile,
    source: CaptureArchiveStreamSource,
    lineTiming: ByteArray? = null,
    video: ByteArray? = null,
    videoStartEpochMs: Long? = null,
    notes: Annotations? = null,
    logStartEpochMs: Long? = null,
    logEndEpochMs: Long? = null,
    recordCount: Int? = null,
    profileText: String = logFormatProfileJson(profile),
    transform: (CaptureArchiveDescriptor) -> CaptureArchiveDescriptor = { it },
): File {
    folder.mkdirs()

    fun stage(path: String, bytes: ByteArray): CaptureArchiveAsset {
        val target = File(folder, path)
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return CaptureArchiveAsset(path, bytes.size.toLong(), sha256Hex(bytes))
    }
    val logAsset = stage("$STREAM_FIXTURE_LOG_ASSET_PREFIX$logName", log)
    val profileAsset = stage(STREAM_FIXTURE_PROFILE_ASSET, profileText.toByteArray(Charsets.UTF_8))
    val timingAsset = lineTiming?.let { stage(STREAM_FIXTURE_TIMING_ASSET, it) }
    val videoAsset = video?.let { stage(STREAM_FIXTURE_VIDEO_ASSET, it) }
    val notesAsset = notes?.let { stage(STREAM_FIXTURE_NOTES_ASSET, it.annotationsToken().toByteArray(Charsets.UTF_8)) }
    val descriptor = CaptureArchiveDescriptor(
        formatVersion = CAPTURE_STREAM_ARCHIVE_VERSION,
        app = "Indagium test",
        sessionId = "stream-fixture",
        device = CaptureArchiveDevice(source.endpoint ?: source.title, "device", source.title, false),
        sessionStartedEpochMs = FIXTURE_SESSION_STARTED_MS,
        exportedEpochMs = FIXTURE_SESSION_STARTED_MS,
        range = CaptureRange.ALL,
        manualOffsetMs = 0L,
        interruptions = emptyList(),
        log = logAsset,
        logStartMs = 0L,
        logEndMs = 0L,
        mapping = null,
        video = videoAsset,
        videoStartMs = null,
        videoEndMs = null,
        screenshots = emptyList(),
        notes = notesAsset,
        markers = emptyList(),
        kind = CaptureArchiveKind.STREAM,
        logProfile = profileAsset,
        lineTiming = timingAsset,
        streamSource = source,
        videoStartEpochMs = videoStartEpochMs,
        recordCount = recordCount,
        logStartEpochMs = logStartEpochMs,
        logEndEpochMs = logEndEpochMs,
    ).let(transform)
    File(folder, CAPTURE_DESCRIPTOR_NAME).writeText(descriptor.toJson(), Charsets.UTF_8)
    return folder
}

/** The `.line-timing` bytes for `(line, receiveEpochMs)` pairs: lines strictly ascending, times never decreasing. */
internal fun streamLineTimingBytes(vararg lineAndEpochMs: Pair<Long, Long>): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        lineAndEpochMs.forEach { (line, epochMs) ->
            out.writeLong(line)
            out.writeLong(epochMs)
        }
    }
    return bytes.toByteArray()
}

/** A plain DEFLATE ZIP of every file under [folder], entry names relative to it with `/` separators. */
internal fun zipOf(folder: File, target: File = File(folder.parentFile, "${folder.name}.zip")): File {
    ZipOutputStream(target.outputStream().buffered()).use { zip ->
        folder.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(folder).path }.forEach { file ->
            zip.putNextEntry(ZipEntry(file.relativeTo(folder).path.replace(File.separatorChar, '/')))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }
    return target
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** A DLT recording as the TCP receiver writes it: a storage header carrying the receive time, then the frame, per message. */
internal fun streamDltBytes(base: Instant, vararg offsetMsAndMessage: Pair<Long, String>): ByteArray {
    val bytes = ByteArrayOutputStream()
    offsetMsAndMessage.forEach { (offsetMs, message) ->
        bytes.write(dltTcpStorageHeader(base.plusMillis(offsetMs), "ECU1"))
        bytes.write(dltTestFrame(message))
    }
    return bytes.toByteArray()
}
