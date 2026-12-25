// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The adventure page: each theme is its look, its four hours and its visitors; what happens in it is in the play it names.

/** Lantern Wood: pines by night, fog and visitors above; a lantern shows eight marks hidden all over the window. */
internal object LanternWoodTheme : PlayTheme(
    HolidaySubject.ADVENTURE, HolidayPack.LANTERN_WOOD, "Lantern Wood", "lanternwood", "Someone behind the bush", premium = false,
    keywords = listOf("lantern", "wood", "forest", "camp", "mystery", "fireflies", "owl", "adventure", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF04140f, 0xFF091e17, 0xFF102820, 0xFF24443a, 0xFFe8f3ef, 0xFFb0cbc1, 0xFF7d9c90,
        0xFFf4b04f, 0xFF001c13, 0xFF7fe0b4, 0xFF01100a, 0xFF02100b, 0xFF122b23,
    ),
    light = PlaySkin(
        0xFFf8f8f2, 0xFFffffff, 0xFFeff0e3, 0xFFd2d3ba, 0xFF1f2009, 0xFF515233, 0xFF7a7b61,
        0xFF9c4a10, 0xFFffffff, 0xFF1f6b4c, 0xFFe9ead2, 0xFFe8ead6, 0xFFdddfc5,
    ),
) {
    override val corners = HolidayCorners(tabDp = 4f, toolbarDp = 4, tileDp = 4)
    override val tabOrnament = tabLines(2f to PlaySkin::two, 2f to PlaySkin::ac)
    override val icons = StoryIcons.LANTERN_WOOD

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 6f, heightDp = 2f, widthsDp = listOf(6f, 12f)) { listOf(ac, p2) }

    override fun show() = PlayShow(
        sceneNames = listOf("Moth night", "Fog", "Visitors above", "Amber morning"),
        airs = listOf(PlayAir.FIREFLIES, PlayAir.MIST, PlayAir.STARS, PlayAir.LEAVES),
        guests = listOf(
            PlayGuest("A spider", "Just hanging", listOf(800.0, 760.0, 800.0), way = GuestWay.DROP, x = 206.0, y = 620.0, top = 500.0, height = 40.0),
            PlayGuest(
                "Something odd", "...blorp", listOf(180.0, 140.0), wave = PlayWave.SQUARE, height = 46.0, seconds = 40.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A bat", "Screech", listOf(660.0, 880.0), y = 680.0, x0 = 1270.0, x1 = 1590.0, height = 40.0, bob = 10.0, beat = 8.0,
                fades = true, scenes = setOf(0, 1),
            ),
            PlayGuest("A moth collector", "Lovely night for moths", listOf(440.0, 554.0, 659.0), way = GuestWay.PEEK, x = 214.0, height = 110.0),
        ),
        script = { LanternPlay(this) },
    )
}

/** Dino mini golf: three holes between a volcano, a palm and a big dinosaur with a club. */
internal object DinoGolfTheme : PlayTheme(
    HolidaySubject.ADVENTURE, HolidayPack.DINO_GOLF, "Dino mini golf", "dinogolf", "The big dinosaur's hole", premium = true,
    keywords = listOf("dino", "dinosaur", "golf", "minigolf", "putt", "volcano", "jungle", "adventure", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF0c1306, 0xFF141c0c, 0xFF1d2613, 0xFF354229, 0xFFedf2e8, 0xFFbdc9b2, 0xFF8c997f,
        0xFFb2e35c, 0xFF101a05, 0xFFff9d5c, 0xFF080f03, 0xFF090e04, 0xFF1f2916,
    ),
    light = PlaySkin(
        0xFFf9f8f1, 0xFFffffff, 0xFFf1efe2, 0xFFd6d2b7, 0xFF221e06, 0xFF565130, 0xFF7e7a5f,
        0xFF2c7a43, 0xFFffffff, 0xFFb54a14, 0xFFede9cf, 0xFFece9d4, 0xFFe2ddc3,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 9, tileDp = 12)
    override val tabOrnament = tabLines(4f to PlaySkin::two)
    override val icons = StoryIcons.DINO_GOLF

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 16f, heightDp = 3f, widthsDp = listOf(16f, 8f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Morning round", "Meteor shower", "Jungle rain", "Tiki night"),
        airs = listOf(PlayAir.PETALS, PlayAir.EMBERS, PlayAir.RAIN, PlayAir.FIREFLIES),
        guests = listOf(
            PlayGuest("A small dinosaur", "Fore!", listOf(600.0, 800.0), height = 66.0, seconds = 22.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest(
                "A turtle golfer", "Playing through...", listOf(660.0, 880.0), height = 46.0, seconds = 60.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A huge dragonfly", "Prehistoric buzz", listOf(200.0, 220.0), wave = PlayWave.SAW, y = 690.0, x0 = 1270.0, x1 = 1590.0,
                height = 40.0, seconds = 8.0, bob = 14.0, fades = true,
            ),
            PlayGuest("A hatchling", "Mama?", listOf(900.0, 1100.0), way = GuestWay.PEEK, x = 1540.0, height = 80.0),
        ),
        script = { DinoGolfPlay(this) },
    )
}
