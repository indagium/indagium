package com.indagium.capture

import com.indagium.codec.annotationsFromToken
import com.indagium.utils.MAX_ARCHIVE_ENTRIES_SCANNED
import com.indagium.utils.deleteTree
import com.indagium.utils.moveWithoutReplacing
import com.indagium.utils.openLogTextReader
import com.indagium.utils.readTextShared
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.jsonObject
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

// Opening a capture archive or folder: entry scan, verified extraction, validation and timeline rehydration.

private const val MAX_DESCRIPTOR_BYTES = 1024 * 1024L

// zstd entries (ZIP method 93) are decoded by commons-compress through zstd-jni, so a missing or
// unloadable native library surfaces as a LinkageError (UnsatisfiedLinkError / NoClassDefFoundError)
// while opening OR reading an entry. AppState's import paths catch only Exception, so without this
// mapping a Compact archive would take the thread down instead of showing an actionable message.
private fun zstdLoadFailure(cause: LinkageError) = CaptureArchiveException(
    "This capture archive uses zstd compression, which could not be loaded on this system",
    cause,
)

object CaptureArchiveReader {
    fun isCaptureArchive(file: File): Boolean = runCatching {
        when {
            file.isDirectory -> isCaptureDescriptor(readSmallFile(descriptorFile(file)))
            file.isFile && file.name == CAPTURE_DESCRIPTOR_NAME -> isCaptureDescriptor(readSmallFile(file))
            file.isFile -> ZipFile.builder().setFile(file).get().use { zip ->
                val descriptor = findDescriptorEntry(zip) ?: return@use false
                val raw = zip.getInputStream(descriptor).use { readBoundedText(it, MAX_DESCRIPTOR_BYTES) }
                isCaptureDescriptor(raw)
            }
            else -> false
        }
    }.getOrDefault(false)

    /** The descriptor JSON exactly as [source] ships it: a ZIP/`.ind`, an extracted folder, or its descriptor file. */
    internal fun readDescriptorText(source: File): String = when {
        source.isDirectory -> readSmallFile(descriptorFile(source))
        source.isFile && source.name == CAPTURE_DESCRIPTOR_NAME -> readSmallFile(source)
        else -> ZipFile.builder().setFile(source).get().use { zip ->
            val entry = findDescriptorEntry(zip) ?: throw CaptureArchiveException("Capture descriptor is missing")
            zip.getInputStream(entry).use { readBoundedText(it, MAX_DESCRIPTOR_BYTES) }
        }
    }

    fun open(file: File, cacheDirectory: File): ImportedCapture {
        require(cacheDirectory.mkdirs() || cacheDirectory.isDirectory) { "Cannot create capture cache: $cacheDirectory" }
        return when {
            file.isDirectory -> openExtracted(descriptorFile(file), file, file)
            file.isFile && file.name == CAPTURE_DESCRIPTOR_NAME -> openExtracted(file, file.parentFile, file)
            file.isFile -> openZip(file, cacheDirectory)
            else -> throw CaptureArchiveException("Capture does not exist: $file")
        }
    }

    /**
     * Restores the verified log when an unrelated capture asset (usually video) no longer matches
     * its checksum. The caller keeps the tab as a plain log and separately disables capture sync;
     * this path never blesses the damaged archive or returns its timeline/video metadata.
     */
    fun extractVerifiedLogForRestore(source: File, expectedLogPath: String?, cacheDirectory: File): File? = runCatching {
        require(cacheDirectory.mkdirs() || cacheDirectory.isDirectory) { "Cannot create capture restore cache" }
        if (source.isDirectory || source.name == CAPTURE_DESCRIPTOR_NAME) {
            val descriptorFile = if (source.isDirectory) descriptorFile(source) else source
            val root = descriptorFile.parentFile ?: error("Capture descriptor has no parent")
            val descriptor = parseDescriptor(readSmallFile(descriptorFile))
            require(expectedLogPath == null || descriptor.log.path == expectedLogPath) {
                "Restored capture log entry no longer matches its descriptor"
            }
            val logFile = resolveSafe(root, descriptor.log.path)
            require(logFile.isFile && !hasSymbolicLink(root, logFile)) { "Capture log is missing or unsafe" }
            require(logFile.length() <= assetLimit(descriptor, descriptor.log)) { "Capture log exceeds its size limit" }
            require(sha256(logFile) == descriptor.log.sha256) { "Capture log checksum mismatch" }
            return@runCatching logFile
        }
        require(source.isFile) { "Capture archive is missing" }
        val output = File(cacheDirectory, "capture-log-restore-${UUID.randomUUID()}")
        require(output.mkdir()) { "Cannot create capture log restore directory" }
        var success = false
        try {
            ZipFile.builder().setFile(source).get().use { zip ->
                val scan = scanZipEntries(zip)
                val descriptorEntry = scan.descriptorEntry ?: error("Capture descriptor is missing")
                val descriptorText = zip.openEntryStream(descriptorEntry, "capture descriptor").use { readBoundedText(it, MAX_DESCRIPTOR_BYTES) }
                val descriptor = parseDescriptor(descriptorText)
                require(expectedLogPath == null || descriptor.log.path == expectedLogPath) {
                    "Restored capture log entry no longer matches its descriptor"
                }
                val entrySize = scan.entrySizes[descriptor.log.path] ?: error("Capture log is missing")
                require(entrySize <= assetLimit(descriptor, descriptor.log)) { "Capture log exceeds its size limit" }
                val entry = zip.getEntry(descriptor.log.path) ?: error("Capture log is missing")
                val target = resolveSafe(output, descriptor.log.path)
                target.parentFile?.mkdirs()
                zip.openEntryStream(entry, "capture log").use { input ->
                    extractVerified(input, target, descriptor.log, assetLimit(descriptor, descriptor.log))
                }
                success = true
                target
            }
        } catch (e: LinkageError) {
            throw zstdLoadFailure(e)
        } finally {
            if (!success) deleteTree(output)
        }
    }.getOrNull()

    private fun openZip(source: File, cacheDirectory: File): ImportedCapture = try {
        extractZip(source, cacheDirectory)
    } catch (e: LinkageError) {
        throw zstdLoadFailure(e)
    }

    /**
     * Opens [source] through the reuse cache ([CaptureExtractionCache]): the first open of an archive
     * state extracts and verifies it into `capture-<key>`; later opens (the next launch, a second
     * tab on the same file) validate the marker and reuse that directory. Everything before the
     * cache check (entry scan, descriptor parse, size limits) runs on every open, so a malformed
     * archive fails with the same exceptions as before and never gets a marker.
     */
    private fun extractZip(source: File, cacheDirectory: File): ImportedCapture {
        val key = CaptureExtractionCache.keyFor(source)
        val finalDirectory = CaptureExtractionCache.directoryFor(cacheDirectory, key)
        return CaptureExtractionCache.withLock(finalDirectory) {
            ZipFile.builder().setFile(source).get().use { zip ->
                val scan = scanZipEntries(zip)
                val descriptorEntry = scan.descriptorEntry ?: throw CaptureArchiveException("Capture descriptor is missing")
                require(!descriptorEntry.isDirectory) { "Capture descriptor is not a file" }
                val descriptorText = zip.openEntryStream(descriptorEntry, "capture descriptor").use { readBoundedText(it, MAX_DESCRIPTOR_BYTES) }
                val descriptor = parseDescriptor(descriptorText)
                val screenshotsBytes = descriptor.screenshots.sumOf { scan.entrySizes[it.path] ?: 0L }
                require(screenshotsBytes <= MAX_SCREENSHOTS_BYTES) {
                    "Capture screenshots exceed the combined size limit"
                }
                val target = when (val opening = reuseOrClear(cacheDirectory, finalDirectory, key, descriptor, scan, source)) {
                    is Opening.Reused -> return@use opening.capture
                    is Opening.Extract -> opening.directory
                }
                requireExtractionSpace(cacheDirectory, scan.entrySizes.values.fold(0L, ::saturatingAdd))
                CaptureExtractionCache.extractionObserver?.invoke(target)
                val temporary = CaptureExtractionCache.temporaryDirectoryFor(cacheDirectory, key)
                require(temporary.mkdir()) { "Cannot create capture extraction directory: $temporary" }
                CaptureExtractionCache.beginTemporary(temporary)
                var published = false
                try {
                    extractAssets(zip, temporary, descriptor)
                    CaptureExtractionCache.writeMarker(temporary, key, descriptor.assets())
                    publishExtraction(temporary, target, key, descriptor, scan)
                    published = true
                } finally {
                    CaptureExtractionCache.endTemporary(temporary)
                    if (!published) deleteTree(temporary)
                }
                // Our own fresh directory; a refusal here means another instance's sweep claimed it first.
                val use = CaptureExtractionCache.acquireUse(target) ?: throw captureCacheBusy()
                var valid = false
                try {
                    validateImported(target, descriptor, source).copy(extractionUse = use).also { valid = true }
                } finally {
                    // A directory that does not validate must not be offered to the next open.
                    if (!valid) CaptureExtractionCache.deleteDirectory(target)
                }
            }
        }
    }

    private sealed interface Reuse {
        class Reused(val capture: ImportedCapture) : Reuse

        /** Absent, stale, damaged or no longer validating: extract again. */
        data object Miss : Reuse

        /** Another process holds the directory's lease exclusively (its sweep is deleting it): touch nothing. */
        data object Busy : Reuse
    }

    /** What [reuseOrClear] settled: an open that reused a directory, or the empty directory to extract into. */
    private sealed interface Opening {
        class Reused(val capture: ImportedCapture) : Opening

        class Extract(val directory: File) : Opening
    }

    private fun captureCacheBusy() = CaptureArchiveException(
        "The capture archive cache is being cleaned by another Indagium window; try opening it again",
    )

    /**
     * The reused extraction, or the directory to extract into once [finalDirectory] has been cleared. While
     * another process's sweep holds its lease, polls (bounded by [CaptureExtractionCache.leaseWaitMs]) until
     * that sweep is done: the directory is then reusable or gone. Never deletes or writes a busy directory, and
     * never deletes one another process still reads: replacing needs exclusive ownership, and when only a shared
     * lease is on offer the archive is extracted into a separate directory (named like the legacy per-open ones,
     * so the sweep removes it as junk once nothing uses it) and the damaged one is left to its readers.
     */
    private fun reuseOrClear(
        cacheDirectory: File,
        finalDirectory: File,
        key: String,
        descriptor: CaptureArchiveDescriptor,
        scan: ZipEntryScan,
        source: File,
    ): Opening {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CaptureExtractionCache.leaseWaitMs)
        var attempt = 0
        while (true) {
            when (val outcome = reuseExtraction(finalDirectory, key, descriptor, scan, source)) {
                is Reuse.Reused -> return Opening.Reused(outcome.capture)
                Reuse.Busy -> Unit
                Reuse.Miss -> when (CaptureExtractionCache.clearForReplacement(finalDirectory)) {
                    CaptureExtractionCache.Replacement.CLEARED -> return Opening.Extract(finalDirectory)
                    CaptureExtractionCache.Replacement.HELD_BY_OTHERS ->
                        return Opening.Extract(CaptureExtractionCache.separateDirectoryFor(cacheDirectory))
                    CaptureExtractionCache.Replacement.BUSY -> Unit
                }
            }
            if (!CaptureExtractionCache.pauseBeforeRetry(attempt++, deadline)) throw captureCacheBusy()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun reuseExtraction(
        finalDirectory: File,
        key: String,
        descriptor: CaptureArchiveDescriptor,
        scan: ZipEntryScan,
        source: File,
    ): Reuse {
        if (!CaptureExtractionCache.isReusable(finalDirectory, key, descriptor.assets(), scan.entrySizes.keys)) return Reuse.Miss
        // Lease and touch before validating: another instance's sweep may be deleting an idle directory right now,
        // and once we hold the lease it cannot. A refused lease means that sweep got there first.
        val use = CaptureExtractionCache.acquireUse(finalDirectory) ?: return Reuse.Busy
        CaptureExtractionCache.touch(finalDirectory)
        return try {
            Reuse.Reused(validateImported(finalDirectory, descriptor, source).copy(extractionUse = use))
        } catch (_: Exception) {
            // Not usable: give the claim back so replacing the directory can take it exclusively.
            use.close()
            Reuse.Miss
        }
    }

    /** Atomically renames [temporary] (its sibling) to [finalDirectory]; if another process won the race, uses its directory. */
    private fun publishExtraction(
        temporary: File,
        finalDirectory: File,
        key: String,
        descriptor: CaptureArchiveDescriptor,
        scan: ZipEntryScan,
    ) {
        try {
            moveWithoutReplacing(temporary.toPath(), finalDirectory.toPath())
        } catch (failure: IOException) {
            if (!CaptureExtractionCache.isReusable(finalDirectory, key, descriptor.assets(), scan.entrySizes.keys)) throw failure
            deleteTree(temporary)
        }
    }

    private fun extractAssets(zip: ZipFile, output: File, descriptor: CaptureArchiveDescriptor) {
        val remainingAssets = descriptor.assets().associateBy { it.path }.toMutableMap()
        val entries = zip.entries
        var entryCount = 0
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            entryCount++
            require(entryCount <= MAX_ARCHIVE_ENTRIES_SCANNED) { "Capture archive has too many entries" }
            if (entry.isDirectory) continue
            val name = normalizedEntryName(entry.name)
            if (name == CAPTURE_DESCRIPTOR_NAME || name == CAPTURED_WITH_INDAGIUM_NAME) continue
            val asset = remainingAssets.remove(name)
                ?: throw CaptureArchiveException("Capture archive contains an unreferenced file: $name")
            val limit = assetLimit(descriptor, asset)
            // A size the zip's own central directory declares is a cheap fail-fast bound;
            // [extractVerified] re-enforces the same limit while actually streaming, which is
            // what an inconsistent/lying declared size can't get past.
            if (entry.size >= 0) require(entry.size <= limit) { "Capture asset exceeds its size limit: ${asset.path}" }
            val target = resolveSafe(output, asset.path)
            target.parentFile?.mkdirs()
            val what = if (asset == descriptor.log) "capture log" else "capture asset ${asset.path}"
            zip.openEntryStream(entry, what).use { input -> extractVerified(input, target, asset, limit) }
        }
        require(remainingAssets.isEmpty()) {
            "Capture asset is missing: ${remainingAssets.keys.first()}"
        }
    }

    private fun openExtracted(descriptorFile: File, root: File, source: File): ImportedCapture {
        require(descriptorFile.isFile) { "Capture descriptor is missing: $descriptorFile" }
        require(!Files.isSymbolicLink(descriptorFile.toPath())) { "Capture descriptor cannot be a symbolic link" }
        val descriptor = parseDescriptor(readSmallFile(descriptorFile))
        var screenshotsBytes = 0L
        descriptor.assets().forEach { asset ->
            val target = resolveSafe(root, asset.path)
            require(!hasSymbolicLink(root, target)) { "Capture asset uses a symbolic link: ${asset.path}" }
            require(target.isFile) { "Capture asset is missing: ${asset.path}" }
            require(target.length() <= assetLimit(descriptor, asset)) {
                "Capture asset exceeds its size limit: ${asset.path}"
            }
            if (asset in descriptor.screenshots) screenshotsBytes = saturatingAdd(screenshotsBytes, target.length())
            require(sha256(target) == asset.sha256) { "Capture asset checksum mismatch: ${asset.path}" }
        }
        require(screenshotsBytes <= MAX_SCREENSHOTS_BYTES) {
            "Capture screenshots exceed the combined size limit"
        }
        return validateImported(root, descriptor, source)
    }

    private fun timelineFromSparse(
        root: File,
        descriptor: CaptureArchiveDescriptor,
        parsedLogCount: Int,
        logFile: File,
    ): Pair<CaptureTimeline, CaptureSyncMetadata> {
        val blockAsset = requireNotNull(descriptor.blocks)
        val syncAsset = requireNotNull(descriptor.sparseSync)
        val blocksFile = resolveSafe(root, blockAsset.path)
        val syncFile = resolveSafe(root, syncAsset.path)
        val rawMetadata = CaptureSyncMetadata.parse(readTextShared(syncFile))
        val retainedAnchors = if (descriptor.log.path == IN_PLACE_LOG_PATH) {
            readCaptureSessionDirectory(root)?.manualSegmentAnchors.orEmpty()
        } else {
            emptyList()
        }
        val retainedOverrides = retainedAnchors.associateBy(CaptureSegmentManualAnchor::segmentId)
        require(retainedOverrides.size == retainedAnchors.size) { "Retained capture has duplicate manual segment anchors" }
        require(retainedOverrides.keys.all { id -> rawMetadata.segments.any { it.id == id } }) {
            "Retained capture manual anchor references an unknown segment"
        }
        val metadata = if (retainedOverrides.isEmpty()) rawMetadata else rawMetadata.copy(
            segments = rawMetadata.segments.map { segment ->
                retainedOverrides[segment.id]?.let { segment.copy(manualAnchor = it) } ?: segment
            },
        )
        require(metadata.logBytes == logFile.length() && metadata.rowCount == parsedLogCount) {
            "Capture sync metadata does not match the archive log"
        }
        require(metadata.timelineBaseElapsedMs == descriptor.timelineBaseElapsedMs &&
            metadata.timelineDurationMs == descriptor.timelineDurationMs
        ) { "Capture sync bounds do not match the archive descriptor" }
        val blocks = CaptureBlockIndex.read(blocksFile, logFile)
        require(blocks.indexedLogBytes == metadata.logBytes && blocks.indexedRows == metadata.rowCount) {
            "Capture block index does not match the archive log"
        }
        val videoDurationMs = if (descriptor.videoStartMs != null && descriptor.videoEndMs != null) {
            (descriptor.videoEndMs - descriptor.videoStartMs).coerceAtLeast(0L)
        } else {
            null
        }
        val timeline = CaptureTimeline(
            quality = if (metadata.segments.any { it.reliability == CaptureSyncReliability.RELIABLE }) "estimated" else "uncertain",
            availabilityIntervals = descriptor.availabilityIntervals,
            timelineBaseElapsedMs = descriptor.timelineBaseElapsedMs,
            timelineDurationMs = descriptor.timelineDurationMs,
            videoOriginElapsedMs = descriptor.videoStartMs,
            availabilityFramesRendered = descriptor.availabilityFramesRendered,
            showUnavailableFrames = descriptor.showUnavailableFrames,
            syncSegments = metadata.segments,
            videoDurationMs = videoDurationMs,
            sourceStartedEpochMs = descriptor.sessionStartedEpochMs,
        )
        return timeline to metadata
    }

    private fun validateImported(root: File, descriptor: CaptureArchiveDescriptor, source: File): ImportedCapture {
        if (descriptor.kind == CaptureArchiveKind.STREAM) return validateImportedStream(root, descriptor, source)
        val logFile = resolveSafe(root, descriptor.log.path)
        val videoFile = descriptor.video?.let { resolveSafe(root, it.path) }
        val parsedLogCount = logFile.inputStream().use { input ->
            openLogTextReader(input).useLines { lines -> lines.count { line ->
                val trimmed = line.trim()
                trimmed.isNotEmpty() && !trimmed.startsWith("-----")
            } }
        }
        val (timeline, sparseMetadata) = timelineFromSparse(root, descriptor, parsedLogCount, logFile)
        // Decoded but NOT re-anchored here — see ImportedCapture.notes' own doc for why that's the
        // caller's job (it needs the actually-parsed `List<LogEntry>`, which this layer never builds).
        // A malformed/corrupt notes.ann degrades to "no notes" rather than failing the whole import;
        // the log and video this function exists to validate are unaffected either way.
        val notes = descriptor.notes?.let { asset ->
            runCatching { resolveSafe(root, asset.path).readText(Charsets.UTF_8).annotationsFromToken() }.getOrNull()
        }
        return ImportedCapture(
            logFile = logFile,
            videoFile = videoFile,
            timeline = timeline,
            descriptor = descriptor,
            source = source,
            notes = notes,
            screenshotFiles = descriptor.screenshots.map { resolveSafe(root, it.path) },
            sparseSyncMetadata = sparseMetadata,
            root = root,
        )
    }
}

internal const val IN_PLACE_LOG_PATH = "logs/logcat.log"

/** Detection deliberately accepts future versions so [open] can report the supported-version error. */
private fun isCaptureDescriptor(raw: String): Boolean = runCatching {
    Json.parseToJsonElement(raw).jsonObject.string("format") == "indagium-capture"
}.getOrDefault(false)

private fun findDescriptorEntry(zip: ZipFile): org.apache.commons.compress.archivers.zip.ZipArchiveEntry? {
    val entries = zip.entries
    var entryCount = 0
    var descriptor: org.apache.commons.compress.archivers.zip.ZipArchiveEntry? = null
    while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        entryCount++
        if (entryCount > MAX_ARCHIVE_ENTRIES_SCANNED) return null
        if (!entry.isDirectory && normalizedEntryName(entry.name) == CAPTURE_DESCRIPTOR_NAME) {
            if (descriptor != null) return null
            descriptor = entry
        }
    }
    return descriptor
}

private data class ZipEntryScan(
    val descriptorEntry: org.apache.commons.compress.archivers.zip.ZipArchiveEntry?,
    // Every non-directory, non-descriptor, non-blurb entry's OWN declared uncompressed size, keyed
    // by its normalized name (ZipFile — random-access mode, unlike a streaming ZipInputStream —
    // always knows this from the central directory without reading entry bytes). Used for
    // [requireExtractionSpace]'s preflight and the screenshots-combined limit instead of any
    // per-asset declared size, which the descriptor JSON does not carry — see [CaptureArchiveAsset]'s
    // own doc.
    val entrySizes: Map<String, Long>,
)

private fun scanZipEntries(zip: ZipFile): ZipEntryScan {
    val names = HashSet<String>()
    val entrySizes = HashMap<String, Long>()
    val entries = zip.entries
    var entryCount = 0
    var descriptor: org.apache.commons.compress.archivers.zip.ZipArchiveEntry? = null
    while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        entryCount++
        require(entryCount <= MAX_ARCHIVE_ENTRIES_SCANNED) { "Capture archive has too many entries" }
        val name = normalizedEntryName(entry.name).trimEnd('/')
        require(isSafeRelativePath(name)) { "Unsafe capture archive path: ${entry.name}" }
        require(!entry.isUnixSymlink) { "Capture archive contains a symbolic link: $name" }
        if (!entry.isDirectory) {
            require(names.add(name)) { "Capture archive contains duplicate entry: $name" }
            when (name) {
                CAPTURE_DESCRIPTOR_NAME -> descriptor = entry
                CAPTURED_WITH_INDAGIUM_NAME -> Unit
                else -> entrySizes[name] = entry.size.coerceAtLeast(0L)
            }
        }
    }
    return ZipEntryScan(descriptor, entrySizes)
}

private fun requireExtractionSpace(cacheDirectory: File, requiredBytes: Long) {
    require(cacheDirectory.usableSpace >= requiredBytes) {
        "Not enough free space to import capture (need $requiredBytes bytes, have ${cacheDirectory.usableSpace} bytes)"
    }
}

private fun readSmallFile(file: File): String {
    require(file.length() <= MAX_DESCRIPTOR_BYTES) { "Capture descriptor exceeds the size limit" }
    return file.inputStream().use { readBoundedText(it, MAX_DESCRIPTOR_BYTES) }
}

private fun readBoundedText(input: InputStream, limit: Long): String {
    val bytes = ByteArrayOutputStream()
    copyInterruptibly(LimitedInputStream(input, limit + 1), bytes)
    require(bytes.size().toLong() <= limit) { "Capture descriptor exceeds the size limit" }
    return bytes.toString(Charsets.UTF_8)
}

private fun descriptorFile(directory: File): File = File(directory, CAPTURE_DESCRIPTOR_NAME)
