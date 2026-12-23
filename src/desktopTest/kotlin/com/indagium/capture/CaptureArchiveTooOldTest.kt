package com.indagium.capture

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private const val TOO_OLD_MESSAGE =
    "This recording was saved by Indagium 1.8.12 or earlier, and this version can no longer open it. " +
        "Open it in Indagium 1.10.1 and save it again to convert it."

/** Descriptor versions 1 to 4 are refused with a message that says how to convert the recording. */
class CaptureArchiveTooOldTest {
    // Versions 1 and 2 named the key "formatVersion" and nested their files; 3 and 4 name it "version".
    private val oldDescriptors = mapOf(
        1 to """{"format":"indagium-capture","formatVersion":1,"sessionId":"old","log":{"path":"logs/logcat.log"}}""",
        2 to """{"format":"indagium-capture","formatVersion":2,"sessionId":"old","log":{"path":"logs/logcat.log"}}""",
        3 to """{"format":"indagium-capture","version":3,"sessionId":"old","log":"logcat.log","sync":null}""",
        4 to """{"format":"indagium-capture","version":4,"sessionId":"old","log":"logcat.log","sync":{"row":1,"videoMs":0}}""",
    )

    @Test
    fun everyOldVersionInAZipSaysHowToConvertIt() = withRoot { root ->
        oldDescriptors.forEach { (version, descriptor) ->
            val zip = File(root, "v$version.zip")
            ZipOutputStream(zip.outputStream()).use { out ->
                out.putNextEntry(ZipEntry(CAPTURE_DESCRIPTOR_NAME))
                out.write(descriptor.toByteArray())
                out.closeEntry()
                out.putNextEntry(ZipEntry(if (version < 3) "logs/logcat.log" else "logcat.log"))
                out.write("01-01 10:00:00.000  1  1 I Tag: row\n".toByteArray())
                out.closeEntry()
            }
            val bytes = zip.readBytes()

            val failure = assertFailsWith<CaptureArchiveTooOldException>("version $version") {
                CaptureArchiveReader.open(zip, File(root, "cache-$version"))
            }

            assertEquals(TOO_OLD_MESSAGE, failure.message)
            assertContentEquals(bytes, zip.readBytes())
        }
    }

    @Test
    fun everyOldVersionInAFolderSaysHowToConvertIt() = withRoot { root ->
        oldDescriptors.forEach { (version, text) ->
            val folder = File(root, "v$version").apply { mkdirs() }
            val descriptor = File(folder, CAPTURE_DESCRIPTOR_NAME).apply { writeText(text) }
            File(folder, "logcat.log").writeText("01-01 10:00:00.000  1  1 I Tag: row\n")

            listOf(folder, descriptor).forEach { source ->
                val failure = assertFailsWith<CaptureArchiveTooOldException>("version $version from ${source.name}") {
                    CaptureArchiveReader.open(source, File(root, "cache-$version"))
                }
                assertEquals(TOO_OLD_MESSAGE, failure.message)
            }
            assertEquals(text, descriptor.readText())
        }
    }

    @Test
    fun aVersionNewerThanThisBuildKeepsItsOwnMessage() {
        val failure = assertFailsWith<CaptureArchiveException> {
            parseDescriptor("""{"format":"indagium-capture","version":7,"sessionId":"new"}""")
        }

        assertEquals(CaptureArchiveException::class, failure::class)
        assertEquals("Unsupported capture archive version: 7", failure.message)
    }

    private fun withRoot(block: (File) -> Unit) {
        val root = createTempDirectory("capture-too-old").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
