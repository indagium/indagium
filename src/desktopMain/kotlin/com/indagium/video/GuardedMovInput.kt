package com.indagium.video

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

private val MOV_EXTENSIONS = setOf("mp4", "mov", "m4v", "3gp", "3g2", "m4a", "m4b", "mj2", "ismv", "isma", "f4v")
private val MOV_LEADING_BOXES = setOf("ftyp", "moov", "mdat", "wide", "free", "skip", "uuid", "pnot", "styp", "sidx", "moof")
private const val BOX_HEADER_BYTES = 8
private const val BYTE_MASK = 0xff

internal fun needsGuardedMovInput(file: File): Boolean {
    if (!file.isFile) return false
    val header = file.inputStream().use { it.readNBytes(BOX_HEADER_BYTES) }
    if (header.size != BOX_HEADER_BYTES) return false
    val type = String(header, Int.SIZE_BYTES, Int.SIZE_BYTES, StandardCharsets.US_ASCII)
    if (type in MOV_LEADING_BOXES) return true
    // Android tools also write raw Annex B streams with an .mp4 extension.
    val annexB = header[0] == 0.toByte() && header[1] == 0.toByte() &&
        (header[2] == 1.toByte() || (header[2] == 0.toByte() && header[3] == 1.toByte()))
    return !annexB && file.extension.lowercase() in MOV_EXTENSIONS
}

/**
 * A seekable view of one validated MOV file. The demuxer receives the same open handle that was
 * checked, bounded by its checked length. The stream name is not a native file URL.
 */
internal class GuardedMovInput(private val file: File) : InputStream() {
    private var handle: RandomAccessFile? = null
    private var checked: BasicFileAttributes? = null
    private var markedAt = 0L
    private var position = 0L
    private var blocked: IOException? = null
    private val single = ByteArray(1)

    val size: Long get() {
        open()
        return requireNotNull(checked).size()
    }

    val offset: Long get() = position

    fun validate() {
        open()
    }

    fun throwIfBlocked() {
        blocked?.let { throw it }
    }

    private fun attributes(): BasicFileAttributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)

    private fun verifyUnchanged(input: RandomAccessFile, expected: BasicFileAttributes) {
        val current = attributes()
        if (input.length() != expected.size() || current.fileKey() != expected.fileKey() ||
            current.size() != expected.size() || current.lastModifiedTime() != expected.lastModifiedTime()
        ) {
            throw IOException("The MP4/MOV file changed while it was being read.")
        }
    }

    private fun open(): RandomAccessFile {
        throwIfBlocked()
        handle?.let { return it }
        val expected = attributes()
        val input = RandomAccessFile(file, "r")
        try {
            verifyUnchanged(input, expected)
            validateMovMetadata(input, expected.size())
            verifyUnchanged(input, expected)
            input.seek(0L)
            checked = expected
            handle = input
            return input
        } catch (failure: IOException) {
            blocked = failure
            input.close()
            throw failure
        }
    }

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and BYTE_MASK

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val input = open()
        if (length == 0) return 0
        val expected = requireNotNull(checked)
        val available = expected.size() - position
        if (available <= 0) return -1
        try {
            val count = input.read(buffer, offset, minOf(length.toLong(), available).toInt())
            verifyUnchanged(input, expected)
            if (count > 0) position += count
            return count
        } catch (failure: IOException) {
            blocked = failure
            throw failure
        }
    }

    fun seek(target: Long): Long {
        require(target >= 0L) { "Negative video input offset" }
        open().seek(target)
        position = target
        return position
    }

    override fun skip(count: Long): Long {
        if (count <= 0L) return 0L
        val skipped = minOf(count, (size - position).coerceAtLeast(0L))
        seek(position + skipped)
        return skipped
    }

    override fun markSupported(): Boolean = true

    override fun mark(readlimit: Int) {
        markedAt = position
    }

    override fun reset() {
        seek(markedAt)
    }

    override fun close() {
        val input = handle
        handle = null
        checked = null
        position = 0L
        markedAt = 0L
        input?.close()
    }

    override fun toString(): String = "indagium-guarded-input:"
}
