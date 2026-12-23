package com.indagium.capture

import com.github.luben.zstd.ZstdOutputStream
import com.indagium.generated.BuildInfo
import com.indagium.utils.sha256Hex
import com.indagium.utils.toHex
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipMethod
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater

// Bytes in and out of a capture archive: ZIP writing, hashing, verified extraction, bounded copies and safe paths.

private const val COPY_BUFFER_BYTES = 128 * 1024

internal fun asset(path: String, file: File): CaptureArchiveAsset =
    CaptureArchiveAsset(path, file.length(), sha256(file))

internal fun sha256(file: File): String = sha256Hex(file, COPY_BUFFER_BYTES) { checkNotInterrupted() }

private val ALREADY_COMPRESSED_EXTENSIONS = setOf("mkv", "mp4", "png", "jpg", "jpeg", "webp")

private fun isAlreadyCompressedMedia(path: String): Boolean =
    path.substringAfterLast('.', "").lowercase() in ALREADY_COMPRESSED_EXTENSIONS

internal fun writeZip(work: File, destination: File, descriptor: CaptureArchiveDescriptor, logCodec: CaptureArchiveLogCodec) =
    CaptureArchiveZipWriter.write(work, destination, descriptor, logCodec)

/** ZIP serialization path for real archives. */
internal object CaptureArchiveZipWriter {
    fun write(
        work: File,
        destination: File,
        descriptor: CaptureArchiveDescriptor,
        logCodec: CaptureArchiveLogCodec = CaptureArchiveLogCodec.DEFLATE,
    ) {
        // The Path constructor opens a seekable output: sizes and CRCs are patched into each local
        // header after the data, so unknown-size DEFLATE entries (video can reach 20 GiB) still get
        // ZIP64 when needed. A stream-backed output would downgrade those entries to Zip64Mode.Never.
        ZipArchiveOutputStream(destination.toPath()).use { zip ->
            zip.setUseZip64(Zip64Mode.AsNeeded)
            val paths = listOf(CAPTURE_DESCRIPTOR_NAME, CAPTURED_WITH_INDAGIUM_NAME) + descriptor.assets().map { it.path }
            paths.forEach { path ->
                checkNotInterrupted()
                val source = resolveSafe(work, path)
                if (logCodec == CaptureArchiveLogCodec.ZSTD && path == descriptor.log.path) {
                    writeZstdEntry(zip, work, path, source)
                } else {
                    // H.264/Opus video and PNG/JPEG/WebP screenshots are already compressed: DEFLATE only
                    // burns CPU for ~0% gain. Level is per entry and needs no CRC pre-pass (unlike STORED).
                    zip.setLevel(if (isAlreadyCompressedMedia(path)) Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                    zip.putArchiveEntry(
                        ZipArchiveEntry(path).apply {
                            method = ZipMethod.DEFLATED.code
                            time = 0
                        },
                    )
                    source.inputStream().use { input -> copyInterruptibly(input, zip) }
                    zip.closeArchiveEntry()
                }
            }
        }
    }

    /**
     * commons-compress cannot zstd-compress a streamed entry itself: for method 93 `putArchiveEntry`
     * would compute the entry CRC over the compressed bytes. So the log is compressed to a temp file
     * first (CRC and size of the uncompressed bytes collected on the way) and then copied in as a
     * raw, fully pre-described entry via `addRawArchiveEntry`.
     */
    private fun writeZstdEntry(zip: ZipArchiveOutputStream, work: File, path: String, source: File) {
        val compressed = File.createTempFile(".zstd-", ".tmp", work)
        try {
            val crc = CRC32()
            var uncompressedBytes = 0L
            ZstdOutputStream(BufferedOutputStream(compressed.outputStream()), COMPACT_LOG_ZSTD_LEVEL).use { zstd ->
                zstd.setWorkers(compactLogZstdWorkers(Runtime.getRuntime().availableProcessors()))
                source.inputStream().use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        checkNotInterrupted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        crc.update(buffer, 0, count)
                        uncompressedBytes += count
                        zstd.write(buffer, 0, count)
                    }
                }
            }
            val entry = ZipArchiveEntry(path).apply {
                method = ZipMethod.ZSTD.code
                size = uncompressedBytes
                compressedSize = compressed.length()
                this.crc = crc.value
                time = 0
            }
            compressed.inputStream().use { input -> zip.addRawArchiveEntry(entry, input) }
        } finally {
            compressed.delete()
        }
    }
}

/** `captured_with_indagium.txt` — a plain-text hint for anyone who opens the archive outside Indagium
 *  (e.g. a bug tracker's inline zip preview). Not a tracked/hashed asset (see `scanZipEntries` and
 *  [CaptureArchiveDescriptor.assets] — it's deliberately absent from both), just a fixed courtesy
 *  file every export writes and `scanZipEntries`/`openZip` allow through unreferenced. */
internal fun writeCapturedWithIndagiumBlurb(
    work: File,
    compact: Boolean = false,
    zstdLog: Boolean = false,
    logEntryName: String = "logcat.log",
) {
    val extension = if (compact) ".ind" else ".zip"
    val zstdNote = if (zstdLog) {
        "$logEntryName is compressed with zstd (ZIP method 93), so some unzip tools cannot extract it; " +
            "open the archive in Indagium instead.\n"
    } else {
        ""
    }
    File(work, CAPTURED_WITH_INDAGIUM_NAME).writeText(
        "Captured with Indagium ${BuildInfo.APP_VERSION} — https://indagium.com\n" +
            "Open this $extension in Indagium to see the synced log, video and markers together.\n" +
            zstdNote,
        Charsets.UTF_8,
    )
}

internal fun saturatingAdd(a: Long, b: Long): Long = if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

internal fun extractVerified(input: InputStream, target: File, asset: CaptureArchiveAsset, limit: Long) {
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    target.outputStream().buffered().use { output ->
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            count += read
            require(count <= limit) { "Capture asset exceeds its size limit: ${asset.path}" }
            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
        }
    }
    // No exact-size cross-check any more — v3's own JSON carries no per-asset declared size (see
    // CaptureArchiveAsset's own doc), only a limit and a SHA-256, and the hash below is a strictly
    // stronger integrity guarantee than a size match ever was on its own.
    val actual = digest.digest().toHex()
    require(actual == asset.sha256) { "Capture asset checksum mismatch: ${asset.path}" }
}

internal class LimitedInputStream(delegate: InputStream, private var remaining: Long) : FilterInputStream(delegate) {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val value = super.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0) return -1
        val count = super.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count > 0) remaining -= count
        return count
    }
}

internal fun forEachCompleteLine(
    input: InputStream,
    maxLineBytes: Int,
    rejectTrailingPartial: Boolean = false,
    block: (String) -> Unit,
) {
    val line = ByteArrayOutputStream()
    while (true) {
        checkNotInterrupted()
        val value = input.read()
        if (value < 0) break
        if (value == '\n'.code) {
            val bytes = line.toByteArray()
            val length = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
            if (length > 0) block(bytes.copyOf(length).toString(Charsets.UTF_8))
            line.reset()
        } else {
            require(line.size() < maxLineBytes) { "Capture mapping line exceeds the size limit" }
            line.write(value)
        }
    }
    require(!rejectTrailingPartial || line.size() == 0) { "Capture mapping ends with an incomplete line" }
}

internal fun copyInterruptibly(input: InputStream, output: OutputStream): Long {
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var total = 0L
    while (true) {
        checkNotInterrupted()
        val count = input.read(buffer)
        if (count < 0) return total
        output.write(buffer, 0, count)
        total += count
    }
}

internal fun copyExactly(input: InputStream, output: OutputStream, length: Long) {
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var remaining = length
    while (remaining > 0) {
        checkNotInterrupted()
        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) throw CaptureArchiveException("Capture source was truncated during export")
        output.write(buffer, 0, count)
        remaining -= count
    }
}

internal fun normalizedEntryName(name: String): String = name.replace('\\', '/')

internal fun isSafeRelativePath(raw: String): Boolean {
    if (raw.isBlank() || raw.indexOf('\u0000') >= 0 || raw.startsWith('/') || raw.startsWith('\\')) return false
    if (Regex("^[A-Za-z]:").containsMatchIn(raw)) return false
    val normalized = normalizedEntryName(raw)
    val parts = normalized.split('/')
    return parts.none { it.isBlank() || it == "." || it == ".." }
}

internal fun resolveSafe(root: File, relative: String): File {
    require(isSafeRelativePath(relative)) { "Unsafe capture asset path: $relative" }
    val normalizedRoot = root.toPath().toAbsolutePath().normalize()
    val resolved = normalizedRoot.resolve(normalizedEntryName(relative)).normalize()
    require(resolved.startsWith(normalizedRoot)) { "Capture asset escapes its root: $relative" }
    return resolved.toFile()
}

internal fun hasSymbolicLink(root: File, target: File): Boolean {
    val rootPath = root.toPath().toAbsolutePath().normalize()
    var current = target.toPath().toAbsolutePath().normalize()
    while (current.startsWith(rootPath) && current != rootPath) {
        if (Files.isSymbolicLink(current)) return true
        current = current.parent ?: break
    }
    return Files.isSymbolicLink(rootPath)
}

internal fun checkNotInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Capture export cancelled")
}
