// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The worlds page: each theme is its look, its four hours and its visitors; what happens in it is in the play it names.

/** School of spells: a study with a wand that reads what is drawn, potions to mix, books that fly and a toad. */
internal object SpellSchoolTheme : PlayTheme(
    HolidaySubject.WORLDS, HolidayPack.SPELL_SCHOOL, "School of spells", "academy", "Cauldron and star globe", premium = false,
    keywords = listOf("magic", "spells", "school", "wand", "potion", "cauldron", "toad", "books", "worlds", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF170c17, 0xFF211422, 0xFF2c1d2c, 0xFF49354a, 0xFFf5edf5, 0xFFd0bdd1, 0xFFa18ca1,
        0xFFffcb6b, 0xFF1f0f20, 0xFF7fe3d4, 0xFF130813, 0xFF120812, 0xFF2e1f2f,
    ),
    light = PlaySkin(
        0xFFfbf5fa, 0xFFffffff, 0xFFf6eaf4, 0xFFdfc9dc, 0xFF291727, 0xFF60465d, 0xFF877184,
        0xFF8a2c78, 0xFFffffff, 0xFF156a60, 0xFFf6e0f3, 0xFFf3e2f1, 0xFFebd4e8,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 8, tileDp = 10)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 1f to PlaySkin::two)
    override val icons = StoryIcons.SPELL_SCHOOL

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 7f, heightDp = 2f, widthsDp = listOf(7f, 3f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Starry study", "Potion class", "Snow day", "Paper lanterns"),
        airs = listOf(PlayAir.STARS, PlayAir.BUBBLES, PlayAir.SNOW, PlayAir.GOLD),
        guests = listOf(
            PlayGuest(
                "A snail with the post", "Slow mail, sure mail", listOf(392.0, 523.0), height = 46.0, seconds = 46.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A mouse in a pointed hat", "Late for class!", listOf(1400.0, 1500.0, 1700.0), height = 46.0, seconds = 13.0, bob = 3.0,
                beat = 8.0, walks = true,
            ),
            PlayGuest("Walking books", "Shhh, reading!", listOf(300.0, 280.0), height = 46.0, seconds = 34.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest(
                "A spider", "Extra credit?", listOf(660.0, 880.0), way = GuestWay.DROP, x = 1420.0, y = 740.0, top = 640.0, height = 40.0,
                scenes = setOf(1, 0),
            ),
        ),
        script = { SpellPlay(this) },
    )
}

/** Old road legend: a castle road with a bow and its target, a sword in a stone, a knight on a snail and a dragon. */
internal object OldRoadLegendTheme : PlayTheme(
    HolidaySubject.WORLDS, HolidayPack.OLD_ROAD_LEGEND, "Old road legend", "legend", "Target and sleeping dragon", premium = true,
    keywords = listOf("legend", "castle", "dragon", "knight", "bow", "sword", "medieval", "fantasy", "worlds", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF180e05, 0xFF22170a, 0xFF2d2011, 0xFF4b3925, 0xFFf6efe7, 0xFFd2c1af, 0xFFa2907c,
        0xFFe8b85a, 0xFF211201, 0xFF8fc78a, 0xFF130a02, 0xFF130a03, 0xFF2f2213,
    ),
    light = PlaySkin(
        0xFFfaf7f1, 0xFFffffff, 0xFFf3eee3, 0xFFdbd0ba, 0xFF261d08, 0xFF5b4e33, 0xFF837861,
        0xFF7a4a08, 0xFFffffff, 0xFF2d6a45, 0xFFf1e7d1, 0xFFf0e7d5, 0xFFe6dbc5,
    ),
) {
    override val corners = HolidayCorners(tabDp = 3f, toolbarDp = 3, tileDp = 3)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 1.5f to PlaySkin::two)
    override val icons = StoryIcons.OLD_ROAD_LEGEND

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 12f, heightDp = 2f, widthsDp = listOf(12f, 4f)) { listOf(ac, br) }

    override fun show() = PlayShow(
        sceneNames = listOf("Peaceful noon", "Dragon dusk", "Winter road", "Fair day"),
        airs = listOf(PlayAir.PETALS, PlayAir.EMBERS, PlayAir.SNOW, PlayAir.CONFETTI),
        guests = listOf(
            PlayGuest(
                "A wandering bard", "O log, O log!", listOf(392.0, 494.0, 587.0, 494.0), height = 92.0, seconds = 26.0, bob = 3.0, beat = 8.0,
                walks = true, scenes = setOf(3),
            ),
            PlayGuest(
                "A sheep", "Baa-ttle!", listOf(330.0, 300.0, 330.0), wave = PlayWave.SAW, height = 46.0, seconds = 30.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A messenger bird", "News from afar", listOf(660.0, 880.0), y = 590.0, x0 = 10.0, x1 = 300.0, height = 40.0, beat = 8.0,
                fades = true,
            ),
        ),
        script = { LegendPlay(this) },
    )
}

/** Starlit tides: planets with real gravity, comets to send into orbit and a whale made of seven stars. */
internal object StarlitTidesTheme : PlayTheme(
    HolidaySubject.WORLDS, HolidayPack.STARLIT_TIDES, "Starlit tides", "starlit", "Seven stars and a ship", premium = true,
    keywords = listOf("space", "stars", "planets", "comet", "orbit", "whale", "galaxy", "worlds", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF09101f, 0xFF11192a, 0xFF192237, 0xFF303d59, 0xFFebf0fb, 0xFFb7c4df, 0xFF8694b1,
        0xFF7fd8ff, 0xFF0d1528, 0xFFff9ecb, 0xFF060b1b, 0xFF060c19, 0xFF1b2539,
    ),
    light = PlaySkin(
        0xFFf2f8fe, 0xFFffffff, 0xFFe4f0fc, 0xFFbdd4ec, 0xFF0b1f33, 0xFF37526e, 0xFF647b94,
        0xFF3a4fc0, 0xFFffffff, 0xFFa8356f, 0xFFd5ebff, 0xFFd8eafd, 0xFFc8dff7,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 999, tileDp = 16)
    override val tabOrnament = tabLines(2f to PlaySkin::two)
    override val icons = StoryIcons.STARLIT_TIDES

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 4f, heightDp = 2f, widthsDp = listOf(4f, 14f)) { listOf(ac, p2) }

    override fun show() = PlayShow(
        sceneNames = listOf("Two moons", "Nebula bloom", "Space market", "Ring rise"),
        airs = listOf(PlayAir.STARS, PlayAir.GOLD, PlayAir.STARS, PlayAir.STARS),
        guests = listOf(
            PlayGuest(
                "A shooting star", "Make a wish", listOf(1046.0, 1318.0, 1568.0), y = 560.0, x0 = 10.0, x1 = 300.0, height = 40.0, seconds = 3.4,
                bob = 0.0, fades = true,
            ),
            PlayGuest(
                "A small alien", "Blip! Trade?", listOf(700.0, 950.0, 700.0), y = 886.0, height = 72.0, seconds = 30.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A star ray", "Whoooo", listOf(330.0, 262.0), y = 660.0, x0 = 1590.0, x1 = 1270.0, height = 40.0, seconds = 14.0, bob = 12.0,
                fades = true,
            ),
        ),
        script = { StarlitPlay(this) },
    )
}

/** Atomic tomorrow: a sunny suburb with saucers to zap, a television, a robot butler and a theremin. */
internal object AtomicTomorrowTheme : PlayTheme(
    HolidaySubject.WORLDS, HolidayPack.ATOMIC_TOMORROW, "Atomic tomorrow", "atomic", "Television and robot butler", premium = true,
    keywords = listOf("atomic", "retro", "future", "robot", "saucer", "ray gun", "television", "theremin", "worlds", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF021413, 0xFF061e1d, 0xFF0c2826, 0xFF1f4442, 0xFFe7f3f2, 0xFFadcbc9, 0xFF799c99,
        0xFFff8f6b, 0xFF001c1a, 0xFF5fd8cc, 0xFF00100f, 0xFF010f0e, 0xFF0e2b29,
    ),
    light = PlaySkin(
        0xFFfaf7f1, 0xFFffffff, 0xFFf5ede2, 0xFFddcfb8, 0xFF271c07, 0xFF5e4d31, 0xFF857760,
        0xFFb53a1a, 0xFFffffff, 0xFF0f7a78, 0xFFf3e6d0, 0xFFf1e6d5, 0xFFe9dac4,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 999, tileDp = 4)
    override val tabOrnament = tabLines(4f to PlaySkin::two, 2f to PlaySkin::ac)
    override val icons = StoryIcons.ATOMIC_TOMORROW

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 18f, heightDp = 3f, widthsDp = listOf(18f, 6f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Sunny suburb", "Rush hour", "Robot parade", "City at night"),
        airs = listOf(null, PlayAir.DUST, PlayAir.CONFETTI, PlayAir.STARS),
        guests = listOf(
            PlayGuest(
                "Marching robots", "Left, right, beep!", listOf(440.0, 660.0, 440.0, 880.0), wave = PlayWave.SQUARE, height = 70.0,
                seconds = 26.0, bob = 3.0, beat = 8.0, walks = true, scenes = setOf(2),
            ),
            PlayGuest(
                "A robot vacuum", "Vacuuming tomorrow", listOf(180.0, 200.0), wave = PlayWave.SAW, height = 46.0, seconds = 24.0, bob = 3.0,
                beat = 8.0, walks = true, scenes = setOf(0, 1, 3),
            ),
            PlayGuest(
                "A small rocket", "To the moon!", listOf(200.0, 400.0, 800.0), y = 700.0, x0 = 1300.0, x1 = 1310.0, height = 40.0, seconds = 6.0,
                bob = 24.0, fades = true,
            ),
        ),
        script = { AtomicPlay(this) },
    )
}
