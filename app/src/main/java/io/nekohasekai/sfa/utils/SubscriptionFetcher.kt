package io.nekohasekai.sfa.utils

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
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
 *
 * [httpVersions] is the inbound's actual HTTP version capability: the client's explicit HTTP proxy
 * transport speaks HTTP/1.1 (plain proxy request or CONNECT), so only entries that include 1 can
 * be used. Missing capability is treated as "not HTTP/1.1" (unavailable), never assumed.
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
    val httpVersions: List<Int> = listOf(1, 2),
) {
    /** Data-class toString would include the credential list: keep it out of every log/message. */
    override fun toString(): String =
        "RuntimeInbound(tag=$tag, type=$type, listen=$listen, addresses=$addresses, port=$port, " +
            "network=$network, tls=$tls, users=${users.size}, httpVersions=$httpVersions)"
}

data class RuntimeInboundUser(
    val username: String,
    val password: String,
) {
    override fun toString(): String = "RuntimeInboundUser(username=$username, password=***)"
}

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

    override fun toString(): String =
        "RuntimeInboundSnapshot(instanceId=$instanceId, activeRevision=$activeRevision, source=$source, inbounds=$inbounds)"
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

    override fun toString(): String = "ProxyEndpoint($label, authenticated=$authenticated)"
}

/**
 * A kernel runtime snapshot that must not be silently replaced by the receipt snapshot: the method
 * exists but failed, the document is not JSON, `supported` is not true, `apiVersion` is not the
 * version this client understands, or a field does not match the schema.
 */
class RuntimeSnapshotException(message: String) : Exception(message)

/**
 * Deterministic choice among the inbounds of the running instance:
 *
 *  - only `http` and `mixed` inbounds speak the HTTP proxy protocol we need;
 *  - only HTTP/1.1-capable inbounds are usable (`httpVersions` must contain 1): a HTTP/2-only
 *    inbound has no HTTP/1.1 CONNECT proxy capability and is skipped with that reason;
 *  - never a TLS-enabled inbound over a plaintext proxy connection (`tls == true` is skipped);
 *  - `network` must allow TCP when the snapshot states it (empty/non-TCP is skipped);
 *  - the port must be the real, non-zero listening port;
 *  - addresses are used as the kernel reports them (IPv6-only `::` comes as `::1`; the receipt
 *    document maps wildcard 0.0.0.0 -> 127.0.0.1 and :: -> ::1 itself);
 *  - several eligible inbounds: the first one in the snapshot order is used - the kernel reports
 *    configuration creation order, the receipt document keeps configuration order;
 *  - users: the first credential with a non-blank username in the declared `users` order is used
 *    for Proxy-Authorization (that choice can matter: sing-box rules may match `auth_user`); no
 *    users = no auth; an inbound that declares users but none usable is skipped, never anonymous.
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
            if (1 !in inbound.httpVersions) {
                skipped += "no-http1"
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
 *  3. verify the pinned `(instanceId, activeRevision)` at connection admission (nosec - before the
 *     request is written) and again after the response body was read, before returning content;
 *     a result from a superseded generation is discarded and retried once against the new one;
 *  4. a proxy-path failure is classified: target HTTP status / TLS verification / body read /
 *     407 / CONNECT rejection are terminal and never trigger a fallback; only "no usable proxy"
 *     or "the proxy TCP connection is actually unreachable" may fall back, once, to a request
 *     made without the subscription proxy when the user's setting allows it;
 *  5. if the running generation changed while the request was in flight the failed request is
 *     retried once against the NEW generation's inbound - never against a stale endpoint;
 *  6. cancellation is rethrown as CancellationException: no retry and no fallback.
 *
 * "Without the subscription proxy" (OkHttp `Proxy.NO_PROXY`) only removes our explicit HTTP
 * proxy. Android VPN/TUN routing still applies to that connection; it is NOT "bypassing the VPN".
 */
object SubscriptionFetcher {
    /** The User-Agent subscription body requests send on first import and every refresh. */
    const val SUBSCRIPTION_USER_AGENT = "sing-box/1.15.0"

    /** Single, central default for the user-visible fallback switch. */
    const val DEFAULT_ALLOW_DIRECT_FALLBACK = true

    const val CONNECT_TIMEOUT_MS = 10_000L
    const val READ_TIMEOUT_MS = 30_000L
    const val WRITE_TIMEOUT_MS = 10_000L
    const val CALL_TIMEOUT_MS = 60_000L

    private const val ROUTE_WITHOUT_PROXY = "without-subscription-proxy"
    private const val CONFIG_CHANGED_MESSAGE =
        "The running configuration changed while updating the subscription; retry"

    enum class FailureKind {
        INVALID_URL,
        NO_PROXY,
        RUNTIME_UNAVAILABLE,
        PROXY_AUTH,
        PROXY_CONNECT_REJECTED,
        PROXY_PROTOCOL,
        PROXY_UNREACHABLE,
        TARGET_HTTP,
        TARGET_TLS,
        TARGET_READ,
        TARGET_PROTOCOL,
        CONFIG_CHANGED,
    }

    class SubscriptionFetchException(
        val kind: FailureKind,
        message: String,
        val route: String? = null,
        val proxyFailure: String? = null,
        cause: Throwable? = null,
    ) : Exception(message, cause) {
        /** Only an actually unreachable proxy TCP connection is retryable without the proxy. */
        val fallbackAllowed: Boolean
            get() = kind == FailureKind.PROXY_UNREACHABLE
    }

    enum class UsedRoute {
        PROXY,

        /** No explicit subscription proxy: the request used the device's ordinary network stack. */
        DIRECT,

        /** The proxy path failed first; the one allowed request without the subscription proxy ran. */
        DIRECT_FALLBACK,
    }

    data class Result(
        val content: String,
        val route: UsedRoute,
        /** e.g. `mixed[mixed-in] 127.0.0.1:2080` or `without-subscription-proxy` */
        val routeLabel: String,
        /** Non-null only when the update ran without the subscription proxy after its path failed. */
        val fallbackReason: String?,
        val proxyFailures: Int,
        /** Requests made without the subscription proxy (they may still traverse Android VPN/TUN). */
        val directAttempts: Int,
    ) {
        /** Human-readable notice for the UI/log when a fallback happened; null otherwise. */
        val notice: String?
            get() =
                fallbackReason?.let {
                    "Subscription proxy path failed ($it); this update was fetched without the subscription proxy."
                }
    }

    suspend fun fetch(
        url: String,
        userAgent: String = SUBSCRIPTION_USER_AGENT,
        allowDirectFallback: Boolean = DEFAULT_ALLOW_DIRECT_FALLBACK,
        snapshot: () -> RuntimeInboundSnapshot? = { AppRuntimeProxySource.current() },
        /** Test seam (TLS trust for the local HTTPS origin); production leaves this null. */
        clientConfig: ((OkHttpClient.Builder) -> Unit)? = null,
    ): Result {
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || (parsed.scheme != "http" && parsed.scheme != "https")) {
            throw SubscriptionFetchException(FailureKind.INVALID_URL, "Invalid subscription URL")
        }

        var generationRetryUsed = false
        var proxyFailures = 0

        while (true) {
            val current = loadSnapshot(snapshot)
            when (val selection = RuntimeInboundSelector.select(current)) {
                is RuntimeInboundSelector.Selection.Unavailable -> {
                    if (generationRetryUsed) {
                        // A generation existed before this fetch and the switch is in progress:
                        // the runtime is temporarily unavailable. This is NOT the "no proxy at
                        // first" situation the user's fallback setting is for - never send a
                        // request without the subscription proxy during the reload window.
                        throw SubscriptionFetchException(
                            FailureKind.CONFIG_CHANGED,
                            "The running configuration changed during the update and the new generation is temporarily unavailable; retry",
                        )
                    }
                    val reason = selection.reason
                    if (allowDirectFallback) {
                        return withoutProxyAfterFailure(
                            url = parsed.toString(),
                            userAgent = userAgent,
                            proxyFailure = reason,
                            proxyFailures = proxyFailures,
                            route = null,
                            clientConfig = clientConfig,
                        )
                    }
                    throw SubscriptionFetchException(
                        FailureKind.NO_PROXY,
                        "No usable subscription proxy: $reason; fallback without the subscription proxy is disabled",
                    )
                }

                is RuntimeInboundSelector.Selection.Selected -> {
                    val endpoint = selection.endpoint
                    val generation = current!!
                    proxyFailures++
                    try {
                        val content = viaProxy(parsed.toString(), userAgent, endpoint, generation, snapshot, clientConfig)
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
                    } catch (changed: GenerationChanged) {
                        // The generation moved while this request was admitted / being committed.
                        if (!generationRetryUsed) {
                            generationRetryUsed = true
                            continue
                        }
                        throw SubscriptionFetchException(
                            FailureKind.CONFIG_CHANGED,
                            CONFIG_CHANGED_MESSAGE,
                            route = endpoint.label,
                        )
                    } catch (failure: SubscriptionFetchException) {
                        // Check for a generation switch after ANY failure, not only retryable
                        // ones. HTTPS CONNECT happens before the network interceptor, so an old
                        // credential can be rejected with 407 just because the running generation
                        // changed between the snapshot and the CONNECT. Re-read the runtime state:
                        // same generation -> fall through to the failure-kind rules below; changed
                        // -> retry ONCE against the new generation (never a fallback request).
                        val after = loadSnapshot(snapshot)
                        if (!generation.sameGeneration(after)) {
                            // The old generation's inbound is gone (switch in progress). Retry once
                            // against whatever runs NOW; this stays on the proxy path.
                            if (!generationRetryUsed) {
                                generationRetryUsed = true
                                continue
                            }
                            throw SubscriptionFetchException(
                                FailureKind.CONFIG_CHANGED,
                                CONFIG_CHANGED_MESSAGE,
                                route = endpoint.label,
                                proxyFailure = failure.message,
                                cause = failure,
                            )
                        }
                        if (!failure.fallbackAllowed) {
                            // 407 / CONNECT rejection / target HTTP error / TLS verification / body
                            // read failure / runtime schema failure: terminal answers, not a broken
                            // proxy path. A retry without the subscription proxy would hide them.
                            throw failure
                        }
                        if (allowDirectFallback) {
                            return withoutProxyAfterFailure(
                                url = parsed.toString(),
                                userAgent = userAgent,
                                proxyFailure = "${endpoint.label}: ${failure.message}",
                                proxyFailures = proxyFailures,
                                route = endpoint.label,
                                clientConfig = clientConfig,
                            )
                        }
                        throw failure
                    }
                }
            }
        }
    }

    /** Thrown internally when the pinned generation no longer matches the running one. */
    private class GenerationChanged : Exception("running generation changed")

    private class GenerationChangedSignal : IOException("running generation changed")

    private class SnapshotLookupSignal(message: String) : IOException(message)

    /**
     * Generation gate at the ACTUAL admission point: the socket's OutputStream verifies the pinned
     * (instanceId, activeRevision) before every single write, i.e. before the CONNECT request, its
     * Proxy-Authorization, every plain HTTP proxy request and every credential-bearing retry after
     * a 407 challenge reach the wire. OkHttp's own CONNECT / proxy-auth machinery runs before any
     * interceptor, so a network interceptor alone would be too late for these bytes.
     */
    private class GatedSocketFactory(
        private val delegate: SocketFactory,
        private val gate: () -> Unit,
    ) : SocketFactory() {
        override fun createSocket(): Socket = GatedSocket(delegate.createSocket(), gate)

        override fun createSocket(host: String, port: Int): Socket = GatedSocket(delegate.createSocket(host, port), gate)

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = GatedSocket(delegate.createSocket(host, port, localHost, localPort), gate)

        override fun createSocket(address: InetAddress, port: Int): Socket = GatedSocket(delegate.createSocket(address, port), gate)

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int,
        ): Socket = GatedSocket(delegate.createSocket(address, port, localAddress, localPort), gate)
    }

    private class GatedSocket(private val delegate: Socket, private val gate: () -> Unit) : Socket() {
        private val gatedOutput: OutputStream by lazy { GatedOutputStream(delegate.getOutputStream(), gate) }

        override fun connect(endpoint: SocketAddress) {
            delegate.connect(endpoint)
        }

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            delegate.connect(endpoint, timeout)
        }

        override fun getInputStream(): InputStream = delegate.getInputStream()

        override fun getOutputStream(): OutputStream = gatedOutput

        override fun close() = delegate.close()

        override fun isClosed(): Boolean = delegate.isClosed

        override fun isConnected(): Boolean = delegate.isConnected

        override fun isBound(): Boolean = delegate.isBound

        override fun isInputShutdown(): Boolean = delegate.isInputShutdown

        override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown

        override fun shutdownInput() = delegate.shutdownInput()

        override fun shutdownOutput() = delegate.shutdownOutput()

        override fun getInetAddress(): InetAddress? = delegate.inetAddress

        override fun getLocalAddress(): InetAddress = delegate.localAddress

        override fun getPort(): Int = delegate.port

        override fun getLocalPort(): Int = delegate.localPort

        override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress

        override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress

        override fun setSoTimeout(timeout: Int) {
            delegate.soTimeout = timeout
        }

        override fun getSoTimeout(): Int = delegate.soTimeout

        override fun setTcpNoDelay(on: Boolean) {
            delegate.tcpNoDelay = on
        }

        override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay

        override fun toString(): String = "GatedSocket($delegate)"
    }

    private class GatedOutputStream(private val delegate: OutputStream, private val gate: () -> Unit) : OutputStream() {
        override fun write(b: Int) {
            passGate()
            delegate.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            passGate()
            delegate.write(b, off, len)
        }

        /**
         * On a rejected gate, close the stream/socket before throwing. OkHttp's CallServerInterceptor
         * still tries to read a response after a request-write IOException (the server may have
         * answered); closing our socket makes that read fail immediately instead of waiting for the
         * 30s read timeout before the bounded retry can start.
         */
        private fun passGate() {
            try {
                gate()
            } catch (e: IOException) {
                runCatching { close() }
                throw e
            }
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }

    private suspend fun loadSnapshot(snapshot: () -> RuntimeInboundSnapshot?): RuntimeInboundSnapshot? =
        try {
            snapshot()
        } catch (e: RuntimeSnapshotException) {
            throw SubscriptionFetchException(
                FailureKind.RUNTIME_UNAVAILABLE,
                e.message ?: "kernel runtime inbound snapshot unavailable",
            )
        }

    private suspend fun viaProxy(
        url: String,
        userAgent: String,
        endpoint: ProxyEndpoint,
        expected: RuntimeInboundSnapshot,
        snapshot: () -> RuntimeInboundSnapshot?,
        clientConfig: ((OkHttpClient.Builder) -> Unit)?,
    ): String {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(endpoint.host, endpoint.port))
        val builder = baseClientBuilder().proxy(proxy)
        clientConfig?.invoke(builder)
        // Actual admission gate: every byte written to the proxy socket (CONNECT line, CONNECT's
        // Proxy-Authorization, plain HTTP request, post-407 credential retry) first verifies the
        // pinned generation. A changed generation aborts the write before anything reaches the
        // new listener; the fetch loop then retries once against the new generation.
        builder.socketFactory(
            GatedSocketFactory(javax.net.SocketFactory.getDefault()) {
                val live =
                    try {
                        snapshot()
                    } catch (e: RuntimeSnapshotException) {
                        throw SnapshotLookupSignal(e.message ?: "kernel runtime inbound snapshot unavailable")
                    }
                if (!expected.sameGeneration(live)) throw GenerationChangedSignal()
            },
        )
        // Second, defense-in-depth check before each application request (also every redirect):
        // alongside the credential sanitising below. The socket gate already ran before CONNECT.
        builder.addNetworkInterceptor { chain ->
            val live =
                try {
                    snapshot()
                } catch (e: RuntimeSnapshotException) {
                    throw SnapshotLookupSignal(e.message ?: "kernel runtime inbound snapshot unavailable")
                }
            if (!expected.sameGeneration(live)) throw GenerationChangedSignal()
            // OkHttp's RetryAndFollowUpInterceptor only removes `Authorization` on a host change;
            // a Proxy-Authorization header that the HTTP 407 follow-up attached to the request is
            // carried across a redirect and would be written to the target through the CONNECT/TLS
            // tunnel. Strip it for every HTTPS request: proxy credentials belong to the proxy
            // connection (the CONNECT auth challenge is handled inside connectTunnel), never to
            // the origin. Plain HTTP proxy requests keep it because there it is addressed to the
            // proxy itself (absolute-form request line).
            val outgoing = chain.request()
            val requestForNetwork =
                if (outgoing.isHttps && outgoing.header("Proxy-Authorization") != null) {
                    outgoing.newBuilder().removeHeader("Proxy-Authorization").build()
                } else {
                    outgoing
                }
            chain.proceed(requestForNetwork)
        }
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
            val content = execute(client, buildRequest(url, userAgent), endpoint.label)
            // Commit point: after the whole response was read, before its content can be returned.
            val live = loadSnapshot(snapshot)
            if (!expected.sameGeneration(live)) throw GenerationChanged()
            return content
        } catch (failure: SubscriptionFetchException) {
            throw failure
        } catch (changed: GenerationChanged) {
            throw changed
        } catch (ssl: SSLException) {
            // Once the tunnel is up the TLS session is with the target, not the proxy.
            throw SubscriptionFetchException(
                FailureKind.TARGET_TLS,
                "Subscription server TLS verification failed (via ${endpoint.label}): ${safeMessage(ssl)}",
                route = endpoint.label,
                cause = ssl,
            )
        } catch (io: IOException) {
            when {
                io is GenerationChangedSignal -> throw GenerationChanged()
                io is SnapshotLookupSignal ->
                    throw SubscriptionFetchException(
                        FailureKind.RUNTIME_UNAVAILABLE,
                        io.message ?: "kernel runtime inbound snapshot unavailable",
                        route = endpoint.label,
                        cause = io,
                    )
                isProxyAuthFailure(io) ->
                    throw SubscriptionFetchException(
                        FailureKind.PROXY_AUTH,
                        "Proxy authentication failed (HTTP 407) via ${endpoint.label}",
                        route = endpoint.label,
                        cause = io,
                    )
                isProxyConnectFailure(io) ->
                    // The TCP connection to the proxy itself did not come up: refused, no route,
                    // connect timeout. This - and only this - is the retryable "unreachable" class.
                    throw SubscriptionFetchException(
                        FailureKind.PROXY_UNREACHABLE,
                        "Subscription proxy ${endpoint.label} unreachable: ${safeMessage(io)}",
                        route = endpoint.label,
                        cause = io,
                    )
                else -> {
                    val rejectedStatus = connectRejectionStatus(io)
                    if (rejectedStatus != null) {
                        // The proxy answered the CONNECT with an explicit non-407 status (403/502...).
                        throw SubscriptionFetchException(
                            FailureKind.PROXY_CONNECT_REJECTED,
                            "Subscription proxy ${endpoint.label} rejected CONNECT with HTTP $rejectedStatus",
                            route = endpoint.label,
                            cause = io,
                        )
                    }
                    if (io is java.net.ProtocolException) {
                        // Target-side HTTP protocol failure: a redirect loop (OkHttp gives up after
                        // its budget), a malformed status line/headers, etc. Terminal, never a
                        // fallback trigger.
                        throw SubscriptionFetchException(
                            FailureKind.TARGET_PROTOCOL,
                            "Subscription response is not valid HTTP (via ${endpoint.label}): ${safeMessage(io)}",
                            route = endpoint.label,
                            cause = io,
                        )
                    }
                    // Connected, then the proxy/tunnel broke (closed, malformed, stalled): reachable
                    // but unusable; per the reviewed policy this is a terminal error, not a fallback.
                    throw SubscriptionFetchException(
                        FailureKind.PROXY_PROTOCOL,
                        "Subscription proxy ${endpoint.label} failed after connecting: ${safeMessage(io)}",
                        route = endpoint.label,
                        cause = io,
                    )
                }
            }
        } finally {
            shutdown(client)
        }
    }

    private suspend fun withoutProxyAfterFailure(
        url: String,
        userAgent: String,
        proxyFailure: String,
        proxyFailures: Int,
        route: String?,
        clientConfig: ((OkHttpClient.Builder) -> Unit)?,
    ): Result {
        val builder = baseClientBuilder().proxy(Proxy.NO_PROXY)
        clientConfig?.invoke(builder)
        val client = builder.build()
        try {
            val content = execute(client, buildRequest(url, userAgent), ROUTE_WITHOUT_PROXY)
            return Result(
                content = content,
                route = UsedRoute.DIRECT_FALLBACK,
                routeLabel = ROUTE_WITHOUT_PROXY,
                fallbackReason = proxyFailure,
                proxyFailures = proxyFailures,
                directAttempts = 1,
            )
        } catch (failure: SubscriptionFetchException) {
            if (route == null) throw failure
            throw SubscriptionFetchException(
                failure.kind,
                "${failure.message}; the subscription proxy path had failed first: $proxyFailure",
                route = route,
                proxyFailure = proxyFailure,
                cause = failure,
            )
        } catch (ssl: SSLException) {
            throw SubscriptionFetchException(
                FailureKind.TARGET_TLS,
                "Subscription TLS verification failed without the subscription proxy: ${safeMessage(ssl)}",
                proxyFailure = proxyFailure,
                cause = ssl,
            )
        } catch (io: IOException) {
            throw SubscriptionFetchException(
                FailureKind.TARGET_READ,
                "Subscription fetch without the subscription proxy failed: ${safeMessage(io)}" +
                    if (route == null) "" else "; the subscription proxy path had failed first: $proxyFailure",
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
            // No hidden retry after a proxy failure: the one fallback is decided here and counted
            // by the caller, never by OkHttp's connection recovery.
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

    /**
     * One request, including reading the response body, inside one cancellable continuation: a
     * cancellation during the body phase calls `call.cancel()` and releases the socket as well.
     */
    private suspend fun execute(client: OkHttpClient, request: Request, routeLabel: String): String =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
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
                                            if (routeLabel == ROUTE_WITHOUT_PROXY) "" else " (via $routeLabel)",
                                        route = routeLabel,
                                    )
                                }
                                val content =
                                    try {
                                        result.body?.string() ?: ""
                                    } catch (io: IOException) {
                                        // Response headers were 200; a body interruption is a target /
                                        // read failure, never a retryable proxy-unreachable condition.
                                        throw SubscriptionFetchException(
                                            FailureKind.TARGET_READ,
                                            "Reading the subscription response failed (via $routeLabel): ${safeMessage(io)}",
                                            route = routeLabel,
                                            cause = io,
                                        )
                                    }
                                if (continuation.isActive) {
                                    continuation.resume(content)
                                }
                            }
                        } catch (t: Throwable) {
                            if (continuation.isActive) continuation.resumeWithException(t)
                        }
                    }
                },
            )
        }

    private fun isProxyAuthFailure(io: IOException): Boolean {
        val message = io.message ?: ""
        return message.contains("authenticate with proxy", ignoreCase = true) ||
            message.contains("HTTP 407", ignoreCase = true)
    }

    /**
     * True only for a failure to establish the TCP connection to the proxy (refused / no route /
     * connect timeout). A connection that came up and then failed - CONNECT rejection, a closed
     * or malformed response, a read timeout while waiting for the origin - is NOT this class.
     */
    private fun isProxyConnectFailure(io: IOException): Boolean {
        if (io is java.net.ConnectException ||
            io is java.net.NoRouteToHostException ||
            io is java.net.PortUnreachableException
        ) {
            return true
        }
        val message = io.message.orEmpty()
        if (io is java.net.SocketTimeoutException) {
            return message.contains("connect", ignoreCase = true)
        }
        if (io is java.net.SocketException) {
            return message.contains("unreachable", ignoreCase = true) ||
                message.contains("network is down", ignoreCase = true)
        }
        return false
    }

    private val CONNECT_REJECTION = Regex("Unexpected response code for CONNECT:\\s*(\\d+)")

    private fun connectRejectionStatus(io: IOException): Int? =
        CONNECT_REJECTION.find(io.message ?: "")?.groupValues?.getOrNull(1)?.toIntOrNull()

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
