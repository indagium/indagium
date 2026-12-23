package com.indagium.capture

import com.indagium.utils.MAX_ARCHIVE_ENTRY_BYTES
import java.io.File
import java.nio.file.Files
import java.util.Locale

// Size limits for what a capture archive holds, and the freezing and staging of its screenshot assets.

internal const val MAX_MAPPING_BYTES = MAX_ARCHIVE_ENTRY_BYTES
internal const val MAX_MAPPING_ROWS = 10_000_000
internal const val MAX_TIMELINE_BYTES = 1024L * 1024L * 1024L
internal const val MAX_PROFILE_BYTES = 1024L * 1024L
internal const val MAX_MAPPING_LINE_BYTES = 64 * 1024
private const val MAX_SCREENSHOT_BYTES = 100 * 1024 * 1024L
internal const val MAX_SCREENSHOTS_BYTES = 500 * 1024 * 1024L

// A .ann token embeds its own image blocks' bytes inline (see AnnotationTokens.kt's annotationsToken),
// so it can legitimately be large — bounded at the same order as the log itself rather than at
// MAX_MAPPING_BYTES's much smaller scale.
private const val MAX_NOTES_BYTES = MAX_ARCHIVE_ENTRY_BYTES
internal const val MAX_VIDEO_BYTES = 20L * 1024L * 1024L * 1024L
private const val MAX_SCREENSHOT_NAME_LENGTH = 80

internal data class FrozenScreenshot(val source: File, val length: Long, val path: String)

internal fun snapshotScreenshots(
    session: CaptureSession,
    startElapsedMs: Long,
    endElapsedMs: Long,
    timelineBaseElapsedMs: Long = session.syncMetadataOverride?.timelineBaseElapsedMs ?: 0L,
): List<FrozenScreenshot> {
    val candidates: List<Pair<File, Long>> = session.screenshotsOverride?.map { it.file to it.elapsedMs }
        ?.sortedWith(compareBy({ it.second }, { it.first.name }))
        ?: run {
            val directory = File(session.directory, "screenshots")
            if (!directory.isDirectory) return emptyList()
            directory.walkTopDown().mapNotNull { file ->
                SCREENSHOT_NAME.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull()?.let { file to it }
            }.toList()
        }
    var index = 0
    return candidates.filter { (file, elapsed) ->
        file.isFile && !Files.isSymbolicLink(file.toPath()) && elapsed in startElapsedMs..endElapsedMs
    }.map { (file, elapsed) ->
        checkNotInterrupted()
        require(file.length() <= MAX_SCREENSHOT_BYTES) { "Capture screenshot exceeds the size limit: ${file.name}" }
        val extension = file.extension.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }?.lowercase(Locale.ROOT)
        // The name is rebuilt from the elapsed time on every export (never from the previous archive's
        // entry name) so re-exporting an imported capture does not accumulate index prefixes.
        val exportedElapsed = runCatching { Math.addExact(timelineBaseElapsedMs, elapsed) }.getOrDefault(elapsed)
        val name = if (session.screenshotsOverride != null) "screenshot-$exportedElapsed"
        else sanitizeFilename(file.nameWithoutExtension).ifBlank { "screenshot" }
        val suffix = if (extension == null) "" else ".$extension"
        FrozenScreenshot(file, file.length(), "screenshots/${++index}-${name.take(MAX_SCREENSHOT_NAME_LENGTH)}$suffix")
    }
}

internal fun stageScreenshots(screenshots: List<FrozenScreenshot>, work: File): List<Pair<String, File>> = screenshots.map { shot ->
    val target = resolveSafe(work, shot.path)
    target.parentFile?.mkdirs()
    shot.source.inputStream().use { input -> target.outputStream().use { output -> copyExactly(input, output, shot.length) } }
    require(shot.source.length() >= shot.length) { "Capture screenshot changed during export: ${shot.source.name}" }
    shot.path to target
}

private val SCREENSHOT_NAME = Regex("screenshot-(\\d+)\\.[A-Za-z0-9]{1,8}")

internal fun assetLimit(descriptor: CaptureArchiveDescriptor, asset: CaptureArchiveAsset): Long = when (asset) {
    descriptor.log -> MAX_ARCHIVE_ENTRY_BYTES
    descriptor.mapping -> MAX_MAPPING_BYTES
    descriptor.timeline -> MAX_TIMELINE_BYTES
    descriptor.blocks -> MAX_MAPPING_BYTES
    descriptor.sparseSync -> MAX_TIMELINE_BYTES
    descriptor.logProfile -> MAX_PROFILE_BYTES
    descriptor.lineTiming -> MAX_TIMELINE_BYTES
    descriptor.video -> MAX_VIDEO_BYTES
    descriptor.notes -> MAX_NOTES_BYTES
    else -> MAX_SCREENSHOT_BYTES
}
