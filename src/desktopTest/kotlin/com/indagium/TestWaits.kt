package com.indagium

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

/** Long enough for a loaded CI runner. A wait returns as soon as its condition holds, so only a failing test takes this long. */
private const val DEFAULT_TEST_WAIT_MS = 30_000L
private const val TEST_POLL_MS = 10L

/** Blocks until [condition] holds and fails the test when it does not hold within [timeoutMs]. */
internal fun waitUntil(timeoutMs: Long = DEFAULT_TEST_WAIT_MS, condition: () -> Boolean) =
    waitUntil("the condition", timeoutMs, condition = condition)

/** As above; [what] names the awaited state in the failure message, and [pollMs] is for a state that shows only briefly. */
internal fun waitUntil(what: String, timeoutMs: Long = DEFAULT_TEST_WAIT_MS, pollMs: Long = TEST_POLL_MS, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (!condition()) {
        if (System.nanoTime() >= deadline) {
            // One more look: a thread that was paused past the deadline does not fail a condition that holds by now.
            assertTrue(condition(), "Timed out after $timeoutMs ms waiting for: $what")
            return
        }
        Thread.sleep(pollMs)
    }
}

/** [waitUntil] for a test coroutine: it suspends between looks, so other coroutines on the same thread go on. */
internal suspend fun awaitUntil(what: String = "the condition", timeoutMs: Long = DEFAULT_TEST_WAIT_MS, condition: () -> Boolean) {
    withTimeoutOrNull(timeoutMs) { while (!condition()) delay(TEST_POLL_MS) }
    assertTrue(condition(), "Timed out after $timeoutMs ms waiting for: $what")
}
