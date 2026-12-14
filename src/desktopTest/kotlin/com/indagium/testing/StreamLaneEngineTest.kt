package com.indagium.testing

import com.indagium.debug.encodeBoundedDeviceScreen
import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.testing.device.DltLaneLogSource
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.device.LaneDevice
import com.indagium.testing.model.CaseStatus
import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.RunStatus
import com.indagium.testing.model.StepCheck
import com.indagium.testing.model.StepStatus
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.TestRun
import com.indagium.testing.model.TestSuite
import com.indagium.testing.model.newCheckId
import com.indagium.testing.run.LaneDeviceOpener
import com.indagium.testing.run.LaneOpenRequest
import com.indagium.testing.run.StartRunResult
import com.indagium.testing.run.runLaneGroups
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val AWAIT_MS = 20_000L
private const val POLL_MS = 10L
private const val SETTLE_MS = 300L

private val dltTarget = LaneTarget.Stream(
    kind = StreamTargetKind.DLT,
    configurationId = null,
    name = "Head unit",
    endpoint = "10.0.0.5:3490",
    videoConfigurationId = null,
    controlConfigurationId = null,
)

private val scriptTarget = LaneTarget.Stream(
    kind = StreamTargetKind.SCRIPT,
    configurationId = "script-cfg-7",
    name = "Bench rig",
    endpoint = null,
    videoConfigurationId = null,
    controlConfigurationId = null,
)

private val STREAM_CAPABILITIES = setOf(LaneCapability.SCREEN, LaneCapability.TAP, LaneCapability.LIVE_LOG)

private fun dltFrame(message: String, app: String = "NAV", ctx: String = "ROUT"): ByteArray =
    dltStorageHeader("ECU1") + dltTestFrame(message, appId = app, contextId = ctx)

// Phase 4a: the engine runs a DLT or script lane over any LaneDevice (here a fake with stream-like capabilities over a real DLT log),
// and the one stream permit keeps two stream lanes from ever recording at the same time.
class StreamLaneEngineTest {
    private var harness: RunHarness? = null

    @AfterTest
    fun tearDown() {
        harness?.close()
    }

    private fun streamLane(target: LaneTarget.Stream) = LaneConfig(kind = LaneKind.AGENT_PROFILE, profileId = TEST_PROFILE_ID, target = target)

    /** An opener for stream targets only; [onOpen] runs before the device is returned (a test parks a lane in it). */
    private inner class StreamOpener(private val onOpen: suspend (LaneOpenRequest) -> Unit = {}) : LaneDeviceOpener {
        val requests = CopyOnWriteArrayList<LaneOpenRequest>()
        val devices = CopyOnWriteArrayList<FakeLaneDevice>()

        override suspend fun open(serial: String, laneDir: File, recordVideo: Boolean): LaneDevice =
            FakeLaneDevice(laneDir, STREAM_CAPABILITIES + LaneCapability.ADB_SHELL).also { devices += it }

        override suspend fun open(request: LaneOpenRequest): LaneDevice {
            requests += request
            onOpen(request)
            if (request.target !is LaneTarget.Stream) return open(request.serial, request.laneDir, request.capture.recordVideo)
            return FakeLaneDevice(request.laneDir, STREAM_CAPABILITIES, logSourceFor = { DltLaneLogSource(it) }, readsLog = true)
                .also { devices += it }
        }
    }

    private fun run(h: RunHarness, vararg lanes: LaneConfig, suite: TestSuite): TestRun = runBlocking {
        val started = assertIs<StartRunResult.Started>(h.coordinator.start(h.config(suite, *lanes)))
        withTimeout(AWAIT_MS) { assertNotNull(h.coordinator.awaitFinished(started.runId)) }
    }

    // ── The engine over a stream-like device ────────────────────────

    @Test
    fun aStreamLaneRunsACaseThatTapsAndChecksADltRowByItsContextId() {
        val check = StepCheck.LogAppears(newCheckId(), "ROUT", "route ready", withinMs = 5_000L)
        val suite = suiteOf(caseOf("Route", step("Start the route", checks = listOf(check))))
        val opener = StreamOpener()
        val provider = TurnProvider(
            listOf(
                toolTurn("tap", """{"x":10,"y":20}""", before = { opener.devices.single().appendLogBytes(dltFrame("noise", "MED", "PLAY")) }),
                finishTurn("PASS", before = { opener.devices.single().appendLogBytes(dltFrame("route ready")) }),
            ),
        )
        val h = RunHarness(libraryOf(suite), provider, openDevice = opener).also { harness = it }

        val run = run(h, streamLane(dltTarget), suite = suite)

        assertEquals(RunStatus.PASSED, run.status, run.lanes.single().error)
        val request = opener.requests.single()
        assertEquals(dltTarget, request.target)
        assertEquals("", request.serial)
        assertTrue("tap" in opener.devices.single().calls, opener.devices.single().calls.toString())
        val result = run.caseResult("Route").steps.single()
        assertEquals(StepStatus.PASS, result.status, result.observation)
        assertTrue(result.checks.single().detail.contains("route ready"), result.checks.single().detail)
    }

    @Test
    fun jpegEvidenceKeepsItsFormatAndOriginalBytesAtBothEndsOfTheStep() {
        val suite = suiteOf(caseOf("Evidence", step("Tap the button")))
        val opener = StreamOpener()
        val jpeg = encodeBoundedDeviceScreen(fixturePng(400, 200)).bytes
        val tap = toolTurn("tap", """{"x":10,"y":20}""", before = { opener.devices.single().screenshotBytes = jpeg })
        val h = RunHarness(libraryOf(suite), TurnProvider(listOf(tap, finishTurn("PASS"))), openDevice = opener).also { harness = it }
        val run = run(h, streamLane(scriptTarget), suite = suite)
        assertEquals(RunStatus.PASSED, run.status, run.lanes.single().error)
        val result = run.caseResult("Evidence").steps.single()
        for (path in listOf(result.startScreenshotPath, result.screenshotPath)) {
            val file = File(h.store.runDir(run.id), assertNotNull(path))
            assertEquals("jpg", file.extension)
            assertContentEquals(jpeg, file.readBytes())
        }
    }

    @Test
    fun aStreamLaneOffersOnlyTheToolsItsTargetCanDo() {
        val suite = suiteOf(caseOf("Tools", step("Look")))
        val opener = StreamOpener()
        val provider = TurnProvider(listOf(finishTurn("PASS")))
        val h = RunHarness(libraryOf(suite), provider, openDevice = opener).also { harness = it }

        val run = run(h, streamLane(scriptTarget), suite = suite)

        assertEquals(RunStatus.PASSED, run.status, run.lanes.single().error)
        val names = provider.requests.first().tools.map { it.name }.toSet()
        assertTrue("tap" in names && "take_screenshot" in names && "wait_for_log" in names, names.toString())
        for (missing in listOf("press_key", "input_text", "swipe", "adb_shell")) assertFalse(missing in names, "$missing offered: $names")
    }

    @Test
    fun aStreamLaneWhoseTargetCannotBeOpenedFailsWithTheReason() {
        val suite = suiteOf(caseOf("Open", step("Look")))
        val opener = StreamOpener { error("The DLT endpoint 'x' is not host:port.") }
        val h = RunHarness(libraryOf(suite), openDevice = opener).also { harness = it }

        val run = run(h, streamLane(dltTarget), suite = suite)

        val lane = run.lanes.single()
        assertEquals(RunStatus.ERROR, lane.status)
        assertTrue(lane.error.orEmpty().contains("10.0.0.5:3490"), lane.error.toString())
        assertTrue(lane.error.orEmpty().contains("is not host:port"), lane.error.toString())
    }

    // ── The stream permit ───────────────────────────────────────────

    @Test
    fun twoStreamLanesOfOneRunRunOneAfterTheOther() = runBlocking(Dispatchers.Default) {
        val permit = Semaphore(1)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val finished = CopyOnWriteArrayList<String>()
        val a = streamLane(dltTarget)
        val b = streamLane(scriptTarget)
        withTimeout(AWAIT_MS) {
            runLaneGroups(listOf(a, b), maxParallel = 4, streamPermit = permit) { lane ->
                peak.updateAndGet { maxOf(it, active.incrementAndGet()) }
                delay(SETTLE_MS)
                active.decrementAndGet()
                finished += lane.id
            }
        }
        assertEquals(1, peak.get(), "stream lanes never overlap")
        assertEquals(listOf(a.id, b.id), finished.toList())
        assertEquals(1, permit.availablePermits, "the permit is returned")
    }

    @Test
    fun anAndroidLaneRunsWhileAStreamLaneHoldsThePermit() = runBlocking(Dispatchers.Default) {
        val permit = Semaphore(1)
        val stream = streamLane(dltTarget)
        val android = LaneConfig(kind = LaneKind.EXTERNAL, deviceSerial = "SER-A")
        val streamRunning = CompletableDeferred<Unit>()
        val androidRan = CompletableDeferred<Unit>()
        val done = async {
            runLaneGroups(listOf(stream, android), maxParallel = 4, streamPermit = permit) { lane ->
                if (lane.id == stream.id) {
                    streamRunning.complete(Unit)
                    androidRan.await() // only returns once the Android lane has run while this one still holds the permit
                } else {
                    streamRunning.await()
                    androidRan.complete(Unit)
                }
            }
        }
        withTimeout(AWAIT_MS) { done.await() }
        assertTrue(androidRan.isCompleted)
        assertEquals(1, permit.availablePermits)
    }

    @Test
    fun aWaitingStreamLaneTakesNoDeviceSlotFromAnAndroidLane() = runBlocking(Dispatchers.Default) {
        val permit = Semaphore(1)
        val first = streamLane(dltTarget)
        val second = streamLane(scriptTarget)
        val android = LaneConfig(kind = LaneKind.EXTERNAL, deviceSerial = "SER-A")
        val release = CompletableDeferred<Unit>()
        val androidRan = CompletableDeferred<Unit>()
        val done = async {
            // One device slot only: were the second stream lane to hold it while it waits, the Android lane could never run.
            runLaneGroups(listOf(first, second, android), maxParallel = 1, streamPermit = permit) { lane ->
                when (lane.id) {
                    first.id -> release.await()
                    android.id -> androidRan.complete(Unit)
                    else -> Unit
                }
            }
        }
        delay(SETTLE_MS)
        release.complete(Unit)
        withTimeout(AWAIT_MS) { done.await() }
        assertTrue(androidRan.isCompleted)
    }

    @Test
    fun aSecondRunsStreamLaneWaitsForTheFirstRunsAndStaysQueuedMeanwhile() {
        val gate = CompletableDeferred<Unit>()
        val opened = CopyOnWriteArrayList<String>()
        val opener = StreamOpener { request ->
            opened += request.target.let { (it as LaneTarget.Stream).name }
            if (opened.size == 1) gate.await()
        }
        val suite = suiteOf(caseOf("Wait", step("Look")))
        val provider = TurnProvider(listOf(finishTurn("PASS"), textTurn, finishTurn("PASS"), textTurn))
        val h = RunHarness(libraryOf(suite), provider, openDevice = opener).also { harness = it }

        runBlocking {
            val first = assertIs<StartRunResult.Started>(h.coordinator.start(h.config(suite, streamLane(dltTarget))))
            withTimeout(AWAIT_MS) { while (opened.isEmpty()) delay(POLL_MS) }
            val second = assertIs<StartRunResult.Started>(h.coordinator.start(h.config(suite, streamLane(scriptTarget))))
            delay(SETTLE_MS)

            assertEquals(listOf("Head unit"), opened.toList(), "the second run's lane is not opened while the first holds the permit")
            val waiting = assertNotNull(h.coordinator.run(second.runId)).lanes.single()
            assertEquals(RunStatus.QUEUED, waiting.status)

            gate.complete(Unit)
            val firstRun = withTimeout(AWAIT_MS) { assertNotNull(h.coordinator.awaitFinished(first.runId)) }
            val secondRun = withTimeout(AWAIT_MS) { assertNotNull(h.coordinator.awaitFinished(second.runId)) }
            assertEquals(RunStatus.PASSED, firstRun.status, "${firstRun.error} ${firstRun.lanes.single().error}")
            assertEquals(RunStatus.PASSED, secondRun.status, "${secondRun.error} ${secondRun.lanes.single().error}")
            assertEquals(listOf("Head unit", "Bench rig"), opened.toList())
            assertEquals(CaseStatus.PASS, secondRun.caseResult("Wait").status)
        }
    }

    @Test
    fun anAndroidLaneOfAnotherRunIsNotHeldUpByAStreamLane() {
        val gate = CompletableDeferred<Unit>()
        val opener = StreamOpener { request -> if (request.target is LaneTarget.Stream) gate.await() }
        val suite = suiteOf(caseOf("Parallel", step("Look")))
        val provider = TurnProvider(listOf(finishTurn("PASS"), textTurn, finishTurn("PASS"), textTurn))
        val h = RunHarness(libraryOf(suite), provider, openDevice = opener).also { harness = it }

        runBlocking {
            val stream = assertIs<StartRunResult.Started>(h.coordinator.start(h.config(suite, streamLane(dltTarget))))
            val android = assertIs<StartRunResult.Started>(h.coordinator.start(h.config(suite, agentLane(serial = "SER-A"))))
            val androidRun = withTimeout(AWAIT_MS) { assertNotNull(h.coordinator.awaitFinished(android.runId)) }
            assertEquals(RunStatus.PASSED, androidRun.status, androidRun.lanes.single().error)
            assertFalse(assertNotNull(h.coordinator.run(stream.runId)).isFinished, "the stream lane is still parked in its open")
            gate.complete(Unit)
            withTimeout(AWAIT_MS) { assertNotNull(h.coordinator.awaitFinished(stream.runId)) }
        }
    }
}
