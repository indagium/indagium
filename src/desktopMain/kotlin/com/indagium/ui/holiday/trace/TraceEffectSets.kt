// Counts, sizes, periods and offsets are the design canvas' effect schedule (HolidayApp), not tunables.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday.trace

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import com.indagium.ui.holiday.HolidayEffectSpec
import com.indagium.ui.holiday.beer.BubbleInk
import com.indagium.ui.holiday.beer.RisingBubbles
import com.indagium.ui.holiday.hex
import com.indagium.ui.holiday.parsePath
import com.indagium.ui.holiday.snow.span
import com.indagium.ui.holiday.thanksgiving.LeafDrift
import com.indagium.ui.holiday.thanksgiving.spawnGeese
import kotlin.random.Random

// What each Grand Trace pack puts over the window, in the design's order: the falling thing, the things crossing, then fog, searchlights or the siren.
// The window is 1600 x 900 in the design; a sprite's offset from the bottom is 900 less its y there.

private fun lanes(vararg lane: SpriteLane) = lane.toList()

/** Sunset coast: banknotes, a news helicopter along the top and a sports car along the bottom, and the siren glow (off until switched on). */
internal val TRACE_COAST_EFFECTS: List<HolidayEffectSpec> = listOf(
    TraceCash("trace.coast.cash"),
    SpriteFlights(
        "trace.coast.traffic", "Sports car and news helicopter", "traffic",
        lanes(SpriteLane.fromTop(TRACE_HELICOPTER, 30f, 8f, -1f), SpriteLane.fromBottom(TRACE_CAR, 18f, 2f, 34f)),
    ),
    TraceSiren("trace.coast.siren"),
)

/** Bayside: a seaplane and two flocks of pelicans (drawn like the geese of Thanksgiving, in the palette's secondary text colour), and morning haze. */
internal val TRACE_BAY_EFFECTS: List<HolidayEffectSpec> = listOf(
    SpriteFlights(
        "trace.bay.birds", "Seaplane and pelicans", "seaplane",
        lanes(SpriteLane.fromTop(TRACE_SEAPLANE_BAY, 32f, 6f, 6f)),
        companions = { seed, countScale, speedScale ->
            spawnGeese(Random(seed), 2, span(30f, 140f), span(28f, 36f), countScale, speedScale) { dark -> if (dark) BAY_INK_DARK else BAY_INK_LIGHT }
        },
    ),
    TraceFog(
        "trace.bay.haze", "Morning haze over the water", "haze",
        listOf(FogBank(-120f, 800f, 1100f, 130f, 21f, 0f), FogBank(600f, 820f, 1100f, 120f, 26f, 12f)),
        FogInk(hex(0xb9a6ff, .24f), hex(0x9682e1, .2f)),
    ),
)

// The palette's secondary text colour, worked out once rather than per frame.
private val BAY_INK_DARK by lazy { TraceBayTheme.palette(true).ts }
private val BAY_INK_LIGHT by lazy { TraceBayTheme.palette(false).ts }

private val BUBBLE_RING_DARK = hex(0xaaf0f0)
private val BUBBLE_RING_LIGHT = hex(0x0b8a9a)

/** The Keys: bubbles rising from the water, and a seaplane with a speedboat. */
internal val TRACE_KEYS_EFFECTS: List<HolidayEffectSpec> = listOf(
    RisingBubbles(
        "trace.keys.bubbles", 26, 8f,
        BubbleInk(ring = { dark -> if (dark) BUBBLE_RING_DARK else BUBBLE_RING_LIGHT }, strength = { dark -> if (dark) .7f else .5f }),
    ),
    SpriteFlights(
        "trace.keys.craft", "Seaplane and a speedboat", "seaplane",
        lanes(SpriteLane.fromTop(TRACE_SEAPLANE_KEYS, 28f, 14f, 6f), SpriteLane.fromBottom(TRACE_BOAT_KEYS, 16f, 4f, 32f)),
    ),
)

private val PARK_LEAVES: List<Path> by lazy {
    listOf(
        parsePath("M0 -10C6 -7 7 4 0 10C-7 4 -6 -7 0 -10Z"),
        parsePath("M0 -10L3 -4L9 -5L6 1L9 5L2 4L0 10L-2 4L-9 5L-6 1L-9 -5L-3 -4Z"),
    )
}
private val PARK_LEAF_COLOURS = listOf(0xc9762a, 0xe8a33a, 0x7a9a3a, 0x5f8a3a).map { hex(it.toLong()) }

/** State park: falling leaves (the Thanksgiving leaves' motion), a biplane with fireflies rising, and mist in the valley. */
internal val TRACE_PARK_EFFECTS: List<HolidayEffectSpec> = listOf(
    LeafDrift("trace.park.leaves", 22, span(13f, 19f), span(12f, 19f)) { i -> drawPath(PARK_LEAVES[i % 2], PARK_LEAF_COLOURS[i % PARK_LEAF_COLOURS.size]) },
    SpriteFlights(
        "trace.park.biplane", "Biplane and fireflies", "biplane",
        lanes(SpriteLane.fromTop(TRACE_BIPLANE, 36f, 10f, 8f)),
        companions = { seed, countScale, speedScale -> spawnFireflies(Random(seed), 16, countScale, speedScale) },
    ),
    TraceFog(
        "trace.park.mist", "Mist in the valley", "mist",
        listOf(FogBank(-120f, 810f, 1000f, 120f, 20f, 0f), FogBank(640f, 830f, 1000f, 110f, 25f, 11f)),
        // White .28 as the manor's fog, not the design's .5: there the lowest log rows faded out under the two banks.
        FogInk(hex(0xdce6d2, .16f), Color.White.copy(alpha = .28f)),
    ),
)

/** Violet dusk: a speedboat and a gator on the water, searchlights sweeping the sky, and the siren glow (off until switched on). */
internal val TRACE_DUSK_EFFECTS: List<HolidayEffectSpec> = listOf(
    SpriteFlights(
        "trace.dusk.boat", "Speedboat and a gator", "speedboat",
        lanes(SpriteLane.fromBottom(TRACE_BOAT_DUSK, 15f, 3f, 32f), SpriteLane.fromBottom(TRACE_GATOR, 60f, 20f, 22f)),
    ),
    TraceSearchlights(
        "trace.dusk.searchlights", listOf(Beam(260f, 9f, 0f), Beam(1300f, 11f, 5f)),
        lightDark = hex(0xdcc8ff, .16f), lightLight = hex(0x7a3fe0, .1f),
    ),
    TraceSiren("trace.dusk.siren"),
)
