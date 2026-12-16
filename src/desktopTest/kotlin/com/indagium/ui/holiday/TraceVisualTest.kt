// Pixel sizes, times and counts of the renders under test are literal on purpose.
@file:Suppress("MagicNumber")

package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import com.indagium.model.HolidayPack
import com.indagium.model.TabStripPosition
import com.indagium.ui.holiday.trace.Beam
import com.indagium.ui.holiday.trace.CoastTabShape
import com.indagium.ui.holiday.trace.SpriteLane
import com.indagium.ui.holiday.trace.TRACE_BIPLANE
import com.indagium.ui.holiday.trace.TRACE_BOAT_DUSK
import com.indagium.ui.holiday.trace.TRACE_BOAT_KEYS
import com.indagium.ui.holiday.trace.TRACE_CAR
import com.indagium.ui.holiday.trace.TRACE_GATOR
import com.indagium.ui.holiday.trace.TRACE_HELICOPTER
import com.indagium.ui.holiday.trace.TRACE_SEAPLANE_BAY
import com.indagium.ui.holiday.trace.TRACE_SEAPLANE_KEYS
import com.indagium.ui.holiday.trace.TRACE_SPRITE_FOLDER
import com.indagium.ui.holiday.trace.TraceSprite
import com.indagium.ui.holiday.trace.beamAngle
import com.indagium.ui.holiday.trace.fireflyOpacity
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Grand Trace looks paint: pictures, companions, title bars, sprites, effects and the coast's slanted tab. */
class TraceVisualTest {
    private val packs = listOf(
        HolidayPack.GRAND_TRACE, HolidayPack.GRAND_TRACE_BAYSIDE, HolidayPack.GRAND_TRACE_KEYS, HolidayPack.GRAND_TRACE_PARK, HolidayPack.GRAND_TRACE_DUSK,
    )
    private val themes get() = packs.map { HOLIDAY_THEMES.getValue(it) }
    private val arts get() = GENERATED_ARTS.filter { it.folder.startsWith("trace/") }

    private val sprites: Map<String, TraceSprite> = mapOf(
        "helicopter" to TRACE_HELICOPTER, "car" to TRACE_CAR, "seaplane-bay" to TRACE_SEAPLANE_BAY, "seaplane-keys" to TRACE_SEAPLANE_KEYS,
        "boat-keys" to TRACE_BOAT_KEYS, "biplane" to TRACE_BIPLANE, "boat-dusk" to TRACE_BOAT_DUSK, "gator" to TRACE_GATOR,
    )

    private fun picture(theme: HolidayTheme, t: Float, dark: Boolean): ImageBitmap {
        val painter = checkNotNull(theme.picture)
        return renderBitmap(painter.designWidthDp.toInt(), painter.designHeightDp.toInt()) { painter.draw(this, t, dark) }
    }

    private fun companion(theme: HolidayTheme, t: Float, dark: Boolean): ImageBitmap {
        val painter = checkNotNull(theme.companion)
        return renderBitmap(painter.designWidthDp.toInt(), painter.designHeightDp.toInt()) { painter.draw(this, t, dark) }
    }

    private fun scene(theme: HolidayTheme, dark: Boolean, t: Float = HOLIDAY_STILL_TIME, width: Int = 1600): ImageBitmap {
        val painter = checkNotNull(theme.tabScene)
        val layout = painter.layout(Rect(0f, 0f, width.toFloat(), 30f))
        return renderBitmap(width, 30) { painter.drawFrame(this, layout, dark, t) }
    }

    @Test fun everyReferencedResourceExistsParsesAndEveryAnimationClassIsKnown() {
        assertEquals(5, arts.size)
        for (art in arts) {
            val dir = File("src/desktopMain/resources/holiday/${art.folder}")
            val names = dir.listFiles { f -> f.extension == "svg" }.orEmpty().map { it.nameWithoutExtension }.toSet()
            val layers = art.allLayers()
            val referenced = layers.filterIsInstance<HolidayArtLayer.Svg>().map { it.name }.toSet()
            assertTrue(referenced.isNotEmpty() && names.containsAll(referenced), "${art.folder}: missing ${referenced - names}")
            names.forEach { assertNotNull(cachedHolidaySvg(art.folder, it).root, "${art.folder}/$it parses") }
            layers.flatMap { it.anims }.forEach { assertTrue(isHolidayAnimClass(it.cls), "${art.folder}: ${it.cls} has no keyframes") }
        }
        val spriteNames = File("src/desktopMain/resources/holiday/$TRACE_SPRITE_FOLDER").listFiles { f -> f.extension == "svg" }.orEmpty()
            .map { it.nameWithoutExtension }.toSet()
        for ((name, sprite) in sprites) {
            for (layers in listOf(sprite.darkLayers, sprite.lightLayers)) {
                assertTrue(layers.isNotEmpty(), name)
                val referenced = layers.filterIsInstance<HolidayArtLayer.Svg>().map { it.name }
                assertTrue(spriteNames.containsAll(referenced), "$name: ${referenced - spriteNames}")
                referenced.forEach { assertNotNull(cachedHolidaySvg(TRACE_SPRITE_FOLDER, it).root, "$name/$it parses") }
                layers.flatMap { it.anims }.forEach { assertTrue(isHolidayAnimClass(it.cls), "$name: ${it.cls}") }
            }
        }
        // Every file on disk is used by something.
        val used = sprites.values.flatMap { it.darkLayers + it.lightLayers }.filterIsInstance<HolidayArtLayer.Svg>().map { it.name }.toSet()
        assertEquals(spriteNames, used, "no sprite layer is left unused")
    }

    @Test fun everyPictureCompanionAndTitleBarHasInkInBothPalettesAtTheStillPose() {
        for (theme in themes) {
            for (dark in listOf(true, false)) {
                assertTrue(paintedPixels(picture(theme, HOLIDAY_STILL_TIME, dark)) > 2000, "${theme.pack} picture, dark=$dark")
                assertTrue(paintedPixels(companion(theme, HOLIDAY_STILL_TIME, dark)) > 1500, "${theme.pack} companion, dark=$dark")
                assertTrue(paintedPixels(scene(theme, dark)) > 400, "${theme.pack} title bar, dark=$dark")
            }
            assertEquals(300f, checkNotNull(theme.picture).designWidthDp)
            assertEquals(420f, checkNotNull(theme.picture).designHeightDp)
            assertEquals(240f, checkNotNull(theme.companion).designHeightDp)
        }
    }

    @Test fun theStillPoseIsStableAndAMovingFrameDiffersFromIt() {
        for (theme in themes) {
            assertNull(differingBounds(picture(theme, HOLIDAY_STILL_TIME, true), picture(theme, HOLIDAY_STILL_TIME, true)), "${theme.pack} still picture")
            assertNull(differingBounds(companion(theme, HOLIDAY_STILL_TIME, true), companion(theme, HOLIDAY_STILL_TIME, true)), "${theme.pack} still companion")
            assertNotNull(differingBounds(picture(theme, .3f, true), picture(theme, 1.9f, true)), "${theme.pack} picture moves")
            assertNotNull(differingBounds(companion(theme, .3f, true), companion(theme, 1.9f, true)), "${theme.pack} companion moves")
            // The bay's and the park's title bars are still lettering; the others have a lit or swaying part.
            if (theme.pack in listOf(HolidayPack.GRAND_TRACE, HolidayPack.GRAND_TRACE_KEYS, HolidayPack.GRAND_TRACE_DUSK)) {
                assertNotNull(differingBounds(scene(theme, true, .3f), scene(theme, true, 1.9f)), "${theme.pack} title bar moves")
            }
            assertNull(differingBounds(scene(theme, true), scene(theme, true)), "${theme.pack} still title bar")
        }
    }

    @Test fun theTitleBarsStayInsideTheirBandAtNarrowWidths() {
        for (theme in themes) {
            for (width in listOf(300, 700, 1000)) {
                val layout = checkNotNull(theme.tabScene).layout(Rect(0f, 0f, width.toFloat(), 30f))
                assertTrue(layout.elementBounds.all { it.left >= 0f && it.right <= width }, "${theme.pack} at $width")
            }
        }
    }

    private fun sprite(sprite: TraceSprite, t: Float, dark: Boolean) =
        renderBitmap(sprite.widthDp.toInt() + 8, sprite.heightDp.toInt() + 4) { sprite.draw(this, t, dark) }

    @Test fun everySpriteDrawsInBothPalettesAndTheOnesWithRotorsOrLightsMove() {
        for ((name, s) in sprites) {
            for (dark in listOf(true, false)) assertTrue(paintedPixels(sprite(s, 0f, dark)) > 80, "$name dark=$dark")
            if (name != "gator" && name != "car") assertNotNull(differingBounds(sprite(s, 0f, true), sprite(s, 0f, false)), "$name has two palettes")
        }
        for (name in listOf("helicopter", "seaplane-bay", "seaplane-keys", "biplane")) {
            val s = sprites.getValue(name)
            assertNotNull(differingBounds(sprite(s, 0f, true), sprite(s, .06f, true)), "$name's rotor turns")
        }
        // Sprites sit inside their own design size.
        for ((name, s) in sprites) {
            val bounds = renderBitmap(200, 80) { s.draw(this, 0f, true) }.toPixelMap()
            val xs = (0 until 200).filter { x -> (0 until 80).any { y -> bounds[x, y].alpha > 0f } }
            val ys = (0 until 80).filter { y -> (0 until 200).any { x -> bounds[x, y].alpha > 0f } }
            assertTrue(xs.max() <= s.widthDp + 4 && ys.max() <= s.heightDp + 2, "$name stays in ${s.widthDp} x ${s.heightDp}: ${xs.max()}, ${ys.max()}")
        }
    }

    private fun field(theme: HolidayTheme, id: String, seed: Int = 7, countScale: Float = 1f, speed: Float = 1f) =
        (theme.effects.first { it.id == id } as HolidayParticleEffect).spawn(seed, countScale, speed)

    private fun draw(field: HolidayParticleField, t: Float, dark: Boolean = true, w: Int = 800, h: Int = 450) =
        renderBitmap(w, h) { field.draw(this, t, w.toFloat(), h.toFloat(), dark) }

    private fun inkRows(image: ImageBitmap): List<Int> = image.toPixelMap().let { p ->
        (0 until image.height).filter { y -> (0 until image.width).any { x -> p[x, y].alpha > 0f } }
    }

    private val coast get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE)
    private val bay get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_BAYSIDE)
    private val keys get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_KEYS)
    private val park get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_PARK)
    private val dusk get() = HOLIDAY_THEMES.getValue(HolidayPack.GRAND_TRACE_DUSK)

    @Test fun everyEffectDrawsAndMovesAndIsAPureFunctionOfTheClock() {
        for (theme in themes) {
            for (effect in theme.effects) {
                val f = field(theme, effect.id)
                for (dark in listOf(true, false)) {
                    assertTrue((0 until 12).any { paintedPixels(draw(f, it * 1.7f, dark)) > 20 }, "${effect.id} draws, dark=$dark")
                }
                assertNotNull(differingBounds(draw(f, 3f), draw(f, 6.4f)), "${effect.id} moves")
                assertNull(differingBounds(draw(f, 3f), draw(field(theme, effect.id), 3f)), "${effect.id} at the same time is the same frame")
                val nothing = field(theme, effect.id, speed = 0f)
                assertEquals(0, paintedPixels(draw(nothing, 3f)), "${effect.id} draws nothing at speed 0")
            }
        }
    }

    @Test fun cashFallsFromAboveToBelowTheWindowWithoutAnyLettering() {
        val cash = field(coast, "trace.coast.cash")
        val frames = (0 until 40).map { draw(cash, it * .9f) }
        assertTrue(frames.all { paintedPixels(it) > 0 })
        // A note starts above the window and ends below it: ink at both the first rows and the last rows over the run.
        val rows = frames.flatMap { inkRows(it) }
        assertTrue(rows.min() < 15 && rows.max() > 435, "from the top edge to the bottom: ${rows.min()}..${rows.max()}")
        val pixels = frames[3].toPixelMap()
        val greens = (0 until 800).flatMap { x -> (0 until 450).filter { y -> pixels[x, y].alpha > .95f }.map { y -> pixels[x, y] } }
        assertTrue(greens.isNotEmpty() && greens.all { it.green > it.red && it.green > it.blue }, "green notes")
    }

    @Test fun flightsCrossTheWindowAtTheirOwnHeightsFromTheTopOrTheBottom() {
        val top = SpriteLane.fromTop(TRACE_HELICOPTER, 30f, 8f, -1f)
        val bottom = SpriteLane.fromBottom(TRACE_CAR, 18f, 2f, 34f)
        assertEquals(-1f, top.position(0f, 800f, 450f).y, 12f, "the helicopter flies along the top edge")
        assertEquals(450f - 34f, bottom.position(0f, 800f, 450f).y, 12f, "the car drives along the bottom edge whatever the height")
        assertEquals(1000f - 34f, bottom.position(0f, 800f, 1000f).y, 12f)
        assertTrue(bottom.position(0f, 800f, 450f).x < bottom.position(4f, 800f, 450f).x, "left to right")
        assertEquals(top.position(0f, 800f, 450f).x, top.position(30f, 800f, 450f).x, .01f, "every period")
        // The car: 2 s into its 18 s cycle at t = 0, so it starts about a ninth of the way across.
        val start = bottom.position(0f, 1600f, 900f).x
        assertTrue(start > 100f && start < 300f, "$start")
        // The bay's flocks fly high (y 30 to 140), the traffic's helicopter low-flying sprites are drawn.
        val traffic = field(coast, "trace.coast.traffic")
        assertTrue((0 until 30).any { paintedPixels(draw(traffic, it * .6f)) > 150 }, "the traffic is drawn")
        val birds = field(bay, "trace.bay.birds")
        val rows = (0 until 40).flatMap { i -> inkRows(draw(birds, i * .7f)) }
        assertTrue(rows.max() < 200, "the seaplane and the flocks stay in the upper part of the window: ${rows.max()}")
    }

    @Test fun theFlocksAreInThePalettesSecondaryTextColourAndThanksgivingsAreUnchanged() {
        val flocks = draw(field(bay, "trace.bay.birds", seed = 3), 12f, dark = true)
        val p = flocks.toPixelMap()
        val ink = bay.palette(true).ts
        val matching = (0 until 800).sumOf { x ->
            (0 until 450).count { y -> p[x, y].let { it.alpha > .95f && abs(it.red - ink.red) < .02f && abs(it.green - ink.green) < .02f } }
        }
        assertTrue(matching > 20, "pelicans are stroked in text2: $matching")
        // The shared geese are the Thanksgiving ones: the same seed gives the same flocks.
        val thanks = HOLIDAY_THEMES.getValue(HolidayPack.THANKSGIVING)
        val geese = (thanks.effects.first { it.id == "thanksgiving.geese" } as HolidayParticleEffect).spawn(7, 1f, 1f)
        assertEquals(2, geese.count)
        assertTrue(paintedPixels(draw(geese, 5f)) > 100)
    }

    @Test fun haveFogBanksBottomAnchoredAndDriftingTheWindowsWidth() {
        for ((theme, id) in listOf(bay to "trace.bay.haze", park to "trace.park.mist")) {
            val fog = field(theme, id)
            assertEquals(2, fog.count)
            val a = draw(fog, 2f)
            val rows = inkRows(a)
            assertTrue(rows.min() > 450 - 140 && rows.max() >= 449, "$id hugs the window's bottom edge: ${rows.min()}..${rows.max()}")
            assertNotNull(differingBounds(a, draw(fog, 9f)), "$id drifts")
            assertTrue(paintedPixels(draw(fog, 2f, dark = false)) > 1000, "$id in the light palette")
            val taller = renderBitmap(800, 900) { fog.draw(this, 2f, 800f, 900f, true) }.toPixelMap()
            val tallRows = (0 until 900).filter { y -> (0 until 800).any { x -> taller[x, y].alpha > 0f } }
            assertTrue(tallRows.min() >= 600 && tallRows.max() >= 890, "$id follows the bottom edge of a taller window: ${tallRows.min()}..${tallRows.max()}")
        }
    }

    @Test fun searchlightsAreWedgesFromTheBottomEdgeThatSweepFromSideToSide() {
        val beams = field(dusk, "trace.dusk.searchlights")
        assertEquals(2, beams.count)
        val a = draw(beams, 0f)
        val p = a.toPixelMap()
        // At t = 0 the first beam is at -26 degrees, leaning left of its base (x = 260 / 1600 of 800 = 130) and the second at about its start too.
        val base = (0 until 800).filter { x -> p[x, 449].alpha > 0f }
        assertTrue(base.isNotEmpty() && base.any { it in 110..150 }, "a beam stands on the bottom edge near its base: ${base.minOrNull()}..${base.maxOrNull()}")
        val top = (0 until 800).filter { x -> p[x, 20].alpha > 0f }
        assertTrue(top.isEmpty() || top.min() < 130, "it leans out of its base")
        assertNotNull(differingBounds(a, draw(beams, 4f)), "and sweeps")
        assertEquals(-26f, beamAngle(0f, Beam(260f, 9f, 0f)), .001f)
        assertEquals(26f, beamAngle(9f, Beam(260f, 9f, 0f)), .001f)
        assertEquals(0f, beamAngle(4.5f, Beam(260f, 9f, 0f)), .001f)
        assertEquals(26f, beamAngle(6f, Beam(1300f, 11f, 5f)), .001f, "the second one is 5 s on in its 11 s sweep")
        // The base is a thin 10.8 dp slit and the top 180 dp for a 900 dp window; a 450 dp one has half of both.
        val upright = renderBitmap(400, 450) {
            val field2 = field(dusk, "trace.dusk.searchlights", countScale = .5f)
            field2.draw(this, 4.5f, 400f, 450f, true)
        }.toPixelMap()
        val bottomRow = (0 until 400).filter { x -> upright[x, 449].alpha > 0f }
        assertTrue(bottomRow.size in 3..8, "a 5.4 dp base on a 450 dp window: ${bottomRow.size}")
        val topRow = (0 until 400).filter { x -> upright[x, 1].alpha > 0f }
        assertTrue(topRow.isEmpty() || topRow.size < 95, "fading out by the top: ${topRow.size}")
    }

    @Test fun theSirenWashesTheTwoEdgesWithRedAndBlueAndNeverPulsesFasterThanItsSlowestSetting() {
        val siren = field(coast, "trace.coast.siren")
        assertEquals(2, siren.count)
        val at = draw(siren, 0f)
        val p = at.toPixelMap()
        val left = p[2, 200]
        val right = p[797, 200]
        assertTrue(left.alpha > 0f && left.red > left.blue, "red on the left: $left")
        assertTrue(right.alpha > 0f && right.blue > right.red, "blue on the right: $right")
        assertEquals(0f, p[400, 200].alpha, "nothing in the middle")
        assertEquals(0f, p[40, 200].alpha, "the glow is 26 dp wide")
        assertTrue(p[2, 200].alpha > p[20, 200].alpha, "and fades inwards")
        // Half a pulse on the right one is at its brightest while the left is at its dimmest, and back.
        val half = draw(siren, 0.8f).toPixelMap()
        assertTrue(half[2, 200].alpha > p[2, 200].alpha, "the left edge brightens")
        assertTrue(half[797, 200].alpha < p[797, 200].alpha, "the right edge dims: the two are half a pulse apart")
        // Sped up fivefold the glow is the same frame as at full speed: its period never goes under 1.6 s.
        val fast = field(coast, "trace.coast.siren", speed = 5f)
        for (t in listOf(0f, .4f, .8f, 1.3f, 2.2f)) assertNull(differingBounds(draw(siren, t), draw(fast, t)), "t=$t")
        // Slowed (Calm) it takes longer, so it is a different frame.
        val calm = field(coast, "trace.coast.siren", speed = .5f)
        assertNotNull(differingBounds(draw(siren, .8f), draw(calm, .8f)))
        val darkEdge = draw(siren, 0f, dark = true).toPixelMap()[2, 200].alpha
        assertTrue(darkEdge > draw(siren, 0f, dark = false).toPixelMap()[2, 200].alpha, "fainter in the light palette")
    }

    @Test fun firefliesRiseFadeAndGlowAndKeysBubblesRingAndLeavesFall() {
        assertEquals(0f, fireflyOpacity(0f), .001f)
        assertEquals(.85f, fireflyOpacity(.15f), .001f)
        assertEquals(0f, fireflyOpacity(1f), .001f)
        assertTrue(fireflyOpacity(.5f) in 0f..0.85f)
        val flies = field(park, "trace.park.biplane")
        val frames = (0 until 30).map { draw(flies, it * .45f) }
        val glow = frames.flatMap { f -> f.toPixelMap().let { p -> (0 until 800 step 3).flatMap { x -> (0 until 450 step 3).map { y -> p[x, y] } } } }
        assertTrue(glow.any { it.alpha > .6f && it.green > .9f && it.red > .8f }, "yellow-green cores")
        assertTrue(glow.any { it.alpha in .02f..0.4f }, "in a soft halo")
        val bubbles = field(keys, "trace.keys.bubbles")
        assertNotNull(differingBounds(draw(bubbles, 2f), draw(bubbles, 5f)))
        assertTrue(paintedPixels(draw(bubbles, 2f, dark = false)) > 200)
        val leaves = field(park, "trace.park.leaves")
        val a = draw(leaves, 3f)
        assertTrue(paintedPixels(a) > 400, "leaves are drawn")
        val colours = a.toPixelMap().let { p -> (0 until 800).flatMap { x -> (0 until 450).filter { y -> p[x, y].alpha > .99f }.map { y -> p[x, y] } } }.toSet()
        assertTrue(colours.size >= 3, "in several autumn colours: ${colours.size}")
    }

    @Test fun theCoastTabSlantsOnEveryStripPosition() {
        fun inside(position: TabStripPosition, w: Int, h: Int): (Int, Int) -> Boolean {
            val path = CoastTabShape.path(androidx.compose.ui.geometry.Size(w.toFloat(), h.toFloat()), 1f, position)
            val image = renderBitmap(w, h) { drawPath(path, androidx.compose.ui.graphics.Color.Black) }.toPixelMap()
            return { x, y -> image[x, y].alpha > .5f }
        }

        val top = inside(TabStripPosition.TOP, 100, 40)
        assertTrue(!top(1, 1) && top(1, 39) && top(10, 1), "TOP: cut at the outer (top) leading corner, whole at the content edge")
        assertTrue(!top(99, 0) && top(97, 3) && top(99, 39), "TOP: the trailing outer corner is round, the content one square")
        val bottom = inside(TabStripPosition.BOTTOM, 100, 40)
        assertTrue(!bottom(1, 38) && bottom(1, 1) && bottom(10, 38), "BOTTOM: cut at the outer (bottom) leading corner")
        assertTrue(!bottom(99, 39) && bottom(99, 0), "BOTTOM: round trailing outer corner, square content one")
        val left = inside(TabStripPosition.LEFT, 40, 100)
        assertTrue(!left(1, 1) && left(39, 1) && left(1, 10), "LEFT: leads from the top, cut at the outer (left) edge")
        assertTrue(!left(0, 99) && left(39, 99), "LEFT: round trailing outer corner")
        val right = inside(TabStripPosition.RIGHT, 40, 100)
        assertTrue(!right(38, 1) && right(1, 1) && right(38, 10), "RIGHT: leads from the top, cut at the outer (right) edge")
        assertTrue(!right(39, 99) && right(1, 99), "RIGHT: round trailing outer corner")
        // The slant is 7 dp and goes with the density: at 2 px a dp the tab's top edge starts 14 px in.
        val dense = renderBitmap(200, 80) {
            drawPath(CoastTabShape.path(androidx.compose.ui.geometry.Size(200f, 80f), 2f, TabStripPosition.TOP), androidx.compose.ui.graphics.Color.Black)
        }.toPixelMap()
        assertEquals(14f, (0 until 200).first { x -> dense[x, 0].alpha > .5f }.toFloat(), 1.5f)
        assertEquals(0f, (0 until 200).first { x -> dense[x, 79].alpha > .5f }.toFloat(), 1f, "and the content edge is whole")
    }
}
