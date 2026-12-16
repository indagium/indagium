// Dates, counts, colours and sizes under test are literal on purpose.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday

import androidx.compose.ui.graphics.Color
import com.indagium.edition.Edition
import com.indagium.model.AppSettings
import com.indagium.model.HolidayIntensity
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.HolidaySettings
import com.indagium.ui.holiday.trace.CoastTabShape
import com.indagium.ui.holiday.trace.TRACE_BAY_TITLE
import com.indagium.ui.holiday.trace.TRACE_COAST_TITLE
import com.indagium.ui.holiday.trace.TRACE_DUSK_TITLE
import com.indagium.ui.holiday.trace.TRACE_KEYS_TITLE
import com.indagium.ui.holiday.trace.TRACE_PARK_TITLE
import com.indagium.ui.holiday.trace.TraceBayTheme
import com.indagium.ui.holiday.trace.TraceCoastTheme
import com.indagium.ui.holiday.trace.TraceDuskTheme
import com.indagium.ui.holiday.trace.TraceKeysTheme
import com.indagium.ui.holiday.trace.TraceParkTheme
import com.indagium.ui.holiday.trace.sirenOpacity
import com.indagium.ui.holiday.trace.sirenPeriodSec
import com.indagium.ui.releasedHolidayThemes
import com.indagium.ui.themeColors
import org.junit.Test
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The five Grand Trace Analyzer looks: registry, hand-picked rules, palettes from the design's tokens, effects, tile rules and tab pieces. */
class TraceThemesTest {
    private val coast get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE)
    private val bay get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_BAYSIDE)
    private val keys get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_KEYS)
    private val park get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_PARK)
    private val dusk get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_DUSK)
    private val all get() = listOf(coast, bay, keys, park, dusk)

    private val packs = listOf(
        HolidayPack.GRAND_TRACE, HolidayPack.GRAND_TRACE_BAYSIDE, HolidayPack.GRAND_TRACE_KEYS, HolidayPack.GRAND_TRACE_PARK, HolidayPack.GRAND_TRACE_DUSK,
    )

    private fun auto(pack: HolidayPack) = HolidaySettings(mode = HolidayMode.AUTOMATIC, pack = pack)

    private fun HolidayTheme.effect(id: String) = effects.first { it.id == id }

    private fun count(theme: HolidayTheme, id: String, countScale: Float = 1f, speed: Float = 1f) =
        (theme.effect(id) as HolidayParticleEffect).spawn(7, countScale, speed).count

    @Test fun areAppendedLastToTheEnumAndRegisteredLastInOrder() {
        assertEquals(packs, HolidayPack.entries.takeLast(5))
        assertEquals(packs, HOLIDAY_THEMES.keys.toList().takeLast(5), "registered after Retro, in the same order")
        assertEquals(HolidayPack.RETRO, HOLIDAY_THEMES.keys.toList().dropLast(5).last())
        assertEquals(
            listOf("GRAND_TRACE", "GRAND_TRACE_BAYSIDE", "GRAND_TRACE_KEYS", "GRAND_TRACE_PARK", "GRAND_TRACE_DUSK"),
            packs.map { it.name },
            "the persisted ids",
        )
    }

    @Test fun carryTheirLabelsAndCompanionsAndLiveInTheirOwnGroup() {
        assertEquals(
            listOf(
                "Grand Trace Analyzer", "Grand Trace Analyzer · Bayside", "Grand Trace Analyzer · Keys", "Grand Trace Analyzer · State park",
                "Grand Trace Analyzer · Violet dusk",
            ),
            all.map { it.label },
        )
        assertEquals(
            listOf(
                "Flamingo in the Notes corner", "Pelican in the Notes corner", "Manatee in the Notes corner", "Raccoon in the Notes corner",
                "Gator in the Notes corner",
            ),
            all.map { it.companion?.label },
        )
        assertEquals(packs, holidayThemesIn(HOLIDAY_THEMES, HolidayCategory.GRAND_TRACE).map { it.pack }, "the group is these five and nothing else")
        for (theme in all) {
            assertEquals(HolidayCategory.GRAND_TRACE, theme.category)
            assertEquals("Any time", theme.occasion)
            assertTrue("grand trace analyzer" in theme.keywords, "${theme.pack} is found by its family name")
            assertNotNull(theme.picture)
            assertNotNull(theme.tabScene)
            assertEquals("Find", assertNotNull(theme.icons?.findIcon(Color.Black)).name)
            assertEquals(HolidayTabTexture.PLAIN, theme.tabTexture)
            assertFalse(theme.tintTabsByGroup)
        }
        assertTrue("flamingo" in coast.keywords && "sunset" in coast.keywords)
        assertTrue("pelican" in bay.keywords && "seaplane" in bay.keywords)
        assertTrue("manatee" in keys.keywords && "bubbles" in keys.keywords)
        assertTrue("raccoon" in park.keywords && "fireflies" in park.keywords)
        assertTrue("gator" in dusk.keywords && "searchlights" in dusk.keywords)
    }

    @Test fun theFreeEditionHasEveryThemeButTheLastFourOfThese() {
        val locked = packs.drop(1)
        assertEquals(HOLIDAY_THEMES.keys.toList() - locked.toSet(), holidayThemesFor(Edition.FREE).keys.toList())
        for (edition in Edition.entries - Edition.FREE) assertEquals(HOLIDAY_THEMES, holidayThemesFor(edition), "$edition")
    }

    @Test fun aLockedPackIsNotAppliedInFreeButStaysInTheSettings() {
        val settings = AppSettings().withHoliday { it.copy(mode = HolidayMode.ALWAYS, pack = HolidayPack.GRAND_TRACE_KEYS) }
        val now = LocalDate.of(2026, 6, 10).atStartOfDay()
        assertNull(resolveHolidayLook(settings, now, holidayThemesFor(Edition.FREE)))
        assertEquals(themeColors(settings.theme), effectiveThemeColors(settings, Edition.FREE))
        assertEquals(HolidayPack.GRAND_TRACE_KEYS, resolveHolidayLook(settings, now, holidayThemesFor(Edition.PREMIUM))?.pack)
        val first = settings.withHoliday { it.copy(pack = HolidayPack.GRAND_TRACE) }
        assertEquals(HolidayPack.GRAND_TRACE, resolveHolidayLook(first, now, holidayThemesFor(Edition.FREE))?.pack)

        // The Settings rows are then about the family's free look, with nothing on; every other choice is as stored.
        val shown = settings.holiday.asUsedIn(Edition.FREE)
        assertEquals(settings.holiday.copy(mode = HolidayMode.OFF, pack = HolidayPack.GRAND_TRACE), shown)
        assertEquals(settings.holiday, settings.holiday.asUsedIn(Edition.UNLIMITED))
        assertEquals(first.holiday, first.holiday.asUsedIn(Edition.FREE))
    }

    @Test fun noGameStudioOrPlaceBrandAppearsInALabelAKeywordOrAnEffect() {
        val words = listOf("gt" + "a", "grand theft", "rockstar", "vice city", "los santos", "miami", "san andreas", "liberty city")
        for (theme in all) {
            val effectText = theme.effects.flatMap { listOf(it.id, it.label, it.noun) }
            val text = listOf(theme.label, theme.occasion, theme.companion?.label.orEmpty()) + theme.keywords + effectText
            for (item in text) for (word in words) assertFalse(word in item.lowercase(), "'$item' of ${theme.pack} names '$word'")
        }
        // Nor in the hand-written sources (the generated data files carry the design's own ids in their header comment).
        val sources = File("src/desktopMain/kotlin/com/indagium/ui/holiday/trace")
            .listFiles { f -> f.extension == "kt" && !f.name.endsWith("Data.kt") }.orEmpty()
        assertTrue(sources.isNotEmpty())
        for (file in sources) {
            val text = file.readText().lowercase()
            for (word in words) assertFalse(Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(text), "${file.name} names '$word'")
        }
    }

    @Test fun areNeverPickedByAutomaticAndNeedAnExplicitChoiceOnAnyDayOfTheYear() {
        for (pack in packs) {
            var d = LocalDate.of(2026, 1, 1)
            while (d.year == 2026) {
                assertNotEquals(pack, activeHolidayPack(auto(pack), d), "$pack on $d")
                d = d.plusDays(1)
            }
            val theme = HOLIDAY_THEMES.getValue(pack)
            assertFalse(theme.supportsAutomatic)
            assertFalse(theme.automaticAt(LocalDate.of(2026, 6, 1).atStartOfDay()))
            assertTrue(theme.dates.contains(LocalDate.of(2026, 1, 1)) && theme.dates.contains(LocalDate.of(2026, 12, 31)))
            assertEquals(pack, activeHolidayPack(HolidaySettings(mode = HolidayMode.ALWAYS, pack = pack), LocalDate.of(2026, 6, 1)))
            // Turning one on from Automatic (or Off) switches to Always, since Automatic would never show it.
            assertEquals(HolidayMode.ALWAYS, auto(HolidayPack.PUMPKIN_PATCH).withPackOn(pack).mode)
            assertEquals(HolidayMode.ALWAYS, HolidaySettings().withPackOn(pack).mode)
        }
        // And they displace nothing: a scheduled holiday still wins its own days.
        assertEquals(HolidayPack.PUMPKIN_PATCH, activeHolidayPack(auto(HolidayPack.PUMPKIN_PATCH), LocalDate.of(2026, 10, 31)))
    }

    @Test fun usesTheDesignsPalettesAndChrome() {
        // bg, panel, accent, third accent (seq2), text on the accent, the tab bar and the idle tab fill, dark then light.
        class Expected(val theme: HolidayTheme, val dark: List<Long>, val light: List<Long>)
        for (e in listOf(
            Expected(
                coast,
                listOf(0xFF150d1e, 0xFF1d1229, 0xFFff5c9d, 0xFF2ee6c9, 0xFF2b0418, 0xFF110a19, 0xFF271735),
                listOf(0xFFfff7f2, 0xFFffffff, 0xFFc8186a, 0xFF009e8a, 0xFFffffff, 0xFFffe1d6, 0xFFffd3c6),
            ),
            Expected(
                bay,
                listOf(0xFF17152b, 0xFF1f1c37, 0xFFb9a6ff, 0xFF8fe3cf, 0xFF1c1440, 0xFF131126, 0xFF292545),
                listOf(0xFFf6f3fb, 0xFFffffff, 0xFF6b55c9, 0xFF1f9c8a, 0xFFffffff, 0xFFe6e0f5, 0xFFddd5f1),
            ),
            Expected(
                keys,
                listOf(0xFF0f1830, 0xFF152140, 0xFF2fd1d1, 0xFFf2d48a, 0xFF04232a, 0xFF0b1328, 0xFF1c2b4f),
                listOf(0xFFf3fbfb, 0xFFffffff, 0xFF087d8c, 0xFFe9c27a, 0xFFffffff, 0xFFd6eeef, 0xFFc7e7e8),
            ),
            Expected(
                park,
                listOf(0xFF111912, 0xFF172219, 0xFFe8902c, 0xFF6f9a4a, 0xFF2a1503, 0xFF0c130e, 0xFF1f2e22),
                listOf(0xFFf6f4e8, 0xFFfffdf3, 0xFFb8571a, 0xFF3f6b35, 0xFFffffff, 0xFFe2e8cf, 0xFFd6dfc0),
            ),
            Expected(
                dusk,
                listOf(0xFF1a1230, 0xFF231840, 0xFFffc93c, 0xFF9b6bff, 0xFF2a1a00, 0xFF140d26, 0xFF2d1f50),
                listOf(0xFFf7f2ff, 0xFFffffff, 0xFF7a3fe0, 0xFFe0408a, 0xFFffffff, 0xFFe7dcfb, 0xFFdccdf8),
            ),
        )) {
            for ((dark, want) in listOf(true to e.dark, false to e.light)) {
                val p = e.theme.palette(dark)
                val c = e.theme.chrome(dark)
                assertEquals(want.map(::Color), listOf(p.bg, p.p, p.ac, p.seq2, p.onAc, c.tabBar, c.tabBg), "${e.theme.pack} dark=$dark")
                assertEquals(p.ac, p.seq1, "${e.theme.pack}: the accent is the first sequence colour, as Retro's")
                assertEquals(Color.Transparent, c.rib, "no ribs")
                assertEquals(1f, p.bg.alpha)
            }
        }
        assertEquals(Color(0xFFff5c9d).copy(alpha = .16f), coast.palette(true).abg)
        assertEquals(Color(0xFFff5c9d).copy(alpha = .2f), coast.palette(true).sl)
        assertEquals(Color(0xFF2ee6c9).copy(alpha = .32f), coast.palette(true).searchMatchBg)
        assertEquals(Color(0xFFff5c9d).copy(alpha = .5f), coast.palette(true).searchCurrentBg)
        assertEquals(Color.White.copy(alpha = .05f), coast.palette(true).hv)
        assertEquals(Color.Black.copy(alpha = .04f), coast.palette(false).hv)
        assertEquals(Color(0xFFc8186a).copy(alpha = .28f), coast.palette(false).searchCurrentBg)
        assertEquals(Color(0xFF9b6bff).copy(alpha = .24f), dusk.palette(true).sl, "dusk's selection is violet, as the design's")
        assertEquals(Color(0xFF3fd6c6).copy(alpha = .3f), dusk.palette(true).searchMatchBg)
    }

    @Test fun cornersAreTheDesignsTabToolbarAndTileRadii() {
        assertEquals(HolidayCorners(tabDp = 3f, toolbarDp = 6, tileDp = 6), coast.corners)
        assertEquals(HolidayCorners(tabDp = 14f, toolbarDp = 14, tileDp = 14), bay.corners)
        assertEquals(HolidayCorners(tabDp = 3f, toolbarDp = 5, tileDp = 5), keys.corners)
        assertEquals(HolidayCorners(tabDp = 10f, toolbarDp = 10, tileDp = 10), park.corners)
        assertEquals(HolidayCorners(tabDp = 2f, toolbarDp = 3, tileDp = 3), dusk.corners)
    }

    @Test fun effectsAreLabelledInTheDesignsOrderAndOnlyTheSirenIsOffByDefault() {
        assertEquals(listOf("trace.coast.cash", "trace.coast.traffic", "trace.coast.siren"), coast.effects.map { it.id })
        assertEquals(listOf("Cash floating down", "Sports car and news helicopter", "Siren glow on the window edges"), coast.effects.map { it.label })
        assertEquals(listOf("cash", "traffic", "siren"), coast.effects.map { it.noun })
        assertEquals(listOf("trace.bay.birds", "trace.bay.haze"), bay.effects.map { it.id })
        assertEquals(listOf("Seaplane and pelicans", "Morning haze over the water"), bay.effects.map { it.label })
        assertEquals(listOf("seaplane", "haze"), bay.effects.map { it.noun })
        assertEquals(listOf("trace.keys.bubbles", "trace.keys.craft"), keys.effects.map { it.id })
        assertEquals(listOf("Rising bubbles", "Seaplane and a speedboat"), keys.effects.map { it.label })
        assertEquals(listOf("bubbles", "seaplane"), keys.effects.map { it.noun })
        assertEquals(listOf("trace.park.leaves", "trace.park.biplane", "trace.park.mist"), park.effects.map { it.id })
        assertEquals(listOf("Falling leaves", "Biplane and fireflies", "Mist in the valley"), park.effects.map { it.label })
        assertEquals(listOf("leaves", "biplane", "mist"), park.effects.map { it.noun })
        assertEquals(listOf("trace.dusk.boat", "trace.dusk.searchlights", "trace.dusk.siren"), dusk.effects.map { it.id })
        assertEquals(listOf("Speedboat and a gator", "Searchlights sweeping the sky", "Siren glow on the window edges"), dusk.effects.map { it.label })
        assertEquals(listOf("speedboat", "searchlights", "siren"), dusk.effects.map { it.noun })
        val everyEffect = all.flatMap { it.effects }
        assertEquals(everyEffect.size, everyEffect.map { it.id }.toSet().size, "ids are unique across the packs")
        assertEquals(listOf("trace.coast.siren", "trace.dusk.siren"), everyEffect.filter { !it.defaultOn }.map { it.id })
        assertTrue(everyEffect.all { it is HolidayParticleEffect && it.moves })
        val beams = dusk.effect("trace.dusk.searchlights")
        assertTrue(beams is HolidayParticleEffect && !beams.behindContent, "the searchlights sweep over the window, as designed")
    }

    @Test fun particleCountsAreTheDesignsAndScaleWithTheIntensity() {
        assertEquals(18, count(coast, "trace.coast.cash"))
        assertEquals(2, count(coast, "trace.coast.traffic"), "the helicopter and the car")
        assertEquals(2, count(coast, "trace.coast.siren"), "a glow on each edge")
        assertEquals(3, count(bay, "trace.bay.birds"), "the seaplane and two flocks")
        assertEquals(2, count(bay, "trace.bay.haze"))
        assertEquals(26, count(keys, "trace.keys.bubbles"))
        assertEquals(2, count(keys, "trace.keys.craft"))
        assertEquals(22, count(park, "trace.park.leaves"))
        assertEquals(17, count(park, "trace.park.biplane"), "the biplane and sixteen fireflies")
        assertEquals(2, count(park, "trace.park.mist"))
        assertEquals(2, count(dusk, "trace.dusk.boat"), "the speedboat and the gator")
        assertEquals(2, count(dusk, "trace.dusk.searchlights"))
        // Calm thins what falls, rises, drifts and flocks; the sprites that cross keep crossing.
        assertEquals(7, count(coast, "trace.coast.cash", countScale = .4f))
        assertEquals(10, count(keys, "trace.keys.bubbles", countScale = .4f))
        assertEquals(9, count(park, "trace.park.leaves", countScale = .4f))
        assertEquals(1 + 6, count(park, "trace.park.biplane", countScale = .4f))
        assertEquals(1, count(bay, "trace.bay.haze", countScale = .4f))
        assertEquals(1, count(dusk, "trace.dusk.searchlights", countScale = .4f))
        assertEquals(2, count(coast, "trace.coast.traffic", countScale = .4f))
        assertEquals(0, count(coast, "trace.coast.cash", countScale = 0f))
    }

    @Test fun everyEffectHasNothingToDrawAtSpeedZero() {
        for (theme in all) for (effect in theme.effects) assertEquals(0, count(theme, effect.id, speed = 0f), "${effect.id} at speed 0")
    }

    @Test fun switchesWorkAndOffIntensityKeepsNoMovingEffect() {
        for (theme in all) {
            val settings = HolidaySettings(mode = HolidayMode.ALWAYS, pack = theme.pack)
            val full = resolveHolidayEffects(settings, theme)
            val onToBeginWith = theme.effects.filter { it.defaultOn }.map { it.id }
            assertEquals(onToBeginWith, full.activeEffects.map { it.id }, "${theme.pack}: all but the siren are on to begin with")
            for (effect in theme.effects) {
                val toggled = resolveHolidayEffects(settings.copy(effectToggles = mapOf(effect.id to !effect.defaultOn)), theme)
                assertEquals(!effect.defaultOn, toggled.activeEffects.any { it.id == effect.id }, "${effect.id} follows its switch")
            }
            val off = resolveHolidayEffects(settings.copy(intensity = HolidayIntensity.OFF, effectToggles = theme.effects.associate { it.id to true }), theme)
            assertTrue(off.activeEffects.none { it.moves || it is HolidayParticleEffect })
        }
    }

    @Test fun eachPackHasItsOwnTileRule() {
        for (dark in listOf(true, false)) {
            val sunA = if (dark) Color(0xFFffd36b) else Color(0xFFffbf47)
            val coral = if (dark) Color(0xFFff8a5c) else Color(0xFFe8613a)
            val teal = if (dark) Color(0xFF2ee6c9) else Color(0xFF009e8a)
            assertEquals(listOf(sunA, coral, coast.palette(dark).ac, teal), coast.tileDividerGradient(dark), "sunrise, coral, accent, teal")
            assertEquals(
                listOf(if (dark) Color(0xFFffc2a8) else Color(0xFFf09a7a), bay.palette(dark).ac, if (dark) Color(0xFF8fe3cf) else Color(0xFF1f9c8a)),
                bay.tileDividerGradient(dark), "peach, lavender, mint",
            )
            assertEquals(
                listOf(
                    if (dark) Color(0xFF9b6bff) else Color(0xFF7a3fe0), if (dark) Color(0xFFff7ab8) else Color(0xFFe0408a),
                    if (dark) Color(0xFFffc93c) else Color(0xFFd99a00),
                ),
                dusk.tileDividerGradient(dark), "violet, rose, gold",
            )
            val dashes = assertNotNull(keys.tileDividerDashes(dark))
            assertEquals(keys.palette(dark).ac, dashes.dash, "accent dashes")
            assertEquals(Color.Transparent, dashes.gap, "on open gaps")
            assertEquals(listOf(6f, 4f, 2f), listOf(dashes.dashDp, dashes.gapDp, dashes.heightDp))
            val bands = assertNotNull(park.tileDividerBands(dark))
            assertEquals(listOf(park.palette(dark).ac, if (dark) Color(0xFF6f9a4a) else Color(0xFF3f6b35)), bands.colors, "accent over moss")
            assertEquals(4f, bands.heightDp)
            // Each look has exactly one kind of rule.
            for (theme in all) {
                val kinds = listOf(
                    theme.tileDividerColors(dark) != null, theme.tileDividerGradient(dark) != null, theme.tileDividerDashes(dark) != null,
                    theme.tileDividerBlocks(dark) != null, theme.tileDividerBands(dark) != null,
                )
                assertEquals(1, kinds.count { it }, "${theme.pack} has one rule: $kinds")
            }
        }
        val notThePark = HOLIDAY_THEMES.values.filter { it.pack != HolidayPack.GRAND_TRACE_PARK }
        assertTrue(notThePark.all { it.tileDividerBands(true) == null }, "only the park uses bands")
    }

    @Test fun tabPiecesFollowTheDesign() {
        assertEquals(CoastTabShape, coast.tabShape)
        assertNotNull(coast.tabOrnament)
        assertNotNull(bay.tabOrnament)
        assertNotNull(park.tabOrnament)
        assertTrue(listOf(coast, bay, park).all { it.tabOrnament?.animated == false })
        for (theme in listOf(bay, keys, park, dusk)) assertNull(theme.tabShape, "${theme.pack} has the plain rounded tab")
        for (theme in listOf(keys, dusk)) assertNull(theme.tabOrnament)

        assertEquals(3f, keys.activeTabUnderlineDp)
        assertEquals(2f, keys.tabEdgeLineDp)
        assertEquals(Color(0xFFf2d48a), keys.tabEdgeLine(true, true))
        assertEquals(Color(0xFFe9c27a), keys.tabEdgeLine(true, false))
        assertNull(keys.tabEdgeLine(false, true))
        assertEquals(3f, dusk.tabEdgeLineDp)
        assertEquals(Color(0xFFffc93c), dusk.tabEdgeLine(true, true))
        assertEquals(Color(0xFFd99a00), dusk.tabEdgeLine(true, false))
        assertNull(dusk.tabEdgeLine(false, false))
        for (theme in listOf(coast, bay, park)) {
            assertEquals(0f, theme.activeTabUnderlineDp)
            assertNull(theme.tabEdgeLine(true, true))
        }
        assertTrue(all.none { it.activeTabCursor || it.tabLabelPrefix != null || it.labelFontFamily != null || it.inverseActiveTab })
        assertTrue(all.none { it.tileDividerColors(true) != null }, "no three-segment rule")
        assertEquals(listOf(TraceCoastTheme, TraceBayTheme, TraceKeysTheme, TraceParkTheme, TraceDuskTheme), all, "the registered objects")
    }

    @Test fun theSirenGlowIsASlowPulseThatNoIntensityCanSpeedUp() {
        assertEquals(1.6f, sirenPeriodSec(1f), "the design's 1.6 s")
        assertTrue(sirenPeriodSec(.5f) > 1.6f, "Calm only slows it")
        for (speed in listOf(1f, 1.5f, 2f, 5f, 100f)) assertTrue(sirenPeriodSec(speed) >= 1.6f, "speed $speed")
        assertTrue(sirenPeriodSec(0f) >= 1.6f)
        val period = sirenPeriodSec(1f)
        assertEquals(.15f, sirenOpacity(0f, period), .001f)
        assertEquals(1f, sirenOpacity(period / 2f, period), .001f)
        assertEquals(.15f, sirenOpacity(period, period), .001f)
        // Never a flash: the opacity changes by far less than the pulse's range between two frames 1/60 s apart.
        val steps = (0..960).map { sirenOpacity(it / 60f, period) }
        assertTrue(steps.zipWithNext { a, b -> kotlin.math.abs(b - a) }.max() < .06f)
    }

    @Test fun theNewPacksAreAnnouncedWithTheFirstReleaseAfterTheCurrentOne() {
        val metadata = File("docs/releases/seasonal-themes.txt").readText()
        assertEquals(packs, releasedHolidayThemes("1.10.2", listOf("1.10.1"), metadata), "the first release after 1.10.1 announces them")
        assertEquals(packs, releasedHolidayThemes("1.11.0", listOf("1.10.1"), metadata), "whichever number it gets")
        assertTrue(releasedHolidayThemes("1.10.1", listOf("1.10.1"), metadata).isEmpty(), "1.10.1 itself does not")
        assertTrue(releasedHolidayThemes("1.10.3", listOf("1.10.1", "1.10.2"), metadata).isEmpty(), "and the release after that does not")
    }

    @Test fun everyTitleBarFigureIsPlacedWhereItIsDrawnAndStandsOnItsOwnWhenTheStripIsNarrow() {
        // The design draws its title-bar figures on the right half (x 870 up); one measured without its own translate would land at x 0 and be dropped.
        val titles = listOf(TRACE_COAST_TITLE, TRACE_BAY_TITLE, TRACE_KEYS_TITLE, TRACE_PARK_TITLE, TRACE_DUSK_TITLE)
        for (title in titles) {
            val parts = title.mapNotNull { it.partRef }
            assertTrue(parts.isNotEmpty())
            for (part in parts) assertTrue(part.left >= 870f && part.right <= 1600f && part.width > 0f, "a part is off its place: $part")
            // The last figures need no more room than themselves, so a narrow strip still shows some of the scene.
            assertTrue(parts.maxOf { it.left } > 1400f, "nothing small at the right end: $parts")
        }
    }
}
