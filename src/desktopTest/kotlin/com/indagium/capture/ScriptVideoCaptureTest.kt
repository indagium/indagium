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

    @Test
    fun theLimitCheckStopsALookEarlyByWhatTheVideoWroteSinceTheLastOne() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply {
            writeText("printf '0123456789' > \"\${1#--output=}\"\nIFS= read -r stop\n")
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() == 10L }
            val limits = CaptureSettings(sessionLimitBytes = 20L, freeSpaceReserveBytes = 0L)
            assertEquals(null, recorder.storageLimitMessage(otherBytes = 4L, limits = limits), "16 of 20 bytes")
            // Writing 4 more bytes before the next look would reach the limit: stop now, not one look late.
            assertEquals("Capture reached the session storage limit.", recorder.storageLimitMessage(4L, limits, headroomBytes = 6L))
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aScriptThatKeepsWritingAfterStopIsEndedAtTheBytesTheLimitLeavesIt() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // Ignores the stop request and keeps writing, as a muxer flushing a long buffer might.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "printf 'x' > \"\$out\"\n" +
                    "IFS= read -r stop\n" +
                    "while :; do printf '0123456789' >> \"\$out\"; sleep 0.01; done\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() > 0L }
            val started = System.nanoTime()
            val result = recorder.finish { recorder.file.length() >= 200L }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(STORAGE_LIMIT_VIDEO_MESSAGE, result.message)
            assertEquals(recorder.file, result.video, "the video so far is kept")
            assertTrue(elapsedMs < SCRIPT_VIDEO_STOP_TIMEOUT_SECONDS * 1_000, "ended at the limit, not at the stop timeout ($elapsedMs ms)")
            assertTrue(recorder.exitCodeIfExited() != null, "the script was stopped")
            val size = recorder.file.length()
            assertTrue(size >= 200L, "size $size")
            Thread.sleep(100)
            assertEquals(size, recorder.file.length(), "nothing more is written")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aScriptStoppedAtTheLimitBeforeItWroteAnythingLeavesNoVideo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The log used the whole session budget: the video has no room at all, and this script has written nothing yet.
        val script = File(directory, "video.sh").apply { writeText("IFS= read -r stop\nsleep 30\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            val result = recorder.finish { recorder.storageLimitMessage(100L, CaptureSettings(sessionLimitBytes = 100L)) != null }
            assertEquals(null, result.video, "no file the tab or the manifest could point to")
            assertEquals(STORAGE_LIMIT_NO_VIDEO_MESSAGE, result.message)
            assertFalse(recorder.file.exists())
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun theFreeSpaceReserveCountsTheVideosGrowthSinceTheLastLook() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("printf 'x' > \"\${1#--output=}\"\nIFS= read -r stop\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() > 0L }
            val free = directory.usableSpace
            val limits = CaptureSettings(sessionLimitBytes = 0L, freeSpaceReserveBytes = free / 2)
            assertEquals(null, recorder.storageLimitMessage(0L, limits))
            assertEquals("Capture reached the free-space reserve.", recorder.storageLimitMessage(0L, limits, headroomBytes = free))
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aChildTheScriptLeftRunningIsStoppedAtStopAndWritesNoMore() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The encoder runs in the background and the script exits at Stop without stopping it (it gives up by itself after 15 s).
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "( i=0; while [ \$i -lt 300 ]; do printf 'x' >> \"\$out\"; sleep 0.05; i=\$((i+1)); done ) &\n" +
                    "IFS= read -r stop\n" +
                    "exit 0\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() > 2L }
            Thread.sleep(400) // the descendants are sampled while the script runs
            recorder.finish()
            val size = recorder.file.length()
            Thread.sleep(300)
            assertEquals(size, recorder.file.length(), "the background encoder was stopped with the script")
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
