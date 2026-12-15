package com.indagium.capture

import com.indagium.model.LogEntry
import com.indagium.utils.DLT_STANDARD_HEADER_SIZE
import com.indagium.utils.decodeDltTcpFrame
import com.indagium.utils.dltTcpFrameBodySize
import com.indagium.utils.dltTcpStorageHeader
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

const val DEFAULT_DLT_TCP_PORT = 3490
private const val MAX_TCP_PORT = 65_535
private const val NANOS_PER_MILLI = 1_000_000L
private const val DLT_CONNECT_TIMEOUT_MS = 5_000
private const val DLT_PUBLISH_INTERVAL_MS = 250
private const val DLT_BATCH_ROWS = 256
private const val DLT_RECONNECT_RETRY_MS = 2_000L

/** The status a lane's capture tab shows while its dropped DLT connection is being retried. */
internal const val DLT_RECONNECTING_STATUS = "Reconnecting…"
internal const val DLT_NOT_BACK_MESSAGE = "The DLT connection did not come back after the reset."
private val DLT_SERIAL_HEADER = byteArrayOf(0x44, 0x4c, 0x53, 1)

internal fun isValidTcpPort(port: Int): Boolean = port in 1..MAX_TCP_PORT

/**
 * Receives DLT v1 over TCP and stores complete wire frames with DLT file storage headers.
 *
 * A manual capture ends when the connection drops. A test lane may open a reconnect window ([allowReconnectUntil]) around a target
 * reset: while it is open a dropped connection is retried and the frames of the new connection are appended to the same recording.
 */
internal class DltTcpCapture : Closeable {
    @Volatile private var socket = Socket()
    private val stopRequested = AtomicBoolean(false)
    private val stopLatch = CountDownLatch(1)

    /** The wall-clock time up to which a dropped connection is retried; 0 (the default) never retries. */
    @Volatile private var reconnectUntilEpochMs = 0L

    val isStopping: Boolean get() = stopRequested.get()

    /** Identifies a continuous stretch of live evidence. Null while a dropped connection is being retried. */
    @Volatile var liveLogGeneration: Long? = 0L
        private set

    /** The buffered stream onto the recording file, while it is open. */
    @Volatile private var sink: java.io.OutputStream? = null

    /** When the oldest frame whose row has not reached `onRows` yet came (epoch ms, never later than its row's time); MAX_VALUE for none. */
    @Volatile private var oldestUnpublishedEpochMs = Long.MAX_VALUE

    /** Whether every row received by [epochMs] has gone through `onRows`, which gets them in batches a few hundred milliseconds apart. */
    fun hasPublishedRowsThrough(epochMs: Long): Boolean = oldestUnpublishedEpochMs > epochMs

    /**
     * Pushes the frames still in the write buffer to the recording file, from any thread (a test lane reads the file while it grows). The
     * recording thread flushes on its own every few hundred milliseconds and when the connection is idle; this makes a reader's view
     * current at once. A frame the buffer holds only in part may end up on disk in part: a reader treats a frame cut at the end of the
     * file as not written yet. A no-op before the file is open and after it is closed.
     */
    fun flush() {
        runCatching { sink?.flush() }
    }

    /** Retries a dropped connection until [epochMs] (wall clock; [Long.MAX_VALUE] with no end). A time in the past turns reconnecting off. */
    fun allowReconnectUntil(epochMs: Long) {
        reconnectUntilEpochMs = epochMs
    }

    private fun mayReconnect(): Boolean = !isStopping && System.currentTimeMillis() < reconnectUntilEpochMs

    /**
     * [onStatus] gets [DLT_RECONNECTING_STATUS] while a dropped connection is being retried and null once it is back. [otherBytes] is what
     * the capture's other files (a video) hold now: the session limit counts them with the log.
     */
    @Suppress("LongParameterList")
    fun record(
        host: String,
        port: Int,
        directory: File,
        settings: CaptureSettings,
        onStarted: (File) -> Unit,
        onRows: (List<LogEntry>) -> Unit,
        onStatus: (String?) -> Unit = {},
        otherBytes: () -> Long = { 0L },
    ): String? {
        val address = InetSocketAddress(host, port)
        if (address.isUnresolved) throw java.net.UnknownHostException(host)
        try {
            val first = socket
            first.connect(address, DLT_CONNECT_TIMEOUT_MS)
            first.soTimeout = DLT_PUBLISH_INTERVAL_MS
            Files.createDirectories(directory.toPath())
            val captureFile = Files.createTempFile(directory.toPath(), "capture-dlt-", ".dlt").toFile()
            try {
                return captureFile.outputStream().buffered().use { output ->
                    sink = output
                    onStarted(captureFile)
                    Recording(output, address, directory, settings, onRows, onStatus, first.getInputStream().buffered(), otherBytes).run()
                }
            } finally {
                if (captureFile.length() == 0L) captureFile.delete()
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    /** One recording: the frames of every connection (the first, and any retried one) go to the same [output], with ids that keep counting. */
    @Suppress("LongParameterList")
    private inner class Recording(
        private val output: java.io.OutputStream,
        private val address: InetSocketAddress,
        private val directory: File,
        private val settings: CaptureSettings,
        private val onRows: (List<LogEntry>) -> Unit,
        private val onStatus: (String?) -> Unit,
        private var input: InputStream,
        private val otherBytes: () -> Long,
    ) {
        private val header = ByteArray(DLT_STANDARD_HEADER_SIZE)
        private var pending = ArrayList<LogEntry>(DLT_BATCH_ROWS)
        private var nextId = 1
        private var storedBytes = 0L
        private var lastPublish = System.nanoTime()

        /** How the capture ends: with [message] (null: Stop). */
        private inner class End(val message: String?)

        /** Reads and stores frames until Stop, a limit or the end of the connection; the message that ends the capture, or null for Stop. */
        fun run(): String? {
            try {
                while (!isStopping) step()?.let { return it.message }
                return null
            } finally {
                publish()
                // A frame that could not be stored has no row to wait for.
                oldestUnpublishedEpochMs = Long.MAX_VALUE
            }
        }

        /** Handles the next frame; non-null when the capture ends with it. */
        private fun step(): End? {
            val body = try {
                readFrame()
            } catch (failure: SocketException) {
                return if (isStopping) End(null) else dropped(failure)
            } catch (failure: EOFException) {
                return dropped(failure)
            }
            return if (body == null) endOfConnection() else store(body)?.let(::End)
        }

        /** The connection ended between frames. Without a window that is the end of the capture, as it always was. */
        private fun endOfConnection(): End? = when {
            isStopping -> End(null)
            !mayReconnect() -> End("The DLT server closed the connection.")
            else -> reconnectOrEnd()
        }

        /**
         * A broken connection. With a window open it is retried (see [reconnectOrEnd]). Without a window the failure is thrown.
         */
        private fun dropped(failure: IOException): End? {
            if (!mayReconnect()) throw failure
            return reconnectOrEnd()
        }

        /** Swaps in the retried connection (null: carry on) or ends the capture because Stop came or the window ended first. */
        private fun reconnectOrEnd(): End? {
            input = reconnect() ?: return End(endMessage())
            return null
        }

        private fun endMessage(): String? = if (isStopping) null else DLT_NOT_BACK_MESSAGE

        /** The next frame's body (its header is in [header]), or null at the end of the connection. */
        private fun readFrame(): ByteArray? {
            if (!input.readFrameBytes(header, allowEndOfStream = true, onIdle = ::publish)) return null
            if (header.contentEquals(DLT_SERIAL_HEADER)) input.readFrameBytes(header, onIdle = ::publish)
            return ByteArray(dltTcpFrameBodySize(header)).also { input.readFrameBytes(it, onIdle = ::publish) }
        }

        /** Writes one frame and queues its row; a message when the storage limit stops the capture. */
        private fun store(body: ByteArray): String? {
            if (pending.isEmpty()) oldestUnpublishedEpochMs = System.currentTimeMillis()
            val receivedAt = Instant.now()
            val row = decodeDltTcpFrame(header, body, receivedAt, nextId)
            val storageHeader = dltTcpStorageHeader(receivedAt, row.dltEcuId)
            val frameSize = storageHeader.size + header.size + body.size
            // Free space is checked once per batch: usableSpace is a filesystem call.
            settings.storageLimitReached(storedBytes + frameSize + otherBytes(), directory.takeIf { pending.isEmpty() })?.let { return it }
            output.write(storageHeader)
            output.write(header)
            output.write(body)
            storedBytes += frameSize
            nextId++
            pending.add(row)
            if (pending.size == DLT_BATCH_ROWS || System.nanoTime() - lastPublish >= DLT_PUBLISH_INTERVAL_MS * NANOS_PER_MILLI) publish()
            return null
        }

        private fun publish() {
            if (pending.isEmpty()) return
            output.flush()
            val batch = pending
            pending = ArrayList(DLT_BATCH_ROWS)
            lastPublish = System.nanoTime()
            onRows(batch)
            oldestUnpublishedEpochMs = Long.MAX_VALUE
        }

        /** The next connection, or null when Stop came or the window ended first. Closes the dropped one. */
        private fun reconnect(): InputStream? {
            val nextGeneration = checkNotNull(liveLogGeneration) + 1
            liveLogGeneration = null
            publish()
            onStatus(DLT_RECONNECTING_STATUS)
            runCatching { socket.close() }
            while (mayReconnect()) {
                val next = Socket()
                socket = next
                try {
                    if (isStopping) {
                        next.close()
                        return null
                    }
                    next.connect(address, DLT_CONNECT_TIMEOUT_MS)
                    next.soTimeout = DLT_PUBLISH_INTERVAL_MS
                    val stream = next.getInputStream().buffered()
                    liveLogGeneration = nextGeneration
                    onStatus(null)
                    return stream
                } catch (_: IOException) {
                    runCatching { next.close() }
                    if (stopLatch.await(DLT_RECONNECT_RETRY_MS, TimeUnit.MILLISECONDS)) return null
                }
            }
            return null
        }
    }

    override fun close() {
        if (stopRequested.compareAndSet(false, true)) {
            stopLatch.countDown()
            runCatching { socket.close() }
        }
    }
}

/** Why the recording must stop before holding [totalBytes], or null. [spaceCheckDirectory] null skips the free-space check. */
private fun CaptureSettings.storageLimitReached(totalBytes: Long, spaceCheckDirectory: File?): String? = when {
    sessionLimitBytes > 0 && totalBytes > sessionLimitBytes -> "Capture reached the session storage limit."
    spaceCheckDirectory != null && freeSpaceReserveBytes > 0 && spaceCheckDirectory.usableSpace <= freeSpaceReserveBytes ->
        "Capture reached the free-space reserve."
    else -> null
}

/** Retains the partially received header/body across timeouts, so idle UI updates never drop bytes. */
private fun InputStream.readFrameBytes(buffer: ByteArray, allowEndOfStream: Boolean = false, onIdle: () -> Unit): Boolean {
    var offset = 0
    while (offset < buffer.size) {
        val read = try {
            read(buffer, offset, buffer.size - offset)
        } catch (_: SocketTimeoutException) {
            onIdle()
            continue
        }
        if (read < 0) {
            if (offset == 0 && allowEndOfStream) return false
            throw EOFException("The DLT connection ended partway through a frame.")
        }
        offset += read
    }
    return true
}
