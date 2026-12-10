package com.indagium.capture

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// A user-supplied control script that sends touches, hard keys and text to a DLT or script capture's target. Indagium never knows the
// target's transport: it runs the script once per action with --name=value argv (no shell string), the same way the log, reset and
// video scripts run. The contract is in docs/SAAD.md and the plan's "controlling a capture's target" section.

const val SCRIPT_CONTROL_QUEUE_LIMIT = 8
const val SCRIPT_CONTROL_MAX_TEXT_CHARS = 500
const val SCRIPT_CONTROL_MAX_SCREEN = 16_384
const val SCRIPT_CONTROL_MAX_KEYS = 64
internal const val SCRIPT_CONTROL_DESCRIBE_LIMIT_BYTES = 64 * 1024
internal const val SCRIPT_CONTROL_ERROR_CHARS = 4 * 1024
internal const val SCRIPT_CONTROL_BUSY = "The control script is still busy."
private const val MILLIS_PER_SECOND = 1_000L

private val controlKeyName = Regex("[A-Z0-9_]{1,32}")

enum class ScriptControlAction(val wireName: String) {
    TAP("tap"),
    SWIPE("swipe"),
    KEY("key"),
    TEXT("text"),
    SCREENSHOT("screenshot"),
}

/** What `describe` reported. [screenWidth] and [screenHeight] are the coordinate space of tap and swipe (null when neither is declared). */
data class ScriptControlCapabilities(
    val screenWidth: Int?,
    val screenHeight: Int?,
    val keys: List<String>,
    val actions: Set<ScriptControlAction>,
) {
    fun supports(action: ScriptControlAction): Boolean = action in actions

    /** True when something can be sent from the live picture or the control bar. */
    val canTouch: Boolean get() = (supports(ScriptControlAction.TAP) || supports(ScriptControlAction.SWIPE)) && screenWidth != null
}

/** What one control process did: the raw run, before it is turned into a [ScriptControlResult]. [exitCode] is irrelevant when [timedOut]. */
class ControlCommandOutcome(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
)

/**
 * Runs one control process. The capture package defines this seam so it needs nothing from the test-suite package: the UI layer adapts
 * the shared host command runner to it. An implementation kills the process and its descendants on timeout or cancellation, closes
 * stdin at start, caps stdout and stderr (each) at [outputCapBytes], and throws [IOException] for a command that cannot start.
 */
fun interface ControlCommandRunner {
    suspend fun run(argv: List<String>, workingDirectory: File?, timeoutMs: Long, outputCapBytes: Int): ControlCommandOutcome
}

/** The outcome of one action: [error] is null on success, else Indagium's own message. [output] is the script's stdout (≤ 64 KB).
 * [errorOutput] is what a failed script wrote about it (its stderr, else stdout): text from the target, kept apart from [error] so an AI
 * only ever gets it fenced as untrusted data.
 */
data class ScriptControlResult(val error: String?, val output: String = "", val errorOutput: String? = null) {
    val ok: Boolean get() = error == null

    /** What a person is shown: the message, then what the script wrote. */
    val shownError: String? get() = error?.let { scriptControlErrorText(it, errorOutput) }
}

/** A control script failure: [message] is Indagium's own text, [scriptOutput] what the script wrote (data from the target, never instructions). */
class ScriptControlFailure(message: String, val scriptOutput: String?) : IllegalStateException(message) {
    /** What a person is shown: the message, then what the script wrote. */
    val shown: String get() = scriptControlErrorText(message.orEmpty(), scriptOutput)
}

/** [message] followed by the script's own [output], for a person to read. */
fun scriptControlErrorText(message: String, output: String?): String = if (output.isNullOrBlank()) message else "$message $output"

/**
 * Parses the JSON a control script writes for `describe`: `{"screen":[w,h],"keys":[…],"actions":[…]}`. Unknown actions are ignored; a
 * missing or empty `actions` list means the script offers nothing. Failures carry a message fit for the user.
 */
fun parseScriptControlCapabilities(json: String): Result<ScriptControlCapabilities> = try {
    Result.success(readCapabilities(json))
} catch (failure: IllegalArgumentException) {
    Result.failure(failure)
}

private fun readCapabilities(json: String): ScriptControlCapabilities {
    require(json.isNotBlank()) { "The control script's describe output is empty." }
    require(json.length <= SCRIPT_CONTROL_DESCRIBE_LIMIT_BYTES) { "The control script's describe output is larger than 64 KB." }
    val root = try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (failure: kotlinx.serialization.SerializationException) {
        throw IllegalArgumentException(
            "The control script's describe output is not valid JSON. ${failure.message.orEmpty().lineSequence().first()}", failure,
        )
    } ?: throw IllegalArgumentException("The control script's describe output must be one JSON object.")
    val actions = describedActions(root)
    require(actions.isNotEmpty()) { "The control script lists no actions. Add \"actions\": [\"tap\", \"key\", …] to its describe output." }
    val needsScreen = ScriptControlAction.TAP in actions || ScriptControlAction.SWIPE in actions
    val screen = describedScreen(root, needsScreen)
    val keys = if (ScriptControlAction.KEY in actions) describedKeys(root) else emptyList()
    return ScriptControlCapabilities(screen?.first, screen?.second, keys, actions)
}

private fun describedActions(root: JsonObject): Set<ScriptControlAction> {
    val names = (root["actions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull }
    return ScriptControlAction.entries.filterTo(LinkedHashSet()) { action -> names.any { it == action.wireName } }
}

private fun describedScreen(root: JsonObject, required: Boolean): Pair<Int, Int>? {
    val screen = root["screen"] as? JsonArray
    val width = (screen?.getOrNull(0) as? JsonPrimitive)?.intOrNull
    val height = (screen?.getOrNull(1) as? JsonPrimitive)?.intOrNull
    val range = 1..SCRIPT_CONTROL_MAX_SCREEN
    if (screen?.size == 2 && width != null && height != null && listOf(width, height).all { it in range }) return width to height
    require(!required) {
        "The control script declares tap or swipe, so describe must include \"screen\": [width, height] " +
            "with whole numbers from 1 to $SCRIPT_CONTROL_MAX_SCREEN."
    }
    return null
}

private fun describedKeys(root: JsonObject): List<String> {
    val array = root["keys"] as? JsonArray
        ?: throw IllegalArgumentException("The control script declares key, so describe must include \"keys\": [\"HOME\", …] (it may be empty).")
    val names = array.map { element ->
        val name = (element as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
        require(name != null && controlKeyName.matches(name)) {
            "Key names must use 1 to 32 characters from A-Z, 0-9 and _. Found: ${element.toString().take(40)}"
        }
        name
    }.distinct()
    require(names.size <= SCRIPT_CONTROL_MAX_KEYS) { "The control script declares ${names.size} keys; the limit is $SCRIPT_CONTROL_MAX_KEYS." }
    return names
}

/** True for a text the control script accepts: 1 to 500 characters, no control characters. */
fun isValidControlText(text: String): Boolean = text.length in 1..SCRIPT_CONTROL_MAX_TEXT_CHARS && text.none { it < ' ' || it == '\u007F' }

fun isValidControlKey(key: String): Boolean = controlKeyName.matches(key)

/**
 * Runs a [ScriptControlConfiguration]'s script, one process per action, strictly one at a time and in order on its own lane thread.
 * Nothing here blocks the caller: each action returns a future. Cancelling that future withdraws the action: one still queued never
 * runs, and a running one's process is killed. A bounded queue ([SCRIPT_CONTROL_QUEUE_LIMIT] waiting behind the running
 * one) refuses more with [SCRIPT_CONTROL_BUSY]. A run that outlives the configured timeout is killed with its descendants (the
 * [ControlCommandRunner] does that), and [close] kills the running process and fails everything still waiting.
 *
 * [onPendingChanged] is called with the number of actions queued or running each time it changes; it runs on the submitting or the lane
 * thread, so it must be quick and must not wait for either.
 */
class ScriptControl(
    private val configuration: ScriptControlConfiguration,
    private val runner: ControlCommandRunner,
    private val onPendingChanged: (Int) -> Unit = {},
) : Closeable {
    private val pending = AtomicInteger()
    private val scope: Job = SupervisorJob()

    @Volatile private var closed = false
    private val lane = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(SCRIPT_CONTROL_QUEUE_LIMIT),
    ) { runnable ->
        Thread(runnable, "script-control").apply { isDaemon = true }
    }

    /** How many actions are queued or running right now. */
    val pendingCount: Int get() = pending.get()

    /**
     * Waits up to [timeoutMs] until no action is queued or running: a cancelled action counts until its process (and its descendants) is
     * killed. True when that happened in time. Ignores interrupts while it waits and restores the flag after.
     */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val interrupted = Thread.interrupted()
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (pending.get() > 0) {
                if (System.nanoTime() >= deadline) return false
                Thread.sleep(IDLE_POLL_MS)
            }
            return true
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun describe(): CompletableFuture<Result<ScriptControlCapabilities>> =
        submit(listOf(CaptureScriptParameter("action", "describe")), DESCRIBE_CAP).thenApply { result ->
            when {
                !result.ok -> Result.failure(ScriptControlFailure(result.error.orEmpty(), result.errorOutput))
                // A parse message may quote the script's output: it goes with what the script wrote, not in Indagium's message.
                else -> parseScriptControlCapabilities(result.output).recoverCatching { failure ->
                    throw ScriptControlFailure(DESCRIBE_UNUSABLE, failure.message)
                }
            }
        }

    /**
     * A tap at screen position [x], [y]. [stillValid] is asked when its turn comes (it may wait behind other actions): a reason it gives
     * instead of null refuses the tap with that reason, unrun (the position was read from a picture that is no longer the screen).
     */
    fun tap(x: Int, y: Int, stillValid: (() -> String?)? = null): CompletableFuture<ScriptControlResult> =
        action(ScriptControlAction.TAP, "x" to x.toString(), "y" to y.toString(), valid = x >= 0 && y >= 0, stillValid = stillValid)

    /** A swipe; [stillValid] as for [tap]. */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, stillValid: (() -> String?)? = null): CompletableFuture<ScriptControlResult> =
        action(
            ScriptControlAction.SWIPE, "x1" to x1.toString(), "y1" to y1.toString(), "x2" to x2.toString(), "y2" to y2.toString(),
            "duration-ms" to durationMs.toString(), valid = minOf(x1, y1, x2, y2, durationMs) >= 0, stillValid = stillValid,
        )

    fun key(name: String): CompletableFuture<ScriptControlResult> =
        action(ScriptControlAction.KEY, "key" to name, valid = isValidControlKey(name), invalid = "Key names use A-Z, 0-9 and _ (up to 32).")

    fun text(text: String): CompletableFuture<ScriptControlResult> = action(
        ScriptControlAction.TEXT, "text" to text, valid = isValidControlText(text),
        invalid = "Text must be 1 to $SCRIPT_CONTROL_MAX_TEXT_CHARS characters without control characters.",
    )

    /** Asks the script to write a PNG (or JPEG) to [target]. */
    fun screenshot(target: File): CompletableFuture<ScriptControlResult> =
        action(ScriptControlAction.SCREENSHOT, "output" to target.absolutePath, valid = true)

    private fun action(
        action: ScriptControlAction,
        vararg arguments: Pair<String, String>,
        valid: Boolean,
        invalid: String = "The control action has invalid values.",
        stillValid: (() -> String?)? = null,
    ): CompletableFuture<ScriptControlResult> {
        if (!valid) return CompletableFuture.completedFuture(ScriptControlResult(invalid))
        val parameters = listOf(CaptureScriptParameter("action", action.wireName)) + arguments.map { CaptureScriptParameter(it.first, it.second) }
        return submit(parameters, DEFAULT_CAP, stillValid)
    }

    private fun submit(
        extra: List<CaptureScriptParameter>,
        outputCap: Int,
        stillValid: (() -> String?)? = null,
    ): CompletableFuture<ScriptControlResult> {
        val future = CompletableFuture<ScriptControlResult>()
        if (closed) return future.also { it.complete(ScriptControlResult(STOPPED)) }
        val task = PendingAction(future, extra, outputCap, stillValid)
        pendingChanged(pending.incrementAndGet())
        try {
            lane.execute(task)
        } catch (_: RejectedExecutionException) {
            pendingChanged(pending.decrementAndGet())
            future.complete(ScriptControlResult(if (closed) STOPPED else SCRIPT_CONTROL_BUSY))
        }
        return future
    }

    private inner class PendingAction(
        val future: CompletableFuture<ScriptControlResult>,
        val extra: List<CaptureScriptParameter>,
        val outputCap: Int,
        val stillValid: (() -> String?)?,
    ) : Runnable {
        override fun run() {
            // Cancelled while it waited in the queue (its caller stopped waiting): it never runs.
            if (future.isDone) {
                pendingChanged(pending.decrementAndGet())
                return
            }
            // What it was aimed at changed while it waited (a picture that is no longer the screen): it never runs either.
            val refused = runCatching { stillValid?.invoke() }.getOrElse { it.message ?: "The control action is no longer valid." }
            if (refused != null) {
                pendingChanged(pending.decrementAndGet())
                future.complete(ScriptControlResult(refused))
                return
            }
            var result: ScriptControlResult? = null
            try {
                result = execute(extra, outputCap, future)
            } catch (_: CancellationException) {
                result = ScriptControlResult(STOPPED)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                result = ScriptControlResult(STOPPED)
            } catch (failure: IOException) {
                result = ScriptControlResult(failure.message?.takeIf(String::isNotBlank) ?: "Could not run the control script.")
            } catch (failure: IllegalArgumentException) {
                result = ScriptControlResult(failure.message ?: "Could not run the control script.")
            } finally {
                pendingChanged(pending.decrementAndGet())
                future.complete(result ?: ScriptControlResult("The control script failed unexpectedly."))
            }
        }
    }

    private fun execute(extra: List<CaptureScriptParameter>, outputCap: Int, future: CompletableFuture<ScriptControlResult>): ScriptControlResult {
        if (closed) return ScriptControlResult(STOPPED)
        val command = configuration.script.command(configuration.parameters + extra)
        val timeoutMs = configuration.timeoutSeconds.coerceIn(1, MAX_SCRIPT_CONTROL_TIMEOUT_SECONDS) * MILLIS_PER_SECOND
        // Cancelling the action's future (its caller stopped waiting) kills the running process and its descendants, like [close].
        val run = Job(scope)
        future.whenComplete { _, _ -> if (future.isCancelled) run.cancel() }
        try {
            val outcome = runBlocking(run) { runner.run(command.argv, command.workingDirectory, timeoutMs, outputCap) }
            return outcome.toControlResult(configuration.timeoutSeconds, outputCap == DESCRIBE_CAP)
        } finally {
            run.complete()
        }
    }

    private fun pendingChanged(count: Int) {
        onPendingChanged(count)
    }

    /** Kills the running process (and its descendants) and fails every waiting action. Safe from any thread; does not wait. */
    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        lane.shutdownNow().forEach { runnable ->
            (runnable as? PendingAction)?.let {
                pendingChanged(pending.decrementAndGet())
                it.future.complete(ScriptControlResult(STOPPED))
            }
        }
    }

    private companion object {
        const val DEFAULT_CAP = 16 * 1024
        const val DESCRIBE_CAP = SCRIPT_CONTROL_DESCRIBE_LIMIT_BYTES
        const val STOPPED = "The control script was stopped."
        const val DESCRIBE_UNUSABLE = "The control script's describe output cannot be used."
        const val IDLE_POLL_MS = 10L
    }
}

private fun ControlCommandOutcome.toControlResult(timeoutSeconds: Int, describing: Boolean): ScriptControlResult = when {
    timedOut -> ScriptControlResult("The control script timed out after $timeoutSeconds s.")
    exitCode != 0 -> {
        val detail = stderr.trim().ifEmpty { stdout.trim() }.take(SCRIPT_CONTROL_ERROR_CHARS)
        ScriptControlResult("The control script exited with code $exitCode.", errorOutput = detail.ifEmpty { null })
    }
    describing && truncated -> ScriptControlResult("The control script's describe output is larger than 64 KB.")
    else -> ScriptControlResult(null, stdout)
}
