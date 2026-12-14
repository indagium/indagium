package com.indagium.ui

import com.indagium.capture.CaptureVideoContainer
import com.indagium.capture.LiveRecordingPreview
import com.indagium.capture.LiveRecordingPreviewState
import com.indagium.capture.ScriptControl
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.ScriptControlFailure
import com.indagium.capture.ScriptControlResult
import com.indagium.capture.isValidControlText
import com.indagium.debug.BoundedDeviceScreenImage
import com.indagium.debug.DeviceScreenCoordinateSpace
import com.indagium.debug.encodeBoundedDeviceScreen
import com.indagium.debug.mapDisplayedScreenCoordinatesToDevice
import com.indagium.debug.requireDeviceSwipe
import com.indagium.testing.run.STREAM_SCREEN_LAG_NOTE
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.imageio.ImageIO

// The tab-keyed core of the AI device tools on a DLT or script capture: reading the screen (the control script's screenshot action or the
// newest frame of the live video), mapping the AI's image coordinates onto the control script's screen, and sending an action through the
// capture's control. Two callers share it: the MCP and in-app tools ([StreamDeviceTools], which turn every failure into an error map) and
// the lane of an AI test run ([StreamLaneSession], which turns it into an exception). Everything here throws [IllegalStateException] or
// [IllegalArgumentException] with a sentence fit for the agent, blocks (a script run, a decoder warming up) and must run off the UI thread.

internal const val STREAM_FRAME_SOURCE_SCREENSHOT = "screenshot"
internal const val STREAM_FRAME_SOURCE_VIDEO = "live_video"

/** About how far behind the target a frame of the live video is: the preview's smoothing buffer plus decoding. */
internal const val STREAM_VIDEO_LAG_MS = 1_000

/** The note the screen tools add to their coordinate instructions when the picture comes from the live video. */
internal const val STREAM_VIDEO_LAG_NOTE = STREAM_SCREEN_LAG_NOTE

internal const val STREAM_NO_SCREEN_MESSAGE =
    "No screen is available for this capture: its control script does not declare the screenshot action " +
        "and no live MKV video script is recording. Use a control script that supports screenshot, or add a video script with the MKV format."

private const val FIRST_FRAME_WAIT_MS = 10_000L

/** Why a screen read fails once the video script has exited before Stop. */
internal const val STREAM_VIDEO_ENDED_MESSAGE =
    "The video script has ended, so there is no live picture of the screen; its last frame shows the screen when it ended, not now."
private const val ACTION_WAIT_SECONDS = 130L

// How long a withdrawn action is waited for while its process is killed (the host runner's grace before a forced kill, and some).
private const val CANCELLED_ACTION_CLEANUP_MS = 5_000L

/** One screen read: the image as [bytes] (PNG or JPEG), where it came from, and how stale a video frame is. */
internal class RawScreen(
    val bytes: ByteArray,
    val source: String,
    val lagMs: Int?,
    val previewState: StateFlow<LiveRecordingPreviewState>? = null,
) {
    /** The source as a phrase for a tool message. */
    fun describe(): String =
        if (lagMs == null) "from the control script's screenshot" else "from the live video, about a second behind the target"
}

/** A screen read made ready for an agent: the bounded JPEG it is shown and the original [raw] image. */
internal class StreamScreenImage(val raw: RawScreen, val image: BoundedDeviceScreenImage)

/**
 * The size of the image the AI was last given for a tab, and of the picture it was made from. [fromVideo]: a frame of the live video,
 * whose pixels map to the screen only while that video runs.
 */
private class ShownScreen(
    val imageWidth: Int,
    val imageHeight: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val fromVideo: Boolean = false,
    // Retain just the state, never the decoder or the frame buffer.
    val previewState: StateFlow<LiveRecordingPreviewState>? = null,
)

/** Why a tap or swipe in the pixels of a live-video frame is refused once that video ended. */
internal fun streamShownVideoEndedMessage(width: Int?, height: Int?): String =
    "The live video ended after the screenshot these coordinates are pixels of, so they no longer map to the screen. Coordinates are " +
        "now pixels of the control script's own screen" + (if (width != null && height != null) " ($width×$height)" else "") +
        ": send the action again in those."

internal class StreamTabControl(private val state: AppState) {
    private val shown = ConcurrentHashMap<String, ShownScreen>()

    /** Test seam: reads a live-video frame in place of the decoder (a test's video may end while it reads). Null in production. */
    @Volatile internal var liveFrameReader: ((tabId: String, file: File) -> ByteArray)? = null

    /** Forgets what the AI was last shown for [tabId]: its capture is over. */
    fun forget(tabId: String) {
        shown.remove(tabId)
    }

    /** True once [screen] has been read for [tabId], so coordinates have an image to be mapped through. */
    fun hasShown(tabId: String): Boolean = shown.containsKey(tabId)

    /** The capabilities of [tabId]'s control, once it has described itself and offers [action] (any action when null); else the reason it cannot be used. */
    fun requireControl(tabId: String, action: ScriptControlAction? = null): ScriptControlCapabilities {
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

    fun controlProblem(tabId: String, control: StreamControlState?): String? = when {
        control == null && state.isStreamCaptureActive(tabId) ->
            "This capture has no control script. Choose one under Control before starting the capture."
        control == null -> "This DLT or script capture has stopped; its control is only available while it records."
        control.describing -> "The control script is still describing itself; try again in a moment."
        control.error != null -> "The control script cannot be used: ${control.error}"
        else -> null
    }

    fun screenSourceName(tabId: String, capabilities: ScriptControlCapabilities?): String? = when {
        capabilities?.supports(ScriptControlAction.SCREENSHOT) == true -> STREAM_FRAME_SOURCE_SCREENSHOT
        liveVideoFile(tabId) != null -> STREAM_FRAME_SOURCE_VIDEO
        else -> null
    }

    /**
     * The growing MKV file, unless its script or its current decoder has stopped. A retained picture is for display only.
     */
    fun liveVideoFile(tabId: String): File? = state.liveStreamVideo(tabId)
        ?.takeIf { it.container == CaptureVideoContainer.MKV && it.stillRecording && state.streamLivePreviews.screenProblem(tabId) == null }
        ?.file

    /** True while [tabId] has a screen to read now: the control script's screenshot action, or a running video. */
    fun hasLiveScreen(tabId: String): Boolean = screenSourceName(tabId, state.liveStreamControl(tabId)?.capabilities) != null

    /**
     * Reads [tabId]'s screen: the control script's screenshot action when it declares one, else the newest frame of the live video. Does not
     * need a control script when a video runs.
     */
    fun readRawScreen(tabId: String): RawScreen {
        val capabilities = state.liveStreamControl(tabId)?.capabilities
        if (capabilities?.supports(ScriptControlAction.SCREENSHOT) == true) {
            return RawScreen(scriptScreenshot(tabId), STREAM_FRAME_SOURCE_SCREENSHOT, null)
        }
        // After the video script exited the last frame is the screen as it was then, not now: never passed off as the live screen. Its
        // process says so at once; the health poll only at its next look.
        val live = state.liveStreamVideo(tabId)
        if (live != null && !live.finishing && !live.stillRecording) error(STREAM_VIDEO_ENDED_MESSAGE)
        val file = liveVideoFile(tabId) ?: error(state.streamLivePreviews.screenProblem(tabId) ?: STREAM_NO_SCREEN_MESSAGE)
        val reader = liveFrameReader
        val preview = if (reader == null) state.streamLivePreviews.holdForAi(tabId, file) else state.streamLivePreviews.current(tabId)
        val frame = reader?.invoke(tabId, file) ?: liveVideoFrame(checkNotNull(preview))
        // Either the decoder or the script may have stopped while waiting for or encoding this frame.
        state.streamLivePreviews.screenProblem(tabId, preview?.state)?.let { error(it) }
        if (liveVideoFile(tabId) != file) error(STREAM_VIDEO_ENDED_MESSAGE)
        return RawScreen(frame, STREAM_FRAME_SOURCE_VIDEO, STREAM_VIDEO_LAG_MS, preview?.state)
    }

    /** Private evidence must not replace the coordinate mapping or decoder of the last picture returned to the agent. */
    fun readScreen(tabId: String, rememberForGestures: Boolean = true): StreamScreenImage {
        val raw = readRawScreen(tabId)
        val image = encodeBoundedDeviceScreen(raw.bytes)
        val video = raw.source == STREAM_FRAME_SOURCE_VIDEO
        if (video) state.streamLivePreviews.screenProblem(tabId, raw.previewState)?.let { error(it) }
        if (rememberForGestures) {
            shown[tabId] = ShownScreen(image.width, image.height, image.sourceWidth, image.sourceHeight, video, raw.previewState)
        }
        return StreamScreenImage(raw, image)
    }

    /**
     * For a target the agent cannot see (a control script without a screen): coordinates are then pixels of the control script's own screen,
     * as if the agent had been shown an image of exactly that size.
     */
    fun assumeControlScreen(tabId: String) {
        val capabilities = requireControl(tabId)
        val width = checkNotNull(capabilities.screenWidth) { "The control script declares no screen size." }
        val height = checkNotNull(capabilities.screenHeight) { "The control script declares no screen size." }
        shown[tabId] = ShownScreen(width, height, width, height)
    }

    /** The screen position an image position maps to; sends the tap and returns that position. */
    fun tap(tabId: String, x: Int, y: Int): Pair<Int, Int> {
        val capabilities = requireControl(tabId, ScriptControlAction.TAP)
        // One read of what was shown: the mapping and the check when the tap's turn comes are about the same screen, whatever another
        // caller shows or forgets meanwhile.
        val last = requireShown(tabId)
        val position = mapToScreen(last, capabilities, x, y)
        val stillValid = shownStillValid(tabId, last)
        perform(tabId, ScriptControlAction.TAP) { it.tap(position.first, position.second, stillValid) }
        return position
    }

    /** Sends the swipe and returns its screen coordinates `x1, y1, x2, y2`. */
    fun swipe(tabId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): List<Int> {
        val capabilities = requireControl(tabId, ScriptControlAction.SWIPE)
        val last = requireShown(tabId)
        requireDeviceSwipe(x1, y1, x2, y2, durationMs, last.imageWidth, last.imageHeight)
        val (screenX1, screenY1) = mapToScreen(last, capabilities, x1, y1)
        val (screenX2, screenY2) = mapToScreen(last, capabilities, x2, y2)
        val stillValid = shownStillValid(tabId, last)
        perform(tabId, ScriptControlAction.SWIPE) { it.swipe(screenX1, screenY1, screenX2, screenY2, durationMs, stillValid) }
        return listOf(screenX1, screenY1, screenX2, screenY2)
    }

    /** Presses [key] (matched ignoring case against the keys the control script declared) and returns the declared spelling. */
    fun key(tabId: String, key: String): String {
        val capabilities = requireControl(tabId, ScriptControlAction.KEY)
        val declared = capabilities.keys.firstOrNull { it.equals(key.trim(), ignoreCase = true) }
            ?: error("The control script does not declare the key \"$key\". Declared keys: ${capabilities.keys.joinToString(", ").ifEmpty { "none" }}.")
        perform(tabId, ScriptControlAction.KEY) { it.key(declared) }
        return declared
    }

    fun text(tabId: String, text: String) {
        requireControl(tabId, ScriptControlAction.TEXT)
        require(isValidControlText(text)) { "Text must be 1 to 500 characters without control characters." }
        perform(tabId, ScriptControlAction.TEXT) { it.text(text) }
    }

    /**
     * The image coordinates are pixels of; with no screen to read (its video script exited), the control script's own screen. A frame of
     * a live video that has ended since is refused once, with what the coordinates are from then on: an agent that still means that
     * frame's pixels must not have them taken as the control script's, nor one told it has no screen the other way round.
     */
    private fun requireShown(tabId: String): ShownScreen {
        shown[tabId]?.let { last ->
            if (last.fromVideo) shownVideoProblem(tabId, last)?.let { error(it) }
            return last
        }
        if (!hasLiveScreen(tabId) && requireControl(tabId).canTouch) {
            assumeControlScreen(tabId)
            return shown.getValue(tabId)
        }
        error("Call get_device_screen first: coordinates are pixels of the image it returns.")
    }

    /**
     * For a gesture mapped from [last], a frame of the live video: whether that video still runs when the gesture's turn comes (it may
     * wait behind other actions). Once it ended, the gesture is refused like [requireShown] refuses one, and the coordinates are the
     * control script's own from then on. Null for coordinates that are not a video frame's.
     */
    private fun shownStillValid(tabId: String, last: ShownScreen): (() -> String?)? {
        if (!last.fromVideo) return null
        return { shownVideoProblem(tabId, last) }
    }

    private fun shownVideoProblem(tabId: String, last: ShownScreen): String? {
        if (state.liveStreamVideo(tabId)?.stillRecording == true) {
            return state.streamLivePreviews.screenProblem(tabId, last.previewState)
        }
        shown.remove(tabId, last)
        val capabilities = state.liveStreamControl(tabId)?.capabilities
        return streamShownVideoEndedMessage(capabilities?.screenWidth, capabilities?.screenHeight)
    }

    private fun mapToScreen(last: ShownScreen, capabilities: ScriptControlCapabilities, x: Int, y: Int): Pair<Int, Int> {
        val screenWidth = checkNotNull(capabilities.screenWidth)
        val screenHeight = checkNotNull(capabilities.screenHeight)
        return mapDisplayedScreenCoordinatesToDevice(x, y, DeviceScreenCoordinateSpace(last.imageWidth, last.imageHeight, screenWidth, screenHeight))
    }

    /**
     * Submits an action and waits for the script to finish it; throws the script's error. An action this stops waiting for (it timed out, or
     * the calling step was cancelled and this thread interrupted) is withdrawn: still queued, it never runs; running, its process is killed.
     * So it can never reach the target later, during another step.
     */
    private fun perform(tabId: String, action: ScriptControlAction, submit: (ScriptControl) -> CompletableFuture<ScriptControlResult>) {
        val pending = state.streamControls.dispatch(tabId, action, submit)
        val result = try {
            pending.get(ACTION_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            error("The control script did not answer in time.")
        } catch (failure: ExecutionException) {
            error(failure.cause?.message ?: "The control script failed.")
        } finally {
            if (!pending.isDone) {
                pending.cancel(true)
                // Withdrawn: wait (bounded) until its process is killed, so it never acts on the target after this call returns.
                state.streamControls.awaitIdle(tabId, CANCELLED_ACTION_CLEANUP_MS)
            }
        }
        // What the script wrote about its failure travels apart from the message: an AI gets it only as untrusted data.
        result.error?.let { throw ScriptControlFailure(it, result.errorOutput) }
    }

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

    private fun liveVideoFrame(preview: LiveRecordingPreview): ByteArray {
        if (preview.frame.value == null) {
            runBlocking {
                withTimeoutOrNull(FIRST_FRAME_WAIT_MS) {
                    preview.state.first { it !is LiveRecordingPreviewState.Waiting && it !is LiveRecordingPreviewState.CatchingUp }
                }
            }
        }
        preview.state.value.screenProblem()?.let { error(it) }
        val frame = preview.frame.value ?: error("The live video has no picture yet. Try again in a few seconds.")
        val image = BufferedImage(frame.width, frame.height, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, frame.width, frame.height, frame.argbPixels(), 0, frame.width)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }
}
