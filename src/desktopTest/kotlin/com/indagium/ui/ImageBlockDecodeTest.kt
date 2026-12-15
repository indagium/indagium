package com.indagium.ui

import com.indagium.utils.downscaleAndEncodeJpeg
import org.junit.Test
import java.awt.Color
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Images in notes may come from someone else's file, so none may be decoded at whatever size it claims. */
class ImageBlockDecodeTest {
    private fun encoded(width: Int, height: Int, format: String, type: Int = BufferedImage.TYPE_INT_RGB): ByteArray {
        val image = BufferedImage(width, height, type)
        image.createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, width, height)
            dispose()
        }
        return ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, format, it)) }.toByteArray()
    }

    /** [jpeg] with the size in its frame header replaced: a small file that claims a huge picture. */
    private fun claiming(jpeg: ByteArray, side: Int): ByteArray = jpeg.copyOf().also { bytes ->
        val frame = (0 until bytes.size - 1).first { bytes[it] == 0xFF.toByte() && bytes[it + 1] == 0xC0.toByte() }
        listOf(5, 7).forEach { offset ->
            bytes[frame + offset] = (side shr 8).toByte()
            bytes[frame + offset + 1] = side.toByte()
        }
    }

    @Test
    fun anImageIndagiumStoredKeepsItsSizeAndPixels() {
        val stored = assertNotNull(downscaleAndEncodeJpeg(encoded(1920, 1080, "png")))
        val bitmap = assertNotNull(decodeImageBlockBitmap(stored))
        assertEquals(1280 to 720, bitmap.width to bitmap.height)
        val pixel = IntArray(1).also { bitmap.readPixels(it, startX = 640, startY = 360, width = 1, height = 1) }.single()
        assertEquals(0xFFFFFFFF.toInt(), pixel)
    }

    @Test
    fun aSmallFileThatClaimsAHugePictureIsRefused() {
        val hugePng = encoded(7_000, 6_000, "png", BufferedImage.TYPE_BYTE_BINARY)
        val hugeJpeg = claiming(encoded(16, 16, "jpg"), side = 60_000)
        listOf(hugePng, hugeJpeg).forEach { bytes ->
            assertTrue(bytes.size < 100 * 1024)
            assertNull(decodeImageBlockBitmap(bytes))
            assertFalse(ImageTransferable(bytes, "frame").isDataFlavorSupported(DataFlavor.imageFlavor))
        }
    }

    @Test
    fun aLargerPictureThanNotesStoreIsReducedWhileDecoding() {
        listOf("png", "jpg").forEach { format ->
            val bytes = encoded(3_000, 2_000, format)
            val bitmap = assertNotNull(decodeImageBlockBitmap(bytes))
            assertTrue(maxOf(bitmap.width, bitmap.height) in 500..1_440, "${bitmap.width}x${bitmap.height}")
            assertTrue(ImageTransferable(bytes, "frame").isDataFlavorSupported(DataFlavor.imageFlavor))
        }
    }

    @Test
    fun aFormatNotesNeverStoreDoesNotReachTheGraphicsLibrary() {
        val webp = Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
        assertNull(decodeImageBlockBitmap(webp))
        assertNull(decodeImageBlockBitmap(byteArrayOf()))
        assertNull(decodeImageBlockBitmap("not an image".toByteArray()))
    }
}
