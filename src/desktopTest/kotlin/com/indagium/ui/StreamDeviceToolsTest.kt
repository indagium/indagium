@file:Suppress("MagicNumber")

package com.indagium.ui

import com.indagium.ai.StreamControlGuidance
import com.indagium.ai.streamCapturePromptGuidance
import com.indagium.capture.CaptureScript
import com.indagium.capture.LiveRecordingPreviewState
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptVideoConfiguration
import com.indagium.capture.StreamingMkvWriter
import com.indagium.capture.SyntheticH264Fixture
import com.indagium.capture.feedRecording
import com.indagium.model.AnnBlock
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_MS = 15_000L

/** The AI device tools on a DLT or script capture tab, against a real `/bin/sh` control script that records its argv. */
class StreamDeviceToolsTest {
    @get:Rule val files = TemporaryFolder()

    private val describeAll = """{"screen":[1280,720],"keys":["HOME","BACK","ENTER"],"actions":["tap","swipe","key","text","screenshot"]}"""
    private val describeNoScreenshot = """{"screen":[1280,720],"keys":["HOME","BACK"],"actions":["tap","swipe","key","text"]}"""

    private fun png(directory: File, width: Int = 200, height: Int = 100): File = File(directory, "screen.png").also { file ->
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, if (x < width / 2) 0xCC3333 else 0x3333CC)
        ImageIO.write(image, "png", file)
    }

    /** A control script: logs argv (joined by '|') to argv.log, answers describe, copies screen.png for screenshot, then runs [body]. */
    private fun controlScript(directory: File, describe: String = describeAll, body: String = ""): File {
        File(directory, "describe.json").writeText(describe)
        return File(directory, "control.sh").apply {
            writeText(
                "d=\$(dirname \"\$0\")\n" +
                    "line=''\nfor a in \"\$@\"; do line=\"\$line|\$a\"; done\n" +
                    "printf '%s\\n' \"\$line\" >> \"\$d/argv.log\"\n" +
                    "case \"\$*\" in\n" +
                    "*--action=describe*) cat \"\$d/describe.json\"; exit 0;;\n" +
                    "*--action=screenshot*) for a in \"\$@\"; do case \"\$a\" in\n" +
                    "--output=*) cp \"\$d/screen.png\" \"\${a#--output=}\";;\n" +
                    "esac; done; exit 0;;\n" +
                    "esac\n" + body,
            )
        }
    }

    private fun argvLog(directory: File) = File(directory, "argv.log").takeIf(File::isFile)?.readLines().orEmpty()

    private fun appForRecording(directory: File) = AppState(autosaveFile = File(directory, "workspace.cache"), autoExportNotes = false).apply {
        updateSettings { it.copy(captureSessionsDir = directory.absolutePath, captureSettings = it.captureSettings.copy(freeSpaceReserveBytes = 0)) }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private fun startCapture(state: AppState, directory: File, control: File?, video: File? = null): String {
        val logs = File(directory, "logs.sh").apply { writeText("printf 'live row\\n'\nexec sleep 30\n") }
        state.saveScriptCaptureConfiguration(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(logs.path), "plain-text"))
        if (control == null) {
            state.updateSettings { it.copy(selectedScriptControlId = null) }
        } else {
            state.saveScriptControlConfiguration(ScriptControlConfiguration("hmi", "HMI", CaptureScript(control.path)))
        }
        if (video != null) state.saveScriptVideoConfiguration(ScriptVideoConfiguration("camera", "Camera", CaptureScript(video.path)))
        val tabId = requireNotNull(state.startScriptCaptureTab("logs"))
        if (control != null) waitFor("describe") { state.liveStreamControl(tabId)?.describing == false }
        return tabId
    }

    private fun stop(state: AppState, tabId: String) {
        state.stopStreamCaptureTab(tabId)
        waitFor("the capture to stop") { state.manualCaptureTabId == null }
    }

    @Test
    fun theScreenComesFromTheScriptAndTapsAndSwipesAreMappedThroughTheReturnedImage() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        png(directory)
        val state = appForRecording(directory)
        try {
            val tabId = startCapture(state, directory, controlScript(directory))
            val tools = state.streamDeviceTools

            assertTrue(requireNotNull(tools.tap(tabId, 10, 10)["error"] as String).contains("Call get_device_screen first"))
            assertEquals(listOf("|--action=describe"), argvLog(directory))

            val screen = tools.screen(tabId)
            assertEquals(null, screen["error"], screen.toString())
            assertEquals("screenshot", screen["frameSource"])
            assertFalse("approximateLagMs" in screen, "a script screenshot is not behind the target")
            assertEquals(200, screen["width"])
            assertEquals(100, screen["height"])
            assertEquals("image/jpeg", screen["mimeType"])
            assertTrue(Base64.getDecoder().decode(screen["imageBase64"] as String).isNotEmpty())
            assertTrue(argvLog(directory).last().startsWith("|--action=screenshot|--output="))

            // The image's (100, 50) is the screen's (643, 363): (x * (1280 - 1) / (200 - 1), y * (720 - 1) / (100 - 1)).
            val tap = tools.tap(tabId, 100, 50)
            assertEquals(643, tap["screenX"])
            assertEquals(363, tap["screenY"])
            assertEquals("|--action=tap|--x=643|--y=363", argvLog(directory).last())
            assertTrue(requireNotNull(tools.tap(tabId, 200, 50)["error"] as String).isNotEmpty(), "outside the image")

            val swipe = tools.swipe(tabId, 0, 0, 199, 99, 400)
            assertEquals(listOf(0, 0, 1279, 719), swipe["screenCoordinates"])
            assertEquals("|--action=swipe|--x1=0|--y1=0|--x2=1279|--y2=719|--duration-ms=400", argvLog(directory).last())
            assertTrue(requireNotNull(tools.swipe(tabId, 0, 0, 10, 10, 5)["error"] as String).contains("duration"))
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun keysAreCaseInsensitiveAndAnUndeclaredKeyNamesTheDeclaredOnes() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        png(directory)
        val state = appForRecording(directory)
        try {
            val tabId = startCapture(state, directory, controlScript(directory))
            val tools = state.streamDeviceTools
            assertEquals("HOME", tools.key(tabId, "home")["key"])
            assertEquals("|--action=key|--key=HOME", argvLog(directory).last())
            val refused = requireNotNull(tools.key(tabId, "POWER")["error"] as String)
            assertTrue(refused.contains("HOME, BACK, ENTER"), refused)
            assertEquals(2, argvLog(directory).size, "the refused key never reached the script")

            assertEquals(11, tools.text(tabId, "hello world")["charactersEntered"])
            assertEquals("|--action=text|--text=hello world", argvLog(directory).last())
            assertTrue(requireNotNull(tools.text(tabId, "bad\u0001text")["error"] as String).contains("control characters"))
            assertTrue(requireNotNull(tools.text(tabId, "")["error"] as String).contains("1 to 500"))
            assertEquals(3, argvLog(directory).size)

            val control = tools.controlStatus(tabId)
            assertEquals(true, control["available"])
            assertEquals(listOf("HOME", "BACK", "ENTER"), control["keys"])
            assertEquals(listOf(1280, 720), control["screen"])
            assertEquals("screenshot", control["screenSource"])
            assertEquals(null, control["error"])
            assertEquals(setOf("tap", "swipe", "key", "text", "screenshot"), (control["actions"] as List<*>).toSet())
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun aFailingScriptActionIsReportedAndACaptureWithoutControlOrAfterStopRefuses() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        png(directory)
        val state = appForRecording(directory)
        try {
            val failing = controlScript(directory, body = "echo 'panel is off' >&2\nexit 3\n")
            val tabId = startCapture(state, directory, failing)
            val tools = state.streamDeviceTools
            assertEquals(null, tools.screen(tabId)["error"])
            // The AI gets Indagium's message; what the script wrote comes only fenced as untrusted data.
            val tapped = tools.tap(tabId, 5, 5)
            assertEquals("The control script exited with code 3.", tapped["error"])
            assertEquals(mapOf("source" to "control_script", "output" to "panel is off"), tapped["untrusted_data"])
            assertEquals(
                "The control script exited with code 3. panel is off",
                state.liveStreamControl(tabId)?.shownLastError,
                "the tile shows what the AI's action did",
            )
            stop(state, tabId)
            assertTrue(requireNotNull(tools.tap(tabId, 5, 5)["error"] as String).contains("stopped"))
            assertTrue(requireNotNull(tools.screen(tabId)["error"] as String).contains("stopped"))
            assertEquals(false, tools.controlStatus(tabId)["available"])

            val plain = startCapture(state, files.newFolder().also { png(it) }, control = null)
            assertTrue(requireNotNull(tools.key(plain, "HOME")["error"] as String).contains("no control script"))
            assertNull(tools.guidance(plain))
            stop(state, plain)
        } finally {
            state.close()
        }
    }

    @Test
    fun withoutAScreenshotActionAndWithoutVideoThereIsNoScreenAndTheGuidanceSaysSo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        try {
            val tabId = startCapture(state, directory, controlScript(directory, describe = describeNoScreenshot))
            val error = requireNotNull(state.streamDeviceTools.screen(tabId)["error"] as String)
            assertTrue(error.contains("screenshot") && error.contains("MKV"), error)
            val guidance = requireNotNull(state.streamDeviceTools.guidance(tabId))
            assertFalse(guidance.hasScreen)
            assertEquals(listOf("HOME", "BACK"), guidance.keys)
            assertTrue(streamCapturePromptGuidance(true, guidance).contains("There is no screen to read"))
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun capturingTheScreenAddsItToNotes() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        png(directory)
        val state = appForRecording(directory)
        try {
            val tabId = startCapture(state, directory, controlScript(directory))
            val result = state.streamDeviceTools.screenshotToNotes(tabId)
            assertEquals(true, result["addedToNotes"])
            assertEquals("screenshot", result["frameSource"])
            val blocks = requireNotNull(state.tab(tabId)).annotations.blocks.filterIsInstance<AnnBlock.Image>()
            assertEquals(1, blocks.size)
            val saved = requireNotNull(ImageIO.read(blocks.single().bytes.inputStream()))
            assertEquals(200 to 100, saved.width to saved.height)
            assertTrue(blocks.single().provenance.contains("control script's screenshot"), blocks.single().provenance)
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun theScreenCanBeTheNewestFrameOfTheLiveVideoAndTheTileAndAiShareOnePicture() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        val fixture = SyntheticH264Fixture(frameCount = 75, gop = 10)
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\nexit 0\n") }
        try {
            val tabId = startCapture(state, directory, controlScript(directory, describe = describeNoScreenshot), video)
            waitFor("the live video entry") { state.liveStreamVideo(tabId) != null }
            val live = requireNotNull(state.liveStreamVideo(tabId))
            val writer = StreamingMkvWriter(live.file, clusterTimeLimitMs = 100, clusterSizeLimitBytes = 2_048)
                .also { it.start(fixture.width, fixture.height, fixture.extradata) }
            val failed = AtomicBoolean()
            val feeder = feedRecording(writer, fixture, null, 0, fixture.samples.size, failed)
            try {
                // The tile holds a share of the picture; the AI's read joins it instead of starting a second decoder.
                val tile = requireNotNull(state.acquireLivePreview(tabId))
                val screen = state.streamDeviceTools.screen(tabId)
                assertEquals(null, screen["error"], screen.toString())
                assertEquals("live_video", screen["frameSource"])
                assertEquals(1_000, screen["approximateLagMs"])
                assertEquals(fixture.width, screen["width"])
                assertEquals(fixture.height, screen["height"])
                assertTrue(state.streamLivePreviews.aiHolds(tabId))
                assertTrue(tile.preview === state.streamLivePreviews.current(tabId), "one decoder for both")
                assertTrue((screen["coordinateInstructions"] as String).contains("1.5 s"))
                assertTrue(requireNotNull(state.streamDeviceTools.guidance(tabId)).screenFromVideo)
                // Without a screenshot action a tap still maps image -> screen.
                assertEquals(1279, state.streamDeviceTools.tap(tabId, fixture.width - 1, 0)["screenX"])
                tile.release()
                assertNotNull(state.streamLivePreviews.current(tabId), "the AI's hold keeps the picture running")
            } finally {
                feeder.join(WAIT_MS)
                writer.close()
            }
            assertFalse(failed.get())
            val preview = requireNotNull(state.streamLivePreviews.current(tabId))
            preview.finish()
            waitFor("the decoder to end") { preview.state.value == LiveRecordingPreviewState.Ended }
            assertNotNull(preview.frame.value)
            assertTrue(live.stillRecording)
            assertNull(state.streamDeviceTools.controlStatus(tabId)["screenSource"])
            assertNotNull(state.streamDeviceTools.screen(tabId)["error"])
            assertNotNull(state.streamDeviceTools.tap(tabId, 5, 5)["error"])
            stop(state, tabId)
            assertFalse(state.streamLivePreviews.aiHolds(tabId), "the AI's hold ends with the capture")
            assertNull(state.streamLivePreviews.current(tabId))
        } finally {
            state.close()
        }
    }

    @Test
    fun failedDecoderRetainsThePictureButRefusesScreenReadsAndQueuedGestures() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val state = appForRecording(directory)
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\nexit 0\n") }
        // Keep the control lane busy until both a tile tap and an AI swipe have been submitted.
        val control = controlScript(directory, describeNoScreenshot, "until test -f \"\$d/release\"; do sleep 0.05; done\n")
        val release = File(directory, "release")
        val fixture = SyntheticH264Fixture(frameCount = 100, gop = 10)
        try {
            val tabId = startCapture(state, directory, control, video)
            waitFor("the live video entry") { state.liveStreamVideo(tabId) != null }
            val live = requireNotNull(state.liveStreamVideo(tabId))
            val tools = state.streamDeviceTools
            val tile = requireNotNull(state.acquireLivePreview(tabId))
            try {
                StreamingMkvWriter(live.file, clusterTimeLimitMs = 100, clusterSizeLimitBytes = 2_048).use { writer ->
                    writer.start(fixture.width, fixture.height, fixture.extradata)
                    val failed = AtomicBoolean()
                    val feeder = feedRecording(writer, fixture, null, 0, 75, failed)
                    try {
                        assertEquals("live_video", tools.screen(tabId)["frameSource"])
                    } finally {
                        feeder.join(WAIT_MS)
                    }
                    assertFalse(failed.get())
                    assertTrue(state.streamControlKey(tabId, "HOME"))
                    waitFor("the key action") { argvLog(directory).any { "--action=key" in it } }
                    assertTrue(state.streamControlTap(tabId, 10, 10))
                    val swipe = CompletableFuture.supplyAsync { tools.swipe(tabId, 1, 1, 30, 30) }
                    waitFor("both queued gestures") { state.streamControls.runner(tabId)?.pendingCount == 3 }
                    tile.preview.observeLiveVideoConversion = { _, _ -> error("decoder test failure") }
                    fixture.samples.drop(75).forEach { writer.writeVideoPacket(it.ptsUs, it.keyFrame, it.data) }
                    waitFor("a decoder failure") { tile.preview.state.value is LiveRecordingPreviewState.Failed }
                    assertNotNull(tile.preview.frame.value)
                    assertTrue(live.stillRecording)
                    assertFalse(requireNotNull(tools.guidance(tabId)).hasScreen)
                    assertNotNull(tools.screen(tabId)["error"])
                    assertFalse(state.streamControlSwipe(tabId, 1, 1, 20, 20, 350))
                    assertNotNull(tools.tap(tabId, 5, 5)["error"])
                    // Even if the failed preview disappears before dispatch, the queued gestures still target its old frame.
                    state.streamLivePreviews.discard(tabId)
                    assertNull(state.streamLivePreviews.current(tabId))
                    release.createNewFile()
                    assertNotNull(swipe.get(WAIT_MS, TimeUnit.MILLISECONDS)["error"])
                    assertTrue(state.streamControls.awaitIdle(tabId, WAIT_MS))
                    assertEquals(listOf("|--action=describe", "|--action=key|--key=HOME"), argvLog(directory))
                }
            } finally {
                release.createNewFile()
                tile.release()
            }
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun aScriptScreenshotStillWorksWhenTheVideoDecoderHasEnded() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        png(directory)
        val state = appForRecording(directory)
        val video = File(directory, "video.sh").apply { writeText("IFS= read -r stop\nexit 0\n") }
        try {
            val tabId = startCapture(state, directory, controlScript(directory), video)
            waitFor("the video script") { state.liveStreamVideo(tabId) != null }
            val tile = requireNotNull(state.acquireLivePreview(tabId))
            try {
                tile.preview.finish()
                waitFor("the preview to end") { tile.preview.state.value == LiveRecordingPreviewState.Ended }
                assertFalse(state.streamControlTap(tabId, 1, 1))
                assertEquals("screenshot", state.streamDeviceTools.screen(tabId)["frameSource"])
                assertEquals("tap", state.streamDeviceTools.tap(tabId, 5, 5)["action"])
            } finally {
                tile.release()
            }
            stop(state, tabId)
        } finally {
            state.close()
        }
    }

    @Test
    fun guidanceListsTheControlToolsKeysAndTheVideoLagOnlyForACaptureWithControl() {
        val none = streamCapturePromptGuidance(true)
        assertTrue(none.contains("no device screen"))
        assertFalse(none.contains("device_tap` ("))
        val control = StreamControlGuidance(setOf("tap", "key", "text", "screenshot"), listOf("HOME", "BACK"), hasScreen = true, screenFromVideo = true)
        val text = streamCapturePromptGuidance(true, control)
        assertTrue(text.contains("`device_tap`") && text.contains("`device_key`") && text.contains("`device_text`"), text)
        assertFalse(text.contains("`device_swipe`"), "swipe is not declared")
        assertTrue(text.contains("HOME, BACK"))
        assertTrue(text.contains("1.5 s"))
        assertTrue(text.contains("`device_launch_app`, `device_open_url`"), "the Android-only tools are named as not applying")
        assertTrue(streamCapturePromptGuidance(false, control).isEmpty())
        assertFalse(streamCapturePromptGuidance(true, control.copy(screenFromVideo = false)).contains("1.5 s"))
    }
}
