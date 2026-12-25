package com.indagium.ui.holiday

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned

/** Bounds in root pixels of visible tabs and tiles on which a seasonal decoration may land. */
internal class HolidayLandingAreas {
    private val rectangles = LinkedHashMap<Any, Rect>()
    var version by mutableIntStateOf(0)
        private set

    fun set(key: Any, rect: Rect) {
        if (rect.isEmpty) remove(key) else if (rectangles.put(key, rect) != rect) version++
    }

    fun remove(key: Any) { if (rectangles.remove(key) != null) version++ }

    fun bounds(): List<Rect> = rectangles.values.toList()

    private val controls = LinkedHashMap<Any, Rect>()

    /** Controls in the tab bar nothing lands on, but which an interactive theme's toys must leave alone. */
    fun blocked(): List<Rect> = controls.values.toList()

    fun block(key: Any, rect: Rect?) {
        if (rect == null) controls.remove(key) else controls[key] = rect
    }
}

internal val LocalHolidayLandingAreas = staticCompositionLocalOf<HolidayLandingAreas?> { null }

@Composable
internal fun Modifier.holidayLandingAnchor(): Modifier {
    val holder = LocalHolidayLandingAreas.current ?: return this
    val look = LocalHoliday.current
    val active = look?.theme?.play != null || look?.effects?.activeEffects?.any { it is HolidayLandingEffect } == true
    if (!active) return this
    val key = remember { Any() }
    DisposableEffect(holder, key) { onDispose { holder.remove(key) } }
    return onGloballyPositioned { holder.set(key, it.boundsInRoot()) }
}

/** Keeps an interactive theme's toys from taking the presses meant for this control. */
@Composable
internal fun Modifier.playBlocked(): Modifier {
    val holder = LocalHolidayLandingAreas.current ?: return this
    if (LocalHoliday.current?.theme?.play == null) return this
    val key = remember { Any() }
    DisposableEffect(holder, key) { onDispose { holder.block(key, null) } }
    return onGloballyPositioned { holder.block(key, it.boundsInRoot()) }
}
