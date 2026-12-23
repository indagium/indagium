package com.indagium.capture

import com.indagium.codec.annotationsFromToken
import com.indagium.model.LogFormatProfile
import com.indagium.utils.logFormatProfileFromJson
import com.indagium.utils.validateLogFormatProfile
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/*
 * The v6 "stream" kind of the capture archive (DLT TCP and script recordings): descriptor keys, parsing, validation and
 * the reader's validation. The Logcat kinds (v1-v5) never reach any of this, so their descriptors and opens are unchanged.
 */

private const val STREAM_KIND_NAME = "stream"
private const val LOGCAT_KIND_NAME = "logcat"
private const val SOURCE_TYPE_DLT_TCP = "dlt-tcp"
private const val SOURCE_TYPE_SCRIPT = "script"
private const val INVALID_PROFILE_MESSAGE = "The capture's log format profile is invalid"

/** The v6 stream keys; a Logcat descriptor never gets them, so its JSON stays exactly as it was. */
internal fun JsonObjectBuilder.putStreamFields(descriptor: CaptureArchiveDescriptor) {
    put("kind", STREAM_KIND_NAME)
    nullableString("logProfile", descriptor.logProfile?.path)
    nullableString("lineTiming", descriptor.lineTiming?.path)
    val source = descriptor.streamSource
    if (source == null) {
        put("source", JsonNull)
    } else {
        put("source", buildJsonObject {
            put("type", source.type.archiveName())
            put("title", source.title)
            source.endpoint?.let { put("endpoint", it) }
        })
    }
    nullableLong("videoStartEpochMs", descriptor.videoStartEpochMs)
    nullableLong("recordCount", descriptor.recordCount?.toLong())
    nullableLong("logStartEpochMs", descriptor.logStartEpochMs)
    nullableLong("logEndEpochMs", descriptor.logEndEpochMs)
    descriptor.streamCaptureEndedEpochMs?.let { put("streamCaptureEndedEpochMs", it) }
    descriptor.firstLogOutputEpochMs?.let { put("firstLogOutputEpochMs", it) }
}

private fun StreamCaptureKind.archiveName(): String = when (this) {
    StreamCaptureKind.DLT_TCP -> SOURCE_TYPE_DLT_TCP
    StreamCaptureKind.SCRIPT -> SOURCE_TYPE_SCRIPT
}

/** Reads the v6 `kind` and, for a stream archive, its profile, timing, source and coverage keys. */
internal fun CaptureArchiveDescriptor.withStreamFields(root: JsonObject): CaptureArchiveDescriptor {
    val sha256 = root["sha256"] as? JsonObject ?: JsonObject(emptyMap())

    fun assetFor(path: String) = CaptureArchiveAsset(
        path = path,
        sizeBytes = -1L,
        sha256 = sha256.string(path) ?: error("Capture descriptor is missing a sha256 entry for $path"),
    )
    val kindName = root.string("kind")
    val kind = when (kindName) {
        null, LOGCAT_KIND_NAME -> CaptureArchiveKind.LOGCAT
        STREAM_KIND_NAME -> CaptureArchiveKind.STREAM
        else -> error("Unsupported capture archive kind: $kindName")
    }
    if (kind == CaptureArchiveKind.LOGCAT) return this
    return copy(
        kind = kind,
        logProfile = root.string("logProfile")?.let(::assetFor),
        lineTiming = root.string("lineTiming")?.let(::assetFor),
        streamSource = (root["source"] as? JsonObject)?.toStreamSource(),
        videoStartEpochMs = root.nullableLong("videoStartEpochMs"),
        recordCount = root.nullableLong("recordCount")?.let { count ->
            require(count in 0..Int.MAX_VALUE) { "Capture record count is invalid" }
            count.toInt()
        },
        logStartEpochMs = root.nullableLong("logStartEpochMs"),
        logEndEpochMs = root.nullableLong("logEndEpochMs"),
        streamCaptureEndedEpochMs = root.nullableLong("streamCaptureEndedEpochMs"),
        firstLogOutputEpochMs = root.nullableLong("firstLogOutputEpochMs"),
    )
}

private fun JsonObject.toStreamSource(): CaptureArchiveStreamSource {
    val type = when (val name = requiredString("type")) {
        SOURCE_TYPE_DLT_TCP -> StreamCaptureKind.DLT_TCP
        SOURCE_TYPE_SCRIPT -> StreamCaptureKind.SCRIPT
        else -> error("Unsupported capture source type: $name")
    }
    return CaptureArchiveStreamSource(type = type, title = requiredString("title"), endpoint = string("endpoint"))
}

/**
 * The kind/version pairing and, for a stream archive, the keys only it carries. Logcat archives are v1-v5 and
 * carry none of the stream keys; a stream archive is exactly v6 and none of the Logcat timing assets.
 */
internal fun validateArchiveKind(descriptor: CaptureArchiveDescriptor) {
    if (descriptor.kind == CaptureArchiveKind.LOGCAT) {
        require(descriptor.formatVersion <= CAPTURE_LOGCAT_ARCHIVE_VERSION) {
            "Capture archive v${descriptor.formatVersion} must be a stream archive"
        }
        return
    }
    require(descriptor.formatVersion == CAPTURE_STREAM_ARCHIVE_VERSION) {
        "Stream capture archives must be version $CAPTURE_STREAM_ARCHIVE_VERSION"
    }
    require(descriptor.logProfile != null) { "Stream capture archive is missing its log profile" }
    val source = descriptor.streamSource ?: error("Stream capture archive is missing its source")
    require(source.endpoint == null || source.type == StreamCaptureKind.DLT_TCP) { "Only a DLT capture has an endpoint" }
    require(descriptor.mapping == null && descriptor.timeline == null && descriptor.blocks == null && descriptor.sparseSync == null) {
        "Stream capture archive cannot contain Logcat timing assets"
    }
    require(descriptor.syncAnchor == null) { "Stream capture archive cannot contain a sync anchor" }
    require(descriptor.video != null || descriptor.videoStartEpochMs == null) { "Stream capture archive has a video start but no video" }
    require((descriptor.recordCount ?: 0) >= 0) { "Stream capture archive has an invalid record count" }
    val start = descriptor.logStartEpochMs
    val end = descriptor.logEndEpochMs
    require(start == null || end == null || end >= start) { "Stream capture coverage is invalid" }
    val captureEnd = descriptor.streamCaptureEndedEpochMs
    require(captureEnd == null || captureEnd >= descriptor.sessionStartedEpochMs) { "Stream capture window is invalid" }
}

/**
 * Validation of a v6 stream archive. Unlike a Logcat archive its log may be binary DLT, so nothing here counts lines, builds a
 * timeline or checks a sync anchor: the checks are the pinned profile, the optional line-timing clock and the notes.
 */
internal fun validateImportedStream(root: File, descriptor: CaptureArchiveDescriptor, source: File): ImportedCapture {
    val profile = readStreamProfile(root, descriptor)
    val lineTiming = descriptor.lineTiming?.let { asset ->
        ScriptLogReceiptTiming.read(resolveSafe(root, asset.path)) ?: throw CaptureArchiveException("The capture's line timing is unreadable")
    }
    // Same leniency as a Logcat archive: a corrupt notes.ann degrades to "no notes".
    val notes = descriptor.notes?.let { asset ->
        runCatching { resolveSafe(root, asset.path).readText(Charsets.UTF_8).annotationsFromToken() }.getOrNull()
    }
    return ImportedCapture(
        logFile = resolveSafe(root, descriptor.log.path),
        videoFile = descriptor.video?.let { resolveSafe(root, it.path) },
        timeline = null,
        descriptor = descriptor,
        source = source,
        notes = notes,
        screenshotFiles = descriptor.screenshots.map { resolveSafe(root, it.path) },
        root = root,
        logProfile = profile,
        lineTiming = lineTiming,
    )
}

/** `profile.json` decoded and validated; anything unreadable, undecodable or invalid is one [CaptureArchiveException]. */
private fun readStreamProfile(root: File, descriptor: CaptureArchiveDescriptor): LogFormatProfile {
    val asset = descriptor.logProfile
    val profile = if (asset == null) null else try {
        val file = resolveSafe(root, asset.path)
        require(file.length() <= MAX_PROFILE_BYTES) { "Profile exceeds its size limit" }
        logFormatProfileFromJson(file.readText(Charsets.UTF_8))?.also(::validateLogFormatProfile)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
    return profile ?: throw CaptureArchiveException(INVALID_PROFILE_MESSAGE)
}
