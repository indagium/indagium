package com.indagium.utils

import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

private const val SHA_256 = "SHA-256"

/** Lowercase hex, two digits per byte. */
internal fun ByteArray.toHex(): String = HexFormat.of().formatHex(this)

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance(SHA_256).digest(bytes).toHex()

/** SHA-256 of the UTF-8 bytes of [text]. */
internal fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

/** SHA-256 of [file], read in chunks. [beforeRead] runs before each read, so a caller can stop a long hash by throwing. */
internal fun sha256Hex(file: File, bufferBytes: Int = DEFAULT_BUFFER_SIZE, beforeRead: () -> Unit = {}): String {
    val digest = MessageDigest.getInstance(SHA_256)
    file.inputStream().use { input ->
        val buffer = ByteArray(bufferBytes)
        while (true) {
            beforeRead()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHex()
}
