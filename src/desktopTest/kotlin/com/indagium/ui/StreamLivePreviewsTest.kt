package com.indagium.ui

import com.indagium.capture.LiveRecordingPreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val STOP_WAIT_MS = 10_000L

/** The per-tab shared live picture: one decoder for the tile and the AI, stopped by the last release. Real (idle) previews of files that never appear. */
class StreamLivePreviewsTest {
    @get:Rule val files = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val created = mutableListOf<LiveRecordingPreview>()

    @After
    fun tearDown() {
        created.forEach(LiveRecordingPreview::close)
        scope.cancel()
    }

    private fun hub(aiHoldMs: Long = 30_000L) = StreamLivePreviews(scope, aiHoldMs).also { hub ->
        hub.factory = { file -> LiveRecordingPreview(file, "previews-test").also { created += it } }
    }

    private fun file(name: String = "never-written.mkv") = File(files.root, name)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + STOP_WAIT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    @Test
    fun holdersShareOnePreviewAndTheLastReleaseStopsIt() {
        val hub = hub()
        val first = hub.acquire("t", file())
        val second = hub.acquire("t", file())
        assertSame(first.preview, second.preview)
        assertEquals(1, created.size)

        first.release()
        first.release() // idempotent: it must not take the second holder's share
        assertFalse(created.single().awaitStopped(300), "still held by the second holder")
        assertSame(second.preview, hub.current("t"))

        second.release()
        assertTrue(created.single().awaitStopped(STOP_WAIT_MS), "the last release stops the decoder")
        assertNull(hub.current("t"))
        assertNotSame(created.single(), hub.acquire("t", file()).preview, "a later acquire starts a fresh preview")
        assertEquals(2, created.size)
    }

    @Test
    fun theAiKeepsThePictureAfterTheTileLetsGoAndLetsGoWhenItsHoldExpires() {
        val hub = hub(aiHoldMs = 400)
        val tile = hub.acquire("t", file())
        val read = hub.holdForAi("t", file())
        assertSame(tile.preview, read, "the AI reads the picture the tile shows")
        tile.release()
        assertFalse(created.single().awaitStopped(200), "the AI still holds it")
        assertTrue(hub.aiHolds("t"))

        waitFor("the AI hold to expire") { !hub.aiHolds("t") }
        assertTrue(created.single().awaitStopped(STOP_WAIT_MS), "no holder is left, so the decoder stops")
    }

    @Test
    fun aPictureWhoseHoldExpiredStillVouchesForAGestureUntilTheRecordingChangesOrTheCaptureEnds() {
        val hub = hub(aiHoldMs = 100)
        val read = hub.holdForAi("t", file()).state
        assertNull(hub.screenProblem("t", read))
        waitFor("the AI hold to expire") { !hub.aiHolds("t") && hub.current("t") == null }
        assertTrue(created.single().awaitStopped(STOP_WAIT_MS))
        assertNull(hub.screenProblem("t", read), "nobody looked for a while; the recording goes on")
        assertNull(hub.screenProblem("t"))

        val tile = hub.acquire("t", file())
        assertNotSame(created.first(), tile.preview)
        assertNull(hub.screenProblem("t", read), "another decoder reads the same recording")
        tile.release()
        assertNull(hub.screenProblem("t", read))
        assertNull(hub.screenProblem("t", tile.preview.state))
        assertTrue(hub.screenProblem("other", read).orEmpty().contains("preview changed"), "only for its own tab")

        val next = hub.acquire("t", file("next.mkv"))
        assertTrue(hub.screenProblem("t", read).orEmpty().contains("preview changed"), "the tab records something else")
        next.release()
        assertTrue(hub.screenProblem("t", read).orEmpty().contains("preview changed"))
        assertNull(hub.screenProblem("t", next.preview.state))

        hub.discard("t")
        assertTrue(hub.screenProblem("t", next.preview.state).orEmpty().contains("preview changed"), "the capture is over")
    }

    @Test
    fun aDecoderThatFailedBeforeItsLastReleaseStillRefusesAGesture() {
        val hub = hub()
        val broken = file("broken.mkv").apply { writeText("not a video") }
        val lease = hub.acquire("t", broken)
        val source = lease.preview.state
        lease.preview.finish()
        waitFor("the decoder to give up") { source.value.screenProblem() != null }
        val problem = hub.screenProblem("t", source)
        lease.release()
        assertEquals(problem, hub.screenProblem("t", source))

        val replacement = hub.acquire("t", broken)
        assertEquals(problem, hub.screenProblem("t", source), "a new decoder does not make the broken one's picture right")
        replacement.release()
    }

    @Test
    fun aPictureOfAnEarlierDecoderIsRefusedOnceTheCurrentOneSaysItIsOver() {
        val hub = hub()
        val recording = file("growing.mkv").apply { writeText("not a video") }
        val first = hub.acquire("t", recording)
        val source = first.preview.state
        first.release()
        val current = hub.acquire("t", recording)
        current.preview.finish()
        waitFor("the decoder to give up") { current.preview.state.value.screenProblem() != null }
        assertEquals(current.preview.state.value.screenProblem(), hub.screenProblem("t", source))
        current.release()
    }

    @Test
    fun everyAiReadRenewsTheHoldAndAlsoHoldsTheOnlyPreview() {
        val hub = hub(aiHoldMs = 600)
        val first = hub.holdForAi("t", file())
        Thread.sleep(300)
        assertSame(first, hub.holdForAi("t", file()), "a second read reuses the hold")
        Thread.sleep(400)
        assertTrue(hub.aiHolds("t"), "the second read renewed the 600 ms hold")
        assertEquals(1, created.size)
        waitFor("the renewed hold to expire") { !hub.aiHolds("t") }
        assertTrue(first.awaitStopped(STOP_WAIT_MS))
    }

    @Test
    fun discardingATabStopsThePictureAndTheAiHoldWhoeverStillHoldsALease() {
        val hub = hub()
        val tile = hub.acquire("t", file())
        hub.holdForAi("t", file())
        hub.discard("t")
        assertTrue(created.single().awaitStopped(STOP_WAIT_MS))
        assertFalse(hub.aiHolds("t"))
        assertNull(hub.current("t"))
        tile.release() // a late release after the discard is harmless
    }

    @Test
    fun aDifferentRecordingForTheSameTabReplacesTheStalePicture() {
        val hub = hub()
        val old = hub.acquire("t", file("a.mkv"))
        val next = hub.acquire("t", file("b.mkv"))
        assertNotSame(old.preview, next.preview)
        assertTrue(old.preview.awaitStopped(STOP_WAIT_MS))
        old.release()
        assertSame(next.preview, hub.current("t"), "releasing the stale lease leaves the new picture alone")
    }

    @Test
    fun aPictureOnlyTheAiHoldsIsNotDisplayedAndATileDisplaysItWhileItHoldsIt() {
        val hub = hub()
        val preview = hub.holdForAi("t", file())
        assertFalse(preview.isDisplayed, "the AI reads one picture on request; nobody watches the rest")

        val tile = hub.acquire("t", file())
        val secondTile = hub.acquire("t", file())
        assertTrue(preview.isDisplayed)
        tile.release()
        assertTrue(preview.isDisplayed, "another tile still shows it")
        secondTile.release()
        assertFalse(preview.isDisplayed, "only the AI holds it again")
        assertSame(preview, hub.current("t"))
    }
}
