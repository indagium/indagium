package com.indagium.process

import org.junit.Test
import java.util.stream.Stream
import kotlin.test.assertEquals

class ProcessDescendantsTest {
    private class FakeProcess(
        private val id: Long,
        var alive: Boolean = true,
        var children: List<ProcessHandle> = emptyList(),
    ) : ProcessHandle by ProcessHandle.current() {
        override fun pid(): Long = id

        override fun isAlive(): Boolean = alive

        override fun descendants(): Stream<ProcessHandle> = children.stream()
    }

    @Test
    fun aLongRecordingKeepsOnlyTheProcessesThatStillRun() {
        val root = FakeProcess(1)
        val followed = ProcessDescendants(root)
        // Re-parented after the first look: the root no longer lists it, but Stop must still find it.
        val leftBehind = FakeProcess(2)
        root.children = listOf(leftBehind)
        followed.sample()

        var sleep = FakeProcess(3)
        repeat(1_000) { turn ->
            sleep.alive = false
            sleep = FakeProcess(4L + turn)
            root.children = listOf(sleep)
            followed.sample()
        }

        assertEquals(setOf(leftBehind.pid(), sleep.pid()), followed.handles().map { it.pid() }.toSet())
    }

    @Test
    fun aProcessThatGotAFinishedOnesIdIsRemembered() {
        val root = FakeProcess(1)
        val followed = ProcessDescendants(root)
        val finished = FakeProcess(2)
        root.children = listOf(finished)
        followed.sample()

        finished.alive = false
        val reused = FakeProcess(2)
        root.children = listOf(reused)
        followed.sample()

        assertEquals(listOf<ProcessHandle>(reused), followed.handles())
    }
}
