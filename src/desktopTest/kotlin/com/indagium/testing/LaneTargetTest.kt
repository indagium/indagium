package com.indagium.testing

import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneKind
import com.indagium.testing.model.LaneResult
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.RunConfig
import com.indagium.testing.model.RunStatus
import com.indagium.testing.model.StreamTargetKind
import com.indagium.testing.model.TestRun
import com.indagium.testing.model.androidSerialOrNull
import com.indagium.testing.model.key
import com.indagium.testing.model.label
import com.indagium.testing.model.newRunId
import com.indagium.testing.model.targetKey
import com.indagium.testing.run.StartRunResult
import com.indagium.testing.run.deviceSharingWarnings
import com.indagium.testing.run.groupLanesByTarget
import com.indagium.testing.run.rerunConfig
import com.indagium.testing.store.decodeRunFile
import com.indagium.testing.store.encodeRunFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val AWAIT_MS = 15_000L

private val dltTarget = LaneTarget.Stream(
    kind = StreamTargetKind.DLT,
    configurationId = null,
    name = "Head unit",
    endpoint = "10.0.0.5:3490",
    videoConfigurationId = "video-1",
    controlConfigurationId = "control-1",
)

private val scriptTarget = LaneTarget.Stream(
    kind = StreamTargetKind.SCRIPT,
    configurationId = "script-cfg-7",
    name = "Bench rig",
    endpoint = null,
    videoConfigurationId = null,
    controlConfigurationId = "control-2",
)

// Phase 1 of the DLT/script AI test targets: what a lane drives, the one key it is scheduled and reserved under, and how that is
// written to run.json. Android lanes must be exactly what they were.
class LaneTargetTest {
    private var harness: RunHarness? = null

    @AfterTest
    fun tearDown() {
        harness?.close()
    }

    private fun stream(target: LaneTarget.Stream, kind: LaneKind = LaneKind.EXTERNAL) = LaneConfig(kind = kind, target = target)

    private fun runWith(vararg lanes: LaneConfig): TestRun {
        val suite = suiteOf(caseOf("Login", step("Open the app")))
        return TestRun(
            id = newRunId(),
            suite = suite,
            scripts = emptyList(),
            sharedSteps = emptyList(),
            config = RunConfig(suite.id, null, lanes.toList()),
            lanes = lanes.map { LaneResult(it.id, it, RunStatus.PASSED) },
            status = RunStatus.PASSED,
            createdAt = 1_000L,
        )
    }

    private fun lanesOf(file: String): List<JsonObject> {
        val config = Json.parseToJsonElement(file).jsonObject.getValue("run").jsonObject.getValue("config").jsonObject
        return config.getValue("lanes").jsonArray.map { it.jsonObject }
    }

    private fun resultConfigsOf(file: String): List<JsonObject> {
        val run = Json.parseToJsonElement(file).jsonObject.getValue("run").jsonObject
        return run.getValue("lanes").jsonArray.map { it.jsonObject.getValue("config").jsonObject }
    }

    // ── The model ───────────────────────────────────────────────────

    @Test
    fun anAndroidLaneBuiltFromASerialHasThatSerialAsItsTargetAndKey() {
        val lane = LaneConfig(id = "lane-1", kind = LaneKind.EXTERNAL, deviceSerial = "SER-1")
        assertEquals(LaneTarget.AndroidDevice("SER-1"), lane.target)
        assertEquals("SER-1", lane.deviceSerial)
        assertEquals("SER-1", lane.targetKey)
        assertEquals("SER-1", lane.target.label())
        assertEquals("SER-1", lane.androidSerialOrNull())
        assertEquals(lane, LaneConfig("lane-1", LaneKind.EXTERNAL, null, LaneTarget.AndroidDevice("SER-1")))
    }

    @Test
    fun aStreamLaneHasABlankSerialAndNoAndroidSerial() {
        val dlt = stream(dltTarget)
        assertEquals("", dlt.deviceSerial)
        assertNull(dlt.androidSerialOrNull())
        assertEquals("", stream(scriptTarget).deviceSerial)
    }

    @Test
    fun theTargetKeyIsTheSerialADltEndpointWithALowerCaseHostOrAScriptConfigurationId() {
        assertEquals("dlt:10.0.0.5:3490", stream(dltTarget).targetKey)
        assertEquals("dlt:ecu.local:3490", stream(dltTarget.copy(endpoint = "ECU.Local:3490")).targetKey)
        assertEquals("dlt:ecu.local:3490", stream(dltTarget.copy(endpoint = " ECU.LOCAL : 3490 ")).targetKey)
        assertEquals("script:script-cfg-7", stream(scriptTarget).targetKey)
        assertEquals("script:", stream(scriptTarget.copy(configurationId = null)).targetKey)
        assertEquals("dlt:", stream(dltTarget.copy(endpoint = null)).targetKey)
        assertEquals("SER-9", LaneTarget.AndroidDevice("SER-9").key())
    }

    @Test
    fun theLabelIsTheSerialDltHostAndPortOrTheScriptConfigurationName() {
        assertEquals("SER-1", LaneTarget.AndroidDevice("SER-1").label())
        assertEquals("DLT · 10.0.0.5:3490", dltTarget.label())
        assertEquals("DLT", dltTarget.copy(endpoint = null).label())
        assertEquals("Bench rig", scriptTarget.label())
        assertEquals("Script capture", scriptTarget.copy(name = " ").label())
    }

    // ── run.json ────────────────────────────────────────────────────

    @Test
    fun anAndroidLaneIsWrittenExactlyAsBeforeTargetsExisted() {
        val agent = LaneConfig(
            id = "lane-agent", kind = LaneKind.AGENT_PROFILE, profileId = "profile-1", deviceSerial = "SER-1", model = "m-1", reasoningEffort = "high",
        )
        val external = LaneConfig(id = "lane-ext", kind = LaneKind.EXTERNAL, deviceSerial = "SER-2")
        val file = encodeRunFile(runWith(agent, external))

        // Golden: the exact lane objects (key order and all) that builds before lane targets wrote.
        assertEquals(
            listOf(
                """{"id":"lane-agent","kind":"AGENT_PROFILE","profileId":"profile-1","deviceSerial":"SER-1","model":"m-1","reasoningEffort":"high"}""",
                """{"id":"lane-ext","kind":"EXTERNAL","deviceSerial":"SER-2"}""",
            ),
            lanesOf(file).map { it.toString() },
        )
        assertEquals(lanesOf(file), resultConfigsOf(file), "a lane's result repeats its config")
        assertFalse(lanesOf(file).any { "target" in it }, "an Android lane gets no target key")
    }

    @Test
    fun anAndroidRunReadsBackEqualAndAGoldenFileWithoutATargetReadsAsAndroid() {
        val agent = LaneConfig(id = "lane-agent", kind = LaneKind.AGENT_PROFILE, profileId = "profile-1", deviceSerial = "SER-1")
        val run = runWith(agent)
        assertEquals(run, decodeRunFile(encodeRunFile(run)).getOrThrow())

        // An older file: the lane has a serial and nothing else about a target.
        val older = withLanes(encodeRunFile(run)) { _ ->
            buildJsonObject {
                put("id", "lane-agent")
                put("kind", "AGENT_PROFILE")
                put("profileId", "profile-1")
                put("deviceSerial", "SER-1")
            }
        }
        val decoded = decodeRunFile(older).getOrThrow()
        assertEquals(LaneTarget.AndroidDevice("SER-1"), decoded.config.lanes.single().target)
        assertEquals(LaneTarget.AndroidDevice("SER-1"), decoded.lanes.single().config.target)
    }

    @Test
    fun aStreamLaneRoundTripsWithIdsNamesAndTheEndpointOnly() {
        val dlt = stream(dltTarget).copy(id = "lane-dlt")
        val script = stream(scriptTarget, LaneKind.AGENT_PROFILE).copy(id = "lane-script", profileId = "profile-1", model = "m")
        val run = runWith(dlt, script)
        val file = encodeRunFile(run)

        assertEquals(run, decodeRunFile(file).getOrThrow())
        val (writtenDlt, writtenScript) = lanesOf(file)
        assertEquals(
            """{"id":"lane-dlt","kind":"EXTERNAL","deviceSerial":"","target":""" +
                """{"kind":"dlt","name":"Head unit","endpoint":"10.0.0.5:3490","videoConfigurationId":"video-1","controlConfigurationId":"control-1"}}""",
            writtenDlt.toString(),
        )
        assertEquals(
            """{"id":"lane-script","kind":"AGENT_PROFILE","profileId":"profile-1","deviceSerial":"","model":"m","target":""" +
                """{"kind":"script","name":"Bench rig","configurationId":"script-cfg-7","controlConfigurationId":"control-2"}}""",
            writtenScript.toString(),
        )
        assertEquals("target", writtenDlt.keys.last(), "target is appended last")
        val targetKeys = lanesOf(file).flatMap { it.getValue("target").jsonObject.keys }.toSet()
        val allowed = setOf("kind", "name", "endpoint", "configurationId", "videoConfigurationId", "controlConfigurationId")
        assertTrue(targetKeys.all { it in allowed }, targetKeys.toString())
    }

    @Test
    fun anUnknownTargetKindReadsAsAnAndroidLaneOnItsSerialAndABlankOneStillLoads() {
        val file = encodeRunFile(runWith(stream(dltTarget).copy(id = "lane-x")))

        val withSerial = decodeRunFile(
            withLanes(file) { lane ->
                buildJsonObject {
                    lane.forEach { (key, value) -> if (key != "deviceSerial" && key != "target") put(key, value) }
                    put("deviceSerial", "SER-7")
                    put("target", buildJsonObject { put("kind", "carplay"); put("name", "Future") })
                }
            },
        ).getOrThrow()
        assertEquals(LaneTarget.AndroidDevice("SER-7"), withSerial.config.lanes.single().target)

        val blank = decodeRunFile(
            withLanes(file) { lane ->
                buildJsonObject {
                    lane.forEach { (key, value) -> if (key != "target") put(key, value) }
                    put("target", buildJsonObject { put("kind", "carplay") })
                }
            },
        ).getOrThrow()
        val lane = blank.config.lanes.single()
        assertEquals(LaneTarget.AndroidDevice(""), lane.target, "a lane without a usable target still loads; validation names it")
        assertEquals(1, blank.lanes.size)
    }

    @Test
    fun aTargetWithMissingFieldsDecodesTolerantly() {
        val file = encodeRunFile(runWith(stream(dltTarget).copy(id = "lane-x")))
        val decoded = decodeRunFile(
            withLanes(file) { lane ->
                buildJsonObject {
                    lane.forEach { (key, value) -> if (key != "target") put(key, value) }
                    put("target", buildJsonObject { put("kind", "script") })
                }
            },
        ).getOrThrow()
        assertEquals(
            LaneTarget.Stream(StreamTargetKind.SCRIPT, null, "", null, null, null),
            decoded.config.lanes.single().target,
        )
    }

    /** Rewrites every lane config of [file] (the run's config and each lane result's config) through [transform]. */
    private fun withLanes(file: String, transform: (JsonObject) -> JsonObject): String {
        val root = Json.parseToJsonElement(file).jsonObject
        val run = root.getValue("run").jsonObject
        val config = run.getValue("config").jsonObject
        val newConfig = JsonObject(config + ("lanes" to JsonArray(config.getValue("lanes").jsonArray.map { transform(it.jsonObject) })))
        val newLanes = buildJsonArray {
            run.getValue("lanes").jsonArray.forEach { result ->
                val obj = result.jsonObject
                add(JsonObject(obj + ("config" to transform(obj.getValue("config").jsonObject))))
            }
        }
        val newRun = JsonObject(run + mapOf("config" to newConfig, "lanes" to newLanes))
        return JsonObject(root + ("run" to newRun)).toString()
    }

    // ── Scheduling ──────────────────────────────────────────────────

    @Test
    fun lanesAreGroupedByTargetKeySoTwoLanesOnOneDltEndpointRunOneAfterAnother() {
        val first = stream(dltTarget)
        val sameEndpointSpelledDifferently = stream(dltTarget.copy(name = "Same unit", endpoint = "10.0.0.5:3490"))
        val other = stream(dltTarget.copy(endpoint = "10.0.0.6:3490"))
        val android = LaneConfig(kind = LaneKind.EXTERNAL, deviceSerial = "SER-A")
        val script = stream(scriptTarget)

        assertEquals(
            listOf(listOf(first, sameEndpointSpelledDifferently), listOf(other), listOf(android), listOf(script)),
            groupLanesByTarget(listOf(first, other, android, sameEndpointSpelledDifferently, script)),
        )
    }

    @Test
    fun sharedStreamTargetsAreWarnedAboutByLabel() {
        val warnings = deviceSharingWarnings(listOf(stream(dltTarget), stream(dltTarget), LaneConfig(kind = LaneKind.EXTERNAL, deviceSerial = "SER-A")))
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("Lanes 1, 2") && warnings.single().contains("DLT · 10.0.0.5:3490"), warnings.toString())
        val many = deviceSharingWarnings((1..5).map { stream(scriptTarget.copy(configurationId = "cfg-$it")) })
        assertTrue(many.single().contains("5 targets") && many.single().contains("only 4"), many.toString())
    }

    // ── The coordinator ─────────────────────────────────────────────

    @Test
    fun aStreamLaneStartsAndNeverProbesAnAndroidDevice() {
        val probed = mutableListOf<String>()
        val h = RunHarness(libraryOf(suiteOf(caseOf("Login", step("Open the app")))), deviceProblem = { probed += it; null }).also { harness = it }
        val suite = h.library.suites.single()

        for (lane in listOf(stream(dltTarget), stream(scriptTarget))) {
            val started = assertIs<StartRunResult.Started>(runBlocking { h.coordinator.start(h.config(suite, lane)) })
            // The fixture opener only drives Android devices, so the lane fails when it opens its target.
            val run = runBlocking { withTimeout(AWAIT_MS) { assertNotNull(h.coordinator.awaitFinished(started.runId)) } }
            val result = run.lanes.single()
            assertTrue(result.error.orEmpty().contains("This opener cannot open DLT or script targets."), result.error.toString())
        }
        assertTrue(probed.isEmpty(), "the adb device probe is for Android lanes only: $probed")
    }

    @Test
    fun aRerunKeepsTheStreamTargetOfItsLane() {
        val lane = stream(dltTarget, LaneKind.AGENT_PROFILE)
        val run = runWith(lane)
        val case = run.suite.cases.single()
        val config = rerunConfig(run, lane.id, case.id, case.steps.single().id).getOrThrow()
        val rerunLane = config.lanes.single()
        assertEquals(dltTarget, rerunLane.target)
        assertTrue(rerunLane.id != lane.id, "the rerun lane is a new lane")
        assertEquals("dlt:10.0.0.5:3490", rerunLane.targetKey)
    }

    @Test
    fun aStreamLaneNeedsANameAndAnEndpointOrAConfigurationId() {
        val h = RunHarness(libraryOf(suiteOf(caseOf("Login", step("Open the app"))))).also { harness = it }
        val suite = h.library.suites.single()
        val broken = stream(dltTarget.copy(name = "", endpoint = null))
        val errors = assertIs<StartRunResult.Rejected>(runBlocking { h.coordinator.start(h.config(suite, broken)) }).errors
        assertTrue(errors.any { it.contains("needs a target with a name") }, errors.toString())
        assertTrue(errors.any { it.contains("needs a DLT endpoint") }, errors.toString())

        val noConfig = stream(scriptTarget.copy(configurationId = null))
        val scriptErrors = assertIs<StartRunResult.Rejected>(runBlocking { h.coordinator.start(h.config(suite, noConfig)) }).errors
        assertTrue(scriptErrors.any { it.contains("needs a script capture configuration") }, scriptErrors.toString())
    }

    @Test
    fun anAndroidLaneWithoutASerialNeedsATarget() {
        val h = RunHarness(libraryOf(suiteOf(caseOf("Login", step("Open the app"))))).also { harness = it }
        val errors = assertIs<StartRunResult.Rejected>(
            runBlocking { h.coordinator.start(h.config(h.library.suites.single(), externalLane(serial = ""))) },
        ).errors
        assertTrue(errors.any { it.contains("Lane 1 needs a target.") }, errors.toString())
    }

    @Test
    fun theRegistryRefusesASecondRunOnTheSameTargetKey() {
        val gate = CompletableDeferred<Unit>()
        val h = RunHarness(
            libraryOf(suiteOf(caseOf("Login", step("Open the app")))),
            openDevice = DeviceFarm(beforeOpen = { gate.await() }).opener,
        ).also { harness = it }
        val suite = h.library.suites.single()

        val first = assertIs<StartRunResult.Started>(runBlocking { h.coordinator.start(h.config(suite, externalLane("SER-A"))) })
        val second = runBlocking { h.coordinator.start(h.config(suite, externalLane("SER-A"))) }
        val errors = assertIs<StartRunResult.Rejected>(second).errors
        assertEquals(listOf("Device SER-A is already used by run ${first.runId}."), errors)

        // A different target key is free.
        assertIs<StartRunResult.Started>(runBlocking { h.coordinator.start(h.config(suite, externalLane("SER-B"))) })
        gate.complete(Unit)
    }
}
