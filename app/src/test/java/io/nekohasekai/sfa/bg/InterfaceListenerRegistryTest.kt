package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The registry exists for one failure: a stopping core's `closeDefaultInterfaceMonitor` clearing a
 * newer core's registration, which leaves the newer core routing to a network that is gone.
 *
 * The objects below are plain `Any` on purpose - identity is the whole contract, and the registry is
 * generic precisely so the interleavings can be proven on the JVM.
 */
class InterfaceListenerRegistryTest {

    @Test
    fun aCloseRemovesOnlyTheListenerItWasGiven() {
        val registry = InterfaceListenerRegistry<Any>()
        val oldCore = Any()
        val newCore = Any()
        registry.add(oldCore)
        registry.add(newCore)

        // The handover: the old core's teardown runs after the new core registered.
        registry.remove(oldCore)

        assertFalse(registry.contains(oldCore))
        assertTrue("the newer core's registration must survive the older core's close", registry.contains(newCore))
        assertEquals(1, registry.size)
    }

    @Test
    fun closingTwiceIsHarmless() {
        val registry = InterfaceListenerRegistry<Any>()
        val listener = Any()
        registry.add(listener)

        registry.remove(listener)
        registry.remove(listener)

        assertEquals(0, registry.size)
    }

    @Test
    fun registeringTheSameListenerTwiceDoesNotDoubleIt() {
        val registry = InterfaceListenerRegistry<Any>()
        val listener = Any()

        registry.add(listener)
        registry.add(listener)

        assertEquals(1, registry.size)
    }

    @Test
    fun identityNotEqualityDecidesRemoval() {
        // Two listeners that compare equal must still be distinct registrations: a generated interface
        // does not override equals today, and the registry must not depend on that staying true.
        class EqualListener {
            override fun equals(other: Any?): Boolean = other is EqualListener
            override fun hashCode(): Int = 1
        }
        val registry = InterfaceListenerRegistry<EqualListener>()
        val first = EqualListener()
        val second = EqualListener()

        registry.add(first)
        registry.add(second)
        assertEquals(2, registry.size)

        registry.remove(first)
        assertTrue(registry.contains(second))
        assertEquals(1, registry.size)
    }

    @Test
    fun aSnapshotIsIndependentOfLaterChanges() {
        val registry = InterfaceListenerRegistry<Any>()
        val listener = Any()
        registry.add(listener)

        val snapshot = registry.snapshot()
        registry.remove(listener)

        // Publication takes a snapshot so it never holds the lock while calling into the core; the
        // one last notification to a listener closed during that window is allowed.
        assertEquals(listOf(listener), snapshot)
        assertEquals(0, registry.size)
    }
}
