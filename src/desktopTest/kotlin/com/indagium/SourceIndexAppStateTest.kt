package com.indagium

import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.SourceLogConfiguration
import com.indagium.model.SourceWrapperRule
import com.indagium.source.SourceIndexStore
import com.indagium.ui.AppState
import com.indagium.ui.EDITOR_CATALOG
import com.indagium.ui.EditorPreset
import com.indagium.ui.detectedTemplate
import com.indagium.ui.editorCommandArguments
import com.indagium.ui.linuxDesktopEditorTemplates
import com.indagium.ui.mkTab
import com.indagium.ui.resolveExecutable
import com.indagium.ui.resolveInstalledEditors
import com.indagium.ui.splitEditorCommand
import com.indagium.ui.windowsEditorTemplates
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Task 2: AppState's persistence/wiring around the headless resolver engine (source/*). Every
// AppState here is given its own temp autosaveFile/sourceIndexFile so these tests never touch the
// real ~/.openlog2-equivalent location (see the constructor's own doc comments on those seams).
class SourceIndexAppStateTest {
    @Test
    fun canonicalRegisteredRootMatchesSymlinkSpellingDuringReindexAndStatus() {
        val dir = createTempDirectory("openlog-src-canonical-root").toFile()
        val real = File(dir, "real-src").apply { mkdirs() }
        File(real, "Feature.kt").writeText("fun run() { Log.d(\"Tag\", \"Message\") }")
        val link = File(dir, "linked-src")
        runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), real.toPath()) }
            .getOrElse { return }
        val state = newState(dir)
        state.updateSettings { it.copy(sourceFolders = listOf(link.absolutePath)) }

        state.sourceIndexManager.reindexSources(link.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(real.absolutePath).siteCount == 1 }

        assertEquals(1, state.sourceIndexManager.sourceIndexStatusForFolder(link.absolutePath).siteCount)
        assertEquals(real.canonicalPath, state.sourceIndexManager.sourceIndex?.roots?.single())
    }

    @Test
    fun settingsRoundTripPreservesLoggingConfigurationsAndAssignments() {
        val dir = createTempDirectory("openlog-src-logging-settings").toFile()
        val cacheFile = File(dir, "state.cache")
        val folder = File(dir, "feature").apply { mkdirs() }.absolutePath
        val configuration = SourceLogConfiguration(
            id = "feature-logging",
            name = "Feature logger",
            wrapperRules = listOf(SourceWrapperRule("demo.Telemetry", "debug", 0, 1, 2)),
        )
        val state = AppState(autosaveFile = cacheFile, sourceIndexFile = File(dir, "source-index"))
        state.updateSettings {
            it.copy(
                sourceFolders = listOf(folder),
                sourceLogConfigurations = listOf(configuration),
                sourceFolderConfigurationIds = mapOf(folder to listOf(configuration.id)),
                sourceAutoDiscoveryEnabled = false,
            )
        }
        state.autosaveNow()

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals(listOf(configuration), restored.settings.sourceLogConfigurations)
        assertEquals(mapOf(folder to listOf(configuration.id)), restored.settings.sourceFolderConfigurationIds)
        assertEquals(false, restored.settings.sourceAutoDiscoveryEnabled)
    }

    @Test
    fun configurationChangeMarksFolderForReindex() {
        val dir = createTempDirectory("openlog-src-logging-reindex").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Feature.kt").writeText(
            """
            package demo
            class Feature {
                fun run() { Log.d("Tag", "Message") }
            }
            """.trimIndent(),
        )
        val state = newState(dir)
        state.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).siteCount == 1 }

        val configuration = SourceLogConfiguration("config", "Configured")
        state.updateSettings {
            it.copy(
                sourceLogConfigurations = listOf(configuration),
                sourceFolderConfigurationIds = mapOf(srcDir.absolutePath to listOf(configuration.id)),
            )
        }

        val status = state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath)
        assertTrue(status.configurationChanged)
        assertEquals(0, status.siteCount)
        // Direct Log/Timber sites do not depend on custom-wrapper configuration, so a wrapper
        // configuration edit must not regress normal source navigation.
        assertEquals(1, state.sourceIndexManager.resolveLogSource("Tag", "Message").size)
    }

    @Test
    fun configurationChangeHidesStaleWrapperSitesButKeepsDirectSites() {
        val dir = createTempDirectory("openlog-src-wrapper-config-validity").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Feature.kt").writeText(
            """
            package demo

            object Telemetry {
                fun debug(tag: String, message: String) { Log.d(tag, message) }
            }

            class Feature {
                fun run() {
                    Log.d("Direct", "direct message")
                    Telemetry.debug("Wrapper", "wrapper message")
                }
            }
            """.trimIndent(),
        )
        val initial = SourceLogConfiguration(
            id = "config",
            name = "Configured",
            wrapperRules = listOf(SourceWrapperRule("Telemetry", "debug", 0, 1)),
        )
        val state = newState(dir)
        state.updateSettings {
            it.copy(
                sourceFolders = listOf(srcDir.absolutePath),
                sourceLogConfigurations = listOf(initial),
                sourceFolderConfigurationIds = mapOf(srcDir.absolutePath to listOf(initial.id)),
            )
        }
        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).siteCount == 2 }

        assertEquals(1, state.sourceIndexManager.resolveLogSource("Direct", "direct message").size)
        assertEquals(1, state.sourceIndexManager.resolveLogSource("Wrapper", "wrapper message").size)

        state.updateSettings {
            it.copy(sourceLogConfigurations = listOf(initial.copy(wrapperRules = emptyList())))
        }

        assertEquals(1, state.sourceIndexManager.resolveLogSource("Direct", "direct message").size)
        assertEquals(emptyList(), state.sourceIndexManager.resolveLogSource("Wrapper", "wrapper message"))
    }

    @Test
    fun globalAutoDiscoveryIsEnabledByDefaultWithoutAConfiguration() {
        val dir = createTempDirectory("openlog-src-global-discovery").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Feature.kt").writeText(
            """
            package demo

            interface FixtureLogger {
                fun debug(tag: String, message: String)
            }

            object Telemetry : FixtureLogger {
                override fun debug(tag: String, message: String) { Log.d(tag, message) }
            }

            class Feature(private val logger: FixtureLogger) {
                fun run() { logger.debug("Fixture", "Feature failed") }
            }
            """.trimIndent(),
        )
        val state = newState(dir)
        state.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }

        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).siteCount == 1 }
        assertEquals(1, state.sourceIndexManager.resolveLogSource("Fixture", "Feature failed").size)

        state.updateSettings { it.copy(sourceAutoDiscoveryEnabled = false) }

        assertTrue(state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).configurationChanged)
        assertEquals(emptyList(), state.sourceIndexManager.resolveLogSource("Fixture", "Feature failed"))
    }

    @Test
    fun nestedSourceFolderUsesItsOwnConfigurationForSourceResolution() {
        val dir = createTempDirectory("openlog-src-nested-roots").toFile()
        val projectRoot = File(dir, "project").apply { mkdirs() }
        val moduleRoot = File(projectRoot, "module").apply { mkdirs() }
        File(projectRoot, "Outer.kt").writeText(
            """
            class Outer {
                fun run() { Log.d("Outer", "outer message") }
            }
            """.trimIndent(),
        )
        File(moduleRoot, "Module.kt").writeText(
            """
            class Module {
                fun run() { Log.d("Module", "module message") }
            }
            """.trimIndent(),
        )
        val configuration = SourceLogConfiguration("module-config", "Module logging")
        val state = newState(dir)
        state.updateSettings {
            it.copy(
                sourceFolders = listOf(projectRoot.absolutePath, moduleRoot.absolutePath),
                sourceLogConfigurations = listOf(configuration),
                sourceFolderConfigurationIds = mapOf(moduleRoot.absolutePath to listOf(configuration.id)),
            )
        }
        state.sourceIndexManager.reindexSources(projectRoot.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(projectRoot.absolutePath).builtAt != 0L }
        state.sourceIndexManager.reindexSources(moduleRoot.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(moduleRoot.absolutePath).siteCount == 1 }

        assertEquals(1, state.sourceIndexManager.resolveLogSource("Module", "module message").size)
    }

    @Test
    fun removingAnIndexedFolderPrunesItsSitesBeforeAnotherCopyIsIndexed() {
        val dir = createTempDirectory("openlog-src-remove-index").toFile()
        val first = File(dir, "first").apply { mkdirs() }
        val second = File(dir, "second").apply { mkdirs() }

        fun writeFixture(folder: File) {
            File(folder, "Feature.kt").writeText(
                """
                class Feature {
                    fun run() { Log.d("Duplicate", "same message") }
                }
                """.trimIndent(),
            )
        }
        writeFixture(first)
        writeFixture(second)
        val indexFile = File(dir, "source-index")
        val state = newState(dir, indexFile)
        state.updateSettings { it.copy(sourceFolders = listOf(first.absolutePath)) }
        state.sourceIndexManager.reindexSources(first.absolutePath)
        waitUntil {
            state.sourceIndexManager.resolveLogSource("Duplicate", "same message").singleOrNull()?.site?.filePath?.startsWith(first.canonicalPath) == true
        }

        state.sourceIndexManager.removeSourceFolder(first.absolutePath)
        state.updateSettings { it.copy(sourceFolders = listOf(second.absolutePath)) }
        state.sourceIndexManager.reindexSources(second.absolutePath)
        waitUntil {
            state.sourceIndexManager.resolveLogSource("Duplicate", "same message").singleOrNull()?.site?.filePath?.startsWith(second.canonicalPath) == true
        }

        assertEquals(
            listOf(second.canonicalPath),
            state.sourceIndexManager.resolveLogSource("Duplicate", "same message").map { File(it.site.filePath).parentFile.canonicalPath },
        )
        val persisted = SourceIndexStore.load(indexFile)!!
        assertTrue(persisted.sites.all { it.filePath.startsWith(second.canonicalPath) })
        assertTrue(persisted.fileMeta.keys.all { it.startsWith(second.canonicalPath) })
        assertEquals(listOf(second.canonicalPath), persisted.roots)
    }

    private fun newState(dir: File, sourceIndexFile: File = File(dir, "source-index")) =
        AppState(autosaveFile = File(dir, "state.cache"), sourceIndexFile = sourceIndexFile)

    // The stuck-loading dialog's "Cancel loading" used to only cancel file loads. A source reindex
    // holds the same loading overlay but is not an activeLoad, so cancelling hid the overlay while
    // the scan kept running — the folder stayed in indexingFolders with its Reindex button disabled
    // until the scan finished on its own, which on a network-mounted root is exactly the case the
    // dialog exists for.
    @Test
    fun cancelAllLoadsAlsoCancelsAnInFlightSourceReindex() {
        val dir = createTempDirectory("openlog-src-cancel-all-loads").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        repeat(60) { i ->
            File(srcDir, "File$i.kt").writeText("class File$i { fun run() { Log.d(\"T$i\", \"m\") } }")
        }
        val state = newState(dir)
        state.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        val rootAbs = File(srcDir.absolutePath).canonicalFile.absolutePath

        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        state.cancelAllLoads()

        assertTrue(rootAbs in state.sourceIndexManager.cancelledIndexingFolders || rootAbs !in state.sourceIndexManager.indexingFolders)
        // The scan must actually unwind and release the folder, not merely be flagged. The two sets
        // are cleared in consecutive writes (SourceIndexManager.reindexSources' finally), so wait for both —
        // asserting the second right after the first is observed raced on slow runners.
        waitUntil { rootAbs !in state.sourceIndexManager.indexingFolders && state.sourceIndexManager.cancelledIndexingFolders.isEmpty() }
    }

    @Test
    fun settingsRoundTripPreservesSourceFolders() {
        val dir = createTempDirectory("openlog-src-settings").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(autosaveFile = cacheFile, sourceIndexFile = File(dir, "source-index"))
        state.updateSettings { it.copy(sourceFolders = listOf("/a", "/b")) }
        state.autosaveNow()

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals(listOf("/a", "/b"), restored.settings.sourceFolders)
    }

    @Test
    fun settingsRoundTripPreservesSourceFolderInfo() {
        val dir = createTempDirectory("openlog-src-folder-info").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(autosaveFile = cacheFile, sourceIndexFile = File(dir, "source-index"))
        state.updateSettings {
            it.copy(
                sourceFolders = listOf("/a", "/b"),
                sourceFolderInfo = mapOf(
                    "/a" to com.indagium.model.SourceFolderInfo("Main app", "/a/README.md"),
                    "/b" to com.indagium.model.SourceFolderInfo("Shared lib", null),
                ),
            )
        }
        state.autosaveNow()

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals(
            mapOf(
                "/a" to com.indagium.model.SourceFolderInfo("Main app", "/a/README.md"),
                "/b" to com.indagium.model.SourceFolderInfo("Shared lib", null),
            ),
            restored.settings.sourceFolderInfo,
        )
    }

    // (ARCH-2/Batch 5) The write path now emits "settings" as keyed JSON (see AppState.kt's
    // settingsJson()), so this can no longer derive a legacy blob by truncating a live
    // autosaveNow() write — that write isn't pipe-delimited anymore. Hand-builds a v1 POSITIONAL
    // settings token instead, stopping right after sourceFolderInfo (28 fields, indices 0-27) and
    // omitting every field appended later (sourceLogConfigurations onward) — the same shape a real
    // pre-those-fields cache would have had. Still exercises exactly what the name says:
    // settingsFromToken()'s tolerant p.getOrNull(mcpIndex + 12) parsing everything before the cut
    // and defaulting sourceFolderInfo to emptyMap() when it's off the end of the token.
    @Test
    fun oldAutosaveTokenWithoutSourceFolderInfoFieldRestoresToEmptyMap() {
        val dir = createTempDirectory("openlog-src-folder-info-legacy").toFile()
        val cacheFile = File(dir, "state.cache")

        fun b64(v: String): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(v.toByteArray(Charsets.UTF_8))

        fun legacyField(v: String): String = if (v.isEmpty()) "~" else b64(v)
        // Mirrors the retired settingsToken()'s sourceFolders encoding: each path b64'd, joined by
        // comma, then that whole blob b64'd again — one layer below the fieldToken() wrap every
        // pipe field gets, which pathTokenList() expects to peel off on the way back in.
        val sourceFoldersBlob = b64(listOf("/a").joinToString(",") { b64(it) })

        val legacyRawToken = listOf(
            "LIGHT", "12", "true", "", "5", "5", "8", "true", "true", "JIRA_JAVA", "false", "From",
            "5", "480", "true", "false", "8991", "false", "java", "j*ava", "false", "KEYWORD_REGEX", "false",
            sourceFoldersBlob, "", "", "200", "",
        ).joinToString("|") { legacyField(it) }
        val legacyEncoded = b64(legacyRawToken)
        cacheFile.writeText("openLog2-cache-v1\nsettings\t$legacyEncoded\n")

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals(listOf("/a"), restored.settings.sourceFolders)
        assertEquals(emptyMap(), restored.settings.sourceFolderInfo)
        assertEquals(200, restored.settings.aiMaxToolRounds)
    }

    @Test
    fun removeSourceFolderStripsItsInfoMapEntry() {
        val dir = createTempDirectory("openlog-src-folder-info-remove").toFile()
        val state = newState(dir)
        state.updateSettings {
            it.copy(
                sourceFolders = listOf("/a"),
                sourceFolderInfo = mapOf("/a" to com.indagium.model.SourceFolderInfo("Main app", null)),
            )
        }

        state.sourceIndexManager.removeSourceFolder("/a")

        assertEquals(emptyList(), state.settings.sourceFolders)
        assertEquals(emptyMap(), state.settings.sourceFolderInfo)
    }

    @Test
    fun settingsRoundTripPreservesEditorCommand() {
        val dir = createTempDirectory("openlog-src-editor-cmd").toFile()
        val cacheFile = File(dir, "state.cache")
        val state = AppState(autosaveFile = cacheFile, sourceIndexFile = File(dir, "source-index"))
        state.updateSettings { it.copy(editorCommand = "idea --line {line} {file}") }
        state.autosaveNow()

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals("idea --line {line} {file}", restored.settings.editorCommand)
    }

    @Test
    fun oldAutosaveTokenWithoutEditorCommandFieldRestoresToBlank() {
        val dir = createTempDirectory("openlog-src-editor-cmd-legacy").toFile()
        val cacheFile = File(dir, "state.cache")
        // Hand-encoded settings token in the pre-editorCommand shape (24 pipe fields, sourceFolders
        // present but no trailing editorCommand field) — exercises settingsFromToken's tolerant
        // index math the same way a real cache file written by an older build would.
        val legacyFields = listOf(
            "LIGHT", "12", "true", "", "5", "5", "8", "true", "true", "JIRA_JAVA", "false", "From",
            "5", "480", "true", "false", "8991", "false", "java", "j*ava", "false", "KEYWORD_REGEX", "false",
            listOf("/a", "/b").joinToString(",") { it.legacyB64() }.legacyB64(),
        )
        val legacyToken = legacyFields.joinToString("|") { it.legacyFieldToken() }
        cacheFile.writeText("openLog2-cache-v1\nsettings\t${legacyToken.legacyB64()}\n")

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals(listOf("/a", "/b"), restored.settings.sourceFolders)
        assertEquals("", restored.settings.editorCommand)
    }

    @Test
    fun oldAutosaveTokenWithoutSourceFoldersFieldRestoresToEmptyList() {
        val dir = createTempDirectory("openlog-src-settings-legacy").toFile()
        val cacheFile = File(dir, "state.cache")
        // Hand-encoded settings token in the pre-Task-2 shape (23 pipe fields, no trailing
        // sourceFolders field) — exercises settingsFromToken's tolerant index math the same way a
        // real cache file written by an older build of the app would.
        val legacyFields = listOf(
            "LIGHT", "12", "true", "", "5", "5", "8", "true", "true", "JIRA_JAVA", "false", "From",
            "5", "480", "true", "false", "8991", "false", "java", "j*ava", "false", "KEYWORD_REGEX", "false",
        )
        val legacyToken = legacyFields.joinToString("|") { it.legacyFieldToken() }
        cacheFile.writeText("openLog2-cache-v1\nsettings\t${legacyToken.legacyB64()}\n")

        val restored = AppState(autosaveFile = cacheFile, restoreOnCreate = true, sourceIndexFile = File(dir, "source-index"))

        assertEquals(emptyList(), restored.settings.sourceFolders)
        // Sanity check the hand-rolled legacy token was decoded faithfully, not just defaulted
        // wholesale because parsing bailed out early.
        assertEquals(8991, restored.settings.mcpControlPort)
    }

    @Test
    fun resolveForLineMapsTabEntryTagAndMessageToSourceMatch() {
        val dir = createTempDirectory("openlog-src-resolve").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Foo.kt").writeText(
            """
            package demo

            class Foo {
                fun bar() {
                    Log.d("TagX", "Hello world")
                }
            }
            """.trimIndent(),
        )

        val state = newState(dir)
        state.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndex != null }

        val tab = mkTab("log", "test.log", listOf(LogEntry(1, "10:00:00.000", LogLevel.D, "TagX", "Hello world")))
        state.tabs = listOf(tab)

        val matches = state.sourceIndexManager.resolveForLine("log", 1)

        assertEquals(1, matches.size)
        assertEquals("bar", matches.single().site.methodName)
        assertEquals(false, matches.single().stale)
    }

    @Test
    fun resolveForLineIsEmptyForMissingTabOrLine() {
        val dir = createTempDirectory("openlog-src-resolve-missing").toFile()
        val state = newState(dir)

        assertEquals(emptyList(), state.sourceIndexManager.resolveForLine("no-such-tab", 1))
    }

    @Test
    fun readMethodSourceReturnsExactMethodLines() {
        val dir = createTempDirectory("openlog-src-read-method").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Foo.kt").writeText(
            """
            package demo

            class Foo {
                fun bar() {
                    Log.d("TagX", "Hello world")
                }
            }
            """.trimIndent(),
        )

        val state = newState(dir)
        state.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndex != null }

        val site = state.sourceIndexManager.sourceIndex!!.sites.single()
        val source = state.sourceIndexManager.readMethodSource(site)

        assertEquals("    fun bar() {\n        Log.d(\"TagX\", \"Hello world\")\n    }", source)
    }

    @Test
    fun readMethodSourceReturnsNullForUnreadableFile() {
        val dir = createTempDirectory("openlog-src-read-method-missing").toFile()
        val state = newState(dir)
        val site = com.indagium.source.LogCallSite(
            filePath = File(dir, "does-not-exist.kt").absolutePath,
            tag = "TagX",
            methodName = "bar",
            methodStartLine = 1,
            methodEndLine = 2,
            callLine = 1,
            matcher = "^\\QHello\\E$",
            literalLen = 5,
        )

        assertNull(state.sourceIndexManager.readMethodSource(site))
    }

    @Test
    fun reindexPersistsIndexSoANewAppStateRestoresItOnStartup() {
        val dir = createTempDirectory("openlog-src-persist").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        File(srcDir, "Foo.kt").writeText(
            """
            package demo

            class Foo {
                fun bar() {
                    Log.d("TagX", "Hello world")
                }
            }
            """.trimIndent(),
        )
        val indexFile = File(dir, "source-index")

        val first = newState(dir, indexFile)
        first.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        first.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { first.sourceIndexManager.sourceIndex != null }

        assertTrue(indexFile.exists())
        assertEquals(first.sourceIndexManager.sourceIndex, SourceIndexStore.load(indexFile))

        val second = newState(dir, indexFile)
        waitUntil { second.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).siteCount == 1 }

        assertEquals(1, second.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).siteCount)
        assertEquals(0, second.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).changedFileCount)
    }

    @Test
    fun modifyingAnIndexedFileMarksItStaleAndCountsAsChanged() {
        val dir = createTempDirectory("openlog-src-stale").toFile()
        val srcDir = File(dir, "src").apply { mkdirs() }
        val srcFile = File(srcDir, "Foo.kt").apply {
            writeText(
                """
                package demo

                class Foo {
                    fun bar() {
                        Log.d("TagX", "Hello world")
                    }
                }
                """.trimIndent(),
            )
        }
        val indexFile = File(dir, "source-index")

        val state = newState(dir, indexFile)
        state.updateSettings { it.copy(sourceFolders = listOf(srcDir.absolutePath)) }
        state.sourceIndexManager.reindexSources(srcDir.absolutePath)
        waitUntil { state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).siteCount == 1 }
        assertEquals(0, state.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).changedFileCount)

        // resolveLogSource checks the file's current on-disk state against the recorded FileMeta on
        // every call (not just at index-build time), so this already reflects the edit below without
        // needing a reindex.
        Thread.sleep(20)
        srcFile.setLastModified(System.currentTimeMillis() + 60_000)
        srcFile.writeText(
            """
            package demo

            class Foo {
                fun bar() {
                    Log.d("TagX", "Hello world, edited")
                }
            }
            """.trimIndent(),
        )

        val matches = state.sourceIndexManager.resolveLogSource("TagX", "Hello world")
        assertEquals(1, matches.size)
        assertTrue(matches.single().stale)

        // changedFileCount is recomputed against live disk state whenever an index is (re)loaded —
        // a fresh AppState pointed at the same persisted index file should now see the edit too.
        val reopened = newState(dir, indexFile)
        waitUntil { reopened.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).changedFileCount > 0 }
        assertTrue(reopened.sourceIndexManager.sourceIndexStatusForFolder(srcDir.absolutePath).changedFileCount > 0)
    }

    @Test
    fun resolveExecutableFindsExecutableFileByNameInSearchDirs() {
        val dir = createTempDirectory("openlog-resolve-exec-found").toFile()
        val exe = File(dir, "myeditor").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }

        assertEquals(exe, resolveExecutable("myeditor", listOf(dir)))
    }

    @Test
    fun resolveExecutableReturnsNullForNonExecutableFile() {
        val dir = createTempDirectory("openlog-resolve-exec-non-exec").toFile()
        File(dir, "myeditor").apply {
            writeText("#!/bin/sh\n")
            setExecutable(false)
        }

        assertNull(resolveExecutable("myeditor", listOf(dir)))
    }

    @Test
    fun resolveExecutableReturnsNullForMissingName() {
        val dir = createTempDirectory("openlog-resolve-exec-missing").toFile()

        assertNull(resolveExecutable("no-such-editor", listOf(dir)))
    }

    @Test
    fun resolveExecutableReturnsExecutableForAbsolutePath() {
        val dir = createTempDirectory("openlog-resolve-exec-abs").toFile()
        val exe = File(dir, "myeditor").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }

        assertEquals(exe, resolveExecutable(exe.absolutePath, emptyList()))
    }

    @Test
    fun resolveExecutableReturnsNullForMissingAbsolutePath() {
        val dir = createTempDirectory("openlog-resolve-exec-abs-missing").toFile()
        val missing = File(dir, "does-not-exist")

        assertNull(resolveExecutable(missing.absolutePath, emptyList()))
    }

    @Test
    fun resolveExecutableReturnsNullForDirectoryPath() {
        // A directory is traversable (canExecute() == true) but is not itself launchable — the
        // isFile guard must reject it, otherwise splitEditorCommand's greedy prefix search would
        // wrongly accept a directory prefix of a space-containing executable path.
        val dir = createTempDirectory("openlog-resolve-exec-dir").toFile()
        val subDir = File(dir, "Application Support").apply { mkdirs() }

        assertNull(resolveExecutable(subDir.absolutePath, emptyList()))
    }

    @Test
    fun splitEditorCommandResolvesExecutablePathContainingASpace() {
        val dir = createTempDirectory("openlog-split-editor-space").toFile()
        val binDir = File(dir, "App Support/bin").apply { mkdirs() }
        val exe = File(binDir, "idea").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val template = "${exe.absolutePath} --line {line} {file}"

        val result = splitEditorCommand(template, emptyList())

        assertEquals(exe, result?.first)
        assertEquals(listOf("--line", "{line}", "{file}"), result?.second)
    }

    @Test
    fun toolboxStyleEditorCommandPassesTheExactCallLineAndFileAsSeparateArguments() {
        val dir = createTempDirectory("openlog-editor-args").toFile()
        val binDir = File(dir, "Application Support/JetBrains/Toolbox/scripts").apply { mkdirs() }
        val exe = File(binDir, "idea").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val source = File(dir, "Source File.kt").apply { writeText("class SourceFile\n") }

        val args = editorCommandArguments(
            "${exe.absolutePath} --line {line} {file}",
            source,
            line = 37,
            dirs = emptyList(),
        )

        assertEquals(listOf(exe.absolutePath, "--line", "37", source.absolutePath), args)
    }

    @Test
    fun invalidConfiguredEditorCommandDoesNotFallBackToOpeningWithoutALine() {
        val dir = createTempDirectory("openlog-editor-failure").toFile()
        val state = newState(dir)
        state.updateSettings {
            it.copy(editorChoice = "custom", editorCommand = "not-an-editor --line {line} {file}")
        }

        state.openInEditor(File(dir, "Source.kt").absolutePath, 37)
        waitUntil { state.openError != null }

        assertEquals("Could not open code location", state.openError?.title)
    }

    @Test
    fun splitEditorCommandResolvesBareCommandFoundInSearchDirs() {
        val dir = createTempDirectory("openlog-split-editor-bare").toFile()
        val exe = File(dir, "idea").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val template = "idea --line {line} {file}"

        val result = splitEditorCommand(template, listOf(dir))

        assertEquals(exe, result?.first)
        assertEquals(listOf("--line", "{line}", "{file}"), result?.second)
    }

    @Test
    fun splitEditorCommandReturnsNullWhenNothingResolves() {
        val dir = createTempDirectory("openlog-split-editor-missing").toFile()

        assertNull(splitEditorCommand("no-such-editor --line {line} {file}", listOf(dir)))
    }

    @Test
    fun detectedTemplateReturnsFirstCandidateThatResolves() {
        val dir = createTempDirectory("openlog-detected-template").toFile()
        // Only the second candidate's executable actually exists in `dir`.
        File(dir, "real-editor").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        val preset = EditorPreset(
            id = "fake",
            displayName = "Fake Editor",
            candidates = listOf(
                "missing-editor --line {line} {file}",
                "real-editor --line {line} {file}",
            ),
        )

        assertEquals("real-editor --line {line} {file}", detectedTemplate(preset, listOf(dir)))
    }

    @Test
    fun detectedTemplateReturnsNullWhenNoCandidateResolves() {
        val dir = createTempDirectory("openlog-detected-template-missing").toFile()
        val preset = EditorPreset(
            id = "fake",
            displayName = "Fake Editor",
            candidates = listOf("missing-editor --line {line} {file}"),
        )

        assertNull(detectedTemplate(preset, listOf(dir)))
    }

    @Test
    fun detectInstalledEditorsFiltersCatalogToOnlyResolvedPresets() {
        val dir = createTempDirectory("openlog-detect-installed").toFile()
        File(dir, "found-editor").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        val installed = EditorPreset("found", "Found Editor", listOf("found-editor {file}:{line}"))
        val missing = EditorPreset("missing", "Missing Editor", listOf("missing-editor {file}:{line}"))

        val result = detectInstalledEditorsForTest(listOf(installed, missing), listOf(dir))

        assertEquals(listOf(installed to "found-editor {file}:{line}"), result)
    }

    @Test
    fun linuxDesktopEntryFindsJetbrainsExecutableOutsideThePath() {
        val dir = createTempDirectory("openlog-linux-desktop-entry").toFile()
        val appDir = File(dir, "applications").apply { mkdirs() }
        val app = File(dir, "idea/bin/idea.sh").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        File(appDir, "jetbrains-idea.desktop").writeText(
            """
            [Desktop Entry]
            Name=IntelliJ IDEA
            Exec=${app.absolutePath} %f
            """.trimIndent(),
        )

        val templates = linuxDesktopEditorTemplates(listOf(appDir), emptyList())

        assertEquals(
            listOf("${app.absolutePath} --line {line} {file}"),
            templates["intellij"],
        )
    }

    @Test
    fun linuxDesktopEntryIsUsedForTheSameResolvedChoiceThatOpenLaunches() {
        val dir = createTempDirectory("openlog-linux-desktop-open").toFile()
        val appDir = File(dir, "applications").apply { mkdirs() }
        val app = File(dir, "android-studio/bin/studio.sh").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\n")
            setExecutable(true)
        }
        val source = File(dir, "Source.kt").apply { writeText("class Source\n") }
        File(appDir, "android-studio.desktop").writeText(
            """
            [Desktop Entry]
            Name=Android Studio
            Exec=${app.absolutePath} %f
            """.trimIndent(),
        )

        val desktopTemplates = linuxDesktopEditorTemplates(listOf(appDir), emptyList())
        // A deliberately empty catalog candidate list keeps this test independent of any Android
        // Studio installation on the machine running it; the resolved command must come from the
        // desktop entry alone.
        val studio = EditorPreset("studio", "Android Studio", emptyList())
        val resolved = resolveInstalledEditors(listOf(studio), emptyList(), desktopTemplates)
        val template = resolved.single { (preset, _) -> preset.id == "studio" }.second

        assertEquals("${app.absolutePath} --line {line} {file}", template)
        assertEquals(
            listOf(app.absolutePath, "--line", "42", source.absolutePath),
            editorCommandArguments(template, source, line = 42, dirs = emptyList()),
        )
    }

    @Test
    fun windowsStandardInstallDiscoveryFindsEveryCatalogEditorAndKeepsVsCodeFirst() {
        val dir = createTempDirectory("openlog-windows-standard-editors").toFile()
        val localAppData = File(dir, "LocalAppData").apply { mkdirs() }
        val programFiles = File(dir, "Program Files").apply { mkdirs() }

        fun executable(root: File, relativePath: String): File = File(root, relativePath).apply {
            parentFile.mkdirs()
            writeText("windows executable fixture")
            setExecutable(true)
        }

        val vscode = executable(localAppData, "Programs/Microsoft VS Code/Code.exe")
        val idea = executable(programFiles, "JetBrains/IntelliJ IDEA/bin/idea64.exe")
        val studio = executable(programFiles, "Android/Android Studio/bin/studio64.exe")
        val cursor = executable(localAppData, "Programs/cursor/Cursor.exe")
        val sublime = executable(programFiles, "Sublime Text/sublime_text.exe")
        val zed = executable(localAppData, "Programs/Zed/Zed.exe")
        val source = File(dir, "Source File.kt").apply { writeText("class Source\n") }

        val templates = windowsEditorTemplates(localAppData, listOf(programFiles))
        val catalogWithoutHostCommands = EDITOR_CATALOG.map { it.copy(candidates = emptyList()) }
        val resolved = resolveInstalledEditors(catalogWithoutHostCommands, emptyList(), templates)

        assertEquals(EDITOR_CATALOG.map(EditorPreset::id), resolved.map { it.first.id })
        // Automatic selection consumes this catalog order, so VS Code must remain its first choice.
        assertEquals("vscode", resolved.first().first.id)
        val commands = resolved.associate { (preset, template) ->
            preset.id to editorCommandArguments(template, source, line = 23, dirs = emptyList())
        }
        assertEquals(listOf(vscode.absolutePath, "-g", "${source.absolutePath}:23"), commands["vscode"])
        assertEquals(listOf(idea.absolutePath, "--line", "23", source.absolutePath), commands["intellij"])
        assertEquals(listOf(studio.absolutePath, "--line", "23", source.absolutePath), commands["studio"])
        assertEquals(listOf(cursor.absolutePath, "-g", "${source.absolutePath}:23"), commands["cursor"])
        assertEquals(listOf(sublime.absolutePath, "${source.absolutePath}:23"), commands["sublime"])
        assertEquals(listOf(zed.absolutePath, "${source.absolutePath}:23"), commands["zed"])
    }

    @Test
    fun windowsToolboxDiscoveryFindsVersionedIdeaAndAndroidStudioLaunchers() {
        val dir = createTempDirectory("openlog-windows-toolbox-editors").toFile()
        val toolboxApps = File(dir, "LocalAppData/JetBrains/Toolbox/apps").apply { mkdirs() }

        fun executable(relativePath: String): File = File(toolboxApps, relativePath).apply {
            parentFile.mkdirs()
            writeText("windows executable fixture")
            setExecutable(true)
        }
        val idea = executable("IDEA-U/ch-0/251.1/bin/idea64.exe")
        val studio = executable("AndroidStudio/ch-0/251.1/bin/studio64.exe")
        val source = File(dir, "Source.kt").apply { writeText("class Source\n") }

        val templates = windowsEditorTemplates(localAppData = null, programFiles = emptyList(), toolboxAppsDir = toolboxApps)
        val catalog = listOf(
            EditorPreset("intellij", "IntelliJ IDEA", emptyList()),
            EditorPreset("studio", "Android Studio", emptyList()),
        )
        val resolved = resolveInstalledEditors(catalog, emptyList(), templates).associate { it.first.id to it.second }

        assertEquals(
            listOf(idea.absolutePath, "--line", "41", source.absolutePath),
            editorCommandArguments(resolved.getValue("intellij"), source, line = 41, dirs = emptyList()),
        )
        assertEquals(
            listOf(studio.absolutePath, "--line", "41", source.absolutePath),
            editorCommandArguments(resolved.getValue("studio"), source, line = 41, dirs = emptyList()),
        )
    }

    // detectInstalledEditors() itself always scans the real EDITOR_CATALOG, which would make this
    // test depend on whichever editors happen to be installed on the machine running it. This
    // mirrors its filtering logic exactly (mapNotNull over detectedTemplate) against a controlled
    // catalog instead, so the test is deterministic regardless of the host machine's installed apps.
    private fun detectInstalledEditorsForTest(
        catalog: List<EditorPreset>,
        dirs: List<File>,
    ): List<Pair<EditorPreset, String>> =
        catalog.mapNotNull { preset -> detectedTemplate(preset, dirs)?.let { preset to it } }
}

private fun String.legacyB64(): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(toByteArray(Charsets.UTF_8))

private fun String.legacyFieldToken(): String = if (isEmpty()) "~" else legacyB64()
