package com.indagium.ui

import androidx.compose.runtime.*
import com.indagium.model.*
import com.indagium.ui.holiday.holidayThemesFor

// Owns the versioned release announcement: which release and step is shown, its page and the theme preview.
// Takes no lock.
internal class ReleaseAnnouncementManager(private val appState: AppState) {
    // ── Versioned release announcements ──────────────────────────────────────────
    internal var releaseAnnouncement by mutableStateOf<ReleaseAnnouncement?>(null)
        private set

    internal var releaseAnnouncementStep by mutableStateOf<ReleaseAnnouncementStep?>(null)
        private set

    internal var releaseAnnouncementPage by mutableIntStateOf(0)
        private set

    internal var releaseAnnouncementPreviewPack by mutableStateOf<HolidayPack?>(null)
        private set

    /** The mode of the previewed card: true for its dark version, false for the light one (meaningful while a pack is previewed). */
    internal var releaseAnnouncementPreviewDark by mutableStateOf(false)
        private set

    private fun canUseAnnounced(pack: HolidayPack, release: ReleaseAnnouncement): Boolean =
        pack in release.themes && pack in holidayThemesFor(appState.editionService.current.value)

    /** Previews [pack] in its light or [dark] version (not one this edition has locked): the whole app re-themes, the settings stay untouched. */
    internal fun previewAnnouncedTheme(pack: HolidayPack, dark: Boolean) {
        if (releaseAnnouncementStep == ReleaseAnnouncementStep.HOLIDAY_THEMES && releaseAnnouncement?.let { canUseAnnounced(pack, it) } == true) {
            releaseAnnouncementPreviewPack = pack
            releaseAnnouncementPreviewDark = dark
        }
    }

    internal fun settingsForReleaseThemePreview(): AppSettings =
        releaseAnnouncementPreviewPack?.let { pack ->
            appState.settings.copy(holiday = appState.settings.holiday.applyAnnouncedTheme(pack, announcedLightness(releaseAnnouncementPreviewDark)))
        } ?: appState.settings

    internal fun maybeShowReleaseAnnouncementOnStartup(release: ReleaseAnnouncement = loadReleaseAnnouncement()) {
        val step = initialReleaseStep(release, appState.settings.lastSeenWhatsNewVersion, appState.settings.lastSeenHolidayAnnouncementVersion)
        releaseAnnouncement = release.takeIf { step != null }
        releaseAnnouncementStep = step
        releaseAnnouncementPage = 0
        releaseAnnouncementPreviewPack = null
        releaseAnnouncementPreviewDark = false
    }

    internal fun previewReleaseAnnouncement() {
        releaseAnnouncement = releaseAnnouncementPreview()
        releaseAnnouncementStep = ReleaseAnnouncementStep.WHATS_NEW
        releaseAnnouncementPage = 0
        releaseAnnouncementPreviewPack = null
        releaseAnnouncementPreviewDark = false
    }

    internal fun releaseAnnouncementPrevious() {
        releaseAnnouncementPage = (releaseAnnouncementPage - 1).coerceAtLeast(0)
    }

    internal fun releaseAnnouncementNext() {
        val release = releaseAnnouncement ?: return
        if (releaseAnnouncementStep != ReleaseAnnouncementStep.WHATS_NEW) return
        if (releaseAnnouncementPage < release.pages.lastIndex) {
            releaseAnnouncementPage++
        } else {
            finishWhatsNew()
        }
    }

    internal fun finishWhatsNew() {
        val release = releaseAnnouncement ?: return
        if (releaseAnnouncementStep != ReleaseAnnouncementStep.WHATS_NEW) return
        if (!release.preview) appState.updateSettings { it.copy(lastSeenWhatsNewVersion = release.version) }
        releaseAnnouncementPage = 0
        releaseAnnouncementStep = if (release.preview && release.themes.isNotEmpty() ||
            themeAnnouncementDue(release, appState.settings.lastSeenHolidayAnnouncementVersion)
        ) {
            ReleaseAnnouncementStep.HOLIDAY_THEMES
        } else {
            null
        }
        if (releaseAnnouncementStep == null) releaseAnnouncement = null
    }

    /**
     * Closes the theme step: [pack] (when it was announced and this edition has it) is switched on with [lightness] (null keeps the user's own);
     * null [pack] is Skip.
     */
    internal fun finishHolidayAnnouncement(pack: HolidayPack? = null, lightness: HolidayLightness? = null) {
        val release = releaseAnnouncement ?: return
        if (releaseAnnouncementStep != ReleaseAnnouncementStep.HOLIDAY_THEMES) return
        val validPack = pack?.takeIf { canUseAnnounced(it, release) }
        if (!release.preview || validPack != null) {
            appState.updateSettings { current ->
                current.copy(
                    holiday = validPack?.let { current.holiday.applyAnnouncedTheme(it, lightness) } ?: current.holiday,
                    lastSeenHolidayAnnouncementVersion = if (release.preview) current.lastSeenHolidayAnnouncementVersion else release.version,
                )
            }
        }
        releaseAnnouncementStep = null
        releaseAnnouncement = null
        releaseAnnouncementPreviewPack = null
        releaseAnnouncementPreviewDark = false
    }
}
