package com.indagium.capture

import com.indagium.ui.hostControlCommandRunner
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WINDOWS_TEST_WAIT_SECONDS = 15L
private const val WINDOWS_TEST_POLL_MS = 50L

/** Texts an AI or a person may type on a target. */
private val QUOTED_TEXTS = listOf("a\" --output=\"C:\\x", "\"whole\"", "say \"hi\"", "plain\"", "back\\\"slash", "\"", "two words")

/** A separate JVM that can be killed without running Stop. */
internal object WindowsCaptureOwnerProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val script = File(args[0])
        val output = script.resolveSibling("capture.mkv")
        val command = CaptureScript(script.path).command(listOf(CaptureScriptParameter("output", output.path)))
        val launcher = WindowsCaptureJob.processBuilder(command.argv)
            .directory(command.workingDirectory)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        script.resolveSibling("launcher.pid").writeText(launcher.pid().toString())
        if (args[1].toBooleanStrict()) {
            check(launcher.inputStream.bufferedReader().use { it.readLine() } == "0")
            script.resolveSibling("job-draining").createNewFile()
        }
        System.`in`.read()
    }
}

class WindowsCaptureJobTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun windowsArgumentsKeepSpacesQuotesAndTrailingBackslashes() {
        assertEquals("\"\"", quoteWindowsCaptureArgument(""))
        assertEquals("\"two words\"", quoteWindowsCaptureArgument("two words"))
        assertEquals("\"a\\\"b\"", quoteWindowsCaptureArgument("a\"b"))
        assertEquals("\"C:\\two words\\\\\"", quoteWindowsCaptureArgument("C:\\two words\\"))
    }

    /** What Java's Windows launcher makes of [argv] (it quotes spaces, never an inner quote), split again the way a program splits it. */
    private fun argumentsAProgramSees(argv: List<String>): List<String> {
        val line = argv.joinToString(" ") { argument ->
            val quoted = argument.length >= 2 && argument.startsWith('"') && argument.endsWith('"')
            if (quoted || argument.none { it.isWhitespace() }) argument else "\"$argument${argument.takeLastWhile { it == '\\' }}\""
        }
        val seen = mutableListOf(StringBuilder())
        var inQuotes = false
        var index = 0
        while (index < line.length) {
            val backslashes = line.drop(index).takeWhile { it == '\\' }.length
            index += backslashes
            val beforeQuote = line.getOrNull(index) == '"'
            seen.last().append("\\".repeat(if (beforeQuote) backslashes / 2 else backslashes))
            when {
                index == line.length -> Unit
                beforeQuote && backslashes % 2 == 1 -> seen.last().append('"')
                beforeQuote -> inQuotes = !inQuotes
                line[index] == ' ' && !inQuotes -> seen += StringBuilder()
                else -> seen.last().append(line[index])
            }
            index++
        }
        return seen.map { it.toString() }
    }

    @Test
    fun aQuoteInAnArgumentCannotStartAnotherArgumentOnWindows() {
        val argv = listOf("powershell.exe", "-File", "C:\\my scripts\\control.ps1") + QUOTED_TEXTS.map { "--text=$it" } + QUOTED_TEXTS + "C:\\a folder\\"
        assertEquals(argv, argumentsAProgramSees(processBuilderArguments(argv, windows = true)))
        assertEquals(argv, processBuilderArguments(argv, windows = false))
    }

    @Test
    fun aWindowsControlScriptReceivesQuotesAsTyped() {
        assumeTrue(WindowsCaptureJob.supported)
        val directory = files.newFolder("control with spaces")
        val log = File(directory, "arguments.txt")
        val script = File(directory, "control script.ps1").apply {
            writeText("[IO.File]::WriteAllLines((Join-Path ${'$'}PSScriptRoot 'arguments.txt'), [string[]]${'$'}args)")
        }
        QUOTED_TEXTS.forEach { text ->
            ScriptControl(ScriptControlConfiguration("c", "Control", CaptureScript(script.path)), hostControlCommandRunner()).use { control ->
                val result = control.text(text).get(WINDOWS_TEST_WAIT_SECONDS, TimeUnit.SECONDS)
                assertTrue(result.ok, result.shownError)
            }
            assertEquals(listOf("--action=text", "--text=$text"), log.readLines())
        }
    }

    @Test
    fun aFailingWindowsLogScriptLeavesNoHelperOrStatusBytesInTheLog() {
        assumeTrue(WindowsCaptureJob.supported)
        val directory = files.newFolder("log with spaces")
        val script = File(directory, "log script.ps1").apply {
            writeText(
                """
                ${'$'}ErrorActionPreference = 'Stop'
                [Console]::Out.Write('first row')
                ${'$'}exe = Join-Path ${'$'}PSHOME 'powershell.exe'
                ${'$'}left = Start-Process -FilePath ${'$'}exe -ArgumentList '-NoProfile -Command Start-Sleep 30' -NoNewWindow -PassThru
                [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'helper.pid'), [string]${'$'}left.Id)
                [Console]::Out.Write(' last row')
                [Console]::Error.WriteLine('collector failed')
                exit 7
                """.trimIndent(),
            )
        }
        var log: File? = null
        val capture = ScriptLogCapture(writesReceipts = false)
        val result = java.util.concurrent.CompletableFuture.supplyAsync {
            capture.record(
                CaptureScript(script.path).command(emptyList()), directory, "log", CaptureSettings(freeSpaceReserveBytes = 0),
                onStarted = { log = it }, onOutput = null, shouldStopForMemory = { false },
            )
        }
        try {
            assertEquals("Capture script exited with code 7. collector failed", result.get(WINDOWS_TEST_WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals("first row last row", requireNotNull(log).readText())
            val pid = File(directory, "helper.pid").readText().trim().toLong()
            waitFor { !ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
        } finally {
            capture.close()
        }
    }

    @Test
    fun aWindowsVideoScriptReceivesStopInputAndItsOriginalArguments() {
        assumeTrue(WindowsCaptureJob.supported)
        val directory = files.newFolder("capture with spaces")
        val script = File(directory, "capture script.ps1").apply {
            writeText(
                """
                ${'$'}ErrorActionPreference = 'Stop'
                if (${'$'}env:INDAGIUM_CAPTURE_JOB_OWNER) { throw 'The launcher passed its private owner variable to the script' }
                ${'$'}label = ${'$'}args[0].Substring('--label='.Length)
                ${'$'}out = ${'$'}args[1].Substring('--output='.Length)
                ${'$'}stop = [Console]::ReadLine()
                [IO.File]::WriteAllText(${'$'}out, "${'$'}label projects ${'$'}stop")
                """.trimIndent(),
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration(
                "camera", "Camera", CaptureScript(script.path),
                parameters = listOf(CaptureScriptParameter("label", "camera two\\")),
                stopInput = "stop now",
            ),
            File(directory, "capture log.txt"),
        )
        val result = recorder.finish()
        assertEquals(recorder.file, result.video, result.message)
        assertEquals("camera two\\ projects stop now", recorder.file.readText())
    }

    @Test
    fun windowsStopTerminatesTheEncoderAfterItsScriptExits() {
        assumeTrue(WindowsCaptureJob.supported)
        val directory = files.newFolder("background encoder")
        val parentPid = File(directory, "script.pid")
        val encoderPid = File(directory, "encoder.pid")
        File(directory, "encoder script.ps1").writeText(
            """
            ${'$'}ErrorActionPreference = 'Stop'
            while (${'$'}true) {
                [IO.File]::AppendAllText(${'$'}env:CAPTURE_TEST_OUTPUT, 'x')
                Start-Sleep -Milliseconds 100
            }
            """.trimIndent(),
        )
        val script = File(directory, "launcher script.ps1").apply {
            writeText(
                """
                ${'$'}ErrorActionPreference = 'Stop'
                ${'$'}env:CAPTURE_TEST_OUTPUT = ${'$'}args[0].Substring('--output='.Length)
                ${'$'}executable = Join-Path ${'$'}PSHOME 'powershell.exe'
                ${'$'}arguments = '-NoLogo -NoProfile -NonInteractive -File "' + (Join-Path ${'$'}PSScriptRoot 'encoder script.ps1') + '"'
                ${'$'}info = [Diagnostics.ProcessStartInfo]::new(${'$'}executable, ${'$'}arguments)
                ${'$'}info.UseShellExecute = ${'$'}false
                ${'$'}info.CreateNoWindow = ${'$'}true
                ${'$'}encoder = [Diagnostics.Process]::Start(${'$'}info)
                [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'script.pid'), [string]${'$'}PID)
                [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'encoder.pid'), [string]${'$'}encoder.Id)
                """.trimIndent(),
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path)),
            File(directory, "capture log.txt"),
        )
        var encoder: ProcessHandle? = null
        try {
            waitFor { parentPid.length() > 0L && encoderPid.length() > 0L && recorder.file.length() > 0L }
            encoder = ProcessHandle.of(encoderPid.readText().trim().toLong()).orElseThrow()
            val parent = parentPid.readText().trim().toLong()
            waitFor { !ProcessHandle.of(parent).map { it.isAlive }.orElse(false) }
            assertTrue(encoder.isAlive)
            assertNull(recorder.exitCodeIfExited(), "the launcher owns the job after the script exits")
            waitFor { recorder.writingNow() }
            assertNull(recorder.scriptEndedCode(), "an encoder the script left still writes the video")
            Thread.sleep(VIDEO_ENDED_QUIET_MS / 2)
            assertNull(recorder.scriptEndedCode(), "an encoder that keeps writing keeps the video live")

            val result = recorder.finish { true }

            assertNull(result.video, result.message)
            waitFor { !encoder.isAlive }
            val stoppedLength = recorder.file.length()
            Thread.sleep(300L)
            assertEquals(stoppedLength, recorder.file.length())
        } finally {
            encoder?.takeIf { it.isAlive }?.destroyForcibly()
            recorder.finish()
        }
    }

    @Test
    fun aWindowsProcessTheScriptLeftRunningMakesTheVideoUnconfirmedAtTimeout() {
        assumeTrue(WindowsCaptureJob.supported)
        // What a script that starts the adb server leaves behind.
        val (recorder, left) = scriptThatLeaves("Start-Sleep -Seconds 60")
        try {
            waitFor { !recorder.writingNow() }
            assertTrue(recorder.stillWriting(), "the job is still live for Stop")
            assertTrue(left.isAlive)
            assertNull(recorder.exitCodeIfExited())
            // The Video tile learns the script ended (and with what) once the video is quiet a while, although the helper keeps the
            // launcher running.
            waitFor { recorder.scriptEndedCode() != null }
            assertEquals(0, recorder.scriptEndedCode())

            val result = recorder.finish()

            assertNull(result.video, result.message)
            assertTrue(result.message.contains("did not finish after Stop"), result.message)
            assertEquals("finished video", recorder.file.readText())
            waitFor { !left.isAlive }
        } finally {
            left.takeIf { it.isAlive }?.destroyForcibly()
            recorder.finish()
        }
    }

    @Test
    fun windowsStopWaitsForAnEncoderThatTemporarilyClosesItsOutput() {
        assumeTrue(WindowsCaptureJob.supported)
        val (recorder, left) = scriptThatLeaves(
            """
            [IO.File]::AppendAllText(${'$'}env:CAPTURE_TEST_OUTPUT, ' first batch')
            [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'left.ready'), 'x')
            while (!(Test-Path (Join-Path ${'$'}PSScriptRoot 'left.resume'))) { Start-Sleep -Milliseconds 50 }
            [IO.File]::AppendAllText(${'$'}env:CAPTURE_TEST_OUTPUT, ' final batch')
            """.trimIndent(),
            waitForReady = true,
        )
        val resume = thread {
            Thread.sleep(2_000L)
            File(recorder.file.parentFile, "left.resume").writeText("x")
        }
        try {
            val result = recorder.finish()

            assertEquals(recorder.file, result.video, result.message)
            assertEquals("finished video first batch final batch", recorder.file.readText())
            assertTrue(!left.isAlive, "the encoder finished before Stop returned")
        } finally {
            resume.join()
            left.takeIf { it.isAlive }?.destroyForcibly()
            recorder.finish()
        }
    }

    @Test
    fun aWindowsProcessTheScriptLeftThatHoldsTheVideoOpenIsNeverTakenAsDone() {
        assumeTrue(WindowsCaptureJob.supported)
        // An encoder that has written nothing for a while but has not closed its file.
        val (recorder, left) = scriptThatLeaves(
            """
            ${'$'}held = [IO.File]::Open(${'$'}env:CAPTURE_TEST_OUTPUT, 'Append', 'Write', 'ReadWrite')
            [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'left.ready'), 'x')
            Start-Sleep -Seconds 60
            """.trimIndent(),
            waitForReady = true,
        )
        try {
            val result = recorder.finish()

            assertNull(result.video, result.message)
            waitFor { !left.isAlive }
        } finally {
            left.takeIf { it.isAlive }?.destroyForcibly()
            recorder.finish()
        }
    }

    @Test
    fun aWindowsCaptureStopsWhenItsOwnerIsKilledWhileTheScriptRuns() {
        assertOwnerExitStopsCapture(keepScriptAlive = true)
    }

    @Test
    fun aWindowsCaptureStopsWhenItsOwnerIsKilledWhileTheJobDrains() {
        assertOwnerExitStopsCapture(keepScriptAlive = false)
    }

    private fun assertOwnerExitStopsCapture(keepScriptAlive: Boolean) {
        assumeTrue(WindowsCaptureJob.supported)
        val directory = files.newFolder()
        val script = backgroundVideoScript(directory, "Start-Sleep -Seconds 60", keepScriptAlive)
        val java = File(System.getProperty("java.home"), "bin/java.exe")
        // Keep the Gradle test classpath out of the Windows process command line.
        val classpath = System.getProperty("java.class.path").replace('\\', '/')
        val javaArgs = File(directory, "java.args").apply { writeText("-cp\n\"$classpath\"\n") }
        val owner = ProcessBuilder(
            java.path, "@${javaArgs.absolutePath}", "-Djava.io.tmpdir=${directory.absolutePath}", WindowsCaptureOwnerProbe::class.java.name,
            script.absolutePath, (!keepScriptAlive).toString(),
        ).redirectErrorStream(true).redirectOutput(File(directory, "owner.log")).start()
        var launcher: ProcessHandle? = null
        var encoder: ProcessHandle? = null
        try {
            val runningLauncher = awaitProcess(directory, "launcher.pid").also { launcher = it }
            val runningEncoder = awaitProcess(directory, "left.pid").also { encoder = it }
            val scriptPid = File(directory, "script.pid")
            val draining = File(directory, "job-draining")
            waitFor { scriptPid.length() > 0L && (keepScriptAlive || draining.isFile) }
            val scriptProcess = ProcessHandle.of(scriptPid.readText().trim().toLong()).orElse(null)
            assertEquals(keepScriptAlive, scriptProcess?.isAlive == true)
            assertTrue(runningLauncher.isAlive)
            assertTrue(runningEncoder.isAlive)

            owner.destroyForcibly()
            assertTrue(owner.waitFor(WINDOWS_TEST_WAIT_SECONDS, TimeUnit.SECONDS))

            waitFor { !runningLauncher.isAlive && !runningEncoder.isAlive && scriptProcess?.isAlive != true }
        } finally {
            val ownedLauncher = launcher ?: owner.children().use { it.findFirst().orElse(null) }
            if (owner.isAlive) owner.destroyForcibly()
            ownedLauncher?.takeIf { it.isAlive }?.destroyForcibly()
            encoder?.takeIf { it.isAlive }?.destroyForcibly()
            // Windows keeps the extracted executable locked until the launcher exits.
            waitFor { !owner.isAlive && ownedLauncher?.isAlive != true && encoder?.isAlive != true }
        }
    }

    private fun awaitProcess(directory: File, pidFile: String): ProcessHandle {
        val file = File(directory, pidFile)
        waitFor { file.length() > 0L }
        return ProcessHandle.of(file.readText().trim().toLong()).orElseThrow()
    }

    /** A script that writes a whole video, starts [leftScript] in the background and exits; returns once only that process is left. */
    private fun scriptThatLeaves(leftScript: String, waitForReady: Boolean = false): Pair<ScriptVideoCapture, ProcessHandle> {
        val directory = files.newFolder("left process")
        val parentPid = File(directory, "script.pid")
        val leftPid = File(directory, "left.pid")
        val script = backgroundVideoScript(directory, leftScript, keepScriptAlive = false)
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path)),
            File(directory, "capture log.txt"),
        )
        waitFor { parentPid.length() > 0L && leftPid.length() > 0L && (!waitForReady || File(directory, "left.ready").exists()) }
        val left = ProcessHandle.of(leftPid.readText().trim().toLong()).orElseThrow()
        val parent = parentPid.readText().trim().toLong()
        waitFor { !ProcessHandle.of(parent).map { it.isAlive }.orElse(false) }
        return recorder to left
    }

    private fun backgroundVideoScript(directory: File, leftScript: String, keepScriptAlive: Boolean): File {
        File(directory, "left script.ps1").writeText("${'$'}ErrorActionPreference = 'Stop'\n$leftScript")
        return File(directory, "launcher script.ps1").apply {
            writeText(
                """
                ${'$'}ErrorActionPreference = 'Stop'
                ${'$'}env:CAPTURE_TEST_OUTPUT = ${'$'}args[0].Substring('--output='.Length)
                [IO.File]::WriteAllText(${'$'}env:CAPTURE_TEST_OUTPUT, 'finished video')
                ${'$'}executable = Join-Path ${'$'}PSHOME 'powershell.exe'
                ${'$'}arguments = '-NoLogo -NoProfile -NonInteractive -File "' + (Join-Path ${'$'}PSScriptRoot 'left script.ps1') + '"'
                ${'$'}info = [Diagnostics.ProcessStartInfo]::new(${'$'}executable, ${'$'}arguments)
                ${'$'}info.UseShellExecute = ${'$'}false
                ${'$'}info.CreateNoWindow = ${'$'}true
                ${'$'}left = [Diagnostics.Process]::Start(${'$'}info)
                [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'script.pid'), [string]${'$'}PID)
                [IO.File]::WriteAllText((Join-Path ${'$'}PSScriptRoot 'left.pid'), [string]${'$'}left.Id)
                ${if (keepScriptAlive) "Start-Sleep -Seconds 60" else ""}
                """.trimIndent(),
            )
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WINDOWS_TEST_WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the Windows capture process" }
            Thread.sleep(WINDOWS_TEST_POLL_MS)
        }
    }
}
