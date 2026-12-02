@file:Suppress("MagicNumber")

package com.indagium.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class StreamControlTileTest {
    @get:Rule val rule = createComposeRule()

    private val everything = ScriptControlAction.entries.toSet()

    private fun capabilities(
        keys: List<String> = listOf("HOME", "BACK"),
        actions: Set<ScriptControlAction> = everything,
    ) = ScriptControlCapabilities(1280, 720, keys, actions)

    private class Sent {
        val taps = mutableListOf<Pair<Int, Int>>()
        val swipes = mutableListOf<List<Int>>()
        val keys = mutableListOf<String>()
        val texts = mutableListOf<String>()
        val actions = StreamControlActions(
            tap = { x, y -> taps += x to y; true },
            swipe = { x1, y1, x2, y2, ms -> swipes += listOf(x1, y1, x2, y2, ms); true },
            key = { keys += it; true },
            text = { texts += it; true },
        )
    }

    @Test
    fun aClickOnThePictureSendsAMappedTapAndOneInTheLetterboxSendsNothing() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput { click(Offset(200f * density, 200f * density)) }
        rule.waitForIdle()
        assertEquals(listOf(640 to 360), sent.taps)
        rule.onNodeWithTag("stream-control-picture").performTouchInput { click(Offset(200f * density, 20f * density)) }
        rule.waitForIdle()
        assertEquals(1, sent.taps.size, "the letterbox is not part of the screen")
        assertTrue(sent.swipes.isEmpty())
    }

    @Test
    fun aDragIsASwipeFromPressToReleaseWithThePressDuration() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            swipe(Offset(100f * density, 200f * density), Offset(300f * density, 200f * density), durationMillis = 800)
        }
        rule.waitForIdle()
        val swipe = sent.swipes.single()
        assertEquals(listOf(320, 360, 960, 360), swipe.take(4))
        assertTrue(swipe[4] in 700..900, "duration ${swipe[4]}")
        assertTrue(sent.taps.isEmpty())
    }

    @Test
    fun aLongPressWithoutMovingIsASwipeInPlace() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            down(Offset(200f * density, 200f * density))
            advanceEventTime(1_000)
            up()
        }
        rule.waitForIdle()
        val swipe = sent.swipes.single()
        assertEquals(listOf(640, 360, 640, 360), swipe.take(4))
        assertTrue(swipe[4] in 950..1_050, "duration ${swipe[4]}")
    }

    @Test
    fun aSwipeReleasedOutsideThePictureIsSentWithTheEndPinnedToTheScreenEdge() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            down(Offset(300f * density, 200f * density))
            advanceEventTime(200)
            moveTo(Offset(700f * density, 200f * density))
            advanceEventTime(200)
            moveTo(Offset(900f * density, 260f * density))
            up()
        }
        rule.waitForIdle()
        val swipe = sent.swipes.single()
        assertEquals(listOf(960, 360, 1279, 552), swipe.take(4))
        assertTrue(sent.taps.isEmpty())
    }

    @Test
    fun aSwipeInsideAParentThatDragsSidewaysIsStillSentAndTheParentDoesNotMove() {
        val sent = Sent()
        var dragged = 0f
        rule.setContent {
            Box(Modifier.size(400.dp).draggable(rememberDraggableState { dragged += it }, Orientation.Horizontal)) {
                StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions)
            }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            swipe(Offset(100f * density, 200f * density), Offset(300f * density, 200f * density), durationMillis = 400)
        }
        rule.waitForIdle()
        assertEquals(1, sent.swipes.size, "the swipe was sent")
        assertEquals(0f, dragged, "the parent did not drag")
    }

    @Test
    fun aSwipeInsideAScrollingParentIsStillSentAndTheParentDoesNotScroll() {
        val sent = Sent()
        val scroll = ScrollState(0)
        var scrolled = 0f
        rule.setContent {
            val scrollable = rememberScrollableState { scrolled += it; it }
            Box(Modifier.size(400.dp).scrollable(scrollable, Orientation.Vertical)) {
                Column(Modifier.size(400.dp).verticalScroll(scroll)) {
                    Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
                    Box(Modifier.size(400.dp)) // makes the column taller than its viewport, so it can scroll
                }
            }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            swipe(Offset(200f * density, 200f * density), Offset(200f * density, 380f * density), durationMillis = 400)
        }
        rule.waitForIdle()
        assertEquals(1, sent.swipes.size, "the swipe was sent")
        assertEquals(0f, scrolled, "the outer parent did not scroll")
        assertEquals(0, scroll.value, "the inner column did not scroll")
    }

    @Test
    fun theLineIsDrawnWhileTheSwipeIsHeldAndGoneOnceItWasNotSent() {
        val sent = StreamControlActions(swipe = { _, _, _, _, _ -> false })
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent) }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-swipe-line").assertDoesNotExist()
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            down(Offset(100f * density, 200f * density))
            advanceEventTime(50)
            moveTo(Offset(110f * density, 200f * density))
            advanceEventTime(50)
            moveTo(Offset(200f * density, 200f * density))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("stream-control-swipe-line").assertExists()
        rule.onNodeWithTag("stream-control-picture").performTouchInput { up() }
        rule.waitForIdle()
        rule.onNodeWithTag("stream-control-swipe-line").assertDoesNotExist()
    }

    @Test
    fun aSmallMoveBeforeTheTapSlopShowsNoLine() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
        }
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            down(Offset(200f, 200f))
            moveTo(Offset(204f, 200f))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("stream-control-swipe-line").assertDoesNotExist()
        rule.onNodeWithTag("stream-control-picture").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(1, sent.taps.size)
    }

    @Test
    fun aPressHeldStillShowsTheRingAndIsSentAsASwipeInPlace() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) { StreamControlPicture(ImageBitmap(160, 90), capabilities(), sent.actions) }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-hold-ring").assertDoesNotExist()
        rule.onNodeWithTag("stream-control-picture").performTouchInput { down(Offset(200f * density, 200f * density)) }
        rule.mainClock.advanceTimeBy(700)
        rule.waitForIdle()
        rule.onNodeWithTag("stream-control-hold-ring").assertExists()
        rule.onNodeWithTag("stream-control-picture").performTouchInput {
            advanceEventTime(700)
            up()
        }
        rule.waitForIdle()
        rule.onNodeWithTag("stream-control-hold-ring").assertDoesNotExist()
        val swipe = sent.swipes.single()
        assertEquals(listOf(640, 360, 640, 360), swipe.take(4))
        assertTrue(swipe[4] >= 500, "duration ${swipe[4]}")
    }

    @Test
    fun anActionTheScriptDidNotDeclareIsNotSent() {
        val sent = Sent()
        rule.setContent {
            Box(Modifier.size(400.dp)) {
                StreamControlPicture(ImageBitmap(160, 90), capabilities(actions = setOf(ScriptControlAction.SWIPE)), sent.actions)
            }
        }
        val density = rule.density.density
        rule.onNodeWithTag("stream-control-picture").performTouchInput { click(Offset(200f * density, 200f * density)) }
        rule.waitForIdle()
        assertTrue(sent.taps.isEmpty() && sent.swipes.isEmpty())
    }

    @Test
    fun theBarShowsOneButtonPerKeyAndSendsTheNamedKey() {
        val sent = Sent()
        rule.setContent {
            StreamControlBar(StreamControlState("c", capabilities(keys = listOf("HOME", "BACK", "ENTER"))), sent.actions, reclaimFocus = {})
        }
        rule.onNodeWithTag("stream-control-key-HOME").performClick()
        rule.onNodeWithTag("stream-control-key-ENTER").performClick()
        rule.waitForIdle()
        assertEquals(listOf("HOME", "ENTER"), sent.keys)
        rule.onNodeWithTag("stream-control-more").assertDoesNotExist()
    }

    @Test
    fun keysThatDoNotFitGoBehindTheMenuAndKeepWorking() {
        val sent = Sent()
        var reclaimed = 0
        val keys = listOf("HOME", "BACK", "POWER", "ENTER", "MENU", "ESCAPE", "VOLUME_UP", "VOLUME_DOWN")
        rule.setContent {
            Box(Modifier.width(170.dp)) {
                StreamControlBar(StreamControlState("c", capabilities(keys = keys)), sent.actions, reclaimFocus = { reclaimed++ })
            }
        }
        rule.onNodeWithTag("stream-control-more").performClick()
        rule.onNodeWithTag("stream-control-more-key-VOLUME_DOWN").performClick()
        rule.waitForIdle()
        assertEquals(listOf("VOLUME_DOWN"), sent.keys)
        assertTrue(reclaimed > 0, "the menu gives keyboard focus back")
    }

    @Test
    fun theTextRowSendsTheTypedTextOnlyWhenItIsValid() {
        val sent = Sent()
        rule.setContent { StreamControlBar(StreamControlState("c", capabilities()), sent.actions, reclaimFocus = {}) }
        rule.onNodeWithTag("stream-control-send").performClick()
        rule.waitForIdle()
        assertTrue(sent.texts.isEmpty(), "nothing typed yet")
        rule.onNodeWithTag("stream-control-text").performTextInput("hello there")
        rule.onNodeWithTag("stream-control-send").performClick()
        rule.waitForIdle()
        assertEquals(listOf("hello there"), sent.texts)
    }

    @Test
    fun theBarHidesTheTextRowWithoutTextAndShowsBusyAndTheLastFailure() {
        rule.setContent {
            Column {
                StreamControlBar(
                    StreamControlState("c", capabilities(actions = setOf(ScriptControlAction.KEY)), busy = true, lastError = "no device"),
                    StreamControlActions(), reclaimFocus = {},
                )
            }
        }
        rule.onNodeWithTag("stream-control-text").assertDoesNotExist()
        rule.onNodeWithTag("stream-control-busy").assertExists()
        rule.onNodeWithTag("stream-control-error").assertTextEquals("no device")
    }

    @Test
    fun aControlThatCouldNotDescribeItselfSaysWhy() {
        rule.setContent {
            StreamControlBar(StreamControlState("c", describing = false, error = "exit 3"), StreamControlActions(), reclaimFocus = {})
        }
        rule.onNodeWithTag("stream-control-describe").assertTextEquals("Control script: exit 3")
    }

    @Test
    fun aControlWithoutAVideoScriptShowsTheNoPictureHintAndTheBar() {
        rule.setContent {
            StreamLiveVideoCard(null, StreamControlState("c", capabilities()), Sent().actions, {})
        }
        rule.onNodeWithTag("stream-control-hint").assertTextEquals(STREAM_CONTROL_NO_PICTURE_HINT)
        rule.onNodeWithTag("stream-control-bar").assertExists()
    }
}
