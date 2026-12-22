package com.indagium.debug

import com.indagium.testing.model.IssueSeverity
import com.indagium.testing.run.TestRunReportFormat
import com.indagium.ui.IssueOverrides
import java.io.File

// Argument parsing shared by a per-call approved tool and the dialog shown before it (ExternalToolApproval.kt). Both must read
// a call the same way, or the user is asked about something other than what the tool does.

/** A file argument that must be an absolute path. */
internal fun absoluteToolFile(path: String): File {
    val file = File(path)
    if (path.isBlank() || !file.isAbsolute) toolArgError("path must be an absolute file path.")
    return file
}

internal data class ReportExportArguments(
    val runId: String,
    val path: String,
    val format: TestRunReportFormat,
    val evidencePaths: List<String>,
    val overwrite: Boolean,
)

/** `export_test_run_report`. */
internal fun reportExportArguments(a: ToolArgs): ReportExportArguments {
    val format = when (a.requiredString("format").lowercase()) {
        "json" -> TestRunReportFormat.JSON
        "markdown" -> TestRunReportFormat.MARKDOWN
        "evidence_zip" -> TestRunReportFormat.EVIDENCE_ZIP
        else -> toolArgError("format must be json, markdown, or evidence_zip.")
    }
    return ReportExportArguments(
        runId = a.requiredString("runId"),
        path = a.requiredString("path"),
        format = format,
        evidencePaths = a.strings("evidencePaths") ?: emptyList(),
        overwrite = a.bool("overwrite") ?: false,
    )
}

internal class RecordingApplyArguments(
    val sessionId: String,
    val rows: List<Pair<String, String>>,
    val expectedScreenshotIds: Set<String>,
    val rowIds: List<String>?,
    val optionalOverrides: Map<String, Pair<Boolean, String?>>,
    val index: Int?,
    val insertAsNew: Boolean,
    val asReplay: Boolean,
    val replayRowIds: Set<String>,
)

/** `apply_test_recording`. */
internal fun recordingApplyArguments(a: ToolArgs): RecordingApplyArguments {
    val rows = a.objects("steps") ?: toolArgError("steps is required.")
    val pairs = rows.mapIndexed { index, row ->
        val action = row["action"] as? String ?: toolArgError("steps[$index].action must be a string.")
        val expected = row["expected"] as? String ?: toolArgError("steps[$index].expected must be a string.")
        action to expected
    }
    val expectedScreens = rows.mapIndexedNotNull { index, row ->
        if (row["useScreenshotAsExpected"] != true) null
        else (row["id"] as? String ?: toolArgError("steps[$index].id is required when using its captured image as an expected screenshot."))
    }.toSet()
    val rowIds = rows.mapNotNull { it["id"] as? String }.takeIf { ids -> ids.size == rows.size }
    if (rows.any { it.containsKey("id") } && rowIds == null) {
        toolArgError("If any steps[].id is sent, send the correct id for every row in its original order.")
    }
    val optionalOverrides = recordingOptionalOverrides(rows)
    return RecordingApplyArguments(
        sessionId = a.requiredString("sessionId"),
        rows = pairs,
        expectedScreenshotIds = expectedScreens,
        rowIds = rowIds,
        optionalOverrides = optionalOverrides,
        index = a.int("index"),
        insertAsNew = a.bool("insertAsNew") == true,
        asReplay = a.bool("asReplay") == true,
        replayRowIds = a.strings("replayRowIds").orEmpty().toSet(),
    )
}

/** Optional semantics are an atomic row edit: callers send both fields and stable row ids together. */
internal fun recordingOptionalOverrides(rows: List<Map<String, Any?>>): Map<String, Pair<Boolean, String?>> {
    if (rows.none { it.containsKey("optional") || it.containsKey("condition") }) return emptyMap()
    return rows.mapIndexedNotNull { index, row ->
        if (!row.containsKey("optional") && !row.containsKey("condition")) return@mapIndexedNotNull null
        val rowId = row["id"] as? String ?: toolArgError("steps[$index].id is required when editing optional semantics.")
        val optional = row["optional"] as? Boolean
            ?: toolArgError("steps[$index].optional must be a boolean when editing optional semantics.")
        val rawCondition = row["condition"]
        val condition = when (rawCondition) {
            null -> null
            is String -> rawCondition.trim().takeIf(String::isNotEmpty)
            else -> toolArgError("steps[$index].condition must be a string or null.")
        }
        if (optional && condition == null) toolArgError("steps[$index].condition is required for an optional step.")
        if (!optional && condition != null) toolArgError("Clear steps[$index].condition when optional is false.")
        rowId to (optional to condition)
    }.toMap()
}

/** The issue fields a caller overrides, read from [source] (the call itself, or its `overrides` object). */
internal fun issueOverridesOf(source: ToolArgs): IssueOverrides = IssueOverrides(
    title = source.string("title"),
    severity = source.enum("severity", IssueSeverity.entries),
    labels = source.strings("labels"),
    stepsToReproduce = source.strings("stepsToReproduce"),
    expected = source.string("expected"),
    actual = source.string("actual"),
    judgeNotes = source.string("judgeNotes"),
    linkToCase = source.bool("linkToCase"),
)

/** The `overrides` argument of `create_issue_from_step`. */
internal fun issueOverridesArgument(a: ToolArgs): IssueOverrides =
    a.map["overrides"]?.asObject("overrides")?.let { issueOverridesOf(ToolArgs(it)) } ?: IssueOverrides()
