// Generated from the design canvas's icon kit (circles, ellipses, rectangles and group transforms baked into paths).
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Color
import com.indagium.ui.holiday.*

/** The violet dusk kit: the speedboat, the flip phone and the dice. */
internal object TraceDuskIcons : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::traceDuskIconsSpec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")
}

// A table of vector art: each colour is one path, so the function is long by its data, not its logic.
@Suppress("LongMethod")
private fun traceDuskIconsSpec(id: ToolbarIconId): IconSpec = when (id) {
    ToolbarIconId.NEW -> IconSpec(
        "New tab",
        "full throttle",
        1.4f,
        listOf(
            part(
                "M3 19l19-3c3-.4 6 1 7.6 3L28 21.6H6z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M5 20.4l22-2.6",
                fill = NONE, stroke = 0xFF9b6bffL, width = 1.8f,
            ),
            part(
                "M16.6 16.4l3-3.4h3.4l1.2 2.6",
                fill = 0xFF8fd8ffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M3 22c-1 2-1 4 1 5M8 24c-1 2 0 3.6 2 4M13 24.6c0 1.6 1 3 2.6 3.4",
                fill = NONE, stroke = 0xFF3fd6c6L, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.FILTERS -> IconSpec(
        "Filters",
        "a funnel of fronds",
        1.4f,
        listOf(
            part(
                "M15 29c0-7 1-13 3-17",
                fill = NONE, stroke = 0xFFff7ab8L, width = 2f,
            ),
            part(
                "M18 12c-4-4-10-4-13-1 4-.6 8 .2 13 1zM18 12c2-5 8-7 12-5-4 .4-8 2-12 5zM18 12c-1-5-5-8-9-8 3 2 6 5 9 8zM18 12" +
                    "c4 1 8 4 9 8-3-3-6-5-9-8z",
                fill = NONE, stroke = 0xFFff7ab8L, width = 1.4f,
            ),
            part(
                "M8 29h16",
                fill = NONE, stroke = 0xFF3fd6c6L, width = 1.8f,
            ),
        ),
    )
    ToolbarIconId.NOTES -> IconSpec(
        "Notes",
        "call it in",
        1.4f,
        listOf(
            part(
                "M21 4.6V1.4",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M10 4h12a2 2 0 0 1 2 2v9H8V6a2 2 0 0 1 2-2z",
                fill = 0xFF9b6bffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M11.6 6.4H20.4A1 1 0 0 1 21.4 7.4V11.8A1 1 0 0 1 20.4 12.8H11.6A1 1 0 0 1 10.6 11.8V7.4A1 1 0 0 1 11.6 6.4Z",
                fill = 0xFF8fd8ffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M8 16h16v10a2 2 0 0 1-2 2H10a2 2 0 0 1-2-2z",
                fill = 0xFF6b4fb8L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M11.1 19.6A0.9 0.9 0 1 0 12.9 19.6A0.9 0.9 0 1 0 11.1 19.6Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M15.1 19.6A0.9 0.9 0 1 0 16.9 19.6A0.9 0.9 0 1 0 15.1 19.6Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M19.1 19.6A0.9 0.9 0 1 0 20.9 19.6A0.9 0.9 0 1 0 19.1 19.6Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M11.1 23A0.9 0.9 0 1 0 12.9 23A0.9 0.9 0 1 0 11.1 23Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M15.1 23A0.9 0.9 0 1 0 16.9 23A0.9 0.9 0 1 0 15.1 23Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M19.1 23A0.9 0.9 0 1 0 20.9 23A0.9 0.9 0 1 0 19.1 23Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.AI -> IconSpec(
        "AI",
        "watching from the water",
        1.4f,
        listOf(
            part(
                "M3 25c3-2 5-2 8 0s5 2 8 0 5-2 8 0 3 1.4 3 1.4",
                fill = NONE, stroke = 0xFF3fd6c6L, width = 1.4f,
            ),
            part(
                "M4 21c6-3 18-4 25-1 1 1 0 2.4-1 2.6-8 .6-17 .4-24-1.6z",
                fill = 0xFF5f8f4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M7.2 17A3.4 3.4 0 1 0 14 17A3.4 3.4 0 1 0 7.2 17Z",
                fill = 0xFF5f8f4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.2 16.4A3.4 3.4 0 1 0 20 16.4A3.4 3.4 0 1 0 13.2 16.4Z",
                fill = 0xFF5f8f4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8.8 16.6A1.8 1.3 0 1 0 12.4 16.6A1.8 1.3 0 1 0 8.8 16.6Z",
                fill = 0xFFffc93cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M14.8 16A1.8 1.3 0 1 0 18.4 16A1.8 1.3 0 1 0 14.8 16Z",
                fill = 0xFFffc93cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M10.6 15.6v2M16.6 15v2",
                fill = NONE, stroke = OUTLINE, width = 1f,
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
                fill = 0xFFff7ab8L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 14H19A2 2 0 0 1 21 16V24A2 2 0 0 1 19 26H6A2 2 0 0 1 4 24V16A2 2 0 0 1 6 14Z",
                fill = 0xFF9b6bffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M4.8 9.4A4 4 0 1 0 12.8 9.4A4 4 0 1 0 4.8 9.4Z",
                fill = 0xFFffc93cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.6 9.8A3.4 3.4 0 1 0 20.4 9.8A3.4 3.4 0 1 0 13.6 9.8Z",
                fill = 0xFFffc93cL, stroke = OUTLINE, width = 1.4f,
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
                "M3.6 13l9.4-3 3 9.4-9.4 3z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16.6 7.4l10 2-2 10-10-2z",
                fill = 0xFFffc93cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6.6 14.6A1 1 0 1 0 8.6 14.6A1 1 0 1 0 6.6 14.6Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
            part(
                "M10.6 18.4A1 1 0 1 0 12.6 18.4A1 1 0 1 0 10.6 18.4Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
            part(
                "M17.6 11A1 1 0 1 0 19.6 11A1 1 0 1 0 17.6 11Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
            part(
                "M21.6 12A1 1 0 1 0 23.6 12A1 1 0 1 0 21.6 12Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
            part(
                "M19.6 16A1 1 0 1 0 21.6 16A1 1 0 1 0 19.6 16Z",
                fill = OUTLINE, stroke = NONE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.CASES -> IconSpec(
        "Cases",
        "sweep the searchlight",
        1.4f,
        listOf(
            part(
                "M14 12.6L30 4v15z",
                fill = 0x8Cffc93cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M5.6 14A5.4 5.4 0 1 0 16.4 14A5.4 5.4 0 1 0 5.6 14Z",
                fill = 0xFF2b1f4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M9 13.4A3 3 0 1 0 15 13.4A3 3 0 1 0 9 13.4Z",
                fill = 0xFFfff4ccL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M11 19.4V27M6 28h10",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.OPEN -> IconSpec(
        "Open file",
        "unzip the bag",
        1.4f,
        listOf(
            part(
                "M11 10c0-4 10-4 10 0",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M5 13c0-2 2-3 4-3h14c2 0 4 1 4 3v11c0 2-2 3-4 3H9c-2 0-4-1-4-3z",
                fill = 0xFF2b1f4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M7 13.6h18",
                fill = NONE, stroke = 0xFFffc93cL, width = 1.4f,
            ),
            part(
                "M5 20h22",
                fill = NONE, stroke = 0xFFff7ab8L, width = 2f,
            ),
        ),
    )
    ToolbarIconId.LAYOUT -> IconSpec(
        "Layout",
        "panel by panel",
        1.4f,
        listOf(
            part(
                "M4 4.6h11v10H4z",
                fill = 0xFFffc93cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M17 4.6h11v6.4H17z",
                fill = 0xFFff7ab8L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M17 13h11v14.4H17z",
                fill = 0xFF9b6bffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M4 16.6h11v10.8H4z",
                fill = 0xFF3fd6c6L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M22.4 17v5.4M22.4 24.6v.4",
                fill = NONE, stroke = 0xFFffffffL, width = 2f,
            ),
        ),
    )
    ToolbarIconId.SETTINGS -> IconSpec(
        "Settings",
        "tune it up",
        1.4f,
        listOf(
            part(
                "M5 22a11 11 0 0 1 3.2-7.8",
                fill = NONE, stroke = 0xFF3fd6c6L, width = 3.2f,
            ),
            part(
                "M8.2 14.2a11 11 0 0 1 15.6 0",
                fill = NONE, stroke = 0xFFffc93cL, width = 3.2f,
            ),
            part(
                "M23.8 14.2A11 11 0 0 1 27 22",
                fill = NONE, stroke = 0xFFff7ab8L, width = 3.2f,
            ),
            part(
                "M16 22l7-8",
                fill = NONE, stroke = OUTLINE, width = 2f,
            ),
            part(
                "M13.8 22A2.2 2.2 0 1 0 18.2 22A2.2 2.2 0 1 0 13.8 22Z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 26.6h20",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
}
