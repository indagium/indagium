package com.indagium.testing.run

import com.indagium.testing.model.LaneConfig
import com.indagium.testing.model.LaneTarget
import com.indagium.testing.model.label
import com.indagium.testing.model.targetKey
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.yield

// Which lanes of a run work at the same time. Lanes are grouped by target key (the serial of an Android device, `dlt:<host>:<port>`
// or `script:<configurationId>` of a stream target): a group runs its lanes one after another (a target has one recorder and one
// screen), different groups run in parallel, and at most MAX_PARALLEL_DEVICES groups work at once; the others wait for a permit
// and show as queued. A lane is isolated from its neighbours: [runLane] must not throw (the engine turns a crash into a lane
// error), so one lane ending badly never stops another. Cancelling the run cancels every group.

/** How many different devices a run drives at once. */
const val MAX_PARALLEL_DEVICES = 4

/** The lanes grouped by target key, in the order each key first appears; each group keeps its lanes' order. */
internal fun groupLanesByTarget(lanes: List<LaneConfig>): List<List<LaneConfig>> = lanes.groupBy { it.targetKey }.values.toList()

/**
 * Runs [runLane] for every lane: groups in parallel (at most [maxParallel] at a time), a group's lanes sequentially. A group of stream
 * lanes first takes [streamPermit] (when given), so only one stream target is driven at a time, and waits for it without holding one of
 * the [maxParallel] slots: an Android lane is never held up by it.
 */
internal suspend fun runLaneGroups(
    lanes: List<LaneConfig>,
    maxParallel: Int,
    streamPermit: Semaphore? = null,
    runLane: suspend (LaneConfig) -> Unit,
) {
    val permits = Semaphore(maxParallel.coerceAtLeast(1))
    coroutineScope {
        for (group in groupLanesByTarget(lanes)) {
            if (streamPermit != null && group.first().target is LaneTarget.Stream) {
                // Started in place so the groups queue for the permit in lane order (the semaphore is first come, first served).
                launch(start = CoroutineStart.UNDISPATCHED) {
                    streamPermit.acquire()
                    try {
                        yield() // The lane itself runs on the scope's dispatcher, not on the caller that is still launching groups.
                        permits.withPermit { for (lane in group) runLane(lane) }
                    } finally {
                        streamPermit.release()
                    }
                }
            } else {
                launch { permits.withPermit { for (lane in group) runLane(lane) } }
            }
        }
    }
}

private fun LaneConfig.sharedTargetName(): String = when (target) {
    is LaneTarget.AndroidDevice -> "device $deviceSerial"
    is LaneTarget.Stream -> "target ${target.label()}"
}

/** Lanes that share a target, and a target count over the cap, as sentences for the run's warnings and the run dialog. */
internal fun deviceSharingWarnings(lanes: List<LaneConfig>, maxParallel: Int = MAX_PARALLEL_DEVICES): List<String> {
    val groups = groupLanesByTarget(lanes)
    val warnings = ArrayList<String>()
    for (group in groups.filter { it.size > 1 }) {
        val numbers = group.map { lane -> lanes.indexOf(lane) + 1 }
        warnings += "Lanes ${numbers.joinToString(", ")} share the ${group.first().sharedTargetName()}; they run one after another."
    }
    if (groups.size > maxParallel) {
        val noun = if (lanes.all { it.target is LaneTarget.AndroidDevice }) "devices" else "targets"
        warnings += "${groups.size} $noun are used but only $maxParallel run at the same time; the others wait for a free slot."
    }
    return warnings
}

internal const val STREAM_LANES_ONE_AT_A_TIME_WARNING = "Stream lanes run one at a time."

/** [STREAM_LANES_ONE_AT_A_TIME_WARNING] when two or more lanes drive a DLT or script target (one stream capture records at a time). */
internal fun streamLaneWarnings(lanes: List<LaneConfig>): List<String> =
    if (lanes.count { it.target is LaneTarget.Stream } >= 2) listOf(STREAM_LANES_ONE_AT_A_TIME_WARNING) else emptyList()

/**
 * Pause all: while set, lanes stop at their next step boundary (after the current step has been finished, before the next
 * one is handed out) and between cases, and carry on when it is cleared.
 */
internal class RunPauseGate {
    private val paused = MutableStateFlow(false)

    val isPaused: Boolean get() = paused.value

    fun setPaused(value: Boolean) {
        paused.value = value
    }

    /** Returns at once unless paused; then suspends (cancellably) until resumed. */
    suspend fun awaitResumed() {
        if (paused.value) paused.first { !it }
    }
}
