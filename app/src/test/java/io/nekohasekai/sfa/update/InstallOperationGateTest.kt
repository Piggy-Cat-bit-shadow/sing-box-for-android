package io.nekohasekai.sfa.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** U-06/U-08: stale download callbacks and late PackageInstaller results must be rejected. */
class InstallOperationGateTest {
    @Test
    fun anOldOperationIsStaleAfterANewOneBegins() {
        val gate = InstallOperationGate()
        val first = gate.begin()
        assertTrue(gate.isCurrent(first))
        val second = gate.begin()
        assertTrue(first != second)
        assertFalse("old download/result callback is stale", gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        assertFalse(gate.isCurrent(0L))
        assertFalse(gate.isCurrent(999L))
    }

    @Test
    fun cancellationOrDismissalInvalidatesWithoutReusingIds() {
        val gate = InstallOperationGate()
        val first = gate.begin()
        gate.invalidate()
        assertFalse(gate.isCurrent(first))
        assertFalse(gate.isCurrent(0L))
        val second = gate.begin()
        assertTrue(second > first)
        assertTrue(gate.isCurrent(second))

        gate.invalidate()
        gate.invalidate()
        val third = gate.begin()
        assertTrue(third > second)
        assertTrue(gate.isCurrent(third))
        assertFalse(gate.isCurrent(second))
    }

    @Test
    fun sixteenThreadsCallingBeginTwoHundredThousandTimesNeverShareAnId() {
        // Same attack u-verify used to break the unsynchronized gate: 16 threads x 200k begins.
        val threadCount = 16
        val perThread = 200_000
        val total = threadCount * perThread
        val gate = InstallOperationGate()
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val results = Array(threadCount) { LongArray(perThread) }
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val pool = Executors.newFixedThreadPool(threadCount)
        repeat(threadCount) { t ->
            pool.execute {
                try {
                    start.await()
                    for (i in 0 until perThread) {
                        results[t][i] = gate.begin()
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue("workers did not finish in time", done.await(120, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue("worker failed: ${failures.firstOrNull()}", failures.isEmpty())

        val all = LongArray(total)
        var offset = 0
        for (arr in results) {
            System.arraycopy(arr, 0, all, offset, arr.size)
            offset += arr.size
        }
        all.sort()
        for (i in 1 until all.size) {
            assertTrue("duplicate/regressed id ${all[i]} at $i", all[i] > all[i - 1])
        }
        assertEquals("ids must be exactly 1..total with no holes", 1L, all[0])
        assertEquals(total.toLong(), all[all.size - 1])
        assertTrue(gate.isCurrent(total.toLong()))
        assertFalse(gate.isCurrent(total.toLong() - 1))
    }

    @Test
    fun anOperationInvalidatedBeforeCommitCannotPassTheFinalCurrentCheck() {
        val gate = InstallOperationGate()
        val id = gate.begin()
        // Simulates a cancel arriving during the last cancellable preparation step.
        assertTrue(gate.isCurrent(id))
        gate.invalidate()
        var commitRan = false
        if (gate.isCurrent(id)) commitRan = true
        assertFalse("cancel must win before the commit decision", commitRan)
    }
}
