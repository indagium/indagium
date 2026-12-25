package com.indagium.model

import androidx.compose.ui.graphics.Color
import com.indagium.capture.CaptureSegmentManualAnchor
import com.indagium.capture.CaptureTimeline
import com.indagium.diagram3.DiagramExportMode
import com.indagium.utils.JsonTailState
import com.indagium.utils.ZipLogCandidate
import com.indagium.video.formatVideoTime
import java.util.UUID

private val MANUAL_COLLAPSE_DEFAULT_COLOR = Color(0xFF06b6d4)
val DEFAULT_KEYWORD_HIGHLIGHT_COLOR = Color(0xFFfacc15)

enum class LogLevel(val key: Char, val label: String, val defaultColor: Color) {
    V('V', "Verbose", Color(0xFF6e7681)),
    D('D', "Debug", Color(0xFF79c0ff)),
    I('I', "Info", Color(0xFF3fb950)),
    W('W', "Warn", Color(0xFFd29922)),
    E('E', "Error", Color(0xFFf85149)),
    A('A', "Assert", Color(0xFFff7b72));

    companion object {
        fun from(c: Char) = entries.find { it.key == c } ?: V
    }
}

/** Source syntax used to produce a tab's rows. Kept deliberately small: DLT text exports and
 * binary captures share the same row model and are both represented by [DLT]. */
enum class LogFormat { LOGCAT, DLT }

/** [LogEntry.dayOfYear] / `LogTimelinePoint.dayOfYear` value for a row that carries no calendar date
 *  (brief/RAW/bare-time formats, DLT, rows rebuilt from notes). Such rows use the legacy
 *  time-of-day-only timeline heuristics. */
const val NO_DATE: Short = -1

data class LogEntry(
    val id: Int,
    val ts: String,
    val level: LogLevel,
    val tag: String,
    val msg: String,
    val pid: Int = 0,
    val tid: Int = 0,
    // Set only by mergeLogs() (utils/LogMerge.kt) to badge which source file a merged-tab row
    // came from. null everywhere else, including LogParser.parseLogcat's own output — appended
    // last (not inserted earlier) so every existing positional LogEntry(...) construction across
    // the test suite keeps compiling unchanged.
    val sourceTag: String? = null,
    // Optional DLT metadata. These fields are appended after sourceTag so all existing positional
    // constructors remain source compatible. A non-null ECU/APID/CTID is also the format marker
    // used when a parser result is handed through an older List<LogEntry> seam.
    val dltEcuId: String? = null,
    val dltAppId: String? = null,
    val dltContextId: String? = null,
    val dltMessageType: String? = null,
    val dltTimestamp: Long? = null,
    val dltTimestampSource: String? = null,
    // Calendar slot (0..365, Feb 29 has its own slot — see utils/LogTime.kt logDaySlot) decoded from
    // the logcat "MM-DD" prefix, or NO_DATE. `ts` still holds the bare time-of-day, so display,
    // filters and exports are unaffected; only the timeline/Δt code reads this. A Short is the
    // smallest type that fits and is absorbed by the object's alignment padding. Appended last so
    // every positional LogEntry(...) construction keeps compiling.
    val dayOfYear: Short = NO_DATE,
    // Exactly one nullable reference for optional profile data; legacy Logcat rows avoid a map or
    // metadata object allocation. See LogRecordMetadata for profile-only fields.
    val recordMetadata: LogRecordMetadata? = null,
    // A binary DLT frame's ECU uptime (TMSP, 0.1 ms units) when it also has a storage time, which is
    // what dltTimestamp then holds. Null for every other row; appended last like the fields above.
    val dltUptime: Long? = null,
) {
    val profileFields: Map<String, String> get() = recordMetadata?.profileFields.orEmpty()
    val originalSeverity: String? get() = recordMetadata?.originalSeverity
    val severityKnown: Boolean get() = recordMetadata?.severityKnown ?: true
    val parsedTime: ParsedTime? get() = recordMetadata?.parsedTime
    val rawRecord: String? get() = recordMetadata?.rawRecord
    val sourceStartLine: Long? get() = recordMetadata?.sourceStartLine
    val sourceEndLine: Long? get() = recordMetadata?.sourceEndLine
    val processIdentity: String? get() = recordMetadata?.processIdentity
    val threadIdentity: String? get() = recordMetadata?.threadIdentity
}

data class LogRecordMetadata(
    val profileFields: Map<String, String> = emptyMap(),
    val displayFields: Map<String, String> = emptyMap(),
    val displayColumns: List<LogDisplayField> = emptyList(),
    val originalSeverity: String? = null,
    val severityKnown: Boolean = true,
    val parsedTime: ParsedTime? = null,
    val rawRecord: String? = null,
    val sourceStartLine: Long? = null,
    val sourceEndLine: Long? = null,
    val processIdentity: String? = null,
    val threadIdentity: String? = null,
    /** True when [displayColumns] is the intentional profile projection, including an empty one. */
    val usesProfilePresentation: Boolean = false,
    /** Logcat/DLT profile rows retain the legacy source-clock and rollover interpretation. */
    val usesLegacyClockSemantics: Boolean = false,
    /** Generated key to original key when both refer to the same parsed field. */
    val fieldAliases: Map<String, String> = emptyMap(),
    val rawFallback: Boolean = false,
)

/** Immutable per-row projection, captured once during parsing for consistent display and export. */
data class LogDisplayField(val id: String, val label: String, val value: String)

val UNKNOWN_SEVERITY_METADATA = LogRecordMetadata(severityKnown = false, usesLegacyClockSemantics = true)

val LogEntry.displaySeverityText: String
    get() = if (severityKnown) level.key.toString() else originalSeverity.orEmpty()

val LogEntry.displayLevelAndComponent: String
    get() = listOf(displaySeverityText, tag).filter(String::isNotBlank).joinToString("/")

// ── Sequences ──────────────────────────────────────────────────────
data class SequenceDef(
    val id: String,
    val matchText: String,
    val isRegex: Boolean = false,
    val priority: Int,
    val color: Color,
    val enabled: Boolean = true,
    val tag: String? = null,
    val endMatchText: String? = null,
    val endIsRegex: Boolean = false,
    val endTag: String? = null,
    // "Async" / thread-scoped sequences (Wave 2.1). A start logged by thread A could otherwise be
    // closed by an end from thread B, and two interleaved runs of the same flow become crossing
    // ranges the viewer can't attribute to either run (Filter.kt's crossing-sequence handling
    // fixes the data-loss half of that, but not the "which line belongs to which run" confusion).
    // Non-null pins both the start/end match AND every entry SeqComputer swallows as a child to
    // this exact tid — interleaved lines from other threads render as plain rows outside the
    // group instead of being silently absorbed into it. Appended LAST so every existing
    // positional SequenceDef(...) construction (fixtures, autosave decode) keeps compiling/
    // decoding unchanged; null means "unscoped", today's behavior.
    val scopeTid: Int? = null,
)

// endExclusive is the index (into the full logData list SeqComputer was run against) one past
// this group's last swallowed entry — exposed so Filter.kt can classify containment against
// manual-collapse-block index ranges without rescanning plain/nested for a max id.
data class NestedSeqGroup(val gid: String, val rid: Int, val ch: List<Int>, val defId: String = "", val endExclusive: Int)

data class SeqGroup(
    val gid: String,
    val rid: Int,
    val plain: List<Int>,
    val nested: List<NestedSeqGroup>,
    val defId: String,
    val endExclusive: Int,
)

// signature is computed once, during computeStackTraceGroups()'s single scan of logData, from
// the exception class name (which — for a "FATAL EXCEPTION" dump — only appears on a follow-up
// line, never the trigger line itself) plus the first non-framework stack frame. Resolving it
// afterwards from memberIds would mean an EntryIdMap lookup per member of every group, which is
// exactly the O(members · log n) walk computeCrashSites' own doc comment says not to do — so it
// travels with the group instead. Defaults to "" only for call sites (tests, VideoTimeMappingTest)
// that construct a StackTraceGroup directly without going through the real scan.
data class StackTraceGroup(
    val gid: String,
    val rid: Int,
    val memberIds: List<Int>,
    val isFatal: Boolean = false,
    val signature: String = "",
)

enum class CrashKind { EXCEPTION, ANR, NATIVE_CRASH }

// isFatal only distinguishes EXCEPTION sites ("FATAL EXCEPTION" dumps vs. a merely-logged
// <Class>Exception/Error that didn't kill the process) — ANR and NATIVE_CRASH are always
// process-ending by definition, so it's left false (unused) for those kinds.
sealed interface IssueSite {
    val id: String
    val entry: LogEntry
}

// signature/occurrenceCount/firstLogId are purely additive, denormalized grouping metadata —
// every raw occurrence keeps its own CrashSite (crashSites stays flat: one entry per detected
// crash line, not one per distinct signature), so the minimap's "mark every occurrence" BitSet
// and the MCP get_crash_sites `sites[].logId` shape are both unaffected. A view layer (the Issues
// panel, utils/groupIssueSites) collapses same-group sites for display; this type itself never
// nests occurrences. occurrenceCount/firstLogId are the same value across every site sharing a
// group — computed once over the (small) sites list in computeCrashSites, not over logData, using
// the same utils/issueGroupKey (kind + isFatal + signature) that groupIssueSites uses, so the two
// never disagree about what "one group" means.
data class CrashSite(
    override val id: String,
    override val entry: LogEntry,
    val kind: CrashKind,
    val groupGid: String?,
    val isFatal: Boolean = false,
    val signature: String = "",
    val occurrenceCount: Int = 1,
    val firstLogId: Int = entry.id,
) : IssueSite

/** A user-defined message-regex match shown as an Issues anchor; it never creates a foldable group. */
data class CustomIssueSite(
    override val id: String,
    override val entry: LogEntry,
    val ruleId: String,
    val categoryName: String,
) : IssueSite

/** Global Settings rule for adding message-only anchors to the Issues panel. */
data class CustomIssueRule(
    val id: String,
    val name: String,
    val regex: String,
    val enabled: Boolean = true,
)

// Crash-panel dropdown filter categories. ALL is the default/umbrella; CRASHES/ANRS/
// FATAL_EXCEPTIONS/EXCEPTIONS each narrow to exactly one CrashKind or EXCEPTION subtype (split by
// CrashSite.isFatal). OTHERS is a catch-all safety net — every CrashKind maps to one of the four
// specific categories today, so it's always empty in practice, but it exists so a future CrashKind
// added without an explicit bucket lands somewhere visible instead of silently vanishing from
// every specific filter.
enum class CrashCategory { ALL, CRASHES, ANRS, FATAL_EXCEPTIONS, EXCEPTIONS, OTHERS }

sealed interface IssueCategorySelection {
    data class BuiltIn(val category: CrashCategory) : IssueCategorySelection

    data class Custom(val ruleId: String) : IssueCategorySelection

    /** Structured device availability events recorded by Indagium during a capture. */
    data object DeviceEvents : IssueCategorySelection
}

// Truncation granularity for the message-template histogram (utils/MessageTemplates.kt). Masking
// itself never varies with this — see that file's header comment for why that separation is the
// whole point. STRICT is the untruncated masked template; NORMAL/LOOSE truncate it at the 2nd/1st
// separator, mirroring the existing "Hide/Show messages like this" flyout variants.
enum class TemplateGranularity { LOOSE, NORMAL, STRICT }

// One row of the message-template histogram: [tag] + [template] (masked, and truncated per
// [MessageTemplateHistogram.granularity]) identify the bucket; [count] is how many log entries
// folded into it; [firstEntryId]/[lastEntryId] bound where it appears in the file.
// [literalPrefixLength]/[literalPrefixRawLength] are the index into [template]/the original raw
// message respectively at which the first mask token was emitted (or the full length if the
// template is entirely literal) — see utils/MessageTemplates.kt's scan for why this can't be
// recovered by re-parsing the template afterwards.
data class MessageTemplate(
    val tag: String,
    val template: String,
    val count: Int,
    val firstEntryId: Int,
    val lastEntryId: Int,
    val literalPrefixLength: Int,
    val literalPrefixRawLength: Int,
)

// The full result of one histogram scan (utils/MessageTemplates.computeMessageTemplates) or fold
// (utils/MessageTemplates.foldTemplates). [templates] is sorted count-desc then firstEntryId-asc.
// [totalEntries] is every entry seen (including stack-trace members skipped from counting and, if
// [overflowed], distinct templates dropped past the cap); [countedEntries] is what actually landed
// in [templates].
data class MessageTemplateHistogram(
    val templates: List<MessageTemplate>,
    val granularity: TemplateGranularity,
    val totalEntries: Int,
    val countedEntries: Int,
    val overflowed: Boolean,
)

// Stage 2a: on-demand state for one tab's message-composition histogram (utils/MessageTemplates.kt),
// held on LogTab.messageComposition rather than LogAnalysis — buildLogAnalysis (ui/AppState.kt) no
// longer computes this eagerly (Stage 1 measured the scan at ~4s on a 10M-line file, too much to
// pay on every load for a panel most sessions never open), so it needs its own field with its own
// lifecycle instead of being wiped out from under the panel every time TailCoordinator rebuilds
// LogAnalysis wholesale on its debounce.
//
// A sealed variant per state (not a nullable histogram + a separate "computing" boolean) so
// "never computed" and "computed and genuinely empty" can never be confused — this codebase has a
// documented scar from exactly that ambiguity for LogAnalysis.pending below; the same shape of bug
// would recur here if [Computed] with an empty [MessageTemplateHistogram.templates] compared equal
// (or was merely mistakable for) [NotComputed].
sealed interface MessageCompositionState {
    /** The "Log composition" filter-panel section has never been expanded for this tab (or the
     *  tab was just opened/restored). No action has been taken and none is implied — expanding
     *  the section is itself what triggers [Computing]. */
    data object NotComputed : MessageCompositionState

    /** A scan is running on AppState.ioScope right now (AppState.requestMessageComposition).
     *  [forFilter] is the filter it was started for — the composition describes what the CURRENT
     *  VIEW is made of, not the whole file, so a result is only meaningful against the filter that
     *  produced it. Carrying it here is also what makes a superseded scan harmless: a newer request
     *  overwrites this state with its own [forFilter], so when the older scan finishes it no longer
     *  matches and its result is dropped rather than clobbering the fresher one. */
    data class Computing(
        val forFilter: Filter,
        val previous: MessageTemplateHistogram? = null,
        /** In-memory row/stack-analysis generation this scan was started against. */
        val forRevision: Long = 0,
    ) : MessageCompositionState

    /** The scan completed for [forFilter]. [histogram] may legitimately be empty — e.g. a view that
     *  is entirely one excluded stack-trace dump — and that is a genuine, displayable result, not
     *  an error. When [forFilter] no longer equals the tab's filter the result is stale: still
     *  worth showing (it is what the user was just looking at) but visibly so, while the recompute
     *  runs.
     *
     *  [Computing.previous] carries the last completed histogram so a rescan can keep showing it
     *  instead of blanking the list — a recompute triggered by hiding one shape would otherwise
     *  flash the whole panel empty and back. */
    data class Computed(
        val histogram: MessageTemplateHistogram,
        val forFilter: Filter,
        /** In-memory row/stack-analysis generation represented by [histogram]. */
        val forRevision: Long = 0,
    ) : MessageCompositionState

    /** The scan threw. [message] is shown in the panel; the next expand retries from scratch. */
    data class Failed(val message: String) : MessageCompositionState
}

data class LogAnalysis(
    val tagCounts: Map<String, Int> = emptyMap(),
    val stackTraceGroups: List<StackTraceGroup> = emptyList(),
    val crashSites: List<CrashSite> = emptyList(),
    val customIssueSites: List<CustomIssueSite> = emptyList(),
    // pid -> process name, learned from "Start proc"/am_proc_start lines the log itself carries
    // (utils/ProcessNames.kt's computeProcessNames). A side map, deliberately NOT a field on
    // LogEntry: the mapping is a function of pid, not of any one line, and LogEntry is a tight
    // 48-byte value class at 10M-entry scale (see model/Model.kt's own LogEntry doc / SAAD §19) —
    // a sixth reference field there would cost ~80MB at that scale for data this map already
    // gives every row for free via a single lookup. Computed in both pendingAnalysis() and
    // buildLogAnalysis() (see AppState.kt), same as tagCounts, so the PID column resolves names
    // immediately rather than reflowing seconds later once the deferred analysis lands.
    val processNames: Map<Int, String> = emptyMap(),
    // True while the stack-trace/crash analysis is still computing in the background after a
    // load — it costs as much as the parse itself on multi-GB files, and the initial render
    // doesn't need it. Rows render unfolded and the crash panel shows an "analyzing" hint until
    // the full analysis replaces this instance. tagCounts is always populated regardless:
    // it's cheap and the filter panel needs it immediately.
    //
    // Defaults to true (not false) deliberately: any LogTab built without an explicit `analysis`
    // (e.g. a bare LogTab(...) construction that forgets the field) must read as "not analyzed
    // yet," never as "analyzed, found nothing." With false as the default, that ambiguity was
    // exactly why FilterPanel.kt/Filter.kt/ControlServer.kt each grew a defensive "empty cached
    // result -> recompute anyway" fallback instead of trusting an empty completed result. Every
    // real completion path (buildLogAnalysis in AppState.kt)
    // sets this to false explicitly, so flipping the default doesn't change any intentional case.
    val pending: Boolean = true,
    // Coverage of stackTraceGroups/crashSites/customIssueSites during a live tail: the highest entry
    // id the full analysis was computed over. null means "covers every row the tab holds" (a
    // completed load, or a refresh that saw the tab's current rows). While rows keep arriving, a
    // refresh computed for an earlier snapshot lands with `pending = false` and this set to that
    // snapshot's last id: its results are shown, and only rows with a higher id are unanalysed (they
    // render unfolded, and the crash list says it is still catching up). Ignored while [pending] —
    // nothing is analysed yet then. Session-only like the rest of LogAnalysis (never autosaved).
    // Appended last so existing positional/named constructions are unaffected.
    val analyzedThroughId: Int? = null,
    // tag -> pids (> 0) that logged it (utils/TagProcesses.kt's computeTagPids). Backs the dynamic
    // `tag:<Tag>` PID_TID token (utils/Filter.kt's resolvePidTidTokens) and the tag rows' "follow
    // process" popover. A side map like processNames; session-only (never autosaved). Appended last
    // so existing positional/named constructions are unaffected.
    val tagPids: Map<String, Set<Int>> = emptyMap(),
) {
    /**
     * True when rows beyond the analysed prefix exist (or nothing is analysed yet): the results are
     * a lower bound, not the whole story. [lastRowId] is the tab's last entry id (null = no rows).
     */
    fun isStaleFor(lastRowId: Int?): Boolean =
        pending || (analyzedThroughId != null && lastRowId != null && lastRowId > analyzedThroughId)
}

// How the PID cell decides whether to show a resolved process name (LogAnalysis.processNames) in
// place of the bare pid number (ui/LogViewer.kt's LogRow). OFF is the default and the only mode
// that guarantees pixel-identical rendering to before this feature existed — see AppSettings.
// processNameMode's own doc for the persistence story and LogTab.manualProcessNamePicks for why
// MANUAL's picks are session-only.
enum class ProcessNameMode { OFF, ALL, MANUAL }

// RANGE covers exactly [anchorId, endId] (order-independent — Filter.kt takes min/max of the two
// resolved indices), unlike TO_START/TO_END which extend from anchorId to a file edge.
enum class ManualCollapseDirection { TO_START, TO_END, RANGE }

data class ManualCollapseBlock(
    val id: String,
    val anchorId: Int,
    val direction: ManualCollapseDirection,
    val color: Color = MANUAL_COLLAPSE_DEFAULT_COLOR,
    val enabled: Boolean = true,
    // Only set (and only meaningful) for RANGE — the other end of the selected-lines range.
    val endId: Int? = null,
)

// ── Filter ─────────────────────────────────────────────────────────
enum class FilterMode { TAGS, KEYWORD }

data class Filter(
    val levels: Set<LogLevel> = LogLevel.entries.toSet(),
    val activeTags: Set<String> = emptySet(),
    val kwText: String = "",
    val kwRegex: Boolean = false,
    val mode: FilterMode = FilterMode.TAGS,
    val excludeTags: Set<String> = emptySet(),
    val excludeKw: String = "",
    val excludeKwRegex: Boolean = false,
    val highlighters: List<Highlighter> = emptyList(),
    val messageRules: List<MessageRule> = emptyList(),
    val kwHighlightEnabled: Boolean = true,
    val kwHighlightColor: Color = DEFAULT_KEYWORD_HIGHLIGHT_COLOR,
    val seqOn: Boolean = true,
    // TAGS-mode secondary filters
    // message text filter applied within tag result set
    val kwInTag: String = "",
    val kwInTagRegex: Boolean = false,
    // tag prefixes — each matches com.foo.* tags
    val pkgPrefixes: Set<String> = emptySet(),
    // excluded tag prefixes — each matches com.foo.* tags
    val excludePkgPrefixes: Set<String> = emptySet(),
    // PID / TID
    // comma-separated PIDs/TIDs to include
    val pidTidFilter: String = "",
    val sequences: List<SequenceDef> = emptyList(),
)

/** Which part of a row a [Highlighter] pattern is matched against. */
enum class HighlightTarget { ANY, TAG, MESSAGE }

/**
 * A highlight rule. Everything after [on] is optional and defaults to what highlighters always
 * were: colour the matched text only ([wholeLine] = false), matched anywhere on the rendered line,
 * case-insensitively. [kloggStyle] independently marks imported klogg semantics; [textColor] is
 * also available to native rules without changing matcher precedence.
 */
data class Highlighter(
    val id: String,
    val pattern: String,
    val regex: Boolean,
    val color: Color,
    val on: Boolean,
    // true = the whole row is tinted, not just the matched text
    val wholeLine: Boolean = false,
    val target: HighlightTarget = HighlightTarget.ANY,
    // exact-tag scope, same rule as a message rule's tag (utils/Filter.kt ruleScopeMatches)
    val tag: String? = null,
    val caseSensitive: Boolean = false,
    // Optional foreground; klogg priority is carried separately by [kloggStyle].
    val textColor: Color? = null,
    // klogg: a regex with capture groups colours only the groups
    val captureGroupsOnly: Boolean = false,
    // klogg variate_colors (match-only); 0 = off
    val colorVariance: Int = 0,
    /** Explicit compatibility mode. A foreground color alone never changes matcher precedence. */
    val kloggStyle: Boolean = false,
    /** Whether [color] paints a background. False supports foreground-only and typography rules. */
    val backgroundEnabled: Boolean = true,
    /** Optional named system font; null inherits the configured log font. */
    val fontFamily: String? = null,
    /** Null preserves the historical weight for this rule type. */
    val bold: Boolean? = null,
    /** Null preserves the historical non-italic style. */
    val italic: Boolean? = null,
)

enum class RuleTarget { MESSAGE, PID_TID }

data class MessageRule(
    val id: String,
    val include: Boolean,
    val pattern: String,
    val regex: Boolean = false,
    val tag: String? = null,
    val packagePrefix: String? = null,
    val enabled: Boolean = true,
    val target: RuleTarget = RuleTarget.MESSAGE,
    // Which FilterMode this rule was created in. Only TAGS-mode rules are active; KEYWORD values
    // are preserved for compatibility with older autosave/filter data but are ignored by filtering.
    val mode: FilterMode = FilterMode.TAGS,
)

// Two rules describe "the same shape" when everything that determines what they match agrees —
// pattern, regex, tag, packagePrefix, target, mode — regardless of id, enabled, or include. This
// is the ONE definition of "same rule" in the app: AppState.addMessageRule uses it to replace an
// opposite-direction rule for the same target instead of leaving two contradictory pills, and the
// Log composition panel (utils/MessageTemplates.matchingMessageRule) uses it to decide whether a
// row's Hide/Show-only button should render as already-applied. Keeping both call sites on one
// function is deliberate: this codebase has already been bitten twice by two definitions of
// "the same X" drifting apart (most recently a crash-grouping key duplicated between the panel and
// the MCP response, which produced correct-looking rows silently reporting each other's counts).
fun messageRulesSameShape(a: MessageRule, b: MessageRule): Boolean =
    a.pattern == b.pattern && a.regex == b.regex && a.tag == b.tag &&
        a.packagePrefix == b.packagePrefix && a.target == b.target && a.mode == b.mode

// ── Annotations (block model) ──────────────────────────────────────
sealed class AnnBlock {
    abstract val id: String

    /** Pure text / commentary block */
    data class Note(override val id: String, val text: String) : AnnBlock()

    /**
     * Presentation choices are frozen with a log reference so later view and copy-setting changes
     * cannot rewrite evidence that has already been added to a note.  Per-row values contain only
     * the optional metadata needed to render that particular excerpt.
     */
    data class LogRefPresentationOptions(
        val timeDelta: Boolean = false,
        val rowNumber: Boolean = false,
        val pidTid: Boolean = false,
        val processName: Boolean = false,
        /** Explicit checkbox choice to show all captured candidates, beyond names visible at capture. */
        val allProcessNameCandidates: Boolean = false,
        /**
         * Whether a row shows what it nests: the JSON record under it and every line of its message. False keeps only each
         * message's header, in the note and in every export; the captured rows still hold the rest.
         */
        val recordDetails: Boolean = true,
        /** Print this note's source line even inside a run of notes from the same file (see AppSettings.groupNoteSourceLines). */
        val sourceLine: Boolean = false,
    )

    data class LogRefRowPresentation(
        val logId: Int,
        /** Original row label, retained if an imported capture later reanchors the LogRef IDs. */
        val rowNumberText: String = logId.toString(),
        /** Formatted at capture time; null means the displayed sequence had no usable baseline. */
        val timeDeltaText: String? = null,
        /** Name chosen by the source view, including a MANUAL per-row pick. */
        val displayedProcessName: String? = null,
        /** Name candidate captured even if the source view was showing numeric PIDs. */
        val processNameCandidate: String? = null,
        /** Frozen profile-specific columns shown with this row when the reference was captured. */
        val displayColumns: List<LogDisplayField> = emptyList(),
        /** Distinguishes an intentionally empty profile projection from a legacy row snapshot. */
        val profileProjectionPresent: Boolean = false,
    )

    data class LogRefPresentation(
        val options: LogRefPresentationOptions,
        val rows: List<LogRefRowPresentation>,
        /** Fixed capture-time availability; remains stable when the user toggles Δt off. */
        val deltaAvailable: Boolean = options.timeDelta || rows.any { !it.timeDeltaText.isNullOrBlank() && it.timeDeltaText != "—" },
    ) {
        private val rowsById: Map<Int, LogRefRowPresentation> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            rows.associateBy { it.logId }
        }

        fun row(logId: Int): LogRefRowPresentation? = rowsById[logId]
    }

    /** The bounded excerpt captured by an Add annotation action. */
    data class LogRefCapture(
        val rows: List<LogEntry>,
        val presentation: LogRefPresentation,
    )

    /** One or more log lines with an optional caption.
     *  sourceTabId / sourceFilename are set when the lines come from a different tab (compare mode).
     *  sourceEntries caches the actual rows so the annotation survives tab switches. */
    data class LogRef(
        override val id: String,
        val logIds: List<Int>,
        val caption: String,
        val sourceTabId: String? = null,
        val sourceFilename: String? = null,
        val sourceEntries: List<LogEntry>? = null,
        /** Null only for legacy blocks that still need one-time migration on open/restore. */
        val presentation: LogRefPresentation? = null,
        /**
         * The log section (a metadata JSON file's section id) the source tab was showing when the rows were captured, or null
         * for a log without sections. [logIds] are ids within that section, so "Go to rows" selects it first. Persisted in
         * the "R" token (AutosaveCodec).
         */
        val sourceSectionId: String? = null,
        /**
         * Set when the reference was made from chosen fields of a JSON record instead of the whole record (the field tree's
         * "Add field to notes"). [sourceEntries] holds the record's header for display, and these are the fields picked
         * from it. Null for a whole-record or plain row reference. Persisted in the "R" token (AutosaveCodec).
         */
        val recordFields: List<RecordFieldRef>? = null,
        /** Digest of the original JSON of a fields reference, used to find the source record after its row id changes. */
        val sourceRecordFingerprint: String? = null,
    ) : AnnBlock()

    /**
     * One field chosen from a JSON record: [path] is the object keys and array indices ("[2]") from the record's root, [json] the
     * chosen subtree's own JSON text, compact. Frozen with the reference, so the note keeps it when the record is gone.
     */
    data class RecordFieldRef(val path: List<String>, val json: String)

    /** A video frame or screenshot, captured via the video panel's "Add frame to notes" button
     *  (video/VideoPlayerController.grabCurrentFrame()) and downscaled/re-encoded (see
     *  utils/ImageDownscale.kt) before landing here — kept small since Annotations round-trips
     *  through autosave on every debounced edit (ui/AutosaveCodec.kt persistedSnapshot()).
     *  [provenance] is the human-readable source string, e.g. "from <zip>/<video-filename>".
     *  [format] is the encoded image format ("jpeg").
     *  [videoFrame] is present only for a frame taken from an attached video. It keeps the
     *  durable video identity and exact player position separate from the display-only
     *  [provenance], so a Notes click cannot accidentally seek a replacement video with the same
     *  label.
     *
     *  equals/hashCode are overridden to compare [bytes] by CONTENT (contentEquals/
     *  contentHashCode) rather than the default data-class array-field behavior, which compares
     *  by REFERENCE and would make two structurally-identical images (e.g. this block before and
     *  after an autosave round-trip) compare unequal. persistedSnapshot() keys the debounced
     *  autosave-write LaunchedEffect on the whole Annotations tree, so a block that never compares
     *  equal to its own restored copy would silently keep re-arming that debounce forever. */
    data class Image(
        override val id: String,
        val caption: String,
        val provenance: String,
        val format: String,
        val bytes: ByteArray,
        val videoFrame: VideoFrameReference? = null,
    ) : AnnBlock() {
        /** The "From …" line to show under this image in Notes and in every export, or null for
         *  no line at all. Only a video frame earns one: its label names a recording and a
         *  timestamp the reader can actually seek to. For a pasted or dropped image, [provenance]
         *  merely restates how the bytes reached the app ("pasted from clipboard", "dropped
         *  shot.png") — noise in an analysis document. It stays on the model regardless, because
         *  it is still the plain-text fallback a paste target receives (AppState.
         *  copyImageToClipboard). Single source of this rule: the panel and all three exporters
         *  (utils/Filter.kt buildMd, utils/AnnotationHtml.kt, cases/CaseModel.kt) read it here. */
        val displayProvenance: String? get() = videoFrame?.provenanceLabel

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Image) return false
            return id == other.id && caption == other.caption && provenance == other.provenance &&
                format == other.format && bytes.contentEquals(other.bytes) && videoFrame == other.videoFrame
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + caption.hashCode()
            result = 31 * result + provenance.hashCode()
            result = 31 * result + format.hashCode()
            result = 31 * result + bytes.contentHashCode()
            result = 31 * result + (videoFrame?.hashCode() ?: 0)
            return result
        }
    }
}

// issueDescription is persisted (.ann sidecar + autosave) but deliberately excluded from
// buildMd() — a private working note for whoever (human or MCP client) is investigating this
// tab, never meant to leak into the exported/shared Markdown.
data class Annotations(
    val blocks: List<AnnBlock> = emptyList(),
    val prefix: String = "",
    val suffix: String = "",
    val issueDescription: String = "",
    // Best-effort app/build version extracted from the log at save time (e.g. from a
    // "versionName=" marker) — empty when not detected. Used only to down-weight stale matches in
    // "similar past issues" retrieval (com.indagium.cases). Persisted (.ann sidecar + autosave) as
    // token field index 5 — APPENDED after the original 5 fields, so old readers (getOrNull-based)
    // simply never see it and new readers default to "" for legacy notes. Never reordered.
    val appVersion: String = "",
    // Tags/filters the AI (or user) judged decisive for this issue's root cause, recorded via the
    // set_case_metadata MCP tool at the end of an investigation. Optional; empty when absent.
    // Persisted as token field index 6, appended the same way as [appVersion] above.
    val decisiveTags: List<String> = emptyList(),
    // Captured ONCE per analysis — the first time AnnotationManager.addImageBlock inserts an
    // AnnBlock.Image into a tab that didn't have one yet — and never touched again afterwards, so
    // every later edit (including auto-export's every-keystroke re-serialization) keeps naming
    // exported frames after the same moment. This is what makes utils/annotationImageFileName()'s
    // output collision-resistant across two people analysing different logs (both would otherwise
    // produce identical "frame-01.jpg" names and collide as Jira attachments on the same issue).
    // null for an analysis that has never had an image block (never generated, nothing to persist)
    // and for any note saved before this field existed — both cases fall back to the original
    // unstamped "frame-01.jpg" naming. Formatted "yyyyMMdd-HHmmss" (local time). Persisted as token
    // field index 7, appended the same way as [decisiveTags] above.
    val frameStamp: String? = null,
    // Content fingerprint (utils/LogFingerprint.kt's computeLogFingerprint) of the log this note
    // was last saved against — recorded automatically at save time by AppState's
    // withDetectedFingerprint, exactly like [appVersion] above. Lets "Locate log…" (relinking a
    // note whose log was moved/renamed — CaseLibraryManager.locateLogForCase/AppState.locateLogForTab) tell a
    // genuinely different capture of the same bug apart from the same file under a new name: since
    // LogParser restarts entry ids at 1 for every file it parses, attaching this note to an
    // unrelated capture would otherwise silently make every [AnnBlock.LogRef] point at the wrong
    // rows instead of failing loudly. null both for a note saved before this field existed AND for
    // one saved from a tab with no log data this session (e.g. a Case Library "notes only" tab) —
    // either way, "can't verify," never treated as a mismatch. Persisted as token field index 9,
    // appended the same way as [frameStamp] above.
    val fingerprint: String? = null,
)

/** Which item list the Find bar searches: only rows the filter shows, or every line (which is
 *  what the Original split panel — LogTab.showUnfiltered — displays). */
enum class SearchScope { FILTERED, UNFILTERED }

/** Which Find fields are presented. Kept separate from [SearchScope], which names the concrete
 *  item list searched by one field. */
enum class SearchMode { FILTERED, UNFILTERED, TWO_SEARCHES }

/** How a normal Find invocation chooses its presentation mode. */
enum class SearchScopeBehavior { FILTERED, UNFILTERED, TWO_SEARCHES, LAST_USED, FOLLOW_VIEW }

/** Two stable per-tab slots. Match arrays, cursor positions, case options and focus nonces never
 *  cross between concrete scopes. */
data class LogSearchSessions(
    val filtered: LogSearchState = LogSearchState.EMPTY.copy(scope = SearchScope.FILTERED),
    val unfiltered: LogSearchState = LogSearchState.EMPTY.copy(scope = SearchScope.UNFILTERED),
) {
    operator fun get(scope: SearchScope): LogSearchState =
        if (scope == SearchScope.FILTERED) filtered else unfiltered

    fun with(scope: SearchScope, value: LogSearchState): LogSearchSessions =
        if (scope == SearchScope.FILTERED) copy(filtered = value.copy(scope = scope))
        else copy(unfiltered = value.copy(scope = scope))
}

// ── In-view search (Ctrl/Cmd+F "Find" bar, ui/SearchBar.kt) ────────
// Non-destructive: unlike Filter's kwText/kwRegex (which removes non-matching rows), this only
// highlights matches within whatever's already visible and moves the row selection between them.
// Transient/session-only like `selected`/`tailing` below — AutosaveCodec never persists it, only
// the AppSettings.ctrlFTarget == FIND_BAR switch that governs whether Ctrl/Cmd+F opens this at all.
data class LogSearchState(
    val active: Boolean = false,
    val isSearching: Boolean = false,
    val query: String = "",
    val caseSensitive: Boolean = false,
    /** Ascending-by-id entry ids of every currently-matching row/header, computed off the UI
     *  thread (see AppState.scheduleSearchRecompute) over the fully-expanded, filtered item list —
     *  so a match inside a currently-collapsed group is still found; jumping to it is what expands
     *  that group (AppState.requestScrollAnchor → LogViewer's pendingAnnotationNavigation effect). */
    val matchIds: IntArray = IntArray(0),
    val currentIdx: Int = 0,
    val invalidPattern: Boolean = false,
    val timedOut: Boolean = false,
    /** Bumped on every openSearch() call (including while already open) so ui/SearchBar.kt's
     *  LaunchedEffect can refocus + select-all on a repeat Ctrl/Cmd+F, not just the first open. */
    val focusNonce: Int = 0,
    val scope: SearchScope = SearchScope.FILTERED,
    val inputRevision: Long = 0,
) {
    val matchCount: Int get() = matchIds.size

    // IntArray's own equals()/hashCode() are reference-based (identity), not content-based — the
    // default data-class-generated equals() here would then treat two states with the exact same
    // matches as unequal whenever recomputation produced a new array instance, which would defeat
    // Compose's recomposition-skipping and any test/AppState logic that compares LogSearchState by
    // value (see ItemsSummary in ui/LogViewer.kt, a plain, not data, class for the same reason).
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LogSearchState) return false
        return active == other.active &&
            query == other.query &&
            caseSensitive == other.caseSensitive &&
            currentIdx == other.currentIdx &&
            invalidPattern == other.invalidPattern &&
            timedOut == other.timedOut &&
            focusNonce == other.focusNonce &&
            scope == other.scope &&
            isSearching == other.isSearching &&
            inputRevision == other.inputRevision &&
            matchIds.contentEquals(other.matchIds)
    }

    override fun hashCode(): Int {
        var result = active.hashCode()
        result = 31 * result + query.hashCode()
        result = 31 * result + caseSensitive.hashCode()
        result = 31 * result + currentIdx
        result = 31 * result + invalidPattern.hashCode()
        result = 31 * result + timedOut.hashCode()
        result = 31 * result + focusNonce
        result = 31 * result + scope.hashCode()
        result = 31 * result + isSearching.hashCode()
        result = 31 * result + inputRevision.hashCode()
        result = 31 * result + matchIds.contentHashCode()
        return result
    }

    companion object {
        val EMPTY = LogSearchState()
    }
}

// ── Tid map (ui/TidMap.kt, utils/TidMap.kt) ─────────────────────────
// The row a "Show tid map" context-menu action was opened for. The map itself is scoped to [pid]
// alone — matching/rendering never looks at [tid] (see utils/TidMap.kt's matchesTidMapTarget) — but
// [tid] is kept so it's recoverable which specific row triggered the map, and so re-toggling from
// that exact row still round-trips cleanly.
data class TidMapTarget(val pid: Int, val tid: Int)

// highlightedColorKey is the clicked-branch's own colorKey — this process's tid that branch
// belongs to (utils/TidMap.kt's TidMapBranch) — click a branch to highlight every other branch from
// that same thread, click the same one again to clear. Lives HERE (not as separate ad-hoc UI state)
// so opening a new map — a fresh TidMapState — resets it for free, the same way replacing the whole
// state object is what makes "only one map active at a time" trivial to enforce (AppState.
// toggleTidMap just assigns a new instance).
//
// [colors] is the tid→Color palette assignment for THIS map (one entry per distinct thread of the
// target's process — see utils/TidMap.kt's TidMapBranch.colorKey), computed ONCE (from the tab's
// full, unfiltered logData — see utils/TidMap.kt's computeTidMapColors) at the moment the map
// opens, and shared verbatim by both panels' TidMapOverlay instances (ui/TidMap.kt) rather than
// each panel recomputing its own from its own — possibly differently filtered — visible item list.
// That per-panel-recompute was a real bug: "first appearance order" differs between Original and
// Filtered (they see different rows), so the SAME key could land on two different colors depending
// on which panel you looked at, and a click-to-highlight comparing by key Int would then miss rows
// whose displayed color didn't match despite sharing a key. Starts empty (AppState.toggleTidMap
// launches the actual computation off-thread so opening a map is never a synchronous, file-size-
// proportional UI-thread stall); TidMapOverlay falls back to a theme default for any key not yet
// in this map, which only ever shows briefly right after opening a map on a very large file.
data class TidMapState(
    val target: TidMapTarget,
    val highlightedColorKey: Int? = null,
    val colors: Map<Int, Color> = emptyMap(),
)

// ── Video (video/VideoPlayerController.kt) ──────────────────────────
// One manual anchor links a moment in the attached video to a log row: [videoMs] is the video's
// own playback position (milliseconds from the start of the file), [logId] is the LogEntry.id it
// was linked to. Every other log-line <-> video-time lookup (AppState.logIdToVideoMs/
// followTargetVisibleLogId) is a relative offset from this single point (slope 1 — see LogTime.kt's
// deltaMillis) rather than an absolute-clock join, since LogEntry.ts carries no date. Phase 2 (see
// the plan doc) may add a second anchor for clock-drift correction; MVP intentionally has one.
data class VideoAnchor(val videoMs: Long, val logId: Int)

/**
 * A durable description of a video attachment.  In particular, an archive entry is persisted as
 * the archive and entry names, never as the path of a process-local extracted file.  The latter
 * disappeared on restart and made an otherwise-restored attachment unusable.
 */
sealed interface VideoSource {
    data class LocalFile(val path: String) : VideoSource

    data class ArchiveEntry(
        val archivePath: String,
        val entryPath: String,
        val displayName: String,
    ) : VideoSource
}

/** Short user-facing video provenance derived from the durable source identity. Local paths show
 * only their basename; archive videos identify both the archive and the full in-archive path. An
 * empty archive path is the portable-capture marker used inside its own archive, where the saved
 * display name is the only portable archive label available. */
fun VideoSource.annotationDisplayLabel(): String = when (this) {
    is VideoSource.LocalFile -> path.videoPathFileName().ifBlank { path }
    is VideoSource.ArchiveEntry -> if (archivePath.isBlank()) {
        displayName.ifBlank { entryPath }
    } else {
        "${archivePath.videoPathFileName()}/$entryPath"
    }
}

private fun String.videoPathFileName(): String = substringAfterLast('/').substringAfterLast('\\')

// [sourceLabel] is a concise cached/legacy display label; frame-note provenance is derived from
// the durable [source] so old absolute local labels do not leak into exported notes. [durationMs]
// defaults to 0 until the player opens the file and reports the real value. The secondary
// constructor deliberately preserves source compatibility with callers and saved-data tests
// written before VideoSource was introduced.
data class VideoAttachment(
    val source: VideoSource,
    val sourceLabel: String,
    val durationMs: Long = 0,
    val anchor: VideoAnchor? = null,
    // Clockwise rotation applied to playback/frame grabs, one of 0/90/180/270. Lives on the
    // attachment (a property of the recording) rather than session-only UI state, so it survives
    // restart and resets implicitly whenever the attachment itself is replaced or removed.
    val rotationDegrees: Int = 0,
    // Whether an unmodified double-click on a log row may seek THIS linked recording. This is a
    // property of the current log/video linkage rather than the session-wide Follow preference:
    // one recording can safely use it while another does not. A directly constructed attachment
    // with an anchor represents an already-created linkage, so it defaults on for compatibility
    // with attachment tokens saved before this field existed. AppState initializes newly created
    // links from AppSettings.enableDoubleClickVideoSeekOnLink instead.
    val doubleClickSeekEnabled: Boolean = anchor != null,
    // Non-null only for a recording imported from an Indagium portable capture. The descriptor is
    // durable and small; the potentially very large row mapping is rehydrated into
    // LogTab.captureTimeline after the log has been parsed.
    val captureSourcePath: String? = null,
    // User calibration applied on top of the imported clip-relative mapping. Export-time manual
    // offset is already baked into CaptureTimeline.rows[].videoMs and must not be added here.
    val captureOffsetMs: Long = 0,
    // True once the user explicitly unlinked this recording from its capture archive (clearVideoAnchor).
    // Restore must then not re-apply the archive's timeline or sync anchor to the attachment. Any
    // link action (setVideoAnchor) or a new attachment resets it.
    val linkCleared: Boolean = false,
    // Segment-scoped user sync points for sparse v5 capture timelines, appended to preserve the
    // positional source compatibility of previously persisted attachment state.
    val captureSegmentAnchors: List<CaptureSegmentManualAnchor> = emptyList(),
    /** The adjacent script log timing file supplies the clock for this attachment. */
    val usesScriptLogReceiptTiming: Boolean = false,
) {
    constructor(
        path: String,
        sourceLabel: String,
        durationMs: Long = 0,
        anchor: VideoAnchor? = null,
        doubleClickSeekEnabled: Boolean = anchor != null,
        captureSourcePath: String? = null,
        captureOffsetMs: Long = 0,
        linkCleared: Boolean = false,
        captureSegmentAnchors: List<CaptureSegmentManualAnchor> = emptyList(),
    ) : this(
        source = VideoSource.LocalFile(path),
        sourceLabel = sourceLabel,
        durationMs = durationMs,
        anchor = anchor,
        doubleClickSeekEnabled = doubleClickSeekEnabled,
        captureSourcePath = captureSourcePath,
        captureOffsetMs = captureOffsetMs,
        linkCleared = linkCleared,
        captureSegmentAnchors = captureSegmentAnchors,
    )

    /** Compatibility/readability accessor. Archive sources intentionally have no durable local path. */
    val path: String? get() = (source as? VideoSource.LocalFile)?.path
}

/**
 * Structured provenance for an annotation image captured from a video. [source] is the durable
 * identity used to verify that a currently attached video is the same recording; [sourceLabel]
 * is retained for saved-data compatibility; and [positionMs] is the exact playhead timestamp to
 * seek when the evidence is activated. Display text comes from [VideoSource.annotationDisplayLabel].
 */
data class VideoFrameReference(
    val source: VideoSource,
    val sourceLabel: String,
    val positionMs: Long,
) {
    // sourceLabel remains serialized for old autosaves and callers, but older versions stored the
    // absolute local path there. Derive display text from the structured source so provenance is
    // concise without losing the full path needed by VideoSource.LocalFile navigation.
    val provenanceLabel: String
        get() = "From ${source.annotationDisplayLabel().ifBlank { sourceLabel }} @ ${formatVideoTime(positionMs)}"
}

// Recognized by both the drag-drop attach path (ui/App.kt's onDrop) and the zip-archive
// video-candidate scan (utils/BugReportZip.kt's listArchiveVideoCandidates) — kept as one shared
// set so "is this a video" means the same thing at every attach site instead of drifting.
val VIDEO_FILE_EXTENSIONS: Set<String> = setOf("mp4", "mkv", "webm", "mov", "m4v", "avi")

// ── Tab ────────────────────────────────────────────────────────────

/** Runtime content residency for a tab whose lightweight shell can outlive its parsed rows. */
enum class TabContentState { LOADED, UNLOADED, LOADING, FAILED }

internal const val DEFAULT_INACTIVE_TAB_UNLOAD_MINUTES = 30
internal const val MAX_INACTIVE_TAB_UNLOAD_MINUTES = 99_999

data class LogTab(
    val id: String,
    val filename: String,
    val logData: List<LogEntry>,
    val rmap: Map<Int, LogEntry>,
    val filter: Filter = Filter(),
    val showUnfiltered: Boolean = false,
    val expanded: Set<String> = emptySet(),
    val selected: Set<Int> = emptySet(),
    val annotations: Annotations = Annotations(),
    val showAnnMd: Boolean = false,
    val manualBlocks: List<ManualCollapseBlock> = emptyList(),
    val sourcePath: String? = null,
    val largeFileMode: Boolean = false,
    val analysis: LogAnalysis = LogAnalysis(),
    // Live tailing (utils/FileTailer.kt) is a session-only feature — never persisted to autosave,
    // always resets to false on relaunch. The actual FileTailer/Job lives in a private map on
    // AppState (not here — not data-class-friendly), this field only drives the UI indicator.
    val tailing: Boolean = false,
    // Set only for archive-backed tabs (openZipEntry), from the exact ZipLogCandidate the tab was
    // opened with. Persisted (tabToken/tabShellFromToken, PERF-3b) purely so session restore can
    // rebuild the RestoredTabSource.ArchiveSource directly instead of re-listing (opening and
    // scanning every entry of) the whole archive synchronously during AppState init. Not used for
    // anything else — display/filtering never reads it.
    val archiveCandidate: ZipLogCandidate? = null,
    // Session-only, like `tailing` above — never persisted (see AutosaveCodec.persistedSnapshot,
    // which deliberately omits this field) and always resets to LogSearchState.EMPTY on relaunch.
    val search: LogSearchState = LogSearchState.EMPTY,
    // The legacy `search` field above remains a projection of the focused slot for existing
    // diagnostics and callers. All new behavior reads/writes these stable per-scope slots.
    val searches: LogSearchSessions = LogSearchSessions(),
    val searchMode: SearchMode = SearchMode.FILTERED,
    val focusedSearchScope: SearchScope = SearchScope.FILTERED,
    // Per-row "time since X" gutter column (ui/LogViewer.kt's LogRow, utils/LogTime.kt) — a
    // per-TAB toggle (not a global AppSettings field: it's a working-set choice for whatever log
    // you're currently staring at, same category as showUnfiltered/expanded/manualBlocks, not a
    // standing preference every tab should inherit). Off by default, like showRowNumbers — it
    // consumes horizontal space and is a power-user column, not something every session needs.
    // Persisted in the tab token (AutosaveCodec.tabToken/tabShellFromToken), appended last so old
    // tab tokens still parse. Toggled via AppState.toggleTimeDelta from a toolbar button, not
    // Settings — see LogViewer.kt's toolbar.
    val showTimeDelta: Boolean = false,
    // Session-only, like `tailing`/`search` above — NEVER persisted. Deliberately absent from
    // AutosaveCodec's persistedSnapshot()/tabToken()/tabShellFromToken() (see those functions'
    // comments) — a right-click investigation aid for the CURRENT session, not a standing
    // preference, so it always resets to null on relaunch/tab-reopen. If you're adding a field to
    // this token later and reflexively including every LogTab field, this one is the deliberate
    // exception: do not add it there.
    val tidMap: TidMapState? = null,
    // Whether this tab shows resolved process names in place of numeric pids, and for which pids.
    // Both are PER-TAB: two tabs open side by side in compare mode are usually two different logs
    // with two different sets of processes, so turning names on in one has no business changing the
    // other. AppSettings.showProcessNamesInNewTabs decides only what a NEWLY opened tab starts at;
    // every action afterwards (the toolbar toggle, the row context menu) touches one tab.
    //
    // Session-only, like tidMap/search/tailing above, for the same reason the pick set below is —
    // see its doc. A restored tab starts from the setting again.
    val processNameMode: ProcessNameMode = ProcessNameMode.OFF,
    // Which pids show a resolved process name (LogAnalysis.processNames) in MANUAL mode
    // ([processNameMode]) — session-only, like tidMap/search/tailing above, and
    // deliberately absent from AutosaveCodec's persistedSnapshot()/tabToken()/tabShellFromToken().
    // Unlike those, this one is NOT just "not worth persisting" — it would be actively WRONG to
    // persist: pids are recycled by the OS and are not stable across process runs (or even across
    // two loads of the same file, if it's re-tailed from a live device), so a pid saved from this
    // session could silently name a completely different process the next time the app opens. An
    // empty pick set after restart is the correct, if unexciting, consequence — the UI that offers
    // picking (ui/App.kt's per-row context menu, ui/LogViewer.kt's toolbar popup, Settings) makes
    // clear that nothing is currently picked rather than presenting it as broken. Picking a pid
    // (AppState.showProcessNameForPid) always switches processNameMode to MANUAL, so this field is
    // meaningful only in that mode; OFF/ALL ignore it entirely.
    val manualProcessNamePicks: Set<Int> = emptySet(),
    // The video (if any) attached to this tab (ui/AppState.kt's attachVideoToActiveTab/
    // attachVideoFromZip) — a screen recording bundled alongside this tab's log, linked through a
    // portable capture timeline or at most one VideoAnchor. Persisted (AutosaveCodec.tabToken/tabShellFromToken), appended last
    // so old tab tokens still parse. Unlike tidMap/search/tailing above, this DOES survive a
    // restart — re-attaching a multi-hundred-MB recording by hand every launch would defeat the
    // point of it being attached at all.
    val attachedVideo: VideoAttachment? = null,
    // A transport/UI preference for this process only. Keeping it out of AutosaveCodec means a
    // restored session never unexpectedly scrolls the log while a recording starts playing.
    val videoFollowLog: Boolean = false,
    // Source format is session/persistence metadata rather than a property of an individual row.
    // Appended here to preserve every existing LogTab(...) call site and old autosave tokens.
    val logFormat: LogFormat = LogFormat.LOGCAT,
    // The auto-export note-file decision for this tab, once made: a bare filename (no directory)
    // inside activeNotesDir(). null means "not yet decided" — AppState.resolveNoteTarget falls
    // through to its fingerprint-based name search, and the first annotation edit prompts before
    // ever writing, in case a same-named `<base>_analysis.md` already exists from an unrelated
    // session. Every path that establishes ownership of a note file (openNoteFile, loadAnnotationsFrom,
    // saveAnalysis when it lands in activeNotesDir()) sets this so later edits keep exporting to the
    // same file instead of drifting back to the default name. Persisted (AutosaveCodec.tabToken/
    // tabShellFromToken/persistedSnapshot), appended last so old tab tokens still parse — without
    // persistence, a restart would forget the decision and silently overwrite the protected file
    // again. Name-only (not an absolute path) so the pin survives a pickSaveFolder directory change;
    // the accepted residual risk is that a pre-existing same-named file in the NEW directory is then
    // overwritten without a prompt.
    val noteTargetName: String? = null,
    // On-demand message-composition histogram (utils/MessageTemplates.kt), computed only when
    // the filter panel's "Log composition" section (ui/FilterPanel.kt) is expanded — see
    // MessageCompositionState's own doc for why this is a sealed variant rather than a nullable
    // histogram. Session-only, like tidMap/search/tailing above: deliberately absent from
    // persistedSnapshot()/tabToken()/tabShellFromToken() (AutosaveCodec.kt) — it is derived data,
    // and a multi-second recompute on the next expand is cheaper than tying the autosave format
    // to this histogram's shape. TailCoordinator folds newly tailed lines in only when this is
    // already Computed for the tab (see appendTailedLines) — a tail flush never triggers the
    // initial scan and never discards one.
    val messageComposition: MessageCompositionState = MessageCompositionState.NotComputed,
    // Display-time fallback rows for LogRef blocks whose sourceEntries is null (an .ann saved
    // before Change 2a's materializeLogRefs existed) AND whose ids aren't in rmap (no log
    // attached, or a different log). Recovered by parsing the paired .md sibling file
    // (utils/NoteMarkdownRecovery.kt) when AppState.openNoteFile restores the annotations, keyed
    // by AnnBlock.LogRef.id. Deliberately transient: rebuilt fresh on every note open rather than
    // persisted, so it is NOT written to AutosaveCodec in any form (no tabToken/tabShellFromToken/
    // persistedSnapshot entry) — see AnnBlock.LogRef.resolveRows for the precedence this feeds.
    val recoveredNoteRows: Map<String, List<LogEntry>> = emptyMap(),
    // Optional absolute R8/ProGuard mapping selected for this tab. Persisted as the final
    // append-only tab-token field; retraced output is deliberately transient and never stored.
    val retraceMappingPath: String? = null,
    // Session-only row-to-video mapping for an imported portable capture. Autosave persists only
    // VideoAttachment.captureSourcePath/captureOffsetMs; restore reparses that compact descriptor
    // after the log rows exist instead of embedding millions of mapping rows in the tab token.
    val captureTimeline: CaptureTimeline? = null,
    // A tab pins the exact profile definition used to interpret its records. This protects an
    // investigation from later edits/removal of the global profile and is append-only in autosave.
    val logFormatProfileId: String? = null,
    val logFormatProfileSnapshot: String? = null,
    val logFormatDiagnostics: List<String> = emptyList(),
    val logCapabilities: Map<LogCapability, LogCapabilityStatus> = emptyMap(),
    val profileFieldNames: Set<String> = emptySet(),
    val profileClockSignature: String? = null,
    /** Profile column headers are kept even for empty files so exporters can produce a header row. */
    val profileDisplayColumns: List<LogDisplayField> = emptyList(),
    val logSections: List<LogFileSection> = emptyList(),
    val selectedLogSectionId: String? = null,
    val logSectionViews: Map<String, LogSectionViewState> = emptyMap(),
    /** Last inspected message; transient, independent of toggling a row out of the selection. */
    val inspectedRecordId: Int? = null,
    /** Native DLT presentation only; the profile and canonical record remain pinned to the tab. */
    val dltSplitIdentifiers: Boolean = false,
    /** Status of a TCP or script capture. Its recording restores as an ordinary file tab. */
    val streamCaptureStatus: String? = null,
    /** Restored from the script log's adjacent timing file when its linked video uses it. */
    val scriptLogReceiptTiming: com.indagium.capture.ScriptLogReceiptTiming? = null,
    // Links this tab to a live capture recording session (ui/CaptureCoordinator.kt), if it's the
    // tab streaming one. Session-only, like tailing/search/tidMap above — deliberately ABSENT from
    // AutosaveCodec's tabToken()/tabShellFromToken()/persistedSnapshot(). A capture cannot survive
    // a restart (adb is gone), and the log file at sourcePath restores as an ordinary tab anyway,
    // which is the correct outcome — the recording is over. If you're adding a field to those
    // functions later and reflexively including every LogTab field, this one is the deliberate
    // exception, same as tidMap/manualProcessNamePicks/recoveredNoteRows above: do not add it there.
    val captureSessionId: String? = null,
    // Session-only marker for the home tab (ui/HomeScreen.kt), opened by the tab strip's `+`
    // button or automatically by AppState.ensureHomeTab when nothing else is open. Doubles as the
    // device-capture launcher's tab — the left half is "Open a log", the right half is
    // ui/CaptureLauncher.kt's HomeCaptureSection — so starting a capture from it still closes
    // it via closeCaptureLauncherTabs(), same as the old standalone "New capture" tab. Appended
    // after the capture-session field and deliberately omitted from AutosaveCodec so an empty home
    // tab never reappears after relaunch — a fresh one opens on demand instead (ensureHomeTab).
    val isCaptureLauncher: Boolean = false,
    // Remembers which recorder session a STOPPED capture tab came from, so Export/Screenshot/
    // Mirror can still find it after captureSessionId is cleared on Stop (AppState.
    // attachFinalizedCapture). Unlike captureSessionId, this deliberately survives past Stop for
    // the tab's whole lifetime — it is what lets the strip keep offering "Save ZIP"/"Open folder"
    // on a finished capture instead of going silently unreachable. attachedVideo.captureSourcePath
    // (set by the same function) was considered as a substitute so this field wouldn't be needed,
    // but it is null whenever the session recorded no video — a video-off capture would then have
    // no way to find its session at all — so this field exists instead. Session-only, same
    // exception as captureSessionId immediately above: deliberately ABSENT from AutosaveCodec's
    // tabToken()/tabShellFromToken()/persistedSnapshot(). Do not add it there.
    val captureSourceSessionId: String? = null,
    // Session-only generation for the inputs behind messageComposition. AppState.upTab increments
    // it whenever log rows or stack-trace groups are replaced; TailCoordinator advances it while
    // incrementally folding a tail batch. It intentionally stays out of autosave because restored
    // rows are new inputs and must receive a fresh scan. Appended last to preserve positional
    // LogTab construction.
    val messageCompositionRevision: Long = 0,
    // Session-only: set when the live capture's log view was paused at critical heap pressure
    // (TailCoordinator.pauseTailing) to the number of rows the tab held at that moment; null when
    // the view is complete. Recording continues on disk while paused, so this tab is then a strict
    // PREFIX of the capture's own row index. It stays set after Stop so the strip can say the view
    // is truncated (the finalized archive, which reads the session files, is complete). Like
    // tailing/search/tidMap above it is deliberately ABSENT from AutosaveCodec's persistedSnapshot()/
    // tabToken()/tabShellFromToken(): a restored tab reopens sourcePath from disk, i.e. the whole
    // log. Do not add it there. Appended last to preserve positional LogTab construction.
    val tailPausedAtRow: Int? = null,
    // Session-only: set on a capture tab an AI test run opened for one of its lanes (ui/AppState.startLaneCapture). Such a tab is a
    // real capture tab (logcat tail, mirror, Mark issue, Save ZIP) but it is NOT "the live capture": the manual one-capture rule,
    // the launcher and the device AI tools ignore it, and a per-device guard keeps it apart from manual captures. It stays set after
    // the lane ended and the capture stopped. Deliberately ABSENT from AutosaveCodec like captureSessionId: a restored tab is just
    // an ordinary (stopped) capture tab. Do not add it there. Appended last to preserve positional LogTab construction.
    val testLane: TestLaneTabRef? = null,
    // Durable pointer to the capture archive/descriptor that supplied this tab. Unlike the
    // recorder session id, this survives restart so imported captures retain their stopped
    // snapshot controls even when they have no video attachment. The archive remains the source
    // of truth; this path reopens its descriptor and app-local snapshot cursor.
    val captureArchivePath: String? = null,
    // Choices used to migrate pre-snapshot LogRefs after a restored tab's rows and analysis have
    // loaded. Session-only: restoration captures them before asynchronous parsing, then clears
    // this field once migration completes. Never serialize it.
    val pendingLegacyLogRefPreferences: LegacyLogRefPreferences? = null,
    // Runtime-only residency. Appended to preserve positional LogTab construction, and deliberately
    // omitted from tab tokens: restore always creates an unloaded shell.
    val contentState: TabContentState = TabContentState.LOADED,
    val contentLoadError: String? = null,
    // Null means inherit the global error-row style until the first local edit. Reset removes the
    // override. Serialized in the append-only final tab-token field.
    val errorHighlightStyle: ErrorHighlightStyle? = null,
    /** True when the tab's CSV schema comes from profile projections, including an empty schema. */
    val profileProjectionSchemaPresent: Boolean = false,
    /** Number of physical source lines parsed so tail batches retain absolute line provenance. */
    val profileSourceLineCount: Long? = null,
    /** Transient explanation when a saved filter used fields unavailable in this profile. */
    val filterNormalizationNotice: String? = null,
    /**
     * Session-only: profile ids that tied when the format was detected, so the tab can offer a chooser.
     * Deliberately absent from AutosaveCodec; a restored tab never asks again.
     */
    val logFormatCandidateIds: List<String> = emptyList(),
    /**
     * Set only on a shared-note HOST: a note-only tab (no rows, no source file) that several ordinary tabs write into
     * (see [SharedNoteInfo]). Hosts live in AppState.sharedNoteHosts, never in AppState.tabs. Persisted in the tab token
     * (AutosaveCodec), appended last.
     */
    val sharedNote: SharedNoteInfo? = null,
    /**
     * On an ordinary tab: null shows the tab's own note in its Notes tile, otherwise the id of the shared-note host
     * whose note it shows. Persisted in the tab token (AutosaveCodec), appended last; a restored id whose host no
     * longer exists falls back to null.
     */
    val notesView: String? = null,
    /**
     * The filter as the user left it, kept while capability normalization has trimmed criteria (tag, PID/TID, level) from
     * [filter] because the loaded rows lack those fields. It applies only while [filter] is still what trimming that held
     * filter produces: the next load that has the fields restores the criteria, and any edit of [filter] since makes the
     * held criteria stop applying (see AppState.filterForPublishedRows). Persisted in the tab token (AutosaveCodec),
     * appended last; null on a tab that has nothing held.
     */
    val heldFilterCriteria: Filter? = null,
    /**
     * Closed logs that this tab's OWN (private) note cites by [AnnBlock.LogRef.sourceTabId], with the path and profile snapshot
     * needed to reopen them. A shared note keeps these in [SharedNoteInfo]; this is the same record for a note that stopped being
     * shared (its citations move to the recipient's private note) or that cites a log closed since. Opening a matching file
     * rebinds the citations to the new tab and drops the entry. Persisted in the tab token (AutosaveCodec), appended last.
     */
    val noteClosedSources: List<SharedNoteClosedSource> = emptyList(),
    // In a notes-only workspace, explicit citations that were local to the imported note.
    // Locate log can make these citations local again after the user verifies a replacement file.
    val importedLocalCitationBlockIds: Set<String> = emptySet(),
    /**
     * Runtime-only, never serialized (a restored tab reparses and records it again): the byte length of [sourcePath] measured
     * BEFORE the parse that made this tab's rows read it. Starting a tail may treat the file's unfinished last line as the one the
     * tab's last row shows only while the file still has this length (see IncrementalProfileParser.forFile). Null when unknown.
     * Appended last.
     */
    val profileSourceByteLength: Long? = null,
    /** Runtime JSON framing for a tail whose startup scan was interrupted. */
    val jsonTailState: JsonTailState? = null,
    /** Identity for sources that cannot be reopened by file path. Shell copies and restores retain it. */
    val sourceInstanceId: UUID = UUID.randomUUID(),
    /**
     * Runtime-only, never serialized (a restore sets it again): this tab was restored from an autosave that predates
     * [archiveCandidate] and its `!` path names an archive entry, whose candidate metadata arrives with its first load. Until then
     * a `!` in [sourcePath] says nothing about whether the file is plain, so the restore (which looked, once) records the answer
     * here. Appended last.
     */
    val legacyArchiveEntry: Boolean = false,
)

/** A shared note's name, members, and sources for reopening closed tabs. */
data class SharedNoteInfo(
    val id: String,
    val name: String,
    val memberTabIds: List<String> = emptyList(),
    val closedMembers: List<SharedNoteClosedSource> = emptyList(),
    val createdAtMs: Long = 0L,
    val closedReferenceSources: List<SharedNoteClosedSource> = emptyList(),
)

/** Identifies a cited file and profile, or an existing tab instance when the source has no plain file. */
data class SharedNoteClosedSource(
    val tabId: String,
    val filename: String,
    val sourcePath: String?,
    val logFormatProfileSnapshot: String? = null,
    val sourceInstanceId: UUID? = null,
)

internal const val SHARED_NOTE_ID_PREFIX = "shared-"

/** Copy presentation preferences captured when a legacy note is opened/restored. */
data class LegacyLogRefPreferences(
    val copyRowNumber: Boolean,
    val showRowNumbers: Boolean,
    val copyPidTid: Boolean,
    val copyPidAsName: Boolean,
)

/** Resolves a tab's nullable override against the current global default. */
internal fun LogTab.effectiveErrorHighlightStyle(global: ErrorHighlightStyle): ErrorHighlightStyle =
    errorHighlightStyle ?: global

fun LogTab.searchFor(scope: SearchScope): LogSearchState = searches[scope]

fun LogTab.withSearch(scope: SearchScope, value: LogSearchState): LogTab {
    val nextSessions = searches.with(scope, value)
    return copy(
        searches = nextSessions,
        search = if (focusedSearchScope == scope) nextSessions[scope] else search,
    )
}

fun LogTab.withFocusedSearchScope(scope: SearchScope): LogTab = copy(
    focusedSearchScope = scope,
    search = searches[scope],
)

/** Which lane of which AI test run opened a capture tab. */
data class TestLaneTabRef(val runId: String, val laneId: String)

/** Whether [cached] (a note's row, possibly restored from a `.ann` token, which carries no
 *  [LogEntry.dayOfYear]) is still this tab's row with the same id. The date is ignored so notes saved
 *  before rows carried one keep matching their tab. */
fun LogTab.hasSameRow(cached: LogEntry): Boolean {
    val live = rmap[cached.id] ?: return false
    return live == cached || live.copy(dayOfYear = cached.dayOfYear) == cached
}

/**
 * The single, shared way to get the log rows a LogRef block should display. Was duplicated as
 * `block.sourceEntries ?: block.logIds.mapNotNull { tab.rmap[it] }` at four call sites (Filter.kt's
 * appendLogRefBlock, AnnotationHtml.kt's appendLogRefHtml, and two spots in AnnotationPanel.kt) —
 * collapsed here so the precedence only has to be right in one place. Order matters:
 * 1. [AnnBlock.LogRef.sourceEntries] — baked in at save time (Annotations.materializeLogRefs), the
 *    fastest and most trustworthy source when present.
 * 2. The tab's live [LogTab.rmap] when it owns the citation's rows. Explicit references to other
 *    tabs cannot use the owner's row IDs, which can overlap with the cited source's IDs.
 * 3. [LogTab.recoveredNoteRows] — a display-time fallback rebuilt by parsing the note's paired .md
 *    (see utils/NoteMarkdownRecovery.kt) for old .ann files saved before sourceEntries existed,
 *    opened into a tab with no matching log.
 */
fun AnnBlock.LogRef.resolveRows(tab: LogTab): List<LogEntry> {
    sourceEntries?.let { return it }
    if (sourceTabId == null || sourceTabId == tab.id) {
        val rows = logIds.mapNotNull { tab.rmap[it] }
        if (rows.isNotEmpty()) return rows
    }
    return tab.recoveredNoteRows[id].orEmpty()
}

/**
 * A single, non-nesting group in the saved-filter library.
 *
 * Filters with a null [SavedFilter.folderId] live at the library root. Folder ids are kept as
 * metadata on filters instead of embedding child collections so moves and ordering stay cheap and
 * old flat saved-filter data remains source-compatible.
 */
data class SavedFilterFolder(
    val id: String,
    val name: String,
)

data class SavedFilter(
    val id: String, val name: String,
    val levels: Set<LogLevel>, val activeTags: Set<String>,
    val kwText: String, val kwRegex: Boolean, val mode: FilterMode,
    val excludeTags: Set<String>, val excludeKw: String, val excludeKwRegex: Boolean,
    val highlighters: List<Highlighter>, val seqOn: Boolean,
    val kwInTag: String = "", val kwInTagRegex: Boolean = false,
    val pkgPrefixes: Set<String> = emptySet(), val pidTidFilter: String = "",
    val sequences: List<SequenceDef> = emptyList(),
    val messageRules: List<MessageRule> = emptyList(),
    val excludePkgPrefixes: Set<String> = emptySet(),
    val kwHighlightEnabled: Boolean = true,
    val kwHighlightColor: Color = DEFAULT_KEYWORD_HIGHLIGHT_COLOR,
    val folderId: String? = null,
    val favorite: Boolean = false,
)

// ── Settings ───────────────────────────────────────────────────────
enum class AnnotationLogBlockStyle { INDENTED, JIRA_JAVA, JIRA_CLOUD }

/** Clipboard representation for the annotation document's main Copy action. */
enum class AnnotationCopyFormat(val label: String) {
    JIRA_CLOUD("Jira Cloud"),
    JIRA_WIKI("Jira wiki"),
    MARKDOWN("Markdown"),
    HTML("HTML"),
    TEAMS("Microsoft Teams"),
}

// What Ctrl/Cmd+F does. FIND_BAR (the default) opens the non-destructive in-view Find bar
// (AppState.openSearch, ui/SearchBar.kt); TAGS/KEYWORD_REGEX instead focus the corresponding
// filter input via FilterPanel's tab-scoped filter-search request (see FilterSearchRequest) —
// MESSAGE_RULE is a third such input, still routable via that request/AI tooling, just no longer
// offered in the Settings selector (see SettingsDialog's "Ctrl/Cmd+F opens" control).
enum class CtrlFTarget { TAGS, MESSAGE_RULE, KEYWORD_REGEX, FIND_BAR }

/** The execution protocol behind an AI profile. Secrets never belong in [AppSettings]. */
enum class AiProviderKind(val label: String, val usesHttpEndpoint: Boolean, val usesApiKey: Boolean) {
    OPENAI_COMPATIBLE("OpenAI-compatible", true, true),
    OPENAI_API("OpenAI API", true, true),
    ANTHROPIC_API("Anthropic API", true, true),
    CODEX_ACCOUNT("Codex account", false, false),
    CLAUDE_CODE_ACCOUNT("Claude Code account", false, false),
}

/** Non-secret provider configuration. API keys and account credentials never belong in AppSettings. */
data class AiProviderProfile(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val model: String,
    val selected: Boolean = false,
    val remoteDisclosureAcknowledged: Boolean = false,
    // Trailing default keeps existing constructors and serialized profiles compatible.
    val kind: AiProviderKind = AiProviderKind.OPENAI_COMPATIBLE,
    /** Optional absolute path to the Codex or Claude Code executable used by account profiles. */
    val executablePath: String = "",
    /** Optional Codex reasoning effort; blank preserves the selected model's default. */
    val reasoningEffort: String = "",
)

/** A workflow's last provider/model/effort choice. Profile credentials are never stored here. */
data class WorkflowAiSelection(
    val profileId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    /** True only when the user chose this model from a provider catalog, not when they typed a custom id. */
    val modelWasDiscovered: Boolean = false,
)

const val DEFAULT_LM_STUDIO_PROFILE_ID = "lm-studio"

// A multi-step investigation (gathering filtered evidence across several tool calls, then writing
// a note back) can plausibly need dozens of MCP tool calls, especially against a small local
// model that re-checks evidence cautiously.
const val DEFAULT_AI_MAX_TOOL_ROUNDS = 100
const val MIN_AI_MAX_TOOL_ROUNDS = 1
const val MAX_AI_MAX_TOOL_ROUNDS = 500

fun defaultAiProviderProfile(): AiProviderProfile = AiProviderProfile(
    id = DEFAULT_LM_STUDIO_PROFILE_ID,
    displayName = "LM Studio (local)",
    baseUrl = "http://127.0.0.1:1234/v1",
    model = "",
    selected = true,
)

fun defaultOpenAiApiProfile(): AiProviderProfile = AiProviderProfile(
    id = "openai-api",
    displayName = "OpenAI API",
    baseUrl = "https://api.openai.com/v1",
    model = "",
    kind = AiProviderKind.OPENAI_API,
)

fun defaultAnthropicApiProfile(): AiProviderProfile = AiProviderProfile(
    id = "anthropic-api",
    displayName = "Anthropic API",
    baseUrl = "https://api.anthropic.com",
    model = "",
    kind = AiProviderKind.ANTHROPIC_API,
)

fun defaultCodexAccountProfile(): AiProviderProfile = AiProviderProfile(
    id = "codex-account",
    displayName = "Codex account",
    baseUrl = "",
    model = "",
    kind = AiProviderKind.CODEX_ACCOUNT,
)

fun defaultClaudeCodeAccountProfile(): AiProviderProfile = AiProviderProfile(
    id = "claude-code-account",
    displayName = "Claude Code account",
    baseUrl = "",
    model = "",
    kind = AiProviderKind.CLAUDE_CODE_ACCOUNT,
)

fun defaultAiProviderProfile(kind: AiProviderKind): AiProviderProfile = when (kind) {
    AiProviderKind.OPENAI_COMPATIBLE -> defaultAiProviderProfile()
    AiProviderKind.OPENAI_API -> defaultOpenAiApiProfile()
    AiProviderKind.ANTHROPIC_API -> defaultAnthropicApiProfile()
    AiProviderKind.CODEX_ACCOUNT -> defaultCodexAccountProfile()
    AiProviderKind.CLAUDE_CODE_ACCOUNT -> defaultClaudeCodeAccountProfile()
}

/** Optional per-registered-source-folder description/README, surfaced via get_project_info. */
data class SourceFolderInfo(
    val description: String = "",
    val readmePath: String? = null,
)

/** Explicit description of a custom logging API understood by source indexing. */
data class SourceWrapperRule(
    val ownerType: String,
    val methodName: String,
    val tagArgumentIndex: Int = 0,
    val messageArgumentIndex: Int = 1,
    val throwableArgumentIndex: Int? = null,
)

/** User-owned source logging configuration. The folder-to-configuration assignment lives in [AppSettings]. */
data class SourceLogConfiguration(
    val id: String,
    val name: String,
    val wrapperRules: List<SourceWrapperRule> = emptyList(),
)

/** One ordered whole-word replacement applied when a note is copied. */
data class CopyMaskRule(
    val target: String = "",
    val replacement: String = "",
)

const val MIN_INTERFACE_SCALE_PERCENT = 80
const val MAX_INTERFACE_SCALE_PERCENT = 200
const val DEFAULT_INTERFACE_SCALE_PERCENT = 100

/** Non-secret preferences for the on-device dictation feature. The downloaded model is discovered
 * from [com.indagium.ui.DesktopStorage.voiceModelsDir], so no machine-specific model path is saved. */
enum class VoiceRecognitionEngine(val label: String) {
    WHISPER("Local Whisper"),
    APPLE_SPEECH("Apple Speech"),
    WINDOWS_SPEECH("Windows Speech"),
}

data class VoiceInputSettings(
    val translateToEnglish: Boolean = true,
    /** `auto` uses Whisper's language detection. The three defaults are always kept available. */
    val recognitionLanguageCodes: List<String> = listOf("auto", "uk", "en"),
    val selectedRecognitionLanguageCode: String = "auto",
    /** A catalog identifier, not a filesystem path. */
    val modelId: String = "whisper-base",
    /** Whisper stays the cross-platform private default; OS engines are opt-in. */
    val recognitionEngine: VoiceRecognitionEngine = VoiceRecognitionEngine.WHISPER,
)

/** On-device spelling and grammar suggestions for English prose fields. */
data class ProofreadingSettings(
    val enabled: Boolean = true,
    val language: String = "en-US",
    /** User vocabulary shared by every proofreading editor; normalized on edit and JSON decode. */
    val vocabulary: List<String> = emptyList(),
)

/** Default red used to tint parsed Error-level log rows: the Error level's own colour. */
val DEFAULT_ERROR_HIGHLIGHT_COLOR: Color = LogLevel.E.defaultColor

/** Appearance of parsed Error-level log rows. A tab may override the global setting. */
data class ErrorHighlightStyle(
    val enabled: Boolean = true,
    val color: Color = DEFAULT_ERROR_HIGHLIGHT_COLOR,
    val backgroundEnabled: Boolean = true,
    val textColor: Color? = null,
    val fontFamily: String? = null,
    val bold: Boolean? = null,
    val italic: Boolean? = null,
)

/** Linux-only AWT FileDialog backend preference. Changes take effect after restarting Indagium. */
enum class LinuxFilePickerMode(val label: String) {
    AUTOMATIC("Automatic"),
    NATIVE_GTK("Native GTK"),
    COMPATIBILITY_X11("Compatibility X11"),
}

/** How the home tab's Recent files section lays out its entries — grid of [RecentGridCard]s or a
 *  flat list of [RecentListRow]s (see ui/HomeScreen.kt). Persisted so the choice survives restart;
 *  JSON form only, same rule as the other settings-JSON-only fields in [AppSettings]. */
enum class HomeRecentsLayout {
    GRID,
    LIST,
}

/** Which diagrams the New tab's Diagrams section lists: the ones without a source log ("ticket"), the ones with one, or all. Stored by
 *  name in the settings JSON only, so a new value goes last. */
enum class HomeDiagramSegment {
    NO_TICKET,
    TICKET,
    ALL,
}

/** How the New tab's Diagrams section shows its diagrams: one row each ([LIST], the default) or cards with a preview image ([GRID]). Stored by
 *  name in the settings JSON only, so a new value goes last. */
enum class HomeDiagramsView {
    LIST,
    GRID,
}

data class AppSettings(
    val theme: ThemePreset = ThemePreset.LIGHT,
    val fontSize: Int = 12,
    /** Scales the entire Compose interface relative to the platform's density and font scale. */
    val interfaceScalePercent: Int = DEFAULT_INTERFACE_SCALE_PERCENT,
    val fontMono: Boolean = true,
    /** Optional named system families. Null means the platform default UI font / fontMono log font. */
    val interfaceFontFamily: String? = null,
    val logFontFamily: String? = null,
    /** User-created colors shared by match and foreground pickers, stored as #AARRGGBB. */
    val highlighterCustomColors: List<String> = emptyList(),
    /** Palette presentation: 5 uses paged 5x5; 10 shows a scrollable 10-column palette. */
    val highlighterPaletteColumns: Int = 5,
    /** Whether shared highlighter color pickers show the HSV/HEX custom editor. JSON-only. */
    val highlighterCustomColorEditorExpanded: Boolean = true,
    // UI label "Analysis artifacts folder" — the key is kept exactly as-is so a user who already
    // configured this (e.g. "…/bug_analysis") keeps that folder unchanged. Effective path is this
    // when set, else <saveRootDir>/analysis — see ui/AppState.effectiveAnalysisDir.
    val defaultSaveDir: String? = null,
    val mostUsedTagLimit: Int = 5,
    val filterListRows: Int = 5,
    val visibleTabLimit: Int = 8,
    val autoExportNotes: Boolean = true,
    val autoSaveFilters: Boolean = true,
    val annotationLogBlockStyle: AnnotationLogBlockStyle = AnnotationLogBlockStyle.JIRA_JAVA,
    val numberAnnotationBlocks: Boolean = false,
    // When enabled, non-empty text/caption fields in the Notes panel show their rendered
    // Markdown inline. Clicking a rendered field opens the shared rich editor; empty fields stay
    // editable so creating a note never requires an extra click. JSON-only (see AutosaveCodec),
    // with a default-on migration for existing settings snapshots.
    val renderAnnotationMarkdownInline: Boolean = true,
    val annotationPrefixLabel: String = "From",
    // Neighbouring row references from the same file print one source line, above the first of them, instead of one each.
    // JSON form ONLY.
    val groupNoteSourceLines: Boolean = true,
    val navScrollMargin: Int = 5,
    val logRowWrapLimitChars: Int = 480,
    val autoLogRowWrap: Boolean = true,
    // MCP/debug control server (see debug/ControlServer.kt). Settings-driven on/off — separate
    // from the ephemeral INDAGIUM_DEBUG_CONTROL env var / -Dindagium.debugControl override, which
    // never persists into this setting (see AppState.startControlServerForThisSessionOnly).
    val mcpControlEnabled: Boolean = false,
    val mcpControlPort: Int = 8991,
    // Some issue trackers (e.g. certain Jira instances) reject comments containing the literal
    // word "java" outside a code block. This masks a configurable whole word when copying a
    // note's Markdown — the {code:java}/{code} fence markers are never touched.
    val maskWordOnCopy: Boolean = false,
    /**
     * Legacy single-rule fields. Keep these so their established autosave token positions stay
     * readable; new settings use [copyMaskRules] instead.
     */
    val maskWordTarget: String = "java",
    val maskWordReplacement: String = "j*ava",
    // An expanded crash/stack-trace group's member rows only get a thin left-edge stripe by
    // default (see LogRow's groupColor drawBehind) — the header alone gets the full red
    // background+text tint. Enabling this extends that full tint to every row in the group.
    val highlightEntireCrashGroup: Boolean = false,
    // FIND_BAR (the default) routes Ctrl/Cmd+F to the non-destructive in-view Find bar
    // (ui/SearchBar.kt, AppState.openSearch); TAGS/KEYWORD_REGEX instead focus the corresponding
    // filter input (see CtrlFTarget's own doc comment). Both respect openUnfilteredOnCtrlF below.
    val ctrlFTarget: CtrlFTarget = CtrlFTarget.FIND_BAR,
    val openNewFilesWithUnfiltered: Boolean = false,
    /** When enabled, Ctrl/Cmd+F first reveals the active tab's Original panel, regardless of what
     *  [ctrlFTarget] then does with it — Find bar included (it renders over the Filtered panel in
     *  that split, see LogViewer.kt). Single-tab mode only: compare mode has no Original/Filtered
     *  split for one tab to reveal (see App.kt's onFocusFilterSearch). */
    val openUnfilteredOnCtrlF: Boolean = false,
    /** Default scope behavior for normal Find openings. JSON-only migration-safe setting. */
    val searchScopeBehavior: SearchScopeBehavior = SearchScopeBehavior.FILTERED,
    /** Last mode explicitly chosen by the user, shared by new tabs and persisted globally. */
    val lastManualSearchMode: SearchMode = SearchMode.FILTERED,
    /** Keep the existing Filtered-to-Original selection/scroll mirroring when split. */
    val syncSplitPanelSelectionAndScroll: Boolean = true,
    // Source roots scanned by SourceIndexer to resolve a log line back to the Log/Timber call site
    // that could have emitted it (source/SourceIndexer.kt, SourceIndexManager.reindexSources). Trailing with
    // a default so old settings tokens (without this field) still parse — see settingsFromToken.
    val sourceFolders: List<String> = emptyList(),
    // Optional per-folder description/README, keyed by the folder's absolute path (a side-map so
    // sourceFolders itself stays a plain List<String> for every existing consumer). Exposed to the
    // AI/MCP via get_project_info (IndagiumToolOperations.getProjectInfoRoute). Trailing with a
    // default so old settings tokens (without this field) still parse — see settingsFromToken.
    val sourceFolderInfo: Map<String, SourceFolderInfo> = emptyMap(),
    // Custom source logging APIs. Configurations are assigned to registered source folders through
    // sourceFolderConfigurationIds so different modules can use different logging conventions.
    val sourceLogConfigurations: List<SourceLogConfiguration> = emptyList(),
    val sourceFolderConfigurationIds: Map<String, List<String>> = emptyMap(),
    // Bounded wrapper discovery applies to every registered source folder. It is separate from
    // explicit per-module configurations because folders without wrappers simply discover none.
    val sourceAutoDiscoveryEnabled: Boolean = true,
    // Command template used by SourceCodeDialog's "Open" button to jump to the log call line in an
    // external editor, e.g. "idea --line {line} {file}" or "code -g {file}:{line}" — see
    // AppState.openInEditor. Blank (the default) means auto-detect a common editor CLI, falling
    // back to Desktop.open(). Trailing with a default so old settings tokens still parse.
    val editorCommand: String = "",
    // Selects which editor openInEditor uses: "" / "auto" = auto-detect the first installed editor
    // from the catalog (see AppState's EditorPreset/EDITOR_CATALOG); an EditorPreset.id picks that
    // specific detected app; "custom" uses [editorCommand] verbatim. Trailing with a default so old
    // settings tokens (without this field) still parse — AutosaveCodec applies a migration default
    // there instead (blank stays "auto", a non-blank editorCommand becomes "custom").
    val editorChoice: String = "",
    // API keys stay in AppState's session-only credential store and are never serialized.
    val aiProviderProfiles: List<AiProviderProfile> = listOf(defaultAiProviderProfile()),
    // Caps tool-call round trips per AI request (see AiAgentRunner). Trailing with a default so
    // old settings tokens (without this field) still parse - see settingsFromToken.
    val aiMaxToolRounds: Int = DEFAULT_AI_MAX_TOOL_ROUNDS,
    // Dictation runs entirely on-device and has no provider credential or endpoint setting.
    // Trailing default keeps older settings snapshots compatible.
    val voiceInput: VoiceInputSettings = VoiceInputSettings(),
    /** Ordered copy-mask rules. An empty list intentionally means no replacements. */
    val copyMaskRules: List<CopyMaskRule> = listOf(CopyMaskRule("java", "j*ava")),
    // (SEC-1) The control server's CORS block previously installed unconditionally with
    // anyHost() — any web page open in the user's browser could issue cross-origin requests to
    // 127.0.0.1:<mcpControlPort>. Bearer-token auth already blocks anything unauthenticated, but
    // CORS is defense-in-depth on top of that: off by default, opt-in for the (uncommon) case of a
    // browser-based MCP inspector. Trailing with a default so old settings tokens still parse.
    val mcpAllowBrowserClients: Boolean = false,
    // When enabled, LogViewer renders a left gutter with each row's original (parse-order) row
    // number. The number is the entry's id, so it stays fixed when the view is filtered/folded and
    // cross-references the full file. Off by default. Trailing with a default so old settings tokens
    // (without this field) still parse.
    val showRowNumbers: Boolean = false,
    // When enabled, the main toolbar keeps only the semantic icons for Filter/Notes/AI/Compare/Open.
    // On by default to keep the toolbar compact; users can restore text labels from Appearance.
    val toolbarIconOnlyButtons: Boolean = true,
    // The version of the Indagium license agreement the user explicitly accepted. A changed terms
    // version prompts again; null keeps existing installs gated until they accept once.
    val acceptedLicenseVersion: String? = null,
    // In-app "Check for updates" (see update/UpdateChecker.kt, UpdateManager.checkForUpdates). On by
    // default; a packaged build silently checks GitHub Releases once at startup unless disabled
    // here. Trailing with a default so old settings tokens still parse.
    val autoCheckUpdates: Boolean = true,
    // The release version the user chose "Skip this version" for — UpdateManager.updateDialogVisible
    // suppresses the popup for that exact version only, so the next real release still prompts.
    val skippedUpdateVersion: String? = null,
    // Last folder the user picked in the update-download folder dialog, offered as the default the
    // next time (see UpdateManager.downloadUpdate, modeled on defaultSaveDir/pickSaveFolder).
    val updateDownloadDir: String? = null,
    // Opt-in diagnostic logging of the app's own behavior (see utils/AppLogger.kt) — off by
    // default so packaged builds never write anything unless a user explicitly enables it to help
    // diagnose an issue. Trailing with a default so old settings tokens still parse.
    val debugLoggingEnabled: Boolean = false,
    // Where debug log lines are appended. Null until the user first enables logging or picks a
    // location via AppState.pickDebugLogFile (see DesktopStorage.debugLogFile for the default).
    val debugLogFilePath: String? = null,
    // Sublime-style text minimap replacing the log's vertical scrollbar (ui/Minimap.kt) — on by
    // default, since it's strictly more useful than a plain scrollbar the moment a file has any
    // errors/crashes. Trailing with a default so old settings tokens (without this field) still parse.
    val showMinimap: Boolean = true,
    // The video transport bar's "video X → log Y → holding at ..." diagnostic line
    // (ui/VideoPanel.kt's VideoFollowReadout) explains what Follow is doing, but it's dense and
    // most users never need it. Off by default; a user who wants the detail can flip it on in
    // Settings. Trailing with a default so old settings tokens (without this field) still parse.
    val showVideoFollowReadout: Boolean = false,
    // The default applied only when a log/video anchor linkage is created or replaced. The active
    // choice itself lives on VideoAttachment.doubleClickSeekEnabled, so changing this setting
    // never retroactively changes an existing video link. Defaults on for a direct workflow.
    val enableDoubleClickVideoSeekOnLink: Boolean = true,
    // Global message-only regex anchors shown alongside built-in crashes/ANRs in the Issues panel.
    val customIssueRules: List<CustomIssueRule> = emptyList(),
    // What a NEWLY opened tab starts at: names on (ProcessNameMode.ALL) or off. Only the starting
    // point — showing or hiding names afterwards is per-tab state (LogTab.processNameMode), because
    // two tabs are usually two different logs with two different sets of processes.
    //
    // Off by default, so a log with no reader-facing use for names (or a user who simply prefers
    // numbers) renders exactly as before this feature existed. A standing preference, unlike the
    // per-tab mode and pick set, so it belongs here — in JSON form only (settingsJson/
    // settingsFromJson), never in the frozen legacy positional settingsFromToken decoder. Trailing
    // with a default so old settings tokens still parse.
    val showProcessNamesInNewTabs: Boolean = false,
    // Linux only: controls AWT's sun.awt.disableGtkFileDialogs startup property. It is persisted
    // in keyed JSON (not the frozen legacy positional token) so switching modes survives restart.
    val linuxFilePickerMode: LinuxFilePickerMode = LinuxFilePickerMode.AUTOMATIC,
    // Options for copying selected log rows. They live in keyed JSON only so historic positional
    // autosaves remain readable without altering their field layout.
    val copyPidTid: Boolean = false,
    val copyPidAsName: Boolean = false,
    val copyRowNumber: Boolean = false,
    val copyTimeDelta: Boolean = false,
    // Keeps the viewer pinned to the newest line while a tab is live-watching (TailCoordinator).
    // On by default — that's the point of watching a file live. Scrolling up to read history
    // pauses following and scrolling back down to the last line resumes it, but that pause is
    // transient per-session viewport state (LogViewerScrollStateStore.followTailState), never
    // written back here — only an explicit flip of this toggle changes the standing preference.
    val autoScrollWhileTailing: Boolean = true,
    // The split "add diagram note" action always exposes both snapshot and linked attachment;
    // this only chooses the primary half. Snapshot stays the default because an exported report
    // must retain the exact diagram that supported it at the time it was written.
    val diagramLinkedNotePrimary: Boolean = false,
    // Applied only as a diagram note is created. Each note carries its own export metadata, so
    // changing this never rewrites or changes the representation of an existing diagram.
    val diagramDefaultExportMode: DiagramExportMode = DiagramExportMode.IMAGE,
    // The diagram source editor's two toggles, app-wide so they survive a restart and a new
    // diagram: name/keyword suggestions, and indentation by the block and activation rules (Enter,
    // typed `end`/`deactivate`, generated text). Both on by default. JSON form ONLY, same rule as
    // the settings below — the frozen legacy positional settingsFromToken decoder never gains a field.
    val diagramSourceAutocomplete: Boolean = true,
    val diagramSourceAutoIndent: Boolean = true,
    // Wave 2.2: suppresses AppState's tag-prefix/specific-class conflict dialog (adding a package
    // prefix while a child tag under it is already selected, or vice versa) once the user has seen
    // it and picked "don't ask again". False by default so the prompt fires the first time a real
    // conflict occurs. JSON form ONLY (settingsJson/settingsFromJson) — the legacy positional
    // settingsFromToken decoder is frozen by AutosaveGoldenV1Test and must never gain a field.
    val suppressTagPrefixConflictPrompt: Boolean = false,
    // Epoch millis of the last time the "Do you like Indagium?" support popup was shown (or, on
    // first run, simply recorded without showing). 0L means never — SupportPromptManager.supportPromptDue
    // treats that as "not due yet" rather than "overdue", so a fresh install waits out one full
    // interval before ever prompting. JSON form ONLY, same rule as the field above.
    val lastSupportPromptAt: Long = 0L,
    // Saved separately from the reminder timer. Only non-Free editions expose the opt-out;
    // once chosen it remains respected after restart or an edition change. JSON form ONLY.
    val suppressSupportPrompt: Boolean = false,
    val captureSettings: com.indagium.capture.CaptureSettings = com.indagium.capture.CaptureSettings(),
    val captureLogSource: com.indagium.capture.CaptureLogSource = com.indagium.capture.CaptureLogSource.LOGCAT,
    // The DLT connection in use: the last one saved, picked from dltTargets or started.
    val dltCaptureHost: String = "localhost",
    val dltCapturePort: Int = com.indagium.capture.DEFAULT_DLT_TCP_PORT,
    // Every saved DLT connection, in the order they were added. JSON form ONLY.
    val dltTargets: List<com.indagium.capture.DltTarget> = emptyList(),
    val selectedScriptCaptureId: String? = null,
    val scriptCaptureConfigurations: List<com.indagium.capture.ScriptCaptureConfiguration> = emptyList(),
    val dltResetScript: com.indagium.capture.CaptureScript = com.indagium.capture.CaptureScript(),
    val selectedScriptVideoId: String? = null,
    val scriptVideoConfigurations: List<com.indagium.capture.ScriptVideoConfiguration> = emptyList(),
    // Control scripts for DLT and script captures (touch, keys, text). JSON form ONLY, like the capture fields above.
    val selectedScriptControlId: String? = null,
    val scriptControlConfigurations: List<com.indagium.capture.ScriptControlConfiguration> = emptyList(),
    // Grid vs. list for the home tab's Recent files section (ui/HomeScreen.kt). JSON form ONLY,
    // same rule as the other settings-JSON-only fields above — the frozen legacy positional
    // settingsFromToken decoder must never gain a field.
    val homeRecentsLayout: HomeRecentsLayout = HomeRecentsLayout.GRID,
    // ── Save folders (Settings › Storage & files) ────────────────────────────────
    // The parent every folder below defaults under when its own field is unset. Null means "use
    // the platform default" (~/Documents/Indagium — see ui/DesktopStorage.defaultSaveRootDir),
    // never a bare "" so an empty text field can't be mistaken for "configured". JSON form ONLY,
    // same rule as the other settings-JSON-only fields above.
    val saveRootDir: String? = null,
    // Where new capture sessions are recorded (CaptureService.newController, read at Start time —
    // a change here only takes effect on the next Start). Defaults to <saveRootDir>/captures.
    // Sessions already recorded under the previous location stay listed and deletable regardless.
    // JSON form ONLY.
    val captureSessionsDir: String? = null,
    // "Save snapshot" destination while a capture is recording (CaptureSnapshotPopover). Defaults
    // to <saveRootDir>/snapshots. JSON form ONLY.
    val captureSnapshotsDir: String? = null,
    // "Save ZIP" destination for a stopped/retained capture (AppState.saveRetainedCapture).
    // Defaults to <saveRootDir>/saved-captures. JSON form ONLY.
    val captureZipDir: String? = null,
    // AI test suites (Settings › Test runs). "Test suites folder" holds library.json, suites/ and assets/; it
    // defaults to <saveRootDir>/test-suites. "Test runs folder" holds one folder per run (run.json, lane captures,
    // screenshots, transcripts); it defaults to <saveRootDir>/test-runs. "Issues folder" holds one folder per issue made
    // from a failed step; it defaults to <saveRootDir>/test-issues. Changing one switches the app to that folder without
    // restart and never moves or deletes what is in the old one. JSON form ONLY.
    val testSuitesDir: String? = null,
    val testRunsDir: String? = null,
    val testIssuesDir: String? = null,
    // Last directory a Save/Export dialog actually wrote to (saveAnalysis, exportAnnotationFrames,
    // exportFilteredTxt/Csv, exportCasePreview, downloadSeq3Png, the split prompt…) — what those
    // dialogs open to next time. Kept separate from [defaultSaveDir] so picking a one-off
    // destination in a Save dialog never silently overwrites the configured "Analysis artifacts
    // folder" setting. JSON form ONLY.
    val lastSaveDialogDir: String? = null,
    // Recent-files grid density on the home tab (ui/HomeScreen.kt's RecentGrid), independent of the
    // grid/list toggle above. Clamped to a sane range and never let narrower than a card's minimum
    // width at render time — see RecentGrid's own columns computation. JSON form ONLY, same rule as
    // the other settings-JSON-only fields above.
    val homeRecentGridColumns: Int = DEFAULT_HOME_RECENT_GRID_COLUMNS,
    // Main annotation Copy action. Explicit choices in its menu do not rewrite this preference.
    // JSON-only so the frozen positional settings token remains compatible. Jira wiki is the default;
    // an explicitly stored choice is never rewritten.
    val annotationCopyFormat: AnnotationCopyFormat = AnnotationCopyFormat.JIRA_WIKI,
    // Shows a compact inventory of retained selectors above the Regex input. Off by default and
    // informational only; it never changes filter behavior.
    val showRegexFilterSummary: Boolean = false,
    // New tab launcher's "Device logging" section: expanded by default; collapsing it is remembered.
    // JSON-only, same rule as the settings-JSON-only fields above.
    val deviceLoggingPanelExpanded: Boolean = true,
    // Id of the WorkspaceProfile (ui/WorkspaceProfiles.kt) last applied from Settings → General;
    // drives the "Customized — N settings differ" strip. Null until one is chosen, and an unknown
    // id is treated the same. JSON-only, same rule as the settings-JSON-only fields above.
    val workspaceProfileId: String? = null,
    // True once the first-run setup assistant (ui/SetupAssistantDialog.kt) has been finished or
    // skipped. A missing key decodes to false on purpose: settings written before the assistant
    // existed show it once, with their current values prefilled. JSON-only, same rule as above.
    val setupAssistantDone: Boolean = false,
    // Workspace profiles the user saved or imported (Settings → General); `workspaceProfileId` may
    // point at one of these as well as at a built-in profile. JSON-only, same rule as above.
    val customWorkspaceProfiles: List<CustomWorkspaceProfile> = emptyList(),
    // The mirror/Notes height split and detached-mirror-window size last used per capture device
    // (key: ui/CaptureMirrorLayout.kt's captureMirrorDeviceKey), plus the most recent one for a
    // device not seen yet. JSON-only, same rule as above.
    val captureMirrorLayouts: Map<String, CaptureMirrorLayout> = emptyMap(),
    val lastCaptureMirrorLayout: CaptureMirrorLayout? = null,
    // The AI test suites' issue tracker (an MCP server URL, how to authenticate, which AI profile files the issue and the
    // prompt that says how) and the defaults a new test run starts from (Settings › Issue tracker / Test runs). JSON-only,
    // same rule as above. The tracker's access token is NOT a setting: it lives only in the SecretStore.
    val tracker: com.indagium.testing.model.TrackerSettings = com.indagium.testing.model.TrackerSettings(),
    val testing: com.indagium.testing.model.TestingSettings = com.indagium.testing.model.TestingSettings(),
    /** Last AI choices per tests workflow; JSON-only and deliberately independent from the global selected profile. */
    val workflowAiSelections: Map<String, WorkflowAiSelection> = emptyMap(),
    // Revision of the setup assistant the user has acknowledged. A missing key means revision 0,
    // which lets a completed older wizard show its newly added Search step once. JSON-only; the
    // frozen positional settings decoder must not gain a field. Kept last to preserve positional
    // AppSettings source callers as well.
    val setupAssistantRevision: Int = 0,
    // Local English spelling/grammar suggestions; JSON-only so the legacy positional settings
    // decoder remains frozen. Decorations are transient UI state and are never serialized.
    val proofreading: ProofreadingSettings = ProofreadingSettings(),
    // The New tab's tiling layout: the arrangement of the visible sections (homeLayout, see ui/HomeLayout.kt) and the sections
    // the user hid (homeHiddenSections: kept out of homeLayout until restored).
    // JSON-only (ui/HomeLayoutSettingsJson.kt), same rule as above: the frozen positional settings decoder must not gain a field.
    val homeLayout: HomeLayoutNode = DEFAULT_HOME_LAYOUT,
    val homeHiddenSections: List<HomeSectionId> = emptyList(),
    // The log view's tiling layout (ui/LogViewLayout.kt). A null layout means "Classic derived from the legacy
    // filterPanelWidth / annotationPanelWidth / rightSidebarSplit / compareSplit" (lazy migration); the tree, once stored, holds
    // every section of its scope exactly once, and the *Hidden lists name the sections currently not shown (they keep their
    // place in the tree). The compare view has its own layout and hidden list. JSON-only (ui/LogViewLayoutSettingsJson.kt),
    // same rule as above: the frozen positional settings decoder must not gain a field.
    val logViewLayout: TileNode<LogViewSectionId>? = null,
    val logViewHidden: List<LogViewSectionId> = emptyList(),
    val logViewCollapsed: List<LogViewSectionId> = listOf(LogViewSectionId.DIAGRAMS),
    val logViewTilesLocked: Boolean = false,
    val lastLogViewPreset: LogViewPresetId = LogViewPresetId.CLASSIC,
    val compareLayout: TileNode<LogViewSectionId>? = null,
    val compareHidden: List<LogViewSectionId> = emptyList(),
    val lastComparePreset: LogViewPresetId = LogViewPresetId.COMPARE_GRID,
    val compareSyncScroll: Boolean = false,
    // The window chrome: how the tab strip looks (tabStripStyle ... tabCloseOnEvery, ui/TabAppearance.kt) and where the tab strip
    // and the main toolbar sit (tabStripPosition, toolbarPlacement, toolbarEdge) and whether that placement is locked. The
    // position fields are stored from Phase 8 on but only wired by the docking work. JSON-only (ui/ChromeSettingsJson.kt),
    // same rule as above: the frozen positional settings decoder must not gain a field.
    val tabStripStyle: TabStripStyle = TabStripStyle.CURRENT,
    val tabSizeMode: TabSizeMode = TabSizeMode.FIXED,
    val tabLabelMode: TabLabelMode = TabLabelMode.FILE_SESSION,
    val tabShowTypeBadge: Boolean = false,
    val tabShowSourceStripe: Boolean = false,
    val tabCloseOnEvery: Boolean = true,
    val chromeLocked: Boolean = false,
    val tabStripPosition: TabStripPosition = TabStripPosition.TOP,
    val toolbarPlacement: ToolbarPlacement = ToolbarPlacement.WITH_TABS_END,
    val toolbarEdge: ChromeEdge = ChromeEdge.TOP,
    // The second chrome step (JSON-only too, appended last): whether the toolbar's own bar is the OUTER one (window side) when it shares an
    // edge with the tab bar, where the buttons sit along an own bar, the vertical tab bar's width in dp, and the placement the toolbar
    // falls back to on a surface that has no log-view tiles while it is IN_LAYOUT.
    val toolbarOuter: Boolean = false,
    val toolbarAlign: ToolbarAlign = ToolbarAlign.START,
    val verticalTabBarWidthDp: Float = DEFAULT_VERTICAL_TAB_BAR_DP,
    val toolbarFallbackPlacement: ToolbarPlacement = ToolbarPlacement.WITH_TABS_END,
    // The New tab's Open section action-area height, in dp; the splitter above Recent files changes it and the
    // available height clamps it at render time. JSON-only so the frozen positional settings token stays compatible.
    val homeOpenActionsHeightDp: Int = DEFAULT_HOME_OPEN_ACTIONS_HEIGHT_DP,
    // The Tests workspace's tile tree and tile flags, encoded as compact JSON by
    // ui/TestsLayoutSettingsJson.kt. Kept as raw JSON here so the model package does not depend
    // on the UI-owned Tests tile ids; null means a first-run/default workspace layout. JSON-only,
    // so the frozen positional settings decoder stays compatible.
    val testsWorkspaceLayout: String? = null,
    // Where a closable tab puts its close button within the tab. JSON-only so the frozen
    // positional settings token and every existing positional AppSettings constructor stay stable.
    val tabCloseButtonPosition: TabCloseButtonPosition = TabCloseButtonPosition.RIGHT,
    // User-saved single-log layouts. Their format is JSON-only; appended to keep positional AppSettings callers stable.
    val customLogViewLayouts: List<CustomLogViewLayout> = emptyList(),
    // The custom layout the Layout menu's Reset action reapplies. Null means the last built-in preset.
    val lastCustomLogViewLayoutId: String? = null,
    // Seasonal theme pack (ui/holiday). JSON-only (ui/holiday/HolidaySettingsJson.kt); appended last to keep positional callers stable.
    val holiday: HolidaySettings = HolidaySettings(),
    // Versioned startup announcements are acknowledged independently; JSON-only and appended for source compatibility.
    val lastSeenWhatsNewVersion: String = "",
    val lastSeenHolidayAnnouncementVersion: String = "",
    /** Idle minutes before eligible background log rows are released; 0 disables unloading. */
    val inactiveTabUnloadMinutes: Int = DEFAULT_INACTIVE_TAB_UNLOAD_MINUTES,
    // The segment of the New tab's Diagrams section (No ticket | Ticket | All), remembered app-wide. JSON-only
    // (ui/HomeLayoutSettingsJson.kt); appended last to keep positional callers stable.
    val homeDiagramsSegment: HomeDiagramSegment = HomeDiagramSegment.NO_TICKET,
    // How that section lays its diagrams out (Grid | List), remembered app-wide. JSON-only (ui/HomeLayoutSettingsJson.kt); appended last.
    val homeDiagramsView: HomeDiagramsView = HomeDiagramsView.LIST,
    // Global default for parsed Error-level rows; per-tab overrides live on LogTab. JSON only.
    val errorHighlightStyle: ErrorHighlightStyle = ErrorHighlightStyle(),
    // How round the tiles are (ui/UiCorners.kt). JSON-only (ui/ChromeSettingsJson.kt), appended last: the frozen positional settings
    // decoder must not gain a field.
    val shapeStyle: ShapeStyle = ShapeStyle.THEME,
    // How round the toolbar's button groups and the Layout menu button are, separately from the tiles' [shapeStyle]. JSON-only
    // (ui/ChromeSettingsJson.kt), appended last.
    val toolbarShapeStyle: ShapeStyle = ShapeStyle.THEME,
    // True: the toolbar's corners follow the tiles' [shapeStyle] ("Same as tiles"); false: [toolbarShapeStyle] decides. JSON-only
    // (ui/ChromeSettingsJson.kt), appended last. A file without the key reads as `toolbarShapeStyle == shapeStyle`, so an existing
    // toolbar keeps its look. Read the style that applies through [effectiveToolbarShapeStyle].
    val toolbarShapeFollowsTiles: Boolean = true,
    /** User-managed log formats (Settings → Log formats); JSON-only, built-ins are code-owned. */
    val customLogFormatProfiles: List<LogFormatProfile> = emptyList(),
    /** Colour of field names in an expanded JSON record and in Message details; a file without the key reads as ACCENT. JSON-only. */
    val recordFieldNameColor: RecordFieldNameColor = RecordFieldNameColor.ACCENT,
    /** The picked colour (ARGB) used while [recordFieldNameColor] is CUSTOM; null falls back to the accent. JSON-only. */
    val recordFieldNameCustomArgb: Long? = null,
    /** Where a field's value starts in an expanded JSON record and in Message details; a file without the key reads as AFTER_NAME. JSON-only. */
    val recordValueAlignment: RecordValueAlignment = RecordValueAlignment.AFTER_NAME,
    /** Restore the Log composition tile's expansion on app startup. Closed avoids an automatic scan. JSON-only. */
    val restoreLogCompositionOnStartup: Boolean = false,
)

/** How the field names of an expanded record are coloured (Settings › Log view › Record field names). */
enum class RecordFieldNameColor(val label: String) {
    ACCENT("Accent"),
    PLAIN("Plain"),
    CUSTOM("Custom"),
}

/** Where a field's value starts in an expanded record (Settings › Log view › Record values). */
enum class RecordValueAlignment(val label: String) {
    /** One space after the field name, so a short name keeps its value close. */
    AFTER_NAME("After the name"),

    /** One column per tree: every value starts at the same x, whatever its depth. */
    COLUMN("In a column"),
}

/** The corner style the toolbar is actually drawn with: the tiles' style while it follows them, else its own. */
val AppSettings.effectiveToolbarShapeStyle: ShapeStyle
    get() = if (toolbarShapeFollowsTiles) shapeStyle else toolbarShapeStyle

/** The sections the New tab can tile. [key] is the stable id stored in settings. */
enum class HomeSectionId(val key: String) {
    OPEN("open"),
    CAPTURE("capture"),
    TESTS("tests"),
    DIAGRAMS("diagrams"),
    ;

    companion object {
        fun fromKey(key: String?): HomeSectionId? = entries.firstOrNull { it.key == key }
    }
}

/** How a split lays its children out: [ROW] side by side (left to right), [COLUMN] stacked (top to bottom). */
enum class TileAxis { ROW, COLUMN }

/**
 * A node of a tiling layout tree (the New tab's and the log view's); [K] identifies a leaf's section. [weight] is this
 * node's share among its siblings (meaningless on the root and on a pinned node). [sizeDp], when set, pins the node to that
 * many dp along its parent's axis instead (see ui/TileLayout.kt for how pinned nodes are laid out and resized).
 */
sealed interface TileNode<K> {
    val weight: Float
    val sizeDp: Float?
}

data class TileLeaf<K>(val section: K, override val weight: Float = 1f, override val sizeDp: Float? = null) : TileNode<K>

data class TileSplit<K>(
    val axis: TileAxis,
    val children: List<TileNode<K>>,
    override val weight: Float = 1f,
    override val sizeDp: Float? = null,
) : TileNode<K>

// The New tab's names for the generic tiling types.
typealias HomeSplitAxis = TileAxis
typealias HomeLayoutNode = TileNode<HomeSectionId>
typealias HomeLayoutLeaf = TileLeaf<HomeSectionId>
typealias HomeLayoutSplit = TileSplit<HomeSectionId>

/** Which view a log-view tile belongs to: the single log view, the compare view, or both. */
enum class LogViewScope { SINGLE, COMPARE, BOTH }

/** The sidebar a log-view tile is toggled with in the tab strip; [NONE] tiles are never switched off by a group. */
enum class LogViewTileGroup { NONE, FILTERS, NOTES, AI, VIDEO }

/** The tiles of the log view and the compare view. [key] is the stable id stored in settings; declaration order is the filter panel's order. */
enum class LogViewSectionId(val key: String, val group: LogViewTileGroup, val scope: LogViewScope) {
    TAGS("tags", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    MESSAGE_RULES("message_rules", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    LOG_COMPOSITION("log_composition", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    HIGHLIGHTERS("highlighters", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    LOG_LEVEL("log_level", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    SEQUENCES("sequences", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    ISSUES("issues", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    SAVED_FILTERS("saved_filters", LogViewTileGroup.FILTERS, LogViewScope.BOTH),
    LOG("log", LogViewTileGroup.NONE, LogViewScope.SINGLE),
    ORIGINAL("original", LogViewTileGroup.NONE, LogViewScope.SINGLE),
    LOG_A("log_a", LogViewTileGroup.NONE, LogViewScope.COMPARE),
    LOG_B("log_b", LogViewTileGroup.NONE, LogViewScope.COMPARE),
    ORIGINAL_A("original_a", LogViewTileGroup.NONE, LogViewScope.COMPARE),
    ORIGINAL_B("original_b", LogViewTileGroup.NONE, LogViewScope.COMPARE),
    NOTES("notes", LogViewTileGroup.NOTES, LogViewScope.BOTH),
    DIAGRAMS("diagrams", LogViewTileGroup.NOTES, LogViewScope.BOTH),
    AI("ai", LogViewTileGroup.AI, LogViewScope.BOTH),
    VIDEO("video", LogViewTileGroup.VIDEO, LogViewScope.BOTH),

    /** The main toolbar as a slim tile; present in a stored layout only while ToolbarPlacement.IN_LAYOUT, and never hideable. */
    TOOLBAR("toolbar", LogViewTileGroup.NONE, LogViewScope.SINGLE),
    SECTIONS("sections", LogViewTileGroup.NONE, LogViewScope.SINGLE),
    MESSAGE_DETAILS("message_details", LogViewTileGroup.NONE, LogViewScope.SINGLE),
    ;

    companion object {
        fun fromKey(key: String?): LogViewSectionId? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Which compare pane(s) the filter panel's filters apply to: [A] only the left tab (the right one shows everything, with A's
 * highlighters), [B] only the right tab (the panel edits B's own filter; A shows B's highlighters), [BOTH] the left tab's filter
 * on both panes. The legacy `compareFilterRight` flag is `target == BOTH`.
 */
enum class CompareFilterTarget { A, B, BOTH }

/** The ready-made log-view arrangements (ui/LogViewLayout.kt's LogViewLayoutPreset); the legacy IDs stay stable for saved settings. */
enum class LogViewPresetId { CLASSIC, REVIEW, LOG_FOCUS, FILTERS_ON_TOP, COMPARE_GRID, COMPARE_COLUMNS, FILTERING, ANALYSIS, FILTER_BAR }

/** A named single-log layout saved from the Layout menu. */
data class CustomLogViewLayout(
    val id: String,
    val name: String,
    val tree: TileNode<LogViewSectionId>,
    val filterPanelWidth: Float,
    val annotationPanelWidth: Float,
    val rightSidebarSplit: Float,
    val hidden: List<LogViewSectionId>,
    val collapsed: List<LogViewSectionId>,
    val tilesLocked: Boolean,
    val filterVisible: Boolean,
    val annotationVisible: Boolean,
    val aiPanelVisible: Boolean,
    val videoPanelVisible: Boolean,
    // Captured with the tile presentation. Null preserves the current state when applying older snapshots.
    val filterBarVisible: Boolean? = null,
)

/** How the tab strip is drawn (Settings › Tabs & toolbar): [CURRENT] is the long-standing look and the default.
 * Older entries keep their order; new style IDs are appended.
 */
enum class TabStripStyle { CURRENT, RAISED, SEGMENTED, TYPED, COMPACT, SOURCE_STRIPE, TWO_LINE, QUIET, OUTLINED, PILL }

/** [FIXED]: every visible tab gets an equal share of the strip. [FIT]: a tab is as wide as its label. */
enum class TabSizeMode { FIXED, FIT }

/** Which side of a tab's content the close button occupies. */
enum class TabCloseButtonPosition { LEFT, RIGHT }

/**
 * How round the tiles ([AppSettings.shapeStyle], Settings > Appearance > Shape style) or the toolbar's button groups
 * ([AppSettings.toolbarShapeStyle], Toolbar shape) are. Tabs are never part of it. Stored by name, so new values go last.
 */
enum class ShapeStyle {
    /** Each theme's own shapes: the regular 8 / 7 dp look, or the corners a seasonal pack sets. The default. */
    THEME,

    /** No rounding at all. */
    SQUARE,

    /** The regular themes' small radii (tiles 8, toolbar 7 dp), whatever the theme. */
    SOFT,

    /** Clearly rounded corners (tiles 12, toolbar 10 dp). */
    ROUNDED,

    /** The roundest: 16 dp tiles, capsule-shaped toolbar groups. */
    ROUND,
}

/**
 * What a log tab's label shows: the file name, with the folder (or archive) appended only when two open tabs share that file name
 * ([FILE_SESSION], the default; stored by name, the "session" is the folder), only the folder ([SESSION_ONLY]), only the file name
 * ([FILE_ONLY]), or always `file — folder` ([FILE_FOLDER_ALWAYS]). Stored by name, so new values go last.
 */
enum class TabLabelMode { FILE_SESSION, SESSION_ONLY, FILE_ONLY, FILE_FOLDER_ALWAYS }

/** Which window edge the tab strip sits on. */
enum class TabStripPosition { TOP, LEFT, RIGHT, BOTTOM }

/**
 * Where the main toolbar sits relative to the tab strip: at the strip's start or end, as its own bar beside it (legacy: the same edge as a
 * vertical strip, on its content side), docked to its own window edge, or as a tile of the log view's layout ([IN_LAYOUT]; surfaces
 * without those tiles show it as a bar at the fallback placement). Stored by name, so new values only ever go last.
 */
enum class ToolbarPlacement { WITH_TABS_START, WITH_TABS_END, BESIDE_TABS, OWN_EDGE, IN_LAYOUT }

/** Where the toolbar's buttons sit along a bar of its own: at its start (left / top), centred, or at its end (right / bottom). */
enum class ToolbarAlign { START, CENTER, END }

/** The vertical tab bar's default width (dp) and the range its splitter keeps it in. */
const val DEFAULT_VERTICAL_TAB_BAR_DP: Float = 200f
const val MIN_VERTICAL_TAB_BAR_DP: Float = 140f
const val MAX_VERTICAL_TAB_BAR_DP: Float = 480f

/** A window edge the main toolbar can be docked to. */
enum class ChromeEdge { TOP, LEFT, RIGHT, BOTTOM }

const val DEFAULT_HOME_TOP_WEIGHT: Float = 1.6f

/** Open + Capture side by side on top, Diagrams and Tests side by side below (weights 1.6 : 1). */
val DEFAULT_HOME_LAYOUT: HomeLayoutNode = HomeLayoutSplit(
    HomeSplitAxis.COLUMN,
    listOf(
        HomeLayoutSplit(
            HomeSplitAxis.ROW,
            listOf(HomeLayoutLeaf(HomeSectionId.OPEN), HomeLayoutLeaf(HomeSectionId.CAPTURE)),
            weight = DEFAULT_HOME_TOP_WEIGHT,
        ),
        HomeLayoutSplit(
            HomeSplitAxis.ROW,
            listOf(HomeLayoutLeaf(HomeSectionId.DIAGRAMS), HomeLayoutLeaf(HomeSectionId.TESTS)),
        ),
    ),
)

/** How the capture tab's right sidebar was laid out: the mirror's share of the column height and,
 * when the mirror has been detached, that window's size in dp (null until it was resized). */
data class CaptureMirrorLayout(
    val videoSplit: Float = DEFAULT_CAPTURE_MIRROR_SPLIT,
    val detachedWidth: Float? = null,
    val detachedHeight: Float? = null,
)

const val DEFAULT_CAPTURE_MIRROR_SPLIT: Float = 0.42f
const val MIN_CAPTURE_MIRROR_SPLIT: Float = 0.18f
const val MAX_CAPTURE_MIRROR_SPLIT: Float = 0.82f
const val MAX_CAPTURE_MIRROR_LAYOUTS: Int = 32

/**
 * The log-view layout a workspace profile points at: a built-in [Preset] or one of the user's saved layouts ([Saved], by id).
 * A profile without one (null) keeps whatever layout is on screen.
 */
sealed interface ProfileLayoutRef {
    data class Preset(val id: LogViewPresetId) : ProfileLayoutRef

    data class Saved(val id: String) : ProfileLayoutRef
}

/**
 * The look and default settings a workspace profile applies (ui/WorkspaceProfiles.kt), plus the [layout] it points at (null = keep the
 * current one). The first block is always applied (older files carry exactly these at the top level); [appearance] and [behavior] hold the
 * rest of the Settings Appearance and Editor behavior pages. A profile is the whole look and behaviour: applying one sets every field of
 * both groups, and a null group (an older custom profile) or a null field in one means the app default (`AppSettings()`), not "keep the
 * current value"; the built-ins carry both groups in full.
 */
data class ProfileSpec(
    val theme: ThemePreset,
    val fontSize: Int,
    val showMinimap: Boolean,
    val toolbarIconOnlyButtons: Boolean,
    val openNewFilesWithUnfiltered: Boolean,
    val fontMono: Boolean = true,
    val interfaceFontFamily: String? = null,
    val logFontFamily: String? = null,
    val layout: ProfileLayoutRef? = null,
    val appearance: ProfileAppearance? = null,
    val behavior: ProfileBehavior? = null,
)

/**
 * The Appearance page's settings that [ProfileSpec] does not already carry at the top level: interface scale, row numbers, the tab strip
 * (style ... visible tab limit) and the window chrome (tab strip position, toolbar placement/edge/order/alignment, vertical tab bar
 * width). A null field is the app default when the profile is applied or compared. `chromeLocked` (a safety preference for the grips)
 * and `toolbarFallbackPlacement` (derived by the placement itself) are deliberately not part of a profile.
 */
data class ProfileAppearance(
    val interfaceScalePercent: Int? = null,
    val showRowNumbers: Boolean? = null,
    val tabStripStyle: TabStripStyle? = null,
    val tabSizeMode: TabSizeMode? = null,
    val tabLabelMode: TabLabelMode? = null,
    val tabShowTypeBadge: Boolean? = null,
    val tabShowSourceStripe: Boolean? = null,
    val tabCloseOnEvery: Boolean? = null,
    val tabCloseButtonPosition: TabCloseButtonPosition? = null,
    val visibleTabLimit: Int? = null,
    val tabStripPosition: TabStripPosition? = null,
    val toolbarPlacement: ToolbarPlacement? = null,
    val toolbarEdge: ChromeEdge? = null,
    val toolbarOuter: Boolean? = null,
    val toolbarAlign: ToolbarAlign? = null,
    val verticalTabBarWidthDp: Float? = null,
    val shapeStyle: ShapeStyle? = null,
    val toolbarShapeStyle: ShapeStyle? = null,
    // Null reads as `toolbarShapeStyle == shapeStyle` when one is set (a profile from before "Same as tiles"), else the app default (follow).
    val toolbarShapeFollowsTiles: Boolean? = null,
)

/**
 * The Editor behavior page's settings (Ctrl+F and search, row wrapping, scrolling, list sizes, new-tab defaults, video readouts) except
 * the Original-panel default (top level on [ProfileSpec]), custom issue rules and proofreading, which stay global. A null field is the
 * app default when the profile is applied or compared.
 */
data class ProfileBehavior(
    val ctrlFTarget: CtrlFTarget? = null,
    val openUnfilteredOnCtrlF: Boolean? = null,
    val searchScopeBehavior: SearchScopeBehavior? = null,
    val syncSplitPanelSelectionAndScroll: Boolean? = null,
    val autoLogRowWrap: Boolean? = null,
    val logRowWrapLimitChars: Int? = null,
    val autoScrollWhileTailing: Boolean? = null,
    val navScrollMargin: Int? = null,
    val filterListRows: Int? = null,
    val mostUsedTagLimit: Int? = null,
    val showProcessNamesInNewTabs: Boolean? = null,
    val showRegexFilterSummary: Boolean? = null,
    val showVideoFollowReadout: Boolean? = null,
    val enableDoubleClickVideoSeekOnLink: Boolean? = null,
    val highlightEntireCrashGroup: Boolean? = null,
)

/** A user-made workspace profile. [id] is `custom-<uuid>`, so it can never collide with a built-in id. */
data class CustomWorkspaceProfile(val id: String, val name: String, val spec: ProfileSpec)

const val DEFAULT_HOME_RECENT_GRID_COLUMNS: Int = 4
const val MIN_HOME_RECENT_GRID_COLUMNS: Int = 3
const val MAX_HOME_RECENT_GRID_COLUMNS: Int = 8
const val DEFAULT_HOME_OPEN_ACTIONS_HEIGHT_DP: Int = 180
const val MIN_HOME_OPEN_ACTIONS_HEIGHT_DP: Int = 80
const val MAX_HOME_OPEN_ACTIONS_HEIGHT_DP: Int = 600

enum class ThemePreset(val label: String) {
    LIGHT("Light"),
    LIGHT_PRO("Light Pro"),
    LIGHT_CONTRAST("Light Contrast"),
    NORD_LIGHT("Nord Light"),
    WARM_PAPER("Warm Paper"),
    SAGE_PAPER("Sage Paper"),
    ROSE_PAPER("Rose Paper"),
    INK_PAPER("Ink Paper"),
    CATPPUCCIN_LATTE("Catppuccin Latte"),
    AQUARIUM_MIST("Aquarium Mist"),
    TIDEPOOL_LIGHT("Tidepool Light"),
    WAVE_FOAM("Wave Foam"),
    TOKYO_NIGHT("Tokyo Night"),
    GRUVBOX("Gruvbox"),
    DEEP_CURRENT("Deep Current"),
    DARK_GITHUB("Dark (GitHub)"),
    DRACULA("Dracula"),
    SOLARIZED_DARK("Solarized Dark"),
    GRAPHITE_DIM("Graphite Dim"),
    TERMINAL_DARK("Terminal Dark"),
}

/** When a seasonal pack applies: never, only inside its date range, or whenever the user wants it. */
enum class HolidayMode { OFF, AUTOMATIC, ALWAYS }

/** The seasonal packs: the persisted id of each theme. Its name, dates and art live in its ui/holiday HolidayTheme (see docs/SAAD.md). */
enum class HolidayPack {
    PUMPKIN_PATCH,
    HAUNTED_MANOR,
    TRICK_OR_TREAT,
    BEER_TIME_YELLOW,
    BEER_TIME_GREEN,
    READY_PROMPT,
    TULIPS,
    COFFEE_BEAR,
    DIA_DE_MUERTOS,
    THANKSGIVING,
    CLASSIC_CHRISTMAS,
    COZY_CHRISTMAS,
    FIRST_SNOW,
    NEW_YEARS_EVE,
    PROGRAMMERS_DAY,
    RETRO,
    GRAND_TRACE,
    GRAND_TRACE_BAYSIDE,
    GRAND_TRACE_KEYS,
    GRAND_TRACE_PARK,
    GRAND_TRACE_DUSK,
    FOOTBALL,
    BASKETBALL,
    ICE_HOCKEY,
    BASEBALL,
    AMERICAN_FOOTBALL,
    CRICKET,
    TENNIS,
    BADMINTON,
    BOXING,
    BOWLING,
    ALLEY_CATS,
    DOG_PARK,
    NIGHT_RACCOONS,
    LANTERN_WOOD,
    DINO_GOLF,
    SPELL_SCHOOL,
    OLD_ROAD_LEGEND,
    STARLIT_TIDES,
    ATOMIC_TOMORROW,
    FIRESIDE,
    PIRATE_COVE,
    SIX_STRINGS,
    PIANO_CAT,
    ORCHESTRA_PIT,
    JAZZ_CELLAR,
    PORCH_BLUES,
    ROCK_STAGE,
    CRITTER_CITY,
    TOY_SHELF,
    CORAL_COURT,
    FROST_PALACE,
    LAMP_BAZAAR,
    SAVANNA_DRUMS,
}

/** Whether a pack renders its light or dark palette; FOLLOW_PRESET takes the family of the user's own theme preset. */
enum class HolidayLightness { FOLLOW_PRESET, LIGHT, DARK }

/** How much the pack moves: everything, rarer and never over the log, or static decorations only. */
enum class HolidayIntensity { FULL, CALM, OFF }

/**
 * The seasonal-theme choices; see ui/holiday. [effectToggles] holds only the user's explicit choices per effect id (an id no theme
 * declares is ignored); an effect with no entry takes its spec's own default. The other toggles are generic and only read while a pack is
 * active that provides the thing they switch.
 */
data class HolidaySettings(
    val mode: HolidayMode = HolidayMode.OFF,
    val pack: HolidayPack = HolidayPack.PUMPKIN_PATCH,
    val lightness: HolidayLightness = HolidayLightness.FOLLOW_PRESET,
    val intensity: HolidayIntensity = HolidayIntensity.FULL,
    val funIcons: Boolean = true,
    val pauseWhileBusy: Boolean = true,
    val effectToggles: Map<String, Boolean> = emptyMap(),
    val tabScene: Boolean = true,
    val filterPicture: Boolean = true,
    val animatePicture: Boolean = true,
    val notesCompanion: Boolean = true,
    // Packs whose tabs use the user's own Tab style instead of the pack's tab silhouette. JSON-only (ui/holiday/HolidaySettingsJson.kt);
    // appended last.
    val ownTabStylePacks: Set<HolidayPack> = emptySet(),
    // The toys of an interactive theme make sounds when they are clicked or thrown.
    val playSound: Boolean = false,
    // The best matches played with each interactive theme, best first.
    val playRecords: Map<HolidayPack, List<PlayRecord>> = emptyMap(),
)

/** One finished match of an interactive theme: [won] rounds against [lost], how they were won, the longest run and the day (ISO date). */
data class PlayRecord(val won: Int, val lost: Int, val scored: Int, val saved: Int, val streak: Int, val day: String)

// ── Misc ───────────────────────────────────────────────────────────
data class CtxMenuState(
    val tabId: String,
    val entryId: Int,
    val x: Float,
    val y: Float,
    val selText: String,
    /** Non-empty when the right-click came from a panel with its own local selection
     *  (e.g. the "Original" panel in split/unfiltered view). Preferred over tab.selected. */
    val panelSelectedIds: Set<Int> = emptySet(),
    /** Excerpt-only rows/metadata captured by the originating panel for Add annotation. */
    val annotationCapture: AnnBlock.LogRefCapture? = null,
)

// Right-click on a tab (not a log row) — deliberately separate from CtxMenuState, whose
// entryId/selText/panelSelectedIds fields don't apply here.
data class TabCtxMenuState(val tabId: String, val x: Float, val y: Float)

// Request to open the add-annotation dialog
data class AddAnnRequest(
    val targetTabId: String,
    val sourceTabId: String,
    val logIds: List<Int>,
    val sourceFilename: String? = null,
    /** Captured at the Add annotation action, so closing/switching the source cannot lose it. */
    val capture: AnnBlock.LogRefCapture? = null,
    /** The section the source tab showed when the dialog was requested (see [AnnBlock.LogRef.sourceSectionId]). */
    val sourceSectionId: String? = null,
    /** The fields chosen from the one record (see [AnnBlock.LogRef.recordFields]); null for the rows themselves. */
    val recordFields: List<AnnBlock.RecordFieldRef>? = null,
)

sealed class LogItem {
    data class Row(
        val entry: LogEntry,
        val indent: Int,
        val groupColor: Color? = null,
        // Set only when this row is a genuine member (matching tid, not a foreign-thread row
        // riding along inside the span) of a THREAD-SCOPED sequence's expanded interior — i.e.
        // exactly the case ScopeTidBadge marks on that sequence's header (ui/LogHeaderRows.kt). Always
        // equal to [groupColor] when non-null (both are the owning SequenceDef's color; this is a
        // separate field rather than reusing groupColor because groupColor alone can't tell an
        // ordinary/unscoped sequence's member apart from a scoped one's — both tint groupColor the
        // same way) — LogRow reads this to also tint the row's own timestamp/pid/tid columns (both
        // their text colour AND, as a low-alpha wash, their cell background — see LogViewer.kt's
        // appendTsPidTid), which otherwise render in the same muted grey regardless of sequence
        // membership, making an interleaved async run hard to pick out at a glance. null for every
        // other row: top-level rows, ordinary/unscoped-sequence members (today's appearance,
        // unchanged — every line in an unscoped sequence's range belongs to it anyway, so the
        // indent/bar already say so), and
        // foreign-thread rows that fell out of a scoped sequence's span at the outer indent (they
        // must stay visually untinted — that contrast is the whole point). Appended last so every
        // existing positional Row(...) construction across the test suite keeps compiling.
        val scopedSeqColor: Color? = null,
    ) : LogItem()

    data class SeqHeader(
        val entry: LogEntry,
        val gid: String,
        val indent: Int,
        val expanded: Boolean,
        val count: Int,
        val color: Color,
        // The owning SequenceDef's scopeTid (Wave 2.1 "async" sequences), or null for the ordinary
        // unscoped case — carried onto the rendered item purely so the header row can visibly show
        // which thread this run is pinned to (ui/LogHeaderRows.kt's GroupHeaderRow). Defaulted so the
        // handful of test call sites building a SeqHeader directly don't need updating.
        val scopeTid: Int? = null,
    ) : LogItem()

    data class ManualHeader(
        val entry: LogEntry,
        val gid: String,
        val direction: ManualCollapseDirection,
        val expanded: Boolean,
        val count: Int,
        val color: Color
    ) : LogItem()

    /** Auto-folded exception/stack-trace run (see utils/StackTraceComputer.kt) — always-on,
     *  not user-configured, so unlike SeqHeader there's no backing def/color to look up. */
    data class StackTraceHeader(
        val entry: LogEntry,
        val gid: String,
        val indent: Int,
        val expanded: Boolean,
        val count: Int,
    ) : LogItem()
}

// The single LogEntry every LogItem variant renders — used so in-view search (utils/LogSearch.kt)
// and its row/header highlighting (ui/LogViewer.kt) can treat a plain row and a group header
// uniformly, matching visibleLogLineText(entry) either way. Declared as an extension (not a member
// of the sealed class itself) so it stays a pure data-layer accessor; inside each `is` branch below
// `entry` resolves to that concrete subtype's own member field, not a recursive call.
val LogItem.entry: LogEntry
    get() = when (this) {
        is LogItem.Row -> entry
        is LogItem.SeqHeader -> entry
        is LogItem.ManualHeader -> entry
        is LogItem.StackTraceHeader -> entry
    }
