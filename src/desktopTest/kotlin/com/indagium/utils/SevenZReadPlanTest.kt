package com.indagium.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val MB = 1L shl 20

/**
 * A 7z scan sniffs unfamiliar-name entries only where that costs little: in a solid 7z, reaching an entry decompresses every
 * entry before it.
 */
class SevenZReadPlanTest {
    /** Runs the plan over [entries] as the scan does, opening every entry it reads; returns which entries it allowed. */
    private fun allowed(entries: List<Pair<String, Long>>, budget: Long = 64 * MB): Map<String, Boolean> {
        val plan = SevenZReadPlan(entries, budget)
        return entries.associate { (name, _) ->
            val read = plan.next()
            val sniff = entrySniff(name)
            if (sniff == EntrySniff.NAMED || sniff == EntrySniff.UNFAMILIAR && read.unfamiliarAllowed) read.opened()
            name to read.unfamiliarAllowed
        }
    }

    @Test
    fun anUnfamiliarEntryBehindALargeOneAfterTheLastLogIsNotSniffed() {
        val plan = allowed(listOf("bugreport.txt" to MB, "FS/data/dump" to 600 * MB, "FS/proc/notes" to 12))

        assertTrue(plan.getValue("FS/data/dump"), "right after the log: only the log's rest is skipped to reach it")
        assertFalse(plan.getValue("FS/proc/notes"), "reaching it would decompress the whole dump")
    }

    @Test
    fun unfamiliarEntriesBeforeTheLastLogCostNothingExtra() {
        val plan = allowed(listOf("FS/data/dump" to 600 * MB, "FS/proc/notes" to 12, "logcat.txt" to MB))

        assertTrue(plan.getValue("FS/data/dump"))
        assertTrue(plan.getValue("FS/proc/notes"), "the scan decompresses through it anyway to reach logcat.txt")
    }

    @Test
    fun theSkipBudgetIsSharedByEverySniffAfterTheLastLog() {
        val entries = listOf("main.log" to 0L, "a" to 30 * MB, "b" to 30 * MB, "c" to 30 * MB, "d" to 1L)

        val plan = allowed(entries)

        assertTrue(plan.getValue("a"), "no skip")
        assertTrue(plan.getValue("b"), "30 MB skipped: 30 of 64")
        assertTrue(plan.getValue("c"), "60 of 64")
        assertFalse(plan.getValue("d"), "another 30 MB would exceed 64")
    }

    @Test
    fun videosNamedEntriesAndNestedTarsSpendNothingAndATarCountsAsRead() {
        val plan = allowed(listOf("main.log" to 0L, "screen.mp4" to 500 * MB, "late.dlt" to MB, "inner.tar" to 10 * MB, "x" to 1L))

        assertTrue(plan.getValue("screen.mp4"))
        assertTrue(plan.getValue("late.dlt"))
        assertTrue(plan.getValue("x"), "the tar was read through, so the decoder is already at x")
    }

    @Test
    fun entryNamesAreSortedIntoWhatTheScanReads() {
        assertEquals(EntrySniff.NAMED, entrySniff("bugreport-2026.txt"))
        assertEquals(EntrySniff.NAMED, entrySniff("FS/data/anr/anr_2026"))
        assertEquals(EntrySniff.NAMED, entrySniff("capture.dlt"))
        assertEquals(EntrySniff.NONE, entrySniff("libs/x.so"))
        assertEquals(EntrySniff.UNFAMILIAR, entrySniff("FS/proc/notes"))
        assertEquals(EntrySniff.UNFAMILIAR, entrySniff("results.out"))
    }
}
