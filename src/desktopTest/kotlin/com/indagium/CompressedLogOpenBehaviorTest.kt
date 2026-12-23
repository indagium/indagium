package com.indagium

import com.indagium.model.LogFormat
import com.indagium.model.LogFormatDetection
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.ui.AppState
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// AppState-level behavior for a bare compressed log (foo.log.gz) — CompressedLogFileTest covers
// the same feature at the utils level (parseLogFileResultWithProfiles in isolation).
class CompressedLogOpenBehaviorTest {
    private fun waitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue(condition(), "condition not met within ${timeoutMs}ms")
    }

    private fun buildGzipLog(dir: File, name: String, text: String): File {
        val file = File(dir, name)
        GzipCompressorOutputStream(file.outputStream()).use { it.write(text.toByteArray()) }
        return file
    }

    private val sampleLog = "06-26 10:00:00.000  100  200 I App: hello\n06-26 10:00:00.500  100  200 E App: boom\n"

    @Test
    fun opensAsOneTabWithNoPickerAndAPlainSourcePath() {
        val dir = createTempDirectory("compressed-log-open").toFile()
        val gz = buildGzipLog(dir, "logcat.txt.gz", sampleLog)
        val state = AppState(File(dir, "state.cache"))

        state.openPath(gz)
        waitUntil { state.tabs.size == 1 && !state.isLoading }

        val tab = state.tabs.single()
        assertEquals(gz.absolutePath, tab.sourcePath)
        assertFalse('!' in (tab.sourcePath ?: ""))
        assertNull(tab.archiveCandidate)
        assertNull(state.pendingZipPicker)
        assertEquals(2, tab.logData.size)
        assertEquals("boom", tab.logData[1].msg)
    }

    @Test
    fun ambiguousCompressedLogOffersTheSameProfileChoicesAsPlainText() {
        val dir = createTempDirectory("compressed-profile-choice").toFile()
        val state = AppState(File(dir, "state.cache"))
        try {
            for (id in listOf("tie-a", "tie-b")) {
                val profile = LogFormatProfile(
                    id = id,
                    name = id,
                    engine = LogFormatEngine.PLAIN_TEXT,
                    detection = LogFormatDetection(headerContains = listOf("HDR")),
                )
                assertTrue(state.saveLogFormatProfile(profile).isSuccess)
            }
            val gz = buildGzipLog(dir, "events.txt.gz", "HDR first\nsecond\n")
            val tabId = assertNotNull(state.openPath(gz))
            waitUntil { state.tab(tabId) != null && !state.isLoading }
            assertEquals(listOf("tie-a", "tie-b"), state.tab(tabId)?.logFormatCandidateIds)

            state.resolveLogFormatCandidate(tabId, "tie-b")
            waitUntil { state.tabs.any { it.logFormatProfileId == "tie-b" } }
            val reparsed = state.tabs.single { it.logFormatProfileId == "tie-b" }
            assertTrue(reparsed.logFormatCandidateIds.isEmpty())
            assertEquals(listOf("HDR first", "second"), reparsed.logData.map { it.msg })
        } finally {
            state.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun reopeningTheSameCompressedLogDedupsToTheExistingTabInsteadOfOpeningASecondOne() {
        val dir = createTempDirectory("compressed-log-open").toFile()
        val gz = buildGzipLog(dir, "logcat.txt.gz", sampleLog)
        val state = AppState(File(dir, "state.cache"))

        state.openPath(gz)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val firstTabId = state.tabs.single().id

        state.openPath(gz)

        assertEquals(1, state.tabs.size)
        assertEquals(firstTabId, state.activeTabId)
    }

    @Test
    fun compressedLogNeverTriggersTheSplitPromptEvenAboveTheThreshold() {
        val dir = createTempDirectory("compressed-log-open").toFile()
        val gz = buildGzipLog(dir, "big.log.gz", "A".repeat(5_000))
        val state = AppState(File(dir, "state.cache"))

        // Threshold set to the compressed file's own on-disk length, so a length()-based gate (the
        // pre-fix behavior) would trigger the prompt here too — ArchiveFormat.None is what gates
        // it now (see openPaths' comment), and a CompressedFile never qualifies.
        state.openPaths(listOf(gz), splitPromptThresholdBytes = gz.length())

        assertNull(state.pendingSplitPrompt)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
    }

    @Test
    fun autosaveRestoreRoundTripsTheSameDecompressedLogData() {
        val dir = createTempDirectory("compressed-log-restore").toFile()
        val gz = buildGzipLog(dir, "logcat.txt.gz", sampleLog)
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.openPath(gz)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val original = state.tabs.single()
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }

        // Fails unless loadRestoredTab goes through the file parser that handles compressed logs: it would
        // otherwise re-parse the raw gzip bytes as garbage RAW logcat lines on every relaunch of a restored
        // .log.gz tab instead of decompressing first.
        assertEquals(original.logData, restored.tabs.single().logData)
        assertEquals(gz.absolutePath, restored.tabs.single().sourcePath)
    }

    @Test
    fun compressedRawDltOpensAndRestoresAsDltWithoutSplitPrompt() {
        val dir = createTempDirectory("compressed-dlt-open").toFile()
        val gz = File(dir, "capture.bin").also { file ->
            GzipCompressorOutputStream(file.outputStream()).use { it.write(dltTestFrame("compressed DLT")) }
        }
        val cacheFile = File(dir, "state.cache")
        val state = AppState(cacheFile)

        state.openPath(gz)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        assertNull(state.pendingSplitPrompt)
        assertEquals(LogFormat.DLT, state.tabs.single().logFormat)
        state.autosaveNow()

        val restored = AppState(cacheFile, restoreOnCreate = true)
        restored.startPendingRestoredTabLoads()
        waitUntil { restored.tabs.size == 1 && !restored.isLoading }
        assertEquals(LogFormat.DLT, restored.tabs.single().logFormat)
        assertEquals("compressed DLT", restored.tabs.single().logData.single().msg)
    }

    @Test
    fun startTailingOnACompressedLogLeavesItNotTailing() {
        val dir = createTempDirectory("compressed-log-open").toFile()
        val gz = buildGzipLog(dir, "logcat.txt.gz", sampleLog)
        val state = AppState(File(dir, "state.cache"))

        state.openPath(gz)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id

        state.startTailing(tabId)

        assertFalse(state.tab(tabId)!!.tailing)
    }

    @Test
    fun startTailingOnUtf16LogLeavesItNotTailing() {
        val dir = createTempDirectory("openlog-utf16-tail").toFile()
        val file = File(dir, "utf16.log").apply {
            writeBytes(
                byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
                    "06-26 10:00:00.000  100  100 I App: hello\n".toByteArray(StandardCharsets.UTF_16BE),
            )
        }
        val state = AppState(File(dir, "state.cache"))

        state.openPath(file)
        waitUntil { state.tabs.size == 1 && !state.isLoading }
        val tabId = state.tabs.single().id

        state.startTailing(tabId)

        assertFalse(state.tab(tabId)!!.tailing)
    }
}
