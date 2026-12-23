package com.indagium.ui

import androidx.compose.ui.text.input.TextFieldValue

/** Result of reconciling a rich-editor draft with a newer Notes value from another writer. */
internal data class MarkdownDraftSync<T>(
    val baseline: T,
    val draft: T,
    val latest: T,
    val conflict: Boolean,
)

/**
 * Keeps the upstream baseline separate from a user's draft. A dirty draft is never replaced: it conflicts with a
 * changed upstream value until the user chooses Reload latest or explicitly overwrites the latest value, and the
 * conflict ends when the upstream value is the baseline again. A pristine draft follows [latest].
 */
internal fun <T> reconcileMarkdownDraft(baseline: T, draft: T, latest: T): MarkdownDraftSync<T> =
    if (draft != baseline) {
        MarkdownDraftSync(baseline, draft, latest, conflict = latest != baseline)
    } else {
        MarkdownDraftSync(latest, latest, latest, conflict = false)
    }

/**
 * Undo/redo history for the Markdown editor. Toolbar actions mutate [TextFieldValue] directly,
 * outside BasicTextField's keyboard edit pipeline, so they need an explicit history boundary.
 * Store the complete value (including selection) so undoing formatting restores the exact draft
 * that was on screen immediately before the action.
 */
internal class MarkdownEditorUndoHistory {
    private val undoStack = ArrayDeque<TextFieldValue>()
    private val redoStack = ArrayDeque<TextFieldValue>()

    fun record(previous: TextFieldValue, current: TextFieldValue) {
        if (previous.text == current.text) return
        undoStack.addLast(previous)
        redoStack.clear()
    }

    fun undo(current: TextFieldValue): TextFieldValue? {
        if (undoStack.isEmpty()) return null
        val previous = undoStack.removeLast()
        redoStack.addLast(current)
        return previous
    }

    fun redo(current: TextFieldValue): TextFieldValue? {
        if (redoStack.isEmpty()) return null
        val next = redoStack.removeLast()
        undoStack.addLast(current)
        return next
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }
}

/** Central predicate used by Notes mutation callbacks and controls. */
internal fun notesMutationAllowed(notesLocked: Boolean): Boolean = !notesLocked

/**
 * Files that should continue through the app-wide drop router while Notes is locked. Image files
 * are consumed by the Notes drop target (without insertion); logs, videos, and other non-images
 * must remain routable instead of being swallowed by the locked target.
 */
internal fun <T> forwardedDropFilesWhenNotesLocked(files: List<T>, isImage: (T) -> Boolean): List<T> =
    files.filterNot(isImage)
