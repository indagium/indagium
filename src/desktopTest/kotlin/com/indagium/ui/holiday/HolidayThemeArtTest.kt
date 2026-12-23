package com.indagium.ui.holiday

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import com.indagium.model.HolidayPack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What every registered theme paints: pictures, companions, title bars and settling particles. */
class HolidayThemeArtTest {
    private val themes = HOLIDAY_THEMES.values.toList()

    /** The least painted pixels at the still pose; a null [titleBar] leaves the title bar to the other checks. */
    private class InkFloor(val picture: Int, val companion: Int, val titleBar: Int?)

    /** Two times at which a pack's picture and companion (and its title bar, with [titleBar]) must differ, in each of [palettes]. */
    private class Motion(
        val palettes: List<Boolean>,
        val titleBar: Boolean = false,
        val from: Float = .3f,
        val to: Float = 1.9f,
        /** The still pose of the picture is a calm one, not the frame at [to]. */
        val calmStill: Boolean = false,
    )

    @Test
    fun everyPictureCompanionAndTitleBarHasInkInBothPalettesAtTheStillPose() {
        for (theme in themes) {
            val floor = INK_FLOORS[theme.pack] ?: InkFloor(0, 0, null)
            for (dark in BOTH) {
                if (theme.picture != null) {
                    val picture = paintedPixels(theme.pictureFrame(HOLIDAY_STILL_TIME, dark))
                    assertTrue(picture > floor.picture, "${theme.pack} picture, dark=$dark: $picture")
                }
                if (theme.companion != null) {
                    val companion = paintedPixels(theme.companionFrame(HOLIDAY_STILL_TIME, dark))
                    assertTrue(companion > floor.companion, "${theme.pack} companion, dark=$dark: $companion")
                }
                floor.titleBar?.let {
                    val titleBar = paintedPixels(theme.sceneFrame(HOLIDAY_STILL_TIME, dark))
                    assertTrue(titleBar > it, "${theme.pack} title bar, dark=$dark: $titleBar")
                }
            }
        }
    }

    @Test
    fun everyTitleBarShowsOnTheBarColourInBothPalettes() {
        val band = Rect(0f, 0f, 1600f, 30f)
        for (theme in themes) {
            val scene = theme.tabScene ?: continue
            val layout = scene.layout(band)
            if (theme.pack in PAINTED) assertTrue(layout.elementBounds.isNotEmpty(), "${theme.pack} places elements on a wide bar")
            for (dark in BOTH) {
                val barColor = theme.chrome(dark).tabBar
                val bar = renderBitmap(1600, 30) { drawRect(barColor) }
                val painted = renderBitmap(1600, 30) {
                    drawRect(barColor)
                    scene.drawFrame(this, layout, dark, 0f)
                }
                assertNotNull(differingBounds(bar, painted), "${theme.pack} title bar, dark=$dark")
            }
        }
    }

    @Test
    fun theStillPoseIsStable() {
        for (theme in themes) {
            if (theme.picture != null) {
                val picture = theme.pictureFrame(HOLIDAY_STILL_TIME, true)
                assertNull(differingBounds(picture, theme.pictureFrame(HOLIDAY_STILL_TIME, true)), "${theme.pack} picture")
            }
            if (theme.companion != null) {
                val companion = theme.companionFrame(HOLIDAY_STILL_TIME, true)
                assertNull(differingBounds(companion, theme.companionFrame(HOLIDAY_STILL_TIME, true)), "${theme.pack} companion")
            }
            val scene = theme.tabScene ?: continue
            val still = theme.sceneFrame(HOLIDAY_STILL_TIME, true)
            assertNull(differingBounds(still, theme.sceneFrame(HOLIDAY_STILL_TIME, true)), "${theme.pack} title bar")
            // The still frame is what the framework draws without a clock.
            val unclocked = renderBitmap(1600, 30) { scene.draw(this, scene.layout(Rect(0f, 0f, 1600f, 30f)), true) }
            assertNull(differingBounds(still, unclocked), "${theme.pack} title bar without a clock")
        }
    }

    // The packs that are still paintings or hand-drawn still art are not listed.
    @Test
    fun aMovingFrameDiffersBetweenTwoTimes() {
        for (theme in themes) {
            val motion = MOTIONS[theme.pack] ?: continue
            for (dark in motion.palettes) {
                val where = "${theme.pack}, dark=$dark"
                val picture = theme.pictureFrame(motion.from, dark)
                val laterPicture = theme.pictureFrame(motion.to, dark)
                val companion = theme.companionFrame(motion.from, dark)
                assertTrue(hasInkOnGrid(picture) && hasInkOnGrid(companion), "$where: the first frames are painted")
                assertNotNull(differingBounds(picture, laterPicture), "$where: the picture moves")
                assertNotNull(differingBounds(companion, theme.companionFrame(motion.to, dark)), "$where: the companion moves")
                if (motion.titleBar) {
                    assertNotNull(differingBounds(theme.sceneFrame(motion.from, dark), theme.sceneFrame(motion.to, dark)), "$where: the title bar moves")
                }
                if (motion.calmStill) {
                    assertNotNull(differingBounds(laterPicture, theme.pictureFrame(HOLIDAY_STILL_TIME, dark)), "$where: still is calm, not a frame")
                }
            }
        }
    }

    private fun hasInkOnGrid(image: ImageBitmap): Boolean {
        val pixels = image.toPixelMap()
        return (0 until image.height step 4).any { y -> (0 until image.width step 4).any { x -> pixels[x, y].alpha > 0f } }
    }

    @Test
    fun thePaintedPacksCoverTheirBackgroundInBothPalettes() {
        for (theme in themes.filter { it.pack in PAINTED }) {
            val picture = assertNotNull(theme.picture, "${theme.pack} picture")
            val companion = assertNotNull(theme.companion, "${theme.pack} companion")
            for (dark in BOTH) {
                val bg = theme.palette(dark).bg
                val painting = renderBitmap(300, 420) {
                    drawRect(bg)
                    picture.draw(this, 0f, dark)
                }
                val figure = renderBitmap(240, 240) {
                    drawRect(bg)
                    companion.draw(this, 0f, dark)
                }
                assertTrue(painting.toPixelMap()[150, 200].toArgb() != bg.toArgb(), "${theme.pack} painting is drawn, dark=$dark")
                assertTrue(figure.toPixelMap()[120, 120].toArgb() != bg.toArgb(), "${theme.pack} companion is drawn, dark=$dark")
            }
        }
    }

    @Test
    fun settlingParticlesLandOnTheTopEdgesOfTheTabsAndTilesOnly() {
        val landings = themes.flatMap { theme -> theme.effects.filterIsInstance<HolidayLandingEffect>().map { theme.pack to it } }
        assertEquals(LANDING_PACKS, landings.map { it.first }.toSet().intersect(LANDING_PACKS), "these packs have settling particles")
        val anchors = listOf(Rect(40f, 40f, 160f, 80f), Rect(200f, 120f, 380f, 280f))
        val times = (0 until 40).map { it * .7f }
        for ((pack, effect) in landings) {
            val where = "$pack ${effect.id}"
            val field = effect.spawn(7, 1f, 1f) as HolidayLandingField

            fun frame(t: Float, areas: List<Rect>) = renderBitmap(400, 300) { field.drawLanding(this, t, 400f, 300f, true, areas) }

            val resting = assertNotNull(times.firstNotNullOfOrNull { t -> frame(t, anchors).takeIf { paintedPixels(it) > 0 } }, "$where settles on an anchor")
            assertTrue(times.all { paintedPixels(frame(it, emptyList())) == 0 }, "$where: no anchors, nothing to land on")
            assertTrue(times.all { paintedPixels(frame(it, listOf(Rect(40f, 40f, 60f, 80f)))) == 0 }, "$where: a sliver is too narrow to hold it")
            val rows = resting.toPixelMap().let { p -> (0 until 300).filter { y -> (0 until 400).any { x -> p[x, y].alpha > 0f } } }
            assertTrue(rows.min() >= 0 && rows.max() <= 280, "$where rests within the anchors: ${rows.min()}..${rows.max()}")
            // A landing field only draws through drawLanding.
            assertEquals(0, paintedPixels(renderBitmap(800, 400) { field.draw(this, 1f, 800f, 400f, true) }), "$where plain draw")
        }
    }

    private companion object {
        val BOTH = listOf(true, false)
        val DARK = listOf(true)

        val PAINTED = setOf(HolidayPack.TULIPS, HolidayPack.COFFEE_BEAR)
        val LANDING_PACKS = setOf(HolidayPack.NEW_YEARS_EVE, HolidayPack.FIRST_SNOW, HolidayPack.CLASSIC_CHRISTMAS)

        private val PARTY_AND_TRACE = listOf(
            HolidayPack.NEW_YEARS_EVE, HolidayPack.PROGRAMMERS_DAY, HolidayPack.RETRO, HolidayPack.GRAND_TRACE, HolidayPack.GRAND_TRACE_BAYSIDE,
            HolidayPack.GRAND_TRACE_KEYS, HolidayPack.GRAND_TRACE_PARK, HolidayPack.GRAND_TRACE_DUSK,
        )
        private val WINTER = listOf(HolidayPack.FIRST_SNOW, HolidayPack.COZY_CHRISTMAS, HolidayPack.CLASSIC_CHRISTMAS)

        val INK_FLOORS: Map<HolidayPack, InkFloor> =
            PARTY_AND_TRACE.associateWith { InkFloor(2000, 1500, 400) } + WINTER.associateWith { InkFloor(2000, 2000, null) }

        val MOTIONS: Map<HolidayPack, Motion> = PARTY_AND_TRACE.associateWith { Motion(DARK) } +
            WINTER.associateWith { Motion(DARK, calmStill = true) } +
            // The bay's and the park's title bars are still lettering; the other Grand Trace ones have a lit or swaying part.
            listOf(HolidayPack.GRAND_TRACE, HolidayPack.GRAND_TRACE_KEYS, HolidayPack.GRAND_TRACE_DUSK).associateWith { Motion(DARK, titleBar = true) } +
            listOf(HolidayPack.DIA_DE_MUERTOS, HolidayPack.THANKSGIVING).associateWith { Motion(BOTH, titleBar = true) } +
            (HolidayPack.READY_PROMPT to Motion(BOTH, titleBar = true, from = 0f, to = .75f))
    }
}
