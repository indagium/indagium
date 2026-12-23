package com.indagium

import com.indagium.model.AppSettings
import com.indagium.model.ChromeEdge
import com.indagium.model.CtrlFTarget
import com.indagium.model.CustomWorkspaceProfile
import com.indagium.model.HolidayIntensity
import com.indagium.model.HolidayLightness
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.HolidaySettings
import com.indagium.model.LogViewPresetId
import com.indagium.model.LogViewSectionId
import com.indagium.model.ProfileAppearance
import com.indagium.model.ProfileBehavior
import com.indagium.model.ProfileLayoutRef
import com.indagium.model.SearchScopeBehavior
import com.indagium.model.ShapeStyle
import com.indagium.model.TabStripPosition
import com.indagium.model.TabStripStyle
import com.indagium.model.ThemePreset
import com.indagium.model.ToolbarAlign
import com.indagium.model.ToolbarPlacement
import com.indagium.model.effectiveToolbarShapeStyle
import com.indagium.ui.AppState
import com.indagium.ui.LogViewLayoutPreset
import com.indagium.ui.WorkspaceProfile
import com.indagium.ui.activeLogViewLayoutRef
import com.indagium.ui.applyLogViewPreset
import com.indagium.ui.applyResolvedProfile
import com.indagium.ui.applyWorkspaceProfile
import com.indagium.ui.currentProfileAppearance
import com.indagium.ui.currentProfileBehavior
import com.indagium.ui.holiday.effectiveThemeColors
import com.indagium.ui.logViewLayoutModified
import com.indagium.ui.logViewPresetActive
import com.indagium.ui.logViewTileContext
import com.indagium.ui.logViewTileVisible
import com.indagium.ui.mkTab
import com.indagium.ui.profileDifferences
import com.indagium.ui.profileSpecFromJson
import com.indagium.ui.resolveWorkspaceProfile
import com.indagium.ui.resolved
import com.indagium.ui.resolvedToolbarFollowsTiles
import com.indagium.ui.saveCurrentAsWorkspaceProfile
import com.indagium.ui.selectedWorkspaceProfile
import com.indagium.ui.settingsFromJson
import com.indagium.ui.settingsJson
import com.indagium.ui.themeColors
import com.indagium.ui.withProfileSpec
import com.indagium.ui.workspaceProfileDifferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceProfileTest {
    @Test
    fun applyingEachProfileMatchesItsSpecWithNoDifferences() {
        for (profile in WorkspaceProfile.entries) {
            val state = AppState()
            state.applyWorkspaceProfile(profile)

            val spec = profile.spec
            assertEquals(profile.id, state.settings.workspaceProfileId, profile.id)
            assertEquals(spec.theme, state.settings.theme, profile.id)
            assertEquals(spec.fontSize, state.settings.fontSize, profile.id)
            assertEquals(spec.showMinimap, state.settings.showMinimap, profile.id)
            assertEquals(spec.toolbarIconOnlyButtons, state.settings.toolbarIconOnlyButtons, profile.id)
            assertEquals(spec.openNewFilesWithUnfiltered, state.settings.openNewFilesWithUnfiltered, profile.id)
            assertEquals(emptyList(), state.workspaceProfileDifferences(), profile.id)
        }
    }

    @Test
    fun builtInProfilesPointAtTheirPresets() {
        val expected = mapOf(
            WorkspaceProfile.CLASSIC to LogViewPresetId.CLASSIC,
            WorkspaceProfile.FOCUSED to LogViewPresetId.FILTER_BAR,
            WorkspaceProfile.COMPARE to LogViewPresetId.LOG_FOCUS,
            WorkspaceProfile.MINIMAL to LogViewPresetId.LOG_FOCUS,
            WorkspaceProfile.LOGCAT_QUERY to LogViewPresetId.FILTER_BAR,
        )
        assertEquals(WorkspaceProfile.entries.toSet(), expected.keys)
        expected.forEach { (profile, preset) -> assertEquals(ProfileLayoutRef.Preset(preset), profile.spec.layout, profile.id) }
    }

    @Test
    fun applyingABuiltInAppliesItsPresetAndShowsItAsActive() {
        for (profile in WorkspaceProfile.entries) {
            val state = AppState()
            // Start from a different arrangement so applying has something to change.
            state.applyLogViewPreset(LogViewLayoutPreset.ANALYSIS)
            state.applyWorkspaceProfile(profile)

            val preset = LogViewLayoutPreset.of((profile.spec.layout as ProfileLayoutRef.Preset).id)
            assertEquals(preset.id, state.settings.lastLogViewPreset, profile.id)
            assertTrue(state.logViewPresetActive(preset), profile.id)
            assertEquals(preset.showsFilterBar, state.filterBarVisible, profile.id)
            assertEquals(ProfileLayoutRef.Preset(preset.id), state.activeLogViewLayoutRef(), profile.id)
        }
    }

    @Test
    fun focusedProfileTurnsTheFilterBarAndNotesOnAndTheRestOff() {
        val state = AppState()
        val tab = mkTab("profile-log", "profile.log", emptyList())
        state.tabs = listOf(tab)
        state.activateTab(tab.id)
        state.updateVideoPanelVisible(true)
        state.updateAiPanelVisible(true)
        state.applyWorkspaceProfile(WorkspaceProfile.FOCUSED)

        assertTrue(state.filterBarVisible)
        assertTrue(state.annotationVisible, "Focused keeps Notes")
        assertFalse(state.filterVisible)
        assertFalse(state.videoPanelVisible)
        assertFalse(state.aiPanelVisible)
        assertTrue(state.logViewPresetActive(LogViewLayoutPreset.FILTER_BAR))
        assertFalse(state.logViewPresetActive(LogViewLayoutPreset.LOG_FOCUS), "Filter bar and Log focus share a tree; the flags tell them apart")
        assertTrue(
            logViewTileVisible(LogViewSectionId.NOTES, state.logViewTileContext(tab), state.settings.logViewHidden),
            "the actual sanitized tile tree and active tab context make Notes visible",
        )
        assertFalse(state.logViewLayoutModified(), "applying Focused leaves the layout unmodified")
    }

    @Test
    fun classicProfileTurnsNotesAndVideoOnAndMinimalTurnsEverythingOff() {
        val state = AppState()
        state.applyWorkspaceProfile(WorkspaceProfile.MINIMAL)
        assertFalse(state.annotationVisible || state.videoPanelVisible || state.aiPanelVisible || state.filterVisible || state.filterBarVisible)

        state.updateAiPanelVisible(true)
        state.applyWorkspaceProfile(WorkspaceProfile.CLASSIC)
        assertTrue(state.filterVisible && state.annotationVisible && state.videoPanelVisible)
        assertFalse(state.filterBarVisible || state.aiPanelVisible)
    }

    @Test
    fun changingTheThemeAfterApplyingReportsOnlyTheme() {
        val state = AppState()
        state.applyWorkspaceProfile(WorkspaceProfile.FOCUSED)
        state.updateSettings { it.copy(theme = ThemePreset.DARK_GITHUB) }

        assertEquals(listOf("Theme"), state.workspaceProfileDifferences())
    }

    @Test
    fun applyingAProfileTurnsOffSeasonalOverridesAndKeepsOtherHolidayPreferences() {
        val spec = WorkspaceProfile.CLASSIC.spec
        val date = LocalDate.of(2026, 10, 31)
        val holidayPreferences = HolidaySettings(
            pack = HolidayPack.PUMPKIN_PATCH,
            lightness = HolidayLightness.LIGHT,
            intensity = HolidayIntensity.CALM,
            funIcons = false,
            pauseWhileBusy = false,
            effectToggles = mapOf("pumpkin.bats" to false),
            tabScene = false,
            filterPicture = false,
            animatePicture = false,
            notesCompanion = false,
        )

        for (mode in listOf(HolidayMode.ALWAYS, HolidayMode.AUTOMATIC)) {
            val before = AppSettings(theme = ThemePreset.DRACULA).copy(holiday = holidayPreferences.copy(mode = mode))
            val after = before.withProfileSpec(spec)

            assertNotEquals(themeColors(spec.theme), effectiveThemeColors(before, date), "$mode should override the profile theme before applying")
            assertEquals(spec.theme, after.theme, "$mode: the profile preset is stored")
            assertEquals(holidayPreferences.copy(mode = HolidayMode.OFF), after.holiday, "$mode: only the seasonal mode changes")
            assertEquals(themeColors(spec.theme), effectiveThemeColors(after, date), "$mode: the profile theme is displayed")
        }
    }

    @Test
    fun togglingPanelsNeverMakesAProfileCustomizedAndReapplyingRestoresTheLayout() {
        val state = AppState()
        state.applyWorkspaceProfile(WorkspaceProfile.MINIMAL)
        state.updateAnnotationVisible(true)
        state.updateFilterBarVisible(true)
        state.updateFilterVisible(true)
        state.updateVideoPanelVisible(true)
        state.updateAiPanelVisible(true)

        assertEquals(emptyList(), state.workspaceProfileDifferences(), "panels belong to the layout, not the profile")

        state.applyWorkspaceProfile(WorkspaceProfile.MINIMAL)
        assertFalse(state.filterBarVisible)
        assertFalse(state.filterVisible)
        assertTrue(state.logViewPresetActive(LogViewLayoutPreset.LOG_FOCUS))
    }

    @Test
    fun noDifferencesAreReportedWithoutASelectedOrKnownProfile() {
        val state = AppState()
        state.updateSettings { it.copy(theme = ThemePreset.DARK_GITHUB) }
        assertNull(state.settings.workspaceProfileId)
        assertEquals(emptyList(), state.workspaceProfileDifferences())

        state.updateSettings { it.copy(workspaceProfileId = "removed_in_a_later_version") }
        assertEquals(emptyList(), state.workspaceProfileDifferences())
    }

    @Test
    fun profileDifferencesNamesEveryMismatchedLookValue() {
        val spec = WorkspaceProfile.CLASSIC.spec
        val settings = AppSettings(
            theme = ThemePreset.DARK_GITHUB,
            fontSize = 14,
            showMinimap = !spec.showMinimap,
            toolbarIconOnlyButtons = !spec.toolbarIconOnlyButtons,
            openNewFilesWithUnfiltered = !spec.openNewFilesWithUnfiltered,
        )

        assertEquals(
            listOf("Theme", "Log font size", "Minimap", "Toolbar labels", "Original panel for new files"),
            profileDifferences(spec, settings),
        )
    }

    @Test
    fun profileIdsAreUniqueAndFromIdResolvesThem() {
        assertEquals(WorkspaceProfile.entries.size, WorkspaceProfile.entries.map { it.id }.toSet().size)
        WorkspaceProfile.entries.forEach { assertEquals(it, WorkspaceProfile.fromId(it.id)) }
        assertNull(WorkspaceProfile.fromId(null))
        assertNull(WorkspaceProfile.fromId("nope"))
        assertTrue(WorkspaceProfile.entries.none { (it.title + it.description).contains("klogg", ignoreCase = true) })
    }

    @Test
    fun workspaceProfileIdRoundTripsThroughSettingsJson() {
        val decoded = settingsFromJson(AppSettings(workspaceProfileId = "logcat_query").settingsJson())!!
        assertEquals("logcat_query", decoded.workspaceProfileId)

        assertNull(settingsFromJson(AppSettings().settingsJson())!!.workspaceProfileId)
    }

    @Test
    fun jsonWithoutTheKeyDecodesToNoProfile() {
        assertNull(settingsFromJson("{}")!!.workspaceProfileId)
    }

    // ---- Appearance / Editor behavior groups --------------------------------------------------------------------------

    private val groupedSpec = WorkspaceProfile.CLASSIC.spec.copy(
        appearance = ProfileAppearance(
            tabStripStyle = TabStripStyle.PILL,
            tabShowSourceStripe = true,
            tabStripPosition = TabStripPosition.LEFT,
            toolbarPlacement = ToolbarPlacement.OWN_EDGE,
            toolbarEdge = ChromeEdge.BOTTOM,
            toolbarAlign = ToolbarAlign.END,
            interfaceScalePercent = 120,
        ),
        behavior = ProfileBehavior(
            ctrlFTarget = CtrlFTarget.TAGS,
            searchScopeBehavior = SearchScopeBehavior.TWO_SEARCHES,
            navScrollMargin = 8,
        ),
    )

    private fun customizedLiveSettings(s: AppSettings) = s.copy(
        tabStripStyle = TabStripStyle.QUIET,
        tabStripPosition = TabStripPosition.RIGHT,
        toolbarPlacement = ToolbarPlacement.OWN_EDGE,
        toolbarEdge = ChromeEdge.LEFT,
        toolbarAlign = ToolbarAlign.END,
        ctrlFTarget = CtrlFTarget.KEYWORD_REGEX,
        interfaceScalePercent = 140,
        navScrollMargin = 12,
        filterListRows = 9,
        tabShowTypeBadge = true,
        verticalTabBarWidthDp = 300f,
    )

    @Test
    fun builtInProfilesDefineBothGroupsInFullAsTheAppDefaults() {
        val defaults = AppSettings()
        for (profile in WorkspaceProfile.entries) {
            // currentProfile* sets every field, so equality also means the built-in leaves no null (keep-live) field.
            assertEquals(currentProfileAppearance(defaults), profile.spec.appearance, "${profile.id}: appearance is the app default, field for field")
            assertEquals(currentProfileBehavior(defaults), profile.spec.behavior, "${profile.id}: behavior is the app default, field for field")
        }
    }

    @Test
    fun applyingAnyBuiltInProfileSetsEveryAppearanceAndBehaviorFieldToTheAppDefault() {
        val defaults = AppSettings()
        for (profile in WorkspaceProfile.entries) {
            val state = AppState()
            state.updateSettings { customizedLiveSettings(it).copy(chromeLocked = true) }

            state.applyWorkspaceProfile(profile)

            val after = state.settings
            assertEquals(currentProfileAppearance(defaults), currentProfileAppearance(after), "${profile.id}: appearance returns to the defaults")
            assertEquals(currentProfileBehavior(defaults), currentProfileBehavior(after), "${profile.id}: behavior returns to the defaults")
            assertTrue(after.chromeLocked, "${profile.id}: the chrome lock is not part of a profile")
            assertEquals(emptyList(), state.workspaceProfileDifferences(), "${profile.id}: nothing is Customized right after applying")
        }
    }

    @Test
    fun savingTheCurrentSetupAsANewProfileThenApplyingAClassicProfileAndTheSavedOneRestoresTheTabs() {
        val defaults = AppSettings()
        val state = AppState()
        state.updateSettings {
            it.copy(
                tabStripStyle = TabStripStyle.PILL,
                toolbarPlacement = ToolbarPlacement.OWN_EDGE,
                toolbarEdge = ChromeEdge.BOTTOM,
                tabStripPosition = TabStripPosition.LEFT,
            )
        }
        val saved = state.saveCurrentAsWorkspaceProfile("Tabs")

        state.applyWorkspaceProfile(WorkspaceProfile.CLASSIC)
        assertEquals(defaults.tabStripStyle, state.settings.tabStripStyle, "a built-in puts the tab style back")
        assertEquals(defaults.toolbarPlacement, state.settings.toolbarPlacement, "and the toolbar placement")
        assertEquals(defaults.tabStripPosition, state.settings.tabStripPosition, "and the tab position")
        assertEquals(defaults.toolbarEdge, state.settings.toolbarEdge)

        state.applyResolvedProfile(requireNotNull(state.resolveWorkspaceProfile(saved.id)))
        assertEquals(TabStripStyle.PILL, state.settings.tabStripStyle)
        assertEquals(ToolbarPlacement.OWN_EDGE, state.settings.toolbarPlacement)
        assertEquals(ChromeEdge.BOTTOM, state.settings.toolbarEdge)
        assertEquals(TabStripPosition.LEFT, state.settings.tabStripPosition)
        assertEquals(emptyList(), state.workspaceProfileDifferences())
    }

    @Test
    fun anOldCustomProfileWithoutGroupsAppliesTheDefaultsAndIsNotCustomizedAfterwards() {
        val old = profileSpecFromJson(
            Json.parseToJsonElement(
                """{"theme":"DRACULA","fontSize":15,"showMinimap":false,"toolbarIconOnlyButtons":false,"openNewFilesWithUnfiltered":true}""",
            ) as JsonObject,
        )
        assertNull(old.appearance)
        assertNull(old.behavior)
        val profile = CustomWorkspaceProfile("custom-old", "Old", old)
        val state = AppState()
        state.updateSettings { customizedLiveSettings(it).copy(customWorkspaceProfiles = listOf(profile)) }

        state.applyResolvedProfile(profile.resolved())

        val defaults = AppSettings()
        assertEquals(ThemePreset.DRACULA, state.settings.theme, "the always-applied look still applies")
        assertEquals(currentProfileAppearance(defaults), currentProfileAppearance(state.settings), "a missing group means the defaults")
        assertEquals(currentProfileBehavior(defaults), currentProfileBehavior(state.settings))
        assertEquals(emptyList(), state.workspaceProfileDifferences())

        // And it counts as the defaults when compared: a changed tab style now shows.
        state.updateSettings { it.copy(tabStripStyle = TabStripStyle.PILL) }
        assertEquals(listOf("Tab style"), state.workspaceProfileDifferences())
    }

    @Test
    fun applyingACustomProfileRestoresTabStyleChromePlacementAndCtrlFTarget() {
        val state = AppState()
        val profile = CustomWorkspaceProfile("custom-g", "Grouped", groupedSpec)
        state.updateSettings { it.copy(customWorkspaceProfiles = listOf(profile)) }

        state.applyResolvedProfile(profile.resolved())

        val s = state.settings
        assertEquals("custom-g", s.workspaceProfileId)
        assertEquals(TabStripStyle.PILL, s.tabStripStyle)
        assertTrue(s.tabShowSourceStripe)
        assertEquals(TabStripPosition.LEFT, s.tabStripPosition)
        assertEquals(ToolbarPlacement.OWN_EDGE, s.toolbarPlacement)
        assertEquals(ChromeEdge.BOTTOM, s.toolbarEdge)
        assertEquals(ToolbarAlign.END, s.toolbarAlign)
        assertEquals(120, s.interfaceScalePercent)
        assertEquals(CtrlFTarget.TAGS, s.ctrlFTarget)
        assertEquals(SearchScopeBehavior.TWO_SEARCHES, s.searchScopeBehavior)
        assertEquals(8, s.navScrollMargin)
        assertEquals(emptyList(), state.workspaceProfileDifferences())
    }

    @Test
    fun aGroupFieldThatIsNullMeansTheAppDefaultWhenApplied() {
        val defaults = AppSettings()
        val live = defaults.copy(tabStripStyle = TabStripStyle.QUIET, ctrlFTarget = CtrlFTarget.MESSAGE_RULE, filterListRows = 9)
        val spec = WorkspaceProfile.CLASSIC.spec.copy(
            appearance = ProfileAppearance(tabStripPosition = TabStripPosition.BOTTOM),
            behavior = ProfileBehavior(),
        )

        val applied = live.withProfileSpec(spec)

        assertEquals(TabStripPosition.BOTTOM, applied.tabStripPosition)
        assertEquals(defaults.tabStripStyle, applied.tabStripStyle)
        assertEquals(defaults.ctrlFTarget, applied.ctrlFTarget)
        assertEquals(defaults.filterListRows, applied.filterListRows)
    }

    @Test
    fun theShapeStyleIsAppliedComparedAndDefaultsToTheThemeWhenNull() {
        val live = AppSettings().copy(shapeStyle = ShapeStyle.SQUARE)
        val round = WorkspaceProfile.CLASSIC.spec.copy(appearance = ProfileAppearance(shapeStyle = ShapeStyle.ROUND))
        assertEquals(ShapeStyle.ROUND, live.withProfileSpec(round).shapeStyle)
        assertTrue("Shape style" in profileDifferences(round, live))
        assertEquals(emptyList(), profileDifferences(round, live.withProfileSpec(round)))

        val unset = WorkspaceProfile.CLASSIC.spec.copy(appearance = ProfileAppearance())
        assertEquals(ShapeStyle.THEME, live.withProfileSpec(unset).shapeStyle, "a null field is the app default")
        assertEquals(ShapeStyle.SQUARE, currentProfileAppearance(live).shapeStyle)
    }

    @Test
    fun theToolbarShapeIsAppliedComparedAndDefaultsToTheThemeWhenNull() {
        val live = AppSettings().copy(toolbarShapeStyle = ShapeStyle.SQUARE)
        val round = WorkspaceProfile.CLASSIC.spec.copy(appearance = ProfileAppearance(toolbarShapeStyle = ShapeStyle.ROUND))
        val applied = live.withProfileSpec(round)
        assertEquals(ShapeStyle.ROUND, applied.toolbarShapeStyle)
        assertEquals(ShapeStyle.THEME, applied.shapeStyle, "the tiles' Shape style is a separate field")
        assertTrue("Toolbar shape" in profileDifferences(round, live))
        assertFalse("Shape style" in profileDifferences(round, live))
        assertEquals(emptyList(), profileDifferences(round, applied))

        val unset = WorkspaceProfile.CLASSIC.spec.copy(appearance = ProfileAppearance())
        assertEquals(ShapeStyle.THEME, live.withProfileSpec(unset).toolbarShapeStyle, "a null field is the app default")
        assertEquals(ShapeStyle.SQUARE, currentProfileAppearance(live).toolbarShapeStyle)
    }

    @Test
    fun theToolbarFollowingTheTilesIsCarriedAppliedAndComparedByTheCornersItDraws() {
        val following = AppSettings().copy(shapeStyle = ShapeStyle.ROUNDED, toolbarShapeStyle = ShapeStyle.SQUARE)
        assertTrue(following.toolbarShapeFollowsTiles)
        val saved = currentProfileAppearance(following)
        assertEquals(true, saved.toolbarShapeFollowsTiles)
        assertEquals(ShapeStyle.SQUARE, saved.toolbarShapeStyle, "the remembered own style is saved too")

        // Applying a profile that follows the tiles to a toolbar with its own style re-attaches it and draws the profile's tile corner.
        val own = AppSettings().copy(shapeStyle = ShapeStyle.THEME, toolbarShapeStyle = ShapeStyle.SQUARE, toolbarShapeFollowsTiles = false)
        val spec = WorkspaceProfile.CLASSIC.spec.copy(appearance = saved)
        val applied = own.withProfileSpec(spec)
        assertTrue(applied.toolbarShapeFollowsTiles)
        assertEquals(ShapeStyle.ROUNDED, applied.effectiveToolbarShapeStyle)
        assertEquals(emptyList(), profileDifferences(spec, applied))
        assertTrue("Toolbar shape" in profileDifferences(spec, own), "an own square toolbar is not the toolbar that follows round tiles")

        // The difference is the drawn corner, not the flag: an own style equal to the tiles' style is the same look.
        val sameLook = applied.copy(toolbarShapeStyle = ShapeStyle.ROUNDED, toolbarShapeFollowsTiles = false)
        assertEquals(emptyList(), profileDifferences(spec, sameLook))
        // A profile that sets the toolbar on its own detaches it.
        val ownSpec = spec.copy(appearance = saved.copy(toolbarShapeStyle = ShapeStyle.ROUND, toolbarShapeFollowsTiles = false))
        val detached = applied.withProfileSpec(ownSpec)
        assertFalse(detached.toolbarShapeFollowsTiles)
        assertEquals(ShapeStyle.ROUND, detached.effectiveToolbarShapeStyle)
        assertEquals(ShapeStyle.ROUNDED, detached.shapeStyle, "the tiles keep the profile's style")
    }

    @Test
    fun aProfileWithoutTheFlagReadsAsWhetherItsToolbarStyleMatchedItsTiles() {
        fun resolved(shape: ShapeStyle?, toolbar: ShapeStyle?) =
            ProfileAppearance(shapeStyle = shape, toolbarShapeStyle = toolbar).resolvedToolbarFollowsTiles()
        assertEquals(null, resolved(null, null), "nothing set: the app default")
        assertEquals(true, resolved(ShapeStyle.ROUND, ShapeStyle.ROUND))
        assertEquals(false, resolved(ShapeStyle.ROUND, ShapeStyle.SQUARE))
        assertEquals(false, resolved(null, ShapeStyle.ROUND), "tiles unset read as theme default")
        assertEquals(true, resolved(null, ShapeStyle.THEME))
        val stored = ProfileAppearance(toolbarShapeFollowsTiles = false, shapeStyle = ShapeStyle.ROUND, toolbarShapeStyle = ShapeStyle.ROUND)
        assertEquals(false, stored.resolvedToolbarFollowsTiles(), "a stored flag wins over the styles")
        // A built-in profile (all defaults) leaves a fresh install following its tiles.
        val applied = AppSettings().withProfileSpec(WorkspaceProfile.CLASSIC.spec)
        assertTrue(applied.toolbarShapeFollowsTiles)
        assertEquals(emptyList(), profileDifferences(WorkspaceProfile.CLASSIC.spec, applied))
    }

    @Test
    fun aMissingGroupAppliesAndComparesAsTheDefaults() {
        val defaults = AppSettings()
        val live = customizedLiveSettings(defaults)
        val spec = WorkspaceProfile.CLASSIC.spec.copy(appearance = null, behavior = null)

        val applied = live.withProfileSpec(spec)

        assertEquals(currentProfileAppearance(defaults), currentProfileAppearance(applied))
        assertEquals(currentProfileBehavior(defaults), currentProfileBehavior(applied))
        assertEquals(emptyList(), profileDifferences(spec, applied))
        assertTrue("Tab style" in profileDifferences(spec, live), "the live QUIET style differs from the default a missing group means")
        assertTrue("Ctrl/Cmd+F opens" in profileDifferences(spec, live))
    }

    @Test
    fun applyingTheInLayoutToolbarPlacementRecordsItsFallbackLikeTheSettingsRadio() {
        val state = AppState()
        state.updateSettings { it.copy(toolbarPlacement = ToolbarPlacement.WITH_TABS_START) }
        val spec = WorkspaceProfile.CLASSIC.spec.copy(appearance = ProfileAppearance(toolbarPlacement = ToolbarPlacement.IN_LAYOUT))

        state.applyResolvedProfile(CustomWorkspaceProfile("custom-l", "L", spec).resolved())

        assertEquals(ToolbarPlacement.IN_LAYOUT, state.settings.toolbarPlacement)
        assertEquals(ToolbarPlacement.WITH_TABS_START, state.settings.toolbarFallbackPlacement)
    }

    @Test
    fun customizedListsEveryChangedValueWithAMissingOneMeaningItsDefault() {
        val state = AppState()
        val profile = CustomWorkspaceProfile("custom-g", "Grouped", groupedSpec)
        state.updateSettings { it.copy(customWorkspaceProfiles = listOf(profile)) }
        state.applyResolvedProfile(profile.resolved())

        state.updateSettings { it.copy(tabStripStyle = TabStripStyle.OUTLINED, ctrlFTarget = CtrlFTarget.FIND_BAR) }
        // A value the profile leaves null (filterListRows) counts as the default, so a changed one shows; the chrome lock never does.
        state.updateSettings { it.copy(filterListRows = 12, chromeLocked = true) }

        assertEquals(listOf("Tab style", "Ctrl/Cmd+F opens", "Filter list rows"), state.workspaceProfileDifferences())
    }

    @Test
    fun aTabStyleChangeShowsForABuiltInAndForACustomProfile() {
        val builtIn = AppState()
        builtIn.applyWorkspaceProfile(WorkspaceProfile.CLASSIC)
        builtIn.updateSettings { it.copy(tabStripStyle = TabStripStyle.PILL, ctrlFTarget = CtrlFTarget.TAGS, tabStripPosition = TabStripPosition.LEFT) }
        assertEquals(listOf("Tab style", "Tab position", "Ctrl/Cmd+F opens"), builtIn.workspaceProfileDifferences())

        val custom = AppState()
        val saved = custom.saveCurrentAsWorkspaceProfile("Mine")
        assertEquals(emptyList(), custom.workspaceProfileDifferences())
        custom.updateSettings { it.copy(tabStripStyle = TabStripStyle.PILL) }
        assertEquals(listOf("Tab style"), custom.workspaceProfileDifferences())
        assertEquals(saved.id, custom.selectedWorkspaceProfile?.id)
    }

    @Test
    fun profileDifferencesLabelsEveryGroupFieldReadably() {
        val live = AppSettings()
        val spec = WorkspaceProfile.CLASSIC.spec.copy(theme = live.theme, fontSize = live.fontSize, showMinimap = live.showMinimap)
            .copy(
                toolbarIconOnlyButtons = live.toolbarIconOnlyButtons,
                openNewFilesWithUnfiltered = live.openNewFilesWithUnfiltered,
                appearance = ProfileAppearance(tabStripStyle = TabStripStyle.PILL, tabStripPosition = TabStripPosition.LEFT, toolbarOuter = true),
                behavior = ProfileBehavior(openUnfilteredOnCtrlF = true, autoLogRowWrap = false, logRowWrapLimitChars = 900),
            )

        assertEquals(
            listOf("Tab style", "Tab position", "Toolbar order on the tab edge", "Ctrl/Cmd+F also shows Original", "Row wrapping"),
            profileDifferences(spec, live),
        )
    }
}
