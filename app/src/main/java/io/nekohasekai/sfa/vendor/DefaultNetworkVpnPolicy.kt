package io.nekohasekai.sfa.vendor

object DefaultNetworkVpnPolicy {
    fun isVpn(hasNetworkCapabilities: Boolean, hasVpnTransport: Boolean): Boolean =
        !hasNetworkCapabilities || hasVpnTransport
}