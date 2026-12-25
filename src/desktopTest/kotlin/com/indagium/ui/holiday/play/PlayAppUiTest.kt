package com.indagium.ui.holiday.play

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import com.indagium.model.HolidayLightness
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.PlayRecord
import com.indagium.ui.App
import com.indagium.ui.AppState
import com.indagium.ui.LICENSE_VERSION
import com.indagium.ui.holiday.withHoliday
import com.indagium.ui.isMacOs
import com.indagium.ui.mkTab
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An interactive theme in the whole app: working comes first, playing is one button away. */
@OptIn(ExperimentalTestApi::class)
class PlayAppUiTest {
    private val state = AppState()

    @AfterTest
    fun closeState() = state.close()

    private fun ComposeUiTest.start(lightness: HolidayLightness = HolidayLightness.DARK) {
        state.updateSettings { s ->
            s.copy(acceptedLicenseVersion = LICENSE_VERSION, setupAssistantDone = true)
                .withHoliday { it.copy(mode = HolidayMode.ALWAYS, pack = HolidayPack.FOOTBALL, lightness = lightness) }
        }
        val rows = List(300) { LogEntry(it + 1, "10:00:%02d.%03d".format(it / 60, it), LogLevel.entries[it % 5], "Tag${it % 7}", "message number $it") }
        state.tabs = listOf(mkTab("t1", "test.log", rows))
        state.activeTabId = "t1"
        mainClock.autoAdvance = false
        setContent { App(state) }
        mainClock.advanceTimeBy(3000)
    }

    private fun ComposeUiTest.shot(name: String) {
        val dir = System.getenv("PLAY_SHEETS") ?: return
        // An open popup is a root of its own.
        val roots = onAllNodes(isRoot())
        for (i in roots.fetchSemanticsNodes().indices) {
            val png = Image.makeFromBitmap(roots[i].captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!
            File(dir, name + (if (i > 0) "-popup$i" else "") + ".png").writeBytes(png.bytes)
        }
    }

    private fun ComposeUiTest.drag(from: Offset, step: Offset) = onRoot().performMouseInput {
        moveTo(from)
        press()
        for (i in 1..8) moveTo(from + step * i.toFloat(), 12)
        release()
    }

    @Test
    fun theToysWaitBehindTheTilesUntilThePlayButtonBringsThemForward() = runDesktopComposeUiTest(1600, 900) {
        start()
        shot("work")
        // Here the ball is under the filter tiles: the press is the app's.
        drag(BALL, THROW)
        mainClock.advanceTimeBy(2500)
        onNodeWithTag("play-button").performClick()
        mainClock.advanceTimeBy(500)
        onNodeWithText("0 : 0").assertExists()
        shot("play")
        drag(BALL, THROW)
        mainClock.advanceTimeBy(300)
        shot("thrown")
        mainClock.advanceTimeBy(2200)
        assertEquals(0, onAllNodesWithText("0 : 0").fetchSemanticsNodes().size, "the throw reached the goal or the keeper")
    }

    @Test
    fun theScoreboardShowsRecordsAndClearsThemAfterAsking() = runDesktopComposeUiTest(1600, 900) {
        start()
        state.addPlayRecord(HolidayPack.FOOTBALL, PlayRecord(7, 3, 4, 3, 5, "2026-12-24"))
        state.addPlayRecord(HolidayPack.FOOTBALL, PlayRecord(8, 2, 6, 2, 4, "2026-12-25"))
        onNodeWithTag("play-button").performClick()
        mainClock.advanceTimeBy(300)
        drag(BALL, THROW)
        mainClock.advanceTimeBy(6000)
        onNodeWithTag("play-scores-button").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("8 : 2").assertExists()
        onNodeWithText("7 : 3").assertExists()
        shot("scores")
        onNodeWithTag("play-records-reset").performClick()
        mainClock.advanceTimeBy(100)
        assertEquals(2, state.settings.holiday.playRecords[HolidayPack.FOOTBALL]?.size, "it asks first")
        onNodeWithTag("play-records-delete").performClick()
        mainClock.advanceTimeBy(100)
        assertEquals(emptyMap(), state.settings.holiday.playRecords)
        onNodeWithTag("play-new-match").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("0 : 0").assertExists()
        assertEquals(0, onAllNodesWithTag(PLAY_SCORES_TAG).fetchSemanticsNodes().size)
        // The keyboard is the window's again.
        onRoot().performKeyInput { pressKey(Key.Escape) }
        mainClock.advanceTimeBy(300)
        assertEquals(0, onAllNodesWithTag("play-scene-button").fetchSemanticsNodes().size)
    }

    @Test
    fun theGoalCanBeDefended() = runDesktopComposeUiTest(1600, 900) {
        start()
        onNodeWithTag("play-button").performClick()
        mainClock.advanceTimeBy(300)
        onRoot().performMouseInput { click(Offset(1500f, 840f)) }
        mainClock.advanceTimeBy(300)
        onRoot().performMouseInput { moveTo(Offset(1385f, 700f)) }
        mainClock.advanceTimeBy(2500)
        shot("keeping")
        mainClock.advanceTimeBy(3000)
        assertEquals(0, onAllNodesWithText("0 : 0").fetchSemanticsNodes().size, "a shot came and was decided")
    }

    @Test
    fun aPressOnATileReachesTheAppInBothModes() = runDesktopComposeUiTest(1600, 900) {
        start()
        repeat(2) { round ->
            // The fourth and the sixth row of the log, at 1600 x 900.
            onRoot().performMouseInput { click(Offset(700f, 181f + round * 48)) }
            mainClock.advanceTimeBy(400)
            assertEquals(setOf(4 + round * 2), state.tabs.single().selected, "round $round")
            onNodeWithTag("play-button").performClick()
            mainClock.advanceTimeBy(400)
        }
    }

    @Test
    fun escapeAndTheShortcutEndPlaying() = runDesktopComposeUiTest(1600, 900) {
        start()

        fun playing() = onAllNodesWithTag("play-scene-button").fetchSemanticsNodes().isNotEmpty()
        onNodeWithTag("play-button").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(playing())
        onRoot().performKeyInput { pressKey(Key.Escape) }
        mainClock.advanceTimeBy(300)
        assertFalse(playing())
        val action = if (isMacOs) Key.MetaLeft else Key.CtrlLeft
        onRoot().performKeyInput { withKeyDown(action) { withKeyDown(Key.ShiftLeft) { pressKey(Key.Y) } } }
        mainClock.advanceTimeBy(300)
        assertTrue(playing())
    }

    @Test
    fun anotherThemeHasNoPlayButton() = runDesktopComposeUiTest(1600, 900) {
        start()
        state.updateSettings { s -> s.withHoliday { it.copy(pack = HolidayPack.PUMPKIN_PATCH) } }
        mainClock.advanceTimeBy(300)
        assertEquals(0, onAllNodesWithTag("play-button").fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithTag(PLAY_FRONT_TAG).fetchSemanticsNodes().size)
    }

    private companion object {
        val BALL = Offset(150f, 872f)
        val THROW = Offset(24f, -15f)
    }
}
