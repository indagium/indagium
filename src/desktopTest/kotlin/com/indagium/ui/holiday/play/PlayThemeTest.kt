package com.indagium.ui.holiday.play

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.indagium.ui.holiday.HOLIDAY_THEMES
import com.indagium.ui.holiday.HolidayArtFrame
import com.indagium.ui.holiday.HolidayLandingAreas
import com.indagium.ui.holiday.differingBounds
import com.indagium.ui.holiday.paintedPixels
import com.indagium.ui.holiday.renderBitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val FRAME = 1 / 60.0

/** What every interactive theme must do: its art loads, its toys answer, its scenes differ, and nothing is lost off the stage. */
class PlayThemeTest {
    private val themes = HOLIDAY_THEMES.values.filter { it.play != null }

    private fun stage(kit: PlayKit, areas: HolidayLandingAreas = HolidayLandingAreas()) =
        PlayStage(kit, PlaySound.Silent, HolidayArtFrame().apply { rootRect = Rect(0f, 40f, 1600f, 900f) }, areas)

    private fun PlayStage.run(seconds: Double) = repeat((seconds / FRAME).toInt()) { step(FRAME) }

    private fun picture(stage: PlayStage, dark: Boolean = true): ImageBitmap = renderBitmap(1600, 900) {
        val theme = themes.first { it.play === stage.kit }
        drawRect(theme.palette(dark).bg)
        paintStage(stage, stage.watchTime()) { frame, brush -> drawAll(stage, frame, brush) }
        drawRect(theme.chrome(dark).tabBar, size = Size(1600f, 30f))
        drawIntoCanvas { it.nativeCanvas.drawPlayBand(stage.engine, Rect(0f, 0f, 1600f, 30f), stage.colors, stage.watchTime()) }
    }

    @Test
    fun everySceneDrawsAndLooksDifferentInBothPalettes() {
        assertTrue(themes.isNotEmpty())
        for (theme in themes) for (dark in listOf(true, false)) {
            val scenes = (0 until PLAY_SCENES).map { scene ->
                val stage = stage(theme.play!!)
                stage.options = PlayOptions(dark = dark)
                stage.engine.showScene(scene)
                stage.run(2.5)
                picture(stage, dark).also { save(it, "${theme.pack}-${if (dark) "dark" else "light"}-$scene") }
            }
            scenes.zipWithNext().forEach { (a, b) -> assertNotNull(differingBounds(a, b), "${theme.pack}: two scenes look the same") }
        }
    }

    // PLAY_SHEETS=<folder> keeps the pictures, for comparing them with the design canvas.
    private fun save(image: ImageBitmap, name: String) {
        val dir = System.getenv("PLAY_SHEETS") ?: return
        val png = Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(dir, "$name.png").writeBytes(png!!.bytes)
    }

    @Test
    fun everyToyAnswersAClickInEverySceneAndComesToRest() {
        for (theme in themes) for (scene in 0 until PLAY_SCENES) {
            val engine = theme.play!!.engine(PlaySound.Silent)
            engine.guestsOn = false
            engine.showScene(scene)
            val toys = engine.toys.filter { it.playable && !it.name.startsWith(PlayStage.GUEST) }
            assertTrue(toys.size >= 4, "${theme.pack} has toys")
            for (toy in toys) {
                val at = ToyPoint(toy.x, toy.y)
                engine.grip(toy, at, 0).release(20)
                repeat(600) { engine.step(FRAME) }
                // One that comes and goes by itself (a car, a cloud) may be away, as long as nobody can take hold of it there.
                val away = toy.wanders && !toy.playable
                val onStage = toy.inner || away || (toy.x in 0.0..STAGE_WIDTH && toy.y in -10.0..STAGE_HEIGHT)
                assertTrue(onStage, "${theme.pack}: ${toy.name} left the stage at ${toy.x}, ${toy.y}")
                assertTrue(listOf(toy.x, toy.y, toy.a, toy.sx, toy.sy).all { it.isFinite() }, "${theme.pack}: ${toy.name}")
            }
            assertTrue(engine.toys.none { it.held || (it.hopping && !engine.walks(it)) }, "${theme.pack}: all toys rest")
        }
    }

    @Test
    fun whatFliesComesHomeAgain() {
        for (theme in themes) {
            val engine = theme.play!!.engine(PlaySound.Silent)
            engine.guestsOn = false
            for (toy in engine.toys.filter { it.phys && it.comeback != null }) {
                engine.launch(toy, 300.0, -900.0, 0.0)
                val returning = engine.grip(toy, ToyPoint(toy.x, toy.y), 0)
                returning.move(ToyPoint(toy.x + 40, toy.y - 40), 30)
                returning.release(40)
                repeat(900) { engine.step(FRAME) }
                assertTrue(hypot(toy.x - toy.home.x, toy.y - toy.home.y) < 30, "${theme.pack}: ${toy.name} is at ${toy.x}, ${toy.y}")
            }
        }
    }

    @Test
    fun aVisitorComesAnswersAndLeaves() {
        for (theme in themes) {
            val engine = theme.play!!.engine(PlaySound.Silent)
            val guests = engine.toys.filter { it.name.startsWith(PlayStage.GUEST) }
            guests.forEachIndexed { i, guest ->
                engine.guestsOn = false
                engine.visit(i)
                repeat(120) { engine.step(FRAME) }
                assertTrue(guest.node.visible, "${theme.pack}: ${guest.label} came")
                engine.grip(guest, ToyPoint(guest.x, guest.y), 0).release(10)
                assertTrue(engine.signs.isNotEmpty(), "${theme.pack}: ${guest.label} answers")
                repeat(60 * 80) { engine.step(FRAME) }
                assertFalse(guest.node.visible, "${theme.pack}: ${guest.label} left")
            }
        }
    }

    @Test
    fun nothingMovesByItselfWhenCalmAndNoFramesAreNeeded() {
        for (theme in themes) {
            val stage = stage(theme.play!!)
            stage.engine.calm = true
            stage.engine.showScene(1)
            stage.run(4.0)
            assertFalse(stage.engine.lively, "${theme.pack} needs no frames once it is quiet")
            val before = picture(stage)
            stage.run(1.0)
            assertNull(differingBounds(before, picture(stage)), "${theme.pack} stands still")
        }
    }

    @Test
    fun theCardPicturesShowSomething() = themes.forEach { theme ->
        for (dark in listOf(true, false)) {
            assertTrue(paintedPixels(renderBitmap(300, 420) { theme.picture!!.draw(this, 1f, dark) }) > 20_000, "${theme.pack} picture")
            assertTrue(paintedPixels(renderBitmap(330, 420) { theme.companion!!.draw(this, 1f, dark) }) > 20_000, "${theme.pack} companion")
        }
    }

    @Test
    fun theStageMapsBothWaysAndKeepsItsCornersAtAnyWindowSize() {
        for (size in listOf(Size(1600f, 860f), Size(1000f, 620f), Size(2560f, 1400f), Size(700f, 500f))) for (density in listOf(1f, 2f)) {
            val content = Rect(Offset(20f, 60f), Size(size.width * density, size.height * density))
            val frame = PlayFrame(content, null, density)
            for (x in listOf(0.0, 150.0, 305.0, 700.0, 1300.0, 1600.0)) assertEquals(x, frame.stageX(frame.x(x)), 0.05, "x $x at $size")
            for (y in listOf(80.0, 300.0, 480.0, 894.0)) assertEquals(y, frame.stageY(frame.y(y)), 0.05, "y $y at $size")
            assertEquals(content.left, frame.x(0.0), 0.5f)
            assertEquals(content.right, frame.x(STAGE_WIDTH), 0.5f)
            assertEquals(content.bottom, frame.y(STAGE_HEIGHT), 0.5f)
        }
    }

    // The net once hung a whole tile's width away from its hoop, which no 1600 x 900 picture could show.
    @Test
    fun whatAScriptDrawsKeepsItsPlaceInAWideWindow() {
        fun wide(theme: PlayTheme, hide: String = ""): Pair<ImageBitmap, ImageBitmap> {
            val art = HolidayArtFrame().apply { rootRect = Rect(0f, 40f, 2560f, 1400f) }
            val stage = PlayStage(theme.play, PlaySound.Silent, art, HolidayLandingAreas())
            stage.engine.calm = true
            stage.run(1.0)

            fun shot() = renderBitmap(2560, 1400) { paintStage(stage, null) { frame, brush -> drawAll(stage, frame, brush) } }
            val whole = shot()
            if (hide.isNotEmpty()) stage.engine.part(hide).visible = false
            return whole to shot()
        }
        val frame = PlayFrame(Rect(0f, 40f, 2560f, 1400f), null, 1f)
        val net = assertNotNull(wide(BasketballTheme, "hoopnet").let { (with, without) -> differingBounds(with, without) })
        assertEquals(frame.x(1519.0), net.center.x, 6f, "the net hangs under the hoop")
        val coil = assertNotNull(wide(BoxingTheme, "coil").let { (with, without) -> differingBounds(with, without) })
        assertEquals(frame.x(54.0), coil.left, 24f, "the spring starts in its box")
        for (theme in themes) save(wide(theme as PlayTheme).first, "${theme.pack}-wide")
    }

    @Test
    fun aToyIsOnlyTakenWhereNoTileIsUnlessPlaying() {
        val areas = HolidayLandingAreas()
        val stage = stage(FootballTheme.play, areas)
        val ball = Offset(150f, 872f)
        assertNull(stage.toyAt(ball), "a window without tiles belongs to the app")
        areas.set("log", Rect(400f, 60f, 1200f, 890f))
        assertEquals("ball", stage.toyAt(ball)?.name, "free space")
        areas.set("filters", Rect(6f, 500f, 300f, 890f))
        assertNull(stage.toyAt(ball), "under a tile")
        areas.set("filters", Rect(6f, 500f, 145f, 890f))
        assertNull(stage.toyAt(ball), "on the splitter beside a tile")
        areas.set("filters", Rect(6f, 500f, 300f, 890f))
        stage.play(true)
        assertEquals("ball", stage.toyAt(ball)?.name, "in front of the tile while playing")
        assertNull(stage.toyAt(Offset(700f, 400f)), "beside the toys the app keeps its presses")
        stage.options = stage.options.copy(left = false)
        assertNull(stage.toyAt(ball), "a corner that is switched off has no toys")
    }

    @Test
    fun theHoursOfTheDayHaveTheirScenes() {
        assertEquals(listOf(3, 0, 0, 1, 1, 2, 2, 3, 3), listOf(5, 6, 11, 12, 16, 17, 20, 21, 0).map(::playSceneAt))
    }
}
