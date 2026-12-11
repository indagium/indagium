package com.indagium.video

import java.io.IOException
import java.io.RandomAccessFile
import java.util.PriorityQueue

private const val HEADER_BYTES = 8L
private const val MAX_BOX_DEPTH = 12
private const val MAX_PENDING_INDEX_TARGETS = 1_000_000
private const val MAX_BOX_COUNT = 250_000L

// A fragmented recording repeats a moof and its mdat for as long as it runs, so each complete fragment pays for its own boxes: those
// inside its moof up to this many, and the ones around it (the moof itself, its mdat, styp, sidx, prft, emsg).
private const val MAX_FRAGMENT_BOX_COUNT = 4_096L
private const val FRAGMENT_SIBLING_BOX_COUNT = 8L
private const val FRAGMENT_HEADER_BODY_BYTES = 8L
private const val MAX_META_HEADER_BYTES = 4096L
private const val MAX_AMBIGUOUS_METADATA_BYTES = 16L * 1024 * 1024
private const val MAX_AMBIGUOUS_PROTECTION_HEADERS = 64
private const val METADATA_SCAN_BUFFER_BYTES = 8 * 1024
private const val BYTE_MASK = 0xffL
private const val PROTECTION_BOX = 0x70737368 // pssh
private const val COMPRESSED_MOVIE_BOX = 0x636d6f76 // cmov
private const val META_BOX = 0x6d657461 // meta
private const val HANDLER_BOX = 0x68646c72 // hdlr
private const val SAMPLE_DESCRIPTIONS = 0x73747364 // stsd
private const val GLOBAL_CODEC_DATA = 0x676c626c // glbl
private const val FIELD_ORDER = 0x6669656c // fiel
private const val ITEM_PROPERTIES = 0x69707270 // iprp
private const val SEGMENT_INDEX = 0x73696478 // sidx
private const val MOVIE_FRAGMENT = 0x6d6f6f66 // moof
private const val FRAGMENT_SEQUENCE = 0x6d666864 // mfhd
private const val TRACK_FRAGMENT_HEADER = 0x74666864 // tfhd
private const val COMPRESSED_DESCRIPTOR = 0x64636f6d7a6c6962L // dcomzlib
private const val VISUAL_SAMPLE_HEADER_BYTES = 78L
private const val AUDIO_SAMPLE_HEADER_BYTES = 28L
private const val SAMPLE_ENTRY_BASE_BYTES = 8L
private const val VISUAL_DEPTH_OFFSET = 74L
private const val VISUAL_DEPTH_MASK = 0x1f
private val paletteDepths = setOf(2, 4, 8)
private val containers = setOf(
    "moov", "trak", "mdia", "minf", "stbl", "dinf", "edts", "mvex", "moof", "traf", "tref", "udta", "wave", "sinf", "schi", "ilst",
).mapTo(HashSet(), ::fourCc)
private val visualSampleTypes = setOf("avc1", "avc3", "hvc1", "hev1", "av01", "vp08", "vp09", "mp4v", "jpeg").mapTo(HashSet(), ::fourCc)
private val audioSampleTypes = setOf("mp4a", "Opus", "fLaC", "alac", "ac-3", "ec-3", "sowt", "twos", "lpcm", "ipcm", "fpcm", "ulaw", "alaw")
    .mapTo(HashSet(), ::fourCc)

internal fun validateMovMetadata(input: RandomAccessFile, fileSize: Long) {
    MovMetadataGuard(input, fileSize).validate()
}

private data class MovBox(val type: Int, val body: Long, val end: Long)

private class MovMetadataGuard(private val input: RandomAccessFile, private val fileSize: Long) {
    private var boxCount = 0L
    private var boxLimit = MAX_BOX_COUNT
    private var fragmentHasSequence = false
    private var fragmentHasTrack = false
    private var ambiguousBytes = 0L
    private var ambiguousProtectionHeaders = 0

    // Where the segment indexes read so far say a top-level box starts, for the starts the walk has not reached yet.
    private val indexTargets = PriorityQueue<Long>()

    fun validate() {
        inspectBoxes(0L, fileSize, depth = 0)
        invalidIf(indexTargets.isNotEmpty())
    }

    private fun throwIfInterrupted() {
        if (Thread.currentThread().isInterrupted) throw IOException("MP4/MOV metadata check interrupted.")
    }

    private fun inspectBoxes(start: Long, end: Long, depth: Int) {
        invalidIf(depth > MAX_BOX_DEPTH || start > end)
        var offset = start
        while (end - offset >= HEADER_BYTES) {
            throwIfInterrupted()
            invalidIf(++boxCount > boxLimit)
            val box = readBox(offset, end)
            if (depth == 0) matchIndexTargets(offset)
            when (box.type) {
                PROTECTION_BOX, COMPRESSED_MOVIE_BOX -> unsupported()
                MOVIE_FRAGMENT -> if (depth == 0) inspectFragment(box) else inspectBoxes(box.body, box.end, depth + 1)
                FRAGMENT_SEQUENCE -> if (box.end - box.body >= FRAGMENT_HEADER_BODY_BYTES) fragmentHasSequence = true
                TRACK_FRAGMENT_HEADER -> if (box.end - box.body >= FRAGMENT_HEADER_BODY_BYTES) fragmentHasTrack = true
                in containers -> inspectBoxes(box.body, box.end, depth + 1)
                SAMPLE_DESCRIPTIONS -> inspectSampleDescriptions(box, depth)
                GLOBAL_CODEC_DATA -> inspectGlobalCodecData(box, depth)
                ITEM_PROPERTIES -> throw IOException("MP4/MOV item property catalogs are unsupported.")
                META_BOX -> inspectMeta(box, depth)
                SEGMENT_INDEX -> inspectSegmentIndex(box)
            }
            offset = box.end
        }
        // The native box reader ignores short padding at the end of a container.
    }

    /**
     * A complete fragment (a sequence header and a track's header) raises the limit by what it holds, so a recording is never refused
     * for its length. The check stays linear in the file's size, and everything else shares the fixed limit.
     */
    private fun inspectFragment(box: MovBox) {
        val before = boxCount
        val limit = boxLimit
        fragmentHasSequence = false
        fragmentHasTrack = false
        boxLimit = maxOf(limit, before + MAX_FRAGMENT_BOX_COUNT)
        inspectBoxes(box.body, box.end, depth = 1)
        val complete = fragmentHasSequence && fragmentHasTrack
        boxLimit = if (complete) limit + minOf(boxCount - before, MAX_FRAGMENT_BOX_COUNT) + FRAGMENT_SIBLING_BOX_COUNT else limit
        invalidIf(boxCount > boxLimit)
    }

    private fun readBox(start: Long, end: Long): MovBox {
        input.seek(start)
        val declaredSize = readUnsignedInt()
        val type = input.readInt()
        val size = when (declaredSize) {
            0L -> end - start
            1L -> {
                invalidIf(end - input.filePointer < Long.SIZE_BYTES)
                input.readLong()
            }
            else -> declaredSize
        }
        val body = input.filePointer
        invalidIf(size < body - start || size > end - start)
        return MovBox(type, body, start + size)
    }

    /** QuickTime and ISO metadata can place hdlr at different word offsets. */
    private fun inspectMeta(box: MovBox, depth: Int) {
        var offset = box.body + Int.SIZE_BYTES
        while (box.end - offset >= Int.SIZE_BYTES) {
            invalidIf(offset - box.body > MAX_META_HEADER_BYTES)
            input.seek(offset)
            if (input.readInt() == HANDLER_BOX) {
                inspectBoxes(offset - Int.SIZE_BYTES, box.end, depth + 1)
                return
            }
            offset += Int.SIZE_BYTES
        }
    }

    private fun inspectSampleDescriptions(box: MovBox, depth: Int) {
        invalidIf(box.end - box.body < HEADER_BYTES)
        input.seek(box.body + Int.SIZE_BYTES)
        val entries = readUnsignedInt()
        var offset = input.filePointer
        invalidIf(entries > (box.end - offset) / HEADER_BYTES || entries > boxLimit - boxCount)
        repeat(entries.toInt()) {
            boxCount++
            val entry = readBox(offset, box.end)
            invalidIf(entry.body - offset != HEADER_BYTES || entry.end - entry.body < SAMPLE_ENTRY_BASE_BYTES)
            val children = sampleChildren(entry)
            if (children == null) inspectAmbiguousMetadata(entry) else inspectBoxes(children, entry.end, depth + 1)
            offset = entry.end
        }
    }

    private fun sampleChildren(entry: MovBox): Long? = when (entry.type) {
        in visualSampleTypes -> {
            invalidIf(entry.end - entry.body < VISUAL_SAMPLE_HEADER_BYTES)
            input.seek(entry.body + VISUAL_DEPTH_OFFSET)
            // Palette-bearing descriptions use a variable-length table before their child boxes.
            val depth = input.readUnsignedShort() and VISUAL_DEPTH_MASK
            (entry.body + VISUAL_SAMPLE_HEADER_BYTES).takeUnless { depth in paletteDepths }
        }

        in audioSampleTypes -> {
            invalidIf(entry.end - entry.body < AUDIO_SAMPLE_HEADER_BYTES)
            input.seek(entry.body + SAMPLE_ENTRY_BASE_BYTES)
            (entry.body + AUDIO_SAMPLE_HEADER_BYTES).takeIf { input.readUnsignedShort() == 0 }
        }

        else -> null
    }

    private fun inspectGlobalCodecData(box: MovBox, depth: Int) {
        if (box.end - box.body < HEADER_BYTES) return
        input.seek(box.body)
        if (readUnsignedInt() == box.end - box.body && input.readInt() == FIELD_ORDER) {
            inspectBoxes(box.body, box.end, depth + 1)
        }
    }

    private fun inspectAmbiguousMetadata(box: MovBox) {
        ambiguousBytes += box.end - box.body
        invalidIf(ambiguousBytes > MAX_AMBIGUOUS_METADATA_BYTES)
        input.seek(box.body)
        val bytes = ByteArray(METADATA_SCAN_BUFFER_BYTES)
        var left = box.end - box.body
        var tail = 0L
        var previous = 0L
        var earlier = 0L
        while (left > 0) {
            val count = minOf(left, bytes.size.toLong()).toInt()
            input.readFully(bytes, 0, count)
            for (index in 0 until count) {
                earlier = (earlier shl Byte.SIZE_BITS) or (previous ushr (Long.SIZE_BITS - Byte.SIZE_BITS))
                previous = (previous shl Byte.SIZE_BITS) or (tail ushr (Long.SIZE_BITS - Byte.SIZE_BITS))
                tail = (tail shl Byte.SIZE_BITS) or (bytes[index].toLong() and BYTE_MASK)
                if (tail.toInt() == PROTECTION_BOX && ++ambiguousProtectionHeaders > MAX_AMBIGUOUS_PROTECTION_HEADERS) unsupported()
                if (tail == COMPRESSED_DESCRIPTOR &&
                    ((previous ushr Int.SIZE_BITS).toInt() == COMPRESSED_MOVIE_BOX || (earlier ushr Int.SIZE_BITS).toInt() == COMPRESSED_MOVIE_BOX)
                ) unsupported()
            }
            left -= count
        }
    }

    /**
     * The demuxer can resume parsing top-level boxes at segment offsets. Require each index
     * target to begin at one of the validated boundaries before treating media data as opaque.
     * Targets only point forward, so the walk over the top-level boxes meets each one in turn ([matchIndexTargets]).
     */
    private fun inspectSegmentIndex(box: MovBox) {
        invalidIf(box.end - box.body < 24)
        input.seek(box.body)
        val version = input.readUnsignedByte()
        invalidIf(version !in 0..1)
        input.seek(box.body + if (version == 0) 16L else 20L)
        if (version == 1) invalidIf(box.end - input.filePointer < Long.SIZE_BYTES + 4)
        val firstOffset = if (version == 0) readUnsignedInt() else input.readLong()
        invalidIf(firstOffset < 0 || firstOffset > fileSize - box.end)
        var target = box.end + firstOffset
        input.readUnsignedShort()
        val count = input.readUnsignedShort()
        invalidIf(count == 0 || count.toLong() * 12 > box.end - input.filePointer)
        invalidIf(count > MAX_PENDING_INDEX_TARGETS - indexTargets.size)
        repeat(count) {
            indexTargets += target
            val length = readUnsignedInt()
            invalidIf(length <= 0L || length > Int.MAX_VALUE || length > fileSize - target)
            target += length
            input.skipBytes(8)
        }
    }

    /** The walk reached the top-level box at [offset]: a target before it is inside another box. */
    private fun matchIndexTargets(offset: Long) {
        while (true) {
            val target = indexTargets.peek() ?: return
            if (target > offset) return
            invalidIf(target < offset)
            indexTargets.poll()
        }
    }

    private fun readUnsignedInt(): Long = Integer.toUnsignedLong(input.readInt())

    private fun invalidIf(invalid: Boolean) {
        if (invalid) throw IOException("Unsupported or invalid MP4/MOV box layout.")
    }

    private fun unsupported(): Nothing = throw IOException("MP4/MOV protection metadata or compressed QuickTime metadata is unsupported.")
}

private fun fourCc(text: String): Int = text.fold(0) { value, character -> (value shl Byte.SIZE_BITS) or character.code }
