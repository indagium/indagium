// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The sports page beside Football: each theme is its look, its four hours and its visitors; what is played is in the game it names.

/** Basketball: a court by day and night, a giraffe who jumps for every throw and a lion who shoots back. */
internal object BasketballTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.BASKETBALL, "Basketball", "basketball", "Giraffe under the basket", premium = true,
    keywords = listOf(
        "basketball", "ball", "hoop", "basket", "giraffe", "lion", "court", "dunk", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF1b0d04, 0xFF261509, 0xFF311d0f, 0xFF513623, 0xFFf9eee7, 0xFFd9bead, 0xFFaa8d7a,
        0xFFff9a4a, 0xFF241104, 0xFF5cc8ff, 0xFF170801, 0xFF150902, 0xFF342012,
    ),
    light = PlaySkin(
        0xFFfdf6f1, 0xFFffffff, 0xFFfaebe2, 0xFFe6cbb9, 0xFF2e1808, 0xFF674832, 0xFF8e7260,
        0xFFb8480a, 0xFFffffff, 0xFF1b7fc0, 0xFFfde2d1, 0xFFf9e3d5, 0xFFf2d6c4,
    ),
) {
    override val corners = HolidayCorners(tabDp = 14f, toolbarDp = 12, tileDp = 6)
    override val tabOrnament = tabLines(3f to PlaySkin::ac)
    override val icons = SportIcons.BASKETBALL

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 8f, heightDp = 2f) { listOf(ac) }

    override fun show() = PlayShow(
        sceneNames = listOf("Morning practice", "Game time", "Street court", "Dunk night"),
        airs = listOf(PlayAir.DUST, null, PlayAir.LEAVES, PlayAir.CONFETTI),
        match = PlayMatchRules("shot", "Baskets", "Blocks"),
        guests = listOf(
            PlayGuest("A mouse with a mop", "Wet floor!", listOf(1200.0, 1500.0), height = 46.0, seconds = 34.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest("A fan", "De-fence! De-fence!", listOf(330.0, 330.0, 440.0), way = GuestWay.PEEK, x = 230.0, height = 110.0),
        ),
        script = { BasketballGame(this) },
    )
}

/** Ice hockey: a rink with a walrus in a high goal, a skating penguin, a siren and an ice machine. */
internal object IceHockeyTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.ICE_HOCKEY, "Ice hockey", "hockey", "Walrus in goal", premium = true,
    keywords = listOf(
        "ice hockey", "ice", "puck", "stick", "walrus", "penguin", "rink", "goal", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF04121b, 0xFF091c26, 0xFF102632, 0xFF244151, 0xFFe8f2f8, 0xFFafc8d8, 0xFF7d98a9,
        0xFF6cc6ff, 0xFF011925, 0xFFff6464, 0xFF010e17, 0xFF020e16, 0xFF122834,
    ),
    light = PlaySkin(
        0xFFf2f9fd, 0xFFffffff, 0xFFe4f1f9, 0xFFbbd5e6, 0xFF08212e, 0xFF335467, 0xFF627d8d,
        0xFF0f6cb0, 0xFFffffff, 0xFFc92a2a, 0xFFd3ecfc, 0xFFd7ebf8, 0xFFc6e1f1,
    ),
) {
    override val corners = HolidayCorners(tabDp = 4f, toolbarDp = 4, tileDp = 14)
    override val tabOrnament = tabLines(3f to PlaySkin::two, 1.5f to PlaySkin::ac)
    override val icons = SportIcons.ICE_HOCKEY

    override fun tileDividerBlocks(dark: Boolean) =
        stripes(dark, blockDp = 30f, heightDp = 3f, widthsDp = listOf(60f, 8f, 60f, 8f, 60f)) { listOf(ac, two, p, two, ac) }

    override fun show() = PlayShow(
        sceneNames = listOf("Fresh ice", "Period two", "Frozen lake", "Overtime"),
        airs = listOf(null, PlayAir.DUST, PlayAir.SNOW, PlayAir.CONFETTI),
        match = PlayMatchRules("shot", "Goals", "Saves"),
        guests = listOf(
            PlayGuest(
                "A skating penguin", "Skate faster!", listOf(700.0, 620.0, 700.0), y = 893.0, height = 64.0, seconds = 14.0, bob = 1.0, beat = 8.0,
            ),
            PlayGuest("A fan", "Brrr-avo!", listOf(262.0, 330.0), way = GuestWay.PEEK, x = 60.0, height = 110.0),
        ),
        script = { HockeyGame(this) },
    )
}

/** Baseball: a bear with a bat, a mole on the mound, and a full stand. */
internal object BaseballTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.BASEBALL, "Baseball", "baseball", "Mole on the pitcher's mound", premium = true,
    keywords = listOf(
        "baseball", "bat", "ball", "bear", "mole", "pitcher", "home", "run", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF0a111c, 0xFF121a27, 0xFF1a2333, 0xFF313e53, 0xFFebf0f9, 0xFFb8c5d9, 0xFF8795aa,
        0xFFff7a6b, 0xFF0b1628, 0xFFe8d3a2, 0xFF060c18, 0xFF070c16, 0xFF1c2535,
    ),
    light = PlaySkin(
        0xFFfaf7f1, 0xFFffffff, 0xFFf3eee3, 0xFFdbd0ba, 0xFF261d08, 0xFF5b4e33, 0xFF837861,
        0xFFb3282d, 0xFFffffff, 0xFF2b4f86, 0xFFf1e7d1, 0xFFf0e7d5, 0xFFe6dbc5,
    ),
) {
    override val corners = HolidayCorners(tabDp = 3f, toolbarDp = 4, tileDp = 4)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 1f to PlaySkin::p, 2f to PlaySkin::two)
    override val icons = SportIcons.BASEBALL

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 6f, heightDp = 2f) { listOf(ac, p) }

    override fun show() = PlayShow(
        sceneNames = listOf("Day game", "Seventh inning", "Sunset", "Night game"),
        airs = listOf(null, PlayAir.FEATHERS, PlayAir.LEAVES, PlayAir.FIREFLIES),
        match = PlayMatchRules("ball", "Homers", "Others"),
        guests = listOf(
            PlayGuest(
                "A hedgehog stealing a base", "Stolen base!", listOf(500.0, 650.0, 800.0), height = 46.0, seconds = 18.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A lost balloon", "Out of the park!", listOf(523.0, 659.0), y = 690.0, x0 = 1270.0, x1 = 1590.0, height = 60.0, seconds = 18.0,
                fades = true,
            ),
            PlayGuest("A snack seller", "Hot dogs! Peanuts!", listOf(440.0, 554.0, 440.0), way = GuestWay.PEEK, x = 252.0, height = 110.0),
        ),
        script = { BaseballGame(this) },
    )
}

/** American football: kicks through the posts past a bulldog, a zebra referee and wind in the ribbons. */
internal object AmericanFootballTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.AMERICAN_FOOTBALL, "American football", "gridiron", "Zebra referee at the goal posts", premium = true,
    keywords = listOf(
        "american football", "gridiron", "football", "field", "goal", "kick", "bulldog", "zebra", "stadium", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF1a0c0c, 0xFF251414, 0xFF311c1c, 0xFF503534, 0xFFf9eded, 0xFFd8bdbc, 0xFFa98b8b,
        0xFFff9f5a, 0xFF250e0e, 0xFFf6d34a, 0xFF160708, 0xFF150808, 0xFF331f1f,
    ),
    light = PlaySkin(
        0xFFf6f9f3, 0xFFffffff, 0xFFebf1e6, 0xFFcad6c0, 0xFF18210f, 0xFF48553b, 0xFF727d67,
        0xFF9a4317, 0xFFffffff, 0xFF2f7d32, 0xFFe1ecd7, 0xFFe2ecda, 0xFFd5e1cb,
    ),
) {
    override val corners = HolidayCorners(tabDp = 12f, toolbarDp = 4, tileDp = 6)
    override val tabOrnament = tabLines(4f to PlaySkin::two)
    override val icons = SportIcons.AMERICAN_FOOTBALL

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 12f, heightDp = 4f, widthsDp = listOf(2f, 12f)) { listOf(br, p) }

    override fun show() = PlayShow(
        sceneNames = listOf("Friday lights", "Mud bowl", "Autumn day", "Halftime show"),
        airs = listOf(null, PlayAir.RAIN, PlayAir.LEAVES, PlayAir.CONFETTI),
        match = PlayMatchRules("kick", "Goals", "Blocks"),
        guests = listOf(
            PlayGuest(
                "A marching band", "Oom-pah-pah!", listOf(196.0, 294.0, 294.0), wave = PlayWave.SAW, height = 92.0, seconds = 26.0, bob = 3.0,
                beat = 8.0, walks = true, scenes = setOf(3),
            ),
            PlayGuest(
                "A snail", "Running back... slowly", listOf(523.0, 659.0), height = 46.0, seconds = 60.0, bob = 3.0, beat = 8.0, walks = true,
                scenes = setOf(1, 2),
            ),
        ),
        script = { GridironGame(this) },
    )
}

/** Cricket: a tiger before the stumps, an elephant bowler, bunting and tea. */
internal object CricketTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.CRICKET, "Cricket", "cricket", "Elephant bowler", premium = true,
    keywords = listOf(
        "cricket", "bat", "ball", "wicket", "stumps", "tiger", "elephant", "bowler", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF041410, 0xFF091e19, 0xFF102822, 0xFF25443c, 0xFFe8f3ef, 0xFFb0cbc3, 0xFF7d9b92,
        0xFF7fd6b0, 0xFF001c15, 0xFFff8f5a, 0xFF01100c, 0xFF020f0c, 0xFF132a24,
    ),
    light = PlaySkin(
        0xFFf6f9f3, 0xFFffffff, 0xFFebf1e6, 0xFFcad6c0, 0xFF18210f, 0xFF48553b, 0xFF727d67,
        0xFF1b6e4c, 0xFFffffff, 0xFFc2571a, 0xFFe1ecd7, 0xFFe2ecda, 0xFFd5e1cb,
    ),
) {
    override val corners = HolidayCorners(tabDp = 10f, toolbarDp = 8, tileDp = 10)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 2f to PlaySkin::p, 2f to PlaySkin::two)
    override val icons = SportIcons.CRICKET

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 34f, heightDp = 2f) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Morning session", "Tea break", "Drizzle", "Evening lights"),
        airs = listOf(PlayAir.FEATHERS, PlayAir.PETALS, PlayAir.RAIN, PlayAir.FIREFLIES),
        match = PlayMatchRules("ball", "Sixes", "Others"),
        guests = listOf(
            PlayGuest(
                "A duck", "Out for a duck!", listOf(420.0, 380.0), wave = PlayWave.SAW, height = 46.0, seconds = 34.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A butterfly", "Lovely weather", listOf(523.0, 659.0), y = 700.0, x0 = 1280.0, x1 = 1590.0, height = 40.0, seconds = 14.0,
                bob = 14.0, fades = true, scenes = setOf(0, 1),
            ),
            PlayGuest("A gentleman", "Well played, sir", listOf(392.0, 494.0), way = GuestWay.PEEK, x = 236.0, height = 110.0),
        ),
        script = { CricketGame(this) },
    )
}

/** Tennis: rallies against a fox on clay under an owl's eyes. */
internal object TennisTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.TENNIS, "Tennis", "tennis", "Fox with a racket", premium = true,
    keywords = listOf(
        "tennis", "racket", "ball", "fox", "owl", "clay", "court", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF1b0c07, 0xFF26140e, 0xFF321d15, 0xFF52352b, 0xFFf9ede9, 0xFFd9bdb3, 0xFFaa8c82,
        0xFFd6f04a, 0xFF250f07, 0xFFff8a4f, 0xFF170804, 0xFF160805, 0xFF341f18,
    ),
    light = PlaySkin(
        0xFFf8f8f1, 0xFFffffff, 0xFFeff0e2, 0xFFd2d4b9, 0xFF1f2007, 0xFF515231, 0xFF7a7b60,
        0xFF5d7300, 0xFFffffff, 0xFFb8501c, 0xFFe9ead1, 0xFFe9ead5, 0xFFdddfc4,
    ),
) {
    override val corners = HolidayCorners(tabDp = 4f, toolbarDp = 3, tileDp = 3)
    override val tabOrnament = tabLines(3f to PlaySkin::ac)
    override val icons = SportIcons.TENNIS

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 8f, heightDp = 2f) { listOf(ts) }

    override fun show() = PlayShow(
        sceneNames = listOf("Clay morning", "Hot noon", "Rain delay", "Centre court"),
        airs = listOf(null, PlayAir.DUST, PlayAir.RAIN, PlayAir.CONFETTI),
        match = PlayMatchRules("point", "Smashes", "Others", over = "Game over", lostWord = "They win"),
        guests = listOf(
            PlayGuest(
                "A hedgehog ball boy", "Ball boy coming!", listOf(600.0, 760.0, 900.0), height = 46.0, seconds = 11.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A bee", "Bzzz-advantage", listOf(220.0, 240.0, 220.0), wave = PlayWave.SAW, y = 690.0, x0 = 1280.0, x1 = 1590.0, height = 40.0,
                seconds = 9.0, bob = 16.0, beat = 5.0, fades = true, scenes = setOf(0, 1),
            ),
        ),
        script = { tennisGame(this) },
    )
}

/** Badminton: rallies against a mouse between bamboo and lanterns. */
internal object BadmintonTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.BADMINTON, "Badminton", "badminton", "Mouse with a racket", premium = true,
    keywords = listOf(
        "badminton", "racket", "shuttlecock", "mouse", "bamboo", "lantern", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF120e1a, 0xFF1b1625, 0xFF251f30, 0xFF40384f, 0xFFf1eef8, 0xFFc7c0d6, 0xFF978fa7,
        0xFF7fe0e8, 0xFF191125, 0xFFff9ad0, 0xFF0e0916, 0xFF0e0a15, 0xFF282233,
    ),
    light = PlaySkin(
        0xFFf2f9f9, 0xFFffffff, 0xFFe3f2f2, 0xFFbad8d7, 0xFF042323, 0xFF305857, 0xFF60807f,
        0xFF0c7285, 0xFFffffff, 0xFFc03b84, 0xFFd1efee, 0xFFd6eeed, 0xFFc5e4e3,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 10, tileDp = 12)
    override val tabOrnament = tabLines(2f to PlaySkin::two, 1f to PlaySkin::p, 1f to PlaySkin::ac)
    override val icons = SportIcons.BADMINTON

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 3f, heightDp = 2f) { listOf(ac, p) }

    override fun show() = PlayShow(
        sceneNames = listOf("Bamboo morning", "Lantern hall", "Blossom day", "Finals night"),
        airs = listOf(PlayAir.MIST, PlayAir.DUST, PlayAir.PETALS, PlayAir.CONFETTI),
        match = PlayMatchRules("point", "Smashes", "Others", rival = "Mouse", over = "Game over", lostWord = "The mouse wins"),
        guests = listOf(
            PlayGuest(
                "A dragonfly", "Zip!", listOf(900.0, 1200.0), y = 650.0, x0 = 10.0, x1 = 300.0, height = 40.0, seconds = 11.0, bob = 12.0,
                fades = true,
            ),
            PlayGuest("A panda", "Panda-stic!", listOf(330.0, 415.0, 494.0), way = GuestWay.PEEK, x = 1330.0, height = 110.0),
        ),
        script = { badmintonGame(this) },
    )
}

/** Boxing: a glove on a spring against a kangaroo's guard, a heavy bag and a bell. */
internal object BoxingTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.BOXING, "Boxing", "boxing", "Kangaroo in the ring", premium = true,
    keywords = listOf(
        "boxing", "glove", "ring", "kangaroo", "punch", "bag", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF1a0c0d, 0xFF251415, 0xFF311c1e, 0xFF503436, 0xFFf9eded, 0xFFd8bcbd, 0xFFa98b8d,
        0xFFff6a5e, 0xFF250e10, 0xFF6fa8ff, 0xFF160709, 0xFF150809, 0xFF331f20,
    ),
    light = PlaySkin(
        0xFFfdf6f4, 0xFFffffff, 0xFFf9ebe8, 0xFFe6cac5, 0xFF2d1714, 0xFF664741, 0xFF8d716c,
        0xFFb8232a, 0xFFffffff, 0xFF1f5fbf, 0xFFfce1dc, 0xFFf8e2de, 0xFFf1d5d0,
    ),
) {
    override val corners = HolidayCorners(tabDp = 12f, toolbarDp = 10, tileDp = 7)
    override val tabOrnament = tabLines(3f to PlaySkin::ac)
    override val icons = SportIcons.BOXING

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 24f, heightDp = 3f) { listOf(ac, tx, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Open gym", "Weigh-in", "Title fight", "Old film"),
        airs = listOf(PlayAir.DUST, null, PlayAir.CONFETTI, PlayAir.DUST),
        match = PlayMatchRules("punch", "Hits", "Blocks", over = "Last bell"),
        guests = listOf(
            PlayGuest("The announcer", "Ding ding!", listOf(1200.0, 1200.0), way = GuestWay.PEEK, x = 210.0, height = 124.0),
            PlayGuest("A snail", "Slow jab...", listOf(523.0, 659.0), height = 46.0, seconds = 70.0, bob = 3.0, beat = 8.0, walks = true),
        ),
        script = { BoxingGame(this) },
    )
}

/** Bowling: ten frames with a rack of balls, a disco light and pins that tremble. */
internal object BowlingTheme : PlayTheme(
    HolidaySubject.SPORTS, HolidayPack.BOWLING, "Bowling", "bowling", "Ten pins on the lane", premium = true,
    keywords = listOf(
        "bowling", "pins", "ball", "strike", "lane", "alley", "sport", "play", "game", "interactive",
    ),
    dark = PlaySkin(
        0xFF0f0e1d, 0xFF181729, 0xFF212035, 0xFF3a3956, 0xFFefeffa, 0xFFc1c1dd, 0xFF9090ae,
        0xFFff7ac8, 0xFF141327, 0xFF5ce1e6, 0xFF0b0a1a, 0xFF0b0a18, 0xFF232238,
    ),
    light = PlaySkin(
        0xFFfef5f5, 0xFFffffff, 0xFFfceae9, 0xFFeac7c6, 0xFF301515, 0xFF6b4343, 0xFF916f6e,
        0xFFb3245f, 0xFFffffff, 0xFF0e7c86, 0xFFffdfde, 0xFFfce0df, 0xFFf6d3d2,
    ),
) {
    override val corners = HolidayCorners(tabDp = 17f, toolbarDp = 16, tileDp = 12)
    override val tabOrnament = tabLines(3f to PlaySkin::two)
    override val icons = SportIcons.BOWLING

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 8f, heightDp = 2f) { listOf(two) }

    override fun show() = PlayShow(
        sceneNames = listOf("League night", "Cosmic hour", "Diner lunch", "Birthday party"),
        airs = listOf(null, PlayAir.STARS, null, PlayAir.CONFETTI),
        match = PlayMatchRules("frame", "Strikes", "Spares", you = "Clean", rival = "Open", over = "Game over", lostWord = "Too many open"),
        guests = listOf(
            PlayGuest(
                "A fan", "Strike incoming!", listOf(523.0, 659.0, 784.0, 1046.0), way = GuestWay.PEEK, x = 256.0, height = 110.0,
                scenes = setOf(0, 1, 3),
            ),
            PlayGuest("A mouse", "Mind the gutter!", listOf(523.0, 659.0), height = 46.0, seconds = 20.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest("A waiter", "Order up!", listOf(1200.0, 1600.0), way = GuestWay.PEEK, x = 256.0, height = 110.0, scenes = setOf(2)),
        ),
        script = { BowlingGame(this) },
    )
}
