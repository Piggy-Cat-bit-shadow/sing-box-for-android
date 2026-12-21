package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-04/U-05: the Root and Shizuku bind lifecycles must settle exactly once. Root can be denied or
 * the binder can be null, die, disconnect, time out, be cancelled, or answer after any of those.
 */
class BinderBindGateTest {
    @Test
    fun firstConnectedCallbackWinsAndDuplicateOrLateCallbacksAreRejected() {
        val gate = BinderBindGate()
        assertEquals(BinderBindGate.ConnectResult.ACCEPTED, gate.acceptConnected())
        assertTrue(gate.isSettled)
        assertTrue(gate.isConnected)
        assertFalse("a second onServiceConnected must not resume twice", gate.fail())
        assertEquals(BinderBindGate.ConnectResult.ALREADY_SETTLED, gate.acceptConnected())
        assertFalse(gate.cancel())
        assertTrue(gate.isConnected)
    }

    @Test
    fun permissionDeniedOrNullBindingFailsOnceAndAnyLaterConnectionIsLate() {
        val gate = BinderBindGate()
        assertTrue(gate.fail())
        assertTrue(gate.isSettled)
        assertFalse("a failed attempt is not connected", gate.isConnected)
        assertTrue(gate.isInvalidated)
        assertFalse(gate.fail())
        assertFalse(gate.cancel())
        assertEquals("late callback must be unbound, not published", BinderBindGate.ConnectResult.LATE, gate.acceptConnected())
    }

    @Test
    fun cancellationOrTimeoutInvalidatesBeforeAnyCallbackArrives() {
        val gate = BinderBindGate()
        assertTrue(gate.cancel())
        assertTrue(gate.isInvalidated)
        assertFalse(gate.isConnected)
        assertEquals(BinderBindGate.ConnectResult.LATE, gate.acceptConnected())
        assertFalse(gate.fail())
    }

    @Test
    fun disconnectAfterConnectedIsNotAFailureOfTheAlreadyAcceptedConnection() {
        val gate = BinderBindGate()
        assertEquals(BinderBindGate.ConnectResult.ACCEPTED, gate.acceptConnected())
        assertTrue(gate.isConnected)
        // The client handles a post-connect death by dropping the cached service/handle; the gate
        // must not report a second "first failure".
        assertFalse(gate.fail())
        assertFalse(gate.cancel())
        assertTrue(gate.isConnected)
    }

    @Test
    fun eachNewAttemptNeedsAFreshGate() {
        for (outcome in listOf("accepted", "failed", "cancelled")) {
            val gate = BinderBindGate()
            when (outcome) {
                "accepted" -> gate.acceptConnected()
                "failed" -> assertTrue(gate.fail())
                else -> assertTrue(gate.cancel())
            }
            val next = BinderBindGate()
            assertEquals(BinderBindGate.ConnectResult.ACCEPTED, next.acceptConnected())
            assertTrue(next.isConnected)
            assertFalse(gate.isConnected && outcome != "accepted")
        }
    }
}
