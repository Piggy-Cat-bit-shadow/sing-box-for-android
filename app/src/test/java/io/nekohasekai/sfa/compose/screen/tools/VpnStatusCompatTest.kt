package io.nekohasekai.sfa.compose.screen.tools

import io.nekohasekai.libbox.VPNAuthChallenge
import io.nekohasekai.libbox.VPNAuthForm
import io.nekohasekai.libbox.VPNAuthFormChoice
import io.nekohasekai.libbox.VPNAuthFormField
import io.nekohasekai.libbox.VPNAuthTarget
import io.nekohasekai.libbox.VPNBrowserCallback
import io.nekohasekai.libbox.VPNBrowserCookie
import io.nekohasekai.libbox.VPNBrowserCookies
import io.nekohasekai.libbox.VPNBrowserHeaders
import io.nekohasekai.libbox.VPNBrowserRequest
import io.nekohasekai.libbox.VPNBrowserResult
import io.nekohasekai.libbox.VPNEndpointStatus
import io.nekohasekai.libbox.VPNFormValue
import io.nekohasekai.libbox.VPNStatusUpdate
import io.nekohasekai.libbox.VPNTunnelInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnStatusCompatTest {
    private fun tunnel(
        server: String = "",
        flavor: String = "",
        transport: String = "",
        network: String = "",
        cipher: String = "",
        authMethod: String = "",
        ipv4: List<String> = emptyList(),
        ipv6: List<String> = emptyList(),
        dns: List<String> = emptyList(),
        mtu: Int = 0,
        connectedSince: Long = 0L,
    ): VPNTunnelInfo =
        VPNTunnelInfo(
            server,
            flavor,
            transport,
            network,
            cipher,
            authMethod,
            "192.0.2.2:443",
            "192.0.2.1:443",
            ipv4,
            ipv6,
            dns,
            mtu,
            connectedSince,
        )

    private fun browser(
        url: String = "https://portal.example/login",
        storageID: String = "cache:proxy",
        callback: List<String> = emptyList(),
        cookies: VPNBrowserCookies? = null,
        headers: VPNBrowserHeaders? = null,
    ): VPNBrowserRequest =
        VPNBrowserRequest(
            url,
            storageID,
            callback.isNotEmpty(),
            VPNBrowserCallback(callback),
            cookies != null,
            cookies ?: VPNBrowserCookies("", emptyList(), emptyList()),
            headers != null,
            headers ?: VPNBrowserHeaders(emptyList(), emptyList()),
        )

    private fun challenge(
        endpointType: String = VPN_ENDPOINT_TYPE_OPENCONNECT,
        endpointTag: String = "proxy",
        id: String = "challenge-1",
        username: String = "",
        banner: String = "",
        message: String = "",
        error: String = "",
        deadline: Long = 0L,
        fields: List<VPNAuthFormField> = emptyList(),
        hasForm: Boolean = fields.isNotEmpty(),
        openURL: String = "",
        browserRequest: VPNBrowserRequest? = null,
    ): VPNAuthChallenge =
        VPNAuthChallenge(
            VPNAuthTarget(endpointType, endpointTag, id),
            username,
            banner,
            message,
            error,
            deadline,
            hasForm,
            VPNAuthForm(fields),
            openURL,
            browserRequest != null,
            browserRequest ?: browser(storageID = ""),
        )

    private fun field(
        key: String,
        value: String = "",
        label: String = "",
        kind: String = "text",
        options: List<VPNAuthFormChoice> = emptyList(),
    ): VPNAuthFormField = VPNAuthFormField(key, key, label, kind, value, options)

    private fun endpoint(
        type: String,
        tag: String,
        state: String = "error",
        error: String = "",
        lastError: String = "",
        authChallenge: VPNAuthChallenge? = null,
        tunnelInfo: VPNTunnelInfo? = null,
    ): VPNEndpointStatus =
        VPNEndpointStatus(
            tag,
            type,
            if (type == VPN_ENDPOINT_TYPE_OPENCONNECT) "OpenConnect" else "Other",
            state,
            "state text",
            error,
            lastError,
            tunnelInfo != null,
            tunnelInfo ?: tunnel(),
            authChallenge != null,
            authChallenge ?: challenge(endpointType = type, endpointTag = tag, id = ""),
        )

    @Test
    fun filtersUnifiedStreamByEndpointType() {
        val openConnect =
            endpoint(
                type = VPN_ENDPOINT_TYPE_OPENCONNECT,
                tag = "oc",
                error = "oc terminal error",
                lastError = "oc previous terminal error",
                authChallenge = challenge(
                    endpointType = VPN_ENDPOINT_TYPE_OPENCONNECT,
                    endpointTag = "oc",
                    id = "oc-challenge",
                    error = "oc challenge error",
                ),
            )
        val openVpn =
            endpoint(
                type = VPN_ENDPOINT_TYPE_OPENVPN,
                tag = "ov",
                error = "ov terminal error",
                lastError = "ov previous terminal error",
                authChallenge = challenge(
                    endpointType = VPN_ENDPOINT_TYPE_OPENVPN,
                    endpointTag = "ov",
                    id = "ov-challenge",
                    error = "ov previous challenge error",
                ),
            )
        val other = endpoint(type = "tailscale", tag = "ts", error = "other error")
        val update = VPNStatusUpdate(listOf(openConnect, openVpn, other))

        val openConnectEndpoints = update.openConnectEndpoints()
        assertEquals(listOf("oc"), openConnectEndpoints.map { it.endpointTag })
        assertEquals("oc terminal error", openConnectEndpoints.single().error)
        assertEquals("oc previous terminal error", openConnectEndpoints.single().lastError)
        assertEquals("oc challenge error", openConnectEndpoints.single().authChallenge?.error)
        assertEquals("oc-challenge", openConnectEndpoints.single().authChallenge?.id)

        val openVpnEndpoints = update.openVpnEndpoints()
        assertEquals(listOf("ov"), openVpnEndpoints.map { it.endpointTag })
        assertEquals("ov terminal error", openVpnEndpoints.single().error)
        assertEquals("ov previous terminal error", openVpnEndpoints.single().lastError)
        assertEquals("ov previous challenge error", openVpnEndpoints.single().challenge?.previousError)
        assertEquals("ov-challenge", openVpnEndpoints.single().challenge?.id)
        assertTrue(openConnectEndpoints.single().authChallenge!!.form == null)
        assertTrue(openVpnEndpoints.single().tunnelInfo == null)
    }

    @Test
    fun openConnectChallengeMapsFormBrowserAndErrorFields() {
        val formChallenge =
            challenge(
                id = "challenge-form",
                username = "ignored-for-openconnect",
                banner = "banner",
                message = "message",
                error = "challenge failure",
                deadline = 123L,
                fields = listOf(
                    field(
                        "username",
                        value = "alice",
                        label = "Username",
                        kind = "text",
                    ),
                    field(
                        "choice",
                        value = "b",
                        label = "Choice",
                        kind = "select",
                        options = listOf(VPNAuthFormChoice("a", "A"), VPNAuthFormChoice("b", "B")),
                    ),
                ),
            )
        val converted = formChallenge.toOpenConnectAuthChallengeData()
        assertEquals("challenge-form", converted.id)
        assertEquals("banner", converted.banner)
        assertEquals("message", converted.message)
        assertEquals("challenge failure", converted.error)
        val convertedForm = converted.form ?: error("form missing after conversion")
        assertEquals(listOf("username", "choice"), convertedForm.fields.map { it.submissionKey })
        assertEquals("alice", convertedForm.fields[0].value)
        assertEquals("Choice", convertedForm.fields[1].label)
        assertEquals("select", convertedForm.fields[1].kind)
        assertEquals(listOf("A", "B"), convertedForm.fields[1].options.map { it.label })
        assertNull(converted.browser)

        // hasForm=false must not leak a stale non-empty form payload.
        val staleForm = challenge(hasForm = false, fields = listOf(field("username", value = "stale")))
        assertNull(staleForm.toOpenConnectAuthChallengeData().form)

        val urlChallenge = challenge(openURL = "https://sso.example/login")
        assertEquals("https://sso.example/login", urlChallenge.toOpenConnectAuthChallengeData().openURL)
        assertNull(urlChallenge.toOpenConnectAuthChallengeData().form)
        assertNull(urlChallenge.toOpenConnectAuthChallengeData().browser)
    }

    @Test
    fun openConnectBrowserMapsCookiesCallbackAndHeadersModes() {
        val cookieBrowser =
            browser(
                url = "https://portal.example/login",
                storageID = "cache-token:oc",
                cookies = VPNBrowserCookies(
                    "https://portal.example/home",
                    listOf("session", "token"),
                    listOf("early"),
                ),
            )
        val cookie = cookieBrowser.toOpenConnectBrowserRequestData()
        assertEquals("https://portal.example/login", cookie.url)
        assertEquals("https://portal.example/home", cookie.finalURL)
        assertEquals(listOf("session", "token"), cookie.cookieNames)
        assertEquals(listOf("early"), cookie.earlyCookieNames)
        assertEquals("cache-token:oc", cookie.storageID)
        assertEquals(OpenConnectBrowserCompletionMode.COOKIE, cookie.completionMode)

        val callback = browser(callback = listOf("https://portal.example/callback")).toOpenConnectBrowserRequestData()
        assertEquals(listOf("https://portal.example/callback"), callback.callbackURLPrefixes)
        assertEquals(OpenConnectBrowserCompletionMode.CALLBACK, callback.completionMode)

        val headers =
            browser(
                headers = VPNBrowserHeaders(
                    required = listOf("saml-username", "prelogin-cookie"),
                    alternatives = listOf("portal-userauthcookie"),
                ),
            ).toOpenConnectBrowserRequestData()
        assertEquals(
            listOf("saml-username", "prelogin-cookie", "portal-userauthcookie"),
            headers.headerNames,
        )
        assertEquals(OpenConnectBrowserCompletionMode.HEADER, headers.completionMode)
        assertEquals("cache:proxy", headers.storageID)
    }

    @Test
    fun openVpnChallengeMapsPreviousErrorAndLegacyFormKinds() {
        val credentials =
            challenge(
                endpointType = VPN_ENDPOINT_TYPE_OPENVPN,
                id = "cred-1",
                username = "",
                message = "enter credentials",
                error = "wrong password on previous attempt",
                deadline = 456L,
                fields = listOf(
                    field("username", value = "alice", label = "Username", kind = "text"),
                    field("password", label = "Password", kind = "password"),
                    field("secret", label = "OTP", kind = "text"),
                ),
            ).toOpenVpnChallengeData()
        assertEquals("cred-1", credentials.id)
        assertEquals("credentials", credentials.kind)
        assertEquals("alice", credentials.username)
        assertEquals("enter credentials", credentials.message)
        assertEquals("wrong password on previous attempt", credentials.previousError)
        assertEquals("OTP", credentials.secretMessage)
        assertTrue(credentials.echo)
        assertEquals(456L, credentials.deadline)
        assertEquals("", credentials.url)

        val secret =
            challenge(
                endpointType = VPN_ENDPOINT_TYPE_OPENVPN,
                id = "secret-1",
                username = "bob",
                fields = listOf(field("secret", label = "Token", kind = "password")),
            ).toOpenVpnChallengeData()
        assertEquals("secret", secret.kind)
        assertEquals("bob", secret.username)
        assertEquals("Token", secret.secretMessage)
        assertFalse(secret.echo)

        val openUrl =
            challenge(
                endpointType = VPN_ENDPOINT_TYPE_OPENVPN,
                id = "url-1",
                error = "pending previous error",
                openURL = "https://sso.example/auth",
            ).toOpenVpnChallengeData()
        assertEquals("open-url", openUrl.kind)
        assertEquals("https://sso.example/auth", openUrl.url)
        assertEquals("pending previous error", openUrl.previousError)

        val messageOnly =
            challenge(
                endpointType = VPN_ENDPOINT_TYPE_OPENVPN,
                id = "message-1",
                message = "backend message",
            ).toOpenVpnChallengeData()
        assertEquals("message", messageOnly.kind)
        assertEquals("backend message", messageOnly.message)
        assertEquals("", messageOnly.previousError)
    }

    @Test
    fun tunnelInfoCarriesProtocolSpecificFields() {
        val generic =
            tunnel(
                server = "vpn.example",
                flavor = "anyconnect",
                transport = "https",
                network = "udp",
                cipher = "AES-256-GCM",
                authMethod = "certificate",
                ipv4 = listOf("10.0.0.2/32"),
                ipv6 = listOf("fd00::2/128"),
                dns = listOf("1.1.1.1"),
                mtu = 1400,
                connectedSince = 1234L,
            )
        val openConnect = generic.toOpenConnectTunnelInfoData()
        assertEquals("vpn.example", openConnect.server)
        assertEquals("anyconnect", openConnect.flavor)
        assertEquals("https", openConnect.transport)
        assertEquals(listOf("10.0.0.2/32"), openConnect.ipv4)
        assertEquals(listOf("fd00::2/128"), openConnect.ipv6)
        assertEquals(listOf("1.1.1.1"), openConnect.dns)
        assertEquals(1400, openConnect.mtu)
        assertEquals(1234L, openConnect.connectedSince)

        val openVpn = generic.toOpenVpnTunnelInfoData()
        assertEquals("vpn.example", openVpn.server)
        assertEquals("udp", openVpn.network)
        assertEquals("AES-256-GCM", openVpn.cipher)
        assertEquals(listOf("10.0.0.2/32"), openVpn.ipv4)
        assertEquals(listOf("fd00::2/128"), openVpn.ipv6)
        assertEquals(listOf("1.1.1.1"), openVpn.dns)
        assertEquals(1400, openVpn.mtu)
        assertEquals(1234L, openVpn.connectedSince)
    }

    @Test
    fun authTargetsAndSubmissionPayloadsKeepTheKernelContract() {
        assertEquals(
            VPNAuthTarget("openconnect", "oc-tag", "challenge-1"),
            openConnectAuthTarget("oc-tag", "challenge-1"),
        )
        assertEquals(
            VPNAuthTarget("openvpn-client", "ov-tag", "challenge-2"),
            openVpnAuthTarget("ov-tag", "challenge-2"),
        )
        assertEquals(
            listOf(VPNFormValue("username", "alice"), VPNFormValue("secret", "1234")),
            openConnectFormValues(linkedMapOf("username" to "alice", "secret" to "1234")),
        )
        assertEquals(
            listOf(
                VPNFormValue("username", "alice"),
                VPNFormValue("password", "pw"),
                VPNFormValue("secret", ""),
            ),
            openVpnFormValues("alice", "pw", ""),
        )
        assertEquals(
            VPNBrowserResult(
                finalURL = "https://portal.example/home",
                cookies = listOf(VPNBrowserCookie("session", "cookie-value")),
                headers = emptyList(),
            ),
            openConnectBrowserResult(
                OpenConnectBrowserResultData(
                    finalURL = "https://portal.example/home",
                    cookies = listOf(OpenConnectBrowserCookieData("session", "cookie-value")),
                ),
            ),
        )
        assertEquals(
            OpenConnectBrowserCompletionMode.HEADER,
            OpenConnectBrowserRequestData(
                url = "https://portal.example",
                finalURL = "",
                cacheID = "",
                cookieNames = emptyList(),
                earlyCookieNames = emptyList(),
                headerNames = listOf("saml-username"),
                callbackURLPrefixes = emptyList(),
            ).completionMode,
        )
    }
}
