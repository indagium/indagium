package com.indagium

import com.indagium.utils.deleteTree
import com.indagium.utils.deleteTreeOrThrow
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeleteTreeTest {
    @Test
    fun removesNestedContentAndAcceptsAMissingRoot() {
        val root = Files.createTempDirectory("delete-tree").toFile()
        File(root, "a/b").mkdirs()
        File(root, "a/b/file.txt").writeText("x")

        assertTrue(deleteTree(root))
        assertFalse(root.exists())
        assertTrue(deleteTree(root))
        deleteTreeOrThrow(root.toPath())
    }

    @Test
    fun removesALinkWithoutTouchingItsTarget() {
        val outside = Files.createTempDirectory("delete-tree-outside").toFile()
        val kept = File(outside, "kept.txt").apply { writeText("x") }
        val root = Files.createTempDirectory("delete-tree").toFile()
        try {
            // Windows may refuse to create links; there is nothing to check then.
            if (runCatching { Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath()) }.isFailure) return

            assertTrue(deleteTree(root))
            assertFalse(root.exists())
            assertTrue(kept.isFile)
        } finally {
            deleteTree(root)
            deleteTree(outside)
        }
    }
}
