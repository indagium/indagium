package com.indagium.capture

import org.bytedeco.javacv.Frame
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull

private const val PADDING_BYTE: Byte = 0x5A
private const val FRAME_TIME_US = 1_234_000L
private const val RED = 7
private const val OPAQUE_ALPHA = 0xFF
private const val ALPHA_SHIFT = 24
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8

/** A decoded BGRA frame becomes a live preview picture in one copy, with the decoder's row padding left out. */
class LivePreviewFrameTest {
    /** A [width] x [height] BGRA frame on the heap whose rows are [stride] bytes; pixel (x, y) is B=x, G=y, R=[RED], A=255. */
    private fun frame(width: Int, height: Int, stride: Int): Frame {
        val bytes = ByteArray(stride * height) { PADDING_BYTE } // padding bytes that must not reach the picture
        for (y in 0 until height) {
            for (x in 0 until width) {
                val at = y * stride + x * 4
                bytes[at] = x.toByte()
                bytes[at + 1] = y.toByte()
                bytes[at + 2] = RED.toByte()
                bytes[at + 3] = OPAQUE_ALPHA.toByte()
            }
        }
        return Frame().apply {
            imageWidth = width
            imageHeight = height
            imageStride = stride
            image = arrayOf(ByteBuffer.wrap(bytes))
            timestamp = FRAME_TIME_US
        }
    }

    private fun expectedPixels(width: Int, height: Int) =
        IntArray(width * height) { index ->
            (OPAQUE_ALPHA shl ALPHA_SHIFT) or (RED shl RED_SHIFT) or ((index / width) shl GREEN_SHIFT) or (index % width)
        }

    @Test
    fun paddedRowsAreCopiedWithoutThePadding() {
        val picture = requireNotNull(frame(width = 3, height = 2, stride = 16).toLivePreviewFrame())

        assertEquals(3, picture.width)
        assertEquals(2, picture.height)
        assertEquals(FRAME_TIME_US, picture.presentationTimeUs)
        assertEquals(3 * 2 * 4, picture.bgra.size)
        assertContentEquals(expectedPixels(3, 2), picture.argbPixels())
    }

    @Test
    fun packedRowsAreCopiedWholeAndTheFrameOwnsItsBytes() {
        val source = frame(width = 4, height = 3, stride = 16)
        val picture = requireNotNull(source.toLivePreviewFrame())

        assertContentEquals(expectedPixels(4, 3), picture.argbPixels())
        // The decoder reuses its buffer for the next frame: the picture must not share it.
        (source.image[0] as ByteBuffer).put(0, 99)
        assertEquals(0, picture.bgra[0].toInt())
        assertNotSame(picture.argbPixels(), picture.argbPixels())
    }

    @Test
    fun aFrameWithoutPixelsGivesNoPicture() {
        assertNull(Frame().toLivePreviewFrame())
        assertNull(frame(width = 2, height = 2, stride = 8).apply { imageWidth = 0 }.toLivePreviewFrame())
    }
}
