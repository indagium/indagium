package com.indagium.video

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

// File extension is a hint. These leading box names also recognize media opened from a renamed file.
private val MOV_EXTENSIONS = setOf("mp4", "mov", "m4v", "3gp", "3g2", "m4a", "m4b", "mj2", "ismv", "isma", "f4v")
private val MOV_LEADING_BOXES = setOf("ftyp", "moov", "mdat", "wide", "free", "skip", "uuid", "pnot", "styp", "sidx", "moof")
private const val BOX_HEADER_BYTES = 8
private const val PSSH_TAG = 0x70737368
private const val CMOV_TAG = 0x636d6f76
private const val QUICKTIME_ZLIB_HEADER = 0x64636f6d7a6c6962L // dcomzlib
private const val LOOKBEHIND_BYTES = 3 * Long.SIZE_BYTES - 1
private const val BYTE_MASK = 0xff
internal const val MOV_PROTECTION_HEADER_BUDGET = 64

internal fun needsGuardedMovInput(file: File): Boolean {
    if (!file.isFile) return false
    if (file.extension.lowercase() in MOV_EXTENSIONS) return true
    val header = file.inputStream().use { it.readNBytes(BOX_HEADER_BYTES) }
    return header.size == BOX_HEADER_BYTES && String(header, Int.SIZE_BYTES, Int.SIZE_BYTES, StandardCharsets.US_ASCII) in MOV_LEADING_BOXES
}

/**
 * A seekable file view with a small per-open budget for potential protection headers. The bundled
 * demuxer handles them even without a key. Counting every candidate keeps the bound across parser
 * retries and fragments while allowing incidental matches in ordinary media and padding.
 * Compressed QuickTime metadata is unsupported because it can hide headers from the budget.
 * The stream has no native file URL, so an FFmpeg retry cannot reopen it directly.
 */
internal class GuardedMovInput(private val file: File) : InputStream() {
    private var handle: RandomAccessFile? = null
    private var markedAt = 0L
    private var position = 0L
    private var tail = 0L
    private var preceding = 0L
    private var earlier = 0L
    private var protectionHeaders = 0
    private var blocked: IOException? = null
    private val single = ByteArray(1)
    private val lookbehind = ByteArray(LOOKBEHIND_BYTES)

    val size: Long get() = open().length()
    val offset: Long get() = position

    fun throwIfBlocked() {
        blocked?.let { throw it }
    }

    private fun open(): RandomAccessFile {
        throwIfBlocked()
        return handle ?: RandomAccessFile(file, "r").also { handle = it }
    }

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and BYTE_MASK

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = open().read(buffer, offset, length)
        if (count <= 0) return count
        for (index in offset until offset + count) {
            rememberByte(buffer[index])
            if (tail.toInt() == PSSH_TAG && ++protectionHeaders > MOV_PROTECTION_HEADER_BUDGET) {
                block("MP4/MOV protection metadata exceeds the supported limit.")
            }
            if (tail == QUICKTIME_ZLIB_HEADER && isCompressedQuickTimeBox()) {
                block("Compressed QuickTime metadata is unsupported.")
            }
        }
        position += count
        return count
    }

    fun seek(target: Long): Long {
        require(target >= 0L) { "Negative video input offset" }
        val input = open()
        if (target == position) return position
        val prefix = minOf(target, LOOKBEHIND_BYTES.toLong()).toInt()
        input.seek(target - prefix)
        val read = input.read(lookbehind, 0, prefix)
        resetLookbehind()
        for (index in 0 until read) rememberByte(lookbehind[index])
        input.seek(target)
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
        position = 0L
        markedAt = 0L
        protectionHeaders = 0
        resetLookbehind()
        input?.close()
    }

    override fun toString(): String = "indagium-guarded-input:"

    private fun rememberByte(byte: Byte) {
        earlier = (earlier shl Byte.SIZE_BITS) or (preceding ushr (Long.SIZE_BITS - Byte.SIZE_BITS))
        preceding = (preceding shl Byte.SIZE_BITS) or (tail ushr (Long.SIZE_BITS - Byte.SIZE_BITS))
        tail = (tail shl Byte.SIZE_BITS) or (byte.toLong() and BYTE_MASK.toLong())
    }

    // The compression descriptor begins at a fixed offset after cmov, with one extra word for an extended size.
    private fun isCompressedQuickTimeBox(): Boolean =
        (preceding ushr Int.SIZE_BITS).toInt() == CMOV_TAG || (earlier ushr Int.SIZE_BITS).toInt() == CMOV_TAG

    private fun resetLookbehind() {
        tail = 0L
        preceding = 0L
        earlier = 0L
    }

    private fun block(message: String): Nothing {
        val failure = IOException(message)
        blocked = failure
        throw failure
    }
}
