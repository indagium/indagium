package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ScriptProcessGroupTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun aScriptInItsGroupGetsItsInputAndExitsWithItsOwnStatus() {
        assumeTrue(ScriptProcessGroup.supported)
        val groupFile = files.newFile()
        val (argv, group) = ScriptProcessGroup.wrap(listOf("/bin/sh", "-c", "read x; echo \"got:\$x\" >&2; exit 7"), groupFile, Instant.now())
        assertTrue(groupFile.isFile, "the group's private file stays reserved until the wrapper writes it")
        val process = ProcessBuilder(argv).start()
        process.outputStream.use { it.write("q\n".toByteArray()) }
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(7, process.exitValue())
        assertEquals("got:q", process.errorStream.readBytes().decodeToString().trim(), "the wrapper prints nothing of its own")
        assertNotNull(assertNotNull(group).id(2_000))
    }

    @Test
    fun theGroupIsStoppedWithWhatTheScriptLeftRunningButNeverAnotherProcessThatTookItsId() {
        assumeTrue(ScriptProcessGroup.supported)
        val leftFile = files.newFile()
        val (argv, group) = ScriptProcessGroup.wrap(
            listOf("/bin/sh", "-c", "( ( sleep 30 ) & echo \$! > \"\$0\" ); exit 0", leftFile.path), files.newFile(), Instant.now(),
        )
        val process = ProcessBuilder(argv).start()
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        val left = ProcessHandle.of(leftFile.readText().trim().toLong()).orElseThrow()
        // A group led by a process that started long after this script's launch is never signalled under that id.
        val stale = File(files.root, "stale.group")
        val (_, other) = ScriptProcessGroup.wrap(listOf("true"), stale, Instant.now().minus(Duration.ofHours(1)))
        val runningLeader = ScriptProcessGroup.wrap(listOf("sleep", "30"), files.newFile(), Instant.now())
        val leaderProcess = ProcessBuilder(runningLeader.first).start()
        try {
            stale.writeText(assertNotNull(runningLeader.second).id(2_000).toString())
            assertNotNull(other).terminate(Duration.ofMillis(200))
            assertTrue(runningLeader.second!!.anyAlive(), "another script's group is not this one's")
            assertTrue(left.isAlive)
            assertNotNull(group).terminate(Duration.ofMillis(500))
            assertFalse(left.isAlive, "the process the script left in its group is stopped")
        } finally {
            left.destroyForcibly()
            runningLeader.second!!.terminate(Duration.ofMillis(200))
            leaderProcess.destroyForcibly()
        }
    }
}
