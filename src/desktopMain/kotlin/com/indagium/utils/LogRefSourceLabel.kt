package com.indagium.utils

import com.indagium.model.AnnBlock
import com.indagium.model.LogFileSection

/** Separates the file from its section in a source label: "Untitled.json · HCI". */
internal const val LOG_REF_SOURCE_SEPARATOR = " · "

/** A section's short title: the title the source tab lists for it in [sections], else the last " / " segment of its id. */
internal fun logRefSectionTitle(sectionId: String, sections: List<LogFileSection> = emptyList()): String =
    sections.firstOrNull { it.id == sectionId }?.title?.takeIf { it.isNotBlank() }
        ?: sectionId.substringAfterLast(" / ").ifBlank { sectionId }

/**
 * What a row reference says about where its rows come from: the source file, plus " · " and the section's short title when the
 * rows were captured from a section. Null when the reference has no source file (rows of the note's own tab), as before.
 * [sections] are the source tab's log sections when the caller has them; without them the title is the id's last segment.
 */
internal fun logRefSourceLabel(block: AnnBlock.LogRef, sections: List<LogFileSection> = emptyList()): String? =
    block.sourceFilename?.let { labelFor(it, block, sections) }

private fun labelFor(file: String, block: AnnBlock.LogRef, sections: List<LogFileSection>): String {
    val section = block.sourceSectionId ?: return file
    return file + LOG_REF_SOURCE_SEPARATOR + logRefSectionTitle(section, sections)
}

/**
 * The source line each row reference of [blocks] prints, by block id; a reference missing from the map prints none. With [grouped],
 * a run of references from the same source prints it once, on the first, and a reference that asks for it (`sourceLine`) prints
 * it too. Text notes and images between them do not end a run; a reference to another source, or to the note's own rows, does.
 *
 * [sourcePaths] are the paths of the cited logs by source tab id, as far as they are known. Two logs of one name are two sources, and
 * their lines name as many parent folders as it takes to tell them apart; one whose path is not known keeps its plain name.
 */
internal fun logRefSourceLines(
    blocks: List<AnnBlock>,
    sections: List<LogFileSection>,
    grouped: Boolean,
    sourcePaths: Map<String, String> = emptyMap(),
): Map<String, String> {
    val names = distinctSourceNames(blocks, sourcePaths)
    val lines = HashMap<String, String>()
    var previous: SourceKey? = null
    for (block in blocks) {
        if (block !is AnnBlock.LogRef) continue
        val label = block.sourceFilename?.let { labelFor(names[block.sourceTabId] ?: it, block, sections) }
        // The label is part of the key: it is what the reader sees, and a reference without one starts nothing.
        val key = label?.let { SourceKey(it, sourcePaths[block.sourceTabId] ?: block.sourceTabId, block.sourceSectionId) }
        val asked = block.presentation?.options?.sourceLine == true
        if (label != null && (!grouped || asked || key != previous)) lines[block.id] = label
        previous = key
    }
    return lines
}

/** One source of rows: [log] is its path when known (one file open in two tabs is one source), else its tab id. */
private data class SourceKey(val label: String, val log: String?, val sectionId: String?)

/** "folder/label" by source tab id, for the cited logs that share their label with another cited log. */
private fun distinctSourceNames(blocks: List<AnnBlock>, sourcePaths: Map<String, String>): Map<String, String> {
    val names = HashMap<String, String>()
    val cited = blocks.filterIsInstance<AnnBlock.LogRef>().filter { it.sourceTabId != null && it.sourceFilename != null }
    for ((file, refs) in cited.groupBy { it.sourceFilename.orEmpty() }) {
        val ids = refs.mapNotNullTo(LinkedHashSet()) { it.sourceTabId }
        if (ids.distinctBy { sourcePaths[it] ?: it }.size < 2) continue
        val folders = ids.mapNotNull { id -> sourcePaths[id]?.let { id to foldersAbove(it, file) } }.toMap()
        val distinct = folders.values.toSet()
        val depth = (1..(distinct.maxOfOrNull { it.size } ?: 0))
            .firstOrNull { depth -> distinct.distinctBy { it.takeLast(depth) }.size == distinct.size } ?: 1
        folders.forEach { (id, folder) -> names[id] = (folder.takeLast(depth) + file).joinToString("/") }
    }
    return names
}

/**
 * The folders of [path] that [label] does not name yet, outermost first. A label can already hold some of them: a log from an archive
 * is "bugreport.zip/logs/logcat.txt" (its path has "!" after the archive), one named like the note's own log is "logs/logcat.txt".
 * Both separators count: a note may come from another system.
 */
private fun foldersAbove(path: String, label: String): List<String> {
    val above = if (path.withPlainSeparators().endsWith("/" + label.withPlainSeparators())) {
        path.dropLast(label.length + 1)
    } else {
        path.dropLastWhile { it != '/' && it != '\\' }
    }
    return above.split('/', '\\').filter { it.isNotEmpty() }
}

/** The same text with every separator a path or a label can have as "/", so the two compare; the length stays the same. */
private fun String.withPlainSeparators(): String = replace('\\', '/').replace('!', '/')
