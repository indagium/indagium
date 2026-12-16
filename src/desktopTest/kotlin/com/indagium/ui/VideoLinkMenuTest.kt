package com.indagium.ui

import androidx.compose.ui.graphics.ImageBitmap
import com.indagium.capture.ScriptLogReceiptTiming
import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogCapability
import com.indagium.model.LogEntry
import com.indagium.model.LogTab
import com.indagium.model.VideoAnchor
import com.indagium.model.VideoAttachment
import com.indagium.model.VideoSource
import com.indagium.utils.parseLogContent
import com.indagium.video.VideoPlayerController
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoLinkMenuTest {
    @get:Rule val files = TemporaryFolder()

    private class FakeVideo(override var positionMs: Long) : VideoPlayerController {
        override val currentFrame: ImageBitmap? = null
        override val durationMs: Long = VIDEO_MS
        override val isPlaying: Boolean = false
        override val volume: Float = 1f
        override val isMuted: Boolean = false
        override val error: String? = null
        var seekedTo: Long? = null

        override fun play() = Unit

        override fun pause() = Unit

        override fun seek(ms: Long) { seekedTo = ms }

        override fun setRate(rate: Float) = Unit

        override fun setVolume(volume: Float) = Unit

        override fun setMuted(muted: Boolean) = Unit

        override fun grabCurrentFrame(): ByteArray? = null

        override fun grabFrameAt(ms: Long): ByteArray? = null

        override fun close() = Unit
    }

    private val video = FakeVideo(positionMs = 5_000L)

    private fun withTab(text: String, profileId: String? = null, change: (LogTab) -> LogTab = { it }, check: (AppState) -> Unit) {
        val profile = profileId?.let { id -> BUILTIN_LOG_FORMAT_PROFILES.first { it.id == id } }
        val parsed = parseLogContent(text.byteInputStream(), fileName = "phone.txt", profile = profile)
        val state = AppState(videoControllerFactory = { video })
        try {
            val attachment = VideoAttachment(VideoSource.LocalFile("/videos/repro.mp4"), "repro.mp4", durationMs = VIDEO_MS)
            val capabilities = com.indagium.model.deriveLogCapabilities(
                assertNotNull(parsed.profile), parsed.entries, sourceClockId = "phone.txt", sourceLookupSupported = true,
            )
            state.tabs = listOf(
                change(mkTab(TAB, "phone.txt", parsed.entries).copy(logCapabilities = capabilities, attachedVideo = attachment)),
            )
            check(state)
        } finally {
            state.close()
        }
    }

    private fun AppState.menuEntry(row: LogEntry): CtxMenuEntry {
        val tab = assertNotNull(tab(TAB))
        return videoLinkMenuEntry(this, tab, row.id, logCapabilitiesForTab(tab)[LogCapability.VIDEO_LINKING])
    }

    private fun AppState.row(index: Int): LogEntry = assertNotNull(tab(TAB)).logData[index]

    private fun AppState.anchor(): VideoAnchor? = assertNotNull(tab(TAB)).attachedVideo?.anchor

    private fun link(entry: CtxMenuEntry): CtxMenuEntry.VideoActions =
        assertIs<CtxMenuEntry.VideoActions>(entry, (entry as? CtxMenuEntry.Action)?.label)

    @Test
    fun aVideoAttachedByHandCanBeLinkedForTheFirstTime() {
        val logs = listOf(
            "01-01 00:00:10.064   934   934 D AppOps  : AppOpsService published\n" +
                "01-01 00:00:12.064   934   934 D AppOps  : second row\n",
            "12-15 07:27:48.092 +0000  2177  2177 D MyTag   : My message \n" +
                "12-15 07:27:50.092 +0000  2177  2177 D MyTag   : second row\n",
        )
        for (log in logs) {
            withTab(log) { state ->
                val first = link(state.menuEntry(state.row(0)))
                assertFalse(first.showEnabled, "Nothing is linked yet, so there is no position to show")
                first.onLink()
                assertEquals(VideoAnchor(videoMs = 5_000L, logId = state.row(0).id), state.anchor())

                val second = link(state.menuEntry(state.row(1)))
                assertTrue(second.showEnabled)
                second.onShow()
                assertEquals(7_000L, video.seekedTo)
            }
        }
    }

    @Test
    fun aRowOutsideTheVideoCanReplaceTheLinkAndAClearedLinkCanBeMadeAgain() {
        val log = "01-01 00:00:10.000   934   934 D AppOps  : first\n01-01 00:59:10.000   934   934 D AppOps  : after the video\n"
        withTab(log) { state ->
            link(state.menuEntry(state.row(0))).onLink()

            val outside = link(state.menuEntry(state.row(1)))
            assertFalse(outside.showEnabled)
            outside.onLink()
            assertEquals(state.row(1).id, state.anchor()?.logId)

            state.clearVideoAnchor(TAB)
            assertNull(state.anchor())
            link(state.menuEntry(state.row(0))).onLink()
            assertEquals(state.row(0).id, state.anchor()?.logId)
        }
    }

    @Test
    fun aRowWithoutATimeCannotBeLinked() {
        withTab("01-01 00:00:10.064   934   934 D AppOps  : timed\nno time here\n") { state ->
            val entry = assertIs<CtxMenuEntry.Action>(state.menuEntry(state.row(1)))
            assertFalse(entry.enabled)
        }
        withTab("no time here\n", profileId = "plain-text") { state ->
            val entry = assertIs<CtxMenuEntry.Action>(state.menuEntry(state.row(0)))
            assertFalse(entry.enabled)
            assertTrue(entry.label.startsWith("Video linking unavailable"), entry.label)
        }
    }

    @Test
    fun aPlainTextScriptCaptureLinksByTheTimeItsLinesArrived() {
        val file = files.newFile("log.line-timing")
        DataOutputStream(file.outputStream()).use { out ->
            listOf(1L to 100_000L, 2L to 103_000L).forEach { (line, time) ->
                out.writeLong(line)
                out.writeLong(time)
            }
        }
        val timing = assertNotNull(ScriptLogReceiptTiming.read(file))
        val arrival = { tab: LogTab ->
            tab.copy(
                attachedVideo = tab.attachedVideo?.copy(usesScriptLogReceiptTiming = true, linkCleared = true),
                scriptLogReceiptTiming = timing,
            )
        }
        // The last row has no arrival time, as when the recording ended before it was noted.
        withTab("first row\nsecond row\nlate row\n", profileId = "plain-text", change = arrival) { state ->
            link(state.menuEntry(state.row(0))).onLink()
            link(state.menuEntry(state.row(1))).onShow()
            assertEquals(8_000L, video.seekedTo)
            assertFalse(assertIs<CtxMenuEntry.Action>(state.menuEntry(state.row(2))).enabled)
        }
    }

    private companion object {
        const val TAB = "tab"
        const val VIDEO_MS = 60_000L
    }
}
