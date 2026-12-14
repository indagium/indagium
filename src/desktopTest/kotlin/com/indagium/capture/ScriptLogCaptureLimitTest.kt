package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals

private const val RECEIPT_BYTES = 16L

/** The session storage limit of a script capture counts what is written beside the log too: the receipt timing. */
class ScriptLogCaptureLimitTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun receiptsWrittenBesideTheLogCountTowardTheSessionLimit() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        // Three lines, apart in time, so each arrives in a read of its own (one receipt each).
        val script = File(directory, "lines.sh").apply { writeText("printf 'a\\n'\nsleep 0.3\nprintf 'b\\n'\nsleep 0.3\nprintf 'c\\n'\nsleep 0.3\n") }
        // Room for every byte of the log (6) but not for its receipts too: the third read would need 2 + 16 more than is left.
        val limit = 2 * (2 + RECEIPT_BYTES) + 2
        var recording: File? = null

        val reason = ScriptLogCapture(writesReceipts = true).record(
            command = CaptureScriptCommand(listOf("/bin/sh", script.path), directory),
            directory = directory,
            extension = "log",
            limits = CaptureSettings(sessionLimitBytes = limit, freeSpaceReserveBytes = 0),
            onStarted = { recording = it },
            onOutput = { _, _, _ -> RECEIPT_BYTES },
            shouldStopForMemory = { false },
        )

        assertEquals("Capture reached the session storage limit.", reason)
        assertEquals("a\nb\n", requireNotNull(recording).readText())
    }

    @Test
    fun theCapturesOtherFilesCountTowardTheSessionLimitWithTheLog() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "lines.sh").apply { writeText("printf 'aaaa\\n'\nsleep 0.3\nprintf 'b\\n'\nsleep 0.3\n") }
        var recording: File? = null

        // A video beside the log already holds 95 of the 100 bytes: room for the first line only.
        val reason = ScriptLogCapture(writesReceipts = false).record(
            command = CaptureScriptCommand(listOf("/bin/sh", script.path), directory),
            directory = directory,
            extension = "log",
            limits = CaptureSettings(sessionLimitBytes = 100, freeSpaceReserveBytes = 0),
            onStarted = { recording = it },
            onOutput = null,
            otherBytes = { 95L },
            shouldStopForMemory = { false },
        )

        assertEquals("Capture reached the session storage limit.", reason)
        assertEquals("aaaa\n", requireNotNull(recording).readText())
    }
}
