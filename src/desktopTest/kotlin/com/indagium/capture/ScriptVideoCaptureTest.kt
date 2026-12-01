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

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for a condition" }
            Thread.sleep(POLL_MS)
        }
    }
}
