package com.indagium.capture

import com.indagium.ui.seedStreamRecording
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which DLT and script recordings the launcher lists, and exactly what discarding one removes. */
class StreamRecordingCatalogTest {
    @get:Rule val files = TemporaryFolder()

    private fun script(root: File, name: String, state: StreamCaptureState = StreamCaptureState.STOPPED, startedEpochMs: Long = 1_000L) =
        seedStreamRecording(
            root, "scripts", name, "row\n".toByteArray(), StreamCaptureKind.SCRIPT, "Logs", "plain-text", state = state,
            startedEpochMs = startedEpochMs,
        )

    @Test
    fun stoppedAndInterruptedRecordingsAreListedNewestFirstAcrossBothFolders() {
        val root = files.newFolder()
        val older = script(root, "older.log", startedEpochMs = 1_000L)
        val interrupted = script(root, "interrupted.log", StreamCaptureState.RECORDING, startedEpochMs = 3_000L)
        val dlt = seedStreamRecording(
            root, "dlt", "capture.dlt", byteArrayOf(1), StreamCaptureKind.DLT_TCP, "DLT — host", "automotive-dlt",
            endpoint = "host:3490", startedEpochMs = 2_000L,
        )

        val entries = scanStreamRecordings(root, activeRecording = null)

        assertEquals(listOf(interrupted, dlt, older).map { it.absoluteFile }, entries.map { it.recording })
        assertEquals(listOf(true, false, false), entries.map { it.interrupted })
    }

    @Test
    fun theRecordingBeingCapturedNowIsNotListedButAnOlderUnfinishedOneIs() {
        val root = files.newFolder()
        val active = script(root, "active.log", StreamCaptureState.RECORDING)
        val crashed = script(root, "crashed.log", StreamCaptureState.RECORDING)

        val entries = scanStreamRecordings(root, activeRecording = active)

        assertEquals(listOf(crashed.absoluteFile), entries.map { it.recording })
    }

    @Test
    fun aManifestWithoutItsRecordingOrAnInvalidOrForeignManifestIsIgnored() {
        val root = files.newFolder()
        val orphan = script(root, "orphan.log")
        assertTrue(orphan.delete())
        File(root, "scripts/broken.log.capture.json").writeText("{ not json")
        val real = script(root, "real.log")
        // A copy of a manifest under another name points at a recording that is not beside it.
        StreamCaptureManifest.fileFor(real).copyTo(File(root, "scripts/copy.log.capture.json"))
        File(root, "other/stray.log.capture.json").apply { parentFile.mkdirs() }.writeText("{}")

        assertEquals(listOf(real.absoluteFile), scanStreamRecordings(root, null).map { it.recording })
        assertEquals(emptyList<StreamRecordingEntry>(), scanStreamRecordings(File(root, "missing"), null))
    }

    @Test
    fun discardingRemovesTheRecordingItsManifestAndItsSidecarsAndNothingElse() {
        val root = files.newFolder()
        val recording = seedStreamRecording(
            root, "scripts", "take.log", "row\n".toByteArray(), StreamCaptureKind.SCRIPT, "Logs", "plain-text",
            videoFileName = "take-video.mp4", videoStartEpochMs = 5L, lineTimingFileName = "take.log.line-timing",
        )
        val folder = recording.parentFile
        val sidecars = listOf("take.log.line-timing", "take-video.mp4", "take-video.mp4.start-time", "take-video.mkv.start-time").map { File(folder, it) }
        sidecars.forEach { it.writeText("x") }
        val neighbours = listOf("take2.log", "take2.log.line-timing", "take2-video.mp4", "notes.txt", "take.log.bak")
            .map { File(folder, it).apply { writeText("keep") } }
        val otherManifest = script(root, "take3.log")
        val entry = scanStreamRecordings(root, null).single { it.recording.name == "take.log" }

        assertTrue(discardStreamRecording(entry))

        assertFalse(recording.exists())
        assertFalse(StreamCaptureManifest.fileFor(recording).exists())
        sidecars.forEach { assertFalse(it.exists(), "${it.name} is removed") }
        neighbours.forEach { assertTrue(it.exists(), "${it.name} stays") }
        assertTrue(otherManifest.exists() && StreamCaptureManifest.fileFor(otherManifest).exists())
        assertEquals(listOf("take3.log"), scanStreamRecordings(root, null).map { it.recording.name })
    }

    @Test
    fun aSidecarThatCannotBeDeletedKeepsTheRecordingListedSoDiscardCanBeTriedAgain() {
        val root = files.newFolder()
        val recording = seedStreamRecording(
            root, "scripts", "take.log", "row\n".toByteArray(), StreamCaptureKind.SCRIPT, "Logs", "plain-text",
            videoFileName = "take-video.mkv", videoStartEpochMs = 5L,
        )
        // A non-empty folder where the video should be: File.delete fails on it, as on a video another program has open on Windows.
        val video = File(recording.parentFile, "take-video.mkv").apply { mkdirs() }
        File(video, "held").writeText("x")
        val entry = scanStreamRecordings(root, null).single()

        assertFalse(discardStreamRecording(entry), "a file was left behind")

        assertTrue(recording.exists())
        assertTrue(StreamCaptureManifest.fileFor(recording).exists())
        assertEquals(listOf("take.log"), scanStreamRecordings(root, null).map { it.recording.name }, "still listed, to discard again")
        File(video, "held").delete()
        assertTrue(discardStreamRecording(scanStreamRecordings(root, null).single()))
        assertFalse(video.exists())
        assertFalse(recording.exists())
    }

    @Test
    fun aManifestThatNamesAFileOutsideItsFolderNeverDeletesIt() {
        val root = files.newFolder()
        val outside = File(root, "precious.mp4").apply { writeText("keep") }
        val recording = seedStreamRecording(
            root, "scripts", "evil.log", "row\n".toByteArray(), StreamCaptureKind.SCRIPT, "Logs", "plain-text",
            videoFileName = "../precious.mp4",
        )
        val entry = scanStreamRecordings(root, null).single()

        assertTrue(discardStreamRecording(entry))

        assertTrue(outside.exists())
        assertFalse(recording.exists())
    }

    @Test
    fun aManifestCannotDiscardAnotherRecordingsSidecarsInTheSameFolder() {
        val root = files.newFolder()
        val other = script(root, "other.log")
        val otherVideo = other.resolveSibling("other-video.mp4").apply { writeText("video") }
        val otherTiming = ScriptLogReceiptTiming.fileFor(other).apply { writeText("timing") }
        val recording = seedStreamRecording(
            root, "scripts", "take.log", "row\n".toByteArray(), StreamCaptureKind.SCRIPT, "Logs", "plain-text",
            videoFileName = otherVideo.name, lineTimingFileName = otherTiming.name,
        )
        val ownVideo = recording.resolveSibling("take-video.mkv").apply { writeText("partial") }
        val ownTiming = ScriptLogReceiptTiming.fileFor(recording).apply { writeText("timing") }
        val entry = scanStreamRecordings(root, null).single { it.recording == recording }

        assertTrue(discardStreamRecording(entry))

        assertFalse(ownVideo.exists())
        assertFalse(ownTiming.exists())
        assertEquals("video", otherVideo.readText())
        assertEquals("timing", otherTiming.readText())
        assertEquals(listOf(other), scanStreamRecordings(root, null).map { it.recording })
    }

    // Another app process recording into the same folder holds the recording's lease. POSIX locks are per process, so that owner is
    // simulated through the lease's own in-process registry, as CaptureRecordingLeaseTest does.
    @Test
    fun aRecordingWhoseLeaseAnotherCaptureHoldsIsNeitherListedNorDiscardedUntilTheLeaseIsGone() {
        val root = files.newFolder()
        val live = script(root, "live.log", StreamCaptureState.RECORDING)
        val owner = requireNotNull(CaptureRecordingLease.createForFile(streamRecordingLeaseFile(live)))
        val entry = StreamRecordingEntry(live.absoluteFile, requireNotNull(StreamCaptureManifest.read(StreamCaptureManifest.fileFor(live))), true)
        try {
            assertEquals(emptyList(), scanStreamRecordings(root, null), "a recording live elsewhere is not an unfinished session")
            assertEquals(StreamRecordingDiscard.LIVE, discardUnlessLive(entry))
            assertFalse(discardStreamRecording(entry))
            assertTrue(live.exists() && StreamCaptureManifest.fileFor(live).exists(), "nothing of a live recording is deleted")
        } finally {
            owner.closeDeletingFile()
        }

        assertFalse(streamRecordingLeaseFile(live).exists(), "a finished capture removes its lease file")
        assertEquals(listOf(true), scanStreamRecordings(root, null).map { it.interrupted })
        assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(entry))
        assertFalse(live.exists())
    }

    // Another app process sharing the folder is saving a stopped recording (its save holds the use lock). That owner is simulated through
    // the lease's in-process registry, as above.
    @Test
    fun aRecordingAnotherProcessIsSavingIsNotDiscardedUntilItsSaveEnds() {
        val root = files.newFolder()
        val stopped = script(root, "stopped.log")
        val entry = scanStreamRecordings(root, null).single()
        val saving = requireNotNull(CaptureRecordingLease.createForFile(streamRecordingUseLeaseFile(stopped)))
        try {
            assertEquals(StreamRecordingDiscard.IN_USE, discardUnlessLive(entry))
            assertTrue(stopped.exists() && StreamCaptureManifest.fileFor(stopped).exists(), "nothing a save reads is deleted")
        } finally {
            saving.close()
        }

        assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(entry))
        assertFalse(stopped.exists())
        assertFalse(streamRecordingUseLeaseFile(stopped).exists(), "the lock file goes with the recording")
    }

    @Test
    fun aSaveHoldsTheUseLockAgainstOtherProcessesOnlyWhileItRuns() {
        val root = files.newFolder()
        val stopped = script(root, "stopped.log")
        val useFile = streamRecordingUseLeaseFile(stopped)

        val heldWhileSaving = useStreamRecording(stopped, onFailure = { error(it.message) }) { lockIsHeldByAnotherProcess(useFile) }

        assertTrue(heldWhileSaving, "another process cannot take the lock while the save runs")
        assertTrue(useFile.isFile, "the lock file stays in place after a save")
        assertFalse(lockIsHeldByAnotherProcess(useFile), "the save releases the lock")
        val other = requireNotNull(CaptureRecordingLease.createForFile(useFile))
        try {
            assertEquals(StreamRecordingLockFailure.HELD, useStreamRecording(stopped, onFailure = { it }) { error("already locked") })
        } finally {
            other.close()
        }
    }

    @Test
    fun discardLeavesTheRecordingIntactIfItCannotAcquireTheUseLock() {
        val root = files.newFolder()
        val stopped = script(root, "stopped.log")
        val manifest = StreamCaptureManifest.fileFor(stopped)
        val entry = scanStreamRecordings(root, null).single()
        assertTrue(streamRecordingUseLeaseFile(stopped).mkdir(), "a directory prevents opening this path as a lock file")

        assertEquals(StreamRecordingDiscard.LOCK_UNAVAILABLE, discardUnlessLive(entry))
        assertTrue(stopped.isFile)
        assertTrue(manifest.isFile)
    }

    @Test
    fun anUnavailableRecorderLeaseKeepsTheRecordingAndItsSidecars() {
        val root = files.newFolder()
        val recording = script(root, "interrupted.log", StreamCaptureState.RECORDING)
        val entry = scanStreamRecordings(root, activeRecording = null).single()
        val manifest = StreamCaptureManifest.fileFor(recording)
        val sidecar = ScriptLogReceiptTiming.fileFor(recording).apply { writeText("timing") }
        val lease = streamRecordingLeaseFile(recording)
        assertTrue(lease.mkdir())

        assertTrue(scanStreamRecordings(root, activeRecording = null).isEmpty())
        assertEquals(StreamRecordingDiscard.LOCK_UNAVAILABLE, discardUnlessLive(entry))
        val failure = assertFailsWith<IllegalStateException> { awaitStreamRecordingFinished(recording, waitMs = 0L) }
        assertEquals(StreamRecordingLockFailure.UNAVAILABLE.message, failure.message)
        assertTrue(listOf(recording, manifest, sidecar).all { it.isFile })
        assertTrue(lease.isDirectory)

        assertTrue(lease.delete())
        assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(entry))
    }

    @Test
    fun anExportWaitsForTheCaptureToFinishItsFilesAndGivesUpWhileItStillHoldsTheLease() {
        val root = files.newFolder()
        val finishing = script(root, "finishing.log", StreamCaptureState.RECORDING)
        val owner = requireNotNull(CaptureRecordingLease.createForFile(streamRecordingLeaseFile(finishing)))
        // Still finalizing its video: the wait ends with false, and only after the time it was given.
        val started = System.nanoTime()
        assertFalse(awaitStreamRecordingFinished(finishing, waitMs = 300L))
        assertTrue(System.nanoTime() - started >= 300_000_000L)

        // The capture lets go while an export waits: the wait ends then, well before its limit.
        val release = Thread {
            Thread.sleep(200L)
            owner.closeDeletingFile()
        }.apply { start() }
        val waitStarted = System.nanoTime()
        assertTrue(awaitStreamRecordingFinished(finishing, waitMs = 10_000L))
        assertTrue(System.nanoTime() - waitStarted < 5_000_000_000L)
        release.join()

        // A recording nobody holds (a finished one, or one an older build left without a lease file) never waits.
        assertTrue(awaitStreamRecordingFinished(finishing, waitMs = 0L))
    }

    @Test
    fun aLeaseFileACrashLeftBehindNeitherHidesTheRecordingNorOutlivesItsDiscard() {
        val root = files.newFolder()
        val crashed = script(root, "crashed.log", StreamCaptureState.RECORDING)
        val leaseFile = streamRecordingLeaseFile(crashed).apply { writeText("") }

        val entry = scanStreamRecordings(root, null).single()

        assertTrue(entry.interrupted)
        assertTrue(discardStreamRecording(entry))
        assertFalse(crashed.exists())
        assertFalse(leaseFile.exists())
        assertEquals(emptyList(), root.resolve("scripts").listFiles().orEmpty().toList(), "nothing stays behind, hidden files included")
    }

    @Test
    fun aSaveThatFindsItsRecordingDiscardedLeavesNoLockFile() {
        val root = files.newFolder()
        val stopped = script(root, "stopped.log")
        assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(scanStreamRecordings(root, null).single()))

        assertEquals("ran", useStreamRecording(stopped, onFailure = { error(it.message) }) { "ran" })

        assertFalse(streamRecordingUseLeaseFile(stopped).exists())
    }

    @Test
    fun aRecordersLockACrashLeftBehindKeepsNoSaveFromAReadOnlyFolderButStillRefusesADiscard() {
        val root = files.newFolder()
        val crashed = script(root, "crashed.log")
        val folder = crashed.parentFile
        val lock = streamRecordingLeaseFile(crashed)
        assertTrue(lock.createNewFile() && lock.setReadOnly())
        assumeTrue(!Files.isWritable(lock.toPath()))
        assertEquals(StreamRecordingLockFailure.UNAVAILABLE.message, streamRecordingLeaseError(crashed), "in a folder that can be written to")
        val entry = scanStreamRecordings(root, null).single()
        assumeTrue(folder.setWritable(false) && !Files.isWritable(folder.toPath()))
        try {
            assertNull(streamRecordingLeaseError(crashed))
            assertTrue(awaitStreamRecordingFinished(crashed, waitMs = 0))
            assertEquals(StreamRecordingDiscard.LOCK_UNAVAILABLE, discardUnlessLive(entry))
            assertTrue(crashed.isFile && StreamCaptureManifest.fileFor(crashed).isFile)
        } finally {
            folder.setWritable(true)
        }
    }

    @Test
    fun inAReadOnlyFolderARecordingCanBeSavedWithOrWithoutItsLockFileButNotDiscarded() {
        val root = files.newFolder()
        val stopped = script(root, "stopped.log")
        val folder = stopped.parentFile
        val useFile = streamRecordingUseLeaseFile(stopped)
        for (lockFileLeft in listOf(false, true)) {
            if (lockFileLeft) assertTrue(useFile.createNewFile() && useFile.setReadOnly())
            assumeTrue(folder.setWritable(false) && !Files.isWritable(folder.toPath()))
            try {
                assertEquals("saved", useStreamRecording(stopped, onFailure = { it.message }) { "saved" })
                assertEquals(StreamRecordingDiscard.NOT_DELETED, discardUnlessLive(scanStreamRecordings(root, null).single()))
                assertTrue(stopped.isFile && StreamCaptureManifest.fileFor(stopped).isFile)
            } finally {
                folder.setWritable(true)
            }
        }
    }

    // Some network shares open the lock file but cannot lock it. Recording works there, so saving and listing must too.
    @Test
    fun onAVolumeWithoutFileLocksRecordingsCanBeSavedAndListedButOneMarkedRecordingIsNeverDeleted() {
        val root = files.newFolder()
        val stopped = script(root, "stopped.log", startedEpochMs = 2_000L)
        val unfinished = script(root, "unfinished.log", StreamCaptureState.RECORDING)
        val osLock = CaptureRecordingLease.osLock
        CaptureRecordingLease.osLock = { channel ->
            check(channel.isOpen)
            throw IOException("No locks available")
        }
        try {
            // This process records it: its own lease still counts here.
            val recorder = requireNotNull(CaptureRecordingLease.createForFile(streamRecordingLeaseFile(unfinished)))
            assertTrue(recorder.thisProcessOnly)
            assertEquals(STREAM_RECORDING_LEASE_HELD_MESSAGE, streamRecordingLeaseError(unfinished))
            assertEquals(listOf(stopped.absoluteFile), scanStreamRecordings(root, null).map { it.recording })
            recorder.close()

            for (recording in listOf(stopped, unfinished)) {
                assertNull(streamRecordingLeaseError(recording))
                assertTrue(awaitStreamRecordingFinished(recording, waitMs = 0L))
                assertEquals("saved", useStreamRecording(recording, onFailure = { it.message }) { "saved" })
                val nested = useStreamRecording(recording, onFailure = { it }) { useStreamRecording(recording, onFailure = { it }) { null } }
                assertEquals(StreamRecordingLockFailure.HELD, nested, "this process still takes turns with itself")
            }
            val entries = scanStreamRecordings(root, null)
            assertEquals(listOf(false, true), entries.map { it.interrupted })
            assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(entries.first()))
            assertEquals(StreamRecordingDiscard.LOCK_UNAVAILABLE, discardUnlessLive(entries.last()), "it may be live in another process")
            assertTrue(unfinished.isFile && StreamCaptureManifest.fileFor(unfinished).isFile)
        } finally {
            CaptureRecordingLease.osLock = osLock
        }
        assertEquals(StreamRecordingDiscard.DELETED, discardUnlessLive(scanStreamRecordings(root, null).single()))
        assertEquals(emptyList(), root.resolve("scripts").listFiles().orEmpty().toList())
    }
}
