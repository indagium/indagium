package com.indagium

import com.indagium.model.ProofreadingSettings
import com.indagium.proofread.EnglishProofreader
import com.indagium.proofread.EnglishProofreadingService
import com.indagium.proofread.ProofreadingCategory
import com.indagium.proofread.ProofreadingIssue
import com.indagium.proofread.VocabularySearchMatcher
import com.indagium.proofread.isProofreadingVocabularyIssue
import com.indagium.proofread.normalizeProofreadingVocabulary
import com.indagium.proofread.normalizeProofreadingVocabularyWord
import com.indagium.proofread.proofreadingVocabularyWordForIssue
import com.indagium.ui.AppState
import com.indagium.ui.ProofreadingUi
import com.indagium.ui.ProofreadingVocabularyCache
import com.indagium.ui.addEditorVocabularyWord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProofreadingVocabularyTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun anEditorAdditionUsesTheLatestVocabularyAndSchedulesAutosave() = runBlocking {
        val autosave = files.newFile()
        val dispatcher = StandardTestDispatcher()
        val state = AppState(autosaveFile = autosave, ioDispatcher = dispatcher)
        try {
            val oldCache = ProofreadingVocabularyCache(listOf("Indagium"))
            oldCache.prepare()
            val imported = oldCache.words + "Café"
            state.updateSettings { it.copy(proofreading = it.proofreading.copy(vocabulary = imported)) }
            val originalSave = autosave.readText()

            val first = async { state.addEditorVocabularyWord("newcomer", oldCache) }
            val second = async { state.addEditorVocabularyWord("Logcat", oldCache) }
            val duplicate = async { state.addEditorVocabularyWord(" CAFÉ ", oldCache) }
            first.await()
            second.await()
            duplicate.await()
            assertEquals(imported, state.settings.proofreading.vocabulary.take(imported.size))
            assertEquals(setOf("newcomer", "Logcat"), state.settings.proofreading.vocabulary.drop(imported.size).toSet())
            assertEquals(originalSave, autosave.readText(), "the editor does not write autosave synchronously")

            dispatcher.scheduler.advanceTimeBy(1_000L)
            dispatcher.scheduler.runCurrent()
            assertNotEquals(originalSave, autosave.readText())
        } finally {
            state.close()
        }
    }

    @Test
    fun vocabularyMatchingIsCaseInsensitiveAcrossOverlappingPrefixesAndUnicode() {
        val job = Job()
        assertTrue(VocabularySearchMatcher("aBaC", job).matches("ABABABAC"))
        assertTrue(VocabularySearchMatcher("CAFÉ", job).matches("petit-café"))
        assertTrue(VocabularySearchMatcher("\uD801\uDC00", job).matches("a\uD801\uDC28b"))
        assertFalse(VocabularySearchMatcher("CAFÉ", job).matches("cafe"))
    }

    @Test
    fun aLongRepeatedWordCanBeSearchedAndTheMatcherHonorsCancellation() {
        val job = Job()
        val word = "a".repeat(1024 * 1024)
        val matcher = VocabularySearchMatcher("A".repeat(word.length / 2) + "B", job)
        assertFalse(matcher.matches(word))
        assertTrue(matcher.matches(word.dropLast(1) + "b"))
        job.cancel()
        assertFailsWith<CancellationException> { matcher.matches(word) }
    }

    @Test
    fun editorsSharePreparedVocabularyForEachSettingsVersion() = runBlocking {
        val service = EnglishProofreadingService { EnglishProofreader { _, _ -> emptyList() } }
        try {
            val ui = ProofreadingUi(service, ProofreadingSettings(vocabulary = listOf("Café", "CAFÉ", "two words")), mutableSetOf())
            val editor = async { ui.vocabulary.prepare() }
            val otherEditor = async { ui.vocabulary.prepare() }
            val prepared = editor.await()
            assertSame(prepared, otherEditor.await())
            assertSame(prepared, ui.vocabulary.prepared)
            assertEquals(setOf("café"), prepared.keys)

            val updated = ui.copy(settings = ui.settings.copy(vocabulary = listOf("Indagium")))
            assertNull(updated.vocabulary.prepared)
            assertEquals(setOf("indagium"), updated.vocabulary.prepare().keys)
            assertEquals(setOf("café"), prepared.keys)
        } finally {
            service.close()
        }
    }

    @Test
    fun vocabularyTrimsSingleWordsAndDeduplicatesWithoutCaseSensitivity() {
        assertEquals(
            listOf("Indagium", "Café", "DON'T", "well-known"),
            normalizeProofreadingVocabulary(listOf(" Indagium ", "indagium", "", "two words", "Café", "DON'T", "well-known")),
        )
        assertNull(normalizeProofreadingVocabularyWord("two words"))
        assertNull(normalizeProofreadingVocabularyWord(""))
    }

    @Test
    fun onlyExactWholeSpellingTokensAreAccepted() {
        val vocabulary = setOf("indagium")
        val exact = ProofreadingIssue(1, 9, "spelling", emptyList(), "SPELL", ProofreadingCategory.SPELLING)
        val ordinary = exact.copy(start = 0, end = 8)
        val grammar = ordinary.copy(category = ProofreadingCategory.GRAMMAR)
        assertTrue(isProofreadingVocabularyIssue("'Indagium' works", exact, vocabulary))
        assertFalse(isProofreadingVocabularyIssue("xIndagium works", exact.copy(start = 1, end = 9), vocabulary))
        assertFalse(isProofreadingVocabularyIssue("Indagium works", grammar, vocabulary))
        assertFalse(isProofreadingVocabularyIssue("Indagium works", ordinary, setOf("dia")))
    }

    @Test
    fun aCompleteBaseWordBeforePossessiveSuffixIsEligibleButOtherPartialsAreNot() {
        val text = "The flarble's effect."
        val start = text.indexOf("flarble")
        val baseIssue = ProofreadingIssue(start, start + 7, "spelling", emptyList(), "SPELL")
        assertEquals("flarble", proofreadingVocabularyWordForIssue(text, baseIssue))
        assertTrue(isProofreadingVocabularyIssue(text, baseIssue, setOf("flarble")))

        val curlyText = "The flarble’s effect."
        val curlyStart = curlyText.indexOf("flarble")
        val curlyIssue = baseIssue.copy(start = curlyStart, end = curlyStart + 7)
        assertEquals("flarble", proofreadingVocabularyWordForIssue(curlyText, curlyIssue))
        assertTrue(isProofreadingVocabularyIssue(curlyText, curlyIssue, setOf("flarble")))

        assertNull(proofreadingVocabularyWordForIssue(text, baseIssue.copy(end = start + 3)))
        val contraction = "They don't know."
        val donStart = contraction.indexOf("don")
        assertNull(proofreadingVocabularyWordForIssue(contraction, baseIssue.copy(start = donStart, end = donStart + 3)))
        val compound = "A flarble's-made thing."
        val compoundStart = compound.indexOf("flarble")
        assertNull(proofreadingVocabularyWordForIssue(compound, baseIssue.copy(start = compoundStart, end = compoundStart + 7)))
        assertNull(proofreadingVocabularyWordForIssue(text, baseIssue.copy(end = baseIssue.end + 1)))
        assertNull(proofreadingVocabularyWordForIssue(text, baseIssue.copy(category = ProofreadingCategory.GRAMMAR)))
        assertNull(proofreadingVocabularyWordForIssue(text, baseIssue.copy(end = text.length + 1)))
    }

    @Test
    fun serviceAppliesVocabularyForBothEnglishVariantsAndKeepsOtherIssueKinds() = runBlocking {
        val languages = mutableListOf<String>()
        val service = EnglishProofreadingService {
            EnglishProofreader { text, language ->
                languages += language
                listOf(
                    ProofreadingIssue(0, text.length, "spelling", emptyList(), "SPELL", ProofreadingCategory.SPELLING),
                    ProofreadingIssue(0, text.length, "grammar", emptyList(), "GRAMMAR", ProofreadingCategory.GRAMMAR),
                )
            }
        }
        try {
            val us = service.check("Indagium", "en-US", setOf("indagium"))
            val gb = service.check("Indagium", "en-GB", setOf("indagium"))
            assertEquals(listOf(ProofreadingCategory.GRAMMAR), us.map { it.category })
            assertEquals(listOf(ProofreadingCategory.GRAMMAR), gb.map { it.category })
            assertEquals(listOf("en-US", "en-GB"), languages)
        } finally {
            service.close()
        }
    }
}
