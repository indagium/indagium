// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The stories page: each theme is its look, its four hours and its visitors; what happens in it is in the play it names.

/** Critter City: a town of animals with a door for every size, parcels to deliver, neighbours, traffic and a tram. */
internal object CritterCityTheme : PlayTheme(
    HolidaySubject.STORIES, HolidayPack.CRITTER_CITY, "Critter City", "city", "Post desk, traffic light, capybara", premium = false,
    keywords = listOf("city", "animals", "critters", "parcels", "post", "traffic", "tram", "capybara", "stories", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF041319, 0xFF091c23, 0xFF10262f, 0xFF24424d, 0xFFe8f2f7, 0xFFafc9d4, 0xFF7d99a5,
        0xFF6fb4ff, 0xFF001924, 0xFFffb347, 0xFF010e15, 0xFF020e14, 0xFF122931,
    ),
    light = PlaySkin(
        0xFFf2f9fc, 0xFFffffff, 0xFFe4f1f7, 0xFFbbd6e1, 0xFF08222b, 0xFF335562, 0xFF627e89,
        0xFF1b5fb4, 0xFFffffff, 0xFFb8500e, 0xFFd3edf8, 0xFFd7ecf5, 0xFFc7e1ed,
    ),
) {
    override val corners = HolidayCorners(tabDp = 10f, toolbarDp = 8, tileDp = 10)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 1f to PlaySkin::two)
    override val icons = StoryIcons.CRITTER_CITY

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 16f, heightDp = 2f, widthsDp = listOf(16f, 6f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Morning rush", "Rainy errands", "Golden evening", "Night shift"),
        airs = listOf(null, PlayAir.RAIN, PlayAir.PETALS, PlayAir.STARS),
        guests = listOf(
            PlayGuest(
                "A busy rabbit", "Coming through!", listOf(523.0, 659.0), y = 878.0, height = 74.0, seconds = 16.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A snail courier", "Express delivery", listOf(300.0, 260.0), y = 878.0, height = 46.0, seconds = 70.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A school of ducklings", "School trip!", listOf(420.0, 420.0, 500.0), wave = PlayWave.SAW, y = 878.0, height = 46.0,
                seconds = 36.0, bob = 3.0, beat = 8.0, walks = true,
            ),
            PlayGuest(
                "A plane with a banner", "Vroom", listOf(660.0, 880.0), y = 680.0, x0 = 1300.0, x1 = 1590.0, height = 40.0, seconds = 12.0,
                fades = true, scenes = setOf(0, 2),
            ),
            PlayGuest(
                "A street musician", "Doo-doo-DOO", listOf(349.0, 440.0, 523.0, 698.0), way = GuestWay.PEEK, wave = PlayWave.SAW, x = 1420.0,
                height = 110.0, scenes = setOf(2, 3),
            ),
        ),
        script = { CityPlay(this) },
    )
}

/** The Toy Shelf: toys that only move while nobody is near, blocks to stack, a box with a handle and a mouse to wind up. */
internal object ToyShelfTheme : PlayTheme(
    HolidaySubject.STORIES, HolidayPack.TOY_SHELF, "The Toy Shelf", "toyshelf", "Doll house and wind-up mouse", premium = true,
    keywords = listOf("toys", "shelf", "bear", "duck", "dolls", "blocks", "mouse", "train", "stories", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF190d0b, 0xFF241512, 0xFF2f1e1b, 0xFF4e3632, 0xFFf8eeec, 0xFFd6beba, 0xFFa78d88,
        0xFFffb35c, 0xFF250e0b, 0xFF7ac8f0, 0xFF150806, 0xFF140907, 0xFF32201d,
    ),
    light = PlaySkin(
        0xFFfcf6f3, 0xFFffffff, 0xFFf7ece6, 0xFFe1ccc1, 0xFF2a1a10, 0xFF624a3c, 0xFF897468,
        0xFFa3490a, 0xFFffffff, 0xFF1f6a9a, 0xFFf8e3d8, 0xFFf5e4db, 0xFFedd7cc,
    ),
) {
    override val corners = HolidayCorners(tabDp = 12f, toolbarDp = 10, tileDp = 12)
    override val tabOrnament = tabLines(3f to PlaySkin::ac)
    override val icons = StoryIcons.TOY_SHELF

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 10f, heightDp = 4f, widthsDp = listOf(10f, 10f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Bedtime", "Storm outside", "Birthday", "Sunday light"),
        airs = listOf(PlayAir.STARS, null, PlayAir.CONFETTI, PlayAir.DUST),
        guests = listOf(
            PlayGuest(
                "Tin guards on patrol", "Left, right, left!", listOf(392.0, 392.0, 523.0), height = 70.0, seconds = 24.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A real spider", "I am a real one", listOf(900.0, 800.0), way = GuestWay.DROP, x = 250.0, y = 590.0, top = 500.0, height = 40.0,
                scenes = setOf(0, 1),
            ),
            PlayGuest("The house cat", "Mrrr? Toys?", listOf(500.0, 640.0, 520.0), way = GuestWay.PEEK, x = 1404.0, height = 80.0),
        ),
        script = { ToyShelfPlay(this) },
    )
}

/** Coral Court: jellyfish that ring, pearls for the chest, a harp an otter answers and a shoal that follows the pointer. */
internal object CoralCourtTheme : PlayTheme(
    HolidaySubject.STORIES, HolidayPack.CORAL_COURT, "Coral Court", "coral", "Harp, otter, clams and a shoal", premium = true,
    keywords = listOf("coral", "reef", "sea", "jellyfish", "pearls", "otter", "harp", "fish", "stories", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF001419, 0xFF021d24, 0xFF06282f, 0xFF19444d, 0xFFe5f3f7, 0xFFa9cbd4, 0xFF759ba5,
        0xFF5fe0d0, 0xFF001a21, 0xFFff9ab0, 0xFF000f15, 0xFF000f14, 0xFF092a31,
    ),
    light = PlaySkin(
        0xFFf0fafa, 0xFFffffff, 0xFFe0f3f4, 0xFFb4d9db, 0xFF002426, 0xFF25595c, 0xFF5a8183,
        0xFF0a6f78, 0xFFffffff, 0xFFb02a5a, 0xFFccf0f2, 0xFFd1eff0, 0xFFbfe5e7,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 999, tileDp = 14)
    override val tabOrnament = tabLines(2f to PlaySkin::two, 2f to PlaySkin::ac)
    override val icons = StoryIcons.CORAL_COURT

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 9f, heightDp = 3f, widthsDp = listOf(5f, 5f)) { listOf(two, ac) }

    override fun show() = PlayShow(
        sceneNames = listOf("Clear morning", "Bubble rush", "Deep blue", "Pearl festival"),
        airs = listOf(PlayAir.BUBBLES, PlayAir.BUBBLES, PlayAir.FIREFLIES, PlayAir.GOLD),
        guests = listOf(
            PlayGuest(
                "An anglerfish", "Lights on, please", listOf(110.0, 98.0), y = 770.0, x0 = 1280.0, x1 = 1580.0, height = 60.0, seconds = 16.0,
                fades = true, scenes = setOf(2),
            ),
            PlayGuest(
                "A hermit crab", "New house, nice view", listOf(600.0, 760.0), y = 880.0, x0 = 20.0, x1 = 290.0, height = 46.0, seconds = 18.0,
                bob = 3.0, beat = 8.0, walks = true, fades = true,
            ),
            PlayGuest(
                "A seahorse", "Make way for the court!", listOf(784.0, 988.0), y = 700.0, x0 = 290.0, x1 = 20.0, height = 50.0, seconds = 14.0,
                bob = 12.0, fades = true,
            ),
        ),
        script = { CoralPlay(this) },
    )
}

/** Frost Palace: a mirror that makes snowflakes, icicles to play on, a sledge and northern lights to draw. */
internal object FrostPalaceTheme : PlayTheme(
    HolidaySubject.STORIES, HolidayPack.FROST_PALACE, "Frost Palace", "frost", "Ice palace, sledge, northern lights", premium = true,
    keywords = listOf("frost", "ice", "snow", "palace", "snowflake", "sledge", "hare", "winter", "stories", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF07121a, 0xFF0d1b25, 0xFF152530, 0xFF2a404f, 0xFFe9f1f7, 0xFFb4c7d6, 0xFF8197a7,
        0xFF9fd8ff, 0xFF031826, 0xFFc8a8ff, 0xFF030e16, 0xFF040d15, 0xFF172733,
    ),
    light = PlaySkin(
        0xFFf2f9fc, 0xFFffffff, 0xFFe5f1f7, 0xFFbed5e1, 0xFF0b212b, 0xFF375463, 0xFF657d89,
        0xFF1f5f9e, 0xFFffffff, 0xFF6a3fb0, 0xFFd5ecf8, 0xFFd9ebf5, 0xFFc9e1ed,
    ),
) {
    override val corners = HolidayCorners(tabDp = 3f, toolbarDp = 3, tileDp = 3)
    override val tabOrnament = tabLines(1f to PlaySkin::ac, 2f to PlaySkin::two)
    override val icons = StoryIcons.FROST_PALACE

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 18f, heightDp = 2f, widthsDp = listOf(18f, 2f)) { listOf(ac, tx) }

    override fun show() = PlayShow(
        sceneNames = listOf("Polar night", "Heavy snow", "Pink dawn", "Ice ball"),
        airs = listOf(PlayAir.SNOW, PlayAir.SNOW, PlayAir.SNOW, PlayAir.GOLD),
        guests = listOf(
            PlayGuest(
                "Dancing penguins", "One-two-three, one-two-three", listOf(523.0, 659.0, 659.0, 784.0), height = 80.0, seconds = 17.0, bob = 1.0,
                beat = 8.0, scenes = setOf(3),
            ),
            PlayGuest(
                "A snowy owl", "Hoo is cold?", listOf(440.0, 350.0), y = 740.0, x0 = 1590.0, x1 = 1280.0, height = 40.0, seconds = 12.0,
                beat = 2.0, fades = true,
            ),
            PlayGuest("A polar bear", "Is it winter yet?", listOf(196.0, 220.0), way = GuestWay.PEEK, x = 1560.0, height = 80.0),
        ),
        script = { FrostPlay(this) },
    )
}

/** Lamp Bazaar: a lamp to rub for three wishes, a carpet that follows the pointer and tea poured from high up. */
internal object LampBazaarTheme : PlayTheme(
    HolidaySubject.STORIES, HolidayPack.LAMP_BAZAAR, "Lamp Bazaar", "lamps", "Flying carpet, tea and a camel", premium = true,
    keywords = listOf("lamp", "bazaar", "desert", "carpet", "tea", "fennec", "camel", "lanterns", "stories", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF140e18, 0xFF1d1623, 0xFF271f2e, 0xFF43384c, 0xFFf2eef6, 0xFFcabfd3, 0xFF9a8ea4,
        0xFFffc24d, 0xFF1c1023, 0xFF5fd8d0, 0xFF100914, 0xFF0f0a13, 0xFF2a2130,
    ),
    light = PlaySkin(
        0xFFfbf6f2, 0xFFffffff, 0xFFf6ede4, 0xFFe0cdbd, 0xFF291b0c, 0xFF604b37, 0xFF877564,
        0xFF8f4a06, 0xFFffffff, 0xFF0a6a78, 0xFFf6e4d4, 0xFFf4e5d8, 0xFFebd9c8,
    ),
) {
    override val corners = HolidayCorners(tabDp = 8f, toolbarDp = 999, tileDp = 16)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 2f to PlaySkin::two)
    override val icons = StoryIcons.LAMP_BAZAAR

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 13f, heightDp = 3f, widthsDp = listOf(7f, 3f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Night bazaar", "Desert dawn", "Sandstorm", "Festival of lights"),
        airs = listOf(PlayAir.FIREFLIES, null, PlayAir.SAND, PlayAir.EMBERS),
        guests = listOf(
            PlayGuest(
                "A jerboa with a parcel", "Spices! Fresh spices!", listOf(523.0, 494.0, 587.0), height = 46.0, seconds = 17.0, bob = 3.0,
                beat = 8.0, walks = true,
            ),
            PlayGuest(
                "A lamp on offer", "Limited edition!", listOf(660.0, 880.0), way = GuestWay.DROP, x = 212.0, y = 620.0, top = 500.0,
                height = 40.0, scenes = setOf(0, 3),
            ),
            PlayGuest(
                "A kite", "Whoosh", listOf(660.0, 880.0), y = 610.0, x0 = 20.0, x1 = 290.0, height = 60.0, seconds = 16.0, fades = true,
                scenes = setOf(1, 2),
            ),
            PlayGuest("A storyteller", "Story number 1002...", listOf(294.0, 330.0, 370.0, 440.0), way = GuestWay.PEEK, x = 74.0, height = 110.0),
        ),
        script = { LampsPlay(this) },
    )
}

/** Savanna Drums: three drums, an elephant's echo game and a sun that brings the hours along. */
internal object SavannaDrumsTheme : PlayTheme(
    HolidaySubject.STORIES, HolidayPack.SAVANNA_DRUMS, "Savanna Drums", "savanna", "Elephant, water hole and the sun", premium = true,
    keywords = listOf("savanna", "drums", "elephant", "hippo", "sun", "baobab", "giraffes", "echo", "stories", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF190e05, 0xFF23160b, 0xFF2e1f12, 0xFF4d3827, 0xFFf7eee8, 0xFFd4c0b0, 0xFFa58f7e,
        0xFFffb04a, 0xFF231103, 0xFF8fd06a, 0xFF150902, 0xFF130a03, 0xFF312115,
    ),
    light = PlaySkin(
        0xFFfaf7f1, 0xFFffffff, 0xFFf4eee3, 0xFFdccfba, 0xFF271c09, 0xFF5d4d33, 0xFF847761,
        0xFF9a4306, 0xFFffffff, 0xFF3f7018, 0xFFf3e6d2, 0xFFf1e6d6, 0xFFe8dbc5,
    ),
) {
    override val corners = HolidayCorners(tabDp = 14f, toolbarDp = 8, tileDp = 10)
    override val tabOrnament = tabLines(4f to PlaySkin::ac)
    override val icons = StoryIcons.SAVANNA_DRUMS

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 11f, heightDp = 3f, widthsDp = listOf(11f, 4f)) { listOf(ac, br) }

    override fun show() = PlayShow(
        sceneNames = listOf("First light", "Hot noon", "Red evening", "Starry plain"),
        airs = listOf(PlayAir.FEATHERS, PlayAir.DUST, PlayAir.EMBERS, PlayAir.STARS),
        guests = listOf(
            PlayGuest(
                "Three zebras", "Black? White? Yes.", listOf(300.0, 340.0, 300.0), height = 58.0, seconds = 26.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest("A tortoise", "I started yesterday", listOf(660.0, 880.0), height = 46.0, seconds = 64.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest(
                "A butterfly", "Flutter", listOf(660.0, 880.0), y = 720.0, x0 = 20.0, x1 = 290.0, height = 40.0, seconds = 13.0, bob = 14.0,
                fades = true, scenes = setOf(0, 1),
            ),
            PlayGuest("A kalimba player", "Plink plonk", listOf(659.0, 784.0, 880.0, 784.0), way = GuestWay.PEEK, x = 1560.0, height = 110.0),
        ),
        script = { SavannaPlay(this) },
    )
}
