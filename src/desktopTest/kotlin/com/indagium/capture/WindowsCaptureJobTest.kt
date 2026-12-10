package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WINDOWS_TEST_WAIT_SECONDS = 15L
private const val WINDOWS_TEST_POLL_MS = 50L

class WindowsCaptureJobTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun windowsArgumentsKeepSpacesQuotesAndTrailingBackslashes() {
        assertEquals("\"\"", quoteWindowsCaptureArgument(""))
        assertEquals("\"two words\"", quoteWindowsCaptureArgument("two words"))
        assertEquals("\"a\\\"b\"", quoteWindowsCaptureArgument("a\"b"))
        assertEquals("\"C:\\two words\\\\\"", quoteWindowsCaptureArgument("C:\\two words\\"))
    }

    @Test
    fun aWindowsVideoScriptReceivesStopInputAndItsOriginalArguments() {
        assumeTrue(WindowsCaptureJob.supported)
        val directory = files.newFolder("capture with spaces")
        val script = File(directory, "capture script.ps1").apply {
            writeText(
                """
                ${'$'}ErrorActionPreference = 'Stop'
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

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WINDOWS_TEST_WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for the Windows capture process" }
            Thread.sleep(WINDOWS_TEST_POLL_MS)
        }
    }
}
