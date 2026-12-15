package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.indagium.capture.CaptureScript
import com.indagium.capture.CaptureScriptParameter
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.lockIsHeldByAnotherProcess
import com.indagium.capture.streamRecordingLeaseFile
import com.indagium.dltTestFrame
import com.indagium.model.VideoSource
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class StreamCaptureManifestTest {
    @get:Rule val rule = createComposeRule()

    @get:Rule val files = TemporaryFolder()

    @Test
    fun aPlainTextScriptHasARecordingManifestWhileRunningAndAStoppedOneWithItsTimingAfterStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'one\\ntwo\\n'\nexec sleep 30\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Plain logs", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 2 }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            val running = requireNotNull(state.streamCaptureManifestFor(requireNotNull(state.tab(tabId))))
            assertEquals(StreamCaptureKind.SCRIPT, running.kind)
            assertEquals("Plain logs", running.title)
            assertNull(running.endpoint)
            assertTrue(running.profileJson.contains("plain-text"))
            assertEquals(recording.name, running.recordingFileName)
            assertEquals(StreamCaptureState.RECORDING, running.state)
            assertNull(running.endedEpochMs)
            assertEquals(ScriptLogReceiptTiming.fileFor(recording).name, running.lineTimingFileName, "the timing is named as soon as it is recorded")
            assertNull(running.videoFileName)
            assertNull(running.saveCursorEpochMs)

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            val stopped = requireNotNull(state.streamCaptureManifestFor(requireNotNull(state.tab(tabId))))
            assertEquals(StreamCaptureState.STOPPED, stopped.state)
            assertEquals(running.startedEpochMs, stopped.startedEpochMs)
            assertTrue(requireNotNull(stopped.endedEpochMs) >= stopped.startedEpochMs)
            val timing = File(recording.parentFile, requireNotNull(stopped.lineTimingFileName))
            assertEquals(ScriptLogReceiptTiming.fileFor(recording), timing)
            val receipts = requireNotNull(ScriptLogReceiptTiming.read(timing))
            assertNotNull(receipts.epochMillis(1))
            assertNotNull(receipts.epochMillis(2))
            assertNull(stopped.videoFileName)
        } finally {
            state.close()
        }
    }

    @Test
    fun aLogcatProfileScriptKeepsItsLineTimingWithoutAVideo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply {
            writeText("printf '05-01 10:00:00.000  100  200 I Tag: hello\\n'\nexec sleep 30\n")
        }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Logcat text", CaptureScript(logs.path), "android-logcat"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            assertNull(tab.attachedVideo)
            val timing = ScriptLogReceiptTiming.fileFor(File(requireNotNull(tab.sourcePath)))
            assertTrue(timing.isFile && timing.length() > 0, "The receipt file stays beside the recording")
            assertNotNull(ScriptLogReceiptTiming.read(timing)?.epochMillis(1))
            assertEquals(timing.name, state.streamCaptureManifestFor(tab)?.lineTimingFileName)
        } finally {
            state.close()
        }
    }

    @Test
    fun aDltTcpCaptureNamesItsEndpointAndHasNoLineTiming() {
        val directory = files.newFolder()
        val state = appForRecording(directory)
        val address = InetAddress.getByName("127.0.0.1")
        try {
            ServerSocket(0, 1, address).use { server ->
                server.soTimeout = 5_000
                val tabId = requireNotNull(state.startDltCaptureTab(address.hostAddress, server.localPort))
                server.accept().use { peer ->
                    peer.soTimeout = 5_000
                    peer.getOutputStream().write(dltTestFrame("Manifest frame"))
                    peer.getOutputStream().flush()
                    rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
                    val running = requireNotNull(state.streamCaptureManifestFor(requireNotNull(state.tab(tabId))))
                    assertEquals(StreamCaptureKind.DLT_TCP, running.kind)
                    assertEquals(StreamCaptureState.RECORDING, running.state)

                    state.stopStreamCaptureTab(tabId)
                    rule.waitUntil(5_000) { state.tab(tabId)?.tailing == false && state.manualCaptureTabId == null }
                    val tab = requireNotNull(state.tab(tabId))
                    val stopped = requireNotNull(state.streamCaptureManifestFor(tab))
                    assertEquals(StreamCaptureKind.DLT_TCP, stopped.kind)
                    assertEquals("127.0.0.1:${server.localPort}", stopped.endpoint)
                    assertEquals("DLT — 127.0.0.1", stopped.title)
                    assertTrue(stopped.profileJson.contains("\"dlt\""), stopped.profileJson)
                    assertEquals(File(requireNotNull(tab.sourcePath)).name, stopped.recordingFileName)
                    assertEquals(StreamCaptureState.STOPPED, stopped.state)
                    assertNull(stopped.lineTimingFileName)
                    assertNull(stopped.videoFileName)
                    assertFalse(ScriptLogReceiptTiming.fileFor(File(requireNotNull(tab.sourcePath))).exists())
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aSavedVideoIsNamedInTheStoppedManifest() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val logs = File(directory, "logs.sh").apply { writeText("printf 'row with video\\n'\nexec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Logs with video", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            val savedVideo = File(assertIs<VideoSource.LocalFile>(tab.attachedVideo?.source).path)
            val manifest = requireNotNull(state.streamCaptureManifestFor(tab))
            assertEquals(StreamCaptureState.STOPPED, manifest.state)
            assertEquals(savedVideo.name, manifest.videoFileName)
            val videoStart = requireNotNull(manifest.videoStartEpochMs)
            assertTrue(videoStart in manifest.startedEpochMs..requireNotNull(manifest.endedEpochMs), "Video start $videoStart")
            assertNotNull(manifest.lineTimingFileName)
        } finally {
            state.close()
        }
    }

    @Test
    fun aSavedVideoKeepsTheRecordingAndItsManifestEvenWithoutLogRows() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val fixture = requireNotNull(javaClass.getResourceAsStream("/video/normal-duration.mkv")).use { it.readBytes() }
        File(directory, "sample.mkv").writeBytes(fixture)
        val logs = File(directory, "logs.sh").apply { writeText("exec sleep 30\n") }
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\ncp sample.mkv \"${'$'}{1#--output=}\"\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Quiet logs", CaptureScript(logs.path), "plain-text"))
            state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            // Recording (its manifest is written) with the video running, before any log row.
            rule.waitUntil(5_000) { File(directory, "scripts").list().orEmpty().any { it.endsWith(".capture.json") } }
            rule.waitUntil(5_000) { state.liveStreamVideo(tabId) != null }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(10_000) { state.manualCaptureTabId == null }

            // The log stayed empty, the video did not: the recording and a STOPPED manifest naming the video stay beside it.
            val manifests = File(directory, "scripts").listFiles().orEmpty().filter { it.name.endsWith(".capture.json") }
            val manifestFile = manifests.single()
            val manifest = requireNotNull(StreamCaptureManifest.read(manifestFile))
            assertEquals(StreamCaptureState.STOPPED, manifest.state)
            val recording = File(directory, "scripts/${manifest.recordingFileName}")
            assertTrue(recording.isFile && recording.length() == 0L)
            assertEquals(manifestFile, StreamCaptureManifest.fileFor(recording))
            val savedVideo = File(directory, "scripts/${requireNotNull(manifest.videoFileName)}")
            assertContentEquals(fixture, savedVideo.readBytes())
        } finally {
            state.close()
        }
    }

    @Test
    fun theStoppedManifestIsFoundAgainAfterARestart() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'before restart\\n'\nexec sleep 30\n") }
        val autosave = File(directory, "workspace.cache")
        val state = appForRecording(directory)
        val tabId: String
        val expected: StreamCaptureManifest
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Restart logs", CaptureScript(logs.path), "plain-text"))
            tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            expected = requireNotNull(state.streamCaptureManifestFor(requireNotNull(state.tab(tabId))))
            assertEquals(StreamCaptureState.STOPPED, expected.state)
            state.autosaveNow()
        } finally {
            state.close()
        }
        val restored = AppState(autosaveFile = autosave, restoreOnCreate = true, autoExportNotes = false)
        try {
            assertEquals(expected, restored.streamCaptureManifestFor(requireNotNull(restored.tab(tabId))))
        } finally {
            restored.close()
        }
    }

    @Test
    fun aScriptThatExitsWithoutOutputLeavesNoRecordingAndNoManifest() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("exit 0\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Silent logs", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(8_000) { state.tab(tabId) != null && state.manualCaptureTabId == null }
            val tab = requireNotNull(state.tab(tabId))
            assertNull(tab.sourcePath)
            assertNull(state.streamCaptureManifestFor(tab))
            val leftovers = File(directory, "scripts").list().orEmpty().toList()
            assertEquals(emptyList(), leftovers)
        } finally {
            state.close()
        }
    }

    @Test
    fun aManifestThatCouldNotBeReadOnceIsReadAgain() {
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            val recording = seedStreamRecording(
                directory, "scripts", "rows.log", "alpha\n".toByteArray(), StreamCaptureKind.SCRIPT, "Camera logs", "plain-text",
            )
            val tab = mkTab("t1", recording.name, emptyList()).copy(sourcePath = recording.absolutePath)
            val repair = breakStreamManifest(recording)
            assertNull(state.streamCaptureManifestFor(tab))

            repair()
            assertEquals("Camera logs", state.streamCaptureManifestFor(tab)?.title)
        } finally {
            state.close()
        }
    }

    @Test
    fun theManifestNamesNeitherTheScriptPathNorAParameterValue() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder("private collector folder")
        val logs = File(directory, "secret-collector.sh").apply { writeText("printf 'collected\\n'\nexec sleep 30\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration(
                "logs", "Collector", CaptureScript(logs.path), "plain-text",
                parameters = listOf(CaptureScriptParameter("api_token", "s3cr3t-parameter-value", required = true)),
            ))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            val manifestFile = StreamCaptureManifest.fileFor(File(requireNotNull(state.tab(tabId)?.sourcePath)))
            val running = manifestFile.readText()
            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            val stopped = manifestFile.readText()
            assertNotEquals(running, stopped)
            for (text in listOf(running, stopped)) {
                assertTrue(text.contains("Collector"))
                for (secret in listOf(logs.absolutePath, logs.name, directory.name, "s3cr3t-parameter-value", "api_token", "/bin/sh")) {
                    assertFalse(text.contains(secret), "The manifest names $secret")
                }
            }
        } finally {
            state.close()
        }
    }

    @Test
    fun aRunningCaptureHoldsItsRecordingsLeaseAgainstOtherProcessesAndRemovesItAtStop() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val logs = File(directory, "logs.sh").apply { writeText("printf 'one\\n'\nexec sleep 30\n") }
        val state = appForRecording(directory)
        try {
            state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Plain logs", CaptureScript(logs.path), "plain-text"))
            val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
            rule.waitUntil(5_000) { state.tab(tabId)?.logData?.size == 1 }
            val recording = File(requireNotNull(state.tab(tabId)?.sourcePath))
            val lease = streamRecordingLeaseFile(recording)

            assertTrue(lockIsHeldByAnotherProcess(lease), "another app process sees the recording as live")

            state.stopStreamCaptureTab(tabId)
            rule.waitUntil(8_000) { state.manualCaptureTabId == null }
            rule.waitUntil(8_000) { !lease.exists() }
            assertEquals(StreamCaptureState.STOPPED, state.streamCaptureManifestFor(requireNotNull(state.tab(tabId)))?.state)
        } finally {
            state.close()
        }
    }

    private fun appForRecording(directory: File) = AppState(
        autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false,
    ).apply {
        updateSettings { it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0)) }
    }
}
