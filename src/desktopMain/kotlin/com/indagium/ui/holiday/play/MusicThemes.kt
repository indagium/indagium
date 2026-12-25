// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The music page: each theme is its look, its four hours and its visitors; what happens in it is in the play it names.

/** Six strings: a guitar to strum, six chords, a songbook that plays by itself and a fox who listens. */
internal object SixStringsTheme : PlayTheme(
    HolidaySubject.MUSIC, HolidayPack.SIX_STRINGS, "Six strings", "guitar", "Chords, songbook and a fox", premium = false,
    keywords = listOf("guitar", "strings", "chords", "strum", "songbook", "fox", "birds", "music", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF1a0d05, 0xFF25150a, 0xFF301e11, 0xFF503726, 0xFFf8eee7, 0xFFd7bfaf, 0xFFa88e7d,
        0xFFf0a94c, 0xFF241104, 0xFFa9c46c, 0xFF160802, 0xFF150903, 0xFF332014,
    ),
    light = PlaySkin(
        0xFFfcf7f1, 0xFFffffff, 0xFFf7ede2, 0xFFe1cdb8, 0xFF2a1a07, 0xFF624b31, 0xFF89755f,
        0xFF9a4a10, 0xFFffffff, 0xFF55702a, 0xFFf7e5d0, 0xFFf4e5d4, 0xFFecd9c3,
    ),
) {
    override val corners = HolidayCorners(tabDp = 14f, toolbarDp = 9, tileDp = 12)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 1f to PlaySkin::two)
    override val icons = StoryIcons.SIX_STRINGS

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 20f, heightDp = 2f, widthsDp = listOf(20f, 2f)) { listOf(ac, br) }

    override fun show() = PlayShow(
        sceneNames = listOf("Morning cafe", "Beach day", "Campfire", "Small stage"),
        airs = listOf(PlayAir.DUST, PlayAir.BUBBLES, PlayAir.EMBERS, PlayAir.GOLD),
        guests = listOf(
            PlayGuest(
                "A butterfly", "One more verse!", listOf(660.0, 880.0), y = 850.0, x0 = 1280.0, x1 = 1590.0, height = 40.0, seconds = 13.0,
                bob = 14.0, fades = true, scenes = setOf(0, 1),
            ),
            PlayGuest("A hedgehog", "Any requests?", listOf(392.0, 494.0, 587.0), height = 46.0, seconds = 34.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest("A tambourine bear", "Ching-ching!", listOf(2600.0, 2800.0, 2600.0), way = GuestWay.PEEK, x = 50.0, height = 110.0),
        ),
        script = { GuitarPlay(this) },
    )
}

/** Piano and the cat: a keyboard that writes on the staff in the tab bar, a cat who walks over it and a metronome. */
internal object PianoCatTheme : PlayTheme(
    HolidaySubject.MUSIC, HolidayPack.PIANO_CAT, "Piano and the cat", "piano", "Metronome and old tunes", premium = true,
    keywords = listOf("piano", "keys", "cat", "metronome", "classical", "candle", "staff", "music", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF160e0e, 0xFF201717, 0xFF2a2020, 0xFF473939, 0xFFf4eeee, 0xFFcec0c0, 0xFF9f908f,
        0xFFe8c98a, 0xFF250e0e, 0xFFd86a5c, 0xFF120a0a, 0xFF110a0a, 0xFF2d2222,
    ),
    light = PlaySkin(
        0xFFfaf6f6, 0xFFffffff, 0xFFf4ecec, 0xFFdccdcc, 0xFF261b1b, 0xFF5c4b4b, 0xFF837574,
        0xFF6b4a12, 0xFFffffff, 0xFFa8322a, 0xFFf2e4e4, 0xFFf0e5e4, 0xFFe7d8d8,
    ),
) {
    override val corners = HolidayCorners(tabDp = 2f, toolbarDp = 3, tileDp = 3)
    override val tabOrnament = tabLines(1f to PlaySkin::ac, 3f to PlaySkin::two)
    override val icons = StoryIcons.PIANO_CAT

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 14f, heightDp = 3f, widthsDp = listOf(10f, 6f)) { listOf(tx, br) }

    override fun show() = PlayShow(
        sceneNames = listOf("Candlelight", "Rainy window", "Morning lesson", "Gala"),
        airs = listOf(PlayAir.DUST, PlayAir.RAIN, PlayAir.DUST, PlayAir.GOLD),
        sceneBoxes = mapOf(1 to listOf(PlayAirBox(12.0, 488.0, 300.0, 600.0))),
        guests = listOf(
            PlayGuest(
                "A mouse in the audience", "Encore!", listOf(1046.0, 1318.0), height = 46.0, seconds = 16.0, bob = 3.0, beat = 8.0, walks = true,
            ),
            PlayGuest("The piano teacher", "Curve your fingers", listOf(523.0, 587.0, 659.0), way = GuestWay.PEEK, x = 1540.0, height = 110.0),
        ),
        script = { PianoPlay(this) },
    )
}

/** Orchestra pit: six players to bring in one by one and a baton they follow. */
internal object OrchestraPitTheme : PlayTheme(
    HolidaySubject.MUSIC, HolidayPack.ORCHESTRA_PIT, "Orchestra pit", "orchestra", "Flute, trumpet, harp, timpani", premium = true,
    keywords = listOf("orchestra", "classical", "baton", "conductor", "violin", "cello", "harp", "trumpet", "music", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF1b0b0c, 0xFF261315, 0xFF321b1d, 0xFF523335, 0xFFf9eded, 0xFFdabbbd, 0xFFab8a8c,
        0xFFf0c060, 0xFF250e10, 0xFFe0606a, 0xFF170708, 0xFF160809, 0xFF351e20,
    ),
    light = PlaySkin(
        0xFFfdf5f4, 0xFFffffff, 0xFFfaeae7, 0xFFe8c9c3, 0xFF2e1613, 0xFF69453f, 0xFF8f706b,
        0xFF8a1f30, 0xFFffffff, 0xFF8a6210, 0xFFfee0db, 0xFFfae1dd, 0xFFf3d4ce,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 6, tileDp = 6)
    override val tabOrnament = tabLines(3f to PlaySkin::ac, 1f to PlaySkin::two)
    override val icons = StoryIcons.ORCHESTRA_PIT

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 11f, heightDp = 2f, widthsDp = listOf(11f, 5f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Rehearsal", "Opening night", "Open air", "Winter concert"),
        airs = listOf(PlayAir.DUST, PlayAir.GOLD, PlayAir.FIREFLIES, PlayAir.SNOW),
        guests = listOf(
            PlayGuest("An opera critic", "Bravo! Bravissimo!", listOf(523.0, 659.0, 784.0, 1046.0), way = GuestWay.PEEK, x = 60.0, height = 110.0),
            PlayGuest("A mouse with a triangle", "Ting!", listOf(2800.0), height = 46.0, seconds = 18.0, bob = 3.0, beat = 8.0, walks = true),
        ),
        script = { OrchestraPlay(this) },
    )
}

/** Jazz cellar: a quartet that swings, a neon sign and a golden horn for a solo that is always in key. */
internal object JazzCellarTheme : PlayTheme(
    HolidaySubject.MUSIC, HolidayPack.JAZZ_CELLAR, "Jazz cellar", "jazz", "Drums, piano, golden horn", premium = true,
    keywords = listOf("jazz", "cellar", "saxophone", "bass", "drums", "piano", "neon", "swing", "music", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF09111b, 0xFF111a26, 0xFF192431, 0xFF2f3e51, 0xFFebf1f8, 0xFFb8c5d8, 0xFF8695a9,
        0xFFffb84d, 0xFF091628, 0xFFff6f91, 0xFF050d17, 0xFF060d15, 0xFF1b2634,
    ),
    light = PlaySkin(
        0xFFfcf6f2, 0xFFffffff, 0xFFf7ece5, 0xFFe1cdbd, 0xFF2a1a0d, 0xFF614a38, 0xFF887565,
        0xFF8a4a08, 0xFFffffff, 0xFFa02a50, 0xFFf7e4d5, 0xFFf4e5d8, 0xFFecd8c9,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 999, tileDp = 8)
    override val tabOrnament = tabLines(2f to PlaySkin::two, 2f to PlaySkin::ac)
    override val icons = StoryIcons.JAZZ_CELLAR

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 8f, heightDp = 3f, widthsDp = listOf(12f, 4f)) { listOf(two, ac) }

    override fun show() = PlayShow(
        sceneNames = listOf("First set", "Rooftop set", "Rainy street", "Last call"),
        airs = listOf(PlayAir.DUST, PlayAir.STARS, PlayAir.RAIN, PlayAir.MIST),
        sceneBoxes = mapOf(2 to listOf(PlayAirBox(13.0, 604.0, 299.0, 756.0), PlayAirBox(1272.0, 634.0, 1536.0, 776.0))),
        guests = listOf(
            PlayGuest("A black cat", "Cool, cat", listOf(466.0, 554.0, 698.0), height = 46.0, seconds = 24.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest("A singer", "Dooby-doo-wah", listOf(523.0, 622.0, 784.0, 698.0), way = GuestWay.PEEK, x = 152.0, height = 110.0),
        ),
        script = { JazzPlay(this) },
    )
}

/** Porch blues: a hound with twelve slow bars, a frog on the beat, a bottleneck and a harmonica. */
internal object PorchBluesTheme : PlayTheme(
    HolidaySubject.MUSIC, HolidayPack.PORCH_BLUES, "Porch blues", "blues", "Slide, harmonica and radio", premium = true,
    keywords = listOf("blues", "porch", "hound", "frog", "harmonica", "slide", "guitar", "train", "music", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF05121a, 0xFF0b1c25, 0xFF122530, 0xFF27414f, 0xFFe8f2f8, 0xFFb1c8d6, 0xFF7f98a7,
        0xFF7fb0ff, 0xFF011925, 0xFFffab6b, 0xFF020e16, 0xFF030e15, 0xFF152833,
    ),
    light = PlaySkin(
        0xFFf2f8fc, 0xFFffffff, 0xFFe5f1f8, 0xFFbdd5e4, 0xFF0b212d, 0xFF375465, 0xFF657d8b,
        0xFF23539a, 0xFFffffff, 0xFFa8480e, 0xFFd5ecfa, 0xFFd9ebf7, 0xFFc9e0ef,
    ),
) {
    override val corners = HolidayCorners(tabDp = 5f, toolbarDp = 6, tileDp = 6)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 2f to PlaySkin::p2)
    override val icons = StoryIcons.PORCH_BLUES

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 24f, heightDp = 3f, widthsDp = listOf(24f, 3f)) { listOf(br, ac) }

    override fun show() = PlayShow(
        sceneNames = listOf("Slow afternoon", "Storm rolling in", "Crossroads night", "Sunday morning"),
        airs = listOf(PlayAir.DUST, PlayAir.RAIN, PlayAir.FIREFLIES, PlayAir.PETALS),
        guests = listOf(
            PlayGuest(
                "A slow turtle", "Late freight tonight", listOf(660.0, 880.0), height = 46.0, seconds = 60.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A row of ducks", "Quack in E", listOf(330.0, 392.0, 440.0), wave = PlayWave.SAW, height = 46.0, seconds = 38.0, bob = 3.0,
                beat = 8.0, walks = true, scenes = setOf(0, 3),
            ),
            PlayGuest(
                "A red bird", "Sing it, hound", listOf(660.0, 880.0), y = 640.0, x0 = 40.0, x1 = 280.0, height = 40.0, beat = 8.0, fades = true,
                scenes = setOf(0, 3),
            ),
            PlayGuest(
                "An owl", "Choo and chug", listOf(660.0, 880.0), y = 640.0, x0 = 40.0, x1 = 280.0, height = 40.0, seconds = 10.0, beat = 2.0,
                fades = true, scenes = setOf(2),
            ),
        ),
        script = { BluesPlay(this) },
    )
}

/** Rock stage: a drum kit with an octopus behind it, a guitar, an amplifier that goes to ten and a crowd. */
internal object RockStageTheme : PlayTheme(
    HolidaySubject.MUSIC, HolidayPack.ROCK_STAGE, "Rock stage", "rock", "Amplifier, flames and a hedgehog", premium = true,
    keywords = listOf("rock", "stage", "drums", "guitar", "amplifier", "crowd", "flames", "octopus", "music", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF160d13, 0xFF21151d, 0xFF2b1e27, 0xFF493742, 0xFFf5eef2, 0xFFd0bec9, 0xFFa08d99,
        0xFFff4d5e, 0xFF220e1c, 0xFFffd23f, 0xFF12090f, 0xFF11090f, 0xFF2e2029,
    ),
    light = PlaySkin(
        0xFFfbf6f8, 0xFFffffff, 0xFFf6ebf0, 0xFFdfcbd3, 0xFF281920, 0xFF5f4852, 0xFF86727b,
        0xFFb3122a, 0xFFffffff, 0xFF7a5a00, 0xFFf5e2ea, 0xFFf3e3ea, 0xFFead6df,
    ),
) {
    override val corners = HolidayCorners(tabDp = 8f, toolbarDp = 2, tileDp = 2)
    override val tabOrnament = tabLines(4f to PlaySkin::ac)
    override val icons = StoryIcons.ROCK_STAGE

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 6f, heightDp = 4f, widthsDp = listOf(6f, 6f)) { listOf(ac, two) }

    override fun show() = PlayShow(
        sceneNames = listOf("Soundcheck", "Main set", "Rain at the festival", "Encore"),
        airs = listOf(PlayAir.DUST, PlayAir.EMBERS, PlayAir.RAIN, PlayAir.CONFETTI),
        guests = listOf(
            PlayGuest(
                "A fan with a sign", "WOOO!", listOf(500.0, 620.0, 740.0), way = GuestWay.PEEK, wave = PlayWave.SAW, x = 1420.0, height = 130.0,
            ),
            PlayGuest(
                "A rolling snail", "Roll... rock and", listOf(660.0, 880.0), height = 46.0, seconds = 60.0, bob = 3.0, beat = 8.0, walks = true,
            ),
            PlayGuest(
                "A roadie", "Coming through!", listOf(300.0, 300.0), height = 80.0, seconds = 26.0, bob = 3.0, beat = 8.0, walks = true,
                scenes = setOf(0, 1),
            ),
        ),
        script = { RockPlay(this) },
    )
}
