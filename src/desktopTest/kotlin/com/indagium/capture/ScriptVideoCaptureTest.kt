package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val WAIT_MS = 10_000L
private const val POLL_MS = 20L

/** The start time of a script video while it is recording: the launch time until the script reports its first frame, then that time. */
class ScriptVideoCaptureTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun theCurrentStartIsTheLaunchTimeUntilTheScriptReportsItsFirstFrameAndThenThatTime() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply {
            writeText(
                "printf 'x' > \"\${1#--output=}\"\n" +
                    "sleep 1\n" +
                    "printf '%s' \"\$(( \$(date +%s) * 1000 ))\" > \"\$INDAGIUM_VIDEO_START_TIME_FILE\"\n" +
                    "IFS= read -r stop\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            assertEquals(recorder.launchedAtEpochMs, recorder.currentStartEpochMs(), "nothing reported yet")
            assertFalse(recorder.firstFrameReported)

            // The script reports its first frame a second after it was launched.
            val reported = File(recorder.file.path + ".start-time")
            waitFor { runCatching { reported.readText().trim().toLong() }.isSuccess }
            val value = reported.readText().trim().toLong()

            waitFor { recorder.currentStartEpochMs() != recorder.launchedAtEpochMs }
            assertEquals(value, recorder.currentStartEpochMs())
            assertNotEquals(recorder.launchedAtEpochMs, value)
            assertTrue(recorder.firstFrameReported)
            val result = recorder.finish()
            assertEquals(value, result.videoStartEpochMs, "the final start is the same value")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun theExitCodeIsKnownOnlyOnceTheScriptHasEndedAndTheTailKeepsTheNewestStderr() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // A banner longer than the part of stderr that is kept from the start, then the reason the script stops.
        val script = File(directory, "video.sh").apply {
            writeText(
                "IFS= read -r go\n" +
                    "i=0; while [ \$i -lt 60 ]; do echo 'banner line that is long enough to fill the first kilobytes of stderr' >&2; i=\$((i+1)); done\n" +
                    "echo 'camera not found' >&2\n" +
                    "exit 3\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "go"),
            File(directory, "log.txt"),
        )
        try {
            assertEquals(null, recorder.exitCodeIfExited(), "still waiting for its input")
            assertEquals("", recorder.diagnosticsTail())
            recorder.finish().also { assertTrue(it.message.startsWith("Video script exited with code 3."), it.message) }
            assertEquals(3, recorder.exitCodeIfExited())
            val tail = recorder.diagnosticsTail()
            assertTrue(tail.endsWith("camera not found"), tail)
            assertTrue(tail.length <= 600, "length ${tail.length}")
            assertTrue(recorder.diagnosticsTail(maxChars = 20).endsWith("camera not found") && recorder.diagnosticsTail(20).length <= 20)
        } finally {
            recorder.finish()
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for a condition" }
            Thread.sleep(POLL_MS)
        }
    }
}
