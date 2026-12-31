package io.nekohasekai.sfa.compose

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cold-start deep links can set pendingNavigationRoute before NavHost has a current entry.
 * Navigation must wait for both pieces; a missing route must also not launch an empty effect.
 */
class PendingNavigationPolicyTest {

    @Test
    fun `cold start route without a back stack entry is deferred`() {
        assertFalse(shouldNavigatePendingRoute("settings/privilege", hasBackStackEntry = false))
        assertFalse(
            shouldNavigatePendingRoute(
                "tools/tailscale/example/taildrop",
                hasBackStackEntry = false,
            ),
        )
    }

    @Test
    fun `route waits when no pending navigation exists`() {
        assertFalse(shouldNavigatePendingRoute(null, hasBackStackEntry = true))
        assertFalse(shouldNavigatePendingRoute(null, hasBackStackEntry = false))
    }

    @Test
    fun `pending route is applied once NavHost has a back stack entry`() {
        assertTrue(shouldNavigatePendingRoute("settings/privilege", hasBackStackEntry = true))
        assertTrue(
            shouldNavigatePendingRoute(
                "tools/tailscale/example/taildrop",
                hasBackStackEntry = true,
            ),
        )
    }

    @Test
    fun `only nullability and entry readiness gate forwarding`() {
        // Route validation belongs to NavHost. The guard must not consume or invent non-null routes.
        assertTrue(shouldNavigatePendingRoute("", hasBackStackEntry = true))
        assertFalse(shouldNavigatePendingRoute("", hasBackStackEntry = false))
    }
}
