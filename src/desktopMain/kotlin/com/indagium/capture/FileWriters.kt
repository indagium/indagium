package com.indagium.capture

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val LSOF = "/usr/sbin/lsof"
private const val LSOF_TIMEOUT_MS = 3_000L
private const val NULL_DEVICE = "/dev/null"
private const val PROC = "/proc"

// open(2) access mode bits, as /proc/<pid>/fdinfo/<fd> prints them (octal "flags:").
private const val O_ACCMODE = 3
private const val O_RDONLY = 0
private const val OCTAL = 8

internal data class FileWriterScan(val writers: List<ProcessHandle>, val complete: Boolean)

/** Whether this system can tell which processes write a file ([processesWritingFile]): macOS with `lsof`, Linux. */
internal fun canFindFileWriters(): Boolean {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return (os.startsWith("mac") && File(LSOF).canExecute()) || os.startsWith("linux")
}

/**
 * Which of [candidates] hold [file] open for writing now (a write-only or read-write descriptor, a redirected stdout included). A
 * process that only reads it (a player, `tail -f`) is not one. macOS asks `lsof`, Linux reads `/proc/<pid>/fd` and its `fdinfo`.
 * An incomplete scan can still identify writers. Only a complete scan can confirm an absence of writers.
 */
internal fun processesWritingFile(file: File, candidates: List<ProcessHandle>): FileWriterScan {
    if (candidates.isEmpty()) return FileWriterScan(emptyList(), complete = true)
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return runCatching {
        when {
            os.startsWith("mac") -> lsofWriters(file)?.let { pids -> FileWriterScan(candidates.filter { it.pid() in pids }, complete = true) }
            os.startsWith("linux") -> procWriters(file, candidates)
            else -> null
        }
    }.getOrNull() ?: FileWriterScan(emptyList(), complete = false)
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

internal fun procWriters(file: File, candidates: List<ProcessHandle>, proc: Path = Path.of(PROC)): FileWriterScan {
    val target = file.toPath().toRealPath()
    val writers = ArrayList<ProcessHandle>()
    var complete = true
    for (candidate in candidates) {
        val processDirectory = proc.resolve(candidate.pid().toString())
        val writes = try {
            procWriter(processDirectory, target)
        } catch (_: NoSuchFileException) {
            false.takeUnless { candidate.isAlive }
        } catch (_: IOException) {
            null
        } catch (_: DirectoryIteratorException) {
            null
        }
        when (writes) {
            true -> writers += candidate
            null -> complete = false
            false -> Unit
        }
    }
    return FileWriterScan(writers, complete)
}

private fun procWriter(processDirectory: Path, target: Path): Boolean? {
    val fdInfo = processDirectory.resolve("fdinfo")
    var complete = true
    Files.newDirectoryStream(processDirectory.resolve("fd")).use { descriptors ->
        for (descriptor in descriptors) {
            try {
                if (Files.readSymbolicLink(descriptor) == target && writable(fdInfo.resolve(descriptor.fileName))) return true
            } catch (_: NoSuchFileException) {
                // The descriptor closed during the scan.
            } catch (_: IOException) {
                complete = false
            }
        }
    }
    return false.takeIf { complete }
}

private fun writable(fdinfo: Path): Boolean {
    val flags = Files.newBufferedReader(fdinfo).useLines { lines ->
        lines.firstOrNull { it.startsWith("flags:") }?.substringAfter(':')?.trim()?.toIntOrNull(OCTAL)
    } ?: throw IOException("Missing access flags for $fdinfo")
    return (flags and O_ACCMODE) != O_RDONLY
}
