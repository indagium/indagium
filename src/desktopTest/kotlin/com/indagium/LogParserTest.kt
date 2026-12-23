package com.indagium

import com.indagium.model.Filter
import com.indagium.model.FilterMode
import com.indagium.model.LogEntry
import com.indagium.model.LogLevel
import com.indagium.model.MessageRule
import com.indagium.ui.accumulateContextualAndMsgs
import com.indagium.utils.CancellationCheck
import com.indagium.utils.RegexEvaluationContext
import com.indagium.utils.isLikelyTextFile
import com.indagium.utils.isLikelyTextStream
import com.indagium.utils.isUtf16LogFile
import com.indagium.utils.isUtf16LogFileCached
import com.indagium.utils.parseLogcat
import com.indagium.utils.parseLogcatLines
import com.indagium.utils.parseMillisOfDay
import com.indagium.utils.passesFilter
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import kotlin.io.path.createTempFile
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogParserTest {
    private fun contextualCandidates(entries: List<LogEntry>, query: String, regex: Boolean) =
        accumulateContextualAndMsgs(entries, query, regex, RegexEvaluationContext(), CancellationCheck {}).contextual

    private fun utf16Bytes(text: String, charset: java.nio.charset.Charset, bom: ByteArray): ByteArray =
        bom + text.toByteArray(charset)

    @Test
    fun keepsRawLinesWhenNoLogcatFormatMatches() {
        val file = createTempFile(prefix = "openlog-raw", suffix = ".txt")
        file.writeText(
            """
            first plain line
            second plain line
            """.trimIndent(),
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(2, entries.size)
        assertEquals(LogLevel.I, entries[0].level)
        assertEquals("RAW", entries[0].tag)
        assertEquals("first plain line", entries[0].msg)
        assertEquals("second plain line", entries[1].msg)
    }

    @Test
    fun keepsUnmatchedLinesAlongsideParsedLogcatRows() {
        val file = createTempFile(prefix = "openlog-mixed", suffix = ".log")
        file.writeText(
            """
            10:00:00.000 I/App: Parsed line
                at com.example.Crash.method(Crash.kt:12)
            """.trimIndent(),
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(2, entries.size)
        assertEquals("App", entries[0].tag)
        assertEquals("Parsed line", entries[0].msg)
        assertEquals("RAW", entries[1].tag)
        assertEquals("    at com.example.Crash.method(Crash.kt:12)", entries[1].msg)
    }

    @Test
    fun preservesLongRawLinesInsteadOfDroppingThem() {
        val longLine = "payload=" + "x".repeat(9000)
        val file = createTempFile(prefix = "openlog-long", suffix = ".txt")
        file.writeText(longLine)

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        assertEquals("RAW", entries.single().tag)
        assertEquals(longLine, entries.single().msg)
    }

    // ── Format-specific parsing ──────────────────────────────────────────────

    @Test
    fun parsesThreadtimeFormat() {
        val file = createTempFile(prefix = "openlog-tt", suffix = ".log")
        file.writeText("06-29 12:34:56.789 1234 5678 D MyApp: Hello world")

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        val e = entries.single()
        assertEquals("12:34:56.789", e.ts)
        assertEquals(LogLevel.D, e.level)
        assertEquals("MyApp", e.tag)
        assertEquals("Hello world", e.msg)
        assertEquals(1234, e.pid)
        assertEquals(5678, e.tid)
    }

    @Test
    fun normalizesRawWrappersOnlyWhenInnerOffsetLogcatRowParses() {
        val file = createTempFile(prefix = "openlog-raw-wrapper", suffix = ".log")
        file.writeText(
            listOf(
                "I/RAW: 06-29 12:34:56.789 +0300 412 438 I Car_SDK: part_of_message",
                "I RAW: 2026-09-26 14:22:33.444 +03:00 500 501 E Car_SDK: second payload",
                "I/RAW: this is not a structured logcat line",
            ).joinToString("\n"),
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(3, entries.size)
        assertEquals("12:34:56.789", entries[0].ts)
        assertEquals(LogLevel.I, entries[0].level)
        assertEquals(412, entries[0].pid)
        assertEquals(438, entries[0].tid)
        assertEquals("Car_SDK", entries[0].tag)
        assertEquals("part_of_message", entries[0].msg)
        assertEquals("14:22:33.444", entries[1].ts)
        assertEquals(LogLevel.E, entries[1].level)
        assertEquals(500, entries[1].pid)
        assertEquals(501, entries[1].tid)
        assertEquals("Car_SDK", entries[1].tag)
        assertEquals("second payload", entries[1].msg)
        assertEquals("RAW", entries[2].tag)

        assertTrue(passesFilter(entries[0], Filter(activeTags = setOf("Car_SDK"))))
        assertTrue(
            passesFilter(
                entries[0],
                Filter(
                    messageRules = listOf(
                        MessageRule("cross-boundary", include = true, pattern = "Car_SDK.*part_of_message", regex = true),
                    ),
                ),
            ),
        )
        assertTrue(
            passesFilter(
                entries[0],
                Filter(
                    messageRules = listOf(
                        MessageRule("colon-boundary", include = true, pattern = "Car_SDK:.*part_of_message", regex = true),
                    ),
                ),
            ),
        )
        assertTrue(
            passesFilter(
                entries[0],
                Filter(
                    messageRules = listOf(
                        MessageRule("spaced-colon-boundary", include = true, pattern = "Car_SDK :.*part_of_message", regex = true),
                    ),
                ),
            ),
        )
        assertFalse(
            passesFilter(
                entries[0],
                Filter(
                    messageRules = listOf(
                        MessageRule("literal-message-only", include = true, pattern = "Car_SDK.*part_of_message"),
                    ),
                ),
            ),
            "literal message rules must not start matching the tag/message boundary",
        )
        assertTrue(
            contextualCandidates(
                entries.take(1),
                "Car_SDK.*part_of_message",
                regex = true,
            ).any { it.tag == "Car_SDK" },
        )
        assertEquals(FilterMode.TAGS, Filter().mode)
    }

    // Regression: Android's tombstone/libc crash lines use level 'F' (FATAL), which none of the
    // four format regexes (nor the LEVEL_CHARS fast path) accepted — only VDIWEA. Those lines fell
    // through to the RAW fallback, with the wrong level and tag "RAW", which capture surfaces
    // constantly since its default buffers include `crash`. 'F' is mapped to the existing
    // LogLevel.A (Assert) tier rather than a new enum constant — see androidLogLevelFrom() in
    // LogParser.kt.
    @Test
    fun parsesThreadtimeFatalTombstoneLineAsAssertLevel() {
        val file = createTempFile(prefix = "openlog-tombstone", suffix = ".log")
        file.writeText(
            "09-20 20:27:37.659 10674 10674 F libc  : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 10674",
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        val e = entries.single()
        assertEquals("20:27:37.659", e.ts)
        assertEquals(LogLevel.A, e.level)
        assertEquals("libc", e.tag)
        assertEquals("Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 10674", e.msg)
        assertEquals(10674, e.pid)
        assertEquals(10674, e.tid)
    }

    @Test
    fun parsesTimeFormat() {
        val file = createTempFile(prefix = "openlog-time", suffix = ".log")
        file.writeText("06-29 12:34:56.789 W/NetworkStack( 999): Timeout")

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        val e = entries.single()
        assertEquals("12:34:56.789", e.ts)
        assertEquals(LogLevel.W, e.level)
        assertEquals("NetworkStack", e.tag)
        assertEquals("Timeout", e.msg)
        assertEquals(999, e.pid)
        assertEquals(0, e.tid)
    }

    @Test
    fun parsesBriefFormat() {
        val file = createTempFile(prefix = "openlog-brief", suffix = ".log")
        file.writeText("E/CrashHandler( 42): Fatal error")

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        val e = entries.single()
        assertEquals("", e.ts)
        assertEquals(LogLevel.E, e.level)
        assertEquals("CrashHandler", e.tag)
        assertEquals("Fatal error", e.msg)
        assertEquals(42, e.pid)
        assertEquals(0, e.tid)
    }

    @Test
    fun parsesBareFormat() {
        val file = createTempFile(prefix = "openlog-bare", suffix = ".log")
        file.writeText("12:34:56.789 V/BtGatt.GattService: onServerConnected")

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        val e = entries.single()
        assertEquals("12:34:56.789", e.ts)
        assertEquals(LogLevel.V, e.level)
        assertEquals("BtGatt.GattService", e.tag)
        assertEquals("onServerConnected", e.msg)
        assertEquals(0, e.pid)
        assertEquals(0, e.tid)
    }

    @Test
    fun filtersSeparatorLines() {
        val file = createTempFile(prefix = "openlog-sep", suffix = ".log")
        file.writeText(
            """
            --------- beginning of main
            06-29 12:34:56.789 1 1 I App: Started
            --------- beginning of system
            """.trimIndent(),
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        assertEquals("App", entries.single().tag)
    }

    @Test
    fun parsesUtf16BeWithBomAndDropsTheKernelSeparator() {
        val file = createTempFile(prefix = "openlog-utf16be", suffix = ".log")
        file.toFile().writeBytes(
            utf16Bytes(
                "--------- beginning of kernel\n06-29 12:34:56.789 1 1 I App: Started\n",
                StandardCharsets.UTF_16BE,
                byteArrayOf(0xFE.toByte(), 0xFF.toByte()),
            ),
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        assertEquals("App", entries.single().tag)
        assertEquals("Started", entries.single().msg)
        assertTrue(isLikelyTextFile(file.toFile()))
        assertTrue(isUtf16LogFile(file.toFile()))
    }

    @Test
    fun parsesUtf16LeWithBomAndUtf8WithBom() {
        val text = "--------- beginning of main\n06-29 12:34:56.789 1 1 I App: Started\n"
        val utf16Le = createTempFile(prefix = "openlog-utf16le", suffix = ".log").toFile().apply {
            writeBytes(utf16Bytes(text, StandardCharsets.UTF_16LE, byteArrayOf(0xFF.toByte(), 0xFE.toByte())))
        }
        val utf8 = createTempFile(prefix = "openlog-utf8bom", suffix = ".log").toFile().apply {
            writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray(StandardCharsets.UTF_8))
        }

        assertEquals("Started", parseLogcat(utf16Le).single().msg)
        assertEquals("Started", parseLogcat(utf8).single().msg)
        assertTrue(isUtf16LogFile(utf16Le))
        assertFalse(isUtf16LogFile(utf8))
        assertTrue(isLikelyTextStream(ByteArrayInputStream(utf16Le.readBytes())))
    }

    @Test
    fun cachedUtf16CheckReadsAFileOncePerLengthAndModificationTime() {
        val text = "06-29 12:34:56.789 1 1 I App: Started\n"
        val utf16 = text.toByteArray(StandardCharsets.UTF_16LE)
        val file = createTempFile(prefix = "openlog-utf16-cache", suffix = ".log").toFile().apply { writeBytes(utf16) }
        val stamp = file.lastModified()
        assertTrue(isUtf16LogFileCached(file))

        // Same length and modification time: the remembered answer is returned without reading the file again.
        file.writeBytes("a".repeat(utf16.size).toByteArray(StandardCharsets.UTF_8))
        file.setLastModified(stamp)
        assertFalse(isUtf16LogFile(file))
        assertTrue(isUtf16LogFileCached(file))

        // A rewritten file (new length) is read again.
        file.writeBytes(("a".repeat(utf16.size + 5)).toByteArray(StandardCharsets.UTF_8))
        assertFalse(isUtf16LogFileCached(file))
    }

    @Test
    fun recognizesBomlessUtf16ByItsNulByteLayout() {
        val text = "06-29 12:34:56.789 1 1 I App: Started\n"
        val be = createTempFile(prefix = "openlog-utf16be-nobom", suffix = ".log").toFile().apply {
            writeBytes(text.toByteArray(StandardCharsets.UTF_16BE))
        }
        val le = createTempFile(prefix = "openlog-utf16le-nobom", suffix = ".log").toFile().apply {
            writeBytes(text.toByteArray(StandardCharsets.UTF_16LE))
        }

        assertEquals("Started", parseLogcat(be).single().msg)
        assertEquals("Started", parseLogcat(le).single().msg)
        assertTrue(isLikelyTextFile(be))
        assertTrue(isLikelyTextFile(le))
        assertTrue(isUtf16LogFile(be))
        assertTrue(isUtf16LogFile(le))
    }

    @Test
    fun malformedUtf8StillUsesReplacementCharacters() {
        val file = createTempFile(prefix = "openlog-malformed", suffix = ".log").toFile()
        file.writeBytes("raw ".toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0xC3.toByte(), 0x28))

        val entry = parseLogcat(file).single()

        assertEquals("raw �(", entry.msg)
    }

    @Test
    fun emptyFileProducesNoEntries() {
        val file = createTempFile(prefix = "openlog-empty", suffix = ".log")
        file.writeText("")

        val entries = parseLogcat(file.toFile())

        assertEquals(0, entries.size)
    }

    @Test
    fun lineWithNonNumericPidFallsBackToRaw() {
        // Brief format requires numeric PID — non-numeric fails regex → RAW
        val file = createTempFile(prefix = "openlog-badpid", suffix = ".log")
        file.writeText("D/MyApp(???): message with bad pid")

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        assertEquals("RAW", entries.single().tag)
    }

    @Test
    fun mixedFormatFileAllEntriesParsed() {
        val file = createTempFile(prefix = "openlog-multi", suffix = ".log")
        file.writeText(
            """
            06-29 10:00:00.000 100 200 I ThreadTime: threadtime line
            06-29 10:00:01.000 I/TimeFormat( 100): time line
            10:00:02.000 D/BareFormat: bare line
            V/BriefFormat( 100): brief line
            """.trimIndent(),
        )

        val entries = parseLogcat(file.toFile())

        assertEquals(4, entries.size)
        assertEquals("ThreadTime", entries[0].tag)
        assertEquals("TimeFormat", entries[1].tag)
        assertEquals("BareFormat", entries[2].tag)
        assertEquals("BriefFormat", entries[3].tag)
    }

    @Test
    fun unicodeMessagePreservedInRoundTrip() {
        val file = createTempFile(prefix = "openlog-unicode", suffix = ".log")
        file.writeText("06-29 12:34:56.789 1 1 I App: emoji 😀 and CJK 中文")

        val entries = parseLogcat(file.toFile())

        assertEquals(1, entries.size)
        assertEquals("emoji 😀 and CJK 中文", entries.single().msg)
    }

    // ts must come out as a bare, immediately-parseable "HH:MM:SS.frac" no matter how the log
    // separated the date column from the time — dumpstate/bug-report logs use two spaces or a tab
    // where plain `adb logcat` uses one. Stripping the date with substringAfter(' ') left a leading
    // space (two spaces) or the whole date (tab), both of which LogTime.parseMillisOfDay rejects,
    // so every row silently became untimestamped: no Δt column and, because the elapsed timeline
    // came out empty, no video<->log time mapping at all.
    @Test
    fun stripsTheDatePrefixForEverySeparatorWidth() {
        val separators = mapOf("one space" to " ", "two spaces" to "  ", "tab" to "\t", "tab and space" to "\t ")
        for ((label, separator) in separators) {
            val file = createTempFile(prefix = "openlog-sep", suffix = ".txt")
            file.writeText("06-29${separator}12:34:56.789  1234  5678 I App: hello")

            val entry = parseLogcat(file.toFile()).single()

            assertEquals("12:34:56.789", entry.ts, "ts for $label separator")
            assertEquals(45_296_789L, parseMillisOfDay(entry.ts), "parsed millis for $label separator")
        }
    }

    // Same requirement for the `-v time` format, which shares the dated-timestamp capture group.
    @Test
    fun stripsTheDatePrefixForTheTimeFormatToo() {
        val file = createTempFile(prefix = "openlog-time-sep", suffix = ".txt")
        file.writeText("06-29  12:34:56.789 I/App( 1234): hello")

        val entry = parseLogcat(file.toFile()).single()

        assertEquals("12:34:56.789", entry.ts)
        assertEquals(45_296_789L, parseMillisOfDay(entry.ts))
    }

    // Every format that splits at a tag's colon: the fast path, the regex path, the offset form and the bare form.
    private fun assertTagAndMessage(row: String, tag: String, message: String) {
        val entries = parseLogcatLines(
            sequenceOf(
                "01-01 10:00:00.000  100  100 D $row",
                "01-01 10:00:00.000  100  100 D\u000C$row",
                "01-01 10:00:00.000 +0000 100 100 D $row",
                "10:00:00.000 D/$row",
            ),
        )
        assertEquals(List(4) { tag to message }, entries.map { it.tag to it.msg }, row)
    }

    @Test
    fun endsATagWithAnUnclosedBracketAtItsOwnColon() {
        assertTagAndMessage("[NET: request done] url=https://x/y", "[NET", "request done] url=https://x/y")
        assertTagAndMessage("[NET: request [7] done] url=https://x/y", "[NET", "request [7] done] url=https://x/y")
        assertTagAndMessage("[NET: request done] state: up", "[NET", "request done] state: up")
        assertTagAndMessage("[NET: no more colons", "[NET", "no more colons")
        assertTagAndMessage("[NET:request done] url=https://x/y", "[NET", "request done] url=https://x/y")
        assertTagAndMessage("[18:50:55 qca: scan] state: up", "[18:50:55 qca", "scan] state: up")
    }

    @Test
    fun keepsColonsInsideAClosedBracketInTheTag() {
        assertTagAndMessage("[18:50:55.795484] qca: [7:SME] a: b", "[18:50:55.795484] qca", "[7:SME] a: b")
        assertTagAndMessage("[18:50:55]:", "[18:50:55]", "")
        assertTagAndMessage("wlan[7:SME]: a: b", "wlan[7:SME]", "a: b")
        assertTagAndMessage("Net:no space: x", "Net", "no space: x")
    }

    @Test
    fun endsATagAtItsFirstColonWhateverBracketsFollow() {
        assertTagAndMessage("Net: [18:50:55] up: yes", "Net", "[18:50:55] up: yes")
        assertTagAndMessage("Net:", "Net", "")
        assertTagAndMessage("Net[1]:x [a: b", "Net[1]", "x [a: b")
    }
}
