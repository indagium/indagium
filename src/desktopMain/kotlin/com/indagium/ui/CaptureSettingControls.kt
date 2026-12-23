package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import com.indagium.capture.CaptureBufferMode
import com.indagium.capture.CaptureEncoderAcceleration
import com.indagium.capture.CaptureMirrorMode
import com.indagium.capture.CaptureSettings
import com.indagium.capture.CaptureVideoCodec
import com.indagium.capture.CaptureVideoEncoderProbeState
import com.indagium.capture.CaptureVideoPreset
import com.indagium.capture.DesktopMicrophone
import com.indagium.capture.MICROPHONE_DEFAULT_ID
import com.indagium.capture.MICROPHONE_OFF_ID
import com.indagium.capture.NativeMediaSupport
import com.indagium.capture.captureSizeEstimate
import com.indagium.capture.effectiveMirrorMode
import com.indagium.capture.enumerateDesktopMicrophones
import com.indagium.capture.formatCaptureSizeEstimate
import com.indagium.capture.videoPreset
import com.indagium.capture.withMirrorMode
import com.indagium.capture.withVideoPreset
import com.indagium.model.DANGER_RED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CHECK_LABEL_MAX_LINES = 2

/**
 * The capture controls that appear both on the New tab's "Before start" panel (a per-launch draft)
 * and in Settings › Capture & video (the saved defaults), so the two always read and behave the same.
 * Each takes [edit], a settings transform: the launcher applies it to its draft
 * (`updateCaptureLaunchSettings`), Settings to the saved settings.
 */
internal typealias CaptureSettingsEdit = ((CaptureSettings) -> CaptureSettings) -> Unit

internal val CAPTURE_BUFFER_NAMES = listOf("main", "system", "crash", "kernel", "events", "radio")
private const val CAPTURE_BUFFER_GRID_COLUMNS = 3
private const val CAPTURE_HINT_MAX_LINES = 3

/** The whole "Before start" block, laid out once: Record video, Capture audio and Include earlier
 * device logs as three equal columns on one row (item 1 of the "make it compact" pass — labels
 * wrap to two lines via [CHECK_LABEL_MAX_LINES] rather than ellipsize when a column is narrow),
 * then the dependent "Keep sound on the device" checkbox and its muted notice, the earlier-logs
 * hint, then Device display and Buffer mode side by side in two columns. The launcher shows it in
 * its panel, Settings as a full-width group, so both screens look the same rather than merely
 * sharing the individual controls. */
@Composable
internal fun CaptureStartOptions(
    settings: CaptureSettings,
    onReclaimFocus: () -> Unit = {},
    // Old-glibc Linux (see NativeMediaSupport.kt): available on every other system, and until the
    // background probe in CaptureService's init publishes a real answer — see that field's own doc
    // for why "available" is the right default to assume meanwhile.
    nativeMediaSupport: NativeMediaSupport = NativeMediaSupport(available = true),
    scrcpyAvailable: Boolean = true,
    videoEncoderProbeState: CaptureVideoEncoderProbeState? = null,
    videoEncoderDeviceSerial: String? = null,
    onRefreshVideoEncoderSupport: (() -> Unit)? = null,
    edit: CaptureSettingsEdit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { RecordVideoToFileCheck(settings, edit, nativeMediaSupport) }
            Box(Modifier.weight(1f)) { CaptureAudioCheck(settings, edit) }
            Box(Modifier.weight(1f)) { IncludeEarlierDeviceLogsCheck(settings, edit) }
        }
        if (isMacOs) {
            KeepDeviceAudioCheck(settings, edit)
        } else {
            // Same three-column grid as the row above, so the opt-in sits under "Capture audio".
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { KeepDeviceAudioCheck(settings, edit) }
                Box(Modifier.weight(1f)) { HardwareMirrorCheck(settings, edit, nativeMediaSupport) }
                Spacer(Modifier.weight(1f))
            }
        }
        if (settings.audio) DeviceAudioMutingNotice()
        CaptureMicrophoneControl(settings, edit, onReclaimFocus)
        EarlierDeviceLogsHint()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CaptureDeviceDisplayControl(settings, edit, nativeMediaSupport, scrcpyAvailable)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CaptureBufferModeControl(settings, edit)
            }
        }
        // Full width (the four segment labels plus the hint/estimate lines want the room) and only
        // while video is recorded — with Record video off none of these numbers apply.
        if (settings.recordVideo) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CaptureVideoQualityControl(settings, edit, onReclaimFocus)
                CaptureVideoCodecControl(
                    settings = settings,
                    edit = edit,
                    probeState = videoEncoderProbeState,
                    deviceSerial = videoEncoderDeviceSerial,
                    onRefresh = onRefreshVideoEncoderSupport,
                    onReclaimFocus = onReclaimFocus,
                )
            }
        }
    }
}

/** One line describing the recording options for the New tab's Capture card, e.g.
 *  "Smooth · In-app mirror · H.264 · device audio": the video preset (or "Custom", or "No video" when recording is off),
 *  the device-display mode, the codec (only while video is recorded), the audio sources, and the earlier-logs / buffer
 *  choices only when they differ from the defaults. */
internal fun captureSettingsSummary(settings: CaptureSettings): String {
    val parts = mutableListOf<String>()
    parts += if (settings.recordVideo) settings.videoPreset()?.label ?: "Custom" else "No video"
    parts += when (settings.effectiveMirrorMode) {
        CaptureMirrorMode.EMBEDDED -> "In-app mirror"
        CaptureMirrorMode.EXTERNAL -> "scrcpy window"
        CaptureMirrorMode.DISABLED -> "Mirror off"
    }
    if (settings.recordVideo) parts += settings.videoCodec.label
    val hasMic = settings.microphoneDeviceId != MICROPHONE_OFF_ID
    when {
        settings.audio -> parts += if (settings.keepDeviceAudio) "device audio + kept on device" else "device audio"
        !hasMic -> parts += "no audio"
    }
    if (hasMic) parts += "mic"
    if (settings.includeBufferedLogs) parts += "earlier logs"
    when (settings.bufferMode) {
        CaptureBufferMode.DEFAULT -> Unit
        CaptureBufferMode.ALL -> parts += "all buffers"
        CaptureBufferMode.CUSTOM -> parts += if (settings.buffers.isEmpty()) "no buffers" else "buffers: ${settings.buffers.joinToString(", ")}"
    }
    return parts.joinToString(" · ")
}

@Composable
private fun CaptureVideoCodecControl(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    probeState: CaptureVideoEncoderProbeState?,
    deviceSerial: String?,
    onRefresh: (() -> Unit)?,
    onReclaimFocus: () -> Unit,
) {
    val colors = tc()
    AppText("Recording codec", color = colors.td, fontSize = 10.sp, modifier = Modifier.settingsAnchor("Recording codec"))
    CaptureVideoCodecSegments(settings, edit, onReclaimFocus, Modifier.fillMaxWidth(), fillWidth = true)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AppText(
            captureVideoCodecSupportText(settings.videoCodec, probeState, deviceSerial),
            color = if (captureVideoCodecUsesFallback(settings.videoCodec, probeState)) DANGER_RED else colors.td,
            fontSize = 10.sp,
            maxLines = 4,
            modifier = Modifier.weight(1f),
        )
        if (onRefresh != null && deviceSerial != null && settings.videoCodec != CaptureVideoCodec.H264) {
            AppButton(
                "Check",
                { onRefresh(); onReclaimFocus() },
                ButtonVariant.Ghost,
                enabled = probeState !is CaptureVideoEncoderProbeState.Loading,
            )
        }
    }
}

/**
 * The H.264 / AV1 segments of the recording codec picker, shared by the launcher's panel and the Settings page row. [settingsStyle] draws
 * them as the Settings pages' own segmented control (26dp, one outline) instead of the launcher's.
 */
@Composable
internal fun CaptureVideoCodecSegments(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    onReclaimFocus: () -> Unit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
    settingsStyle: Boolean = false,
) {
    val options = CaptureVideoCodec.entries.map { it.label }
    val selected = setOf(CaptureVideoCodec.entries.indexOf(settings.videoCodec))
    val onToggle = { index: Int ->
        edit { it.copy(videoCodec = CaptureVideoCodec.entries[index]) }
        onReclaimFocus()
    }
    if (settingsStyle) {
        SettingsSegmented(options, selected, onToggle, modifier)
    } else {
        SegmentedControl(options = options, selectedIndices = selected, onToggle = onToggle, modifier = modifier, fillWidth = fillWidth)
    }
}

/**
 * What recording in [codec] costs on the host once the device really uses it (null for H.264, which
 * keeps the native/GPU mirror): AV1 goes through the portable decoder, and AV1 decoding is
 * software-only. Only shown where the codec is in effect, never for an H.264 fallback.
 */
internal fun captureVideoCodecHostNote(codec: CaptureVideoCodec): String? = when (codec) {
    CaptureVideoCodec.H264 -> null
    CaptureVideoCodec.AV1 -> "The mirror uses the portable decoder, not the native GPU mirror; AV1 decoding is software-only."
}

internal fun captureVideoCodecSupportText(
    codec: CaptureVideoCodec,
    state: CaptureVideoEncoderProbeState?,
    serial: String?,
): String {
    if (codec == CaptureVideoCodec.H264) return "H.264 is the default and uses the device's automatic encoder choice."
    return when (state) {
        CaptureVideoEncoderProbeState.Loading -> "Checking ${serial ?: "device"} encoder support…"
        is CaptureVideoEncoderProbeState.Failed -> "Support unknown; capture will use H.264. ${state.message}"
        is CaptureVideoEncoderProbeState.Ready -> {
            val entries = state.capabilities.encoders(codec)
            val hardware = state.capabilities.preferredHardwareEncoder(codec)
            when {
                hardware != null -> listOfNotNull(
                    "Hardware encoder listed: ${hardware.name}. Capture start verifies the requested size.",
                    captureVideoCodecHostNote(codec),
                ).joinToString(" ")
                entries.isEmpty() -> "No ${codec.label} encoder listed; capture will use H.264."
                entries.all { it.acceleration == CaptureEncoderAcceleration.SOFTWARE } ->
                    "Software-only ${codec.label} support; capture will use H.264."
                else -> "${codec.label} acceleration is unknown; capture will use H.264."
            }
        }
        null -> if (serial == null) {
            "Choose a device in New capture to check hardware support; H.264 is used when support is unknown."
        } else {
            "Encoder support has not been checked; capture will use H.264 until confirmed."
        }
    }
}

private fun captureVideoCodecUsesFallback(codec: CaptureVideoCodec, state: CaptureVideoEncoderProbeState?): Boolean {
    if (codec == CaptureVideoCodec.H264) return false
    return when (state) {
        is CaptureVideoEncoderProbeState.Ready -> state.capabilities.preferredHardwareEncoder(codec) == null
        is CaptureVideoEncoderProbeState.Failed -> true
        CaptureVideoEncoderProbeState.Loading, null -> false
    }
}

@Composable
private fun CaptureMicrophoneControl(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    onReclaimFocus: () -> Unit,
) {
    val colors = tc()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.settingsAnchor("Microphone"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText("Microphone", color = colors.td, fontSize = 10.sp)
            CaptureMicrophonePicker(settings, edit, onReclaimFocus, Modifier.widthIn(max = 250.dp).fillMaxWidth())
        }
        AppText(
            "Records audio from this computer microphone with the screen capture.",
            color = colors.td,
            fontSize = 10.sp,
        )
    }
    if (settings.microphoneDeviceId != MICROPHONE_OFF_ID) {
        AppText(
            MICROPHONE_PICKUP_NOTE,
            color = colors.td,
            fontSize = 10.sp,
            maxLines = 2,
        )
    }
}

internal const val MICROPHONE_PICKUP_NOTE = "Nearby speaker audio may be picked up; microphone monitoring is off."

/**
 * The microphone dropdown alone (field and popup, no label or hints): Off, System default, then the host's input devices, listed
 * when the menu opens. Shared by the launcher's panel and the Settings page row.
 */
@Composable
internal fun CaptureMicrophonePicker(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    onReclaimFocus: () -> Unit,
    modifier: Modifier = Modifier,
    // The Settings pages' popup (the same list as every Settings dropdown) instead of the launcher's narrow menu.
    settingsStyle: Boolean = false,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var microphones by remember { mutableStateOf<List<DesktopMicrophone>?>(null) }
    var enumerationFailure by remember { mutableStateOf<String?>(null) }
    var scanning by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun refreshMicrophones() {
        if (scanning) return
        scope.launch {
            scanning = true
            try {
                val enumeration = withContext(Dispatchers.IO) { enumerateDesktopMicrophones() }
                microphones = enumeration.devices
                enumerationFailure = enumeration.failure
            } finally {
                scanning = false
            }
        }
    }
    LaunchedEffect(settings.microphoneDeviceId) {
        if (settings.microphoneDeviceId != MICROPHONE_OFF_ID &&
            settings.microphoneDeviceId != MICROPHONE_DEFAULT_ID && microphones == null
        ) {
            refreshMicrophones()
        }
    }
    val selected = when (settings.microphoneDeviceId) {
        MICROPHONE_OFF_ID -> "Off"
        MICROPHONE_DEFAULT_ID -> "System default"
        else -> when {
            scanning -> "Loading microphone…"
            enumerationFailure != null -> "Microphone list unavailable"
            microphones == null -> "Selected microphone"
            else -> microphones?.firstOrNull { it.id == settings.microphoneDeviceId }?.label
                ?: "Selected microphone unavailable"
        }
    }
    val colors = tc()
    Box(modifier) {
        SettingsDropdownField(
            text = if (scanning) "Loading microphones…" else selected,
            open = menuExpanded,
            onClick = {
                menuExpanded = !menuExpanded
                if (menuExpanded) refreshMicrophones()
            },
            modifier = Modifier.fillMaxWidth(),
            minWidth = 0.dp,
        ) { fieldWidth, popupOffset ->
            Popup(
                alignment = if (settingsStyle) Alignment.TopEnd else Alignment.TopStart,
                offset = popupOffset,
                onDismissRequest = { menuExpanded = false; onReclaimFocus() },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    if (settingsStyle) {
                        Modifier.widthIn(min = fieldWidth, max = SETTINGS_MIC_POPUP_MAX_WIDTH).width(IntrinsicSize.Max)
                            .shadow(8.dp, SETTINGS_MIC_POPUP_SHAPE)
                            .background(colors.p, SETTINGS_MIC_POPUP_SHAPE)
                            .border(1.dp, colors.br, SETTINGS_MIC_POPUP_SHAPE)
                            .padding(4.dp)
                    } else {
                        Modifier.widthIn(min = 190.dp, max = 250.dp)
                            .background(colors.p, RoundedCornerShape(7.dp))
                            .border(1.dp, colors.br, RoundedCornerShape(7.dp))
                            .padding(vertical = 4.dp)
                    },
                    verticalArrangement = if (settingsStyle) Arrangement.spacedBy(2.dp) else Arrangement.Top,
                ) {
                    MicrophoneOption("Off", settings.microphoneDeviceId == MICROPHONE_OFF_ID, settingsStyle = settingsStyle) {
                        edit { it.copy(microphoneDeviceId = MICROPHONE_OFF_ID) }
                        menuExpanded = false
                        onReclaimFocus()
                    }
                    MicrophoneOption("System default", settings.microphoneDeviceId == MICROPHONE_DEFAULT_ID, settingsStyle = settingsStyle) {
                        edit { it.copy(microphoneDeviceId = MICROPHONE_DEFAULT_ID) }
                        menuExpanded = false
                        onReclaimFocus()
                    }
                    microphones.orEmpty().forEach { microphone ->
                        MicrophoneOption(microphone.label, settings.microphoneDeviceId == microphone.id, settingsStyle = settingsStyle) {
                            edit { it.copy(microphoneDeviceId = microphone.id) }
                            menuExpanded = false
                            onReclaimFocus()
                        }
                    }
                    when {
                        scanning -> MicrophoneOption("Loading microphones…", active = false, enabled = false, settingsStyle = settingsStyle)
                        enumerationFailure != null -> MicrophoneOption(
                            enumerationFailure ?: "Microphone list unavailable",
                            active = false,
                            enabled = false,
                            settingsStyle = settingsStyle,
                        )
                        microphones.isNullOrEmpty() -> MicrophoneOption("No microphones found", active = false, enabled = false, settingsStyle = settingsStyle)
                    }
                }
            }
        }
    }
}

private val SETTINGS_MIC_POPUP_SHAPE = RoundedCornerShape(8.dp)
private val SETTINGS_MIC_OPTION_SHAPE = RoundedCornerShape(5.dp)
private val SETTINGS_MIC_POPUP_MAX_WIDTH = 320.dp

@Composable
private fun MicrophoneOption(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    settingsStyle: Boolean = false,
    onClick: () -> Unit = {},
) {
    val colors = tc()
    if (settingsStyle) {
        HoverBox(
            modifier = Modifier.fillMaxWidth().clip(SETTINGS_MIC_OPTION_SHAPE),
            baseBg = if (active) colors.abg else Color.Transparent,
            hoverEnabled = enabled,
            onClick = onClick.takeIf { enabled },
        ) {
            AppText(
                label,
                color = when {
                    !enabled -> colors.ts
                    active -> colors.ac
                    else -> colors.tx
                },
                fontSize = 11.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        return
    }
    HoverBox(
        modifier = Modifier.fillMaxWidth(),
        hoverEnabled = enabled,
        onClick = onClick.takeIf { enabled },
    ) {
        AppText(
            label,
            color = when {
                !enabled -> colors.td
                active -> colors.ac
                else -> colors.tx
            },
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** Unchecked and disabled (same greyed pattern as [KeepDeviceAudioCheck]) when this system's
 *  glibc is too old for the bundled FFmpeg natives ([NativeMediaSupport.available] false) — the
 *  actual start-time adaptation lives in [com.indagium.capture.adaptedToNativeMedia], this only
 *  keeps the checkbox from promising something the launch can't deliver. The stored value is left
 *  untouched, matching every other settings control here (see [CaptureStartOptions]'s own doc). */
@Composable
internal fun RecordVideoToFileCheck(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    nativeMediaSupport: NativeMediaSupport = NativeMediaSupport(available = true),
) {
    val supported = nativeMediaSupport.available
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CheckRow(
            settings.recordVideo && supported,
            { edit { it.copy(recordVideo = !it.recordVideo) } },
            modifier = Modifier.settingsAnchor("Record video to file"),
            enabled = supported,
        ) {
            AppText(
                "Record video to file",
                color = if (supported) tc().tx else tc().td,
                fontSize = 11.sp,
                maxLines = CHECK_LABEL_MAX_LINES,
                modifier = Modifier.weight(1f),
            )
        }
        if (!supported) NativeMediaUnsupportedHint(nativeMediaSupport)
    }
}

/** Why recording is unavailable on this system, for the greyed Record video control. */
internal fun nativeMediaUnsupportedText(nativeMediaSupport: NativeMediaSupport): String =
    nativeMediaSupport.reason ?: "Video recording isn't available on this system."

@Composable
private fun NativeMediaUnsupportedHint(nativeMediaSupport: NativeMediaSupport) {
    AppText(
        nativeMediaUnsupportedText(nativeMediaSupport),
        color = tc().td,
        fontSize = 10.sp,
        maxLines = CAPTURE_HINT_MAX_LINES,
    )
}

/** Windows/Linux opt-in for the D3D11 / VAAPI+EGL hardware in-app mirror (see
 *  `CaptureSettings.hardwareMirror`). Greyed out when Device display isn't the in-app mirror, which
 *  is the only thing it affects, or when this system can't load the bundled media libraries at all
 *  (old-glibc Linux, see NativeMediaSupport.kt). Not shown on macOS, whose native mirror is always on. */
@Composable
internal fun HardwareMirrorCheck(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    nativeMediaSupport: NativeMediaSupport = NativeMediaSupport(available = true),
) {
    val enabled = nativeMediaSupport.available && settings.effectiveMirrorMode == CaptureMirrorMode.EMBEDDED
    CheckRow(
        settings.hardwareMirror && enabled,
        { edit { it.copy(hardwareMirror = !it.hardwareMirror) } },
        modifier = Modifier.settingsAnchor("Hardware-accelerated mirror (experimental)"),
        enabled = enabled,
    ) {
        AppText(
            "Hardware-accelerated mirror (experimental)",
            color = if (enabled) tc().tx else tc().td,
            fontSize = 11.sp,
            maxLines = CHECK_LABEL_MAX_LINES,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Device audio goes into the recorded file and the scrcpy window; the in-app mirror is silent.
 *  Whenever this is on, the device's own speaker is muted for the duration unless
 *  [KeepDeviceAudioCheck] is also on and the device qualifies — see [DeviceAudioMutingNotice]. */
@Composable
internal fun CaptureAudioCheck(settings: CaptureSettings, edit: CaptureSettingsEdit) {
    CheckRow(settings.audio, { edit { it.copy(audio = !it.audio) } }, modifier = Modifier.settingsAnchor("Capture audio")) {
        AppText(
            "Capture audio", color = tc().tx, fontSize = 11.sp,
            maxLines = CHECK_LABEL_MAX_LINES, modifier = Modifier.weight(1f),
        )
    }
}

/** Dependent on [CaptureSettings.audio] — greyed out and inert while audio capture is off, since
 *  there is nothing to keep sound on the device FOR otherwise. Asks the embedded scrcpy server (or
 *  the external scrcpy window) for `audio_source=playback` + `audio_dup`, which only Android 13+
 *  accepts; a device below that still gets the plain "device muted" behavior plus a diagnostic —
 *  see [captureAudioPlan][com.indagium.capture.captureAudioPlan]. */
@Composable
internal fun KeepDeviceAudioCheck(settings: CaptureSettings, edit: CaptureSettingsEdit) {
    CheckRow(
        settings.keepDeviceAudio,
        { edit { it.copy(keepDeviceAudio = !it.keepDeviceAudio) } },
        modifier = Modifier.settingsAnchor("Keep sound on the device (Android 13+)"),
        enabled = settings.audio,
    ) {
        AppText(
            "Keep sound on the device (Android 13+)",
            color = if (settings.audio) tc().tx else tc().td,
            fontSize = 11.sp,
            maxLines = CHECK_LABEL_MAX_LINES,
            modifier = Modifier.weight(1f),
        )
    }
}

internal const val DEVICE_AUDIO_MUTING_TEXT = "While audio is captured the phone's speaker is muted (Android 11–12 always; Android 13+ " +
    "unless “Keep sound on the device” is on). Apps can block capture of their sound."

@Composable
internal fun DeviceAudioMutingNotice() {
    AppText(
        DEVICE_AUDIO_MUTING_TEXT,
        color = tc().td,
        fontSize = 10.sp,
        maxLines = CAPTURE_HINT_MAX_LINES,
    )
}

/** Off passes `-T 1` to logcat (start at the newest line, CaptureRecorder); on lets logcat dump
 * what the device's ring buffers already hold before streaming — see [EarlierDeviceLogsHint]. */
@Composable
internal fun IncludeEarlierDeviceLogsCheck(settings: CaptureSettings, edit: CaptureSettingsEdit) {
    CheckRow(
        settings.includeBufferedLogs,
        { edit { it.copy(includeBufferedLogs = !it.includeBufferedLogs) } },
        modifier = Modifier.settingsAnchor("Include earlier device logs"),
    ) {
        AppText(
            "Include earlier device logs", color = tc().tx, fontSize = 11.sp,
            maxLines = CHECK_LABEL_MAX_LINES, modifier = Modifier.weight(1f),
        )
    }
}

internal const val EARLIER_DEVICE_LOGS_TEXT = "Also copies what the device already holds from before Start " +
    "(often minutes to hours), not only new lines."

@Composable
internal fun EarlierDeviceLogsHint() {
    AppText(
        "Earlier device logs: ${EARLIER_DEVICE_LOGS_TEXT.replaceFirstChar { it.lowercase() }}",
        color = tc().td,
        fontSize = 10.sp,
        maxLines = CAPTURE_HINT_MAX_LINES,
    )
}

/** The device display a launch will really use: the stored choice, except an unavailable in-app mirror, which falls back to scrcpy or Off. */
internal fun effectiveDeviceDisplayMode(
    settings: CaptureSettings,
    nativeMediaSupport: NativeMediaSupport,
    scrcpyAvailable: Boolean,
): CaptureMirrorMode {
    val storedMode = settings.effectiveMirrorMode
    val embeddedUnsupported = !nativeMediaSupport.available && storedMode == CaptureMirrorMode.EMBEDDED
    return if (embeddedUnsupported) {
        if (scrcpyAvailable) CaptureMirrorMode.EXTERNAL else CaptureMirrorMode.DISABLED
    } else {
        storedMode
    }
}

/** What to tell the user when the stored in-app mirror cannot run on this system; null when nothing is overridden. */
internal fun deviceDisplayNote(
    settings: CaptureSettings,
    nativeMediaSupport: NativeMediaSupport,
    scrcpyAvailable: Boolean,
): String? {
    if (nativeMediaSupport.available || settings.effectiveMirrorMode != CaptureMirrorMode.EMBEDDED) return null
    return if (scrcpyAvailable) {
        "In-app mirror isn't available on this system; the scrcpy window is used instead."
    } else {
        "In-app mirror isn't available on this system, and scrcpy isn't installed; no device display is shown."
    }
}

/**
 * Keeps the same three segments regardless of [nativeMediaSupport] — clicking "In-app mirror"
 * still stores that preference (so it takes effect again on a newer system, or once the user
 * fixes their glibc) — but when this system can't actually run it, the *selected* segment shows
 * what a launch will really use instead (see [com.indagium.capture.adaptedToNativeMedia]): EXTERNAL
 * when a scrcpy is available, Off when it isn't. Showing EMBEDDED as selected while every capture
 * silently opened a scrcpy window instead would be a control that lies about its own state; this
 * is the simplest fix that doesn't restructure the three-segment control itself.
 */
@Composable
internal fun CaptureDeviceDisplayControl(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    nativeMediaSupport: NativeMediaSupport = NativeMediaSupport(available = true),
    scrcpyAvailable: Boolean = true,
) {
    val effectiveMode = effectiveDeviceDisplayMode(settings, nativeMediaSupport, scrcpyAvailable)
    val embeddedUnsupported = deviceDisplayNote(settings, nativeMediaSupport, scrcpyAvailable) != null
    AppText("Device display", color = tc().td, fontSize = 10.sp, modifier = Modifier.settingsAnchor("Device display"))
    SegmentedControl(
        options = listOf("In-app mirror", "scrcpy window", "Off"),
        selectedIndices = setOf(
            when (effectiveMode) {
                CaptureMirrorMode.EMBEDDED -> 0
                CaptureMirrorMode.EXTERNAL -> 1
                CaptureMirrorMode.DISABLED -> 2
            },
        ),
        onToggle = { index -> edit { it.withMirrorMode(CaptureMirrorMode.entries[index]) } },
        modifier = Modifier.fillMaxWidth(),
        fillWidth = true,
    )
    if (embeddedUnsupported) {
        AppText(
            deviceDisplayNote(settings, nativeMediaSupport, scrcpyAvailable).orEmpty(),
            color = tc().td,
            fontSize = 10.sp,
            maxLines = CAPTURE_HINT_MAX_LINES,
        )
    }
}

/**
 * Quality preset picker for the screen recording plus the size it implies. The preset is derived
 * from the three stored numbers ([videoPreset]), so when the user has typed values in Settings that
 * match no preset ("Custom") no segment is selected and the caption spells the numbers out.
 * [onReclaimFocus] gives keyboard focus back to the screen's root key handler after a click — see
 * CLAUDE.md's note on `Modifier.clickable` stealing focus.
 */
@Composable
internal fun CaptureVideoQualityControl(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    onReclaimFocus: () -> Unit = {},
) {
    val colors = tc()
    AppText("Video quality", color = colors.td, fontSize = 10.sp, modifier = Modifier.settingsAnchor("Video quality"))
    CaptureVideoQualitySegments(settings, edit, onReclaimFocus, Modifier.fillMaxWidth(), fillWidth = true)
    AppText(
        captureVideoQualityCaption(settings),
        color = colors.td,
        fontSize = 10.sp,
        maxLines = 1,
    )
    CaptureSizeEstimateLine(settings)
}

/** The preset segments of the video quality picker, shared by the launcher's panel and the Settings page row ([settingsStyle]: the Settings control). */
@Composable
internal fun CaptureVideoQualitySegments(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    onReclaimFocus: () -> Unit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
    settingsStyle: Boolean = false,
) {
    val preset = settings.videoPreset()
    val options = CaptureVideoPreset.entries.map { it.label }
    val selected = setOfNotNull(preset?.let { CaptureVideoPreset.entries.indexOf(it) })
    val onToggle = { index: Int ->
        edit { it.withVideoPreset(CaptureVideoPreset.entries[index]) }
        onReclaimFocus()
    }
    if (settingsStyle) {
        SettingsSegmented(options, selected, onToggle, modifier)
    } else {
        SegmentedControl(options = options, selectedIndices = selected, onToggle = onToggle, modifier = modifier, fillWidth = fillWidth)
    }
}

/** "1280 px · 30 fps · 8 Mbps" for a preset, or "Custom — ..." with the stored numbers when they match none. */
internal fun captureVideoQualityCaption(settings: CaptureSettings): String {
    val preset = settings.videoPreset()
    return if (preset != null) {
        "${preset.maxSize} px · ${preset.maxFps} fps · ${preset.bitrateMbps} Mbps"
    } else {
        "Custom — ${settings.maxSize} px · ${settings.maxFps} fps · ${settings.bitrateMbps} Mbps"
    }
}

/** One-line "≈ 11 MB/min (up to 23) · 30 min ≈ 340 MB" for the current bitrate and audio choice. */
@Composable
internal fun CaptureSizeEstimateLine(settings: CaptureSettings) {
    AppText(
        formatCaptureSizeEstimate(settings.captureSizeEstimate()),
        color = tc().ts,
        fontSize = 10.sp,
        maxLines = 2,
    )
}

/** Mode selector, the Custom picker (three buffers per row) and one line saying what the mode does. */
@Composable
internal fun CaptureBufferModeControl(settings: CaptureSettings, edit: CaptureSettingsEdit) {
    val colors = tc()
    AppText("Buffer mode", color = colors.td, fontSize = 10.sp, modifier = Modifier.settingsAnchor("Buffer mode"))
    CaptureBufferModeSegments(settings, edit, Modifier.fillMaxWidth(), fillWidth = true)
    AppText(
        captureBufferModeHint(settings),
        color = colors.td,
        fontSize = 10.sp,
        maxLines = CAPTURE_HINT_MAX_LINES,
    )
    if (settings.bufferMode == CaptureBufferMode.CUSTOM) CaptureCustomBufferPicker(settings, edit)
}

/**
 * The Default / All / Custom segments of the buffer mode picker, shared by the launcher's panel and the Settings page row
 * ([settingsStyle]: the Settings control).
 */
@Composable
internal fun CaptureBufferModeSegments(
    settings: CaptureSettings,
    edit: CaptureSettingsEdit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
    settingsStyle: Boolean = false,
) {
    val options = listOf("Default", "All", "Custom")
    val selected = setOf(CaptureBufferMode.entries.indexOf(settings.bufferMode))
    val onToggle = { index: Int -> edit { it.copy(bufferMode = CaptureBufferMode.entries[index]) } }
    if (settingsStyle) {
        SettingsSegmented(options, selected, onToggle, modifier)
    } else {
        SegmentedControl(options = options, selectedIndices = selected, onToggle = onToggle, modifier = modifier, fillWidth = fillWidth)
    }
}

/** One line saying what the current buffer mode captures. */
internal fun captureBufferModeHint(settings: CaptureSettings): String = when (settings.bufferMode) {
    CaptureBufferMode.DEFAULT -> "Uses adb's own default buffers (no -b flag)."
    CaptureBufferMode.ALL -> "Captures every buffer the device exposes (-b all)."
    CaptureBufferMode.CUSTOM -> "Captures only the buffers ticked below."
}

/** Buffers picked here always apply in Custom mode — `logcatBufferArgs()` ignores
 * `includeBufferedLogs` — hence "Buffers to capture" rather than tying them to that toggle. */
@Composable
private fun CaptureCustomBufferPicker(settings: CaptureSettings, edit: CaptureSettingsEdit) {
    AppText("Buffers to capture", color = tc().td, fontSize = 10.sp, modifier = Modifier.settingsAnchor("Buffers to capture"))
    CaptureBufferChecks(settings, edit)
}

/**
 * The buffer checkboxes (three per row) and the "choose at least one" error; the picker without its label. [settingsStyle] draws the
 * Settings checkbox, flush with the text edge of its row, instead of the launcher's inset [CheckRow].
 */
@Composable
internal fun CaptureBufferChecks(settings: CaptureSettings, edit: CaptureSettingsEdit, settingsStyle: Boolean = false) {
    if (settingsStyle) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CAPTURE_BUFFER_NAMES.chunked(CAPTURE_BUFFER_GRID_COLUMNS).forEach { rowNames ->
                Row(Modifier.fillMaxWidth()) {
                    rowNames.forEach { name ->
                        SettingsCheckbox(
                            checked = name in settings.buffers,
                            label = name,
                            onChange = { edit { it.copy(buffers = toggleCaptureBuffer(it.buffers, name)) } },
                            modifier = Modifier.weight(1f),
                            testTag = "capture-buffer-$name",
                        )
                    }
                }
            }
            if (settings.buffers.isEmpty()) {
                AppText("Choose at least one buffer for Custom mode.", color = DANGER_RED, fontSize = 11.sp)
            }
        }
        return
    }
    CAPTURE_BUFFER_NAMES.chunked(CAPTURE_BUFFER_GRID_COLUMNS).forEach { rowNames ->
        Row(Modifier.fillMaxWidth()) {
            rowNames.forEach { name ->
                Box(Modifier.weight(1f)) {
                    CheckRow(name in settings.buffers, { edit { it.copy(buffers = toggleCaptureBuffer(it.buffers, name)) } }) {
                        AppText(name, color = tc().tx, fontSize = 11.sp)
                    }
                }
            }
        }
    }
    if (settings.buffers.isEmpty()) {
        AppText("Choose at least one buffer for Custom mode.", color = DANGER_RED, fontSize = 10.sp)
    }
}
