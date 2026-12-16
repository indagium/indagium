// Generated from the design canvas's icon kit (circles, ellipses, rectangles and group transforms baked into paths).
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Color
import com.indagium.ui.holiday.*

/** The sunset coast kit: car keys, cocktails and the city map. */
internal object TraceCoastIcons : HolidayIconSet {
    override fun icons(outline: Color): Map<ToolbarIconId, HolidayIcon> = holidayIconMap(outline, ::traceCoastIconsSpec)

    override fun findIcon(outline: Color): HolidayIcon = icons(outline).getValue(ToolbarIconId.CASES).copy(name = "Find")
}

// A table of vector art: each colour is one path, so the function is long by its data, not its logic.
@Suppress("LongMethod")
private fun traceCoastIconsSpec(id: ToolbarIconId): IconSpec = when (id) {
    ToolbarIconId.NEW -> IconSpec(
        "New tab",
        "a new ride",
        1.4f,
        listOf(
            part(
                "M5.1 6.5A3.4 3.4 0 1 0 11.9 6.5A3.4 3.4 0 1 0 5.1 6.5Z",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M10 8H13A5 5 0 0 1 18 13V18A5 5 0 0 1 13 23H10A5 5 0 0 1 5 18V13A5 5 0 0 1 10 8Z",
                fill = 0xFFff5c9dL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M9.7 13A1.8 1.8 0 1 0 13.3 13A1.8 1.8 0 1 0 9.7 13Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M9.4 18h4.2",
                fill = NONE, stroke = 0xFFffffffL, width = 1.3f,
            ),
            part(
                "M16 20l10 9",
                fill = NONE, stroke = OUTLINE, width = 2.4f,
            ),
            part(
                "M21.6 25l2.2-2.4M24.4 27.6l2.2-2.4",
                fill = NONE, stroke = OUTLINE, width = 1.6f,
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
        "jot it on the phone",
        1.4f,
        listOf(
            part(
                "M11.5 3.5H20.5A3 3 0 0 1 23.5 6.5V25.5A3 3 0 0 1 20.5 28.5H11.5A3 3 0 0 1 8.5 25.5V6.5A3 3 0 0 1 11.5 3.5Z",
                fill = 0xFF2a1f3fL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M11.6 7H20.4A1 1 0 0 1 21.4 8V22.4A1 1 0 0 1 20.4 23.4H11.6A1 1 0 0 1 10.6 22.4V8A1 1 0 0 1 11.6 7Z",
                fill = 0xFFffd6e4L, stroke = NONE, width = 1.4f,
            ),
            part(
                "M12.6 11h6.8M12.6 14.4h6.8M12.6 17.8h4.4",
                fill = NONE, stroke = 0xFFc8186aL, width = 1.2f,
            ),
            part(
                "M14.4 26h3.2",
                fill = NONE, stroke = 0xFFffffffL, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.AI -> IconSpec(
        "AI",
        "it talks back",
        1.4f,
        listOf(
            part(
                "M10.4 28.4c1.6-5 2.6-10.4 3.6-17",
                fill = NONE, stroke = 0xFFf2c14eL, width = 3f,
            ),
            part(
                "M11 14c0-6 4-10.4 9-10.4 3 0 5.4 2 5.4 5 0 2-1.8 3.2-4 3.2l-1.6 6c-1 4-3.2 7.2-6.4 8.2-2.4-3-2.4-8-2.4-12z",
                fill = 0xFFe8463cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13 15c2.4 4 3 8 1.4 12 3.2-1 5.4-5 5-9.4z",
                fill = 0xFF2ee6c9L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M25.4 8.6c2.2 0 3.2 2.2 2 4.2l-2.4-1.2z",
                fill = 0xFFf2c14eL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M19.1 7.8A1.5 1.5 0 1 0 22.1 7.8A1.5 1.5 0 1 0 19.1 7.8Z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M20.2 7.8A0.7 0.7 0 1 0 21.6 7.8A0.7 0.7 0 1 0 20.2 7.8Z",
                fill = 0xFF1d1030L, stroke = NONE, width = 1.4f,
            ),
            part(
                "M22.6 17.6h6.6v4.4h-3.2l-2.4 2.2v-2.2h-1z",
                fill = 0xFFffffffL, stroke = OUTLINE, width = 1.4f,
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
                fill = 0xFFffd36bL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6 14H19A2 2 0 0 1 21 16V24A2 2 0 0 1 19 26H6A2 2 0 0 1 4 24V16A2 2 0 0 1 6 14Z",
                fill = 0xFFff5c9dL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M4.8 9.4A4 4 0 1 0 12.8 9.4A4 4 0 1 0 4.8 9.4Z",
                fill = 0xFF2ee6c9L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M13.6 9.8A3.4 3.4 0 1 0 20.4 9.8A3.4 3.4 0 1 0 13.6 9.8Z",
                fill = 0xFF2ee6c9L, stroke = OUTLINE, width = 1.4f,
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
        "the blip on the minimap",
        1.4f,
        listOf(
            part(
                "M4 16A12 12 0 1 0 28 16A12 12 0 1 0 4 16Z",
                fill = 0xFF12343aL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M8 16A8 8 0 1 0 24 16A8 8 0 1 0 8 16Z",
                fill = NONE, stroke = 0xFF2ee6c9L, width = 1f,
            ),
            part(
                "M12 16A4 4 0 1 0 20 16A4 4 0 1 0 12 16Z",
                fill = NONE, stroke = 0xFF2ee6c9L, width = 1f,
            ),
            part(
                "M16 16l9.4-6",
                fill = NONE, stroke = 0xFF2ee6c9L, width = 1.6f,
            ),
            part(
                "M19.4 21A2 2 0 1 0 23.4 21A2 2 0 1 0 19.4 21Z",
                fill = 0xFFff5c9dL, stroke = NONE, width = 1.4f,
            ),
            part(
                "M16 13.6l1.6 3.6-1.6-.8-1.6.8z",
                fill = 0xFFffffffL, stroke = NONE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.OPEN -> IconSpec(
        "Open file",
        "open the case",
        1.4f,
        listOf(
            part(
                "M12 10V7a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v3",
                fill = NONE, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M6.1 10H25.9A2.6 2.6 0 0 1 28.5 12.6V23.9A2.6 2.6 0 0 1 25.9 26.5H6.1A2.6 2.6 0 0 1 3.5 23.9V12.6A2.6 2.6 0 0 1 6.1 10Z",
                fill = 0xFFa0603cL, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M3.5 16.4h25",
                fill = NONE, stroke = 0xFF5a3a26L, width = 1.4f,
            ),
            part(
                "M14.6 14.2H17.4A1 1 0 0 1 18.4 15.2V17.8A1 1 0 0 1 17.4 18.8H14.6A1 1 0 0 1 13.6 17.8V15.2A1 1 0 0 1 14.6 14.2Z",
                fill = 0xFFffd36bL, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.LAYOUT -> IconSpec(
        "Layout",
        "the map, block by block",
        1.4f,
        listOf(
            part(
                "M4 7.4l8-3.2 8 3.2 8-3.2v21.2l-8 3.2-8-3.2-8 3.2z",
                fill = 0xFFbfeee6L, stroke = OUTLINE, width = 1.4f,
            ),
            part(
                "M12 4.2v21.2M20 7.4v21.2",
                fill = NONE, stroke = 0xFF5fb3a8L, width = 1.4f,
            ),
            part(
                "M6 21c4-2.4 6 2 10 0s6-6.4 10-4.4",
                fill = NONE, stroke = 0xFFff5c9dL, width = 1.6f,
            ),
            part(
                "M22.2 10.4a2.6 2.6 0 1 1 5.2 0c0 2.2-2.6 4.4-2.6 4.4s-2.6-2.2-2.6-4.4z",
                fill = 0xFFff5c9dL, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
    ToolbarIconId.SETTINGS -> IconSpec(
        "Settings",
        "take the wheel",
        1.4f,
        listOf(
            part(
                "M4.6 16A11.4 11.4 0 1 0 27.4 16A11.4 11.4 0 1 0 4.6 16Z",
                fill = NONE, stroke = OUTLINE, width = 3.4f,
            ),
            part(
                "M4.6 16A11.4 11.4 0 1 0 27.4 16A11.4 11.4 0 1 0 4.6 16Z",
                fill = NONE, stroke = 0xFFff5c9dL, width = 1.6f,
            ),
            part(
                "M5.2 14.2c4.4-2.4 17.2-2.4 21.6 0M16 19.4V27",
                fill = NONE, stroke = OUTLINE, width = 2.6f,
            ),
            part(
                "M12.4 16A3.6 3.6 0 1 0 19.6 16A3.6 3.6 0 1 0 12.4 16Z",
                fill = 0xFF2a1f3fL, stroke = OUTLINE, width = 1.4f,
            ),
        ),
    )
}
