package com.indagium.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReadOnlySessionTest {
    private fun newState(dir: File, writable: Boolean, restore: Boolean = false) = AppState(
        autosaveFile = File(dir, "autosave.cache"),
        restoreOnCreate = restore,
        autoExportNotes = false,
        notesDir = File(dir, "notes"),
        archiveCacheDir = File(dir, "archive"),
        customCommandsDir = File(dir, "commands"),
        controlTokenFile = File(dir, "token"),
        sourceIndexFile = File(dir, "source-index"),
        testingDir = File(dir, "testing"),
        sessionWritable = writable,
    )

    @Test
    fun readOnlyStateNeverCreatesTheAutosaveFileAcrossSettingsChangesAndClose() {
        val dir = createTempDirectory("read-only-new").toFile()
        val state = newState(dir, writable = false)
        try {
            val autosave = File(dir, "autosave.cache")
            state.autosaveNow()
            state.autosaveInBackground()
            state.settings = state.settings.copy(fontSize = state.settings.fontSize + 1)
            state.autosaveNow()
            state.autosaveInBackground()
            Thread.sleep(500) // past the 150 ms background debounce
            assertFalse(autosave.exists(), "a read-only window must not create autosave.cache")
            assertEquals(null, state.autosaveError)
            state.close()
            assertFalse(autosave.exists(), "and close() must not flush one either")
        } finally {
            state.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun readOnlyStateLeavesAnExistingAutosaveByteForByteUntouched() {
        val dir = createTempDirectory("read-only-existing").toFile()
        val owner = newState(dir, writable = true)
        val autosave = File(dir, "autosave.cache")
        try {
            owner.settings = owner.settings.copy(fontSize = owner.settings.fontSize + 3)
            owner.autosaveNow()
            owner.close()
            assertTrue(autosave.exists())
            val before = autosave.readBytes()
            val stamp = autosave.lastModified()

            val readOnly = newState(dir, writable = false, restore = true)
            try {
                // Restore still reads the shared session normally.
                assertEquals(owner.settings.fontSize, readOnly.settings.fontSize)
                readOnly.settings = readOnly.settings.copy(fontSize = readOnly.settings.fontSize + 5)
                readOnly.autosaveNow()
                readOnly.autosaveInBackground()
                Thread.sleep(500)
                readOnly.close()
            } finally {
                readOnly.close()
            }
            assertTrue(before.contentEquals(autosave.readBytes()), "autosave.cache must not change")
            assertEquals(stamp, autosave.lastModified())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun readOnlyStateRefusesToResetTheSharedAppData() {
        val dir = createTempDirectory("read-only-reset").toFile()
        val kept = File(dir, "autosave.cache").apply { writeText("owned by the other window") }
        val state = newState(dir, writable = false)
        try {
            assertFalse(state.deleteAllAppData())
            assertTrue(kept.isFile)
            assertTrue(state.resetAppDataError.orEmpty().contains("Another Indagium window"))
        } finally {
            state.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun writableStateStillWritesSoTheGateIsTheOnlyDifference() {
        val dir = createTempDirectory("writable-control").toFile()
        val state = newState(dir, writable = true)
        try {
            state.autosaveNow()
            assertTrue(File(dir, "autosave.cache").exists())
        } finally {
            state.close()
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun bannerShowsOnlyForAReadOnlyWindow() {
        val dir = createTempDirectory("read-only-banner").toFile()
        val readOnly = newState(dir, writable = false)
        val writable = newState(File(dir, "w").apply { mkdirs() }, writable = true)
        try {
            runDesktopComposeUiTest {
                setContent { SessionReadOnlyBanner(readOnly) }
                onNodeWithTag(SESSION_READ_ONLY_BANNER_TAG).assertExists()
            }
            runDesktopComposeUiTest {
                setContent { SessionReadOnlyBanner(writable) }
                onNodeWithTag(SESSION_READ_ONLY_BANNER_TAG).assertDoesNotExist()
            }
            assertTrue("Close this window and use the other one." in SESSION_READ_ONLY_BANNER_TEXT)
        } finally {
            readOnly.close()
            writable.close()
            dir.deleteRecursively()
        }
    }
}
