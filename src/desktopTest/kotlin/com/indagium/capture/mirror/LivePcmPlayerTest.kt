@file:Suppress("MagicNumber")

package com.indagium.capture.mirror

import com.indagium.capture.FakeAudioLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [LivePcmPlayer] with a fake output line: no sound device, no FFmpeg. */
class LivePcmPlayerTest {
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    @Test
    fun writtenPcmReachesTheLineAndCloseReleasesItWithoutWaiting() {
        val lines = FakeAudioLines()
        val player = LivePcmPlayer(lineFactory = lines::open)
        waitFor("the line to open") { lines.opened == 1 }
        val loud = ShortArray(960 * LIVE_AUDIO_CHANNELS) { 1_000 }
        player.write(loud, 960)
        waitFor("sound on the line") { lines.firstSoundAtMs > 0 }
        val startedAt = System.nanoTime()
        player.close()
        assertTrue((System.nanoTime() - startedAt) / 1_000_000L < 100, "close() does not wait for the playback thread")
        player.awaitClosed(2_000)
        waitFor("the line to close") { lines.closed >= 1 }
        player.write(loud, 960) // after close: dropped, never an error
    }

    @Test
    fun aMissingOutputDeviceIsDiagnosedOnceAndNeverThrows() {
        val diagnostics = mutableListOf<String>()
        val player = LivePcmPlayer(
            onDiagnostic = { synchronized(diagnostics) { diagnostics += it } },
            lineFactory = { _, _ -> throw javax.sound.sampled.LineUnavailableException("no device") },
        )
        repeat(5) { player.write(ShortArray(960 * LIVE_AUDIO_CHANNELS), 960) }
        waitFor("the diagnosis") { synchronized(diagnostics) { diagnostics.isNotEmpty() } }
        player.awaitClosed(2_000)
        player.close()
        assertEquals(1, synchronized(diagnostics) { diagnostics.size })
        assertTrue(diagnostics.single().contains("no output device"))
    }
}
