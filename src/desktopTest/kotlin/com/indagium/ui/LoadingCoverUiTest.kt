package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import org.junit.After
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The "Loading file…" cover over the content must go away with the load it stands for. */
@OptIn(ExperimentalTestApi::class)
class LoadingCoverUiTest {
    private val dir = Files.createTempDirectory("loading-cover-").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun newState(restore: Boolean) = AppState(
        autosaveFile = File(dir, "state.cache"),
        restoreOnCreate = restore,
        notesDir = File(dir, "notes"),
        archiveCacheDir = File(dir, "archive-cache"),
        customCommandsDir = File(dir, "commands"),
        filterBackupsDir = File(dir, "filter-backups"),
    )

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "timed out: $what" }
            Thread.sleep(5)
        }
    }

    @Test
    fun aRestoredLogThatLoadsBeforeTheSecondFrameLeavesNoCoverBehind() = runDesktopComposeUiTest(1000, 700) {
        val log = File(dir, "small.log")
        log.writeText((1..200).joinToString("\n") { "12-24 10:00:00.%03d  1200  1200 I DemoTag: invented message $it".format(it) })
        val before = newState(restore = false)
        before.updateSettings { it.copy(acceptedLicenseVersion = LICENSE_VERSION, setupAssistantDone = true) }
        before.openFile(log)
        waitUntil("the log is open") { before.tabs.any { it.logData.size == 200 } && !before.isLoading }
        before.autosaveNow()
        before.close()

        val state = newState(restore = true)
        mainClock.autoAdvance = false
        setContent { App(state) }
        // No frame is drawn while the log loads, as when a slow first frame holds up the UI thread.
        waitUntil("the log is restored") { state.tabs.any { it.logData.size == 200 } && !state.isLoading }
        mainClock.advanceTimeBy(2_000)

        assertFalse(state.isLoading)
        assertEquals(0, onAllNodesWithText("Loading file…").fetchSemanticsNodes().size, "nothing loads any more")
        state.close()
    }
}
