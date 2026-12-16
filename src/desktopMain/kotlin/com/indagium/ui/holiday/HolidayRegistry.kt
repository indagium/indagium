package com.indagium.ui.holiday

import com.indagium.edition.Edition
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.HolidaySettings
import com.indagium.ui.holiday.bear.CoffeeBearTheme
import com.indagium.ui.holiday.beer.BeerGreenTheme
import com.indagium.ui.holiday.beer.BeerYellowTheme
import com.indagium.ui.holiday.candy.TrickOrTreatTheme
import com.indagium.ui.holiday.cozy.CozyTheme
import com.indagium.ui.holiday.devday.DevDayTheme
import com.indagium.ui.holiday.manor.HauntedManorTheme
import com.indagium.ui.holiday.muertos.MuertosTheme
import com.indagium.ui.holiday.newyear.NewYearTheme
import com.indagium.ui.holiday.pumpkin.PumpkinPatchTheme
import com.indagium.ui.holiday.ready.ReadyTheme
import com.indagium.ui.holiday.retro.RetroTheme
import com.indagium.ui.holiday.snow.FirstSnowTheme
import com.indagium.ui.holiday.thanksgiving.ThanksTheme
import com.indagium.ui.holiday.trace.TraceBayTheme
import com.indagium.ui.holiday.trace.TraceCoastTheme
import com.indagium.ui.holiday.trace.TraceDuskTheme
import com.indagium.ui.holiday.trace.TraceKeysTheme
import com.indagium.ui.holiday.trace.TraceParkTheme
import com.indagium.ui.holiday.tulips.TulipsTheme
import com.indagium.ui.holiday.xmas.ClassicChristmasTheme

/** The registered themes in registry order (the tie-break when several packs' dates overlap). A new pack is added here and nowhere else. */
internal val HOLIDAY_THEMES: Map<HolidayPack, HolidayTheme> = holidayThemeRegistry(
    PumpkinPatchTheme, HauntedManorTheme, TrickOrTreatTheme, BeerYellowTheme, BeerGreenTheme, ReadyTheme, TulipsTheme, CoffeeBearTheme, MuertosTheme,
    ThanksTheme, DevDayTheme, ClassicChristmasTheme, CozyTheme, NewYearTheme, FirstSnowTheme, RetroTheme,
    TraceCoastTheme, TraceBayTheme, TraceKeysTheme, TraceParkTheme, TraceDuskTheme,
)

/** [themes] keyed by pack, in the order given. */
internal fun holidayThemeRegistry(vararg themes: HolidayTheme): Map<HolidayPack, HolidayTheme> = linkedMapOf<HolidayPack, HolidayTheme>().apply {
    themes.forEach { put(it.pack, it) }
}

/** Whether this theme can be used in [edition]: the one rule every place that shows, picks or applies a theme goes by. */
internal fun HolidayTheme.availableIn(edition: Edition): Boolean = !premium || edition.hasPremiumThemes

/** The themes of [themes] that [edition] can use, in the same order. A pack missing here is never applied, whatever the settings say. */
internal fun holidayThemesFor(edition: Edition, themes: Map<HolidayPack, HolidayTheme> = HOLIDAY_THEMES): Map<HolidayPack, HolidayTheme> =
    themes.filterValues { it.availableIn(edition) }

/**
 * What these settings amount to in [edition], for the Settings rows. When the stored pack is locked there, no special theme is on (the user's own
 * theme shows) and the pack the rows are about is the first usable one of its category. The stored settings stay, so the pack is back in an edition
 * that has it.
 */
internal fun HolidaySettings.asUsedIn(edition: Edition, themes: Map<HolidayPack, HolidayTheme> = HOLIDAY_THEMES): HolidaySettings {
    val stored = themes[pack]?.takeUnless { it.availableIn(edition) } ?: return this
    val usable = holidayThemesFor(edition, themes).values
    val instead = usable.firstOrNull { it.category == stored.category } ?: usable.firstOrNull() ?: return copy(mode = HolidayMode.OFF)
    return copy(pack = instead.pack, mode = if (mode == HolidayMode.ALWAYS) HolidayMode.OFF else mode)
}
