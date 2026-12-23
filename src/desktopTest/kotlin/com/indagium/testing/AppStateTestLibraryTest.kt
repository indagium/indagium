package com.indagium.testing

import com.indagium.edition.Edition
import com.indagium.edition.EditionService
import com.indagium.testing.store.StoreResult
import com.indagium.ui.AppState
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppStateTestLibraryTest {
    private fun appState(dir: File, edition: EditionService = EditionService()) = AppState(
        autosaveFile = File(dir, "state.cache"),
        autoExportNotes = false,
        notesDir = File(dir, "notes"),
        archiveCacheDir = File(dir, "archive"),
        customCommandsDir = File(dir, "commands"),
        controlTokenFile = File(dir, "token"),
        sourceIndexFile = File(dir, "source-index"),
        testingDir = File(dir, "testing"),
        editionService = edition,
    )

    @Test
    fun delegatesMirrorTheStoreIntoComposeStateAndPersistUnderTheInjectedDirectory() {
        val dir = createTempDirectory("appstate-testing").toFile()
        val app = appState(dir)
        try {
            val suite = (app.testLibraryManager.createTestSuite("Smoke") as StoreResult.Ok).value
            val case = (app.testLibraryManager.createTestCase(suite.id, plainCase("c")) as StoreResult.Ok).value
            app.testLibraryManager.createTestStep(case.id, plainStep())
            val second = (app.testLibraryManager.createTestSuite("Second") as StoreResult.Ok).value
            app.testLibraryManager.moveTestSuite(second.id, 0)

            assertEquals(listOf(second.id, suite.id), app.testLibraryManager.testLibrary.suites.map { it.id })
            assertEquals(1, app.testLibraryManager.testLibrary.suite(suite.id)!!.cases.single().steps.size)
            assertTrue(File(dir, "testing/suites/${suite.id}.json").isFile)
            assertTrue(File(dir, "testing/library.json").isFile)
        } finally {
            app.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aNewAppStateReloadsTheLibraryFromTheSameDirectory() {
        val dir = createTempDirectory("appstate-testing-reload").toFile()
        val first = appState(dir)
        try {
            first.testLibraryManager.createTestSuite("Persisted")
        } finally {
            first.close()
        }
        val second = appState(dir)
        try {
            assertEquals(listOf("Persisted"), second.testLibraryManager.testLibrary.suites.map { it.name })
        } finally {
            second.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun theEditionServiceSuppliesTheLimitsAndCanBeSwitchedForDev() {
        val dir = createTempDirectory("appstate-testing-edition").toFile()
        val app = appState(dir)
        try {
            app.testLibraryManager.createTestSuite("One")
            assertIs<StoreResult.Ok<*>>(app.testLibraryManager.createTestSuite("Two"))

            assertTrue(app.editionService.setForDev(Edition.FREE))

            assertIs<StoreResult.LimitReached>(app.testLibraryManager.createTestSuite("Three"))
            assertEquals(2, app.testLibraryManager.testLibrary.suites.size)
        } finally {
            app.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aBareLibraryStartsEmptyAndWritesNothing() {
        val dir = createTempDirectory("appstate-testing-empty").toFile()
        val app = appState(dir)
        try {
            assertTrue(app.testLibraryManager.testLibrary.suites.isEmpty())
            assertFalse(File(dir, "testing").exists())
        } finally {
            app.close()
            dir.deleteRecursively()
        }
    }
}
