package com.indagium.diagram3

import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.source.SourceIndex
import com.indagium.source.SourceTraceInferenceEngine
import com.indagium.utils.CancellationCheck
import com.indagium.utils.LogTimelinePoint
import com.indagium.utils.TS_UNKNOWN
import com.indagium.utils.parseMillisOfDay
import com.indagium.utils.unrollLogTimeline

// ── Log entries -> Seq3Document ─────────────────────────────────────────────────────────────
//
// Pipeline: resolve the range -> rank tags into lifelines (ported from
// `diagram/SeqDiagramBuilder.kt:1004-1168`'s `tagStats`/`resolveTagParticipants`) -> group
// near-identical occurrences per tag and tokenize each group into one Seq3Message (Seq3Tokenizer)
// -> infer each message's target lifeline from adjacent-entry evidence (Seq3Correlation, plus an
// OPT-IN third signal from `source.SourceTraceInferenceEngine` when a caller supplies an already-
// built `SourceIndex` — see [inferTarget]'s own doc), above a confidence bar, else leave it null.
//
// What this deliberately does NOT do (see this phase's brief): no `ArrowMode.RULES` path, no
// `DiagramCallOverride`/`DiagramSourceSiteOverride` machinery, no activation spans. All of that
// belonged to the inference engine `diagram/SeqDiagramBuilder.kt` is being deleted with; v3's
// answer to "I don't like what the generator inferred" is the queue's own edit affordances
// (phase 2+), not more inference knobs here. Source-trace enrichment is the one deliberate
// exception (post-ship addition, see docs/plans/use-the-claude-design-mcp-compiled-lighthouse.md):
// it is read-only against an index the caller already built — this file never triggers indexing
// itself, and a null/disabled index degrades byte-for-byte to the original two-signal behaviour.
//
// Never throws: an unresolvable range (a bad Time bound, an empty entry list) degrades to a
// smaller-than-expected (possibly empty) Seq3Document, matching the rest of this codebase's
// "never throw on bad input" posture for the log-engine layer (see `utils/TextMatch.kt`'s own
// doc, or `diagram/SeqDiagramBuilder.kt`'s `warnings` list for the same idea one package over).

private const val CANCELLATION_CHECK_INTERVAL = 512

// ── W1a: document-wide occurrence budget ────────────────────────────────────────────────────
//
// `Seq3Occurrence` carries the full log-line `text` and `Seq3Codec.documentToMap` persists every
// occurrence of every message, so the encoded note's size is driven almost entirely by total
// occurrence BYTES, not occurrence COUNT — a log of 600-char stack-trace/JSON-payload/dumpsys lines
// (entirely ordinary logcat content) costs ~4x the header budget a plain 150-char line does for the
// exact same occurrence count. An earlier version of this budget capped COUNT alone
// (SEQ3_OCCURRENCE_BUDGET_TOTAL occurrences, split evenly across messages); that undercounted the
// actual cost for any log with long lines and made the W1c pre-flight popup the NORMAL outcome
// instead of the rare backstop it's meant to be (measured: 5 tags x 600-char lines, budgeted to
// exactly 1 200 occurrences by the count-only version, still encoded to 977 KB — nearly double
// MAX_SEQ3_HEADER_CHARS). This version budgets BYTES (estimated cheaply, never by encoding-and-
// measuring — see [estimatedSeq3OccurrenceBytes]) with a COUNT ceiling alongside it, so a log of
// very short lines still can't produce tens of thousands of arrows and a multi-second layout pass
// just because they're individually cheap. A PER-MESSAGE cap alone (of either unit) still doesn't
// bound the document: message COUNT also grows with range (a 200k-entry probe range produced 1 559
// messages), so both budgets are split document-wide, water-filled evenly across however many
// messages this generation produced — see [applySeq3OccurrenceBudget]'s own doc for the algorithm.

// 256 KB — deliberately HALF of Seq3Codec's own MAX_SEQ3_HEADER_CHARS (512 KB), not the whole
// thing: the other half is headroom for everything else the header carries alongside occurrences
// (lifelines, fragments, notes, delays, every message's own template/labelTemplate/match, and a
// sparse Seq3Range.Ids.selectedIds that W1b couldn't collapse to an empty set). Occurrence bytes
// are the dominant cost for any log with real content, so budgeting half the ceiling to them alone
// still leaves an ordinary diagram — even a wide one — comfortably inside the full bound.
private const val SEQ3_OCCURRENCE_BUDGET_BYTES = 256 * 1_024

// Upper bound on total KEPT occurrences regardless of how cheap they are in bytes — a log of short,
// near-identical lines (a tight polling loop, a heartbeat) is individually inexpensive per the byte
// budget above but still shouldn't draw tens of thousands of arrows: `Seq3Layout.layoutSeq3` is
// O(rows), and a diagram nobody can visually parse past a few hundred arrows isn't more USEFUL for
// having more of them. This is the same value the count-only budget used before this fix — it now
// plays a narrower, purely-count role alongside (never instead of) the byte budget above.
private const val SEQ3_OCCURRENCE_COUNT_CEILING = 1_200

// Floor on the per-message allowance either water-fill can hand out — "first and last" is the
// smallest window that still shows a repeated call's start and end. Keeps both budgets from
// collapsing every message to zero evidence when a single generation produces many more messages
// than either budget has room for (BUDGET / messageCount rounds to 0), and is small enough that
// even the floor itself (worst case: every one of SEQ3_OCCURRENCE_COUNT_CEILING messages floored)
// costs at most a few hundred KB — see [applySeq3OccurrenceBudget]'s own doc.
private const val SEQ3_MIN_OCCURRENCES_PER_MESSAGE = 2

// Measured fixed per-occurrence JSON cost (Seq3Codec.occurrenceToMap's keys/punctuation plus
// `entryId`/`timestampMillis`/`rawTimestamp`/`pid`/`tid`/`level`) — probed end-to-end at three text
// lengths: 80 chars -> 288 B/occurrence (+208 overhead), 600 chars -> 814 B/occurrence (+214),
// 2 000 chars -> 2 232 B/occurrence (+232). The overhead drifts up slightly with text length (JSON
// string-escaping of quotes/backslashes scales with content), so this rounds UP from the observed
// range rather than averaging it — overestimating an occurrence's cost only trims a little more
// than strictly necessary; UNDERestimating it is what lets a document sneak past the real 512 KB
// bound, which is the exact defect being fixed here.
private const val SEQ3_OCCURRENCE_OVERHEAD_BYTES = 230

// Same reasoning as SEQ3_OCCURRENCE_OVERHEAD_BYTES, sized for one captureValues map entry's own
// `"key":"value",` JSON cost beyond the two strings' own lengths.
private const val SEQ3_CAPTURE_ENTRY_OVERHEAD_BYTES = 8

/**
 * Cheap per-occurrence cost estimate used ONLY to size the water-fill budget below — never an exact
 * count (that would mean encoding-and-measuring every occurrence, an O(total occurrences) pass of
 * JSON building this function exists specifically to avoid). See SEQ3_OCCURRENCE_OVERHEAD_BYTES's
 * own doc for where the constants come from.
 */
private fun estimatedSeq3OccurrenceBytes(occurrence: Seq3Occurrence): Int {
    var bytes = SEQ3_OCCURRENCE_OVERHEAD_BYTES + occurrence.text.length
    occurrence.captureValues.forEach { (key, value) -> bytes += key.length + value.length + SEQ3_CAPTURE_ENTRY_OVERHEAD_BYTES }
    return bytes
}

/**
 * Builds a [Seq3Document] from [entries] restricted to [range]. [entries] plays the role
 * `diagram.SeqDiagramBuilder`'s `allVisible` did: whichever raw-or-filtered view the caller wants
 * scanned, already resolved to a flat, ascending-by-id list. [cancellationCheck] is invoked at
 * every major phase boundary and periodically inside the two entry-count-sized scans, mirroring
 * `utils.Filter.computeItems`'s own polling convention (see that function's `CancellationCheck`
 * parameter) — a caller running this on a cancellable coroutine can make a long generation on a
 * huge range abort promptly by having it throw. [sourceIndex], when supplied, feeds the optional
 * third target-inference signal (see [inferTarget]'s own doc) — this function only ever READS it
 * (one [SourceTraceInferenceEngine.resolve] call, built ONCE for the whole call, never per-message);
 * it never builds, refreshes, or otherwise triggers indexing itself, keeping this function UI-free
 * and safe to call from the export path/MCP handler exactly as before. Defaulting to null keeps
 * every pre-existing caller's behaviour byte-for-byte unchanged.
 */
fun generateSeq3(
    entries: List<LogEntry>,
    range: Seq3Range,
    options: Seq3GenerateOptions = Seq3GenerateOptions(),
    cancellationCheck: () -> Unit = {},
    sourceIndex: SourceIndex? = null,
): Seq3Document {
    cancellationCheck()
    val resolved = resolveRange(entries, range)
    if (resolved.isEmpty()) {
        return Seq3Document(title = options.title, sourceFile = options.sourceFile, range = range, defaultRepeat = options.defaultRepeat)
    }

    // Midnight-rollover fix: day-unroll THIS diagram's own resolved range so message ORDERING (and
    // the elapsed-gap math derived from it — Seq3DelaySuggest, WP15's `[+n]` tag) runs on real
    // elapsed time instead of `LogEntry.ts`'s bare millis-of-day (see `Seq3Occurrence.elapsedMillis`'s
    // own doc for why a raw millis-of-day sort splits a midnight-crossing range into two swapped
    // blocks). Deliberately scoped to `resolved` alone, not the whole tab: ordering only needs
    // RELATIVE correctness within one diagram, and `resolved` is already the exact ascending-by-id
    // slice every occurrence in this generation is built from — unrolling anything wider would cost
    // more and prove nothing extra. This does NOT cover `utils.LogMerge.mergeLogs`-interleaved tabs:
    // a merge across midnight is a genuinely different, harder problem (aligning two sources needs
    // the calendar date, which parsing already discarded) that `mergeLogs`' own comment already
    // calls an accepted limitation — a merged tab's `resolved` range unrolls as best as a SINGLE
    // timeline can (see `unrollLogTimeline`'s own multi-buffer/lone-outlier doc), which is no worse
    // than today, but two interleaved sources that each cross midnight independently are not this
    // fix's problem to solve.
    val elapsedByEntryId = unrollLogTimeline(resolved).byId
    val lifelines = rankLifelines(resolved, options.maxLifelines, cancellationCheck)
    val lifelineIdByTag = lifelines.flatMap { lifeline -> lifeline.tagIds.map { it to lifeline.id } }.toMap()
    if (lifelineIdByTag.isEmpty()) {
        return Seq3Document(title = options.title, sourceFile = options.sourceFile, range = range, defaultRepeat = options.defaultRepeat)
    }

    val entryIndexById = HashMap<Int, Int>(resolved.size * 2)
    resolved.forEachIndexed { index, entry -> entryIndexById[entry.id] = index }

    val byTag = LinkedHashMap<String, MutableList<LogEntry>>()
    resolved.forEach { entry -> if (entry.tag in lifelineIdByTag) byTag.getOrPut(entry.tag) { mutableListOf() }.add(entry) }

    val sourceTraceCallEntryIds = resolveSourceTraceCallEntryIds(resolved, options, sourceIndex, cancellationCheck)
    val callbackRegistrarFirstIndexByTag = resolveCallbackRegistrarFirstIndexByTag(resolved, options)

    val messages = mutableListOf<Seq3Message>()
    byTag.forEach { (tag, tagEntries) ->
        cancellationCheck()
        groupByShape(tagEntries).forEach { group ->
            cancellationCheck()
            messages += buildMessages(
                tag, group, lifelineIdByTag, resolved, entryIndexById, options, sourceTraceCallEntryIds, callbackRegistrarFirstIndexByTag,
                elapsedByEntryId,
            )
        }
    }

    // Derived order = log clock: each message sorts by its own first occurrence's timestamp, then
    // by that occurrence's LogEntry.id as the deterministic tiebreak for same-millisecond rows —
    // "No layout concerns here" per this phase's brief; a caller wanting a different VIEW order
    // (by lifeline, by occurrence count, by state) sorts this list itself (Seq3Queue, phase 2).
    // Midnight-rollover fix: prefer the just-unrolled `elapsedMillis` over bare `timestampMillis` —
    // this is the SAME list order `Seq3Document.messages` persists and the queue panel shows
    // untouched (unlike the canvas/exported text, which re-derive their own draw order through
    // `seq3ChronologicalOrder` later), so getting it right here, at generation time, is what keeps
    // a freshly generated midnight-crossing diagram's queue panel — not just its canvas — showing
    // pre-midnight messages first.
    val chronological = messages
        .sortedWith(
            compareBy(
                { it.occurrences.first().elapsedMillis ?: it.occurrences.first().timestampMillis ?: Long.MAX_VALUE },
                { it.occurrences.first().entryId },
            ),
        )
        .mapIndexed { index, message -> message.copy(id = "msg-${index + 1}") }
    // P3a: cap message COUNT before the occurrence budget runs — see [applySeq3MessageCountBudget]'s
    // own doc for why the asymmetry this closes (MAX_SEQ3_MESSAGES enforced only on decode) needs a
    // cap here rather than a bigger occurrence budget, and why it must run first.
    val (capped, elidedMessageCount) = applySeq3MessageCountBudget(chronological)
    val ordered = applySeq3OccurrenceBudget(capped)

    return Seq3Document(
        title = options.title,
        sourceFile = options.sourceFile,
        range = range,
        lifelines = lifelines,
        messages = ordered,
        defaultRepeat = options.defaultRepeat,
        elidedMessageCount = elidedMessageCount.takeIf { it > 0 },
    )
}

// ── P3a: document-wide message-count cap ────────────────────────────────────────────────────
//
// MAX_SEQ3_MESSAGES (Seq3Codec.kt) bounds decode only — nothing bounded message count at
// GENERATION, the same encode/decode asymmetry W1a fixed for occurrence bytes. W1a's own budget
// cannot cover this case: [trimSeq3MessageOccurrences] returns early once a message is already at
// or below [SEQ3_MIN_OCCURRENCES_PER_MESSAGE] (2), so a SINGLE-occurrence message is never
// trimmed — and a single-occurrence message is exactly what `buildMessages`' fallback emits ONE OF
// per entry whenever a shape-group shares no provable pattern (this file, `buildMessages`'s second
// `return`). Measured directly (a throwaway probe test built and deleted while sizing this
// constant, mirroring how SEQ3_OCCURRENCE_OVERHEAD_BYTES was calibrated): 1 000 dissimilar 600-char
// lines under one tag -> 1 000 single-occurrence messages, each encoding to ~2 945 chars. That
// number is far higher than a same-sized occurrence alone (~814 B, see
// SEQ3_OCCURRENCE_OVERHEAD_BYTES's own doc) because a single-occurrence message writes its raw
// text into the JSON THREE separate times — Seq3Match.template, Seq3Message.labelTemplate, and the
// lone Seq3Occurrence.text — none of which the occurrence-byte budget's estimator ever looks at,
// since a message that never enters [trimSeq3MessageOccurrences]'s trim path contributes nothing
// to that budget's accounting.
//
// 150 keeps the measured worst case (150 x ~2 945 chars =~ 431 KB) comfortably under
// MAX_SEQ3_HEADER_CHARS (512 KB) with ~18% margin left for everything else the header still carries
// (lifelines, the range object, document-level keys) — well below the 5 000-message decode bound
// (3% of it), and in line with this package's existing readability posture: a diagram with hundreds
// of arrows is already at the edge of what a reader can follow (SEQ3_OCCURRENCE_COUNT_CEILING
// caps document-wide occurrence COUNT, across every message, at 1 200 for the identical reason).
private const val SEQ3_MAX_MESSAGES = 150

/**
 * Caps [chronological] at [SEQ3_MAX_MESSAGES] messages, keeping the highest-evidence ones and
 * dropping the rest. A message repeated many times is the more useful thing to keep on the canvas
 * than one that fired once — see [SEQ3_MAX_MESSAGES]'s own doc for why "most repeated" is also,
 * in the exact pathological case this cap exists for, the same as "earliest in log-clock order":
 * `buildMessages`' fallback produces messages that ALL have exactly one occurrence, so the priority
 * key ties, and the deterministic secondary sort below (original chronological position) resolves
 * every tie by keeping the first [SEQ3_MAX_MESSAGES] in time order — never a guess, never dependent
 * on any map's iteration order.
 *
 * Returns the possibly-trimmed list alongside how many messages were dropped, so the caller can
 * report the true pre-cap total (mirrors [Seq3Message.totalOccurrenceCount]'s own "record what
 * was really there" contract, one level up).
 */
private fun applySeq3MessageCountBudget(chronological: List<Seq3Message>): Pair<List<Seq3Message>, Int> {
    if (chronological.size <= SEQ3_MAX_MESSAGES) return chronological to 0
    val keptIds = chronological.withIndex()
        .sortedWith(compareByDescending<IndexedValue<Seq3Message>> { it.value.occurrences.size }.thenBy { it.index })
        .take(SEQ3_MAX_MESSAGES)
        .mapTo(HashSet()) { it.value.id }
    val kept = chronological.filter { it.id in keptIds }
    return kept to (chronological.size - kept.size)
}

/**
 * Water-fills [SEQ3_OCCURRENCE_BUDGET_BYTES] estimated bytes AND [SEQ3_OCCURRENCE_COUNT_CEILING]
 * occurrences across [ordered] — whichever bound binds first for a given message — every message
 * gets an equal share of each (both floored at [SEQ3_MIN_OCCURRENCES_PER_MESSAGE]), and a message
 * whose real evidence exceeds its share is trimmed down to a first/last window — the earliest and
 * latest occurrences, which is what a reader most wants from a repeated call anyway ("when did this
 * start, when did it last happen"). [Seq3Message.totalOccurrenceCount] records the pre-trim count so
 * nothing downstream (the `×n` badge, an elision row, "N occurrences elided" in the status bar)
 * silently under-reports how many times the call actually happened — see that field's own doc.
 *
 * Deterministic and order-stable by construction: both shares depend only on `ordered.size`, and
 * [trimSeq3MessageOccurrences] reads the already-sorted per-message occurrence list in place — two
 * calls over the same [ordered] list always produce byte-identical output, no randomness, no
 * dependence on any map's iteration order.
 *
 * A message already at or under both shares is returned unchanged (same instance) — the common case
 * (an ordinary log under budget never trims at all) costs one size check per message, not a full
 * list rebuild or a single estimated-bytes call.
 */
private fun applySeq3OccurrenceBudget(ordered: List<Seq3Message>): List<Seq3Message> {
    if (ordered.isEmpty()) return ordered
    val byteShare = (SEQ3_OCCURRENCE_BUDGET_BYTES / ordered.size).coerceAtLeast(SEQ3_MIN_OCCURRENCES_PER_MESSAGE * SEQ3_OCCURRENCE_OVERHEAD_BYTES)
    val countShare = (SEQ3_OCCURRENCE_COUNT_CEILING / ordered.size).coerceAtLeast(SEQ3_MIN_OCCURRENCES_PER_MESSAGE)
    return ordered.map { message -> trimSeq3MessageOccurrences(message, byteShare, countShare) }
}

/**
 * Trims one message's [Seq3Message.occurrences] to whichever of [byteShare]/[countShare] binds
 * first, walking outward from both ends (alternating so growth stays balanced rather than
 * exhausting one side first) rather than encoding-and-measuring — an O(kept-count) walk, never
 * O(total occurrences), so a message that's over budget by 100x doesn't cost 100x more to trim.
 * Below [SEQ3_MIN_OCCURRENCES_PER_MESSAGE] occurrences there's nothing to trim regardless of either
 * budget (the floor IS the whole list already).
 */
private fun trimSeq3MessageOccurrences(message: Seq3Message, byteShare: Int, countShare: Int): Seq3Message {
    val occurrences = message.occurrences
    if (occurrences.size <= SEQ3_MIN_OCCURRENCES_PER_MESSAGE) return message
    val maxKeep = minOf(occurrences.size, countShare.coerceAtLeast(SEQ3_MIN_OCCURRENCES_PER_MESSAGE))
    var keptBytes = estimatedSeq3OccurrenceBytes(occurrences.first()) + estimatedSeq3OccurrenceBytes(occurrences.last())
    var kept = SEQ3_MIN_OCCURRENCES_PER_MESSAGE
    var nextFrontIdx = 1
    var nextBackIdx = occurrences.size - 2
    var growFromFront = true
    while (kept < maxKeep && nextFrontIdx <= nextBackIdx) {
        val idx = if (growFromFront) nextFrontIdx else nextBackIdx
        val cost = estimatedSeq3OccurrenceBytes(occurrences[idx])
        // The floor (first+last) is kept unconditionally above; every occurrence beyond it must
        // still fit the byte share, so a per-message allowance that's already spent on huge
        // individual occurrences stops growing here rather than blowing past the document budget.
        if (keptBytes + cost > byteShare) break
        keptBytes += cost
        kept++
        if (growFromFront) nextFrontIdx++ else nextBackIdx--
        growFromFront = !growFromFront
    }
    if (kept >= occurrences.size) return message
    val keepFirst = (kept + 1) / 2
    val keepLast = kept - keepFirst
    return message.copy(
        occurrences = occurrences.take(keepFirst) + occurrences.takeLast(keepLast),
        totalOccurrenceCount = occurrences.size,
    )
}

// ── Range resolution ─────────────────────────────────────────────────────────────────────────
//
// Ported from `diagram/SeqDiagramBuilder.kt:562-821`'s `resolveRange`/`resolveIdsRange`/
// `resolveTimeRange`. Simplified: the original distinguished the tab's whole `logData` (for
// Time's carry-forward walk) from the caller's already-filtered `allVisible` list; here [entries]
// plays both roles at once (the caller decides up front which view it wants scanned), so the
// merged two-cursor walk collapses into one straight pass.

private fun resolveRange(entries: List<LogEntry>, range: Seq3Range): List<LogEntry> = when (range) {
    is Seq3Range.VisibleView -> entries
    is Seq3Range.Ids -> resolveIdsRange(entries, range)
    is Seq3Range.Time -> resolveTimeRange(entries, range)
}

private fun resolveIdsRange(entries: List<LogEntry>, range: Seq3Range.Ids): List<LogEntry> {
    if (entries.isEmpty()) return emptyList()
    if (range.selectedIds.isNotEmpty()) return entries.filter { it.id in range.selectedIds }
    val minId = minOf(range.from, range.to)
    val maxId = maxOf(range.from, range.to)
    val ids = IntArray(entries.size) { entries[it].id }
    // Clamp to the nearest in-range index rather than requiring an exact id match — a caller's
    // selection can legitimately name ids the current filter is hiding, same as `diagram.
    // DiagramRange.Ids`'s own doc.
    var lo = 0
    var hi = ids.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (ids[mid] < minId) lo = mid + 1 else hi = mid
    }
    val startIdx = lo
    lo = 0
    hi = ids.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (ids[mid] <= maxId) lo = mid + 1 else hi = mid
    }
    val endIdxExclusive = lo
    if (startIdx >= endIdxExclusive) return emptyList()
    return entries.subList(startIdx, endIdxExclusive)
}

private fun resolveTimeRange(entries: List<LogEntry>, range: Seq3Range.Time): List<LogEntry> {
    if (entries.none { parseMillisOfDay(it.ts) != TS_UNKNOWN }) return emptyList()
    val fromMs = parseMillisOfDay(range.fromTs)
    val toMs = parseMillisOfDay(range.toTs)
    if (fromMs == TS_UNKNOWN || toMs == TS_UNKNOWN) return emptyList()
    val minMs = minOf(fromMs, toMs)
    val maxMs = maxOf(fromMs, toMs)
    // Carry-forward: a row with no parseable ts of its own (brief/RAW format) inherits the
    // previous row's timestamp — same rule as `diagram.DiagramRange.Time`'s own resolver.
    var prevMs = TS_UNKNOWN
    val matched = ArrayList<LogEntry>()
    entries.forEach { entry ->
        val ms = parseMillisOfDay(entry.ts)
        if (ms != TS_UNKNOWN) prevMs = ms
        if (prevMs != TS_UNKNOWN && prevMs in minMs..maxMs) matched += entry
    }
    return matched
}

// ── Lifeline ranking ─────────────────────────────────────────────────────────────────────────
//
// Ported from `diagram/SeqDiagramBuilder.kt:984-1041`'s `TagStats`/`tagStats`/`tagScoreComparator`.
// `transitionCount` (unused by [Seq3Lifeline] — it only ever backed a UI display counter on
// `DiagramParticipantCandidate`) and `pids` (same: display-only) are dropped; the ranking itself
// — errors, message-shape diversity, same-thread peers, a capped raw count — is unchanged.

private const val SIGNAL_ERROR_WEIGHT = 4
private const val SIGNAL_TEMPLATE_WEIGHT = 2
private const val SIGNAL_COUNT_CEILING = 10
private const val THREAD_PEER_SCORE_WEIGHT = 3
private const val MAX_THREAD_PEER_TAGS = 5

private class TagStats {
    val counts = LinkedHashMap<String, Int>()
    val errors = HashMap<String, Int>()
    val shapes = HashMap<String, MutableSet<String>>()
    val threadPeers = HashMap<String, MutableSet<String>>()

    fun signalScore(tag: String): Int =
        SIGNAL_ERROR_WEIGHT * (errors[tag] ?: 0) + SIGNAL_TEMPLATE_WEIGHT * (shapes[tag]?.size ?: 0) +
            THREAD_PEER_SCORE_WEIGHT * (threadPeers[tag]?.size ?: 0) + minOf(counts[tag] ?: 0, SIGNAL_COUNT_CEILING)
}

private fun errorLevel(entry: LogEntry): Boolean = entry.level == LogLevel.E || entry.level == LogLevel.A

private fun tagStats(entries: List<LogEntry>, cancellationCheck: () -> Unit): TagStats {
    val stats = TagStats()
    val tagsByThread = HashMap<Pair<Int, Int>, MutableSet<String>>()
    entries.forEachIndexed { index, entry ->
        if (index % CANCELLATION_CHECK_INTERVAL == 0) cancellationCheck()
        stats.counts[entry.tag] = (stats.counts[entry.tag] ?: 0) + 1
        if (errorLevel(entry)) stats.errors[entry.tag] = (stats.errors[entry.tag] ?: 0) + 1
        stats.shapes.getOrPut(entry.tag) { linkedSetOf() }.add(messageShapeKey(entry.msg))
        if (entry.pid != 0 && entry.tid != 0) tagsByThread.getOrPut(entry.pid to entry.tid) { HashSet() }.add(entry.tag)
    }
    tagsByThread.values.forEach { threadTags ->
        if (threadTags.size < 2) return@forEach
        threadTags.forEach { tag ->
            val peers = stats.threadPeers.getOrPut(tag) { HashSet() }
            if (peers.size < MAX_THREAD_PEER_TAGS) peers += (threadTags - tag).take(MAX_THREAD_PEER_TAGS - peers.size)
        }
    }
    return stats
}

private fun tagScoreComparator(stats: TagStats): Comparator<Map.Entry<String, Int>> =
    compareByDescending<Map.Entry<String, Int>> { stats.signalScore(it.key) }
        .thenByDescending { it.value }
        .thenBy { it.key }

private fun rankLifelines(entries: List<LogEntry>, maxLifelines: Int, cancellationCheck: () -> Unit): List<Seq3Lifeline> {
    val stats = tagStats(entries, cancellationCheck)
    return stats.counts.entries.sortedWith(tagScoreComparator(stats)).take(maxLifelines).mapIndexed { index, (tag, _) ->
        cancellationCheck()
        Seq3Lifeline(id = tag, name = tag, tagIds = setOf(tag), ordinal = index)
    }
}

// ── Near-identical grouping + message construction ──────────────────────────────────────────

private val SHAPE_UUID_RE = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
private val SHAPE_HEX_RE = Regex("""(?i)\b[0-9a-f]{16,}\b""")

// Any run of letters/digits containing at least one digit — deliberately broader than the old
// "\b\d+\b"-only mask (see this function's own bug history, item 3 of the phase-5 post-ship plan):
// a short mixed alnum id (a USB device handle like "1a2b", a session id like "usbdev3") has no pure
// digit run bounded by \b on both sides — \b only fires at a transition between a word char and a
// non-word char, and letters/digits/underscore are ALL word chars, so "1a2b" or "dev3" never had a
// masked boundary under the old regex. Left unmasked, every occurrence produced a DIFFERENT shape
// key, so `groupByShape` never even offered the tokenizer a chance to prove one shared pattern —
// each occurrence became its own single-occurrence Seq3Message, sorted into the document by its own
// exact timestamp and interleaved with unrelated tags' messages instead of staying one grouped
// repeat (confirmed via Seq3GeneratorTest, not just static reading — see that test's own doc).
// Matching per alnum TOKEN (split on underscore/punctuation, not one blanket digit regex) keeps a
// stable non-digit prefix/suffix like "usbdev" or "poll_tick" as literal context in the shape key —
// only the actually-varying id-like run collapses to one placeholder. Over-masking here is always
// safe: a shape key is only a CANDIDATE grouping (this function's own doc, next paragraph) — the
// tokenizer below still has to prove a real shared pattern before two occurrences are ever actually
// merged into one message.
private val SHAPE_ALNUM_TOKEN_RE = Regex("[0-9A-Za-z]+")
private val SHAPE_WHITESPACE_RE = Regex("\\s+")

/** A cheap, lossy grouping key — NOT the final template (Seq3Tokenizer proves that). Two
 *  occurrences with the same masked shape are merely CANDIDATES for one Seq3Tokenizer call;
 *  `buildMessages` still falls back to one literal message per occurrence if the tokenizer can't
 *  actually prove a shared pattern across the group (e.g. two candidates share a shape but differ
 *  in unrelated ways the tokenizer's stricter single-run-or-named-values rule rejects). */
private fun messageShapeKey(message: String): String {
    val withStableTokensMasked = message
        .lowercase()
        .replace(SHAPE_UUID_RE, " u")
        .replace(SHAPE_HEX_RE, " h")
    val withDigitBearingTokensMasked = SHAPE_ALNUM_TOKEN_RE.replace(withStableTokensMasked) { m ->
        if (m.value.any(Char::isDigit)) "n" else m.value
    }
    return withDigitBearingTokensMasked.replace(SHAPE_WHITESPACE_RE, " ").trim()
}

private fun groupByShape(entries: List<LogEntry>): List<List<LogEntry>> {
    val groups = LinkedHashMap<String, MutableList<LogEntry>>()
    entries.forEach { entry -> groups.getOrPut(messageShapeKey(entry.msg)) { mutableListOf() }.add(entry) }
    return groups.values.toList()
}

private fun buildMessages(
    tag: String,
    group: List<LogEntry>,
    lifelineIdByTag: Map<String, String>,
    resolved: List<LogEntry>,
    entryIndexById: Map<Int, Int>,
    options: Seq3GenerateOptions,
    sourceTraceCallEntryIds: Set<Int> = emptySet(),
    callbackRegistrarFirstIndexByTag: Map<String, Int> = emptyMap(),
    elapsedByEntryId: Map<Int, Long> = emptyMap(),
): List<Seq3Message> {
    val result = tokenizeSeq3Messages(tag, group.map { Seq3TokenizeInput(it.id.toString(), it.msg) })
    val match = result.match
    if (result.compiled && match != null) {
        return listOf(
            toMessage(
                tag, match, group, result.captureValuesByOccurrence, lifelineIdByTag, resolved, entryIndexById, options,
                sourceTraceCallEntryIds, callbackRegistrarFirstIndexByTag, elapsedByEntryId,
            ),
        )
    }
    // The shape-grouped candidates turned out not to share a provable pattern — fall back to one
    // literal message per occurrence rather than dropping any log row. A single-occurrence
    // tokenizeSeq3Messages call always compiles (see that function's own doc), so `!!` here can
    // never actually fail.
    return group.map { entry ->
        val single = tokenizeSeq3Messages(tag, listOf(Seq3TokenizeInput(entry.id.toString(), entry.msg)))
        toMessage(
            tag, single.match!!, listOf(entry), single.captureValuesByOccurrence, lifelineIdByTag, resolved, entryIndexById, options,
            sourceTraceCallEntryIds, callbackRegistrarFirstIndexByTag, elapsedByEntryId,
        )
    }
}

/** One [Seq3Occurrence] from a raw [LogEntry] plus whatever [captureValues] the tokenizer proved
 *  for it — the exact shape every occurrence in this package is built from, shared by [toMessage]
 *  and [addSeq3MessageFromSelection] so the two never drift on what an occurrence looks like.
 *  [elapsedByEntryId] is `unrollLogTimeline`'s day-unrolled map, keyed the same way this file's own
 *  `entryIndexById` is; a miss (entry outside whatever range was unrolled, or an unparseable `ts` —
 *  same condition that already leaves [Seq3Occurrence.timestampMillis] null) simply leaves
 *  [Seq3Occurrence.elapsedMillis] null, its documented "no monotonic data" default. */
private fun toOccurrence(entry: LogEntry, captureValues: Map<String, String>, elapsedByEntryId: Map<Int, Long> = emptyMap()): Seq3Occurrence {
    val millis = parseMillisOfDay(entry.ts)
    return Seq3Occurrence(
        entryId = entry.id,
        timestampMillis = millis.takeIf { it != TS_UNKNOWN },
        rawTimestamp = entry.ts,
        pid = entry.pid,
        tid = entry.tid,
        level = entry.level.key,
        text = entry.msg,
        captureValues = captureValues,
        elapsedMillis = elapsedByEntryId[entry.id],
    )
}

private fun toMessage(
    tag: String,
    match: Seq3Match,
    group: List<LogEntry>,
    captureValuesByOccurrence: Map<String, Map<String, String>>,
    lifelineIdByTag: Map<String, String>,
    resolved: List<LogEntry>,
    entryIndexById: Map<Int, Int>,
    options: Seq3GenerateOptions,
    sourceTraceCallEntryIds: Set<Int> = emptySet(),
    callbackRegistrarFirstIndexByTag: Map<String, Int> = emptyMap(),
    elapsedByEntryId: Map<Int, Long> = emptyMap(),
): Seq3Message {
    val occurrences = group.map { entry -> toOccurrence(entry, captureValuesByOccurrence[entry.id.toString()].orEmpty(), elapsedByEntryId) }
    return Seq3Message(
        // reassigned once every tag's messages are merged and sorted into log-clock order
        id = "",
        match = match,
        fromLifelineId = lifelineIdByTag.getValue(tag),
        toLifelineId = inferTarget(
            tag, group, resolved, entryIndexById, lifelineIdByTag, options, sourceTraceCallEntryIds, callbackRegistrarFirstIndexByTag,
        ),
        labelTemplate = match.template,
        repeat = options.defaultRepeat,
        repeatThreshold = options.defaultRepeatThreshold,
        occurrences = occurrences,
    )
}

// ── Target inference ─────────────────────────────────────────────────────────────────────────
//
// "From is reliable (the tag), so it gets no affordance; To is the one thing the generator cannot
// infer" — this is deliberately conservative. For each occurrence, only its IMMEDIATE successor in
// the resolved range is ever considered as a candidate target (the same one-hop-only posture
// `diagram.SeqDiagramBuilder`'s own thread-handoff/correlation evidence used), and a target is
// only assigned when a clear majority of the message's evidenced occurrences agree AND that
// candidate tag is itself a lifeline this document actually kept. Anything short of that leaves
// `toLifelineId == null` — never a guess, and never a fabricated lifeline for a tag that didn't
// make the cut (see Seq3Model.kt's own doc on why a null target must never be defaulted away).
//
// [sourceTraceCallEntryIds] is the third, OPT-IN signal (post-ship addition): the entryIds of every
// log line `SourceTraceInferenceEngine` independently proved is the callee-side evidence of a real
// source-level call (see [resolveSourceTraceCallEntryIds]'s own doc for exactly what that means and
// how it's computed once per [generateSeq3] call). It is folded into the SAME evidenced/considered
// vote thread-handoff and correlation-token already use — never a bypass of [TARGET_CONFIDENCE_RATIO]
// — so a caller who supplies no index, or turns the option off, sees byte-identical inference to
// before this signal existed (the set is simply empty).
//
// [callbackRegistrarFirstIndexByTag] is the fourth signal (WP5): the earliest [resolved] index at
// which a given tag registered ANY callback/listener (`Seq3Correlation.isCallbackRegistration`),
// keyed by tag — see [resolveCallbackRegistrarFirstIndexByTag]'s own doc. Folded into the SAME vote
// as the other three: it never overrides [TARGET_CONFIDENCE_RATIO]/[MIN_TARGET_EVIDENCE_COUNT], it
// only ever adds one more ballot a candidate can win with.

private const val TARGET_CONFIDENCE_RATIO = 0.6
private const val MIN_TARGET_EVIDENCE_COUNT = 1

/**
 * Runs [SourceTraceInferenceEngine.resolve] ONCE over [resolved] — never per-message, which would be
 * wildly expensive — and reduces its result down to exactly what [inferTarget] needs: the set of
 * entryIds the source trace independently confirmed as the CALLEE side of a real call (a
 * `DiagramTraceCall.callEntryId`, per that type's own doc — the log line where source-level evidence
 * first proves a call landed in a different method, which is exactly the "did control actually cross
 * into this next tag" question target inference is trying to answer). Returns an empty set — the
 * same as if this signal did not exist — whenever the option is off or no index was supplied; this
 * function never builds or triggers a [SourceIndex] itself.
 */
private fun resolveSourceTraceCallEntryIds(
    resolved: List<LogEntry>,
    options: Seq3GenerateOptions,
    sourceIndex: SourceIndex?,
    cancellationCheck: () -> Unit,
): Set<Int> {
    if (!options.sourceTraceEnabled || sourceIndex == null) return emptySet()
    return SourceTraceInferenceEngine(sourceIndex)
        .resolve(resolved, CancellationCheck(cancellationCheck))
        .calls.mapTo(HashSet()) { it.callEntryId }
}

/**
 * ONE forward pass over [resolved] (never per-candidate — see [inferTarget]'s own doc on why that
 * matters) recording, per tag, the index of its EARLIEST [Seq3Correlation.isCallbackRegistration]
 * hit. [inferTarget] only ever needs "did this tag register a callback before THIS candidate
 * occurrence" — the earliest index answers that with a single `<` comparison per candidate
 * (`earliest < candidateIndex`), no per-candidate rescan required. Returns an empty map — the same
 * as if this signal did not exist — whenever the option is off, matching
 * [resolveSourceTraceCallEntryIds]'s own zero-cost-when-off contract.
 */
private fun resolveCallbackRegistrarFirstIndexByTag(resolved: List<LogEntry>, options: Seq3GenerateOptions): Map<String, Int> {
    if (!options.callbackInferenceEnabled) return emptyMap()
    val firstIndexByTag = HashMap<String, Int>()
    resolved.forEachIndexed { index, entry ->
        if (entry.tag !in firstIndexByTag && isCallbackRegistration(entry) != null) firstIndexByTag[entry.tag] = index
    }
    return firstIndexByTag
}

// Walks the evidence sources (adjacent-entry thread-handoff, correlation tokens, callback
// registration) in a fixed priority order, each an independent early-return branch — splitting
// this into sub-functions would just relocate the same priority chain, not simplify it.
@Suppress("CyclomaticComplexMethod")
private fun inferTarget(
    tag: String,
    group: List<LogEntry>,
    resolved: List<LogEntry>,
    entryIndexById: Map<Int, Int>,
    lifelineIdByTag: Map<String, String>,
    options: Seq3GenerateOptions,
    sourceTraceCallEntryIds: Set<Int> = emptySet(),
    callbackRegistrarFirstIndexByTag: Map<String, Int> = emptyMap(),
): String? {
    val candidateCounts = LinkedHashMap<String, Int>()
    var consideredCount = 0
    group.forEach { entry ->
        val index = entryIndexById[entry.id] ?: return@forEach
        val nextIndex = index + 1
        val next = resolved.getOrNull(nextIndex) ?: return@forEach
        if (next.tag == tag) return@forEach
        // Callback evidence: the candidate line itself looks like a fired callback, AND its tag
        // registered *some* callback strictly earlier in the range than this candidate occurrence
        // — see this section's header for why an exact registration/firing name match isn't
        // attempted.
        val callbackEvidenced = options.callbackInferenceEnabled &&
            looksInboundCallback(next) &&
            (callbackRegistrarFirstIndexByTag[next.tag]?.let { it < nextIndex } == true)
        val evidenced = (options.threadHandoffEnabled && isThreadHandoff(next, entry)) ||
            (options.correlationTokenEnabled && hasSharedCorrelationToken(next, entry)) ||
            next.id in sourceTraceCallEntryIds ||
            callbackEvidenced
        if (!evidenced) return@forEach
        consideredCount++
        if (next.tag in lifelineIdByTag) candidateCounts[next.tag] = (candidateCounts[next.tag] ?: 0) + 1
    }
    if (consideredCount == 0) return null
    val best = candidateCounts.entries.maxByOrNull { it.value } ?: return null
    if (best.value < MIN_TARGET_EVIDENCE_COUNT) return null
    if (best.value.toDouble() / consideredCount < TARGET_CONFIDENCE_RATIO) return null
    return lifelineIdByTag[best.key]
}

// ── Add one message from an arbitrary row selection (queue panel's "＋ Add") ────────────────────
//
// `generateSeq3` only ever discovers messages by scanning a whole range tag-by-tag; nothing lets a
// user build ONE message from rows they picked themselves. This is that capability — deliberately
// reusing [tokenizeSeq3Messages] and [toOccurrence] (the exact same pieces [buildMessages]/
// [toMessage] are built from) rather than a second implementation of "log rows -> Seq3Message".

/** Outcome of [addSeq3MessageFromSelection]. [Rejected.reason] is meant to be shown verbatim in the
 *  queue panel — see that function's own doc for the exact strings it returns. */
sealed class Seq3AddResult {
    data class Added(val document: Seq3Document, val newMessageId: String) : Seq3AddResult()

    data class Rejected(val reason: String) : Seq3AddResult()
}

/**
 * Builds ONE new [Seq3Message] from [selectedEntries] and appends it (and, if needed, a new
 * [Seq3Lifeline]) to [document]. [selectedEntries] must share exactly one [LogEntry.tag] — a
 * message's [Seq3Match.tag] is singular by construction (mirrors every generated message), so a
 * mixed-tag selection is rejected rather than guessing a dominant tag. An existing lifeline for that
 * tag is reused; a brand-new tag gets a fresh lifeline appended at the end of [Seq3Document.lifelines]
 * (`ordinal = document.lifelines.size`, same convention [rankLifelines] uses for a freshly ranked
 * one). [Seq3Message.toLifelineId] is always left null — "needs a target", the same conservative
 * default [inferTarget] leaves an unresolved message at; a user-picked row selection has no adjacent-
 * entry evidence of its own to infer from, so this function never attempts to.
 */
fun addSeq3MessageFromSelection(
    document: Seq3Document,
    selectedEntries: List<LogEntry>,
    position: Seq3InsertionPosition = Seq3InsertionPosition.End,
): Seq3AddResult {
    if (selectedEntries.isEmpty()) return Seq3AddResult.Rejected("Select at least one log row")
    val tags = selectedEntries.mapTo(linkedSetOf()) { it.tag }
    if (tags.size > 1) return Seq3AddResult.Rejected("Select rows from a single tag")
    val tag = tags.single()

    val existingLifeline = document.lifelines.firstOrNull { tag in it.tagIds }
    val lifeline = existingLifeline ?: Seq3Lifeline(id = tag, name = tag, tagIds = setOf(tag), ordinal = document.lifelines.size)
    val withLifeline = if (existingLifeline != null) document else document.copy(lifelines = document.lifelines + lifeline)

    val sorted = selectedEntries.sortedBy { it.id }
    val tokenized = tokenizeSeq3Messages(tag, sorted.map { Seq3TokenizeInput(it.id.toString(), it.msg) })
    val match = tokenized.match ?: return Seq3AddResult.Rejected(tokenized.error ?: "Selected rows do not share a provable pattern")
    // A selection can cross midnight even when every *selected* timestamp is after midnight.  Its
    // persisted neighbours are the evidence that tells the unroller which day that 00:00 reading
    // belongs to, so align the selected rows with every existing occurrence before assigning their
    // elapsed values.  Do not rewrite prior occurrences: old documents may intentionally retain
    // their saved elapsed axis, and this command owns only the message it is adding.
    val timelinePoints = linkedMapOf<Int, LogTimelinePoint>()
    document.messages.asSequence()
        .flatMap { it.occurrences.asSequence() }
        .forEach { occurrence ->
            timelinePoints.putIfAbsent(
                occurrence.entryId,
                LogTimelinePoint(occurrence.entryId, occurrence.timestampMillis, occurrence.rawTimestamp),
            )
        }
    sorted.forEach { entry ->
        val millis = parseMillisOfDay(entry.ts).takeUnless { it == TS_UNKNOWN }
        timelinePoints[entry.id] = LogTimelinePoint(entry.id, millis, entry.ts)
    }
    val elapsedByEntryId = unrollLogTimeline(timelinePoints.values.sortedBy { it.id }).byId
    val occurrences = sorted.map { entry -> toOccurrence(entry, tokenized.captureValuesByOccurrence[entry.id.toString()].orEmpty(), elapsedByEntryId) }

    val newMessageId = nextSeq3MessageId(withLifeline)
    val message = Seq3Message(
        id = newMessageId,
        match = match,
        fromLifelineId = lifeline.id,
        toLifelineId = null,
        labelTemplate = match.template,
        repeat = withLifeline.defaultRepeat,
        occurrences = occurrences,
    )
    val insertionIndex = resolveSeq3InsertionIndex(withLifeline.messages, position)
        ?: return Seq3AddResult.Rejected("Invalid message insertion position")
    val insertedMessages = withLifeline.messages.toMutableList().apply { add(insertionIndex, message) }
    val inserted = withLifeline.copy(messages = insertedMessages)
    val withOrder = insertSeq3RowRefsForNewMessage(document, inserted, message, position)
    return Seq3AddResult.Added(
        inheritSeq3FragmentMembership(document, withOrder, message, position),
        newMessageId,
    )
}

/**
 * Adds a message authored without log evidence. The caller must provide both endpoint choices for
 * arrow kinds, an explicit insertion position, and may optionally provide a timeline timestamp.
 * No synthetic [Seq3Occurrence] is created: custom rows have no real log line to navigate to, and
 * the renderer handles their evidence-free shape directly.
 *
 * If [Seq3CustomMessageSpec.fragmentId] is set, the new message is also added to that existing
 * semantic fragment. This supports inserting an authored message into an existing OPT/ALT/LOOP/PAR
 * section without manufacturing a second, overlapping fragment.
 */

private fun resolveSeq3CustomMessageTarget(spec: Seq3CustomMessageSpec, from: Seq3Lifeline, document: Seq3Document): Seq3CustomMessageResult.Rejected? =
    // [addSeq3CustomMessage]'s own per-kind target validation was pulled out into this function
    // (WP9) once the LOST/FOUND branch pushed the caller over detekt's CyclomaticComplexMethod
    // threshold. The logic is unchanged; the resolved nullable target or rejection reason keeps
    // the caller's early-return shape as a single `when`.
    // No `else`: exhaustive on purpose (WP8) so a new Seq3Kind forces a decision here instead of
    // silently inheriting the CALL/RETURN/ASYNC "ordinary target lifeline" rule.
    when (spec.kind) {
        Seq3Kind.NOTE ->
            if (spec.toLifelineId != null) Seq3CustomMessageResult.Rejected("A note message cannot have a target lifeline") else null
        Seq3Kind.SELF ->
            if (spec.toLifelineId != null && spec.toLifelineId != from.id) {
                Seq3CustomMessageResult.Rejected("A self message must target its source lifeline")
            } else {
                null
            }
        // WP10: CREATE/DESTROY are ordinary targeted arrows too (unlike WP9's LOST/FOUND) — the
        // whole point of the feature is a REAL `toLifelineId` naming the constructed/destroyed
        // lifeline, so they need the exact same "target is required and must exist" validation as
        // CALL/RETURN/ASYNC, not a new rule.
        Seq3Kind.CALL, Seq3Kind.RETURN, Seq3Kind.ASYNC, Seq3Kind.CREATE, Seq3Kind.DESTROY -> when {
            spec.toLifelineId == null -> Seq3CustomMessageResult.Rejected("Target lifeline is required")
            document.lifelines.none { it.id == spec.toLifelineId } -> Seq3CustomMessageResult.Rejected("Unknown target lifeline")
            else -> null
        }
        // Same shape as NOTE just above: `toLifelineId` is meaningless for LOST/FOUND
        // (Seq3Kind's own doc), so a caller-supplied target is rejected outright rather than
        // silently dropped — dropping it would let a custom-message form "succeed" while
        // quietly ignoring a field the user explicitly filled in.
        Seq3Kind.LOST, Seq3Kind.FOUND ->
            if (spec.toLifelineId != null) Seq3CustomMessageResult.Rejected("A lost/found message cannot have a target lifeline") else null
    }

/** The actual `toLifelineId` value for a validated spec — SELF always resolves to its own
 *  source, NOTE/LOST/FOUND always resolve to null, and CALL/RETURN/ASYNC pass through whatever
 *  the caller supplied (already proven non-null/known by [resolveSeq3CustomMessageTarget]). Kept
 *  separate from that function's rejection check so neither one duplicates the other's `when`. */
private fun seq3CustomMessageTargetValue(spec: Seq3CustomMessageSpec, from: Seq3Lifeline): String? = when (spec.kind) {
    Seq3Kind.SELF -> from.id
    Seq3Kind.NOTE, Seq3Kind.LOST, Seq3Kind.FOUND -> null
    // WP10: CREATE/DESTROY pass the caller-supplied target through unchanged, same as
    // CALL/RETURN/ASYNC — already proven non-null/known by resolveSeq3CustomMessageTarget above.
    Seq3Kind.CALL, Seq3Kind.RETURN, Seq3Kind.ASYNC, Seq3Kind.CREATE, Seq3Kind.DESTROY -> spec.toLifelineId
}

@Suppress("ReturnCount")
fun addSeq3CustomMessage(document: Seq3Document, spec: Seq3CustomMessageSpec): Seq3CustomMessageResult {
    val text = spec.text.trim()
    if (text.isEmpty()) return Seq3CustomMessageResult.Rejected("Message text is required")
    val from = document.lifelines.firstOrNull { it.id == spec.fromLifelineId }
        ?: return Seq3CustomMessageResult.Rejected("Unknown source lifeline")
    resolveSeq3CustomMessageTarget(spec, from, document)?.let { rejection -> return rejection }
    val to = seq3CustomMessageTargetValue(spec, from)
    val fragment = spec.fragmentId?.let { id ->
        document.fragments.firstOrNull { it.id == id }
            ?: return Seq3CustomMessageResult.Rejected("Unknown fragment")
    }
    val insertionIndex = resolveSeq3InsertionIndex(document.messages, spec.position)
        ?: return Seq3CustomMessageResult.Rejected("Invalid message insertion position")
    val newMessageId = nextSeq3MessageId(document)
    val tag = from.tagIds.firstOrNull() ?: from.id
    val rawTimestamp = spec.rawTimestamp.trim()
    val message = Seq3Message(
        id = newMessageId,
        match = Seq3Match(tag = tag, template = text),
        fromLifelineId = from.id,
        toLifelineId = to,
        labelTemplate = text,
        kind = spec.kind,
        repeat = spec.repeat,
        authoring = Seq3Authoring.EDITED,
        occurrences = emptyList(),
        manualTimestampMillis = spec.timestampMillis ?: parseSeq3Timestamp(rawTimestamp),
        manualRawTimestamp = rawTimestamp,
    )
    val messages = document.messages.toMutableList().apply { add(insertionIndex, message) }
    val updatedFragments = document.fragments.map { current ->
        if (current.id != fragment?.id) {
            current
        } else {
            val ids = (current.messageIds + newMessageId).distinct()
            current.copy(messageIds = ids.sortedBy { id -> messages.indexOfFirst { it.id == id } })
        }
    }
    val updated = document.copy(messages = messages, fragments = updatedFragments)
    val withOrder = insertSeq3RowRefsForNewMessage(document, updated, message, spec.position)
    return Seq3CustomMessageResult.Added(
        document = inheritSeq3FragmentMembership(document, withOrder, message, spec.position),
        newMessageId = newMessageId,
        insertionIndex = insertionIndex,
    )
}

/** Changes only the author-controlled timestamp, retaining all immutable log evidence. Passing a
 *  null millis value and a blank raw value clears the override and restores evidence-based order. */
fun updateSeq3MessageTimestamp(
    document: Seq3Document,
    messageId: String,
    timestampMillis: Long?,
    rawTimestamp: String = "",
): Seq3MessageEditResult {
    if (document.messages.none { it.id == messageId }) return Seq3MessageEditResult.Rejected("Unknown message")
    val normalizedRawTimestamp = rawTimestamp.trim()
    val updated = document.copy(
        messages = document.messages.map { message ->
            if (message.id == messageId) {
                message.copy(
                    manualTimestampMillis = timestampMillis ?: parseSeq3Timestamp(normalizedRawTimestamp),
                    manualRawTimestamp = normalizedRawTimestamp,
                    authoring = Seq3Authoring.EDITED,
                )
            } else {
                message
            }
        },
    )
    return Seq3MessageEditResult.Updated(updated)
}

/** Changes visibility for one evidence row only. Parent message visibility remains separate, so
 * hiding a single occurrence never hides its siblings and hiding the parent still hides all of
 * the message's canvas output. */
fun setSeq3OccurrenceVisibility(
    document: Seq3Document,
    messageId: String,
    entryId: Int,
    visibility: Seq3Visibility,
): Seq3MessageEditResult {
    val message = document.messages.firstOrNull { it.id == messageId }
        ?: return Seq3MessageEditResult.Rejected("Unknown message")
    if (message.occurrences.none { it.entryId == entryId }) {
        return Seq3MessageEditResult.Rejected("Unknown occurrence")
    }
    val updated = document.copy(
        messages = document.messages.map { current ->
            if (current.id != messageId) current else current.copy(
                occurrences = current.occurrences.map { occurrence ->
                    if (occurrence.entryId == entryId) occurrence.copy(visibility = visibility) else occurrence
                },
            )
        },
    )
    return Seq3MessageEditResult.Updated(updated)
}

private fun seq3EntryIdOf(message: Seq3Message): Int = message.occurrences.firstOrNull()?.entryId ?: Int.MAX_VALUE

/** Used by [moveSeq3OccurrenceOut]'s move-out reinsertion to place the extracted message and the
 *  shrunken source back into `document.messages` — pulled out to a top-level function (rather than
 *  a local `fun` closing over that call's state, as it used to be) purely to keep the two extra
 *  branches this needed for the midnight fix off `moveSeq3OccurrenceOut`'s own cyclomatic
 *  complexity count; the two functions don't share any state. */
private fun seq3ComesAfter(left: Seq3Message, right: Seq3Message): Boolean {
    // Day-unrolled axis (falls back to the wall-clock reading for a message with no elapsedMillis
    // anywhere in its evidence — see primaryElapsedMillis's own doc). This reinsertion feeds
    // `document.messages`, the DURABLE order (LOG_ORDER returns it as-is, seq3ChronologicalOrder
    // tiebreaks on it, seq3ChronologicalFallbacks walks it) — comparing raw millis-of-day here
    // would misplace a post-midnight extraction below every pre-midnight message, corrupting
    // stored order rather than just one rendering.
    val leftTimestamp = left.primaryElapsedMillis ?: left.primaryTimestampMillis ?: Long.MAX_VALUE
    val rightTimestamp = right.primaryElapsedMillis ?: right.primaryTimestampMillis ?: Long.MAX_VALUE
    return leftTimestamp > rightTimestamp ||
        (leftTimestamp == rightTimestamp && seq3EntryIdOf(left) > seq3EntryIdOf(right))
}

/** Splits one real log occurrence out of a repeated message. The extracted message keeps the
 *  source pattern, endpoints, kind and label, but receives its own stable id and is inserted in
 *  chronological queue position using that occurrence's timestamp. Unknown timestamps sort
 *  after known ones, matching the queue's existing ordering convention. */
fun moveSeq3OccurrenceOut(document: Seq3Document, messageId: String, entryId: Int): Seq3MessageEditResult {
    val sourceIndex = document.messages.indexOfFirst { it.id == messageId }
    if (sourceIndex < 0) return Seq3MessageEditResult.Rejected("Unknown message")
    val source = document.messages[sourceIndex]
    if (source.occurrences.size <= 1) return Seq3MessageEditResult.Rejected("The message has no repeated occurrence to move")
    val occurrence = source.occurrences.firstOrNull { it.entryId == entryId }
        ?: return Seq3MessageEditResult.Rejected("Unknown occurrence")
    val remainingOccurrences = source.occurrences.filterNot { it.entryId == entryId }
    val newMessageId = nextSeq3MessageId(document)
    val extracted = source.copy(
        id = newMessageId,
        occurrences = listOf(occurrence),
        authoring = Seq3Authoring.EDITED,
        movedOutFromMessageId = source.id,
        orderPin = null,
        manualTimestampMillis = null,
        manualRawTimestamp = "",
    )
    val updatedSource = source.copy(
        occurrences = remainingOccurrences,
        authoring = Seq3Authoring.EDITED,
        orderPin = null,
    )
    val remainingMessages = document.messages.toMutableList().apply { removeAt(sourceIndex) }

    fun insertChronologically(message: Seq3Message) {
        val index = remainingMessages.indexOfFirst { seq3ComesAfter(it, message) }
            .takeIf { it >= 0 } ?: remainingMessages.size
        remainingMessages.add(index, message)
    }
    insertChronologically(updatedSource)
    insertChronologically(extracted)

    fun repoint(ids: List<String>): List<String> = if (messageId !in ids) {
        ids
    } else {
        (ids + newMessageId).distinct().sortedBy { remainingMessages.indexOfFirst { message -> message.id == it } }
    }

    fun repointOccurrenceRefs(refs: List<Seq3OccurrenceRef>): List<Seq3OccurrenceRef> =
        refs.map { ref ->
            if (ref.messageId == messageId && ref.entryId == entryId) {
                ref.copy(messageId = newMessageId)
            } else {
                ref
            }
        }.distinct()
    return Seq3MessageEditResult.Updated(
        document.copy(
            messages = remainingMessages,
            fragments = document.fragments.map {
                it.copy(
                    messageIds = repoint(it.messageIds),
                    occurrenceRefs = repointOccurrenceRefs(it.occurrenceRefs),
                )
            },
            notes = document.notes.map { it.copy(messageIds = repoint(it.messageIds)) },
        ),
    )
}

/** Moves several checked occurrences out as one undoable command. At least one occurrence must
 * remain in every source group; otherwise the group itself would disappear and the operation
 * would no longer mean "move out". */
fun moveSeq3OccurrencesOut(document: Seq3Document, references: List<Seq3OccurrenceRef>): Seq3MessageEditResult {
    val distinctReferences = references.distinct()
    if (distinctReferences.isEmpty()) return Seq3MessageEditResult.Rejected("Select at least one occurrence")
    val selectedByMessage = distinctReferences.groupBy { it.messageId }
    selectedByMessage.forEach { (messageId, refs) ->
        val message = document.messages.firstOrNull { it.id == messageId }
            ?: return Seq3MessageEditResult.Rejected("Unknown message")
        if (refs.size >= message.occurrences.size) {
            return Seq3MessageEditResult.Rejected("Keep at least one occurrence in each message group")
        }
    }
    var current = document
    distinctReferences.forEach { reference ->
        current = when (val result = moveSeq3OccurrenceOut(current, reference.messageId, reference.entryId)) {
            is Seq3MessageEditResult.Updated -> result.document
            is Seq3MessageEditResult.Rejected -> return result
        }
    }
    return Seq3MessageEditResult.Updated(current)
}

/** Parses the same clock format used by log rows. Unknown/free-form text remains displayable as
 *  [Seq3Message.manualRawTimestamp], but does not participate in chronological sorting. */
fun parseSeq3Timestamp(rawTimestamp: String): Long? =
    parseMillisOfDay(rawTimestamp.trim()).takeIf { it != TS_UNKNOWN }

/** Moves one message to an explicit queue position without changing its endpoints, text, evidence,
 *  or timestamp. The position is resolved after removing the message, so `AtIndex(0)` always means
 *  the first final row and moving relative to the message itself is rejected safely. */
@Suppress("ReturnCount") // One early return per rejection reason reads clearer than a nested result chain.
fun moveSeq3Message(document: Seq3Document, messageId: String, position: Seq3InsertionPosition): Seq3MessageEditResult {
    val currentIndex = document.messages.indexOfFirst { it.id == messageId }
    if (currentIndex < 0) return Seq3MessageEditResult.Rejected("Unknown message")
    val message = document.messages[currentIndex]
    val remaining = document.messages.toMutableList().apply { removeAt(currentIndex) }
    val insertionIndex = resolveSeq3InsertionIndex(remaining, position)
        ?: return Seq3MessageEditResult.Rejected("Invalid message insertion position")
    remaining.add(insertionIndex, message)

    val startingOrder = if (document.rowOrder.isEmpty()) seq3DefaultRowOrder(document) else seq3ReconcileRowOrder(document)
    val movingRows = startingOrder.filter { it.messageId == messageId }
    if (movingRows.isEmpty()) return Seq3MessageEditResult.Rejected("Message has no rows to move")
    val rowsWithoutMessage = startingOrder.filterNot { it.messageId == messageId }
    val rowIndex = resolveSeq3RowInsertionIndex(document.copy(messages = remaining), rowsWithoutMessage, position)
        ?: return Seq3MessageEditResult.Rejected("Invalid message insertion position")
    val reorderedRows = rowsWithoutMessage.toMutableList().apply { addAll(rowIndex, movingRows) }
    if (remaining == document.messages && reorderedRows == startingOrder) return Seq3MessageEditResult.Updated(document)
    val updated = document.copy(messages = remaining, rowOrder = reorderedRows)
    if (updated == document) return Seq3MessageEditResult.Updated(document)
    return Seq3MessageEditResult.Updated(reassignSeq3FragmentMembership(document, updated, movingRows))
}

/** Reorders an exact occurrence row, materializing legacy chronology only when the first manual
 *  row move is made. A null occurrence ref on an evidence-backed summary moves the whole parent;
 *  custom rows with no evidence still move as their single row. Every other ref stays present,
 *  including hidden evidence rows. */
fun moveSeq3Row(document: Seq3Document, rowRef: Seq3RowRef, position: Seq3InsertionPosition): Seq3MessageEditResult {
    val message = document.messages.firstOrNull { it.id == rowRef.messageId }
        ?: return Seq3MessageEditResult.Rejected("Unknown message")
    return moveSeq3RowForMessage(document, rowRef, position, message)
}

private fun moveSeq3RowForMessage(
    document: Seq3Document,
    rowRef: Seq3RowRef,
    position: Seq3InsertionPosition,
    message: Seq3Message,
): Seq3MessageEditResult {
    if (rowRef.occurrenceEntryId != null && message.occurrences.none { it.entryId == rowRef.occurrenceEntryId }) {
        return Seq3MessageEditResult.Rejected("Unknown occurrence")
    }
    if (rowRef.occurrenceEntryId == null && message.occurrences.isNotEmpty()) {
        if (position.targetsMessage(message.id)) return Seq3MessageEditResult.Updated(document)
        return moveSeq3Message(document, message.id, position)
    }
    return moveSeq3ExactRow(document, rowRef, position)
}

private fun moveSeq3ExactRow(
    document: Seq3Document,
    rowRef: Seq3RowRef,
    position: Seq3InsertionPosition,
): Seq3MessageEditResult {
    val startingOrder = if (document.rowOrder.isEmpty()) seq3DefaultRowOrder(document) else seq3ReconcileRowOrder(document)
    val resolvedRef = if (rowRef.occurrenceEntryId == null && rowRef !in startingOrder) {
        startingOrder.firstOrNull { it.messageId == rowRef.messageId } ?: rowRef
    } else {
        rowRef
    }
    val currentIndex = startingOrder.indexOf(resolvedRef)
    if (currentIndex < 0) return Seq3MessageEditResult.Rejected("Unknown row")
    if ((position is Seq3InsertionPosition.BeforeRow && position.rowRef == rowRef) ||
        (position is Seq3InsertionPosition.AfterRow && position.rowRef == rowRef)
    ) return Seq3MessageEditResult.Updated(document)
    val remaining = startingOrder.toMutableList().apply { removeAt(currentIndex) }
    val insertionIndex = resolveSeq3RowInsertionIndex(document, remaining, position)
        ?: return Seq3MessageEditResult.Rejected("Invalid row insertion position")
    remaining.add(insertionIndex, resolvedRef)
    if (remaining == startingOrder) return Seq3MessageEditResult.Updated(document)
    val updated = document.copy(rowOrder = remaining)
    return Seq3MessageEditResult.Updated(reassignSeq3FragmentMembership(document, updated, listOf(resolvedRef)))
}

/** Lets a drop decide fragment membership. A fragment box spans its earliest member row to its
 *  latest, so a moved row that stays a member while landing outside the box would stretch it over
 *  everything in between. After a move, [movedRows] (every moved row of one parent message — a
 *  single exact row, or a whole-template block) take the same interior-boundary rule as
 *  [inheritSeq3FragmentMembership]: a fragment contains the moved rows only when BOTH visible
 *  neighbours of the drop (the rows just outside the moved block) are members of it.
 *
 *  - **Leaves** F (member, not interior): the rows' refs are removed. A fragment holding the message
 *    only through `messageIds` first materialises `occurrenceRefs` for the message's other rows,
 *    because exact refs constrain that message's membership in both exact-row checks and the
 *    drawn-row projection (including represented summaries). When no exact ref is left the message
 *    id is removed too, otherwise membership would fall back to `messageIds` and pull every row back in.
 *  - **Joins** G (not a member, interior): refs are added (a template-level fragment covering the
 *    whole moved message just gains the id), and the id is inserted in message order.
 *  - **Last member:** a fragment whose only visible members are the moved rows is left unchanged —
 *    it travels with them rather than being emptied.
 *  - `elseOperands` are untouched; an operand whose anchor left the fragment already falls back
 *    through the anchor-resolution contract.
 *  A moved row that is not drawn (hidden) has no neighbours, so nothing changes. */
@Suppress("CyclomaticComplexMethod") // The join and leave branches mirror each other; splitting them hides the shared rule.
private fun reassignSeq3FragmentMembership(
    original: Seq3Document,
    updated: Seq3Document,
    movedRows: List<Seq3RowRef>,
): Seq3Document {
    if (original.fragments.isEmpty() || movedRows.isEmpty()) return updated
    val messageId = movedRows.first().messageId
    val movedSet = movedRows.toSet()
    val rows = seq3CurrentCanvasRowRefs(updated)
    val messagesById = updated.messages.associateBy { it.id }
    val membershipByFragment = original.fragments.associate { fragment ->
        fragment.id to seq3FragmentDrawnMembershipRows(fragment, rows, messagesById)
    }
    val movedIndices = rows.indices.filter { rows[it] in movedSet }
    if (movedIndices.isEmpty() || movedIndices.last() - movedIndices.first() != movedIndices.size - 1) return updated
    val before = rows.getOrNull(movedIndices.first() - 1)
    val after = rows.getOrNull(movedIndices.last() + 1)
    val allMessageRows = updated.rowOrder.filter { it.messageId == messageId }
    val coversWholeMessage = allMessageRows.all { it in movedSet }
    val messagePositions = updated.messages.withIndex().associate { (index, message) -> message.id to index }
    val fragments = updated.fragments.map { fragment ->
        val membership = membershipByFragment[fragment.id].orEmpty()
        if (rows.none { it !in movedSet && it in membership }) return@map fragment
        val interior = before != null && after != null &&
            before in membership && after in membership
        val hasExactRefs = fragment.occurrenceRefs.any { it.messageId == messageId }
        if (interior) {
            val joining = movedRows.filterNot { it in membership }
            if (joining.isEmpty()) return@map fragment
            val addedRefs = if (!hasExactRefs && coversWholeMessage) {
                emptyList()
            } else {
                joining.mapNotNull { row -> row.occurrenceEntryId?.let { Seq3OccurrenceRef(messageId, it) } }
            }
            val ids = (fragment.messageIds + messageId).distinct()
                .sortedBy { id -> messagePositions[id] ?: Int.MAX_VALUE }
            fragment.copy(messageIds = ids, occurrenceRefs = (fragment.occurrenceRefs + addedRefs).distinct())
        } else {
            val leaving = movedRows.filter { it in membership }
            if (leaving.isEmpty()) return@map fragment
            val leavingEntries = leaving.mapNotNullTo(HashSet()) { it.occurrenceEntryId }
            val keptRefs = if (hasExactRefs) {
                fragment.occurrenceRefs.filterNot { it.messageId == messageId && it.entryId in leavingEntries }
            } else {
                // Template-level membership: every row of the message is a member, so the rows that
                // stay become explicit refs before the moved one is dropped.
                fragment.occurrenceRefs + allMessageRows.filter { it !in movedSet }.mapNotNull { row ->
                    row.occurrenceEntryId?.let { Seq3OccurrenceRef(messageId, it) }
                }
            }
            val messageStillExact = keptRefs.any { it.messageId == messageId }
            fragment.copy(
                messageIds = if (messageStillExact) fragment.messageIds else fragment.messageIds.filterNot { it == messageId },
                occurrenceRefs = keptRefs.distinct(),
            )
        }
    }
    return updated.copy(fragments = fragments)
}

private fun Seq3InsertionPosition.targetsMessage(messageId: String): Boolean = when (this) {
    is Seq3InsertionPosition.BeforeMessage -> this.messageId == messageId
    is Seq3InsertionPosition.AfterMessage -> this.messageId == messageId
    is Seq3InsertionPosition.BeforeRow -> rowRef.messageId == messageId
    is Seq3InsertionPosition.AfterRow -> rowRef.messageId == messageId
    else -> false
}

private fun insertSeq3RowRefsForNewMessage(
    original: Seq3Document,
    updated: Seq3Document,
    message: Seq3Message,
    position: Seq3InsertionPosition,
): Seq3Document {
    // A plain append on a legacy document keeps the old implicit chronology. Targeted insertions
    // and edits to an already-manually-ordered document materialize and preserve row order.
    val targeted = position !is Seq3InsertionPosition.End
    if (original.rowOrder.isEmpty() && !targeted) return updated
    val rows = if (original.rowOrder.isEmpty()) seq3DefaultRowOrder(original) else seq3ReconcileRowOrder(original)
    val newRows = message.occurrences.map { Seq3RowRef(message.id, it.entryId) }
        .ifEmpty { listOf(Seq3RowRef(message.id)) }
    val insertionIndex = resolveSeq3RowInsertionIndex(original, rows, position) ?: return updated
    val rowOrder = rows.toMutableList().apply { addAll(insertionIndex, newRows) }
    return updated.copy(rowOrder = rowOrder)
}

private fun inheritSeq3FragmentMembership(
    original: Seq3Document,
    updated: Seq3Document,
    message: Seq3Message,
    position: Seq3InsertionPosition,
): Seq3Document {
    val rows = seq3CurrentCanvasRowRefs(original)
    val messagesById = original.messages.associateBy { it.id }
    val memberships = original.fragments.associate { fragment ->
        fragment.id to seq3FragmentDrawnMembershipRows(fragment, rows, messagesById)
    }
    val boundary = resolveSeq3VisibleInsertionBoundary(original, rows, position) ?: return updated
    val before = rows.getOrNull(boundary - 1)
    val after = rows.getOrNull(boundary)
    if (before == null || after == null) return updated
    val inherited = original.fragments.filter { fragment ->
        val membership = memberships[fragment.id].orEmpty()
        before in membership && after in membership
    }.mapTo(HashSet()) { it.id }
    if (inherited.isEmpty()) return updated
    val messagePositions = updated.messages.withIndex().associate { (index, current) -> current.id to index }
    val fragments = updated.fragments.map { fragment ->
        if (fragment.id !in inherited) {
            fragment
        } else {
            val ids = (fragment.messageIds + message.id).distinct().sortedBy { id -> messagePositions[id] ?: Int.MAX_VALUE }
            val refs = if (fragment.occurrenceRefs.isEmpty()) {
                fragment.occurrenceRefs
            } else {
                (fragment.occurrenceRefs + message.occurrences.map { Seq3OccurrenceRef(message.id, it.entryId) }).distinct()
            }
            fragment.copy(messageIds = ids, occurrenceRefs = refs)
        }
    }
    return updated.copy(fragments = fragments)
}

/** Resolve list-position insertions against the full parent list, then map the boundary to a
 *  currently visible row. Hidden parents still occupy canonical queue positions; skipping them
 *  before mapping keeps insertion at index N from drifting past the next visible group member. */
private fun resolveSeq3VisibleInsertionBoundary(
    document: Seq3Document,
    visibleRows: List<Seq3RowRef>,
    position: Seq3InsertionPosition,
): Int? = when (position) {
    is Seq3InsertionPosition.AtIndex ->
        resolveSeq3CanonicalBoundaryToVisible(document, visibleRows, position.index)
    is Seq3InsertionPosition.BeforeMessage ->
        resolveSeq3VisibleMessageBoundary(document, visibleRows, position.messageId, after = false)
    is Seq3InsertionPosition.AfterMessage ->
        resolveSeq3VisibleMessageBoundary(document, visibleRows, position.messageId, after = true)
    else -> resolveSeq3RowInsertionIndex(document, visibleRows, position)
}

private fun resolveSeq3VisibleMessageBoundary(
    document: Seq3Document,
    visibleRows: List<Seq3RowRef>,
    messageId: String,
    after: Boolean,
): Int? {
    if (visibleRows.any { it.messageId == messageId }) {
        val position = if (after) Seq3InsertionPosition.AfterMessage(messageId) else Seq3InsertionPosition.BeforeMessage(messageId)
        return resolveSeq3RowInsertionIndex(document, visibleRows, position)
    }
    val messageIndex = document.messages.indexOfFirst { it.id == messageId }.takeIf { it >= 0 } ?: return null
    val boundary = messageIndex + if (after) 1 else 0
    return resolveSeq3CanonicalBoundaryToVisible(document, visibleRows, boundary)
}

private fun resolveSeq3CanonicalBoundaryToVisible(
    document: Seq3Document,
    rows: List<Seq3RowRef>,
    index: Int,
): Int? {
    if (index !in 0..document.messages.size) return null
    val nextVisibleRow = document.messages.drop(index).firstNotNullOfOrNull { message ->
        rows.indexOfFirst { it.messageId == message.id }.takeIf { it >= 0 }
    }
    val previousVisibleRow = document.messages.take(index).asReversed().firstNotNullOfOrNull { message ->
        rows.indexOfLast { it.messageId == message.id }.takeIf { it >= 0 }
    }
    return nextVisibleRow ?: previousVisibleRow?.plus(1) ?: 0
}

/** Exact membership check for an occurrence row. Drawn summary rows must use
 *  [fragmentContainsDrawnRow], which resolves the evidence represented by that row. */
internal fun fragmentContainsRow(fragment: Seq3Fragment, row: Seq3RowRef): Boolean {
    val hasSpecificRowsForMessage = fragment.occurrenceRefs.any { it.messageId == row.messageId }
    return if (hasSpecificRowsForMessage) {
        row.occurrenceEntryId != null && fragment.occurrenceRefs.any { it.messageId == row.messageId && it.entryId == row.occurrenceEntryId }
    } else {
        row.messageId in fragment.messageIds
    }
}

/** Whether [fragment] contains a row that is actually drawn for [message]. A null occurrence ID
 *  can mean a collapsed/annotation summary or a FIRST_LAST elision. Exact refs only hold a summary
 *  when they intersect the visible evidence represented by that row; FIRST_LAST elisions represent
 *  only the middle evidence, never the first or last displayed arrows. */
internal fun fragmentContainsDrawnRow(
    fragment: Seq3Fragment,
    row: Seq3RowRef,
    message: Seq3Message?,
): Boolean {
    val exactRefs = fragment.occurrenceRefs.filter { it.messageId == row.messageId }
    if (row.occurrenceEntryId != null) {
        return if (exactRefs.isNotEmpty()) exactRefs.any { it.entryId == row.occurrenceEntryId }
        else row.messageId in fragment.messageIds
    }
    if (exactRefs.isEmpty()) return row.messageId in fragment.messageIds
    if (message == null) return false

    val isFirstLastElision = message.kind != Seq3Kind.NOTE && message.toLifelineId != null &&
        message.repeat == Seq3Repeat.FIRST_LAST
    val representedIds = seq3SummaryEvidenceEntryIds(message, isFirstLastElision)
    return exactRefs.any { ref -> ref.entryId in representedIds }
}

/** Evidence represented by a drawn null-occurrence summary row. FIRST_LAST elisions cover only the
 *  middle; other summary rows stand for currently visible evidence of their message. */
internal fun seq3SummaryEvidenceEntryIds(message: Seq3Message, firstLastElision: Boolean): Set<Int> {
    val visibleOccurrences = message.occurrences.filter { it.visibility == Seq3Visibility.VISIBLE }
    val represented = if (
        firstLastElision && visibleOccurrences.size >= 2 &&
        (message.totalOccurrenceCount ?: visibleOccurrences.size) > 2
    ) {
        visibleOccurrences.drop(1).dropLast(1)
    } else {
        visibleOccurrences
    }
    return represented.mapTo(HashSet()) { it.entryId }
}

/** Document-aware form used by drawn-row consumers so hidden or dangling refs cannot create a
 *  visible summary member. */
internal fun fragmentContainsDrawnRow(
    fragment: Seq3Fragment,
    row: Seq3RowRef,
    messagesById: Map<String, Seq3Message>,
): Boolean = fragmentContainsDrawnRow(fragment, row, messagesById[row.messageId])

/** Direct membership plus a FIRST_LAST elision without stored middle evidence when that drawn row
 *  falls inside the fragment's already established box span. This keeps rails, drops and document
 *  normalization aligned without fabricating occurrence references. */
internal fun seq3FragmentDrawnMembershipRows(
    fragment: Seq3Fragment,
    rows: List<Seq3RowRef>,
    messagesById: Map<String, Seq3Message>,
): Set<Seq3RowRef> {
    fun canonical(index: Int): Seq3RowRef {
        val row = rows[index]
        return seq3MembershipRowRef(messagesById[row.messageId], row.messageId, row.occurrenceEntryId)
    }
    val directIndices = rows.indices.filter { index -> fragmentContainsDrawnRow(fragment, canonical(index), messagesById) }
    if (directIndices.size < 2) return directIndices.mapTo(LinkedHashSet()) { rows[it] }
    val direct = directIndices.mapTo(LinkedHashSet()) { rows[it] }
    for (index in directIndices.first()..directIndices.last()) {
        val row = canonical(index)
        if (rows[index] in direct || row.occurrenceEntryId != null) continue
        val message = messagesById[row.messageId] ?: continue
        if (
            message.kind != Seq3Kind.NOTE && message.toLifelineId != null && message.repeat == Seq3Repeat.FIRST_LAST &&
            seq3SummaryEvidenceEntryIds(message, firstLastElision = true).isEmpty()
        ) direct += row
    }
    return direct
}

/** The rows the canvas draws, in drawn order, as durable row identities: one ref per arrow, with a
 *  null [Seq3RowRef.occurrenceEntryId] for a summary row (a collapsed `×N` message, a NOTE or
 *  unresolved stub, a FIRST_LAST elision). Equals the layout's rows mapped through the canvas'
 *  `seq3CanvasRowRef`, so a list built from it matches the diagram row for row. */
internal fun seq3DrawnRowRefs(document: Seq3Document): List<Seq3RowRef> {
    val messagesById = document.messages.associateBy { it.id }
    return seq3CurrentCanvasRowRefs(document).map { ref ->
        val message = messagesById[ref.messageId]
        if (ref.occurrenceEntryId != null && message != null && seq3DrawsAsSummaryRow(message)) {
            Seq3RowRef(ref.messageId)
        } else {
            ref
        }
    }
}

/** True when the layout draws the message as one summary row regardless of its occurrences. */
internal fun seq3DrawsAsSummaryRow(message: Seq3Message): Boolean =
    message.kind == Seq3Kind.NOTE || message.toLifelineId == null ||
        (message.repeat == Seq3Repeat.COLLAPSE_ABOVE &&
            message.occurrences.count { it.visibility == Seq3Visibility.VISIBLE } > message.repeatThreshold)

/** The current visible row projection, used only to find insertion boundaries and group
 *  containment. [seq3DefaultRowOrder] deliberately includes hidden evidence for persistence. */
private fun seq3CurrentCanvasRowRefs(document: Seq3Document): List<Seq3RowRef> {
    val visibleLifelineIds = document.lifelines.asSequence()
        .filter { it.visibility == Seq3Visibility.VISIBLE }
        .mapTo(HashSet()) { it.id }
    val rows = document.messages.flatMap { message -> seq3VisibleCanvasRowRefs(message, visibleLifelineIds) }
    val occurrenceByRef = document.messages.flatMap { message ->
        message.occurrences.map { Seq3RowRef(message.id, it.entryId) to it }
    }.toMap()
    val messagesById = document.messages.associateBy { it.id }
    val elapsedByRef = rows.associateWith { ref ->
        val message = messagesById[ref.messageId]
        val occurrence = ref.occurrenceEntryId?.let { occurrenceByRef[Seq3RowRef(ref.messageId, it)] }
        if (occurrence == null) message?.primaryElapsedMillis ?: message?.primaryTimestampMillis
        else message?.let { seq3EmissionElapsed(it, occurrence.elapsedMillis) ?: seq3EmissionTimestamp(it, occurrence.timestampMillis) }
    }
    return seq3ChronologicalOrder(
        document,
        rows,
        messageIdOf = { it.messageId },
        timestampMillisOf = { elapsedByRef[it] },
        entryIdOf = { it.occurrenceEntryId },
    )
}

/** Stable membership identity for a drawn canvas row. Messages rendered as one summary row use
 *  null even when the layout keeps the first occurrence as its click target. */
internal fun seq3MembershipRowRef(message: Seq3Message?, messageId: String, occurrenceEntryId: Int?): Seq3RowRef {
    val summary = message?.let(::seq3DrawsAsSummaryRow) == true
    return Seq3RowRef(messageId, if (summary) null else occurrenceEntryId)
}

private fun seq3VisibleCanvasRowRefs(message: Seq3Message, visibleLifelineIds: Set<String>): List<Seq3RowRef> {
    if (message.visibility == Seq3Visibility.HIDDEN) return emptyList()
    if (message.fromLifelineId !in visibleLifelineIds) return emptyList()
    if (message.toLifelineId != null && message.toLifelineId !in visibleLifelineIds) return emptyList()
    val occurrences = message.occurrences.filter { it.visibility == Seq3Visibility.VISIBLE }
    if (message.occurrences.isNotEmpty() && occurrences.isEmpty()) return emptyList()
    if (occurrences.isEmpty()) return listOf(Seq3RowRef(message.id))
    return seq3VisibleCanvasOccurrenceRows(message, occurrences)
}

private fun seq3VisibleCanvasOccurrenceRows(
    message: Seq3Message,
    occurrences: List<Seq3Occurrence>,
): List<Seq3RowRef> = when {
    message.kind == Seq3Kind.NOTE || message.toLifelineId == null ->
        listOf(Seq3RowRef(message.id, occurrences.first().entryId))
    message.repeat == Seq3Repeat.EVERY -> occurrences.map { Seq3RowRef(message.id, it.entryId) }
    message.repeat == Seq3Repeat.FIRST_LAST -> buildList {
        add(Seq3RowRef(message.id, occurrences.first().entryId))
        if (occurrences.size >= 2 && (message.totalOccurrenceCount ?: occurrences.size) > 2) {
            add(Seq3RowRef(message.id))
        }
        if (occurrences.size >= 2) add(Seq3RowRef(message.id, occurrences.last().entryId))
    }
    occurrences.size > message.repeatThreshold -> listOf(Seq3RowRef(message.id, occurrences.first().entryId))
    else -> occurrences.map { Seq3RowRef(message.id, it.entryId) }
}

/** Materializes the old shared chronology as stable row refs. All stored evidence rows are
 *  included, even when a message is currently collapsed or hidden, so a later visibility/repeat
 *  edit can reveal rows at their original relative position. */
internal fun seq3DefaultRowOrder(document: Seq3Document): List<Seq3RowRef> {
    val rows = document.messages.flatMap { message ->
        val occurrenceRows = message.occurrences.map { Seq3RowRef(message.id, it.entryId) }
        val visibleCount = message.occurrences.count { it.visibility == Seq3Visibility.VISIBLE }
        val hasFirstLastElision = message.repeat == Seq3Repeat.FIRST_LAST && visibleCount >= 2 &&
            (message.totalOccurrenceCount ?: visibleCount) > 2
        when {
            occurrenceRows.isEmpty() -> listOf(Seq3RowRef(message.id))
            hasFirstLastElision -> occurrenceRows + Seq3RowRef(message.id)
            else -> occurrenceRows
        }
    }
    val messages = document.messages.associateBy { it.id }
    val occurrences = document.messages.flatMap { message -> message.occurrences.map { Seq3OccurrenceRef(message.id, it.entryId) to it } }.toMap()
    val legacy = document.copy(rowOrder = emptyList())
    return seq3ChronologicalOrder(
        legacy,
        rows,
        messageIdOf = { it.messageId },
        timestampMillisOf = { ref ->
            val message = messages[ref.messageId]
            if (ref.occurrenceEntryId == null) {
                message?.primaryElapsedMillis ?: message?.primaryTimestampMillis
            } else {
                val occurrence = occurrences[Seq3OccurrenceRef(ref.messageId, ref.occurrenceEntryId)]
                message?.let { current ->
                    occurrence?.let { seq3EmissionElapsed(current, it.elapsedMillis) ?: seq3EmissionTimestamp(current, it.timestampMillis) }
                }
            }
        },
        entryIdOf = { it.occurrenceEntryId },
    )
}

/** Keep still-valid refs (including hidden evidence), drop deleted evidence refs, then append
 *  newly-created refs in deterministic legacy order. */
private fun seq3ReconcileRowOrder(document: Seq3Document): List<Seq3RowRef> {
    val messages = document.messages.associateBy { it.id }
    val ownerByEntry = document.messages.flatMap { message -> message.occurrences.map { it.entryId to message.id } }
        .groupBy({ it.first }, { it.second })
        .mapNotNull { (entryId, owners) -> owners.distinct().singleOrNull()?.let { entryId to it } }
        .toMap()
    val retained = linkedSetOf<Seq3RowRef>()
    document.rowOrder.forEach { ref ->
        val originalMessage = messages[ref.messageId]
        val resolvedId = when {
            originalMessage != null && (
                ref.occurrenceEntryId == null ||
                    originalMessage.occurrences.any { it.entryId == ref.occurrenceEntryId }
            ) -> ref.messageId
            ref.occurrenceEntryId != null -> ownerByEntry[ref.occurrenceEntryId] ?: return@forEach
            else -> return@forEach
        }
        val message = messages[resolvedId] ?: return@forEach
        if (ref.occurrenceEntryId == null || message.occurrences.any { it.entryId == ref.occurrenceEntryId }) {
            retained += ref.copy(messageId = resolvedId)
        }
    }
    seq3DefaultRowOrder(document).forEach { if (it !in retained) retained += it }
    return retained.toList()
}

/** Shared command choke-point reconciliation: preserve an existing manual order through document
 *  replacement/regeneration, remap occurrence refs when evidence moves between parent messages,
 *  prune stale refs, then append any newly-visible identities deterministically. */
internal fun reconcileSeq3RowOrder(before: Seq3Document, after: Seq3Document): Seq3Document {
    val requestedOrder = after.rowOrder.ifEmpty { before.rowOrder }
    if (requestedOrder.isEmpty()) return after
    val withOrder = after.copy(rowOrder = requestedOrder)
    return withOrder.copy(rowOrder = seq3ReconcileRowOrder(withOrder))
}

private fun resolveSeq3RowInsertionIndex(
    document: Seq3Document,
    rows: List<Seq3RowRef>,
    position: Seq3InsertionPosition,
): Int? = when (position) {
    Seq3InsertionPosition.Start -> 0
    Seq3InsertionPosition.End -> rows.size
    is Seq3InsertionPosition.AtIndex -> {
        if (position.index !in 0..document.messages.size) {
            null
        } else {
            resolveSeq3VisibleInsertionBoundary(document, rows, position)
        }
    }
    is Seq3InsertionPosition.BeforeMessage -> rows.indexOfFirst { it.messageId == position.messageId }.takeIf { it >= 0 }
    is Seq3InsertionPosition.AfterMessage -> rows.indexOfLast { it.messageId == position.messageId }.takeIf { it >= 0 }?.plus(1)
    is Seq3InsertionPosition.BeforeRow -> {
        val exact = rows.indexOf(position.rowRef)
        if (exact >= 0) {
            exact
        } else if (position.rowRef.occurrenceEntryId == null) {
            rows.indexOfFirst { it.messageId == position.rowRef.messageId }.takeIf { it >= 0 }
        } else {
            null
        }
    }
    is Seq3InsertionPosition.AfterRow -> {
        val exact = rows.indexOf(position.rowRef)
        if (exact >= 0) {
            exact + 1
        } else if (position.rowRef.occurrenceEntryId == null) {
            rows.indexOfLast { it.messageId == position.rowRef.messageId }.takeIf { it >= 0 }?.plus(1)
        } else {
            null
        }
    }
}

private fun resolveSeq3InsertionIndex(
    messages: List<Seq3Message>,
    position: Seq3InsertionPosition,
): Int? = when (position) {
    Seq3InsertionPosition.Start -> 0
    Seq3InsertionPosition.End -> messages.size
    is Seq3InsertionPosition.AtIndex -> position.index.takeIf { it in 0..messages.size }
    is Seq3InsertionPosition.BeforeMessage -> messages.indexOfFirst { it.id == position.messageId }.takeIf { it >= 0 }
    is Seq3InsertionPosition.AfterMessage -> messages.indexOfFirst { it.id == position.messageId }
        .takeIf { it >= 0 }
        ?.plus(1)
    is Seq3InsertionPosition.BeforeRow -> messages.indexOfFirst { message ->
        message.id == position.rowRef.messageId &&
            (position.rowRef.occurrenceEntryId == null || message.occurrences.any { it.entryId == position.rowRef.occurrenceEntryId })
    }.takeIf { it >= 0 }
    is Seq3InsertionPosition.AfterRow -> messages.indexOfFirst { message ->
        message.id == position.rowRef.messageId &&
            (position.rowRef.occurrenceEntryId == null || message.occurrences.any { it.entryId == position.rowRef.occurrenceEntryId })
    }.takeIf { it >= 0 }?.plus(1)
}

/** The next free `"msg-N"` id — [generateSeq3]'s own naming scheme (`"msg-${index + 1}"`), extended
 *  here to guarantee uniqueness against an EXISTING document's messages rather than a freshly
 *  generated, empty-to-start list: an incremental single-message add can't just reuse
 *  `document.messages.size + 1` blindly (a prior merge/split can leave that number already taken),
 *  so this walks forward from it until a free one is found. */
private fun nextSeq3MessageId(document: Seq3Document): String {
    val existingIds = document.messages.mapTo(HashSet()) { it.id }
    var candidate = document.messages.size + 1
    while ("msg-$candidate" in existingIds) candidate++
    return "msg-$candidate"
}
