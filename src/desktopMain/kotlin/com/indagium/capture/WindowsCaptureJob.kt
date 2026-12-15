package com.indagium.capture

import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Launches a video or log script inside an owned Windows Job Object. */
internal object WindowsCaptureJob {
    val supported: Boolean get() = File.separatorChar == '\\'
    private const val RESOURCE = "/native/windows/indagium_capture_job.exe"
    private const val COMMAND_VARIABLE = "INDAGIUM_CAPTURE_JOB_COMMAND"
    private const val OWNER_VARIABLE = "INDAGIUM_CAPTURE_JOB_OWNER"

    private val launcher by lazy {
        val resource = WindowsCaptureJob::class.java.getResourceAsStream(RESOURCE)
            ?: throw IOException("The bundled Windows capture launcher is missing.")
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

    /** The launcher watches the app while the script runs and while its job drains. */
    fun processBuilder(argv: List<String>, logCapture: Boolean = false): ProcessBuilder = ProcessBuilder(launcher.absolutePath).apply {
        if (logCapture) command().add("--log")
        // The environment preserves quotes and Unicode across Java's launch of the helper.
        // The helper removes these variables before launching the script.
        environment()[COMMAND_VARIABLE] = argv.joinToString(" ", transform = ::quoteWindowsCaptureArgument)
        val owner = ProcessHandle.current()
        val started = owner.info().startInstant().orElseThrow { IOException("Could not identify the capture's owner process.") }
        environment()[OWNER_VARIABLE] = "${owner.pid()}:${started.toEpochMilli()}"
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

/**
 * [argv] for a plain Java ProcessBuilder. On Windows Java passes a quote inside an argument on unescaped, so `a" --output="b` would reach
 * the program as two arguments. An argument that is already quoted is passed on unchanged, so those with a quote are quoted here.
 */
internal fun processBuilderArguments(argv: List<String>, windows: Boolean = WindowsCaptureJob.supported): List<String> =
    if (!windows) argv else argv.mapIndexed { index, argument -> if (index > 0 && '"' in argument) quoteWindowsCaptureArgument(argument) else argument }
