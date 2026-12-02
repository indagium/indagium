package com.indagium.capture

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val JOIN_MS = 5_000L

class GrowingFileInputStreamTest {
    @get:Rule val files = TemporaryFolder()

    /** Reads [count] bytes on its own thread and reports what happened. */
    private class Reader(stream: GrowingFileInputStream, count: Int) {
        val started = CountDownLatch(1)
        val result = AtomicReference<Int?>()
        val thread = thread(isDaemon = true, name = "growing-file-test-reader") {
            started.countDown()
            result.set(stream.read(ByteArray(count), 0, count))
        }
    }

    @Test
    fun aReadAtTheEndWaitsUntilMoreIsAppended() {
        val file = files.newFile()
        GrowingFileInputStream(file, pollMs = 10).use { stream ->
            val reader = Reader(stream, 8)
            assertTrue(reader.started.await(JOIN_MS, TimeUnit.MILLISECONDS))
            Thread.sleep(150)
            assertTrue(reader.thread.isAlive, "the read must wait at the end of the file")
            assertEquals(null, reader.result.get())
            file.appendBytes(byteArrayOf(1, 2, 3))
            reader.thread.join(JOIN_MS)
            assertFalse(reader.thread.isAlive)
            assertEquals(3, reader.result.get())
        }
    }

    @Test
    fun finishReadsWhatIsLeftAndThenEnds() {
        val file = files.newFile().apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        GrowingFileInputStream(file, pollMs = 10).use { stream ->
            val buffer = ByteArray(16)
            assertEquals(4, stream.read(buffer, 0, buffer.size))
            val reader = Reader(stream, 8)
            Thread.sleep(100)
            assertTrue(reader.thread.isAlive)
            file.appendBytes(byteArrayOf(5, 6))
            reader.thread.join(JOIN_MS)
            assertEquals(2, reader.result.get())
            file.appendBytes(byteArrayOf(7))
            stream.finish()
            assertEquals(1, stream.read(buffer, 0, buffer.size), "what the writer left is still read after finish")
            assertEquals(-1, stream.read(buffer, 0, buffer.size))
        }
    }

    @Test
    fun finishWakesAWaitingReadWithEndOfStream() {
        val file = files.newFile()
        GrowingFileInputStream(file, pollMs = 10_000).use { stream ->
            val reader = Reader(stream, 8)
            reader.started.await(JOIN_MS, TimeUnit.MILLISECONDS)
            Thread.sleep(100)
            stream.finish()
            reader.thread.join(JOIN_MS)
            assertFalse(reader.thread.isAlive, "finish() must not wait out the poll interval")
            assertEquals(-1, reader.result.get())
        }
    }

    @Test
    fun closeUnblocksAWaitingReadQuickly() {
        val file = files.newFile()
        val stream = GrowingFileInputStream(file, pollMs = 10_000)
        val reader = Reader(stream, 8)
        reader.started.await(JOIN_MS, TimeUnit.MILLISECONDS)
        Thread.sleep(100)
        val start = System.nanoTime()
        stream.close()
        reader.thread.join(JOIN_MS)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertFalse(reader.thread.isAlive)
        assertEquals(-1, reader.result.get())
        assertTrue(elapsedMs < 500, "close() took $elapsedMs ms to unblock the read")
    }

    @Test
    fun reachedEndOnceFlipsOnlyAfterAWaitAtTheEnd() {
        val file = files.newFile().apply { writeBytes(ByteArray(100) { it.toByte() }) }
        GrowingFileInputStream(file, pollMs = 10).use { stream ->
            assertFalse(stream.reachedEndOnce)
            val buffer = ByteArray(40)
            assertEquals(40, stream.read(buffer, 0, buffer.size))
            assertEquals(40, stream.read(buffer, 0, buffer.size))
            assertFalse(stream.reachedEndOnce, "bytes were still there")
            assertEquals(20, stream.read(buffer, 0, buffer.size))
            assertFalse(stream.reachedEndOnce, "the last read returned data, it did not wait")
            val reader = Reader(stream, 8)
            val deadline = System.currentTimeMillis() + JOIN_MS
            while (!stream.reachedEndOnce && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(stream.reachedEndOnce)
            file.appendBytes(byteArrayOf(9))
            reader.thread.join(JOIN_MS)
            assertTrue(stream.reachedEndOnce, "it stays set")
        }
    }

    @Test
    fun aShrunkOrDeletedFileEndsTheStream() {
        val shrunk = files.newFile().apply { writeBytes(ByteArray(50)) }
        GrowingFileInputStream(shrunk, pollMs = 10).use { stream ->
            assertEquals(50, stream.read(ByteArray(64), 0, 64))
            shrunk.writeBytes(ByteArray(10))
            assertEquals(-1, stream.read(ByteArray(8), 0, 8))
        }
        val deleted = files.newFile().apply { writeBytes(ByteArray(5)) }
        GrowingFileInputStream(deleted, pollMs = 10).use { stream ->
            assertEquals(5, stream.read(ByteArray(8), 0, 8))
            assertTrue(File(deleted.path).delete())
            assertEquals(-1, stream.read(ByteArray(8), 0, 8))
        }
    }
}
