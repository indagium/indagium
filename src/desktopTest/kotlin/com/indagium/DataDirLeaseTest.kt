package com.indagium

import com.indagium.singleinstance.DataDirLease
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Child-process entry: takes the lease on args[0], prints READY, then holds it until its stdin closes. */
object DataDirLeaseHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val lease = DataDirLease.tryAcquire(File(args[0]))
        println(if (lease != null && lease.isExclusive) "READY" else "FAILED")
        System.out.flush()
        // Blocks until the parent closes/kills us; the test also destroys this process unconditionally.
        runCatching { System.`in`.read() }
        lease?.close()
    }
}

/** Child-process entry: tries the lease on args[0] once and prints ACQUIRED or HELD. */
object DataDirLeaseProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val lease = DataDirLease.tryAcquire(File(args[0]))
        println(if (lease == null) "HELD" else "ACQUIRED")
        System.out.flush()
        lease?.close()
    }
}

class DataDirLeaseTest {
    private val leaseWaitSeconds = 30L

    @Test
    fun secondLeaseOnTheSameDirIsNullAndAFreshOneSucceedsAfterClose() {
        val dir = createTempDirectory("lease-same-jvm").toFile()
        try {
            val first = DataDirLease.tryAcquire(dir)
            assertNotNull(first)
            assertTrue(first.isExclusive)
            assertNull(DataDirLease.tryAcquire(dir), "a second lease while the first is held must be refused")
            assertNull(DataDirLease.tryAcquire(dir), "and stay refused, not flip after one failed attempt")
            first.close()
            first.close() // idempotent
            val third = DataDirLease.tryAcquire(dir)
            assertNotNull(third, "once the first lease is closed the folder can be leased again")
            third.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aRefusedSecondAttemptInThisJvmLeavesTheFirstLeaseHeldForOtherProcesses() {
        val dir = createTempDirectory("lease-second-attempt").toFile()
        try {
            val first = assertNotNull(DataDirLease.tryAcquire(dir))
            assertNull(DataDirLease.tryAcquire(dir))
            // On POSIX systems closing any descriptor of the lock file drops the process's lock: the refused attempt must not have opened one.
            assertTrue(probeFromAnotherProcess(dir) == "HELD", "another process must still find the lease held")
            first.close()
            assertTrue(probeFromAnotherProcess(dir) == "ACQUIRED")
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun probeFromAnotherProcess(dir: File): String? {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val child = ProcessBuilder(java, "-Xmx64m", "-cp", System.getProperty("java.class.path"), DataDirLeaseProbe::class.java.name, dir.absolutePath)
            .redirectErrorStream(true).start()
        try {
            return readLineWithTimeout(child, leaseWaitSeconds)
        } finally {
            child.destroyForcibly()
            child.waitFor(leaseWaitSeconds, TimeUnit.SECONDS)
        }
    }

    @Test
    fun leasesOnDifferentDirsDoNotCollide() {
        val a = createTempDirectory("lease-a").toFile()
        val b = createTempDirectory("lease-b").toFile()
        try {
            val first = DataDirLease.tryAcquire(a)
            val second = DataDirLease.tryAcquire(b)
            assertNotNull(first)
            assertNotNull(second)
            first.close()
            second.close()
        } finally {
            a.deleteRecursively()
            b.deleteRecursively()
        }
    }

    @Test
    fun leaseHeldByAnotherProcessIsRefusedAndFreedWhenThatProcessDies() {
        val dir = createTempDirectory("lease-child").toFile()
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val child = ProcessBuilder(
            java,
            "-Xmx64m",
            "-cp",
            System.getProperty("java.class.path"),
            DataDirLeaseHolder::class.java.name,
            dir.absolutePath,
        ).redirectErrorStream(true).start()
        try {
            val firstLine = readLineWithTimeout(child, leaseWaitSeconds)
            assertTrue(firstLine == "READY", "child JVM did not take the lease, it said: $firstLine")
            // FileLock is per-process on the JVM, so only a real second process proves the cross-process case.
            assertNull(DataDirLease.tryAcquire(dir), "the lease held by another process must refuse this one")
            child.destroyForcibly()
            assertTrue(child.waitFor(leaseWaitSeconds, TimeUnit.SECONDS), "child JVM did not die")
            val after = DataDirLease.tryAcquire(dir)
            assertNotNull(after, "the OS releases a dead process's lock, so the folder is leasable again")
            after.close()
        } finally {
            child.destroyForcibly()
            child.waitFor(leaseWaitSeconds, TimeUnit.SECONDS)
            dir.deleteRecursively()
        }
    }

    @Test
    fun unusableLockFileDegradesToWritableNotToBlocked() {
        val parent = createTempDirectory("lease-unusable").toFile()
        try {
            // A regular file where the folder should be: the lock file cannot even be created.
            val notADir = File(parent, "blocked").apply { writeText("x") }
            val lease = DataDirLease.tryAcquire(notADir)
            assertNotNull(lease, "a lock-file problem must never take saving away")
            assertFalse(lease.isExclusive)
            lease.close()
        } finally {
            parent.deleteRecursively()
        }
    }

    private fun readLineWithTimeout(child: Process, seconds: Long): String? {
        val result = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val reader = Thread { result.set(runCatching { child.inputStream.bufferedReader().readLine() }.getOrNull()) }
        reader.isDaemon = true
        reader.start()
        reader.join(TimeUnit.SECONDS.toMillis(seconds))
        return result.get()
    }
}
