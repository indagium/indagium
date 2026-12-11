package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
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
        val (argv, group) = ScriptProcessGroup.wrap(listOf("/bin/sh", "-c", "read x; echo \"got:\$x\" >&2; exit 7"), groupFile)
        val owned = assertNotNull(group)
        assertTrue(groupFile.isFile, "the group's private file stays reserved until the wrapper writes it")
        val process = ProcessBuilder(argv).start()
        try {
            process.outputStream.use { it.write("q\n".toByteArray()) }
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(7, process.exitValue())
            assertEquals("got:q", process.errorStream.readBytes().decodeToString().trim(), "the wrapper prints nothing of its own")
            val anchor = ProcessHandle.of(assertNotNull(owned.id(2_000))).orElseThrow()
            assertTrue(anchor.isAlive, "the anchor outlives the script")
        } finally {
            owned.terminate()
            owned.close()
            process.destroyForcibly()
        }
    }

    @Test
    fun theGroupIsStoppedWithWhatTheScriptLeftRunningButNeverAnotherProcessThatTookItsId() {
        assumeTrue(ScriptProcessGroup.supported)
        val leftFile = files.newFile()
        val (argv, group) = ScriptProcessGroup.wrap(
            listOf("/bin/sh", "-c", "( ( sleep 30 ) & echo \$! > \"\$0\" ); exit 0", leftFile.path), files.newFile(),
        )
        val process = ProcessBuilder(argv).start()
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        val left = ProcessHandle.of(leftFile.readText().trim().toLong()).orElseThrow()
        // A different capture's live anchor cannot be mistaken for this one even if its PID is in the group file.
        val stale = File(files.root, "stale.group")
        val (_, other) = ScriptProcessGroup.wrap(listOf("true"), stale)
        val runningLeader = ScriptProcessGroup.wrap(listOf("sleep", "30"), files.newFile())
        val leaderProcess = ProcessBuilder(runningLeader.first).start()
        try {
            val otherPid = assertNotNull(assertNotNull(runningLeader.second).id(2_000))
            stale.writeText(otherPid.toString())
            assertNotNull(other).terminate()
            assertTrue(ProcessHandle.of(otherPid).orElseThrow().isAlive, "another script's group is not this one's")
            assertTrue(left.isAlive)
            assertNotNull(group).terminate()
            assertFalse(left.isAlive, "the process the script left in its group is stopped")
        } finally {
            left.destroyForcibly()
            group?.terminate()
            group?.close()
            runningLeader.second?.terminate()
            runningLeader.second?.close()
            leaderProcess.destroyForcibly()
        }
    }

    @Test
    fun aLeaderKilledFromOutsideLeavesItsGroupUnknownAndOneThatStoppedTheGroupLeavesNone() {
        assumeTrue(ScriptProcessGroup.supported)
        for (killed in listOf(true, false)) {
            val leftFile = files.newFile()
            val (argv, wrapped) = ScriptProcessGroup.wrap(
                listOf("/bin/sh", "-c", "( ( sleep 30 ) & echo \$! > \"\$0\" ); exit 0", leftFile.path), files.newFile(),
            )
            val group = assertNotNull(wrapped)
            val process = ProcessBuilder(argv).start()
            assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
            val left = ProcessHandle.of(leftFile.readText().trim().toLong()).orElseThrow()
            try {
                val leader = ProcessHandle.of(assertNotNull(group.id(2_000))).orElseThrow()
                assertTrue(left in assertNotNull(group.members()))
                if (killed) {
                    leader.destroyForcibly()
                    leader.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS)
                } else {
                    group.terminate()
                }
                assertEquals(killed, left.isAlive)
                assertEquals(if (killed) null else emptyList(), group.members())
                // Stop asks again after it deleted the group's files.
                group.close()
                assertEquals(if (killed) null else emptyList(), group.members())
            } finally {
                left.destroyForcibly()
                group.terminate()
                group.close()
                process.destroyForcibly()
            }
        }
    }
}
