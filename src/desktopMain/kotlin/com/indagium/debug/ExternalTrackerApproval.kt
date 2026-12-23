package com.indagium.debug

import com.indagium.testing.model.IssueAttachment
import com.indagium.testing.model.IssueDestination
import com.indagium.testing.model.IssueDraft
import com.indagium.testing.run.formatByteSize
import com.indagium.ui.AppState
import com.indagium.ui.ExternalActionDetails
import com.indagium.ui.buildIssueSeed
import com.indagium.ui.trackerPreflightProblem
import com.indagium.ui.withOverrides
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// What the user is shown before an EXTERNAL MCP client may send an issue to the issue tracker (send_issue_to_tracker, or
// create_issue_from_step with destination tracker). The issue text and its evidence go to an AI agent and to an external service,
// so every call needs the user's yes and the dialog names the tracker, the agent, the issue and every attachment the agent will be
// able to read. A call that cannot be described (no tracker set up, unknown issue or step, unreadable arguments) is refused
// without running the tool. A create_issue_from_step call with another destination needs no approval of its own.

private const val MAX_ATTACHMENTS_SHOWN = 12
private const val DECLINED_TRACKER_MESSAGE = "The user declined to send this issue to the issue tracker, or did not answer in time; nothing was sent."
private const val TRACKER_SEND_SUMMARY =
    " wants to send an issue to the issue tracker. An AI agent files it with the tracker's tools; the text below and the attachments listed " +
        "can be read by that agent and are sent to the tracker."

private class TrackerIssuePreview(val title: String, val severity: String, val attachments: List<IssueAttachment>)

private fun IssueDraft.preview() = TrackerIssuePreview(
    title = title,
    severity = severity.name,
    attachments = attachments.filter { it.include },
)

/** The draft a send or a create-from-step call would file, or the reason there is none. */
private sealed interface TrackerPreview {
    class Found(val issue: TrackerIssuePreview) : TrackerPreview

    class Missing(val message: String) : TrackerPreview
}

private suspend fun previewOfIssue(appState: AppState, issueId: String): TrackerPreview {
    val issue = withContext(Dispatchers.IO) { appState.testRunManager.issueStore.load(issueId) }
        ?: return TrackerPreview.Missing("Issue '$issueId' was not found.")
    return TrackerPreview.Found(issue.draft.preview())
}

@Suppress("ReturnCount") // Each refusal names its own reason.
private suspend fun previewOfStep(appState: AppState, a: ToolArgs): TrackerPreview {
    val overrides = issueOverridesArgument(a)
    val runId = a.requiredString("runId")
    val laneId = a.requiredString("laneId")
    val caseId = a.requiredString("caseId")
    val iteration = a.int("iteration") ?: 1
    val stepId = a.requiredString("stepId")
    val run = appState.testRunManager.testRunCoordinator.loadRun(runId) ?: return TrackerPreview.Missing("Run '$runId' was not found.")
    val existing = run.stepResult(laneId, caseId, iteration, stepId)?.issueId?.let {
        withContext(Dispatchers.IO) { appState.testRunManager.issueStore.load(it) }
    }
    val draft = existing?.draft ?: appState.buildIssueSeed(runId, laneId, caseId, iteration, stepId).getOrElse {
        return TrackerPreview.Missing(it.message ?: "No issue can be made from this step.")
    }.draft
    return TrackerPreview.Found(draft.withOverrides(overrides).preview())
}

private fun attachmentLines(attachments: List<IssueAttachment>): String {
    if (attachments.isEmpty()) return "(none)"
    val shown = attachments.take(MAX_ATTACHMENTS_SHOWN).joinToString("\n") { "${it.label} · ${formatByteSize(it.sizeBytes)}" }
    val hidden = attachments.size - MAX_ATTACHMENTS_SHOWN
    return if (hidden > 0) "$shown\n+ $hidden more" else shown
}

/** A tracker send is approved per call; create_issue_from_step with any other destination sends nothing and needs no approval. */
@Suppress("ReturnCount") // Each refusal names its own reason.
internal suspend fun trackerSendApproval(appState: AppState, toolName: String, a: ToolArgs, clientName: String): PerCallApproval {
    val fromStep = toolName == "create_issue_from_step"
    if (fromStep && a.enum("destination", IssueDestination.entries) != IssueDestination.TRACKER) return PerCallApproval.NotNeeded
    val issueId = if (fromStep) null else a.requiredString("issueId")
    appState.trackerPreflightProblem()?.let { return refusedCall(it) }
    val preview = when (val found = if (issueId == null) previewOfStep(appState, a) else previewOfIssue(appState, issueId)) {
        is TrackerPreview.Found -> found.issue
        is TrackerPreview.Missing -> return refusedCall(found.message)
    }
    val resend = a.bool("resend") == true
    val tracker = appState.settings.tracker
    val profile = appState.settings.aiProviderProfiles.firstOrNull { it.id == tracker.agentProfileId }
    return PerCallApproval.Ask(
        ExternalActionDetails(
            title = "Send an issue to the issue tracker?",
            summary = clientName + TRACKER_SEND_SUMMARY,
            fields = listOfNotNull(
                "Tracker" to "${tracker.displayName} (${tracker.mcpUrl.trim()})",
                "AI profile that files it" to (profile?.let { "${it.displayName} · ${it.kind.label}" } ?: "(none)"),
                "Issue" to "${preview.title} (severity ${preview.severity})",
                "Evidence the agent can read" to attachmentLines(preview.attachments),
                if (resend) "Send again" to "Yes, even if this issue was already sent" else null,
            ),
            allowLabel = "Send to tracker",
            declinedMessage = DECLINED_TRACKER_MESSAGE,
        ),
    )
}
