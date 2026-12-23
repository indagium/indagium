package com.indagium.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.indagium.model.DANGER_RED

// The root window's dialogs about the app itself: settings, startup, stored data, tools and device access.

/** Error messages from workspace profiles and log layouts. */
@Composable
internal fun AppLayoutErrorDialogs(state: AppState) {
    state.workspaceProfileError?.let { message ->
        AppMessageDialog(400.dp, "Workspace profile", message, messageMaxLines = 4, onDismiss = { state.workspaceProfileError = null })
    }

    state.logViewLayoutError?.let { message ->
        AppMessageDialog(400.dp, "Log layout", message, messageMaxLines = 4, onDismiss = { state.logViewLayoutError = null })
    }
}

/** Settings, then the dialogs a launch can raise: license, setup assistant, release notes, support and update. */
@Composable
internal fun AppStartupDialogs(state: AppState, windowSize: IntSize, onLicenseDeclined: () -> Unit) {
    // ── Settings dialog ───────────────────────────────────────
    if (state.settingsOpen) {
        // Clicking outside used to close the dialog unconditionally, bypassing the AI
        // providers section's unsaved-changes guard entirely - disabled so the only way
        // out is through a control SettingsDialog itself gates (X, Done, Escape).
        var settingsRequestClose by remember { mutableStateOf<() -> Unit>({ state.settingsOpen = false }) }
        // usePlatformDefaultWidth defaults to true, which silently clamps this dialog's
        // content to Android's ported "preferred dialog width" (580dp on a window this
        // size) no matter what width SettingsDialog's own Box requests — disabled so the
        // sidebar + content layout actually gets the width it asks for.
        Dialog(
            onDismissRequest = { settingsRequestClose() },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        ) {
            SettingsDialog(
                state,
                onDismiss = { state.settingsOpen = false },
                onRequestCloseChanged = { settingsRequestClose = it },
                // The dialog is a layer of its own, so it takes the main window's size from here to leave a margin around itself.
                windowSize = windowSize,
            )
        }
    }

    if (state.licenseAgreementOpen && !state.needsLicenseAcceptance) {
        LicenseAgreementDialog(mandatory = false, onDismiss = { state.licenseAgreementOpen = false })
    }

    if (state.needsLicenseAcceptance) {
        LicenseAgreementDialog(
            mandatory = true,
            onAccept = state::acceptLicenseAgreement,
            onDecline = onLicenseDeclined,
        )
    }

    // The setup assistant waits behind the license and update dialogs; the support popup
    // in turn waits for the assistant so a first run isn't greeted by two dialogs at once.
    if (state.setupAssistantManager.setupAssistantOpen && !state.needsLicenseAcceptance && !state.updateManager.updateDialogVisible) {
        Dialog(
            onDismissRequest = { state.setupAssistantManager.skipSetupAssistant() },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        ) {
            SetupAssistantDialog(state)
        }
    }

    val startupAnnouncementsBlocked = state.needsLicenseAcceptance || state.updateManager.updateDialogVisible || state.setupAssistantManager.setupAssistantOpen
    if (state.releaseAnnouncementManager.releaseAnnouncementStep != null && !startupAnnouncementsBlocked) {
        ReleaseAnnouncementDialog(state)
    }

    if (state.supportPromptManager.supportDialogOpen && !startupAnnouncementsBlocked && state.releaseAnnouncementManager.releaseAnnouncementStep == null) {
        SupportDialog(state)
    }

    if (state.updateManager.updateDialogVisible) {
        UpdateDialog(state)
    }
}

/** The popups that show one thing in full: the source of a log line, and a structured record. */
@Composable
internal fun AppDetailDialogs(state: AppState, onReclaimFocus: () -> Unit) {
    state.sourceCodeView?.let { view ->
        SourceCodeDialog(state, view, onDismiss = { state.sourceCodeView = null })
    }

    state.recordDetailsEntry?.let { recordEntry ->
        LogRecordDetailsDialog(
            entry = recordEntry,
            onCopy = state::copyToClipboard,
            onDismiss = { state.recordDetailsEntry = null },
            onReclaimFocus = onReclaimFocus,
        )
    }
}

/** Confirmations for deleting stored data. */
@Composable
internal fun AppDataDialogs(state: AppState, onResetAppData: () -> Unit) {
    if (state.cacheClearConfirmOpen) {
        AppConfirmDialog(
            width = 400.dp,
            title = "Clear temporary data?",
            message = "Deletes cached archive data that no open tab uses, and app-managed notes. Keeps settings, the current " +
                "session/autosave, saved filters, source and case indexes, diagnostics, and " +
                "integration data. It does not reset Indagium.",
            confirmLabel = "Clear temporary data",
            onConfirm = { state.confirmClearCache() },
            onCancel = { state.cancelClearCache() },
            messageMaxLines = Int.MAX_VALUE,
            mustRead = true,
            buttonAlignment = Alignment.End,
        )
    }

    if (state.resetAppDataConfirmOpen) ResetAppDataDialog(state, onResetAppData)
}

@Composable
private fun ResetAppDataDialog(state: AppState, onResetAppData: () -> Unit) {
    AppCardDialog(440.dp, { state.cancelResetAppData() }) {
        val tc = tc()
        var confirmation by remember { mutableStateOf("") }
        AppDialogHeading(
            "Reset app data?",
            "Permanently deletes all data stored by Indagium in “${state.appCachePath}” and then closes " +
                "the app. Your logs, source folders, exports, and Default save folder are kept.",
            maxLines = Int.MAX_VALUE,
            messageColor = tc.ts,
        )
        Spacer(Modifier.height(12.dp))
        AppText("Type RESET to continue", color = tc.ts, fontSize = 11.sp)
        Spacer(Modifier.height(4.dp))
        BasicTextField(
            value = confirmation,
            onValueChange = { confirmation = it },
            singleLine = true,
            textStyle = TextStyle(color = tc.tx, fontSize = 12.sp, fontFamily = LocalUiFontFamily.current),
            cursorBrush = SolidColor(tc.ac),
            modifier = Modifier.fillMaxWidth().border(1.dp, tc.br, RoundedCornerShape(5.dp)).padding(8.dp),
        )
        state.resetAppDataError?.let {
            Spacer(Modifier.height(8.dp))
            AppText(it, color = DANGER_RED, fontSize = 11.sp, maxLines = Int.MAX_VALUE)
        }
        Spacer(Modifier.height(14.dp))
        AppDialogButtons(Alignment.End) {
            DialogActionButton(
                "Reset app data",
                active = true,
                enabled = confirmation == "RESET",
                danger = true,
            ) {
                if (state.deleteAllAppData()) onResetAppData()
            }
            DialogActionButton("Cancel", active = false) { state.cancelResetAppData() }
        }
    }
}

/** Reference and editor dialogs opened from somewhere in the window. */
@Composable
internal fun AppToolDialogs(state: AppState, windowSize: IntSize) {
    // ── Keyboard shortcuts dialog ─────────────────────────────
    if (state.shortcutsOpen) {
        // usePlatformDefaultWidth defaults to true and silently caps dialog content to
        // ~580dp regardless of any width modifier inside — must disable it for the
        // 3-column layout to actually get the width it asks for.
        Dialog(
            onDismissRequest = { state.shortcutsOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            KeyboardShortcutsDialog { state.shortcutsOpen = false }
        }
    }

    // ── Capture scripts guide ─────────────────────────────────
    // Laid on top of any dialog that opened it (a script configuration, say), so closing it returns to that dialog.
    state.captureGuidePage?.let { guidePage ->
        CaptureScriptsGuideDialog(
            page = guidePage,
            onSelectPage = { state.captureGuidePage = it },
            onClose = { state.captureGuidePage = null },
            actions = remember(state) { CaptureGuideActions(initialDirectory = state::initialSaveDialogDir) },
            windowSize = windowSize,
        )
    }

    // ── MCP connection info dialog ────────────────────────────
    // Uses the persisted connection token when the server is off or still binding, so a
    // click opens immediately instead of waiting for an unrelated recomposition.
    if (state.mcpInfoOpen) {
        val token = state.connectionInfoToken()
        Dialog(onDismissRequest = { state.mcpInfoOpen = false }) {
            McpInfoDialog(state = state, port = state.settings.mcpControlPort, token = token) { state.mcpInfoOpen = false }
        }
    }

    // ── Case Library dialog ───────────────────────────────────
    if (state.caseLibraryManager.caseLibraryTabId != null) {
        // usePlatformDefaultWidth defaults to true and silently caps dialog content to
        // ~580dp regardless of any width modifier inside — must disable it for the
        // 900dp-wide layout to actually get the width it asks for.
        Dialog(
            onDismissRequest = { state.caseLibraryManager.closeCaseLibrary() },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            CaseLibraryDialog(state = state, onDismiss = { state.caseLibraryManager.closeCaseLibrary() })
        }
    }

    // ── Custom AI command editor dialog ───────────────────────
    state.customCommandEditorTarget?.let { target ->
        Dialog(onDismissRequest = { state.customCommandEditorTarget = null }) {
            CustomAiCommandEditorDialog(state = state, target = target) { state.customCommandEditorTarget = null }
        }
    }

    // ── Source folder project info dialog ─────────────────────
    state.sourceFolderInfoEditorTarget?.let { path ->
        Dialog(onDismissRequest = { state.sourceFolderInfoEditorTarget = null }) {
            SourceFolderInfoDialog(state = state, path = path) { state.sourceFolderInfoEditorTarget = null }
        }
    }
}

/** An outside AI client asking for access to a device; dismissing the dialog denies it. */
@Composable
internal fun AppDeviceApprovalDialog(state: AppState) {
    state.externalDeviceAiApprovals.firstOrNull()?.let { approval ->
        var answered by remember(approval.requestId) { mutableStateOf(false) }
        Dialog(onDismissRequest = {
            if (!answered) {
                answered = true
                state.resolveExternalDeviceAiApproval(approval.requestId, false)
            }
        }) {
            val colors = tc()
            Column(
                Modifier.widthIn(min = 360.dp, max = 500.dp)
                    .background(colors.p, RoundedCornerShape(10.dp))
                    .border(1.dp, colors.br, RoundedCornerShape(10.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val action = approval.action
                if (action == null) {
                    AppText("Allow device access?", color = colors.tx, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    AppText(
                        "${approval.clientName} wants to view and control ${approval.deviceLabel}. " +
                            "Screen images may be sent to the connected AI provider. This approval lasts for this MCP session.",
                        color = colors.td,
                        fontSize = 12.sp,
                        maxLines = 6,
                    )
                } else {
                    ExternalActionApprovalBody(action)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    AppButton(
                        "Deny",
                        onClick = {
                            if (!answered) {
                                answered = true
                                state.resolveExternalDeviceAiApproval(approval.requestId, false)
                            }
                        },
                        enabled = !answered,
                    )
                    AppButton(
                        approval.action?.allowLabel ?: "Allow for this session",
                        onClick = {
                            if (!answered) {
                                answered = true
                                state.resolveExternalDeviceAiApproval(approval.requestId, true)
                            }
                        },
                        variant = ButtonVariant.Primary,
                        enabled = !answered,
                    )
                }
            }
        }
    }
}
