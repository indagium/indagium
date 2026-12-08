package com.indagium.testing

import com.indagium.dltStorageHeader
import com.indagium.dltTestFrame
import com.indagium.testing.device.DltLaneLogSource
import com.indagium.testing.device.LaneCapability
import com.indagium.testing.run.LaneStepBrief
import com.indagium.testing.run.LaneToolContext
import com.indagium.testing.run.RecordingLaneCallbacks
import com.indagium.testing.run.buildLaneTools
import com.indagium.testing.run.judgeLogResult
import com.indagium.testing.run.readStepLogSlice
import com.indagium.testing.script.ScriptRunContext
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The untrusted-data envelope names the rows by what the lane records: a DLT lane's rows are "dlt", not "logcat".
class LaneLogDataSourceTest {
    private val laneDir: File = createTempDirectory("indagium-lane-source").toFile()

    @AfterTest
    fun tearDown() {
        laneDir.deleteRecursively()
    }

    private fun frame(message: String): ByteArray = dltStorageHeader("ECU1") + dltTestFrame(message, appId = "HMI", contextId = "INP")

    @Test
    fun aDltLanesLogToolsLabelTheirRowsDlt() {
        val device = FakeLaneDevice(
            laneDir,
            setOf(LaneCapability.LIVE_LOG),
            logSourceFor = { DltLaneLogSource(it) },
            readsLog = true,
        )
        val lane = buildLaneTools(
            LaneToolContext(
                session = device,
                currentStep = { LaneStepBrief("step-1", "Case", 1, 1, "Press A", "A is logged") },
                stepLogOffset = { 0L },
                scripts = emptyList(),
                scriptContext = { ScriptRunContext(packageName = "", runDir = laneDir, caseId = "case-1", stepId = "step-1") },
                callbacks = RecordingLaneCallbacks(),
            ),
        )
        device.appendLogBytes(frame("button A pressed"))

        val waited = runBlocking { lane.gateway.executeSuspending("wait_for_log", mapOf("regex" to "button A", "timeoutMs" to 5_000)) } as Map<*, *>
        assertEquals(true, waited["matched"], waited.toString())
        assertEquals("dlt", (waited["untrusted_data"] as Map<*, *>)["source"])

        val read = runBlocking { lane.gateway.executeSuspending("read_log_since_step", emptyMap()) } as Map<*, *>
        val envelope = read["untrusted_data"] as Map<*, *>
        assertEquals("dlt", envelope["source"])
        assertTrue((envelope["rows"] as List<*>).single().toString().contains("button A pressed"), envelope.toString())
    }

    @Test
    fun theJudgesStepLogOfADltLaneIsLabelledDlt() {
        val file = File(laneDir, "capture.dlt").apply { writeBytes(frame("button A pressed")) }
        val source = DltLaneLogSource(file)
        val slice = assertNotNull(readStepLogSlice(source, 0L, file.length(), 0L, 10))

        assertEquals("dlt", slice.source)
        assertEquals("dlt", (judgeLogResult(slice)["untrusted_data"] as Map<*, *>)["source"])
    }
}
