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
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class ProofreadingVocabularyTransferUiTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun exportedWordsMergeIntoAnotherVocabularyWhileProofreadingIsOff() {
        val file = files.newFile("vocabulary.txt")
        val source = appWithVocabulary("Indagium", "Café", "re-entry")
        val target = appWithVocabulary("Existing", "indagium")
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

    private fun appWithVocabulary(vararg words: String): AppState = AppState(autosaveFile = files.newFile()).apply {
        updateSettings { it.copy(proofreading = it.proofreading.copy(enabled = false, vocabulary = words.toList())) }
    }

    private fun awaitStatus(message: String) {
        rule.waitUntil(STATUS_TIMEOUT_MS) { rule.onAllNodes(hasText(message)).fetchSemanticsNodes().isNotEmpty() }
    }
}

private const val STATUS_TIMEOUT_MS = 5_000L
