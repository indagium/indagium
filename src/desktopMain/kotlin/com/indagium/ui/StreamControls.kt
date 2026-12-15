package com.indagium.ui

import androidx.compose.runtime.mutableStateMapOf
import com.indagium.capture.ControlCommandOutcome
import com.indagium.capture.ControlCommandRunner
import com.indagium.capture.ScriptControl
import com.indagium.capture.ScriptControlAction
import com.indagium.capture.ScriptControlCapabilities
import com.indagium.capture.ScriptControlConfiguration
import com.indagium.capture.ScriptControlFailure
import com.indagium.capture.ScriptControlResult
import com.indagium.capture.processBuilderArguments
import com.indagium.capture.scriptControlErrorText
import com.indagium.testing.script.HostCommandSpec
import com.indagium.testing.script.ProcessBuilderHostCommandRunner
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * The production [ControlCommandRunner]: the test-suite feature's host command runner (bounded, cancellable, descendants killed),
 * adapted here in the ui package so the capture package never imports the testing package.
 */
internal fun hostControlCommandRunner(): ControlCommandRunner {
    val runner = ProcessBuilderHostCommandRunner()
    return ControlCommandRunner { argv, workingDirectory, timeoutMs, outputCapBytes ->
        val result = runner.run(
            HostCommandSpec(processBuilderArguments(argv), workingDirectory, timeoutMs = timeoutMs, outputCapBytes = outputCapBytes),
        )
        ControlCommandOutcome(result.exitCode, result.stdoutText(), result.stderrText(), result.timedOut, result.truncated)
    }
}

/**
 * What the Video tile and the AI tools know about a running DLT or script capture's control script. [capabilities] is null until
 * `describe` has answered ([describing]) or when it failed ([error]). [lastError] is the newest failed action, cleared by the next
 * success; [busy] is true while actions are queued or running.
 */
internal data class StreamControlState(
    val configurationName: String,
    val capabilities: ScriptControlCapabilities? = null,
    val describing: Boolean = true,
    val error: String? = null,
    val busy: Boolean = false,
    val lastError: String? = null,
    // What the script itself wrote about [error] / [lastError]: shown to a person, given to an AI only as untrusted data.
    val errorOutput: String? = null,
    val lastErrorOutput: String? = null,
) {
    /** [error] as a person is shown it, with what the script wrote. */
    val shownError: String? get() = error?.let { scriptControlErrorText(it, errorOutput) }

    /** [lastError] as a person is shown it, with what the script wrote. */
    val shownLastError: String? get() = lastError?.let { scriptControlErrorText(it, lastErrorOutput) }

    /** True when the script answered `describe` and offers at least one action: the tile may show its controls. */
    val available: Boolean get() = capabilities != null
}

/**
 * The control scripts of the stream captures that are live, by tab id, and what the tile shows for each. Owned by [AppState]
 * (one instance), which passes its `stateLock` so the observable map is written under the same lock as `liveStreamVideos`. A control
 * lives exactly as long as its capture: [remove] runs at Stop, tab close and app close, and kills whatever the script is doing.
 *
 * Nothing here waits: every send returns at once, and the script's answer arrives on the control's own lane thread.
 */
internal class StreamControls(private val lock: Any, private val onRemoved: (String) -> Unit = {}) {
    private val states = mutableStateMapOf<String, StreamControlState>()
    private val runners = ConcurrentHashMap<String, ScriptControl>()

    fun state(tabId: String): StreamControlState? = states[tabId]

    /** The running control of [tabId], for the AI tools; null when the capture has none or it has stopped. */
    fun runner(tabId: String): ScriptControl? = runners[tabId]

    /**
     * Starts [configuration]'s control for [tabId] and runs `describe` in the background. [onDescribed] gets null when it worked, else the
     * message (it runs on the control's lane thread). Returns false when the tab already has a control.
     */
    fun start(tabId: String, configuration: ScriptControlConfiguration, onDescribed: (String?) -> Unit): Boolean {
        val control = ScriptControl(configuration, hostControlCommandRunner(), onPendingChanged = { count -> update(tabId) { it.copy(busy = count > 0) } })
        val added = synchronized(lock) {
            (runners.putIfAbsent(tabId, control) == null).also { if (it) states[tabId] = StreamControlState(configuration.name) }
        }
        if (!added) {
            control.close()
            return false
        }
        control.describe().thenAccept { outcome ->
            val failure = outcome.exceptionOrNull()
            val output = (failure as? ScriptControlFailure)?.scriptOutput
            update(tabId) { it.copy(capabilities = outcome.getOrNull(), describing = false, error = failure?.message, errorOutput = output) }
            onDescribed(failure?.let { scriptControlErrorText(it.message.orEmpty(), output) })
        }
        return true
    }

    /**
     * A tap at a position of the control script's screen. [stillValid] (see [ScriptControl.tap]) is asked now and again when its turn
     * comes: a gesture read from a picture that is no longer the screen is refused with its reason.
     */
    fun tap(tabId: String, x: Int, y: Int, stillValid: (() -> String?)? = null): Boolean {
        stillValid?.invoke()?.let { return refuse(tabId, it) }
        return send(tabId, ScriptControlAction.TAP) { it.tap(x, y, stillValid) }
    }

    fun swipe(tabId: String, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, stillValid: (() -> String?)? = null): Boolean {
        stillValid?.invoke()?.let { return refuse(tabId, it) }
        return send(tabId, ScriptControlAction.SWIPE) { it.swipe(x1, y1, x2, y2, durationMs, stillValid) }
    }

    fun key(tabId: String, name: String): Boolean {
        val declared = state(tabId)?.capabilities?.keys.orEmpty()
        if (name !in declared) return refuse(tabId, "The control script does not declare the key $name.")
        return send(tabId, ScriptControlAction.KEY) { it.key(name) }
    }

    fun text(tabId: String, text: String) = send(tabId, ScriptControlAction.TEXT) { it.text(text) }

    /**
     * Submits one action when the script declared it. Returns false when it was refused before reaching the script (no control, no such
     * action); the reason is then in [StreamControlState.lastError].
     */
    fun send(tabId: String, action: ScriptControlAction, submit: (ScriptControl) -> CompletableFuture<ScriptControlResult>): Boolean {
        if (runners[tabId] == null) return false
        if (state(tabId)?.capabilities?.supports(action) != true) {
            return refuse(tabId, "The control script does not offer ${action.wireName}.")
        }
        dispatch(tabId, action, submit)
        return true
    }

    /** Waits up to [timeoutMs] until [tabId]'s control runs nothing (see [ScriptControl.awaitIdle]); true at once without a control. */
    fun awaitIdle(tabId: String, timeoutMs: Long): Boolean = runners[tabId]?.awaitIdle(timeoutMs) ?: true

    /**
     * Submits one action like [send] and returns its outcome as a future (never failing): an action that is refused before reaching the script
     * (no control, not offered) completes at once with the reason. The result also lands in [StreamControlState.lastError], so the tile shows
     * what the AI's actions did.
     */
    fun dispatch(
        tabId: String,
        action: ScriptControlAction,
        submit: (ScriptControl) -> CompletableFuture<ScriptControlResult>,
    ): CompletableFuture<ScriptControlResult> {
        val control = runners[tabId]
            ?: return CompletableFuture.completedFuture(ScriptControlResult("This capture has no running control script."))
        if (state(tabId)?.capabilities?.supports(action) != true) {
            refuse(tabId, "The control script does not offer ${action.wireName}.")
            return CompletableFuture.completedFuture(ScriptControlResult("The control script does not offer ${action.wireName}."))
        }
        return submit(control).also { future ->
            future.thenAccept { result -> update(tabId) { it.copy(lastError = result.error, lastErrorOutput = result.errorOutput) } }
        }
    }

    private fun refuse(tabId: String, message: String): Boolean {
        update(tabId) { it.copy(lastError = message, lastErrorOutput = null) }
        return false
    }

    /** Stops the control of [tabId] and drops its state. A late answer from the killed script finds nothing to update. */
    fun remove(tabId: String) {
        val control = synchronized(lock) {
            states.remove(tabId)
            runners.remove(tabId)
        }
        control?.close()
        onRemoved(tabId)
    }

    fun clear() {
        val removed = synchronized(lock) {
            states.clear()
            runners.toMap().also { runners.clear() }
        }
        removed.values.forEach(ScriptControl::close)
        removed.keys.forEach(onRemoved)
    }

    private fun update(tabId: String, change: (StreamControlState) -> StreamControlState) {
        synchronized(lock) {
            val current = states[tabId] ?: return
            states[tabId] = change(current)
        }
    }
}
