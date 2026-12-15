package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val OWNER_EXIT_TIMEOUT_SECONDS = 10L
private const val OWNER_EXIT_POLL_MS = 25L

/** A separate JVM can be killed while the wrapper, script and its child are still running. */
internal object UnixCaptureOwnerProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val script = "sleep 60 & printf '%s\\n' \"$!\" > \"$1\"; wait"
        val (argv, _) = ScriptProcessGroup.wrap(listOf("/bin/sh", "-c", script, "capture", args[1]), File(args[0]))
        ProcessBuilder(argv).inheritIO().start()
        System.`in`.read()
    }
}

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
    fun aUnixCaptureStopsWhenItsOwnerIsKilledWhileTheScriptRuns() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        val group = File(directory, "capture.group")
        val childPid = File(directory, "capture.group.child")
        val encoderPid = File(directory, "encoder.pid")
        val java = File(System.getProperty("java.home"), "bin/java")
        val owner = ProcessBuilder(
            java.path, "-cp", System.getProperty("java.class.path"), UnixCaptureOwnerProbe::class.java.name, group.path, encoderPid.path,
        ).redirectErrorStream(true).redirectOutput(File(directory, "owner.log")).start()
        var anchor: ProcessHandle? = null
        var script: ProcessHandle? = null
        var encoder: ProcessHandle? = null
        try {
            anchor = awaitProcess(group)
            val wrapper = anchor.parent().orElseThrow()
            script = awaitProcess(childPid)
            encoder = awaitProcess(encoderPid)
            assertTrue(anchor.isAlive && script.isAlive && encoder.isAlive)

            owner.destroyForcibly()
            assertTrue(owner.waitFor(OWNER_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            waitFor { !wrapper.isAlive && !anchor.isAlive && !script.isAlive && !encoder.isAlive }
            assertTrue(File(directory, "capture.group.ended").isFile, "the leader stopped the group")
        } finally {
            if (owner.isAlive) owner.destroyForcibly()
            anchor?.takeIf { it.isAlive }?.destroy()
            script?.takeIf { it.isAlive }?.destroyForcibly()
            encoder?.takeIf { it.isAlive }?.destroyForcibly()
        }
    }

    /** Linux `ps` computes a start time from the boot time, which moves when the clock is corrected. The owner is still the same process. */
    @Test
    fun aClockCorrectionDuringTheScriptDoesNotLookLikeAnotherOwner() {
        assumeTrue(System.getProperty("os.name") == "Linux" && ScriptProcessGroup.supported)
        val directory = files.newFolder()
        val asked = File(directory, "asked")
        File(directory, "ps").apply {
            writeText(
                "#!/bin/bash\ncase \"$*\" in *lstart*) echo x >> '${asked.path}'; " +
                    "echo \"S Tue Dec 15 10:00:0$(wc -l < '${asked.path}') 2026\";; *) PATH=${System.getenv("PATH")} exec ps \"$@\";; esac\n",
            )
            setExecutable(true)
        }
        val (argv, wrapped) = ScriptProcessGroup.wrap(listOf("/bin/sh", "-c", "sleep 8; exit 7"), files.newFile())
        val group = assertNotNull(wrapped)
        val process = ProcessBuilder(argv).apply { environment()["PATH"] = directory.path + ":" + System.getenv("PATH") }.start()
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS))
            assertEquals(7, process.exitValue(), "the script ran to its own end, past the first owner checks")
        } finally {
            group.terminate()
            group.close()
            process.destroyForcibly()
        }
    }

    private fun awaitProcess(pidFile: File): ProcessHandle {
        waitFor { pidFile.isFile && pidFile.length() > 0L }
        return ProcessHandle.of(pidFile.readText().trim().toLong()).orElseThrow()
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(OWNER_EXIT_TIMEOUT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() - deadline < 0L) { "Timed out waiting for the Unix capture process" }
            Thread.sleep(OWNER_EXIT_POLL_MS)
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
