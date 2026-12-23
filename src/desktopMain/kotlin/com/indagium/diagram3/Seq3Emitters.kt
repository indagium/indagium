package com.indagium.diagram3

import com.indagium.debug.Json
import java.util.Base64

// ── Mermaid / PlantUML text emitters ────────────────────────────────────────────────────────
//
// Ported from `diagram/DiagramEmitters.kt` (282 lines): alias sanitization/dedup and per-dialect
// text escaping are copied essentially verbatim (they were already correct — see that file's own
// header for exactly why each escape exists). What's new for v3, because the model itself is new:
//   - one [Seq3Message] can draw as ONE arrow (collapsed, badged ×n) or MANY (every occurrence, or
//     first+last with an elision marker) depending on [Seq3Message.repeat] — see Seq3EmissionPlan.kt,
//     which plans the rows both this text and the canvas draw;
//   - [Seq3Kind.NOTE] messages render as a note, never an arrow;
//   - a null [Seq3Message.toLifelineId] renders as a dashed "needs target" stub instead of being
//     silently dropped — see the design spec's §04 "Unresolved messages draw as a dashed amber
//     stub ... never as nothing" (text dialects have no dashed-line primitive worth the trouble,
//     so both emit the same "Note ... needs target" convention `diagram.DiagramEmitters` used for
//     its own `DiagramMessage.targetless`);
//   - [Seq3Fragment]s are semantic (a user explicitly picked loop/alt/opt/par), so both dialects
//     emit the dialect's REAL nested block for it — unlike `diagram.DiagramFrame`, which was a
//     colorless auto-detected bracket and deliberately avoided Mermaid's semantic block syntax
//     (see that file's header comment). Nesting still needs the same clamp-to-parent normalization
//     `diagram.DiagramEmitters`' `normalizeFramesForNesting` used for PlantUML, generalized here to
//     both dialects since both now open real nested blocks.

private val NON_IDENTIFIER_CHAR = Regex("[^A-Za-z0-9_]")
private const val ALIAS_SUFFIX_START = 2

/*
 * These comments are intentionally part of the source, rather than the note header.  The header
 * tells us which document produced a fence; a line marker tells the importer which *piece* of the
 * document a hand edit belongs to.  Mermaid ignores %% comments and PlantUML ignores apostrophe
 * comments.  Keep the payload small and versioned: it is an identity hint, never an alternative
 * serialization of the document (the note codec remains that serialization).
 */
private fun seq3SourceMarker(type: String, id: String, entryId: Int? = null, role: String? = null): String {
    val payload = buildMap<String, Any?> {
        put("t", type)
        put("id", id)
        entryId?.let { put("entry", it) }
        role?.let { put("role", it) }
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(Json.encode(payload).toByteArray(Charsets.UTF_8))
}

private fun StringBuilder.appendSeq3SourceMarker(
    dialect: Seq3Dialect,
    type: String,
    id: String,
    entryId: Int? = null,
    role: String? = null,
    indent: String = "",
) {
    append(indent).append(if (dialect == Seq3Dialect.MERMAID) "%%" else "'")
        .append(" indagium-seq3:v1 ").append(seq3SourceMarker(type, id, entryId, role)).append('\n')
}

// Sanitizes every lifeline's id into a valid `[A-Za-z0-9_]` alias (both dialects accept the same
// charset) and dedupes with a numeric suffix — done once over the whole list so two lifelines that
// only differ in punctuation can never collide silently into the same alias.
private fun sanitizedAliases(lifelines: List<Seq3Lifeline>): List<String> {
    val used = HashSet<String>()
    return lifelines.map { lifeline ->
        val seed = lifeline.id.ifBlank { lifeline.name }
        var base = seed.replace(NON_IDENTIFIER_CHAR, "_")
        if (base.isEmpty() || base[0].isDigit()) base = "p$base"
        var candidate = base
        var suffix = ALIAS_SUFFIX_START
        while (!used.add(candidate)) {
            candidate = "${base}_$suffix"
            suffix++
        }
        candidate
    }
}

// Single pass over the ORIGINAL text, never re-scanning generated output — see
// `diagram.DiagramEmitters.mermaidEscape`'s own doc for why order matters here.
private fun mermaidEscape(text: String): String {
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val sb = StringBuilder(normalized.length)
    for (c in normalized) {
        when (c) {
            '\n' -> sb.append("<br/>")
            ';' -> sb.append("#59;")
            '#' -> sb.append("#35;")
            ':' -> sb.append("#58;")
            '<' -> sb.append("#60;")
            '>' -> sb.append("#62;")
            '"' -> sb.append("#34;")
            '`' -> sb.append("#96;")
            else -> sb.append(c)
        }
    }
    return sb.toString()
}

private fun plantUmlEscape(text: String): String {
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val sb = StringBuilder(normalized.length)
    for (c in normalized) {
        when (c) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            else -> sb.append(c)
        }
    }
    return sb.toString()
}

// '×' (U+00D7) isn't in either dialect's escaped charset, so it's appended AFTER escaping the
// label itself — this only ever wraps a repeat-collapse count, never user text.
private fun repeatSuffix(count: Int): String = if (count > 1) " ×$count" else ""

/** Mermaid has no lost/found primitive (this file's own header: "text dialects have no
 *  dashed-line primitive worth the trouble") — LOST/FOUND keep the same stub-note fallback shape
 *  as a genuinely unresolved message ([Seq3Emission.Stub] covers both), but a resolved lost/found
 *  message must not be called "needs target", so the suffix says what actually happened. */
private fun mermaidNeedsTargetSuffix(kind: Seq3Kind): String = when (kind) {
    Seq3Kind.LOST -> " · lost"
    Seq3Kind.FOUND -> " · found"
    else -> " · needs target"
}

/** PlantUML has REAL grammar for this (verified against plantuml.com's own "Incoming and outgoing
 *  messages" section, not trusted from memory): `[o->` draws an arrow FROM a filled-circle gate on
 *  the left edge INTO a participant (found), and `->o]` draws an arrow FROM a participant OUT to a
 *  filled-circle gate on the right edge (lost). An ordinary still-unresolved CALL/RETURN/ASYNC/SELF
 *  has no such real syntax to reach for, so it keeps the plain "note right of" fallback. */
private fun plantUmlStubLine(kind: Seq3Kind, alias: String, label: String): String = when (kind) {
    Seq3Kind.LOST -> "$alias ->o]: ${plantUmlEscape(label)}"
    Seq3Kind.FOUND -> "[o-> $alias: ${plantUmlEscape(label)}"
    else -> "note right of $alias: ${plantUmlEscape(label)} · needs target"
}

/** The column indices of the lifelines one row touches. */
private fun emissionParticipants(row: Seq3Emission, plan: Seq3EmissionPlan): List<Int> = when (row) {
    is Seq3Emission.Arrow -> listOf(plan.lifelineIndex.getValue(row.fromLifelineId), plan.lifelineIndex.getValue(row.toLifelineId))
    is Seq3Emission.Stub, is Seq3Emission.Note, is Seq3Emission.Elision -> listOf(plan.lifelineIndex.getValue(row.fromLifelineId))
}

// ── Fragment labels ──────────────────────────────────────────────────────────────────────────

private fun fragmentLabel(fragment: Seq3Fragment): String = fragment.label.ifBlank { fragment.kind.name.lowercase() }

// [mermaidFragmentOpenLines]'s non-GROUP branch and [plantUmlFragmentOpenLines] both already write
// the kind keyword themselves before appending a label — unlike [fragmentLabel] above (kept as-is
// for Seq3Layout.fragmentBoxFrom parity and the GROUP `Note over` line below, where the kind word
// is NOT otherwise shown, so falling back to it there is correct), reusing that ifBlank fallback
// at either of THESE two call sites doubled the kind word into "alt alt" / "loop loop" for a
// fragment with a blank label. A blank label must render as the bare keyword instead — no trailing
// separator either, so "alt", never "alt " or "alt alt".
private fun fragmentKeywordLine(kind: Seq3FragmentKind, label: String, escape: (String) -> String): String {
    val keyword = kind.name.lowercase()
    return if (label.isBlank()) keyword else "$keyword ${escape(label)}"
}

// ── Fragment open lines (WP12, WP11, WP17) ──────────────────────────────────────────────────
//
// Every [Seq3FragmentKind] except the members of [MERMAID_FALLBACK_FRAGMENT_KINDS] is a real UML
// 2.x combined-fragment operator that BOTH dialects accept the same bare way: `kind.name.lowercase()`
// plus the label, closed by a plain `end`. The dialects diverge on that fallback set:
//   - PlantUML needs no special case for GROUP: it invented `group <label>` for exactly this.
//     NEG/STRICT/CONSIDER/IGNORE (WP11) are represented as `group <operator> <label>` fallback
//     blocks because PlantUML does not accept those UML operator names as bare sequence keywords.
//     REF (WP17) is the member of this set that needs a different PlantUML-side special case —
//     `plantUmlFragmentOpenLines`'s own doc covers the real `ref over A, B : label` syntax and why
//     its bracket also skips the generic `end` line below.
//   - Mermaid has no equivalent for any of the six, and the bare word is a MERMAID PARSE ERROR for
//     every one of them (its sequence-diagram grammar has keywords for only
//     `loop/alt/else/opt/par/and/critical/option/break/rect`, and no `ref` construct at all). There
//     is nothing to fall back to but `rect rgb(...)` (still closed by a plain `end`, so the
//     open/close bracket machinery below is untouched) wrapping a `Note over`. For GROUP the note
//     carries just the label (GROUP has no operator word worth showing — see [Seq3FragmentKind]'s
//     own doc). For the five real operators (WP11's four plus WP17's REF) the note carries the
//     operator word too (`fragmentKeywordLine`, the SAME "keyword + label, no doubling for a blank
//     label" formatting the real-operator branch below uses) — dropping it there would silently
//     erase the one thing that made picking NEG/CONSIDER/REF over LOOP/GROUP meaningful, since
//     Mermaid's rendered diagram can no longer say so itself.
//
// GROUP was the FIRST fragment kind that needed a per-dialect branch, so the branch lives in its
// own function per dialect rather than as a special case bolted onto a shared `kind.name.lowercase()`
// call. DO NOT collapse [mermaidFragmentOpenLines] back into [plantUmlFragmentOpenLines]'s shape —
// a future reader who notices they mostly produce "one open line per fragment" will be tempted to
// "unify" them, and that would silently regress GROUP's (and now NEG/STRICT/CONSIDER/IGNORE's, and
// now REF's real `ref over` syntax) output back into a parse error or the wrong PlantUML keyword.

private const val FALLBACK_RECT_COLOR = "rgb(240, 240, 240)"

/** Fragment kinds whose Mermaid rendering has no real keyword to fall back on — see this section's
 *  own header for the per-kind reasoning. [Seq3FragmentKind.GROUP] started this set (WP12); WP11
 *  adds the four real UML operators Mermaid's grammar simply never grew a keyword for. WP17 adds
 *  [Seq3FragmentKind.REF] for the same "no keyword" reason — Mermaid's sequence-diagram grammar
 *  has no `ref` construct at all, real or otherwise, so a bare `ref Retry` would be as much a
 *  Mermaid PARSE ERROR as a bare `group`/`neg` — but REF is NOT like the other four WP11 members
 *  in one respect: it still falls into the "carries the operator word too" branch below rather
 *  than GROUP's bare-label branch, since REF (unlike GROUP) IS a real UML operator whose word is
 *  worth keeping visible after the degradation, exactly like NEG/STRICT/CONSIDER/IGNORE. */
private val MERMAID_FALLBACK_FRAGMENT_KINDS = setOf(
    Seq3FragmentKind.GROUP,
    Seq3FragmentKind.NEG,
    Seq3FragmentKind.STRICT,
    Seq3FragmentKind.CONSIDER,
    Seq3FragmentKind.IGNORE,
    Seq3FragmentKind.REF,
)

/** The participant span a fragment's OWN bracket range touches — same idea as [noteSpan], but
 *  computed from a resolved [Seq3Bracket.range] (index space) instead of a note's raw messageIds,
 *  since a fallback fragment's Mermaid `Note over` must span exactly what the bracket itself spans,
 *  not the fragment's un-clamped [Seq3Fragment.messageIds]. */
private fun bracketSpan(bracket: Seq3Bracket, plan: Seq3EmissionPlan, aliases: List<String>): String {
    val touched = bracket.range.flatMap { emissionParticipants(plan.rows[it], plan) }.distinct().sorted()
    if (touched.isEmpty()) return aliases.getOrElse(0) { "p0" }
    val lo = aliases.getOrElse(touched.first()) { "p${touched.first()}" }
    val hi = aliases.getOrElse(touched.last()) { "p${touched.last()}" }
    return if (lo == hi) lo else "$lo,$hi"
}

/** Mermaid's open line(s) for one fragment bracket. Every kind but the [MERMAID_FALLBACK_FRAGMENT_KINDS]
 *  members is one line; a fallback kind is two (`rect` + `Note over`) — see this section's own
 *  header for why, and for why GROUP's note carries only the label while the other five fallback
 *  kinds (WP11's four plus WP17's REF) also carry the operator word. Lines carry no indentation or
 *  trailing newline; the caller applies both, same as every other emitted line in [toMermaid]. */
private fun mermaidFragmentOpenLines(bracket: Seq3Bracket, plan: Seq3EmissionPlan, aliases: List<String>): List<String> {
    val fragment = bracket.fragment
    return if (fragment.kind in MERMAID_FALLBACK_FRAGMENT_KINDS) {
        val noteText = if (fragment.kind == Seq3FragmentKind.GROUP) {
            mermaidEscape(fragmentLabel(fragment))
        } else {
            fragmentKeywordLine(fragment.kind, fragment.label, ::mermaidEscape)
        }
        listOf(
            "rect $FALLBACK_RECT_COLOR",
            "Note over ${bracketSpan(bracket, plan, aliases)}: $noteText",
        )
    } else {
        listOf(fragmentKeywordLine(fragment.kind, fragment.label, ::mermaidEscape))
    }
}

/** PlantUML's open line for one fragment bracket.
 *
 * PlantUML has a native `group <label>` block, but its sequence grammar does not accept the UML
 * interaction operators NEG/STRICT/CONSIDER/IGNORE as bare block keywords. Keep those operators
 * visible by degrading them to labelled group blocks (`group neg <label>`, etc.). This is a valid
 * PlantUML construct and, unlike silently dropping the operator, preserves the semantic intent in
 * exported source. GROUP itself already has the same `group <label>` shape. REF is the one special
 * case: its real PlantUML syntax is `ref over A, B : label`, a standalone statement rather than a
 * block (confirmed against PlantUML's sequence-diagram documentation), so it must not receive a
 * closing `end`. [plan]/[aliases] are only needed for REF's participant span. */
private fun plantUmlFragmentOpenLines(bracket: Seq3Bracket, plan: Seq3EmissionPlan, aliases: List<String>): List<String> {
    val fragment = bracket.fragment
    return when (fragment.kind) {
        Seq3FragmentKind.REF -> listOf("ref over ${bracketSpan(bracket, plan, aliases)} : ${plantUmlEscape(fragmentLabel(fragment))}")
        Seq3FragmentKind.NEG,
        Seq3FragmentKind.STRICT,
        Seq3FragmentKind.CONSIDER,
        Seq3FragmentKind.IGNORE,
        -> listOf(plantUmlGroupFallbackLine(fragment))
        else -> listOf(fragmentKeywordLine(fragment.kind, fragment.label, ::plantUmlEscape))
    }
}

/** Fallback for UML interaction operators that PlantUML does not expose as sequence keywords. */
private fun plantUmlGroupFallbackLine(fragment: Seq3Fragment): String {
    val operator = fragment.kind.name.lowercase()
    return if (fragment.label.isBlank()) {
        "group $operator"
    } else {
        "group $operator ${plantUmlEscape(fragment.label)}"
    }
}

// ── Fragment operand dividers (WP5) ─────────────────────────────────────────────────────────
//
// [Seq3Fragment.elseOperands] is UML's InteractionOperand list minus operand zero (see that
// field's own doc) — this renders the divider that separates each of THOSE operands from the one
// before it. Operand zero needs no divider of its own: the fragment's OPEN line, just above,
// already puts its guard exactly where UML puts operand zero's.
//
// The divider keyword is dialect- AND kind-dependent, not just dialect-dependent — the same
// "genuinely disagree" situation [mermaidFragmentOpenLines]'s own header describes for GROUP:
//   ALT       -> `else <guard>` in BOTH dialects (UML's own default, which Mermaid borrows too).
//   PAR       -> `and <guard>` in Mermaid (its own keyword for a parallel branch) but
//                `else <guard>` in PlantUML (PlantUML has no `and`; every divided operator reuses
//                `else`).
//   CRITICAL  -> `option <guard>` in Mermaid; `else <guard>` in PlantUML, which has no dedicated
//                CRITICAL divider keyword but can preserve the operand boundary with its generic
//                alternative syntax.
//   everything else (OPT/LOOP/BREAK/GROUP) -> no divider in EITHER dialect: UML gives OPT/LOOP/
//                BREAK exactly one operand, and GROUP isn't a UML combined-fragment operator at
//                all (see [Seq3FragmentKind]'s own doc) — so a stray `elseOperands` entry left
//                behind by a kind change (preserved on purpose, see that field's own doc) is
//                simply never rendered for any of them.
//
// DO NOT fold these two into one `when (dialect)` helper — same reasoning as
// [mermaidFragmentOpenLines]'s own header: PAR and CRITICAL genuinely disagree between dialects,
// so a "unified" version would just relocate the per-dialect branch one level down instead of
// removing it, while making it easy to miss the dialect-specific CRITICAL spelling.

/** Shared keyword+guard formatting only — NOT a dialect branch (see the header above for why the
 *  two functions below stay separate). Mirrors [fragmentKeywordLine]'s "a blank label leaves the
 *  bare keyword, no trailing separator" rule for the same reason: a guard is user-typed text and
 *  can be blank. */
private fun operandDividerLine(keyword: String, guard: String, escape: (String) -> String): String =
    if (guard.isBlank()) keyword else "$keyword ${escape(guard)}"

/** Mermaid's divider line for one [Seq3Operand] belonging to a fragment of [kind], or null when
 *  [kind] has no Mermaid divider at all (every kind but ALT/PAR/CRITICAL — see this section's own
 *  header table). */
private fun mermaidFragmentDividerLine(kind: Seq3FragmentKind, guard: String): String? = when (kind) {
    Seq3FragmentKind.ALT -> operandDividerLine("else", guard, ::mermaidEscape)
    Seq3FragmentKind.PAR -> operandDividerLine("and", guard, ::mermaidEscape)
    Seq3FragmentKind.CRITICAL -> operandDividerLine("option", guard, ::mermaidEscape)
    else -> null
}

/** PlantUML's divider line for one [Seq3Operand] belonging to a fragment of [kind], or null when
 *  [kind] has no PlantUML divider. CRITICAL uses the generic `else` divider because PlantUML has
 *  no dedicated `critical` divider keyword. */
private fun plantUmlFragmentDividerLine(kind: Seq3FragmentKind, guard: String): String? = when (kind) {
    Seq3FragmentKind.ALT -> operandDividerLine("else", guard, ::plantUmlEscape)
    Seq3FragmentKind.PAR -> operandDividerLine("else", guard, ::plantUmlEscape)
    Seq3FragmentKind.CRITICAL -> operandDividerLine("else", guard, ::plantUmlEscape)
    else -> null
}

/** One resolved divider: the (normalized, clamped) bracket it opens inside, and the operand
 *  supplying its guard text. Carries the bracket rather than just the fragment so the emit loop
 *  can key its dialect-specific divider-line lookup on [Seq3Bracket.fragment].kind without a
 *  second pass back through [Seq3EmissionPlan.fragmentBrackets]' output. */
private class Seq3OperandDivider(val bracket: Seq3Bracket, val operand: Seq3Operand)

/** [Seq3Operand.startsAtMessageId]/[Seq3Operand.startsAtOccurrenceEntryId] resolved to an emission
 *  index — the same two-field occurrence-pinning contract [delayAnchorIndex] resolves for
 *  [Seq3Delay], reused here for the pinned branch, but NOT for the fallback: a [Seq3Delay] anchors
 *  AFTER its message's LAST drawn row ([Seq3EmissionPlan.lastIndexByMessage]), while
 *  [Seq3Operand.startsAtMessageId]'s own doc says the operand begins AT the FIRST drawn row of its
 *  anchor message, so the un-pinned fallback here is [Seq3EmissionPlan.firstIndexByMessage]. */
private fun operandAnchorIndex(operand: Seq3Operand, plan: Seq3EmissionPlan): Int? =
    operand.startsAtOccurrenceEntryId
        ?.let { entryId -> plan.indexByOccurrence[Seq3OccurrenceRef(operand.startsAtMessageId, entryId)] }
        ?: plan.firstIndexByMessage[operand.startsAtMessageId]

/**
 * Resolves every bracket's [Seq3Fragment.elseOperands] to the row index their divider is
 * written at.
 *
 * THE TRAP: [brackets] must be the NORMALIZED, CLAMPED output of [Seq3EmissionPlan.fragmentBrackets] —
 * never a fragment's own raw row range — because two fragments that CROSS rather than nest get one
 * of their ends clamped to the other's by that function. Resolving an operand against the raw,
 * un-clamped bounds would let its divider land past the CLAMPED end, i.e. AFTER the `end` line
 * already written for that bracket — malformed in both dialects, and neither emitter
 * validates its own output, so this fails completely silently. Below, `index !in bracket.range`
 * reads the clamped [Seq3Bracket.range] for exactly this reason. Dedicated coverage:
 * `aDividerOnACrossingFragmentIsClampedAwayRatherThanEmittedAfterEnd` in Seq3EmitterTest.kt.
 *
 * The remaining rules, applied in order, each a real pitfall rather than defensive filler:
 *   - an unresolved anchor (a stale/dangling `startsAtMessageId`) drops the divider — the same
 *     "a stale anchor drops silently, never fails the whole emission" contract [Seq3Delay]'s own
 *     doc (and [delayAnchorIndex]'s fallback) already establish for a sibling anchor type.
 *   - an index equal to the bracket's own start is operand zero's own row — no divider belongs
 *     there; [Seq3Fragment.label] already carries operand zero's guard on the OPEN line.
 *   - ties (two operands resolving to the SAME index — e.g. a guard describing an intentionally
 *     EMPTY branch immediately followed by another) are NOT deduplicated: both are stated user
 *     intent, and [List.sortedBy] is a stable sort, so [Seq3Fragment.elseOperands]' own declared
 *     order survives as the tiebreak with no extra comparator key needed.
 */
private fun operandDividersByAnchor(brackets: List<Seq3Bracket>, plan: Seq3EmissionPlan): Map<Int, List<Seq3OperandDivider>> {
    val resolved = ArrayList<Pair<Int, Seq3OperandDivider>>()
    brackets.forEach { bracket ->
        bracket.fragment.elseOperands.forEach { operand ->
            val index = operandAnchorIndex(operand, plan) ?: return@forEach
            if (index !in bracket.range) return@forEach
            if (index == bracket.range.first) return@forEach
            resolved += index to Seq3OperandDivider(bracket, operand)
        }
    }
    return resolved.sortedBy { it.first }.groupBy({ it.first }, { it.second })
}

// ── Notes ────────────────────────────────────────────────────────────────────────────────────
//
// A note anchors right after the LAST emission of the LAST message it references, and its span
// covers every lifeline any of its referenced messages actually touched — the same idea as
// `diagram.DiagramEmitters.mermaidNoteSpan`, generalized to a multi-message selection instead of
// one frame.

private fun noteAnchorIndex(note: Seq3Note, plan: Seq3EmissionPlan): Int? =
    note.messageIds.mapNotNull { plan.lastIndexByMessage[it] }.maxOrNull()

private fun noteSpan(note: Seq3Note, plan: Seq3EmissionPlan, aliases: List<String>): String {
    val touched = note.messageIds.flatMap { id ->
        val start = plan.firstIndexByMessage[id]
        val end = plan.lastIndexByMessage[id]
        if (start == null || end == null) emptyList() else (start..end).flatMap { emissionParticipants(plan.rows[it], plan) }
    }.distinct().sorted()
    if (touched.isEmpty()) return aliases.getOrElse(0) { "p0" }
    val lo = aliases.getOrElse(touched.first()) { "p${touched.first()}" }
    val hi = aliases.getOrElse(touched.last()) { "p${touched.last()}" }
    return if (lo == hi) lo else "$lo,$hi"
}

// ── Time-gap markers (WP11) ──────────────────────────────────────────────────────────────────
//
// A [Seq3Delay] is anchored to the emission right after its [Seq3Delay.afterMessageId]'s LAST
// drawn row — same anchor rule [noteAnchorIndex] already uses for a [Seq3Note], reused here rather
// than duplicated. What differs is what gets WRITTEN, and the two dialects genuinely differ here:
//
//   - PlantUML has real delay syntax — `...label...` — a construct with no participant of its own,
//     drawn as a plain divider across the WHOLE diagram (matching Seq3Layout.kt's Seq3DelayBox,
//     which also spans the full diagram width, not just the lifelines a nearby message touched).
//   - Mermaid has NO delay or spacer construct at all. There is nothing to fall back to but its
//     own `Note over` — spanning the FIRST and LAST participant column (not just the ones the
//     anchor message touched, the way [noteSpan] does for an ordinary [Seq3Note]) so the note
//     visually reads as a full-width divider too.
//
// DO NOT "unify" these two branches into one shared line-builder: a future reader who notices they
// both ultimately produce one line of text per delay will be tempted to, and that would silently
// throw away PlantUML's own delay syntax in favor of a note — a real semantic downgrade, not a
// harmless refactor. (For context: standard UML models elapsed time as a DurationConstraint,
// which neither dialect implements — being dialect-specific here is the necessary consequence of
// that gap, not sloppiness that should be cleaned up.)

// User-observed correction: this used to always resolve to the message's LAST emitted occurrence
// (`lastIndexByMessage`), regardless of which specific occurrence a delay was actually anchored to
// — right-clicking the FIRST of several repeated occurrences of a message and choosing "Insert
// delay after this" still exported the `...` (PlantUML) / gap note (Mermaid) after the LAST one.
// `afterOccurrenceEntryId` (null for every delay created before that field existed) now resolves
// through the same `indexByOccurrence` map fragment/note boundary lookups already use, falling
// back to `lastIndexByMessage` when it's null or names an occurrence that plan no longer emits
// (hidden, or the row simply doesn't repeat that many times any more).
private fun delayAnchorIndex(delay: Seq3Delay, plan: Seq3EmissionPlan): Int? =
    delay.afterOccurrenceEntryId
        ?.let { entryId -> plan.indexByOccurrence[Seq3OccurrenceRef(delay.afterMessageId, entryId)] }
        ?: plan.lastIndexByMessage[delay.afterMessageId]

private fun delaySpan(aliases: List<String>): String {
    val first = aliases.firstOrNull() ?: return "p0"
    val last = aliases.lastOrNull() ?: first
    return if (first == last) first else "$first,$last"
}

// ── State invariants (WP18) ─────────────────────────────────────────────────────────────────
//
// Neither dialect has a StateInvariant construct — both degrade to a note anchored on the ONE
// lifeline the promoted capture's message logged from ([Seq3Message.fromLifelineId], per
// [Seq3StateInvariant]'s own doc), consistent with how a [Seq3Delay]/[Seq3FragmentKind.GROUP]
// already degrade to a note when their own dialect has nothing better for them either. Braces
// around the value (`{captureName=value}`) are UML's own state-invariant/guard notation — reusing
// them here is what keeps the degraded form visually distinguishable from an ordinary note, so a
// reader of the exported text alone can still tell "this is a state assertion" from "this is a
// comment" (this deliverable's own brief).
//
// Unlike [Seq3Delay]/[Seq3Note] (one document-wide anchor each, because their own text is a single
// constant), a state invariant is anchored at EVERY emission index that draws its message — the
// row's PER-OCCURRENCE value is the whole point, the identical rule [Seq3StateInvariantBox]
// (Seq3Layout.kt) already applies to the canvas/PNG counterpart of this same marker.

private data class Seq3StateInvariantLine(val invariantId: String, val lifelineIdx: Int, val text: String)

/**
 * Resolves ONE [Seq3StateInvariant] to the `(emission index, line)` pairs it draws — see this
 * section's own header for the "every drawn row, not just one anchor" reasoning. Mirrors
 * `buildStateInvariantBoxes` (Seq3Layout.kt) exactly: same "one row standing for MORE occurrences
 * than it drew needs [collapsedStateInvariantValue]'s summary, everything else is a plain
 * per-occurrence lookup" rule, just walking [Seq3EmissionPlan.rows] instead of already-placed
 * row geometry.
 *
 * A dangling [Seq3StateInvariant.messageId] (names no message in the document, or one whose
 * `fromLifelineId` is hidden/unresolvable) or a [Seq3StateInvariant.captureName] no longer present
 * on any visible occurrence both resolve to an empty list — the same "never throw" contract
 * `buildStateInvariantBoxes` documents for itself.
 */
private fun stateInvariantLinesForOne(
    invariant: Seq3StateInvariant,
    messagesById: Map<String, Seq3Message>,
    emissionIndicesByMessage: Map<String, List<Int>>,
    plan: Seq3EmissionPlan,
): List<Pair<Int, Seq3StateInvariantLine>> {
    val message = messagesById[invariant.messageId] ?: return emptyList()
    val lifelineIdx = plan.lifelineIndex[message.fromLifelineId] ?: return emptyList()
    val indices = emissionIndicesByMessage[invariant.messageId].orEmpty()
    val visibleOccurrences = message.occurrences.filter { it.visibility == Seq3Visibility.VISIBLE }
    // See this section's own header / buildStateInvariantBoxes' identical doc for exactly why this
    // predicate (not a per-emission-type `when`) is the right "does this one row stand for more
    // than one occurrence" test.
    val collapsed = indices.size == 1 && visibleOccurrences.size > 1
    return indices.mapNotNull { index ->
        val text = if (collapsed) {
            collapsedStateInvariantValue(invariant.captureName, visibleOccurrences)
        } else {
            val entryId = plan.rows[index].entryId ?: return@mapNotNull null
            visibleOccurrences.firstOrNull { it.entryId == entryId }?.captureValues?.get(invariant.captureName)
        } ?: return@mapNotNull null
        index to Seq3StateInvariantLine(invariant.id, lifelineIdx, "${invariant.captureName}=$text")
    }
}

/** Every VISIBLE [Seq3Document.stateInvariants], resolved and grouped by the row index each
 *  line is written at. */
private fun stateInvariantLinesByAnchor(document: Seq3Document, plan: Seq3EmissionPlan): Map<Int, List<Seq3StateInvariantLine>> {
    if (document.stateInvariants.isEmpty()) return emptyMap()
    val emissionIndicesByMessage = plan.rows.withIndex().groupBy({ it.value.messageId }, { it.index })
    return document.stateInvariants
        .filter { it.visibility == Seq3Visibility.VISIBLE }
        .flatMap { invariant -> stateInvariantLinesForOne(invariant, plan.messagesById, emissionIndicesByMessage, plan) }
        .groupBy({ it.first }, { it.second })
}

// ── Activation bars (WP3) ────────────────────────────────────────────────────────────────────

/** Activation spans grouped by their start and end row index. */
private class Seq3ActivationMaps(val activateAt: Map<Int, List<Seq3ActivationSpan>>, val deactivateAt: Map<Int, List<Seq3ActivationSpan>>)

/**
 * Empty maps, and so byte-identical output, when the document neither shows activations nor has a
 * manual bar. The filter cannot drop anything (every span is built from these rows' indices); it is
 * there because half a span — an `activate` with no matching `deactivate`, or the reverse — is a
 * Mermaid PARSE ERROR, so dropping the whole span is the only acceptable failure.
 */
private fun activationMaps(plan: Seq3EmissionPlan): Seq3ActivationMaps {
    val spans = plan.activationSpans(selfStaysOnSender = false).filter { it.startIndex in plan.rows.indices && it.endIndex in plan.rows.indices }
    return Seq3ActivationMaps(spans.groupBy { it.startIndex }, spans.groupBy { it.endIndex })
}

/**
 * The `activate <alias>` / `deactivate <alias>` lines of row [i]. Both dialects have this construct.
 *
 * Deliberately NOT the `->>+`/`-->>-` activate-shorthand suffix both dialects also support: a
 * separate line is dialect-symmetric and never touches the arrow tokens.
 *
 * Within each of the three groups below, spans are ordered by [Seq3ActivationSpan.depth] — deactivate
 * deepest-first, activate shallowest-first. The order of the groups is not cosmetic: getting it wrong
 * is either "a bar nests where it shouldn't" or "Mermaid refuses to parse the output":
 *   1. **deactivate spans that opened on an earlier row** (`startIndex < i`). A `RETURN` that
 *      closes a bar on some lifeline L, immediately followed by a fresh `CALL` re-entering L, must
 *      close the old bar before opening the new one: emitting `activate L` first would nest the
 *      new bar inside the one that just ended, drawing a bar the source diagram never showed.
 *   2. **activate spans opening at [i].**
 *   3. **deactivate spans that ALSO opened at [i]** (`startIndex == endIndex == i`) — a
 *      zero-length span, the ordinary case for a trailing or leaf call. It cannot be closed before
 *      its own open has been written: a `deactivate` for a bar that was never opened is rejected
 *      by Mermaid, which tracks activation as a real stack.
 */
private fun activationLines(source: Seq3SourceContext, i: Int): List<String> {
    val (zeroLength, closingOlder) = source.activations.deactivateAt[i].orEmpty().partition { it.startIndex == i }
    val changes = closingOlder.sortedByDescending { it.depth }.map { false to it } +
        source.activations.activateAt[i].orEmpty().sortedBy { it.depth }.map { true to it } +
        zeroLength.sortedByDescending { it.depth }.map { false to it }
    return changes.mapNotNull { (activate, span) ->
        val alias = source.plan.lifelineIndex[span.lifelineId]?.let { source.aliases.getOrNull(it) } ?: return@mapNotNull null
        "${if (activate) "activate" else "deactivate"} $alias"
    }
}

// ── WP10: create/destroy directives ─────────────────────────────────────────────────────────

/**
 * For each lifeline index, the emission index of the `create`/`destroy` directive text should
 * attach to. Mirrors `Seq3Layout`'s own "which row creates/destroys this lifeline" resolution
 * exactly (same FIRST-wins for create, LAST-wins for destroy — see that file's doc for why:
 * truncating early would hide rows drawn after a stray earlier destroy, so the picture and the
 * exported text must agree on the same authoritative row or they'd silently disagree about when a
 * lifeline ends), so the emitted `create`/`destroy` keyword always lands on the identical message
 * that the drawn geometry treats as authoritative.
 */
private class Seq3LifecycleMaps(val createAt: Map<Int, Int>, val destroyAt: Map<Int, Int>)

private fun lifecycleMaps(plan: Seq3EmissionPlan): Seq3LifecycleMaps {
    val createAt = mutableMapOf<Int, Int>()
    val destroyAt = mutableMapOf<Int, Int>()
    plan.rows.forEachIndexed { i, row ->
        if (row !is Seq3Emission.Arrow) return@forEachIndexed
        val toIdx = plan.lifelineIndex.getValue(row.toLifelineId)
        when (row.kind) {
            Seq3Kind.CREATE -> createAt.putIfAbsent(toIdx, i) // first CREATE wins, later ones ignored
            Seq3Kind.DESTROY -> destroyAt[toIdx] = i // keep overwriting: last DESTROY wins
            else -> Unit
        }
    }
    return Seq3LifecycleMaps(createAt, destroyAt)
}

private fun mermaidArrowToken(kind: Seq3Kind): String = when (kind) {
    Seq3Kind.RETURN, Seq3Kind.CREATE -> "-->>"
    Seq3Kind.ASYNC -> "-)"
    Seq3Kind.CALL,
    Seq3Kind.SELF,
    Seq3Kind.NOTE,
    Seq3Kind.LOST,
    Seq3Kind.FOUND,
    Seq3Kind.DESTROY,
    -> "->>"
}

// ── What the text shows ──────────────────────────────────────────────────────────────────────

/**
 * [document] reduced to what its source text shows (the same in both dialects). Text can only speak about this part, so the
 * importer parses against it and then puts the rest back (Seq3SourceHidden.kt). Lifelines are all kept, hidden ones included.
 */
internal fun seq3ShownInSource(document: Seq3Document): Seq3Document {
    val plan = seq3EmissionPlan(document)
    val rows = emittedRows(plan)
    val messageIds = rows.mapTo(HashSet()) { it.messageId }
    val fragmentIds = plan.fragmentBrackets(document.fragments).mapTo(HashSet()) { it.fragment.id }
    val stateIds = stateInvariantLinesByAnchor(document, plan).values.flatten().mapTo(HashSet()) { it.invariantId }
    val barIds = activationMaps(plan).activateAt.values.flatten().mapNotNullTo(HashSet()) { it.manualId }
    val shown = document.copy(
        messages = document.messages.filter { it.id in messageIds },
        fragments = document.fragments.filter { it.id in fragmentIds }.map { fragment ->
            fragment.copy(
                messageIds = fragment.messageIds.filter { it in messageIds },
                occurrenceRefs = fragment.occurrenceRefs.filter { it.messageId in messageIds },
                elseOperands = fragment.elseOperands.filter { it.startsAtMessageId in messageIds },
            )
        },
        notes = document.notes
            .filter { it.visibility == Seq3Visibility.VISIBLE && noteAnchorIndex(it, plan) != null }
            .map { note -> note.copy(messageIds = note.messageIds.filter { it in messageIds }) },
        delays = document.delays.filter { it.visibility == Seq3Visibility.VISIBLE && delayAnchorIndex(it, plan) != null },
        stateInvariants = document.stateInvariants.filter { it.id in stateIds },
        manualActivations = document.manualActivations.filter { it.id in barIds },
        rowOrder = document.rowOrder.filter { it.messageId in messageIds },
    )
    // An untimestamped row is placed between its list neighbours, which may just have been removed: pin the order the text has.
    return if (emittedRows(seq3EmissionPlan(shown)) == rows) shown else shown.copy(rowOrder = rows)
}

private fun emittedRows(plan: Seq3EmissionPlan): List<Seq3RowRef> =
    plan.rows.map { Seq3RowRef(it.messageId, it.entryId) }.distinct()

// ── The document walk both dialects share ────────────────────────────────────────────────────
//
// [writeSeq3Source] writes one document's lines in order, each behind its importer marker; a
// [Seq3SourceLines] supplies the lines themselves. The two implementations stay separate on purpose:
// several constructs genuinely differ between the dialects (see each section's header). A line carries
// neither indentation nor its newline.

private interface Seq3SourceLines {
    val dialect: Seq3Dialect
    val indent: String

    fun escape(text: String): String

    fun participant(keyword: String, name: String, alias: String): String

    /** `create`/`destroy` lines written before row [i], ahead of its marker. */
    fun linesBefore(row: Seq3Emission, i: Int, source: Seq3SourceContext): List<String>

    fun message(row: Seq3Emission, source: Seq3SourceContext): String

    /** `destroy` lines written after row [i]'s own line. */
    fun linesAfter(row: Seq3Emission, i: Int, source: Seq3SourceContext): List<String>

    fun fragmentOpen(bracket: Seq3Bracket, source: Seq3SourceContext): List<String>

    fun divider(kind: Seq3FragmentKind, guard: String): String?

    /** Null when this kind's open line is not a block and so has nothing to close. */
    fun fragmentEnd(kind: Seq3FragmentKind): String?

    fun note(span: String, text: String): String

    fun stateInvariant(alias: String, text: String): String

    fun delay(label: String, aliases: List<String>): String
}

/** Everything read while writing [document]: its planned rows, and what is written at each row index. */
private class Seq3SourceContext(val document: Seq3Document) {
    val plan = seq3EmissionPlan(document)

    // Index-for-index with `plan.lifelineIndex`.
    val aliases = sanitizedAliases(plan.lifelines)

    // WP10: which row owns the `create`/`destroy` directive text for each lifeline.
    val lifecycle = lifecycleMaps(plan)

    // Hidden fragments/notes are dropped exactly like a hidden lifeline/message already is —
    // Seq3Fragment.visibility/Seq3Note.visibility's own "drop the box, keep the row" contract.
    private val brackets = plan.fragmentBrackets(document.fragments)
    val opens = brackets.groupBy { it.range.first }
    val closes = brackets.groupBy { it.range.last }

    // WP5: resolved against the CLAMPED `brackets`, not raw fragment bounds — see
    // operandDividersByAnchor's own "THE TRAP" doc for why that distinction is load-bearing.
    val dividers = operandDividersByAnchor(brackets, plan)
    private val visibleNotes = document.notes.filter { it.visibility == Seq3Visibility.VISIBLE }
    val noteEnds = visibleNotes.mapNotNull { note -> noteAnchorIndex(note, plan)?.let { it to note } }.groupBy({ it.first }, { it.second })
    val noteStarts = visibleNotes.mapNotNull { note ->
        note.messageIds.mapNotNull { plan.firstIndexByMessage[it] }.minOrNull()?.let { it to note }
    }.groupBy({ it.first }, { it.second })
    val delays = document.delays.filter { it.visibility == Seq3Visibility.VISIBLE }
        .mapNotNull { d -> delayAnchorIndex(d, plan)?.let { it to d } }
        .groupBy({ it.first }, { it.second })

    // WP18: see this file's own "State invariants" header for the degraded-note shape.
    val stateInvariants = stateInvariantLinesByAnchor(document, plan)
    val activations = activationMaps(plan)

    fun aliasOf(idx: Int) = aliases.getOrElse(idx) { "p$idx" }

    fun aliasOf(lifelineId: String) = aliasOf(plan.lifelineIndex.getValue(lifelineId))

    // The resolved display name (per-lifeline override, else the document default), matching what
    // the header chip/glyph shows on screen.
    fun displayName(lifeline: Seq3Lifeline) = seq3DisplayName(lifeline.name, lifeline.displaySegments, document.lifelineDisplaySegments)
}

// ACTOR lifelines use the `actor` keyword — purely a glyph/export-keyword choice.
private fun participantKeyword(lifeline: Seq3Lifeline): String = if (lifeline.kind == Seq3LifelineKind.ACTOR) "actor" else "participant"

private fun StringBuilder.appendSourceLine(lines: Seq3SourceLines, text: String) {
    append(lines.indent).append(text).append('\n')
}

private fun StringBuilder.appendMarker(lines: Seq3SourceLines, type: String, id: String, entryId: Int? = null, role: String? = null) {
    appendSeq3SourceMarker(lines.dialect, type, id, entryId, role, lines.indent)
}

private fun Seq3Document.writeSeq3Source(lines: Seq3SourceLines, header: String, footer: String): String {
    val source = Seq3SourceContext(this)
    return buildString {
        append(header)
        if (title.isNotBlank()) appendSourceLine(lines, "title ${lines.escape(title)}")
        source.plan.lifelines.forEachIndexed { i, lifeline ->
            // A CREATEd participant has no header declaration (Mermaid rejects one that is declared
            // and later `create`d), and a marker here would be left dangling.
            if (i !in source.lifecycle.createAt) {
                appendMarker(lines, "lifeline", lifeline.id)
                appendSourceLine(lines, lines.participant(participantKeyword(lifeline), source.displayName(lifeline), source.aliases[i]))
            }
        }
        source.plan.rows.forEachIndexed { i, row ->
            appendRowOpenings(lines, source, i)
            appendRow(lines, source, i, row)
            appendRowClosings(lines, source, i)
        }
        append(footer)
    }
}

/** What is written before row [i]: note span starts, fragment opens, then operand dividers. */
private fun StringBuilder.appendRowOpenings(lines: Seq3SourceLines, source: Seq3SourceContext, i: Int) {
    source.noteStarts[i]?.forEach { note -> appendMarker(lines, "note", note.id, role = "span-start") }
    source.opens[i]?.sortedBy { it.depth }?.forEach { b ->
        appendMarker(lines, "fragment", b.fragment.id, role = "start")
        lines.fragmentOpen(b, source).forEach { appendSourceLine(lines, it) }
    }
    // WP5: an operand's divider begins AT the message it anchors to, so it is written
    // after any fragment that opens at this same index (the divider's own fragment
    // included, when its own operand zero starts here) and before the row's own line.
    source.dividers[i]?.forEach { divider ->
        val line = lines.divider(divider.bracket.fragment.kind, divider.operand.guard) ?: return@forEach
        val operand = divider.operand
        appendMarker(lines, "operand", operand.id, operand.startsAtOccurrenceEntryId, role = divider.bracket.fragment.id)
        appendSourceLine(lines, line)
    }
}

/** Row [i]'s own line, between its `create`/`destroy` directives. */
private fun StringBuilder.appendRow(lines: Seq3SourceLines, source: Seq3SourceContext, i: Int, row: Seq3Emission) {
    lines.linesBefore(row, i, source).forEach { appendSourceLine(lines, it) }
    // An elision stands for no occurrence; every other row is marked as the occurrence it draws,
    // or as its message's template when it draws none.
    if (row is Seq3Emission.Elision) {
        appendMarker(lines, "message", row.messageId, role = "elision")
    } else {
        appendMarker(lines, "message", row.messageId, row.entryId, role = if (row.entryId == null) "template" else "occurrence")
    }
    appendSourceLine(lines, lines.message(row, source))
    lines.linesAfter(row, i, source).forEach { appendSourceLine(lines, it) }
}

/** What is written after row [i]. */
private fun StringBuilder.appendRowClosings(lines: Seq3SourceLines, source: Seq3SourceContext, i: Int) {
    // Activation lines must come right after the row's own line and before any note on the same row.
    activationLines(source, i).forEach { appendSourceLine(lines, it) }
    source.noteEnds[i]?.forEach { note ->
        appendMarker(lines, "note", note.id, role = "span-end")
        appendMarker(lines, "note", note.id, role = "statement")
        appendSourceLine(lines, lines.note(noteSpan(note, source.plan, source.aliases), lines.escape(note.text)))
    }
    // WP18: degraded StateInvariant marker — see this file's own "State invariants" header.
    source.stateInvariants[i]?.forEach { state ->
        appendMarker(lines, "state", state.invariantId, role = "value")
        appendSourceLine(lines, lines.stateInvariant(source.aliasOf(state.lifelineIdx), lines.escape(state.text)))
    }
    source.closes[i]?.sortedByDescending { it.depth }?.forEach { b ->
        appendMarker(lines, "fragment", b.fragment.id, role = "end")
        lines.fragmentEnd(b.fragment.kind)?.let { appendSourceLine(lines, it) }
    }
    source.delays[i]?.forEach { d ->
        appendMarker(lines, "delay", d.id)
        appendSourceLine(lines, lines.delay(d.label, source.aliases))
    }
}

// ── Mermaid ──────────────────────────────────────────────────────────────────────────────────

private object Seq3MermaidLines : Seq3SourceLines {
    override val dialect = Seq3Dialect.MERMAID
    override val indent = "    "

    override fun escape(text: String) = mermaidEscape(text)

    override fun participant(keyword: String, name: String, alias: String) = "$keyword $alias as ${mermaidEscape(name)}"

    // Both directives go BEFORE the arrow that creates or destroys the lifeline.
    override fun linesBefore(row: Seq3Emission, i: Int, source: Seq3SourceContext): List<String> {
        if (row !is Seq3Emission.Arrow) return emptyList()
        val toIdx = source.plan.lifelineIndex.getValue(row.toLifelineId)
        return buildList {
            if (source.lifecycle.createAt[toIdx] == i) {
                val created = source.plan.lifelines[toIdx]
                add("create ${participant(participantKeyword(created), source.displayName(created), source.aliasOf(toIdx))}")
            }
            if (source.lifecycle.destroyAt[toIdx] == i) add("destroy ${source.aliasOf(toIdx)}")
        }
    }

    override fun message(row: Seq3Emission, source: Seq3SourceContext): String {
        val from = source.aliasOf(row.fromLifelineId)
        return when (row) {
            is Seq3Emission.Arrow ->
                from + mermaidArrowToken(row.kind) + source.aliasOf(row.toLifelineId) + ": " + mermaidEscape(row.label) + repeatSuffix(row.repeatCount)
            is Seq3Emission.Stub -> "Note right of $from: ${mermaidEscape(row.label)}${mermaidNeedsTargetSuffix(row.kind)}"
            is Seq3Emission.Note -> "Note over $from: ${mermaidEscape(row.text)}"
            is Seq3Emission.Elision -> "Note right of $from: ⋯ ×${row.count} elided"
        }
    }

    override fun linesAfter(row: Seq3Emission, i: Int, source: Seq3SourceContext): List<String> = emptyList()

    override fun fragmentOpen(bracket: Seq3Bracket, source: Seq3SourceContext) = mermaidFragmentOpenLines(bracket, source.plan, source.aliases)

    override fun divider(kind: Seq3FragmentKind, guard: String) = mermaidFragmentDividerLine(kind, guard)

    override fun fragmentEnd(kind: Seq3FragmentKind) = "end"

    override fun note(span: String, text: String) = "Note over $span: $text"

    override fun stateInvariant(alias: String, text: String) = "Note over $alias: {$text}"

    // WP11: Mermaid has no delay/spacer construct — see this file's own "Time-gap markers"
    // header for why this stays a `Note over`, never "unified" with PlantUML's `...`.
    override fun delay(label: String, aliases: List<String>) = "Note over ${delaySpan(aliases)}: ${mermaidEscape(label)}"
}

fun Seq3Document.toMermaid(): String = writeSeq3Source(Seq3MermaidLines, header = "sequenceDiagram\n", footer = "")

// ── PlantUML ─────────────────────────────────────────────────────────────────────────────────

private fun plantUmlArrowToken(kind: Seq3Kind): String = when (kind) {
    Seq3Kind.RETURN, Seq3Kind.CREATE -> "-->"
    Seq3Kind.ASYNC -> "->>"
    Seq3Kind.CALL,
    Seq3Kind.SELF,
    Seq3Kind.NOTE,
    Seq3Kind.LOST,
    Seq3Kind.FOUND,
    Seq3Kind.DESTROY,
    -> "->"
}

private object Seq3PlantUmlLines : Seq3SourceLines {
    override val dialect = Seq3Dialect.PLANTUML
    override val indent = ""

    override fun escape(text: String) = plantUmlEscape(text)

    override fun participant(keyword: String, name: String, alias: String) = "$keyword \"${plantUmlEscape(name)}\" as $alias"

    // PlantUML's create/destroy straddle the arrow line: `create` before it, `destroy` after it.
    override fun linesBefore(row: Seq3Emission, i: Int, source: Seq3SourceContext): List<String> {
        if (row !is Seq3Emission.Arrow) return emptyList()
        val toIdx = source.plan.lifelineIndex.getValue(row.toLifelineId)
        return if (source.lifecycle.createAt[toIdx] == i) listOf("create ${source.aliasOf(toIdx)}") else emptyList()
    }

    override fun message(row: Seq3Emission, source: Seq3SourceContext): String {
        val from = source.aliasOf(row.fromLifelineId)
        return when (row) {
            is Seq3Emission.Arrow -> {
                val to = source.aliasOf(row.toLifelineId)
                "$from ${plantUmlArrowToken(row.kind)} $to: ${plantUmlEscape(row.label)}${repeatSuffix(row.repeatCount)}"
            }
            is Seq3Emission.Stub -> plantUmlStubLine(row.kind, from, row.label)
            is Seq3Emission.Note -> "note right of $from: ${plantUmlEscape(row.text)}"
            is Seq3Emission.Elision -> "note right of $from: ⋯ ×${row.count} elided"
        }
    }

    override fun linesAfter(row: Seq3Emission, i: Int, source: Seq3SourceContext): List<String> {
        if (row !is Seq3Emission.Arrow) return emptyList()
        val toIdx = source.plan.lifelineIndex.getValue(row.toLifelineId)
        return if (source.lifecycle.destroyAt[toIdx] == i) listOf("destroy ${source.aliasOf(toIdx)}") else emptyList()
    }

    override fun fragmentOpen(bracket: Seq3Bracket, source: Seq3SourceContext) = plantUmlFragmentOpenLines(bracket, source.plan, source.aliases)

    override fun divider(kind: Seq3FragmentKind, guard: String) = plantUmlFragmentDividerLine(kind, guard)

    // WP17: `ref over A, B : label` (plantUmlFragmentOpenLines) is a standalone statement, not a block
    // that encloses other statements, so an `end` after it would be an unmatched, unparseable token.
    override fun fragmentEnd(kind: Seq3FragmentKind): String? = if (kind == Seq3FragmentKind.REF) null else "end"

    override fun note(span: String, text: String) = "note over $span: $text"

    // A state invariant decorates exactly one participant, never a span: `note right of`, not `note over`.
    override fun stateInvariant(alias: String, text: String) = "note right of $alias: {$text}"

    // WP11: PlantUML's REAL delay syntax — `...label...`, no participant reference at all
    // (it draws as a full-width divider natively) — see this file's own "Time-gap markers"
    // header for why this must NOT be folded into Mermaid's Note over.
    override fun delay(label: String, aliases: List<String>) = "...${plantUmlEscape(label)}..."
}

fun Seq3Document.toPlantUml(): String = writeSeq3Source(Seq3PlantUmlLines, header = "@startuml\n", footer = "@enduml\n")

/** Convenience dispatcher mirroring `diagram.DiagramEmitters.toSource`. */
enum class Seq3Dialect { MERMAID, PLANTUML }

fun Seq3Document.toSource(dialect: Seq3Dialect): String = when (dialect) {
    Seq3Dialect.MERMAID -> toMermaid()
    Seq3Dialect.PLANTUML -> toPlantUml()
}
