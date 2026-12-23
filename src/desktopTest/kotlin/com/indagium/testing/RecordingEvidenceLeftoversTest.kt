package com.indagium.testing

import com.indagium.testing.store.RecordingEvidenceFiles
import com.indagium.testing.store.TestLibraryStore
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TWO_DAYS_MS = 2L * 24L * 60L * 60L * 1000L

/** What a crash leaves in a recordings folder is removed once it is old; a running save and real recordings stay. */
class RecordingEvidenceLeftoversTest {
    private val dir = tempTestingDir()
    private val recordings = File(dir, "assets/suite-1/recordings")

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun folder(name: String, ageMs: Long): File {
        val folder = File(recordings, name)
        File(folder, "video").mkdirs()
        File(folder, "recording.json").writeText("{}")
        File(folder, "video/timeline-1.mkv").writeText("x")
        folder.walkBottomUp().forEach { assertTrue(it.setLastModified(System.currentTimeMillis() - ageMs)) }
        return folder
    }

    @Test
    fun anOldLeftoverIsRemovedAndAFreshOneAndRealRecordingsStay() {
        val old = folder(".staging-111", TWO_DAYS_MS)
        val fresh = folder(".staging-222", 0L)
        val stillWritten = folder(".staging-333", TWO_DAYS_MS)
        assertTrue(File(stillWritten, "video/timeline-1.mkv").setLastModified(System.currentTimeMillis()))
        val real = folder("rec-1", TWO_DAYS_MS)

        RecordingEvidenceFiles(dir).removeLeftovers()

        assertFalse(old.exists())
        assertTrue(fresh.exists())
        assertTrue(stillWritten.exists(), "one new file means a save may still be writing")
        assertTrue(File(real, "recording.json").isFile)
    }

    @Test
    fun aReplacedRecordingIsRemovedOnlyWhenItsReplacementIsThere() {
        folder("rec-1", TWO_DAYS_MS)
        val replaced = folder(".staging-rec-1-old", TWO_DAYS_MS)
        val onlyCopy = folder(".staging-rec-2-old", TWO_DAYS_MS)

        RecordingEvidenceFiles(dir).removeLeftovers()

        assertFalse(replaced.exists())
        assertTrue(onlyCopy.exists())
    }

    @Test
    fun openingTheLibraryRemovesOldLeftovers() {
        val old = folder(".staging-111", TWO_DAYS_MS)

        TestLibraryStore(dir, cleanup = { it() })

        assertFalse(old.exists())
    }
}
