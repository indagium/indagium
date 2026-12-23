package com.indagium.ui

import androidx.compose.ui.graphics.Color
import com.indagium.codec.highlighterFromToken
import com.indagium.codec.highlighterToken
import com.indagium.codec.messageRuleFromToken
import com.indagium.codec.messageRuleToken
import com.indagium.codec.sequenceFromToken
import com.indagium.codec.sequenceToken
import com.indagium.model.DEFAULT_KEYWORD_HIGHLIGHT_COLOR
import com.indagium.model.FilterMode
import com.indagium.model.HighlightTarget
import com.indagium.model.Highlighter
import com.indagium.model.LogLevel
import com.indagium.model.SavedFilter
import com.indagium.model.SavedFilterFolder
import com.indagium.utils.importKloggHighlighters
import com.indagium.utils.looksLikeKloggSettings
import com.indagium.utils.newId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File

// Extracted from AppState (Task 12 slice 4a, mechanical — no behavior change): the pure
// encode/decode/naming half of saved-filter import/export — JSON serialization, JSON parsing,
// and unique-name resolution. None of these touch tabs/stateLock/upTab, so unlike slices 1-3
// they don't need a back-reference to AppState — the couple that previously read AppState's
// savedFilters field implicitly (buildImportRows, ImportFilterReviewRow.withImportAction,
// uniqueFilterName, freshSavedFilterId) now take it as an explicit parameter instead.
// The dialog-flow half (saveFilter, requestLoadFilter, deleteSF, rename, ...) stays on AppState —
// it's tightly coupled to upFlt/tab()/~15 pieces of dialog state and isn't a mechanical win to
// move; see the plan's Task 12 slice notes.

private const val FILTER_LIBRARY_FORMAT = "indagium-saved-filter-library"
private const val FILTER_LIBRARY_VERSION = 2

/** Review-dialog extras for one imported filter, keyed by the filter's id in [DecodedFilterLibrary.rowInfo]. */
internal data class ImportRowInfo(
    val notes: List<String> = emptyList(),
    /** Non-null makes the row a skipped one that cannot be ticked. */
    val skippedReason: String? = null,
)

internal data class DecodedFilterLibrary(
    val filters: List<SavedFilter>,
    val folders: List<SavedFilterFolder> = emptyList(),
    val rowInfo: Map<String, ImportRowInfo> = emptyMap(),
    // Import-level notes shown under the review dialog's subtitle.
    val notes: List<String> = emptyList(),
    // True when decoded from a klogg export (decided by content, not file name); drives the review's default mode.
    val fromKlogg: Boolean = false,
    val customColors: List<String> = emptyList(),
)

internal fun exportFiltersList(
    filters: List<SavedFilter>,
    folders: List<SavedFilterFolder> = emptyList(),
    includeEmptyFolders: Boolean = false,
    highlighterCustomColors: List<String> = emptyList(),
): String = buildString {
    val referencedFolderIds = filters.mapNotNullTo(linkedSetOf()) { it.folderId }
    val exportedFolders = if (includeEmptyFolders) folders else folders.filter { it.id in referencedFolderIds }
    appendLine("{")
    appendLine("  \"format\": \"$FILTER_LIBRARY_FORMAT\",")
    appendLine("  \"version\": $FILTER_LIBRARY_VERSION,")
    val exportedColors = normalizeHighlighterCustomColors(highlighterCustomColors)
    if (exportedColors.isNotEmpty()) {
        appendLine("  \"highlighterCustomColors\": [${exportedColors.joinToString(", ") { it.jsonStr() }}],")
    }
    appendLine("  \"folders\": [")
    exportedFolders.forEachIndexed { index, folder ->
        append("    {\"id\": ${folder.id.jsonStr()}, \"name\": ${folder.name.jsonStr()}}")
        if (index < exportedFolders.lastIndex) appendLine(",") else appendLine()
    }
    appendLine("  ],")
    appendLine("  \"filters\": ")
    append(exportFilterArray(filters).prependIndent("  "))
    appendLine()
    append("}")
}

private fun exportFilterArray(filters: List<SavedFilter>): String = buildString {
    appendLine("[")
    filters.forEachIndexed { i, sf ->
        appendLine("  {")
        appendLine("    \"id\": \"${sf.id}\",")
        appendLine("    \"name\": ${sf.name.jsonStr()},")
        appendLine("    \"levels\": [${sf.levels.joinToString(",") { "\"${it.key}\"" }}],")
        appendLine("    \"mode\": \"${sf.mode.name}\",")
        appendLine("    \"activeTags\": [${sf.activeTags.joinToString(",") { it.jsonStr() }}],")
        appendLine("    \"excludeTags\": [${sf.excludeTags.joinToString(",") { it.jsonStr() }}],")
        appendLine("    \"kwText\": ${sf.kwText.jsonStr()},")
        appendLine("    \"kwRegex\": ${sf.kwRegex},")
        appendLine("    \"kwHighlightEnabled\": ${sf.kwHighlightEnabled},")
        appendLine("    \"kwHighlightColor\": ${sf.kwHighlightColor.value.toString().jsonStr()},")
        appendLine("    \"excludeKw\": ${sf.excludeKw.jsonStr()},")
        appendLine("    \"excludeKwRegex\": ${sf.excludeKwRegex},")
        appendLine(
            "    \"highlighters\": [${
                sf.highlighters.joinToString(",") {
                    it.highlighterToken().jsonStr()
                }
            }],"
        )
        appendLine("    \"seqOn\": ${sf.seqOn},")
        appendLine("    \"kwInTag\": ${sf.kwInTag.jsonStr()},")
        appendLine("    \"kwInTagRegex\": ${sf.kwInTagRegex},")
        appendLine("    \"pkgPrefixes\": [${sf.pkgPrefixes.joinToString(",") { it.jsonStr() }}],")
        appendLine("    \"excludePkgPrefixes\": [${sf.excludePkgPrefixes.joinToString(",") { it.jsonStr() }}],")
        appendLine("    \"pidTidFilter\": ${sf.pidTidFilter.jsonStr()},")
        appendLine("    \"sequences\": [${sf.sequences.joinToString(",") { it.sequenceToken().jsonStr() }}],")
        appendLine(
            "    \"messageRules\": [${
                sf.messageRules.joinToString(",") {
                    it.messageRuleToken().jsonStr()
                }
            }],"
        )
        // Keep this a string rather than JSON null: older import readers accept only strings,
        // arrays, and booleans, and an empty folder id naturally means Ungrouped.
        appendLine("    \"folderId\": ${sf.folderId.orEmpty().jsonStr()},")
        appendLine("    \"favorite\": ${sf.favorite}")
        append("  }")
        if (i < filters.lastIndex) appendLine(",") else appendLine()
    }
    append("]")
}

private const val MAX_FILTER_IMPORT_BYTES = 8L * 1024 * 1024

/** Reads an import file, refusing anything past ~8 MB (a filter export or klogg config is a few KB). */
internal fun readFilterImportText(file: File): String {
    require(file.length() <= MAX_FILTER_IMPORT_BYTES) { "${file.name} is larger than 8 MB." }
    return file.readText()
}

internal fun decodeFilters(json: String): Result<List<SavedFilter>> = runCatching {
    when (val root = Json.parseToJsonElement(json)) {
        is JsonArray -> savedFiltersFromJson(root)
        is JsonObject -> root["filters"]?.jsonArray?.let(::savedFiltersFromJson).orEmpty()
        else -> emptyList()
    }
}

// A value of the wrong type (a number, null, a nested object) reads as absent: it costs that field or entry, not the import.
private fun JsonObject.stringField(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.literalField(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

private fun JsonObject.booleanField(key: String): Boolean = literalField(key) == true

private fun JsonObject.stringArrayField(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { element -> (element as? JsonPrimitive)?.takeIf { it.isString }?.content }.orEmpty()

private fun savedFiltersFromJson(array: JsonArray): List<SavedFilter> {
    val entries = array.filterIsInstance<JsonObject>()
    require(array.isEmpty() || entries.isNotEmpty()) { "No filters in this file." }
    return entries.mapNotNull { obj ->
        val name = obj.stringField("name") ?: return@mapNotNull null
        val id = obj.stringField("id")?.takeIf { it.isNotBlank() } ?: "sf${System.currentTimeMillis()}_${name.hashCode()}"
        val levels =
            obj.stringArrayField("levels").mapNotNull { c -> LogLevel.entries.find { it.key.toString() == c } }
                .toSet()
        val mode =
            runCatching { FilterMode.valueOf(obj.stringField("mode") ?: "TAGS") }
                .getOrElse { FilterMode.TAGS }
        val activeTags = obj.stringArrayField("activeTags").toSet()
        val excludeTags = obj.stringArrayField("excludeTags").toSet()
        val kwText = obj.stringField("kwText") ?: ""
        val kwRegex = obj.booleanField("kwRegex")
        val kwHighlightEnabled = obj.literalField("kwHighlightEnabled") != false
        val kwHighlightColor = obj.stringField("kwHighlightColor")
            ?.toULongOrNull()
            ?.let(::Color)
            ?: DEFAULT_KEYWORD_HIGHLIGHT_COLOR
        val excludeKw = obj.stringField("excludeKw") ?: ""
        val excludeKwRegex = obj.booleanField("excludeKwRegex")
        val highlighters = obj.stringArrayField("highlighters").mapNotNull { it.highlighterFromToken() }
        val seqOn = obj.literalField("seqOn") != false
        val kwInTag = obj.stringField("kwInTag") ?: ""
        val kwInTagRegex = obj.booleanField("kwInTagRegex")
        val pkgPrefixes = obj.stringArrayField("pkgPrefixes").toSet()
        val excludePkgPrefixes = obj.stringArrayField("excludePkgPrefixes").toSet()
        val pidTidFilter = obj.stringField("pidTidFilter") ?: ""
        val sequences = obj.stringArrayField("sequences").mapNotNull { it.sequenceFromToken() }
        val messageRules = obj.stringArrayField("messageRules").mapNotNull { it.messageRuleFromToken() }
        SavedFilter(
            id, name,
            levels.ifEmpty { LogLevel.entries.toSet() }, activeTags, kwText, kwRegex, mode,
            excludeTags, excludeKw, excludeKwRegex, highlighters, seqOn,
            kwInTag, kwInTagRegex, pkgPrefixes, pidTidFilter, sequences, messageRules,
            excludePkgPrefixes, kwHighlightEnabled, kwHighlightColor,
            folderId = obj.stringField("folderId")?.takeIf { it.isNotBlank() },
            favorite = obj.booleanField("favorite"),
        )
    }
}

/** Reads both the legacy flat array and the v2 library envelope. */
internal fun decodeFilterLibrary(json: String): Result<DecodedFilterLibrary> = runCatching {
    val element = Json.parseToJsonElement(json)
    if (element is JsonArray) {
        return@runCatching DecodedFilterLibrary(decodeFilters(json).getOrThrow())
    }
    val obj = element.jsonObject
    val filters = obj["filters"]?.jsonArray?.let(::savedFiltersFromJson).orEmpty()
    val folders = (obj["folders"] as? JsonArray).orEmpty().mapNotNull { folderElement ->
        val folder = folderElement as? JsonObject ?: return@mapNotNull null
        val id = (folder["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val name = (folder["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (id != null && name != null) SavedFilterFolder(id, name) else null
    }
    val customColors = (obj["highlighterCustomColors"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        .orEmpty()
    DecodedFilterLibrary(
        filters = filters,
        folders = folders,
        customColors = normalizeHighlighterCustomColors(customColors),
    )
}

/** Canonicalizes palette values to unique ARGB hex strings and applies the persisted setting cap. */
internal fun normalizeHighlighterCustomColors(raw: List<String>): List<String> = raw.asSequence()
    .mapNotNull(::parseHighlightHex)
    .map(::highlightColorHex)
    .distinct()
    .take(MAX_CUSTOM_HIGHLIGHT_COLORS)
    .toList()

/**
 * Decides by content, not extension, what an import file is: filter JSON (Indagium's own export) or
 * a klogg settings export (QSettings INI with a highlighter-set section). Anything else is an error
 * whose message the caller can show as is.
 */
internal fun decodeFilterImport(fileName: String, text: String): Result<DecodedFilterLibrary> {
    val body = text.removePrefix("\uFEFF").trimStart()
    val readError = IllegalArgumentException("Could not read filter file.")
    return when {
        body.startsWith("{") -> decodeFilterLibrary(body).recoverCatching { throw readError }
        looksLikeKloggSettings(body) -> runCatching {
            val klogg = importKloggHighlighters(body, fileName)
            require(klogg != null && klogg.sets.isNotEmpty()) { "No highlighter sets found in this klogg file." }
            DecodedFilterLibrary(
                filters = klogg.sets.map { it.filter },
                rowInfo = klogg.sets.associate { it.filter.id to ImportRowInfo(it.notes, it.skippedReason) },
                notes = klogg.notes,
                fromKlogg = true,
            )
        }
        body.startsWith("[") -> decodeFilterLibrary(body).recoverCatching { throw readError }
        else -> Result.failure(
            IllegalArgumentException("Unrecognised file: expected an Indagium filter .json or a klogg highlighter export (.conf)."),
        )
    }
}

internal fun buildImportRows(
    savedFilters: List<SavedFilter>,
    imported: List<SavedFilter>,
    rowInfo: Map<String, ImportRowInfo> = emptyMap(),
): List<ImportFilterReviewRow> {
    var usedNames = savedFilters.map { it.name.normalizedFilterName() }.toMutableSet()
    return imported.mapIndexed { idx, incoming ->
        val existing = savedFilters.firstOrNull { it.name.normalizedFilterName() == incoming.name.normalizedFilterName() }
        val rowId = "import_${System.nanoTime()}_$idx"
        val info = rowInfo[incoming.id] ?: ImportRowInfo()
        val row = when {
            info.skippedReason != null ->
                ImportFilterReviewRow(
                    rowId = rowId,
                    incoming = incoming,
                    action = ImportFilterAction.SKIP,
                    resolvedName = incoming.name,
                    skippedReason = info.skippedReason,
                )

            existing != null && existing.sameFilterPayloadAs(incoming) ->
                ImportFilterReviewRow(
                    rowId = rowId,
                    incoming = incoming,
                    action = ImportFilterAction.SKIP,
                    resolvedName = existing.name,
                    targetId = existing.id,
                    skippedReason = "identical",
                )

            existing != null -> {
                val renamed = uniqueName(incoming.name + " (imported)", usedNames)
                usedNames += renamed.normalizedFilterName()
                ImportFilterReviewRow(
                    rowId = rowId,
                    incoming = incoming,
                    action = ImportFilterAction.RENAME,
                    resolvedName = renamed,
                    targetId = existing.id,
                )
            }

            else -> {
                val name = uniqueName(incoming.name, usedNames)
                usedNames += name.normalizedFilterName()
                ImportFilterReviewRow(
                    rowId = rowId,
                    incoming = incoming,
                    action = ImportFilterAction.ADD,
                    resolvedName = name,
                )
            }
        }
        row.copy(notes = info.notes)
    }
}

internal fun ImportFilterReviewRow.withImportAction(savedFilters: List<SavedFilter>, action: ImportFilterAction): ImportFilterReviewRow =
    when (action) {
        ImportFilterAction.REPLACE -> if (targetId != null) copy(action = action) else this
        ImportFilterAction.SKIP -> copy(action = action)
        ImportFilterAction.RENAME ->
            copy(action = action, resolvedName = uniqueFilterName(savedFilters, incoming.name + " (imported)", targetId))
        ImportFilterAction.ADD -> if (targetId == null) copy(action = action) else this
    }

/** A row can contribute highlighters to the current filter iff it has some (identity to a saved filter is irrelevant there). */
internal fun ImportFilterReviewRow.hasHighlighters(): Boolean = incoming.highlighters.isNotEmpty()

/** The fields that make two highlighters "the same" when adding imported ones to a tab (id and on/off excluded). */
private data class HighlighterShape(
    val pattern: String,
    val regex: Boolean,
    val target: HighlightTarget,
    val tag: String?,
    val caseSensitive: Boolean,
    val wholeLine: Boolean,
    val textColor: Color?,
    val color: Color,
    val captureGroupsOnly: Boolean,
    val colorVariance: Int,
    val kloggStyle: Boolean,
    val backgroundEnabled: Boolean,
    val fontFamily: String?,
    val bold: Boolean?,
    val italic: Boolean?,
)

private fun Highlighter.shape() =
    HighlighterShape(
        pattern, regex, target, tag, caseSensitive, wholeLine, textColor, color, captureGroupsOnly, colorVariance,
        kloggStyle, backgroundEnabled, fontFamily, bold, italic,
    )

/** [incoming] with fresh ids, minus any whose shape is already in [existing] (or repeats earlier in [incoming]). */
internal fun newHighlightersFor(existing: List<Highlighter>, incoming: List<Highlighter>): List<Highlighter> {
    val seen = existing.mapTo(HashSet()) { it.shape() }
    return incoming.filter { seen.add(it.shape()) }.map { it.copy(id = newId("hl")) }
}

internal fun uniqueFilterName(savedFilters: List<SavedFilter>, baseName: String, targetId: String? = null): String {
    val used = savedFilters
        .filter { it.id != targetId }
        .map { it.name.normalizedFilterName() }
        .toMutableSet()
    return uniqueName(baseName.trim().ifBlank { "Imported filter" }, used)
}

internal fun uniqueNameAgainst(baseName: String, filters: List<SavedFilter>): String =
    uniqueName(baseName.trim().ifBlank { "Imported filter" }, filters.map { it.name.normalizedFilterName() }.toMutableSet())

internal fun uniqueName(baseName: String, usedNormalizedNames: MutableSet<String>): String {
    val cleanBase = baseName.trim().ifBlank { "Imported filter" }
    if (cleanBase.normalizedFilterName() !in usedNormalizedNames) return cleanBase
    var idx = 2
    while (true) {
        val candidate = "$cleanBase $idx"
        if (candidate.normalizedFilterName() !in usedNormalizedNames) return candidate
        idx += 1
    }
}

internal fun freshSavedFilterId(savedFilters: List<SavedFilter>): String = "sf${System.nanoTime()}_${savedFilters.size}"

private fun String.normalizedFilterName(): String = trim().lowercase()

private fun SavedFilter.sameFilterPayloadAs(other: SavedFilter): Boolean =
    copy(id = "", name = "") == other.copy(id = "", name = "")
