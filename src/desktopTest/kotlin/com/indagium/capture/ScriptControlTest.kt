package com.indagium.capture

import com.indagium.ui.hostControlCommandRunner
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_SECONDS = 15L

class ScriptControlTest {
    @get:Rule val files = TemporaryFolder()

    private val describeJson = """{"screen":[1280,720],"keys":["HOME","BACK","ENTER"],"actions":["tap","swipe","key","text","screenshot"]}"""

    /** A script that appends each run's argv (one line, arguments joined by '|') to `argv.log` and then runs [body]. */
    private fun script(body: String = ""): File {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        File(directory, "describe.json").writeText(describeJson)
        return File(directory, "control.sh").apply {
            writeText(
                "d=\$(dirname \"\$0\")\n" +
                    "line=''\nfor a in \"\$@\"; do line=\"\$line|\$a\"; done\n" +
                    "printf '%s\\n' \"\$line\" >> \"\$d/argv.log\"\n" +
                    "case \"\$*\" in *--action=describe*) cat \"\$d/describe.json\"; exit 0;; esac\n" +
                    body,
            )
        }
    }

    private fun control(script: File, timeoutSeconds: Int = 10, parameters: List<CaptureScriptParameter> = emptyList(), onPending: (Int) -> Unit = {}) =
        ScriptControl(
            ScriptControlConfiguration("c", "Control", CaptureScript(script.path), parameters, timeoutSeconds),
            hostControlCommandRunner(), onPending,
        )

    private fun argvLog(script: File): List<String> =
        File(script.parentFile, "argv.log").takeIf(File::isFile)?.readLines().orEmpty()

    private fun <T> CompletableFuture<T>.await(): T = get(WAIT_SECONDS, TimeUnit.SECONDS)

    @Test
    fun describeRunsTheScriptWithTheActionAndParsesItsAnswer() {
        val script = script()
        control(script, parameters = listOf(CaptureScriptParameter("device", "front panel"))).use { control ->
            val capabilities = control.describe().await().getOrThrow()
            assertEquals(1280, capabilities.screenWidth)
            assertEquals(720, capabilities.screenHeight)
            assertEquals(listOf("HOME", "BACK", "ENTER"), capabilities.keys)
            assertEquals(ScriptControlAction.entries.toSet(), capabilities.actions)
        }
        assertEquals(listOf("|--device=front panel|--action=describe"), argvLog(script))
    }

    @Test
    fun everyActionPassesItsValuesAsSeparateArgvEntries() {
        val script = script("exit 0\n")
        control(script).use { control ->
            assertTrue(control.tap(10, 20).await().ok)
            assertTrue(control.swipe(1, 2, 3, 4, 250).await().ok)
            assertTrue(control.key("HOME").await().ok)
            assertTrue(control.text("hello world; \$(rm -rf x) \"quoted\"").await().ok)
            assertTrue(control.screenshot(File("/tmp/some dir/shot.png")).await().ok)
        }
        assertEquals(
            listOf(
                "|--action=tap|--x=10|--y=20",
                "|--action=swipe|--x1=1|--y1=2|--x2=3|--y2=4|--duration-ms=250",
                "|--action=key|--key=HOME",
                "|--action=text|--text=hello world; \$(rm -rf x) \"quoted\"",
                "|--action=screenshot|--output=/tmp/some dir/shot.png",
            ),
            argvLog(script),
        )
    }

    @Test
    fun aFailureReportsStderrFirstThenStdoutThenTheExitCodeCappedAt4Kb() {
        val withStderr = script("echo 'out text'; echo 'bad things' >&2; exit 3\n")
        // The message is Indagium's own; what the script wrote is kept apart (an AI only gets it as untrusted data).
        control(withStderr).use {
            val result = it.tap(1, 1).await()
            assertEquals("The control script exited with code 3.", result.error)
            assertEquals("bad things", result.errorOutput)
            assertEquals("The control script exited with code 3. bad things", result.shownError)
        }
        val stdoutOnly = script("echo 'only out'; exit 4\n")
        control(stdoutOnly).use { assertEquals("only out", it.tap(1, 1).await().errorOutput) }
        val silent = script("exit 5\n")
        control(silent).use {
            val result = it.tap(1, 1).await()
            assertEquals("The control script exited with code 5.", result.error)
            assertNull(result.errorOutput)
        }
        val long = script("head -c 10000 /dev/zero | tr '\\0' 'x' >&2; exit 1\n")
        control(long).use { assertEquals(SCRIPT_CONTROL_ERROR_CHARS, it.tap(1, 1).await().errorOutput?.length) }
        val missing = ScriptControl(ScriptControlConfiguration("c", "Control", CaptureScript("/does/not/exist.sh")), hostControlCommandRunner())
        missing.use { assertTrue(it.tap(1, 1).await().error.orEmpty().contains("not found")) }
    }

    @Test
    fun aTimeoutKillsTheScriptAndItsChild() {
        val script = script("sleep 60 &\necho \$! > \"\$d/child.pid\"\nwait\n")
        val started = System.nanoTime()
        val result = control(script, timeoutSeconds = 1).use { it.tap(1, 1).await() }
        assertEquals("The control script timed out after 1 s.", result.error)
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 10, "the 60 s sleep must not be waited for")
        val pid = File(script.parentFile, "child.pid").readText().trim().toLong()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) Thread.sleep(50)
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the child was left running")
    }

    @Test
    fun aWithdrawnActionNeverRunsAndARunningOneIsKilledWithItsChild() {
        // The first tap runs a long child; the second waits behind it in the queue.
        val script = script("case \"\$*\" in *--x=1*) sleep 60 & echo \$! > \"\$d/child.pid\"; wait;; esac\nexit 0\n")
        control(script, timeoutSeconds = 100).use { control ->
            val running = control.tap(1, 0)
            val queued = control.tap(2, 0)
            val pidFile = File(script.parentFile, "child.pid")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (!pidFile.isFile && System.nanoTime() < deadline) Thread.sleep(20)
            val pid = pidFile.readText().trim().toLong()

            // What a caller that stops waiting (a timeout, an interrupted step) does to its action.
            assertTrue(queued.cancel(true))
            assertTrue(running.cancel(true))

            val gone = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < gone) Thread.sleep(50)
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the running action's child was killed")
            // The lane goes on: a later action runs, and the withdrawn one never did.
            assertTrue(control.tap(3, 0).await().ok)
            assertEquals(0, control.pendingCount)
        }
        assertEquals(listOf("|--action=tap|--x=1|--y=0", "|--action=tap|--x=3|--y=0"), argvLog(script))
    }

    @Test
    fun aQueuedGestureWhosePictureEndedMeanwhileNeverRuns() {
        // The first tap runs for a moment; the second waits behind it, aimed at a picture that stops being the screen meanwhile.
        val script = script("case \"\$*\" in *--x=1*) sleep 0.5;; esac\nexit 0\n")
        var pictureEnded = false
        control(script).use { control ->
            val running = control.tap(1, 0)
            val queued = control.tap(2, 0) { if (pictureEnded) "The picture ended." else null }
            val swipe = control.swipe(3, 0, 4, 0, 100) { if (pictureEnded) "The picture ended." else null }
            pictureEnded = true
            assertTrue(running.await().ok)
            assertEquals("The picture ended.", queued.await().error)
            assertEquals("The picture ended.", swipe.await().error)
            assertTrue(control.tap(5, 0) { null }.await().ok, "a gesture still aimed right runs")
        }
        assertEquals(listOf("|--action=tap|--x=1|--y=0", "|--action=tap|--x=5|--y=0"), argvLog(script))
    }

    @Test
    fun actionsRunOneAtATimeInSubmissionOrder() {
        val script = script("echo start >> \"\$d/seq.log\"\nsleep 0.2\necho end >> \"\$d/seq.log\"\n")
        control(script).use { control ->
            val futures = (1..4).map { control.tap(it, 0) }
            futures.forEach { assertTrue(it.await().ok) }
        }
        val log = argvLog(script)
        assertEquals((1..4).map { "|--action=tap|--x=$it|--y=0" }, log)
        // One at a time: a run ends before the next one starts.
        assertEquals(List(4) { listOf("start", "end") }.flatten(), File(script.parentFile, "seq.log").readLines())
    }

    @Test
    fun aFullQueueRefusesTheNextActionAndCloseFailsTheOnesWaiting() {
        val script = script("sleep 30\n")
        val pending = AtomicInteger()
        val control = control(script, timeoutSeconds = 60) { pending.set(it) }
        val accepted = (1..SCRIPT_CONTROL_QUEUE_LIMIT + 1).map { control.tap(it, 0) }
        val refused = control.tap(99, 0)
        assertTrue(refused.isDone, "a refused action answers at once")
        assertEquals(SCRIPT_CONTROL_BUSY, refused.await().error)
        assertEquals(SCRIPT_CONTROL_QUEUE_LIMIT + 1, control.pendingCount)
        assertEquals(SCRIPT_CONTROL_QUEUE_LIMIT + 1, pending.get())
        assertTrue(accepted.none { it.isDone })

        control.close()
        accepted.forEach { assertEquals("The control script was stopped.", it.await().error) }
        assertEquals(0, control.pendingCount)
        assertEquals("The control script was stopped.", control.tap(1, 1).await().error)
    }

    @Test
    fun invalidValuesNeverReachTheScript() {
        val script = script()
        control(script).use { control ->
            assertEquals(false, control.text("").await().ok)
            assertEquals(false, control.text("a\nb").await().ok)
            assertEquals(false, control.text("x".repeat(SCRIPT_CONTROL_MAX_TEXT_CHARS + 1)).await().ok)
            assertTrue(control.text("x".repeat(SCRIPT_CONTROL_MAX_TEXT_CHARS)).await().ok)
            assertEquals(false, control.key("home").await().ok)
            assertEquals(false, control.key("A B").await().ok)
            assertEquals(false, control.tap(-1, 0).await().ok)
        }
        // Only the one valid text reached the script (it exits 0 by falling off the end).
        assertEquals(1, argvLog(script).size)
    }

    @Test
    fun anOversizedDescribeAnswerIsRefused() {
        val script = script()
        File(script.parentFile, "describe.json").writeText("{\"actions\":[\"tap\"],\"pad\":\"" + "x".repeat(70_000) + "\"}")
        control(script).use { control ->
            assertTrue(control.describe().await().exceptionOrNull()?.message.orEmpty().contains("64 KB"))
        }
    }

    @Test
    fun theDescribeParserAcceptsTheContractAndExplainsEveryRefusal() {
        val ok = parseScriptControlCapabilities(describeJson).getOrThrow()
        assertEquals(1280 to 720, ok.screenWidth to ok.screenHeight)

        val keysOnly = parseScriptControlCapabilities("""{"actions":["key","unknown","key"],"keys":["HOME","HOME"]}""").getOrThrow()
        assertEquals(setOf(ScriptControlAction.KEY), keysOnly.actions)
        assertEquals(listOf("HOME"), keysOnly.keys, "duplicates dropped")
        assertNull(keysOnly.screenWidth)
        assertFalse(keysOnly.canTouch)

        val screenshotOnly = parseScriptControlCapabilities("""{"actions":["screenshot"]}""").getOrThrow()
        assertEquals(emptyList(), screenshotOnly.keys)
        val emptyKeys = parseScriptControlCapabilities("""{"actions":["key"],"keys":[]}""").getOrThrow()
        assertEquals(emptyList(), emptyKeys.keys)

        fun message(json: String) = parseScriptControlCapabilities(json).exceptionOrNull()?.message.orEmpty()
        assertTrue(message("").contains("empty"))
        assertTrue(message("not json").contains("not valid JSON"))
        assertTrue(message("[1]").contains("one JSON object"))
        assertTrue(message("{}").contains("no actions"))
        assertTrue(message("""{"actions":["bogus"]}""").contains("no actions"))
        assertTrue(message("""{"actions":["tap"]}""").contains("screen"))
        assertTrue(message("""{"actions":["swipe"],"screen":[0,720]}""").contains("screen"))
        assertTrue(message("""{"actions":["tap"],"screen":[16385,720]}""").contains("screen"))
        assertTrue(message("""{"actions":["tap"],"screen":[1,2,3]}""").contains("screen"))
        assertTrue(message("""{"actions":["key"]}""").contains("keys"))
        assertTrue(message("""{"actions":["key"],"keys":["home"]}""").contains("Key names"))
        assertTrue(message("""{"actions":["key"],"keys":["${"A".repeat(33)}"]}""").contains("Key names"))
        val many = (1..65).joinToString(",") { "\"K$it\"" }
        assertTrue(message("""{"actions":["key"],"keys":[$many]}""").contains("limit is 64"))
    }

    @Test
    fun theConfigurationRefusesReservedNamesAndBadTimeouts() {
        val base = ScriptControlConfiguration("c", "Control", CaptureScript("/x/control.sh"))
        assertNull(base.validationMessage())
        listOf("action", "x", "y", "x1", "y1", "x2", "y2", "duration-ms", "key", "text", "output", "KEY").forEach {
            assertTrue(base.copy(parameters = listOf(CaptureScriptParameter(it, "v"))).validationMessage().orEmpty().contains("reserved"), it)
        }
        assertNull(base.copy(parameters = listOf(CaptureScriptParameter("device", "v"))).validationMessage())
        assertTrue(base.copy(timeoutSeconds = 0).validationMessage().orEmpty().contains("timeout"))
        assertTrue(base.copy(timeoutSeconds = 121).validationMessage().orEmpty().contains("timeout"))
        assertNull(base.copy(timeoutSeconds = 120).validationMessage())
        assertTrue(base.copy(name = " ").validationMessage().orEmpty().contains("name"))
        assertTrue(base.copy(script = CaptureScript("")).validationMessage().orEmpty().contains("script"))
    }
}
