package com.indagium

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.indagium.ui.AppState
import com.indagium.ui.ProofreadingVocabularyTransfer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ProofreadingVocabularyTransferUiTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun exportedWordsMergeIntoAnotherVocabularyWhileProofreadingIsOff() {
        val file = files.newFile("vocabulary.txt")
        val source = appWithVocabulary(listOf("Indagium", "Café", "re-entry"))
        val target = appWithVocabulary(listOf("Existing", "indagium"))
        try {
            var activeState by mutableStateOf(source)
            rule.setContent {
                Column {
                    key(activeState) {
                        ProofreadingVocabularyTransfer(activeState, chooseImportFile = { file }, chooseExportFile = { file })
                    }
                }
            }

            rule.onNodeWithTag("proofreading-vocabulary-export").performClick()
            awaitStatus("Exported 3 words.")
            assertEquals("Indagium\nCafé\nre-entry\n", file.readText())

            rule.runOnIdle { activeState = target }
            rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
            awaitStatus("Imported 2 words. Skipped 1 duplicate or invalid entry.")
            assertEquals(listOf("Existing", "indagium", "Café", "re-entry"), target.settings.proofreading.vocabulary)
            assertFalse(target.settings.proofreading.enabled)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun importAcceptsBomAndWindowsLineEndingsAndRejectsMalformedUtf8() {
        val textFile = files.newFile("vocabulary.txt").apply { writeText("\uFEFF  Kyiv  \r\n\r\nkyiv\r\ntwo words\r\nУкраїна") }
        val malformedFile = files.newFile("malformed.txt").apply { writeBytes("Extra\n".toByteArray() + byteArrayOf(0xFF.toByte())) }
        val state = appWithVocabulary()
        try {
            var importFile = textFile
            rule.setContent { Column { ProofreadingVocabularyTransfer(state, chooseImportFile = { importFile }) } }

            rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
            awaitStatus("Imported 2 words. Skipped 2 duplicate or invalid entries.")
            assertEquals(listOf("Kyiv", "Україна"), state.settings.proofreading.vocabulary)

            rule.runOnIdle { importFile = malformedFile }
            rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
            awaitStatus("Choose a UTF-8 text file with one word per line.")
            assertEquals(listOf("Kyiv", "Україна"), state.settings.proofreading.vocabulary)
        } finally {
            state.close()
        }
    }

    @Test
    fun importRejectsOversizedFilesWithoutMergingTheirPrefix() {
        val oversized = files.newFile("oversized.txt")
        RandomAccessFile(oversized, "rw").use {
            it.write("Uncommitted\n".toByteArray())
            it.setLength(1024L * 1024L + 1L)
        }
        val state = appWithVocabulary(listOf("Existing"))
        try {
            rule.setContent { Column { ProofreadingVocabularyTransfer(state, chooseImportFile = { oversized }) } }
            rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
            awaitStatus("Choose a vocabulary text file up to 1 MiB.")
            assertEquals(listOf("Existing"), state.settings.proofreading.vocabulary)
        } finally {
            state.close()
        }
    }

    @Test
    fun aWordThatFillsTheByteLimitCanBeImportedExportedAndRestored() {
        val file = files.newFile("vocabulary.txt")
        val word = "é".repeat(512 * 1024)
        file.writeText(word)
        val source = appWithVocabulary()
        val target = appWithVocabulary()
        try {
            var activeState by mutableStateOf(source)
            rule.setContent {
                Column {
                    key(activeState) {
                        ProofreadingVocabularyTransfer(activeState, chooseImportFile = { file }, chooseExportFile = { file })
                    }
                }
            }
            rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
            awaitStatus("Imported 1 word.")
            assertTrue(source.settings.proofreading.vocabulary.single() == word)
            file.writeText("Old export")
            rule.onNodeWithTag("proofreading-vocabulary-export").performClick()
            awaitStatus("Exported 1 word.")
            assertTrue(file.readText() == word, "the exact-limit word is written without a trailing newline")

            rule.runOnIdle { activeState = target }
            rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
            awaitStatus("Imported 1 word.")
            assertTrue(target.settings.proofreading.vocabulary.single() == word)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun largeVocabularyExportsIntoImportablePartsAndIsSavedAfterRestoring() {
        val directory = files.newFolder()
        val file = File(directory, "vocabulary.txt")
        val cache = File(directory, "target.cache")
        val longWord = "é-".repeat(4000) + "word"
        val words = listOf(longWord) + List(6000) { index ->
            "é".repeat(96) + index.toString(26).map { 'a' + it.digitToInt(26) }.joinToString("")
        }
        val source = appWithVocabulary(words)
        val target = AppState(autosaveFile = cache)
        try {
            var selected = file
            var activeState by mutableStateOf(source)
            rule.setContent {
                Column {
                    key(activeState) {
                        ProofreadingVocabularyTransfer(activeState, chooseImportFile = { selected }, chooseExportFile = { file })
                    }
                }
            }
            rule.onNodeWithTag("proofreading-vocabulary-export").performClick()
            awaitStatus("Exported 6001 words to 2 files in vocabulary-parts. Import each file to restore the vocabulary.")
            assertFalse(file.exists())
            val parts = checkNotNull(File(directory, "vocabulary-parts").listFiles()).sortedBy { it.name }
            assertEquals(listOf("part-1.txt", "part-2.txt"), parts.map { it.name })
            assertTrue(parts.all { it.length() <= 1024L * 1024L })

            rule.runOnIdle { activeState = target }
            for (part in parts) {
                val priorSaveSize = cache.length()
                rule.runOnIdle { selected = part }
                rule.onNodeWithTag("proofreading-vocabulary-import").performClick()
                awaitStatus("Imported ${part.readLines().size} words.")
                rule.waitUntil(STATUS_TIMEOUT_MS) { cache.length() > priorSaveSize }
            }
            assertEquals(words, target.settings.proofreading.vocabulary)
            val restored = AppState(autosaveFile = cache, restoreOnCreate = true)
            try {
                assertEquals(words, restored.settings.proofreading.vocabulary)
            } finally {
                restored.close()
            }
        } finally {
            source.close()
            target.close()
        }
    }

    private fun appWithVocabulary(words: List<String> = emptyList()): AppState = AppState(autosaveFile = files.newFile()).apply {
        updateSettings { it.copy(proofreading = it.proofreading.copy(enabled = false, vocabulary = words)) }
    }

    private fun awaitStatus(message: String) {
        rule.waitUntil(STATUS_TIMEOUT_MS) { rule.onAllNodes(hasText(message)).fetchSemanticsNodes().isNotEmpty() }
    }
}

private const val STATUS_TIMEOUT_MS = 5_000L
