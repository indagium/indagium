package com.indagium.utils

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deletes [root] and everything in it. A symbolic link is removed itself and never followed; a missing [root] is fine.
 * Keeps going past an entry that cannot be removed and returns false when anything was left behind.
 */
internal fun deleteTree(root: File): Boolean {
    var complete = true
    val walked = runCatching { walkDeleting(root.toPath()) { complete = false } }.isSuccess
    return walked && complete
}

/** [deleteTree] that throws on the first entry that cannot be removed. */
internal fun deleteTreeOrThrow(root: Path) = walkDeleting(root) { throw it }

private fun walkDeleting(root: Path, failed: (IOException) -> Unit) {
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(
        root,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult = remove(file)

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                failed(exc)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = remove(dir)

            private fun remove(path: Path): FileVisitResult {
                try {
                    Files.deleteIfExists(path)
                } catch (failure: IOException) {
                    failed(failure)
                }
                return FileVisitResult.CONTINUE
            }
        },
    )
}
