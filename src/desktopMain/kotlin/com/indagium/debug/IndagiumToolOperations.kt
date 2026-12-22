package com.indagium.debug

import androidx.compose.ui.graphics.Color
import com.indagium.cases.CaseIndexer
import com.indagium.cases.CaseSearch
import com.indagium.cases.CaseSummary
import com.indagium.diagram3.Seq3Dialect
import com.indagium.diagram3.Seq3GenerateOptions
import com.indagium.diagram3.Seq3Range
import com.indagium.diagram3.generateSeq3
import com.indagium.diagram3.parseSeq3Note
import com.indagium.diagram3.toSource
import com.indagium.diagram3.updateSeq3NoteCaption
import com.indagium.model.AnnBlock
import com.indagium.model.CapabilityAvailability
import com.indagium.model.CrashSite
import com.indagium.model.Filter
import com.indagium.model.FilterMode
import com.indagium.model.HighlightTarget
import com.indagium.model.Highlighter
import com.indagium.model.LogCapability
import com.indagium.model.LogCapabilityStatus
import com.indagium.model.LogEntry
import com.indagium.model.LogFormat
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.model.LogItem
import com.indagium.model.LogLevel
import com.indagium.model.LogTab
import com.indagium.model.MessageCompositionState
import com.indagium.model.MessageRule
import com.indagium.model.MessageTemplate
import com.indagium.model.MessageTemplateHistogram
import com.indagium.model.RuleTarget
import com.indagium.model.SavedFilter
import com.indagium.model.SequenceDef
import com.indagium.model.TemplateGranularity
import com.indagium.model.displaySeverityText
import com.indagium.source.SourceDeclaration
import com.indagium.source.SourceFileSnapshot
import com.indagium.source.SourceMatch
import com.indagium.source.SourceStructureParser
import com.indagium.ui.AppState
import com.indagium.ui.FollowDiagnostics
import com.indagium.ui.HL_COLORS
import com.indagium.ui.OpenFileError
import com.indagium.ui.SEQ_COLORS
import com.indagium.ui.STREAM_DEVICE_UNSUPPORTED
import com.indagium.ui.SplitSource
import com.indagium.ui.imageBytesFromFile
import com.indagium.ui.rotatedFramePng
import com.indagium.utils.MemoryShortfall
import com.indagium.utils.RegexEvaluationContext
import com.indagium.utils.ZipLogCandidate
import com.indagium.utils.computeItems
import com.indagium.utils.computeMessageTemplates
import com.indagium.utils.containsPattern
import com.indagium.utils.decodeLogFormatProfiles
import com.indagium.utils.foldTemplates
import com.indagium.utils.indexOfEntryId
import com.indagium.utils.isSupportedArchiveFile
import com.indagium.utils.listArchiveLogCandidates
import com.indagium.utils.logFormatProfileBundleJson
import com.indagium.utils.logFormatProfileJson
import com.indagium.utils.newId
import com.indagium.utils.requiresSplitPrompt
import com.indagium.utils.showsRecordDetails
import com.indagium.utils.viewDefiningKey
import com.indagium.utils.visibleEntries
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.Base64
import java.util.LinkedHashMap
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.math.roundToInt

// Hex-color parsing constants for set_highlighters (parseHexColor / colorToHex).
private const val OPAQUE_ALPHA_MASK = 0xFF000000L
private const val COLOR_CHANNEL_MAX = 255
private const val COLOR_CHANNEL_MAX_F = 255f
private const val HEX_RGB_LEN = 6
private const val HEX_ARGB_LEN = 8
private const val HEX_RADIX = 16

// Mirrors CaseSearch's own DEFAULT_SEARCH_LIMIT (private to that class) — kept in sync manually
// since it's only reached here when the caller omits `limit` entirely.
private const val MAX_DIAGRAM_ID_CHARS = 256
private const val MAX_DIAGRAM_TITLE_CHARS = 512

// Hard ceiling on the lifeline count a build_sequence_diagram caller may request — past this a
// sequence diagram is not readable by anyone, mirroring Seq3Generator's own
// DEFAULT_SEQ3_MAX_LIFELINES default (this is the request-side clamp on top of it).
private const val MAX_DIAGRAM_LIFELINES_REQUEST = 32
internal const val MAX_MCP_DIAGRAM_SOURCE_CACHE_ENTRIES = 256
internal const val DIAGRAM_SOURCE_CACHE_KEY_CHARS = 43
private const val LRU_LOAD_FACTOR = 0.75f

// Shared message for resolveMessageComposition's stale-snapshot guards below.
private const val TAB_CLOSED_DURING_COMPOSITION_SCAN = "Log tab closed while its composition was being scanned"

/** Fixed-size per-build cache; keys are digests, so arbitrary log text is never retained here. */
internal class DiagramSourceLruCache<V>(private val maxEntries: Int) :
    LinkedHashMap<String, V>(maxEntries + 1, LRU_LOAD_FACTOR, true) {
    init {
        require(maxEntries > 0)
    }

    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > maxEntries
}

internal fun diagramSourceCacheKey(tag: String?, message: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val tagBytes = tag.orEmpty().toByteArray(Charsets.UTF_8)
    digest.update(tagBytes.size.toString().toByteArray(Charsets.US_ASCII))
    digest.update(0.toByte())
    digest.update(tagBytes)
    digest.update(message.toByteArray(Charsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
}

private const val DEFAULT_CASE_SEARCH_LIMIT = 8
private const val DEFAULT_SEQUENCE_OCCURRENCE_LIMIT = 100
private const val MAX_SEQUENCE_OCCURRENCE_LIMIT = 500
private const val DEFAULT_LOG_COMPOSITION_LIMIT = 50
private const val MAX_LOG_COMPOSITION_LIMIT = 500
private const val MAX_PROFILE_IMPORT_BYTES = 4 * 1024 * 1024
private const val MAX_PROFILE_PREVIEW_CHARS = 2 * 1024 * 1024
private const val MAX_PROFILE_PREVIEW_ROWS = 200

/**
 * Transport-neutral AppState operations behind the Indagium MCP catalog.
 *
 * This is deliberately constructible without a server so the in-app AI runner can execute the
 * exact same contract directly. ControlServer is only an HTTP/MCP adapter over [toolGateway].
 *
 * Genuinely large by nature: one handler method per entry in the MCP catalog (the AI test-suite tools live in
 * TestSuiteToolOperations and are merged in below; see this
 * file's own header doc and IndagiumToolGateway's name/handler parity check), not accumulated
 * duplication. Splitting it into multiple classes would touch every call site that currently
 * references `operations::someHandler` by name — a real architectural change with its own risk to
 * the tool-routing surface, out of proportion to a size-metric cleanup. The individual methods
 * that were pushing complexity thresholds (validateManualDocument, diagramManualDocument,
 * sourceInteractionResolver) were already split down to size instead.
 */
@Suppress("LargeClass")
internal class IndagiumToolOperations(
    private val appState: AppState,
) {
    private data class LogFormatRowContext(
        val includeDltMetadata: Boolean,
        val profile: LogFormatProfile? = null,
        val capabilities: Map<LogCapability, LogCapabilityStatus> = emptyMap(),
        val profileError: String? = null,
    )

    private val coreOperationHandlers: Map<String, (Map<String, Any?>) -> Any?> = mapOf(
        "list_tabs" to { listTabs() },
        "list_log_format_profiles" to { listLogFormatProfiles() },
        "get_log_format_profile" to { a -> getLogFormatProfile(a.str("profileId") ?: "") },
        "preview_log_format_profile" to { a ->
            previewLogFormatProfileRoute(a.str("profileId") ?: "", a.str("sample") ?: "", a.anyInt("limit") ?: 50)
        },
        "import_log_format_profiles" to { a -> importLogFormatProfilesRoute(a.str("json") ?: "", a.str("conflictPolicy") ?: "") },
        "export_log_format_profiles" to { a -> exportLogFormatProfilesRoute(a.strList("profileIds") ?: emptyList(), a.str("path")) },
        "get_memory_status" to { memoryStatus() },
        "open_log_file" to { a ->
            openLogFile(
                a.str("path") ?: "", a.str("entryPath"), a.str("splitMode"),
                a.str("destinationDir"), a.str("postfix") ?: "part", a.anyInt("partCount"), a.str("profileId"),
            )
        },
        "preview_split_log_file" to { a -> splitPreviewRoute(a.str("path") ?: "", a.str("entryPath")) },
        "split_log_file" to { a ->
            splitLogRoute(
                a.str("path") ?: "", a.str("entryPath"), a.str("destinationDir"),
                a.str("postfix") ?: "part", a.anyInt("partCount"), a.str("profileId"),
            )
        },
        "close_tab" to { a -> closeTab(a.str("tabId") ?: "") },
        "get_filter" to { a -> getFilter(a.str("tabId") ?: "") },
        "set_filter" to { a -> setFilter(a.str("tabId") ?: "", a) },
        "get_selection" to { a -> getSelection(a.str("tabId") ?: "") },
        "get_annotation_sections" to { a -> getAnnotationSections(a.str("tabId") ?: "") },
        "get_annotation_blocks" to { a -> getAnnotationBlocks(a.str("tabId") ?: "") },
        "append_annotation_section" to { a ->
            appendAnnotationSection(a.str("tabId") ?: "", a.str("section") ?: "", a.str("text"))
        },
        "set_annotation_section" to { a ->
            setAnnotationSection(a.str("tabId") ?: "", a.str("section") ?: "", a.str("text"))
        },
        "add_text_note" to { a ->
            addTextNoteRoute(a.str("tabId") ?: "", a.str("text") ?: "", a.str("afterId"))
        },
        "add_image_note" to { a ->
            addImageNoteRoute(
                tabId = a.str("tabId") ?: "",
                imageBase64 = a.str("imageBase64"),
                imagePath = a.str("imagePath"),
                videoMs = a.anyInt("videoMs")?.toLong(),
                caption = a.str("caption") ?: "",
                afterId = a.str("afterId"),
            )
        },
        "update_note_block" to { a ->
            updateAnnotationRoute(a.str("tabId") ?: "", a.str("blockId") ?: "", a.str("text") ?: "", a.bool("force") ?: false)
        },
        "update_note_caption" to { a ->
            updateNoteCaptionRoute(a.str("tabId") ?: "", a.str("blockId") ?: "", a.str("caption"))
        },
        "move_note_block" to { a ->
            moveAnnotationRoute(a.str("tabId") ?: "", a.str("blockId") ?: "", a.anyInt("delta") ?: 0)
        },
        "delete_note_block" to { a -> deleteAnnotationRoute(a.str("tabId") ?: "", a.str("blockId") ?: "") },
        "clear_all_notes" to { a -> clearAllNotesRoute(a.str("tabId") ?: "") },
        "load_annotations" to { a -> loadAnnotationsRoute(a.str("tabId") ?: "", a.str("path") ?: "") },
        "list_filter_presets" to { listFilterPresets() },
        "apply_filter_preset" to { a -> applyFilterPresetRoute(a.str("tabId") ?: "", a.str("presetId") ?: "") },
        "stop_tailing" to { a -> stopTailingRoute(a.str("tabId") ?: "") },
        "get_source_file" to { a ->
            getSourceFileRoute(
                a.str("filePath") ?: "", a.anyInt("startLine") ?: 1,
                a.anyInt("lineCount") ?: DEFAULT_SOURCE_LINE_COUNT,
            )
        },
        "list_source_declarations" to { a ->
            listSourceDeclarationsRoute(a.str("filePath") ?: "", a.str("parentId"))
        },
        "get_source_declarations" to { a ->
            getSourceDeclarationsRoute(
                a.str("filePath") ?: "", a.strList("declarationIds"), a.str("revision"),
            )
        },
        "get_project_info" to { a -> getProjectInfoRoute(a.anyInt("maxContentChars")) },
        "set_highlighters" to { a -> setHighlightersRoute(a.str("tabId") ?: "", a) },
        "register_source_folder" to { a -> appState.registerSourceFolder(a.str("path") ?: "") },
        "reindex_sources" to { a -> reindexSourcesRoute(a.str("folder")) },
        "add_sequence" to { a -> addSequenceRoute(a.str("tabId") ?: "", a) },
        "save_filter_preset" to { a -> saveFilterPresetRoute(a.str("tabId") ?: "", a.str("name") ?: "") },
        "search_similar_cases" to { a ->
            searchSimilarCasesRoute(a.str("query") ?: "", a.strList("tags") ?: emptyList(), a.str("excludeSourcePath"), a.anyInt("limit"))
        },
        "get_case" to { a -> getCaseRoute(a.str("id") ?: "") },
        "set_case_metadata" to { a ->
            setCaseMetadataRoute(a.str("tabId") ?: "", a.str("appVersion"), a.strList("decisiveTags"))
        },
        "reindex_cases" to { reindexCasesRoute() },
        "list_android_devices" to { listAndroidDevicesRoute() },
        "start_device_capture" to { a ->
            appState.startCaptureForAi(
                a.str("deviceSerial"),
                a.anyBool("newCapture") == true,
                a.anyBool("recordVideo"),
                a.anyBool("includeEarlierDeviceLogs"),
            )
        },
        "stop_device_capture" to { a -> appState.stopCaptureForAi(a.str("tabId") ?: "") },
        "get_device_screen" to { a -> getDeviceScreenRoute(a.str("tabId") ?: "") },
        "device_tap" to { a -> deviceTapRoute(a.str("tabId") ?: "", a.anyInt("x") ?: -1, a.anyInt("y") ?: -1) },
        "device_swipe" to { a ->
            deviceSwipeRoute(
                a.str("tabId") ?: "", a.anyInt("x1") ?: -1, a.anyInt("y1") ?: -1,
                a.anyInt("x2") ?: -1, a.anyInt("y2") ?: -1, a.anyInt("durationMs") ?: 350,
            )
        },
        "device_key" to { a -> deviceKeyRoute(a.str("tabId") ?: "", a.str("key") ?: "") },
        "device_text" to { a -> deviceTextRoute(a.str("tabId") ?: "", a.str("text") ?: "") },
        "device_launch_app" to { a -> deviceLaunchAppRoute(a.str("tabId") ?: "", a.str("packageName") ?: "") },
        "list_device_apps" to { a ->
            listDeviceAppsRoute(a.str("tabId") ?: "", a.str("query"), a.anyBool("includeSystem") == true)
        },
        "device_open_url" to { a -> deviceOpenUrlRoute(a.str("tabId") ?: "", a.str("url") ?: "") },
        "mark_device_issue" to { a -> appState.markIssueForAi(a.str("tabId") ?: "", a.str("label"), a.str("note")) },
        "capture_device_screenshot" to { a -> appState.captureDeviceScreenshotForAi(a.str("tabId") ?: "") },
        "export_capture_snapshot" to { a ->
            appState.exportCaptureSnapshotForAi(
                tabId = a.str("tabId") ?: "",
                rangeParam = a.str("range"),
                minutes = a.anyInt("minutes"),
                includeVideo = a.anyBool("includeVideo"),
                open = a.anyBool("open") == true,
                filenameParam = a.str("filename"),
                startElapsedMs = a.anyLong("startElapsedMs"),
                endElapsedMs = a.anyLong("endElapsedMs"),
            )
        },
        "get_device_capture_status" to { a -> appState.deviceCaptureStatusForAi(a.str("tabId")) },
        "get_device_log_settings" to { a -> getDeviceLogSettingsRoute(a.str("tabId"), a.str("deviceSerial")) },
        "set_device_log_settings" to { a ->
            setDeviceLogSettingsRoute(a.str("tabId"), a.str("deviceSerial"), a.str("bufferSize"), a.str("logLevel"))
        },
        "get_capture_operation_status" to { a -> appState.deviceAiOperationStatus(a.str("operationId") ?: "") },
    )

    // The AI test-suite authoring tools live in TestSuiteToolOperations.kt / TestSuiteToolCatalog.kt.
    private val testSuiteOperations = TestSuiteToolOperations(appState)

    // The AI test-run tools (start, status, report, cancel, external lanes) live in TestRunToolOperations.kt.
    private val testRunOperations = TestRunToolOperations(appState)

    // The issue tools (create from a step, list, get, update, delete) live in IssueToolOperations.kt.
    private val issueOperations = IssueToolOperations(appState)

    // The shared-note tools (list, create, set members) live in SharedNoteToolOperations.kt / SharedNoteToolCatalog.kt.
    private val sharedNoteOperations = SharedNoteToolOperations(appState)
    private val operationHandlers: Map<String, (Map<String, Any?>) -> Any?> =
        coreOperationHandlers + sharedNoteOperations.handlers + testSuiteOperations.handlers + testRunOperations.handlers

    private val rowDependentSuspendHandlers: Map<String, suspend (Map<String, Any?>) -> Any?> = mapOf(
        "reparse_tab_with_log_format_profile" to { a ->
            reparseTabWithLogFormatProfileRoute(a.str("tabId") ?: "", a.str("profileId") ?: "")
        },
        "resolve_log_source" to { a ->
            val tabId = a.str("tabId")
            val lineId = a.anyInt("lineId")
            if (tabId != null && lineId != null) {
                withLoadedRows(tabId) { loaded -> resolveLogSourceRoute(a, loaded) }
            } else {
                resolveLogSourceRoute(a)
            }
        },
        "add_manual_collapse" to { a ->
            val tabId = a.str("tabId") ?: ""
            if (tabId.isBlank()) {
                addManualCollapseRoute(tabId, a.anyInt("startLineId"), a.anyInt("endLineId"))
            } else {
                withLoadedRows(tabId) {
                    addManualCollapseRoute(it.id, a.anyInt("startLineId"), a.anyInt("endLineId"))
                }
            }
        },
        "get_sequence_summary" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            getSequenceSummary(
                tabId = it.id,
                sequenceId = a.str("sequenceId"),
                offset = a.anyInt("offset") ?: 0,
                limit = a.anyInt("limit") ?: DEFAULT_SEQUENCE_OCCURRENCE_LIMIT,
            )
        } },
        "get_visible_lines" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            getVisibleLines(
                it.id, a.anyInt("limit") ?: DEFAULT_VISIBLE_LIMIT,
                a.anyInt("offset") ?: 0, a.strList("fields")?.toSet(), a.anyBool("compact") == true,
            )
        } },
        "get_line_context" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            getLineContext(
                it.id, a.anyInt("lineId") ?: -1, a.anyInt("before") ?: 10,
                a.anyInt("after") ?: 10, a.strList("fields")?.toSet(), a.anyBool("compact") == true,
            )
        } },
        "select_lines" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            setSelection(it.id, a.intList("lineIds") ?: emptyList())
        } },
        "toggle_group" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            toggleGroupRoute(it.id, a.str("gid") ?: "")
        } },
        "expand_all" to { a -> withLoadedRows(a.str("tabId") ?: "") { expandAllRoute(it.id) } },
        "collapse_all" to { a -> withLoadedRows(a.str("tabId") ?: "") { collapseAllRoute(it.id) } },
        "get_tags" to { a -> withLoadedRows(a.str("tabId") ?: "") { getTags(it.id) } },
        "get_packages" to { a -> withLoadedRows(a.str("tabId") ?: "") { getPackages(it.id) } },
        "get_crash_sites" to { a -> withLoadedRows(a.str("tabId") ?: "") { getCrashSites(it.id) } },
        // A shared-note host has no rows to load (and nothing to pin), so it is answered directly.
        "get_issue_description" to { a ->
            val id = a.str("tabId") ?: ""
            if (appState.sharedNoteHost(id) != null) getIssueDescription(id) else withLoadedRows(id) { getIssueDescription(it.id) }
        },
        "add_log_note" to { a ->
            val tabId = a.str("tabId") ?: ""
            val lineIds = a.intList("lineIds") ?: emptyList()
            val caption = a.str("caption") ?: ""
            if (appState.sharedNoteHost(tabId) != null) {
                // A shared note has no rows of its own: the rows come from the open tab named by sourceTabId.
                val sourceTabId = a.str("sourceTabId") ?: ""
                if (sourceTabId.isBlank()) {
                    mapOf("error" to "tabId is a shared note: pass sourceTabId, the open tab whose rows lineIds refer to")
                } else {
                    withLoadedRows(sourceTabId) { addSharedLogNoteRoute(tabId, it, lineIds, caption) }
                }
            } else {
                withLoadedRows(tabId) { addLogNoteRoute(it, lineIds, caption) }
            }
        },
        "export_analysis" to { a -> withLoadedNote(a.str("tabId") ?: "") {
            exportAnalysisRoute(it.id, a.str("path") ?: "")
        } },
        "export_filtered_log" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            exportFilteredRoute(it.id, a.str("path") ?: "", a.str("format") ?: "txt")
        } },
        "save_annotations" to { a -> withLoadedNote(a.str("tabId") ?: "") {
            saveAnnotationsRoute(it.id, a.str("path") ?: "")
        } },
        "start_tailing" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            startTailingRoute(it.id)
        } },
        "merge_tabs" to { a ->
            val ids = a.strList("tabIds") ?: emptyList()
            val loaded = ids.distinct().map { id -> appState.awaitTabLoaded(id) }
            if (loaded.any { it == null }) mapOf("error" to "one or more source logs could not be loaded")
            else mergeTabsRoute(ids, a.str("newTabName") ?: "Merged")
        },
        "build_sequence_diagram" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            buildSequenceDiagramRoute(it.id, a)
        } },
        "get_video_frame" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            getVideoFrameRoute(it.id, a.anyInt("lineId"), a.anyInt("videoMs")?.toLong())
        } },
        "get_follow_diagnostics" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            getFollowDiagnosticsRoute(it.id, a.anyInt("videoMs")?.toLong() ?: 0L)
        } },
        "get_log_composition" to { a -> withLoadedRows(a.str("tabId") ?: "") {
            getLogComposition(
                tabId = it.id,
                granularityParam = a.str("granularity"),
                orderParam = a.str("order"),
                tag = a.str("tag"),
                search = a.str("search"),
                offset = a.anyInt("offset") ?: 0,
                limit = a.anyInt("limit") ?: DEFAULT_LOG_COMPOSITION_LIMIT,
            )
        } },
    )

    private suspend fun <T> withLoadedNote(tabId: String, action: (LogTab) -> T): Any? =
        appState.sharedNoteHost(tabId)?.let(action) ?: withLoadedRows(tabId, action)

    private suspend fun <T> withLoadedRows(tabId: String, action: (LogTab) -> T): Any? {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        val pinned = appState.awaitPinnedLoadedTab(tabId)
            ?: return if (appState.tab(tabId) == null) {
                mapOf("error" to "no such tab: $tabId")
            } else {
                mapOf("error" to "tab $tabId could not be loaded")
            }
        return pinned.use { action(it.tab) }
    }

    // Hoisted onto AppState (ui/AppState.kt's own `caseSearch`) so this MCP/AI tool surface and the
    // Case Library dialog search, get, and reindex the exact same in-memory index/lock over
    // <appDataDir>/case-index — two independent CaseSearch instances would mean two independent
    // locks writing that one file and duplicated parse work. `internal` (not `private`) so tests can
    // assert the two callers share one instance rather than two.
    internal val caseSearch: CaseSearch get() = appState.caseSearch

    // Sequence rendering caches a related result in Filter.kt, but that cache uses the currently
    // filtered data and is intentionally private to rendering.  This tool must always report the
    // full raw log, even when the UI filter or seqOn is off, so it keeps its own identity-keyed
    // read-only cache.  Log data and Filter are replaced wholesale by AppState updates, making
    // reference + value equality a precise invalidation boundary without copying a large log.
    private data class SequenceOccurrence(
        val def: SequenceDef,
        val startIndex: Int,
        val endExclusive: Int,
        val depth: Int,
        val endReason: String,
    )

    private data class SequenceSummaryCache(
        val logData: WeakReference<List<LogEntry>>,
        val definitions: List<SequenceDef>,
        val occurrences: List<SequenceOccurrence>,
    )

    private var sequenceSummaryCache: SequenceSummaryCache? = null

    // Direct in-process entry point shared by MCP/REST and the future AI runner.
    internal val toolGateway = IndagiumToolGateway(
        MCP_TOOLS,
        operationHandlers,
        rowDependentSuspendHandlers + testSuiteOperations.suspendHandlers + testRunOperations.suspendHandlers + issueOperations.suspendHandlers,
        sharedNoteMembership = { hostId, tabId -> tabId in appState.sharedNoteHost(hostId)?.sharedNote?.memberTabIds.orEmpty() },
        sharedNoteWriteForTab = sharedNoteOperations::executeWriteForTab,
        externalServiceCall = { name, args ->
            sendsToExternalService(name, args) || if (name == "draft_test_steps" || name == "rewrite_test_recording" || name == "improve_test_case") {
                val profileId = args["profileId"] as? String
                val profile = appState.settings.aiProviderProfiles.firstOrNull { it.id == profileId }
                profile != null && (!profile.kind.usesHttpEndpoint || runCatching { java.net.URI(profile.baseUrl).host.orEmpty() }
                    .getOrDefault("").let { host -> host.isNotBlank() && !com.indagium.ai.isLoopbackHost(host) })
            } else {
                false
            }
        },
    )

    internal fun openAiFunctionDefinitions() = toolGateway.openAiFunctions()

    // ── Routes ──────────────────────────────────────────────────────────

    private fun listAndroidDevicesRoute(): Map<String, Any?> = runCatching {
        val devices = appState.aiCaptureDevices()
        mapOf(
            "devices" to devices.map { device ->
                mapOf("serial" to device.serial, "model" to device.model, "state" to device.state, "emulator" to device.emulator)
            },
        )
    }.getOrElse { mapOf("error" to (it.message ?: "Could not discover Android devices")) }

    /** True for a DLT or script capture tab: its device tools go through the capture's control script, not adb. */
    private fun isStreamTab(tabId: String): Boolean = tabId.isNotBlank() && appState.isStreamCaptureTab(tabId)

    private fun getDeviceScreenRoute(tabId: String): Map<String, Any?> = runCatching {
        require(tabId.isNotBlank()) { "A live capture tab is required" }
        if (isStreamTab(tabId)) return@runCatching appState.streamDeviceTools.screen(tabId)
        val (session, _) = appState.aiCaptureBinding(tabId)
        val bytes = requireNotNull(appState.captureControllerFor(tabId)).readScreen()
        val image = encodeBoundedDeviceScreen(bytes)
        mapOf(
            "message" to "Current device screen from capture tab $tabId",
            "deviceSerial" to session.device.serial,
            "imageBase64" to Base64.getEncoder().encodeToString(image.bytes),
            "mimeType" to "image/jpeg",
            "width" to image.width,
            "height" to image.height,
            "coordinateSpace" to "returned-image-pixels",
            "coordinateInstructions" to "Gesture coordinates use this returned image's top-left origin and pixel " +
                "dimensions; they are mapped to physical device pixels automatically.",
        )
    }.getOrElse { mapOf("error" to (it.message ?: "Could not read the Android screen")) }

    private fun deviceTapRoute(tabId: String, x: Int, y: Int): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching appState.streamDeviceTools.tap(tabId, x, y)
        val (session, tools) = appState.aiCaptureBinding(tabId)
        val space = currentDeviceScreenCoordinateSpace(tabId)
        val (deviceX, deviceY) = mapDisplayedScreenCoordinatesToDevice(x, y, space)
        runDeviceInput(tools, session.device.serial, listOf("input", "tap", deviceX.toString(), deviceY.toString()))
        mapOf(
            "tabId" to tabId,
            "deviceSerial" to session.device.serial,
            "action" to "tap",
            "imageX" to x,
            "imageY" to y,
            "deviceX" to deviceX,
            "deviceY" to deviceY,
        )
    }.getOrElse { mapOf("error" to (it.message ?: "Device tap failed")) }

    private fun deviceSwipeRoute(tabId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching appState.streamDeviceTools.swipe(tabId, x1, y1, x2, y2, durationMs)
        val (session, tools) = appState.aiCaptureBinding(tabId)
        val space = currentDeviceScreenCoordinateSpace(tabId)
        requireDeviceSwipe(x1, y1, x2, y2, durationMs, space.imageWidth, space.imageHeight)
        val (deviceX1, deviceY1) = mapDisplayedScreenCoordinatesToDevice(x1, y1, space)
        val (deviceX2, deviceY2) = mapDisplayedScreenCoordinatesToDevice(x2, y2, space)
        runDeviceInput(
            tools,
            session.device.serial,
            listOf("input", "swipe", deviceX1.toString(), deviceY1.toString(), deviceX2.toString(), deviceY2.toString(), durationMs.toString()),
        )
        mapOf(
            "tabId" to tabId,
            "deviceSerial" to session.device.serial,
            "action" to "swipe",
            "imageCoordinates" to listOf(x1, y1, x2, y2),
            "deviceCoordinates" to listOf(deviceX1, deviceY1, deviceX2, deviceY2),
            "durationMs" to durationMs,
        )
    }.getOrElse { mapOf("error" to (it.message ?: "Device swipe failed")) }

    private fun deviceKeyRoute(tabId: String, key: String): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching appState.streamDeviceTools.key(tabId, key)
        val keyCode = DEVICE_KEY_CODES[key.uppercase()]
            ?: error("Supported device keys are ${DEVICE_KEY_CODES.keys.joinToString(", ")}")
        val (session, tools) = appState.aiCaptureBinding(tabId)
        runDeviceInput(tools, session.device.serial, listOf("input", "keyevent", keyCode))
        mapOf("tabId" to tabId, "deviceSerial" to session.device.serial, "key" to key.uppercase())
    }.getOrElse { mapOf("error" to (it.message ?: "Device key action failed")) }

    private fun deviceTextRoute(tabId: String, text: String): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching appState.streamDeviceTools.text(tabId, text)
        requireSafeAndroidInputText(text)
        val (session, tools) = appState.aiCaptureBinding(tabId)
        runDeviceInput(tools, session.device.serial, listOf("input", "text", text.replace(" ", "%s")))
        mapOf("tabId" to tabId, "deviceSerial" to session.device.serial, "charactersEntered" to text.length)
    }.getOrElse { mapOf("error" to (it.message ?: "Device text entry failed")) }

    private fun currentDeviceScreenCoordinateSpace(tabId: String): DeviceScreenCoordinateSpace {
        val bytes = requireNotNull(appState.captureControllerFor(tabId)).readScreen()
        val image = encodeBoundedDeviceScreen(bytes)
        return DeviceScreenCoordinateSpace(
            imageWidth = image.width,
            imageHeight = image.height,
            deviceWidth = image.sourceWidth,
            deviceHeight = image.sourceHeight,
        )
    }

    private fun runDeviceInput(tools: com.indagium.capture.CaptureTools, serial: String, command: List<String>) {
        val result = tools.runAdb(serial, listOf("shell") + command, timeout = java.time.Duration.ofSeconds(5))
        check(!result.timedOut) { "The bounded adb input command timed out" }
        check(result.exitCode == 0) {
            "adb device input failed: ${(result.stderrText() + "\n" + result.stdoutText()).trim().take(ADB_ERROR_MESSAGE_MAX_CHARS)}"
        }
    }

    private fun deviceLaunchAppRoute(tabId: String, packageName: String): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching mapOf("error" to STREAM_DEVICE_UNSUPPORTED)
        requireValidAndroidPackageName(packageName)
        val (session, tools) = appState.aiCaptureBinding(tabId)
        val result = tools.runAdb(
            session.device.serial,
            listOf("shell", "monkey", "-p", packageName, "-c", "android.intent.category.LAUNCHER", "1"),
            timeout = java.time.Duration.ofSeconds(10),
        )
        val output = (result.stdoutText() + "\n" + result.stderrText())
        check(!result.timedOut) { "The bounded adb launch command timed out" }
        // monkey often exits 0 even when it found nothing to launch, so its own stated failure
        // ("No activities found...") is checked explicitly rather than trusting the exit code alone.
        check(result.exitCode == 0 && !output.contains("No activities found", ignoreCase = true)) {
            "Could not launch $packageName — it may not be installed or has no launchable activity: ${output.trim().take(ADB_ERROR_MESSAGE_MAX_CHARS)}"
        }
        mapOf("tabId" to tabId, "deviceSerial" to session.device.serial, "packageName" to packageName)
    }.getOrElse { mapOf("error" to (it.message ?: "Device app launch failed")) }

    private fun listDeviceAppsRoute(tabId: String, query: String?, includeSystem: Boolean): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching mapOf("error" to STREAM_DEVICE_UNSUPPORTED)
        val (session, tools) = appState.aiCaptureBinding(tabId)
        val primary = tools.runAdb(
            session.device.serial,
            listOf(
                "shell", "cmd", "package", "query-activities", "--brief",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
            ),
            timeout = java.time.Duration.ofSeconds(10),
        )
        var apps = if (!primary.timedOut && primary.exitCode == 0) parseQueryActivitiesOutput(primary.stdoutText()) else emptyList()
        if (apps.isEmpty()) {
            val fallback = tools.runAdb(session.device.serial, listOf("shell", "pm", "list", "packages", "-3"), timeout = java.time.Duration.ofSeconds(10))
            check(!fallback.timedOut) { "The bounded adb app-list command timed out" }
            check(fallback.exitCode == 0) {
                "Could not list device apps: ${fallback.stderrText().trim().take(ADB_ERROR_MESSAGE_MAX_CHARS)}"
            }
            apps = parsePackageListOutput(fallback.stdoutText())
        }
        val bySystem = if (includeSystem) apps else apps.filterNot { isLikelySystemAndroidPackage(it.packageName) }
        val filtered = query?.trim()?.takeIf(String::isNotBlank)?.let { q ->
            bySystem.filter { it.packageName.contains(q, ignoreCase = true) || it.activity?.contains(q, ignoreCase = true) == true }
        } ?: bySystem
        val bounded = filtered.take(MAX_DEVICE_APP_RESULTS)
        mapOf(
            "tabId" to tabId,
            "deviceSerial" to session.device.serial,
            "apps" to bounded.map { mapOf("packageName" to it.packageName, "activity" to it.activity) },
            "count" to bounded.size,
            "truncated" to (filtered.size > bounded.size),
        )
    }.getOrElse { mapOf("error" to (it.message ?: "Could not list device apps")) }

    private fun deviceOpenUrlRoute(tabId: String, url: String): Map<String, Any?> = runCatching {
        if (isStreamTab(tabId)) return@runCatching mapOf("error" to STREAM_DEVICE_UNSUPPORTED)
        requireSafeDeviceUrl(url)
        val (session, tools) = appState.aiCaptureBinding(tabId)
        // Passed as ONE already-quoted remote command string (not several plain arguments the way
        // runDeviceInput's keywords/coordinates are) — see requireSafeDeviceUrl's own doc for why
        // the URL is single-quoted here instead of relying on adb's own space-joining.
        val remoteCommand = "am start -a android.intent.action.VIEW -d '$url'"
        val result = tools.runAdb(session.device.serial, listOf("shell", remoteCommand), timeout = java.time.Duration.ofSeconds(10))
        check(!result.timedOut) { "The bounded adb open-url command timed out" }
        check(result.exitCode == 0) {
            "Could not open URL: ${(result.stderrText() + "\n" + result.stdoutText()).trim().take(ADB_ERROR_MESSAGE_MAX_CHARS)}"
        }
        mapOf("tabId" to tabId, "deviceSerial" to session.device.serial, "url" to url)
    }.getOrElse { mapOf("error" to (it.message ?: "Device open URL failed")) }

    private fun resolveDeviceLogSerial(tabId: String?, deviceSerial: String?): String {
        val id = tabId?.trim()?.takeIf(String::isNotBlank)
        val tabSerial = id?.let { appState.aiCaptureBinding(it).first.device.serial }
        return effectiveDeviceSerial(tabSerial, deviceSerial) ?: error("Provide deviceSerial or tabId")
    }

    private fun deviceLogStateToMap(serial: String, state: com.indagium.capture.DeviceLogState): Map<String, Any?> = mapOf(
        "deviceSerial" to serial,
        "bufferSizes" to state.bufferSizes.map {
            mapOf("buffer" to it.buffer, "sizeBytes" to it.sizeBytes, "consumedBytes" to it.consumedBytes, "maxEntryBytes" to it.maxEntryBytes)
        },
        "globalLevel" to deviceLogGlobalLevelForTool(state),
        "perTagOverrides" to state.perTagOverrides,
        "error" to state.error,
    )

    private fun getDeviceLogSettingsRoute(tabId: String?, deviceSerial: String?): Map<String, Any?> = runCatching {
        val serial = resolveDeviceLogSerial(tabId, deviceSerial)
        deviceLogStateToMap(serial, appState.captureService.readDeviceLogStateNow(serial))
    }.getOrElse { mapOf("error" to (it.message ?: "Could not read device logging settings")) }

    private fun setDeviceLogSettingsRoute(
        tabId: String?,
        deviceSerial: String?,
        bufferSize: String?,
        logLevel: String?,
    ): Map<String, Any?> = runCatching {
        // Validate everything before applying anything: a bad logLevel must not leave an already
        // applied bufferSize change behind.
        val changes = parseDeviceLogChanges(bufferSize, logLevel)
        val serial = resolveDeviceLogSerial(tabId, deviceSerial)
        var state: com.indagium.capture.DeviceLogState? = null
        changes.forEach { state = appState.captureService.applyDeviceLogChangeNow(serial, it) }
        deviceLogStateToMap(serial, state ?: appState.captureService.readDeviceLogStateNow(serial))
    }.getOrElse { mapOf("error" to (it.message ?: "Could not change device logging settings")) }

    // AppState already computes a specific refusal reason for most open/merge failures — it just
    // stores it in the UI-only appState.openError instead of returning it. Routes below snapshot
    // openError immediately before invoking the AppState action (errorBefore), then use this to
    // append it to their generic fallback message — but ONLY when appState.openError changed
    // identity (===) during that call, so a stale error left over from an earlier, unrelated UI
    // action is never misattributed to this response. The fallback text is kept as the message's
    // prefix so existing clients/tests matching the old exact string keep working.
    private fun withOpenErrorDetail(fallback: String, errorBefore: OpenFileError?): String {
        val err = appState.openError?.takeIf { it !== errorBefore } ?: return fallback
        return "$fallback: ${err.title} — ${err.message}"
    }

    private fun listTabs(): List<Map<String, Any?>> = appState.tabs.map { t ->
        mapOf(
            "id" to t.id,
            "filename" to t.filename,
            "entryCount" to t.logData.size,
            "sourcePath" to t.sourcePath,
            "activeTags" to t.filter.activeTags.toList(),
            "levels" to t.filter.levels.map { it.key.toString() },
            "tailing" to t.tailing,
            "logFormat" to t.logFormat.name,
        ) + logFormatMetadata(t) + pausedRowFields(t)
    }

    private fun listLogFormatProfiles(): Map<String, Any?> = mapOf(
        "profiles" to appState.availableLogFormatProfiles().map(::profileSummary),
    )

    private fun getLogFormatProfile(profileId: String): Map<String, Any?> {
        if (profileId.isBlank()) return mapOf("error" to "missing profileId")
        val profile = appState.logFormatProfile(profileId) ?: return mapOf("error" to "no such log format profile: $profileId")
        return profileSummary(profile) + mapOf("definition" to profileDefinition(profile))
    }

    private fun profileSummary(profile: LogFormatProfile): Map<String, Any?> = mapOf(
        "id" to profile.id,
        "name" to profile.name,
        "description" to profile.description,
        "revision" to profile.revision,
        "schemaVersion" to profile.schemaVersion,
        "engine" to profile.engine.name,
        "readOnly" to profile.readOnly,
        "fieldMappings" to profile.fieldMappings.mapKeys { it.key.name }.mapValues { it.value },
        "attributes" to profile.attributes.map { attribute ->
            mapOf(
                "id" to attribute.id,
                "label" to attribute.label,
                "source" to attribute.source,
                "type" to attribute.type.name,
                "visibleByDefault" to attribute.visibleByDefault,
            )
        },
        "detection" to mapOf(
            "extensions" to profile.detection.extensions,
            "headerContains" to profile.detection.headerContains,
            "contentRegex" to profile.detection.contentRegex,
        ),
        "declaredFields" to profileFieldDescriptors(profile),
    )

    private fun profileDefinition(profile: LogFormatProfile): Map<String, Any?> {
        val decoded = jsonElementToValue(Json.parseToJsonElement(logFormatProfileJson(profile))) as? Map<*, *> ?: emptyMap<Any?, Any?>()
        return decoded.entries.associate { (key, value) -> key.toString() to value } + ("readOnly" to profile.readOnly)
    }

    private fun profileFieldDescriptors(profile: LogFormatProfile): List<Map<String, Any?>> = buildList {
        val builtInRoles = when (profile.engine) {
            com.indagium.model.LogFormatEngine.LOGCAT,
            com.indagium.model.LogFormatEngine.DLT,
            com.indagium.model.LogFormatEngine.JSON_LINES,
            com.indagium.model.LogFormatEngine.SYSLOG_RFC5424,
            com.indagium.model.LogFormatEngine.SYSLOG_RFC3164 -> setOf(
                com.indagium.model.LogFieldRole.TIMESTAMP,
                com.indagium.model.LogFieldRole.SEVERITY,
                com.indagium.model.LogFieldRole.COMPONENT,
                com.indagium.model.LogFieldRole.MESSAGE,
            )
            com.indagium.model.LogFormatEngine.REGEX,
            com.indagium.model.LogFormatEngine.CSV,
            com.indagium.model.LogFormatEngine.PLAIN_TEXT,
            com.indagium.model.LogFormatEngine.LOGFMT,
            com.indagium.model.LogFormatEngine.CRI -> profile.fieldMappings.keys
            com.indagium.model.LogFormatEngine.METADATA_JSON -> profile.visibleColumns.toSet()
        }
        (builtInRoles + profile.fieldMappings.keys).forEach { role ->
            add(
                mapOf(
                    "name" to role.name,
                    "role" to role.name,
                    "source" to profile.fieldMappings[role],
                    "type" to "CANONICAL",
                    "declared" to (role in profile.fieldMappings),
                ),
            )
        }
        profile.attributes.forEach { attribute ->
            add(
                mapOf(
                    "name" to attribute.id,
                    "label" to attribute.label,
                    "source" to attribute.source,
                    "type" to attribute.type.name,
                    "custom" to true,
                ),
            )
        }
    }

    private fun actualFieldDescriptors(profile: LogFormatProfile, names: Set<String>): List<Map<String, Any?>> {
        val attributesById = profile.attributes.associateBy { it.id }
        val rolesByName = com.indagium.model.LogFieldRole.entries.associateBy { it.name }
        return names.sorted().map { name ->
            val attribute = attributesById[name]
            val role = rolesByName[name]
            when {
                attribute != null -> mapOf(
                    "name" to attribute.id,
                    "label" to attribute.label,
                    "source" to attribute.source,
                    "type" to attribute.type.name,
                    "custom" to true,
                )
                role != null -> mapOf(
                    "name" to name,
                    "role" to name,
                    "source" to profile.fieldMappings[role],
                    "type" to "CANONICAL",
                    "declared" to (role in profile.fieldMappings),
                )
                else -> mapOf("name" to name, "type" to "SOURCE_FIELD")
            }
        }
    }

    private fun jsonElementToValue(value: JsonElement): Any? = when (value) {
        JsonNull -> null
        is JsonObject -> value.entries.associate { (key, item) -> key to jsonElementToValue(item) }
        is JsonArray -> value.map(::jsonElementToValue)
        is JsonPrimitive -> when {
            value.isString -> value.content
            value.booleanOrNull != null -> value.booleanOrNull
            value.longOrNull != null -> value.longOrNull
            value.doubleOrNull != null -> value.doubleOrNull
            else -> value.contentOrNull
        }
    }

    private fun previewLogFormatProfileRoute(profileId: String, sample: String, requestedLimit: Int): Map<String, Any?> {
        if (profileId.isBlank()) return mapOf("error" to "missing profileId")
        if (sample.length > MAX_PROFILE_PREVIEW_CHARS) {
            return mapOf("error" to "sample exceeds the $MAX_PROFILE_PREVIEW_CHARS character preview limit")
        }
        val profile = appState.logFormatProfile(profileId) ?: return mapOf("error" to "no such log format profile: $profileId")
        val parsed = runCatching { appState.previewLogFormatProfile(profile, sample) }
            .getOrElse { return mapOf("error" to (it.message ?: "could not parse sample")) }
        val limit = requestedLimit.coerceIn(1, MAX_PROFILE_PREVIEW_ROWS)
        val context = profileContext(profile)
        return mapOf(
            "profile" to profileSummary(profile),
            "recordCount" to parsed.entries.size,
            "returnedCount" to minOf(parsed.entries.size, limit),
            "truncated" to (parsed.entries.size > limit),
            "rows" to parsed.entries.take(limit).map { rowMap(it, context, fields = null, compact = false) },
            "diagnostics" to parsed.diagnostics,
            "availableFields" to actualFieldDescriptors(profile, parsed.profileFieldNames),
            "declaredFields" to profileFieldDescriptors(profile),
            "capabilities" to capabilityStatuses(parsed.capabilities),
        )
    }

    private fun importLogFormatProfilesRoute(rawJson: String, conflictPolicy: String): Map<String, Any?> {
        if (rawJson.isBlank()) return mapOf("error" to "missing profile JSON")
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_PROFILE_IMPORT_BYTES) {
            return mapOf("error" to "profile JSON exceeds the $MAX_PROFILE_IMPORT_BYTES byte limit")
        }
        val updateConflicts = when (conflictPolicy.uppercase()) {
            "RENAME" -> false
            "UPDATE" -> true
            else -> return mapOf("error" to "conflictPolicy must be RENAME or UPDATE")
        }
        val parsed = runCatching { decodeLogFormatProfiles(rawJson) }
            .getOrElse { return mapOf("error" to (it.message ?: "profile import failed")) }
        val imported = appState.applyImportedLogFormatProfiles(parsed, updateConflicts)
            .getOrElse { return mapOf("error" to (it.message ?: "profile import failed")) }
        return mapOf(
            "ok" to true,
            "conflictPolicy" to conflictPolicy.uppercase(),
            "importedCount" to imported.size,
            "profiles" to imported.map(::profileSummary),
        )
    }

    private fun exportLogFormatProfilesRoute(profileIds: List<String>, path: String?): Map<String, Any?> {
        if (profileIds.isEmpty()) return mapOf("error" to "provide at least one profileId")
        if (profileIds.distinct().size != profileIds.size) return mapOf("error" to "profileIds must be unique")
        val profiles = profileIds.map { id ->
            appState.logFormatProfile(id) ?: return mapOf("error" to "no such log format profile: $id")
        }
        val json = logFormatProfileBundleJson(profiles)
        val output = path?.takeIf(String::isNotBlank)?.let(::File)
        if (output != null) {
            appState.writeLogFormatProfilesFile(output, profiles).getOrElse {
                return mapOf("error" to (it.message ?: "could not export profiles"))
            }
        }
        return mapOf("ok" to true, "profileCount" to profiles.size, "profiles" to profiles.map(::profileSummary), "json" to json) +
            (output?.let { mapOf("path" to it.absolutePath) } ?: emptyMap())
    }

    private suspend fun reparseTabWithLogFormatProfileRoute(tabId: String, profileId: String): Map<String, Any?> {
        val result: Result<LogTab> = when {
            tabId.isBlank() -> Result.failure(IllegalArgumentException("missing tabId"))
            profileId.isBlank() -> Result.failure(IllegalArgumentException("missing profileId"))
            appState.tab(tabId) == null -> Result.failure(IllegalArgumentException("no such tab: $tabId"))
            appState.logFormatProfile(profileId) == null ->
                Result.failure(IllegalArgumentException("no such log format profile: $profileId"))
            else -> runCatching {
                val newTabId = appState.reparseTabWithLogFormatProfileAwait(tabId, profileId)
                    ?: error(appState.logFormatProfileError ?: "Could not reparse the source.")
                appState.tab(newTabId) ?: error("The reparsed tab was not published.")
            }
        }
        return result.fold(
            onSuccess = { newTab ->
                mapOf(
                    "ok" to true,
                    "sourceTabId" to tabId,
                    "tabId" to newTab.id,
                    "filename" to newTab.filename,
                    "entryCount" to newTab.logData.size,
                    "logFormat" to newTab.logFormat.name,
                ) + logFormatMetadata(newTab)
            },
            onFailure = { mapOf("error" to (it.message ?: "Could not reparse the source.")) },
        )
    }

    private fun profileContext(profile: LogFormatProfile): LogFormatRowContext = LogFormatRowContext(
        includeDltMetadata = profile.engine == com.indagium.model.LogFormatEngine.DLT,
        profile = profile,
        capabilities = emptyMap(),
    )

    private fun logFormatMetadata(tab: LogTab, context: LogFormatRowContext? = null): Map<String, Any?> {
        val pinResult = if (context == null) appState.pinnedLogFormatProfileResult(tab.id) else null
        val pinned = context?.profile ?: pinResult?.getOrNull()
        val profile = pinned ?: tab.logFormatProfileId?.takeIf { tab.logFormatProfileSnapshot == null }?.let(appState::logFormatProfile)
        if (profile == null) {
            return if (tab.logFormatProfileSnapshot != null) {
                mapOf(
                    "logFormatProfileId" to tab.logFormatProfileId,
                    "logFormatProfileError" to (context?.profileError ?: pinResult?.exceptionOrNull()?.message
                        ?: "The pinned profile snapshot is invalid; the current registry definition was not substituted."),
                )
            } else {
                emptyMap()
            }
        }
        return mapOf(
            "logFormatProfileId" to profile.id,
            "logFormatProfileRevision" to profile.revision,
            "logFormatProfile" to profileDefinition(profile),
            "logFormatDiagnostics" to tab.logFormatDiagnostics,
            "availableFields" to actualFieldDescriptors(profile, tab.profileFieldNames),
            "declaredFields" to profileFieldDescriptors(profile),
            "customAttributes" to profile.attributes.map { it.id },
            "capabilities" to capabilityStatuses(tab.logCapabilities),
        ) + if (tab.logFormatCandidateIds.isEmpty()) emptyMap() else mapOf("formatCandidates" to tab.logFormatCandidateIds)
    }

    private fun capabilityStatuses(statuses: Map<LogCapability, LogCapabilityStatus>): Map<String, Any?> =
        statuses.entries.associate { (capability, status) ->
            capability.name to mapOf("availability" to status.availability.name, "reason" to status.reason)
        }

    private fun rowContext(tab: LogTab): LogFormatRowContext {
        val pinResult = appState.pinnedLogFormatProfileResult(tab.id)
        val profile = pinResult.getOrNull()
            ?: tab.logFormatProfileId?.takeIf { tab.logFormatProfileSnapshot == null }?.let(appState::logFormatProfile)
        val capabilities = tab.logCapabilities
        return LogFormatRowContext(tab.logFormat == LogFormat.DLT, profile, capabilities, pinResult.exceptionOrNull()?.message)
    }

    private fun unsupportedCapability(
        tabId: String,
        capability: LogCapability,
        requireComplete: Boolean = false,
    ): Map<String, Any?>? {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val context = rowContext(tab)
        context.profileError?.let { error ->
            return mapOf("error" to "The tab's pinned log format profile is invalid: $error")
        }
        // Logcat tabs keep each tool's own checks and messages; the capability gate is for the
        // other formats, where a tool would otherwise run on fields that were never parsed.
        val engine = context.profile?.engine
        if (engine == LogFormatEngine.LOGCAT || (engine == null && tab.logFormat == LogFormat.LOGCAT)) return null
        if (tab.logFormatProfileId != null) {
            appState.requireLogCapability(tabId, capability).exceptionOrNull()?.let { error ->
                return mapOf(
                    "error" to "${capability.name} is unsupported for this log format: ${error.message ?: "capability unavailable"}",
                    "capability" to capability.name,
                    "reason" to (error.message ?: "capability unavailable"),
                )
            }
        }
        val status = context.capabilities[capability] ?: return null
        return if (status.availability == CapabilityAvailability.UNAVAILABLE ||
            (requireComplete && status.availability != CapabilityAvailability.AVAILABLE)
        ) {
            mapOf(
                "error" to "${capability.name} is unsupported for this log format: ${status.reason}",
                "capability" to capability.name,
                "reason" to status.reason,
            )
        } else {
            null
        }
    }

    /**
     * `captureLogPausedAtRow` only when a live capture's log view was paused at critical heap pressure:
     * that tab's row count (entryCount / rawLineCount) is then a prefix of the recording, not its size.
     */
    private fun pausedRowFields(tab: LogTab): Map<String, Any?> =
        tab.tailPausedAtRow?.let { mapOf("captureLogPausedAtRow" to it) } ?: emptyMap()

    private fun memoryStatus(): Map<String, Any?> {
        val snapshot = appState.currentHeapSnapshot()
        return mapOf(
            "heapPressure" to appState.heapPressure.name,
            "heapUsedAfterGcBytes" to snapshot?.usedAfterGcBytes,
            "heapMaxBytes" to (snapshot?.maxBytes ?: Runtime.getRuntime().maxMemory()),
            "heapFreeBytesEstimate" to appState.heapFreeBytesEstimate(),
            "pausedCaptureTabs" to appState.tabs.filter { it.tailPausedAtRow != null }.map { t ->
                mapOf(
                    "tabId" to t.id,
                    "filename" to t.filename,
                    "entryCount" to t.logData.size,
                ) + pausedRowFields(t)
            },
        )
    }

    @Suppress("ReturnCount") // Mirrors the existing MCP route's explicit error/result contract.
    private fun openLogFile(
        path: String,
        entryPath: String?,
        splitMode: String?,
        destinationDir: String?,
        postfix: String,
        partCount: Int?,
        profileId: String?,
    ): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        if (profileId != null && appState.logFormatProfile(profileId) == null) {
            return mapOf("error" to "no such log format profile: $profileId")
        }
        val file = File(path)
        if (!file.exists()) return mapOf("error" to "file not found: $path")
        if (isSupportedArchiveFile(file)) return openZipRoute(file, entryPath, splitMode, destinationDir, postfix, partCount, profileId)
        if (splitMode.equals("split", ignoreCase = true)) {
            return splitLogRoute(
                path,
                entryPath = null,
                destinationDir = destinationDir,
                postfix = postfix,
                partCount = partCount,
                profileId = profileId,
            )
        }
        val absPath = file.absolutePath
        val errorBefore = appState.openError
        val tabId = when {
            profileId != null ->
                appState.openFileWithLogFormatProfile(file, profileId, bypassSplitPrompt = splitMode.equals("open_as_is", ignoreCase = true))
            splitMode.equals("open_as_is", ignoreCase = true) -> appState.openFileAsIs(file)
            else -> appState.openFile(file)
        }
        appState.pendingSplitPrompt?.sources?.firstOrNull { source ->
            source is SplitSource.RealFile && source.file.absolutePath == absPath
        }?.let { source ->
            return splitSourceToMap(source) + (profileId?.let { mapOf("profileId" to it) } ?: emptyMap())
        }
        // (ARCH-3) openFile/openFileAsIs already return the specific tabId this call triggered (or
        // reused, via the "already open" dedup fast path) — scope the wait to that tab instead of
        // the global isLoading flag, so a concurrent unrelated open on another tab can't make this
        // call wait on, or misreport completion for, a load it didn't start.
        if (tabId == null) return mapOf("error" to withOpenErrorDetail("file did not load: $path", errorBefore))
        awaitLoad(tabId)
        val tab = appState.tab(tabId)
            ?: return mapOf("error" to withOpenErrorDetail("file did not load: $path", errorBefore))
        return mapOf(
            "tabId" to tab.id,
            "filename" to tab.filename,
            "entryCount" to tab.logData.size,
            "logFormat" to tab.logFormat.name,
        ) + logFormatMetadata(tab)
    }

    // Mirrors the UI's single/multi-candidate split (AppState.openZipFile): a lone candidate
    // auto-opens like a plain file; 2+ candidates need a pick. Since a caller here isn't clicking
    // a picker dialog, it echoes the candidate list so a follow-up call can pass entryPath to
    // pick one directly — same round trip the UI's picker dialog does through openZipEntries().
    @Suppress("ReturnCount") // Mirrors the existing MCP route's explicit archive-selection contract.
    private fun openZipRoute(
        file: File,
        entryPath: String?,
        splitMode: String?,
        destinationDir: String?,
        postfix: String,
        partCount: Int?,
        profileId: String?,
    ): Map<String, Any?> {
        val candidates = listArchiveLogCandidates(file)
        if (candidates.isEmpty()) return mapOf("error" to "no candidate log files found in zip: ${file.path}")
        val target = when {
            entryPath != null -> candidates.find { it.entryPath == entryPath }
                ?: return mapOf("error" to "no such entry in zip: $entryPath")
            candidates.size == 1 -> candidates.first()
            else -> return mapOf("needsSelection" to true, "candidates" to candidates.map { zipCandidateToMap(it) }) +
                (profileId?.let { mapOf("profileId" to it) } ?: emptyMap())
        }
        if (splitMode.equals("split", ignoreCase = true)) {
            return splitLogRoute(file.absolutePath, target.entryPath, destinationDir, postfix, partCount, profileId)
        }
        val errorBefore = appState.openError
        val tabId = if (profileId != null) {
            appState.openArchiveEntryWithLogFormatProfile(
                file,
                target,
                profileId,
                bypassSplitPrompt = splitMode.equals("open_as_is", ignoreCase = true),
            )
        } else if (splitMode.equals("open_as_is", ignoreCase = true)) {
            appState.openZipEntryAsIs(file, target)
        } else {
            appState.openZipEntries(file, listOf(target)).firstOrNull()
        }
        appState.pendingSplitPrompt?.sources?.firstOrNull { source ->
            source is SplitSource.ArchiveEntry &&
                source.archiveFile.absolutePath == file.absolutePath &&
                source.candidate.entryPath == target.entryPath
        }?.let { source ->
            return splitSourceToMap(source) + (profileId?.let { mapOf("profileId" to it) } ?: emptyMap())
        }
        // (ARCH-3) See openLogFile's matching comment above — scope to the specific tabId
        // openZipEntryAsIs/openZipEntries already hand back, instead of the global isLoading flag.
        if (tabId == null) {
            return mapOf("error" to withOpenErrorDetail("entry did not load: ${target.entryPath}", errorBefore))
        }
        awaitLoad(tabId)
        val tab = appState.tab(tabId)
            ?: return mapOf("error" to withOpenErrorDetail("entry did not load: ${target.entryPath}", errorBefore))
        return mapOf(
            "tabId" to tab.id,
            "filename" to tab.filename,
            "entryCount" to tab.logData.size,
            "logFormat" to tab.logFormat.name,
        ) + logFormatMetadata(tab)
    }

    @Suppress("ReturnCount") // Each early return reports a specific split-source/capability refusal.
    private fun splitLogRoute(
        path: String,
        entryPath: String?,
        destinationDir: String?,
        postfix: String,
        partCount: Int?,
        profileId: String? = null,
    ): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        val profile = profileId?.let { appState.logFormatProfile(it) }
        if (profileId != null && profile == null) return mapOf("error" to "no such log format profile: $profileId")
        val source = appState.splitSourceForPath(path, entryPath) ?: return mapOf("error" to "source not found: $path")
        val destination = destinationDir?.takeIf { it.isNotBlank() }?.let(::File) ?: appState.defaultSplitDestination(source)
        // The memory shortfall that blocked (or would block) opening this source whole: the pending
        // prompt's own when one is waiting, else a fresh estimate. It lifts the default part count to
        // at least 2 and limits how many parts are opened.
        val shortfall = splitMemoryShortfall(source)
        val count = (partCount ?: appState.defaultSplitPartCount(source, shortfall)).coerceAtLeast(1)
        if (appState.pendingSplitPrompt?.sources?.any { it.id == source.id } == true) {
            appState.cancelSplitPrompt()
        }
        val result = appState.splitSourceAndOpenWithinMemory(source, destination, postfix, count, shortfall, profile = profile)
        result.failure?.let { failure ->
            val capability = failure.capability?.let { mapOf("capability" to it.name, "reason" to failure.message) }.orEmpty()
            return mapOf("ok" to false, "error" to "${failure.title}. ${failure.message}") + capability
        }
        awaitLoad()
        val openedTabs = result.openedTabIds.mapNotNull(appState::tab).map { tab ->
            mapOf(
                "tabId" to tab.id,
                "filename" to tab.filename,
                "entryCount" to tab.logData.size,
                "sourcePath" to tab.sourcePath,
                "logFormat" to tab.logFormat.name,
            ) + logFormatMetadata(tab)
        }
        return mapOf(
            "ok" to true,
            "outputPaths" to result.written.map { it.absolutePath },
            "tabs" to openedTabs,
        ) + memoryShortfallFields(shortfall) + if (result.unopened.isEmpty()) {
            emptyMap()
        } else {
            mapOf(
                "unopenedPaths" to result.unopened.map { it.absolutePath },
                "unopenedReason" to "Not opened because the parts would not all fit in free memory; " +
                    "open them with open_log_file once memory is free." +
                    (profileId?.let { " Reuse profileId '$it' to keep the same parser." } ?: ""),
            )
        }
    }

    // The memory shortfall behind [source]'s split prompt: the pending prompt's own when one holds
    // this source (it may cover a whole batch), else what opening the source alone would need now.
    private fun splitMemoryShortfall(source: SplitSource): MemoryShortfall? =
        appState.pendingSplitPrompt?.takeIf { prompt -> prompt.sources.any { it.id == source.id } }?.memoryShortfall
            ?: appState.memoryShortfallForSource(source)

    private fun memoryShortfallFields(shortfall: MemoryShortfall?): Map<String, Any?> =
        if (shortfall == null) {
            emptyMap()
        } else {
            mapOf("memoryShortfall" to mapOf("neededBytes" to shortfall.neededBytes, "freeBytes" to shortfall.freeBytes))
        }

    private fun splitPreviewRoute(path: String, entryPath: String?): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        val source = appState.splitSourceForPath(path, entryPath) ?: return mapOf("error" to "source not found: $path")
        return splitSourceToMap(source)
    }

    // Merge/split routes don't have one concrete tabId to scope to up front the way open_log_file
    // does — mergeTabsRoute only learns the new tab's id after mergeTabs() returns (it doesn't
    // register into AppState.activeLoads at all, just the plain pendingLoads counter), and
    // splitLogRoute's splitSourceAndOpen call is synchronous on this same thread with no async
    // load to await. Kept on the global flag rather than force-fitting a scoping mechanism these
    // callers can't cleanly supply a key for; see awaitLoad(tabId) below for the scoped version
    // used by routes that do have a concrete tabId.
    private fun awaitLoad() {
        val deadline = System.currentTimeMillis() + OPEN_FILE_TIMEOUT_MS
        while (appState.isLoading && System.currentTimeMillis() < deadline) Thread.sleep(OPEN_FILE_POLL_INTERVAL_MS)
    }

    // (ARCH-3) openFile/openZipEntries are async (launched on ioScope); block this request thread
    // until this SPECIFIC tab's load finishes, rather than polling the global isLoading flag above
    // — a concurrent unrelated load on another tab must not make this call wait on, or
    // mis-attribute completion to, a load it didn't trigger. If the target was already open (the
    // dedup fast path), isLoadInFlight is false immediately and this loop exits on the first check.
    private fun awaitLoad(tabId: String) {
        val deadline = System.currentTimeMillis() + OPEN_FILE_TIMEOUT_MS
        while (appState.isLoadInFlight(tabId) && System.currentTimeMillis() < deadline) Thread.sleep(OPEN_FILE_POLL_INTERVAL_MS)
    }

    private fun mergeTabsRoute(tabIds: List<String>, newTabName: String): Map<String, Any?> {
        if (tabIds.size < 2) return mapOf("error" to "need at least 2 tabIds to merge")
        val missing = tabIds.filter { appState.tab(it) == null }
        if (missing.isNotEmpty()) return mapOf("error" to "no such tab(s): ${missing.joinToString(", ")}")
        tabIds.forEach { id -> unsupportedCapability(id, LogCapability.MERGE, requireComplete = true)?.let { return it } }
        val beforeCount = appState.tabs.size
        val errorBefore = appState.openError
        appState.mergeTabs(tabIds, newTabName)
        awaitLoad()
        if (appState.tabs.size <= beforeCount) {
            return mapOf("error" to withOpenErrorDetail("merge did not produce a new tab", errorBefore))
        }
        val tab = appState.tabs.last()
        return mapOf(
            "tabId" to tab.id,
            "filename" to tab.filename,
            "entryCount" to tab.logData.size,
            "logFormat" to tab.logFormat.name,
        )
    }

    // Starting/stopping tailing is a synchronous state update (unlike open/merge, there's no
    // one-shot load to await isLoading for) — the actual line detection happens asynchronously
    // over time on FileTailer's own coroutine. Poll GET /tabs or /visible afterward to observe
    // growth.
    private fun startTailingRoute(tabId: String): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        unsupportedCapability(tabId, LogCapability.INCREMENTAL_TAIL)?.let { return it }
        appState.startTailing(tabId)
        return mapOf("tabId" to tabId, "tailing" to (appState.tab(tabId)?.tailing ?: tab.tailing))
    }

    private fun stopTailingRoute(tabId: String): Map<String, Any?> {
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        appState.stopTailing(tabId)
        return mapOf("tabId" to tabId, "tailing" to (appState.tab(tabId)?.tailing ?: false))
    }

    // Resolves a log line back to the source method(s) that could have emitted it. Two input
    // modes: tabId+lineId reads an already-open tab's row (like showSourceForLine); tag+message
    // lets a caller resolve an arbitrary line it only has text for (e.g. pasted from elsewhere).
    // The two "nothing configured yet" states are distinct errors (no folders vs. not indexed)
    // so a client — or a human reading the error — knows exactly which Settings action to take;
    // a resolve that ran but simply found nothing is NOT an error, it's `{ matches: [] }`, so a
    // client can tell "misconfigured" apart from "configured correctly, no match for this line."
    private fun resolveLogSourceRoute(a: Map<String, Any?>, loadedRowTab: LogTab? = null): Map<String, Any?> {
        if (loadedRowTab != null) unsupportedCapability(loadedRowTab.id, LogCapability.SOURCE_LOOKUP)?.let { return it }
        if (appState.settings.sourceFolders.isEmpty()) {
            return mapOf("error" to "no source folders configured — add one in Settings → Source code")
        }
        if (appState.sourceIndex == null) {
            return mapOf("error" to "source folders not indexed yet — run Reindex in Settings → Source code")
        }
        val limit = (a.anyInt("limit") ?: DEFAULT_RESOLVE_LIMIT).coerceIn(1, MAX_RESOLVE_LIMIT)
        val tabId = a.str("tabId")
        val lineId = a.anyInt("lineId")
        val message = a.str("message")
        val matches = when {
            tabId != null && lineId != null -> {
                if (loadedRowTab == null) return mapOf("error" to "tab $tabId could not be loaded")
                appState.resolveForLine(loadedRowTab.id, lineId, limit)
            }
            message != null -> appState.resolveLogSource(a.str("tag"), message, limit)
            else -> return mapOf("error" to "provide either tabId+lineId or message (+optional tag)")
        }
        return buildMap {
            put("matches", matches.map { sourceMatchToMap(it) })
            // These are additive navigation fields. They make a source-evidence card point at
            // the exact tab/row that produced this result instead of trusting model prose.
            if (tabId != null && lineId != null) {
                put("tabId", tabId)
                put("lineId", lineId)
            }
        }
    }

    @Suppress("ReturnCount") // The route has explicit, actionable validation responses for each invalid range.
    private fun getSourceFileRoute(filePath: String, startLine: Int, lineCount: Int): Map<String, Any?> {
        val snapshot = authorizedSourceSnapshot(filePath) ?: return sourceAccessError(filePath)
        if (startLine < 1) return mapOf("error" to "startLine must be at least 1")
        if (lineCount !in 1..MAX_SOURCE_LINE_COUNT) {
            return mapOf("error" to "lineCount must be between 1 and $MAX_SOURCE_LINE_COUNT")
        }
        if (snapshot.lineCount == 0) {
            if (startLine != 1) return mapOf("error" to "startLine is outside this empty source file")
            return mapOf(
                "filePath" to snapshot.canonicalPath, "revision" to snapshot.revision,
                "totalLines" to 0, "startLine" to 1, "endLine" to 0, "content" to "", "nextStartLine" to null,
            )
        }
        if (startLine > snapshot.lineCount) return mapOf("error" to "startLine is outside this source file")
        val lines = snapshot.text.split("\n", ignoreCase = false, limit = Int.MAX_VALUE)
        val endLine = minOf(snapshot.lineCount, startLine + lineCount - 1)
        return mapOf(
            "filePath" to snapshot.canonicalPath,
            "revision" to snapshot.revision,
            "totalLines" to snapshot.lineCount,
            "startLine" to startLine,
            "endLine" to endLine,
            "content" to lines.subList(startLine - 1, endLine).joinToString("\n"),
            "nextStartLine" to (endLine + 1).takeIf { it <= snapshot.lineCount },
        )
    }

    private fun listSourceDeclarationsRoute(filePath: String, parentId: String?): Map<String, Any?> {
        val snapshot = authorizedSourceSnapshot(filePath) ?: return sourceAccessError(filePath)
        val structure = SourceStructureParser.parse(snapshot.text, snapshot.isJavaFile)
        if (parentId != null && structure.declarations.none { it.id == parentId }) {
            return mapOf("error" to "unknown declaration id; call list_source_declarations again for this file")
        }
        return mapOf(
            "filePath" to snapshot.canonicalPath,
            "revision" to snapshot.revision,
            "parentId" to parentId,
            "declarations" to structure.directChildren(parentId).map(::sourceDeclarationSummary),
        )
    }

    private fun getSourceDeclarationsRoute(
        filePath: String,
        declarationIds: List<String>?,
        revision: String?,
    ): Map<String, Any?> {
        val snapshot = authorizedSourceSnapshot(filePath) ?: return sourceAccessError(filePath)
        if (declarationIds.isNullOrEmpty()) return mapOf("error" to "provide one or more declarationIds")
        if (revision != null && revision != snapshot.revision) {
            return mapOf("error" to "source file changed; call list_source_declarations again before reading declarations")
        }
        val byId = SourceStructureParser.parse(snapshot.text, snapshot.isJavaFile).declarations.associateBy { it.id }
        val missing = declarationIds.filter { it !in byId }
        if (missing.isNotEmpty()) {
            return mapOf("error" to "unknown declaration id; call list_source_declarations again for this file", "unknownIds" to missing)
        }
        return mapOf(
            "filePath" to snapshot.canonicalPath,
            "revision" to snapshot.revision,
            "declarations" to declarationIds.map { declaration ->
                sourceDeclarationSummary(byId.getValue(declaration)) + mapOf(
                    "code" to snapshot.text.substring(
                        byId.getValue(declaration).startOffset,
                        byId.getValue(declaration).endOffsetExclusive,
                    ),
                )
            },
        )
    }

    private fun authorizedSourceSnapshot(filePath: String): SourceFileSnapshot? =
        if (filePath.isBlank()) null else appState.readRegisteredSourceFile(filePath)

    private fun sourceAccessError(filePath: String): Map<String, String> = when {
        appState.settings.sourceFolders.isEmpty() ->
            mapOf("error" to "no source folders configured — add one in Settings → Source code")
        filePath.isBlank() -> mapOf("error" to "missing filePath")
        else -> mapOf("error" to "source file is missing, unsupported, or outside registered source folders")
    }

    private fun sourceDeclarationSummary(declaration: SourceDeclaration): Map<String, Any?> = mapOf(
        "id" to declaration.id,
        "parentId" to declaration.parentId,
        "kind" to declaration.kind,
        "name" to declaration.name,
        "signature" to declaration.signature,
        "startLine" to declaration.startLine,
        "endLine" to declaration.endLine,
        "hasChildren" to declaration.hasChildren,
    )

    private fun getProjectInfoRoute(maxContentChars: Int? = null): Map<String, Any?> {
        if (maxContentChars != null && maxContentChars <= 0) {
            return mapOf("error" to "maxContentChars must be positive when provided")
        }
        var remaining = maxContentChars
        var returnedContentChars = 0
        var truncated = false
        val infoEntries = appState.settings.sourceFolderInfo.entries.let { entries ->
            if (maxContentChars == null) entries else entries.sortedBy { it.key }
        }
        val folders = infoEntries.mapNotNull { (path, info) ->
            if (info.description.isBlank() && info.readmePath.isNullOrBlank()) return@mapNotNull null
            buildMap<String, Any?> {
                put("path", path)
                val description = capProjectInfoContent(info.description, remaining)
                put("description", description.content)
                returnedContentChars += description.content.length
                remaining = remaining?.minus(description.content.length)
                if (maxContentChars != null) {
                    put("descriptionTruncated", description.truncated)
                    truncated = truncated || description.truncated
                }
                put("readmePath", info.readmePath)
                if (info.readmePath != null) {
                    runCatching { File(info.readmePath).readText() }
                        .onSuccess { content ->
                            val readme = capProjectInfoContent(content, remaining)
                            put("readmeContent", readme.content)
                            returnedContentChars += readme.content.length
                            remaining = remaining?.minus(readme.content.length)
                            if (maxContentChars != null) {
                                put("readmeTruncated", readme.truncated)
                                truncated = truncated || readme.truncated
                            }
                        }
                        .onFailure { put("readmeError", it.message ?: "unreadable") }
                }
            }
        }
        return if (maxContentChars == null) {
            // Keep the no-argument response byte-for-byte compatible with the original contract.
            mapOf("folders" to folders)
        } else {
            mapOf(
                "folders" to folders,
                "maxContentChars" to maxContentChars,
                "returnedContentChars" to returnedContentChars,
                "contentTruncated" to truncated,
            )
        }
    }

    private data class CappedProjectInfoContent(val content: String, val truncated: Boolean)

    private fun capProjectInfoContent(content: String, remaining: Int?): CappedProjectInfoContent {
        if (remaining == null) return CappedProjectInfoContent(content, truncated = false)
        val bounded = content.take(remaining.coerceAtLeast(0))
        return CappedProjectInfoContent(bounded, truncated = bounded.length < content.length)
    }

    // ── New tool routes: highlighters / reindex / manual collapse / save preset ──

    // Replace a tab's highlighters wholesale (mirrors set_filter's replace-semantics for sequences).
    // Highlighters only tint matching text — they never hide/fold rows — so this is a view-only
    // mutation, classified AUTOMATIC alongside set_filter rather than confirmation-gated.
    private fun setHighlightersRoute(tabId: String, body: Map<String, Any?>): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        val newList: List<Highlighter> = when {
            body.bool("clearHighlighters") == true -> emptyList()
            body.containsKey("highlighters") ->
                parseHighlighters(body.mapList("highlighters") ?: emptyList())
                    .getOrElse { return mapOf("error" to (it.message ?: "invalid highlighters")) }
            else -> return mapOf("error" to "provide highlighters (a list) or clearHighlighters:true")
        }
        appState.upFlt(tabId) { f -> f.copy(highlighters = newList) }
        return mapOf(
            "ok" to true,
            "highlighters" to (appState.tab(tabId)?.filter?.highlighters ?: newList).map { highlighterToMap(it) },
        )
    }

    // Parse client-supplied highlighters. Colors are optional as hex ("#RRGGBB"/"#AARRGGBB"); a
    // missing color is assigned round-robin from HL_COLORS (the same palette the UI's add form
    // cycles), so a client never has to know the palette to get visually distinct highlighters.
    private fun parseHighlighters(raw: List<Map<String, Any?>>): Result<List<Highlighter>> = runCatching {
        raw.mapIndexed(::parseHighlighter)
    }

    private fun parseHighlighter(index: Int, fields: Map<String, Any?>): Highlighter {
        val pattern = fields.str("pattern")?.takeIf { it.isNotBlank() }
            ?: error("highlighters[$index]: missing or blank 'pattern'")
        val color = parseHighlighterColor(fields, "color", index)
            ?: HL_COLORS[index % HL_COLORS.size]
        val textColor = parseHighlighterColor(fields, "textColor", index)
        val target = parseHighlighterTarget(fields, index)
        val kloggStyle = if (fields.containsKey("kloggStyle")) {
            fields.anyBool("kloggStyle") ?: false
        } else {
            textColor != null
        }
        return Highlighter(
            id = fields.str("id")?.takeIf { it.isNotBlank() } ?: "${newId("hl")}_$index",
            pattern = pattern,
            regex = fields.anyBool("regex") ?: false,
            color = color,
            on = fields.anyBool("enabled") ?: true,
            wholeLine = fields.anyBool("wholeLine") ?: false,
            target = target,
            tag = fields.str("tag")?.takeIf { it.isNotBlank() },
            caseSensitive = fields.anyBool("caseSensitive") ?: false,
            textColor = textColor,
            kloggStyle = kloggStyle,
            backgroundEnabled = fields.anyBool("backgroundEnabled") ?: true,
            fontFamily = fields.str("fontFamily")?.takeIf { it.isNotBlank() },
            bold = fields.anyBool("bold"),
            italic = fields.anyBool("italic"),
            captureGroupsOnly = fields.anyBool("captureGroupsOnly") ?: false,
            colorVariance = fields.anyInt("colorVariance")?.coerceIn(0, 100) ?: 0,
        )
    }

    private fun parseHighlighterColor(fields: Map<String, Any?>, key: String, index: Int): Color? =
        fields.str(key)?.takeIf { it.isNotBlank() }?.let { raw ->
            parseHexColor(raw) ?: error(
                "highlighters[$index]: invalid hex $key '$raw' (expected #RRGGBB or #AARRGGBB)",
            )
        }

    private fun parseHighlighterTarget(fields: Map<String, Any?>, index: Int): HighlightTarget =
        fields.str("target")?.takeIf { it.isNotBlank() }?.let { name ->
            HighlightTarget.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: error("highlighters[$index]: invalid target '$name' (expected any, tag or message)")
        } ?: HighlightTarget.ANY

    // textColor is independent from provenance; old requests without kloggStyle retain the legacy
    // foreground-implies-klogg inference at parse time, while new requests can opt out explicitly.
    private fun highlighterToMap(h: Highlighter): Map<String, Any?> = buildMap {
        put("id", h.id)
        put("pattern", h.pattern)
        put("regex", h.regex)
        put("color", colorToHex(h.color))
        put("enabled", h.on)
        put("wholeLine", h.wholeLine)
        put("target", h.target.name.lowercase())
        put("tag", h.tag)
        put("caseSensitive", h.caseSensitive)
        put("kloggStyle", h.kloggStyle)
        put("backgroundEnabled", h.backgroundEnabled)
        put("fontFamily", h.fontFamily)
        put("bold", h.bold)
        put("italic", h.italic)
        put("captureGroupsOnly", h.captureGroupsOnly)
        put("colorVariance", h.colorVariance)
        h.textColor?.let { put("textColor", colorToHex(it)) }
    }

    // Kick off a (background) source-index rebuild. Non-destructive but I/O-heavy, so it is
    // classified CONFIRMATION_REQUIRED. reindexSources is async — this returns the folders it
    // started, and the caller polls resolve_log_source / get_project_info until the index lands.
    private fun reindexSourcesRoute(folder: String?): Map<String, Any?> {
        val folders = if (!folder.isNullOrBlank()) listOf(folder) else appState.settings.sourceFolders.toList()
        if (folders.isEmpty()) {
            return mapOf("error" to "no source folders configured — add one in Settings → Source code")
        }
        folders.forEach { appState.reindexSources(it) }
        return mapOf("started" to true, "folders" to folders)
    }

    private fun addManualCollapseRoute(tabId: String, startLineId: Int?, endLineId: Int?): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        if (startLineId == null || endLineId == null) return mapOf("error" to "provide startLineId and endLineId")
        return mapOf("ok" to appState.collapseRange(tabId, startLineId, endLineId))
    }

    private fun saveFilterPresetRoute(tabId: String, name: String): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        val clean = name.trim()
        if (clean.isBlank()) return mapOf("error" to "missing or blank name")
        // Pre-check duplicates and error out rather than invoking saveFilter's interactive
        // duplicate-name dialog path (which would pop a UI dialog and persist nothing here).
        if (appState.savedFilters.any { it.name.trim().equals(clean, ignoreCase = true) }) {
            return mapOf("error" to "preset name already exists: $clean")
        }
        appState.saveFilter(tabId, clean)
        val saved = appState.savedFilters.find { it.name.trim().equals(clean, ignoreCase = true) }
            ?: return mapOf("error" to "preset was not saved")
        return mapOf("ok" to true, "preset" to filterPresetToMap(saved))
    }

    // ── Similar past issues (com.indagium.cases) ─────────────────────────

    private fun searchSimilarCasesRoute(query: String, tags: List<String>, excludeSourcePath: String?, limit: Int?): Map<String, Any?> {
        if (query.isBlank()) return mapOf("error" to "missing or blank query")
        val results = caseSearch.search(
            query = query,
            tags = tags,
            excludeSourcePath = excludeSourcePath?.takeIf { it.isNotBlank() },
            limit = limit ?: DEFAULT_CASE_SEARCH_LIMIT,
        )
        return mapOf("matches" to results.map { caseSummaryToMap(it) })
    }

    /**
     * Builds a v3 sequence diagram (com.indagium.diagram3) from a log range and returns its
     * Mermaid/PlantUML source plus the generated lifelines/messages. Read-only by design: writing
     * it into the notes remains a separate, explicit `add_text_note` call, so a model can iterate on
     * the range without leaving half-finished diagrams in the user's analysis. Unlike the deleted
     * v1/v2 route this never does source-index enrichment (matching `Seq3Generator`'s own contract):
     * a message whose target lifeline could not be inferred is reported with `needsTarget = true`
     * rather than guessed or silently dropped.
     */
    private fun buildSequenceDiagramRoute(tabId: String, args: Map<String, Any?>): Map<String, Any?> {
        if (tabId.length > MAX_DIAGRAM_ID_CHARS) {
            return mapOf("error" to "tabId must be at most $MAX_DIAGRAM_ID_CHARS characters")
        }
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val inputError = validateSeq3DiagramInput(args)
        if (inputError != null) return mapOf("error" to inputError)

        val startId = args.int("startLineId")
        val endId = args.int("endLineId")
        val range = if (startId != null && endId != null) Seq3Range.Ids(startId, endId) else Seq3Range.VisibleView
        val dialect = if (args.str("dialect").equals("mermaid", ignoreCase = true)) Seq3Dialect.MERMAID else Seq3Dialect.PLANTUML
        val options = Seq3GenerateOptions(
            title = args.str("title") ?: "",
            sourceFile = File(tab.filename).name,
            maxLifelines = args.int("maxLifelines")?.coerceIn(1, MAX_DIAGRAM_LIFELINES_REQUEST)
                ?: Seq3GenerateOptions().maxLifelines,
            threadHandoffEnabled = args.bool("threadHandoffs") ?: true,
            correlationTokenEnabled = args.bool("correlationTokens") ?: true,
        )
        val document = generateSeq3(tab.logData, range, options)
        val scannedEntries = seq3ScannedEntryCount(tab, range)
        if (document.messages.isEmpty()) {
            return mapOf(
                "error" to "the selected range produced no arrows — widen the range (get_visible_lines can " +
                    "confirm what's in it)",
                "scannedEntries" to scannedEntries,
                "lifelineCount" to document.lifelines.size,
            )
        }
        return mapOf(
            "source" to document.toSource(dialect),
            "dialect" to dialect.name.lowercase(),
            "title" to document.title,
            "lifelines" to document.lifelines.map { lifeline ->
                mapOf("id" to lifeline.id, "name" to lifeline.name, "tagIds" to lifeline.tagIds.toList())
            },
            "messages" to document.messages.map { message ->
                mapOf(
                    "id" to message.id,
                    "fromLifelineId" to message.fromLifelineId,
                    "toLifelineId" to message.toLifelineId,
                    "needsTarget" to (message.toLifelineId == null),
                    "label" to message.labelTemplate,
                    "kind" to message.kind.name.lowercase(),
                    "occurrenceCount" to message.occurrences.size,
                    "evidenceEntryIds" to message.occurrences.map { it.entryId },
                )
            },
            "messageCount" to document.messages.size,
            "needsTargetCount" to document.messages.count { it.toLifelineId == null },
            "scannedEntries" to scannedEntries,
        )
    }

    private fun seq3ScannedEntryCount(tab: LogTab, range: Seq3Range): Int = when (range) {
        is Seq3Range.VisibleView -> tab.logData.size
        is Seq3Range.Ids -> tab.logData.count { it.id in minOf(range.from, range.to)..maxOf(range.from, range.to) }
        is Seq3Range.Time -> tab.logData.size
    }

    private fun validateSeq3DiagramInput(args: Map<String, Any?>): String? {
        val title = args["title"]
        if (title != null && (title !is String || title.length > MAX_DIAGRAM_TITLE_CHARS)) {
            return "title must be a string of at most $MAX_DIAGRAM_TITLE_CHARS characters"
        }
        val dialect = args.str("dialect")
        if (dialect != null && dialect.lowercase() !in setOf("mermaid", "plantuml")) {
            return "dialect must be \"mermaid\" or \"plantuml\""
        }
        return null
    }

    private fun getCaseRoute(id: String): Map<String, Any?> {
        if (id.isBlank()) return mapOf("error" to "missing id")
        val record = caseSearch.getCase(id) ?: return mapOf("error" to "no such case: $id")
        val text = CaseIndexer.readCaseText(record) ?: return mapOf("error" to "case note is no longer readable on disk: $id")
        return mapOf(
            "id" to record.id,
            "title" to record.title,
            "text" to text,
            "sourcePath" to record.sourcePath,
            "appVersion" to record.appVersion,
            "decisiveTags" to record.decisiveTags,
        )
    }

    // Writes onto the tab's existing Annotations via the same upAnn path every other annotation
    // mutation uses, so autosave and note re-export pick it up exactly like any other edit — this
    // does not itself write a note (add_text_note is what does that).
    private fun setCaseMetadataRoute(tabId: String, appVersion: String?, decisiveTags: List<String>?): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        if (appState.noteTab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        if (appVersion == null && decisiveTags == null) {
            return mapOf("error" to "provide appVersion and/or decisiveTags")
        }
        appState.upAnn(tabId) { t ->
            t.copy(
                annotations = t.annotations.copy(
                    appVersion = appVersion?.takeIf { it.isNotBlank() } ?: t.annotations.appVersion,
                    decisiveTags = decisiveTags ?: t.annotations.decisiveTags,
                ),
            )
        }
        val updated = appState.noteTab(tabId)?.annotations
        return mapOf(
            "ok" to true,
            "tabId" to tabId,
            "appVersion" to updated?.appVersion,
            "decisiveTags" to updated?.decisiveTags,
        )
    }

    private fun reindexCasesRoute(): Map<String, Any?> {
        caseSearch.reindexAll()
        return mapOf("ok" to true)
    }

    private fun caseSummaryToMap(summary: CaseSummary): Map<String, Any?> = mapOf(
        "id" to summary.id,
        "title" to summary.title,
        "description" to summary.descriptionSnippet,
        "matchedTags" to summary.matchedTags,
        "score" to summary.score,
        "appVersion" to summary.appVersion,
    )

    // Hex "#RRGGBB" / "#AARRGGBB" (leading # optional) → Compose Color; null when malformed.
    private fun parseHexColor(hex: String): Color? {
        val h = hex.removePrefix("#")
        val argb = when (h.length) {
            HEX_RGB_LEN -> OPAQUE_ALPHA_MASK or (h.toLongOrNull(HEX_RADIX) ?: return null)
            HEX_ARGB_LEN -> h.toLongOrNull(HEX_RADIX) ?: return null
            else -> return null
        }
        return Color(argb.toInt())
    }

    private fun colorToHex(c: Color): String = "#%02X%02X%02X%02X".format(
        c.alpha.toColorChannel(), c.red.toColorChannel(), c.green.toColorChannel(), c.blue.toColorChannel(),
    )

    private fun Float.toColorChannel(): Int = (this * COLOR_CHANNEL_MAX_F).roundToInt().coerceIn(0, COLOR_CHANNEL_MAX)

    private fun closeTab(tabId: String): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        appState.closeTab(tabId)
        return mapOf("ok" to true)
    }

    private fun getFilter(tabId: String): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        return filterToMap(tab.filter)
    }

    /**
     * Read the sequence detector's raw-log result without changing UI state.  Rendering's
     * computeItems() intentionally runs on filtered data; this route instead scans tab.logData so
     * an agent can reason about every occurrence before deciding whether to alter a filter.
     */
    private fun getSequenceSummary(
        tabId: String,
        sequenceId: String?,
        offset: Int,
        limit: Int,
    ): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val definitions = tab.filter.sequences.filter { it.enabled }.sortedBy { it.priority }
        val prior = sequenceSummaryCache
        val cacheHit = prior != null && prior.logData.get() === tab.logData && prior.definitions == definitions
        val analysis = if (cacheHit) {
            requireNotNull(prior)
        } else {
            SequenceSummaryCache(WeakReference(tab.logData), definitions, computeSequenceOccurrences(tab.logData, definitions)).also {
                sequenceSummaryCache = it
            }
        }
        val counts = analysis.occurrences.groupingBy { it.def.id }.eachCount()
        val summaries = definitions.map { def ->
            sequenceDefToMap(def) + mapOf("occurrenceCount" to (counts[def.id] ?: 0))
        }
        if (sequenceId.isNullOrBlank()) {
            return mapOf(
                "tabId" to tabId,
                "rawLineCount" to tab.logData.size,
                "cacheHit" to cacheHit,
                "sequences" to summaries,
            ) + pausedRowFields(tab)
        }
        val selected = definitions.firstOrNull { it.id == sequenceId }
            ?: return mapOf("error" to "no enabled sequence: $sequenceId")
        val occurrences = analysis.occurrences.filter { it.def.id == selected.id }
        val safeOffset = offset.coerceAtLeast(0).coerceAtMost(occurrences.size)
        val safeLimit = limit.coerceIn(1, MAX_SEQUENCE_OCCURRENCE_LIMIT)
        return mapOf(
            "tabId" to tabId,
            "rawLineCount" to tab.logData.size,
            "cacheHit" to cacheHit,
            "sequence" to (sequenceDefToMap(selected) + mapOf("occurrenceCount" to occurrences.size)),
            "totalCount" to occurrences.size,
            "offset" to safeOffset,
            "limit" to safeLimit,
            "occurrences" to occurrences.drop(safeOffset).take(safeLimit).map { occurrenceToMap(it, tab.logData) },
        ) + pausedRowFields(tab)
    }

    // This mirrors SeqComputer's start/end semantics, including its important fallback: a
    // missing end closes at the next start of *any* enabled definition, while a literal end is
    // accepted unless a later start of the same definition precedes it.  Keep the compact DTO
    // independent from SeqGroup because SeqGroup is shaped for folded rendering rather than an
    // agent-facing occurrence list with end reasons and arbitrary nesting depth.
    @Suppress("CyclomaticComplexMethod") // Mirrors SeqComputer's matching/end/nesting algorithm in one scan.
    private fun computeSequenceOccurrences(data: List<LogEntry>, definitions: List<SequenceDef>): List<SequenceOccurrence> {
        if (data.isEmpty() || definitions.isEmpty()) return emptyList()

        data class Candidate(val startIndex: Int, val definition: SequenceDef, var endExclusive: Int = 0, var parent: Int = -1)

        val regexContext = RegexEvaluationContext()

        fun matches(entry: LogEntry, text: String, regex: Boolean, tag: String?): Boolean =
            (tag == null || entry.tag == tag) && containsPattern("${entry.tag} ${entry.msg}", text, regex, regexContext = regexContext)

        val candidates = ArrayList<Candidate>()
        val endIndices = HashMap<String, MutableList<Int>>()
        val endingDefinitions = definitions.filter { !it.endMatchText.isNullOrBlank() }
        data.forEachIndexed { index, entry ->
            definitions.firstOrNull { matches(entry, it.matchText, it.isRegex, it.tag) }
                ?.let { candidates += Candidate(index, it) }
            endingDefinitions.forEach { def ->
                if (matches(entry, def.endMatchText!!, def.endIsRegex, def.endTag)) {
                    endIndices.getOrPut(def.id) { mutableListOf() } += index
                }
            }
        }
        if (candidates.isEmpty()) return emptyList()

        fun firstAfter(indices: List<Int>, index: Int): Int? {
            var low = 0
            var high = indices.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (indices[mid] <= index) low = mid + 1 else high = mid
            }
            return indices.getOrNull(low)
        }
        val nextSameDefinition = IntArray(candidates.size) { -1 }
        val nextIndexByDefinition = HashMap<String, Int>()
        for (index in candidates.indices.reversed()) {
            val candidate = candidates[index]
            nextSameDefinition[index] = nextIndexByDefinition[candidate.definition.id] ?: -1
            nextIndexByDefinition[candidate.definition.id] = candidate.startIndex
        }
        val endReasons = ArrayList<String>(candidates.size)
        candidates.forEachIndexed { index, candidate ->
            val fallback = candidates.getOrNull(index + 1)?.startIndex ?: data.size
            val literalEnd = candidate.definition.endMatchText?.takeIf { it.isNotBlank() }
                ?.let { firstAfter(endIndices[candidate.definition.id].orEmpty(), candidate.startIndex) }
                ?.takeIf { nextSameDefinition[index] < 0 || it < nextSameDefinition[index] }
            candidate.endExclusive = (literalEnd?.plus(1) ?: fallback)
            endReasons += when {
                literalEnd != null -> "end_match"
                fallback < data.size -> "next_sequence_start"
                else -> "end_of_log"
            }
        }
        // Same smallest-containing-parent rule as SeqComputer.assignParents.  A stack avoids
        // comparing occurrences that have already ended while preserving its crossing-range tie
        // behavior exactly.
        val stack = ArrayList<Int>()
        candidates.forEachIndexed { index, candidate ->
            while (stack.isNotEmpty() && candidates[stack.last()].endExclusive <= candidate.startIndex) stack.removeAt(stack.lastIndex)
            var shortestLength = Int.MAX_VALUE
            stack.forEach { parentIndex ->
                val parent = candidates[parentIndex]
                if (candidate.endExclusive <= parent.endExclusive) {
                    val length = parent.endExclusive - parent.startIndex
                    if (length < shortestLength) {
                        shortestLength = length
                        candidate.parent = parentIndex
                    }
                }
            }
            stack += index
        }

        fun depth(index: Int): Int {
            var result = 0
            var parent = candidates[index].parent
            while (parent >= 0) {
                result += 1
                parent = candidates[parent].parent
            }
            return result
        }
        return candidates.indices.map { index ->
            val candidate = candidates[index]
            SequenceOccurrence(candidate.definition, candidate.startIndex, candidate.endExclusive, depth(index), endReasons[index])
        }
    }

    private fun occurrenceToMap(occurrence: SequenceOccurrence, data: List<LogEntry>): Map<String, Any?> {
        val start = data[occurrence.startIndex]
        val end = data[(occurrence.endExclusive - 1).coerceAtLeast(occurrence.startIndex)]
        return mapOf(
            "gid" to "sg_${occurrence.def.id}_${start.id}",
            "sequenceId" to occurrence.def.id,
            "startRowNumber" to (occurrence.startIndex + 1),
            "endRowNumber" to occurrence.endExclusive,
            "startIndex" to occurrence.startIndex,
            "endExclusiveIndex" to occurrence.endExclusive,
            "startLineId" to start.id,
            "endLineId" to end.id,
            "startTs" to start.ts,
            "endTs" to end.ts,
            "lineCount" to (occurrence.endExclusive - occurrence.startIndex),
            "nestingDepth" to occurrence.depth,
            "endReason" to occurrence.endReason,
        )
    }

    private fun setFilter(tabId: String, body: Map<String, Any?>): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        requestedFilterCapabilityError(tabId, body)?.let { return it }
        val parsed = parseFilterUpdate(body)
            .getOrElse { return mapOf("error" to (it.message ?: "invalid filter update")) }

        appState.upFlt(tabId) { f -> applyFilterUpdate(f, body, parsed) }

        return buildMap {
            put("ok", true)
            put("filter", filterToMap(appState.tab(tabId)!!.filter))
            parsed.modeWarning?.let { put("warning", it) }
        }
    }

    private fun requestedFilterCapabilityError(tabId: String, body: Map<String, Any?>): Map<String, Any?>? {
        val messageRulesUseComponents = (body["messageRules"] as? List<*>)
            .orEmpty().filterIsInstance<Map<*, *>>()
            .any { (it["tag"] as? String).orEmpty().isNotBlank() || (it["packagePrefix"] as? String).orEmpty().isNotBlank() }
        val componentFilterRequested = messageRulesUseComponents || listOf("activeTags", "excludeTags", "pkgPrefixes", "excludePkgPrefixes")
            .any { key -> body.strList(key).orEmpty().isNotEmpty() }
        val requestedCapabilities = buildList {
            if ("levels" in body) add(LogCapability.SEVERITY_FILTER)
            if (componentFilterRequested) add(LogCapability.COMPONENT_FILTER)
            if (!body.str("pidTidFilter").isNullOrBlank()) add(LogCapability.PID_THREAD_FILTER)
        }
        return requestedCapabilities.firstNotNullOfOrNull { unsupportedCapability(tabId, it) }
    }

    // Bundles every value-constrained field set_filter validates up front, so a bad value is a
    // loud error rather than a silent no-op — and specifically so a malformed `levels` can never
    // collapse to an empty set (which would hide every row while reporting {ok:true}).
    private data class ParsedFilterUpdate(
        val levels: Set<LogLevel>?,
        val mode: FilterMode?,
        val modeWarning: String?,
        val messageRules: List<MessageRule>?,
        val sequences: List<SequenceDef>?,
    )

    @Suppress("CyclomaticComplexMethod") // Each branch validates one independent optional filter field.
    private fun parseFilterUpdate(body: Map<String, Any?>): Result<ParsedFilterUpdate> = runCatching {
        val levels: Set<LogLevel>? = if (body.containsKey("levels")) {
            val keys = body.strList("levels") ?: emptyList()
            val unknown = keys.filter { k -> LogLevel.entries.none { it.key.toString() == k } }
            if (unknown.isNotEmpty()) {
                error("unknown level key(s) $unknown; valid single-char keys: ${LEVEL_KEYS.joinToString(",")}")
            }
            keys.mapNotNull { k -> LogLevel.entries.find { it.key.toString() == k } }.toSet()
        } else {
            null
        }

        val explicitMode: FilterMode? = if (body.containsKey("mode")) {
            val m = body.str("mode")
            m?.let { runCatching { FilterMode.valueOf(it) }.getOrNull() }
                ?: error("unknown mode '$m'; valid: ${FilterMode.entries.joinToString(",") { it.name }}")
        } else {
            null
        }

        // TAGS and KEYWORD are mutually exclusive base filters (passesTagOrKeywordFilter only
        // evaluates kwText/kwRegex when mode == KEYWORD) — a client that sets a regex filter
        // without also switching mode gets a silent no-op. Mirror what the UI's own Tags/Regex
        // tabs already do (FilterPanel.kt: clicking a tab sets mode as a side effect) so a plain
        // set_filter call "just works" the way clicking the matching tab would. Only a
        // non-empty/meaningful value counts as a signal, so clearing a field (activeTags: [],
        // kwText: "") never forces an unwanted mode change. An explicit `mode` in the body always
        // wins outright and skips this inference entirely.
        var modeWarning: String? = null
        val inferredMode: FilterMode? = if (explicitMode == null) {
            val tagSignal = (body.strList("activeTags")?.isNotEmpty() == true) ||
                (body.strList("pkgPrefixes")?.isNotEmpty() == true)
            val keywordSignal = (body.str("kwText")?.isNotBlank() == true) || (body.bool("kwRegex") == true)
            when {
                tagSignal && keywordSignal -> {
                    modeWarning = "both tag and keyword filter values were supplied with no explicit mode; " +
                        "mode was left unchanged — pass mode explicitly (TAGS or KEYWORD) to disambiguate"
                    null
                }
                tagSignal -> FilterMode.TAGS
                keywordSignal -> FilterMode.KEYWORD
                else -> null
            }
        } else {
            null
        }

        val rules: List<MessageRule>? = if (body.containsKey("messageRules")) {
            parseMessageRules(body.mapList("messageRules") ?: emptyList()).getOrThrow()
        } else {
            null
        }

        val seqs: List<SequenceDef>? = if (body.containsKey("sequences")) {
            parseSequences(body.mapList("sequences") ?: emptyList()).getOrThrow()
        } else {
            null
        }

        ParsedFilterUpdate(levels, explicitMode ?: inferredMode, modeWarning, rules, seqs)
    }

    private fun applyFilterUpdate(f: Filter, body: Map<String, Any?>, parsed: ParsedFilterUpdate): Filter {
        var result = f
        parsed.levels?.let { result = result.copy(levels = it) }
        STRING_SET_FIELD_SETTERS.forEach { (key, setter) ->
            if (body.containsKey(key)) body.strList(key)?.let { result = result.setter(it.toSet()) }
        }
        STRING_FIELD_SETTERS.forEach { (key, setter) ->
            if (body.containsKey(key)) body.str(key)?.let { result = result.setter(it) }
        }
        BOOL_FIELD_SETTERS.forEach { (key, setter) ->
            if (body.containsKey(key)) body.bool(key)?.let { result = result.setter(it) }
        }
        parsed.mode?.let { result = result.copy(mode = it) }
        // messageRules / sequences: a supplied list replaces the current one wholesale; the
        // clear* booleans remove all of them. This is what lets a client detect (via get_filter)
        // and undo a stale rule/sequence that was silently hiding or folding rows.
        parsed.messageRules?.let { result = result.copy(messageRules = it) }
        if (body.bool("clearMessageRules") == true) result = result.copy(messageRules = emptyList())
        parsed.sequences?.let { result = result.copy(sequences = it) }
        if (body.bool("clearSequences") == true) result = result.copy(sequences = emptyList())
        return result
    }

    // Parse client-supplied message rules; throws (captured as a Result failure) with a
    // descriptive message when a required field is missing or an enum value is unrecognized.
    private fun parseMessageRules(raw: List<Map<String, Any?>>): Result<List<MessageRule>> = runCatching {
        raw.mapIndexed { idx, m ->
            val pattern = m.str("pattern")?.takeIf { it.isNotBlank() }
                ?: error("messageRules[$idx]: missing or blank 'pattern'")
            val target = when (val t = m.str("target")) {
                null -> RuleTarget.MESSAGE
                else -> runCatching { RuleTarget.valueOf(t) }.getOrElse {
                    error("messageRules[$idx]: unknown target '$t'; valid: ${RuleTarget.entries.joinToString(",") { it.name }}")
                }
            }
            MessageRule(
                id = m.str("id")?.takeIf { it.isNotBlank() } ?: "${newId("rule")}_$idx",
                include = m.bool("include") ?: true,
                pattern = pattern,
                regex = m.bool("regex") ?: false,
                tag = m.str("tag")?.takeIf { it.isNotBlank() },
                packagePrefix = m.str("packagePrefix")?.takeIf { it.isNotBlank() },
                enabled = m.bool("enabled") ?: true,
                target = target,
            )
        }
    }

    // Parse client-supplied sequences. Colors are assigned round-robin from SEQ_COLORS (the same
    // palette the UI uses) — clients don't supply colors over MCP. Priority defaults to list order.
    private fun parseSequences(raw: List<Map<String, Any?>>): Result<List<SequenceDef>> = runCatching {
        raw.mapIndexed { idx, m ->
            val matchText = m.str("matchText")?.takeIf { it.isNotBlank() }
                ?: error("sequences[$idx]: missing or blank 'matchText'")
            SequenceDef(
                id = m.str("id")?.takeIf { it.isNotBlank() } ?: "${newId("seq")}_$idx",
                matchText = matchText,
                isRegex = m.bool("isRegex") ?: false,
                priority = m.int("priority") ?: (idx + 1),
                color = SEQ_COLORS[idx % SEQ_COLORS.size],
                enabled = m.bool("enabled") ?: true,
                tag = m.str("tag")?.takeIf { it.isNotBlank() },
                endMatchText = m.str("endMatchText")?.takeIf { it.isNotBlank() },
                endIsRegex = m.bool("endIsRegex") ?: false,
                endTag = m.str("endTag")?.takeIf { it.isNotBlank() },
                // Thread-scoped ("async") sequences (Wave 2.1). Without this, any client that
                // reads a scoped sequence back via get_filter/sequenceDefToMap and later replays
                // it through set_filter (e.g. to add one more sequence, or edit an unrelated
                // field) silently rebuilds it unscoped — the def itself never told the client it
                // was scoped, and even a client that already knew the tid couldn't get it back in.
                scopeTid = m.int("scopeTid"),
            )
        }
    }

    // Appends one sequence to a tab's existing list, unlike set_filter's `sequences` field which
    // replaces the whole list wholesale — this is what "add a sequence" over MCP was missing.
    // Reuses parseSequences on a single-element list so field validation, id auto-assignment, and
    // required-field checking stay identical to set_filter's; only color and (unless the caller
    // explicitly supplied one) priority are then overridden from the tab's CURRENT sequence count,
    // so the appended sequence lands after existing ones with its own fresh palette slot instead of
    // parseSequences' single-item default of index 0.
    private fun addSequenceRoute(tabId: String, body: Map<String, Any?>): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("ok" to false, "error" to "missing tabId")
        val tab = appState.tab(tabId) ?: return mapOf("ok" to false, "error" to "no such tab: $tabId")
        val existing = tab.filter.sequences

        val base = parseSequences(listOf(body)).getOrElse {
            return mapOf("ok" to false, "error" to (it.message ?: "invalid sequence"))
        }.single()
        val newSeq = base.copy(
            color = SEQ_COLORS[existing.size % SEQ_COLORS.size],
            priority = if (body.containsKey("priority")) base.priority else existing.size + 1,
        )

        appState.upFlt(tabId) { f -> f.copy(sequences = f.sequences + newSeq) }

        return mapOf(
            "ok" to true,
            "sequence" to sequenceDefToMap(newSeq),
            "sequenceCount" to appState.tab(tabId)!!.filter.sequences.size,
        )
    }

    private fun getVisibleLines(tabId: String, limit: Int, offset: Int, fields: Set<String>?, compact: Boolean): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val rowContext = rowContext(tab)
        val items = computeItems(tab, true)
        return mapOf(
            "tabId" to tabId,
            "totalCount" to items.size,
            "items" to items.drop(offset).take(limit).map {
                projectItem(logItemToMap(it, rowContext), fields, compact)
            },
        ) + logFormatMetadata(tab, rowContext)
    }

    // Unfiltered context around a single line, read straight from the tab's parsed entries — so it
    // is unaffected by the active filter or any folding, and needs no filter-widen/restore dance.
    private fun getLineContext(tabId: String, lineId: Int, before: Int, after: Int, fields: Set<String>?, compact: Boolean): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val idx = tab.logData.indexOfEntryId(lineId)
        if (idx < 0) return mapOf("error" to "no such line id $lineId in tab $tabId")
        val from = (idx - before.coerceAtLeast(0)).coerceAtLeast(0)
        val to = (idx + after.coerceAtLeast(0)).coerceAtMost(tab.logData.lastIndex)
        val rowContext = rowContext(tab)
        return mapOf(
            "tabId" to tabId, "lineId" to lineId,
            "lines" to (from..to).map { rowMap(tab.logData[it], rowContext, fields, compact) },
        ) + logFormatMetadata(tab, rowContext)
    }

    // Distinct dotted tag-prefixes present in the full file, with counts — mirrors get_tags so a
    // client can discover valid values for pkgPrefixes / excludePkgPrefixes instead of guessing.
    private fun getPackages(tabId: String): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val counts = HashMap<String, Int>()
        tab.logData.forEach { e ->
            val dot = e.tag.lastIndexOf('.')
            if (dot > 0) {
                val prefix = e.tag.substring(0, dot)
                counts[prefix] = (counts[prefix] ?: 0) + 1
            }
        }
        val packages = counts.entries.sortedByDescending { it.value }
            .map { mapOf("prefix" to it.key, "count" to it.value) }
        return mapOf("packages" to packages)
    }

    private fun getSelection(tabId: String): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        return mapOf("tabId" to tabId, "selected" to tab.selected.sorted())
    }

    private fun setSelection(tabId: String, lineIds: List<Int>): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val validIds = lineIds.distinct().filter { it in tab.rmap }.sorted()
        appState.setSelectedRows(tabId, validIds)
        return mapOf("ok" to true, "tabId" to tabId, "selected" to validIds)
    }

    private fun toggleGroupRoute(tabId: String, gid: String): Map<String, Any?> {
        if (tabId.isBlank() || gid.isBlank()) return mapOf("error" to "missing tabId or gid")
        appState.toggleGroup(tabId, gid)
        return mapOf("ok" to true, "expanded" to (appState.tab(tabId)?.expanded?.contains(gid) ?: false))
    }

    private fun expandAllRoute(tabId: String): Map<String, Any?> {
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        appState.expandAll(tabId)
        return mapOf("ok" to true, "expanded" to (appState.tab(tabId)?.expanded?.toList()?.sorted() ?: emptyList<String>()))
    }

    private fun collapseAllRoute(tabId: String): Map<String, Any?> {
        if (appState.tab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        appState.collapseAll(tabId)
        return mapOf("ok" to true)
    }

    // addNoteBlock/addLogRefBlock return null both for a genuine failure and for the (far more
    // common in practice) deferred-add path: upAnn's overwrite-conflict gate (AppState.upAnn/
    // PendingNoteOverwrite) stashes a first-time-conflict mutation on pendingNoteOverwrite instead
    // of committing it, pending a human decision on the "Existing notes found" prompt — the add
    // isn't lost, it just isn't observable yet (see SeqDiagramCoordinator.confirm()'s comment for
    // the same distinction on the UI side). A bare "note was not created" is misleading in exactly
    // that case: an MCP caller reading it would reasonably retry or give up, when what's actually
    // needed is for the user to resolve the prompt this same call just raised. Message-level fix
    // only — the tool layer's control flow (route → null → generic error map) is unchanged.
    private fun noteNotCreatedMessage(tabId: String, kind: String): String {
        val pending = appState.pendingNoteOverwrite?.takeIf { it.tabId == tabId } ?: return "$kind was not created"
        return "$kind was not created: an \"Existing notes found\" prompt is open for this tab " +
            "(target: ${pending.targetName}) — a person needs to resolve it before more notes can be added."
    }

    private fun addTextNoteRoute(tabId: String, text: String, afterId: String?): Map<String, Any?> {
        if (appState.noteTab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        val id = appState.addNoteBlock(tabId, text, afterId) ?: return mapOf("error" to noteNotCreatedMessage(tabId, "note"))
        return mapOf("ok" to true, "tabId" to tabId, "blockId" to id)
    }

    private fun addLogNoteRoute(source: LogTab, lineIds: List<Int>, caption: String): Map<String, Any?> {
        val tabId = source.id
        val ids = lineIds.filter { it in source.rmap }
        val id = ids.takeIf { it.isNotEmpty() }?.let { appState.addCapturedLogRef(tabId, source, it, caption, null) }
            ?: return mapOf("error" to noteNotCreatedMessage(tabId, "log note"))
        return mapOf("ok" to true, "tabId" to tabId, "blockId" to id)
    }

    // The rows of [source] copied into the shared note [hostId], the way "Add to notes" does from a member tab: the block names the
    // source tab, its file label and its log section, and freezes the rows.
    private fun addSharedLogNoteRoute(hostId: String, source: LogTab, lineIds: List<Int>, caption: String): Map<String, Any?> {
        if (source.isCaptureLauncher) return mapOf("error" to "no such tab: ${source.id}")
        // As in the app, only a member tab writes into a shared note.
        if (source.id !in appState.sharedNoteHost(hostId)?.sharedNote?.memberTabIds.orEmpty()) {
            return mapOf("error" to "tab ${source.id} is not a member of shared note $hostId: add it with set_shared_note_members first")
        }
        val ids = lineIds.distinct().sorted().filter { it in source.rmap }
        if (ids.isEmpty()) return mapOf("error" to "none of lineIds exist in tab ${source.id}")
        val label = appState.displaySourceLabel(source.sourcePath, source.filename, appState.noteTab(hostId)?.filename)
        val id = appState.addCapturedLogRef(hostId, source, ids, caption, label)
            ?: return mapOf("error" to noteNotCreatedMessage(hostId, "log note"))
        return mapOf("ok" to true, "tabId" to hostId, "blockId" to id, "sourceTabId" to source.id)
    }

    // The only writer of AnnBlock.Image outside the video panel's own "Add frame to notes" button.
    // Exactly one source must be supplied — silently preferring one over another would make a
    // caller that passed two think the wrong one had been used. The videoMs form deliberately goes
    // through addVideoFrameNote (not addImageBlock) so the block carries a real VideoFrameReference
    // and stays clickable-to-seek, exactly like a frame captured from the UI; rotation is baked in
    // the same way too, so an API capture is oriented the way the user sees the player.
    private fun addImageNoteRoute(
        tabId: String,
        imageBase64: String?,
        imagePath: String?,
        videoMs: Long?,
        caption: String,
        afterId: String?,
    ): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val sources = listOfNotNull(
            imageBase64?.takeIf { it.isNotBlank() }?.let { "imageBase64" },
            imagePath?.takeIf { it.isNotBlank() }?.let { "imagePath" },
            videoMs?.let { "videoMs" },
        )
        if (sources.size != 1) {
            return mapOf("error" to "provide exactly one of imageBase64, imagePath, videoMs (got: ${sources.size})")
        }

        if (videoMs != null) {
            val attachment = tab.attachedVideo ?: return mapOf("error" to "no video attached to tab: $tabId")
            if (!appState.isVideoPositionValid(tab, videoMs)) {
                return mapOf("error" to "video position is outside the attached video's known range")
            }
            val frame = appState.videoController(tabId)?.grabFrameAt(videoMs)
                ?: return mapOf("error" to "could not extract frame at ${videoMs}ms")
            val oriented = rotatedFramePng(frame, appState.videoRotationDegrees(tabId))
                ?: return mapOf("error" to "could not apply the video's rotation to the captured frame")
            val id = appState.addVideoFrameNote(
                tabId = tabId,
                sourceBytes = oriented,
                source = attachment.source,
                sourceLabel = attachment.sourceLabel,
                positionMs = videoMs,
                afterId = afterId,
                caption = caption,
            ) ?: return mapOf("error" to "image note was not created")
            return mapOf("ok" to true, "tabId" to tabId, "blockId" to id, "videoMs" to videoMs)
        }

        val bytes = if (imagePath != null && imagePath.isNotBlank()) {
            if (invalidPath(imagePath)) return mapOf("error" to "invalid path: $imagePath")
            // imageBytesFromFile bounds the source size and verifies it actually decodes, so an
            // archive or a raw multi-hundred-MB capture can't be pulled into the heap by mistake.
            imageBytesFromFile(File(imagePath))
                ?: return mapOf("error" to "not a readable image file (or too large): $imagePath")
        } else {
            runCatching { Base64.getDecoder().decode(imageBase64) }.getOrNull()
                ?: return mapOf("error" to "imageBase64 is not valid base64")
        }
        val id = appState.addImageBlock(tabId, bytes, provenance = "added via API", afterId = afterId, caption = caption)
            ?: return mapOf("error" to "image note was not created (bytes did not decode as an image)")
        return mapOf("ok" to true, "tabId" to tabId, "blockId" to id)
    }

    // WP14: update_note_block's own catalogue description ("Update a text note's text or a log
    // note's caption" — ControlServer.kt) never promised diagram notes. A v3 diagram note's text is
    // a JSON header carrying the whole Seq3Document plus a hashed fence (diagram3/Seq3Codec.kt's own
    // header); blind-replacing that with arbitrary text destroys the model, not just the picture —
    // exactly the class of hand edit AnnotationPanel.kt's own drift-warning comment already names
    // this tool as a vector for. Rejecting is chosen over the "warning" alternative deliberately: a
    // warning field still lets the destructive write land, which is useless once the header is
    // already gone — only refusing (with an explicit `force` escape hatch for a caller that really
    // means it) actually stops the loss. The check is on the CURRENT block's text, not the incoming
    // one: a diagram note replaced by ANOTHER diagram note (e.g. a scripted round-trip through
    // toSource/encodeSeq3Note) is unaffected, and so is every ordinary text/log note — only the
    // "structured diagram note -> non-diagram text" transition trips the guard.
    private fun updateAnnotationRoute(tabId: String, blockId: String, text: String, force: Boolean): Map<String, Any?> {
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val existing = tab.annotations.blocks.firstOrNull { it.id == blockId } as? AnnBlock.Note
        val existingIsDiagram = existing != null && parseSeq3Note(existing.text) != null
        val incomingIsDiagram = parseSeq3Note(text) != null
        if (existingIsDiagram && !incomingIsDiagram && !force) {
            return mapOf(
                "error" to "refused: block $blockId is a diagram note (indagium:diagram3); update_note_block's " +
                    "contract is plain text/log notes only. Pass force=true to overwrite it with non-diagram " +
                    "text anyway — this destroys the diagram's model, not just its picture.",
            )
        }
        appState.updateBlock(tabId, blockId, text)
        return mapOf("ok" to true, "tabId" to tabId, "blockId" to blockId)
    }

    /** Updates only the user-visible caption of a LogRef, Image, or structured Seq3 diagram Note.
     *  Ordinary text notes intentionally have no caption field: callers must use
     *  update_note_block, whose full-replacement semantics are explicit in the catalogue. */
    @Suppress("ReturnCount")
    private fun updateNoteCaptionRoute(tabId: String, blockId: String, caption: String?): Map<String, Any?> {
        if (tabId.isBlank()) return mapOf("error" to "missing tabId")
        if (blockId.isBlank()) return mapOf("error" to "missing blockId")
        if (caption == null) return mapOf("error" to "missing caption (provide a string; blank is allowed)")
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val block = tab.annotations.blocks.firstOrNull { it.id == blockId }
            ?: return mapOf("error" to "no such annotation block: $blockId")
        return when (block) {
            is AnnBlock.LogRef -> {
                appState.updateBlock(tabId, blockId, caption)
                mapOf("ok" to true, "tabId" to tabId, "blockId" to blockId, "type" to "log", "caption" to caption)
            }
            is AnnBlock.Image -> {
                appState.updateBlock(tabId, blockId, caption)
                mapOf("ok" to true, "tabId" to tabId, "blockId" to blockId, "type" to "image", "caption" to caption)
            }
            is AnnBlock.Note -> {
                val parsed = parseSeq3Note(block.text)
                    ?: return mapOf(
                        "error" to "block $blockId is an ordinary text note (or a malformed/unsupported diagram); " +
                            "update_note_caption supports LogRef, Image, and structured indagium:diagram3 Notes. " +
                            "Use update_note_block for ordinary note Markdown, which replaces the full text.",
                    )
                val updated = updateSeq3NoteCaption(block.text, caption)
                    ?: return mapOf("error" to "block $blockId contains an unsupported or malformed diagram note")
                appState.updateBlock(tabId, blockId, updated)
                mapOf(
                    "ok" to true, "tabId" to tabId, "blockId" to blockId,
                    "type" to "diagram", "caption" to caption,
                    "dialect" to parsed.dialect.name.lowercase(),
                )
            }
        }
    }

    private fun moveAnnotationRoute(tabId: String, blockId: String, delta: Int): Map<String, Any?> {
        if (appState.noteTab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        appState.moveBlock(tabId, blockId, delta)
        return mapOf("ok" to true, "tabId" to tabId, "blockId" to blockId)
    }

    private fun deleteAnnotationRoute(tabId: String, blockId: String): Map<String, Any?> {
        if (appState.noteTab(tabId) == null) return mapOf("error" to "no such tab: $tabId")
        appState.removeBlock(tabId, blockId)
        return mapOf("ok" to true)
    }

    private fun clearAllNotesRoute(tabId: String): Map<String, Any?> {
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val removedBlockCount = tab.annotations.blocks.size
        val clearedPrefix = tab.annotations.prefix.isNotEmpty()
        val clearedSuffix = tab.annotations.suffix.isNotEmpty()
        appState.seq3Sessions.removeNoteAttachments(tabId) {
            var clearedBlockIds = emptyList<String>()
            appState.upAnn(tabId) { current ->
                clearedBlockIds = current.annotations.blocks.map { it.id }
                current.copy(annotations = current.annotations.copy(blocks = emptyList(), prefix = "", suffix = ""))
            }
            clearedBlockIds
        }
        return mapOf(
            "ok" to true,
            "tabId" to tabId,
            "removedBlockCount" to removedBlockCount,
            "clearedPrefix" to clearedPrefix,
            "clearedSuffix" to clearedSuffix,
        )
    }

    private fun saveAnnotationsRoute(tabId: String, path: String): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        val ok = appState.saveAnnotationsTo(tabId, File(path))
        return if (ok) mapOf("ok" to true, "path" to path) else mapOf("error" to "annotations were not saved")
    }

    private fun loadAnnotationsRoute(tabId: String, path: String): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        val ok = appState.loadAnnotationsFrom(tabId, File(path))
        return if (ok) mapOf("ok" to true, "path" to path) else mapOf("error" to "annotations were not loaded")
    }

    private fun exportAnalysisRoute(tabId: String, path: String): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        val ok = appState.exportAnalysisTo(tabId, File(path))
        return if (ok) mapOf("ok" to true, "path" to path) else mapOf("error" to "analysis was not exported")
    }

    private fun exportFilteredRoute(tabId: String, path: String, format: String): Map<String, Any?> {
        if (invalidPath(path)) return mapOf("error" to "invalid or missing path")
        val csv = format.equals("csv", ignoreCase = true)
        val ok = appState.exportFilteredTo(tabId, File(path), csv)
        return if (ok) mapOf("ok" to true, "path" to path, "format" to if (csv) "csv" else "txt")
        else mapOf("error" to "filtered log was not exported")
    }

    private fun listFilterPresets(): Map<String, Any?> =
        mapOf("presets" to appState.savedFilters.map { filterPresetToMap(it) })

    private fun applyFilterPresetRoute(tabId: String, presetId: String): Map<String, Any?> {
        if (tabId.isBlank() || presetId.isBlank()) return mapOf("error" to "missing tabId or presetId")
        return if (appState.loadFilterById(tabId, presetId)) mapOf("ok" to true)
        else mapOf("error" to "no such tab or preset")
    }

    private fun getTags(tabId: String): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        return mapOf("tags" to tab.logData.map { it.tag }.distinct().sorted())
    }

    private fun getIssueDescription(tabId: String): Map<String, Any?> {
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        return mapOf("issueDescription" to tab.annotations.issueDescription)
    }

    private fun getAnnotationSections(tabId: String): Map<String, Any?> {
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        return mapOf("tabId" to tabId, "prefix" to tab.annotations.prefix, "suffix" to tab.annotations.suffix)
    }

    /**
     * Deliberately excludes image bytes and issueDescription. The former can be huge and the
     * latter is a private working note, while these fields are enough to target every block for
     * update/move/delete without guessing an id.
     */
    private fun getAnnotationBlocks(tabId: String): Map<String, Any?> {
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        return mapOf("tabId" to tabId, "blocks" to tab.annotations.blocks.map(::annotationBlockToMap))
    }

    private fun appendAnnotationSection(tabId: String, section: String, text: String?): Map<String, Any?> {
        val tab = appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        if (text.isNullOrBlank()) return mapOf("error" to "missing or blank annotation text")
        when (section) {
            "prefix" -> appState.appendPrefix(tabId, text)
            "suffix" -> appState.appendSuffix(tabId, text)
            else -> return mapOf("error" to "unknown annotation section '$section'; valid: prefix,suffix")
        }
        val content = when (section) {
            "prefix" -> appState.noteTab(tabId)?.annotations?.prefix
            else -> appState.noteTab(tabId)?.annotations?.suffix
        } ?: tab.annotations.let { if (section == "prefix") it.prefix else it.suffix }
        return mapOf("ok" to true, "tabId" to tabId, "section" to section, "content" to content)
    }

    private fun setAnnotationSection(tabId: String, section: String, text: String?): Map<String, Any?> {
        appState.noteTab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        // Unlike append, blank is a valid input here — it's the clear path, not an error.
        val resolved = if (text.isNullOrBlank()) "" else text
        when (section) {
            "prefix" -> appState.setPrefix(tabId, resolved)
            "suffix" -> appState.setSuffix(tabId, resolved)
            else -> return mapOf("error" to "unknown annotation section '$section'; valid: prefix,suffix")
        }
        val content = when (section) {
            "prefix" -> appState.noteTab(tabId)?.annotations?.prefix
            else -> appState.noteTab(tabId)?.annotations?.suffix
        }
        return mapOf("ok" to true, "tabId" to tabId, "section" to section, "content" to content)
    }

    // Detected on the whole (unfiltered) file, matching CrashPanel's own "complete inventory"
    // behavior — see ui/CrashPanel.kt. Reads the cached tab.analysis.crashSites instead of
    // recomputing on every call (P-02) — analysis costs as much as the parse itself on
    // multi-GB files, and repeated polling reads (a client waiting for analysis to land) must
    // not pay that cost again on each request. While still pending, `pending: true` lets a
    // client distinguish "still analyzing" from "analyzed, found nothing." During a live tail the
    // analysis covers a prefix (LogAnalysis.analyzedThroughId): its sites are returned, with
    // `partial: true` and `analyzedThroughId` saying that rows after that id are not analysed yet.
    private fun getCrashSites(tabId: String): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        unsupportedCapability(tabId, LogCapability.ANDROID_ISSUES)?.let { return it }
        val analysis = tab.analysis
        if (analysis.pending) return mapOf("tabId" to tabId, "sites" to emptyList<Map<String, Any?>>(), "pending" to true)
        val sites = analysis.crashSites.map { crashSiteToMap(it) }
        return if (analysis.isStaleFor(tab.logData.lastOrNull()?.id)) {
            mapOf("tabId" to tabId, "sites" to sites, "partial" to true, "analyzedThroughId" to analysis.analyzedThroughId)
        } else {
            mapOf("tabId" to tabId, "sites" to sites)
        }
    }

    // Returns a real inline image (see ControlServer.toCallToolResult's imageBase64 special-case),
    // for a log line (via the tab's single anchor) or an explicit video position. videoMs, when
    // supplied, always wins over lineId — mirrors resolve_log_source's "explicit input wins" shape,
    // here with one field rather than a two-mode switch since either alone is enough to resolve a
    // target position.
    private fun getVideoFrameRoute(tabId: String, lineId: Int?, videoMs: Long?): Map<String, Any?> {
        val tab = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        unsupportedCapability(tabId, LogCapability.VIDEO_LINKING)?.let { return it }
        if (tab.attachedVideo == null) return mapOf("error" to "no video attached to tab: $tabId")
        val targetMs = when {
            videoMs != null -> videoMs
            lineId != null -> appState.logIdToVideoMs(tab, lineId)
                ?: return mapOf(
                    "error" to "no anchor set (link a log row to a video position first), " +
                        "or line has no parseable timestamp",
                )
            else -> return mapOf("error" to "provide lineId or videoMs")
        }
        if (!appState.isVideoPositionValid(tab, targetMs)) {
            return mapOf("error" to "video position is outside the attached video's known range")
        }
        val bytes = appState.videoController(tabId)?.grabFrameAt(targetMs)
            ?: return mapOf("error" to "could not extract frame at ${targetMs}ms")
        return mapOf(
            "imageBase64" to Base64.getEncoder().encodeToString(bytes),
            "mimeType" to "image/png",
            "videoMs" to targetMs,
        )
    }

    // No tab-existence/anchor check here beyond what AppState.followDiagnostics already does
    // internally (it degrades to status NO_ANCHOR rather than throwing) — unlike get_video_frame,
    // there is nothing more actionable to say for a missing tab/anchor than the dump's own fields
    // already report (hasAnchor: false, status: NO_ANCHOR), so this stays a thin pass-through.
    private fun getFollowDiagnosticsRoute(tabId: String, videoMs: Long): Map<String, Any?> =
        followDiagnosticsToMap(appState.followDiagnostics(tabId, videoMs))

    // ── Log composition (Stage 3 automation tool) ──────────────────────
    //
    // Exposes utils/MessageTemplates.kt's histogram — the distinct masked message "shapes" in a
    // tab's CURRENT FILTERED VIEW, ranked by count — as a read-only tool. This is deliberately
    // NOT a thin wrapper around AppState.requestMessageComposition: that call is fire-and-forget
    // on ioScope, and the only way for a synchronous handler to observe its result would be to
    // poll AppState.tab(tabId).messageComposition in a Thread.sleep loop — exactly the awaitLoad
    // anti-pattern SAAD's R4 already flags as a known risk (a Ktor request thread blocked by
    // polling instead of doing anything). Computing the histogram directly on this thread instead
    // is no faster, but it is honest about the cost and matches the shape getSequenceSummary
    // already uses for its own full-log scan: real work on the calling thread, not a poll loop.
    //
    // A cached MessageCompositionState.Computed is reused when it already matches the tab's
    // current view (see Filter.viewDefiningKey) — free in the common case where the filter panel
    // is open or a previous call already primed it. Otherwise this scans synchronously and writes
    // the result back into the same AppState.messageComposition slot the UI reads, so the two
    // never disagree and a later call (from this tool or the panel) finds it cached. This also
    // answers the "nothing computed yet" question directly rather than reporting an empty/pending
    // result a model could mistake for "no repeated messages" (see MessageCompositionState's own
    // doc on that exact trap) — the first call for a view simply pays the scan cost and returns
    // real data.
    private fun getLogComposition(
        tabId: String,
        granularityParam: String?,
        orderParam: String?,
        tag: String?,
        search: String?,
        offset: Int,
        limit: Int,
    ): Map<String, Any?> {
        val t = appState.tab(tabId) ?: return mapOf("error" to "no such tab: $tabId")
        val granularity = parseTemplateGranularity(granularityParam)
            ?: return mapOf("error" to "unknown granularity '$granularityParam'; valid: loose,normal,strict")
        val order = parseCompositionOrder(orderParam)
            ?: return mapOf("error" to "unknown order '$orderParam'; valid: frequent,rare")
        val (histogram, cacheHit) = resolveMessageComposition(t)
        return buildLogCompositionResponse(t.id, histogram, cacheHit, granularity, order, tag, search, offset, limit)
    }

    private fun parseTemplateGranularity(raw: String?): TemplateGranularity? = when (raw?.trim()?.lowercase()) {
        null, "" -> TemplateGranularity.NORMAL
        "loose" -> TemplateGranularity.LOOSE
        "normal" -> TemplateGranularity.NORMAL
        "strict" -> TemplateGranularity.STRICT
        else -> null
    }

    private fun parseCompositionOrder(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        null, "" -> "frequent"
        "frequent", "rare" -> raw.trim().lowercase()
        else -> null
    }

    // Reuses tab.messageComposition only when both the view filter and its row/analysis revision
    // match. A row append or completed stack-trace analysis changes that revision even when the
    // filter is unchanged. On a miss, scan synchronously and publish only if both inputs still
    // match; if they changed during the scan, retry against the new snapshot instead of caching a
    // stale histogram.
    private fun resolveMessageComposition(t: LogTab): Pair<MessageTemplateHistogram, Boolean> {
        var snapshot = synchronized(appState.stateLock) {
            appState.tab(t.id) ?: error(TAB_CLOSED_DURING_COMPOSITION_SCAN)
        }
        repeat(3) {
            val wanted = snapshot.filter.viewDefiningKey()
            val revision = snapshot.messageCompositionRevision
            val current = synchronized(appState.stateLock) {
                appState.tab(snapshot.id) ?: error(TAB_CLOSED_DURING_COMPOSITION_SCAN)
            }
            if (current.messageCompositionRevision != revision || current.filter.viewDefiningKey() != wanted) {
                snapshot = current
                return@repeat
            }
            snapshot = current
            val cached = snapshot.messageComposition as? MessageCompositionState.Computed
            if (cached != null && cached.forFilter == wanted && cached.forRevision == revision) {
                return cached.histogram to true
            }
            val histogram = computeMessageTemplates(visibleEntries(snapshot), snapshot.analysis.stackTraceGroups)
            var published = false
            appState.upTab(snapshot.id) { fresh ->
                if (fresh.filter.viewDefiningKey() == wanted && fresh.messageCompositionRevision == revision) {
                    published = true
                    fresh.copy(messageComposition = MessageCompositionState.Computed(histogram, wanted, revision))
                } else {
                    fresh
                }
            }
            if (published) return histogram to false
            snapshot = synchronized(appState.stateLock) {
                appState.tab(snapshot.id) ?: error(TAB_CLOSED_DURING_COMPOSITION_SCAN)
            }
        }
        error("Log rows changed during the composition scan; retry the request")
    }

    private fun buildLogCompositionResponse(
        tabId: String,
        histogram: MessageTemplateHistogram,
        cacheHit: Boolean,
        granularity: TemplateGranularity,
        order: String,
        tag: String?,
        search: String?,
        offset: Int,
        limit: Int,
    ): Map<String, Any?> {
        val folded = foldTemplates(histogram, granularity)
        val cleanTag = tag?.trim()?.takeIf { it.isNotBlank() }
        val needle = search?.trim().orEmpty()
        var matches = folded
        if (cleanTag != null) matches = matches.filter { it.tag == cleanTag }
        if (needle.isNotEmpty()) matches = matches.filter { it.tag.contains(needle, true) || it.template.contains(needle, true) }
        val ordered = if (order == "rare") matches.sortedBy { it.count } else matches
        val safeOffset = offset.coerceAtLeast(0).coerceAtMost(ordered.size)
        val safeLimit = limit.coerceIn(1, MAX_LOG_COMPOSITION_LIMIT)
        return mapOf(
            "tabId" to tabId,
            "granularity" to granularity.name.lowercase(),
            "order" to order,
            "tag" to cleanTag,
            "search" to needle.ifEmpty { null },
            "offset" to safeOffset,
            "limit" to safeLimit,
            "totalCount" to ordered.size,
            "shapeCount" to folded.size,
            "cacheHit" to cacheHit,
            "overflowed" to histogram.overflowed,
            "totalEntries" to histogram.totalEntries,
            "countedEntries" to histogram.countedEntries,
            "templates" to ordered.drop(safeOffset).take(safeLimit).map { messageTemplateToMap(it) },
        )
    }

    private fun messageTemplateToMap(t: MessageTemplate): Map<String, Any?> = mapOf(
        "tag" to t.tag,
        "template" to t.template,
        "count" to t.count,
        "firstLineId" to t.firstEntryId,
    )

    // ── DTO helpers ───────────────────────────────────────────────────

    private fun annotationBlockToMap(block: AnnBlock): Map<String, Any?> = when (block) {
        is AnnBlock.Note -> mapOf("id" to block.id, "type" to "text", "text" to block.text)
        is AnnBlock.LogRef -> mapOf(
            "id" to block.id,
            "type" to "log",
            "lineIds" to block.logIds,
            "caption" to block.caption,
            "sourceTabId" to block.sourceTabId,
            "sourceFilename" to block.sourceFilename,
            "sourceSectionId" to block.sourceSectionId,
        ) + block.recordFields.let { fields ->
            // Only a reference made from chosen fields of a JSON record has them; other blocks report exactly what they did.
            if (fields == null) emptyMap() else mapOf("recordFields" to fields.map { mapOf("path" to it.path, "json" to it.json) })
        } + (if (block.showsRecordDetails) emptyMap() else mapOf("recordDetails" to false)) +
            if (block.presentation?.options?.sourceLine == true) mapOf("sourceLine" to true) else emptyMap()
        is AnnBlock.Image -> mapOf(
            "id" to block.id,
            "type" to "image",
            "caption" to block.caption,
            "format" to block.format,
            "byteCount" to block.bytes.size,
            "provenance" to block.provenance,
            "video" to block.videoFrame?.let { frame ->
                mapOf(
                    "sourceLabel" to frame.sourceLabel,
                    "positionMs" to frame.positionMs,
                    "displayProvenance" to frame.provenanceLabel,
                )
            },
        )
    }

    private fun filterToMap(f: Filter): Map<String, Any?> = mapOf(
        "levels" to f.levels.map { it.key.toString() },
        "activeTags" to f.activeTags.toList(),
        "excludeTags" to f.excludeTags.toList(),
        "pkgPrefixes" to f.pkgPrefixes.toList(),
        "excludePkgPrefixes" to f.excludePkgPrefixes.toList(),
        "kwText" to f.kwText,
        "kwRegex" to f.kwRegex,
        "excludeKw" to f.excludeKw,
        "excludeKwRegex" to f.excludeKwRegex,
        "kwInTag" to f.kwInTag,
        "kwInTagRegex" to f.kwInTagRegex,
        "pidTidFilter" to f.pidTidFilter,
        "seqOn" to f.seqOn,
        "mode" to f.mode.name,
        // messageRules and sequences also hide/fold rows; exposing them here is what lets a client
        // detect a "looks filtered but tags/levels are empty" state it would otherwise miss.
        "messageRules" to f.messageRules.map { messageRuleToMap(it) },
        "sequences" to f.sequences.map { sequenceDefToMap(it) },
    )

    private fun messageRuleToMap(r: MessageRule): Map<String, Any?> = mapOf(
        "id" to r.id, "include" to r.include, "pattern" to r.pattern, "regex" to r.regex,
        "tag" to r.tag, "packagePrefix" to r.packagePrefix, "enabled" to r.enabled,
        "target" to r.target.name,
    )

    private fun sequenceDefToMap(s: SequenceDef): Map<String, Any?> = mapOf(
        "id" to s.id, "enabled" to s.enabled, "priority" to s.priority,
        "tag" to s.tag, "matchText" to s.matchText, "isRegex" to s.isRegex,
        "endTag" to s.endTag, "endMatchText" to s.endMatchText, "endIsRegex" to s.endIsRegex,
        // Thread-scoped ("async") sequences (Wave 2.1). Without this, a client reading the filter
        // back via get_filter has no way to tell a scoped sequence apart from an ordinary one —
        // see parseSequences' matching scopeTid field for the write side of this same round trip.
        "scopeTid" to s.scopeTid,
    )

    // Deliberately no `else` branch, so adding a new LogItem variant is a compile error here,
    // not a silently-missing DTO field.
    private fun logItemToMap(item: LogItem, context: LogFormatRowContext): Map<String, Any?> = when (item) {
        is LogItem.Row -> mapOf(
            "type" to "Row", "id" to item.entry.id, "ts" to item.entry.ts,
            "level" to item.entry.displaySeverityText, "tag" to item.entry.tag,
            "msg" to item.entry.msg, "pid" to item.entry.pid, "tid" to item.entry.tid,
            "indent" to item.indent,
        ) + logEntryMetadataToMap(item.entry, context) + dltEntryToMap(item.entry, context.includeDltMetadata)
        is LogItem.SeqHeader -> mapOf(
            "type" to "SeqHeader", "id" to item.entry.id, "gid" to item.gid,
            "ts" to item.entry.ts, "level" to item.entry.displaySeverityText,
            "tag" to item.entry.tag, "msg" to item.entry.msg,
            "indent" to item.indent, "expanded" to item.expanded, "count" to item.count,
        ) + logEntryMetadataToMap(item.entry, context) + dltEntryToMap(item.entry, context.includeDltMetadata)
        is LogItem.ManualHeader -> mapOf(
            "type" to "ManualHeader", "id" to item.entry.id, "gid" to item.gid,
            "ts" to item.entry.ts, "level" to item.entry.displaySeverityText,
            "tag" to item.entry.tag, "msg" to item.entry.msg,
            "expanded" to item.expanded, "count" to item.count,
        ) + logEntryMetadataToMap(item.entry, context) + dltEntryToMap(item.entry, context.includeDltMetadata)
        is LogItem.StackTraceHeader -> mapOf(
            "type" to "StackTraceHeader", "id" to item.entry.id, "gid" to item.gid,
            "ts" to item.entry.ts, "level" to item.entry.displaySeverityText,
            "tag" to item.entry.tag, "msg" to item.entry.msg,
            "indent" to item.indent, "expanded" to item.expanded, "count" to item.count,
        ) + logEntryMetadataToMap(item.entry, context) + dltEntryToMap(item.entry, context.includeDltMetadata)
    }

    private fun logEntryMetadataToMap(entry: LogEntry, context: LogFormatRowContext): Map<String, Any?> {
        val recordMetadata = entry.recordMetadata ?: return emptyMap()
        val attributes = context.profile?.attributes.orEmpty().mapNotNull { attribute ->
            recordMetadata.profileFields[attribute.id]?.let { attribute.id to it }
        }.toMap()
        return mapOf(
            "severityKnown" to entry.severityKnown,
            "profileFields" to recordMetadata.profileFields,
            "customAttributes" to attributes,
            "originalSeverity" to entry.originalSeverity,
            "rawRecord" to entry.rawRecord,
            "sourceStartLine" to entry.sourceStartLine,
            "sourceEndLine" to entry.sourceEndLine,
            "processIdentity" to entry.processIdentity,
            "threadIdentity" to entry.threadIdentity,
            "canonicalTimestamp" to entry.parsedTime?.let { time ->
                mapOf(
                    "original" to time.original,
                    "epochMillis" to time.epochMillis,
                    "localTime" to time.localTime,
                    "relativeMillis" to time.relativeMillis,
                    "clockIdentity" to time.clockIdentity,
                )
            },
        )
    }

    private fun dltEntryToMap(entry: LogEntry, includeDltMetadata: Boolean): Map<String, Any?> = if (includeDltMetadata) mapOf(
        "dltEcuId" to entry.dltEcuId,
        "dltAppId" to entry.dltAppId,
        "dltContextId" to entry.dltContextId,
        "dltMessageType" to entry.dltMessageType,
        "dltTimestamp" to entry.dltTimestamp,
        "dltTimestampSource" to entry.dltTimestampSource,
    ) else emptyMap()

    private fun crashSiteToMap(site: CrashSite): Map<String, Any?> = mapOf(
        "id" to site.id, "kind" to site.kind.name, "groupGid" to site.groupGid, "isFatal" to site.isFatal,
        "logId" to site.entry.id, "ts" to site.entry.ts, "level" to site.entry.level.key.toString(),
        "tag" to site.entry.tag, "msg" to site.entry.msg,
        "signature" to site.signature, "occurrenceCount" to site.occurrenceCount, "firstLogId" to site.firstLogId,
    )

    // id/ts/elapsedMs (or id/ts) only, matching FollowDiagnosticRow/RolloverDiagnosticEvent's own
    // confidentiality guarantee — see their doc comments in AppState.kt.
    private fun followDiagnosticsToMap(d: FollowDiagnostics): Map<String, Any?> = mapOf(
        "tabId" to d.tabId,
        "hasAnchor" to d.hasAnchor,
        "anchor" to d.anchor?.let { mapOf("id" to it.id, "ts" to it.ts, "elapsedMs" to it.elapsedMs) },
        "anchorVideoMs" to d.anchorVideoMs,
        "playheadVideoMs" to d.playheadVideoMs,
        "mappingKind" to d.mappingKind.name,
        "captureQuality" to d.captureQuality,
        "captureUncertaintyMs" to d.captureUncertaintyMs,
        "mappedElapsedMs" to d.mappedElapsedMs,
        "mappedElapsedClock" to d.mappedElapsedClock,
        "chosenVisibleFloor" to d.chosenVisibleFloor?.let { mapOf("id" to it.id, "ts" to it.ts, "elapsedMs" to it.elapsedMs) },
        "nextVisibleCandidatesAfterFloor" to d.nextVisibleCandidatesAfterFloor.map { mapOf("id" to it.id, "ts" to it.ts, "elapsedMs" to it.elapsedMs) },
        "visibleCandidateCount" to d.visibleCandidateCount,
        "candidatesFromSummaryFallback" to d.candidatesFromSummaryFallback,
        "fullLogFloor" to d.fullLogFloor?.let { mapOf("id" to it.id, "ts" to it.ts, "elapsedMs" to it.elapsedMs) },
        "status" to d.status.name,
        "rolloverAppliedCount" to d.rolloverAppliedCount,
        "rolloverAppliedSamples" to d.rolloverAppliedSamples.map { mapOf("id" to it.id, "ts" to it.ts) },
        "rolloverSuppressedCount" to d.rolloverSuppressedCount,
        "rolloverSuppressedSamples" to d.rolloverSuppressedSamples.map { mapOf("id" to it.id, "ts" to it.ts) },
        "dayOffsetModelValid" to d.dayOffsetModelValid,
        "showUnfiltered" to d.showUnfiltered,
        "filterActive" to d.filterActive,
        "totalLogDataSize" to d.totalLogDataSize,
        "displayedItemCount" to d.displayedItemCount,
    )

    private fun sourceMatchToMap(match: SourceMatch): Map<String, Any?> = mapOf(
        "filePath" to match.site.filePath,
        "methodName" to match.site.methodName,
        "methodStartLine" to match.site.methodStartLine,
        "methodEndLine" to match.site.methodEndLine,
        "callLine" to match.site.callLine,
        "tag" to match.site.tag,
        "confidence" to match.confidence,
        "stale" to match.stale,
        "code" to appState.readMethodSource(match.site),
    )

    // Opt-in token-saving projection over a full item map. With neither arg the map is returned
    // unchanged (byte-for-byte identical to the pre-existing output). `fields` is a whitelist of
    // entry-derived keys to keep; `compact` drops pid/tid/indent and any empty/zero-valued key.
    // Structural keys (type/id/gid/expanded/count) are always kept so items stay usable.
    private fun projectItem(full: Map<String, Any?>, fields: Set<String>?, compact: Boolean): Map<String, Any?> {
        if (fields == null && !compact) return full
        return buildMap {
            full.forEach { (k, v) ->
                when {
                    k in STRUCTURAL_ITEM_KEYS -> put(k, v)
                    fields != null -> if (k in fields) put(k, v)
                    k in COMPACT_DROP_KEYS -> Unit
                    !isEmptyOrZero(v) -> put(k, v)
                }
            }
        }
    }

    private fun rowMap(entry: LogEntry, context: LogFormatRowContext, fields: Set<String>?, compact: Boolean): Map<String, Any?> =
        projectItem(logItemToMap(LogItem.Row(entry, 0), context), fields, compact)

    private fun zipCandidateToMap(candidate: ZipLogCandidate): Map<String, Any?> = mapOf(
        "entryPath" to candidate.entryPath,
        "displayName" to candidate.displayName,
        "sizeBytes" to candidate.sizeBytes,
        "kind" to candidate.kind.name,
    )

    // A split prompt is raised for size (over the threshold), for memory (the estimated heap need
    // exceeds the free heap), or both. `memoryShortfall` appears only when memory is part of it, and
    // lifts suggestedPartCount to at least 2 (a 1-part "split" would not help).
    private fun splitSourceToMap(source: SplitSource): Map<String, Any?> {
        val shortfall = splitMemoryShortfall(source)
        val reasons = listOfNotNull(
            "size".takeIf { requiresSplitPrompt(source.sizeBytes) },
            "memory".takeIf { shortfall != null },
        )
        return mapOf(
            "needsSplit" to true,
            "id" to source.id,
            "displayName" to source.displayName,
            "sizeBytes" to source.sizeBytes,
            "suggestedPartCount" to appState.defaultSplitPartCount(source, shortfall),
            "reasons" to reasons,
            "defaultDestinationDir" to appState.defaultSplitDestination(source).absolutePath,
            "defaultPostfix" to "part",
        ) + memoryShortfallFields(shortfall) + sourceLocationFields(source)
    }

    private fun sourceLocationFields(source: SplitSource): Map<String, Any?> = when (source) {
        is SplitSource.RealFile -> mapOf("path" to source.file.absolutePath)
        is SplitSource.ArchiveEntry -> mapOf(
            "path" to source.archiveFile.absolutePath,
            "entryPath" to source.candidate.entryPath,
        )
    }

    private fun filterPresetToMap(preset: SavedFilter): Map<String, Any?> = mapOf(
        "id" to preset.id,
        "name" to preset.name,
        "levels" to preset.levels.map { it.key.toString() },
        "mode" to preset.mode.name,
        "activeTags" to preset.activeTags.toList(),
        "excludeTags" to preset.excludeTags.toList(),
    )

    // Integer from either a REST query param (String) or a JSON body / MCP argument (Number).
    private fun Map<String, Any?>.anyInt(key: String): Int? = when (val v = this[key]) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun Map<String, Any?>.anyLong(key: String): Long? = when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }
}

internal fun requireDeviceTapCoordinates(x: Int, y: Int, width: Int, height: Int) {
    require(width > 0 && height > 0 && x in 0 until width && y in 0 until height) {
        "Tap coordinates must be inside the $width×$height screen"
    }
}

internal const val SWIPE_DURATION_MIN_MS = 50
internal const val SWIPE_DURATION_MAX_MS = 2_000

internal fun requireDeviceSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, width: Int, height: Int) {
    require(width > 0 && height > 0 && x1 in 0 until width && y1 in 0 until height && x2 in 0 until width && y2 in 0 until height) {
        "Swipe coordinates must be inside the $width×$height screen"
    }
    require(durationMs in SWIPE_DURATION_MIN_MS..SWIPE_DURATION_MAX_MS) {
        "Swipe duration must be between $SWIPE_DURATION_MIN_MS and $SWIPE_DURATION_MAX_MS milliseconds"
    }
}

internal data class DeviceScreenCoordinateSpace(
    val imageWidth: Int,
    val imageHeight: Int,
    val deviceWidth: Int,
    val deviceHeight: Int,
)

/** Validate against the exact image dimensions shown to the model, then map pixel centers onto
 * physical device pixels. The inclusive endpoint mapping preserves (0, 0) and the bottom-right
 * pixel, including when the image has been downsampled. */
internal fun mapDisplayedScreenCoordinatesToDevice(
    x: Int,
    y: Int,
    space: DeviceScreenCoordinateSpace,
): Pair<Int, Int> {
    require(space.deviceWidth > 0 && space.deviceHeight > 0) { "Physical device dimensions are invalid" }
    requireDeviceTapCoordinates(x, y, space.imageWidth, space.imageHeight)

    fun map(value: Int, imageSize: Int, deviceSize: Int): Int =
        if (imageSize <= 1 || deviceSize <= 1) 0
        else (value.toDouble() * (deviceSize - 1) / (imageSize - 1)).roundToInt().coerceIn(0, deviceSize - 1)

    return map(x, space.imageWidth, space.deviceWidth) to map(y, space.imageHeight, space.deviceHeight)
}

internal fun requireSafeAndroidInputText(text: String) {
    require(text.isNotEmpty() && text.length <= MAX_ANDROID_INPUT_TEXT_CHARS) {
        "Text must contain 1–$MAX_ANDROID_INPUT_TEXT_CHARS characters"
    }
    require(text.matches(SAFE_ANDROID_INPUT_TEXT)) {
        "Text input must start with a letter or number and contain only letters, numbers, spaces, or safe URL punctuation (no shell metacharacters)"
    }
}

private const val MAX_ANDROID_INPUT_TEXT_CHARS = 300
private val SAFE_ANDROID_INPUT_TEXT = Regex("[A-Za-z0-9][A-Za-z0-9_.,:/@+ -]{0,299}")

/** The key allowlist shared by `device_key` and the test lane's `press_key`: navigation, editing, volume and media keys, and POWER
 *  (a recorded test step can press the power button, and a lane replays it). SLEEP and other keys that switch the device off
 *  stay out; POWER only toggles the screen. */
internal val DEVICE_KEY_CODES: Map<String, String> = mapOf(
    "BACK" to "KEYCODE_BACK",
    "HOME" to "KEYCODE_HOME",
    "RECENTS" to "KEYCODE_APP_SWITCH",
    "ENTER" to "KEYCODE_ENTER",
    "DEL" to "KEYCODE_DEL",
    "TAB" to "KEYCODE_TAB",
    "ESCAPE" to "KEYCODE_ESCAPE",
    "DPAD_UP" to "KEYCODE_DPAD_UP",
    "DPAD_DOWN" to "KEYCODE_DPAD_DOWN",
    "DPAD_LEFT" to "KEYCODE_DPAD_LEFT",
    "DPAD_RIGHT" to "KEYCODE_DPAD_RIGHT",
    "DPAD_CENTER" to "KEYCODE_DPAD_CENTER",
    "VOLUME_UP" to "KEYCODE_VOLUME_UP",
    "VOLUME_DOWN" to "KEYCODE_VOLUME_DOWN",
    "MENU" to "KEYCODE_MENU",
    "SEARCH" to "KEYCODE_SEARCH",
    "WAKEUP" to "KEYCODE_WAKEUP",
    "POWER" to "KEYCODE_POWER",
    "VOLUME_MUTE" to "KEYCODE_VOLUME_MUTE",
    "APP_SWITCH" to "KEYCODE_APP_SWITCH",
    "MEDIA_PLAY_PAUSE" to "KEYCODE_MEDIA_PLAY_PAUSE",
)

/** Strict Android reverse-domain package id: at least two dot-separated segments, each starting
 *  with a letter. Rejects anything a shell/adb argument could otherwise misinterpret. */
private const val MAX_ANDROID_PACKAGE_NAME_CHARS = 255
private val ANDROID_PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

internal fun requireValidAndroidPackageName(packageName: String) {
    require(packageName.length in 1..MAX_ANDROID_PACKAGE_NAME_CHARS && ANDROID_PACKAGE_NAME.matches(packageName)) {
        "packageName must be a reverse-domain Android package id, e.g. com.example.app"
    }
}

/** One launchable app as parsed from `cmd package query-activities` or the `pm list packages`
 *  fallback. [activity] is null when only the fallback (package names alone) was available. */
internal data class DeviceLaunchableApp(val packageName: String, val activity: String?)

// Matches `package/Activity` tokens inside `cmd package query-activities --brief` output, e.g.
// "com.example.app/com.example.app.MainActivity" or "com.example.app/.MainActivity". The
// activity half is intentionally permissive (dollar signs for inner classes, a leading dot for a
// package-relative name) since it is display-only here, never itself passed back to adb.
private val QUERY_ACTIVITIES_ENTRY = Regex("""([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)/([A-Za-z0-9_.$]+)""")

internal fun parseQueryActivitiesOutput(output: String): List<DeviceLaunchableApp> {
    val seen = LinkedHashMap<String, String?>()
    QUERY_ACTIVITIES_ENTRY.findAll(output).forEach { match ->
        val packageName = match.groupValues[1]
        if (ANDROID_PACKAGE_NAME.matches(packageName)) seen.putIfAbsent(packageName, match.groupValues[2])
    }
    return seen.map { (packageName, activity) -> DeviceLaunchableApp(packageName, activity) }
}

internal fun parsePackageListOutput(output: String): List<DeviceLaunchableApp> =
    output.lineSequence()
        .map { it.trim().removePrefix("package:").trim() }
        .filter { ANDROID_PACKAGE_NAME.matches(it) }
        .distinct()
        .map { DeviceLaunchableApp(it, activity = null) }
        .toList()

/** Best-effort, deliberately simple: real "is this a system app" requires reading the device's
 *  install flags, which this tool surface doesn't fetch. Anything under the platform's own
 *  namespace is excluded by default; everything else (including preinstalled OEM/Google apps a
 *  user might reasonably want to launch, like Gmail or Maps) is left in. */
internal fun isLikelySystemAndroidPackage(packageName: String): Boolean =
    packageName == "android" || packageName.startsWith("com.android.")

private const val MAX_DEVICE_APP_RESULTS = 200

/** Bounds how much of a failed adb command's stderr/stdout is echoed back into a tool error. */
private const val ADB_ERROR_MESSAGE_MAX_CHARS = 500

private const val MAX_DEVICE_URL_CHARS = 2_000

/** adb joins every argument after `shell` into ONE command line with spaces before the device's
 *  own shell interprets it, so a value containing whitespace or shell metacharacters can't simply
 *  be passed as its own argument the way [runDeviceInput]'s plain keywords/coordinates are. Rather
 *  than hand-roll quoting/escaping for a device-side shell we don't control, this rejects anything
 *  that could break out of a single-quoted literal or otherwise confuse that shell — whitespace,
 *  quotes, backslashes, and control characters — and the caller wraps the surviving value in single
 *  quotes itself. */
internal fun requireSafeDeviceUrl(url: String) {
    require(url.length in 1..MAX_DEVICE_URL_CHARS) { "URL must contain 1–$MAX_DEVICE_URL_CHARS characters" }
    require(url.startsWith("http://") || url.startsWith("https://")) { "Only http:// and https:// URLs are supported" }
    require(url.none { it.isWhitespace() || it.isISOControl() || it == '\'' || it == '"' || it == '\\' }) {
        "URL must not contain quotes, backslashes, whitespace, or control characters"
    }
}

internal data class BoundedDeviceScreenImage(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
)

/** Decode with source subsampling, then JPEG-encode to a small provider-safe image. */
internal fun encodeBoundedDeviceScreen(
    png: ByteArray,
    maxDimension: Int = MAX_AI_SCREEN_DIMENSION,
    maxBytes: Int = MAX_AI_SCREEN_IMAGE_BYTES,
    maxSourcePixels: Long = MAX_AI_SCREEN_PIXELS,
): BoundedDeviceScreenImage {
    require(png.isNotEmpty()) { "Device screen image is empty" }
    require(maxDimension >= MIN_AI_SCREEN_DIMENSION && maxBytes >= MIN_AI_SCREEN_IMAGE_BYTES) {
        "Screen image limits are too small"
    }
    val stream = ImageIO.createImageInputStream(ByteArrayInputStream(png)) ?: error("Could not read device screen image")
    val (sourceWidth, sourceHeight, source) = try {
        val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull()
            ?: error("Device screen image is not a supported image")
        reader.input = stream
        val sourceWidth = reader.getWidth(0)
        val sourceHeight = reader.getHeight(0)
        require(sourceWidth > 0 && sourceHeight > 0 && sourceWidth.toLong() * sourceHeight <= maxSourcePixels) {
            "Device screen dimensions exceed the safe decode limit"
        }
        val sample = maxOf(1, kotlin.math.ceil(maxOf(sourceWidth, sourceHeight).toDouble() / maxDimension).toInt())
        val param = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
        try {
            Triple(sourceWidth, sourceHeight, reader.read(0, param) ?: error("Device screen image could not be decoded"))
        } finally {
            reader.dispose()
        }
    } finally {
        stream.close()
    }
    var resized = source
    var encoded = encodeDeviceJpeg(resized, INITIAL_JPEG_QUALITY)
    while (encoded.size > maxBytes && maxOf(resized.width, resized.height) > MIN_AI_SCREEN_DIMENSION) {
        val scale = minOf(MAX_SHRINK_SCALE, maxBytes.toDouble() / encoded.size * SHRINK_SAFETY_FACTOR)
            .coerceIn(MIN_SHRINK_SCALE, MAX_SHRINK_SCALE)
        val width = maxOf(1, (resized.width * scale).toInt())
        val height = maxOf(1, (resized.height * scale).toInt())
        resized = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).also { next ->
            val graphics = next.createGraphics()
            try {
                graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                graphics.drawImage(resized, 0, 0, width, height, null)
            } finally {
                graphics.dispose()
            }
        }
        encoded = encodeDeviceJpeg(resized, SHRUNK_JPEG_QUALITY)
    }
    require(encoded.size <= maxBytes) { "Device screen image exceeds the safe 2 MB provider limit" }
    return BoundedDeviceScreenImage(encoded, resized.width, resized.height, sourceWidth, sourceHeight)
}

private fun encodeDeviceJpeg(image: BufferedImage, quality: Float): ByteArray {
    val rgb = if (image.type == BufferedImage.TYPE_INT_RGB) image else BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also { copy ->
        val graphics = copy.createGraphics()
        try {
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, copy.width, copy.height)
            graphics.drawImage(image, 0, 0, null)
        } finally {
            graphics.dispose()
        }
    }
    val writer = ImageIO.getImageWritersByFormatName("jpeg").asSequence().firstOrNull()
        ?: error("JPEG screen-image encoder is unavailable")
    val output = ByteArrayOutputStream()
    val imageOutput = ImageIO.createImageOutputStream(output) ?: error("Could not encode device screen image")
    try {
        writer.output = imageOutput
        val param = writer.defaultWriteParam.apply {
            compressionMode = ImageWriteParam.MODE_EXPLICIT
            compressionQuality = quality
        }
        writer.write(null, IIOImage(rgb, null, null), param)
        imageOutput.flush()
        return output.toByteArray()
    } finally {
        writer.dispose()
        imageOutput.close()
    }
}

/**
 * The one device a tool call targets when it can name it both by `tabId` (the capture tab's device)
 * and by `deviceSerial`. Returns null when neither is given; fails when both are and disagree, so the
 * approval label shown for an external client and the device actually controlled can never diverge.
 */
internal fun effectiveDeviceSerial(tabSerial: String?, explicitSerial: String?): String? {
    val fromTab = tabSerial?.trim()?.takeIf(String::isNotBlank)
    val explicit = explicitSerial?.trim()?.takeIf(String::isNotBlank)
    require(fromTab == null || explicit == null || fromTab == explicit) {
        "tabId's device $fromTab does not match deviceSerial $explicit"
    }
    return explicit ?: fromTab
}

/** Parses and validates both `set_device_log_settings` values up front, in apply order. */
internal fun parseDeviceLogChanges(bufferSize: String?, logLevel: String?): List<com.indagium.capture.DeviceLogRetryableChange> {
    require(bufferSize != null || logLevel != null) { "Provide bufferSize and/or logLevel" }
    return listOfNotNull(
        bufferSize?.let { com.indagium.capture.DeviceLogRetryableChange.BufferSize(parseLogBufferSizeChoice(it)) },
        logLevel?.let { com.indagium.capture.DeviceLogRetryableChange.GlobalLevel(parseLogTagLevel(it)) },
    )
}

/** Preserves the distinction between an unread/unknown value and a confirmed empty `log.tag`. */
internal fun deviceLogGlobalLevelForTool(state: com.indagium.capture.DeviceLogState): String = when {
    !state.loaded || !state.globalLevelKnown -> "unknown"
    state.globalLevel == null -> "default"
    else -> state.globalLevel.propValue
}

private fun parseLogBufferSizeChoice(raw: String): com.indagium.capture.LogBufferSizeChoice =
    com.indagium.capture.LogBufferSizeChoice.entries.firstOrNull { it.logcatArg.equals(raw.trim(), ignoreCase = true) }
        ?: error("bufferSize must be one of 256K, 1M, 4M, 16M")

private fun parseLogTagLevel(raw: String): com.indagium.capture.LogTagLevel? {
    val trimmed = raw.trim()
    if (trimmed.equals("default", ignoreCase = true)) return null
    return com.indagium.capture.LogTagLevel.selectable.firstOrNull { it.propValue.equals(trimmed, ignoreCase = true) }
        ?: error("logLevel must be one of default, V, D, I, W, E, S")
}

private const val MAX_AI_SCREEN_DIMENSION = 1440
private const val MAX_AI_SCREEN_IMAGE_BYTES = 2 * 1024 * 1024
private const val MAX_AI_SCREEN_PIXELS = 100_000_000L

// encodeBoundedDeviceScreen's own floors/quality ladder: shrink-and-reencode stops once either the
// image is down to MIN_AI_SCREEN_DIMENSION on its longest side or maxBytes is met, trying
// progressively lower JPEG quality and a scale bounded to [MIN_SHRINK_SCALE, MAX_SHRINK_SCALE] each
// pass (SHRINK_SAFETY_FACTOR keeps the estimate from re-growing past maxBytes on the next encode).
private const val MIN_AI_SCREEN_DIMENSION = 320
private const val MIN_AI_SCREEN_IMAGE_BYTES = 32_768
private const val INITIAL_JPEG_QUALITY = 0.78f
private const val SHRUNK_JPEG_QUALITY = 0.72f
private const val MAX_SHRINK_SCALE = 0.82
private const val MIN_SHRINK_SCALE = 0.55
private const val SHRINK_SAFETY_FACTOR = 0.9
