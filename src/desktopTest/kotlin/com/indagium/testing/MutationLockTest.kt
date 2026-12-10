package com.indagium.testing

import com.indagium.testing.run.withLockWithin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The stream lane's device-mutation lock is taken for a bounded time and never left held, however the call ends. */
class MutationLockTest {
    @Test
    fun aCallerCancelledAsItTakesTheLockNeverLeavesItHeld() = runBlocking {
        val lock = Mutex()
        repeat(ITERATIONS) { iteration ->
            lock.lock()
            val caller = launch(Dispatchers.Default) { lock.withLockWithin(5_000L) { yield() } }
            yield()
            // The lock is handed to the waiting caller while it is being cancelled.
            launch(Dispatchers.Default) { caller.cancel() }
            lock.unlock()
            caller.join()
            assertFalse(lock.isLocked, "the lock was left held after iteration $iteration")
        }
    }

    @Test
    fun aLockStillHeldAtTheTimeoutRunsTheBlockWithoutItAndLeavesTheHoldersLockAlone() = runBlocking {
        val lock = Mutex()
        lock.lock()
        val ran = lock.withLockWithin(50L) { "ran" }
        assertEquals("ran", ran)
        assertTrue(lock.isLocked, "the holder still holds it")
        lock.unlock()
    }

    @Test
    fun aFailingBlockReleasesTheLock() = runBlocking {
        val lock = Mutex()
        assertFailsWith<IllegalStateException> { lock.withLockWithin(1_000L) { error("failed") } }
        assertFalse(lock.isLocked)
    }

    private companion object {
        const val ITERATIONS = 2_000
    }
}
