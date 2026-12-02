@file:Suppress("MagicNumber")

package com.indagium.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LivePacerTest {
    @Test
    fun burstyArrivalIsPresentedAtEvenSpacingBufferMsBehindTheFirstFrame() {
        val pacer = LivePacer(bufferMs = 900)
        val start = 10_000L
        val due = mutableListOf<Long>()
        // 25 fps; a cluster of 12 or 13 frames (about 0.5 s) arrives at once every half second.
        var frame = 0
        for (burst in 0 until 6) {
            val arrival = start + burst * 500L
            repeat(if (burst % 2 == 0) 12 else 13) {
                due += pacer.dueAtMs(frame * 40L, arrival)
                frame++
            }
        }
        assertEquals(start + 900, due.first())
        due.zipWithNext().forEach { (a, b) -> assertEquals(40L, b - a) }
    }

    @Test
    fun aFrameMoreThanTwoSecondsLateStartsANewAnchor() {
        val pacer = LivePacer(bufferMs = 900, reanchorLateMs = 2_000)
        pacer.dueAtMs(0, 1_000) // due 1_900
        assertEquals(1_900 + 40, pacer.dueAtMs(40, 1_100))
        // Frame 80 arrives 5 s late: it is shown a buffer after it arrived, and the next one keeps its distance.
        assertEquals(7_000 + 900, pacer.dueAtMs(80, 7_000))
        assertEquals(7_000 + 900 + 40, pacer.dueAtMs(120, 7_000))
    }

    @Test
    fun aSmallDelayKeepsTheAnchor() {
        val pacer = LivePacer(bufferMs = 900)
        pacer.dueAtMs(0, 1_000) // due 1_900
        assertEquals(1_900 + 400, pacer.dueAtMs(400, 2_340), "40 ms late is within the tolerance")
        assertEquals(900L, pacer.currentBufferMs)
    }

    @Test
    fun steadyFramesStayFourHundredMillisecondsBehind() {
        val pacer = LivePacer()
        assertEquals(400L, pacer.currentBufferMs)
        for (frame in 0 until 250) {
            val arrival = 5_000L + frame * 40L
            assertEquals(arrival + 400, pacer.dueAtMs(frame * 40L, arrival))
        }
        assertEquals(400L, pacer.currentBufferMs)
    }

    /** One frame at its own time, then every later frame delivered [latencyMs] after the end of its [burstMs] window. */
    private fun burstDues(pacer: LivePacer, burstMs: Long, latencyMs: Long, frames: Int, start: Long = 10_000L): List<Pair<Long, Long>> {
        val result = mutableListOf(start + 400 to pacer.dueAtMs(0, start))
        for (frame in 1 until frames) {
            val pts = frame * 40L
            val arrival = start + (pts + burstMs - 1) / burstMs * burstMs + latencyMs
            result += arrival to pacer.dueAtMs(pts, arrival)
        }
        return result
    }

    @Test
    fun burstsOfTwoHundredMillisecondsRaiseTheBufferOnceAndThenStaySmooth() {
        val pacer = LivePacer()
        val dues = burstDues(pacer, burstMs = 200, latencyMs = 300, frames = 500).map { it.second }
        val raised = pacer.currentBufferMs
        assertEquals(520L, raised, "60 ms late at the first frame of a burst, plus 60 ms")
        // The second frame moved the anchor; from there every picture keeps its 40 ms distance: nothing moves again.
        dues.drop(1).zipWithNext().forEach { (a, b) -> assertEquals(40L, b - a) }
        // A longer run through the same bursts changes nothing.
        val more = LivePacer()
        burstDues(more, burstMs = 200, latencyMs = 300, frames = 5_000)
        assertEquals(raised, more.currentBufferMs)
    }

    @Test
    fun burstsOfFiveHundredMillisecondsRaiseItToAboutHalfASecondAndAHalf() {
        val pacer = LivePacer()
        burstDues(pacer, burstMs = 500, latencyMs = 100, frames = 600)
        val raised = pacer.currentBufferMs
        assertTrue(raised in 560..640, "buffer $raised")
        val again = LivePacer()
        burstDues(again, burstMs = 500, latencyMs = 100, frames = 6_000)
        assertEquals(raised, again.currentBufferMs, "no further moves")
    }

    @Test
    fun theBufferNeverExceedsTheMaximumAndTheAnchorNeverMovesEarlier() {
        val pacer = LivePacer(bufferMs = 400, maxBufferMs = 1_200)
        pacer.dueAtMs(0, 1_000) // anchor 1_400
        var lastAnchor = 1_400L
        var now = 1_000L
        // Arrive later and later, always within the re-anchor allowance, so only the buffer can absorb it.
        for (frame in 1..50) {
            now += 40
            val due = pacer.dueAtMs(frame * 40L, now + 1_100 + frame * 30L)
            val anchor = due - frame * 40L
            assertTrue(anchor >= lastAnchor, "the anchor never moves back")
            lastAnchor = anchor
            assertTrue(pacer.currentBufferMs <= 1_200L)
        }
        assertEquals(1_200L, pacer.currentBufferMs)
    }

    @Test
    fun aBigReanchorKeepsTheAdaptedBufferNotTheStartingOne() {
        val pacer = LivePacer(bufferMs = 400, reanchorLateMs = 2_000)
        pacer.dueAtMs(0, 1_000) // anchor 1_400
        pacer.dueAtMs(40, 1_540) // 100 ms late: the buffer grows by 160
        assertEquals(560L, pacer.currentBufferMs)
        assertEquals(20_000L + 560, pacer.dueAtMs(80, 20_000), "re-anchored on the arrival with the adapted buffer")
        assertEquals(20_000L + 560 + 40, pacer.dueAtMs(120, 20_000))
    }

    @Test
    fun aForwardTimestampJumpStartsANewAnchor() {
        val pacer = LivePacer(bufferMs = 900, reanchorEarlyMs = 3_000)
        pacer.dueAtMs(0, 1_000)
        assertEquals(1_100 + 900, pacer.dueAtMs(60_000, 1_100))
        assertEquals(1_100 + 900 + 40, pacer.dueAtMs(60_040, 1_150))
    }

    @Test
    fun resetForgetsTheAnchor() {
        val pacer = LivePacer(bufferMs = 500)
        pacer.dueAtMs(0, 0)
        pacer.reset()
        assertEquals(10_000 + 500, pacer.dueAtMs(7_000, 10_000))
    }

    @Test
    fun soundIsDueOnThePicturesTimelineAndNeverMovesItsAnchor() {
        val pacer = LivePacer(bufferMs = 900, reanchorEarlyMs = 3_000, reanchorLateMs = 2_000)
        assertEquals(null, pacer.audioDueAtMs(0, 1_000), "no picture has set an anchor yet")
        pacer.dueAtMs(0, 1_000) // anchor 1_900
        assertEquals(1_900 + 500, pacer.audioDueAtMs(500, 1_200))
        assertEquals(null, pacer.audioDueAtMs(60_000, 1_200), "a stamp far ahead is not on this timeline")
        assertEquals(null, pacer.audioDueAtMs(0, 9_000), "sound that late is not worth playing")
        assertEquals(1_900 + 40, pacer.dueAtMs(40, 1_100), "the pictures kept the original anchor")
    }

    @Test
    fun soundFollowsTheAnchorThatALateFrameMoved() {
        val pacer = LivePacer()
        pacer.dueAtMs(0, 1_000) // anchor 1_400
        assertEquals(1_400L + 500, pacer.audioDueAtMs(500, 1_000))
        pacer.dueAtMs(40, 1_540) // due 1_440, 100 ms late: the anchor moves 160 later
        assertEquals(1_560L + 500, pacer.audioDueAtMs(500, 1_540))
    }

    @Test
    fun decodeSizeCapsTheLongEdgeAndKeepsEvenSides() {
        assertEquals(null, livePreviewDecodeSize(1280, 720))
        assertEquals(1280 to 720, livePreviewDecodeSize(1920, 1080))
        assertEquals(720 to 1280, livePreviewDecodeSize(1080, 1920))
        assertEquals(null, livePreviewDecodeSize(0, 0))
    }
}
