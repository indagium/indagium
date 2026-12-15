package com.indagium.ui

import com.indagium.capture.LiveRecordingPreview
import com.indagium.capture.LiveRecordingPreviewState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** How long the AI keeps a tab's live picture running after its last read of the screen. */
internal const val AI_LIVE_PREVIEW_HOLD_MS = 30_000L

/** A stopped decoder keeps its last picture for display only, even if the recording script is still running. */
internal fun LiveRecordingPreviewState?.screenProblem(): String? = when (this) {
    is LiveRecordingPreviewState.Failed -> "The live video cannot be decoded: $message"
    LiveRecordingPreviewState.Ended -> "The video preview has ended. Its last frame no longer shows the current screen."
    else -> null
}

/** One holder's share of a tab's [LiveRecordingPreview]. [release] is idempotent; the last release of a preview stops its decoder. */
internal class LivePreviewLease(val preview: LiveRecordingPreview, private val onRelease: () -> Unit) {
    private val released = AtomicBoolean(false)

    fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }
}

/** A lease on a preview of its own, stopped by its release: for a card outside an [AppState] (and tests). */
internal fun standaloneLivePreviewLease(file: File): LivePreviewLease =
    LiveRecordingPreview(file, "stream-live-video").let { LivePreviewLease(it, it::close) }

/**
 * The live pictures of the running DLT or script captures' growing video recordings: at most one [LiveRecordingPreview] per tab, shared
 * by everything that wants to look at it (the Video tile's card, the AI's screen reads) and kept alive by a reference count, so a hidden
 * tile with no AI reader decodes nothing. A preview only the AI holds converts few frames ([LiveRecordingPreview.setDisplayed]): the AI
 * reads one picture on request, nobody watches the rest. Owned by [AppState]. [factory] makes a preview for a recording file (tests replace it).
 *
 * Nothing here waits for a decode thread: creating a preview only starts its thread, and closing one never waits for it. Each call
 * holds the hub's lock only for map updates, so it is safe from the UI thread.
 */
internal class StreamLivePreviews(
    private val scope: CoroutineScope,
    private val aiHoldMs: Long = AI_LIVE_PREVIEW_HOLD_MS,
    private val audioVolume: () -> Float = { 1f },
) {
    /** Makes the preview of a recording file; tests replace it. Sound is off in every preview until a Video tile's card switches it on. */
    @Volatile internal var factory: (File) -> LiveRecordingPreview = {
        LiveRecordingPreview(it, "stream-live-video", audioVolume = audioVolume)
    }

    private class Entry(val file: File, val preview: LiveRecordingPreview) {
        var holders = 0

        /** The holders that display the picture: every holder but the AI's. */
        var displays = 0
    }

    private class AiHold(val lease: LivePreviewLease, var expiry: Job?)

    /** A decoder its last holder let go of, and what was wrong with it by then. [state] only says "ended" once it is closed. */
    private class Released(val state: StateFlow<LiveRecordingPreviewState>, val problem: String?)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private val aiHolds = HashMap<String, AiHold>()

    // The newest decoder of each tab that has none now, until another one starts or the capture is over.
    private val lastReleased = HashMap<String, Released>()

    /**
     * A lease on [tabId]'s live picture of [file], for a holder that displays it: the shared preview is created by the first and
     * stopped by the last release.
     */
    fun acquire(tabId: String, file: File): LivePreviewLease = synchronized(lock) { acquireLocked(tabId, file, display = true) }

    private fun acquireLocked(tabId: String, file: File, display: Boolean): LivePreviewLease {
        var entry = entries[tabId]
        if (entry != null && entry.file != file) {
            // A different recording for the same tab: the old picture is stale, whoever still holds it.
            entry.preview.close()
            entry = null
        }
        if (entry == null) {
            entry = Entry(file, factory(file)).also { entries[tabId] = it }
            lastReleased.remove(tabId)
        }
        entry.holders++
        if (display) entry.displays++
        entry.preview.setDisplayed(entry.displays > 0)
        val held = entry
        return LivePreviewLease(held.preview) { release(tabId, held, display) }
    }

    private fun release(tabId: String, entry: Entry, display: Boolean) {
        val stop = synchronized(lock) {
            entry.holders--
            if (display) entry.displays--
            entry.preview.setDisplayed(entry.displays > 0)
            (entry.holders <= 0).also {
                if (it && entries[tabId] === entry) {
                    entries.remove(tabId)
                    lastReleased[tabId] = entry.preview.state.let { state -> Released(state, state.value.screenProblem()) }
                }
            }
        }
        if (stop) entry.preview.close()
    }

    /** The preview other holders currently share for [tabId], without taking a share; null when nobody holds one. */
    fun current(tabId: String): LiveRecordingPreview? = synchronized(lock) { entries[tabId]?.preview }

    /**
     * Why [tabId]'s picture is no longer the screen, or null. [source] is the decoder that supplied the picture a gesture aims at: one
     * that failed, or that another decoder replaced, cannot vouch for it. One that only stopped because nobody looks any more (the AI
     * takes longer than [aiHoldMs] to act on what it read) still can; the caller checks that the recording itself goes on.
     */
    fun screenProblem(tabId: String, source: StateFlow<LiveRecordingPreviewState>? = null): String? = synchronized(lock) {
        val active = entries[tabId]?.preview?.state
        val released = lastReleased[tabId]
        when {
            source == null || source === active -> active?.value.screenProblem()
            active == null && source === released?.state -> released.problem
            else -> "The preview changed. Read the current screen before trying again."
        }
    }

    /** The recording of [tabId] has ended: whatever is left of the file is read and the picture keeps its last frame. */
    fun finish(tabId: String) {
        current(tabId)?.finish()
    }

    /**
     * The AI reads [tabId]'s screen: takes (or keeps) its own lease on the picture of [file] and renews the idle timer, so the decoder runs
     * until [aiHoldMs] after the last read. Returns the shared preview.
     */
    fun holdForAi(tabId: String, file: File): LiveRecordingPreview = synchronized(lock) {
        val existing = aiHolds[tabId]
        val hold = if (existing != null && entries[tabId]?.preview === existing.lease.preview) {
            existing
        } else {
            existing?.let { dropAiHold(tabId) }
            AiHold(acquireLocked(tabId, file, display = false), null).also { aiHolds[tabId] = it }
        }
        hold.expiry?.cancel()
        hold.expiry = scope.launch {
            delay(aiHoldMs)
            synchronized(lock) { if (aiHolds[tabId] === hold) aiHolds.remove(tabId) else null }?.lease?.release()
        }
        hold.lease.preview
    }

    private fun dropAiHold(tabId: String) {
        aiHolds.remove(tabId)?.let {
            it.expiry?.cancel()
            it.lease.release()
        }
    }

    /** True while the AI's hold on [tabId]'s picture is running (for tests). */
    fun aiHolds(tabId: String): Boolean = synchronized(lock) { tabId in aiHolds }

    /** The capture of [tabId] is over: its picture and the AI's hold on it stop now, whoever else still holds a lease. */
    fun discard(tabId: String) {
        val closing = synchronized(lock) {
            dropAiHoldLocked(tabId)
            lastReleased.remove(tabId)
            entries.remove(tabId)
        }
        closing?.preview?.close()
    }

    private fun dropAiHoldLocked(tabId: String) {
        aiHolds.remove(tabId)?.expiry?.cancel()
    }

    fun clear() {
        val tabIds = synchronized(lock) { entries.keys + aiHolds.keys + lastReleased.keys }
        tabIds.toList().forEach(::discard)
    }
}
