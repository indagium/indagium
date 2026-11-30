package com.indagium.capture

import java.io.File
import java.util.Locale

data class CaptureScript(val path: String = "", val interpreter: String = "")

data class CaptureScriptParameter(val name: String = "", val value: String = "", val required: Boolean = false)

data class ScriptCaptureConfiguration(
    val id: String,
    val name: String = "",
    val script: CaptureScript = CaptureScript(),
    val logProfileId: String = "android-logcat",
    val parameters: List<CaptureScriptParameter> = emptyList(),
    val resetScript: CaptureScript = CaptureScript(),
)

data class ScriptVideoConfiguration(
    val id: String,
    val name: String = "",
    val script: CaptureScript = CaptureScript(),
    val parameters: List<CaptureScriptParameter> = emptyList(),
    val container: CaptureVideoContainer = CaptureVideoContainer.MKV,
    val stopInput: String = "q",
)

internal data class CaptureScriptCommand(val argv: List<String>, val workingDirectory: File)

internal data class CaptureResetAction(val target: String, val script: CaptureScript, val parameters: List<CaptureScriptParameter>)

private const val MAX_STOP_INPUT_CHARS = 256

private val captureParameterName = Regex("[A-Za-z][A-Za-z0-9_-]*")

internal fun ScriptCaptureConfiguration.validationMessage(): String? = validateCaptureScript(name, script, parameters)

internal fun ScriptVideoConfiguration.validationMessage(): String? = validateCaptureScript(name, script, parameters) ?: when {
    parameters.any { it.name.equals("output", ignoreCase = true) } -> "The output parameter is reserved for the recording path."
    stopInput.length > MAX_STOP_INPUT_CHARS || stopInput.any { it == '\r' || it == '\n' } ->
        "Enter a single stop line of up to $MAX_STOP_INPUT_CHARS characters."
    else -> null
}

private fun validateCaptureScript(name: String, script: CaptureScript, parameters: List<CaptureScriptParameter>): String? = when {
    name.isBlank() -> "Enter a configuration name."
    script.path.isBlank() -> "Choose a capture script or executable."
    parameters.any { !captureParameterName.matches(it.name) } -> "Parameter names must start with a letter and use letters, numbers, _ or -."
    parameters.map { it.name.lowercase(Locale.ROOT) }.distinct().size != parameters.size -> "Parameter names must be unique."
    else -> null
}

internal fun List<CaptureScriptParameter>.missingRequiredParameter(): String? = firstOrNull { it.required && it.value.isBlank() }?.name

/** The interpreter receives the script and values as argv entries. No shell command string is constructed. */
internal fun CaptureScript.command(parameters: List<CaptureScriptParameter>): CaptureScriptCommand {
    require(path.isNotBlank()) { "Choose a script or executable." }
    val file = File(path.trim()).absoluteFile
    require(file.isFile) { "Script or executable not found: ${file.name}" }
    val windows = System.getProperty("os.name", "").startsWith("Windows", ignoreCase = true)
    val suffix = file.extension.lowercase(Locale.ROOT)
    require(!windows || suffix !in setOf("bat", "cmd")) { "Choose a PowerShell script or executable on Windows." }
    val explicit = interpreter.trim().takeIf(String::isNotEmpty)
    val prefix = when (suffix) {
        "sh" -> listOf(explicit ?: if (windows) "bash" else "/bin/sh")
        "ps1" -> listOf(explicit ?: if (windows) "powershell.exe" else "pwsh", "-NoLogo", "-NoProfile", "-NonInteractive", "-File")
        "py" -> listOf(explicit ?: if (windows) "python" else "python3")
        else -> listOfNotNull(explicit)
    }
    val arguments = parameters.filter { it.value.isNotEmpty() }.map { "--${it.name}=${it.value}" }
    return CaptureScriptCommand(prefix + file.path + arguments, file.parentFile)
}
