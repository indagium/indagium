package com.indagium.diagram3

// ── Carrying over what the source text does not show ─────────────────────────────────────────
//
// [importSeq3Source] parses against `seq3ShownInSource(before)`, so its result knows nothing about rows with a hidden endpoint,
// about the blocks, notes, gaps and bars made only of them, or about their membership in shown ones. Everything here puts
// that back. A row the text did show and no longer does was deleted by the user and stays deleted.
//
// Where a row that was not shown goes: directly after the nearest row that preceded it before the edit and shares its
// fragments and notes, else before the nearest such row that followed it, else after whatever preceded it, else at the top.
// So it travels with its neighbour when lines are moved, and stays inside its own block.

internal fun restoreUnshownSource(
    imported: Seq3SourceImportResult.Success,
    before: Seq3Document,
    shown: Seq3Document,
    dialect: Seq3Dialect,
    sourceOwnsVisibleLifelines: Boolean,
): Seq3SourceImportResult {
    val result = imported.document
    val shownIds = shown.messages.mapTo(HashSet()) { it.id }
    stranded(before, result, shownIds)?.let { lifeline ->
        val message = "'${lifeline.name}' still has messages with a hidden participant. Show that participant before removing it."
        return Seq3SourceImportResult.Failure(listOf(Seq3SourceDiagnostic(1, message)))
    }
    val restored = result.copy(
        lifelines = if (sourceOwnsVisibleLifelines) restoreColumns(before.lifelines, result.lifelines) else result.lifelines,
        messages = reinsert(before.messages, result.messages, { it.id }) { it.id !in shownIds },
        fragments = restoreEach(before.fragments, shown.fragments, result.fragments, { it.id }) { old, new ->
            new.copy(
                messageIds = withUnshown(old.messageIds, new.messageIds) { it !in shownIds },
                occurrenceRefs = withUnshown(old.occurrenceRefs, new.occurrenceRefs) { it.messageId !in shownIds },
                elseOperands = restoreOperands(old, new, shownIds),
            )
        },
        notes = restoreEach(before.notes, shown.notes, result.notes, { it.id }) { old, new ->
            new.copy(messageIds = withUnshown(old.messageIds, new.messageIds) { it !in shownIds })
        },
        delays = restoreEach(before.delays, shown.delays, result.delays, { it.id }) { _, new -> new },
        stateInvariants = restoreEach(before.stateInvariants, shown.stateInvariants, result.stateInvariants, { it.id }) { _, new -> new },
        manualActivations = restoreBars(before, shown, result.manualActivations, shownIds),
        rowOrder = restoreRowOrder(before, shown, result.rowOrder, shownIds),
    )
    seq3DocumentBoundsViolation(restored)?.let {
        return Seq3SourceImportResult.Failure(listOf(Seq3SourceDiagnostic(1, it)))
    }
    return imported.copy(document = restored, canonicalSource = restored.toSource(dialect).trimEnd('\n'))
}

/** A lifeline the text removed although a row it does not show (a hidden participant's) still starts or ends on it. */
private fun stranded(before: Seq3Document, imported: Seq3Document, shownIds: Set<String>): Seq3Lifeline? {
    val hidden = before.lifelines.filter { it.visibility == Seq3Visibility.HIDDEN }.mapTo(HashSet()) { it.id }
    val needed = before.messages.asSequence()
        .filter { it.id !in shownIds && (it.fromLifelineId in hidden || it.toLifelineId in hidden) }
        .flatMapTo(HashSet()) { listOfNotNull(it.fromLifelineId, it.toLifelineId) }
    val kept = imported.lifelines.mapTo(HashSet()) { it.id }
    return before.lifelines.firstOrNull { it.id in needed && it.id !in kept }
}

/** [imported] with every [before] item that [unshown] selects put back after the item that preceded it. */
private fun <T> reinsert(before: List<T>, imported: List<T>, id: (T) -> String, unshown: (T) -> Boolean): List<T> {
    val merged = imported.toMutableList()
    var insertAt = 0
    before.forEach { old ->
        if (unshown(old)) {
            merged.add(insertAt++, old)
        } else {
            val index = merged.indexOfFirst { id(it) == id(old) }
            if (index >= 0) insertAt = index + 1
        }
    }
    return merged
}

/** Entities in their old order: one that was not in the text as it was; a shown one as imported (merged with its old self when
 *  the text changed it) or gone when the text dropped it; new ones last. */
private fun <T> restoreEach(
    before: List<T>,
    shown: List<T>,
    imported: List<T>,
    id: (T) -> String,
    merge: (old: T, new: T) -> T,
): List<T> {
    val shownById = shown.associateBy(id)
    val importedById = imported.associateBy(id)
    val beforeIds = before.mapTo(HashSet()) { id(it) }
    return before.mapNotNull { old ->
        val asShown = shownById[id(old)] ?: return@mapNotNull old
        importedById[id(old)]?.let { new -> if (new == asShown) old else merge(old, new) }
    } + imported.filter { id(it) !in beforeIds }
}

/** The members of [new], plus those of [old] the text could not show, in [old]'s order with added ones last. */
private fun <T> withUnshown(old: List<T>, new: List<T>, unshown: (T) -> Boolean): List<T> {
    val kept = new.toHashSet()
    val known = old.toHashSet()
    return old.filter { it in kept || unshown(it) } + new.filter { it !in known }
}

private fun restoreOperands(old: Seq3Fragment, new: Seq3Fragment, shownIds: Set<String>): List<Seq3Operand> {
    val asShown = old.elseOperands.filter { it.startsAtMessageId in shownIds }
    if (new.elseOperands.toSet() == asShown.toSet()) return old.elseOperands
    return reinsert(old.elseOperands, new.elseOperands, { it.id }) { it.startsAtMessageId !in shownIds }
}

/** The importer numbers the declared columns from zero and leaves hidden ones on their old numbers; put each hidden column back
 *  after its old left neighbour. */
private fun restoreColumns(before: List<Seq3Lifeline>, imported: List<Seq3Lifeline>): List<Seq3Lifeline> {
    val columns = imported.filter { it.visibility == Seq3Visibility.VISIBLE }.sortedBy { it.ordinal }.map { it.id }.toMutableList()
    val oldColumns = before.sortedBy { it.ordinal }
    var insertAt = 0
    oldColumns.forEach { old ->
        val index = columns.indexOf(old.id)
        if (index >= 0) {
            insertAt = index + 1
        } else if (old.visibility == Seq3Visibility.HIDDEN) {
            columns.add(insertAt++, old.id)
        }
    }
    val importedById = imported.associateBy { it.id }
    return if (columns == oldColumns.map { it.id }) {
        before.mapNotNull { old -> importedById[old.id]?.copy(ordinal = old.ordinal) }
    } else {
        columns.mapIndexedNotNull { index, id -> importedById[id]?.copy(ordinal = index) }
    }
}

/** An edited activation line replaces every shown bar with what the text says; bars the text could not show stay, and so does
 *  the far end of a bar that reaches a row the text could not show. */
private fun restoreBars(
    before: Seq3Document,
    shown: Seq3Document,
    imported: List<Seq3ManualActivation>,
    shownIds: Set<String>,
): List<Seq3ManualActivation> {
    if (imported == shown.manualActivations) return before.manualActivations
    val shownBars = shown.manualActivations.mapTo(HashSet()) { it.id }
    val cutShort = shown.manualActivations.filter { it.endMessageId != null && it.endMessageId !in shownIds }
    return before.manualActivations.filter { it.id !in shownBars } + imported.map { bar ->
        val old = cutShort.firstOrNull { it.lifelineId == bar.lifelineId && it.startMessageId == bar.startMessageId }
        if (old == null || bar.endMessageId != bar.startMessageId) {
            bar
        } else {
            bar.copy(endMessageId = old.endMessageId, endOccurrenceEntryId = old.endOccurrenceEntryId)
        }
    }
}

private fun restoreRowOrder(
    before: Seq3Document,
    shown: Seq3Document,
    imported: List<Seq3RowRef>,
    shownIds: Set<String>,
): List<Seq3RowRef> {
    // Empty means "by log time", which already places unshown rows; unchanged means the text moved nothing.
    if (imported.isEmpty() || imported == reconcileSeq3RowOrder(shown, shown).rowOrder) return before.rowOrder
    val blocks = HashMap<String, MutableSet<String>>()
    before.fragments.forEach { fragment ->
        (fragment.messageIds + fragment.occurrenceRefs.map { it.messageId })
            .forEach { blocks.getOrPut(it, ::mutableSetOf).add(fragment.id) }
    }
    before.notes.forEach { note -> note.messageIds.forEach { blocks.getOrPut(it, ::mutableSetOf).add(note.id) } }

    fun sharesBlocks(row: Seq3RowRef, with: Seq3RowRef) = blocks[row.messageId].orEmpty().containsAll(blocks[with.messageId].orEmpty())

    val oldOrder = (before.rowOrder + seq3DefaultRowOrder(before)).distinct()
    val merged = imported.toMutableList()
    val placed = imported.toHashSet()
    oldOrder.forEachIndexed { index, row ->
        if (row.messageId in shownIds || row in placed) return@forEachIndexed
        val earlier = oldOrder.subList(0, index)
        val previous = earlier.lastOrNull { it in placed && sharesBlocks(it, row) }
        val next = if (previous == null) {
            oldOrder.subList(index + 1, oldOrder.size).firstOrNull { it in placed && sharesBlocks(it, row) }
        } else {
            null
        }
        val position = when {
            previous != null -> merged.indexOf(previous) + 1
            next != null -> merged.indexOf(next)
            else -> earlier.lastOrNull { it in placed }?.let { merged.indexOf(it) + 1 } ?: 0
        }
        merged.add(position, row)
        placed.add(row)
    }
    return merged
}
