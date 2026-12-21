package io.nekohasekai.sfa.utils

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * One HTTP/Mixed inbound of the core the client talks to.
 *
 * [port] is the real listening port when the snapshot came from the kernel; the fallback
 * (receipt-backed) snapshot can only know the configured `listen_port` and therefore reports 0
 * for a dynamic (`listen_port: 0`) inbound, which [RuntimeInboundSelector] treats as unusable.
 */
data class RuntimeInbound(
    val tag: String,
    val type: String,
    val listen: String?,
    val addresses: List<String>,
    val port: Int,
    val network: List<String>?,
    val tls: Boolean,
    val users: List<RuntimeInboundUser>,
)

data class RuntimeInboundUser(
    val username: String,
    val password: String,
)

/**
 * The inbounds of ONE running instance. [instanceId] + [activeRevision] are the identity the core
 * itself reports on an apply receipt; they are read together with the inbounds (kernel snapshot
 * reads both under one lock), so a caller can pin a request to the generation it started on.
 */
data class RuntimeInboundSnapshot(
    val instanceId: String,
    val activeRevision: String,
    val inbounds: List<RuntimeInbound>,
    val source: String,
) {
    fun sameGeneration(other: RuntimeInboundSnapshot?): Boolean =
        other != null && other.instanceId == instanceId && other.activeRevision == activeRevision
}

/** A resolved, dialable HTTP proxy endpoint: the active instance's inbound + its credential. */
data class ProxyEndpoint(
    val tag: String,
    val type: String,
    val host: String,
    val port: Int,
    val username: String?,
    val password: String?,
) {
    val authenticated: Boolean get() = username != null

    val label: String
        get() {
            val hostText = if (host.contains(':')) "[$host]" else host
            return "$type[$tag] $hostText:$port"
        }
}

/**
 * Deterministic choice among the inbounds of the running instance:
 *
 *  - only `http` and `mixed` inbounds speak the HTTP proxy protocol we need;
 *  - never a TLS-enabled inbound over a plaintext proxy connection (`tls == true` is skipped);
 *  - `network` must allow TCP when the snapshot states it (empty/non-TCP is skipped);
 *  - the port must be the real, non-zero listening port;
 *  - wildcard listeners are dialled through loopback: 0.0.0.0 -> 127.0.0.1, :: -> ::1;
 *  - several eligible inbounds: the first one in the snapshot order is used (the kernel snapshot
 *    sorts by tag; the receipt-backed document keeps configuration order);
 *  - users: the first valid credential is used for Proxy-Authorization; no users = no auth;
 *    an inbound that declares users but none usable is skipped (never attempted unauthenticated).
 */
object RuntimeInboundSelector {
    sealed class Selection {
        data class Selected(val endpoint: ProxyEndpoint) : Selection()

        data class Unavailable(val reason: String) : Selection()
    }

    fun select(snapshot: RuntimeInboundSnapshot?): Selection {
        if (snapshot == null) {
            return Selection.Unavailable("no confirmed running configuration")
        }
        return select(snapshot.inbounds)
    }

    fun select(inbounds: List<RuntimeInbound>): Selection {
        val skipped = LinkedHashSet<String>()
        for (inbound in inbounds) {
            if (inbound.type != "http" && inbound.type != "mixed") continue
            if (inbound.tls) {
                skipped += "tls"
                continue
            }
            val network = inbound.network
            if (network != null && (network.isEmpty() || network.none { it.equals("tcp", ignoreCase = true) })) {
                skipped += "no-tcp"
                continue
            }
            if (inbound.port <= 0 || inbound.port > 65535) {
                // Either a genuinely dynamic port we cannot learn without the kernel snapshot, or
                // an inbound that has not bound anything. Never guess a port.
                skipped += "dynamic-port"
                continue
            }
            val host = dialHost(inbound)
            if (host == null) {
                skipped += "no-address"
                continue
            }
            val user: RuntimeInboundUser?
            if (inbound.users.isEmpty()) {
                user = null
            } else {
                val selected = inbound.users.firstOrNull { it.username.isNotBlank() }
                if (selected == null) {
                    skipped += "users"
                    continue
                }
                user = selected
            }
            return Selection.Selected(
                ProxyEndpoint(
                    tag = inbound.tag,
                    type = inbound.type,
                    host = host,
                    port = inbound.port,
                    username = user?.username,
                    password = user?.password,
                ),
            )
        }
        if (skipped.isEmpty()) {
            return Selection.Unavailable("the running configuration has no HTTP or Mixed inbound")
        }
        return Selection.Unavailable("no usable HTTP or Mixed inbound (${skipped.joinToString(", ")})")
    }

    private fun dialHost(inbound: RuntimeInbound): String? {
        val raw =
            inbound.addresses
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf(inbound.listen.orEmpty().trim()) }
                .ifEmpty { listOf("127.0.0.1") }
        for (address in raw) {
            val cleaned = address.removePrefix("[").removeSuffix("]")
            val mapped =
                when (cleaned) {
                    "", "0.0.0.0", "*", "localhost" -> "127.0.0.1"
                    "::", "::0", "0:0:0:0:0:0:0:0" -> "::1"
                    else -> cleaned
                }
            if (mapped.isNotEmpty()) return mapped
        }
        return null
    }
}

/**
 * The one subscription download policy.
 *
 * All subscription entry points (first URL import, remote profile creation, edit screen, dashboard
 * single/batch updates and the periodic worker) go through [fetch]. It never uses the old
 * unrouted `HTTPClient` anymore:
 *
 *  1. snapshot the running instance's HTTP/Mixed inbound (kernel runtime snapshot when available;
 *     otherwise the receipt-confirmed applied document - never the UI selection or a disk file);
 *  2. download through that inbound as an explicit HTTP proxy (Proxy-Authorization Basic when the
 *     inbound declares users) so the kernel's own domain routing decides the exit;
 *  3. a proxy-path failure is classified: target HTTP status / TLS verification / 407 are terminal
 *     and never trigger a direct request; a connectivity/protocol failure falls back once to a
 *     direct download ONLY when the user's setting allows it;
 *  4. if the running generation changed while the request was in flight the failed request is
 *     retried once against the NEW generation's inbound - never against a stale endpoint;
 *  5. cancellation is rethrown as CancellationException: no retry and no fallback.
 */
object SubscriptionFetcher {
    /** The User-Agent subscription body requests send on first import and every refresh. */
    const val SUBSCRIPTION_USER_AGENT = "sing-box/1.15.0"

    /** Single, central default for the user-visible direct fallback switch. */
    const val DEFAULT_ALLOW_DIRECT_FALLBACK = true

    const val CONNECT_TIMEOUT_MS = 10_000L
    const val READ_TIMEOUT_MS = 30_000L
    const val WRITE_TIMEOUT_MS = 10_000L
    const val CALL_TIMEOUT_MS = 60_000L

    enum class FailureKind {
        INVALID_URL,
        NO_PROXY,
        PROXY_AUTH,
        PROXY_UNREACHABLE,
        PROXY_PROTOCOL,
        TARGET_HTTP,
        TARGET_TLS,
        CONFIG_CHANGED,
    }

    class SubscriptionFetchException(
        val kind: FailureKind,
        message: String,
        val route: String? = null,
        val proxyFailure: String? = null,
        cause: Throwable? = null,
    ) : Exception(message, cause) {
        val fallbackAllowed: Boolean
            get() = kind == FailureKind.PROXY_UNREACHABLE || kind == FailureKind.PROXY_PROTOCOL
    }

    enum class UsedRoute {
        PROXY,
        DIRECT,
        DIRECT_FALLBACK,
    }

    data class Result(
        val content: String,
        val route: UsedRoute,
        /** e.g. `mixed[mixed-in] 127.0.0.1:2080` or `direct` */
        val routeLabel: String,
        /** Non-null only when the update went direct after the proxy path failed. */
        val fallbackReason: String?,
        val proxyFailures: Int,
        val directAttempts: Int,
    ) {
        /** Human-readable notice for the UI/log when a fallback happened; null otherwise. */
        val notice: String?
            get() =
                fallbackReason?.let {
                    "Subscription proxy path failed ($it); this update was fetched directly."
                }
    }

    suspend fun fetch(
        url: String,
        userAgent: String = SUBSCRIPTION_USER_AGENT,
        allowDirectFallback: Boolean = DEFAULT_ALLOW_DIRECT_FALLBACK,
        snapshot: () -> RuntimeInboundSnapshot? = { AppRuntimeProxySource.current() },
    ): Result {
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || (parsed.scheme != "http" && parsed.scheme != "https")) {
            throw SubscriptionFetchException(FailureKind.INVALID_URL, "Invalid subscription URL")
        }

        var generationRetryUsed = false
        var proxyFailures = 0

        while (true) {
            val current = snapshot()
            when (val selection = RuntimeInboundSelector.select(current)) {
                is RuntimeInboundSelector.Selection.Unavailable -> {
                    val reason = selection.reason
                    if (allowDirectFallback) {
                        return directAfterFailure(
                            url = parsed.toString(),
                            userAgent = userAgent,
                            proxyFailure = reason,
                            proxyFailures = proxyFailures,
                            route = null,
                        )
                    }
                    throw SubscriptionFetchException(
                        FailureKind.NO_PROXY,
                        "No usable subscription proxy: $reason; direct fallback is disabled",
                    )
                }

                is RuntimeInboundSelector.Selection.Selected -> {
                    val endpoint = selection.endpoint
                    proxyFailures++
                    try {
                        val content = viaProxy(parsed.toString(), userAgent, endpoint)
                        return Result(
                            content = content,
                            route = UsedRoute.PROXY,
                            routeLabel = endpoint.label,
                            fallbackReason = null,
                            proxyFailures = proxyFailures,
                            directAttempts = 0,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: SubscriptionFetchException) {
                        if (!failure.fallbackAllowed) {
                            // 407 / target HTTP error / TLS verification / invalid URL: these are
                            // answers from the proxy or target, not a broken proxy path, and a
                            // silent direct retry would hide them or leak the request.
                            throw failure
                        }
                        val after = snapshot()
                        val generationChanged = !current!!.sameGeneration(after)
                        if (generationChanged && !generationRetryUsed) {
                            // The old generation's inbound is gone (switch in progress). Retry once
                            // against whatever runs NOW; this stays on the proxy path.
                            generationRetryUsed = true
                            continue
                        }
                        if (generationChanged) {
                            throw SubscriptionFetchException(
                                FailureKind.CONFIG_CHANGED,
                                "The running configuration changed while updating the subscription; retry",
                                route = endpoint.label,
                                proxyFailure = failure.message,
                                cause = failure,
                            )
                        }
                        if (allowDirectFallback) {
                            return directAfterFailure(
                                url = parsed.toString(),
                                userAgent = userAgent,
                                proxyFailure = "${endpoint.label}: ${failure.message}",
                                proxyFailures = proxyFailures,
                                route = endpoint.label,
                            )
                        }
                        throw failure
                    }
                }
            }
        }
    }

    private suspend fun viaProxy(url: String, userAgent: String, endpoint: ProxyEndpoint): String {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(endpoint.host, endpoint.port))
        val builder = baseClientBuilder().proxy(proxy)
        val username = endpoint.username
        if (username != null) {
            val password = endpoint.password.orEmpty()
            builder.proxyAuthenticator { _, response ->
                // One challenge only: present the credential once. A second 407 is final and is
                // reported as a proxy authentication failure instead of looping forever.
                if (response.request.header("Proxy-Authorization") != null) {
                    null
                } else {
                    response.request.newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(username, password, Charsets.UTF_8))
                        .build()
                }
            }
        }
        val client = builder.build()
        try {
            return execute(client, buildRequest(url, userAgent), endpoint.label)
        } catch (failure: SubscriptionFetchException) {
            throw failure
        } catch (ssl: SSLException) {
            // Once the tunnel is up the TLS session is with the target, not the proxy.
            throw SubscriptionFetchException(
                FailureKind.TARGET_TLS,
                "Subscription server TLS verification failed (via ${endpoint.label}): ${safeMessage(ssl)}",
                route = endpoint.label,
                cause = ssl,
            )
        } catch (io: IOException) {
            val message = safeMessage(io)
            val authFailure =
                message.contains("authenticate with proxy", ignoreCase = true) ||
                    message.contains("HTTP 407", ignoreCase = true)
            if (authFailure) {
                throw SubscriptionFetchException(
                    FailureKind.PROXY_AUTH,
                    "Proxy authentication failed (HTTP 407) via ${endpoint.label}",
                    route = endpoint.label,
                    cause = io,
                )
            }
            val protocolFailure =
                io is java.net.ProtocolException ||
                    message.contains("unexpected", ignoreCase = true) ||
                    message.contains("protocol", ignoreCase = true) ||
                    message.contains("malformed", ignoreCase = true) ||
                    message.contains("unexpected end of stream", ignoreCase = true)
            throw SubscriptionFetchException(
                if (protocolFailure) FailureKind.PROXY_PROTOCOL else FailureKind.PROXY_UNREACHABLE,
                "Subscription proxy ${endpoint.label} failed: $message",
                route = endpoint.label,
                cause = io,
            )
        } finally {
            shutdown(client)
        }
    }

    private suspend fun directAfterFailure(
        url: String,
        userAgent: String,
        proxyFailure: String,
        proxyFailures: Int,
        route: String?,
    ): Result {
        val client = baseClientBuilder().proxy(Proxy.NO_PROXY).build()
        try {
            val content = execute(client, buildRequest(url, userAgent), "direct")
            return Result(
                content = content,
                route = UsedRoute.DIRECT_FALLBACK,
                routeLabel = "direct",
                fallbackReason = proxyFailure,
                proxyFailures = proxyFailures,
                directAttempts = 1,
            )
        } catch (failure: SubscriptionFetchException) {
            if (route == null) throw failure
            throw SubscriptionFetchException(
                failure.kind,
                "${failure.message}; the proxy path had failed first: $proxyFailure",
                route = route,
                proxyFailure = proxyFailure,
                cause = failure,
            )
        } catch (ssl: SSLException) {
            throw SubscriptionFetchException(
                FailureKind.TARGET_TLS,
                "Direct subscription TLS verification failed: ${safeMessage(ssl)}",
                proxyFailure = proxyFailure,
                cause = ssl,
            )
        } catch (io: IOException) {
            throw SubscriptionFetchException(
                FailureKind.PROXY_UNREACHABLE,
                "Direct subscription fetch failed: ${safeMessage(io)}" +
                    if (route == null) "" else "; the proxy path had failed first: $proxyFailure",
                route = route,
                proxyFailure = proxyFailure,
                cause = io,
            )
        } finally {
            shutdown(client)
        }
    }

    private fun baseClientBuilder(): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            // No hidden retry after a proxy failure: the one direct fallback is decided here and
            // counted by the caller, never by OkHttp's connection recovery.
            .retryOnConnectionFailure(false)
            .followRedirects(true)
            .followSslRedirects(true)

    private fun buildRequest(url: String, userAgent: String): Request {
        val builder = Request.Builder().url(url).header("User-Agent", userAgent).get()
        val parsed = url.toHttpUrlOrNull()
        if (parsed != null && parsed.username.isNotEmpty()) {
            // Preserve the old libbox SetURL contract: URL userinfo becomes Basic auth to the
            // subscription origin. This is NOT the proxy credential and never leaves the origin.
            builder.header("Authorization", Credentials.basic(parsed.username, parsed.password, Charsets.UTF_8))
        }
        return builder.build()
    }

    private suspend fun execute(client: OkHttpClient, request: Request, routeLabel: String): String {
        val response = await(client, request)
        response.use { result ->
            val code = result.code
            if (code == 407) {
                throw SubscriptionFetchException(
                    FailureKind.PROXY_AUTH,
                    "Proxy authentication failed (HTTP 407) via $routeLabel",
                    route = routeLabel,
                )
            }
            if (code != 200) {
                throw SubscriptionFetchException(
                    FailureKind.TARGET_HTTP,
                    "Subscription server returned HTTP $code" +
                        if (routeLabel == "direct") "" else " (via $routeLabel)",
                    route = routeLabel,
                )
            }
            return result.body?.string() ?: ""
        }
    }

    private suspend fun await(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (continuation.isActive) {
                            continuation.resume(response) { _, value, _ -> value.close() }
                        } else {
                            response.close()
                        }
                    }
                },
            )
        }

    private fun shutdown(client: OkHttpClient) {
        runCatching { client.dispatcher.executorService.shutdown() }
        runCatching { client.connectionPool.evictAll() }
    }

    private fun safeMessage(error: Throwable): String {
        // Never surface URL userinfo or query strings in a message shown to the user/log.
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        return raw
            .replace(Regex("//[^/@\\s]+@"), "//")
            .replace(Regex("\\?[^\\s]*"), "?…")
            .take(240)
    }
}
