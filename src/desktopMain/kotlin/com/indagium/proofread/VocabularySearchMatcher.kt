package com.indagium.proofread

import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext

private const val CANCELLATION_CHECK_INTERVAL = 4096

/**
 * Case-insensitive substring matching with a prefix table (Knuth–Morris–Pratt).
 * Build the table once per query. Each word takes linear time, even when it repeats most of the query.
 */
internal class VocabularySearchMatcher(query: String, private val context: CoroutineContext) {
    private val pattern = IntArray(query.codePointCount(0, query.length))
    private val prefixes = IntArray(pattern.size)

    init {
        var offset = 0
        for (index in pattern.indices) {
            checkCancellation(index)
            val codePoint = query.codePointAt(offset)
            val folded = foldCase(codePoint)
            pattern[index] = folded
            if (index > 0) prefixes[index] = advance(prefixes[index - 1], folded)
            offset += Character.charCount(codePoint)
        }
    }

    fun matches(word: String): Boolean {
        context.ensureActive()
        if (pattern.isEmpty()) return true
        if (word.length < pattern.size) return false
        var matched = 0
        var index = 0
        var offset = 0
        while (offset < word.length) {
            checkCancellation(index++)
            val codePoint = word.codePointAt(offset)
            matched = advance(matched, foldCase(codePoint))
            if (matched == pattern.size) return true
            offset += Character.charCount(codePoint)
        }
        return false
    }

    private fun advance(length: Int, folded: Int): Int {
        var matched = length
        var fallbacks = 0
        while (matched > 0 && pattern[matched] != folded) {
            checkCancellation(++fallbacks)
            matched = prefixes[matched - 1]
        }
        return if (pattern[matched] == folded) matched + 1 else matched
    }

    private fun checkCancellation(index: Int) {
        if (index % CANCELLATION_CHECK_INTERVAL == 0) context.ensureActive()
    }

    private fun foldCase(codePoint: Int): Int = Character.toLowerCase(Character.toUpperCase(codePoint))
}
