// The washes over the accent are the look every play theme shares, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import com.indagium.model.HolidayPack
import com.indagium.ui.ThemeColors
import com.indagium.ui.holiday.HolidayCategory
import com.indagium.ui.holiday.HolidayChromeColors
import com.indagium.ui.holiday.HolidayCompanionPainter
import com.indagium.ui.holiday.HolidayDates
import com.indagium.ui.holiday.HolidayDividerBlocks
import com.indagium.ui.holiday.HolidayEffectSpec
import com.indagium.ui.holiday.HolidayPicturePainter
import com.indagium.ui.holiday.HolidaySceneEffect
import com.indagium.ui.holiday.HolidayScenePainter
import com.indagium.ui.holiday.HolidaySubject
import com.indagium.ui.holiday.HolidayTabOrnament
import com.indagium.ui.holiday.HolidayTabTexture
import com.indagium.ui.holiday.HolidayTheme
import com.indagium.ui.holiday.trace.TraceEdgeLines
import com.indagium.ui.holiday.trace.TraceLine
import com.indagium.ui.theme
import java.time.LocalDateTime
import java.time.MonthDay

/** The ends of the ids of the two switches every interactive theme has. */
internal const val PLAY_WEATHER = ".weather"
internal const val PLAY_GUESTS = ".guests"

private class PlaySwitch(override val id: String, override val label: String, override val noun: String) : HolidaySceneEffect {
    override val defaultOn = true
}

/**
 * The colours of an interactive theme in one lightness, as `0xAARRGGBB` and named as in [ThemeColors]; [two] is its second accent, [sky] what its scenes
 * fade into, [tabBar] and [tab] the tab bar and an idle tab.
 */
@Suppress("LongParameterList")
internal class PlaySkin(
    val bg: Long, val p: Long, val p2: Long, val br: Long, val tx: Long, val ts: Long, val td: Long, val ac: Long, val onAc: Long, val two: Long,
    val sky: Long, val tabBar: Long, val tab: Long,
)

/**
 * What the interactive themes share: a look for any time of the year, chosen by hand, whose corners and tab bar are a stage with toys
 * ([PlayKit]). [id] names its art file and its switches, [corner] what stands in the right-hand corner.
 */
internal abstract class PlayTheme(
    final override val subject: HolidaySubject,
    final override val pack: HolidayPack,
    final override val label: String,
    private val id: String,
    private val corner: String,
    final override val premium: Boolean,
    final override val keywords: List<String>,
    private val dark: PlaySkin,
    private val light: PlaySkin,
) : HolidayTheme {
    final override val category = HolidayCategory.PLAY
    final override val occasion = "Any time"
    final override val dates = HolidayDates(MonthDay.of(1, 1), MonthDay.of(12, 31))

    final override fun automaticAt(now: LocalDateTime) = false

    final override val supportsAutomatic = false
    final override val tabTexture = HolidayTabTexture.PLAIN
    final override val tintTabsByGroup = false

    private fun skin(dark: Boolean) = if (dark) this.dark else light

    final override fun palette(dark: Boolean): ThemeColors = skin(dark).run {
        val hover = if (dark) Color.White.copy(alpha = .05f) else Color.Black.copy(alpha = .04f)
        val accent = Color(ac)
        theme(bg, p, p2, br, tx, ts, td, ac, ac, two, hv = hover, onAc = onAc).copy(
            abg = accent.copy(if (dark) .16f else .1f), sl = accent.copy(if (dark) .2f else .13f),
            searchMatchBg = Color(two).copy(if (dark) .3f else .25f), searchCurrentBg = accent.copy(if (dark) .45f else .28f),
        )
    }

    final override fun chrome(dark: Boolean) = skin(dark).run { HolidayChromeColors(Color(tabBar), Color(tab), Color.Transparent) }

    private fun extra(dark: Boolean) = skin(dark).run { PlayExtraColors(Color(two), Color(sky)) }

    /** Lines along the active tab's edge next to the content, the innermost first, each so many dp thick. */
    protected fun tabLines(vararg lines: Pair<Float, (PlaySkin) -> Long>): HolidayTabOrnament =
        TraceEdgeLines(lines.map { (dp, color) -> TraceLine(dp) { dark, _, _ -> SolidColor(Color(color(skin(dark)))) } })

    /** A divider of blocks in the theme's own [colors]. */
    protected fun stripes(dark: Boolean, blockDp: Float, heightDp: Float, widthsDp: List<Float>? = null, colors: PlaySkin.() -> List<Long>) =
        HolidayDividerBlocks(skin(dark).colors().map(::Color), blockDp, heightDp, widthsDp)

    protected abstract fun show(): PlayShow

    final override val play: PlayKit by lazy { PlayKit(id, ::palette, ::extra, ::show) }
    final override val tabScene: HolidayScenePainter by lazy { PlayTabScene(play) }
    final override val picture: HolidayPicturePainter by lazy { PlayPicture(play) }
    final override val companion: HolidayCompanionPainter by lazy { PlayCompanion(play, corner) }
    final override val effects: List<HolidayEffectSpec> = listOf(
        PlaySwitch(id + PLAY_WEATHER, "Weather in the corners", "weather"),
        PlaySwitch(id + PLAY_GUESTS, "Visitors", "visitors"),
    )
}
