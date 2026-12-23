package com.indagium.capture

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.format.DateTimeFormatter

// The capture.indagium.json descriptor: writing it, reading it and validating what was read.

/** The oldest descriptor version this build reads: the sparse Logcat layout. */
private const val OLDEST_READABLE_ARCHIVE_VERSION = 5

/**
 * A flat shape: a `sessionId`/`app`/`device`/`range`/`interruptions` header, one object per asset carrying its
 * archive-relative `file` name plus the timing that asset needs (`log`/`video`), `notes` as a bare path string (or
 * null), `markers` as `{"note", "rows":[first,last]}`, `screenshots` as bare path strings, and one `sha256` map keyed
 * by path. `sync` and `timeline` are always null, and stay in place because older releases read these descriptors.
 */
internal fun CaptureArchiveDescriptor.toJson(): String = buildJsonObject {
    put("format", "indagium-capture")
    put("version", formatVersion)
    put("app", app)
    put("sessionId", sessionId)
    put("device", buildJsonObject {
        put("model", device.model)
        put("serial", device.serial)
        put("state", device.state)
        put("emulator", device.emulator)
    })
    put("startedAt", isoInstant(sessionStartedEpochMs))
    put("exportedAt", isoInstant(exportedEpochMs))
    put("range", range.name)
    put("log", buildJsonObject {
        put("file", log.path)
        put("startMs", logStartMs)
        put("endMs", logEndMs)
    })
    if (video != null) {
        put("video", buildJsonObject {
            put("file", video.path)
            nullableLong("startMs", videoStartMs)
            nullableLong("endMs", videoEndMs)
        })
    } else {
        put("video", JsonNull)
    }
    put("sync", JsonNull)
    put("offsetMs", manualOffsetMs)
    if (notes != null) put("notes", notes.path) else put("notes", JsonNull)
    put(
        "markers",
        buildJsonArray {
            markers.forEach { marker ->
                add(
                    buildJsonObject {
                        put("note", marker.noteBlockId)
                        put("rows", buildJsonArray { add(marker.firstOrdinal); add(marker.lastOrdinal) })
                    },
                )
            }
        },
    )
    put("screenshots", buildJsonArray { screenshots.forEach { add(it.path) } })
    put("interruptions", buildJsonArray { interruptions.forEach { add(it) } })
    put("timeline", JsonNull)
    nullableString("blocks", blocks?.path)
    nullableString("syncMetadata", sparseSync?.path)
    put("timelineBaseMs", timelineBaseElapsedMs)
    put("timelineDurationMs", timelineDurationMs)
    put("availabilityFramesRendered", availabilityFramesRendered)
    if (showUnavailableFrames == null) put("showUnavailableFrames", JsonNull)
    else put("showUnavailableFrames", showUnavailableFrames)
    put("availability", buildJsonArray {
        availabilityIntervals.forEach { interval ->
            add(buildJsonObject {
                put("startMs", interval.startElapsedMs)
                nullableLong("endMs", interval.endElapsedMs)
                nullableString("bootIdBefore", interval.bootIdBefore)
                nullableString("bootIdAfter", interval.bootIdAfter)
                if (interval.rebootConfirmed == null) put("rebootConfirmed", JsonNull)
                else put("rebootConfirmed", interval.rebootConfirmed)
            })
        }
    })
    if (kind == CaptureArchiveKind.STREAM) putStreamFields(this@toJson)
    put("sha256", buildJsonObject { assets().forEach { put(it.path, it.sha256) } })
}.toString()

internal fun kotlinx.serialization.json.JsonObjectBuilder.nullableLong(name: String, value: Long?) {
    if (value == null) put(name, JsonNull) else put(name, value)
}

internal fun kotlinx.serialization.json.JsonObjectBuilder.nullableString(name: String, value: String?) {
    if (value == null) put(name, JsonNull) else put(name, value)
}

private fun isoInstant(epochMs: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs))

private fun parseIsoInstant(text: String): Long = Instant.parse(text).toEpochMilli()

/** Top-level entry: checks the descriptor's version, reads it and validates what was read. */
@Suppress("TooGenericExceptionCaught")
internal fun parseDescriptor(raw: String): CaptureArchiveDescriptor {
    try {
        val root = Json.parseToJsonElement(raw).jsonObject
        require(root.string("format") == "indagium-capture") { "Not an Indagium capture descriptor" }
        // The first two versions named the key "formatVersion". It is still read so those archives get their own message.
        val version = root.int("version") ?: root.int("formatVersion")
            ?: error("Capture descriptor is missing its format version")
        requireReadableVersion(version)
        // No readable version has a sync anchor: the log and video are synchronized by the sparse segments or the host clock.
        require(!root.hasSyncAnchor()) { "Capture archive cannot contain a sync anchor" }
        val fields = parseDescriptorFields(root, version)
        val descriptor = if (version >= CAPTURE_STREAM_ARCHIVE_VERSION) fields.withStreamFields(root) else fields
        validateParsedDescriptor(descriptor)
        return descriptor
    } catch (e: CaptureArchiveException) {
        throw e
    } catch (e: Exception) {
        throw CaptureArchiveException(e.message ?: "Invalid capture descriptor", e)
    }
}

/** An older version and an unknown one fail differently: only the first can be converted by an earlier release. */
private fun requireReadableVersion(version: Int) {
    if (version in 1 until OLDEST_READABLE_ARCHIVE_VERSION) throw CaptureArchiveTooOldException()
    require(version in OLDEST_READABLE_ARCHIVE_VERSION..CAPTURE_ARCHIVE_VERSION) { "Unsupported capture archive version: $version" }
}

private fun JsonObject.hasSyncAnchor(): Boolean {
    val sync = this["sync"] as? JsonObject ?: return false
    return sync.int("row") != null && sync.long("videoMs") != null
}

@Suppress("CyclomaticComplexMethod") // One descriptor schema with many optional fields.
private fun parseDescriptorFields(root: JsonObject, version: Int): CaptureArchiveDescriptor {
    val device = root.requiredObject("device")
    val log = root.requiredObject("log")
    val videoObj = root["video"] as? JsonObject
    val sha256 = root["sha256"] as? JsonObject ?: JsonObject(emptyMap())

    fun assetFor(path: String) = CaptureArchiveAsset(
        path = path,
        sizeBytes = -1L,
        sha256 = sha256.string(path) ?: error("Capture descriptor is missing a sha256 entry for $path"),
    )
    return CaptureArchiveDescriptor(
        formatVersion = version,
        app = root.string("app") ?: "",
        sessionId = root.requiredString("sessionId"),
        device = device.toArchiveDevice(),
        sessionStartedEpochMs = root.string("startedAt")?.let(::parseIsoInstant) ?: root.requiredLong("sessionStartedEpochMs"),
        exportedEpochMs = root.string("exportedAt")?.let(::parseIsoInstant) ?: root.requiredLong("exportedEpochMs"),
        range = root.requiredString("range").let { CaptureRange.valueOf(it) },
        manualOffsetMs = root.long("offsetMs") ?: 0,
        interruptions = root.stringList("interruptions") ?: emptyList(),
        log = assetFor(log.requiredString("file")),
        logStartMs = log.requiredLong("startMs"),
        logEndMs = log.requiredLong("endMs"),
        video = videoObj?.let { assetFor(it.requiredString("file")) },
        videoStartMs = videoObj?.nullableLong("startMs"),
        videoEndMs = videoObj?.nullableLong("endMs"),
        screenshots = (root["screenshots"] as? JsonArray)?.map { assetFor((it as JsonPrimitive).content) } ?: emptyList(),
        notes = root.string("notes")?.let(::assetFor),
        markers = (root["markers"] as? JsonArray)?.map { it.jsonObject.toMarker() } ?: emptyList(),
        availabilityIntervals = root.availabilityIntervals(),
        timelineBaseElapsedMs = root.long("timelineBaseMs") ?: 0L,
        timelineDurationMs = root.long("timelineDurationMs") ?: 0L,
        availabilityFramesRendered = root.boolean("availabilityFramesRendered") ?: false,
        showUnavailableFrames = root.boolean("showUnavailableFrames"),
        blocks = root.string("blocks")?.let(::assetFor),
        sparseSync = root.string("syncMetadata")?.let(::assetFor),
    )
}

private fun JsonObject.toArchiveDevice(): CaptureArchiveDevice = CaptureArchiveDevice(
    serial = requiredString("serial"),
    state = string("state") ?: "device",
    model = requiredString("model"),
    emulator = boolean("emulator") ?: false,
)

private fun JsonObject.availabilityIntervals(): List<CaptureAvailabilityInterval> =
    (this["availability"] as? JsonArray)?.map { it.jsonObject.toAvailabilityInterval() } ?: emptyList()

private fun JsonObject.toAvailabilityInterval(): CaptureAvailabilityInterval = CaptureAvailabilityInterval(
    startElapsedMs = requiredLong("startMs"),
    endElapsedMs = nullableLong("endMs"),
    bootIdBefore = string("bootIdBefore"),
    bootIdAfter = string("bootIdAfter"),
    rebootConfirmed = boolean("rebootConfirmed"),
)

private fun JsonObject.toMarker(): CaptureArchiveMarker {
    val rows = this["rows"] as? JsonArray ?: error("Capture marker is missing rows")
    require(rows.size == 2) { "Capture marker rows must have exactly two elements" }

    fun ordinal(index: Int) = (rows[index] as? JsonPrimitive)?.content?.toIntOrNull()
        ?: error("Capture marker has an invalid row")
    return CaptureArchiveMarker(noteBlockId = requiredString("note"), firstOrdinal = ordinal(0), lastOrdinal = ordinal(1))
}

@Suppress("CyclomaticComplexMethod") // Keep the archive's cross-field and version-specific invariants together at the trust boundary.
private fun validateParsedDescriptor(descriptor: CaptureArchiveDescriptor) {
    validateArchiveKind(descriptor)
    require(descriptor.sessionId.isNotBlank()) { "Capture session id is blank" }
    require(descriptor.logEndMs >= descriptor.logStartMs) { "Capture log coverage is invalid" }
    descriptor.assets().forEach { asset ->
        require(isSafeRelativePath(asset.path)) { "Unsafe capture asset path: ${asset.path}" }
        require(asset.sha256.matches(Regex("[0-9a-f]{64}"))) { "Capture asset has an invalid SHA-256: ${asset.path}" }
    }
    require(descriptor.assets().map { it.path }.distinct().size == descriptor.assets().size) {
        "Capture descriptor repeats an asset path"
    }
    require(descriptor.assets().none { it.path == CAPTURE_DESCRIPTOR_NAME }) {
        "Capture descriptor cannot also be an asset"
    }
    descriptor.markers.forEach { marker ->
        require(marker.firstOrdinal in 1..marker.lastOrdinal) {
            "Capture marker has an invalid ordinal range: ${marker.noteBlockId}"
        }
    }
    require(descriptor.markers.map { it.noteBlockId }.distinct().size == descriptor.markers.size) {
        "Capture descriptor repeats a marker note id"
    }
    require(descriptor.notes != null || descriptor.markers.isEmpty()) {
        "Capture descriptor has markers but no notes asset"
    }
    require(!descriptor.isSparseLogcat || descriptor.blocks != null && descriptor.sparseSync != null) {
        "Capture archive v5 is missing its sparse metadata assets"
    }
    require(descriptor.timelineBaseElapsedMs >= 0L) { "Capture timeline has an invalid base time" }
    require(descriptor.timelineDurationMs >= 0L) { "Capture timeline has an invalid duration" }
    var previousEnd = 0L
    descriptor.availabilityIntervals.forEachIndexed { index, interval ->
        val end = interval.endElapsedMs
        require(interval.startElapsedMs >= 0L && interval.startElapsedMs < descriptor.timelineDurationMs) {
            "Capture descriptor has an availability interval outside its timeline"
        }
        require(end != null && end > interval.startElapsedMs && end <= descriptor.timelineDurationMs) {
            "Capture descriptor has an invalid availability interval"
        }
        require(index == 0 || interval.startElapsedMs >= previousEnd) {
            "Capture availability intervals overlap or are out of order"
        }
        previousEnd = end
    }
    require(!descriptor.isSparseLogcat || descriptor.blocks?.path == "mapping/blocks.jsonl") {
        "Capture archive v5 has an invalid sparse block asset path"
    }
    require(!descriptor.isSparseLogcat || descriptor.sparseSync?.path == "timeline/sync.json") {
        "Capture archive v5 has an invalid sparse sync asset path"
    }
}

/** A Logcat archive, the only kind with block and sync assets. */
private val CaptureArchiveDescriptor.isSparseLogcat: Boolean get() = kind == CaptureArchiveKind.LOGCAT

internal fun CaptureArchiveDescriptor.assets(): List<CaptureArchiveAsset> =
    buildList {
        add(log)
        video?.let(::add)
        addAll(screenshots)
        notes?.let(::add)
        blocks?.let(::add)
        sparseSync?.let(::add)
        logProfile?.let(::add)
        lineTiming?.let(::add)
    }

private fun JsonObject.requiredObject(key: String): JsonObject = this[key] as? JsonObject
    ?: error("Capture descriptor is missing $key")

internal fun JsonObject.requiredString(key: String): String = string(key)
    ?: error("Capture descriptor is missing $key")

private fun JsonObject.requiredLong(key: String): Long = long(key)
    ?: error("Capture descriptor is missing $key")

internal fun JsonObject.nullableLong(key: String): Long? {
    val value = this[key] ?: return null
    return if (value is JsonNull) null else (value as? JsonPrimitive)?.content?.toLongOrNull()
        ?: error("Capture descriptor has invalid $key")
}
