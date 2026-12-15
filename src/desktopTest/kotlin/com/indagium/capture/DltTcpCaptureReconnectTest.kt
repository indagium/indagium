package com.indagium.capture

import com.indagium.dltTestFrame
import com.indagium.model.LogEntry
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WAIT_MS = 20_000L
private const val POLL_MS = 20L

/** The DLT receiver against a fake loopback server: a manual capture ends when the connection drops, a lane's reset window reconnects. */
@Suppress("MagicNumber")
class DltTcpCaptureReconnectTest {
    private val directory = createTempDirectory("dlt-reconnect").toFile()
    private val pool = Executors.newCachedThreadPool()
    private val rows = CopyOnWriteArrayList<LogEntry>()
    private val statuses = CopyOnWriteArrayList<String?>()
    private val capture = DltTcpCapture()

    @AfterTest
    fun tearDown() {
        capture.close()
        pool.shutdownNow()
        directory.deleteRecursively()
    }

    private fun start(port: Int): Future<String?> = pool.submit<String?> {
        capture.record("127.0.0.1", port, directory, CaptureSettings(), onStarted = {}, onRows = { rows += it }, onStatus = { statuses += it })
    }

    private fun awaitRows(count: Int) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (rows.size < count && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
        assertEquals(count, rows.size, "rows received: ${rows.map { it.msg }}")
    }

    private fun server() = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).also { it.soTimeout = WAIT_MS.toInt() }

    @Test
    fun aManualCaptureEndsWhenTheServerClosesTheConnection() {
        server().use { server ->
            val result = start(server.localPort)
            server.accept().use { it.getOutputStream().apply { write(dltTestFrame("first")); flush() } }
            assertEquals("The DLT server closed the connection.", result.get(WAIT_MS, TimeUnit.MILLISECONDS))
            assertEquals(listOf("first"), rows.map { it.msg })
            assertTrue(statuses.isEmpty(), "a capture with no window never reports reconnecting: $statuses")
        }
    }

    @Test
    fun aReceivedFrameIsUnpublishedUntilItsRowWasHandedOver() {
        val publishedInCallback = CopyOnWriteArrayList<Boolean>()
        server().use { server ->
            val result = pool.submit<String?> {
                capture.record("127.0.0.1", server.localPort, directory, CaptureSettings(), onStarted = {}, onRows = {
                    publishedInCallback += capture.hasPublishedRowsThrough(System.currentTimeMillis())
                    rows += it
                })
            }
            server.accept().use { peer ->
                assertTrue(capture.hasPublishedRowsThrough(System.currentTimeMillis()), "nothing was received yet")
                val before = System.currentTimeMillis() - 1L
                peer.getOutputStream().apply { write(dltTestFrame("first")); flush() }
                awaitRows(1)
                assertEquals(listOf(false), publishedInCallback.toList())
                assertTrue(capture.hasPublishedRowsThrough(before))
                val deadline = System.currentTimeMillis() + WAIT_MS
                while (!capture.hasPublishedRowsThrough(System.currentTimeMillis()) && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
                assertTrue(capture.hasPublishedRowsThrough(System.currentTimeMillis()))
                capture.close()
            }
            assertNull(result.get(WAIT_MS, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun aDroppedConnectionIsRetriedInsideTheWindowAndBothHalvesLandInOneRecording() {
        server().use { server ->
            capture.allowReconnectUntil(System.currentTimeMillis() + WAIT_MS)
            val result = start(server.localPort)
            server.accept().use { it.getOutputStream().apply { write(dltTestFrame("before reset")); flush() } }
            awaitRows(1)
            server.accept().use { peer ->
                peer.getOutputStream().apply { write(dltTestFrame("after reset")); flush() }
                awaitRows(2)
                assertEquals(1L, capture.liveLogGeneration)
                assertEquals(listOf("before reset", "after reset"), rows.map { it.msg })
                assertEquals(listOf(1, 2), rows.map { it.id }, "ids continue across the connections")
                capture.close()
            }
            assertNull(result.get(WAIT_MS, TimeUnit.MILLISECONDS), "Stop after a reconnect is a clean end")
            assertEquals(listOf<String?>("Reconnecting…", null), statuses.toList())
            val recordings = directory.listFiles { file: File -> file.extension == "dlt" }.orEmpty()
            assertEquals(1, recordings.size)
            assertEquals(2, countFrames(recordings.single().readBytes()))
        }
    }

    @Test
    fun aConnectionThatDoesNotComeBackBeforeTheWindowEndsEndsTheCaptureWithAMessage() {
        val server = server()
        capture.allowReconnectUntil(System.currentTimeMillis() + 1_000L)
        val result = start(server.localPort)
        server.accept().use { it.getOutputStream().apply { write(dltTestFrame("only")); flush() } }
        server.close()
        assertEquals("The DLT connection did not come back after the reset.", result.get(WAIT_MS, TimeUnit.MILLISECONDS))
        assertEquals(listOf("only"), rows.map { it.msg })
        assertEquals("Reconnecting…", statuses.first())
    }

    @Test
    fun closingWhileReconnectingStopsTheRetries() {
        val server = server()
        capture.allowReconnectUntil(Long.MAX_VALUE)
        val result = start(server.localPort)
        server.accept().use { it.getOutputStream().apply { write(dltTestFrame("only")); flush() } }
        server.close()
        awaitStatus("Reconnecting…")
        assertNull(capture.liveLogGeneration)
        capture.close()
        assertNull(result.get(WAIT_MS, TimeUnit.MILLISECONDS))
    }

    private fun awaitStatus(status: String) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (status !in statuses && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
        assertTrue(status in statuses, statuses.toString())
    }

    /** Frames in a recording: each is a 16-byte storage header, then a standard header whose bytes 2..3 hold the frame length. */
    private fun countFrames(bytes: ByteArray): Int {
        var offset = 0
        var frames = 0
        while (offset + STORAGE_HEADER + STANDARD_HEADER <= bytes.size) {
            val length = ((bytes[offset + STORAGE_HEADER + 2].toInt() and 0xff) shl 8) or (bytes[offset + STORAGE_HEADER + 3].toInt() and 0xff)
            offset += STORAGE_HEADER + length
            frames++
        }
        return frames
    }

    private companion object {
        const val STORAGE_HEADER = 16
        const val STANDARD_HEADER = 4
    }
}
