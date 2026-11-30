package com.indagium.capture

import com.indagium.model.BUILTIN_LOG_FORMAT_PROFILES
import com.indagium.model.LogFieldRole
import com.indagium.model.LogFormatEngine
import com.indagium.model.LogFormatProfile
import com.indagium.streamDltBytes
import com.indagium.streamLineTimingBytes
import com.indagium.writeStreamArchiveFolder
import com.indagium.zipOf
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BASE_EPOCH_MS = 1_700_000_000_000L
private const val SECOND_OFFSET_MS = 1_500L
private const val INVALID_PROFILE_MESSAGE = "The capture's log format profile is invalid"

/** Opening v6 stream archives: folder, ZIP, the reuse cache, profile and timing validation, and "Extract all files". */
class CaptureArchiveV6ReaderTest {
    private val dltProfile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.DLT }
    private val csvProfile = LogFormatProfile(
        id = "bench-csv", name = "Bench CSV", engine = LogFormatEngine.CSV,
        fieldMappings = mapOf(LogFieldRole.MESSAGE to "message"),
    )

    @Test
    fun aDltArchiveOpensAsAFolderAndAsAZipWithItsProfileAndNoTiming() = withRoot { root ->
        val log = dltLog()
        val folder = dltFolder(root, log)

        listOf(folder, zipOf(folder)).forEachIndexed { index, source ->
            CaptureArchiveReader.open(source, File(root, "cache-$index")).use { imported ->
                assertEquals(CaptureArchiveKind.STREAM, imported.descriptor.kind)
                assertEquals(LogFormatEngine.DLT, imported.logProfile?.engine)
                assertEquals(dltProfile.id, imported.logProfile?.id)
                assertNull(imported.lineTiming)
                assertNull(imported.timeline)
                assertNull(imported.syncAnchor)
                assertNull(imported.videoFile)
                assertEquals("capture.dlt", imported.logFile.name)
                assertContentEquals(log, imported.logFile.readBytes())
            }
        }
    }

    @Test
    fun aCsvArchiveOpensWithItsLineTimingAndVideo() = withRoot { root ->
        val folder = writeStreamArchiveFolder(
            folder = File(root, "csv-archive"),
            logName = "capture.csv",
            log = "time,message\n1,first\n2,second\n".toByteArray(),
            profile = csvProfile,
            source = CaptureArchiveStreamSource(StreamCaptureKind.SCRIPT, "Bench logs"),
            lineTiming = streamLineTimingBytes(1L to BASE_EPOCH_MS, 2L to BASE_EPOCH_MS + 1, 3L to BASE_EPOCH_MS + SECOND_OFFSET_MS),
            video = javaClass.getResourceAsStream("/video/normal-duration.mkv")!!.use { it.readBytes() },
            videoStartEpochMs = BASE_EPOCH_MS,
            logStartEpochMs = BASE_EPOCH_MS,
            logEndEpochMs = BASE_EPOCH_MS + SECOND_OFFSET_MS,
            recordCount = 2,
        )

        listOf(folder, zipOf(folder)).forEachIndexed { index, source ->
            CaptureArchiveReader.open(source, File(root, "cache-$index")).use { imported ->
                assertEquals(csvProfile, imported.logProfile?.copy(readOnly = false))
                val timing = assertNotNull(imported.lineTiming)
                assertEquals(BASE_EPOCH_MS + 1, timing.epochMillis(2))
                assertEquals(BASE_EPOCH_MS + SECOND_OFFSET_MS, timing.epochMillis(3))
                assertEquals("screen.mkv", imported.videoFile?.name)
                assertEquals(BASE_EPOCH_MS, imported.descriptor.videoStartEpochMs)
            }
        }
    }

    @Test
    fun aZipReusedFromTheExtractionCacheStillGoesThroughTheStreamValidation() = withRoot { root ->
        val zip = zipOf(dltFolder(root, dltLog()))
        val cache = File(root, "cache")
        val extractions = AtomicInteger()
        CaptureExtractionCache.extractionObserver = { extractions.incrementAndGet() }
        try {
            CaptureArchiveReader.open(zip, cache).use { first -> assertNotNull(first.logProfile) }
            CaptureArchiveReader.open(zip, cache).use { second ->
                assertNotNull(second.logProfile, "the reused directory is validated by the stream branch too")
                assertEquals(CaptureArchiveKind.STREAM, second.descriptor.kind)
            }
        } finally {
            CaptureExtractionCache.extractionObserver = null
        }
        assertEquals(1, extractions.get(), "the second open reused the extraction")
    }

    @Test
    fun aBrokenProfileFailsWithTheProfileMessage() = withRoot { root ->
        val brokenTexts = listOf("{not json", "{}", "[]", "{\"id\":\"x\"}")
        brokenTexts.forEachIndexed { index, text ->
            val folder = dltFolder(root, dltLog(), name = "broken-$index", profileText = text)
            listOf(folder, zipOf(folder)).forEach { source ->
                val failure = assertFailsWith<CaptureArchiveException>("profile text #$index from $source") {
                    CaptureArchiveReader.open(source, File(root, "cache-$index-${source.isDirectory}"))
                }
                assertEquals(INVALID_PROFILE_MESSAGE, failure.message, "profile text #$index")
            }
        }
    }

    @Test
    fun aProfileOverItsSizeLimitIsRefusedLikeAnyOversizedAsset() = withRoot { root ->
        val folder = dltFolder(root, dltLog(), profileText = "x".repeat(2 * 1024 * 1024))

        val failure = assertFailsWith<IllegalArgumentException> { CaptureArchiveReader.open(folder, File(root, "cache")) }

        assertTrue("size limit" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aListedButUnreadableLineTimingFails() = withRoot { root ->
        val folder = writeStreamArchiveFolder(
            folder = File(root, "bad-timing"),
            logName = "capture.log",
            log = "one\n".toByteArray(),
            profile = BUILTIN_LOG_FORMAT_PROFILES.first { it.engine == LogFormatEngine.PLAIN_TEXT },
            source = CaptureArchiveStreamSource(StreamCaptureKind.SCRIPT, "Bench logs"),
            lineTiming = byteArrayOf(1, 2, 3),
        )

        val failure = assertFailsWith<CaptureArchiveException> { CaptureArchiveReader.open(folder, File(root, "cache")) }

        assertTrue("line timing" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aV6ArchiveExtractsWithAllFilesAndTheExtractedFolderOpensAgain() = withRoot { root ->
        val log = dltLog()
        val archive = zipOf(dltFolder(root, log))
        CaptureArchiveReader.open(archive, File(root, "cache")).use { imported ->
            val source = CaptureExtractSource(requireNotNull(imported.root), imported.descriptor, archive)
            val out = File(root, "out/all")

            CaptureArchiveExtractor.extract(source, CaptureExtractKind.ALL_FILES, out)

            assertContentEquals(log, File(out, "logs/capture.dlt").readBytes())
            assertTrue(File(out, "profile.json").isFile)
            assertTrue(File(out, CAPTURE_DESCRIPTOR_NAME).readText().contains("\"kind\":\"stream\""))
            CaptureArchiveReader.open(out, File(root, "cache-reopen")).use { reopened ->
                assertEquals(imported.descriptor, reopened.descriptor)
                assertEquals(dltProfile.id, reopened.logProfile?.id)
                assertContentEquals(log, reopened.logFile.readBytes())
            }
        }
    }

    private fun dltLog(): ByteArray =
        streamDltBytes(Instant.ofEpochMilli(BASE_EPOCH_MS), 0L to "one", SECOND_OFFSET_MS to "two", (2 * SECOND_OFFSET_MS) to "three")

    private fun dltFolder(root: File, log: ByteArray, name: String = "dlt-archive", profileText: String? = null): File =
        writeStreamArchiveFolder(
            folder = File(root, name),
            logName = "capture.dlt",
            log = log,
            profile = dltProfile,
            source = CaptureArchiveStreamSource(StreamCaptureKind.DLT_TCP, "DLT — lab", "127.0.0.1:3490"),
            logStartEpochMs = BASE_EPOCH_MS,
            logEndEpochMs = BASE_EPOCH_MS + 2 * SECOND_OFFSET_MS,
            recordCount = 3,
            profileText = profileText ?: com.indagium.utils.logFormatProfileJson(dltProfile),
        )

    private fun withRoot(block: (File) -> Unit) {
        val root = createTempDirectory("capture-v6-reader").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
