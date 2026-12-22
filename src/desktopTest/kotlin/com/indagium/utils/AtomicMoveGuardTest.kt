package com.indagium.utils

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Production moves go through [moveReplacingAtomically] / [moveWithoutReplacing] (AtomicFileWrite.kt), which retry the
 * short Windows sharing violations a scanner or indexer causes. A `Files.move` written by hand misses that.
 */
class AtomicMoveGuardTest {
    @Test
    fun productionCodeMovesFilesOnlyThroughTheSharedHelpers() {
        val root = File("src/desktopMain/kotlin")
        assertTrue(root.isDirectory, "run from the project directory: ${root.absolutePath}")

        val handWritten = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != HELPERS_FILE }
            .flatMap { file ->
                file.readLines()
                    .filter { MOVE_CALL in it && ALLOWED_LINES.none(it::contains) }
                    .map { "${file.name}: ${it.trim()}" }
            }
            .toList()

        assertEquals(emptyList<String>(), handWritten)
    }

    private companion object {
        const val HELPERS_FILE = "AtomicFileWrite.kt"
        const val MOVE_CALL = "Files.move("

        // Both are the `move` seam handed to a helper, so they keep its retry.
        val ALLOWED_LINES = listOf(
            "publish: (Path, Path) -> Unit = { from, to -> Files.move(from, to) }",
            "moveWithoutReplacing(source, target) { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) }",
        )
    }
}
