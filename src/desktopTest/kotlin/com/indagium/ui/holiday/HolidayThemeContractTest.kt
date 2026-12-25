package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.indagium.model.HolidayIntensity
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.HolidaySettings
import com.indagium.ui.ThemeColors
import com.indagium.ui.holiday.beer.BeerTheme
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The checks every registered [HolidayTheme] must pass. Registering a new theme in [HOLIDAY_THEMES] is all it takes to have it tested here:
 * palettes as legible as every preset, a complete icon set, unique effect ids, valid dates, a scene that stays in its slot, sane sizes.
 */
class HolidayThemeContractTest {
    private val themes = HOLIDAY_THEMES.values.toList()

    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (maxOf(la, lb) + LUMINANCE_OFFSET) / (minOf(la, lb) + LUMINANCE_OFFSET)
    }

    private fun eachPalette(check: (String, ThemeColors) -> Unit) = themes.forEach { theme ->
        listOf(true, false).forEach { dark -> check("${theme.pack} ${if (dark) "dark" else "light"}", theme.palette(dark)) }
    }

    @Test
    fun everyPackHasExactlyOneRegisteredTheme() {
        assertTrue(themes.isNotEmpty())
        assertEquals(HolidayPack.entries.toSet(), HOLIDAY_THEMES.keys, "every pack is registered")
        HOLIDAY_THEMES.forEach { (pack, theme) -> assertEquals(pack, theme.pack, "registered under its own pack") }
        themes.forEach { assertTrue(it.label.isNotBlank() && it.occasion.isNotBlank(), "${it.pack} needs a label and an occasion") }
    }

    @Test
    fun successReachesThreeToOneOnBackgroundAndPanelAndIsGreen() = eachPalette { name, tc ->
        assertTrue(contrast(tc.success, tc.bg) >= MIN_SUCCESS, "$name success on bg: ${contrast(tc.success, tc.bg)}")
        assertTrue(contrast(tc.success, tc.p) >= MIN_SUCCESS, "$name success on panel: ${contrast(tc.success, tc.p)}")
        assertTrue(tc.success.green > tc.success.red && tc.success.green > tc.success.blue, "$name success is not green")
    }

    @Test
    fun warnAndOkAreSolidDistinctAndReadableAgainstTheBackground() = eachPalette { name, tc ->
        for ((role, color) in listOf("warn" to tc.warn, "ok" to tc.ok)) {
            assertEquals(1f, color.alpha, "$name: $role must be a solid colour")
            assertNotEquals(tc.bg, color, "$name: $role must not collapse into the background")
            assertTrue(contrast(color, tc.bg) >= MIN_WARN_OK, "$name: $role contrast ${contrast(color, tc.bg)}")
        }
        assertNotEquals(tc.warn, tc.ok, "$name: warn and ok must read as different colours")
    }

    @Test
    fun warnBgIsATranslucentWash() = eachPalette { name, tc ->
        assertTrue(tc.warnBg.alpha > 0f && tc.warnBg.alpha < 1f, "$name warnBg alpha ${tc.warnBg.alpha}")
    }

    @Test
    fun bodyTextIsAA() = eachPalette { name, tc ->
        assertTrue(contrast(tc.tx, tc.bg) >= MIN_TEXT, "$name tx on bg: ${contrast(tc.tx, tc.bg)}")
        assertTrue(contrast(tc.tx, tc.p) >= MIN_TEXT, "$name tx on panel: ${contrast(tc.tx, tc.p)}")
    }

    @Test
    fun textOnAccentIsAA() = eachPalette { name, tc ->
        assertTrue(contrast(tc.onAc, tc.ac) >= MIN_TEXT, "$name onAc on ac: ${contrast(tc.onAc, tc.ac)}")
    }

    @Test
    fun palettesHaveDistinctSurfacesAndSeqColours() = eachPalette { name, tc ->
        assertNotEquals(tc.bg, tc.p, "$name needs a distinct panel")
        assertNotEquals(tc.ac, tc.bg, "$name needs a visible accent")
        assertNotEquals(tc.seq1, tc.seq2, "$name needs two sequence colours")
    }

    @Test
    fun anIconSetCoversEveryToolbarButtonWithNamesAndMnemonics() {
        themes.mapNotNull { t -> t.icons?.let { t to it } }.forEach { (theme, set) ->
            listOf(Color.White, Color.Black).forEach { outline ->
                val icons = set.icons(outline)
                assertEquals(ToolbarIconId.entries.toSet(), icons.keys, "${theme.pack} icons")
                icons.forEach { (id, icon) ->
                    assertTrue(icon.name.isNotBlank() && icon.mnemonic.isNotBlank(), "${theme.pack} $id needs a name and a mnemonic")
                    assertEquals(32f, icon.vector.viewportWidth, "${theme.pack} $id")
                }
            }
        }
    }

    // The Halloween packs' shared pumpkin kit has no toolbar search picture of its own.
    @Test
    fun aPacksOwnIconKitCallsTheSearchButtonFind() {
        FULLY_DRESSED.map { HOLIDAY_THEMES.getValue(it) }.forEach { theme ->
            assertEquals("Find", assertNotNull(theme.icons?.findIcon(Color.Black), "${theme.pack} find icon").name, "${theme.pack} find icon")
        }
    }

    @Test
    fun theFullyDressedPacksProvideEveryOptionalPart() {
        FULLY_DRESSED.map { HOLIDAY_THEMES.getValue(it) }.forEach { theme ->
            assertNotNull(theme.icons, "${theme.pack} icons")
            assertNotNull(theme.picture, "${theme.pack} picture")
            assertNotNull(theme.companion, "${theme.pack} companion")
            assertNotNull(theme.tabScene, "${theme.pack} title-bar scene")
        }
    }

    private fun always(theme: HolidayTheme) = HolidaySettings(mode = HolidayMode.ALWAYS, pack = theme.pack)

    private fun ids(effects: List<HolidayEffectSpec>) = effects.map { it.id }

    @Test
    fun aThemeStartsWithItsDefaultEffectsAndCalmThinsThem() {
        themes.forEach { theme ->
            val full = resolveHolidayEffects(always(theme), theme)
            assertEquals(ids(theme.effects.filter { it.defaultOn }), ids(full.activeEffects), "${theme.pack} effects at first")
            if (theme.effects.isNotEmpty()) assertTrue(full.activeEffects.isNotEmpty(), "${theme.pack} shows something at first")
            val calm = resolveHolidayEffects(always(theme).copy(intensity = HolidayIntensity.CALM), theme)
            assertEquals(1f, full.countScale, "${theme.pack} full count")
            assertTrue(calm.countScale < full.countScale, "${theme.pack} calm count ${calm.countScale}")
        }
    }

    @Test
    fun eachEffectFollowsItsOwnSwitch() {
        themes.forEach { theme ->
            theme.effects.forEach { effect ->
                val toggled = resolveHolidayEffects(always(theme).copy(effectToggles = mapOf(effect.id to !effect.defaultOn)), theme)
                val expected = theme.effects.filter { if (it.id == effect.id) !it.defaultOn else it.defaultOn }
                assertEquals(ids(expected), ids(toggled.activeEffects), "${theme.pack}: ${effect.id} switched")
            }
        }
    }

    @Test
    fun offIntensityKeepsOnlyTheStillSceneDecorations() {
        themes.forEach { theme ->
            val off = always(theme).copy(intensity = HolidayIntensity.OFF)
            val decorations = theme.effects.filterIsInstance<HolidaySceneEffect>()
            assertEquals(ids(decorations.filter { it.defaultOn }), ids(resolveHolidayEffects(off, theme).activeEffects), "${theme.pack} at Off")
            val everythingOn = resolveHolidayEffects(off.copy(effectToggles = theme.effects.associate { it.id to true }), theme).activeEffects
            assertEquals(ids(decorations), ids(everythingOn), "${theme.pack} at Off with every switch on")
            assertTrue(everythingOn.none { it.moves || it is HolidayParticleEffect }, "${theme.pack} at Off has no moving effects")
            if (theme.pack in WITHOUT_STILL_DECORATIONS) assertTrue(decorations.isEmpty(), "${theme.pack} shows no effect at all at Off")
        }
    }

    // Ready prompt is left out: its rainbow keeps its one field at speed 0.
    @Test
    fun aParticleEffectThatMovesOrSettlesHasNothingToDrawAtSpeedZero() {
        themes.filter { it.pack != HolidayPack.READY_PROMPT }.forEach { theme ->
            theme.effects.filterIsInstance<HolidayParticleEffect>().filter { it.moves || it is HolidayLandingEffect }.forEach {
                assertEquals(0, it.spawn(7, 1f, 0f).count, "${theme.pack}: ${it.id} at speed 0")
            }
        }
    }

    @Test
    fun aHandPickedThemeIsNeverPickedByAutomaticAndNeedsAnExplicitChoice() {
        HAND_PICKED.forEach { assertFalse(HOLIDAY_THEMES.getValue(it).supportsAutomatic, "$it is picked by hand") }
        val june = LocalDate.of(2026, 6, 1)
        themes.filterNot { it.supportsAutomatic }.forEach { theme ->
            val pack = theme.pack
            val automatic = HolidaySettings(mode = HolidayMode.AUTOMATIC, pack = pack)
            var day = LocalDate.of(2026, 1, 1)
            while (day.year == 2026) {
                assertNotEquals(pack, activeHolidayPack(automatic, day), "$pack on $day")
                day = day.plusDays(1)
            }
            assertFalse(theme.automaticAt(june.atStartOfDay()), "$pack has no schedule")
            assertTrue(theme.dates.contains(LocalDate.of(2026, 1, 1)) && theme.dates.contains(LocalDate.of(2026, 12, 31)), "$pack is all year")
            assertEquals(pack, activeHolidayPack(always(theme), june), "$pack under Always")
            // Turning it on from Automatic (or Off) switches to Always, since Automatic would never show it.
            assertEquals(HolidayMode.ALWAYS, HolidaySettings(mode = HolidayMode.AUTOMATIC).withPackOn(pack).mode, "$pack from Automatic")
            assertEquals(HolidayMode.ALWAYS, HolidaySettings().withPackOn(pack).mode, "$pack from Off")
        }
    }

    @Test
    fun effectIdsAreUniqueAcrossAllThemesAndLabelled() {
        val specs = themes.flatMap { it.effects }
        assertEquals(specs.size, specs.map { it.id }.toSet().size, "effect ids must be globally unique: ${specs.map { it.id }}")
        specs.forEach { assertTrue(it.id.isNotBlank() && it.label.isNotBlank() && it.noun.isNotBlank(), "effect ${it.id} needs an id, a label and a noun") }
    }

    @Test
    fun theDatesAreValidAndIncludeTheirOwnEnds() {
        themes.forEach { theme ->
            val d = theme.dates
            val year = java.time.LocalDate.of(2026, 1, 1)
            assertTrue(d.contains(d.start.atYear(year.year)), "${theme.pack} contains its first day")
            assertTrue(d.contains(d.end.atYear(year.year)), "${theme.pack} contains its last day")
        }
    }

    @Test
    fun aTabSceneStaysInsideItsBandAtSeveralSizes() {
        themes.mapNotNull { t -> t.tabScene?.let { t to it } }.forEach { (theme, painter) ->
            val bands = listOf(
                Rect(0f, 0f, 300f, 30f), Rect(0f, 0f, 700f, 30f), Rect(0f, 0f, 1000f, 30f), Rect(0f, 0f, 1600f, 30f), Rect(0f, 0f, 2600f, 60f),
                Rect(0f, 20f, 1200f, 50f), Rect(10f, 5f, 2610f, 65f),
            )
            bands.forEach { band ->
                val layout = painter.layout(band)
                assertEquals(band, layout.band, "${theme.pack} reports the band it was given")
                layout.elementBounds.forEach {
                    val inside = it.left >= band.left && it.right <= band.right && it.top >= band.top && it.bottom <= band.bottom
                    assertTrue(inside, "${theme.pack} element $it escapes $band")
                }
            }
        }
    }

    @Test
    fun designSizesArePositiveAndCornersAreNonnegative() {
        themes.forEach { theme ->
            theme.picture?.let { assertTrue(it.designWidthDp > 0f && it.designHeightDp > 0f, "${theme.pack} picture") }
            theme.companion?.let {
                assertTrue(it.designWidthDp > 0f && it.designHeightDp > 0f, "${theme.pack} companion")
                assertTrue(it.bleedStartDp in 0f..it.designWidthDp, "${theme.pack} companion bleed stays off the picture")
                assertTrue(it.label.isNotBlank(), "${theme.pack} companion needs a label for the menu")
            }
            assertTrue(theme.corners.tabDp >= 0f && theme.corners.toolbarDp >= 0 && theme.corners.tileDp >= 0, "${theme.pack} corners")
        }
    }

    @Test
    fun theFullyDressedPacksKeepTheDesignCanvasSizes() {
        FULLY_DRESSED.map { HOLIDAY_THEMES.getValue(it) }.forEach { theme ->
            val picture = assertNotNull(theme.picture)
            val companion = assertNotNull(theme.companion)
            assertEquals(300f to 420f, picture.designWidthDp to picture.designHeightDp, "${theme.pack} picture design size")
            assertEquals(240f, companion.designWidthDp, "${theme.pack} companion design width")
            // The beer packs' companion is taller: the neon sign sits above the mug (BeerThemeTest).
            if (theme !is BeerTheme) assertEquals(240f, companion.designHeightDp, "${theme.pack} companion design height")
        }
    }

    @Test
    fun tileDividerHasExactlyThreeColorsWhenProvided() {
        themes.forEach { theme ->
            listOf(true, false).forEach { dark ->
                theme.tileDividerColors(dark)?.let { colors ->
                    assertEquals(3, colors.size, "${theme.pack} divider must have three segments")
                }
            }
        }
    }

    @Test
    fun theChromeColoursAreSolidAndTheSceneIsDistinctFromThePanel() {
        themes.forEach { theme ->
            listOf(true, false).forEach { dark ->
                val c = theme.chrome(dark)
                assertEquals(1f, c.tabBar.alpha, "${theme.pack} tab bar colour is solid")
                assertEquals(1f, c.tabBg.alpha, "${theme.pack} tab fill colour is solid")
                assertNotEquals(c.tabBar, theme.palette(dark).p, "${theme.pack} tab bar differs from the panel")
            }
        }
    }

    private companion object {
        const val LUMINANCE_OFFSET = 0.05
        const val MIN_SUCCESS = 3.0
        const val MIN_WARN_OK = 1.5
        const val MIN_TEXT = 4.5

        val INTERACTIVE = HOLIDAY_THEMES.values.filter { it.play != null }.map { it.pack }
        val HAND_PICKED = listOf(
            HolidayPack.READY_PROMPT, HolidayPack.TULIPS, HolidayPack.COFFEE_BEAR, HolidayPack.RETRO, HolidayPack.GRAND_TRACE,
            HolidayPack.GRAND_TRACE_BAYSIDE, HolidayPack.GRAND_TRACE_KEYS, HolidayPack.GRAND_TRACE_PARK, HolidayPack.GRAND_TRACE_DUSK,
        ) + INTERACTIVE

        // The interactive themes draw their corners at their own size (PlayThemeTest).
        val FULLY_DRESSED = HAND_PICKED - INTERACTIVE.toSet() + listOf(
            HolidayPack.BEER_TIME_YELLOW, HolidayPack.BEER_TIME_GREEN, HolidayPack.DIA_DE_MUERTOS, HolidayPack.THANKSGIVING,
            HolidayPack.PROGRAMMERS_DAY, HolidayPack.CLASSIC_CHRISTMAS, HolidayPack.COZY_CHRISTMAS, HolidayPack.NEW_YEARS_EVE,
            HolidayPack.FIRST_SNOW,
        )
        val WITHOUT_STILL_DECORATIONS = setOf(
            HolidayPack.HAUNTED_MANOR, HolidayPack.TRICK_OR_TREAT, HolidayPack.BEER_TIME_YELLOW, HolidayPack.BEER_TIME_GREEN,
            HolidayPack.READY_PROMPT, HolidayPack.TULIPS,
        )
    }
}
