// Generated from the design canvas's icon kit (circles, ellipses, rectangles and group transforms baked into paths).
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Color
import com.indagium.ui.holiday.*

/** The Keys kit: the sailboat, the postcard and the treasure chest. */
internal object TraceKeysIcons : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::traceKeysIconsSpec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")
}

// A table of vector art: each colour is one path, so the function is long by its data, not its logic.
@Suppress("LongMethod")
private fun traceKeysIconsSpec(id: ToolbarIconId): IconSpec = when (id) {
    ToolbarIconId.NEW -> IconSpec(
        "New tab",
        "set sail",
        1.4f,
        listOf(
            part(
                "M5 22h22l-3 5H8z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16 4v18",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M16.6 5c4 4 7 10 8 15h-8z",
                fill = 0xFF2fd1d1L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M15.4 8c-3 4-5 8-6 12h6z",
                fill = 0xFFf2d48aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M3 29c2-1 4-1 6 0s4 1 6 0 4-1 6 0 4 1 6 0",
                fill = NONE, stroke = 0xFF0b8a9aL, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.FILTERS -> IconSpec(
        "Filters",
        "a funnel with an umbrella",
        1.4f,
        listOf(
            part(
                "M4.5 7h21L15 18.4z",
                fill = 0xFFffd0e0L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 10h14L15 17.2z",
                fill = 0xFFff5c9dL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M15 18.4V27M10 27.5h10",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M19 7.2c.4-3.8 5.4-5.6 9-3z",
                fill = 0xFF2ee6c9L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M23.6 4.6L20 12",
                fill = NONE, stroke = OUTLINE, width = 1.1f,
            ),
            part(
                "M8.5 8.6A2 2 0 1 0 12.5 8.6A2 2 0 1 0 8.5 8.6Z",
                fill = 0xFFe8463cL, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.NOTES -> IconSpec(
        "Notes",
        "write home",
        1.4f,
        listOf(
            part(
                "M5.1 7H26.9A1.6 1.6 0 0 1 28.5 8.6V23.4A1.6 1.6 0 0 1 26.9 25H5.1A1.6 1.6 0 0 1 3.5 23.4V8.6A1.6 1.6 0 0 1 5.1 7Z",
                fill = 0xFFfffdf6L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M21 10H26V16H21Z",
                fill = 0xFF2fd1d1L, stroke = 0xFFe8463cL, width = 1f,
            ),
            part(
                "M7 12h9M7 15.5h9M7 19h6",
                fill = NONE, stroke = 0xFF9aa6b2L, width = 1.1f,
            ),
            part(
                "M18.6 10v12",
                fill = NONE, stroke = 0xFFc9d2dcL, width = 0.9f,
            ),
        ),
    )
    ToolbarIconId.AI -> IconSpec(
        "AI",
        "a guiding light",
        1.4f,
        listOf(
            part(
                "M12.6 28l2-17h2.8l2 17z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.4 21.6h5.2M14 16.6h4",
                fill = NONE, stroke = 0xFFe8463cL, width = 2.2f,
            ),
            part(
                "M13.6 11V8h4.8v3",
                fill = 0xFF2fd1d1L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13 8l3-3.6 3 3.6z",
                fill = 0xFFe8463cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M19.6 8.6l7-2.6M19.6 10l7 2",
                fill = NONE, stroke = 0xFFf2c14eL, width = 1.4f,
            ),
            part(
                "M8 28h16",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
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
                fill = 0xFFff8a6aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 14H19A2 2 0 0 1 21 16V24A2 2 0 0 1 19 26H6A2 2 0 0 1 4 24V16A2 2 0 0 1 6 14Z",
                fill = 0xFF2fd1d1L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M4.8 9.4A4 4 0 1 0 12.8 9.4A4 4 0 1 0 4.8 9.4Z",
                fill = 0xFFf2d48aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.6 9.8A3.4 3.4 0 1 0 20.4 9.8A3.4 3.4 0 1 0 13.6 9.8Z",
                fill = 0xFFf2d48aL, stroke = OUTLINE, width = 1.4f,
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
        "two of a kind",
        1.4f,
        listOf(
            part(
                "M5 28c3-2.4 19-2.4 22 0z",
                fill = 0xFFf2d48aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M11 27c0-6 1-11 3-15M20 27c0-5-1-9-3-12",
                fill = NONE, stroke = 0xFFa0603cL, width = 2.2f,
            ),
            part(
                "M14 12c-3-3-8-3-10 0 3-.6 6-.4 10 0zM14 12c1-4 6-6 9-4-3 0-6 2-9 4zM14 12c-2 1-4 4-4 7 1-3 2.4-5 4-7z",
                fill = 0xFF3f8a5cL, stroke = OUTLINE, width = 1f,
            ),
            part(
                "M17 15c3-2 7-2 9 1-3-.6-6-.6-9-1zM17 15c-1-3-4-5-7-4 3 1 5 2 7 4z",
                fill = 0xFF3f8a5cL, stroke = OUTLINE, width = 1f,
            ),
        ),
    )
    ToolbarIconId.CASES -> IconSpec(
        "Cases",
        "look under the surface",
        1.4f,
        listOf(
            part(
                "M6 12h15a3 3 0 0 1 3 3v3a3 3 0 0 1-3 3h-3.4l-2-2.4h-3.2l-2 2.4H6a3 3 0 0 1-3-3v-3a3 3 0 0 1 3-3z",
                fill = 0xFFbfeef0L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 15h3M16 15h3",
                fill = NONE, stroke = 0xFFffffffL, width = 1.4f,
            ),
            part(
                "M24 16c3 0 4.6-2 4.6-5V4",
                fill = NONE, stroke = 0xFFf28c38L, width = 2.6f,
            ),
            part(
                "M8.4 26A1.6 1.6 0 1 0 11.6 26A1.6 1.6 0 1 0 8.4 26Z",
                fill = NONE, stroke = 0xFF2fd1d1L, width = 1f,
            ),
            part(
                "M13 28.4A1 1 0 1 0 15 28.4A1 1 0 1 0 13 28.4Z",
                fill = NONE, stroke = 0xFF2fd1d1L, width = 1f,
            ),
        ),
    )
    ToolbarIconId.OPEN -> IconSpec(
        "Open file",
        "open the chest",
        1.4f,
        listOf(
            part(
                "M5 16h22v10a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2z",
                fill = 0xFFa0603cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M5 16c0-5 4-8 11-8s11 3 11 8z",
                fill = 0xFFc07a44L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 16c2-3 14-3 16 0",
                fill = 0xFFf2c14eL, stroke = 0xFFc9952aL, width = 1.4f,
            ),
            part(
                "M10 9.4V28M22 9.4V28",
                fill = NONE, stroke = 0xFFf2c14eL, width = 1.6f,
            ),
            part(
                "M15 18H17A0.6 0.6 0 0 1 17.6 18.6V21.4A0.6 0.6 0 0 1 17 22H15A0.6 0.6 0 0 1 14.4 21.4V18.6A0.6 0.6 0 0 1 15 18Z",
                fill = 0xFFf2c14eL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M26 4.6v3.4M24.3 6.3h3.4",
                fill = NONE, stroke = 0xFFf2c14eL, width = 1.2f,
            ),
        ),
    )
    ToolbarIconId.LAYOUT -> IconSpec(
        "Layout",
        "island by island",
        1.4f,
        listOf(
            part(
                "M4.6 7c4-2 18-2 22.8 0v18c-4.8-2-18.8-2-22.8 0z",
                fill = 0xFFf6e6c2L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 12c2-2 5-2 6 0s-1 4-3 4-4-2-3-4zM18 18c2-1.4 5-1 5 1s-3 3-5 2-1.6-2-0-3z",
                fill = 0xFF3f8a5cL, stroke = OUTLINE, width = 1f,
            ),
            part(
                "M11 16c2 3 5 4 8 3",
                fill = NONE, stroke = 0xFFe8463cL, width = 1.3f,
            ),
            part(
                "M21.6 9l2.6 2.6M24.2 9l-2.6 2.6",
                fill = NONE, stroke = 0xFFe8463cL, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.SETTINGS -> IconSpec(
        "Settings",
        "take the helm",
        1.4f,
        listOf(
            part(
                "M8 16A8 8 0 1 0 24 16A8 8 0 1 0 8 16Z",
                fill = NONE, stroke = 0xFFa0603cL, width = 2.6f,
            ),
            part(
                "M19.0 16.0L29.0 16.0",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M27.5 16A1.5 1.5 0 1 0 30.5 16A1.5 1.5 0 1 0 27.5 16Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M18.1 18.1L25.2 25.2",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M23.7 25.2A1.5 1.5 0 1 0 26.7 25.2A1.5 1.5 0 1 0 23.7 25.2Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M16.0 19.0L16.0 29.0",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M14.5 29A1.5 1.5 0 1 0 17.5 29A1.5 1.5 0 1 0 14.5 29Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M13.9 18.1L6.8 25.2",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M5.3 25.2A1.5 1.5 0 1 0 8.3 25.2A1.5 1.5 0 1 0 5.3 25.2Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M13.0 16.0L3.0 16.0",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M1.5 16A1.5 1.5 0 1 0 4.5 16A1.5 1.5 0 1 0 1.5 16Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M13.9 13.9L6.8 6.8",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M5.3 6.8A1.5 1.5 0 1 0 8.3 6.8A1.5 1.5 0 1 0 5.3 6.8Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M16.0 13.0L16.0 3.0",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M14.5 3A1.5 1.5 0 1 0 17.5 3A1.5 1.5 0 1 0 14.5 3Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M18.1 13.9L25.2 6.8",
                fill = NONE, stroke = 0xFFa0603cL, width = 1.8f,
            ),
            part(
                "M23.7 6.8A1.5 1.5 0 1 0 26.7 6.8A1.5 1.5 0 1 0 23.7 6.8Z",
                fill = 0xFFa0603cL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M13.2 16A2.8 2.8 0 1 0 18.8 16A2.8 2.8 0 1 0 13.2 16Z",
                fill = 0xFFf2c14eL, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
}
