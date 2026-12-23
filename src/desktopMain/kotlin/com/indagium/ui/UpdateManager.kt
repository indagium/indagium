package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.debug.AppLogger
import com.indagium.generated.BuildInfo
import com.indagium.update.ReleaseInfo
import com.indagium.update.RuntimePackage
import com.indagium.update.UpdateCheckResult
import com.indagium.update.UpdateChecker
import com.indagium.update.assetForCurrentOs
import com.indagium.update.runtimePackageForCurrentProcess
import kotlinx.coroutines.*
import java.io.File

// Owns the update check: the release found, the check status, the download progress and the skip / dismiss actions.
// Takes no lock; its state is Compose snapshot state, written from the UI thread and from appState.ioScope.
internal class UpdateManager(
    private val appState: AppState,
    private val updateChecker: UpdateChecker,
    private val updateSavePicker: (String, String, File?) -> File?,
    private val fileRevealer: (File) -> Unit,
) {
    // ── Update check (see update/UpdateChecker.kt) ─────────────────────
    var availableUpdate by mutableStateOf<ReleaseInfo?>(null)

    var updateCheckStatus by mutableStateOf<UpdateStatus>(UpdateStatus.Idle)

    var updateDownload by mutableStateOf<UpdateDownloadState>(UpdateDownloadState.Idle)

    // skipUpdate() only records the skipped version — it never clears availableUpdate — so this
    // stays the single source of truth for whether the popup should be showing right now, both
    // right after a check and after the app restarts with a still-current availableUpdate.
    val updateDialogVisible: Boolean
        get() = availableUpdate?.let { it.version != appState.settings.skippedUpdateVersion } == true

    // manual distinguishes a user-initiated "Check now" (Settings) from the silent startup check
    // (Main.kt): only a manual check surfaces a failure via updateCheckStatus, so a flaky network
    // at launch never shows the user an error they didn't ask about.
    fun checkForUpdates(manual: Boolean) {
        updateCheckStatus = UpdateStatus.Checking
        appState.ioScope.launch {
            when (val result = updateChecker.fetchLatest()) {
                is UpdateCheckResult.Available -> {
                    availableUpdate = result.release
                    // The "an update exists" fact lives in availableUpdate itself (and drives the
                    // dialog); status returns to Idle rather than a misleading "UpToDate".
                    updateCheckStatus = UpdateStatus.Idle
                    AppLogger.info("update", "Update available: v${result.release.version}")
                }
                UpdateCheckResult.UpToDate -> {
                    availableUpdate = null
                    updateCheckStatus = UpdateStatus.UpToDate(BuildInfo.APP_VERSION)
                    AppLogger.info("update", "Up to date (v${BuildInfo.APP_VERSION})")
                }
                is UpdateCheckResult.Unavailable -> {
                    updateCheckStatus = if (manual) UpdateStatus.Failed(result.reason) else UpdateStatus.Idle
                    AppLogger.error("update", "Update check failed: ${result.reason}")
                }
            }
        }
    }

    fun skipUpdate() {
        appState.updateSettings { it.copy(skippedUpdateVersion = availableUpdate?.version) }
        availableUpdate = null
    }

    fun dismissUpdateForNow() {
        availableUpdate = null
    }

    // No OS-matching asset (assetForCurrentOs), including a Flatpak package-manager install, is a
    // no-op here. UpdateDialog shows Flatpak's update command rather than a release download.
    fun downloadUpdate() {
        if (runtimePackageForCurrentProcess() == RuntimePackage.FLATPAK) return
        val release = availableUpdate ?: return
        val asset = assetForCurrentOs(release.assets) ?: return
        // A native FileDialog.SAVE prompt for ONE file, seeded with the asset's own name — see
        // pickSaveFile's doc comment for why this needs no directory-only picker the way other
        // folder-choosing flows do. A cancel surfaces as null here (pickSaveFile already collapses
        // AWT's null-file/null-directory cancel signals into a single null).
        //
        // Resolved through initialDirectoryForPicker (not passed raw) so a legacy updateDownloadDir
        // left over from before this seam existed — which could hold a FILE path rather than a
        // directory — still seeds the dialog with a real folder instead of silently falling back to
        // whatever default AWT picks for a non-directory `directory`. Done here, at the call site,
        // rather than inside pickSaveFile itself: the updateSavePicker seam is exactly what tests
        // substitute a fake for (bypassing pickSaveFile entirely), so resolving downstream of the
        // seam would leave that fake path — and this exact regression — uncovered.
        val initialDir = initialDirectoryForPicker(appState.settings.updateDownloadDir?.let(::File))
        val chosenFile = updateSavePicker("Save Update", asset.name, initialDir) ?: return
        val chosenDir = chosenFile.parentFile ?: return
        appState.updateSettings { it.copy(updateDownloadDir = chosenDir.absolutePath) }
        updateDownload = UpdateDownloadState.InProgress(0f)
        AppLogger.info("update", "Update download started")
        appState.ioScope.launch {
            runCatching {
                updateChecker.downloadAsset(asset, chosenFile) { bytesRead, total ->
                    val fraction = if (total > 0) (bytesRead.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                    updateDownload = UpdateDownloadState.InProgress(fraction)
                }
            }.onSuccess { file ->
                updateDownload = UpdateDownloadState.Done(file)
                AppLogger.info("update", "Update download completed")
                fileRevealer(file)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                updateDownload = UpdateDownloadState.Failed(error.message ?: "Download failed.")
                AppLogger.error("update", "Update download failed", error)
            }
        }
    }
}
