package com.indagium.codec

import androidx.compose.ui.graphics.Color
import com.indagium.model.*

// Tokens of a filter and its parts: sequences, message rules, highlighters and saved filters.

internal fun SequenceDef.sequenceToken(): String =
    listOf(
        id,
        matchText,
        isRegex.toString(),
        priority.toString(),
        color.value.toString(),
        enabled.toString(),
        tag.orEmpty(),
        endMatchText.orEmpty(),
        endIsRegex.toString(),
        endTag.orEmpty(),
        // Field 11 (Wave 2.1): thread-scoped ("async") sequences — appended last, same
        // append-last discipline as every other autosave token in this file. Empty string for
        // the (overwhelmingly common) unscoped case, matching the blank-means-null convention
        // every other optional field on this line already uses.
        scopeTid?.toString().orEmpty(),
    ).joinToString("|") { it.b64() }

internal fun String.sequenceFromToken(): SequenceDef? = runCatching {
    val parts = split("|").map { it.unb64() }
    if (parts.size < 10) return@runCatching null
    SequenceDef(
        id = parts[0],
        matchText = parts[1],
        isRegex = parts[2].toBoolean(),
        priority = parts[3].toIntOrNull() ?: 0,
        color = Color(parts[4].toULong()),
        enabled = parts[5].toBoolean(),
        tag = parts[6].takeIf { it.isNotBlank() },
        endMatchText = parts[7].takeIf { it.isNotBlank() },
        endIsRegex = parts[8].toBoolean(),
        endTag = parts[9].takeIf { it.isNotBlank() },
        // A pre-2.1 token has exactly 10 fields (no index 10 at all) — getOrNull degrades that
        // to null (unscoped), the same behavior every SequenceDef had before this field existed.
        scopeTid = parts.getOrNull(10)?.takeIf { it.isNotBlank() }?.toIntOrNull(),
    )
}.getOrNull()

internal fun MessageRule.messageRuleToken(): String =
    listOf(
        id,
        include.toString(),
        pattern,
        regex.toString(),
        tag.orEmpty(),
        packagePrefix.orEmpty(),
        enabled.toString(),
        target.name,
        mode.name,
    ).joinToString("|") { it.b64() }

internal fun String.messageRuleFromToken(): MessageRule? = runCatching {
    val parts = split("|").map { it.unb64() }
    if (parts.size < 7) return@runCatching null
    MessageRule(
        id = parts[0],
        include = parts[1].toBoolean(),
        pattern = parts[2],
        regex = parts[3].toBoolean(),
        tag = parts[4].takeIf { it.isNotBlank() },
        packagePrefix = parts[5].takeIf { it.isNotBlank() },
        enabled = parts[6].toBoolean(),
        target = if (parts.size > 7) runCatching { RuleTarget.valueOf(parts[7]) }.getOrElse { RuleTarget.MESSAGE } else RuleTarget.MESSAGE,
        mode = if (parts.size > 8) runCatching { FilterMode.valueOf(parts[8]) }.getOrElse { FilterMode.TAGS } else FilterMode.TAGS,
    )
}.getOrNull()

// Fields 0-4 are the original token; the rest were appended for whole-line/scoped/klogg-style
// highlighters (append-last versioning) and decode with getOrNull, so a five-field token from an
// older build restores as a plain match-only highlighter.
internal fun Highlighter.highlighterToken(): String = tokenFields(
    id,
    pattern,
    regex.toString(),
    color.value.toString(),
    on.toString(),
    wholeLine.toString(),
    target.name,
    tag.orEmpty(),
    caseSensitive.toString(),
    textColor?.value?.toString().orEmpty(),
    captureGroupsOnly.toString(),
    colorVariance.toString(),
    kloggStyle.toString(),
    backgroundEnabled.toString(),
    fontFamily.orEmpty(),
    bold?.toString().orEmpty(),
    italic?.toString().orEmpty(),
)

@Suppress("MagicNumber") // token field positions
internal fun String.highlighterFromToken(): Highlighter? = runCatching {
    val p = tokenFields()
    if (p.size < 5) return@runCatching null
    Highlighter(
        id = p[0],
        pattern = p[1],
        regex = p[2].toBoolean(),
        color = Color(p[3].toULong()),
        on = p[4].toBoolean(),
        wholeLine = p.getOrNull(5)?.toBoolean() ?: false,
        target = p.getOrNull(6)?.let { name -> HighlightTarget.entries.firstOrNull { it.name == name } }
            ?: HighlightTarget.ANY,
        tag = p.getOrNull(7)?.takeIf { it.isNotBlank() },
        caseSensitive = p.getOrNull(8)?.toBoolean() ?: false,
        textColor = p.getOrNull(9)?.takeIf { it.isNotBlank() }?.toULongOrNull()?.let { Color(it) },
        captureGroupsOnly = p.getOrNull(10)?.toBoolean() ?: false,
        colorVariance = p.getOrNull(11)?.toIntOrNull()?.coerceIn(0, 100) ?: 0,
        // Older complete tokens used non-null textColor as their only klogg marker. New tokens
        // always carry the explicit flag, so foreground-only native rules stay native.
        kloggStyle = p.getOrNull(12)?.toBooleanStrictOrNull() ?: (p.getOrNull(9)?.isNotBlank() == true),
        backgroundEnabled = p.getOrNull(13)?.toBooleanStrictOrNull() ?: true,
        fontFamily = p.getOrNull(14)?.takeIf { it.isNotBlank() },
        bold = p.getOrNull(15)?.toBooleanStrictOrNull(),
        italic = p.getOrNull(16)?.toBooleanStrictOrNull(),
    )
}.getOrNull()

internal fun SavedFilter.savedFilterToken(): String = tokenFields(
    id,
    name,
    levels.joinToString("") { it.key.toString() },
    activeTags.joinToString(",") { it.b64() },
    kwText,
    kwRegex.toString(),
    mode.name,
    excludeTags.joinToString(",") { it.b64() },
    excludeKw,
    excludeKwRegex.toString(),
    highlighters.joinToString(",") { it.highlighterToken().b64() },
    seqOn.toString(),
    kwInTag,
    kwInTagRegex.toString(),
    pkgPrefixes.joinToString(",") { it.b64() },
    pidTidFilter,
    sequences.joinToString(",") { it.sequenceToken().b64() },
    messageRules.joinToString(",") { it.messageRuleToken().b64() },
    excludePkgPrefixes.joinToString(",") { it.b64() },
    kwHighlightEnabled.toString(),
    kwHighlightColor.value.toString(),
    folderId.orEmpty(),
    favorite.toString(),
)

@Suppress("MagicNumber") // token field positions
internal fun String.savedFilterFromToken(): SavedFilter? = runCatching {
    val p = tokenFields()
    if (p.size < 18) return@runCatching null
    SavedFilter(
        id = p[0],
        name = p[1],
        levels = p[2].mapNotNull { key -> LogLevel.entries.find { it.key == key } }.toSet()
            .ifEmpty { LogLevel.entries.toSet() },
        activeTags = p[3].encodedSet(),
        kwText = p[4],
        kwRegex = p[5].toBoolean(),
        mode = runCatching { FilterMode.valueOf(p[6]) }.getOrElse { FilterMode.TAGS },
        excludeTags = p[7].encodedSet(),
        excludeKw = p[8],
        excludeKwRegex = p[9].toBoolean(),
        highlighters = p[10].encodedList().mapNotNull { it.highlighterFromToken() },
        seqOn = p[11].toBoolean(),
        kwInTag = p[12],
        kwInTagRegex = p[13].toBoolean(),
        pkgPrefixes = p[14].encodedSet(),
        pidTidFilter = p[15],
        sequences = p[16].encodedList().mapNotNull { it.sequenceFromToken() },
        messageRules = p[17].encodedList().mapNotNull { it.messageRuleFromToken() },
        excludePkgPrefixes = p.getOrNull(18)?.encodedSet() ?: emptySet(),
        kwHighlightEnabled = p.getOrNull(19)?.toBooleanStrictOrNull() ?: true,
        kwHighlightColor = p.getOrNull(20)?.toULongOrNull()?.let(::Color) ?: DEFAULT_KEYWORD_HIGHLIGHT_COLOR,
        folderId = p.getOrNull(21)?.takeIf { it.isNotBlank() },
        favorite = p.getOrNull(22)?.toBooleanStrictOrNull() ?: false,
    )
}.getOrNull()

internal fun SavedFilter.toFilter(): Filter = Filter(
    levels = levels,
    activeTags = activeTags,
    kwText = kwText,
    kwRegex = kwRegex,
    mode = mode,
    excludeTags = excludeTags,
    excludeKw = excludeKw,
    excludeKwRegex = excludeKwRegex,
    highlighters = highlighters,
    messageRules = messageRules,
    kwHighlightEnabled = kwHighlightEnabled,
    kwHighlightColor = kwHighlightColor,
    seqOn = seqOn,
    kwInTag = kwInTag,
    kwInTagRegex = kwInTagRegex,
    pkgPrefixes = pkgPrefixes,
    excludePkgPrefixes = excludePkgPrefixes,
    pidTidFilter = pidTidFilter,
    sequences = sequences,
)
