// Generated from the design canvas's icon kit (circles, ellipses, rectangles and group transforms baked into paths).
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Color
import com.indagium.ui.holiday.*

/** The state park kit: the tent, the field guide and the trail map. */
internal object TraceParkIcons : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::traceParkIconsSpec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")
}

// A table of vector art: each colour is one path, so the function is long by its data, not its logic.
@Suppress("LongMethod")
private fun traceParkIconsSpec(id: ToolbarIconId): IconSpec = when (id) {
    ToolbarIconId.NEW -> IconSpec(
        "New tab",
        "pitch a new one",
        1.4f,
        listOf(
            part(
                "M4 27L16 6l12 21z",
                fill = 0xFFe8902cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 13l-5 14h10z",
                fill = 0xFF6b3a14L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 6V3.6M2.6 27h26.8",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M26 6.6v3.4M24.3 8.3h3.4",
                fill = NONE, stroke = 0xFFf2c14eL, width = 1.2f,
            ),
        ),
    )
    ToolbarIconId.FILTERS -> IconSpec(
        "Filters",
        "a funnel of needles",
        1.4f,
        listOf(
            part(
                "M16 3l6 8h-3.4l5 7h-4l5.4 7H7l5.4-7h-4l5-7H10z",
                fill = 0xFF3f7a4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M14.6 25h2.8v4h-2.8z",
                fill = 0xFF8a6040L, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.NOTES -> IconSpec(
        "Notes",
        "field notes",
        1.4f,
        listOf(
            part(
                "M5 6h18a3 3 0 0 1 3 3v19H8a3 3 0 0 1-3-3z",
                fill = 0xFF6f7a3aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 28a3 3 0 0 1 0-6h18",
                fill = 0xFFfff8dcL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M15.6 9.6c4.4 1 5.6 6.2 0 9.6-5.6-3.4-4.4-8.6 0-9.6zM15.6 10.6v10",
                fill = 0xFFf3e6b5L, stroke = OUTLINE, width = 1.1f,
            ),
        ),
    )
    ToolbarIconId.AI -> IconSpec(
        "AI",
        "stories by the fire",
        1.4f,
        listOf(
            part(
                "M6.6 27l18.8-5M6.6 22l18.8 5",
                fill = NONE, stroke = 0xFF8a6040L, width = 3f,
            ),
            part(
                "M16 5c4 4 6 8 4 12-1 2-3 3-4 3s-3-1-4-3c-2-4 1-7 2-9 1 2 2 3 2 3 1-2 0-4 0-6z",
                fill = 0xFFe8902cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 12.4c2 2 2.6 4 1.6 6-.4.8-1 1.2-1.6 1.2s-1.2-.4-1.6-1.2c-.8-1.6 0-3.2 1.6-6z",
                fill = 0xFFffd36bL, stroke = OUTLINE, width = 1f,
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
                fill = 0xFFf3e6b5L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 14H19A2 2 0 0 1 21 16V24A2 2 0 0 1 19 26H6A2 2 0 0 1 4 24V16A2 2 0 0 1 6 14Z",
                fill = 0xFFe8902cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M4.8 9.4A4 4 0 1 0 12.8 9.4A4 4 0 1 0 4.8 9.4Z",
                fill = 0xFF6f9a4aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.6 9.8A3.4 3.4 0 1 0 20.4 9.8A3.4 3.4 0 1 0 13.6 9.8Z",
                fill = 0xFF6f9a4aL, stroke = OUTLINE, width = 1.4f,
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
        "left and right",
        1.4f,
        listOf(
            part(
                "M13.32 5.32h5.76v7.2c2.16 0 5.76 1.44 7.92 2.88c1.44 1.01 1.44 2.88 0 2.88H13.32Z",
                fill = 0xFF6b4a2cL, stroke = OUTLINE, width = 1.01f,
            ),
            part(
                "M12.6 18.28h15.12v2.16H12.6Z",
                fill = 0xFF3a3634L, stroke = OUTLINE, width = 1.01f,
            ),
            part(
                "M5.68 10.68h6.24v7.8c2.34 0 6.24 1.56 8.58 3.12c1.56 1.09 1.56 3.12 0 3.12H5.68Z",
                fill = 0xFFa0703fL, stroke = OUTLINE, width = 1.09f,
            ),
            part(
                "M4.9 24.72h16.38v2.34H4.9Z",
                fill = 0xFF3a3634L, stroke = OUTLINE, width = 1.09f,
            ),
            part(
                "M8.49 13.02h3.12M8.49 15.36h3.12M8.49 17.7h3.12",
                fill = NONE, stroke = 0xFFf3e6b5L, width = 1.01f,
            ),
        ),
    )
    ToolbarIconId.CASES -> IconSpec(
        "Cases",
        "spot it",
        1.4f,
        listOf(
            part(
                "M7 7h4v5H7zM21 7h4v5h-4z",
                fill = 0xFF6f7a3aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M5 12h8v13a3 3 0 0 1-3 3H8a3 3 0 0 1-3-3zM19 12h8v13a3 3 0 0 1-3 3h-2a3 3 0 0 1-3-3z",
                fill = 0xFF3f4a2aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13 15.6h6",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6.6 24A2.4 2.4 0 1 0 11.4 24A2.4 2.4 0 1 0 6.6 24Z",
                fill = 0xFF7fb8b4L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M20.6 24A2.4 2.4 0 1 0 25.4 24A2.4 2.4 0 1 0 20.6 24Z",
                fill = 0xFF7fb8b4L, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.OPEN -> IconSpec(
        "Open file",
        "unpack it",
        1.4f,
        listOf(
            part(
                "M9 2.6h14a1.6 1.6 0 0 1 0 3.2H9a1.6 1.6 0 0 1 0-3.2z",
                fill = 0xFF6f7a3aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 11a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v15a2 2 0 0 1-2 2H10a2 2 0 0 1-2-2z",
                fill = 0xFFb8571aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 13c4 2.4 12 2.4 16 0",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M11 18h10v6H11z",
                fill = 0xFF8a3f12L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 14.6v2.6",
                fill = NONE, stroke = 0xFFf3e6b5L, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.LAYOUT -> IconSpec(
        "Layout",
        "trails and junctions",
        1.4f,
        listOf(
            part(
                "M4 7.4l8-3.2 8 3.2 8-3.2v21.2l-8 3.2-8-3.2-8 3.2z",
                fill = 0xFFf3e6b5L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M12 4.2v21.2M20 7.4v21.2",
                fill = NONE, stroke = 0xFFc9b27aL, width = 1.4f,
            ),
            part(
                "M6 12c3-1 5 1 8 0M16 9c3 1 6 0 9-1M6 16c3-1 6 1 9 0",
                fill = NONE, stroke = 0xFFa89060L, width = 0.9f,
            ),
            part(
                "M7 23c3-3 6-1 9-4s5-5 9-5",
                fill = NONE, stroke = 0xFFb8571aL, width = 1.6f,
            ),
            part(
                "M24 19l2.4 4h-4.8z",
                fill = 0xFF3f7a4aL, stroke = OUTLINE, width = 1f,
            ),
        ),
    )
    ToolbarIconId.SETTINGS -> IconSpec(
        "Settings",
        "set your bearings",
        1.4f,
        listOf(
            part(
                "M4 16A12 12 0 1 0 28 16A12 12 0 1 0 4 16Z",
                fill = 0xFFf3e6b5L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 5.6l3 10.4h-6z",
                fill = 0xFFc2321fL, stroke = OUTLINE, width = 1f,
            ),
            part(
                "M13 16h6l-3 10.4z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1f,
            ),
            part(
                "M14.6 16A1.4 1.4 0 1 0 17.4 16A1.4 1.4 0 1 0 14.6 16Z",
                fill = OUTLINE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 2.6v1.6M29.4 16h-1.6M16 29.4v-1.6M2.6 16h1.6",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
}
