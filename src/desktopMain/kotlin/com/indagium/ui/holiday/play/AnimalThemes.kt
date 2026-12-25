// The palettes and the visitors' ways are the design canvas' own, not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import com.indagium.model.HolidayPack
import com.indagium.ui.holiday.HolidayCorners
import com.indagium.ui.holiday.HolidaySubject

// The animals page: each theme is its look, its four hours and its visitors; what the animals do is in the play it names.

/** Alley cats: a yard by night, rain and washing day, with three cats to pet, carry and send after a dot of light. */
internal object AlleyCatsTheme : PlayTheme(
    HolidaySubject.ANIMALS, HolidayPack.ALLEY_CATS, "Alley cats", "cats", "Cat on the balcony", premium = false,
    keywords = listOf("cats", "cat", "kitten", "alley", "yarn", "moon", "laser", "animals", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF100e1c, 0xFF191727, 0xFF222033, 0xFF3d3953, 0xFFf0eff9, 0xFFc3c1da, 0xFF9390ab,
        0xFFffb454, 0xFF161227, 0xFF9b8cff, 0xFF0c0a18, 0xFF0c0a16, 0xFF252236,
    ),
    light = PlaySkin(
        0xFFfcf7f1, 0xFFffffff, 0xFFf7ede2, 0xFFe1cdb8, 0xFF2a1a07, 0xFF624b31, 0xFF89755f,
        0xFFa4520c, 0xFFffffff, 0xFF5b46c9, 0xFFf7e5d0, 0xFFf4e5d4, 0xFFecd9c3,
    ),
) {
    override val corners = HolidayCorners(tabDp = 16f, toolbarDp = 8, tileDp = 9)
    override val tabOrnament = tabLines(3f to PlaySkin::ac)
    override val icons = StoryIcons.ALLEY_CATS

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 5f, heightDp = 2f, widthsDp = listOf(5f, 9f)) { listOf(ac, p) }

    override fun show() = PlayShow(
        sceneNames = listOf("Midnight", "Drizzle", "Golden dawn", "Laundry day"),
        airs = listOf(PlayAir.STARS, PlayAir.RAIN, PlayAir.FEATHERS, PlayAir.PETALS),
        guests = listOf(
            PlayGuest(
                "A brave mouse", "You did not see me", listOf(1400.0, 1700.0), height = 46.0, seconds = 15.0, bob = 3.0, beat = 8.0,
                walks = true,
            ),
            PlayGuest(
                "A trumpet cat", "Me-ow-ow!", listOf(466.0, 587.0, 698.0, 932.0), way = GuestWay.PEEK, wave = PlayWave.SAW, x = 212.0,
                height = 110.0, scenes = setOf(0),
            ),
            PlayGuest(
                "A bat", "Eek!", listOf(660.0, 880.0), y = 700.0, x0 = 1270.0, x1 = 1590.0, height = 40.0, bob = 10.0, beat = 9.0, fades = true,
                scenes = setOf(0),
            ),
            PlayGuest(
                "A small bird", "Tweet, missed me!", listOf(1800.0, 2200.0, 2000.0), y = 700.0, x0 = 1590.0, x1 = 1270.0, height = 40.0,
                seconds = 10.0, beat = 8.0, fades = true, scenes = setOf(2, 3),
            ),
        ),
        script = { CatsPlay(this) },
    )
}

/** Dog park: a lawn with a tree and a kennel, and three dogs who race for the ball you throw. */
internal object DogParkTheme : PlayTheme(
    HolidaySubject.ANIMALS, HolidayPack.DOG_PARK, "Dog park", "dogs", "Kennel and hydrant", premium = true,
    keywords = listOf("dogs", "dog", "puppy", "corgi", "park", "ball", "fetch", "squirrel", "animals", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF0a1309, 0xFF121d10, 0xFF1a2718, 0xFF32422e, 0xFFecf2ea, 0xFFbac9b6, 0xFF889a85,
        0xFF9bdc6e, 0xFF0c1a08, 0xFFffb86b, 0xFF060f05, 0xFF070f06, 0xFF1d291a,
    ),
    light = PlaySkin(
        0xFFf7f8f2, 0xFFffffff, 0xFFedf0e4, 0xFFced5bd, 0xFF1c210c, 0xFF4c5437, 0xFF767c65,
        0xFF3d7a1c, 0xFFffffff, 0xFFb85c14, 0xFFe5ebd5, 0xFFe5ebd8, 0xFFd9e0c8,
    ),
) {
    override val corners = HolidayCorners(tabDp = 14f, toolbarDp = 10, tileDp = 14)
    override val tabOrnament = tabLines(4f to PlaySkin::ac)
    override val icons = StoryIcons.DOG_PARK

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 14f, heightDp = 3f, widthsDp = listOf(14f, 6f)) { listOf(two, p) }

    override fun show() = PlayShow(
        sceneNames = listOf("Morning walk", "Sprinkler noon", "Leaf pile", "Camp-out"),
        airs = listOf(PlayAir.PETALS, PlayAir.BUBBLES, PlayAir.LEAVES, PlayAir.FIREFLIES),
        guests = listOf(
            PlayGuest("A hedgehog", "Careful, prickly", listOf(660.0, 880.0), height = 46.0, seconds = 34.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest(
                "A butterfly", "Catch me!", listOf(660.0, 880.0), y = 770.0, x0 = 10.0, x1 = 300.0, height = 40.0, seconds = 13.0, bob = 16.0,
                fades = true, scenes = setOf(0, 1, 2),
            ),
            PlayGuest(
                "A row of ducks", "Quack parade", listOf(420.0, 380.0, 420.0), wave = PlayWave.SAW, height = 46.0, seconds = 36.0, bob = 3.0,
                beat = 8.0, walks = true, scenes = setOf(0, 1),
            ),
            PlayGuest(
                "A storyteller at the tent", "Ghost story time", listOf(220.0, 208.0, 196.0), way = GuestWay.PEEK, x = 1430.0, height = 110.0,
                scenes = setOf(3),
            ),
        ),
        script = { DogsPlay(this) },
    )
}

/** Night raccoons: a back street where two raccoons steal cookies, wash them, and freeze in the light of a torch. */
internal object NightRaccoonsTheme : PlayTheme(
    HolidaySubject.ANIMALS, HolidayPack.NIGHT_RACCOONS, "Night raccoons", "raccoons", "Bins with somebody inside", premium = true,
    keywords = listOf("raccoons", "raccoon", "night", "cookies", "torch", "bins", "alley", "animals", "play", "game", "interactive"),
    dark = PlaySkin(
        0xFF051319, 0xFF0a1c24, 0xFF11262f, 0xFF26414e, 0xFFe8f2f7, 0xFFb0c8d5, 0xFF7e98a6,
        0xFF7fd0c0, 0xFF001925, 0xFFffc857, 0xFF010e15, 0xFF030e14, 0xFF132832,
    ),
    light = PlaySkin(
        0xFFf2f9f9, 0xFFffffff, 0xFFe3f2f3, 0xFFb9d8d9, 0xFF042325, 0xFF30575a, 0xFF608081,
        0xFF17695c, 0xFFffffff, 0xFFa06a00, 0xFFd1eff0, 0xFFd5edee, 0xFFc5e3e5,
    ),
) {
    override val corners = HolidayCorners(tabDp = 6f, toolbarDp = 6, tileDp = 10)
    override val tabOrnament = tabLines(2f to PlaySkin::two, 2f to PlaySkin::ac)
    override val icons = StoryIcons.NIGHT_RACCOONS

    override fun tileDividerBlocks(dark: Boolean) = stripes(dark, blockDp = 10f, heightDp = 3f) { listOf(two, p2) }

    override fun show() = PlayShow(
        sceneNames = listOf("Quiet night", "Rainy night", "Night market", "First light"),
        airs = listOf(PlayAir.STARS, PlayAir.RAIN, PlayAir.FIREFLIES, PlayAir.MIST),
        guests = listOf(
            PlayGuest("A hungry mouse", "Leave me one!", listOf(660.0, 880.0), height = 46.0, seconds = 14.0, bob = 3.0, beat = 8.0, walks = true),
            PlayGuest(
                "An owl", "Hoo took it?", listOf(392.0, 330.0, 392.0), y = 610.0, x0 = 10.0, x1 = 300.0, height = 40.0, seconds = 10.0,
                beat = 2.0, fades = true, scenes = setOf(0, 1, 2),
            ),
            PlayGuest(
                "The bin collector", "Who opened these?!", listOf(220.0, 196.0), way = GuestWay.PEEK, x = 1400.0, height = 110.0,
                scenes = setOf(3),
            ),
        ),
        script = { RaccoonsPlay(this) },
    )
}
