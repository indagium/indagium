package com.indagium.utils

import com.indagium.model.*
import java.util.Base64

// HTML counterpart to buildMd() (Filter.kt) for the rich clipboard copy of a note
// (ui/AppState.buildAnnotationClipboardTransferable). Mirrors the same block order/logic as buildMd() and
// AnnotationPanel's RenderedMarkdownPreview — prefix, numbered blocks, suffix — but emits real
// markup instead of plain text: escaped paragraphs for Note/LogRef content, and each AnnBlock.
// Image as an inline <img src="data:image/…;base64,…"> so a paste into a rich-text target (e.g.
// Jira Cloud's comment editor) shows the actual picture, not just a provenance marker. Copy masking
// (maskWordForCopy) is applied through [maskText] to each TEXT fragment before it is escaped /
// converted to markup — never to the assembled HTML, so a mask rule's word-boundary regex can't
// touch tags or base64 image payloads. Image bytes and data URIs are never masked.

/**
 * [maskText] is applied to every text fragment (prefix/suffix, note text, captions, "From <file>",
 * log lines, the diagram source fallback) before it becomes HTML; clipboard callers pass the same
 * copy masking the plain-text flavor uses. The identity default keeps non-clipboard callers
 * unchanged.
 *
 * [lineContext] is shared by every log block (and, for a clipboard copy, by the Markdown flavor too)
 * so the visible-row scan behind Δt runs at most once per copy.
 *
 * [renderDiagramPng] rasterizes a diagram note for inline embedding. It is injected rather than
 * called directly because rendering needs the active colour theme, which lives in `ui` — this
 * package has no access to it, and shouldn't. The default returns null, which degrades a diagram
 * note to its fenced source in a `<pre>`: correct, just not a picture. That default is what keeps
 * every existing caller and the test suite unchanged.
 */
fun buildAnnotationsHtml(
    tab: LogTab,
    settings: AppSettings = AppSettings(),
    maskText: (String) -> String = { it },
    lineContext: Lazy<LogLinePresentationContext> = sharedLogLineContext(tab, settings),
    embedImages: Boolean = true,
    renderDiagramPng: (com.indagium.diagram3.Seq3Document) -> ByteArray? = { null },
): String = buildString {
    append("<div>")
    if (tab.annotations.prefix.isNotBlank()) {
        append(annotationMarkdownToHtml(maskText(tab.annotations.prefix)))
    }
    var blockNumber = 1
    var imageOrdinal = 0
    var diagramOrdinal = 0
    val sourceLines = logRefSourceLines(tab.annotations.blocks, tab.logSections, settings.groupNoteSourceLines)
    for (block in tab.annotations.blocks) {
        blockNumber = when (block) {
            is AnnBlock.Note -> {
                val diagram = com.indagium.diagram3.parseSeq3Note(block.text)
                if (diagram != null) diagramOrdinal += 1
                appendNoteHtml(
                    block, settings, blockNumber, maskText, renderDiagramPng,
                    embedImages = embedImages,
                    diagramFileName = diagramOrdinal.takeIf { diagram != null }
                        ?.let { annotationDiagramFileName(it, tab.annotations.frameStamp) },
                )
            }
            is AnnBlock.LogRef -> appendLogRefHtml(tab, block, settings, blockNumber, maskText, lineContext, sourceLines[block.id])
            is AnnBlock.Image -> {
                imageOrdinal += 1
                appendImageHtml(
                    block, settings, blockNumber, maskText,
                    imageFileName = annotationImageFileName(imageOrdinal, block.format, tab.annotations.frameStamp),
                    embedImage = embedImages,
                )
            }
        }
    }
    if (tab.annotations.suffix.isNotBlank()) {
        append("<hr>").append(annotationMarkdownToHtml(maskText(tab.annotations.suffix)))
    }
    // Match buildMd's footer, including for an empty analysis. The helper owns the exact linked
    // product text so HTML and Markdown cannot drift apart.
    append(analysisAttributionHtml())
    append("</div>")
}

// Mirrors buildMd()'s AnnBlock.Note branch: only emitted (and only advances the numbering) when
// the note has non-blank text.
private fun StringBuilder.appendNoteHtml(
    block: AnnBlock.Note,
    settings: AppSettings,
    blockNumber: Int,
    maskText: (String) -> String,
    renderDiagramPng: (com.indagium.diagram3.Seq3Document) -> ByteArray?,
    embedImages: Boolean,
    diagramFileName: String?,
): Int {
    if (block.text.isBlank()) return blockNumber
    val prefix = if (settings.numberAnnotationBlocks) "$blockNumber. " else ""
    val diagram = com.indagium.diagram3.parseSeq3Note(block.text)
    if (diagram != null) {
        // This is the single highest-value sink for a diagram: pasting a rich-text clipboard into
        // a Jira/Confluence comment is the one path that puts an actual picture in the ticket
        // without the user hand-attaching a file (which is what the !diagram-0N.png! anchor in
        // buildMd's Jira form requires). So embed the PNG the same way appendImageHtml does.
        // Unlike v1/v2's ParsedDiagram.model, [Seq3Document] is never null here — v3's header
        // always carries the whole document (see Seq3Codec.kt's own doc) — so this only degrades
        // to the `<pre>` fallback below when [renderDiagramPng] itself can't rasterize.
        if (prefix.isNotEmpty()) append(annotationMarkdownToHtml(prefix.trim()))
        if (!embedImages && diagram.exportMode == com.indagium.diagram3.DiagramExportMode.IMAGE) {
            if (diagram.caption.isNotBlank()) append(annotationMarkdownToHtml(maskText(diagram.caption)))
            append("<p><em>Sequence diagram image: ")
                .append("<code>").append(escapeHtml(diagramFileName.orEmpty())).append("</code>")
                .append(". Export frames from Notes to attach it.</em></p>")
        } else if (!embedImages && diagram.exportMode == com.indagium.diagram3.DiagramExportMode.SOURCE) {
            if (diagram.caption.isNotBlank()) append(annotationMarkdownToHtml(maskText(diagram.caption)))
            append("<pre><code>").append(escapeHtmlMultiline(maskText(diagram.source))).append("</code></pre>")
        } else {
            val png = renderDiagramPng(diagram.document)
            if (png != null) {
                append("<img src=\"data:image/png;base64,")
                append(Base64.getEncoder().encodeToString(png))
                append("\" alt=\"Sequence diagram\">")
            } else {
                // No model to draw (an older or hand-authored note) — the source still communicates.
                append("<pre>").append(escapeHtmlMultiline(maskText(diagram.source))).append("</pre>")
            }
        }
        return if (settings.numberAnnotationBlocks) blockNumber + 1 else blockNumber
    }
    append(annotationMarkdownToHtml(prefix + maskText(block.text)))
    return if (settings.numberAnnotationBlocks) blockNumber + 1 else blockNumber
}

// Mirrors RenderedMarkdownPreview's AnnBlock.LogRef branch (caption shown whenever it's
// non-blank OR numbering is on, "From <file>" sub-line for compare-mode sources, then the raw log
// rows) rather than buildMd()'s Jira-flavored {code:java} fencing — this output is real HTML, so
// a <pre><code> block is the equivalent of that fence. Keep the caption's own Markdown as authored;
// the on-screen preview does not make every caption bold.
private fun StringBuilder.appendLogRefHtml(
    tab: LogTab,
    block: AnnBlock.LogRef,
    settings: AppSettings,
    blockNumber: Int,
    maskText: (String) -> String,
    lineContext: Lazy<LogLinePresentationContext>,
    sourceLine: String?,
): Int {
    var num = blockNumber
    val sourceHtml = sourceLine?.let { "<p><i>" + escapeHtml(maskText("From $it")) + "</i></p>" }
    // Grouped, the line heads its run of notes, so it goes above the first one.
    if (settings.groupNoteSourceLines) sourceHtml?.let(::append)
    if (block.caption.isNotBlank() || settings.numberAnnotationBlocks) {
        val prefix = if (settings.numberAnnotationBlocks) "${num++}. " else ""
        append(annotationMarkdownToHtml(prefix + maskText(block.caption)))
    }
    if (!settings.groupNoteSourceLines) sourceHtml?.let(::append)
    val rows = block.resolveRows(tab)
    block.recordFields?.let { fields ->
        appendJsonHtml(recordFieldsExportLines(fields), maskText)
        return num
    }
    // Legacy persisted/cross-tab refs cannot safely inherit this tab's name map or Δt baseline.
    // Snapshot refs bypass this live context and use their captured metadata.
    val localSource = block.presentation == null && block.sourceTabId == null && rows.all { tab.rmap[it.id] == it }
    val context = if (block.presentation == null) annotationLogLineContext(tab, settings, localSource, lineContext) else null
    append("<pre><code>")
    rows.forEach { row ->
        appendLine(escapeHtml(maskText(presentAnnotationLogLine(block, row, tab, settings, context, allowProcessName = localSource))))
    }
    append("</code></pre>")
    rows.forEach { row -> block.recordDetailLines(row)?.let { appendJsonHtml(it, maskText) } }
    return num
}

/** A JSON record or the chosen fields of one, as a preformatted block. */
private fun StringBuilder.appendJsonHtml(lines: List<String>, maskText: (String) -> String) {
    append("<pre><code>")
    lines.forEach { appendLine(escapeHtml(maskText(it))) }
    append("</code></pre>")
}

// Mirrors RenderedMarkdownPreview's AnnBlock.Image branch, but where that composable decodes
// block.bytes into an ImageBitmap for on-screen display, this emits the same bytes as a base64
// data URI — the whole point of "Copy rich preview" is that the picture itself lands on the
// clipboard, not just a reference to it. Raw Base64 encoder (not the .b64()/unb64() helpers used
// elsewhere in this codebase for token persistence) since those round-trip through UTF-8 text and
// would corrupt binary JPEG bytes.
private fun StringBuilder.appendImageHtml(
    block: AnnBlock.Image,
    settings: AppSettings,
    blockNumber: Int,
    maskText: (String) -> String,
    imageFileName: String,
    embedImage: Boolean,
): Int {
    var num = blockNumber
    if (block.caption.isNotBlank() || settings.numberAnnotationBlocks) {
        val prefix = if (settings.numberAnnotationBlocks) "${num++}. " else ""
        append(annotationMarkdownToHtml(prefix + maskText(block.caption)))
    }
    block.displayProvenance?.let { append("<p><i>").append(escapeHtml(maskText(it))).append("</i></p>") }
    if (embedImage) {
        val encoded = Base64.getEncoder().encodeToString(block.bytes)
        append("<p><img src=\"data:image/${safeAnnotationImageSubtype(block.format)};base64,")
            .append(encoded).append("\" style=\"max-width:100%\"></p>")
    } else {
        append("<p><em>Image file: <code>").append(escapeHtml(imageFileName))
            .append("</code>. Export frames from Notes to attach it.</em></p>")
    }
    return num
}

private fun safeAnnotationImageSubtype(format: String): String = when (format.lowercase()) {
    "png" -> "png"
    "jpg", "jpeg" -> "jpeg"
    "gif" -> "gif"
    "webp" -> "webp"
    // AppState.addImageBlock currently re-encodes all added images as JPEG. Older or malformed
    // autosaves can carry arbitrary extension strings; never let them alter a clipboard data URI.
    else -> "jpeg"
}

private fun escapeHtml(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&#39;")

// For text that may contain user-typed line breaks (notes, prefix/suffix) — HTML collapses raw
// newlines, so they need an explicit <br> once the surrounding text has been entity-escaped.
private fun escapeHtmlMultiline(text: String): String = escapeHtml(text).replace("\n", "<br>")
