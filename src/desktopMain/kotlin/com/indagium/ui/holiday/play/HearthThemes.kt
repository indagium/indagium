// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The hearth page: each theme is its look, its four hours and its visitors; what happens in it is in the play it names.

/** Fireside: a fire to feed, a marshmallow to turn golden, a frosty window to wipe and an old dog. */
internal object FiresideTheme : PlayTheme(
    HolidaySubject.HEARTH, HolidayPack.FIRESIDE, "Fireside", "fireside", "Frosty window and gramophone", premium = false,
    keywords = listOf("fireside", "fireplace", "fire", "cosy", "marshmallow", "dog", "winter", "gramophone", "hearth", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF1b0c06, 0xFF26150d, 0xFF311d14, 0xFF513629, 0xFFf9ede9, 0xFFd9beb2, 0xFFaa8d80,
        0xFFff9d4f, 0xFF250f06, 0xFFe5685f, 0xFF170803, 0xFF150804, 0xFF342016,
    ),
    light = PlaySkin(
        0xFFfcf6f2, 0xFFffffff, 0xFFf8ece3, 0xFFe3ccba, 0xFF2c1909, 0xFF644933, 0xFF8b7461,
        0xFFa8420e, 0xFFffffff, 0xFF8a2f3a, 0xFFfae3d2, 0xFFf7e4d6, 0xFFefd7c5,
    ),
) {
    override val corners = HolidayCorners(tabDp = 10f, toolbarDp = 8, tileDp = 10)
    override val tabOrnament = tabLines(2f to PlaySkin::ac, 1f to PlaySkin::two)
    override val icons = StoryIcons.FIRESIDE

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 16f, heightDp = 3f, widthsDp = listOf(16f, 5f)) { listOf(br, ac) }

    override fun show() = PlayShow(
        sceneNames = listOf("Snowy evening", "Blizzard", "Autumn rain", "Morning thaw"),
        airs = listOf(PlayAir.DUST, PlayAir.DUST, PlayAir.DUST, PlayAir.DUST),
        airBoxes = listOf(PlayAirBox(7.0, 540.0, 305.0, 894.0), PlayAirBox(1290.0, 646.0, 1572.0, 800.0)),
        guests = listOf(
            PlayGuest("A knitting cat", "Knit one, purl two", listOf(392.0, 440.0, 494.0), way = GuestWay.PEEK, x = 1420.0, height = 110.0),
            PlayGuest(
                "A mouse with cheese", "Midnight snack", listOf(660.0, 880.0), height = 46.0, seconds = 15.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
        ),
        script = { FiresidePlay(this) },
    )
}

/** Pirate cove: a cannon and a galleon to sink, a wheel that tilts the sea, a chest, a parrot and tentacles. */
internal object PirateCoveTheme : PlayTheme(
    HolidaySubject.HEARTH, HolidayPack.PIRATE_COVE, "Pirate cove", "pirates", "Galleon and parrot", premium = true,
    keywords = listOf("pirates", "pirate", "ship", "sea", "cannon", "parrot", "treasure", "kraken", "hearth", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF021318, 0xFF061d22, 0xFF0c272d, 0xFF20434b, 0xFFe7f3f6, 0xFFadcad2, 0xFF7a9aa2,
        0xFFf0bd4c, 0xFF001a21, 0xFF58c4d8, 0xFF000f14, 0xFF010f13, 0xFF0f2930,
    ),
    light = PlaySkin(
        0xFFfbf7f1, 0xFFffffff, 0xFFf5ede2, 0xFFdfceb9, 0xFF291b08, 0xFF5f4c32, 0xFF867660,
        0xFFa03a18, 0xFFffffff, 0xFF0d6f82, 0xFFf5e5d1, 0xFFf3e6d5, 0xFFeadac4,
    ),
) {
    override val corners = HolidayCorners(tabDp = 4f, toolbarDp = 5, tileDp = 5)
    override val tabOrnament = tabLines(3f to PlaySkin::ac)
    override val icons = StoryIcons.PIRATE_COVE

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 9f, heightDp = 3f, widthsDp = listOf(9f, 9f)) { listOf(ac, p2) }

    override fun show() = PlayShow(
        sceneNames = listOf("Fair wind", "Thunderstorm", "Sunset bay", "Ghost tide"),
        airs = listOf(null, PlayAir.RAIN, PlayAir.FEATHERS, PlayAir.MIST),
        guests = listOf(
            PlayGuest(
                "A crab", "Snip snip, matey", listOf(900.0, 900.0), y = 890.0, x0 = 10.0, x1 = 250.0, height = 46.0, seconds = 14.0, bob = 3.0,
                beat = 8.0, walks = true, fades = true,
            ),
            PlayGuest(
                "A dolphin", "Eee-ee!", listOf(1800.0, 2400.0, 2000.0), y = 868.0, x0 = 1580.0, x1 = 1290.0, height = 40.0, seconds = 5.0,
                bob = 40.0, beat = 4.0, fades = true,
            ),
            PlayGuest("A lookout", "Bugs, ahoy!", listOf(330.0, 392.0, 494.0), way = GuestWay.PEEK, x = 1330.0, height = 110.0),
        ),
        script = { PiratePlay(this) },
    )
}
