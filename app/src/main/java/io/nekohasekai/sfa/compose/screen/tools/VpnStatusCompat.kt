package io.nekohasekai.sfa.compose.screen.tools

import io.nekohasekai.libbox.VPNAuthChallenge
import io.nekohasekai.libbox.VPNAuthTarget
import io.nekohasekai.libbox.VPNBrowserCookie
import io.nekohasekai.libbox.VPNBrowserRequest
import io.nekohasekai.libbox.VPNBrowserResult
import io.nekohasekai.libbox.VPNEndpointStatus
import io.nekohasekai.libbox.VPNFormValue
import io.nekohasekai.libbox.VPNStatusUpdate
import io.nekohasekai.libbox.VPNTunnelInfo

/**
 * The kernel now exposes one [VPNStatusUpdate] stream for every VPN endpoint type. The Android
 * screens still split OpenConnect and OpenVPN into separate view models, so these converters are
 * the single place that maps the unified FFI contract back to their UI models.
 *
 * Error semantics follow the kernel contract: endpoint.error is the current terminal failure and
 * endpoint.lastError is the separately retained previous failure. For a pending challenge,
 * OpenVPN's old `previousError` is the unified challenge.error.
 */
internal const val VPN_ENDPOINT_TYPE_OPENCONNECT = "openconnect"
internal const val VPN_ENDPOINT_TYPE_OPENVPN = "openvpn-client"

// VPN status subscriptions have been available since daemon API 3. The FFI's VPN client
// transparently bridges older daemons (API < 6) from their legacy per-protocol streams.
internal const val MIN_API_VERSION_VPN = 3

data class OpenConnectAuthFormChoiceData(
    val value: String,
    val label: String,
)

data class OpenConnectAuthFormFieldData(
    val submissionKey: String,
    val name: String,
    val label: String,
    val kind: String,
    val value: String,
    val options: List<OpenConnectAuthFormChoiceData>,
)

data class OpenConnectAuthFormData(
    val fields: List<OpenConnectAuthFormFieldData>,
)

enum class OpenConnectBrowserCompletionMode {
    COOKIE,
    HEADER,
    CALLBACK,
    INVALID,
}

data class OpenConnectBrowserRequestData(
    val url: String,
    val finalURL: String,
    val cacheID: String,
    val cookieNames: List<String>,
    val earlyCookieNames: List<String>,
    val headerNames: List<String>,
    val callbackURLPrefixes: List<String>,
    val storageID: String = "",
) {
    val completionMode: OpenConnectBrowserCompletionMode
        get() {
            val callbackValid = callbackURLPrefixes.isNotEmpty() && callbackURLPrefixes.all(String::isNotEmpty) &&
                callbackURLPrefixes.toSet().size == callbackURLPrefixes.size
            val cookieNamesValid = cookieNames.isNotEmpty() && cookieNames.all(String::isNotEmpty) &&
                cookieNames.toSet().size == cookieNames.size
            val earlyCookieNamesValid = earlyCookieNames.all(String::isNotEmpty) &&
                earlyCookieNames.toSet().size == earlyCookieNames.size &&
                cookieNames.toSet().intersect(earlyCookieNames.toSet()).isEmpty()
            val headerNamesValid = headerNames.isNotEmpty() && headerNames.all(String::isNotEmpty) &&
                headerNames.map(String::lowercase).toSet().size == headerNames.size
            return when {
                callbackValid && finalURL.isEmpty() && cookieNames.isEmpty() && earlyCookieNames.isEmpty() && headerNames.isEmpty() -> OpenConnectBrowserCompletionMode.CALLBACK
                callbackURLPrefixes.isEmpty() && finalURL.isNotEmpty() && cookieNamesValid && earlyCookieNamesValid && headerNames.isEmpty() -> OpenConnectBrowserCompletionMode.COOKIE
                callbackURLPrefixes.isEmpty() && finalURL.isEmpty() && cookieNames.isEmpty() && earlyCookieNames.isEmpty() && headerNamesValid -> OpenConnectBrowserCompletionMode.HEADER
                else -> OpenConnectBrowserCompletionMode.INVALID
            }
        }
}

data class OpenConnectAuthChallengeData(
    val id: String,
    val banner: String,
    val message: String,
    val error: String,
    val form: OpenConnectAuthFormData?,
    val browser: OpenConnectBrowserRequestData?,
    val openURL: String = "",
)

data class OpenConnectBrowserCookieData(
    val name: String,
    val value: String,
)

data class OpenConnectBrowserResultData(
    val finalURL: String,
    val cookies: List<OpenConnectBrowserCookieData>,
)

data class OpenConnectTunnelInfoData(
    val server: String,
    val flavor: String,
    val transport: String,
    val ipv4: List<String>,
    val ipv6: List<String>,
    val dns: List<String>,
    val mtu: Int,
    val connectedSince: Long,
)

data class OpenConnectEndpointData(
    val endpointTag: String,
    val state: String,
    val stateText: String,
    val authChallenge: OpenConnectAuthChallengeData?,
    val error: String,
    val tunnelInfo: OpenConnectTunnelInfoData?,
    val lastError: String = "",
)

data class OpenConnectStatusState(
    val endpoints: List<OpenConnectEndpointData> = emptyList(),
    val isSubscribed: Boolean = false,
)

data class OpenVPNChallengeData(
    val id: String,
    val kind: String,
    val username: String,
    val message: String,
    val url: String,
    val secretMessage: String,
    val echo: Boolean,
    val previousError: String,
    val deadline: Long,
)

data class OpenVPNTunnelInfoData(
    val server: String,
    val network: String,
    val cipher: String,
    val ipv4: List<String>,
    val ipv6: List<String>,
    val dns: List<String>,
    val mtu: Int,
    val connectedSince: Long,
)

data class OpenVPNEndpointData(
    val endpointTag: String,
    val state: String,
    val stateText: String,
    val challenge: OpenVPNChallengeData?,
    val error: String,
    val tunnelInfo: OpenVPNTunnelInfoData?,
    val lastError: String = "",
)

data class OpenVPNStatusState(
    val endpoints: List<OpenVPNEndpointData> = emptyList(),
    val isSubscribed: Boolean = false,
)

internal fun VPNStatusUpdate.openConnectEndpoints(): List<OpenConnectEndpointData> =
    endpoints
        .filter { it.endpointType == VPN_ENDPOINT_TYPE_OPENCONNECT }
        .map(VPNEndpointStatus::toOpenConnectEndpointData)

internal fun VPNStatusUpdate.openVpnEndpoints(): List<OpenVPNEndpointData> =
    endpoints
        .filter { it.endpointType == VPN_ENDPOINT_TYPE_OPENVPN }
        .map(VPNEndpointStatus::toOpenVpnEndpointData)

internal fun VPNEndpointStatus.toOpenConnectEndpointData(): OpenConnectEndpointData =
    OpenConnectEndpointData(
        endpointTag = endpointTag,
        state = state,
        stateText = stateText,
        authChallenge = if (hasAuthChallenge) authChallenge.toOpenConnectAuthChallengeData() else null,
        error = error,
        tunnelInfo = if (hasTunnelInfo) tunnelInfo.toOpenConnectTunnelInfoData() else null,
        lastError = lastError,
    )

internal fun VPNEndpointStatus.toOpenVpnEndpointData(): OpenVPNEndpointData =
    OpenVPNEndpointData(
        endpointTag = endpointTag,
        state = state,
        stateText = stateText,
        challenge = if (hasAuthChallenge) authChallenge.toOpenVpnChallengeData() else null,
        error = error,
        tunnelInfo = if (hasTunnelInfo) tunnelInfo.toOpenVpnTunnelInfoData() else null,
        lastError = lastError,
    )

internal fun VPNAuthChallenge.toOpenConnectAuthChallengeData(): OpenConnectAuthChallengeData =
    OpenConnectAuthChallengeData(
        id = target.challengeID,
        banner = banner,
        message = message,
        error = error,
        form = if (hasForm) {
            OpenConnectAuthFormData(
                form.fields.map { field ->
                    OpenConnectAuthFormFieldData(
                        submissionKey = field.submissionKey,
                        name = field.name,
                        label = field.label,
                        kind = field.kind,
                        value = field.value,
                        options = field.options.map { option ->
                            OpenConnectAuthFormChoiceData(value = option.value, label = option.label)
                        },
                    )
                },
            )
        } else {
            null
        },
        browser = if (hasBrowser) browser.toOpenConnectBrowserRequestData() else null,
        openURL = openURL,
    )

internal fun VPNBrowserRequest.toOpenConnectBrowserRequestData(): OpenConnectBrowserRequestData {
    val finalURL = if (hasCookies) cookies.finalURL else ""
    val cookieNames = if (hasCookies) cookies.names else emptyList()
    val earlyCookieNames = if (hasCookies) cookies.earlyNames else emptyList()
    val callbackPrefixes = if (hasCallback) callback.prefixes else emptyList()
    val headerNames =
        if (hasHeaders) {
            (headers.required + headers.alternatives)
                .filter(String::isNotEmpty)
                .distinctBy(String::lowercase)
        } else {
            emptyList()
        }
    return OpenConnectBrowserRequestData(
        url = url,
        finalURL = finalURL,
        cacheID = "",
        cookieNames = cookieNames,
        earlyCookieNames = earlyCookieNames,
        headerNames = headerNames,
        callbackURLPrefixes = callbackPrefixes,
        storageID = storageID,
    )
}

internal fun VPNAuthChallenge.toOpenVpnChallengeData(): OpenVPNChallengeData {
    val fields = if (hasForm) form.fields else emptyList()
    fun field(key: String) =
        fields.firstOrNull { it.submissionKey == key || it.name == key }

    val usernameField = field("username")
    val passwordField = field("password")
    val secretField = field("secret")
    val kind = when {
        openURL.isNotEmpty() -> "open-url"
        usernameField != null && passwordField != null -> "credentials"
        secretField != null -> "secret"
        else -> "message"
    }
    return OpenVPNChallengeData(
        id = target.challengeID,
        kind = kind,
        username = username.ifEmpty { usernameField?.value.orEmpty() },
        message = message,
        url = openURL,
        secretMessage = secretField?.label.orEmpty(),
        echo = secretField?.kind == "text",
        previousError = error,
        deadline = deadline,
    )
}

internal fun VPNTunnelInfo.toOpenConnectTunnelInfoData(): OpenConnectTunnelInfoData =
    OpenConnectTunnelInfoData(
        server = server,
        flavor = flavor,
        transport = transport,
        ipv4 = iPv4,
        ipv6 = iPv6,
        dns = dns,
        mtu = mtu,
        connectedSince = connectedSince,
    )

internal fun VPNTunnelInfo.toOpenVpnTunnelInfoData(): OpenVPNTunnelInfoData =
    OpenVPNTunnelInfoData(
        server = server,
        network = network,
        cipher = cipher,
        ipv4 = iPv4,
        ipv6 = iPv6,
        dns = dns,
        mtu = mtu,
        connectedSince = connectedSince,
    )

internal fun openConnectAuthTarget(endpointTag: String, challengeID: String): VPNAuthTarget =
    VPNAuthTarget(
        endpointType = VPN_ENDPOINT_TYPE_OPENCONNECT,
        endpointTag = endpointTag,
        challengeID = challengeID,
    )

internal fun openVpnAuthTarget(endpointTag: String, challengeID: String): VPNAuthTarget =
    VPNAuthTarget(
        endpointType = VPN_ENDPOINT_TYPE_OPENVPN,
        endpointTag = endpointTag,
        challengeID = challengeID,
    )

internal fun openConnectFormValues(values: Map<String, String>): List<VPNFormValue> =
    values.map { (key, value) -> VPNFormValue(key, value) }

internal fun openVpnFormValues(
    username: String,
    password: String,
    secret: String,
): List<VPNFormValue> =
    listOf(
        VPNFormValue("username", username),
        VPNFormValue("password", password),
        VPNFormValue("secret", secret),
    )

internal fun openConnectBrowserResult(result: OpenConnectBrowserResultData): VPNBrowserResult =
    VPNBrowserResult(
        finalURL = result.finalURL,
        cookies = result.cookies.map { VPNBrowserCookie(it.name, it.value) },
        headers = emptyList(),
    )
