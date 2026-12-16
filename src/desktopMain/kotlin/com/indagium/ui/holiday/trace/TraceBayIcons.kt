// Generated from the design canvas's icon kit (circles, ellipses, rectangles and group transforms baked into paths).
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Color
import com.indagium.ui.holiday.*

/** The Bayside kit: the seaplane, the logbook and the long bridge. */
internal object TraceBayIcons : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::traceBayIconsSpec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")
}

// A table of vector art: each colour is one path, so the function is long by its data, not its logic.
@Suppress("LongMethod")
private fun traceBayIconsSpec(id: ToolbarIconId): IconSpec = when (id) {
    ToolbarIconId.NEW -> IconSpec(
        "New tab",
        "take off",
        1.4f,
        listOf(
            part(
                "M6 15h17.5c2.6 0 4 1.2 4 2.5s-1.4 2.5-4 2.5H9.5z",
                fill = 0xFFf6f2ffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 15L4.4 9.6h3L10.6 15",
                fill = 0xFFb9a6ffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M12 12.6h12",
                fill = NONE, stroke = OUTLINE, width = 2.6f,
            ),
            part(
                "M20 17.4h3",
                fill = NONE, stroke = 0xFF6b55c9L, width = 1.6f,
            ),
            part(
                "M12.6 20l-1 5M21 20l1 5",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 25.4h17c1.4 0 2 .6 1.6 1.4-.4.6-1 1-2 1H9.6z",
                fill = 0xFF8fe3cfL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M28.4 15.6v4",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.FILTERS -> IconSpec(
        "Filters",
        "narrow at the tip",
        1.4f,
        listOf(
            part(
                "M5 9c6-4 16-5 22-1-2 3-3 7-3 11-4 2-8 6-10 10-2-5-6-10-9-13 1-2 1-5 0-7z",
                fill = 0xFFffc2a8L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M9 10.4c2 2 3 5 3.4 8M13.4 9.4c1.4 2.6 2 6 2 9.6M18 9c.6 3 .8 6.6.2 10M22.4 9.4c-.4 3-1 6-2 9",
                fill = NONE, stroke = 0xFFd9785aL, width = 1f,
            ),
            part(
                "M5 9c2 1 2.4 4 2 7",
                fill = NONE, stroke = 0xFFd9785aL, width = 1f,
            ),
        ),
    )
    ToolbarIconId.NOTES -> IconSpec(
        "Notes",
        "the boat's log",
        1.4f,
        listOf(
            part(
                "M6 5h17a3 3 0 0 1 3 3v19H9a3 3 0 0 1-3-3z",
                fill = 0xFF4a5f9aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M9 27a3 3 0 0 1 0-6h17",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 9v8.6M13 11.2h6M11.6 14.4c1 2.2 2.6 3.2 4.4 3.2s3.4-1 4.4-3.2",
                fill = NONE, stroke = 0xFFffd36bL, width = 1.3f,
            ),
        ),
    )
    ToolbarIconId.AI -> IconSpec(
        "AI",
        "knows every fish in the bay",
        1.4f,
        listOf(
            part(
                "M9.6 15c-1 4-.4 9 1.6 13",
                fill = NONE, stroke = OUTLINE, width = 5f,
            ),
            part(
                "M9.6 15c-1 4-.4 9 1.6 13",
                fill = NONE, stroke = 0xFFf6f2e6L, width = 3f,
            ),
            part(
                "M5.6 10.6A5.4 5.4 0 1 0 16.4 10.6A5.4 5.4 0 1 0 5.6 10.6Z",
                fill = 0xFFf6f2e6L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M15.6 8.6l13 5.6-1 1.6-12-3.4z",
                fill = 0xFFecca8aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M15.6 12.4c4 1.6 8 2.6 11.6 3.2-2 3.4-8 4-11 1z",
                fill = 0xFFe0955cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M10.9 9.6A1.1 1.1 0 1 0 13.1 9.6A1.1 1.1 0 1 0 10.9 9.6Z",
                fill = 0xFF1d1030L, stroke = NONE, width = 1.4f,
            ),
            part(
                "M6 7.4c0-3 2.4-5 5-5s5 2 5 5z",
                fill = 0xFF8fe3cfL, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.VIDEO -> IconSpec(
        "Video",
        "roll the tape",
        1.4f,
        listOf(
            part(
                "M21 17.4l7-3.6v11.4l-7-3.6z",
                fill = 0xFFffc2a8L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 14H19A2 2 0 0 1 21 16V24A2 2 0 0 1 19 26H6A2 2 0 0 1 4 24V16A2 2 0 0 1 6 14Z",
                fill = 0xFFb9a6ffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M4.8 9.4A4 4 0 1 0 12.8 9.4A4 4 0 1 0 4.8 9.4Z",
                fill = 0xFF8fe3cfL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.6 9.8A3.4 3.4 0 1 0 20.4 9.8A3.4 3.4 0 1 0 13.6 9.8Z",
                fill = 0xFF8fe3cfL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M7.8 9.4A1 1 0 1 0 9.8 9.4A1 1 0 1 0 7.8 9.4Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
            part(
                "M16.1 9.8A0.9 0.9 0 1 0 17.9 9.8A0.9 0.9 0 1 0 16.1 9.8Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
            part(
                "M7 22.6h5",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.COMPARE -> IconSpec(
        "Compare",
        "a pair",
        1.4f,
        listOf(
            part(
                "M8 4.5c3-.6 5.6 1.4 5.4 5.4l-.6 15c-.1 2.2-2 3.4-4.2 3.2-2-.2-3.6-1.4-3.8-3.6L4 10.4C3.8 7 5.2 5 8 4.5z",
                fill = 0xFFff5c9dL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M23 4.5c-3-.6-5.6 1.4-5.4 5.4l.6 15c.1 2.2 2 3.4 4.2 3.2 2-.2 3.6-1.4 3.8-3.6L27 10.4C27.2 7 25.8 5 23 4.5z",
                fill = 0xFF2ee6c9L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M5 14l3.8-4.6 3.8 4.6M18.4 14l3.8-4.6 3.8 4.6",
                fill = NONE, stroke = 0xFFffffffL, width = 1.8f,
            ),
        ),
    )
    ToolbarIconId.CASES -> IconSpec(
        "Cases",
        "scan the water",
        1.4f,
        listOf(
            part(
                "M4.6 21.4l16-10 2.6 4.2-16 10z",
                fill = 0xFFc8a46aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M9.6 18.2l2.6 4.2M15 14.8l2.6 4.2",
                fill = NONE, stroke = 0xFF7a5a30L, width = 1.4f,
            ),
            part(
                "M20.6 11.4l3-2 3.4 5.4-3 2z",
                fill = 0xFF8fe3cfL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M27 3.6v4M25 5.6h4",
                fill = NONE, stroke = 0xFFb9a6ffL, width = 1.2f,
            ),
        ),
    )
    ToolbarIconId.OPEN -> IconSpec(
        "Open file",
        "open the tackle box",
        1.4f,
        listOf(
            part(
                "M4 14h24v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z",
                fill = 0xFF3fb89fL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M5 14l3-5h16l3 5",
                fill = 0xFF8fe3cfL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M12 9V6.4h8V9",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M14.6 17H17.4A0.6 0.6 0 0 1 18 17.6V19.8A0.6 0.6 0 0 1 17.4 20.4H14.6A0.6 0.6 0 0 1 14 19.8V17.6A0.6 0.6 0 0 1 14.6 17Z",
                fill = 0xFFffd36bL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M10 11.6h4M18 11.6h4",
                fill = NONE, stroke = 0xFFff8a5cL, width = 1.8f,
            ),
        ),
    )
    ToolbarIconId.LAYOUT -> IconSpec(
        "Layout",
        "spans and piers",
        1.4f,
        listOf(
            part(
                "M10 6.6h6v3.4h-6zM16 7.6h2.4l1.2 2.4H16z",
                fill = 0xFFff9cc0L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M3 10.4h26v3H3z",
                fill = 0xFFf2d3e0L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 13.4V26M16 13.4V26M24 13.4V26",
                fill = NONE, stroke = OUTLINE, width = 2.4f,
            ),
            part(
                "M3 27.4c2-1.4 4-1.4 6 0s4 1.4 6 0 4-1.4 6 0 4 1.4 6 0",
                fill = NONE, stroke = 0xFF1f9c8aL, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.SETTINGS -> IconSpec(
        "Settings",
        "tie it down",
        1.4f,
        listOf(
            part(
                "M5 15.6c3 .6 6 1.2 11 1.2s8-.6 11-1.2c.4 1.6-.4 3-2 3.4H7c-1.6-.4-2.4-1.8-2-3.4z",
                fill = 0xFFb8c8d6L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M12.6 19v4M19.4 19v4M9 23h14",
                fill = NONE, stroke = OUTLINE, width = 2f,
            ),
            part(
                "M6 27c3-2 6 2 10 0s7-2 10 0",
                fill = NONE, stroke = 0xFFe0b874L, width = 2.2f,
            ),
        ),
    )
}
