package io.nekohasekai.sfa.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
