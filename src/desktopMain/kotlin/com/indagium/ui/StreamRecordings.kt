package com.indagium.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.indagium.capture.StreamRecordingDiscard
import com.indagium.capture.StreamRecordingEntry
import com.indagium.capture.StreamRecordingLockFailure
import com.indagium.capture.discardUnlessLive
import com.indagium.capture.scanStreamRecordings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal const val STREAM_RECORDING_CLOSE_TAB_FIRST = "Close its tab first"
internal const val STREAM_RECORDING_BEING_RECORDED = "It is being recorded"
internal const val STREAM_RECORDING_NOT_DELETED = "Could not delete all of its files"
internal const val STREAM_RECORDING_BEING_SAVED = "It is being saved. Discard it after the save ends"

/**
 * The DLT and script recordings the launcher lists under "Unfinished sessions", owned by one [AppState] like
 * [StreamCaptureSaves]. The list is state read by the UI; it changes only through [refresh], which scans the capture folders on
 * [scope] (never on the UI thread) and is called when a stream capture ends, when a discard finishes, when the panel is shown and
 * when a save finishes: nothing polls.
 */
internal class StreamRecordings(
    private val sessionsRoot: () -> File,
    private val activeRecording: () -> File?,
    private val openRecordingPaths: () -> Set<String>,
    private val scope: CoroutineScope,
    /** Runs a discard of the recording only while no save of it runs (null when one does): [StreamCaptureSaves.unlessSaving]. */
    private val unlessSaving: (File, () -> StreamRecordingDiscard) -> StreamRecordingDiscard? = { _, discard -> discard() },
) {
    var entries by mutableStateOf<List<StreamRecordingEntry>>(emptyList())
        private set

    private val generation = AtomicLong()

    /** Scans again; the newest scan started wins, so a slow older one never overwrites a newer list. */
    fun refresh() {
        val mine = generation.incrementAndGet()
        scope.launch {
            val found = scanStreamRecordings(sessionsRoot(), activeRecording())
            if (generation.get() == mine) entries = found
        }
    }

    /**
     * Deletes [targets] and their sidecars on [scope], refreshes the list and then reports each one that was not deleted with why
     * ([onDone]; empty when all went). A recording a tab shows, one being saved, or one being recorded (here, or by another app process
     * sharing the capture folder: it holds the recording's lease, or its save holds `streamRecordingUseLeaseFile`), is never deleted.
     */
    fun discard(targets: List<StreamRecordingEntry>, onDone: (Map<StreamRecordingEntry, String>) -> Unit) {
        val open = openRecordingPaths()
        scope.launch {
            val failures = LinkedHashMap<StreamRecordingEntry, String>()
            val active = activeRecording()?.absoluteFile
            targets.forEach { target ->
                val reason = when {
                    target.recording.absolutePath in open -> STREAM_RECORDING_CLOSE_TAB_FIRST
                    target.recording.absoluteFile == active -> STREAM_RECORDING_BEING_RECORDED
                    else -> when (unlessSaving(target.recording) { discardUnlessLive(target) }) {
                        null -> STREAM_RECORDING_BEING_SAVED
                        StreamRecordingDiscard.DELETED -> null
                        StreamRecordingDiscard.LIVE -> STREAM_RECORDING_BEING_RECORDED
                        StreamRecordingDiscard.IN_USE -> StreamRecordingLockFailure.HELD.message
                        StreamRecordingDiscard.LOCK_UNAVAILABLE -> StreamRecordingLockFailure.UNAVAILABLE.message
                        StreamRecordingDiscard.NOT_DELETED -> STREAM_RECORDING_NOT_DELETED
                    }
                }
                if (reason != null) failures[target] = reason
            }
            refresh()
            onDone(failures)
        }
    }
}
