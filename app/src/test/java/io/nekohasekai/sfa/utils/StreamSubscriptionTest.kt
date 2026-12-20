package io.nekohasekai.sfa.utils

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSubscriptionTest {
    private class FakeSession(val name: String) : AutoCloseable {
        val closedByCallback = AtomicInteger(0)
        val closedByAutoCloseable = AtomicInteger(0)

        override fun close() {
            closedByAutoCloseable.incrementAndGet()
        }
    }

    private fun awaitClosed(session: FakeSession, timeoutMs: Long = 5000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (session.closedByCallback.get() > 0) return
            Thread.sleep(2)
        }
        assertEquals("late session was not closed by its owner", 1, session.closedByCallback.get())
    }

    @Test
    fun openInvalidatesPreviousSessionAndClosesLateSessionReturns() {
        val subscription = StreamSubscription<FakeSession> { it.closedByCallback.incrementAndGet() }
        val firstToken = subscription.open()
        val first = FakeSession("first")
        subscription.store(firstToken, first)
        assertTrue(subscription.isCurrent(firstToken))

        val secondToken = subscription.open()
        awaitClosed(first)
        assertFalse(subscription.isCurrent(firstToken))
        assertTrue(subscription.isCurrent(secondToken))

        val late = FakeSession("late")
        subscription.store(firstToken, late)
        awaitClosed(late)
        val second = FakeSession("second")
        subscription.store(secondToken, second)
        subscription.close()
        awaitClosed(second)
        assertFalse(subscription.isCurrent(secondToken))
    }

    @Test
    fun staleDiscardCannotClearOrCloseTheNewSession() {
        val subscription = StreamSubscription<FakeSession> { it.closedByCallback.incrementAndGet() }
        val firstToken = subscription.open()
        val first = FakeSession("first")
        subscription.store(firstToken, first)
        val secondToken = subscription.open()
        awaitClosed(first)
        val second = FakeSession("second")
        subscription.store(secondToken, second)

        var staleCallbackRan = false
        assertFalse(
            subscription.discard(firstToken) {
                staleCallbackRan = true
            },
        )
        assertFalse(staleCallbackRan)
        assertTrue(subscription.isCurrent(secondToken))
        assertEquals(0, second.closedByAutoCloseable.get())
        assertEquals(0, second.closedByCallback.get())

        var currentCallbackRan = false
        assertTrue(
            subscription.discard(secondToken) {
                currentCallbackRan = true
            },
        )
        assertTrue(currentCallbackRan)
        assertEquals(1, second.closedByAutoCloseable.get())
        assertFalse(subscription.isCurrent(secondToken))
        assertFalse(subscription.discard(secondToken))
    }

    @Test
    fun closedGenerationRejectsLateStoreAndCallbacks() {
        val subscription = StreamSubscription<FakeSession> { it.closedByCallback.incrementAndGet() }
        val token = subscription.open()
        subscription.close()
        assertFalse(subscription.isCurrent(token))
        var callbackRan = false
        assertFalse(
            subscription.discard(token) {
                callbackRan = true
            },
        )
        assertFalse(callbackRan)

        val late = FakeSession("late-after-close")
        subscription.store(token, late)
        awaitClosed(late)
    }

    @Test
    fun discardStateUpdateHoldsTheGenerationUntilTheNewOpenStarts() {
        val subscription = StreamSubscription<FakeSession> { it.closedByCallback.incrementAndGet() }
        val token = subscription.open()
        subscription.store(token, FakeSession("first"))
        val order = Collections.synchronizedList(mutableListOf<String>())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discardDone = CountDownLatch(1)
        val discardThread =
            thread(name = "discard") {
                subscription.discard(token) {
                    order.add("discard-state")
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    order.add("discard-callback-done")
                }
                discardDone.countDown()
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val openDone = CountDownLatch(1)
        var newToken = -1L
        val openThread =
            thread(name = "open") {
                newToken = subscription.open()
                order.add("open")
                openDone.countDown()
            }
        assertFalse(
            "new open must wait for the old discard state update",
            openDone.await(200, TimeUnit.MILLISECONDS),
        )
        release.countDown()
        discardThread.join(5000)
        assertTrue(discardDone.await(5, TimeUnit.SECONDS))
        assertTrue(openDone.await(5, TimeUnit.SECONDS))
        openThread.join(5000)
        assertEquals(listOf("discard-state", "discard-callback-done", "open"), order)
        assertTrue(subscription.isCurrent(newToken))
    }
}
