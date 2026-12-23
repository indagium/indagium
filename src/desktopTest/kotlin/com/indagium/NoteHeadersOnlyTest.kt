package com.indagium

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.IntSize
import com.indagium.codec.annotationsFromToken
import com.indagium.codec.annotationsToken
import com.indagium.model.AnnBlock
import com.indagium.model.AnnotationLogBlockStyle
import com.indagium.model.Annotations
import com.indagium.model.AppSettings
import com.indagium.model.LogDisplayField
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.LogRecordMetadata
import com.indagium.model.LogTab
import com.indagium.ui.AnnotationMarkdownEditorDialog
import com.indagium.ui.isMacOs
import com.indagium.ui.mkTab
import com.indagium.utils.buildAnnotationsHtml
import com.indagium.utils.buildMd
import com.indagium.utils.captureAnnotationLogRef
import com.indagium.utils.hasNestedDetails
import com.indagium.utils.messageHeader
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val EDITOR_WINDOW_SIZE = IntSize(900, 700)

/** The Details choice of a log reference: off, a note and its exports keep each message's header and leave out what it nests. */
class NoteHeadersOnlyTest {
    @get:Rule
    val rule = createComposeRule()

    private val jsonRow = LogEntry(
        1, "10:00:01.000", LogLevel.I, "HCI", "device connected",
        recordMetadata = LogRecordMetadata(
            rawRecord = """{"message":"device connected","payload":{"secret_field":"nested-value"}}""",
            displayColumns = listOf(LogDisplayField("message", "Message", "device connected")),
            usesProfilePresentation = true,
        ),
    )
    private val traceRow = LogEntry(2, "10:00:02.000", LogLevel.E, "App", "boom happened\n  at first.Frame\n  at second.Frame")
    private val plainRow = LogEntry(3, "10:00:03.000", LogLevel.I, "App", "one line")

    private fun tabWithNote(recordDetails: Boolean): LogTab {
        val source = mkTab("t", "app.jsonl", listOf(jsonRow, traceRow, plainRow))
        val capture = captureAnnotationLogRef(source, listOf(1, 2, 3), emptySet(), source.logData, AppSettings())
        val block = AnnBlock.LogRef(
            "r1", listOf(1, 2, 3), "caption", sourceEntries = capture.rows,
            presentation = capture.presentation.let { it.copy(options = it.options.copy(recordDetails = recordDetails)) },
        )
        return source.copy(annotations = Annotations(blocks = listOf(block)))
    }

    @Test
    fun everyExportKeepsTheHeadersAndDropsTheNestedPart() {
        val tab = tabWithNote(recordDetails = false)
        val exports = AnnotationLogBlockStyle.entries.map { buildMd(tab, AppSettings(annotationLogBlockStyle = it)) } +
            buildAnnotationsHtml(tab, AppSettings())
        for (text in exports) {
            assertContains(text, "device connected")
            assertContains(text, "boom happened (+2 lines)")
            assertContains(text, "one line")
            assertFalse("nested-value" in text || "first.Frame" in text, text)
        }
    }

    @Test
    fun withDetailsTheExportIsWhatItAlwaysWas() {
        val text = buildMd(tabWithNote(recordDetails = true), AppSettings())
        assertContains(text, "nested-value")
        assertContains(text, "second.Frame")
        assertFalse("(+2 lines)" in text)
    }

    @Test
    fun theChoiceSurvivesASaveAndKeepsTheCapturedRowsWhole() {
        val saved = tabWithNote(recordDetails = false).annotations
        val block = saved.annotationsToken().annotationsFromToken()!!.blocks.single() as AnnBlock.LogRef
        assertEquals(false, block.presentation?.options?.recordDetails)
        assertEquals(traceRow.msg, block.sourceEntries?.get(1)?.msg, "turning Details back on must bring everything back")
        assertEquals(jsonRow.rawRecord, block.sourceEntries?.first()?.rawRecord)
    }

    @Test
    fun aMessageThatIsItselfJsonIsFlattenedAndCut() {
        assertEquals("""{ "a": 1 }""", messageHeader("{\n  \"a\": 1\n}"))
        val long = messageHeader("""{"a":"${"x".repeat(500)}"}""")
        assertTrue(long.length < 200 && long.endsWith(" …"), long)
        assertEquals("x".repeat(500), messageHeader("x".repeat(500)), "a one-line message is all header")
        assertEquals("first (+1 line)", messageHeader("first\r\nsecond\n"))
    }

    @Test
    fun theDetailsChipIsOfferedOnlyWhenARowNestsSomething() {
        assertTrue(jsonRow.hasNestedDetails() && traceRow.hasNestedDetails())
        assertFalse(plainRow.hasNestedDetails())
        openEditor(listOf(plainRow))
        rule.onNodeWithTag("annotation-metadata-time-delta").assertExists()
        rule.onNodeWithTag("annotation-metadata-details").assertDoesNotExist()
    }

    @Test
    fun turningTheChipOffSavesAHeadersOnlyReference() {
        var saved: AnnBlock.LogRefPresentationOptions? = null
        openEditor(listOf(jsonRow)) { saved = it }
        rule.onNodeWithTag("annotation-metadata-details").assertIsOn().performClick()
        rule.onNodeWithTag("annotation-markdown-editor").performKeyInput {
            withKeyDown(if (isMacOs) Key.MetaLeft else Key.CtrlLeft) { pressKey(Key.Enter) }
        }
        assertEquals(AnnBlock.LogRefPresentationOptions(recordDetails = false), saved)
    }

    @Test
    fun aNoteOfChosenFieldsHasNoDetailsChip() {
        openEditor(listOf(jsonRow), citesChosenFields = true)
        rule.onNodeWithTag("annotation-metadata-details").assertDoesNotExist()
    }

    private fun openEditor(
        rows: List<LogEntry>,
        citesChosenFields: Boolean = false,
        onSaved: (AnnBlock.LogRefPresentationOptions) -> Unit = {},
    ) {
        val source = mkTab("t", "app.jsonl", rows)
        val captured = captureAnnotationLogRef(source, rows.map { it.id }, emptySet(), rows, AppSettings()).presentation
        rule.setContent {
            AnnotationMarkdownEditorDialog(
                title = "New note", initialText = "", confirmLabel = "Save note", windowSize = EDITOR_WINDOW_SIZE, rows = rows,
                initialPresentation = captured, citesChosenFields = citesChosenFields,
                onPresentationConfirm = { _, options -> onSaved(options) }, onConfirm = {}, onDismiss = {},
            )
        }
    }
}
