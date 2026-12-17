package com.indagium.ui

import com.indagium.model.AppSettings
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

/** How notes are written and exported, in the settings JSON: block style, numbering, inline Markdown and the source line. */
internal fun JsonObjectBuilder.putNoteWritingSettings(settings: AppSettings) {
    put("annotationLogBlockStyle", settings.annotationLogBlockStyle.name)
    put("numberAnnotationBlocks", settings.numberAnnotationBlocks)
    put("renderAnnotationMarkdownInline", settings.renderAnnotationMarkdownInline)
    put("annotationPrefixLabel", settings.annotationPrefixLabel)
    put("groupNoteSourceLines", settings.groupNoteSourceLines)
}
