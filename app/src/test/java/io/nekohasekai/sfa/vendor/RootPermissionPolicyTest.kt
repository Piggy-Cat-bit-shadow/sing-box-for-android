package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-04 cold-process regression: libsu's `Shell.isAppGrantedRoot()` returns null on a rooted fresh
 * process (su found in PATH, no shell started yet). `null` must never be treated as a denial.
 */
class RootPermissionPolicyTest {
    @Test
    fun unknownGrantStateFromLibsuMustProbeInsteadOfRejecting() {
        assertEquals(RootPermissionPolicy.Decision.PROBE, RootPermissionPolicy.decide(null))
    }

    @Test
    fun onlyAnExplicitFalseIsADenial() {
        assertEquals(RootPermissionPolicy.Decision.DENIED, RootPermissionPolicy.decide(false))
        assertEquals(RootPermissionPolicy.Decision.PROBE, RootPermissionPolicy.decide(true))
    }

    @Test
    fun theOldTrueOnlyGateWouldHaveWronglyRejectedColdProcessRoot() {
        // Old condition: `if (Shell.isAppGrantedRoot() != true) reject` -> null was rejected.
        val oldGateWouldRejectNull = (null != true)
        assertEquals(true, oldGateWouldRejectNull)
        // New policy: only explicit false is rejected; null goes to the bounded probe.
        assertNotEquals(RootPermissionPolicy.Decision.DENIED, RootPermissionPolicy.decide(null))
    }

    @Test
    fun unknownGrantStateDoesNotDenyRootPackageQueries() {
        val rootDenied = RootPermissionPolicy.decide(null) == RootPermissionPolicy.Decision.DENIED
        assertFalse(rootDenied)
        assertTrue(!rootDenied)
    }

    @Test
    fun rootPackageQueriesAreDeniedOnlyAfterExplicitFalse() {
        val grantedDenied = RootPermissionPolicy.decide(true) == RootPermissionPolicy.Decision.DENIED
        val denied = RootPermissionPolicy.decide(false) == RootPermissionPolicy.Decision.DENIED
        assertFalse(grantedDenied)
        assertTrue(denied)
        assertFalse(!denied)
    }
}
