package com.indagium.diagram3

import com.indagium.utils.elapsedMillisOfDay

// ── Emission plan: which rows a document draws, in which order ──────────────────────────────
//
// The canvas/PNG geometry (Seq3Layout.kt) and the Mermaid/PlantUML text (Seq3Emitters.kt) both
// read this plan, so they cannot disagree about which rows exist, their order, their `[#n] [ts]`
// labels, or which fragment and activation bar covers which row. Lifelines are addressed by id.

/** One drawn/emitted row of a [Seq3Message]. */
internal sealed class Seq3Emission {
    abstract val messageId: String
    abstract val fromLifelineId: String

    /** The wall-clock time (millis of day) this row shows. */
    abstract val timestampMillis: Long?

    /** Display counterpart of [timestampMillis]. */
    abstract val rawTimestamp: String

    /** The real log line this row stands for; `null` for an authored row and for [Elision]. */
    abstract val entryId: Int?

    /** A call with a known target: a straight arrow, or a loop on the sender when [kind] is SELF. */
    data class Arrow(
        override val messageId: String,
        override val fromLifelineId: String,
        val toLifelineId: String,
        val kind: Seq3Kind,
        val label: String,
        val repeatCount: Int,
        override val entryId: Int?,
        override val timestampMillis: Long?,
        override val rawTimestamp: String,
        /** Non-null only on a [Seq3Repeat.COLLAPSE_ABOVE] row above threshold: the last occurrence's
         *  time, where [timestampMillis] is the first's. See [seq3PrefixedLabel]. */
        val spanEndTimestampMillis: Long? = null,
    ) : Seq3Emission() {
        val isSelf: Boolean get() = kind == Seq3Kind.SELF
    }

    /** A message with no target lifeline: unresolved ("needs target"), or a real UML lost/found
     *  message, told apart by [kind]. */
    data class Stub(
        override val messageId: String,
        override val fromLifelineId: String,
        val label: String,
        val repeatCount: Int,
        override val entryId: Int?,
        override val timestampMillis: Long?,
        override val rawTimestamp: String,
        val kind: Seq3Kind,
    ) : Seq3Emission()

    /** A [Seq3Kind.NOTE] message, drawn on its sender. */
    data class Note(
        override val messageId: String,
        override val fromLifelineId: String,
        val text: String,
        override val entryId: Int?,
        override val timestampMillis: Long?,
        override val rawTimestamp: String,
        val style: Seq3ArtifactStyle? = null,
    ) : Seq3Emission()

    /** The "N more" marker between a [Seq3Repeat.FIRST_LAST] message's first and last rows. It has no
     *  occurrence of its own: [timestampMillis] is the first occurrence's wall-clock time for display,
     *  and [orderingMillis] its day-unrolled position, which cannot be looked up by entry id. */
    data class Elision(
        override val messageId: String,
        override val fromLifelineId: String,
        val count: Int,
        override val timestampMillis: Long?,
        override val rawTimestamp: String,
        val orderingMillis: Long? = null,
    ) : Seq3Emission() {
        override val entryId: Int? get() = null
    }
}

/** The lifelines a document draws, in column order. */
internal fun seq3VisibleLifelines(document: Seq3Document): List<Seq3Lifeline> =
    document.lifelines.filter { it.visibility == Seq3Visibility.VISIBLE }.sortedBy { it.ordinal }

/** A fragment and the row indices it covers, clamped so that no bracket crosses its parent's end. */
internal class Seq3Bracket(val fragment: Seq3Fragment, val range: IntRange, val depth: Int)

/** The rows [document] draws, in drawn order, and where each message and occurrence sits in them. */
internal class Seq3EmissionPlan(
    private val document: Seq3Document,
    val lifelines: List<Seq3Lifeline>,
    val lifelineIndex: Map<String, Int>,
    val rows: List<Seq3Emission>,
) {
    val messagesById: Map<String, Seq3Message> by lazy { document.messages.associateBy { it.id } }

    val firstIndexByMessage: Map<String, Int> by lazy {
        buildMap { rows.forEachIndexed { index, row -> putIfAbsent(row.messageId, index) } }
    }

    val lastIndexByMessage: Map<String, Int> by lazy {
        buildMap { rows.forEachIndexed { index, row -> put(row.messageId, index) } }
    }

    val indexByOccurrence: Map<Seq3OccurrenceRef, Int> by lazy {
        buildMap { rows.forEachIndexed { index, row -> row.entryId?.let { put(Seq3OccurrenceRef(row.messageId, it), index) } } }
    }

    /** [fragments]' visible brackets over [rows]. A fragment spans from the earliest to the latest row it
     *  holds; two that cross instead of nesting get the later one's end clamped to the earlier one's. */
    fun fragmentBrackets(fragments: List<Seq3Fragment>): List<Seq3Bracket> {
        val withBounds = fragments
            .filter { it.visibility == Seq3Visibility.VISIBLE }
            .mapNotNull { fragment -> fragmentRange(fragment)?.let { fragment to it } }
            .sortedWith(compareBy({ it.second.first }, { -it.second.last }))
        val stack = ArrayDeque<Seq3Bracket>()
        return withBounds.map { (fragment, range) ->
            while (stack.isNotEmpty() && stack.last().range.last < range.first) stack.removeLast()
            val parent = stack.lastOrNull()
            val clampedEnd = if (parent != null) minOf(range.last, parent.range.last) else range.last
            Seq3Bracket(fragment, range.first..clampedEnd, stack.size).also { stack.addLast(it) }
        }
    }

    private fun fragmentRange(fragment: Seq3Fragment): IntRange? {
        val indices = rows.indices.filter { index ->
            val ref = membershipRowRef(rows[index])
            fragmentContainsDrawnRow(fragment, ref, messagesById[ref.messageId])
        }
        val first = indices.minOrNull() ?: return null
        val last = indices.maxOrNull() ?: return null
        return first..last
    }

    private fun membershipRowRef(row: Seq3Emission): Seq3RowRef = when (row) {
        is Seq3Emission.Arrow -> Seq3RowRef(row.messageId, row.entryId.takeUnless { row.repeatCount > 1 })
        is Seq3Emission.Stub, is Seq3Emission.Note, is Seq3Emission.Elision -> Seq3RowRef(row.messageId)
    }

    /**
     * The activation bars over [rows], as row-index spans: the automatic call/return pairing when the
     * document shows activations, merged with its manual bars (which are drawn either way). Empty, with
     * nothing computed, when there is neither.
     *
     * [selfStaysOnSender]: the canvas draws a SELF call as a loop on its sender whatever its target says,
     * while the text writes an arrow to the target.
     */
    fun activationSpans(selfStaysOnSender: Boolean): List<Seq3ActivationSpan> {
        if (!document.showActivations && document.manualActivations.isEmpty()) return emptyList()
        val autoSpans = if (document.showActivations) {
            seq3ActivationSpans(rows.mapIndexed { index, row -> activationEvent(index, row, selfStaysOnSender) }, rows.lastIndex)
        } else {
            emptyList()
        }
        val manualSpans = seq3ResolveManualActivations(
            document.manualActivations, lifelineIndex.keys, firstIndexByMessage, lastIndexByMessage, indexByOccurrence, rows.lastIndex,
        )
        return seq3MergedActivationSpans(autoSpans, manualSpans, rows.lastIndex)
    }

    // Only an arrow can open or close a bar. Every other row still becomes a (neutral) event, so that an
    // unmatched call's bar reaches the last row touching its lifeline, whatever that row is.
    private fun activationEvent(index: Int, row: Seq3Emission, selfStaysOnSender: Boolean): Seq3ActivationEvent = when (row) {
        is Seq3Emission.Arrow -> Seq3ActivationEvent(
            index,
            row.messageId,
            row.kind,
            row.fromLifelineId,
            if (selfStaysOnSender && row.isSelf) row.fromLifelineId else row.toLifelineId,
        )
        is Seq3Emission.Stub, is Seq3Emission.Note, is Seq3Emission.Elision ->
            Seq3ActivationEvent(index, row.messageId, Seq3Kind.NOTE, row.fromLifelineId, null)
    }
}

/**
 * Plans [document]'s rows. A message is drawn only when it is visible and so are the lifelines it needs:
 * one with a hidden endpoint stays in the queue but cannot be drawn without inventing a dangling end.
 * Rows are in chronological order (see [seq3ChronologicalOrder]), not grouped by message.
 */
internal fun seq3EmissionPlan(document: Seq3Document): Seq3EmissionPlan {
    val lifelines = seq3VisibleLifelines(document)
    val lifelineIndex = lifelines.withIndex().associate { (i, l) -> l.id to i }
    val drawnMessages = document.messages.filter {
        it.visibility == Seq3Visibility.VISIBLE &&
            it.fromLifelineId in lifelineIndex &&
            (it.toLifelineId == null || it.toLifelineId in lifelineIndex)
    }
    // Day-unrolled time per occurrence, so that a range crossing midnight keeps its real order.
    val elapsedByEntryId = seq3ElapsedByEntryId(document)
    val ordered = seq3ChronologicalOrder(
        document,
        drawnMessages.flatMap { expandSeq3Message(it, document.messageLabelStyle) },
        messageIdOf = { row -> row.messageId },
        timestampMillisOf = { row -> orderingMillis(row, elapsedByEntryId) },
        entryIdOf = { row -> row.entryId },
    )
    return Seq3EmissionPlan(document, lifelines, lifelineIndex, prefixSeq3Labels(document, ordered, elapsedByEntryId))
}

/** The value rows are ordered by and gaps are measured on; it is never displayed. */
private fun orderingMillis(row: Seq3Emission, elapsedByEntryId: Map<Int, Long>): Long? =
    (row as? Seq3Emission.Elision)?.orderingMillis
        ?: row.entryId?.let(elapsedByEntryId::get)
        ?: row.timestampMillis

// One message draws one row or many, depending on [Seq3Message.repeat]. A label with `{name}` slots gets an
// occurrence's captured values back on that occurrence's own row, and a summary of them on a collapsed one.
private fun expandSeq3Message(message: Seq3Message, labelStyle: Seq3MessageLabelStyle): List<Seq3Emission> {
    val occurrences = message.occurrences.filter { it.visibility == Seq3Visibility.VISIBLE }
    if (message.occurrences.isNotEmpty() && occurrences.isEmpty()) return emptyList()
    if (message.kind == Seq3Kind.NOTE) {
        return listOf(
            Seq3Emission.Note(
                message.id,
                message.fromLifelineId,
                collapsedRepeatLabel(message, occurrences, labelStyle),
                occurrences.firstOrNull()?.entryId,
                message.primaryTimestampMillis,
                message.primaryRawTimestamp,
                message.noteStyle,
            ),
        )
    }
    val toLifelineId = message.toLifelineId ?: return listOf(
        Seq3Emission.Stub(
            message.id,
            message.fromLifelineId,
            collapsedRepeatLabel(message, occurrences, labelStyle),
            occurrences.size.coerceAtLeast(1),
            occurrences.firstOrNull()?.entryId,
            message.primaryTimestampMillis,
            message.primaryRawTimestamp,
            message.kind,
        ),
    )

    fun arrow(label: String, count: Int, occurrence: Seq3Occurrence?, spanEndTimestampMillis: Long? = null): Seq3Emission = Seq3Emission.Arrow(
        message.id,
        message.fromLifelineId,
        toLifelineId,
        message.kind,
        label,
        count,
        occurrence?.entryId,
        seq3EmissionTimestamp(message, occurrence?.timestampMillis),
        seq3EmissionRawTimestamp(message, occurrence?.rawTimestamp.orEmpty()),
        spanEndTimestampMillis,
    )

    fun occurrenceArrow(occurrence: Seq3Occurrence): Seq3Emission = arrow(occurrenceLabel(message, occurrence, labelStyle), 1, occurrence)

    // An authored message has no log occurrence; it still draws one arrow with its own label.
    if (occurrences.isEmpty()) return listOf(arrow(seq3MessageLabelTemplate(message, labelStyle), 1, null))
    // The true number of calls, not the number of rows: generation may have trimmed the evidence.
    val totalCount = message.totalOccurrenceCount ?: occurrences.size
    return when (message.repeat) {
        Seq3Repeat.EVERY -> occurrences.map(::occurrenceArrow)
        Seq3Repeat.FIRST_LAST -> if (occurrences.size <= 1) {
            occurrences.map(::occurrenceArrow)
        } else {
            val first = occurrences.first()
            val elided = totalCount - 2
            val elision = Seq3Emission.Elision(
                message.id,
                message.fromLifelineId,
                elided,
                seq3EmissionTimestamp(message, first.timestampMillis),
                seq3EmissionRawTimestamp(message, first.rawTimestamp),
                seq3EmissionElapsed(message, first.elapsedMillis),
            )
            listOfNotNull(occurrenceArrow(first), elision.takeIf { elided > 0 }, occurrenceArrow(occurrences.last()))
        }
        Seq3Repeat.COLLAPSE_ABOVE -> if (occurrences.size > message.repeatThreshold) {
            // Trimming keeps the first and last real occurrences, so the span stays honest.
            listOf(
                arrow(
                    collapsedRepeatLabel(message, occurrences, labelStyle),
                    totalCount,
                    occurrences.first(),
                    occurrences.last().timestampMillis,
                ),
            )
        } else {
            occurrences.map(::occurrenceArrow)
        }
    }
}

/**
 * Adds the `[#n] [ts] [+elapsed]` tags to each call's label (see [seq3PrefixedLabel]). Only arrows and
 * stubs are calls, so only they take a number; a hidden row never reaches this list, and a collapsed row
 * is one row, so it takes one number.
 *
 * The elapsed tag is the gap from the previous row of any kind, on [orderingMillis]'s axis, so that a
 * midnight crossing measures its true short gap. An untagged elision row carries the first occurrence's
 * time, so the last row of a FIRST_LAST run is tagged with the span of the whole run. A row with no time
 * breaks the chain: the next row gets no tag instead of one measured across it.
 *
 * Canvas layout measures these prefixed labels, so this must run before any measurement.
 */
private fun prefixSeq3Labels(document: Seq3Document, rows: List<Seq3Emission>, elapsedByEntryId: Map<Int, Long>): List<Seq3Emission> {
    if (!document.showSequenceNumbers && !document.showTimestamps && !document.showElapsed) return rows
    var callNumber = 0
    var lastElapsedMillis: Long? = null
    return rows.map { row ->
        val previous = lastElapsedMillis
        val current = orderingMillis(row, elapsedByEntryId)
        lastElapsedMillis = current

        fun prefixed(label: String, spanEndTimestampMillis: Long? = null): String {
            callNumber++
            return seq3PrefixedLabel(
                label,
                callNumber,
                row.rawTimestamp,
                row.timestampMillis,
                document.showSequenceNumbers,
                document.showTimestamps,
                if (previous != null && current != null) elapsedMillisOfDay(previous, current) else null,
                document.showElapsed,
                spanEndTimestampMillis,
            )
        }
        when (row) {
            is Seq3Emission.Arrow -> row.copy(label = prefixed(row.label, row.spanEndTimestampMillis))
            is Seq3Emission.Stub -> row.copy(label = prefixed(row.label))
            is Seq3Emission.Note, is Seq3Emission.Elision -> row
        }
    }
}
