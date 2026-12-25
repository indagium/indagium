// The palette and the play's coordinates are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

/** Football: a pitch at four hours of the day with a ball to shoot past a moustached folk-tale keeper, a scarf, a whistle, a corner flag and a waving crowd. */
internal object FootballTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.FOOTBALL, "Football", "football", "Goal and Cossack keeper in the right corner", premium = false,
    keywords = listOf("football", "soccer", "ball", "goal", "goalkeeper", "cossack", "stadium", "pitch", "whistle", "sport", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF061409, 0xFF0d1e11, 0xFF142818, 0xFF29452f, 0xFFe9f3eb, 0xFFb3ccb7, 0xFF819c86,
        0xFF6fe08a, 0xFF071b0c, 0xFFffd54a, 0xFF031005, 0xFF041006, 0xFF162b1b,
    ),
    light = PlaySkin(
        0xFFf3f9f4, 0xFFffffff, 0xFFe6f2e8, 0xFFc0d9c4, 0xFF0d2413, 0xFF395840, 0xFF67816b,
        0xFF177a3c, 0xFFffffff, 0xFFc98a00, 0xFFd7efdb, 0xFFdaeedd, 0xFFcbe4cf,
    ),
) {
    override val corners = HolidayCorners(tabDp = 9f, toolbarDp = 7, tileDp = 9)
    override val tabOrnament = tabLines(3f to PlaySkin::two)
    override val icons = SportIcons.FOOTBALL

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 26f, heightDp = 3f) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Kick-off", "Rain game", "Golden hour", "Cup final"),
        airs = listOf(null, PlayAir.RAIN, PlayAir.DUST, PlayAir.CONFETTI),
        match = PlayMatchRules("ball", "Goals", "Saves"),
        guests = listOf(
            PlayGuest(
                "A family of ducks", "Quack, offside!", listOf(400.0, 360.0), wave = PlayWave.SAW, height = 46.0, seconds = 40.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest("A blimp", "Live from above!", listOf(660.0, 880.0), y = 640.0, x0 = -100.0, x1 = 330.0, seconds = 18.0, fades = true),
            PlayGuest("A fan", "Go greens!", listOf(523.0, 659.0, 784.0), way = GuestWay.PEEK, x = 214.0, height = 110.0),
        ),
        script = { FootballGame(this) },
    )
}
