package com.indagium

import com.indagium.utils.sha256Hex
import com.indagium.utils.toHex
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DigestsTest {
    @Test
    fun hexIsLowercaseAndTwoDigitsPerByte() {
        assertEquals("000f10ff80", byteArrayOf(0, 15, 16, -1, -128).toHex())
    }

    @Test
    fun textBytesAndFileGiveTheSameDigest() {
        val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val file = File.createTempFile("digest", ".txt")
        try {
            file.writeText("abc")
            assertEquals(expected, sha256Hex("abc"))
            assertEquals(expected, sha256Hex("abc".toByteArray()))
            assertEquals(expected, sha256Hex(file, bufferBytes = 2))
        } finally {
            file.delete()
        }
    }

    @Test
    fun aThrowingCheckStopsTheFileHash() {
        val file = File.createTempFile("digest", ".txt")
        try {
            file.writeText("abc")
            assertFailsWith<InterruptedException> { sha256Hex(file) { throw InterruptedException() } }
        } finally {
            file.delete()
        }
    }
}
