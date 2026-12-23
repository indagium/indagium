package com.indagium.capture

import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// Spacing between the synthetic capture's rows.
private const val MARKER_TEST_ROW_MS = 1_000L

/** `ordinalRangeForElapsedWindow`/`captureLogEntriesForOrdinals` back AppState.markIssue's window scan. */
class CaptureMarkerWindowTest {
    private fun row(ordinal: Int): Pair<String, Long> =
        "01-01 00:00:0$ordinal.000     1     1 I Tag$ordinal   : line $ordinal" to ordinal * MARKER_TEST_ROW_MS

    // A separator takes no row ordinal. This one sits between rows 2 and 3.
    private val separator = "--------- beginning of main" to MARKER_TEST_ROW_MS * 2 + MARKER_TEST_ROW_MS / 2

    private fun fiveRowsWithASeparator() = listOf(row(1), row(2), separator, row(3), row(4), row(5))

    @Test
    fun windowFullyInsideReturnsExactOrdinalBounds() = withSession { session ->
        writeSparseCapture(session, fiveRowsWithASeparator())

        assertEquals(2..4, ordinalRangeForElapsedWindow(session, 2_000, 4_000))
    }

    @Test
    fun windowClippedAtTheStartOnlyIncludesRowsFromTheRequestedStart() = withSession { session ->
        writeSparseCapture(session, fiveRowsWithASeparator())

        // The window starts before the capture began; only rows 1..2 fall at or before endMs=2000.
        assertEquals(1..2, ordinalRangeForElapsedWindow(session, -1_000, 2_000))
    }

    @Test
    fun windowWithNoMatchingRowsReturnsNull() = withSession { session ->
        writeSparseCapture(session, fiveRowsWithASeparator())

        assertNull(ordinalRangeForElapsedWindow(session, 10_000, 20_000))
    }

    @Test
    fun separatorLinesNeverContributeAnOrdinalEvenAloneInTheWindow() = withSession { session ->
        writeSparseCapture(session, fiveRowsWithASeparator())

        // A window that covers only the separator (elapsed 2500) and no row.
        assertNull(ordinalRangeForElapsedWindow(session, 2_400, 2_600))
    }

    @Test
    fun neverReadsPastTheFrozenIndexPrefix() = withSession { session ->
        val rows = (1..5).map(::row)
        // Rows a second apart close one block each.
        writeSparseCapture(session, rows)
        // Freeze after the third block: rows 4 and 5 exist on disk (the recorder kept writing after the press) but must
        // not be visible.
        val metadata = CaptureSyncMetadata.parse(session.syncFile.readText())
        val logBytes = rows.take(3).sumOf { (line, _) -> "$line\n".toByteArray().size }.toLong()
        val frozen = session.copy(
            frozenLogBytes = logBytes,
            frozenBlockIndexBytes = session.blockIndexFile.readLines().take(3).sumOf { it.toByteArray().size + 1L },
            syncMetadataOverride = metadata.copy(
                logBytes = logBytes,
                rowCount = 3,
                segments = listOf(metadata.segments.single().copy(lastRowExclusive = 4)),
            ),
        )

        assertEquals(1..3, ordinalRangeForElapsedWindow(frozen, 1_000, 5_000))
    }

    @Test
    fun emptyOrMissingIndexReturnsNull() = withSession { session ->
        assertNull(ordinalRangeForElapsedWindow(session, 0, 10_000))
        writeSparseCapture(session, emptyList())
        assertNull(ordinalRangeForElapsedWindow(session, 0, 10_000))
    }

    @Test
    fun captureLogEntriesForOrdinalsParsesOnlyTheWantedRowsFromDisk() = withSession { session ->
        writeSparseCapture(session, listOf(row(1), row(2), row(3)))

        val entries = captureLogEntriesForOrdinals(session, setOf(1, 3))

        assertEquals(listOf(1, 3), entries.map { it.id })
        assertEquals("Tag1", entries[0].tag)
        assertEquals("Tag3", entries[1].tag)
    }

    private fun withSession(block: (CaptureSession) -> Unit) {
        val directory = Files.createTempDirectory("marker-window").toFile()
        try {
            block(
                CaptureSession(
                    id = "marker-window",
                    directory = File(directory, "session"),
                    device = CaptureDevice("serial", "device", "fixture"),
                    settings = CaptureSettings(recordVideo = false, freeSpaceReserveBytes = 0),
                    startedEpochMs = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(),
                ),
            )
        } finally {
            directory.deleteRecursively()
        }
    }
}
