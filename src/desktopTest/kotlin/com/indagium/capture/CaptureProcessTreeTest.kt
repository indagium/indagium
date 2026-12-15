package com.indagium.capture

import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val START_WAIT_MS = 15_000L

/** The shared capture cleanup must reap captured children even after their command parent exits on TERM. */
class CaptureProcessTreeTest {
    @get:Rule val files = TemporaryFolder()

    @Before
    fun posixOnly() = assumeFalse("this process-tree fixture uses POSIX shell", System.getProperty("os.name").lowercase().contains("win"))

    @Test
    fun forceKillsCapturedResistantDescendantAfterTheParentExits() {
        startTree(beforeGrandchild = "").use { process ->
            // Both run before the stop, so both are captured by its first list.
            val child = awaitPid("child")
            val grandchild = awaitPid("grandchild")

            process.terminate(Duration.ofMillis(250))
            assertFalse(isAlive(child), "the resistant child is killed after the grace period")
            assertFalse(isAlive(grandchild), "a captured grandchild cannot outlive the parent")
        }
    }

    @Test
    fun forceKillsWhatAResistantChildStartsDuringTheGracePeriod() {
        val go = File(files.root, "go")
        startTree(beforeGrandchild = "while [ ! -f '${go.path}' ]; do sleep 0.05; done").use { process ->
            val child = awaitPid("child")
            // The child starts its grandchild only once the parent is gone: after the first list, inside the grace period.
            val parent = ProcessHandle.of(awaitPid("parent")).orElseThrow()
            val starter = parent.onExit().thenRun { go.createNewFile() }

            process.terminate(Duration.ofSeconds(3))
            starter.join()
            assertTrue(pidFile("grandchild").isFile, "the grandchild started during the grace period")
            assertFalse(isAlive(child), "the resistant child is killed after the grace period")
            assertFalse(isAlive(awaitPid("grandchild")), "a grandchild started after the stop began cannot outlive it")
        }
    }

    /** A parent that exits on TERM, a child that ignores it, and a grandchild that inherits that; each writes its process id. */
    private fun startTree(beforeGrandchild: String): RunningCaptureProcess {
        val grandchild = script("grandchild", "exec sleep 30")
        val child = script("child", "trap '' TERM", beforeGrandchild, "/bin/sh '${grandchild.path}' &", "wait")
        val parent = script("parent", "trap 'exit 0' TERM", "/bin/sh '${child.path}' &", "wait")
        return ProcessBuilderCaptureRunner().start(CaptureProcessSpec(listOf("/bin/sh", parent.path)))
    }

    private fun script(name: String, vararg lines: String): File {
        val ready = pidFile(name).path
        // The id appears whole or not at all, and only after the script's first line (its trap) has run.
        val publish = "echo $$ > '$ready.part' && mv '$ready.part' '$ready'"
        val body = if (lines.size == 1) listOf(publish) + lines else listOf(lines.first(), publish) + lines.drop(1)
        return File(files.root, "$name.sh").apply { writeText(body.joinToString("\n", postfix = "\n")) }
    }

    private fun pidFile(name: String) = File(files.root, "$name.pid")

    private fun awaitPid(name: String): Long {
        val deadline = System.nanoTime() + Duration.ofMillis(START_WAIT_MS).toNanos()
        while (!pidFile(name).isFile) {
            check(System.nanoTime() < deadline) { "the $name did not start" }
            Thread.sleep(10)
        }
        return pidFile(name).readText().trim().toLong()
    }

    private fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
}
