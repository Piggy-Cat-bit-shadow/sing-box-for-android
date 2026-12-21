package io.nekohasekai.sfa.uv

import io.nekohasekai.sfa.update.InstallOperationGate
import io.nekohasekai.sfa.vendor.BinderBindGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger

/**
 * u-verify concurrency attack on the two "gate" primitives.
 *
 * UpdateInstallFlow's duplicate-submit guard is check-then-act across Dispatchers.IO and the same
 * InstallOperationGate is also reached from two UpdateInstallDialog instances while the settings
 * screen is composed (MainActivity root + AppSettingsScreen). If begin() can hand out the same id
 * to two callers, both pass isCurrentOperation(id) and both may commit.
 */
class VerifyGateConcurrencyAttackTest {

    @Test
    fun concurrentBeginIdsMustStayUnique() {
        val gate = InstallOperationGate()
        val threads = 16
        val iterations = 200_000
        val start = java.util.concurrent.CountDownLatch(1)
        val ids = Collections.synchronizedList(ArrayList<Long>(threads * iterations))
        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val workers = (0 until threads).map {
            Thread {
                try {
                    start.await()
                    for (i in 0 until iterations) {
                        val id = gate.begin()
                        ids.add(id)
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }.also { it.start() }
        }
        start.countDown()
        workers.forEach { it.join() }
        assertTrue("worker error: $errors", errors.isEmpty())
        assertEquals(threads * iterations, ids.size)
        val duplicates = ids.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue(
            "InstallOperationGate.begin() handed out the SAME id to multiple callers: " +
                "${duplicates.size} duplicated ids, e.g. ${duplicates.entries.take(5)}",
            duplicates.isEmpty(),
        )
        assertEquals(threads * iterations, ids.toSet().size)
    }

    @Test
    fun concurrentBinderGateSettlesExactlyOnceAndAcceptsAtMostOneConnection() {
        val threads = 8
        val rounds = 300
        val bad = AtomicInteger(0)
        repeat(rounds) {
            val gate = BinderBindGate()
            val barrier = CyclicBarrier(threads)
            val accepted = AtomicInteger(0)
            val settledBy = AtomicInteger(0)
            val workers = (0 until threads).map { t ->
                Thread {
                    barrier.await()
                    when (t % 4) {
                        0 -> if (gate.acceptConnected() == BinderBindGate.ConnectResult.ACCEPTED) accepted.incrementAndGet()
                        1 -> if (gate.acceptConnected() == BinderBindGate.ConnectResult.ACCEPTED) accepted.incrementAndGet()
                        2 -> if (gate.fail()) settledBy.incrementAndGet()
                        else -> if (gate.cancel()) settledBy.incrementAndGet()
                    }
                }.also { it.start() }
            }
            workers.forEach { it.join() }
            if (accepted.get() > 1) bad.incrementAndGet()
            if (accepted.get() + settledBy.get() != 1) bad.incrementAndGet()
            if (accepted.get() == 1) {
                assertTrue(gate.isConnected)
                assertFalse(gate.isInvalidated)
            } else {
                assertFalse(gate.isConnected)
                assertTrue(gate.isInvalidated)
            }
        }
        assertEquals("BinderBindGate race winners were not unique", 0, bad.get())
    }
}
