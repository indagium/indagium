package com.indagium.ui

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The files among [names] that exist in [directory], in [names] order. One directory listing instead of one stat per
 * name; only the names the listing matches (ignoring case and Unicode form, as some file systems do) are then checked
 * with [exists].
 */
internal fun existingNoteFiles(directory: File, names: List<String>, exists: (File) -> Boolean = File::exists): List<File> {
    val listed = directory.list()
    val candidates = if (listed != null) {
        val keys = listed.mapTo(HashSet(), ::noteNameKey)
        names.filter { noteNameKey(it) in keys }
    } else {
        // A folder that exists but cannot be listed may still allow opening a file by name.
        if (directory.isDirectory) names else emptyList()
    }
    return candidates.map { File(directory, it) }.filter(exists)
}

private fun noteNameKey(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)

/**
 * What was last read about each note file, for code that runs during composition: [get] never reads a file's content.
 * A file that is new, or whose note or sidecar files changed in time or size, is read on [scope]; the entries are
 * snapshot state, so whoever asked recomposes when the answer arrives.
 */
internal class NoteOwnerCache<T : Any>(private val scope: CoroutineScope, private val read: (File) -> T) {
    private data class Stamp(val sidecarModified: Long, val sidecarSize: Long, val legacyModified: Long, val legacySize: Long)

    private data class Entry<T>(val stamp: Stamp?, val value: T)

    private val entries = mutableStateMapOf<String, Entry<T>>()
    private val loading: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The last value read for [note] (possibly outdated while a re-read runs), or null before the first read. */
    fun get(note: File): T? {
        val stamp = stampOf(note)
        val entry = entries[note.path]
        if (entry?.stamp != stamp && loading.add(note.path)) {
            scope.launch {
                try {
                    entries[note.path] = Entry(stamp, read(note))
                } finally {
                    loading.remove(note.path)
                }
            }
        }
        return entry?.value
    }

    /** Has the matching files read again at their next [get], keeping the old value until then. */
    fun expire(matching: (T) -> Boolean) {
        entries.toMap().forEach { (path, entry) -> if (matching(entry.value)) entries[path] = entry.copy(stamp = null) }
    }

    private fun stampOf(note: File): Stamp {
        val sidecar = File(note.parent, "${note.nameWithoutExtension}.ann")
        val legacy = File(note.parent, "${note.name}.src")
        return Stamp(sidecar.lastModified(), sidecar.length(), legacy.lastModified(), legacy.length())
    }
}
