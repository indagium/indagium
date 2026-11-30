package com.indagium.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.indagium.proofread.normalizeProofreadingVocabulary
import com.indagium.utils.writeFileAtomically
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files

@Composable
internal fun ProofreadingVocabularyTransfer(
    state: AppState,
    chooseImportFile: () -> File? = { pickOpenFile("Import Vocabulary Text File") },
    chooseExportFile: () -> File? = { pickSaveFile("Export Vocabulary", "indagium-vocabulary.txt", state.initialSaveDialogDir()) },
) {
    val scope = rememberCoroutineScope()
    var transferring by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    fun transfer(progress: String, failure: String, action: suspend () -> String) {
        transferring = true
        status = progress
        scope.launch {
            try {
                status = action()
            } catch (_: CharacterCodingException) {
                status = "Choose a UTF-8 text file with one word per line."
            } catch (_: IOException) {
                status = failure
            } finally {
                transferring = false
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsButton(
            "Import…",
            enabled = !transferring,
            modifier = Modifier.testTag("proofreading-vocabulary-import"),
            onClick = import@{
                val file = chooseImportFile() ?: return@import
                transfer("Importing vocabulary…", "Could not read the vocabulary file.") {
                    val entries = withContext(Dispatchers.IO) { readVocabularyFile(file) }
                    val current = state.settings.proofreading.vocabulary
                    val merged = normalizeProofreadingVocabulary(current + entries)
                    val added = merged.size - current.size
                    if (added > 0) {
                        state.updateSettings { it.copy(proofreading = it.proofreading.copy(vocabulary = merged)) }
                    }
                    val skipped = entries.size - added
                    val imported = if (added == 0) "No new words imported." else "Imported ${wordCount(added)}."
                    if (skipped == 0) imported else "$imported Skipped $skipped duplicate or invalid ${if (skipped == 1) "entry" else "entries"}."
                }
            },
        )
        SettingsButton(
            "Export…",
            enabled = !transferring && state.settings.proofreading.vocabulary.isNotEmpty(),
            modifier = Modifier.testTag("proofreading-vocabulary-export"),
            onClick = export@{
                val file = chooseExportFile() ?: return@export
                val words = state.settings.proofreading.vocabulary
                transfer("Exporting vocabulary…", "Could not write the vocabulary file.") {
                    withContext(Dispatchers.IO) {
                        writeFileAtomically(file) { writer ->
                            words.forEach { word ->
                                writer.write(word)
                                writer.write("\n")
                            }
                        }
                    }
                    "Exported ${wordCount(words.size)}."
                }
            },
        )
    }
    status?.let {
        AppText(it, color = tc().ts, fontSize = 11.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

private fun readVocabularyFile(file: File): List<String> = Files.newBufferedReader(file.toPath(), Charsets.UTF_8).use { reader ->
    reader.lineSequence()
        .mapIndexed { index, line -> if (index == 0) line.removePrefix("\uFEFF") else line }
        .filter(String::isNotBlank)
        .toList()
}

private fun wordCount(count: Int): String = if (count == 1) "1 word" else "$count words"
