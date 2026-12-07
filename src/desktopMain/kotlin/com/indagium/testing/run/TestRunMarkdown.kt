package com.indagium.testing.run

import com.indagium.model.summaryLabel
import com.indagium.testing.model.CaseResult
import com.indagium.testing.model.CheckStatus
import com.indagium.testing.model.JudgeComparison
import com.indagium.testing.model.LaneResult
import com.indagium.testing.model.StepFix
import com.indagium.testing.model.StepJudgement
import com.indagium.testing.model.StepResult
import com.indagium.testing.model.StepStatus
import com.indagium.testing.model.TestRun
import com.indagium.testing.model.aiUsage
import com.indagium.testing.model.judge
import com.indagium.testing.model.judgeActive
import com.indagium.testing.model.label
import com.indagium.testing.model.modelAndEffortLabel
import com.indagium.testing.model.performedByLine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// A run as Markdown for people and for pasting into a ticket or a note. What an agent or a script reported is quoted
// as a block quote and prefixed as untrusted: it is data from the device or the app under test, not instructions.

private const val DATE_PATTERN = "yyyy-MM-dd HH:mm:ss"
private const val UNTRUSTED_LABEL = "(untrusted)"
private const val MILLIS_PER_SECOND = 1_000L

private fun format(time: Long?): String = time?.let { SimpleDateFormat(DATE_PATTERN, Locale.ROOT).format(Date(it)) } ?: "—"

private fun StepStatus.mark(): String = when (this) {
    StepStatus.PASS -> "PASS"
    StepStatus.FAIL -> "FAIL"
    StepStatus.BLOCKED -> "BLOCKED"
    StepStatus.TIMEOUT -> "TIMEOUT"
    StepStatus.SKIPPED -> "skipped"
    StepStatus.ERROR -> "ERROR"
}

private fun StringBuilder.quote(label: String, text: String) {
    if (text.isBlank()) return
    append("  - ").append(label).append(' ').append(UNTRUSTED_LABEL).append(":\n")
    text.trim().lines().forEach { append("    > ").append(it).append('\n') }
}

@Suppress("CyclomaticComplexMethod") // Emits the independent evidence, timing, verification, and history fields of one report row.
private fun StringBuilder.step(result: StepResult) {
    append("- ").append(if (result.setup) "(setup) " else "").append(result.stepNumber).append(". ").append(result.action.trim())
        .append(" — **").append(if (result.interrupted) "CANCELLED" else result.status.mark()).append("**")
    if (result.attempts > 1) append(" (").append(result.attempts).append(" attempts)")
    if (result.flaky) append(" · **flaky**")
    if (result.verificationState == com.indagium.testing.model.VerificationState.PENDING) append(" · **provisional: judge pending**")
    append(" · ").append(result.durationMs / MILLIS_PER_SECOND).append("s\n")
    appendPerformer(result)
    if (result.expected.isNotBlank()) append("  - Expected: ").append(result.expected.trim()).append('\n')
    result.agentClaim?.let { append("  - Agent claimed: ").append(it).append('\n') }
    quote("Observation", result.observation)
    result.checks.forEach { check ->
        append("  - Check ").append(check.kind).append(": ").append(check.status.name)
            .append(" — ").append(check.detail.trim().take(MAX_CHECK_DETAIL)).append('\n')
    }
    result.judge?.let { judge -> appendJudge(judge, result.judgeInconclusive) }
    if (result.executionStatus != null && result.executionStatus != result.status) {
        append("  - Execution outcome: **").append(result.executionStatus.name).append("** · verification: ")
            .append(result.verificationState.name.lowercase().replace('_', ' ')).append('\n')
    }
    result.judgeQueueWaitMs?.let { append("  - Judge queue wait: ").append(it).append(" ms\n") }
    result.judgmentDurationMs?.let { append("  - Judge duration: ").append(it).append(" ms\n") }
    result.agentError?.let { append("  - Marked as an agent error: ").append(it.trim().replace('\n', ' ')).append('\n') }
    result.screenshotPath?.let { append("  - Screenshot: `").append(it).append("`\n") }
    result.startScreenshotPath?.let { append("  - Start screenshot: `").append(it).append("`\n") }
    result.sampleScreenshotPaths.forEachIndexed { index, path ->
        append("  - Playback sample ").append(index + 1).append(" screenshot: `").append(path).append("`\n")
    }
    if (result.logStartOffset != null && result.logEndOffset != null) {
        append("  - Log bytes ").append(result.logStartOffset).append("–").append(result.logEndOffset).append('\n')
    }
    result.note?.let { append("  - Note: ").append(it).append('\n') }
    if (result.issueRequested) {
        append("  - An issue was requested for this step").append(result.issueId?.let { " (draft `$it`)" }.orEmpty()).append(".\n")
    }
    result.attemptHistory.dropLast(1).forEach { attempt ->
        append("  - Earlier attempt ").append(attempt.attempt).append(" (").append(attempt.status.name.lowercase()).append(")")
            .append(" · ").append(attempt.durationMs / MILLIS_PER_SECOND).append("s · ").append(attempt.retryReason).append('\n')
        if (attempt.verificationState == com.indagium.testing.model.VerificationState.PENDING) {
            append("    - Provisional: independent judge pending; execution outcome: ")
                .append(attempt.executionStatus?.name ?: "unavailable").append('\n')
        }
        if (attempt.executionStatus != null && attempt.executionStatus != attempt.status) {
            append("    - Execution outcome: ").append(attempt.executionStatus.name)
                .append(" · verification: ").append(attempt.verificationState.name.lowercase().replace('_', ' ')).append('\n')
        }
        attempt.judgeQueueWaitMs?.let { append("    - Judge queue wait: ").append(it).append(" ms\n") }
        attempt.judgmentDurationMs?.let { append("    - Judge duration: ").append(it).append(" ms\n") }
        attempt.agentClaim?.let { append("    - Agent claim: ").append(it).append('\n') }
        quote("Attempt ${attempt.attempt} observation", attempt.observation)
        attempt.checks.filter { it.status == CheckStatus.FAIL || it.status == CheckStatus.ERROR }.forEach { check ->
            append("    - Failed check ").append(check.kind).append(": ").append(check.detail.trim().take(MAX_CHECK_DETAIL)).append('\n')
        }
        attempt.judge?.let { judge ->
            append("    - Judge: ").append(judge.verdict.name)
                .append(judge.usage?.let { usage -> " · ${usage.summaryLabel()}" }.orEmpty()).append('\n')
        }
        attempt.screenshotPath?.let { append("    - Screenshot: `").append(it).append("`\n") }
        if (attempt.logStartOffset != null && attempt.logEndOffset != null) {
            append("    - Log bytes ").append(attempt.logStartOffset).append("–").append(attempt.logEndOffset).append('\n')
        }
    }
}

/** The judge's verdict on a step with what it cost: the problem it had, its usage, its time, its reasoning and its suggested fix. */
private fun StringBuilder.appendJudge(judge: StepJudgement, inconclusive: Boolean) {
    append("  - Judge: **").append(judge.verdict.name).append("** (").append(judge.classification.name.lowercase()).append(")")
    if (inconclusive) append(" — independent verification was inconclusive")
    append('\n')
    judge.error?.let { append("    - Judge problem: ").append(it).append('\n') }
    judge.usage?.let { append("    - Judge attempt usage: ").append(it.summaryLabel()).append('\n') }
    judge.timing?.let { append("    - Judge time: ").append(it.summaryLabel()).append('\n') }
    judge.reasoning.takeIf { it.isNotBlank() }?.let { append("    - Reasoning: ").append(it.trim().replace('\n', ' ')).append('\n') }
    judge.suggestedFix?.let { fix -> appendFix(fix, judge.fixApplied, judge.id) }
}

/** Who performed a manual or script step and how it ended, and whom a failure nobody judged is blamed on. */
private fun StringBuilder.appendPerformer(result: StepResult) {
    result.performedByLine()?.let { append("  - ").append(it).append('\n') }
    result.classification?.let { append("  - Classification: ").append(it.name.lowercase().replace('_', ' ')).append('\n') }
}

private fun StringBuilder.appendFix(fix: StepFix, applied: Boolean, ref: String) {
    append("    - Suggested step fix (`").append(ref).append("`)").append(if (applied) " — applied" else "").append(":\n")
    fix.action?.let { append("      - Action: ").append(it.trim().replace('\n', ' ')).append('\n') }
    fix.expected?.let { append("      - Expected: ").append(it.trim().replace('\n', ' ')).append('\n') }
    fix.note?.let { append("      - Note: ").append(it.trim().replace('\n', ' ')).append('\n') }
}

private fun StringBuilder.comparison(run: TestRun, comparison: JudgeComparison) {
    append("- ").append(comparison.stepNumber).append(". ").append(comparison.action.trim()).append(" — ")
    append(comparison.verdicts.entries.joinToString(", ") { (laneId, verdict) ->
        "${run.lane(laneId)?.config?.target?.label() ?: laneId}: ${verdict.name}"
    })
    append(" (").append(comparison.classification.name.lowercase()).append(")\n")
    comparison.error?.let { append("  - Judge problem: ").append(it).append('\n') }
    comparison.usage?.let { append("  - Judge usage: ").append(it.summaryLabel()).append('\n') }
    comparison.explanation.takeIf { it.isNotBlank() }?.let { append("  - ").append(it.trim().replace('\n', ' ')).append('\n') }
    comparison.suggestedFix?.let { appendFix(it, comparison.fixApplied, comparison.id) }
}

private fun StringBuilder.case(case: CaseResult) {
    append("\n#### ").append(case.caseName)
    if (case.iteration > 1) append(" (run ").append(case.iteration).append(')')
    append(" — ").append(case.status?.name ?: "running").append('\n')
    if (case.flaky) append("- Flaky: recovered on case attempt ").append(case.caseAttempt).append('\n')
    case.agentUsage?.let { append("- Agent usage: ").append(it.summaryLabel()).append('\n') }
    case.judgeUsage?.let { append("- Inline judge usage: ").append(it.summaryLabel()).append('\n') }
    case.externalToolCalls?.let {
        append("- External MCP actor usage: ").append(if (it == 0L) "Tools 0" else "Tools $it · Tokens unavailable · Partial").append('\n')
    }
    case.note?.let { append(it).append('\n') }
    case.priorAttempts.forEach { attempt ->
        append("- Earlier case attempt ").append(attempt.attempt).append(": ").append(attempt.status.name)
            .append(" · ").append(((attempt.finishedAt ?: attempt.startedAt) - attempt.startedAt).coerceAtLeast(0) / MILLIS_PER_SECOND).append("s")
            .append(attempt.note?.let { " · $it" }.orEmpty()).append('\n')
    }
    case.steps.forEach { step(it) }
}

private fun StringBuilder.lane(lane: LaneResult) {
    append("\n### Lane ").append(lane.config.target.label()).append(" — ").append(lane.status.name).append('\n')
    lane.aiUsage()?.let { append("Lane usage: ").append(it.summaryLabel()).append('\n') }
    append(
        if (lane.config.profileId != null) {
            "Driven by AI profile `${lane.config.profileId}`" +
                lane.config.modelAndEffortLabel().let { if (it.isEmpty()) "" else " ($it)" } + ".\n"
        } else {
            "Driven externally over MCP.\n"
        },
    )
    lane.error?.let { append("Error: ").append(it).append('\n') }
    lane.cases.forEach { case(it) }
    lane.toolCalls.takeLast(MAX_TOOL_ACTIVITY_IN_MARKDOWN).forEach { call ->
        append("- Tool `").append(call.toolName).append("` · ").append(call.status.name)
            .append(" · case `").append(call.caseId).append("`, step `").append(call.stepId).append("`, iteration ")
            .append(call.iteration).append(", attempt ").append(call.attempt).append('\n')
        if (call.argumentsPreview.isNotBlank()) append("  - Arguments: `").append(call.argumentsPreview).append("`\n")
        if (call.resultPreview.isNotBlank()) quote("Tool result", call.resultPreview)
    }
    lane.toolActivityPath?.let { append("Full tool activity stream: `").append(it).append("`\n") }
}

internal fun TestRun.toMarkdown(): String = withRedactedToolPreviews().renderMarkdown()

private fun TestRun.renderMarkdown(): String = buildString {
    append("# Test run: ").append(suite.name).append('\n')
    append("\n- Status: **").append(status.name).append("**\n")
    append("- Run id: `").append(id).append("`\n")
    append("- Started: ").append(format(startedAt)).append(" · finished: ").append(format(finishedAt)).append('\n')
    append("- Repeat: ").append(config.repeat).append(" · tool-call limit per case: ").append(config.caseToolCallLimit).append('\n')
    append("- AI usage total: ").append(aiUsage()?.summaryLabel() ?: "unavailable").append('\n')
    if (config.judgeActive) append("- Judge: AI profile `").append(config.judgeProfileId).append("`, mode ").append(config.judge.wire).append('\n')
    warnings.forEach { append("- Warning: ").append(it).append('\n') }
    error?.let { append("- Error: ").append(it).append('\n') }
    lanes.forEach { lane(it) }
    if (comparisons.isNotEmpty()) {
        append("\n### Where the lanes disagreed\n")
        comparisons.forEach { comparison(this@renderMarkdown, it) }
    }
}

private const val MAX_CHECK_DETAIL = 400
private const val MAX_TOOL_ACTIVITY_IN_MARKDOWN = 100
