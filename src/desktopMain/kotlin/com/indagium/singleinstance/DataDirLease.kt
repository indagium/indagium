package com.indagium.singleinstance

import com.indagium.debug.AppLogger
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.atomic.AtomicBoolean

private const val LEASE_FILE_NAME = "session.lock"

/**
 * The right to write the app-data folder's session (autosave.cache), held for the life of the process.
 *
 * [SingleInstance] cannot guarantee this: it is skipped on macOS (LaunchServices keeps a packaged .app
 * single, but IDE / `gradlew desktopRun` runs and `open -n` are not), and on Windows/Linux a degraded
 * handle also runs without it. Two processes sharing `autosave.cache` let the last writer win, so an
 * older window silently overwrote the newer one's settings. This lease is separate from
 * `single-instance.lock` (that one's forwarding logic stays untouched) and is taken on every platform.
 *
 * Pure JVM, no Compose/AWT, so it is headless-testable.
 */
class DataDirLease private constructor(
    private val raf: RandomAccessFile?,
    private val channel: FileChannel?,
    private val lock: FileLock?,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    /** True when the OS lock is really held; false for the degraded "writable, but unprotected" lease. */
    val isExclusive: Boolean get() = lock != null

    /** Releases the lock so another process (or a later [tryAcquire]) can take it. Idempotent. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        runCatching { raf?.close() }
    }

    companion object {
        /**
         * The lease on [baseDir], or null when it is really held elsewhere: another process, or another
         * lease in this JVM (a same-JVM second `tryLock` throws [OverlappingFileLockException]; that is the
         * same "held" answer, not an error).
         *
         * A failure to even create or open the lock file (read-only folder, odd filesystem) is NOT "held":
         * the user must never lose saving because of a lock-file problem. That case returns a lease that
         * holds nothing ([isExclusive] false, never null), after logging a warning.
         */
        fun tryAcquire(baseDir: File): DataDirLease? {
            val raf: RandomAccessFile
            val channel: FileChannel
            try {
                baseDir.mkdirs()
                raf = RandomAccessFile(File(baseDir, LEASE_FILE_NAME), "rw")
                channel = raf.channel
            } catch (e: IOException) {
                AppLogger.warn("session", "Could not open the session lock in $baseDir; this window will save normally", e)
                return DataDirLease(null, null, null)
            } catch (e: SecurityException) {
                AppLogger.warn("session", "Could not open the session lock in $baseDir; this window will save normally", e)
                return DataDirLease(null, null, null)
            }
            val lock: FileLock? = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null // held by another lease in this same JVM: treat as held elsewhere
            } catch (e: IOException) {
                // The file opened but the filesystem does not support locking (some network mounts):
                // it is not proof that anyone else holds it, so do not take saving away.
                AppLogger.warn("session", "The session lock is not supported in $baseDir; this window will save normally", e)
                runCatching { channel.close() }
                runCatching { raf.close() }
                return DataDirLease(null, null, null)
            }
            if (lock == null) {
                runCatching { channel.close() }
                runCatching { raf.close() }
                return null
            }
            return DataDirLease(raf, channel, lock)
        }
    }
}
