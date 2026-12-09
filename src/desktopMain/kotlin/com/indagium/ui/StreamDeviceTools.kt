package com.indagium.ui

import com.indagium.ai.StreamControlGuidance
import com.indagium.capture.ScriptControlFailure
import com.indagium.testing.run.scriptControlFailureResult
import java.util.Base64

// The AI device tools (get_device_screen, device_tap, ...) on a DLT or script capture tab: everything goes through the capture's control
// script, and the screen comes from the script's screenshot action or, without one, the newest frame of the live video. Coordinates are
// pixels of the last image returned for the tab, like the Logcat tools; they are mapped through that image's size to the script's screen.
// The work is [StreamTabControl]'s; this class only turns it into the tools' answers (a map, "error" on any failure) and refuses a tab that
// belongs to a test lane. Every function here blocks (a script run, a decoder warming up) and must run off the UI thread, as the tool
// handlers do.

internal const val STREAM_DEVICE_UNSUPPORTED = "This tool is not available for DLT or script captures: there is no Android device behind them."

/** Why an outside client may not drive the target of a lane's capture. */
internal const val STREAM_LANE_TAB_REFUSAL = "This capture belongs to a lane of an AI test run, whose agent drives its target."

private const val DEFAULT_SWIPE_MS = 350

internal class StreamDeviceTools(private val state: AppState) {
    /** The tab-keyed core, shared with the lanes of AI test runs. */
    val tabControl = StreamTabControl(state)

    /** The control block of `get_device_capture_status` for a DLT or script capture tab. */
    fun controlStatus(tabId: String): Map<String, Any?> {
        val control = state.liveStreamControl(tabId)
        val capabilities = control?.capabilities
        return mapOf(
            "available" to (capabilities != null),
            "actions" to capabilities?.actions?.map { it.wireName }.orEmpty(),
            "keys" to capabilities?.keys.orEmpty(),
            "screen" to capabilities?.screenWidth?.let { width -> listOf(width, capabilities.screenHeight) },
            "screenSource" to capabilities?.let { tabControl.screenSourceName(tabId, it) },
            "error" to tabControl.controlProblem(tabId, control),
        )
    }

    /** What the AI's prompt says about [tabId]'s control; null when the capture has no working control script, or belongs to a test lane. */
    fun guidance(tabId: String): StreamControlGuidance? {
        if (isLaneTab(tabId)) return null
        val capabilities = state.liveStreamControl(tabId)?.capabilities ?: return null
        val source = tabControl.screenSourceName(tabId, capabilities)
        return StreamControlGuidance(
            actions = capabilities.actions.mapTo(LinkedHashSet()) { it.wireName },
            keys = capabilities.keys,
            hasScreen = source != null,
            screenFromVideo = source == STREAM_FRAME_SOURCE_VIDEO,
        )
    }

    fun screen(tabId: String): Map<String, Any?> = runCatching {
        refuseLaneTab(tabId)
        tabControl.requireControl(tabId)
        val screen = tabControl.readScreen(tabId)
        val raw = screen.raw
        val image = screen.image
        buildMap {
            put("message", "Current screen of DLT or script capture tab $tabId, ${raw.describe()}.")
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
                    "control script's screen automatically." + if (raw.lagMs != null) STREAM_VIDEO_LAG_NOTE else "",
            )
        }
    }.getOrElse { streamToolError(it, "Could not read the screen") }

    fun tap(tabId: String, x: Int, y: Int): Map<String, Any?> = runCatching {
        refuseLaneTab(tabId)
        val (screenX, screenY) = tabControl.tap(tabId, x, y)
        mapOf("tabId" to tabId, "action" to "tap", "imageX" to x, "imageY" to y, "screenX" to screenX, "screenY" to screenY)
    }.getOrElse { streamToolError(it, "Tap failed") }

    fun swipe(tabId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = DEFAULT_SWIPE_MS): Map<String, Any?> = runCatching {
        refuseLaneTab(tabId)
        val screen = tabControl.swipe(tabId, x1, y1, x2, y2, durationMs)
        mapOf(
            "tabId" to tabId, "action" to "swipe", "imageCoordinates" to listOf(x1, y1, x2, y2),
            "screenCoordinates" to screen, "durationMs" to durationMs,
        )
    }.getOrElse { streamToolError(it, "Swipe failed") }

    fun key(tabId: String, key: String): Map<String, Any?> = runCatching {
        refuseLaneTab(tabId)
        mapOf("tabId" to tabId, "key" to tabControl.key(tabId, key))
    }.getOrElse { streamToolError(it, "Key press failed") }

    fun text(tabId: String, text: String): Map<String, Any?> = runCatching {
        refuseLaneTab(tabId)
        tabControl.text(tabId, text)
        mapOf("tabId" to tabId, "charactersEntered" to text.length)
    }.getOrElse { streamToolError(it, "Text entry failed") }

    /** `capture_device_screenshot`: the same screen as [screen], saved into the tab's Notes. Runs inside a device AI operation. */
    fun screenshotToNotes(tabId: String): Map<String, Any?> {
        refuseLaneTab(tabId)
        tabControl.requireControl(tabId)
        val raw = tabControl.readRawScreen(tabId)
        val provenance = "From ${state.tab(tabId)?.filename ?: "capture"} (${raw.describe()})"
        val blockId = state.addImageBlock(tabId = tabId, sourceBytes = raw.bytes, provenance = provenance)
        return mapOf("tabId" to tabId, "frameSource" to raw.source, "addedToNotes" to (blockId != null))
    }

    /** Forgets what the AI was last shown for [tabId]: its capture is over. */
    fun forget(tabId: String) = tabControl.forget(tabId)

    private fun isLaneTab(tabId: String): Boolean = state.tab(tabId)?.testLane != null

    // A lane's target is driven by the test run's own agent; a second agent on it would fight that one for the screen.
    private fun refuseLaneTab(tabId: String) = check(!isLaneTab(tabId)) { STREAM_LANE_TAB_REFUSAL }
}

internal fun AppState.streamControlGuidance(tabId: String): StreamControlGuidance? = streamDeviceTools.guidance(tabId)

/** A failed tool call as its result: a control script's own output only as untrusted data (see [scriptControlFailureResult]). */
private fun streamToolError(failure: Throwable, fallback: String): Map<String, Any?> =
    (failure as? ScriptControlFailure)?.let(::scriptControlFailureResult) ?: mapOf("error" to (failure.message ?: fallback))
