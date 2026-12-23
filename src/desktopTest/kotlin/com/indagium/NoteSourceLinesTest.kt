package com.indagium

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import com.indagium.codec.annotationsFromToken
import com.indagium.codec.annotationsToken
import com.indagium.model.AnnBlock
import com.indagium.model.AnnotationLogBlockStyle
import com.indagium.model.Annotations
import com.indagium.model.AppSettings
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.LogTab
import com.indagium.ui.AnnotationMarkdownEditorDialog
import com.indagium.ui.RenderedMarkdownPreview
import com.indagium.ui.isMacOs
import com.indagium.ui.mkTab
import com.indagium.ui.settingsFromJson
import com.indagium.ui.settingsJson
import com.indagium.ui.tc
import com.indagium.utils.buildAnnotationsHtml
import com.indagium.utils.buildMd
import com.indagium.utils.captureAnnotationLogRef
import com.indagium.utils.logRefSourceLines
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** A note made of rows from several logs names each log once per run of neighbouring notes, unless the user asks for every note. */
class NoteSourceLinesTest {
    @get:Rule
    val rule = createComposeRule()

    private val row = LogEntry(1, "10:00:01.000", LogLevel.I, "App", "something happened")

    private fun ref(id: String, file: String?, sourceLine: Boolean = false): AnnBlock.LogRef {
        val source = mkTab("src-$file", file ?: "own.log", listOf(row))
        val capture = captureAnnotationLogRef(source, listOf(1), emptySet(), source.logData, AppSettings())
        return AnnBlock.LogRef(
            id, listOf(1), "caption $id",
            sourceTabId = file?.let { "src-$it" }, sourceFilename = file, sourceEntries = capture.rows,
            presentation = capture.presentation.let { it.copy(options = it.options.copy(sourceLine = sourceLine)) },
        )
    }

    private fun note(vararg blocks: AnnBlock): LogTab = mkTab("shared", "Shared note", emptyList()).copy(annotations = Annotations(blocks = blocks.toList()))

    private val mixed = note(
        ref("1", "logcat.txt"), ref("2", "logcat.txt"), ref("3", "logcat.txt"),
        ref("4", "logcat_2.txt"), ref("5", "logcat_2.txt"),
        ref("6", "logcat.txt"),
    )

    @Test
    fun aRunOfNotesFromOneLogNamesItOnce() {
        assertEquals(
            mapOf("1" to "logcat.txt", "4" to "logcat_2.txt", "6" to "logcat.txt"),
            logRefSourceLines(mixed.annotations.blocks, emptyList(), grouped = true),
        )
    }

    @Test
    fun withGroupingOffEveryNoteNamesItsLog() {
        assertEquals(setOf("1", "2", "3", "4", "5", "6"), logRefSourceLines(mixed.annotations.blocks, emptyList(), grouped = false).keys)
    }

    @Test
    fun textBetweenNotesKeepsTheRunButTheNotesOwnRowsEndIt() {
        val blocks = note(
            ref("1", "logcat.txt"), AnnBlock.Note("n", "my comment"), ref("2", "logcat.txt"),
            ref("own", null), ref("3", "logcat.txt"),
        ).annotations.blocks
        assertEquals(mapOf("1" to "logcat.txt", "3" to "logcat.txt"), logRefSourceLines(blocks, emptyList(), grouped = true))
    }

    @Test
    fun aNoteThatAsksForItsSourceLineAlwaysHasOne() {
        val blocks = note(ref("1", "logcat.txt"), ref("2", "logcat.txt", sourceLine = true), ref("3", "logcat.txt")).annotations.blocks
        assertEquals(setOf("1", "2"), logRefSourceLines(blocks, emptyList(), grouped = true).keys)
    }

    @Test
    fun exportsPrintOneLineAboveEachRun() {
        for (style in AnnotationLogBlockStyle.entries) {
            val md = buildMd(mixed, AppSettings(annotationLogBlockStyle = style))
            assertEquals(2, Regex("From logcat\\.txt").findAll(md).count(), md)
            assertEquals(1, Regex("From logcat_2\\.txt").findAll(md).count(), md)
            assertFalse(md.indexOf("From logcat.txt") > md.indexOf("caption 1"), "the line heads the run:\n$md")
        }
        val html = buildAnnotationsHtml(mixed, AppSettings())
        assertEquals(2, Regex("From logcat\\.txt").findAll(html).count(), html)
        assertFalse(html.indexOf("From logcat.txt") > html.indexOf("caption 1"), html)
    }

    @Test
    fun thePreviewShowsTheSameLines() {
        rule.setContent { RenderedMarkdownPreview(mixed, AppSettings(), FontFamily.Monospace, tc()) }
        rule.onAllNodesWithText("From logcat.txt").assertCountEquals(2)
        rule.onAllNodesWithText("From logcat_2.txt").assertCountEquals(1)
    }

    @Test
    fun withGroupingOffTheExportIsWhatItAlwaysWas() {
        val md = buildMd(mixed, AppSettings(groupNoteSourceLines = false))
        assertEquals(4, Regex("From logcat\\.txt").findAll(md).count(), md)
        assert(md.indexOf("caption 1") < md.indexOf("From logcat.txt")) { "the line follows the caption, as before:\n$md" }
    }

    @Test
    fun theChoicesAreSaved() {
        val token = note(ref("1", "logcat.txt", sourceLine = true)).annotations.annotationsToken()
        val block = assertNotNull(token.annotationsFromToken()).blocks.single() as AnnBlock.LogRef
        assertEquals(true, block.presentation?.options?.sourceLine)
        assertEquals(false, assertNotNull(settingsFromJson(AppSettings(groupNoteSourceLines = false).settingsJson())).groupNoteSourceLines)
        assertEquals(true, assertNotNull(settingsFromJson("{}")).groupNoteSourceLines, "grouping is the default")
    }

    @Test
    fun theSourceChipSavesANoteThatAlwaysNamesItsLog() {
        var saved: AnnBlock.LogRefPresentationOptions? = null
        val block = ref("1", "logcat.txt")
        rule.setContent {
            AnnotationMarkdownEditorDialog(
                title = "New note", initialText = "", confirmLabel = "Save note", windowSize = IntSize(900, 700),
                rows = listOf(row), initialPresentation = block.presentation, offersSourceLine = true,
                onPresentationConfirm = { _, options -> saved = options },
                onConfirm = {}, onDismiss = {},
            )
        }
        rule.onNodeWithTag("annotation-metadata-source").assertIsOff().performClick()
        rule.onNodeWithTag("annotation-markdown-editor").performKeyInput {
            withKeyDown(if (isMacOs) Key.MetaLeft else Key.CtrlLeft) { pressKey(Key.Enter) }
        }
        assertEquals(true, saved?.sourceLine)
    }

    @Test
    fun theSourceChipIsOfferedOnlyWhenAsked() {
        rule.setContent {
            AnnotationMarkdownEditorDialog(
                title = "New note", initialText = "", confirmLabel = "Save note", windowSize = IntSize(900, 700),
                rows = listOf(row), initialPresentation = ref("1", "logcat.txt").presentation,
                onPresentationConfirm = { _, _ -> }, onConfirm = {}, onDismiss = {},
            )
        }
        rule.onNodeWithTag("annotation-metadata-time-delta").assertExists()
        rule.onNodeWithTag("annotation-metadata-source").assertDoesNotExist()
    }
}
