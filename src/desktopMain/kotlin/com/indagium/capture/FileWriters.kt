package com.indagium.capture

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private const val LSOF = "/usr/sbin/lsof"
private const val LSOF_TIMEOUT_MS = 3_000L
private const val PROC = "/proc"

// open(2) access mode bits, as /proc/<pid>/fdinfo/<fd> prints them (octal "flags:").
private const val O_ACCMODE = 3
private const val O_RDONLY = 0
private const val OCTAL = 8

/**
 * Which of [candidates] hold [file] open for writing now (a write-only or read-write descriptor, a redirected stdout included). A
 * process that only reads it (a player, `tail -f`) is not one. macOS asks `lsof`, Linux reads `/proc/<pid>/fd` and its `fdinfo`; on
 * any other system, or when the answer cannot be had, none.
 */
internal fun processesWritingFile(file: File, candidates: List<ProcessHandle>): List<ProcessHandle> {
    if (candidates.isEmpty()) return emptyList()
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val writers = runCatching {
        when {
            os.startsWith("mac") -> lsofWriters(file)
            os.startsWith("linux") -> procWriters(file, candidates.map { it.pid() })
            else -> emptySet()
        }
    }.getOrDefault(emptySet())
    return candidates.filter { it.pid() in writers }
}

/** `lsof -F pa`: a `p<pid>` line opens each process, then an `a<mode>` line per descriptor (r, w or u for read-write). */
private fun lsofWriters(file: File): Set<Long> {
    if (!File(LSOF).canExecute()) return emptySet()
    val process = ProcessBuilder(LSOF, "-n", "-P", "-w", "-F", "pa", "--", file.absolutePath)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    process.outputStream.close()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    if (!process.waitFor(LSOF_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
        return emptySet()
    }
    val writers = HashSet<Long>()
    var pid: Long? = null
    for (line in output.lineSequence()) {
        when (line.firstOrNull()) {
            'p' -> pid = line.substring(1).toLongOrNull()
            'a' -> if (line.length > 1 && (line[1] == 'w' || line[1] == 'u')) pid?.let(writers::add)
        }
    }
    return writers
}

private fun procWriters(file: File, pids: List<Long>): Set<Long> {
    val target = file.toPath().toRealPath()
    return pids.filterTo(HashSet()) { pid ->
        val descriptors = File("$PROC/$pid/fd").listFiles().orEmpty()
        descriptors.any { descriptor ->
            val opened = runCatching { Files.readSymbolicLink(descriptor.toPath()) }.getOrNull()
            opened == target && writable(File("$PROC/$pid/fdinfo/${descriptor.name}"))
        }
    }
}

private fun writable(fdinfo: File): Boolean {
    val flags = runCatching { fdinfo.readLines() }.getOrDefault(emptyList())
        .firstOrNull { it.startsWith("flags:") }?.substringAfter(':')?.trim()?.toIntOrNull(OCTAL) ?: return false
    return (flags and O_ACCMODE) != O_RDONLY
}
