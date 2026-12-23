package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.update.SponsorChecker
import kotlinx.coroutines.*

// Minimum gap between two "Do you like Indagium?" support popups (see supportPromptDue,
// maybeShowSupportPromptOnStartup below).
private const val SUPPORT_PROMPT_INTERVAL_MS = 10L * 24 * 60 * 60 * 1000

// Owns the support popup ("Do you like Indagium?", ui/SupportDialog.kt): whether it is open, the sponsor link and when it is due.
// Takes no lock.
internal class SupportPromptManager(
    private val appState: AppState,
    private val sponsorChecker: SponsorChecker,
) {
    // ── Support popup ("Do you like Indagium?", see ui/SupportDialog.kt) ──────
    var supportDialogOpen by mutableStateOf(false)

    // Null until openSupportDialog()'s one-shot fetch resolves; stays null (no Sponsor button)
    // when FUNDING.yml doesn't exist yet or the fetch fails.
    var sponsorUrl by mutableStateOf<String?>(null)

    // Guards the one-shot sponsor fetch to once per session (not once per dialog open) — the
    // manual "Support project" link in Settings and an auto-shown popup both call openSupportDialog,
    // and after the first successful (or failed) check there's nothing new to learn until restart.
    private var sponsorCheckStarted = false

    /** Pure and testable on its own: due once [now] is at least [SUPPORT_PROMPT_INTERVAL_MS] past
     *  [last], and never due before any prompt has ever been recorded ([last] == 0). */
    internal fun supportPromptDue(now: Long, last: Long): Boolean =
        last > 0 && now - last >= SUPPORT_PROMPT_INTERVAL_MS

    /**
     * Called once at startup (see Main.kt). First run ever just records [now] as a baseline and
     * never opens the popup, so the first prompt lands a full interval after first use rather than
     * greeting a brand-new user immediately. Otherwise opens only when due AND the license gate
     * isn't blocking the UI yet.
     */
    fun maybeShowSupportPromptOnStartup(now: Long = System.currentTimeMillis()) {
        if (appState.settings.suppressSupportPrompt) return
        val last = appState.settings.lastSupportPromptAt
        if (last == 0L) {
            appState.updateSettings { it.copy(lastSupportPromptAt = now) }
            return
        }
        if (supportPromptDue(now, last) && !appState.needsLicenseAcceptance) {
            openSupportDialog()
            appState.updateSettings { it.copy(lastSupportPromptAt = now) }
        }
    }

    /** Opens the popup. Used both by the startup auto-prompt and by the manual "Support project"
     *  link in Settings — a manual open never touches lastSupportPromptAt, so it doesn't reset the
     *  10-day timer. */
    fun openSupportDialog() {
        supportDialogOpen = true
        if (!sponsorCheckStarted) {
            sponsorCheckStarted = true
            appState.ioScope.launch {
                sponsorUrl = sponsorChecker.fetchSponsorUrl()
            }
        }
    }

    /** Every dismissal path (Star, Sponsor, Already starred, Not now, Esc) routes through here. */
    fun dismissSupportDialog() {
        supportDialogOpen = false
    }

    /** Edition-gated mutation; a saved choice suppresses automatic prompts but leaves manual support access available. */
    fun setSupportPromptSuppressed(suppressed: Boolean): Boolean {
        if (!appState.editionService.current.value.canDisableSupportReminders) return false
        appState.updateSettings { it.copy(suppressSupportPrompt = suppressed) }
        return true
    }
}
