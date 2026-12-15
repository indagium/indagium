package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val LOG_WAIT_SECONDS = 10L
private const val SLOW_LOG_WAIT_SECONDS = 30L
private const val SLOW_WRITE_MS = 300L

class ScriptLogCaptureTest {
    @get:Rule val files = TemporaryFolder()

    private fun record(script: File, started: (File) -> Unit): String? = ScriptLogCapture(writesReceipts = false).use { capture ->
        capture.record(
            CaptureScript(script.path).command(emptyList()), script.parentFile, "log", CaptureSettings(freeSpaceReserveBytes = 0),
            onStarted = started, onOutput = null, shouldStopForMemory = { false },
        )
    }

    @Test
    fun scriptFailureEndsCaptureEvenWhileAQuietHelperHoldsBothPipes() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "parent.sh").apply {
            writeText(
                """
                printf 'first row\n'
                sleep 30 &
                echo $! > helper.pid
                sleep 0.3
                printf 'last row'
                printf 'collector failed\n' >&2
                exit 7
                """.trimIndent(),
            )
        }
        var log: File? = null
        val result = CompletableFuture.supplyAsync { record(script) { log = it } }
        assertEquals("Capture script exited with code 7. collector failed", result.get(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals("first row\nlast row", requireNotNull(log).readText())
        val helper = File(directory, "helper.pid").readText().trim().toLong()
        assertFalse(ProcessHandle.of(helper).map { it.isAlive }.orElse(false))
    }

    @Test
    fun anImmediateExitPreservesAllBufferedOutputAndStopsAnUnsampledHelper() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        val data = ByteArray(256 * 1024) { it.toByte() }
        File(directory, "input").writeBytes(data)
        val script = File(directory, "fast.sh").apply {
            writeText("cat input\nsleep 20 &\necho $! > helper.pid\nexit 0\n")
        }
        var log: File? = null
        val result = CompletableFuture.supplyAsync { record(script) { log = it } }
        assertNull(result.get(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
        kotlin.test.assertContentEquals(data, requireNotNull(log).readBytes())
        val helper = File(directory, "helper.pid").readText().trim().toLong()
        assertFalse(ProcessHandle.of(helper).map { it.isAlive }.orElse(false))
    }

    @Test
    fun aSlowDiskNeverCostsTheEndOfTheLogAfterTheScriptExited() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        // More than the pipe and the buffers hold together, so the script exits with output still unread.
        val data = ByteArray(120_000) { it.toByte() }
        File(directory, "input").writeBytes(data)
        val script = File(directory, "fast.sh").apply { writeText("cat input\nexit 0\n") }
        var log: File? = null
        val result = CompletableFuture.supplyAsync {
            ScriptLogCapture(writesReceipts = false).use { capture ->
                capture.record(
                    CaptureScript(script.path).command(emptyList()), directory, "log", CaptureSettings(freeSpaceReserveBytes = 0),
                    onStarted = { log = it },
                    onOutput = { _, _, _ ->
                        Thread.sleep(SLOW_WRITE_MS)
                        0L
                    },
                    shouldStopForMemory = { false },
                )
            }
        }
        assertNull(result.get(SLOW_LOG_WAIT_SECONDS, TimeUnit.SECONDS))
        kotlin.test.assertContentEquals(data, requireNotNull(log).readBytes())
    }

    @Test
    fun anEscapedHelperThatKeepsWritingCannotKeepTheCaptureOpen() {
        assumeTrue(ScriptProcessGroup.supported)
        val directory = files.newFolder()
        // Job control gives the helper a group of its own, so stopping the script's group does not reach it. It ends by itself.
        val script = File(directory, "escaped.sh").apply {
            writeText(
                "set -m\n( i=0; while [ \$i -lt 400 ]; do echo tick; sleep 0.05; i=\$((i+1)); done ) &\necho \$! > helper.pid\nexit 0\n",
            )
        }
        try {
            val result = CompletableFuture.supplyAsync { record(script) {} }
            assertNull(result.get(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            File(directory, "helper.pid").readText().trim().toLongOrNull()?.let { ProcessHandle.of(it).ifPresent { helper -> helper.destroyForcibly() } }
        }
    }

    @Test
    fun flushWaitsForReceiptsAndStopDrainsQueuedOutputWithoutWaitingForEof() {
        assumeTrue(File("/bin/sh").canExecute())
        val directory = files.newFolder()
        val script = File(directory, "queued.sh").apply {
            writeText("echo first\nwhile [ ! -e next ]; do sleep 0.02; done\necho second\nexec sleep 30\n")
        }
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val receipts = StringBuilder()
        val expected = "first\nsecond\n"
        var log: File? = null
        val capture = ScriptLogCapture(writesReceipts = true)
        val result = CompletableFuture.supplyAsync {
            capture.record(
                CaptureScript(script.path).command(emptyList()), directory, "log", CaptureSettings(freeSpaceReserveBytes = 0),
                onStarted = { log = it },
                onOutput = { bytes, count, _ ->
                    writing.countDown()
                    check(release.await(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
                    receipts.append(String(bytes, 0, count))
                    0L
                },
                shouldStopForMemory = { false },
            )
        }
        try {
            assertTrue(writing.await(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
            File(directory, "next").createNewFile()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOG_WAIT_SECONDS)
            while (capture.receivedBytes < expected.length && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(expected.length.toLong(), capture.receivedBytes)
            val barrier = CompletableFuture.supplyAsync { capture.flush() }
            assertFailsWith<TimeoutException> { barrier.get(100, TimeUnit.MILLISECONDS) }
            capture.close()
            release.countDown()
            assertEquals(expected.length.toLong(), barrier.get(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(expected, receipts.toString())
        } finally {
            capture.close()
            release.countDown()
            assertNull(result.get(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
        }
        assertEquals(expected, requireNotNull(log).readText())
    }

    @Test
    fun aScriptThatClosesStdoutWithoutExitingStillEndsCapture() {
        assumeTrue(File("/bin/sh").canExecute())
        val script = files.newFile("closed.sh").apply { writeText("echo ready\nexec 1>&-\nexec sleep 20\n") }
        val result = CompletableFuture.supplyAsync { record(script) {} }
        assertEquals("The capture script closed stdout.", result.get(LOG_WAIT_SECONDS, TimeUnit.SECONDS))
    }
}
