package com.indagium.ui

import com.indagium.capture.CaptureArchiveReader
import com.indagium.capture.CaptureDevice
import com.indagium.capture.CaptureExportFormat
import com.indagium.capture.CaptureExportResult
import com.indagium.capture.CaptureRange
import com.indagium.capture.DltRecordScanner
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.capture.StreamArchiveRequest
import com.indagium.capture.StreamCaptureArchiveExporter
import com.indagium.capture.StreamCaptureKind
import com.indagium.capture.StreamCaptureManifest
import com.indagium.capture.StreamCaptureState
import com.indagium.capture.StreamCutSupport
import com.indagium.capture.StreamMarkers
import com.indagium.capture.StreamRecordIndex
import com.indagium.capture.StreamRecordingEntry
import com.indagium.capture.TextRecordScanner
import com.indagium.capture.UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE
import com.indagium.capture.jsonShapeKnown
import com.indagium.capture.logcatRowLines
import com.indagium.capture.parseDescriptor
import com.indagium.capture.renderCaptureFilename
import com.indagium.capture.streamCutSupport
import com.indagium.capture.streamHasHeader
import com.indagium.capture.streamHeaderLines
import com.indagium.capture.streamMarkerWindows
import com.indagium.capture.streamRecordingLeaseError
import com.indagium.capture.useStreamRecording
import com.indagium.model.Annotations
import com.indagium.model.LogEntry
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogTab
import com.indagium.utils.CONTENT_SNIFF_BYTES
import com.indagium.utils.LogContentKind
import com.indagium.utils.MAX_ARCHIVE_ENTRY_BYTES
import com.indagium.utils.classifyLogContent
import com.indagium.utils.logFormatProfileFromJson
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

private const val OWNER_PREFIX = "stream:"
private const val STREAM_DEVICE_STATE = "stream"
private const val DEFAULT_AI_MINUTES = 5
private const val TAB_UNAVAILABLE = "The bound capture tab is no longer available"
private const val NO_SELECTION = "No rows are selected in this tab; select rows before requesting range=selection."

/**
 * Saves of DLT and script recordings (the "stream" captures), owned by one [AppState] like `TailCoordinator`. The save runs
 * through [AppState.launchCaptureExportJob], so it shares the Logcat saves' busy, result, error, "Already saved" and cancel
 * state and the one-export-at-a-time rule; everything here is the stream-specific part: what may be saved, where it goes, and
 * the record index the archive's coverage comes from.
 */
internal class StreamCaptureSaves(
    private val appState: AppState,
    internal val exporter: StreamCaptureArchiveExporter = StreamCaptureArchiveExporter(),
) {
    // One per recording ever saved or discarded in this launch; a handful of small objects.
    private val snapshotLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun recordingLock(recording: File): ReentrantLock =
        snapshotLocks.computeIfAbsent(recording.absoluteFile.normalize().path) { ReentrantLock() }

    /**
     * Runs [block] while no other save or discard of [recording] runs: the popover's job, whole saves and any number of AI
     * `export_capture_snapshot` calls share it, so two saves never read the same manifest cursor and counter (the same "since last
     * save" records, the same free name) before either advances them, and Discard never deletes files a save is reading
     * ([unlessSaving]). Blocking; the wait is interruptible, so a cancelled save stops waiting.
     */
    fun <T> withSnapshotLock(recording: File, block: () -> T): T {
        val lock = recordingLock(recording)
        lock.lockInterruptibly()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** Runs [block] (a discard) only while no save of [recording] runs, and keeps any from starting until it returns; null: one runs. */
    fun <T> unlessSaving(recording: File, block: () -> T): T? {
        val lock = recordingLock(recording)
        if (!lock.tryLock()) return null
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** The id this tab's save reports its status under; null for a tab without a recording manifest. */
    fun exportOwnerFor(tab: LogTab, manifest: StreamCaptureManifest? = appState.streamCaptureManifestFor(tab)): String? =
        if (manifest == null) null else ownerFor(tab)

    /** Like [exportOwnerFor] without reading the manifest: a recording that is still being written may not have one yet. */
    fun ownerFor(tab: LogTab): String? = tab.sourcePath?.takeIf { '!' !in it }?.let { OWNER_PREFIX + File(it).absolutePath }

    /**
     * True when the tab has a manifest and is not the capture being recorded. A STOPPED recording can always be saved; one still
     * marked RECORDING is an interrupted recording (the app quit or crashed), saved as it stands, but only while no capture is
     * running at all, so the file being written is never mistaken for an interrupted one.
     */
    fun canSave(tab: LogTab, manifest: StreamCaptureManifest? = appState.streamCaptureManifestFor(tab)): Boolean {
        if (manifest == null || tab.tailing) return false
        val activeTabId = appState.manualCaptureTabId
        return when (manifest.state) {
            StreamCaptureState.STOPPED -> activeTabId != tab.id
            StreamCaptureState.RECORDING -> activeTabId == null
        }
    }

    /**
     * Saves the whole recording behind [tabId] as a ZIP or, with [format] Compact, as an `.ind`. A click that finds nothing to
     * save, or another export running, does nothing.
     */
    fun saveWhole(tabId: String, format: CaptureExportFormat) {
        val tab = appState.tab(tabId) ?: return
        val manifest = appState.streamCaptureManifestFor(tab)
        if (!canSave(tab, manifest) || manifest == null) return
        val owner = exportOwnerFor(tab, manifest) ?: return
        val recording = File(tab.sourcePath ?: return)
        // Taken at click time, like Logcat: the notes as the user sees them now, whatever happens to the tab during the save.
        val notes = notesForSave(tabId)
        val rows = tab.logData
        val pinned = appState.pinnedLogFormatProfile(tabId)
        launchWholeSave(owner, recording, format, notes, pinned) { rows }
    }

    /** The id a save of [recording] reports its status under, whether or not a tab shows it; the same as [ownerFor] of such a tab. */
    fun ownerForRecording(recording: File): String = OWNER_PREFIX + recording.absolutePath

    /** [canSave] for a recording listed without a tab: a STOPPED one always, an interrupted one only while no capture runs at all. */
    fun canSaveRecording(entry: StreamRecordingEntry): Boolean = when (entry.manifest.state) {
        StreamCaptureState.STOPPED -> true
        StreamCaptureState.RECORDING -> appState.manualCaptureTabId == null
    }

    /**
     * Saves the whole recording [entry] as a ZIP or Compact, with no tab: no notes, and the record boundaries come from parsing the
     * file inside the job. Shares the busy, result and cancel state of every other save under [ownerForRecording].
     */
    fun saveWholeRecording(entry: StreamRecordingEntry, format: CaptureExportFormat) {
        if (!canSaveRecording(entry) || appState.captureExportBusy) return
        val recording = entry.recording
        launchWholeSave(
            ownerForRecording(recording), recording, format, notes = null, pinned = null,
        ) { profile -> appState.parseStreamRecordingRows(recording, profile) }
    }

    /**
     * The shared body of both whole saves. Reads the lease, manifest, and [rows] off the UI thread, all under the recording's lock
     * ([withSnapshotLock]): a Discard confirmed meanwhile waits for none of it and deletes nothing it reads.
     */
    private fun launchWholeSave(
        owner: String,
        recording: File,
        format: CaptureExportFormat,
        notes: Annotations?,
        pinned: LogFormatProfile?,
        rows: (LogFormatProfile) -> List<LogEntry>,
    ) {
        appState.launchCaptureExportJob(owner, busyMessageFor(format), "stream capture export", "Stream capture export failed") { report ->
            // The index scan and the copy both block on disk: interruptible so Cancel stops them and the exporter cleans up.
            val result = runInterruptible {
                withSnapshotLock(recording) {
                    // Another app process sharing the capture folder may be saving or discarding it: one at a time across them too.
                    useStreamRecording(recording, onFailure = { failure ->
                        report.error(failure.message)
                        null
                    }) {
                        saveWholeLocked(recording, format, notes, pinned, rows, report)
                    }
                }
            }
            result?.let(report::result)
        }
    }

    // A recording discarded before the save got its lock has no manifest any more: that save reports it could not be read.
    @Suppress("LongParameterList")
    private fun saveWholeLocked(
        recording: File,
        format: CaptureExportFormat,
        notes: Annotations?,
        pinned: LogFormatProfile?,
        rows: (LogFormatProfile) -> List<LogEntry>,
        report: AppState.CaptureExportReport,
    ): CaptureExportResult? {
        streamRecordingLeaseError(recording)?.let { message ->
            report.error(message)
            return null
        }
        val current = StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))
        val profile = pinned ?: current?.let { logFormatProfileFromJson(it.profileJson) }
        if (current == null || profile == null) {
            report.error("The recording's log format profile could not be read")
            return null
        }
        val destination = destinationFor(recording, current, CaptureRange.ALL, format)
        if (destination.exists()) {
            report.warning(CaptureExportWarning("Already saved: ${destination.name}", destination))
            return null
        }
        exporter.requireLogWithinLimit(recording.length())
        report.status("Reading the recording…")
        val rowsOfRecording = rows(profile)
        val index = streamRecordIndex(recording, profile, current, rowsOfRecording, live = false)
        val markers = streamMarkersFor(notes, rowsOfRecording, index, profile, recording, cut = false)
        return exporter.export(
            StreamArchiveRequest(recording, current, profile, index, destination, notes, format = format, markers = markers),
            onStatus = report::status,
        )
    }

    /**
     * Saves the range [choice] picks of the recording behind [tabId] as a ZIP or Compact archive, while it is still being recorded or after Stop,
     * and opens the archive afterwards with [openAfter]. The save advances the manifest's "since last save" cursor and file name
     * counter. A click that finds nothing to save, or another export running, does nothing.
     */
    fun saveSnapshot(tabId: String, choice: StreamSnapshotChoice, openAfter: Boolean) {
        val tab = appState.tab(tabId) ?: return
        val owner = ownerFor(tab) ?: return
        val request = snapshotRequest(tabId, choice, openAfter) ?: return
        appState.launchCaptureExportJob(owner, busyMessageFor(choice.format), "stream capture export", "Stream capture export failed") { report ->
            StreamSnapshotSave(appState, this, request).run(report)
        }
    }

    /**
     * What a snapshot of [tabId] captures now: the tab's notes, rows, selection, pinned profile and video position as the user sees
     * them, frozen at this moment. Null when the tab cannot be saved (no recording, or one that is being written by another capture).
     * The popover and the AI tool `export_capture_snapshot` build their save from it, so both save the same archive.
     */
    fun snapshotRequest(
        tabId: String,
        choice: StreamSnapshotChoice,
        openAfter: Boolean,
        naming: StreamSnapshotNaming = StreamSnapshotNaming.Rendered,
    ): StreamSnapshotRequest? {
        val tab = appState.tab(tabId) ?: return null
        val live = tab.tailing && appState.manualCaptureTabId == tabId
        if (!live && !canSave(tab)) return null
        return StreamSnapshotRequest(
            recording = File(tab.sourcePath ?: return null),
            choice = choice,
            live = live,
            openAfter = openAfter,
            // Taken at click time, like Logcat: the notes, the rows and the selection as the user sees them now.
            notes = notesForSave(tabId),
            rows = tab.logData,
            selected = tab.selected,
            pinnedProfile = appState.pinnedLogFormatProfile(tabId),
            playheadVideoMs = appState.existingVideoPositionMs(tabId),
            naming = naming,
        )
    }

    /**
     * The AI tool `export_capture_snapshot` for the DLT or script recording behind [tabId]: the same save the snapshot popover runs
     * ([StreamSnapshotSave]), as a ZIP, live or stopped. [range] and [minutes] are the tool's arguments after validation; [explicitBounds]
     * are the capture-relative start and end of `range=explicit`. The archive is named [filename] (or the rendered name) and made unique, so the
     * AI never meets "Already saved". Throws when there is nothing to save; blocking work runs interruptibly on the caller's thread.
     */
    suspend fun exportSnapshotForAi(
        tabId: String,
        range: CaptureRange,
        minutes: Int?,
        includeVideo: Boolean?,
        filename: String?,
        explicitBounds: Pair<Long, Long>?,
    ): CaptureExportResult {
        val pinned = appState.awaitPinnedLoadedTab(tabId, waitForRestoreCompletion = true) ?: error(TAB_UNAVAILABLE)
        return pinned.use {
            val tab = appState.tab(tabId) ?: error(TAB_UNAVAILABLE)
            check(range != CaptureRange.SELECTION || tab.selected.isNotEmpty()) { NO_SELECTION }
            val manifest = appState.streamCaptureManifestFor(tab) ?: error("The recording's manifest could not be read")
            val choice = StreamSnapshotChoice(
                range = snapshotRangeChoiceFor(range),
                customMinutes = minutes ?: DEFAULT_AI_MINUTES,
                explicitStartMs = explicitBounds?.first,
                explicitEndMs = explicitBounds?.second,
                includeVideo = includeVideo ?: (manifest.videoFileName != null),
            )
            val request = snapshotRequest(tabId, choice, openAfter = false, naming = StreamSnapshotNaming.Unique(filename))
                ?: error("This recording cannot be saved right now")
            runInterruptible { StreamSnapshotSave(appState, this@StreamCaptureSaves, request).saveStreamSnapshot { } }
        }
    }

    /**
     * The whole recording of an AI test lane as a ZIP at [destination] (which must not exist), with [notes] and every marker among them.
     * Blocking and interruptible: run it on an IO thread. A [live] recording (the lane still records) is saved like a live Save ZIP: every
     * record complete so far, as a cut. A stopped one is copied whole. [rows] are the rows of the lane's tab when it is still open (the
     * record boundaries of a text profile), else null and the file is parsed. Throws when the manifest or profile cannot be read, or there is
     * nothing to save yet; the exporter's own exceptions otherwise.
     */
    fun exportLaneArchive(
        recording: File,
        destination: File,
        notes: Annotations?,
        rows: List<LogEntry>?,
        live: Boolean,
        pinned: LogFormatProfile? = null,
        onStatus: ((String) -> Unit)? = null,
    ): CaptureExportResult {
        if (!live) streamRecordingLeaseError(recording)?.let { error(it) }
        // A live recording's video start is the launch time until the script reports its first frame: take the reported one before reading.
        if (live) appState.refreshLiveVideoStart(recording)
        val manifest = StreamCaptureManifest.read(StreamCaptureManifest.fileFor(recording))?.takeIf { recording.isFile }
            ?: error("The recording's manifest could not be read")
        val profile = pinned ?: logFormatProfileFromJson(manifest.profileJson) ?: error("The recording's log format profile could not be read")
        if (!live) exporter.requireLogWithinLimit(recording.length())
        val rowsOfRecording = rows ?: if (recording.length() > MAX_ARCHIVE_ENTRY_BYTES) emptyList() else appState.parseStreamRecordingRows(recording, profile)
        val index = streamRecordIndex(recording, profile, manifest, rowsOfRecording, live)
        // A format that is saved whole has no record boundaries to cut a growing file at.
        check(!live || index.cutSupport == StreamCutSupport.PARTIAL) {
            if (index.dltClockOffsetMs == null) UNMAPPED_SCRIPT_DLT_CLOCK_MESSAGE else "This recording's format can be saved when the capture stops."
        }
        val records = if (live) (0 until index.size).also { check(!it.isEmpty()) { "The lane's recording has no complete record to save yet." } } else null
        val markers = streamMarkersFor(notes, rowsOfRecording, index, profile, recording, cut = records != null)
        return exporter.export(
            StreamArchiveRequest(
                recording, manifest, profile, index, destination, notes, records = records, live = live, markers = markers,
                videoLive = live && appState.streamVideoMayStillChange(recording),
            ),
            onStatus = onStatus,
        )
    }

    /**
     * The notes a save carries: the tab's, prepared for saving. Like a Logcat snapshot, none (neither the notes nor their markers) when
     * the capture settings keep notes out of snapshots.
     */
    private fun notesForSave(tabId: String): Annotations? =
        if (appState.settings.captureSettings.markerNotesInSnapshot) appState.laneTabNotes(tabId) else null

    /**
     * The Save ZIP folder (or, when none is configured, the recording's own folder) and the file name the capture settings render
     * for [range] and the manifest's export counter, so successive snapshots of one recording never collide. A Compact save gets
     * the `.ind` extension, so a ZIP and a Compact of the same range exist side by side.
     */
    internal fun destinationFor(
        recording: File,
        manifest: StreamCaptureManifest,
        range: CaptureRange,
        format: CaptureExportFormat = CaptureExportFormat.ZIP,
    ): File {
        val settings = appState.settings.captureSettings
        val device = CaptureDevice(serial = manifest.endpoint ?: manifest.title, state = STREAM_DEVICE_STATE, model = manifest.title)
        val filename = renderCaptureFilename(settings.filenameTemplate, device, manifest.startedEpochMs, range, manifest.exportCounter, settings.label)
        val name = if (format == CaptureExportFormat.COMPACT) captureArchiveName(filename, format) ?: filename else filename
        return File(appState.effectiveCaptureZipDir(fallback = recording.absoluteFile.parentFile), name)
    }
}

/** True when the archive [archive] (a ZIP or `.ind`) holds a video; false when it holds none or its descriptor cannot be read. */
internal fun streamArchiveHasVideo(archive: File): Boolean =
    runCatching { parseDescriptor(CaptureArchiveReader.readDescriptorText(archive)).video != null }.getOrDefault(false)

private fun busyMessageFor(format: CaptureExportFormat): String =
    if (format == CaptureExportFormat.COMPACT) "Saving Compact capture…" else "Saving ZIP…"

/**
 * The record index of [recording] as it is on disk now: DLT frames, or text lines grouped into the records [rows] show. The length is
 * snapshotted once, so a recording that keeps growing (a [live] capture) gives an index every cut stays inside; a live recording's
 * last line may be half written, so it is left out, and its receipt file may end in half an event. A live text recording also ends
 * its last record where the viewer's rows end: the file can be ahead of the rows, and the lines no row shows yet (a record being
 * written, an unfinished quoted CSV record) belong to no record; before the first row, that is every line (see [liveLastRecordLine]). Rows
 * whose spans overlap (CRI) are one record ([mergedRecordStartLines]).
 */
internal fun streamRecordIndex(
    recording: File,
    profile: LogFormatProfile,
    manifest: StreamCaptureManifest,
    rows: List<LogEntry>,
    live: Boolean,
    useHostClock: Boolean = live,
): StreamRecordIndex {
    val limitBytes = recording.length()
    if (profile.engine == LogFormatEngine.DLT) {
        if (isDltStorageRecording(recording, limitBytes)) {
            val index = DltRecordScanner.scan(recording, limitBytes)
            if (!useHostClock || manifest.kind != StreamCaptureKind.SCRIPT) return index
            val end = streamRecordingEndEpochMs(recording, manifest, live)
            return index.onScriptDltHostClock(manifest.startedEpochMs..end, manifest.firstLogOutputEpochMs)
        }
        // DLT Viewer text or headerless frames: they open (the parser classifies them), but have no storage header to cut at or receive
        // time per frame, so they are saved whole, like a metadata JSON file; the lines only give the archive its time coverage.
        return TextRecordScanner.scan(
            file = recording,
            timing = streamLineTiming(recording, manifest, allowPartialTail = live),
            fallbackEpochMs = manifest.startedEpochMs,
            includeUnterminatedLastLine = !live,
            cutSupport = StreamCutSupport.ALL_ONLY,
            limitBytes = limitBytes,
        )
    }
    // A CSV whose header cannot be found in the part the scan reads is saved whole: where its header ends is unknown.
    val headerScan = streamHeaderLines(profile, recording, limitBytes, includeUnterminatedLastLine = !live)
    val headerLines = headerScan ?: 0
    return TextRecordScanner.scan(
        file = recording,
        timing = streamLineTiming(recording, manifest, allowPartialTail = live),
        fallbackEpochMs = manifest.startedEpochMs,
        headerLines = headerLines,
        recordStartLines = mergedRecordStartLines(rows),
        includeUnterminatedLastLine = !live,
        cutSupport = if (headerScan == null) StreamCutSupport.ALL_ONLY else streamCutSupport(profile, recording),
        limitBytes = limitBytes,
        lastRecordLine = if (live) liveLastRecordLine(profile, rows, headerLines) else null,
    )
}

internal fun streamRecordingEndEpochMs(recording: File, manifest: StreamCaptureManifest, live: Boolean): Long =
    if (live) System.currentTimeMillis() else manifest.endedEpochMs ?: recording.lastModified()

/**
 * The markers of [notes] mapped to [index]'s records ([streamMarkerWindows]); for a [cut] only, since a whole recording reopens as the
 * tab's rows. The Logcat profile's rows carry no source line: theirs are read from [recording] by the parser's rule ([logcatRowLines]),
 * only for a cut with markers.
 */
internal fun streamMarkersFor(
    notes: Annotations?,
    rows: List<LogEntry>,
    index: StreamRecordIndex,
    profile: LogFormatProfile,
    recording: File,
    cut: Boolean,
): StreamMarkers {
    val rowLines: (() -> LongArray)? = if (profile.engine == LogFormatEngine.LOGCAT) {
        { logcatRowLines(recording, index.indexedBytes, rows.size) }
    } else {
        null
    }
    return streamMarkerWindows(notes, rows, index, dlt = profile.engine == LogFormatEngine.DLT, rowLines = rowLines, cut = cut)
}

/**
 * How [recording] can be cut, for the popover's offers and the save alike ([streamRecordIndex] decides the same way): [streamCutSupport];
 * a DLT-profile recording that is not storage-header frames ([isDltStorageRecording]) and a CSV whose header cannot be found
 * ([streamHeaderLines] is null) are saved whole. [live]: the recording is still written. Reads at most the content sniff of the file, or
 * the header scan of a CSV.
 */
internal fun streamRecordingCutSupport(
    profile: LogFormatProfile,
    recording: File,
    live: Boolean = false,
    limitBytes: Long = recording.length(),
): StreamCutSupport = when {
    profile.engine == LogFormatEngine.DLT ->
        if (recording.isFile && !isDltStorageRecording(recording, limitBytes)) StreamCutSupport.ALL_ONLY else StreamCutSupport.PARTIAL
    streamHeaderLines(profile, recording, limitBytes, includeUnterminatedLastLine = !live) == null -> StreamCutSupport.ALL_ONLY
    else -> streamCutSupport(profile, recording, limitBytes)
}

/**
 * True while [streamRecordingCutSupport] of a [live] recording may still change: a DLT recording with too few bytes to classify yet, a
 * CSV recording whose header row has not been written yet, or a JSON Lines recording with nothing but whitespace yet (it may still turn
 * out to be one root array). A view showing the cut choices reads them again until this is false.
 */
internal fun streamCutSupportProvisional(
    profile: LogFormatProfile,
    recording: File,
    live: Boolean,
    limitBytes: Long = recording.length(),
): Boolean = live && when {
    profile.engine == LogFormatEngine.DLT -> !recording.isFile || limitBytes < CONTENT_SNIFF_BYTES
    streamHasHeader(profile) -> streamHeaderLines(profile, recording, limitBytes, includeUnterminatedLastLine = false) == 0
    profile.engine == LogFormatEngine.JSON_LINES -> !jsonShapeKnown(recording, limitBytes)
    else -> false
}

/**
 * True when the DLT [recording] (its first [limitBytes]) is storage-header frames, which [DltRecordScanner] indexes and the parser reads
 * as such; also while it has too few bytes to tell (nothing to index yet). Classified like the parser does ([classifyLogContent]).
 */
private fun isDltStorageRecording(recording: File, limitBytes: Long): Boolean {
    val sample = recording.inputStream().use { it.readNBytes(minOf(limitBytes, CONTENT_SNIFF_BYTES.toLong()).toInt()) }
    if (sample.size < DLT_STORAGE_MAGIC_BYTES) return true
    return classifyLogContent(sample, atEof = sample.size >= limitBytes, fileName = ASSERTED_DLT_NAME) == LogContentKind.DLT_STORAGE
}

private const val DLT_STORAGE_MAGIC_BYTES = 4
private const val ASSERTED_DLT_NAME = "recording.dlt"

/**
 * The receipt times of [recording]'s lines, from the file its manifest names; null when it names none or the file is not usable.
 * With [allowPartialTail] a file that is still being written may end in half an event.
 */
internal fun streamLineTiming(recording: File, manifest: StreamCaptureManifest, allowPartialTail: Boolean): ScriptLogReceiptTiming? =
    manifest.lineTimingFileName?.takeIf { File(it).name == it }
        ?.let { File(recording.absoluteFile.parentFile, it) }?.takeIf { it.isFile }
        ?.let { ScriptLogReceiptTiming.read(it, allowPartialTail = allowPartialTail) }

/**
 * The source lines the records of [rows] start at: the starts of the rows' spans `[sourceStartLine, sourceEndLine]` after spans that
 * overlap are merged into one (CRI joins a stream's fragments across other rows, so a row can surround another). Rows that only touch
 * stay separate records. Null when no row says (Logcat-profile rows), so every line is a record.
 */
internal fun mergedRecordStartLines(rows: List<LogEntry>): LongArray? {
    var count = 0
    val startOf = LongArray(rows.size)
    val endOf = LongArray(rows.size)
    var sorted = true
    for (row in rows) {
        val start = row.sourceStartLine ?: continue
        if (count > 0 && start < startOf[count - 1]) sorted = false
        startOf[count] = start
        endOf[count] = maxOf(start, row.sourceEndLine ?: start)
        count++
    }
    if (count == 0) return null
    // Rows are normally in start order already; only a parser that restores order late needs the sort.
    val order = if (sorted) null else (0 until count).sortedBy { startOf[it] }
    val starts = LongArray(count)
    var merged = 0
    var mergedEnd = Long.MIN_VALUE
    for (position in 0 until count) {
        val at = order?.get(position) ?: position
        if (merged == 0 || startOf[at] > mergedEnd) {
            starts[merged++] = startOf[at]
            mergedEnd = endOf[at]
        } else {
            mergedEnd = maxOf(mergedEnd, endOf[at])
        }
    }
    return starts.copyOf(merged)
}

/**
 * Where a live text recording's last record ends: the last line the rows cover. With no row yet, a profile whose rows all carry source
 * lines (every engine but Logcat) has no record to end, so only the header is indexed: the lines already written may be a record still
 * being written. A Logcat-profile recording has no source lines to bound by, so it stays unbounded (null).
 */
private fun liveLastRecordLine(profile: LogFormatProfile, rows: List<LogEntry>, headerLines: Int): Long? =
    lastRowLine(rows) ?: if (profile.engine == LogFormatEngine.LOGCAT) null else headerLines.toLong()

/** The last source line any of [rows] covers; null when no row says (Logcat-profile rows), so the file is not bounded by the rows. */
private fun lastRowLine(rows: List<LogEntry>): Long? = rows.mapNotNull { it.sourceEndLine ?: it.sourceStartLine }.maxOrNull()
