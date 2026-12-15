package com.indagium.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.indagium.debug.encodeBoundedDeviceScreen
import com.indagium.utils.MAX_IMAGE_BYTES
import com.indagium.utils.MAX_IMAGE_DIMENSION
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

private const val MAX_PREVIEW_IMAGE_BYTES = 16 * 1024 * 1024
private const val MAX_PREVIEW_IMAGE_PIXELS = 36_000_000L

/** Decode only after checking encoded size and source dimensions; never hand an unbounded image to Skia. */
internal fun decodeBoundedPreviewImage(bytes: ByteArray, maxPixels: Long = MAX_PREVIEW_IMAGE_PIXELS): ImageBitmap? = runCatching {
    require(bytes.size in 1..MAX_PREVIEW_IMAGE_BYTES) { "Image exceeds the safe preview size." }
    val bounded = encodeBoundedDeviceScreen(bytes, maxSourcePixels = maxPixels)
    org.jetbrains.skia.Image.makeFromEncoded(bounded.bytes).toComposeImageBitmap()
}.getOrNull()

/** Bounded file reader for library and report thumbnails. Call on an IO dispatcher. */
internal fun decodeBoundedPreviewImage(file: File, maxPixels: Long = MAX_PREVIEW_IMAGE_PIXELS): ImageBitmap? {
    if (!file.isFile || file.length() !in 1..MAX_PREVIEW_IMAGE_BYTES.toLong()) return null
    val bytes = runCatching {
        file.inputStream().use { it.readNBytes(MAX_PREVIEW_IMAGE_BYTES + 1).takeIf { data -> data.size in 1..MAX_PREVIEW_IMAGE_BYTES } }
    }.getOrNull() ?: return null
    return decodeBoundedPreviewImage(bytes, maxPixels)
}

/**
 * An image stored in notes. Notes can come from someone else, and a tiny file can claim a huge picture, so only a JPEG within the limits
 * Indagium stores images at is decoded directly (decoding is lazy: the size is known before any pixel is read). Anything else takes the
 * slower bounded path. Null when it is not a readable image or is over the limits.
 */
internal fun decodeImageBlockBitmap(bytes: ByteArray): ImageBitmap? {
    if (bytes.size > MAX_IMAGE_BYTES || !bytes.startsLikeJpeg()) return decodeBoundedPreviewImage(bytes)
    return runCatching {
        org.jetbrains.skia.Image.makeFromEncoded(bytes).use { image ->
            if (maxOf(image.width, image.height) <= MAX_IMAGE_DIMENSION) image.toComposeImageBitmap() else decodeBoundedPreviewImage(bytes)
        }
    }.getOrNull()
}

/** [bytes] as a full-size picture, or null when it is not one or has more pixels than a preview may have. */
internal fun readBoundedImage(bytes: ByteArray, maxPixels: Long = MAX_PREVIEW_IMAGE_PIXELS): BufferedImage? = runCatching {
    MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
        val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
        try {
            reader.input = stream
            if (reader.getWidth(0).toLong() * reader.getHeight(0) > maxPixels) null else reader.read(0)
        } finally {
            reader.dispose()
        }
    }
}.getOrNull()

private fun ByteArray.startsLikeJpeg(): Boolean =
    size > JPEG_START.size && JPEG_START.indices.all { this[it] == JPEG_START[it] }

private val JPEG_START = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
