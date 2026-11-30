package com.indagium.capture

import com.indagium.model.LogEntry
import com.indagium.utils.DLT_STANDARD_HEADER_SIZE
import com.indagium.utils.decodeDltTcpFrame
import com.indagium.utils.dltTcpFrameBodySize
import com.indagium.utils.dltTcpStorageHeader
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

const val DEFAULT_DLT_TCP_PORT = 3490
private const val MAX_TCP_PORT = 65_535
private const val NANOS_PER_MILLI = 1_000_000L
private const val DLT_CONNECT_TIMEOUT_MS = 5_000
private const val DLT_PUBLISH_INTERVAL_MS = 250
private const val DLT_BATCH_ROWS = 256
private val DLT_SERIAL_HEADER = byteArrayOf(0x44, 0x4c, 0x53, 1)

internal fun isValidTcpPort(port: Int): Boolean = port in 1..MAX_TCP_PORT

/** Receives DLT v1 over TCP and stores complete wire frames with DLT file storage headers. */
internal class DltTcpCapture : Closeable {
    private val socket = Socket()
    private val stopRequested = AtomicBoolean(false)

    val isStopping: Boolean get() = stopRequested.get()

    fun record(
        host: String,
        port: Int,
        directory: File,
        settings: CaptureSettings,
        onStarted: (File) -> Unit,
        onRows: (List<LogEntry>) -> Unit,
    ): String? = socket.use { connection ->
        val address = InetSocketAddress(host, port)
        if (address.isUnresolved) throw java.net.UnknownHostException(host)
        connection.connect(address, DLT_CONNECT_TIMEOUT_MS)
        connection.soTimeout = DLT_PUBLISH_INTERVAL_MS
        Files.createDirectories(directory.toPath())
        val captureFile = Files.createTempFile(directory.toPath(), "capture-dlt-", ".dlt").toFile()
        try {
            captureFile.outputStream().buffered().use recording@{ output ->
                onStarted(captureFile)
                val input = connection.getInputStream().buffered()
                val header = ByteArray(DLT_STANDARD_HEADER_SIZE)
                var pending = ArrayList<LogEntry>(DLT_BATCH_ROWS)
                var nextId = 1
                var storedBytes = 0L
                var lastPublish = System.nanoTime()

                fun publish() {
                    if (pending.isEmpty()) return
                    output.flush()
                    val batch = pending
                    pending = ArrayList(DLT_BATCH_ROWS)
                    lastPublish = System.nanoTime()
                    onRows(batch)
                }

                try {
                    while (!isStopping && input.readFrameBytes(header, allowEndOfStream = true, onIdle = ::publish)) {
                        if (header.contentEquals(DLT_SERIAL_HEADER)) input.readFrameBytes(header, onIdle = ::publish)
                        val body = ByteArray(dltTcpFrameBodySize(header))
                        input.readFrameBytes(body, onIdle = ::publish)
                        val receivedAt = Instant.now()
                        val row = decodeDltTcpFrame(header, body, receivedAt, nextId)
                        val storageHeader = dltTcpStorageHeader(receivedAt, row.dltEcuId)
                        val frameSize = storageHeader.size + header.size + body.size
                        // Free space is checked once per batch: usableSpace is a filesystem call.
                        settings.storageLimitReached(storedBytes + frameSize, directory.takeIf { pending.isEmpty() })
                            ?.let { return@recording it }
                        output.write(storageHeader)
                        output.write(header)
                        output.write(body)
                        storedBytes += frameSize
                        nextId++
                        pending.add(row)
                        if (pending.size == DLT_BATCH_ROWS || System.nanoTime() - lastPublish >= DLT_PUBLISH_INTERVAL_MS * NANOS_PER_MILLI) publish()
                    }
                    if (isStopping) null else "The DLT server closed the connection."
                } catch (failure: SocketException) {
                    if (isStopping) null else throw failure
                } finally {
                    publish()
                }
            }
        } finally {
            if (captureFile.length() == 0L) captureFile.delete()
        }
    }

    override fun close() {
        if (stopRequested.compareAndSet(false, true)) runCatching { socket.close() }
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
