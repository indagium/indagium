package com.indagium.ui

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import java.io.File

/**
 * The in-app "Capture scripts guide": five Markdown pages under `resources/guides/capture-scripts/`. The enum order is the nav order.
 * UI-free on purpose: the dialog (`CaptureScriptsGuideDialog.kt`) only renders what this file loads and parses.
 */
internal enum class CaptureGuidePage(val title: String, val resource: String) {
    OVERVIEW("Overview", "guides/capture-scripts/01-overview.md"),
    LOG_SOURCES("Log sources", "guides/capture-scripts/02-log-sources.md"),
    VIDEO("Video scripts", "guides/capture-scripts/03-video-scripts.md"),
    CONTROL("Control scripts", "guides/capture-scripts/04-control-scripts.md"),
    TROUBLESHOOTING("Troubleshooting", "guides/capture-scripts/05-troubleshooting.md"),
}

/** Reads a page the way [loadReleaseAnnouncement] reads its notes: from the classpath, null when the resource is missing. */
internal fun loadCaptureGuidePage(
    page: CaptureGuidePage,
    readResource: (String) -> String? = { name ->
        CaptureGuidePage::class.java.getResourceAsStream("/$name")?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    },
): String? = readResource(page.resource)

/** A code fence's info string: `<language> <file name>`. [fileName] is non-null only for a safe file name. */
internal data class GuideFence(val language: String?, val fileName: String?)

private val GUIDE_FILE_NAME = Regex("[A-Za-z0-9._-]{1,64}")

/**
 * The first word is the language and the rest is the file name. A name with a space, a `/`, `..`, only dots or over 64 characters is
 * not accepted (null), so a guide page can never suggest a path outside the folder the user picks.
 */
internal fun parseGuideFenceInfo(info: String): GuideFence {
    val trimmed = info.trim()
    if (trimmed.isEmpty()) return GuideFence(null, null)
    val language = trimmed.substringBefore(' ').substringBefore('\t').ifEmpty { null }
    val rest = trimmed.drop(language?.length ?: 0).trim()
    val name = rest.takeIf { it.matches(GUIDE_FILE_NAME) && ".." !in it && it.any { c -> c != '.' } }
    return GuideFence(language, name)
}

/** One fenced block of a page: its parsed info string and the exact code between the fences, with no trailing line break. */
internal data class GuideCodeFence(val info: GuideFence, val code: String)

/** The code of a `CODE_FENCE` node, exactly as written (no re-indenting), or null for a node that is not a complete fence. */
internal fun guideCodeFence(content: String, node: ASTNode): GuideCodeFence? {
    if (node.type != MarkdownElementTypes.CODE_FENCE) return null
    val info = node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(content)?.toString().orEmpty()
    val children = node.children
    val firstEol = children.indexOfFirst { it.type == MarkdownTokenTypes.EOL }
    if (firstEol < 0) return GuideCodeFence(parseGuideFenceInfo(info), "")
    var end = children.size
    if (children.last().type == MarkdownTokenTypes.CODE_FENCE_END) end--
    val body = children.subList(firstEol + 1, end)
    if (body.isEmpty()) return GuideCodeFence(parseGuideFenceInfo(info), "")
    val text = content.substring(body.first().startOffset, body.last().endOffset)
    return GuideCodeFence(parseGuideFenceInfo(info), text.removeSuffix("\n").removeSuffix("\r"))
}

/** Languages whose files are made executable when saved (plus a name with no extension). */
private val EXECUTABLE_EXTENSIONS = setOf("sh", "py")

/** True for a `.sh`, a `.py` or a name with no extension: the files a script runner starts directly. */
internal fun guideFileWantsExecutable(fileName: String): Boolean {
    val extension = fileName.substringAfterLast('.', "")
    return extension.isEmpty() || extension.lowercase() in EXECUTABLE_EXTENSIONS
}

/**
 * Writes [code] to [target] as UTF-8 with `\n` line ends and one final newline. On macOS and Linux a `.sh`, `.py` or extension-less file
 * is made executable (never world-writable). Only called after the user chose [target] in a save dialog; failures are returned, not thrown.
 */
internal fun saveGuideScript(
    target: File,
    code: String,
    isWindows: Boolean = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true),
): Result<Unit> = runCatching {
    val text = code.replace("\r\n", "\n").replace('\r', '\n').let { if (it.endsWith("\n")) it else it + "\n" }
    target.writeText(text, Charsets.UTF_8)
    if (!isWindows && guideFileWantsExecutable(target.name)) target.setExecutable(true, false)
}
