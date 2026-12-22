package com.indagium

import com.indagium.diagram3.Seq3Document
import com.indagium.ui.DiagramLibrarySnapshot
import com.indagium.ui.DiagramLibraryStore
import com.indagium.ui.DiagramSourceIdentity
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A library file that cannot be read is kept, never written over. */
class DiagramLibraryUnreadableFileTest {
    private fun newFile() = File(createTempDirectory("diagram-unreadable").toFile(), "diagram-library-v1")

    private fun DiagramLibraryStore.add(title: String) =
        tryCreate(title, "", DiagramSourceIdentity.NONE, DiagramLibrarySnapshot.create(Seq3Document(title = title)))

    private fun File.kept() = parentFile.listFiles().orEmpty().filter { it.name.startsWith("$name.corrupt-") }

    @Test
    fun anOtherVersionAndADamagedFileAreEachKeptUnderTheirOwnName() {
        val file = newFile()
        val contents = listOf("diagram-library-v1\nversion\t2\nitem\tfuture\n", "not a library")

        contents.forEach { content ->
            file.writeText(content)
            val store = DiagramLibraryStore(file)
            assertEquals(content, file.readText(), "opening alone must not touch the file")
            assertTrue(store.add("new").isSuccess)
        }

        assertEquals(contents.sorted(), file.kept().map { it.readText() }.sorted())
        assertEquals(listOf("new"), DiagramLibraryStore(file).all().map { it.title })
    }

    @Test
    fun aSaveIsRefusedWhenTheUnreadableFileCannotBeMovedAside() {
        val file = newFile()
        val bytes = "not a library".toByteArray()
        file.writeBytes(bytes)
        val store = DiagramLibraryStore(file, moveAside = { _, _ -> throw IOException("read-only folder") })

        val result = store.add("new")

        assertTrue(result.isFailure)
        assertContentEquals(bytes, file.readBytes())
        assertTrue(store.all().isEmpty(), "a refused save must not leave an item that only exists in memory")
    }

    @Test
    fun aReadThatFailsOnceLosesNothing() {
        val file = newFile()
        DiagramLibraryStore(file).add("old")
        var failures = 2
        val store = DiagramLibraryStore(file, openFile = { if (failures-- > 0) throw IOException("busy") else it.inputStream() })
        val before = file.readBytes()

        assertTrue(store.add("lost?").isFailure, "while the file cannot be read it must not be replaced")
        assertContentEquals(before, file.readBytes())
        assertTrue(store.add("new").isSuccess)

        assertEquals(setOf("old", "new"), DiagramLibraryStore(file).all().map { it.title }.toSet())
        assertTrue(file.kept().isEmpty())
    }
}
