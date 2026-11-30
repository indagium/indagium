package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.indagium.capture.CaptureLogSource
import com.indagium.dltTestFrame
import com.indagium.model.LogFormat
import com.indagium.utils.parseDltContent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DltLiveCaptureTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun theCaptureTileDefaultsToLogcatAndRemembersDltAcrossRestart() {
        val autosave = files.newFile("workspace.cache")
        val state = AppState(autosaveFile = autosave, autoExportNotes = false)
        try {
            state.openHomeTab()
            val launcher = requireNotNull(state.activeTab()).id
            rule.setContent { HomeCaptureSection(state, launcher, {}, pollDevices = false, retainedSessions = emptyList()) }

            rule.onNodeWithTag("capture-source-dropdown").assertTextEquals("Logcat")
            rule.onNodeWithTag("capture-dlt-host").assertDoesNotExist()
            rule.onNodeWithTag("capture-source-dropdown").performClick()
            rule.onNodeWithTag("capture-source-dlt").performClick()
            rule.onNodeWithTag("capture-source-dropdown").assertTextEquals("DLT")
            rule.onNodeWithTag("capture-dlt-host").assertTextEquals("localhost")
            rule.onNodeWithTag("capture-dlt-port").assertTextEquals("3490")
            rule.onNodeWithTag("capture-start").assertIsEnabled()
            rule.onNodeWithTag("capture-dlt-host").performTextReplacement("dlt-device.local")
            rule.onNodeWithTag("capture-dlt-port").performTextReplacement("3500")
            rule.onNodeWithTag("capture-dlt-save-connection").performClick()
        } finally {
            state.close()
        }

        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            assertEquals(CaptureLogSource.DLT, restored.settings.captureLogSource)
            assertEquals("dlt-device.local", restored.settings.dltCaptureHost)
            assertEquals(3500, restored.settings.dltCapturePort)
        } finally {
            restored.close()
        }
    }

    @Test
    fun tcpFramesAppearLiveAndTheSavedDltFileReopensWithTheSameRows() {
        val state = appForRecording()
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    peer.soTimeout = 5_000
                    rule.waitUntil(5_000) { state.tab(tabId)?.tailing == true }
                    assertEquals(server.localPort, state.settings.dltCapturePort)
                    assertNull(state.startDltCaptureTab(address.hostAddress, server.localPort))

                    val first = dltTestFrame("First message", ecu = "ECU1", timestamp = 50)
                    val second = byteArrayOf(0x44, 0x4c, 0x53, 1) + dltTestFrame("Second message")
                    val output = peer.getOutputStream()
                    output.write(first, 0, 2)
                    output.flush()
                    Thread.sleep(400) // Longer than a read timeout, with a partial header in flight.
                    output.write(first, 2, first.size - 2)
                    output.write(second)
                    output.flush()

                    rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 2 }
                    val liveTab = requireNotNull(state.tab(tabId))
                    assertTrue(liveTab.tailing)
                    assertEquals(LogFormat.DLT, liveTab.logFormat)
                    assertEquals(listOf("First message", "Second message"), liveTab.logData.map { it.msg })
                    assertEquals(listOf("ECU1", "RECV"), liveTab.logData.map { it.dltEcuId })
                    state.stopStreamCaptureTab(tabId)

                    rule.waitUntil(5_000) { state.tab(tabId)?.tailing == false && state.manualCaptureTabId == null }
                    assertEquals(-1, peer.getInputStream().read())
                    val stopped = requireNotNull(state.tab(tabId))
                    val recording = File(requireNotNull(stopped.sourcePath))
                    assertEquals("dlt", recording.extension)
                    assertEquals(stopped.logData.toList(), recording.inputStream().use { parseDltContent(it).entries })
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aV2SourceStopsWithAnExplanationAndLeavesNoEmptyRecording() {
        val state = appForRecording()
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    peer.getOutputStream().write(byteArrayOf(0x40, 0, 0, 4))
                    peer.getOutputStream().flush()
                    rule.waitUntil(5_000) { state.tab(tabId)?.tailing == false }
                    val tab = requireNotNull(state.tab(tabId))
                    assertFalse(tab.tailing)
                    assertTrue(tab.streamCaptureStatus.orEmpty().contains("DLT v2"))
                    assertNull(tab.sourcePath)
                    assertNull(state.manualCaptureTabId)
                }
            }
        } finally {
            state.close()
        }
    }

    private fun appForRecording(): AppState {
        val directory = files.newFolder()
        return AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false).apply {
            updateSettings { it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0)) }
        }
    }
}
