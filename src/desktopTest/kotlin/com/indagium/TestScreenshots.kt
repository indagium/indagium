package com.indagium

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertTrue

/** Writes [image] to [folder]/[fileName] so it can be looked at. Folders are under build/, relative to the project root. */
internal fun savePng(folder: String, fileName: String, image: ImageBitmap) = savePng(folder, fileName, image.toAwtImage())

internal fun savePng(folder: String, fileName: String, image: BufferedImage) {
    val directory = File(folder).apply { mkdirs() }
    assertTrue(ImageIO.write(image, "png", File(directory, fileName)), "no PNG writer is available")
}
