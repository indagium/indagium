package com.indagium.ui

import com.indagium.ai.StreamControlGuidance
import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.LiveRecordingPreviewState
import com.indagium.capture.ScriptControl
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.ScriptControlResult
import com.indagium.capture.isValidControlText
import com.indagium.debug.DeviceScreenCoordinateSpace
import com.indagium.debug.encodeBoundedDeviceScreen
import com.indagium.debug.mapDisplayedScreenCoordinatesToDevice
import com.indagium.debug.requireDeviceSwipe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.imageio.ImageIO

// The AI device tools (get_device_screen, device_tap, ...) on a DLT or script capture tab: everything goes through the capture's control
// script, and the screen comes from the script's screenshot action or, without one, the newest frame of the live video. Coordinates are
// pixels of the last image returned for the tab, like the Logcat tools; they are mapped through that image's size to the script's screen.
// Every function here blocks (a script run, a decoder warming up) and must run off the UI thread, as the tool handlers do.

internal const val STREAM_DEVICE_UNSUPPORTED = "This tool is not available for DLT or script captures: there is no Android device behind them."
internal const val STREAM_FRAME_SOURCE_SCREENSHOT = "screenshot"
internal const val STREAM_FRAME_SOURCE_VIDEO = "live_video"

/** About how far behind the target a frame of the live video is: the preview's smoothing buffer plus decoding. */
internal const val STREAM_VIDEO_LAG_MS = 1_000

private const val FIRST_FRAME_WAIT_MS = 10_000L
private const val ACTION_WAIT_SECONDS = 130L
private const val DEFAULT_SWIPE_MS = 350
private const val VIDEO_LAG_NOTE = " After an action wait about 1.5 s before reading the screen again."

/** One screen read: the image as [bytes] (PNG or JPEG), where it came from, and how stale a video frame is. */
private class RawScreen(val bytes: ByteArray, val source: String, val lagMs: Int?)

/** The size of the image the AI was last given for a tab, and of the picture it was made from. */
private class ShownScreen(val imageWidth: Int, val imageHeight: Int, val sourceWidth: Int, val sourceHeight: Int)

internal class StreamDeviceTools(private val state: AppState) {
    private val shown = ConcurrentHashMap<String, ShownScreen>()

    /** The control block of `get_device_capture_status` for a DLT or script capture tab. */
    fun controlStatus(tabId: String): Map<String, Any?> {
        val control = state.liveStreamControl(tabId)
        val capabilities = control?.capabilities
        return mapOf(
            "available" to (capabilities != null),
            "actions" to capabilities?.actions?.map { it.wireName }.orEmpty(),
            "keys" to capabilities?.keys.orEmpty(),
            "screen" to capabilities?.screenWidth?.let { width -> listOf(width, capabilities.screenHeight) },
            "screenSource" to capabilities?.let { screenSourceName(tabId, it) },
            "error" to controlProblem(tabId, control),
        )
    }

    /** What the AI's prompt says about [tabId]'s control; null when the capture has no working control script. */
    fun guidance(tabId: String): StreamControlGuidance? {
        val capabilities = state.liveStreamControl(tabId)?.capabilities ?: return null
        val source = screenSourceName(tabId, capabilities)
        return StreamControlGuidance(
            actions = capabilities.actions.mapTo(LinkedHashSet()) { it.wireName },
            keys = capabilities.keys,
            hasScreen = source != null,
            screenFromVideo = source == STREAM_FRAME_SOURCE_VIDEO,
        )
    }

    fun screen(tabId: String): Map<String, Any?> = runCatching {
        val capabilities = requireControl(tabId)
        val raw = readScreen(tabId, capabilities)
        val image = encodeBoundedDeviceScreen(raw.bytes)
        shown[tabId] = ShownScreen(image.width, image.height, image.sourceWidth, image.sourceHeight)
        buildMap {
            put("message", "Current screen of DLT or script capture tab $tabId, ${describeSource(raw)}.")
            put("tabId", tabId)
            put("imageBase64", Base64.getEncoder().encodeToString(image.bytes))
            put("mimeType", "image/jpeg")
            put("width", image.width)
            put("height", image.height)
            put("frameSource", raw.source)
            raw.lagMs?.let { put("approximateLagMs", it) }
            put("coordinateSpace", "returned-image-pixels")
            put(
                "coordinateInstructions",
                "Gesture coordinates use this returned image's top-left origin and pixel dimensions; they are mapped to the " +
                    "control script's screen automatically." + if (raw.lagMs != null) VIDEO_LAG_NOTE else "",
            )
        }
    }.getOrElse { mapOf("error" to (it.message ?: "Could not read the screen")) }

    fun tap(tabId: String, x: Int, y: Int): Map<String, Any?> = runCatching {
        val capabilities = requireControl(tabId, ScriptControlAction.TAP)
        val (screenX, screenY) = mapToScreen(tabId, capabilities, x, y)
        perform(tabId, ScriptControlAction.TAP) { it.tap(screenX, screenY) }
        mapOf("tabId" to tabId, "action" to "tap", "imageX" to x, "imageY" to y, "screenX" to screenX, "screenY" to screenY)
    }.getOrElse { mapOf("error" to (it.message ?: "Tap failed")) }

    fun swipe(tabId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = DEFAULT_SWIPE_MS): Map<String, Any?> = runCatching {
        val capabilities = requireControl(tabId, ScriptControlAction.SWIPE)
        val last = requireShown(tabId)
        requireDeviceSwipe(x1, y1, x2, y2, durationMs, last.imageWidth, last.imageHeight)
        val (screenX1, screenY1) = mapToScreen(tabId, capabilities, x1, y1)
        val (screenX2, screenY2) = mapToScreen(tabId, capabilities, x2, y2)
        perform(tabId, ScriptControlAction.SWIPE) { it.swipe(screenX1, screenY1, screenX2, screenY2, durationMs) }
        mapOf(
            "tabId" to tabId, "action" to "swipe", "imageCoordinates" to listOf(x1, y1, x2, y2),
            "screenCoordinates" to listOf(screenX1, screenY1, screenX2, screenY2), "durationMs" to durationMs,
        )
    }.getOrElse { mapOf("error" to (it.message ?: "Swipe failed")) }

    fun key(tabId: String, key: String): Map<String, Any?> = runCatching {
        val capabilities = requireControl(tabId, ScriptControlAction.KEY)
        val declared = capabilities.keys.firstOrNull { it.equals(key.trim(), ignoreCase = true) }
            ?: error("The control script does not declare the key \"$key\". Declared keys: ${capabilities.keys.joinToString(", ").ifEmpty { "none" }}.")
        perform(tabId, ScriptControlAction.KEY) { it.key(declared) }
        mapOf("tabId" to tabId, "key" to declared)
    }.getOrElse { mapOf("error" to (it.message ?: "Key press failed")) }

    fun text(tabId: String, text: String): Map<String, Any?> = runCatching {
        requireControl(tabId, ScriptControlAction.TEXT)
        require(isValidControlText(text)) { "Text must be 1 to 500 characters without control characters." }
        perform(tabId, ScriptControlAction.TEXT) { it.text(text) }
        mapOf("tabId" to tabId, "charactersEntered" to text.length)
    }.getOrElse { mapOf("error" to (it.message ?: "Text entry failed")) }

    /** `capture_device_screenshot`: the same screen as [screen], saved into the tab's Notes. Runs inside a device AI operation. */
    fun screenshotToNotes(tabId: String): Map<String, Any?> {
        val capabilities = requireControl(tabId)
        val raw = readScreen(tabId, capabilities)
        val provenance = "From ${state.tab(tabId)?.filename ?: "capture"} (${describeSource(raw)})"
        val blockId = state.addImageBlock(tabId = tabId, sourceBytes = raw.bytes, provenance = provenance)
        return mapOf("tabId" to tabId, "frameSource" to raw.source, "addedToNotes" to (blockId != null))
    }

    /** Forgets what the AI was last shown for [tabId]: its capture is over. */
    fun forget(tabId: String) {
        shown.remove(tabId)
    }

    // The control of [tabId], once it has described itself and offers [action] (any action when null); else the reason it cannot be used.
    private fun requireControl(tabId: String, action: ScriptControlAction? = null): ScriptControlCapabilities {
        val control = state.liveStreamControl(tabId)
        val capabilities = control?.capabilities
        if (capabilities == null) error(controlProblem(tabId, control) ?: "This capture has no control script.")
        if (action != null && !capabilities.supports(action)) {
            error("The control script does not offer ${action.wireName}. It offers: ${capabilities.actions.joinToString(", ") { it.wireName }}.")
        }
        val touches = action == ScriptControlAction.TAP || action == ScriptControlAction.SWIPE
        if (touches) check(capabilities.canTouch) { "The control script declares no screen size." }
        return capabilities
    }

    private fun controlProblem(tabId: String, control: StreamControlState?): String? = when {
        control == null && state.isStreamCaptureActive(tabId) ->
            "This capture has no control script. Choose one under Control before starting the capture."
        control == null -> "This DLT or script capture has stopped; its control is only available while it records."
        control.describing -> "The control script is still describing itself; try again in a moment."
        control.error != null -> "The control script cannot be used: ${control.error}"
        else -> null
    }

    private fun requireShown(tabId: String): ShownScreen =
        shown[tabId] ?: error("Call get_device_screen first: coordinates are pixels of the image it returns.")

    private fun mapToScreen(tabId: String, capabilities: ScriptControlCapabilities, x: Int, y: Int): Pair<Int, Int> {
        val last = requireShown(tabId)
        val screenWidth = checkNotNull(capabilities.screenWidth)
        val screenHeight = checkNotNull(capabilities.screenHeight)
        return mapDisplayedScreenCoordinatesToDevice(x, y, DeviceScreenCoordinateSpace(last.imageWidth, last.imageHeight, screenWidth, screenHeight))
    }

    /** Submits an action and waits for the script to finish it; throws the script's error. */
    private fun perform(tabId: String, action: ScriptControlAction, submit: (ScriptControl) -> CompletableFuture<ScriptControlResult>) {
        val result = try {
            state.streamControls.dispatch(tabId, action, submit).get(ACTION_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            error("The control script did not answer in time.")
        } catch (failure: ExecutionException) {
            error(failure.cause?.message ?: "The control script failed.")
        }
        result.error?.let { error(it) }
    }

    private fun screenSourceName(tabId: String, capabilities: ScriptControlCapabilities): String? = when {
        capabilities.supports(ScriptControlAction.SCREENSHOT) -> STREAM_FRAME_SOURCE_SCREENSHOT
        liveVideoFile(tabId) != null -> STREAM_FRAME_SOURCE_VIDEO
        else -> null
    }

    private fun liveVideoFile(tabId: String): File? =
        state.liveStreamVideo(tabId)?.takeIf { it.container == CaptureVideoContainer.MKV && !it.finishing }?.file

    private fun readScreen(tabId: String, capabilities: ScriptControlCapabilities): RawScreen = when {
        capabilities.supports(ScriptControlAction.SCREENSHOT) -> RawScreen(scriptScreenshot(tabId), STREAM_FRAME_SOURCE_SCREENSHOT, null)
        else -> {
            val file = liveVideoFile(tabId) ?: error(NO_SCREEN_MESSAGE)
            RawScreen(liveVideoFrame(tabId, file), STREAM_FRAME_SOURCE_VIDEO, STREAM_VIDEO_LAG_MS)
        }
    }

    private fun describeSource(raw: RawScreen): String =
        if (raw.lagMs == null) "from the control script's screenshot" else "from the live video, about a second behind the target"

    private fun scriptScreenshot(tabId: String): ByteArray {
        val target = File.createTempFile("indagium-control-screen", ".png")
        try {
            perform(tabId, ScriptControlAction.SCREENSHOT) { it.screenshot(target) }
            val bytes = target.readBytes()
            check(bytes.isNotEmpty()) { "The control script's screenshot action wrote no image." }
            return bytes
        } finally {
            target.delete()
        }
    }

    private fun liveVideoFrame(tabId: String, file: File): ByteArray {
        // Holds the picture for the AI (30 s after its last read) and waits for its first frame: a fresh decoder needs a moment.
        val preview = state.streamLivePreviews.holdForAi(tabId, file)
        if (preview.frame.value == null) {
            runBlocking {
                withTimeoutOrNull(FIRST_FRAME_WAIT_MS) {
                    preview.state.first { it !is LiveRecordingPreviewState.Waiting && it !is LiveRecordingPreviewState.CatchingUp }
                }
            }
        }
        val frame = preview.frame.value ?: error(liveFrameProblem(preview.state.value))
        val image = BufferedImage(frame.width, frame.height, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, frame.width, frame.height, frame.pixelsArgb, 0, frame.width)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun liveFrameProblem(state: LiveRecordingPreviewState): String =
        if (state is LiveRecordingPreviewState.Failed) {
            "The live video cannot be decoded: ${state.message}"
        } else {
            "The live video has no picture yet. Try again in a few seconds."
        }

    private companion object {
        const val NO_SCREEN_MESSAGE = "No screen is available for this capture: its control script does not declare the screenshot action " +
            "and no live MKV video script is recording. Use a control script that supports screenshot, or add a video script with the MKV format."
    }
}

internal fun AppState.streamControlGuidance(tabId: String): StreamControlGuidance? = streamDeviceTools.guidance(tabId)
