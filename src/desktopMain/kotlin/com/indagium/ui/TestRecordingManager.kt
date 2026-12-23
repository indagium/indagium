package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.ai.acceptsImagesUpFront
import com.indagium.ai.normalizeAiProviderProfiles
import com.indagium.capture.CaptureDevice
import com.indagium.capture.CaptureMirrorMode
import com.indagium.capture.readScreencapPng
import com.indagium.capture.withMirrorMode
import com.indagium.testing.authoring.AdbDeviceInputEnvironment
import com.indagium.testing.authoring.DeviceInputPreflight
import com.indagium.testing.authoring.DeviceInputRecorder
import com.indagium.testing.authoring.GETEVENT_STREAM_COMMAND
import com.indagium.testing.authoring.RecordedVideoTimeline
import com.indagium.testing.authoring.RecordingAdb
import com.indagium.testing.authoring.RecordingEnvironmentWatcher
import com.indagium.testing.authoring.RecordingScreenProbe
import com.indagium.testing.authoring.TestStepRecordingSession
import com.indagium.testing.authoring.preflightDeviceInput
import com.indagium.testing.model.TestStep
import com.indagium.testing.model.recordingRefs
import com.indagium.testing.store.StoreResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.add
import java.util.concurrent.atomic.AtomicReference

/** Upper bound for the adb screencap PNG a recorded test step may read when the mirror carries no pixels. */
private const val RECORDING_SCREENCAP_MAX_BYTES = 24 * 1024 * 1024

private const val AUTHORING_MIRROR_WAIT_MS = 30_000L
private const val AUTHORING_MIRROR_POLL_MS = 50L

/**
 * Recording test steps from a device: the one recording session and its target, preparing the device, and the review, apply,
 * rewrite and stored-evidence operations on a recording.
 *
 * Locks: testStepRecordingLock guards the session, its target and the applying/rewriting sets. It is taken inside
 * [AppState.stateLock] when a recording is registered (the lane claim must see it), never the other way round.
 */
internal class TestRecordingManager(private val appState: AppState) {
    internal var testStepRecordingSession by mutableStateOf<TestStepRecordingSession?>(null)
        private set

    internal var testStepRecordingTarget by mutableStateOf<Pair<String, String>?>(null)
        private set

    private val testStepRecordingLock = Any()

    private val recordingApplications = mutableSetOf<String>()

    private val recordingRewrites = mutableSetOf<String>()

    private val testStepRecordingApplyService by lazy {
        com.indagium.testing.authoring.TestStepRecordingApplyService(
            preflight = ::recordingTargetPreflight,
            importImage = appState.testLibraryManager::importTestGoldenImage,
            resolveImage = appState.testLibraryManager::testGoldenImageFile,
            insertSteps = appState.testLibraryManager::createTestSteps,
            insertStepsWithUsage = { caseId, steps, index, usage -> appState.testLibraryManager.createTestSteps(caseId, steps, index, usage) },
            replaceStepsWithUsage = { caseId, replacedIds, steps, usage, baseline ->
                appState.testLibraryManager.testStoreOp { replaceSteps(caseId, replacedIds, steps, usage, baseline) }
            },
        )
    }

    /** Saves, reads and deletes the evidence of applied recordings in the Test suites folder ("Keep recording evidence with recorded cases"). */
    internal val recordingEvidenceService by lazy {
        com.indagium.testing.authoring.RecordingEvidenceService(
            files = { appState.testLibraryManager.testLibraryStore.evidence },
            clearRefs = { ids -> appState.testLibraryManager.testStoreOp { clearRecordingRefs(ids) } },
            unlinkSteps = { ids -> appState.testLibraryManager.testStoreOp { clearRecordingRefsOfSteps(ids) } },
        )
    }

    internal val testRecordingRewriteService by lazy {
        com.indagium.testing.authoring.RecordingRewriteService(
            library = { appState.testLibraryManager.testLibrary },
            preflight = ::recordingTargetPreflight,
            generate = { request -> appState.generateRecordingRewrite(request) },
            acceptsImagesUpFront = { profileId ->
                normalizeAiProviderProfiles(appState.settings.aiProviderProfiles).firstOrNull { it.id == profileId }?.kind?.acceptsImagesUpFront() ?: true
            },
        )
    }

    internal fun liveEmbeddedMirrorSerials(): List<String> = synchronized(appState.stateLock) {
        appState.embeddedMirrorsByTab.values.mapNotNull { handle ->
            handle.snapshot.value.deviceSerial?.takeIf { handle.snapshot.value.state == com.indagium.capture.mirror.EmbeddedMirrorState.LIVE }
        }.distinct()
    }

    /**
     * Starts a recording of [serial] for the case. Input comes from the Indagium mirror when one is live and from the device itself
     * (adb getevent) when [input] is ready; at least one of the two is needed. Without a live mirror the recording has no video
     * timeline and reads its screens over adb. [startupWarnings] are put on the recording. Blocking (spawns adb): not for the UI thread.
     */
    @Suppress("ReturnCount") // Preconditions return typed messages before a mirror observer or recording session is created.
    internal fun startTestStepRecording(
        serial: String,
        suiteId: String,
        caseId: String,
        input: DeviceInputPreflight? = null,
        startupWarnings: List<String> = emptyList(),
    ): StoreResult<TestStepRecordingSession> {
        appState.laneCaptureOnDevice(serial)?.let { lane -> return StoreResult.Invalid(appState.laneHoldsDeviceMessage(serial, lane)) }
        validateTestStepRecordingTarget(suiteId, caseId)?.let { return it }
        val mirror = synchronized(appState.stateLock) {
            appState.embeddedMirrorsByTab.values.firstOrNull { handle ->
                handle.snapshot.value.deviceSerial == serial && handle.snapshot.value.state == com.indagium.capture.mirror.EmbeddedMirrorState.LIVE
            }
        }
        val deviceInput = input as? DeviceInputPreflight.Ready
        if (mirror == null && deviceInput == null) {
            val reason = (input as? DeviceInputPreflight.Unavailable)?.reason ?: "Device input was not checked."
            return StoreResult.Invalid(
                "Nothing can be recorded from this device: the Indagium mirror is not connected and the device's own input cannot be " +
                    "observed over adb ($reason) Open and connect the mirror for this device, then try again.",
            )
        }
        // GPU mirror paths publish no CPU pixels with an input, so the session falls back to adb on its own image worker.
        val recordingTools = appState.captureToolsProvider(appState.settings.captureSettings)
        val screencap = { recordingTools.readScreencapPng(serial, RECORDING_SCREENCAP_MAX_BYTES) }
        val recordingAdb = RecordingAdb { arguments, timeout, limit -> recordingTools.runAdb(serial, arguments, timeout, limit) }
        // The probe reads the UI hierarchy, top activity and an image over adb on the session's own worker; it never touches the mirror.
        val probe = RecordingScreenProbe(adb = recordingAdb, screencap = screencap)
        val recorder = AtomicReference<DeviceInputRecorder?>(null)
        val session = TestStepRecordingSession(
            serial,
            screencap = screencap,
            screenProbeWithScreenshot = { onScreenshot ->
                // Each probe also tells the device recorder the display rotation, so touches stay converted correctly.
                probe.read(onScreenshot).also { state -> state?.rotation?.let { recorder.get()?.updateRotation(it) } }
            },
            videoTimeline = if (mirror != null) RecordedVideoTimeline() else null,
        )
        registerTestStepRecording(session, suiteId, caseId).let { if (it !is StoreResult.Ok) return it }
        startupWarnings.forEach(session::addWarning)
        session.attach(MirrorInputObservers.observe(serial) { observed -> session.accept(observed.command, observed.frame) })
        if (mirror != null) session.attachVideoSubscription(mirror.observeVideoPackets(requireNotNull(session.videoTimeline)::offer))
        if (deviceInput != null) {
            val started = DeviceInputRecorder(
                plan = deviceInput,
                startStream = { recordingTools.startAdb(serial, GETEVENT_STREAM_COMMAND) },
                environment = AdbDeviceInputEnvironment(recordingAdb),
                sink = session.deviceInputSink,
            )
            recorder.set(started)
            session.attachDeviceInput(started)
            started.start()
        }
        // Whatever the input source, the device's surroundings (USB, Bluetooth, power, screen) are watched for changes no input explains.
        val environment = RecordingEnvironmentWatcher(recordingAdb, session.environmentSink)
        session.attachEnvironmentWatcher(environment)
        environment.start()
        return StoreResult.Ok(session)
    }

    private fun validateTestStepRecordingTarget(suiteId: String, caseId: String): StoreResult<Nothing>? {
        val library = appState.testLibraryManager.testLibraryStore.library.value
        val suite = library.suite(suiteId) ?: return StoreResult.NotFound("suite", suiteId)
        if (suite.cases.none { it.id == caseId }) return StoreResult.NotFound("case", caseId)
        when {
            library.readOnly -> return StoreResult.Invalid(LIBRARY_READ_ONLY_MESSAGE)
            suite.readOnly -> return StoreResult.Invalid(SUITE_READ_ONLY_MESSAGE)
        }
        return when (val decision = com.indagium.testing.limits.decide(
            library,
            com.indagium.testing.limits.LimitOperation.EditCase(suiteId, caseId),
            appState.editionService.limits(),
        )) {
            is com.indagium.testing.limits.LimitDecision.Refused -> StoreResult.LimitReached(decision)
            else -> null
        }
    }

    /** ADB device discovery for recording authoring; call from a background coroutine. */
    internal fun discoverTestStepRecordingDevices(): List<CaptureDevice> =
        testStepRecordingDeviceDiscovery().filter { it.available }

    /**
     * Opens or reuses a capture for the chosen device, then awaits its embedded mirror without changing the Tests surface. Starting
     * adb/scrcpy can take several seconds, so callers invoke this from the workspace coroutine rather than the Compose event thread.
     */
    internal suspend fun prepareTestStepRecording(
        serial: String,
        suiteId: String,
        caseId: String,
    ): StoreResult<TestStepRecordingSession> {
        recordingPreparationProblem(serial, suiteId, caseId)?.let { return it }
        val deviceResult = discoverAuthoringDevice(serial)
        deviceResult.failureOrNull()?.let { return it }
        val device = (deviceResult as StoreResult.Ok).value
        val captureResult = chooseAuthoringCapture(serial, device)
        captureResult.failureOrNull()?.let { return it }
        val (tabId, _) = (captureResult as StoreResult.Ok).value
        // The mirror is optional: without it the recording still observes the device's own input and has no video timeline.
        val mirrorProblem = awaitAuthoringMirror(tabId, serial)
        currentCoroutineContext().ensureActive()
        if (mirrorProblem == null) appState.detachEmbeddedMirror(tabId)
        val input = withContext(Dispatchers.IO) { preflightTestStepRecordingInput(serial) }
        currentCoroutineContext().ensureActive()
        val warnings = buildList {
            mirrorProblem?.let {
                add("${it.trimEnd('.')}. Recording continues without the mirror: no video timeline, and screens are read with adb screenshots.")
            }
            (input as? DeviceInputPreflight.Unavailable)?.let {
                add("${it.reason} Only input sent through the Indagium mirror is recorded; taps on the device itself are not.")
            }
        }
        return withContext(Dispatchers.IO) { startTestStepRecording(serial, suiteId, caseId, input, warnings) }
    }

    /** Looks at what input the device can report over adb (see [preflightDeviceInput]); blocking, so call it off the UI thread. */
    private fun preflightTestStepRecordingInput(serial: String): DeviceInputPreflight {
        val tools = appState.captureToolsProvider(appState.settings.captureSettings)
        return preflightDeviceInput { arguments, timeout, limit -> tools.runAdb(serial, arguments, timeout, limit) }
    }

    private fun recordingPreparationProblem(
        serial: String,
        suiteId: String,
        caseId: String,
    ): StoreResult<Nothing>? {
        appState.laneCaptureOnDevice(serial)?.let { lane -> return StoreResult.Invalid(appState.laneHoldsDeviceMessage(serial, lane)) }
        if (testStepRecordingSession != null) return StoreResult.Invalid("Stop or review the current recording before starting another.")
        return validateTestStepRecordingTarget(suiteId, caseId)
    }

    @Suppress("TooGenericExceptionCaught") // ADB discovery can fail through process, authorization, or native-tool wrappers.
    private suspend fun discoverAuthoringDevice(serial: String): StoreResult<CaptureDevice> {
        val devices = try {
            withContext(Dispatchers.IO) { discoverTestStepRecordingDevices() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val detail = failure.message ?: failure::class.simpleName
            return StoreResult.Invalid("Could not discover Android devices: $detail")
        }
        val device = devices.firstOrNull { it.serial == serial }
        return device?.let { StoreResult.Ok(it) } ?: StoreResult.Invalid("Android device $serial is not connected or authorized.")
    }

    private fun chooseAuthoringCapture(
        serial: String,
        device: CaptureDevice,
    ): StoreResult<Pair<String, TabCaptureController>> {
        val liveTabId = appState.liveCaptureTabId
        val liveController = liveTabId?.let(appState::captureControllerFor)
        val currentSerial = liveController?.selectedSession?.value?.device?.serial
        if (liveTabId != null && currentSerial != null && currentSerial != serial) {
            return StoreResult.Invalid("A capture is already live on $currentSerial. Stop it or select that device to record steps.")
        }
        if (liveTabId != null && currentSerial == null) {
            return StoreResult.Invalid("The live capture is still starting; try again shortly.")
        }
        val tabId = liveTabId ?: appState.startCaptureTab(
            device,
            settingsOverride = { it.withMirrorMode(CaptureMirrorMode.EMBEDDED) },
            takeFocus = false,
        ) ?: return StoreResult.Invalid(appState.captureService.error ?: "The capture could not start.")
        val controller = appState.captureControllerFor(tabId) ?: return StoreResult.Invalid("The capture is no longer available. Try again.")
        val sourceSession = controller.selectedSession.value
        if (sourceSession != null && sourceSession.device.serial != serial) {
            return StoreResult.Invalid("The live capture belongs to ${sourceSession.device.serial}, not $serial.")
        }
        return StoreResult.Ok(tabId to controller)
    }

    private suspend fun awaitAuthoringMirror(tabId: String, serial: String): String? {
        val controller = appState.captureControllerFor(tabId) ?: return "The capture is no longer available. Try again."
        val session = appState.awaitCaptureSession(controller)
            ?: return "The capture did not become ready in time. Check capture status and try again."
        if (session.device.serial != serial) return "The live capture belongs to ${session.device.serial}, not $serial."
        appState.ensureEmbeddedMirror(tabId, autoStart = true)
        val mirrorReady = withTimeoutOrNull(AUTHORING_MIRROR_WAIT_MS) {
            while (true) {
                when (appState.embeddedMirrorFor(tabId)?.snapshot?.value?.state) {
                    com.indagium.capture.mirror.EmbeddedMirrorState.LIVE -> return@withTimeoutOrNull true
                    com.indagium.capture.mirror.EmbeddedMirrorState.FAILED -> return@withTimeoutOrNull false
                    else -> if (appState.embeddedMirrorSetupError(tabId) != null) return@withTimeoutOrNull false
                }
                delay(AUTHORING_MIRROR_POLL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } ?: false
        if (mirrorReady) return null
        val reason = appState.embeddedMirrorSetupError(tabId)
            ?: appState.embeddedMirrorFor(tabId)?.snapshot?.value?.error
            ?: "the connection timed out"
        return "Could not connect the embedded mirror for recording: $reason"
    }

    private fun <T> StoreResult<T>.failureOrNull(): StoreResult<Nothing>? = when (this) {
        is StoreResult.Ok -> null
        is StoreResult.Invalid -> this
        is StoreResult.LimitReached -> this
        is StoreResult.NotFound -> this
    }

    /** Makes [session] the app's one recording, for the case [caseId] of [suiteId]; refused while another recording exists. */
    internal fun registerTestStepRecording(
        session: TestStepRecordingSession,
        suiteId: String,
        caseId: String,
        deviceBound: Boolean = true,
    ): StoreResult<TestStepRecordingSession> =
        synchronized(appState.stateLock) {
            // A reopened recording has no device behind it, so a test lane holding the device it was recorded on is no obstacle.
            val lane = appState.laneCaptureSerials[session.deviceSerial].takeIf { deviceBound }
            if (lane != null) {
                StoreResult.Invalid(appState.laneHoldsDeviceMessage(session.deviceSerial, lane))
            } else {
                synchronized(testStepRecordingLock) {
                    if (testStepRecordingSession != null) {
                        StoreResult.Invalid("A recording session already exists. Review or discard it before starting another.")
                    } else {
                        testStepRecordingSession = session
                        testStepRecordingTarget = suiteId to caseId
                        StoreResult.Ok(session)
                    }
                }
            }
        }.also { if (it !is StoreResult.Ok) session.close() }

    internal fun stopTestStepRecording(): TestStepRecordingSession? {
        testStepRecordingSession?.stop()
        return testStepRecordingSession
    }

    internal fun testStepRecordingSnapshot(sessionId: String): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId } ?: return StoreResult.Invalid("That recording session is no longer available.")
        return StoreResult.Ok(session.snapshot.value)
    }

    internal fun testStepRecordingPreview(
        sessionId: String,
        rowId: String,
    ): StoreResult<com.indagium.testing.authoring.RecordingPreviewEvidence> {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId }
            ?: return StoreResult.Invalid("That recording session is no longer available.")
        return StoreResult.Ok(session.previewEvidenceFor(rowId))
    }

    internal fun testStepRecordingGestureHints(
        sessionId: String,
        rowId: String,
    ): StoreResult<List<com.indagium.testing.model.RecordedGestureHint>> {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId }
            ?: return StoreResult.Invalid("That recording session is no longer available.")
        return StoreResult.Ok(session.gestureHintsForPreview(rowId))
    }

    internal fun testStepRecordingTappedElement(
        sessionId: String,
        rowId: String,
    ): StoreResult<com.indagium.testing.authoring.TappedElement?> {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId }
            ?: return StoreResult.Invalid("That recording session is no longer available.")
        return StoreResult.Ok(session.tappedElementForPreview(rowId))
    }

    internal suspend fun stopTestStepRecordingAndDrain(sessionId: String): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId } ?: return StoreResult.Invalid("That recording session is no longer active.")
        return StoreResult.Ok(session.stopAndDrain())
    }

    internal fun updateReviewedTestRecording(
        sessionId: String,
        edited: List<Pair<String, String>>,
        expectedScreenshotIds: Set<String> = emptySet(),
        expectedRowIds: List<String>? = null,
        optionalOverrides: Map<String, Pair<Boolean, String?>> = emptyMap(),
        performerEdits: Map<String, com.indagium.testing.authoring.RecordedPerformerEdit> = emptyMap(),
    ): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> {
        val session = synchronized(testStepRecordingLock) {
            testStepRecordingSession?.takeIf { it.id == sessionId }
                ?: return StoreResult.Invalid("That recording session is no longer active.")
        }
        val selections = expectedScreenshotIds.associateWith { id ->
            session.expectedScreenshotSelectionFor(id)
                ?: return StoreResult.Invalid("Only an eligible settled after image can be selected as an expected screenshot.")
        }
        return synchronized(testStepRecordingLock) {
            if (testStepRecordingSession !== session) return@synchronized StoreResult.Invalid("That recording session is no longer active.")
            if (sessionId in recordingApplications) {
                return@synchronized StoreResult.Invalid("This recording is already being applied; its reviewed rows are frozen.")
            }
            if (sessionId in recordingRewrites) {
                return@synchronized StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
            }
            if (!session.updateReviewedSteps(
                    edited, expectedScreenshotIds, expectedRowIds, optionalOverrides,
                    allowReorder = true, performerEdits, expectedScreenshotSelections = selections,
                )
            ) {
                return@synchronized StoreResult.Invalid(
                    "The recording must be stopped and the edited rows and eligible after-image choices must match its current draft; " +
                        "row ids may be sent in any order but must name every current row once.",
                )
            }
            StoreResult.Ok(session.snapshot.value)
        }
    }

    internal fun removeTestRecordingRows(sessionId: String, rowIds: Set<String>): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> =
        synchronized(testStepRecordingLock) {
            val session = testStepRecordingSession?.takeIf { it.id == sessionId }
                ?: return@synchronized StoreResult.Invalid("That recording session is no longer active.")
            when {
                sessionId in recordingApplications -> StoreResult.Invalid("This recording is already being applied; its reviewed rows are frozen.")
                sessionId in recordingRewrites -> StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
                session.snapshot.value.active -> StoreResult.Invalid("Stop the recording before removing reviewed steps.")
                session.snapshot.value.pendingSnapshots > 0 -> StoreResult.Invalid(
                    "Wait for captured screen snapshots to finish before removing reviewed steps.",
                )
                !session.removeReviewedRows(rowIds) -> StoreResult.Invalid("Select one or more rows from the current stopped preview to remove.")
                else -> StoreResult.Ok(session.snapshot.value)
            }
        }

    /** Moves one reviewed row to [toIndex] (clamped); refused while recording, applying or rewriting. Evidence travels with the row. */
    internal fun moveTestRecordingRow(
        sessionId: String,
        rowId: String,
        toIndex: Int,
    ): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> = synchronized(testStepRecordingLock) {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId }
            ?: return@synchronized StoreResult.Invalid("That recording session is no longer active.")
        when {
            sessionId in recordingApplications -> StoreResult.Invalid("This recording is already being applied; its reviewed rows are frozen.")
            sessionId in recordingRewrites -> StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
            session.snapshot.value.active -> StoreResult.Invalid("Stop the recording before moving reviewed steps.")
            session.snapshot.value.pendingSnapshots > 0 -> StoreResult.Invalid("Wait for captured screen snapshots to finish before moving reviewed steps.")
            !session.moveReviewedRow(rowId, toIndex) -> StoreResult.Invalid("Select a row from the current stopped preview to move.")
            else -> StoreResult.Ok(session.snapshot.value)
        }
    }

    /** Inserts an author-added [row] before position [index] (0..size) of the review; same refusals as [moveTestRecordingRow]. */
    internal fun insertTestRecordingRow(
        sessionId: String,
        index: Int,
        row: com.indagium.testing.authoring.RecordedTestStep,
    ): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> = synchronized(testStepRecordingLock) {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId }
            ?: return@synchronized StoreResult.Invalid("That recording session is no longer active.")
        when {
            sessionId in recordingApplications -> StoreResult.Invalid("This recording is already being applied; its reviewed rows are frozen.")
            sessionId in recordingRewrites -> StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
            session.snapshot.value.active -> StoreResult.Invalid("Stop the recording before adding reviewed steps.")
            session.snapshot.value.pendingSnapshots > 0 -> StoreResult.Invalid("Wait for captured screen snapshots to finish before adding reviewed steps.")
            !session.insertReviewedRow(index, row) ->
                StoreResult.Invalid(
                    "The step could not be added: use an index from 0 to the number of steps and a valid optional condition " +
                        "(a review holds at most 100 steps).",
                )
            else -> StoreResult.Ok(session.snapshot.value)
        }
    }

    internal fun restoreRemovedTestRecordingInputs(sessionId: String): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> =
        synchronized(testStepRecordingLock) {
            val session = testStepRecordingSession?.takeIf { it.id == sessionId }
                ?: return@synchronized StoreResult.Invalid("That recording session is no longer active.")
            when {
                sessionId in recordingApplications -> StoreResult.Invalid("This recording is already being applied; its reviewed rows are frozen.")
                sessionId in recordingRewrites -> StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
                session.snapshot.value.active -> StoreResult.Invalid("Stop the recording before restoring removed inputs.")
                session.snapshot.value.pendingSnapshots > 0 -> StoreResult.Invalid(
                    "Wait for captured screen snapshots to finish before restoring removed inputs.",
                )
                !session.restoreExcludedInputs() -> StoreResult.Invalid("This recording has no removed inputs to restore.")
                else -> StoreResult.Ok(session.snapshot.value)
            }
        }

    /**
     * Applies a stopped recording to its case. A recording reopened from stored evidence replaces the steps it made before, in place;
     * when those steps were deleted or moved ([com.indagium.testing.authoring.planReplacement] cannot tell which to replace) it is
     * refused with the reason, and [insertAsNew] adds the steps as new ones at [index] instead. With "Keep recording evidence with
     * recorded cases" on, a recording made just now also saves its evidence; a reopened one always updates what it stored.
     */
    @Suppress("ReturnCount") // Each refusal returns its own message before the recording is touched.
    internal suspend fun applyTestStepRecording(
        sessionId: String,
        edited: List<Pair<String, String>>,
        index: Int? = null,
        expectedScreenshotIds: Set<String> = emptySet(),
        expectedRowIds: List<String>? = null,
        optionalOverrides: Map<String, Pair<Boolean, String?>> = emptyMap(),
        insertAsNew: Boolean = false,
        asReplay: Boolean = false,
        replayRowIds: Set<String> = emptySet(),
    ): StoreResult<List<TestStep>> {
        val (session, target) = synchronized(testStepRecordingLock) {
            val active = testStepRecordingSession?.takeIf { it.id == sessionId } ?: return StoreResult.Invalid("That recording session is no longer active.")
            if (sessionId in recordingApplications) return StoreResult.Invalid("This recording is already being applied.")
            if (sessionId in recordingRewrites) return StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
            val selectedTarget = testStepRecordingTarget?.takeIf { it.first.isNotBlank() && it.second.isNotBlank() }
                ?: return StoreResult.Invalid("The recording target is no longer available.")
            recordingApplications += sessionId
            active to selectedTarget
        }
        val result = try {
            val options = when (val prepared = recordingApplyOptions(session, target, insertAsNew)) {
                is StoreResult.Ok -> prepared.value.withReplay(asReplay).withReplayRows(replayRowIds)
                is StoreResult.Invalid -> return prepared
                is StoreResult.NotFound -> return prepared
                is StoreResult.LimitReached -> return prepared
            }
            val selections = expectedScreenshotIds.associateWith { rowId ->
                session.expectedScreenshotSelectionFor(rowId)
                    ?: return StoreResult.Invalid("Only an eligible settled after image can be selected as an expected screenshot.")
            }
            if (!session.updateReviewedSteps(edited, expectedScreenshotIds, expectedRowIds, optionalOverrides,
                    expectedScreenshotSelections = selections)) {
                return StoreResult.Invalid("Stop recording and send one edited action/result pair and eligible after-image choices in the original row order.")
            }
            session.stopAndDrain()
            testStepRecordingApplyService.apply(session, target.first, target.second, index, options)
        } finally {
            synchronized(testStepRecordingLock) { recordingApplications.remove(sessionId) }
        }
        if (result is StoreResult.Ok) clearTestStepRecording(sessionId)
        return result
    }

    /** What applying [session] does about its evidence and, for a reopened recording, about the steps it made before. */
    private fun recordingApplyOptions(
        session: TestStepRecordingSession,
        target: Pair<String, String>,
        insertAsNew: Boolean,
    ): StoreResult<com.indagium.testing.authoring.RecordingApplyOptions> {
        val reopened = session.reopened
        if (reopened == null) {
            val keep = appState.settings.testing.keepRecordingEvidence
            val options = if (keep) recordingEvidenceService.optionsForNewRecording(session, target.first, target.second)
            else com.indagium.testing.authoring.RecordingApplyOptions()
            return StoreResult.Ok(options)
        }
        val case = appState.testLibraryManager.testLibrary.findCase(target.second)?.case ?: return StoreResult.NotFound("case", target.second)
        val plan = com.indagium.testing.authoring.planReplacement(case, reopened.producedStepIds)
        val options = when {
            plan is com.indagium.testing.authoring.ReplacementPlan.Replace && !insertAsNew ->
                recordingEvidenceService.optionsForReopened(session, reopened, target.first, plan.stepIds, plan.stepIds)
            plan is com.indagium.testing.authoring.ReplacementPlan.Ambiguous && !insertAsNew ->
                return StoreResult.Invalid("${plan.reason} Choose \"Insert as new steps\" to add them as new steps instead; the old ones stay.")
            else -> recordingEvidenceService.optionsForReopened(
                session, reopened, target.first, null, reopened.producedStepIds.filter { id -> case.steps.any { it.id == id } },
            )
        }
        return StoreResult.Ok(options)
    }

    /**
     * How applying the reopened recording [sessionId] would change the case: which steps it replaces, or why it cannot tell. Null for a
     * recording made just now. Cheap and lock-free enough for the review panel to ask on every change of the case.
     */
    internal fun reopenedReplacementPlan(sessionId: String): com.indagium.testing.authoring.ReplacementPlan? {
        val session = testStepRecordingSession?.takeIf { it.id == sessionId } ?: return null
        val reopened = session.reopened ?: return null
        val case = testStepRecordingTarget?.second?.let { appState.testLibraryManager.testLibrary.findCase(it)?.case }
            ?: return com.indagium.testing.authoring.ReplacementPlan.Ambiguous("The case this recording belongs to is no longer available.")
        return com.indagium.testing.authoring.planReplacement(case, reopened.producedStepIds)
    }

    /** The stored recordings of [caseId] whose evidence is on disk (blocking: a file check per recording; not for the UI thread). */
    internal fun storedRecordingIds(caseId: String): List<String> {
        val location = appState.testLibraryManager.testLibrary.findCase(caseId) ?: return emptyList()
        return location.case.recordingRefs().filter { recordingEvidenceService.exists(location.suite.id, it) }
    }

    /** The stored before / after screenshots of [stepId] in recording [recordingId] of [suiteId] (blocking disk read; not for the UI thread). */
    internal fun recordedStepScreens(suiteId: String, recordingId: String, stepId: String): com.indagium.testing.authoring.RecordedStepScreens? =
        recordingEvidenceService.stepScreens(suiteId, recordingId, stepId)

    /**
     * Reopens the stored recording [recordingId] of [caseId] (the only one when null) as a stopped recording in the review panel; no
     * device is needed or touched. Refused while another recording exists, for a case that is read-only or locked, and when the files
     * cannot be read. Blocking disk reads run on the IO dispatcher.
     */
    @Suppress("ReturnCount") // Preconditions return typed messages before any file is read.
    internal suspend fun reopenTestStepRecording(caseId: String, recordingId: String? = null): StoreResult<TestStepRecordingSession> {
        val location = appState.testLibraryManager.testLibrary.findCase(caseId) ?: return StoreResult.NotFound("case", caseId)
        val suiteId = location.suite.id
        if (testStepRecordingSession != null) return StoreResult.Invalid("Stop or review the current recording before reopening another.")
        validateTestStepRecordingTarget(suiteId, caseId)?.let { return it }
        val stored = withContext(Dispatchers.IO) { storedRecordingIds(caseId) }
        val chosen = when {
            recordingId != null -> recordingId
            stored.size == 1 -> stored.single()
            stored.isEmpty() -> return StoreResult.Invalid(
                "This case has no stored recording evidence. Turn on \"Keep recording evidence with recorded cases\" (Settings > Test runs) " +
                    "before applying a recording.",
            )
            else -> return StoreResult.Invalid("This case has ${stored.size} stored recordings; choose one of: ${stored.joinToString(", ")}.")
        }
        val loaded = withContext(Dispatchers.IO) { recordingEvidenceService.load(suiteId, chosen) }
        val recording = when (loaded) {
            is StoreResult.Ok -> loaded.value
            is StoreResult.NotFound -> return StoreResult.NotFound("stored recording", chosen)
            is StoreResult.Invalid -> return loaded
            is StoreResult.LimitReached -> return loaded
        }
        if (recording.recording.caseId != caseId) return StoreResult.Invalid("Stored recording '$chosen' belongs to a different case.")
        val baseline = location.case.steps.filter { it.id in recording.recording.stepIds }
        val session = withContext(Dispatchers.IO) { com.indagium.testing.authoring.restoreRecordingSession(recording, baseline) }
        return registerTestStepRecording(session, suiteId, caseId, deviceBound = false)
    }

    /** How many recordings are stored in the Test suites folder and how much disk they use (blocking; IO thread). */
    internal fun storedRecordingUsage(): com.indagium.testing.store.RecordingEvidenceUsage = recordingEvidenceService.usage()

    /**
     * Deletes every stored recording of the Test suites folder and the links of the steps to them ("Delete stored recording evidence").
     * Refused while a recording is open in the review panel, because a reopened one still reads its video from those files.
     */
    internal fun deleteStoredRecordingEvidence(): StoreResult<com.indagium.testing.store.RecordingEvidenceUsage> {
        if (testStepRecordingSession != null) return StoreResult.Invalid("Finish or discard the open recording first.")
        return StoreResult.Ok(recordingEvidenceService.deleteAll())
    }

    internal fun isTestStepRecordingApplying(sessionId: String): Boolean = synchronized(testStepRecordingLock) {
        sessionId in recordingApplications
    }

    internal fun isTestStepRecordingRewriting(sessionId: String): Boolean = synchronized(testStepRecordingLock) {
        sessionId in recordingRewrites
    }

    /**
     * Rewrites a stopped recording into readable steps through an AI profile. Refused while the recording is being applied or
     * rewritten; the AI call itself runs with no lock held, and an apply or edit that arrives meanwhile is refused instead. After an
     * earlier rewrite, [scope] says whether the steps nobody flagged are kept as they are (needs review; the default) or rewritten too.
     */
    internal suspend fun rewriteTestStepRecording(
        sessionId: String,
        profileId: String,
        model: String? = null,
        reasoningEffort: String? = null,
        note: String = "",
        scope: com.indagium.testing.authoring.RewriteScope? = null,
        onStage: (com.indagium.testing.authoring.RewriteStage) -> Unit = {},
    ): StoreResult<com.indagium.testing.authoring.RecordingRewrite> {
        val (session, target) = synchronized(testStepRecordingLock) {
            val active = testStepRecordingSession?.takeIf { it.id == sessionId }
                ?: return StoreResult.Invalid("That recording session is no longer active.")
            if (sessionId in recordingApplications) return StoreResult.Invalid("This recording is already being applied.")
            if (sessionId in recordingRewrites) return StoreResult.Invalid("This recording is already being rewritten.")
            val selectedTarget = testStepRecordingTarget?.takeIf { it.first.isNotBlank() && it.second.isNotBlank() }
                ?: return StoreResult.Invalid("The recording target is no longer available.")
            recordingRewrites += sessionId
            active to selectedTarget
        }
        try {
            return testRecordingRewriteService.rewrite(session, target.first, target.second, profileId, model, reasoningEffort, note, scope, onStage)
        } finally {
            synchronized(testStepRecordingLock) { recordingRewrites.remove(sessionId) }
        }
    }

    /** Puts a rewritten recording's recorded rows back (same ids); refused while it is being applied or rewritten. */
    internal fun restoreTestStepRecordingRaw(sessionId: String): StoreResult<com.indagium.testing.authoring.TestStepRecordingSnapshot> =
        synchronized(testStepRecordingLock) {
            val session = testStepRecordingSession?.takeIf { it.id == sessionId }
                ?: return@synchronized StoreResult.Invalid("That recording session is no longer active.")
            when {
                sessionId in recordingApplications -> StoreResult.Invalid("This recording is already being applied; its reviewed rows are frozen.")
                sessionId in recordingRewrites -> StoreResult.Invalid("This recording is being rewritten; wait for it to finish or cancel it.")
                !session.restoreRaw() -> StoreResult.Invalid("This recording has no AI rewrite to undo.")
                else -> StoreResult.Ok(session.snapshot.value)
            }
        }

    internal fun clearTestStepRecording(expectedSessionId: String? = null, force: Boolean = false): Boolean {
        val old = synchronized(testStepRecordingLock) {
            val session = testStepRecordingSession
            if (expectedSessionId != null && session?.id != expectedSessionId) return false
            if (!force && session?.id?.let { it in recordingApplications || it in recordingRewrites } == true) return false
            testStepRecordingSession = null
            testStepRecordingTarget = null
            session
        }
        old?.close()
        return true
    }

    internal fun recordingTargetPreflight(suiteId: String, caseId: String): StoreResult<Unit> {
        val library = appState.testLibraryManager.testLibrary
        val suite = library.suite(suiteId) ?: return StoreResult.NotFound("suite", suiteId)
        if (suite.cases.none { it.id == caseId }) return StoreResult.NotFound("case", caseId)
        if (library.readOnly) return StoreResult.Invalid(LIBRARY_READ_ONLY_MESSAGE)
        if (suite.readOnly) return StoreResult.Invalid(SUITE_READ_ONLY_MESSAGE)
        return when (val decision = com.indagium.testing.limits.decide(
            library,
            com.indagium.testing.limits.LimitOperation.EditCase(suiteId, caseId),
            appState.editionService.limits(),
        )) {
            is com.indagium.testing.limits.LimitDecision.Refused -> StoreResult.LimitReached(decision)
            else -> StoreResult.Ok(Unit)
        }
    }

    /** Test seam for fresh authoring-device discovery; production performs ADB discovery on the caller's IO dispatcher. */
    internal var testStepRecordingDeviceDiscovery: () -> List<CaptureDevice> = { appState.captureService.discoverDevicesNow() }
}
