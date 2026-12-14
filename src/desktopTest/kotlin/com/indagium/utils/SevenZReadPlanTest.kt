package com.indagium.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val MB = 1L shl 20

/** Worst-case skips to reach optional probes in solid or multi-block archives. */
class SevenZReadPlanTest {
    /** Simulate the scanner's name rules and bounded reads. The result says which files were opened. */
    private fun opened(entries: List<Pair<String, Long>>): Map<String, Boolean> {
        val plan = SevenZReadPlan()
        return entries.associate { (name, size) ->
            var optional = false
            var read = false
            if (!isVideoEntryName(name)) {
                candidateKindFromContent(name, plan.unfamiliarAllowed) { fallback ->
                    read = true
                    optional = fallback
                    LogContentKind.TEXT
                }
            }
            plan.record(size, if (read) minOf(size, CONTENT_SNIFF_BYTES.toLong()) else 0L, optional)
            name to read
        }
    }

    @Test
    fun anUnfamiliarEntryBehindALargeOneAfterTheLastLogIsNotSniffed() {
        val plan = opened(listOf("bugreport.txt" to MB, "FS/data/dump" to 600 * MB, "FS/proc/notes" to 12))

        assertTrue(plan.getValue("FS/data/dump"), "right after the log: only the log's rest is skipped to reach it")
        assertFalse(plan.getValue("FS/proc/notes"), "reaching it would decompress the whole dump")
    }

    @Test
    fun aLaterLogInAnotherBlockDoesNotMakeAnExpensiveProbeFree() {
        val plan = opened(listOf("data.so" to 600 * MB, "notes" to 12L, "logcat.txt" to MB, "short.out" to 10L))

        assertFalse(plan.getValue("data.so"))
        assertFalse(plan.getValue("notes"))
        assertTrue(plan.getValue("logcat.txt"))
        assertTrue(plan.getValue("short.out"))
    }

    @Test
    fun theSkipBudgetIsSharedByEverySniffAfterTheLastLog() {
        val entries = listOf("main.log" to 0L, "a" to 30 * MB, "b" to 30 * MB, "c" to 30 * MB, "d" to 1L)

        val plan = opened(entries)

        assertTrue(plan.getValue("a"), "no skip")
        assertTrue(plan.getValue("b"), "30 MB skipped: 30 of 64")
        assertTrue(plan.getValue("c"), "60 of 64")
        assertFalse(plan.getValue("d"), "another 30 MB would exceed 64")
    }

    @Test
    fun requiredReadsDoNotResetTheSharedBudget() {
        val plan = opened(listOf("screen.mp4" to 40 * MB, "notes" to 1L, "late.dlt" to 30 * MB, "extra" to 1L))

        assertFalse(plan.getValue("screen.mp4"))
        assertTrue(plan.getValue("notes"))
        assertTrue(plan.getValue("late.dlt"))
        assertFalse(plan.getValue("extra"))
    }

    @Test
    fun unreadTailsCountAndAnEmptyRequiredEntryDoesNotMoveTheDecoder() {
        val plan = SevenZReadPlan()
        plan.record(100 * MB, MB, optional = false)
        plan.record(0L, 0L, optional = false)
        assertFalse(plan.unfamiliarAllowed)
        plan.record(Long.MAX_VALUE, 0L, optional = false)
        assertFalse(plan.unfamiliarAllowed)
        plan.record(10 * MB, 10 * MB, optional = false)
        assertTrue(plan.unfamiliarAllowed)
    }

    @Test
    fun entryNamesAreSortedIntoWhatTheScanReads() {
        val names = listOf("bugreport-2026.txt", "FS/data/anr/anr_2026", "capture.dlt", "libs/x.so", "FS/proc/notes", "results.out")
        val plan = opened(listOf("large.so" to 100 * MB) + names.map { it to 0L })
        assertEquals(names.take(3), plan.filterValues { it }.keys.toList())
    }
}
