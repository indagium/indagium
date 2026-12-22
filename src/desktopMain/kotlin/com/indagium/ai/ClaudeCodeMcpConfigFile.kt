package com.indagium.ai

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet

private const val PREFIX = "indagium-claude-mcp-"
private const val SUFFIX = ".json"

/**
 * Writes the managed MCP configuration to a file only its owner can read. It holds the server's bearer token, which as a
 * command-line argument every local user could read in the process list. The caller deletes the file when the process is done.
 */
internal fun writeClaudeCodeMcpConfigFile(json: String): Path {
    val path = createOwnerOnlyFile()
    // For an app that quits while a run is still using the file.
    path.toFile().deleteOnExit()
    try {
        Files.writeString(path, json)
    } catch (failed: IOException) {
        deleteClaudeCodeMcpConfigFile(path)
        throw failed
    }
    return path
}

internal fun deleteClaudeCodeMcpConfigFile(path: Path) {
    runCatching { Files.deleteIfExists(path) }
}

private fun createOwnerOnlyFile(): Path {
    if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
        val ownerOnly = PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        return Files.createTempFile(PREFIX, SUFFIX, ownerOnly)
    }
    // Windows: the user's temp directory, narrowed to an owner-only ACL where possible, before anything is written.
    val path = Files.createTempFile(PREFIX, SUFFIX)
    runCatching {
        val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return@runCatching
        view.acl = listOf(
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(view.owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
                .build(),
        )
    }
    return path
}
