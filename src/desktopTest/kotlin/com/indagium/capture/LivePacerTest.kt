package com.indagium.capture

import kotlin.test.Test
import kotlin.test.assertEquals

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
        val pacer = LivePacer(bufferMs = 900, reanchorLateMs = 2_000)
        pacer.dueAtMs(0, 1_000)
        assertEquals(1_900 + 400, pacer.dueAtMs(400, 3_800), "1.5 s late is within the allowance")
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
    fun decodeSizeCapsTheLongEdgeAndKeepsEvenSides() {
        assertEquals(null, livePreviewDecodeSize(1280, 720))
        assertEquals(1280 to 720, livePreviewDecodeSize(1920, 1080))
        assertEquals(720 to 1280, livePreviewDecodeSize(1080, 1920))
        assertEquals(null, livePreviewDecodeSize(0, 0))
    }
}
