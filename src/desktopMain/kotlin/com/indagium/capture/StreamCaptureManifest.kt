package com.indagium.capture

import com.indagium.utils.readTextShared
import com.indagium.utils.writeFileAtomically
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

enum class StreamCaptureKind { DLT_TCP, SCRIPT }

enum class StreamCaptureState { RECORDING, STOPPED }

private const val MANIFEST_FORMAT = "indagium-stream-capture"
private const val MANIFEST_VERSION = 1L
private const val MANIFEST_SUFFIX = ".capture.json"

/**
 * The sidecar file beside a DLT or script recording (`<recording>.capture.json`): what the recording is, the
 * log format profile it was captured with, and where its companion files are. It lets a recording be saved
 * again after an app restart without any autosave token.
 *
 * It never names the script path, the interpreter, a parameter or the environment; the DLT endpoint is allowed.
 */
data class StreamCaptureManifest(
    val kind: StreamCaptureKind,
    val title: String,
    /** `host:port` for [StreamCaptureKind.DLT_TCP]; null for scripts. */
    val endpoint: String? = null,
    /** `logFormatProfileJson(profile)`: the pinned profile snapshot. */
    val profileJson: String,
    /** The log file's name; the manifest sits beside it. */
    val recordingFileName: String,
    val startedEpochMs: Long,
    val endedEpochMs: Long? = null,
    val state: StreamCaptureState = StreamCaptureState.RECORDING,
    /** Set at stop when the `.line-timing` file exists. */
    val lineTimingFileName: String? = null,
    /** Set at stop when a video was saved. */
    val videoFileName: String? = null,
    val videoStartEpochMs: Long? = null,
    /** "Since last save" cursor; used from a later phase, always null for now. */
    val saveCursorEpochMs: Long? = null,
) {
    /** Writes this manifest to [file] atomically. Throws [IOException] like [writeFileAtomically]. */
    fun write(file: File) = writeFileAtomically(file) { it.write(toJson().toString()) }

    internal fun toJson(): JsonObject = buildJsonObject {
        put("format", MANIFEST_FORMAT)
        put("version", MANIFEST_VERSION)
        put("kind", kind.name)
        put("title", title)
        endpoint?.let { put("endpoint", it) }
        put("profileJson", profileJson)
        put("recordingFileName", recordingFileName)
        put("startedEpochMs", startedEpochMs)
        endedEpochMs?.let { put("endedEpochMs", it) }
        put("state", state.name)
        lineTimingFileName?.let { put("lineTimingFileName", it) }
        videoFileName?.let { put("videoFileName", it) }
        videoStartEpochMs?.let { put("videoStartEpochMs", it) }
        saveCursorEpochMs?.let { put("saveCursorEpochMs", it) }
    }

    companion object {
        /** The manifest that sits beside [recording]. */
        internal fun fileFor(recording: File): File = recording.resolveSibling("${recording.name}$MANIFEST_SUFFIX")

        /** Null when [file] is missing, unreadable, another format or version, or lacks a required field. Never throws. */
        internal fun read(file: File): StreamCaptureManifest? {
            if (!file.isFile) return null
            return try {
                fromJson(Json.parseToJsonElement(readTextShared(file)))
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** Throws [IllegalArgumentException] for another format or version, or a missing or invalid required field. */
        private fun fromJson(element: JsonElement): StreamCaptureManifest {
            val obj = requireNotNull(element as? JsonObject) { "Not a JSON object" }
            require(obj.text("format") == MANIFEST_FORMAT && obj.number("version") == MANIFEST_VERSION) { "Not a version 1 manifest" }
            return StreamCaptureManifest(
                kind = requireNotNull(enumValue<StreamCaptureKind>(obj.text("kind"))) { "Missing kind" },
                title = requireNotNull(obj.text("title")) { "Missing title" },
                endpoint = obj.text("endpoint"),
                profileJson = requireNotNull(obj.text("profileJson")) { "Missing profileJson" },
                recordingFileName = requireNotNull(obj.text("recordingFileName")) { "Missing recordingFileName" },
                startedEpochMs = requireNotNull(obj.number("startedEpochMs")) { "Missing startedEpochMs" },
                endedEpochMs = obj.number("endedEpochMs"),
                state = if ("state" in obj) {
                    requireNotNull(enumValue<StreamCaptureState>(obj.text("state"))) { "Invalid state" }
                } else {
                    StreamCaptureState.RECORDING
                },
                lineTimingFileName = obj.text("lineTimingFileName"),
                videoFileName = obj.text("videoFileName"),
                videoStartEpochMs = obj.number("videoStartEpochMs"),
                saveCursorEpochMs = obj.number("saveCursorEpochMs"),
            )
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        private fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

        private inline fun <reified E : Enum<E>> enumValue(name: String?): E? = enumValues<E>().firstOrNull { it.name == name }
    }
}
