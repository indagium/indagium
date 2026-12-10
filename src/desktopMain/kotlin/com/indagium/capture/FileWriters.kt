package com.indagium.capture

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private const val LSOF = "/usr/sbin/lsof"
private const val LSOF_TIMEOUT_MS = 3_000L
private const val NULL_DEVICE = "/dev/null"
private const val PROC = "/proc"

// open(2) access mode bits, as /proc/<pid>/fdinfo/<fd> prints them (octal "flags:").
private const val O_ACCMODE = 3
private const val O_RDONLY = 0
private const val OCTAL = 8

/** Whether this system can tell which processes write a file ([processesWritingFile]): macOS with `lsof`, Linux. */
internal fun canFindFileWriters(): Boolean {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return (os.startsWith("mac") && File(LSOF).canExecute()) || os.startsWith("linux")
}

/**
 * Which of [candidates] hold [file] open for writing now (a write-only or read-write descriptor, a redirected stdout included). A
 * process that only reads it (a player, `tail -f`) is not one. macOS asks `lsof`, Linux reads `/proc/<pid>/fd` and its `fdinfo`.
 * Null when the answer cannot be had (the lookup failed or timed out, or the system cannot tell, see [canFindFileWriters]): never
 * taken as "none", which would let a writer nobody found run on.
 */
internal fun processesWritingFile(file: File, candidates: List<ProcessHandle>): List<ProcessHandle>? {
    if (candidates.isEmpty()) return emptyList()
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val writers = runCatching {
        when {
            os.startsWith("mac") -> lsofWriters(file)
            os.startsWith("linux") -> procWriters(file, candidates.map { it.pid() })
            else -> null
        }
    }.getOrNull() ?: return null
    return candidates.filter { it.pid() in writers }
}

/**
 * `lsof -F pa`: a `p<pid>` line opens each process, then an `a<mode>` line per descriptor (r, w or u for read-write). Its output goes to a
 * file, never a pipe this thread reads, so a stalled `lsof` costs at most [timeoutMs] and is then killed. Null when it gives no answer
 * (missing, timed out, or failed: it exits 1 also when nothing has the file open, so only an error on its stderr is a failure).
 */
internal fun lsofWriters(
    file: File,
    command: List<String> = listOf(LSOF, "-n", "-P", "-w", "-F", "pa", "--", file.absolutePath),
    timeoutMs: Long = LSOF_TIMEOUT_MS,
): Set<Long>? {
    if (!File(command.first()).canExecute()) return null
    val output = File.createTempFile("indagium-lsof", ".txt")
    val errors = File.createTempFile("indagium-lsof", ".err")
    try {
        val process = ProcessBuilder(command)
            .redirectInput(ProcessBuilder.Redirect.from(File(NULL_DEVICE)))
            .redirectOutput(output)
            .redirectError(errors)
            .start()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            return null
        }
        // Exit 1 with nothing on stderr: no process has the file open. Anything else that is not 0 is no answer.
        if (process.exitValue() != 0 && (process.exitValue() != 1 || errors.length() > 0L)) return null
        val writers = HashSet<Long>()
        var pid: Long? = null
        output.forEachLine { line ->
            when (line.firstOrNull()) {
                'p' -> pid = line.substring(1).toLongOrNull()
                'a' -> if (line.length > 1 && (line[1] == 'w' || line[1] == 'u')) pid?.let(writers::add)
            }
        }
        return writers
    } finally {
        output.delete()
        errors.delete()
    }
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
