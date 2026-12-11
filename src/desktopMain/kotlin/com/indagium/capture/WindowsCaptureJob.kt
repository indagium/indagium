package com.indagium.capture

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Launches a video script inside an owned Windows Job Object. */
internal object WindowsCaptureJob {
    val supported: Boolean get() = File.separatorChar == '\\'
    private const val RESOURCE = "/native/windows/indagium_capture_job.exe"
    private const val COMMAND_VARIABLE = "INDAGIUM_CAPTURE_JOB_COMMAND"

    private val launcher by lazy {
        val resource = WindowsCaptureJob::class.java.getResourceAsStream(RESOURCE)
            ?: throw IOException("The bundled Windows video capture launcher is missing.")
        resource.use { input ->
            val directory = Files.createTempDirectory("indagium-capture-job-").toFile()
            val file = File(directory, "indagium_capture_job.exe")
            try {
                file.outputStream().use(input::copyTo)
                directory.deleteOnExit()
                file.deleteOnExit()
                file
            } catch (failure: IOException) {
                file.delete()
                directory.delete()
                throw failure
            }
        }
    }

    /** The launcher returns the script's status once every process in the capture job has exited. */
    fun processBuilder(argv: List<String>): ProcessBuilder = ProcessBuilder(launcher.absolutePath).apply {
        // The environment preserves quotes and Unicode across Java's launch of the helper.
        // The helper removes the variable before launching the actual script.
        environment()[COMMAND_VARIABLE] = argv.joinToString(" ", transform = ::quoteWindowsCaptureArgument)
    }
}

/** Quotes a Windows CRT argument, including literal quotes and runs of backslashes before a quote. */
internal fun quoteWindowsCaptureArgument(argument: String): String = buildString {
    append('"')
    var backslashes = 0
    for (char in argument) {
        if (char == '\\') {
            backslashes++
        } else {
            repeat(if (char == '"') backslashes * 2 + 1 else backslashes) { append('\\') }
            append(char)
            backslashes = 0
        }
    }
    repeat(backslashes * 2) { append('\\') }
    append('"')
}
