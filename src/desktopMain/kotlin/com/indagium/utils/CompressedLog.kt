package com.indagium.utils

import com.indagium.model.LogFormatProfile
import org.apache.commons.compress.compressors.CompressorStreamFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

// A bare compressed single log (foo.log.gz, foo.txt.bz2) is parsed straight from the decompressed stream,
// without ever writing the uncompressed content to disk.

// Counts bytes as they pass through; it never fails closed (budgets are BoundedInputStream's job). Used by DltParser.kt
// for the byte offsets of its tolerant-framing marker rows and by BugReportZip.kt.
internal class CountingInputStream(private val delegate: InputStream) : InputStream() {
    var count = 0L
        private set

    override fun read(): Int {
        val b = delegate.read()
        if (b >= 0) count++
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) count += n
        return n
    }

    override fun close() = delegate.close()
}

// Raw decompressed bytes, uninterpreted — callers that just want a stream (rather than parsed
// entries) go through here, same shape as openArchiveCandidateStream for an archive entry.
fun openCompressedLogStream(file: File, compressorName: String): InputStream =
    CompressorStreamFactory().createCompressorInputStream(compressorName, BufferedInputStream(FileInputStream(file)))

/** Parses a bare compressed log. Content detection runs on the decompressed bytes, never on the name alone. */
fun parseCompressedLogResultWithProfiles(
    file: File,
    compressorName: String,
    profiles: List<LogFormatProfile>,
    profile: LogFormatProfile? = null,
    maxBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
): ParsedLog {
    // The same BoundedInputStream an archive entry gets (see its doc comment): a hostile or corrupt .gz can
    // decompress to far more than its on-disk size implies.
    return BoundedInputStream(openCompressedLogStream(file, compressorName), maxBytes).use { stream ->
        // Strip only the compressor suffix, e.g. capture.dlt.gz becomes capture.dlt.
        parseLogContent(
            stream,
            fileName = file.nameWithoutExtension,
            profile = profile,
            profiles = profiles,
            sourceClockId = file.absolutePath,
        )
    }
}

fun parseLogFileResultWithProfiles(
    file: File,
    profiles: List<LogFormatProfile>,
    profile: LogFormatProfile? = null,
): ParsedLog {
    return when (val format = detectArchiveFormat(file)) {
        is ArchiveFormat.CompressedFile -> parseCompressedLogResultWithProfiles(file, format.compressorName, profiles, profile)
        else -> file.inputStream().use {
            parseLogContent(
                it, fileName = file.name, profile = profile, profiles = profiles, sourceClockId = file.absolutePath, indexSource = file,
            )
        }
    }
}
