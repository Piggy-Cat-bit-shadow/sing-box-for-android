package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultNetworkVpnPolicyTest {

    @Test
    fun `missing network capabilities is treated as vpn and skipped at startup`() {
        assertTrue(DefaultNetworkVpnPolicy.isVpn(hasNetworkCapabilities = false, hasVpnTransport = false))
    }

    @Test
    fun `vpn transport is skipped and ordinary transport is selected`() {
        assertTrue(DefaultNetworkVpnPolicy.isVpn(hasNetworkCapabilities = true, hasVpnTransport = true))
        assertFalse(DefaultNetworkVpnPolicy.isVpn(hasNetworkCapabilities = true, hasVpnTransport = false))
    }
}