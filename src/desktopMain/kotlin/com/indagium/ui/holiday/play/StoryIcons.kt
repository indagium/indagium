// Vector art: the coordinates are the picture.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.play

import androidx.compose.ui.graphics.Color
import com.indagium.ui.holiday.HolidayIcon
import com.indagium.ui.holiday.HolidayIconSet
import com.indagium.ui.holiday.IconPart
import com.indagium.ui.holiday.IconSpec
import com.indagium.ui.holiday.NONE
import com.indagium.ui.holiday.ToolbarIconId
import com.indagium.ui.holiday.circlePath
import com.indagium.ui.holiday.ellipsePath
import com.indagium.ui.holiday.holidayIconMap
import com.indagium.ui.holiday.part
import com.indagium.ui.holiday.roundRectPath

private const val WHITE = 0xFFf6f8f4L
private const val INK = 0xFF22262eL
private const val YELLOW = 0xFFffd54aL
private const val RED = 0xFFe5484dL
private const val STEEL = 0xFF9fb2c4L
private const val WOOD = 0xFFb9783fL
private const val CREAM = 0xFFffe9c9L

/** One picture and what it reminds of. */
internal class StorySign(val mnemonic: String, vararg val parts: IconPart)

/**
 * The toolbar pictures of an interactive theme that is no sport. Its own are what a [start] is, what [filters], its [hero], its [place] and the thing
 * that stands for the [settings]; the book, the screen, the two pages, the glass and the box come in its colours [one] and [other].
 */
internal class StoryIcons private constructor(
    private val start: StorySign,
    private val filters: StorySign,
    private val hero: StorySign,
    private val place: StorySign,
    private val settings: StorySign,
    private val one: Long,
    private val other: Long,
) : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::spec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")

    private fun spec(id: ToolbarIconId): IconSpec = when (id) {
        ToolbarIconId.NEW -> icon("New tab", start)
        ToolbarIconId.FILTERS -> icon("Filters", filters)
        ToolbarIconId.NOTES -> icon(
            "Notes",
            StorySign(
                "the story so far",
                part("M6 7Q11 4.6 16 7.4Q21 4.6 26 7V25Q21 22.6 16 25.4Q11 22.6 6 25Z", fill = one),
                part("M16 7.4V25.4"),
                part("M8.6 11.6Q11 10.6 13.4 11.6M8.6 15.4Q11 14.4 13.4 15.4M18.6 11.6Q21 10.6 23.4 11.6M18.6 15.4Q21 14.4 23.4 15.4", stroke = WHITE),
            ),
        )
        ToolbarIconId.AI -> icon("AI", hero)
        ToolbarIconId.VIDEO -> icon(
            "Video",
            StorySign(
                "the picture show",
                part(roundRectPath(4f, 7f, 24f, 17f, 3f), fill = other),
                part("M13.2 11.4L20.8 15.5L13.2 19.6Z", fill = WHITE, stroke = NONE),
                part("M10 4L16 7L22 4M10 27H22"),
            ),
        )
        ToolbarIconId.COMPARE -> icon(
            "Compare",
            StorySign(
                "two of a kind",
                part(roundRectPath(4.4f, 6f, 10.4f, 20f, 2f), fill = one),
                part(roundRectPath(17.2f, 6f, 10.4f, 20f, 2f), fill = other),
                part("M7 11H12M7 15H12M7 19H10M20 11H25M20 15H25M20 19H23", stroke = WHITE),
            ),
        )
        ToolbarIconId.CASES -> icon(
            "Cases",
            StorySign(
                "a closer look",
                part("M20 20L27.4 27.4", stroke = WOOD, width = 3.4f),
                part(circlePath(13.4f, 13.4f, 8.6f), fill = other),
                part("M8.4 13A5.4 5.4 0 0 1 12.8 8.2", stroke = WHITE, width = 1.8f),
            ),
        )
        ToolbarIconId.OPEN -> icon(
            "Open",
            StorySign(
                "a box of finds",
                part("M5 13L9 7H23L27 13", fill = other),
                part(roundRectPath(4.6f, 13f, 22.8f, 13f, 2f), fill = one),
                part("M13 13V18H19V13", fill = YELLOW),
            ),
        )
        ToolbarIconId.LAYOUT -> icon("Layout", place)
        ToolbarIconId.SETTINGS -> icon("Settings", settings)
    }

    private fun icon(name: String, sign: StorySign) = IconSpec(name, sign.mnemonic, 1.4f, sign.parts.toList())

    companion object {
        private fun eyes(x1: Float, x2: Float, y: Float, r: Float = 1.4f) = part(circlePath(x1, y, r) + circlePath(x2, y, r), fill = INK, stroke = NONE)

        private fun dot(x: Float, y: Float, r: Float, fill: Long) = part(circlePath(x, y, r), fill = fill)

        val ALLEY_CATS = StoryIcons(
            start = StorySign(
                "a ball of yarn", dot(16f, 16f, 10.4f, 0xFFff7a5cL),
                part("M7 12Q16 6 25 13M6 17Q15 12 26 18M9 23Q17 15 24 9M12 25.6Q21 20 25.6 14M25 22Q29 25 27 28"),
            ),
            filters = StorySign(
                "only what fits through the fence", part("M5 27V10L8 6L11 10V27ZM13 27V10L16 6L19 10V27ZM21 27V10L24 6L27 10V27Z", fill = WOOD),
                part("M3 14H29M3 22H29"),
            ),
            hero = StorySign(
                "the cat who knows",
                part("M6 15L7 4.6L13 9H19L25 4.6L26 15Q26 26.6 16 26.6T6 15Z", fill = 0xFFd98b45L),
                eyes(12f, 20f, 16f, 1.6f),
                part("M14.8 19.4H17.2L16 21ZM16 21Q14.6 23.4 12.6 22.4M16 21Q17.4 23.4 19.4 22.4M10 19.6L4.6 18.6M10 21.4L5 22.6" +
                    "M22 19.6L27.4 18.6M22 21.4L27 22.6"),
            ),
            place = StorySign(
                "roofs of the yard", part("M3 27V15L9.6 9L16 15V27Z", fill = 0xFF5b46c9L), part("M16 27V12L22.6 6L29 12V27Z", fill = 0xFF8a7ae0L),
                part("M8 18H11V22H8ZM21 15H24V19H21Z", fill = YELLOW),
            ),
            settings = StorySign(
                "the pointer of light", part("M4 24L18 10L22 14L8 28Z", fill = STEEL), dot(25.4f, 6.6f, 2.6f, RED),
                part("M21 11L23.4 8.6M28.6 10.6L30 12M20.6 4L19.4 2.8", stroke = RED),
            ),
            one = 0xFFb06a24L, other = 0xFF5b46c9L,
        )

        val DOG_PARK = StoryIcons(
            start = StorySign(
                "a ball to throw", dot(18f, 14f, 9f, 0xFFb9e05aL), part("M10.6 9Q17 13 13 21.4M25.4 19Q19 15 23 6.6", stroke = WHITE),
                part("M4 28Q6 23 9.6 21M3 22Q4.6 19 7 17.6"),
            ),
            filters = StorySign(
                "only what the nose finds", part("M5 12Q5 6 16 6T27 12Q27 20 19 21.6Q18 27 16 27T13 21.6Q5 20 5 12Z", fill = INK),
                part("M9 13Q10 10 13 11M23 13Q22 10 19 11", stroke = STEEL),
            ),
            hero = StorySign(
                "the good dog",
                part("M8 8Q3 9 4 18Q7 20 9.4 15M24 8Q29 9 28 18Q25 20 22.6 15", fill = 0xFF8a5a34L),
                part(ellipsePath(16f, 16f, 9f, 10f), fill = 0xFFe8a45aL),
                part(ellipsePath(16f, 20.4f, 5f, 4.4f), fill = CREAM, stroke = NONE),
                eyes(12.4f, 19.6f, 14f), part("M14 18H18L16 20.4Z", fill = INK), part("M14.6 22.6H17.4V26Q16 27.4 14.6 26Z", fill = 0xFFff8fa3L),
            ),
            place = StorySign(
                "the kennel", part("M6 14V27H26V14", fill = WOOD), part("M3 15L16 4.6L29 15Z", fill = RED),
                part("M12 27V21A4 4 0 0 1 20 21V27Z", fill = INK),
            ),
            settings = StorySign(
                "the treat jar", part(roundRectPath(8f, 10f, 16f, 18f, 4f), fill = 0xFFbfe3f2L),
                part(roundRectPath(9f, 5f, 14f, 5f, 1.6f), fill = RED), dot(13f, 23.4f, 2.6f, 0xFFd9a35aL), dot(19f, 23f, 2.6f, 0xFFd9a35aL),
                dot(16f, 18.6f, 2.6f, 0xFFd9a35aL),
            ),
            one = 0xFF3f8f4aL, other = 0xFFd9822bL,
        )

        val NIGHT_RACCOONS = StoryIcons(
            start = StorySign(
                "a fresh cookie", dot(16f, 16f, 10.6f, 0xFFd9a35aL),
                part(
                    circlePath(12f, 12f, 1.7f) + circlePath(20f, 13f, 1.9f) + circlePath(14f, 20f, 1.9f) + circlePath(20.6f, 20.6f, 1.4f),
                    fill = 0xFF5a3420L, stroke = NONE,
                ),
            ),
            filters = StorySign(
                "the beam of the torch", part("M12 13L28 4V28L12 19Z", fill = 0xFFffe9a8L), part("M3 12.6H10L13 10.6V21.4L10 19.4H3Z", fill = STEEL),
            ),
            hero = StorySign(
                "the thief in the mask",
                part("M6 12L7 5L13 8H19L25 5L26 12Q27 26 16 26.6Q5 26 6 12Z", fill = 0xFF98a4b0L),
                part("M6 15Q11 11.6 16 15.4Q21 11.6 26 15Q25 20.6 19.4 19.6L16 17.4L12.6 19.6Q7 20.6 6 15Z", fill = INK, stroke = NONE),
                part(circlePath(12f, 16.4f, 1.3f) + circlePath(20f, 16.4f, 1.3f), fill = WHITE, stroke = NONE),
                part(ellipsePath(16f, 22f, 1.8f, 1.3f), fill = INK, stroke = NONE),
            ),
            place = StorySign(
                "the street lamp", part("M16 28V8", width = 2.4f), part("M10 28H22"), part("M11 11L12.6 4H19.4L21 11Z", fill = YELLOW),
                part("M8 14L6 16M24 14L26 16M16 14V16", stroke = YELLOW, width = 1.8f),
            ),
            settings = StorySign(
                "the rattling bin", part("M7 12H25L23.4 28H8.6Z", fill = STEEL),
                part("M5 11.6L24.6 6.4L26 9.4L6 13.6ZM13.6 9L13 6.6L17 5.4L17.8 7.8", fill = 0xFF7d8894L),
                part("M12 16L12.6 25M16 16V25M20 16L19.4 25"),
            ),
            one = 0xFF2f7f78L, other = 0xFF4f5f9aL,
        )

        val LANTERN_WOOD = StoryIcons(
            start = StorySign(
                "a lantern to go out with", part("M11 9Q11 3.6 16 3.6T21 9"), part("M9 9H23V12H9ZM9 24H23V28H9Z", fill = STEEL),
                part("M10 12H22L23 24H9Z", fill = 0xFFffe9a8L), part("M16 23Q11.6 20 16 14.4Q20.4 20 16 23Z", fill = 0xFFf4944fL),
            ),
            filters = StorySign(
                "paw prints to follow", part(ellipsePath(16f, 21f, 6f, 5f), fill = 0xFF7fd8b0L), dot(7.4f, 15f, 2.6f, 0xFF7fd8b0L),
                dot(12.6f, 9.4f, 2.8f, 0xFF7fd8b0L), dot(19.4f, 9.4f, 2.8f, 0xFF7fd8b0L), dot(24.6f, 15f, 2.6f, 0xFF7fd8b0L),
            ),
            hero = StorySign(
                "the owl who has seen things", part("M7 6Q10 8.6 16 8T25 6Q27 27 16 28T7 6Z", fill = 0xFF8a6a4aL), dot(12f, 14f, 3.8f, WHITE),
                dot(20f, 14f, 3.8f, WHITE), eyes(12f, 20f, 14f, 1.7f),
                part("M14.6 17H17.4L16 20Z", fill = YELLOW), part("M12.4 23Q14 24.6 16 23Q18 24.6 19.6 23"),
            ),
            place = StorySign(
                "tall pines", part("M10 3L16 12H13L18 20H12V28H8V20H2L7 12H4Z", fill = 0xFF2f7a5cL),
                part("M23 9L28 17H26L30 24H25V28H21V24H16L20 17H18Z", fill = 0xFF1f5a48L),
            ),
            settings = StorySign(
                "fireflies in a jar", part(roundRectPath(8f, 10f, 16f, 18f, 4f), fill = 0xFF24483eL),
                part(roundRectPath(9.6f, 5f, 12.8f, 5f, 1.6f), fill = WOOD), dot(13f, 22f, 1.9f, YELLOW), dot(19f, 17f, 1.9f, YELLOW),
                dot(18.6f, 24f, 1.5f, YELLOW),
            ),
            one = 0xFF1f6b4cL, other = 0xFFb5722aL,
        )

        val DINO_GOLF = StoryIcons(
            start = StorySign(
                "ball and flag", part("M12 27V4", width = 2.2f), part("M12 4.6L25 9L12 14Z", fill = 0xFFff6b4aL), part("M5 28Q14 24.6 25 28"),
                dot(21f, 23f, 3.6f, WHITE),
            ),
            filters = StorySign(
                "big footprints", part("M9 26Q3 20 6 13L9 16L11.4 9L14 15.6L18 13Q19 21 15 26Q12 28.4 9 26Z", fill = 0xFF6fae3eL),
                part("M23 14Q20 11 21.4 7L23 8.6L24.4 5L26 8.4L28.4 7.4Q28.6 11.6 26.6 14Q25 15.4 23 14Z", fill = 0xFF6fae3eL),
            ),
            hero = StorySign(
                "the big one", part("M6 11Q7 4.6 16 5Q26 5.6 26 14V28H16Q17 22 13.4 20L5 19.4V14.6L17 14L6 13Z", fill = 0xFF6fae3eL),
                part(circlePath(15f, 9f, 1.4f), fill = INK, stroke = NONE), part("M7 15L8.4 17L10 15L11.6 17L13 15", fill = WHITE),
                part("M26 11L29 13L26 15.4L29 18L26 20.4"),
            ),
            place = StorySign(
                "the volcano", part("M3 28L12 11H20L29 28Z", fill = 0xFF8a5a44L), part("M12 11Q13.6 16 16 13Q17.6 18 20 11Z", fill = 0xFFff7a3cL),
                part("M13 8Q11 5 14 3.6M18 7.6Q21 6 19 3"),
            ),
            settings = StorySign(
                "an egg about to hatch", part("M16 3.6Q26 14 25 20A9 8.6 0 0 1 7 20Q6 14 16 3.6Z", fill = CREAM),
                part("M7.4 18L11 15L14 19L18 15L21.4 19L24.8 16.6"), dot(13f, 23.6f, 1.4f, 0xFF6fae3eL), dot(19f, 23f, 1.4f, 0xFF6fae3eL),
            ),
            one = 0xFF4a8a3aL, other = 0xFFd8662aL,
        )

        val SPELL_SCHOOL = StoryIcons(
            start = StorySign(
                "a wand with a spark", part("M5 27L18 14", stroke = WOOD, width = 3.4f),
                part("M20 3L22 9L28 11L22 13L20 19L18 13L12 11L18 9Z", fill = YELLOW),
            ),
            filters = StorySign(
                "a pointed hat that sorts", part("M16 3Q20 8 19 12L24 23H8L13 11Q14 7 16 3Z", fill = 0xFF7a5cd6L),
                part(ellipsePath(16f, 24f, 13f, 3.4f), fill = 0xFF7a5cd6L), part("M9.6 19.6Q16 22.4 22.4 19.6", stroke = YELLOW, width = 2.2f),
            ),
            hero = StorySign(
                "a toad with opinions", part("M4 20Q4 11 16 11T28 20Q28 27 16 27T4 20Z", fill = 0xFF7ac25aL), dot(9.6f, 10f, 4f, 0xFF7ac25aL),
                dot(22.4f, 10f, 4f, 0xFF7ac25aL), eyes(9.6f, 22.4f, 10f, 1.7f), part("M8 19Q16 24 24 19"),
            ),
            place = StorySign(
                "the bubbling cauldron", part("M4 13H28", width = 2.6f), part("M6 13H26Q28 27 16 27T6 13Z", fill = 0xFF3a3450L),
                dot(12f, 8.6f, 2.2f, 0xFF7fe3d4L), dot(18.6f, 6f, 2.8f, 0xFF7fe3d4L), part("M9 27L7.6 29.4M23 27L24.4 29.4"),
            ),
            settings = StorySign(
                "a bottle of something", part("M13 4H19V11L25 23Q26 28 21 28H11Q6 28 7 23L13 11Z", fill = 0xFFd8f0f6L),
                part("M9.6 19H22.4L25 24Q25.4 28 21 28H11Q6.6 28 7 24Z", fill = 0xFFff6b8aL), part("M12 4H20", width = 2.6f),
            ),
            one = 0xFF5a4fb0L, other = 0xFFb0703aL,
        )

        val OLD_ROAD_LEGEND = StoryIcons(
            start = StorySign(
                "the sword drawn", part("M14.4 4L16 2L17.6 4V19H14.4Z", fill = 0xFFdfe6ecL), part("M9 19H23V21.6H9Z", fill = YELLOW),
                part("M14.4 21.6H17.6V27H14.4Z", fill = WOOD), dot(16f, 28f, 1.9f, YELLOW),
            ),
            filters = StorySign(
                "only what the shield lets pass", part("M5 5H27V15Q27 24 16 29Q5 24 5 15Z", fill = 0xFFa8452fL),
                part("M16 5V29M5 14H27", stroke = YELLOW, width = 2.4f),
            ),
            hero = StorySign(
                "the dragon who knows", part("M7 9L9 3L13 7H20L24 3L25.4 10Q29 15 25 20Q20 27 13 26Q4 25 5 18Z", fill = 0xFF4fa36eL),
                eyes(13f, 21f, 13f, 1.6f), part(circlePath(9.6f, 20f, .9f) + circlePath(13f, 21f, .9f), fill = INK, stroke = NONE),
                part("M8 23Q14 25 20 21"),
            ),
            place = StorySign(
                "the castle", part("M4 28V11H7V14H10V11H13V16H19V11H22V14H25V11H28V28H19V22Q16 18.6 13 22V28Z", fill = 0xFF9a9284L),
                part("M8 11V5L13 7L8 9", fill = 0xFFa8452fL),
            ),
            settings = StorySign(
                "an old key", dot(10f, 10f, 6f, YELLOW), dot(10f, 10f, 2f, 0xFF7a5a20L),
                part("M14.4 14.4L26 26M22 22L25 19M25 25L28 22", stroke = 0xFFc89a30L, width = 2.8f),
            ),
            one = 0xFF7a4a2cL, other = 0xFF2d6a45L,
        )

        val STARLIT_TIDES = StoryIcons(
            start = StorySign(
                "a comet", part("M4 28L15 15M4 20L12 13M12 28L18 20", stroke = 0xFF7fd8ffL, width = 2f),
                part("M21 4L23.4 8.6L28.4 9.4L25 13L25.6 18L21 16L16.4 18L17 13L13.6 9.4L18.6 8.6Z", fill = YELLOW),
            ),
            filters = StorySign(
                "orbits", part(ellipsePath(16f, 16f, 12.6f, 5f)), part("M16 3.4A5 12.6 0 0 1 16 28.6A5 12.6 0 0 1 16 3.4"),
                dot(16f, 16f, 4f, 0xFFff9ecbL), dot(27.4f, 14f, 2f, 0xFF7fd8ffL),
            ),
            hero = StorySign(
                "the otter courier", part(circlePath(16f, 16f, 12f), fill = 0xFFbfe8f6L),
                part("M8 14Q8 8 16 8T24 14V19Q24 25 16 25T8 19Z", fill = 0xFF9a6a4aL),
                part(ellipsePath(16f, 19.6f, 5f, 3.6f), fill = CREAM, stroke = NONE), eyes(12.4f, 19.6f, 14f),
                part(ellipsePath(16f, 17.8f, 1.6f, 1.1f), fill = INK, stroke = NONE),
            ),
            place = StorySign(
                "the ringed planet", dot(16f, 16f, 8f, 0xFFffb35cL),
                part("M8.6 19.4Q2 24 4 25.4Q7 28 18 20T28 6.6Q26 5 21.6 10", stroke = 0xFFc89affL, width = 2.4f),
            ),
            settings = StorySign(
                "a small ship", part("M16 3Q23 9 21 21H11Q9 9 16 3Z", fill = WHITE), dot(16f, 11.6f, 2.6f, 0xFF58c4d8L),
                part("M11 15L6 23H11ZM21 15L26 23H21Z", fill = 0xFFff6b8aL), part("M13.4 22L16 29L18.6 22", fill = 0xFFffb35cL),
            ),
            one = 0xFF6a5ad0L, other = 0xFF2f8fb0L,
        )

        val ATOMIC_TOMORROW = StoryIcons(
            start = StorySign(
                "the atom", part(ellipsePath(16f, 16f, 12.6f, 4.8f), stroke = 0xFFff6f4aL, width = 1.8f),
                part("M9.8 5.2C13 3 22 12 24.6 18.6S24.4 29 22.2 26.8S10 18 7.6 12.6S8 6 9.8 5.2Z", stroke = 0xFF3aa8a0L, width = 1.8f),
                dot(16f, 16f, 3.4f, YELLOW),
            ),
            filters = StorySign(
                "the ray gun", part("M4 10H18L22 13L18 16H13L11 24H6L8 16H4Z", fill = 0xFFff6f4aL), part("M22 13H25"),
                part("M27 9V17M30 7V19", stroke = 0xFF3aa8a0L, width = 1.8f),
            ),
            hero = StorySign(
                "the robot butler", part("M16 7V3.6"), dot(16f, 3.4f, 1.7f, RED), part(roundRectPath(6f, 7f, 20f, 15f, 4f), fill = STEEL),
                dot(12f, 14f, 2.8f, 0xFFbff4e0L), dot(20f, 14f, 2.8f, 0xFFbff4e0L), eyes(12f, 20f, 14f, 1.1f),
                part("M12 18.8H20"), part("M16 24L10 22V28L16 26L22 28V22Z", fill = RED),
            ),
            place = StorySign(
                "the house of tomorrow", part("M3 13Q16 2 29 13L27 15H5Z", fill = 0xFF3aa8a0L), part("M7 15H25V27H7Z", fill = CREAM),
                part("M10 18H16V23H10ZM19 27V18H23V27", fill = 0xFFff6f4aL),
            ),
            settings = StorySign(
                "the saucer", part("M10 13Q10 6 16 6T22 13Z", fill = 0xFFbfeef4L), part(ellipsePath(16f, 15.6f, 13f, 4.6f), fill = STEEL),
                dot(9f, 16f, 1.4f, YELLOW), dot(16f, 17.6f, 1.4f, RED), dot(23f, 16f, 1.4f, YELLOW),
                part("M11 21L8 28M21 21L24 28", stroke = 0xFF3aa8a0L),
            ),
            one = 0xFF3a9aa0L, other = 0xFFd8602eL,
        )

        val FIRESIDE = StoryIcons(
            start = StorySign(
                "the fire", part("M16 3Q24 11 24 19Q24 28 16 28T8 19Q8 14 12 12Q12 16 14 17Q17 11 16 3Z", fill = 0xFFff7a2cL),
                part("M16 16Q20 20 19.6 24Q19 28 16 28T12.4 24Q12.6 20 16 16Z", fill = 0xFFffd05cL, stroke = NONE),
            ),
            filters = StorySign(
                "the bellows", part("M16 4L25 16Q25 22 16 24Q7 22 7 16Z", fill = 0xFFa8643cL),
                part("M10 14Q16 17 22 14", stroke = YELLOW, width = 1.8f), part("M14.4 24H17.6V29H14.4Z", fill = STEEL),
            ),
            hero = StorySign(
                "the old dog", part("M9 9Q16 4 23 9V19Q23 27 16 27T9 19Z", fill = 0xFFc8955cL),
                part("M9 9Q4 10 5 19Q8 20 10 16ZM23 9Q28 10 27 19Q24 20 22 16Z", fill = 0xFF8a5a38L),
                part("M11.4 15.4Q13 14 14.6 15.4M17.4 15.4Q19 14 20.6 15.4"), part(ellipsePath(16f, 20f, 2.4f, 1.7f), fill = INK, stroke = NONE),
                part("M16 21.6V24"),
            ),
            place = StorySign(
                "the frosty window", part("M5 5H27V27H5Z", fill = 0xFF3a5f8aL), part("M16 5V27M5 16H27", stroke = 0xFFe8d8b8L, width = 2f),
                part("M5 27H27L23 23Q18 25 14 22T5 24Z", fill = WHITE, stroke = NONE), dot(21f, 10f, 2f, YELLOW),
            ),
            settings = StorySign(
                "a cup of cocoa", part("M6 11H23V22Q23 28 17 28H12Q6 28 6 22Z", fill = 0xFFc8503cL), part("M23 14Q29 14 28 19T23 23"),
                part("M11 7Q9.6 5 11 3M17 7Q15.6 5 17 3", stroke = 0xFFa89a90L, width = 1.8f),
            ),
            one = 0xFFa8482cL, other = 0xFF4a6a8aL,
        )

        val PIRATE_COVE = StoryIcons(
            start = StorySign(
                "the cannon", part("M5 13L24 7L27 15L9 21Z", fill = 0xFF4a545eL), dot(12f, 23f, 5f, WOOD), dot(12f, 23f, 1.6f, YELLOW),
                dot(28f, 6f, 1.8f, 0xFFffb35cL),
            ),
            filters = StorySign(
                "the ship's wheel", part(circlePath(16f, 16f, 8f), width = 3f),
                part("M16 3V29M3 16H29M7 7L25 25M25 7L7 25", stroke = WOOD, width = 2.4f), dot(16f, 16f, 2.8f, YELLOW),
            ),
            hero = StorySign(
                "the parrot", part("M10 27Q8 6 17 5Q25 6 24 14Q23 24 14 28Z", fill = 0xFF2fa86aL),
                part("M23 10Q29 12 26 18Q23 16 22 14Z", fill = YELLOW), part("M10 27Q9 17 14 14Q18 20 14 28Z", fill = 0xFFd8402eL),
                eyes(18.6f, 18.6f, 10.6f, 1.6f),
            ),
            place = StorySign(
                "the galleon", part("M4 20H28L25 27H8Z", fill = WOOD), part("M15 20V4M23 20V8"),
                part("M7 16Q13 12 13 6Q17 11 15 16ZM18 17Q22 14 22 9Q26 13 24.6 17Z", fill = CREAM),
            ),
            settings = StorySign(
                "the treasure chest", part("M4 14Q4 7 11 7H21Q28 7 28 14V16H4Z", fill = 0xFFa8643cL), part("M4 16H28V26H4Z", fill = WOOD),
                part("M4 16H28", stroke = YELLOW, width = 2.4f), dot(16f, 18.6f, 2.4f, YELLOW),
            ),
            one = 0xFF2a7a8aL, other = 0xFF9a5a2cL,
        )

        val SIX_STRINGS = StoryIcons(
            start = StorySign(
                "a guitar", part("M21 11L28 4", stroke = WOOD, width = 3.4f),
                part("M19 9Q24 12 22 17Q20 20 20 23Q17 30 10 28Q3 26 4 19Q6 14 10 13Q14 13 16 10Z", fill = 0xFFd8923aL),
                dot(13.4f, 19f, 3f, 0xFF4a2c1cL), part("M9 24L23 9", stroke = CREAM, width = 1.4f),
            ),
            filters = StorySign(
                "the strings", part("M7 4V28M12 4V28M17 4V28M22 4V28", stroke = 0xFFc89a4aL, width = 1.8f), part("M4 9H26M4 17H26M4 25H26"),
                dot(12f, 13f, 2.6f, RED), dot(22f, 21f, 2.6f, RED),
            ),
            hero = StorySign(
                "the fox who listens", part("M6 5L12 10H20L26 5L25 17Q22 25 16 27Q10 25 7 17Z", fill = 0xFFe07a34L),
                part("M7 17Q11 17 16 27Q21 17 25 17Q22 25 16 27T7 17Z", fill = CREAM, stroke = NONE), eyes(12f, 20f, 15f, 1.5f),
                dot(16f, 24.6f, 1.6f, INK),
            ),
            place = StorySign(
                "birds on the wire", part("M3 20Q16 24 29 20"), part("M8 20Q6 14 11 13Q15 13 15 19Z", fill = 0xFF4a8fc0L),
                part("M19 20.6Q18 15 22 14Q26 14 26 19.6Z", fill = 0xFFd8603aL), part("M9 7V12M9 7L13 6V11", width = 1.8f),
            ),
            settings = StorySign(
                "the tuning pegs", part("M12 3H20V29H12Z", fill = WOOD), part("M12 8H7M12 16H7M20 12H25M20 20H25", width = 2.2f),
                dot(5.4f, 8f, 2.4f, CREAM), dot(5.4f, 16f, 2.4f, CREAM), dot(26.6f, 12f, 2.4f, CREAM), dot(26.6f, 20f, 2.4f, CREAM),
            ),
            one = 0xFFa8602cL, other = 0xFF3f7a5aL,
        )

        val PIANO_CAT = StoryIcons(
            start = StorySign(
                "two notes", part("M11 24V7L25 4V21"), part("M11 11L25 8", width = 3f),
                part(ellipsePath(8.4f, 24.4f, 3.8f, 2.9f), fill = 0xFFb8483aL), part(ellipsePath(22.4f, 21.4f, 3.8f, 2.9f), fill = 0xFFb8483aL),
            ),
            filters = StorySign(
                "the keys", part("M4 6H28V26H4Z", fill = WHITE), part("M10 6V26M16 6V26M22 6V26"),
                part("M8 6H12V18H8ZM20 6H24V18H20ZM14 6H18V18H14Z", fill = INK, stroke = NONE),
            ),
            hero = StorySign(
                "the cat", part("M7 4L12 9H20L25 4L26 17Q24 27 16 27T6 17Z", fill = 0xFF5a5468L), dot(12f, 16f, 2.8f, 0xFFb8e06aL),
                dot(20f, 16f, 2.8f, 0xFFb8e06aL), eyes(12f, 20f, 16f, 1.1f),
                part("M16 20V21.6M13 23Q16 24.6 19 23M4 19L9 20M28 19L23 20", width = 1.5f),
            ),
            place = StorySign(
                "the grand piano", part("M4 17V13Q4 6 12 6Q18 6 20 11T28 15V17Z", fill = 0xFF4a2c34L), part("M4 17H28V21H4Z", fill = WHITE),
                part("M7 21V28M25 21V28M16 21V28"),
            ),
            settings = StorySign(
                "the metronome", part("M12 4H20L26 27H6Z", fill = WOOD), part("M16 24L22 8", stroke = CREAM, width = 2.2f),
                dot(20f, 13.4f, 2.4f, YELLOW), part("M7 23H25"),
            ),
            one = 0xFF9a4a3cL, other = 0xFF5a5a8aL,
        )

        val ORCHESTRA_PIT = StoryIcons(
            start = StorySign(
                "the baton", part("M8 24L27 5", stroke = CREAM, width = 2.6f), dot(7f, 25f, 3.6f, WOOD),
                part("M5 9Q10 3 16 7M19 25Q25 26 27 20", stroke = 0xFFe0b040L, width = 2f),
            ),
            filters = StorySign(
                "the harp", part("M7 28V7Q9 2 15 6T26 7Q27 20 9 28Z", fill = 0xFFe0b040L),
                part("M11 24V8M15 21V9M19 17V9M22.6 14V9", stroke = CREAM, width = 1.5f),
            ),
            hero = StorySign(
                "the first violin", part("M13 3H19V9H13Z", fill = WOOD),
                part("M16 8Q23 8 22 13Q20 16 22 18Q25 28 16 28T10 18Q12 16 10 13Q9 8 16 8Z", fill = 0xFFb8582cL),
                part("M16 5V24", stroke = CREAM, width = 1.6f), part("M12.6 17V21M19.4 17V21", width = 1.6f),
            ),
            place = StorySign(
                "the stage", part("M4 5H28V9H4Z", fill = 0xFFa83244L), part("M4 9Q9 16 5 26H4ZM28 9Q23 16 27 26H28Z", fill = 0xFFa83244L),
                part("M6 27H26", width = 2.8f), part("M12 27V20H20V27", fill = WOOD),
            ),
            settings = StorySign(
                "the timpani", part("M5 12H27Q26 25 16 25T5 12Z", fill = 0xFFc87a3aL), part(ellipsePath(16f, 12f, 11f, 3.4f), fill = CREAM),
                part("M9 23L7 29M23 23L25 29"), part("M20 8L27 3", width = 2.2f), dot(19.4f, 8.6f, 2f, RED),
            ),
            one = 0xFFa83244L, other = 0xFFb0802cL,
        )

        val JAZZ_CELLAR = StoryIcons(
            start = StorySign(
                "the golden horn", part("M8 5H14V8H12V19Q12 24 17 24T22 19V13L18 11L28 7V20Q28 29 17 29T7 19V8H8Z", fill = 0xFFf0b440L),
                dot(9.6f, 13f, 1.4f, CREAM), dot(9.6f, 17.6f, 1.4f, CREAM),
            ),
            filters = StorySign(
                "the brushes", part("M6 28L18 13", stroke = WOOD, width = 3f),
                part("M18 13L20 4M18 13L25 6M18 13L28 11", stroke = 0xFF8fd0e0L, width = 1.8f), part("M10 24L24 24", width = 1.8f),
            ),
            hero = StorySign(
                "the cat with the glasses", part("M7 5L12 9H20L25 5L26 17Q24 27 16 27T6 17Z", fill = 0xFF6a5ab8L),
                part("M7 13H15V18Q11 20 8 18ZM17 13H25L24 18Q21 20 17 18Z", fill = INK), part("M15 14H17"), part("M12 22.4Q16 25 20 22.4"),
            ),
            place = StorySign(
                "the bass", part("M14.6 2H17.4V12H14.6Z", fill = WOOD),
                part("M16 10Q24 11 22 16Q21 18 24 21Q25 29 16 29T8 21Q11 18 10 16Q8 11 16 10Z", fill = 0xFFb8602cL),
                part("M14.6 6V25M17.4 6V25", stroke = CREAM, width = 1.2f),
            ),
            settings = StorySign(
                "the lamp over the table", part("M16 3V9"), part("M5 18Q7 9 16 9T27 18Z", fill = 0xFF2f8a8aL),
                part("M12 18Q12 22 16 22T20 18Z", fill = 0xFFffe9a8L), part("M8 25L6 28M16 26V29M24 25L26 28", stroke = YELLOW, width = 1.8f),
            ),
            one = 0xFF5a4a9aL, other = 0xFFb87a24L,
        )

        val PORCH_BLUES = StoryIcons(
            start = StorySign(
                "the harmonica", part("M3 11H29V21H3Z", fill = STEEL),
                part("M6 14.6H9V17.6H6ZM11 14.6H14V17.6H11ZM16 14.6H19V17.6H16ZM21 14.6H24V17.6H21Z", fill = INK, stroke = NONE),
                part("M3 11Q16 6 29 11", fill = 0xFF4a7ab0L),
            ),
            filters = StorySign(
                "the slide on the string", part("M3 13H29M3 19H29", stroke = 0xFFb8935aL, width = 1.8f), part("M12 8H20V24H12Z", fill = 0xFFa8dce8L),
                part("M14.4 11V21", stroke = WHITE, width = 1.6f),
            ),
            hero = StorySign(
                "the hound with the blues", part("M7 7H25L24 12H8Z", fill = 0xFF3a4a6aL), part("M4 12H28"),
                part("M9 12H23V20Q22 27 16 27T9 20Z", fill = 0xFFa8764cL),
                part("M9 13Q4 15 6 23Q9 23 10 18ZM23 13Q28 15 26 23Q23 23 22 18Z", fill = 0xFF7a4c30L),
                part("M11.6 16.6H14.6M17.4 16.6H20.4"), part(ellipsePath(16f, 20.6f, 2.4f, 1.7f), fill = INK, stroke = NONE),
            ),
            place = StorySign(
                "the porch", part("M3 13L16 4L29 13Z", fill = 0xFF8a4a34L), part("M6 13V27M26 13V27M3 27H29"), part("M12 27V17H20V27Z", fill = WOOD),
                part("M6 22H12M20 22H26"),
            ),
            settings = StorySign(
                "the old radio", part("M4 12Q4 6 16 6T28 12V26H4Z", fill = WOOD), dot(11f, 18f, 4.6f, CREAM),
                part("M19 13H25V17H19Z", fill = 0xFFffd98aL), dot(20f, 22f, 1.6f, YELLOW), dot(24.6f, 22f, 1.6f, YELLOW),
            ),
            one = 0xFF4a6a9aL, other = 0xFF9a5a34L,
        )

        val ROCK_STAGE = StoryIcons(
            start = StorySign("the lightning", part("M18 2L6 18H14L11 30L26 12H17Z", fill = 0xFFffd23fL)),
            filters = StorySign(
                "the volume knob", dot(16f, 17f, 9f, 0xFF3a3f4aL), part("M16 17L21 10", stroke = 0xFFff4d5eL, width = 2.8f),
                part("M5 24L3 26M4 14L1.6 13M10 6L9 3.6M22 6L23 3.6M28 14L30.4 13M27 24L29 26", width = 1.8f),
            ),
            hero = StorySign(
                "the octopus on the drums",
                part("M7 16Q6 4 16 4T25 16Q27 20 28 26Q24 27 23 22Q22 29 19 28Q17 27 16 22Q15 27 13 28Q10 29 9 22Q8 27 4 26Q5 20 7 16Z", fill = 0xFF9a5ad0L),
                eyes(12.4f, 19.6f, 13f), part("M12.6 17.6Q16 20 19.4 17.6"),
            ),
            place = StorySign(
                "the amplifier", part("M5 4H27V28H5Z", fill = 0xFF2c3038L), part("M5 10H27"), dot(16f, 19f, 6.6f, 0xFF6a7280L),
                dot(16f, 19f, 2.4f, INK), dot(9f, 7f, 1.3f, 0xFFff4d5eL), dot(13f, 7f, 1.3f, YELLOW), dot(17f, 7f, 1.3f, 0xFF5fe07fL),
            ),
            settings = StorySign(
                "the spotlight", part("M9 5L19 3L22 12L12 15Z", fill = 0xFF5a6270L), part("M12 15L6 28H28L22 12Z", fill = 0xFFfff0a8L),
                part("M14 4V1.6"),
            ),
            one = 0xFFb83246L, other = 0xFF6a3a9aL,
        )

        val CRITTER_CITY = StoryIcons(
            start = StorySign(
                "the parcel", part("M4 9H28V27H4Z", fill = 0xFFe0a03cL), part("M16 9V27M4 17H28", stroke = CREAM, width = 2.4f),
                part("M16 9Q9 2 8 6T16 9Q23 2 24 6T16 9", fill = 0xFFd8485aL),
            ),
            filters = StorySign(
                "the traffic light", part("M10 3H22V24H10Z", fill = 0xFF3a4254L), dot(16f, 8.4f, 3.2f, RED), dot(16f, 18f, 3.2f, 0xFF3ae07aL),
                part("M16 24V29"),
            ),
            hero = StorySign(
                "the capybara", part("M7 9L10 5L13 8H20Q26 9 26 17T19 27H12Q6 26 6 17Z", fill = 0xFFa8784cL), eyes(12f, 21f, 13f),
                part("M12 18Q16.500 15.500 21 18V22Q16.500 25 12 22Z", fill = 0xFF7a5436L),
                part("M14.6 19.4V20.4M18.4 19.4V20.4"),
            ),
            place = StorySign(
                "the crooked houses", part("M3 28V15L8 8L13 15V28Z", fill = 0xFF5aa88aL), part("M13 28V8L19 3L25 8V28Z", fill = 0xFFc8584aL),
                part("M25 28V17H29V28Z", fill = 0xFFe8b04aL), part("M17 12H21V16H17ZM17 20H21V28H17ZM6.500 18H9.500V21H6.500Z", fill = 0xFFffe08aL),
            ),
            settings = StorySign(
                "the tram", part("M4 9H28V24H4Z", fill = 0xFFe8662cL), part("M7 12H13V17H7ZM15.500 12H21.500V17H15.500Z", fill = WHITE),
                part("M24 12V24M16 9L12 4H21"), dot(10f, 25.6f, 2.4f, INK), dot(22f, 25.6f, 2.4f, INK),
            ),
            one = 0xFFc8584aL, other = 0xFF2f7a68L,
        )

        val TOY_SHELF = StoryIcons(
            start = StorySign(
                "the letter blocks", part("M3 16H15V28H3Z", fill = 0xFFe0524aL), part("M17 16H29V28H17Z", fill = 0xFF4a8ad8L),
                part("M10 4H22V16H10Z", fill = YELLOW), part("M13.6 13L16 7L18.4 13M14.4 11H17.6"),
            ),
            filters = StorySign(
                "the wind-up key", part("M14 13H18V28H14Z", fill = STEEL), part("M16 13Q4 14 5 8T16 8Q26 2 27 8T16 13Z", fill = STEEL),
                part("M18 22H22V25H18Z", fill = STEEL),
            ),
            hero = StorySign(
                "the teddy bear", dot(8f, 8f, 4.2f, 0xFFb07a48L), dot(24f, 8f, 4.2f, 0xFFb07a48L), dot(16f, 17f, 11f, 0xFFb07a48L),
                eyes(12f, 20f, 14.4f), part(ellipsePath(16f, 20.4f, 4.4f, 3.4f), fill = 0xFFf0d8b0L), part("M14.6 19.4H17.4M16 19.4V21.6"),
            ),
            place = StorySign(
                "the doll house", part("M3 14L16 3L29 14Z", fill = 0xFF8a5ab8L), part("M6 14H26V28H6Z", fill = 0xFFf2c0c8L),
                part("M9 17H14V21H9ZM18 17H23V21H18Z", fill = 0xFFffe08aL), part("M14 28V23H18V28"),
            ),
            settings = StorySign(
                "the nesting doll", part("M8 28Q3 18 11 14Q8 3 16 3T21 14Q29 18 24 28Z", fill = 0xFFd8485aL), dot(16f, 10f, 4.6f, 0xFFffe4ccL),
                eyes(14.4f, 17.6f, 10f, 0.8f), dot(16f, 21f, 3f, YELLOW),
            ),
            one = 0xFFb8483aL, other = 0xFF3a6aa8L,
        )

        val CORAL_COURT = StoryIcons(
            start = StorySign(
                "the pearl in its clam", part("M4 21Q16 30 28 21L26 25Q16 31 6 25Z", fill = 0xFFc87ab0L),
                part("M4 19Q3 5 16 4T28 19Q16 13 4 19Z", fill = 0xFFe8a0ccL), part("M16 14V7M10 15L8 8M22 15L24 8", width = 1.5f),
                dot(16f, 20f, 3.8f, WHITE),
            ),
            filters = StorySign(
                "the harp", part("M7 28V7Q9 2 15 6T26 7Q27 20 9 28Z", fill = 0xFFe0a03cL),
                part("M11 24V8M15 21V9M19 17V9M22.6 14V9", stroke = 0xFFd8fff4L, width = 1.5f),
            ),
            hero = StorySign(
                "the sea otter", dot(7.6f, 9f, 3f, 0xFF8a5f42L), dot(24.4f, 9f, 3f, 0xFF8a5f42L), dot(16f, 16f, 11f, 0xFF8a5f42L),
                part(ellipsePath(16f, 20f, 7f, 5.4f), fill = 0xFFf0d8b8L), eyes(12f, 20f, 13f), part("M14.6 17.6H17.4M12.6 21.6Q16 25 19.4 21.6"),
            ),
            place = StorySign(
                "the reef", part("M4 28Q6 18 3 12M4 21Q9 20 9 13M4 26Q12 26 13 18", stroke = 0xFFff6f7dL, width = 3f),
                part("M27 28Q22 20 26 13T24 4", stroke = 0xFF2a9a7aL, width = 3f), dot(16f, 8f, 1.8f, WHITE), dot(19f, 14f, 1.3f, WHITE),
                part("M2 28H30"),
            ),
            settings = StorySign(
                "the pufferfish", dot(15f, 17f, 9f, 0xFFf0bc4cL), part("M23 17L30 12V22Z", fill = 0xFFf0bc4cL),
                part("M15 8V4M8 11L5 8M6 17H2M8 23L5 26M15 26V30M21 10L24 7M21 24L24 27", width = 1.8f), eyes(10.6f, 16f, 15f), part("M11.6 20.4H15"),
            ),
            one = 0xFF1f7a80L, other = 0xFFb0507aL,
        )

        val FROST_PALACE = StoryIcons(
            start = StorySign(
                "the snowflake", part("M16 3V29M5 9.500L27 22.500M27 9.500L5 22.500", stroke = 0xFF9fd8ffL, width = 2.6f),
                part("M12 5L16 9L20 5M12 27L16 23L20 27M5 14L10 12.600L9 7M27 18L22 19.400L23 25M27 14L22 12.600L23 7" +
                    "M5 18L10 19.400L9 25", stroke = 0xFF9fd8ffL, width = 1.8f),
            ),
            filters = StorySign(
                "the icicles", part("M3 5H29V9H3Z", fill = WHITE),
                part("M5 9H10L7.500 24ZM12 9H17L14.500 29ZM19 9H23L21 20ZM24.500 9H28L26.200 26Z", fill = 0xFFb8e4ffL),
            ),
            hero = StorySign(
                "the arctic hare", part("M10 14Q6 2 10 2T14 13ZM18 13Q18 2 22 2T22 14Z", fill = WHITE), dot(16f, 19f, 9f, WHITE),
                eyes(12.6f, 19.4f, 18f), part("M15 21.4H17M16 21.4V23"), part("M8 26Q16 31 24 26", stroke = 0xFFe0524aL, width = 3f),
            ),
            place = StorySign(
                "the ice palace", part("M4 28V14L7 7L10 14V28ZM22 28V14L25 7L28 14V28Z", fill = 0xFF9fd8ffL),
                part("M10 28V12L16 2L22 12V28Z", fill = 0xFFc8a8ffL), part("M14 28V22Q16 18 18 22V28Z", fill = 0xFFffe08aL),
            ),
            settings = StorySign(
                "the sledge", part("M4 14H25V18H4Z", fill = 0xFFd8485aL), part("M8 18V24M21 18V24"), part("M2 24H25Q30 24 29 18", width = 2.6f),
                part("M25 15L30 8", width = 1.6f),
            ),
            one = 0xFF3a6ab0L, other = 0xFF7a5ab8L,
        )

        val LAMP_BAZAAR = StoryIcons(
            start = StorySign(
                "the brass lamp", part("M5 13Q6 24 16 24T31 9Q25 13 20 12Q13 8 7 12Z", fill = 0xFFe8b03cL), part("M7 13Q0 10 2 17T9 20", width = 2f),
                part("M11 28H21L18 24H14Z", fill = 0xFFc8902cL), dot(14f, 7f, 2f, 0xFFd8485aL),
            ),
            filters = StorySign(
                "the glass lantern", part("M16 2V7"), part("M11 7H21L23 11H9Z", fill = 0xFFd8a83cL),
                part("M9 11Q2 19 11 26H21Q30 19 23 11Z", fill = 0xFFff6a5aL), part("M16 11V26M7 18.500H25", width = 1.5f),
                part("M12 26H20L17.500 30H14.500Z", fill = 0xFFd8a83cL),
            ),
            hero = StorySign(
                "the fennec", part("M11 14L3 2Q1 12 7 19ZM21 14L29 2Q31 12 25 19Z", fill = 0xFFe8c498L),
                part("M7 17Q8 10 16 10T25 17L16 29Z", fill = 0xFFf4d8b0L), eyes(12.4f, 19.6f, 17f), dot(16f, 27f, 1.8f, INK),
            ),
            place = StorySign(
                "the dunes and the moon", part("M2 27Q9 15 17 21T30 18V27Z", fill = 0xFFe0a868L),
                part("M21 4Q15 6 17 12T25 13Q18 11 21 4Z", fill = 0xFFffe8a8L), part("M6 27V21Q6 17 9 17T12 21V27Z", fill = 0xFF8a4a88L),
            ),
            settings = StorySign(
                "the teapot", part("M7 25H23L26 16Q23 9 15 9T4 16Z", fill = STEEL), part("M6 19L1 11"), part("M25 14Q31 13 29 19T24 22", width = 2f),
                part("M11 9Q15 3 19 9Z", fill = STEEL), dot(15f, 4.6f, 1.6f, YELLOW),
            ),
            one = 0xFF8a4a88L, other = 0xFFb0701cL,
        )

        val SAVANNA_DRUMS = StoryIcons(
            start = StorySign(
                "the drum", part("M7 7Q7 18 12 19L10 28H22L20 19Q25 18 25 7Z", fill = 0xFFa8482cL), part(ellipsePath(16f, 7f, 9f, 3f), fill = CREAM),
                part("M8 11L12 18L16 11L20 18L24 11", stroke = YELLOW, width = 1.8f),
            ),
            filters = StorySign(
                "the sun", dot(16f, 16f, 7f, 0xFFffb02eL),
                part("M16 2V6M16 26V30M2 16H6M26 16H30M6 6L9 9M23 23L26 26M26 6L23 9M6 26L9 23", stroke = 0xFFffb02eL, width = 2.4f),
            ),
            hero = StorySign(
                "the elephant", part("M12 8Q2 3 2 13T12 19ZM20 8Q30 3 30 13T20 19Z", fill = 0xFF8a94b4L),
                part("M9 13Q9 5 16 5T23 13V18Q21 20 19 20V25Q19 29 15 29T12 26M13 26Q15 26 15 20Q9 21 9 13Z", fill = 0xFF9aa4c4L),
                eyes(12.6f, 19.4f, 13f),
            ),
            place = StorySign(
                "the umbrella tree", part("M14 28Q17 20 15 13M17 28Q18 20 21 13", stroke = WOOD, width = 2.6f),
                part("M2 13Q6 5 16 5T30 13Q16 16 2 13Z", fill = 0xFF7a9a3aL), part("M3 28H29"),
            ),
            settings = StorySign(
                "the giraffe", part("M12 28V10L9 6L13 4H18L21 9L17 11L22 28Z", fill = 0xFFf0b84cL), part("M12.6 4L12 1.600M16.6 4L17 1.600"),
                dot(15f, 15f, 1.7f, WOOD), dot(16.6f, 20f, 1.8f, WOOD), dot(14.6f, 24.6f, 1.7f, WOOD), dot(14.6f, 7f, 1.2f, INK),
            ),
            one = 0xFFb0602cL, other = 0xFF5a7a2cL,
        )
    }
}
