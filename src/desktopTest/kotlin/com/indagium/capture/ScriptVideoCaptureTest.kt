package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
            val cpu = ManagementFactory.getThreadMXBean()
            val cpuBefore = cpu.currentThreadCpuTime
            val result = recorder.finish()
            val cpuMs = (cpu.currentThreadCpuTime - cpuBefore) / 1_000_000
            val size = recorder.file.length()
            Thread.sleep(300)
            assertEquals(size, recorder.file.length(), "the background encoder was stopped with the script")
            // The script exited at once, its encoder wrote on to the deadline: the video was never finished.
            assertEquals(null, result.video, result.message)
            assertTrue(result.message.contains("did not finish after Stop"), result.message)
            assertTrue(cpuMs < 1_500, "Stop waited for the encoder without spinning: $cpuMs ms of CPU")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun anEncoderAWrapperLeftBeforeItWasEverSeenIsStillWaitedForAndStopped() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The wrapper starts the encoder through a subshell that exits at once, then exits too: the encoder is re-parented before any
        // descendant sample could see it. It writes the video through its redirected stdout, so its command line never names the file.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "( sh -c 'i=0; while [ \$i -lt 300 ]; do printf x; sleep 0.05; i=\$((i+1)); done' > \"\$out\" & )\n" +
                    "exit 0\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() > 4L }
            val result = recorder.finish()
            val size = recorder.file.length()
            Thread.sleep(300)
            assertEquals(size, recorder.file.length(), "the encoder the wrapper left was stopped")
            assertTrue(result.message.contains("did not finish after Stop"), "it was still writing the video: ${result.message}")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aScriptFinishingItsVideoIsStoppedALookBeforeTheSessionLimit() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // Ignores the stop request and flushes on, 40 bytes every 20 ms.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "printf 'x' > \"\$out\"\n" +
                    "IFS= read -r stop\n" +
                    "while :; do printf '0123456789012345678901234567890123456789' >> \"\$out\"; sleep 0.02; done\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        val limits = CaptureSettings(sessionLimitBytes = 1_200L)
        val headrooms = mutableListOf<Long>()
        val observedSizes = mutableListOf<Long>()
        try {
            waitFor { recorder.file.length() > 0L }
            val result = recorder.finish { headroom ->
                headrooms += headroom
                observedSizes += recorder.file.length()
                recorder.storageLimitMessage(0L, limits, headroomBytes = headroom) != null
            }
            assertEquals(STORAGE_LIMIT_VIDEO_MESSAGE, result.message)
            assertTrue(headrooms.max() > 0L, "each look is told how much the video grew between looks: $headrooms")
            assertTrue(
                recorder.file.length() <= limits.sessionLimitBytes,
                "The flush reached ${recorder.file.length()} bytes after checking sizes and headroom ${observedSizes.zip(headrooms)}",
            )
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aProgramThatOnlyReadsTheVideoIsNeitherWaitedForNorStopped() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/tail").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply {
            writeText("out=\"\${1#--output=}\"\nprintf 'frames' > \"\$out\"\nIFS= read -r stop\nexit 0\n")
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        // Someone follows the growing video (a player, tail -f): started after the launch, by this user, naming the file.
        var reader: Process? = null
        try {
            waitFor { recorder.file.length() > 0L }
            reader = ProcessBuilder("/usr/bin/tail", "-f", recorder.file.path).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            Thread.sleep(200)
            val started = System.nanoTime()
            val result = recorder.finish()
            val waitedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals("Video saved", result.message)
            assertTrue(waitedMs < 3_000, "Stop did not wait for the reader: $waitedMs ms")
            assertTrue(reader.isAlive, "the reader was left alone")
        } finally {
            reader?.destroyForcibly()
            recorder.finish()
        }
    }

    @Test
    fun aVideoScriptThatExitedIsProjectedToWriteNothingMore() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // One write of 500 bytes, then it waits to be told to exit.
        val script = File(directory, "video.sh").apply {
            writeText("out=\"\${1#--output=}\"\nprintf '%0500d' 0 > \"\$out\"\nIFS= read -r stop\n")
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() == 500L }
            assertEquals(500L, recorder.pendingGrowth(0L, recorder.file.length(), false), "while it runs, what it wrote last may come again")
            recorder.finish()
            assertNotNull(recorder.exitCodeIfExited())
            // Its last write is in the file's size already; no more is coming, so a limit check after it projects none.
            assertEquals(0L, recorder.pendingGrowth(0L, recorder.file.length(), exitedAtLastLook = false))
            // Growth seen although the script had already exited at the look before: something it left writes, and may write more.
            assertEquals(500L, recorder.pendingGrowth(0L, recorder.file.length(), exitedAtLastLook = true))
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aChildStillWritingAfterItsWrapperExitedKeepsItsHeadroom() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The wrapper starts the encoder (seen as its child), then exits; the encoder writes on.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "sh -c 'i=0; while [ \$i -lt 200 ]; do printf 0123456789; sleep 0.05; i=\$((i+1)); done' > \"\$out\" &\n" +
                    "sleep 0.5\nexit 0\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            val before = recorder.file.length()
            Thread.sleep(300)
            val after = recorder.file.length()
            assertTrue(after > before, "the encoder writes on after its wrapper exited")
            assertTrue(recorder.stillWriting())
            assertEquals(after - before, recorder.pendingGrowth(before, after, exitedAtLastLook = false), "its growth is still foreseen")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aStorageLimitStopWhileTheWrapperRunsAlsoStopsTheEncoderItDetached() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The encoder is detached at once (never seen as a child) and writes through its stdout; the wrapper itself waits on.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "( sh -c 'i=0; while [ \$i -lt 300 ]; do printf x; sleep 0.05; i=\$((i+1)); done' > \"\$out\" & )\n" +
                    "exec sleep 30\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.file.length() > 4L }
            // The limit is reached at the first look, while the wrapper still runs.
            val result = recorder.finish { true }
            assertEquals(STORAGE_LIMIT_VIDEO_MESSAGE, result.message)
            val size = recorder.file.length()
            Thread.sleep(400)
            assertEquals(size, recorder.file.length(), "the detached encoder was stopped too")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aWriterFoundOnceIsStoppedEvenWhenALaterLookFindsNone() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "( sh -c 'i=0; while [ \$i -lt 300 ]; do printf x; sleep 0.05; i=\$((i+1)); done' > \"\$out\" & )\n" +
                    "exit 0\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        // The first look finds the encoder; every later one finds nothing.
        var looks = 0
        val real = recorder.writerLookup
        recorder.writerLookup = { file, candidates -> if (looks++ == 0) real(file, candidates) else emptyList() }
        try {
            waitFor { recorder.exitCodeIfExited() != null && recorder.file.length() > 4L }
            recorder.finish()
            val size = recorder.file.length()
            Thread.sleep(400)
            assertTrue(looks >= 2, "Stop looked again: $looks")
            assertEquals(size, recorder.file.length(), "the encoder the first look found was stopped")
        } finally {
            recorder.finish()
        }
    }

    /** A wrapper that detaches an encoder writing the video for [seconds] and exits at once; the encoder's pid goes to `encoder.pid`. */
    private fun detachedEncoderScript(directory: File, seconds: Int = 15): File = File(directory, "video.sh").apply {
        writeText(
            "out=\"\${1#--output=}\"\n" +
                "( sh -c 'i=0; while [ \$i -lt ${seconds * 20} ]; do printf x; sleep 0.05; i=\$((i+1)); done' > \"\$out\" & " +
                "echo \$! > \"\$(dirname \"\$0\")/encoder.pid\" )\n" +
                "exit 0\n",
        )
    }

    private fun killEncoder(directory: File) {
        File(directory, "encoder.pid").takeIf(File::isFile)?.readText()?.trim()?.toLongOrNull()
            ?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
    }

    @Test
    fun aWriterLookupWithNoAnswerIsAskedAgainNeverTakenAsNoWriter() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(detachedEncoderScript(directory).path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        // The first looks get no answer (lsof timed out); a later one does.
        var looks = 0
        val real = recorder.writerLookup
        recorder.writerLookup = { file, candidates -> if (looks++ < 2) null else real(file, candidates) }
        try {
            waitFor { recorder.exitCodeIfExited() != null && recorder.file.length() > 4L }
            // Not known yet who writes it: it may still be written, and its growth is foreseen.
            recorder.lookForWritersAfterExit()
            assertTrue(recorder.stillWriting(), "no answer is not \"nothing writes it\"")
            assertEquals(7L, recorder.pendingGrowth(10L, 17L, exitedAtLastLook = false))
            recorder.finish()
            val size = recorder.file.length()
            Thread.sleep(400)
            assertTrue(looks >= 3, "Stop asked again until a look answered: $looks")
            assertEquals(size, recorder.file.length(), "the encoder a later look found was stopped")
        } finally {
            killEncoder(directory)
            recorder.finish()
        }
    }

    @Test
    fun aWriterNoLookCouldFindLeavesTheVideoUnfinishedNotSaved() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(detachedEncoderScript(directory).path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> null }
        try {
            waitFor { recorder.exitCodeIfExited() != null && recorder.file.length() > 4L }
            val result = recorder.finish()
            assertTrue("did not finish after Stop" in result.message, "a video still growing is not saved as finished: ${result.message}")
        } finally {
            killEncoder(directory)
            recorder.finish()
        }
    }

    @Test
    fun aQuietVideoNoLookCouldCheckIsLeftInTheFolderNeverAdded() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The wrapper writes the video and exits; no look ever answers who still writes it (lsof times out every time).
        val script = File(directory, "video.sh").apply { writeText("out=\"\${1#--output=}\"\nprintf 'whole video' > \"\$out\"\nexit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> null }
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            val result = recorder.finish()
            assertNull(result.video, "never added while a writer may still run")
            assertTrue("could not be checked" in result.message, "never \"Video saved\" while a writer may still run: ${result.message}")
            assertTrue(recorder.file.isFile, "the file is left in the folder")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aRecentUninspectedProcessOutsideTheCaptureDoesNotBlockSaving() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply {
            writeText("out=\"\${1#--output=}\"\nprintf 'whole video' > \"\$out\"\nexit 0\n")
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path)),
            File(directory, "log.txt"),
        )
        val unrelated = ProcessBuilder("sleep", "30").start()
        recorder.writersFindable = true
        recorder.writerLookup = { _, candidates ->
            // An inaccessible descriptor directory makes a lookup incomplete on Linux.
            emptyList<ProcessHandle>().takeUnless { candidates.any { it.pid() == unrelated.pid() } }
        }
        try {
            assertEquals(recorder.file, recorder.finish().video)
            assertTrue(unrelated.isAlive)
        } finally {
            unrelated.destroyForcibly()
        }
    }

    /** An encoder no sampling of the script's processes sees (started apart from it), appending to [file] every 50 ms. */
    private fun unseenEncoder(file: File, delaySeconds: Int = 0): Process = ProcessBuilder(
        "/bin/sh", "-c", "sleep $delaySeconds; exec 3>>\"$0\"; i=0; while [ \$i -lt 600 ]; do printf x >&3; sleep 0.05; i=\$((i+1)); done",
        file.path,
    ).start()

    @Test
    fun aSlowLookupNeverLetsAGrowingVideoLookFinished() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        // Every look takes as long as a stalled lsof, and none answers.
        recorder.writerLookup = { _, _ ->
            Thread.sleep(3_000)
            null
        }
        var encoder: Process? = null
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            encoder = unseenEncoder(recorder.file)
            waitFor { recorder.file.length() > 4L }
            val result = recorder.finish()
            assertNull(result.video, "a video still growing is never added: ${result.message}")
            assertTrue("did not finish after Stop" in result.message, result.message)
        } finally {
            encoder?.destroyForcibly()
            recorder.finish()
        }
    }

    @Test
    fun aStorageLimitStopsTheCaptureWithoutKillingAnUnrelatedWriter() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        // The script runs until it is stopped. An independent process is writing to the same path.
        val script = File(directory, "video.sh").apply { writeText("sleep 30\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        val real = recorder.writerLookup
        val answers = java.util.concurrent.atomic.AtomicBoolean(false)
        val checked = java.util.concurrent.CountDownLatch(1)
        recorder.writerLookup = { file, candidates ->
            if (answers.get()) real(file, candidates).also { checked.countDown() } else null
        }
        val encoder = unseenEncoder(recorder.file)
        try {
            waitFor { recorder.file.length() > 4L }
            val result = recorder.finish { true }
            assertNull(result.video, "never added while a writer may still run: ${result.message}")
            assertTrue("could not be checked" in result.message, result.message)
            // A later look answers, but the independent writer is outside the capture's ownership.
            answers.set(true)
            assertTrue(checked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val size = recorder.file.length()
            waitFor { recorder.file.length() > size }
            assertTrue(encoder.isAlive)
        } finally {
            encoder.destroyForcibly()
        }
    }

    @Test
    fun aVideoIsNotSavedWhenTheGroupsLeaderWasKilledAndAQuietWriterWasNeverSeen() {
        assumeTrue(ScriptProcessGroup.supported && canFindFileWriters())
        val directory = files.newFolder()
        // A short-lived subshell can still be sampled. Let a helper fork the writer only after the wrapper has
        // exited, when the writer cannot be sampled as its descendant. The writer stays in the same process group.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "dir=\"\$(dirname \"\$0\")\"\n" +
                    "( i=0; until test -f \"\$dir/start-writer\"; do i=\$((i+1)); test \$i -lt 200 || exit 1; sleep 0.05; done\n" +
                    "  ( exec 5>\"\$out\"; printf first >&5; exec sleep 30 ) & echo \$! > \"\$dir/encoder.pid\"\n" +
                    ") &\nexit 0\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            File(directory, "start-writer").createNewFile()
            waitFor { recorder.file.length() > 4L && File(directory, "encoder.pid").length() > 0L }
            val writer = ProcessHandle.of(File(directory, "encoder.pid").readText().trim().toLong()).orElseThrow()
            // The writer's parent died with the script's subshell, so its process group is the only thing that names its leader.
            val groupId = ProcessBuilder("ps", "-o", "pgid=", "-p", writer.pid().toString()).start().inputStream.readBytes().decodeToString().trim()
            val leader = ProcessHandle.of(groupId.toLong()).orElseThrow()
            // The capture knows its leader once a look at the group answers (here one that finds no writer, as if it ran too early).
            val lookup = recorder.writerLookup
            recorder.writerLookup = { _, _ -> emptyList() }
            waitFor { recorder.lookForWritersAfterExit(); !recorder.stillWriting() }
            recorder.writerLookup = lookup
            leader.destroyForcibly()
            leader.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS)

            val result = recorder.finish()
            assertTrue(writer.isAlive, "the writer was still there when Stop answered")
            assertNull(result.video, result.message)
            assertTrue(recorder.file.isFile, "the file is left in the folder")
        } finally {
            killEncoder(directory)
        }
    }

    @Test
    fun aStorageLimitStopStopsAnEncoderNoLookFindsThatTheScriptLeftRunning() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        // The script leaves an encoder in the background through a subshell that exits at once (so it is never a sampled
        // descendant), then runs on; no look ever answers who writes the video.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "( ( i=0; while [ \$i -lt 600 ]; do printf x >> \"\$out\"; sleep 0.05; i=\$((i+1)); done ) & " +
                    "echo \$! > \"\$(dirname \"\$0\")/encoder.pid\" )\n" +
                    "sleep 30\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> null }
        try {
            waitFor { recorder.file.length() > 4L && File(directory, "encoder.pid").length() > 0L }
            val encoder = ProcessHandle.of(File(directory, "encoder.pid").readText().trim().toLong()).orElseThrow()
            val result = recorder.finish { true }
            assertNull(result.video, result.message)
            assertFalse(encoder.isAlive, "Stop stops what the script started, found by a look or not")
            val size = recorder.file.length()
            Thread.sleep(300)
            assertEquals(size, recorder.file.length())
        } finally {
            killEncoder(directory)
        }
    }

    @Test
    fun aWriterALookFindsWhileStopCleansUpIsStoppedToo() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        // A writer no sampling sees (started apart from the script); the look that finds it is still running when Stop cleans up.
        val writer = ProcessBuilder("sleep", "30").start()
        val release = java.util.concurrent.CountDownLatch(1)
        val answered = java.util.concurrent.CountDownLatch(1)
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ ->
            release.await()
            listOf(writer.toHandle())
        }
        recorder.afterStopStoppedKnownProcesses = {
            release.countDown()
            // The look ends after Stop stopped what it knew.
            Thread.sleep(300)
            answered.countDown()
        }
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            recorder.file.writeText("finished video")
            recorder.finish()
            answered.await()
            waitFor { !writer.isAlive }
        } finally {
            writer.destroyForcibly()
        }
    }

    @Test
    fun anEmptyVideoIsKeptEvenAfterTheOwnedWriterIsStopped() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        // A writer holds the empty video open; looks answer only later, and find it by the file's path.
        val writer = ProcessBuilder("sleep", "30").start()
        val answers = java.util.concurrent.atomic.AtomicBoolean(false)
        recorder.writersFindable = true
        recorder.writerLookup = { file, _ -> if (answers.get() && file.isFile) listOf(writer.toHandle()) else null }
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            recorder.file.writeText("")
            val result = recorder.finish()
            assertNull(result.video, result.message)
            assertTrue(recorder.file.isFile, "kept while its writer is still looked for")
            answers.set(true)
            waitFor { !writer.isAlive }
            assertTrue(recorder.file.isFile, "deferred cleanup leaves the path available for repair")
        } finally {
            writer.destroyForcibly()
        }
    }

    @Test
    fun stopKeepsLookingForTheWriterOfAnOutputThatAppearsAfterCleanup() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        val writer = ProcessBuilder("sleep", "30").start()
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> listOf(writer.toHandle()).filter { it.isAlive } }
        try {
            val result = recorder.finish()
            assertNull(result.video)
            assertFalse(recorder.file.exists())
            recorder.file.writeText("late output")
            waitFor { !writer.isAlive }
        } finally {
            writer.destroyForcibly()
        }
    }

    @Test
    fun aNegativeLookupDoesNotPublishAVideoThatKeepsGrowing() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> emptyList() }
        val writer = unseenEncoder(recorder.file)
        try {
            waitFor { recorder.file.length() > 4L }
            val result = recorder.finish()
            assertNull(result.video, result.message)
            assertTrue("did not finish after Stop" in result.message, result.message)
        } finally {
            writer.destroyForcibly()
        }
    }

    @Test
    fun stopKeepsAVideoOutOfTheCaptureIfItsContentsChangeDuringCleanup() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("printf 'initial' > \"\${1#--output=}\"\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> emptyList() }
        recorder.afterStopStoppedKnownProcesses = { recorder.file.appendText(" changed") }

        val result = recorder.finish()
        assertEquals("initial changed", recorder.file.readText())
        assertNull(result.video, result.message)
        assertTrue("could not be checked" in result.message, result.message)
    }

    @Test
    fun aQuietSampledChildStillPreventsPublicationWhenWriterLookupIsUnavailable() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val pidFile = File(directory, "encoder.pid")
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\nprintf x > \"\$out\"\n" +
                    "sleep 30 &\necho \$! > \"\$(dirname \"\$0\")/encoder.pid\"\nsleep 0.5\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = ""),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = false
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            val child = ProcessHandle.of(pidFile.readText().trim().toLong()).orElseThrow()
            val result = recorder.finish()
            assertNull(result.video, result.message)
            assertTrue("did not finish after Stop" in result.message, result.message)
            assertFalse(child.isAlive)
        } finally {
            killEncoder(directory)
        }
    }

    @Test
    fun aSlowLookTheMonitorStartedBeforeStopNeverDelaysStopsOwn() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("exit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        // Every look takes 3.5 s and answers that nothing writes the video.
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ ->
            Thread.sleep(3_500)
            emptyList()
        }
        waitFor { recorder.exitCodeIfExited() != null }
        recorder.file.writeText("finished video")
        // The monitor's look starts before Stop: it does not count for Stop, which looks itself at once.
        recorder.requestWriterLookupAfterExit()
        Thread.sleep(200)
        val result = recorder.finish()
        assertNotNull(result.video, result.message)
        assertEquals("Video saved", result.message)
    }

    @Test
    fun aWriterThatOpensTheVideoAfterAnEarlierLookIsStillFoundAtStop() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        // The script exits before its background encoder opens the output.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "( sh -c 'sleep 1; exec 3>\"\$1\"; i=0; while [ \$i -lt 300 ]; do printf x >&3; " +
                    "sleep 0.05; i=\$((i+1)); done' encoder \"\$out\" & " +
                    "echo \$! > \"\$(dirname \"\$0\")/encoder.pid\" )\n" +
                    "exit 0\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            // The capture's monitor looked before the file existed: nobody wrote it then.
            recorder.lookForWritersAfterExit()
            waitFor { recorder.file.length() > 4L }
            val result = recorder.finish()
            val size = recorder.file.length()
            Thread.sleep(400)
            assertEquals(size, recorder.file.length(), "Stop looked again and stopped the encoder: ${result.message}")
        } finally {
            killEncoder(directory)
            recorder.finish()
        }
    }

    @Test
    fun theMonitorsWriterLookupNeverHoldsItsStorageCheck() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply { writeText("out=\"\${1#--output=}\"\nprintf 'video' > \"\$out\"\nexit 0\n") }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        // A lookup as slow as a stalled lsof.
        recorder.writerLookup = { _, _ ->
            Thread.sleep(2_000)
            emptyList()
        }
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            val started = System.nanoTime()
            repeat(3) { recorder.requestWriterLookupAfterExit() }
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(tookMs < 500, "the monitor's look goes on at once: $tookMs ms")
            assertTrue(recorder.stillWriting(), "until the lookup answers, the video may still be written")
            waitFor { !recorder.stillWriting() }
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aHelperThatNeverWritesTheVideoDoesNotKeepItWritten() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // The wrapper writes the whole video, leaves a helper running (seen as its child) that never touches it, and exits.
        val script = File(directory, "video.sh").apply {
            writeText("out=\"\${1#--output=}\"\nprintf 'whole video' > \"\$out\"\nsleep 30 &\nsleep 0.5\nexit 0\n")
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        recorder.writersFindable = true
        recorder.writerLookup = { _, _ -> emptyList() }
        try {
            waitFor { recorder.exitCodeIfExited() != null }
            // The capture's monitor looks every half second: who writes the video, and whether it still grows.
            repeat(3) {
                recorder.lookForWritersAfterExit()
                Thread.sleep(500)
            }
            assertFalse(recorder.stillWriting(), "the video is final though the helper still runs")
            assertFalse(recorder.writingNow())
            val started = System.nanoTime()
            assertEquals("Video saved", recorder.finish().message)
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(tookMs < 2_000, "Stop does not wait for a helper that writes nothing: $tookMs ms")
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun anEncoderLeftUnseenKeepsItsHeadroomFromTheFirstLookAfterItsWrapperExited() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(detachedEncoderScript(directory).path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        try {
            waitFor { recorder.exitCodeIfExited() != null && recorder.file.length() > 4L }
            // The monitor's first look after the exit: who writes the video is asked before its growth is judged.
            recorder.lookForWritersAfterExit()
            val before = recorder.file.length()
            Thread.sleep(300)
            val after = recorder.file.length()
            assertTrue(after > before)
            assertEquals(after - before, recorder.pendingGrowth(before, after, exitedAtLastLook = false), "its growth is still foreseen")
        } finally {
            killEncoder(directory)
            recorder.finish()
        }
    }

    @Test
    fun aVideoFinishedWithinItsBudgetIsNotReportedAsStoppedAtTheLimit() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/printf").canExecute())
        val directory = files.newFolder()
        // At Stop: one large write, a pause, then a last small one as it exits. The large one is the headroom every later look allows.
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "printf 'x' > \"\$out\"\n" +
                    "IFS= read -r stop\n" +
                    "sleep 0.25\n" +
                    "printf '%0450d' 0 >> \"\$out\"\n" +
                    "sleep 0.3\n" +
                    "exec /usr/bin/printf '%0100d' 0 >> \"\$out\"\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        // 551 bytes in the end: within the limit, though 551 plus the 450 a look allows for is not.
        val limits = CaptureSettings(sessionLimitBytes = 1_000L)
        try {
            waitFor { recorder.file.length() > 0L }
            val result = recorder.finish { headroom -> recorder.storageLimitMessage(0L, limits, headroomBytes = headroom) != null }
            assertEquals(551L, recorder.file.length())
            assertEquals("Video saved", result.message)
            assertEquals(recorder.file, result.video)
        } finally {
            recorder.finish()
        }
    }

    @Test
    fun aLastWritePastTheLimitKeepsTheVideoAndSaysSo() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/printf").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "video.sh").apply {
            writeText(
                "out=\"\${1#--output=}\"\n" +
                    "printf 'x' > \"\$out\"\n" +
                    "IFS= read -r stop\n" +
                    "exec /usr/bin/printf '%01200d' 0 >> \"\$out\"\n",
            )
        }
        val recorder = ScriptVideoCapture.start(
            ScriptVideoConfiguration("camera", "Camera", CaptureScript(script.path), stopInput = "stop"),
            File(directory, "log.txt"),
        )
        val limits = CaptureSettings(sessionLimitBytes = 1_000L)
        try {
            waitFor { recorder.file.length() > 0L }
            val result = recorder.finish { headroom -> recorder.storageLimitMessage(0L, limits, headroomBytes = headroom) != null }
            assertTrue(recorder.file.length() > limits.sessionLimitBytes)
            assertEquals(STORAGE_LIMIT_PASSED_VIDEO_MESSAGE, result.message)
            assertEquals(recorder.file, result.video)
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
