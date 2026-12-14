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
import com.indagium.proofread.normalizeProofreadingVocabularyWord
import com.indagium.utils.ArchiveBudgetExceededException
import com.indagium.utils.BoundedInputStream
import com.indagium.utils.moveWithoutReplacing
import com.indagium.utils.writeFileAtomically
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

private const val MAX_VOCABULARY_FILE_BYTES = 1024L * 1024L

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
            } catch (_: ArchiveBudgetExceededException) {
                status = "Choose a vocabulary text file up to 1 MiB."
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
                    importVocabulary(state, file)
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
                    exportVocabulary(file, words)
                }
            },
        )
    }
    status?.let {
        AppText(it, color = tc().ts, fontSize = 11.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

private suspend fun importVocabulary(state: AppState, file: File): String {
    val imported = withContext(Dispatchers.IO) { readVocabularyFile(file) }
    while (true) {
        val current = state.settings.proofreading.vocabulary
        val merged = withContext(Dispatchers.Default) { imported.mergeInto(current) }
        // A word can be added or removed while the import runs. Merge with the latest list before publishing.
        if (state.settings.proofreading.vocabulary !== current) continue
        val added = merged.size - current.size
        if (added > 0) {
            state.updateSettingsWithBackgroundSave { it.copy(proofreading = it.proofreading.copy(vocabulary = merged)) }
        }
        val skipped = imported.entryCount - added
        val status = if (added == 0) "No new words imported." else "Imported ${wordCount(added)}."
        return if (skipped == 0) status else "$status Skipped $skipped duplicate or invalid ${if (skipped == 1) "entry" else "entries"}."
    }
}

private class VocabularyImport(private val words: Map<String, String>, val entryCount: Int) {
    fun mergeInto(current: List<String>): List<String> {
        val keys = current.mapNotNullTo(HashSet(), ::normalizeProofreadingVocabularyWord)
        return current + words.asSequence().filter { it.key !in keys }.map { it.value }
    }
}

private fun readVocabularyFile(file: File): VocabularyImport {
    if (!file.isFile) throw IOException("The vocabulary path is not a file")
    val words = LinkedHashMap<String, String>()
    var entryCount = 0
    val input = BoundedInputStream(file.inputStream(), MAX_VOCABULARY_FILE_BYTES)
    InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered().use { reader ->
        reader.lineSequence().forEachIndexed { index, line ->
            val word = (if (index == 0) line.removePrefix("\uFEFF") else line).trim()
            if (word.isEmpty()) return@forEachIndexed
            entryCount++
            val key = normalizeProofreadingVocabularyWord(word) ?: return@forEachIndexed
            words.putIfAbsent(key, word)
        }
    }
    return VocabularyImport(words, entryCount)
}

private suspend fun exportVocabulary(file: File, words: List<String>): String = withContext(Dispatchers.IO) {
    val parts = vocabularyExportParts(words)
        ?: return@withContext "Could not export the vocabulary. One word is too large for a 1 MiB text file."
    val exported = "Exported ${wordCount(words.size)}"
    if (parts.size == 1) {
        ensureActive()
        writeVocabularyPart(file, words, parts.single())
        return@withContext "$exported."
    }

    // Publish all parts together, leaving any previous export intact if the destination already exists.
    val parent = file.absoluteFile.parentFile
    val destination = File(parent, "${file.nameWithoutExtension}-parts").toPath()
    val staging = Files.createTempDirectory(parent.toPath(), ".vocabulary-")
    try {
        parts.forEachIndexed { index, part ->
            ensureActive()
            writeVocabularyPart(staging.resolve("part-${index + 1}.txt").toFile(), words, part)
        }
        ensureActive()
        moveWithoutReplacing(staging, destination)
    } catch (_: FileAlreadyExistsException) {
        return@withContext "Choose another export name. The vocabulary parts folder already exists."
    } finally {
        staging.toFile().deleteRecursively()
    }
    "$exported to ${parts.size} files in ${destination.fileName}. Import each file to restore the vocabulary."
}

private class VocabularyExportPart(val indices: IntRange, val finalNewline: Boolean = true)

private fun vocabularyExportParts(words: List<String>): List<VocabularyExportPart>? {
    val parts = mutableListOf<VocabularyExportPart>()
    var first = 0
    var bytes = 0L
    words.forEachIndexed { index, word ->
        if (word.length > MAX_VOCABULARY_FILE_BYTES) return null
        val wordBytes = word.toByteArray(Charsets.UTF_8).size.toLong()
        if (wordBytes > MAX_VOCABULARY_FILE_BYTES) return null
        if (bytes > 0L && bytes + wordBytes + 1L > MAX_VOCABULARY_FILE_BYTES) {
            parts += VocabularyExportPart(first until index)
            first = index
            bytes = 0L
        }
        if (wordBytes == MAX_VOCABULARY_FILE_BYTES) {
            parts += VocabularyExportPart(index..index, finalNewline = false)
            first = index + 1
        } else {
            bytes += wordBytes + 1L
        }
    }
    if (first < words.size || parts.isEmpty()) parts += VocabularyExportPart(first until words.size)
    return parts
}

private fun writeVocabularyPart(file: File, words: List<String>, part: VocabularyExportPart) = writeFileAtomically(file) { writer ->
    for (index in part.indices) {
        writer.write(words[index])
        if (index != part.indices.last || part.finalNewline) writer.write("\n")
    }
}

private fun wordCount(count: Int): String = if (count == 1) "1 word" else "$count words"
