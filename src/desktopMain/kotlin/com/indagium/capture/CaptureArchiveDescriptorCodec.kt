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

// The capture.indagium.json descriptor: writing it, reading every version of it and validating what was read.

/**
 * v3's own flat, simplified shape (see this file's module doc and the archive-v3 plan): a plain
 * `sessionId`/`app`/`device`/`range`/`interruptions` header, one object per asset carrying just its
 * archive-relative `file` name plus the timing that asset needs (`log`/`video`), `notes` as a bare
 * path string (or null), `markers` as `{"note", "rows":[first,last]}`, `screenshots` as bare path
 * strings, and one flat `sha256` map keyed by path — replacing the old one-`sizeBytes`-and-`sha256`-
 * per-asset objects. [CaptureArchiveAsset.sizeBytes] is not recoverable from this shape alone, so
 * [parseDescriptorV3] leaves every asset's `sizeBytes` at -1 (unused by anything downstream — see
 * that field's own doc).
 *
 * `sync` replaced its old `{"file","offsetMs"}` mapping-file pointer with the single anchor
 * [estimateCaptureSyncAnchor] computes: `{"row","videoMs"}`, or `null` when this export has no
 * video or no row an offset could be estimated from (see [CaptureArchiveDescriptor.syncAnchor]'s
 * own doc). `manualOffsetMs` moved out to its own top-level `offsetMs` key since it is no longer
 * part of the same object as a "sync" pointer.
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
    if (syncAnchor != null) {
        put("sync", buildJsonObject {
            put("row", syncAnchor.row)
            put("videoMs", syncAnchor.videoMs)
        })
    } else {
        put("sync", JsonNull)
    }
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
    nullableString("timeline", timeline?.path)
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

/** Top-level entry: reads the descriptor's version, then dispatches to the v3 or legacy (v1/v2)
 *  shape — see [CaptureArchiveDescriptor]'s own doc for what each version writes/omits. */
@Suppress("TooGenericExceptionCaught")
internal fun parseDescriptor(raw: String): CaptureArchiveDescriptor {
    try {
        val root = Json.parseToJsonElement(raw).jsonObject
        require(root.string("format") == "indagium-capture") { "Not an Indagium capture descriptor" }
        // v3 renamed the version key "formatVersion" -> "version"; both are read so a v1/v2
        // archive (which only ever wrote "formatVersion") still opens.
        val version = root.int("version") ?: root.int("formatVersion")
            ?: error("Capture descriptor is missing its format version")
        // 1..CAPTURE_ARCHIVE_VERSION, not an exact match — see CAPTURE_ARCHIVE_VERSION's own doc
        // comment for why an older archive (missing keys a later version added) still opens here.
        require(version in 1..CAPTURE_ARCHIVE_VERSION) { "Unsupported capture archive version: $version" }
        val descriptor = when {
            version >= CAPTURE_STREAM_ARCHIVE_VERSION -> parseDescriptorV3(root, version).withStreamFields(root)
            version >= 3 -> parseDescriptorV3(root, version)
            else -> parseDescriptorLegacy(root, version)
        }
        validateParsedDescriptor(descriptor)
        return descriptor
    } catch (e: CaptureArchiveException) {
        throw e
    } catch (e: Exception) {
        throw CaptureArchiveException(e.message ?: "Invalid capture descriptor", e)
    }
}

@Suppress("CyclomaticComplexMethod") // This parser maps one historical descriptor schema with many optional fields.
private fun parseDescriptorV3(root: JsonObject, version: Int): CaptureArchiveDescriptor {
    val device = root.requiredObject("device")
    val log = root.requiredObject("log")
    val videoObj = root["video"] as? JsonObject
    // The current writer's "sync" is either the {"row","videoMs"} anchor object or null (no video /
    // no estimate) — never required. An in-progress v3 build on this same branch could still have
    // written the older {"file","offsetMs"} mapping-file pointer; tolerated by simply reading no
    // anchor from it rather than trying to resurrect a mapping file that no longer ships (see this
    // class's own doc — nothing outside this machine has ever seen that shape).
    val sync = root["sync"] as? JsonObject
    val syncAnchor = sync?.toSyncAnchorOrNull()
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
        // Prefers the current top-level "offsetMs"; falls back to the old sync-nested one so an
        // in-progress v3 build's descriptor still round-trips its manual offset.
        manualOffsetMs = root.long("offsetMs") ?: sync?.long("offsetMs") ?: 0,
        interruptions = root.stringList("interruptions") ?: emptyList(),
        log = assetFor(log.requiredString("file")),
        logStartMs = log.requiredLong("startMs"),
        logEndMs = log.requiredLong("endMs"),
        mapping = null,
        video = videoObj?.let { assetFor(it.requiredString("file")) },
        videoStartMs = videoObj?.nullableLong("startMs"),
        videoEndMs = videoObj?.nullableLong("endMs"),
        screenshots = (root["screenshots"] as? JsonArray)?.map { assetFor((it as JsonPrimitive).content) } ?: emptyList(),
        notes = root.string("notes")?.let(::assetFor),
        markers = (root["markers"] as? JsonArray)?.map { it.jsonObject.toMarkerV3() } ?: emptyList(),
        syncAnchor = syncAnchor,
        timeline = if (version == 4) root.string("timeline")?.let(::assetFor) else null,
        availabilityIntervals = if (version >= 4) root.availabilityIntervals() else emptyList(),
        timelineBaseElapsedMs = root.long("timelineBaseMs") ?: 0L,
        timelineDurationMs = root.long("timelineDurationMs") ?: 0L,
        availabilityFramesRendered = root.boolean("availabilityFramesRendered") ?: false,
        showUnavailableFrames = root.boolean("showUnavailableFrames"),
        blocks = if (version >= 5) root.string("blocks")?.let(::assetFor) else null,
        sparseSync = if (version >= 5) root.string("syncMetadata")?.let(::assetFor) else null,
    )
}

private fun JsonObject.toArchiveDevice(): CaptureArchiveDevice = CaptureArchiveDevice(
    serial = requiredString("serial"),
    state = string("state") ?: "device",
    model = requiredString("model"),
    emulator = boolean("emulator") ?: false,
)

private fun JsonObject.toSyncAnchorOrNull(): CaptureSyncAnchor? {
    val row = int("row")
    val videoMs = long("videoMs")
    return if (row != null && videoMs != null) CaptureSyncAnchor(row = row, videoMs = videoMs) else null
}

private fun JsonObject.availabilityIntervals(): List<CaptureAvailabilityInterval> =
    (this["availability"] as? JsonArray)?.map { it.jsonObject.toAvailabilityInterval() } ?: emptyList()

internal fun JsonObject.toAvailabilityInterval(): CaptureAvailabilityInterval = CaptureAvailabilityInterval(
    startElapsedMs = requiredLong("startMs"),
    endElapsedMs = nullableLong("endMs"),
    bootIdBefore = string("bootIdBefore"),
    bootIdAfter = string("bootIdAfter"),
    rebootConfirmed = boolean("rebootConfirmed"),
)

private fun JsonObject.toMarkerV3(): CaptureArchiveMarker {
    val rows = this["rows"] as? JsonArray ?: error("Capture marker is missing rows")
    require(rows.size == 2) { "Capture marker rows must have exactly two elements" }

    fun ordinal(index: Int) = (rows[index] as? JsonPrimitive)?.content?.toIntOrNull()
        ?: error("Capture marker has an invalid row")
    return CaptureArchiveMarker(noteBlockId = requiredString("note"), firstOrdinal = ordinal(0), lastOrdinal = ordinal(1))
}

/** v1/v2's nested `coverage`/`mappingMetadata` shape, with a per-asset `{path,sizeBytes,sha256}`
 *  object everywhere v3 uses a bare path string. The full `settings` dump both versions wrote is
 *  parsed by neither this function nor anything downstream — nothing ever read `descriptor.settings`
 *  back (see [CaptureArchiveDescriptor]'s own doc), so it's simply skipped. */
private fun parseDescriptorLegacy(root: JsonObject, version: Int): CaptureArchiveDescriptor {
    val device = root.requiredObject("device")
    val coverage = root.requiredObject("coverage")
    val metadata = root.requiredObject("mappingMetadata")
    return CaptureArchiveDescriptor(
        formatVersion = version,
        app = "",
        sessionId = root.requiredString("sessionId"),
        device = device.toArchiveDevice(),
        sessionStartedEpochMs = root.requiredLong("sessionStartedEpochMs"),
        exportedEpochMs = root.requiredLong("exportedEpochMs"),
        range = root.requiredString("range").let { CaptureRange.valueOf(it) },
        manualOffsetMs = metadata.long("manualOffsetMs") ?: 0,
        interruptions = root.stringList("interruptions") ?: emptyList(),
        log = root.requiredObject("log").toLegacyAsset(),
        logStartMs = coverage.requiredLong("logStartMs"),
        logEndMs = coverage.requiredLong("logEndMs"),
        mapping = root.requiredObject("mapping").toLegacyAsset(),
        video = (root["video"] as? JsonObject)?.toLegacyAsset(),
        videoStartMs = coverage.nullableLong("videoActualStartMs"),
        videoEndMs = coverage.nullableLong("videoEndMs"),
        screenshots = (root["screenshots"] as? JsonArray)?.map { it.jsonObject.toLegacyAsset() } ?: emptyList(),
        // Phase 4 — both keys OPTIONAL: absent (a v1 archive, or a v2 one exported with
        // markerNotesInSnapshot off) means null/empty, exactly like `video` above.
        notes = (root["notes"] as? JsonObject)?.toLegacyAsset(),
        markers = (root["markers"] as? JsonArray)?.map { it.jsonObject.toLegacyMarker() } ?: emptyList(),
    )
}

private fun JsonObject.toLegacyAsset(): CaptureArchiveAsset = CaptureArchiveAsset(
    path = requiredString("path"),
    sizeBytes = requiredLong("sizeBytes"),
    sha256 = requiredString("sha256"),
)

private fun JsonObject.toLegacyMarker(): CaptureArchiveMarker = CaptureArchiveMarker(
    noteBlockId = requiredString("noteBlockId"),
    firstOrdinal = int("firstOrdinal") ?: error("Capture marker is missing firstOrdinal"),
    lastOrdinal = int("lastOrdinal") ?: error("Capture marker is missing lastOrdinal"),
)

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
    // v3 replaced the mapping file with syncAnchor — the two are mutually exclusive by construction
    // (parseDescriptorV3 never sets mapping, parseDescriptorLegacy never sets syncAnchor), and this
    // keeps that invariant checked rather than merely assumed.
    require((descriptor.mapping == null) == (descriptor.formatVersion >= 3)) {
        "Capture descriptor mapping presence does not match its format version"
    }
    require(descriptor.formatVersion != 4 || descriptor.timeline != null) {
        "Capture archive v4 is missing its timeline asset"
    }
    require(!descriptor.isSparseLogcat || descriptor.blocks != null && descriptor.sparseSync != null) {
        "Capture archive v5 is missing its sparse metadata assets"
    }
    require(!descriptor.isSparseLogcat || descriptor.timeline == null && descriptor.syncAnchor == null) {
        "Capture archive v5 cannot contain a legacy row timeline or sync anchor"
    }
    require(descriptor.timelineBaseElapsedMs >= 0L) { "Capture timeline has an invalid base time" }
    require(descriptor.timelineDurationMs >= 0L) { "Capture timeline has an invalid duration" }
    if (descriptor.formatVersion >= 4) {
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
    } else {
        require(descriptor.availabilityIntervals.all { interval ->
            interval.startElapsedMs >= 0L && (interval.endElapsedMs == null || interval.endElapsedMs >= interval.startElapsedMs)
        }) { "Capture descriptor has an invalid availability interval" }
    }
    require(descriptor.syncAnchor == null || descriptor.video != null) {
        "Capture descriptor has a sync anchor but no video"
    }
    require(descriptor.syncAnchor == null || descriptor.syncAnchor.row >= 1) {
        "Capture sync anchor has an invalid row"
    }
    require(descriptor.syncAnchor == null || descriptor.syncAnchor.videoMs >= 0) {
        "Capture sync anchor has a negative video position"
    }
    require(!descriptor.isSparseLogcat || descriptor.blocks?.path == "mapping/blocks.jsonl") {
        "Capture archive v5 has an invalid sparse block asset path"
    }
    require(!descriptor.isSparseLogcat || descriptor.sparseSync?.path == "timeline/sync.json") {
        "Capture archive v5 has an invalid sparse sync asset path"
    }
}

/** A Logcat archive of the sparse v5 layout (the only one with block and sync assets). */
private val CaptureArchiveDescriptor.isSparseLogcat: Boolean get() = kind == CaptureArchiveKind.LOGCAT && formatVersion >= 5

internal fun CaptureArchiveDescriptor.assets(): List<CaptureArchiveAsset> =
    buildList {
        add(log)
        mapping?.let(::add)
        video?.let(::add)
        addAll(screenshots)
        notes?.let(::add)
        timeline?.let(::add)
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
