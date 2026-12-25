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
private class Sign(val mnemonic: String, val parts: List<IconPart>) {
    constructor(mnemonic: String, vararg parts: IconPart) : this(mnemonic, parts.toList())
}

/**
 * The toolbar pictures of a sport. Its own are the [ball] (drawn at a middle and a radius), what [filters], its [animal], its [court] and the thing that
 * stands for the [settings]; the notebook, the replay screen, the two shirts and the kit bag come in its colours [home] and [away].
 */
internal class SportIcons private constructor(
    private val ball: (Float, Float, Float) -> List<IconPart>,
    private val start: String,
    private val filters: Sign,
    private val animal: Sign,
    private val court: Sign,
    private val settings: Sign,
    private val home: Long,
    private val away: Long,
) : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::spec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")

    private fun spec(id: ToolbarIconId): IconSpec = when (id) {
        ToolbarIconId.NEW -> icon("New tab", Sign(start, ball(16f, 16f, 11f)))
        ToolbarIconId.FILTERS -> icon("Filters", filters)
        ToolbarIconId.NOTES -> icon("Notes", NOTEBOOK)
        ToolbarIconId.AI -> icon("AI", animal)
        ToolbarIconId.VIDEO -> icon(
            "Video",
            Sign(
                "the replay",
                part(roundRectPath(4f, 7f, 24f, 16f, 2.4f), fill = home),
                part("M13.4 11.2L20.4 15L13.4 18.8Z", fill = YELLOW, stroke = NONE),
                part("M11 27H21M16 23V27"),
            ),
        )
        ToolbarIconId.COMPARE -> icon(
            "Compare",
            Sign(
                "two shirts, one match",
                part("M4 10L8 7H12L15 10L13.4 13L12.4 12.4V24H5.6V13.4Z", fill = home),
                part("M17 10L20 7H24L28 10L26.4 13.4V24H19.6V12.4L18.6 13Z", fill = away),
            ),
        )
        ToolbarIconId.CASES -> icon(
            "Cases",
            Sign("scouting past games", listOf(part("M20 20L27.4 27.4", stroke = WOOD, width = 3.4f)) + ball(13.4f, 13.4f, 8.6f)),
        )
        ToolbarIconId.OPEN -> icon(
            "Open",
            Sign(
                "the kit bag",
                part("M11 12V9A5 5 0 0 1 21 9V12"),
                part(roundRectPath(3.6f, 12f, 24.8f, 14f, 3.4f), fill = home),
                part("M9.4 12V26M22.6 12V26", stroke = YELLOW, width = 2f),
            ),
        )
        ToolbarIconId.LAYOUT -> icon("Layout", court)
        ToolbarIconId.SETTINGS -> icon("Settings", settings)
    }

    private fun icon(name: String, sign: Sign) = IconSpec(name, sign.mnemonic, 1.4f, sign.parts)

    companion object {
        // First: the pictures below are drawn with it.
        private val POINT = Regex("""(-?[\d.]+) (-?[\d.]+)""")

        private val NOTEBOOK = Sign(
            "the scorer's notebook",
            part(roundRectPath(7f, 5f, 18f, 23f, 2f), fill = YELLOW),
            part("M11 12H21M11 16.5H21M11 21H17"),
            part("M11 3.4V7M16 3.4V7M21 3.4V7"),
        )
        private val WHISTLE = Sign(
            "the referee's whistle",
            part("M6 10H26V15H20.4A7 7 0 1 1 6 18Z", fill = STEEL),
            part(circlePath(13.2f, 18.6f, 2.6f), fill = INK),
            part("M20 6L21.4 3.6M24 7L26.6 5", stroke = YELLOW, width = 2f),
        )

        /** Something with a grid or net in front, for the filters. */
        private fun net(mnemonic: String, frame: String, mesh: String, color: Long) =
            Sign(mnemonic, part(frame, stroke = color, width = 3f), part(mesh, stroke = STEEL, width = 1f), part(frame))

        /** A court from above: [ground] with [lines]. */
        private fun court(mnemonic: String, ground: Long, lines: String, ink: Long = WHITE) =
            Sign(mnemonic, part(roundRectPath(4f, 7f, 24f, 18f, 1.6f), fill = ground), part(lines, stroke = ink, width = 1.4f))

        private fun head(mnemonic: String, fur: Long, ears: String, muzzle: Long, vararg more: IconPart) = Sign(
            mnemonic,
            part(ears, fill = fur),
            part(ellipsePath(16f, 17f, 10f, 9.4f), fill = fur),
            part(ellipsePath(16f, 21.4f, 5.6f, 4.2f), fill = muzzle, stroke = NONE),
            part(circlePath(12f, 15f, 1.4f) + circlePath(20f, 15f, 1.4f), fill = INK, stroke = NONE),
            part(ellipsePath(16f, 19.4f, 1.9f, 1.4f), fill = INK, stroke = NONE),
            *more,
        )

        private fun round(x: Float, y: Float, r: Float, fill: Long, lines: String, ink: Long, width: Float = 1.3f) =
            listOf(part(circlePath(x, y, r), fill = fill), part(around(x, y, r, lines), stroke = ink, width = width), part(circlePath(x, y, r)))

        val FOOTBALL = SportIcons(
            ball = { x, y, r ->
                listOf(
                    part(circlePath(x, y, r), fill = WHITE),
                    part(around(x, y, r, "M0 -.42L.42 -.13L.25 .34L-.25 .34L-.42 -.13Z"), fill = INK, stroke = NONE),
                    part(around(x, y, r, "M0 -.42L0 -1M.42 -.13L.92 -.3M.25 .34L.56 .8M-.25 .34L-.56 .8M-.42 -.13L-.92 -.3")),
                )
            },
            start = "kick-off",
            filters = net("only what the net lets through", "M4 27V9H28V27", "M8 9V26M12 9V26M16 9V26M20 9V26M24 9V26M5 13.5H27M5 18H27M5 22.5H27", WHITE),
            animal = Sign(
                "the keeper with the moustache",
                part("M17 6C20 2 27 4 25 11C23 8 20 8 17 9Z", fill = 0xFF4a2c18L),
                part(circlePath(16f, 16f, 9.6f), fill = 0xFFf5c096L),
                part(circlePath(12.4f, 14f, 1.4f) + circlePath(19.6f, 14f, 1.4f), fill = INK, stroke = NONE),
                part("M16 18.4C11 15.6 6.6 19.4 5 26C9 22.4 13 23 16 20.6C19 23 23 22.4 27 26C25.4 19.4 21 15.6 16 18.4Z", fill = 0xFF4a2c18L),
            ),
            court = court("the pitch", 0xFF3fae62L, "M16 7V25M4 12H8V20H4M28 12H24V20H28" + circlePath(16f, 16f, 3.6f)),
            settings = WHISTLE,
            home = 0xFF1f7a42L, away = RED,
        )

        val BASKETBALL = SportIcons(
            ball = { x, y, r -> round(x, y, r, 0xFFef7d2dL, "M-1 0L1 0M0 -1L0 1M-.71 -.71Q0 0 -.71 .71M.71 -.71Q0 0 .71 .71", INK) },
            start = "the jump ball",
            filters = Sign(
                "only what goes through the hoop",
                part("M7 11L11 26H21L25 11", stroke = WHITE, width = 1.4f),
                part("M10 11L19 26M16 11L11 26M16 11L21 26M22 11L13 26M8.6 17H23.4M10 22H22", stroke = STEEL, width = 1f),
                part(ellipsePath(16f, 10f, 10.6f, 3.4f), stroke = 0xFFff5a2aL, width = 3f),
            ),
            animal = Sign(
                "the giraffe",
                part("M12 7V3.4M19 7V3.4", stroke = 0xFFb87333L, width = 2.4f),
                part("M9 10L3.6 8L6 13ZM22 10L28 8L25.6 13Z", fill = 0xFFd99f45L),
                part("M8.6 13C8.6 5 22.4 5 22.4 13C22.4 18 21 27 15.6 27S8.6 18 8.6 13Z", fill = 0xFFf2c266L),
                part(circlePath(12f, 13f, 1.5f) + circlePath(19f, 13f, 1.5f), fill = INK, stroke = NONE),
                part("M13.4 23.2Q15.6 24.8 18 23.2M9.6 9.6H21.6", stroke = 0xFF1b7fc0L, width = 2f),
            ),
            court = court("the court", 0xFFd79a5cL, "M16 7V25M4 9.6Q12 16 4 22.4M28 9.6Q20 16 28 22.4" + circlePath(16f, 16f, 3f)),
            settings = Sign(
                "the shot clock",
                part(roundRectPath(5f, 7f, 22f, 18f, 2.4f), fill = INK),
                part("M9 12H14V16H9V20.5H14M18 12V16H23M23 12V20.5", stroke = 0xFFff5a4fL, width = 2f),
            ),
            home = 0xFFb8480aL, away = 0xFF5b3fd0L,
        )

        val ICE_HOCKEY = SportIcons(
            ball = { x, y, r ->
                listOf(
                    part(around(x, y, r, "M-1 -.35L-1 .35C-1 1 1 1 1 .35L1 -.35Z"), fill = INK),
                    part(ellipsePath(x, y - r * .35f, r, r * .5f), fill = 0xFF4a5563L),
                    part(around(x, y, r, "M-.5 -.45Q0 -.65 .5 -.45"), stroke = STEEL, width = 1.2f),
                )
            },
            start = "the face-off",
            filters = net("only what the goal lets in", "M4 27V9H28V27", "M8 9V26M12 9V26M16 9V26M20 9V26M24 9V26M5 13.5H27M5 18H27M5 22.5H27", 0xFFe03a3aL),
            animal = head(
                "the walrus", 0xFF9a6b4fL, "M7 13C8 3 24 3 25 13Z", 0xFFc49a7cL,
                part("M12.4 22.6L11.6 28.6L14.6 23.6ZM19.6 22.6L20.4 28.6L17.4 23.6Z", fill = WHITE), part("M8 10.4H24", stroke = 0xFF1f6fd0L, width = 2.4f),
            ),
            court = Sign(
                "the rink",
                part(roundRectPath(3.6f, 7f, 24.8f, 18f, 6f), fill = 0xFFe4f1f9L),
                part("M12 7V25M20 7V25", stroke = 0xFF1f6fd0L, width = 1.6f),
                part("M16 7V25", stroke = RED, width = 1.6f),
                part(circlePath(16f, 16f, 2.8f), stroke = RED, width = 1.2f),
            ),
            settings = Sign(
                "sharpened skates",
                part("M9 5H16V13L25 17C27 18 27 22 26 22H9Z", fill = INK),
                part("M11 8H16M11 11H16M12 14L17 15", stroke = WHITE, width = 1.2f),
                part("M6 27H26C28 27 28.6 25.6 28.6 24.6M11 22V27M22 22V27", stroke = STEEL, width = 2f),
            ),
            home = 0xFF1f6fd0L, away = RED,
        )

        val BASEBALL = SportIcons(
            ball = { x, y, r -> round(x, y, r, WHITE, "M-.66 -.66Q-.1 0 -.66 .66M.66 -.66Q.1 0 .66 .66", RED, 1.6f) },
            start = "the first pitch",
            filters = Sign(
                "only what the catcher's mask lets through",
                part("M7 8C7 3 25 3 25 8V19C25 26 20 28 16 28S7 26 7 19Z", fill = CREAM),
                part("M7 12H25M7 17H25M8 22H24M12 5V26.6M20 5V26.6", stroke = 0xFF2b4f86L, width = 1.8f),
            ),
            animal = head(
                "the bear with the bat", 0xFF8e6040L, circlePath(8.6f, 9.6f, 3.4f) + circlePath(23.4f, 9.6f, 3.4f), 0xFFd9b48cL,
                part("M7 12.6C7 4 25 4 25 12.6Z", fill = 0xFFb3282dL), part("M19 12.6H29", stroke = 0xFF8f1d22L, width = 2.4f),
            ),
            court = Sign(
                "the diamond",
                part("M16 27L4 15Q16 1 28 15Z", fill = 0xFF3fae62L),
                part("M16 26L9.6 19.6L16 13L22.4 19.6Z", fill = 0xFFd79a5cL, stroke = WHITE),
                part(circlePath(16f, 19.6f, 1.5f), fill = WHITE, stroke = NONE),
            ),
            settings = Sign(
                "bat and glove",
                part("M7 27L10 24L25 7.6A3 3 0 0 0 21 4L7.6 21.6L5 25Z", fill = WOOD),
                part("M17 27C13 24 14 17 19 17L20 19.6L22 16.6L24 19L26.4 18C29 22 27 28 22 28Z", fill = 0xFFc78a55L),
            ),
            home = 0xFFb3282dL, away = 0xFF2b4f86L,
        )

        val AMERICAN_FOOTBALL = SportIcons(
            ball = { x, y, r ->
                listOf(
                    part(around(x, y, r, "M-.72 .72C-1 -.3 -.3 -1 .72 -.72C1 .3 .3 1 -.72 .72Z"), fill = 0xFF9a5a2eL),
                    part(around(x, y, r, "M-.32 .32L.32 -.32"), stroke = WHITE, width = 1.6f),
                    part(around(x, y, r, "M-.33 .07L-.07 .33M-.13 -.13L.13 .13M.07 -.33L.33 -.07"), stroke = WHITE, width = 1.4f),
                )
            },
            start = "the kick-off",
            filters = Sign(
                "only what goes between the posts",
                part("M7 4V17H25V4M16 17V28", stroke = 0xFFffd23fL, width = 3.4f),
                part("M12.6 28H19.4", width = 3f),
                part("M13 8L16 11L19 8", stroke = RED, width = 2f),
            ),
            animal = Sign(
                "the zebra referee",
                part("M8 9L6 3L12 6ZM24 9L26 3L20 6Z", fill = WHITE),
                part("M7 13C7 4 25 4 25 13C25 19 22 28 16 28S7 19 7 13Z", fill = WHITE),
                part("M16 5V11M12 5.6L13.4 10M20 5.6L18.6 10M7.4 15L11 16M24.6 15L21 16", stroke = INK, width = 2f),
                part(ellipsePath(16f, 24f, 5f, 3.6f), fill = 0xFF4a4a52L, stroke = NONE),
                part(circlePath(12.4f, 15.6f, 1.4f) + circlePath(19.6f, 15.6f, 1.4f), fill = INK, stroke = NONE),
            ),
            court = court("the field", 0xFF3f8f45L, "M8.8 7V25M12.4 7V25M16 7V25M19.6 7V25M23.2 7V25"),
            settings = Sign(
                "the helmet",
                part("M5 18C4 7 14 4 20 7C25 9.6 26 14 26 17H17L15 22H7Z", fill = 0xFFf6b92eL),
                part("M17 17V24H27M17 20.6H27.6V17", stroke = STEEL, width = 1.8f),
                part(circlePath(12f, 16f, 1.8f), fill = INK),
            ),
            home = 0xFFb3242cL, away = 0xFF1f6db3L,
        )

        val CRICKET = SportIcons(
            ball = { x, y, r -> round(x, y, r, 0xFFb3282dL, "M-.25 -.96Q.2 0 -.25 .96M.2 -.97Q.62 0 .2 .97", CREAM) },
            start = "the first over",
            filters = Sign(
                "what gets past the stumps",
                part("M9 8V28M16 8V28M23 8V28", stroke = 0xFFe8c98aL, width = 4f),
                part("M7 6H15M17 6H25", stroke = 0xFFc2571aL, width = 3f),
            ),
            animal = head(
                "the tiger at the crease", 0xFFf08a35L, circlePath(8.6f, 9.6f, 3.4f) + circlePath(23.4f, 9.6f, 3.4f), 0xFFfff4e2L,
                part("M7 12.6C7 4 25 4 25 12.6Z", fill = 0xFF1b6e4cL), part("M6.8 18.6H10M25.2 18.6H22M8 22L10.6 21M24 22L21.4 21", stroke = INK, width = 1.8f),
            ),
            court = Sign(
                "the oval",
                part(ellipsePath(16f, 16f, 13f, 10f), fill = 0xFF4f9a4aL),
                part(roundRectPath(13.4f, 9f, 5.2f, 14f, .6f), fill = 0xFFe8d3a0L, stroke = WHITE),
            ),
            settings = Sign(
                "bat and tea",
                part("M8 3.6H11V10H13.6V26.6Q9.5 29 5.4 26.6V10H8Z", fill = 0xFFe8c98aL),
                part("M17 17H26V22C26 26 17 26 17 22ZM26 18.4C30 18 30 23 25.6 22.6", fill = WHITE),
                part("M20 13.6Q19 12 20 10.4M23.4 13.6Q22.4 12 23.4 10.4", stroke = STEEL),
            ),
            home = 0xFF1b6e4cL, away = 0xFFc2571aL,
        )

        private fun racket(mnemonic: String, frame: Long) = Sign(
            mnemonic,
            part("M12 20L5 27.6", stroke = WOOD, width = 3.4f),
            part(ellipsePath(18.6f, 12.4f, 8.4f, 8.4f), stroke = frame, width = 3f),
            part("M12.6 9H25M11 12.6H26M12.6 16.2H25M15 5.6V19M18.6 4.6V20M22.2 5.6V19", stroke = STEEL, width = 1f),
        )

        val TENNIS = SportIcons(
            ball = { x, y, r -> round(x, y, r, 0xFFd6f04aL, "M-.72 -.72Q.1 -.1 -.65 .72M.72 -.65Q-.1 .1 .72 .65", WHITE, 1.8f) },
            start = "the first serve",
            filters = racket("only what the strings return", 0xFF3f9be0L),
            animal = Sign(
                "the fox across the net",
                part("M6 13L5 3L14 8.6ZM26 13L27 3L18 8.6Z", fill = 0xFFe8772eL),
                part("M4.6 14C6 6 26 6 27.4 14C24 21 19 23 16 28C13 23 8 21 4.6 14Z", fill = 0xFFe8772eL),
                part("M4.6 14C9 15 13 17 16 23C19 17 23 15 27.4 14C24 21 19 23 16 28C13 23 8 21 4.6 14Z", fill = WHITE, stroke = NONE),
                part(circlePath(12f, 14.6f, 1.4f) + circlePath(20f, 14.6f, 1.4f) + circlePath(16f, 26f, 1.9f), fill = INK, stroke = NONE),
                part("M7 10.6Q16 6 25 10.6", stroke = WHITE, width = 2.4f),
            ),
            court = court("the clay court", 0xFFc4552eL, "M16 7V25M4 10H28M4 22H28M10 10V22M22 10V22M10 16H22"),
            settings = Sign(
                "the umpire's chair",
                part("M10 13V28M22 13V28M10 18H22M10 23H22", stroke = WOOD, width = 2.4f),
                part("M9 13H23M22 13V4", stroke = WOOD, width = 2.8f),
                part(circlePath(15f, 8f, 3.6f), fill = 0xFFd6f04aL),
            ),
            home = 0xFF5d7300L, away = 0xFFb8501cL,
        )

        val BADMINTON = SportIcons(
            ball = { x, y, r ->
                listOf(
                    part(around(x, y, r, "M-.34 .3L-.86 -.8Q0 -1.15 .86 -.8L.34 .3Z"), fill = WHITE),
                    part(around(x, y, r, "M0 .2L0 -.95M-.16 .2L-.45 -.88M.16 .2L.45 -.88"), stroke = STEEL, width = 1f),
                    part(around(x, y, r, "M-.4 .3L.4 .3C.4 1.05 -.4 1.05 -.4 .3Z"), fill = 0xFFe8c98aL),
                )
            },
            start = "the first serve",
            filters = racket("only what the strings return", 0xFFff9ad0L),
            animal = Sign(
                "the mouse across the net",
                part(circlePath(7.6f, 9f, 5f) + circlePath(24.4f, 9f, 5f), fill = 0xFFf0b8c0L),
                part(ellipsePath(16f, 17f, 9.6f, 9f), fill = 0xFF9aa0b0L),
                part(circlePath(12.4f, 15.6f, 1.5f) + circlePath(19.6f, 15.6f, 1.5f), fill = INK, stroke = NONE),
                part(circlePath(16f, 21f, 1.8f), fill = 0xFFe0567aL, stroke = NONE),
                part("M8 11.6Q16 7.4 24 11.6", stroke = 0xFFff9ad0L, width = 2.4f),
                part("M5 20L10 20.6M27 20L22 20.6"),
            ),
            court = court("the green court", 0xFF1f8f80L, "M16 7V25M4 9.4H28M4 22.6H28M11 9.4V22.6M21 9.4V22.6M4 16H11M21 16H28"),
            settings = Sign(
                "the paper lantern",
                part("M16 3V7M16 25V29", stroke = 0xFFc03b84L, width = 2f),
                part(ellipsePath(16f, 16f, 10f, 8.4f), fill = 0xFFff9ad0L),
                part("M16 7.6V24.4M11 9Q7.6 16 11 23M21 9Q24.4 16 21 23", stroke = 0xFFc03b84L, width = 1.2f),
                part("M12 7.4H20M12 24.6H20", width = 2.6f),
            ),
            home = 0xFF0c7285L, away = 0xFFc03b84L,
        )

        val BOXING = SportIcons(
            ball = { x, y, r ->
                listOf(
                    part(around(x, y, r, "M-.5 .4L-.75 -.1C-1.1 -.9 -.1 -1.1 .3 -.95C1.1 -.7 1 .1 .5 .4Z"), fill = 0xFFe0312fL),
                    part(around(x, y, r, "M-.7 -.1C-.5 -.5 .1 -.4 -.1 0")),
                    part(around(x, y, r, "M-.5 .4L.5 .4L.5 .95L-.5 .95Z"), fill = WHITE),
                )
            },
            start = "round one",
            filters = Sign(
                "only what gets through the ropes",
                part("M5 5V28M27 5V28", stroke = 0xFFb8232aL, width = 4f),
                part("M5 10H27", stroke = RED, width = 2.4f),
                part("M5 16H27", stroke = WHITE, width = 2.4f),
                part("M5 22H27", stroke = 0xFF6fa8ffL, width = 2.4f),
            ),
            animal = Sign(
                "the kangaroo",
                part("M11 12C6 6 7 1.6 10 2C13 2.4 14 7 14 11ZM21 12C26 6 25 1.6 22 2C19 2.4 18 7 18 11Z", fill = 0xFFc98f5cL),
                part("M8 15C8 7 24 7 24 15C24 21 21 28 16 28S8 21 8 15Z", fill = 0xFFd6a06cL),
                part(circlePath(12.4f, 15.6f, 1.5f) + circlePath(19.6f, 15.6f, 1.5f) + ellipsePath(16f, 24f, 2.4f, 1.8f), fill = INK, stroke = NONE),
                part("M8.8 12Q16 8.6 23.2 12", stroke = RED, width = 2.4f),
            ),
            court = Sign(
                "the ring",
                part(roundRectPath(4f, 6f, 24f, 20f, 1.4f), fill = 0xFFe4e8f0L),
                part("M7 9H25V23H7Z", stroke = RED, width = 1.6f),
                part("M10 12H22V20H10Z", stroke = 0xFF3f7fd8L, width = 1.6f),
            ),
            settings = Sign(
                "the bell",
                part("M16 4V7", width = 2.4f),
                part("M6 22C9 19 8 8 16 7C24 8 23 19 26 22Z", fill = YELLOW),
                part(circlePath(16f, 24.6f, 2.6f), fill = WOOD),
            ),
            home = 0xFFb8232aL, away = 0xFF1f5fbfL,
        )

        val BOWLING = SportIcons(
            ball = { x, y, r ->
                listOf(
                    part(circlePath(x, y, r), fill = 0xFFe0457bL),
                    part(
                        circlePath(x + r * .05f, y - r * .45f, r * .13f) + circlePath(x + r * .42f, y - r * .38f, r * .13f) +
                            circlePath(x + r * .28f, y, r * .15f),
                        fill = INK, stroke = NONE,
                    ),
                    part(around(x, y, r, "M-.66 -.3Q-.5 -.66 -.2 -.72"), stroke = WHITE, width = 1.8f),
                )
            },
            start = "the first frame",
            filters = Sign(
                "only what is left standing",
                pin(9f, 6f), pin(23f, 6f), pin(16f, 8f),
                part("M6.6 12.6H11.4M20.6 12.6H25.4M13.6 14.6H18.4", stroke = RED, width = 1.8f),
            ),
            animal = Sign(
                "the pin that trembles",
                part("M12.4 10C11 3 21 3 19.6 10C19 14 23.6 17 22.6 23C22 27 20 28.6 16 28.6S10 27 9.4 23C8.4 17 13 14 12.4 10Z", fill = WHITE),
                part("M12.6 12.6H19.4", stroke = RED, width = 2.4f),
                part(circlePath(14f, 8f, 1f) + circlePath(18f, 8f, 1f), fill = INK, stroke = NONE),
                part("M6 9L4 7.6M26 9L28 7.6M5.6 13.6H3.4M26.4 13.6H28.6", stroke = YELLOW, width = 1.8f),
            ),
            court = Sign(
                "the lane",
                part("M9 5H23L28 27H4Z", fill = 0xFFd79a5cL),
                part("M16 5V27M12.6 5L10 27M19.4 5L22 27", stroke = WOOD, width = 1.2f),
                part("M16 17L14.6 20H17.4Z", fill = INK, stroke = NONE),
            ),
            settings = Sign(
                "the rented shoes",
                part("M4 12H12L17 17L26 19C28.6 19.6 28.6 24 27 24H4Z", fill = 0xFF1fb5b0L),
                part("M12 12L17 17L14 20H4V24H12", fill = 0xFFe0457bL),
                part("M4 25.6H28", width = 2.4f),
                part("M13.6 15.4L15.6 13.4M16 17.4L18 15.4", stroke = WHITE, width = 1.6f),
            ),
            home = 0xFFb3245fL, away = 0xFF0e7c86L,
        )

        private fun pin(x: Float, y: Float) =
            part(around(x, y, 1f, "M-1.8 4C-2.6 -2.4 2.6 -2.4 1.8 4C1.6 8 4 11 3 17L-3 17C-4 11 -1.6 8 -1.8 4Z"), fill = WHITE)

        /** The path [d], drawn about (0, 0) with a radius of 1, at ([x], [y]) with a radius of [r]; it has only commands with whole points. */
        private fun around(x: Float, y: Float, r: Float, d: String): String =
            POINT.replace(d) { "${x + r * it.groupValues[1].toFloat()} ${y + r * it.groupValues[2].toFloat()}" }
    }
}
