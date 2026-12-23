package com.indagium.capture

import kotlinx.serialization.json.add
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

// The export filename template: its tokens, validation and rendering.

private const val MAX_CAPTURE_FILENAME_STEM_LENGTH = 180
val CAPTURE_FILENAME_TOKENS: Set<String> = setOf("device", "serial", "start", "range", "counter", "label")

/** Null means valid; otherwise the returned text is suitable for a settings validation message. */
fun captureFilenameTemplateError(template: String): String? {
    if (template.isBlank()) return "Filename template cannot be blank"
    val unknown = Regex("\\{([^{}]+)}").findAll(template).map { it.groupValues[1] }.filter { it !in CAPTURE_FILENAME_TOKENS }.toList()
    if (unknown.isNotEmpty()) return "Unknown filename token: {${unknown.first()}}"
    if (template.replace(Regex("\\{[^{}]+}"), "x").contains('{') || template.replace(Regex("\\{[^{}]+}"), "x").contains('}')) {
        return "Filename template contains an unmatched brace"
    }
    val literal = template.replace(Regex("\\{[^{}]+}"), "x")
    if (literal.any { it.code < 32 || it in "<>:\"/\\|?*" }) return "Filename template contains a character that is unsafe on some platforms"
    if (!template.lowercase(Locale.ROOT).endsWith(".zip")) return "Filename template must end in .zip"
    return null
}

fun renderCaptureFilename(
    template: String,
    device: CaptureDevice,
    startEpochMs: Long,
    range: CaptureRange,
    counter: Int,
    label: String = "",
): String {
    captureFilenameTemplateError(template)?.let { throw IllegalArgumentException(it) }
    val start = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(startEpochMs))
    val values = mapOf(
        "device" to device.model.ifBlank { device.serial },
        "serial" to device.serial,
        "start" to start,
        "range" to range.name.lowercase(Locale.ROOT).replace('_', '-'),
        "counter" to counter.coerceAtLeast(0).toString(),
        "label" to label,
    )
    var rendered = template
    values.forEach { (token, value) -> rendered = rendered.replace("{$token}", sanitizeFilename(value)) }
    val stem = sanitizeFilename(rendered.removeSuffix(".zip")).take(MAX_CAPTURE_FILENAME_STEM_LENGTH).ifBlank { "capture" }
    return "$stem.zip"
}

internal fun sanitizeFilename(value: String): String {
    var safe = value.trim().map { ch -> if (ch.code < 32 || ch in "<>:\"/\\|?*") '_' else ch }.joinToString("")
        .trimEnd(' ', '.')
    if (safe.substringBefore('.').uppercase(Locale.ROOT) in WINDOWS_RESERVED_NAMES) safe = "_$safe"
    return safe
}

private val WINDOWS_RESERVED_NAMES = buildSet {
    addAll(listOf("CON", "PRN", "AUX", "NUL"))
    for (index in 1..9) {
        add("COM$index")
        add("LPT$index")
    }
}
