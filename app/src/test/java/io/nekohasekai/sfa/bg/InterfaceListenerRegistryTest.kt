package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The registry exists for one failure: a stopping core's `closeDefaultInterfaceMonitor` clearing a
 * newer core's registration, which leaves the newer core routing to a network that is gone.
 *
 * The FFI gives every Go-to-host crossing a fresh wrapper, so the tests use two distinct wrapper
 * objects for the start and close sides of the same logical registration, both carrying the same
 * stable [InterfaceUpdateListenerRef.identity] value.
 */
class InterfaceListenerRegistryTest {

    private class TestListener : AutoCloseable {
        val updates = AtomicInteger()
        val closes = AtomicInteger()
        var entered: CountDownLatch? = null
        var release: CountDownLatch? = null

        fun update() {
            updates.incrementAndGet()
            entered?.countDown()
            release?.await(5, TimeUnit.SECONDS)
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    @Test
    fun aCloseRemovesOnlyTheRegistrationWithItsStableId() {
        val registry = InterfaceListenerRegistry<TestListener>()
        val oldCore = TestListener()
        val oldCoreCloseWrapper = TestListener()
        val newCore = TestListener()
        val newCoreCloseWrapper = TestListener()
        registry.register(11L, oldCore)
        registry.register(12L, newCore)

        // The handover: the old core's teardown arrives through a fresh wrapper but the same ID.
        assertTrue(registry.unregister(11L, oldCoreCloseWrapper))

        assertFalse(registry.contains(11L))
        assertTrue("the newer core's registration must survive the older core's close", registry.contains(12L))
        assertEquals(1, registry.size)
        assertEquals(1, oldCore.closes.get())
        assertEquals(1, oldCoreCloseWrapper.closes.get())
        assertEquals(0, newCore.closes.get())
        assertEquals(0, newCoreCloseWrapper.closes.get())

        registry.publish { it.update() }
        assertEquals("the removed core must not receive a new network event", 0, oldCore.updates.get())
        assertEquals(1, newCore.updates.get())
    }

    @Test
    fun closingTwiceReleasesEachTemporaryWrapperExactlyOnce() {
        val registry = InterfaceListenerRegistry<TestListener>()
        val stored = TestListener()
        val firstCloseWrapper = TestListener()
        val secondCloseWrapper = TestListener()
        registry.register(21L, stored)

        assertTrue(registry.unregister(21L, firstCloseWrapper))
        assertFalse(registry.unregister(21L, secondCloseWrapper))

        assertEquals(0, registry.size)
        assertEquals(1, stored.closes.get())
        assertEquals(1, firstCloseWrapper.closes.get())
        assertEquals(1, secondCloseWrapper.closes.get())
    }

    @Test
    fun anUnknownIdReleasesOnlyItsTemporaryWrapperAndLeavesOtherRegistrations() {
        val registry = InterfaceListenerRegistry<TestListener>()
        val active = TestListener()
        val unknownCloseWrapper = TestListener()
        registry.register(31L, active)

        assertFalse(registry.unregister(99L, unknownCloseWrapper))

        assertEquals(1, registry.size)
        assertTrue(registry.contains(31L))
        assertEquals(0, active.closes.get())
        assertEquals(1, unknownCloseWrapper.closes.get())
    }

    @Test
    fun aDuplicateRegistrationIdIsRefusedAndReleasesItsTemporaryWrapper() {
        val registry = InterfaceListenerRegistry<TestListener>()
        val original = TestListener()
        val duplicate = TestListener()
        assertTrue(registry.register(41L, original))

        assertFalse(registry.register(41L, duplicate))

        assertEquals(1, registry.size)
        assertEquals(0, original.closes.get())
        assertEquals(1, duplicate.closes.get())
        assertTrue(registry.unregister(41L, TestListener()))
        assertEquals(1, original.closes.get())
    }

    @Test
    fun anInFlightUpdateFinishesBeforeTheStoredWrapperIsReleasedAndNoNewUpdateReachesIt() {
        val registry = InterfaceListenerRegistry<TestListener>()
        val departing = TestListener()
        val entering = CountDownLatch(1)
        val release = CountDownLatch(1)
        departing.entered = entering
        departing.release = release
        val surviving = TestListener()
        val closeWrapper = TestListener()
        registry.register(51L, departing)
        registry.register(52L, surviving)

        val publisher = Thread { registry.publish { it.update() } }
        publisher.start()
        assertTrue("the in-flight update never started", entering.await(5, TimeUnit.SECONDS))

        val unregister = Thread { registry.unregister(51L, closeWrapper) }
        unregister.start()
        unregister.join(5_000)
        assertFalse("unregister must not wait on the in-flight listener", unregister.isAlive)
        assertEquals("the temporary wrapper is released by the close call", 1, closeWrapper.closes.get())
        assertEquals(
            "the stored wrapper must stay alive while its lease is in use",
            0,
            departing.closes.get(),
        )

        release.countDown()
        publisher.join(5_000)
        assertEquals(1, departing.closes.get())
        assertEquals(1, departing.updates.get())

        // A new event after unregister must reach only the surviving registration.
        registry.publish { it.update() }
        assertEquals(1, departing.updates.get())
        assertEquals(2, surviving.updates.get())
    }

    @Test
    fun aSnapshotIsIndependentOfLaterChanges() {
        val registry = InterfaceListenerRegistry<TestListener>()
        val listener = TestListener()
        registry.register(61L, listener)

        // The lease snapshot is taken before removal; a publish that started before the removal is
        // allowed to complete its in-flight use, but a later publish must not include the listener.
        val snapshotHadListener = AtomicInteger()
        registry.publish { snapshotHadListener.incrementAndGet() }
        assertEquals(1, snapshotHadListener.get())
        registry.unregister(61L, TestListener())
        assertEquals(0, registry.size)
        registry.publish { snapshotHadListener.incrementAndGet() }
        assertEquals(1, snapshotHadListener.get())
    }
}
