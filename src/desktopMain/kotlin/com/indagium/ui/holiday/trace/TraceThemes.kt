// Palettes, corners and line sizes are the design canvas' tokens (holiday.css, the Grand Trace blocks), not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import com.indagium.model.HolidayPack
import com.indagium.ui.ThemeColors
import com.indagium.ui.holiday.HolidayBandScene
import com.indagium.ui.holiday.HolidayCategory
import com.indagium.ui.holiday.HolidayChromeColors
import com.indagium.ui.holiday.HolidayCompanionPainter
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidayDates
import com.indagium.ui.holiday.HolidayDividerBands
import com.indagium.ui.holiday.HolidayDividerDashes
import com.indagium.ui.holiday.HolidayEffectSpec
import com.indagium.ui.holiday.HolidayLayerCompanion
import com.indagium.ui.holiday.HolidayLayerPicture
import com.indagium.ui.holiday.HolidayPicturePainter
import com.indagium.ui.holiday.HolidayScenePainter
import com.indagium.ui.holiday.HolidayTabOrnament
import com.indagium.ui.holiday.HolidayTabShape
import com.indagium.ui.holiday.HolidayTabTexture
import com.indagium.ui.holiday.HolidayTheme
import com.indagium.ui.holiday.hex
import com.indagium.ui.theme
import java.time.LocalDateTime
import java.time.MonthDay

// Grand Trace Analyzer: five hand-picked looks of one family (a sunset coast, a bayside, the Keys, a state park and a violet dusk), each with its own
// palette, tab, tile rule, picture, companion, title bar, toolbar kit and effects, all of the app author's own original art (no game, studio or place
// name, logo or lettering). They share this file's base class and the effects in this package (sprites that cross the window, fog, searchlights, the
// siren glow). Like Retro they are chosen by hand: they have no dates of their own and never displace a scheduled holiday.

/**
 * What the five looks share: a pack of the Grand Trace group for any time of the year, never picked by Automatic, with plain tabs that are not tinted
 * by their group.
 */
internal abstract class TraceTheme(
    final override val pack: HolidayPack,
    final override val label: String,
    final override val corners: HolidayCorners,
    final override val keywords: List<String>,
) : HolidayTheme {
    final override val category = HolidayCategory.GRAND_TRACE

    // The Free edition has the first look of the family.
    final override val premium = pack != HolidayPack.GRAND_TRACE
    final override val occasion = "Any time"
    final override val dates = HolidayDates(MonthDay.of(1, 1), MonthDay.of(12, 31))

    // An any-time theme is selected explicitly; it must not displace scheduled holidays.
    final override fun automaticAt(now: LocalDateTime) = false

    final override val supportsAutomatic = false
    final override val tabTexture = HolidayTabTexture.PLAIN
    final override val tintTabsByGroup = false
}

/** One palette's colour of a token: [dark] in the dark look and [light] in the light one. */
private class TraceInk(dark: Long, light: Long) {
    private val darkColor = hex(dark)
    private val lightColor = hex(light)

    fun of(isDark: Boolean): Color = if (isDark) darkColor else lightColor
}

/**
 * A palette from the design's tokens, mapped as Retro's: `--bg`, `--panel`, `--panel2`, `--border`, `--text`, `--text2`, `--dim`, the accent twice
 * (both sequence colours' first) and [third] for the second one, text on the accent [onAc], and the translucent washes the design gives.
 */
@Suppress("LongParameterList")
private fun tracePalette(
    bg: Long, panel: Long, panel2: Long, border: Long, text: Long, text2: Long, dim: Long, accent: Long, third: Long, onAc: Long,
    accentBg: Color, selection: Color, hover: Color, match: Color, current: Color,
): ThemeColors = theme(bg, panel, panel2, border, text, text2, dim, accent, accent, third, hv = hover, onAc = onAc)
    .copy(abg = accentBg, sl = selection, searchMatchBg = match, searchCurrentBg = current)

private val HOVER_DARK = Color.White.copy(alpha = .05f)
private val HOVER_LIGHT = Color.Black.copy(alpha = .04f)

// ---------------------------------------------------------------------------------------------------------------------------------------------
// Sunset coast
// ---------------------------------------------------------------------------------------------------------------------------------------------

private val COAST_SUN = TraceInk(0xffd36b, 0xffbf47)
private val COAST_CORAL = TraceInk(0xff8a5c, 0xe8613a)
private val COAST_ACCENT = TraceInk(0xff5c9d, 0xc8186a)
private val COAST_TEAL = TraceInk(0x2ee6c9, 0x009e8a)

/** Sunset coast: a neon sunset over palms and a flamingo, banknotes and traffic, a slanted tab with a sunrise line and a sunrise rule under open tiles. */
internal object TraceCoastTheme : TraceTheme(
    HolidayPack.GRAND_TRACE, "Grand Trace Analyzer", HolidayCorners(tabDp = 3f, toolbarDp = 6, tileDp = 6),
    listOf("grand trace analyzer", "trace", "sunset", "coast", "beach", "palm", "flamingo", "car", "cash", "neon", "helicopter", "cocktail", "siren"),
) {
    override val tabShape: HolidayTabShape = CoastTabShape

    // The design's `linear-gradient(90deg, sunA, coral 30%, accent 62%, teal)` 3 px along the active tab's content edge.
    override val tabOrnament: HolidayTabOrnament = TraceEdgeLines(
        listOf(
            TraceLine(3f) { dark, from, to ->
                Brush.horizontalGradient(
                    colorStops = arrayOf(0f to COAST_SUN.of(dark), .3f to COAST_CORAL.of(dark), .62f to COAST_ACCENT.of(dark), 1f to COAST_TEAL.of(dark)),
                    startX = from, endX = to,
                )
            },
        ),
        slantDp = CoastTabShape.CUT_DP,
    )

    override fun tileDividerGradient(dark: Boolean) = listOf(COAST_SUN.of(dark), COAST_CORAL.of(dark), COAST_ACCENT.of(dark), COAST_TEAL.of(dark))

    override val icons = TraceCoastIcons
    override val tabScene: HolidayScenePainter = HolidayBandScene("trace/coast", TRACE_COAST_TITLE)
    override val picture: HolidayPicturePainter = HolidayLayerPicture("trace/coast", TRACE_COAST_PICTURE)
    override val companion: HolidayCompanionPainter = HolidayLayerCompanion("Flamingo in the Notes corner", "trace/coast", TRACE_COAST_COMPANION)
    override val effects: List<HolidayEffectSpec> = TRACE_COAST_EFFECTS

    override fun palette(dark: Boolean) = if (dark) tracePalette(
        0xFF150d1e, 0xFF1d1229, 0xFF271735, 0xFF3f2752, 0xFFfff1f6, 0xFFe2bfd6, 0xFFa985a0, 0xFFff5c9d, 0xFF2ee6c9, 0xFF2b0418,
        hex(0xff5c9d, .16f), hex(0xff5c9d, .2f), HOVER_DARK, hex(0x2ee6c9, .32f), hex(0xff5c9d, .5f),
    ) else tracePalette(
        0xFFfff7f2, 0xFFffffff, 0xFFffeae3, 0xFFf5c6b8, 0xFF2a0f24, 0xFF6f3b5c, 0xFF9c7690, 0xFFc8186a, 0xFF009e8a, 0xFFffffff,
        hex(0xc8186a, .1f), hex(0xc8186a, .13f), HOVER_LIGHT, hex(0x009e8a, .25f), hex(0xc8186a, .28f),
    )

    override fun chrome(dark: Boolean) = if (dark) {
        HolidayChromeColors(Color(0xFF110a19), Color(0xFF271735), Color.Transparent)
    } else {
        HolidayChromeColors(Color(0xFFffe1d6), Color(0xFFffd3c6), Color.Transparent)
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------------------
// Bayside
// ---------------------------------------------------------------------------------------------------------------------------------------------

private val BAY_MINT = TraceInk(0x8fe3cf, 0x1f9c8a)
private val BAY_PEACH = TraceInk(0xffc2a8, 0xf09a7a)
private val BAY_LAV = TraceInk(0xb9a6ff, 0x6b55c9)

/** Bayside: a lavender bay with a bridge, a pier and a pelican, a seaplane, haze, rounded tabs with a mint line and a peach, lavender and mint rule. */
internal object TraceBayTheme : TraceTheme(
    HolidayPack.GRAND_TRACE_BAYSIDE, "Grand Trace Analyzer · Bayside", HolidayCorners(tabDp = 14f, toolbarDp = 14, tileDp = 14),
    listOf("grand trace analyzer", "trace", "bayside", "bay", "pelican", "seaplane", "bridge", "pier", "harbor", "haze", "lavender", "mint"),
) {
    override val tabOrnament: HolidayTabOrnament = TraceEdgeLines(listOf(TraceLine(3f) { dark, _, _ -> SolidColor(BAY_MINT.of(dark)) }))

    override fun tileDividerGradient(dark: Boolean) = listOf(BAY_PEACH.of(dark), BAY_LAV.of(dark), BAY_MINT.of(dark))

    override val icons = TraceBayIcons
    override val tabScene: HolidayScenePainter = HolidayBandScene("trace/bay", TRACE_BAY_TITLE)
    override val picture: HolidayPicturePainter = HolidayLayerPicture("trace/bay", TRACE_BAY_PICTURE)
    override val companion: HolidayCompanionPainter = HolidayLayerCompanion("Pelican in the Notes corner", "trace/bay", TRACE_BAY_COMPANION)
    override val effects: List<HolidayEffectSpec> = TRACE_BAY_EFFECTS

    override fun palette(dark: Boolean) = if (dark) tracePalette(
        0xFF17152b, 0xFF1f1c37, 0xFF292545, 0xFF433d66, 0xFFf3efff, 0xFFcfc6ee, 0xFF9890bb, 0xFFb9a6ff, 0xFF8fe3cf, 0xFF1c1440,
        hex(0xb9a6ff, .16f), hex(0xb9a6ff, .2f), HOVER_DARK, hex(0x8fe3cf, .3f), hex(0xb9a6ff, .48f),
    ) else tracePalette(
        0xFFf6f3fb, 0xFFffffff, 0xFFece7f7, 0xFFd6cdeb, 0xFF221a3d, 0xFF5a4f7e, 0xFF8c84a8, 0xFF6b55c9, 0xFF1f9c8a, 0xFFffffff,
        hex(0x6b55c9, .1f), hex(0x6b55c9, .13f), HOVER_LIGHT, hex(0x1f9c8a, .24f), hex(0x6b55c9, .28f),
    )

    override fun chrome(dark: Boolean) = if (dark) {
        HolidayChromeColors(Color(0xFF131126), Color(0xFF292545), Color.Transparent)
    } else {
        HolidayChromeColors(Color(0xFFe6e0f5), Color(0xFFddd5f1), Color.Transparent)
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------------------
// The Keys
// ---------------------------------------------------------------------------------------------------------------------------------------------

private val KEYS_SAND = TraceInk(0xf2d48a, 0xe9c27a)

/** The Keys: turquoise water, islands and a manatee, bubbles, a seaplane and a speedboat, tabs with a sand line over an accent one and a dashed rule. */
internal object TraceKeysTheme : TraceTheme(
    HolidayPack.GRAND_TRACE_KEYS, "Grand Trace Analyzer · Keys", HolidayCorners(tabDp = 3f, toolbarDp = 5, tileDp = 5),
    listOf("grand trace analyzer", "trace", "keys", "islands", "manatee", "speedboat", "seaplane", "turquoise", "bubbles", "postcard", "tropical", "sand"),
) {
    // The design's `box-shadow: inset 0 -3px accent, inset 0 2px sand` on the active tab.
    override val activeTabUnderlineDp = 3f
    override val tabEdgeLineDp = 2f

    override fun tabEdgeLine(active: Boolean, dark: Boolean): Color? = if (active) KEYS_SAND.of(dark) else null

    override fun tileDividerDashes(dark: Boolean) = HolidayDividerDashes(palette(dark).ac, Color.Transparent, dashDp = 6f, gapDp = 4f, heightDp = 2f)

    override val icons = TraceKeysIcons
    override val tabScene: HolidayScenePainter = HolidayBandScene("trace/keys", TRACE_KEYS_TITLE)
    override val picture: HolidayPicturePainter = HolidayLayerPicture("trace/keys", TRACE_KEYS_PICTURE)

    // The water runs on past the left of the manatee's box and fades out there.
    override val companion: HolidayCompanionPainter =
        HolidayLayerCompanion("Manatee in the Notes corner", "trace/keys", TRACE_KEYS_COMPANION, bleedStartDp = 240f)
    override val effects: List<HolidayEffectSpec> = TRACE_KEYS_EFFECTS

    // The light accent is the design's #0b8a9a a little deeper: white text on it is 4.1 : 1 there, and the contract wants AA (4.5 : 1).
    override fun palette(dark: Boolean) = if (dark) tracePalette(
        0xFF0f1830, 0xFF152140, 0xFF1c2b4f, 0xFF2d4170, 0xFFeef6ff, 0xFFb7cbe8, 0xFF7d93b8, 0xFF2fd1d1, 0xFFf2d48a, 0xFF04232a,
        hex(0x2fd1d1, .15f), hex(0x2fd1d1, .18f), HOVER_DARK, hex(0xf2d48a, .3f), hex(0x2fd1d1, .45f),
    ) else tracePalette(
        0xFFf3fbfb, 0xFFffffff, 0xFFe2f4f4, 0xFFbfdfe0, 0xFF0f2340, 0xFF3f5a78, 0xFF7790a6, 0xFF087d8c, 0xFFe9c27a, 0xFFffffff,
        hex(0x087d8c, .1f), hex(0x087d8c, .13f), HOVER_LIGHT, hex(0xc98f2a, .25f), hex(0x087d8c, .28f),
    )

    override fun chrome(dark: Boolean) = if (dark) {
        HolidayChromeColors(Color(0xFF0b1328), Color(0xFF1c2b4f), Color.Transparent)
    } else {
        HolidayChromeColors(Color(0xFFd6eeef), Color(0xFFc7e7e8), Color.Transparent)
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------------------
// State park
// ---------------------------------------------------------------------------------------------------------------------------------------------

private val PARK_ACCENT = TraceInk(0xe8902c, 0xb8571a)
private val PARK_MOSS = TraceInk(0x6f9a4a, 0x3f6b35)

/** State park: ridges and pines with a raccoon, falling leaves, a biplane and fireflies, mist, tabs with an accent line over a moss one and a two-band rule. */
internal object TraceParkTheme : TraceTheme(
    HolidayPack.GRAND_TRACE_PARK, "Grand Trace Analyzer · State park", HolidayCorners(tabDp = 10f, toolbarDp = 10, tileDp = 10),
    listOf("grand trace analyzer", "trace", "state park", "park", "raccoon", "forest", "pine", "biplane", "fireflies", "mist", "leaves", "camping"),
) {
    // The design's `box-shadow: inset 0 -3px accent, inset 0 -5px moss` on the active tab.
    override val tabOrnament: HolidayTabOrnament = TraceEdgeLines(
        listOf(
            TraceLine(3f) { dark, _, _ -> SolidColor(PARK_ACCENT.of(dark)) },
            TraceLine(2f) { dark, _, _ -> SolidColor(PARK_MOSS.of(dark)) },
        ),
    )

    // The design's `linear-gradient(180deg, accent 0 50%, moss 50% 100%)` under an open tile, 4 dp tall.
    override fun tileDividerBands(dark: Boolean) = HolidayDividerBands(listOf(PARK_ACCENT.of(dark), PARK_MOSS.of(dark)), heightDp = 4f)

    override val icons = TraceParkIcons
    override val tabScene: HolidayScenePainter = HolidayBandScene("trace/park", TRACE_PARK_TITLE)
    override val picture: HolidayPicturePainter = HolidayLayerPicture("trace/park", TRACE_PARK_PICTURE)
    override val companion: HolidayCompanionPainter = HolidayLayerCompanion("Raccoon in the Notes corner", "trace/park", TRACE_PARK_COMPANION)
    override val effects: List<HolidayEffectSpec> = TRACE_PARK_EFFECTS

    override fun palette(dark: Boolean) = if (dark) tracePalette(
        0xFF111912, 0xFF172219, 0xFF1f2e22, 0xFF34503a, 0xFFf1f0dc, 0xFFc9cfb0, 0xFF8f9a80, 0xFFe8902c, 0xFF6f9a4a, 0xFF2a1503,
        hex(0xe8902c, .15f), hex(0xe8902c, .18f), HOVER_DARK, hex(0x8fbe6e, .3f), hex(0xe8902c, .45f),
    ) else tracePalette(
        0xFFf6f4e8, 0xFFfffdf3, 0xFFebeedb, 0xFFcfd7b8, 0xFF1c2a1d, 0xFF4c5e47, 0xFF84907a, 0xFFb8571a, 0xFF3f6b35, 0xFFffffff,
        hex(0xb8571a, .1f), hex(0xb8571a, .13f), HOVER_LIGHT, hex(0x3f6b35, .24f), hex(0xb8571a, .28f),
    )

    override fun chrome(dark: Boolean) = if (dark) {
        HolidayChromeColors(Color(0xFF0c130e), Color(0xFF1f2e22), Color.Transparent)
    } else {
        HolidayChromeColors(Color(0xFFe2e8cf), Color(0xFFd6dfc0), Color.Transparent)
    }
}

// ---------------------------------------------------------------------------------------------------------------------------------------------
// Violet dusk
// ---------------------------------------------------------------------------------------------------------------------------------------------

private val DUSK_VIOLET = TraceInk(0x9b6bff, 0x7a3fe0)
private val DUSK_ROSE = TraceInk(0xff7ab8, 0xe0408a)
private val DUSK_GOLD = TraceInk(0xffc93c, 0xd99a00)

/** Violet dusk: a skyline under searchlights with a gator, a speedboat, the siren glow, square tabs with a gold top line and a violet, rose, gold rule. */
internal object TraceDuskTheme : TraceTheme(
    HolidayPack.GRAND_TRACE_DUSK, "Grand Trace Analyzer · Violet dusk", HolidayCorners(tabDp = 2f, toolbarDp = 3, tileDp = 3),
    listOf("grand trace analyzer", "trace", "violet dusk", "dusk", "twilight", "gator", "searchlights", "skyline", "city", "speedboat", "purple", "siren"),
) {
    // The design's `box-shadow: inset 0 3px gold` on the active tab.
    override fun tabEdgeLine(active: Boolean, dark: Boolean): Color? = if (active) DUSK_GOLD.of(dark) else null

    override fun tileDividerGradient(dark: Boolean) = listOf(DUSK_VIOLET.of(dark), DUSK_ROSE.of(dark), DUSK_GOLD.of(dark))

    override val icons = TraceDuskIcons
    override val tabScene: HolidayScenePainter = HolidayBandScene("trace/dusk", TRACE_DUSK_TITLE)
    override val picture: HolidayPicturePainter = HolidayLayerPicture("trace/dusk", TRACE_DUSK_PICTURE)
    override val companion: HolidayCompanionPainter = HolidayLayerCompanion("Gator in the Notes corner", "trace/dusk", TRACE_DUSK_COMPANION)
    override val effects: List<HolidayEffectSpec> = TRACE_DUSK_EFFECTS

    // The light palette's second sequence colour is the rose, not the design's violet: its accent is that violet, and the two must differ.
    override fun palette(dark: Boolean) = if (dark) tracePalette(
        0xFF1a1230, 0xFF231840, 0xFF2d1f50, 0xFF4a3577, 0xFFf6efff, 0xFFd4c4f2, 0xFF9d8cc0, 0xFFffc93c, 0xFF9b6bff, 0xFF2a1a00,
        hex(0xffc93c, .15f), hex(0x9b6bff, .24f), HOVER_DARK, hex(0x3fd6c6, .3f), hex(0xffc93c, .45f),
    ) else tracePalette(
        0xFFf7f2ff, 0xFFffffff, 0xFFeee5fd, 0xFFd4c4f2, 0xFF231342, 0xFF5c4787, 0xFF8e7fae, 0xFF7a3fe0, 0xFFe0408a, 0xFFffffff,
        hex(0x7a3fe0, .1f), hex(0x7a3fe0, .13f), HOVER_LIGHT, hex(0xd99a00, .28f), hex(0x7a3fe0, .28f),
    )

    override fun chrome(dark: Boolean) = if (dark) {
        HolidayChromeColors(Color(0xFF140d26), Color(0xFF2d1f50), Color.Transparent)
    } else {
        HolidayChromeColors(Color(0xFFe7dcfb), Color(0xFFdccdf8), Color.Transparent)
    }
}
