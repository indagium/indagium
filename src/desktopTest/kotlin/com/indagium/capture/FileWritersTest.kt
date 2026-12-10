package com.indagium.capture

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileWritersTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun aStalledLsofCostsStopNoMoreThanItsTimeout() {
        // An lsof that never answers (and never closes its output): the lookup gives up at its timeout instead of waiting on it.
        val stalled = files.newFile("lsof").apply {
            writeText("#!/bin/sh\nsleep 30\n")
            setExecutable(true)
        }
        assumeTrue(stalled.canExecute())
        val target = files.newFile("video.mkv")

        val started = System.nanoTime()
        val writers = lsofWriters(target, listOf(stalled.absolutePath), timeoutMs = 300L)
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertNull(writers, "no answer, never \"nobody writes it\"")
        assertTrue(tookMs < 5_000, "the lookup ended at its timeout, not when lsof did: $tookMs ms")
    }
}
