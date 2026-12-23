package com.indagium.codec

import com.indagium.model.*
import com.indagium.utils.withSelectedRecordSnapshot
import java.util.Base64
import java.util.UUID

// Tokens of a note: its blocks, their log rows and video frames, and the whole .ann record.

// Positions of the append-only profile fields in an annotation LogEntry token.

private const val ANN_ENTRY_SOURCE_START_LINE_INDEX = 17
private const val ANN_ENTRY_LOCAL_WALL_MILLIS_INDEX = 23
private const val ANN_ENTRY_USES_PROFILE_PRESENTATION_INDEX = 25
private const val ANN_ENTRY_USES_LEGACY_CLOCK_INDEX = 26

private fun LogEntry.toAnnToken(): String =
    (listOf(id.toString(), ts, level.key.toString(), tag, msg, pid.toString(), tid.toString()) +
        if (recordMetadata != null || dayOfYear != NO_DATE) {
            listOf(
                dayOfYear.toString(),
                originalSeverity.orEmpty(),
                severityKnown.toString(),
                profileFields.entries.joinToString(",") { "${it.key.b64()}:${it.value.b64()}" },
                parsedTime?.original.orEmpty(),
                parsedTime?.epochMillis?.toString().orEmpty(),
                parsedTime?.localTime.orEmpty(),
                parsedTime?.clockIdentity.orEmpty(),
                parsedTime?.relativeMillis?.toString().orEmpty(),
                rawRecord.orEmpty(),
                sourceStartLine?.toString().orEmpty(),
                sourceEndLine?.toString().orEmpty(),
                processIdentity.orEmpty(),
                threadIdentity.orEmpty(),
                (recordMetadata != null).toString(),
                recordMetadata?.displayFields?.entries?.joinToString(",") { "${it.key.b64()}:${it.value.b64()}" }.orEmpty(),
                parsedTime?.localWallMillis?.toString().orEmpty(),
                recordMetadata?.displayColumns?.joinToString(",") { "${it.id.b64()}:${it.label.b64()}:${it.value.b64()}" }.orEmpty(),
                recordMetadata?.usesProfilePresentation?.toString().orEmpty(),
                recordMetadata?.usesLegacyClockSemantics?.toString().orEmpty(),
            )
        } else {
            emptyList()
        })
        .joinToString("|") { it.b64() }

@Suppress("MagicNumber") // token field positions
private fun String.toLogEntryFromAnnToken(): LogEntry? = runCatching {
    val p = split("|").map { it.unb64() }
    if (p.size < 5) return@runCatching null
    val profileFields = p.getOrNull(10)?.takeIf { it.isNotBlank() }?.split(",")?.mapNotNull { pair ->
        val separator = pair.indexOf(':')
        if (separator <= 0) null else runCatching { pair.substring(0, separator).unb64() to pair.substring(separator + 1).unb64() }.getOrNull()
    }?.toMap().orEmpty()
    val parsedTime = p.getOrNull(11)?.takeIf { it.isNotBlank() }?.let { original ->
        ParsedTime(
            original = original,
            epochMillis = p.getOrNull(12)?.toLongOrNull(),
            localTime = p.getOrNull(13)?.takeIf { it.isNotBlank() },
            clockIdentity = p.getOrNull(14)?.takeIf { it.isNotBlank() },
            relativeMillis = p.getOrNull(15)?.toLongOrNull(),
            localWallMillis = p.getOrNull(ANN_ENTRY_LOCAL_WALL_MILLIS_INDEX)?.toLongOrNull(),
        )
    }
    val displayFields = p.getOrNull(22)?.takeIf { it.isNotBlank() }?.split(",")?.mapNotNull { pair ->
        val separator = pair.indexOf(':')
        if (separator <= 0) null else runCatching { pair.substring(0, separator).unb64() to pair.substring(separator + 1).unb64() }.getOrNull()
    }?.toMap().orEmpty()
    val displayColumns = p.getOrNull(24)?.takeIf { it.isNotBlank() }?.split(",")?.mapNotNull { token ->
        val parts = token.split(":")
        if (parts.size != 3) null else runCatching {
            LogDisplayField(parts[0].unb64(), parts[1].unb64(), parts[2].unb64())
        }.getOrNull()
    }.orEmpty()
    LogEntry(
        id = p[0].toIntOrNull() ?: 0,
        ts = p[1],
        level = LogLevel.from(p[2].firstOrNull() ?: 'I'),
        tag = p[3],
        msg = p[4],
        pid = p.getOrNull(5)?.toIntOrNull() ?: 0,
        tid = p.getOrNull(6)?.toIntOrNull() ?: 0,
        dayOfYear = p.getOrNull(7)?.toShortOrNull() ?: NO_DATE,
        recordMetadata = if (p.getOrNull(21)?.toBooleanStrictOrNull() == true) LogRecordMetadata(
            profileFields = profileFields,
            displayFields = displayFields,
            displayColumns = displayColumns,
            originalSeverity = p.getOrNull(8)?.takeIf { it.isNotBlank() },
            severityKnown = p.getOrNull(9)?.toBooleanStrictOrNull() ?: true,
            parsedTime = parsedTime,
            rawRecord = p.getOrNull(16)?.takeIf { it.isNotBlank() },
            sourceStartLine = p.getOrNull(ANN_ENTRY_SOURCE_START_LINE_INDEX)?.toLongOrNull(),
            sourceEndLine = p.getOrNull(18)?.toLongOrNull(),
            processIdentity = p.getOrNull(19)?.takeIf { it.isNotBlank() },
            threadIdentity = p.getOrNull(20)?.takeIf { it.isNotBlank() },
            usesProfilePresentation = p.getOrNull(ANN_ENTRY_USES_PROFILE_PRESENTATION_INDEX)?.toBooleanStrictOrNull() ?: false,
            usesLegacyClockSemantics = p.getOrNull(ANN_ENTRY_USES_LEGACY_CLOCK_INDEX)?.toBooleanStrictOrNull() ?: false,
        ) else null,
    )
}.getOrNull()

private fun AnnBlock.annBlockToken(): String = when (this) {
    is AnnBlock.Note -> tokenFields("N", id, text)
    is AnnBlock.LogRef -> {
        val snapshot = withSelectedRecordSnapshot()
        val fields = mutableListOf(
            "R", id,
            logIds.joinToString(","),
            caption,
            sourceTabId.orEmpty(),
            sourceFilename.orEmpty(),
            snapshot.sourceEntries?.joinToString(";") { it.toAnnToken() }.orEmpty(),
            snapshot.presentation?.let(AnnotationLogRefPresentationCodec::encode).orEmpty(),
        )
        // Appended — index 8, written only when set so a note without sections encodes exactly as before. A reader
        // that predates it never looks past index 7; a token without it decodes as no section.
        // Index 9 is the chosen record fields, written only for a fields reference; it needs index 8's slot, so a
        // reference without a section writes an empty one (decoded as no section) before it.
        val chosen = recordFields?.takeIf { it.isNotEmpty() }
        if (sourceSectionId != null || chosen != null) fields += sourceSectionId.orEmpty()
        if (chosen != null) {
            fields += chosen.recordFieldsToken()
            snapshot.sourceRecordFingerprint?.let { fields += it }
        }
        fields.joinToString("|") { it.fieldToken() }
    }
    // bytes is base64'd with a plain java.util.Base64 call (NOT the .b64() field helper below,
    // which round-trips a String through UTF-8 and would corrupt raw JPEG bytes) — the result is
    // an ASCII string, so it's safe to pass through tokenFields' own b64()-per-field encoding on
    // top, same as every other field here.
    // [videoFrame] is appended after the original six fields. Existing sidecars/autosaves have
    // no seventh field and therefore keep restoring as ordinary, non-navigable images.
    is AnnBlock.Image -> tokenFields(
        "I", id, caption, provenance, format, Base64.getEncoder().encodeToString(bytes),
        videoFrame?.videoFrameToken().orEmpty(),
    )
}

private fun String.annBlockFromToken(): AnnBlock? = runCatching {
    val p = tokenFields()
    if (p.size < 3) return@runCatching null
    when (p[0]) {
        "N" -> AnnBlock.Note(p[1], p[2])
        "R" -> AnnBlock.LogRef(
            id = p[1],
            logIds = p[2].split(",").mapNotNull { it.toIntOrNull() },
            caption = p.getOrElse(3) { "" },
            sourceTabId = p.getOrElse(4) { "" }.takeIf { it.isNotBlank() },
            sourceFilename = p.getOrElse(5) { "" }.takeIf { it.isNotBlank() },
            sourceEntries = p.getOrElse(6) { "" }.takeIf { it.isNotBlank() }
                ?.split(";")?.mapNotNull { it.toLogEntryFromAnnToken() },
            presentation = p.getOrElse(7) { "" }.takeIf { it.isNotBlank() }
                ?.let(AnnotationLogRefPresentationCodec::decode),
            sourceSectionId = p.getOrElse(8) { "" }.takeIf { it.isNotBlank() },
            recordFields = p.getOrElse(9) { "" }.takeIf { it.isNotBlank() }?.recordFieldsFromToken(),
            sourceRecordFingerprint = p.getOrNull(10)?.takeIf { it.isNotBlank() },
        ).withSelectedRecordSnapshot()
        "I" -> AnnBlock.Image(
            id = p[1],
            caption = p.getOrElse(2) { "" },
            provenance = p.getOrElse(3) { "" },
            format = p.getOrElse(4) { "jpeg" },
            bytes = p.getOrElse(5) { "" }.takeIf { it.isNotBlank() }
                ?.let { Base64.getDecoder().decode(it) } ?: ByteArray(0),
            videoFrame = p.getOrElse(6) { "" }.takeIf { it.isNotBlank() }?.videoFrameFromToken(),
        )

        else -> null
    }
}.getOrNull()

// Nested in an image block token so it must be self-contained: the first two fields are the
// user-facing source label and exact millisecond timestamp; the remaining appended fields encode
// the durable VideoSource identity. This deliberately mirrors attachedVideoToken's local/archive
// shape while keeping image persistence independently backwards compatible.
private fun VideoFrameReference.videoFrameToken(): String {
    val (kind, primaryPath, archiveEntry, displayName) = when (val videoSource = source) {
        is VideoSource.LocalFile -> listOf("LOCAL", videoSource.path, "", "")
        is VideoSource.ArchiveEntry -> listOf(
            "ARCHIVE",
            videoSource.archivePath,
            videoSource.entryPath,
            videoSource.displayName,
        )
    }
    return tokenFields(sourceLabel, positionMs.toString(), kind, primaryPath, archiveEntry, displayName)
}

private fun String.videoFrameFromToken(): VideoFrameReference? = runCatching {
    val p = tokenFields()
    val label = p.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@runCatching null
    val positionMs = p.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L } ?: return@runCatching null
    val source = when (p.getOrNull(2)) {
        "LOCAL" -> p.getOrNull(3)?.takeIf { it.isNotBlank() }?.let(VideoSource::LocalFile)
        "ARCHIVE" -> {
            // archivePath alone may legitimately be BLANK: CaptureArchiveExporter.kt's
            // rewriteExportedVideoFrames stamps a marker screenshot with a portable
            // `VideoSource.ArchiveEntry("", entryPath, displayName)` — empty archivePath meaning
            // "this same archive" — which AppState.repointPortableVideoFrames only re-points at a
            // real archive/local path once the tab reopens. entryPath must still be non-blank: a
            // frame with no asset name at all is unrecoverable either way.
            val archivePath = p.getOrNull(3) ?: return@runCatching null
            val entryPath = p.getOrNull(4)?.takeIf { it.isNotBlank() } ?: return@runCatching null
            VideoSource.ArchiveEntry(
                archivePath = archivePath,
                entryPath = entryPath,
                displayName = p.getOrNull(5)?.takeIf { it.isNotBlank() } ?: entryPath.substringAfterLast('/'),
            )
        }
        else -> null
    } ?: return@runCatching null
    VideoFrameReference(source = source, sourceLabel = label, positionMs = positionMs)
}.getOrNull()

// Wraps a bare Filter in a throwaway SavedFilter so annotationsToken can reuse the exact same
// positional token savedFilterToken()/tabToken() already use for a single Filter, rather than
// inventing a second encoding. id/name are never read back (decoded straight into a Filter via
// toFilter(), which drops them) so any placeholder is fine.
internal fun Filter.asSavedFilterForToken(): SavedFilter = SavedFilter(
    id = "f", name = "f",
    levels = levels, activeTags = activeTags, kwText = kwText, kwRegex = kwRegex, mode = mode,
    excludeTags = excludeTags, excludeKw = excludeKw, excludeKwRegex = excludeKwRegex,
    highlighters = highlighters, seqOn = seqOn, kwInTag = kwInTag, kwInTagRegex = kwInTagRegex,
    pkgPrefixes = pkgPrefixes, pidTidFilter = pidTidFilter, sequences = sequences,
    messageRules = messageRules, excludePkgPrefixes = excludePkgPrefixes,
    kwHighlightEnabled = kwHighlightEnabled, kwHighlightColor = kwHighlightColor,
)

internal fun Annotations.annotationsToken(
    sourcePath: String? = null,
    filter: Filter? = null,
    citedSources: List<SharedNoteClosedSource> = emptyList(),
    ownerSource: SharedNoteClosedSource? = null,
): String = tokenFields(
    prefix,
    suffix,
    blocks.joinToString(",") { it.annBlockToken().b64() },
    issueDescription,
    sourcePath.orEmpty(),
    // Appended — indices 5/6/7. Old readers (getOrNull(0..4)) never see these; never reorder.
    appVersion,
    decisiveTags.joinToString(","),
    frameStamp.orEmpty(),
    // Appended — index 8: the Filter active when this note was saved. A nullable PARAMETER, not an
    // Annotations field — Annotations itself gains nothing, mirroring how sourcePath (index 4) is
    // also a parameter here rather than a field. Encoded via the same SavedFilter positional token
    // as tabToken's own filter field, folded into this outer token as one atomic tokenFields()
    // field so its inner "|" separators can't corrupt this one (tokenFields() b64-encodes whatever
    // string it's given). Decoded separately by filterFromAnnotationsToken below — NEVER through
    // annotationsFromToken — same split as sourcePath/readSourceFingerprint. Absent (null) or a
    // legacy (<9-field) token both mean "no filter recorded".
    filter?.asSavedFilterForToken()?.savedFilterToken().orEmpty(),
    // Appended — index 9: Annotations.fingerprint (see that field's own doc comment). Unlike
    // sourcePath/filter above, this IS a plain Annotations field — round-trips through
    // annotationsFromToken like appVersion/decisiveTags/frameStamp, decoded there via
    // getOrNull(9). Absent (null) or a legacy (<10-field) token both mean "no fingerprint
    // recorded", read by AppState's relink flow as "can't verify" rather than a mismatch.
    fingerprint.orEmpty(),
    // Fields 10 and 11 are sidecar-only. An owning source can exist without cross-file citations.
) + when {
    ownerSource != null -> "|" + tokenFields(citedSources.closedSourcesToken(), listOf(ownerSource).closedSourcesToken())
    citedSources.isNotEmpty() -> "|" + tokenFields(citedSources.closedSourcesToken())
    else -> ""
}

/** Decodes the Filter recorded at [annotationsToken]'s field index 8. Kept separate from
 *  [annotationsFromToken] since the filter is not an [Annotations] field (see that function's own
 *  field-8 doc comment) — mirrors how sourcePath at index 4 is read directly off the raw token
 *  (AppState.readSourceFingerprint) rather than through Annotations. Absent/blank field, or an
 *  unparseable inner token (a note written before this field existed — plain getOrNull(8) == null
 *  on those), both mean "no filter recorded" -> null. */
internal fun String.filterFromAnnotationsToken(): Filter? =
    runCatching { tokenFields().getOrNull(8) }.getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?.savedFilterFromToken()
        ?.toFilter()

internal fun String.annotationsFromToken(): Annotations? = runCatching {
    val p = tokenFields()
    if (p.size < 3) return@runCatching null
    Annotations(
        prefix = p[0],
        suffix = p[1],
        blocks = p[2].encodedList().mapNotNull { it.annBlockFromToken() },
        issueDescription = p.getOrNull(3) ?: "",
        // Fields 5/6/7 (index 4 is sourcePath, read separately by readSourceFingerprint —
        // AppState.kt — which must stay unaffected by this addition). Absent on legacy
        // (5-field) tokens -> default to empty/null, exactly like a note that never set them.
        appVersion = p.getOrNull(5) ?: "",
        decisiveTags = p.getOrNull(6)?.split(",")?.filter { it.isNotBlank() } ?: emptyList(),
        // Blank (never generated) or absent (a token written before this field existed) both mean
        // "no stamp yet" -> null, which annotationImageFileName() treats as the legacy unstamped
        // "frame-01.jpg" naming.
        frameStamp = p.getOrNull(7)?.takeIf { it.isNotBlank() },
        // Field index 9 (index 8 is the Filter, decoded separately — see
        // filterFromAnnotationsToken's own doc comment above). Blank or absent (a token written
        // before fingerprinting existed) both mean "unrecorded", never a mismatch — see
        // Annotations.fingerprint's own doc comment.
        fingerprint = p.getOrNull(9)?.takeIf { it.isNotBlank() },
    )
}.getOrNull()

internal fun List<SharedNoteClosedSource>.closedSourcesToken(): String = joinToString(",") {
    val fileFields = tokenFields(it.tabId, it.filename, it.sourcePath.orEmpty(), it.logFormatProfileSnapshot.orEmpty())
    val instanceField = it.sourceInstanceId?.let { id -> "|${tokenFields(id.toString())}" }.orEmpty()
    (fileFields + instanceField).b64()
}

internal fun String?.closedSourcesFromToken(): List<SharedNoteClosedSource> = orEmpty().encodedList().mapNotNull { encoded ->
    runCatching {
        val fields = encoded.tokenFields()
        SharedNoteClosedSource(
            fields[0], fields[1], fields.getOrNull(2)?.takeIf { it.isNotBlank() }, fields.getOrNull(3)?.takeIf { it.isNotBlank() },
            fields.getOrNull(4)?.takeIf { it.isNotBlank() }?.let(UUID::fromString),
        )
    }.getOrNull()
}
