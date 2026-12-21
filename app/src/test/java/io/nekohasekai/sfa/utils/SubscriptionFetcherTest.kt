package io.nekohasekai.sfa.utils

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S-A: the subscription download policy is exercised through a real OkHttp client, real local TCP
 * HTTP servers and a real TCP HTTP proxy (Basic auth / 407 / redirect / CONNECT). Each test counts
 * where the bytes actually went instead of trusting a "viaProxy" flag.
 */
class SubscriptionFetcherTest {
    private fun user(name: String = "alice", password: String = "s3cret") =
        RuntimeInboundUser(name, password)

    private fun snapshot(
        port: Int,
        users: List<RuntimeInboundUser> = emptyList(),
        instanceId: String = "instance-1",
        activeRevision: String = "revision-1",
        host: String = "127.0.0.1",
        type: String = "mixed",
        tag: String = "mixed-in",
    ): RuntimeInboundSnapshot =
        RuntimeInboundSnapshot(
            instanceId = instanceId,
            activeRevision = activeRevision,
            inbounds =
                listOf(
                    RuntimeInbound(
                        tag = tag,
                        type = type,
                        listen = host,
                        addresses = listOf(host),
                        port = port,
                        network = listOf("tcp"),
                        tls = false,
                        users = users,
                    ),
                ),
            source = "kernel",
        )

    private suspend fun failure(
        url: String,
        snapshot: () -> RuntimeInboundSnapshot?,
        allowDirectFallback: Boolean,
    ): SubscriptionFetcher.SubscriptionFetchException {
        try {
            SubscriptionFetcher.fetch(
                url,
                snapshot = snapshot,
                allowDirectFallback = allowDirectFallback,
            )
        } catch (e: SubscriptionFetcher.SubscriptionFetchException) {
            return e
        }
        throw AssertionError("expected SubscriptionFetchException")
    }

    private fun closedPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    // ---------------------------------------------------------------- inbound resolution

    @Test
    fun appliedDocumentMixed2080WithUsersIsResolved() {
        val content =
            """
            {
              // JiejieBox style commented document
              "log": {"level": "error"},
              "inbounds": [
                {"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 2080,
                 "users": [{"username": "alice", "password": "s3cret"}]}
              ]
            }
            """.trimIndent()
        val inbounds = SubscriptionInboundParser.inboundsFromContent(content)
        assertNotNull(inbounds)
        val selection = RuntimeInboundSelector.select(snapshotWith(inbounds!!))
        assertTrue(selection is RuntimeInboundSelector.Selection.Selected)
        val endpoint = (selection as RuntimeInboundSelector.Selection.Selected).endpoint
        assertEquals("mixed", endpoint.type)
        assertEquals("mixed-in", endpoint.tag)
        assertEquals("127.0.0.1", endpoint.host)
        assertEquals(2080, endpoint.port)
        assertEquals("alice", endpoint.username)
        assertEquals("s3cret", endpoint.password)
        assertEquals("mixed[mixed-in] 127.0.0.1:2080", endpoint.label)
    }

    private fun snapshotWith(inbounds: List<RuntimeInbound>) =
        RuntimeInboundSnapshot("instance-1", "revision-1", inbounds, "applied-profile")

    @Test
    fun appliedDocumentHttp7890IsResolved() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"http-in","listen":"127.0.0.1","listen_port":7890}]}""",
            )!!
        val endpoint =
            (RuntimeInboundSelector.select(snapshotWith(inbounds)) as RuntimeInboundSelector.Selection.Selected).endpoint
        assertEquals("http", endpoint.type)
        assertEquals(7890, endpoint.port)
        assertNull(endpoint.username)
    }

    @Test
    fun parseIgnoresCommentsInStringsAndTrailingCommas() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """
                {
                  "log": {"level": "info"}, // trailing comma below is accepted by sing-box too
                  "inbounds": [
                    {"type":"mixed","tag":"a//b","listen":"127.0.0.1","listen_port":2081,},
                  ],
                }
                """.trimIndent(),
            )!!
        assertEquals(1, inbounds.size)
        assertEquals("a//b", inbounds.first().tag)
        assertEquals(2081, inbounds.first().port)
    }

    @Test
    fun wildcardListenersAreDialledThroughLoopback() {
        val ipv4 =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"mixed","tag":"v4","listen":"0.0.0.0","listen_port":2080}]}""",
            )!!
        assertEquals(
            "127.0.0.1",
            (RuntimeInboundSelector.select(snapshotWith(ipv4)) as RuntimeInboundSelector.Selection.Selected).endpoint.host,
        )
        val ipv6 =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"mixed","tag":"v6","listen":"::","listen_port":2080}]}""",
            )!!
        val endpoint =
            (RuntimeInboundSelector.select(snapshotWith(ipv6)) as RuntimeInboundSelector.Selection.Selected).endpoint
        assertEquals("::1", endpoint.host)
        assertEquals("[::1]:2080", endpoint.label.substringAfter(" "))
        val explicitV6 =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"mixed","tag":"v6","listen":"::1","listen_port":2080}]}""",
            )!!
        assertEquals(
            "::1",
            (RuntimeInboundSelector.select(snapshotWith(explicitV6)) as RuntimeInboundSelector.Selection.Selected).endpoint.host,
        )
    }

    @Test
    fun firstEligibleInboundInConfigurationOrderWins() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """
                {"inbounds":[
                  {"type":"mixed","tag":"tls-one","listen":"127.0.0.1","listen_port":1001,"tls":{"enabled":true}},
                  {"type":"mixed","tag":"dynamic-one","listen":"127.0.0.1","listen_port":0},
                  {"type":"socks","tag":"socks-one","listen":"127.0.0.1","listen_port":1080},
                  {"type":"http","tag":"chosen","listen":"127.0.0.1","listen_port":7890},
                  {"type":"mixed","tag":"later","listen":"127.0.0.1","listen_port":2080}
                ]}
                """.trimIndent(),
            )!!
        val endpoint =
            (RuntimeInboundSelector.select(snapshotWith(inbounds)) as RuntimeInboundSelector.Selection.Selected).endpoint
        assertEquals("chosen", endpoint.tag)
        assertEquals(7890, endpoint.port)
    }

    @Test
    fun dynamicPortIsNeverGuessed() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"mixed","tag":"dyn","listen":"127.0.0.1","listen_port":0}]}""",
            )!!
        val selection = RuntimeInboundSelector.select(snapshotWith(inbounds))
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((selection as RuntimeInboundSelector.Selection.Unavailable).reason.contains("dynamic-port"))
    }

    @Test
    fun tlsInboundIsNotUsedAsAPlaintextProxy() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"tls","listen":"127.0.0.1","listen_port":8443,"tls":{"enabled":true}}]}""",
            )!!
        val selection = RuntimeInboundSelector.select(snapshotWith(inbounds))
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((selection as RuntimeInboundSelector.Selection.Unavailable).reason.contains("tls"))
    }

    @Test
    fun http3OnlyInboundHasNoTcpEndpoint() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"h3","listen":"127.0.0.1","listen_port":8443,"version":[3]}]}""",
            )!!
        val selection = RuntimeInboundSelector.select(snapshotWith(inbounds))
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
    }

    @Test
    fun noHttpOrMixedInboundIsUnavailable() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"socks","tag":"s","listen":"127.0.0.1","listen_port":1080}]}""",
            )!!
        val selection = RuntimeInboundSelector.select(snapshotWith(inbounds))
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((selection as RuntimeInboundSelector.Selection.Unavailable).reason.contains("no HTTP or Mixed"))
    }

    @Test
    fun usersPresentButUnusableSkipsInsteadOfConnectingUnauthenticated() {
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"mixed","tag":"bad-users","listen":"127.0.0.1","listen_port":2080,"users":[{"username":"","password":"x"}]}]}""",
            )!!
        val selection = RuntimeInboundSelector.select(snapshotWith(inbounds))
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
    }

    @Test
    fun kernelSnapshotContractIsParsed() {
        val document =
            """
            {"supported":true,"apiVersion":1,"instanceId":"i-9","activeRevision":"r-9",
             "inbounds":[{"tag":"http-in","type":"http","listen":"0.0.0.0","addresses":["127.0.0.1"],
               "port":7890,"network":["tcp"],"tls":false,
               "users":[{"username":"u","password":"p"}]}]}
            """.trimIndent()
        val parsed = SubscriptionInboundParser.parseKernelSnapshot(document)!!
        assertEquals("i-9", parsed.instanceId)
        assertEquals("r-9", parsed.activeRevision)
        assertEquals("kernel", parsed.source)
        val endpoint =
            (RuntimeInboundSelector.select(parsed) as RuntimeInboundSelector.Selection.Selected).endpoint
        assertEquals(7890, endpoint.port)
        assertEquals("127.0.0.1", endpoint.host)
        assertEquals("u", endpoint.username)
        assertEquals("p", endpoint.password)
    }

    @Test
    fun unsupportedKernelDocumentIsRejectedSoTheFallbackCanAnswer() {
        assertNull(SubscriptionInboundParser.parseKernelSnapshot("""{"supported":false,"apiVersion":1}"""))
        assertNull(SubscriptionInboundParser.parseKernelSnapshot("not json"))
        assertNull(SubscriptionInboundParser.parseKernelSnapshot("""{"supported":true,"instanceId":"","activeRevision":"","inbounds":[]}""")?.takeIf { it.instanceId.isNotEmpty() })
    }

    // ---------------------------------------------------------------- real proxy traffic

    @Test
    fun proxyFetchUsesBasicAuthAndLeavesTheDirectServerAtZero() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    val snap = snapshot(proxy.port, listOf(user()))
                    val result =
                        SubscriptionFetcher.fetch(
                            "http://subscription.invalid/sub",
                            snapshot = { snap },
                            allowDirectFallback = true,
                        )
                    assertEquals("PROXY-BODY", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertNull(result.fallbackReason)
                    assertNull(result.notice)
                    assertEquals(1, proxy.authenticated.get())
                    // One challenge round trip: OkHttp answers the proxy's 407 with the
                    // Proxy-Authorization header and the retried request is the one that succeeds.
                    assertEquals(1, proxy.rejected407.get())
                    assertEquals(0, direct.requests.get())
                    assertEquals(listOf("sing-box/1.15.0"), proxy.userAgents.distinct())
                    assertEquals(1, result.proxyFailures)
                    assertEquals(0, result.directAttempts)
                    assertTrue(result.routeLabel.startsWith("mixed[mixed-in] 127.0.0.1:"))
                }
            }
        }

    @Test
    fun wrongProxyPasswordIs407TerminalAndNeverFallsBackToDirect() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    val snap = snapshot(proxy.port, listOf(user("alice", "wrong-password")))
                    val error =
                        failure(direct.url, { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_AUTH, error.kind)
                    assertTrue(error.message!!.contains("407"))
                    assertEquals(0, direct.requests.get())
                    // Challenge + exactly one credential answer that is still rejected; the
                    // authenticator returns null on the second 407 so no loop can start.
                    assertEquals(2, proxy.rejected407.get())
                    assertEquals(0, proxy.authenticated.get())
                    assertTrue(!error.message!!.contains("wrong-password"))
                }
            }
        }

    @Test
    fun missingProxyCredentialIs407AndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    val snap = snapshot(proxy.port, emptyList())
                    val error = failure(direct.url, { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_AUTH, error.kind)
                    assertEquals(0, direct.requests.get())
                }
            }
        }

    @Test
    fun proxyUnreachableWithFallbackDisabledLeavesDirectCountAtZero() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val snap = snapshot(closedPort())
                val error = failure(direct.url, { snap }, allowDirectFallback = false)
                assertTrue(
                    error.kind == SubscriptionFetcher.FailureKind.PROXY_UNREACHABLE ||
                        error.kind == SubscriptionFetcher.FailureKind.PROXY_PROTOCOL,
                )
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun proxyUnreachableWithFallbackAllowedMakesExactlyOneDirectRequestAndReportsTheReason() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val snap = snapshot(closedPort())
                val result =
                    SubscriptionFetcher.fetch(
                        direct.url,
                        snapshot = { snap },
                        allowDirectFallback = true,
                    )
                assertEquals("DIRECT-BODY", result.content)
                assertEquals(SubscriptionFetcher.UsedRoute.DIRECT_FALLBACK, result.route)
                assertEquals("direct", result.routeLabel)
                assertNotNull(result.fallbackReason)
                assertTrue(result.fallbackReason!!.contains("failed"))
                assertNotNull(result.notice)
                assertTrue(result.notice!!.contains("directly"))
                assertEquals(1, result.proxyFailures)
                assertEquals(1, result.directAttempts)
                assertEquals(1, direct.requests.get())
            }
        }

    @Test
    fun noUsableInboundWithFallbackDisabledLeavesDirectCountAtZero() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val error =
                    failure(
                        direct.url,
                        { RuntimeInboundSnapshot("i", "r", emptyList(), "kernel") },
                        allowDirectFallback = false,
                    )
                assertEquals(SubscriptionFetcher.FailureKind.NO_PROXY, error.kind)
                assertTrue(error.message!!.contains("no HTTP or Mixed"))
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun noRunningCoreWithFallbackDisabledLeavesDirectCountAtZero() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val error = failure(direct.url, { null }, allowDirectFallback = false)
                assertEquals(SubscriptionFetcher.FailureKind.NO_PROXY, error.kind)
                assertTrue(error.message!!.contains("no confirmed running configuration"))
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun noUsableInboundWithFallbackAllowedGoesDirectOnce() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val result =
                    SubscriptionFetcher.fetch(
                        direct.url,
                        snapshot = { RuntimeInboundSnapshot("i", "r", emptyList(), "kernel") },
                        allowDirectFallback = true,
                    )
                assertEquals(SubscriptionFetcher.UsedRoute.DIRECT_FALLBACK, result.route)
                assertNotNull(result.notice)
                assertEquals(1, direct.requests.get())
                assertEquals(1, result.directAttempts)
            }
        }

    @Test
    fun targetHttpErrorThroughTheProxyIsNotAProxyFailureAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy(status = 404, body = "missing").use { proxy ->
                    val snap = snapshot(proxy.port)
                    val error = failure(direct.url, { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.TARGET_HTTP, error.kind)
                    assertTrue(error.message!!.contains("404"))
                    assertTrue(error.message!!.contains(proxy.port.toString()))
                    assertEquals(0, direct.requests.get())
                    assertEquals(1, proxy.requests.get())
                }
            }
        }

    @Test
    fun proxyDroppingTheConnectionFallsBackOnlyOnce() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy(mode = TestHttpProxy.Mode.CLOSE).use { proxy ->
                    val snap = snapshot(proxy.port)
                    val result =
                        SubscriptionFetcher.fetch(
                            direct.url,
                            snapshot = { snap },
                            allowDirectFallback = true,
                        )
                    assertEquals(SubscriptionFetcher.UsedRoute.DIRECT_FALLBACK, result.route)
                    assertEquals(1, direct.requests.get())
                    assertEquals(1, proxy.accepted.get())
                    assertEquals(1, result.proxyFailures)
                    assertEquals(1, result.directAttempts)
                }
            }
        }

    @Test
    fun redirectStaysOnTheProxyAndCountsBothRequestsThere() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy().use { proxy ->
                    proxy.redirectTo = "http://redirect.invalid/final"
                    val snap = snapshot(proxy.port)
                    val result =
                        SubscriptionFetcher.fetch(
                            "http://subscription.invalid/sub",
                            snapshot = { snap },
                            allowDirectFallback = true,
                        )
                    assertEquals("PROXY-BODY", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals(2, proxy.requests.get())
                    assertEquals(0, direct.requests.get())
                }
            }
        }

    @Test
    fun httpsTargetUsesConnectThroughTheAuthenticatedProxyAndTlsFailureNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                // A plain TCP server that immediately sends garbage: the TLS handshake inside the
                // CONNECT tunnel fails, which is a TARGET_TLS failure, not a proxy failure.
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { fakeTls ->
                    val fakePort = fakeTls.localPort
                    val serverThread =
                        Thread {
                            runCatching {
                                val socket = fakeTls.accept()
                                socket.getOutputStream().write("this is not tls\r\n".toByteArray())
                                socket.getOutputStream().flush()
                                socket.close()
                            }
                        }.apply { isDaemon = true; start() }
                    TestHttpProxy("alice", "s3cret").use { proxy ->
                        val snap = snapshot(proxy.port, listOf(user()))
                        val error =
                            failure("https://127.0.0.1:$fakePort/sub", { snap }, allowDirectFallback = true)
                        assertEquals(SubscriptionFetcher.FailureKind.TARGET_TLS, error.kind)
                        assertEquals(0, direct.requests.get())
                        assertTrue(proxy.methods.contains("CONNECT"))
                        assertEquals(1, proxy.authenticated.get())
                        assertEquals(0, proxy.rejected407.get())
                    }
                    serverThread.join(1000)
                }
            }
        }

    @Test
    fun generationChangeRetriesOnceAgainstTheNewProxyAndNeverGoesDirect() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    val oldGen = snapshot(closedPort(), instanceId = "instance-old", activeRevision = "rev-old")
                    val newGen = snapshot(proxy.port, listOf(user()), instanceId = "instance-new", activeRevision = "rev-new")
                    var calls = 0
                    val provider = {
                        calls++
                        if (calls == 1) oldGen else newGen
                    }
                    val result =
                        SubscriptionFetcher.fetch(
                            "http://subscription.invalid/sub",
                            snapshot = provider,
                            allowDirectFallback = false,
                        )
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals("PROXY-BODY", result.content)
                    assertEquals(1, proxy.authenticated.get())
                    assertEquals(0, direct.requests.get())
                    assertEquals(2, result.proxyFailures)
                }
            }
        }

    @Test
    fun secondGenerationChangeDuringTheBoundedRetryIsConfigChangedWithoutDirect() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val oldGen = snapshot(closedPort(), instanceId = "instance-old", activeRevision = "rev-old")
                val midGen = snapshot(closedPort(), instanceId = "instance-mid", activeRevision = "rev-mid")
                val newGen = snapshot(closedPort(), instanceId = "instance-new", activeRevision = "rev-new")
                var calls = 0
                val provider = {
                    calls++
                    when {
                        calls == 1 -> oldGen
                        calls <= 3 -> midGen
                        else -> newGen
                    }
                }
                val error =
                    failure(
                        direct.url,
                        provider,
                        allowDirectFallback = true,
                    )
                assertEquals(SubscriptionFetcher.FailureKind.CONFIG_CHANGED, error.kind)
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun cancellationNeverTriggersARetryOrADirectRequest() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy(mode = TestHttpProxy.Mode.HANG).use { proxy ->
                    val snap = snapshot(proxy.port)
                    var caught: Throwable? = null
                    val job =
                        launch {
                            try {
                                SubscriptionFetcher.fetch(
                                    direct.url,
                                    snapshot = { snap },
                                    allowDirectFallback = true,
                                )
                            } catch (e: Throwable) {
                                caught = e
                            }
                        }
                    withTimeout(5_000) {
                        while (proxy.accepted.get() == 0) delay(10)
                    }
                    job.cancel()
                    job.join()
                    delay(200)
                    assertTrue(job.isCancelled)
                    assertEquals(0, direct.requests.get())
                    assertEquals(1, proxy.accepted.get())
                    assertTrue(caught == null || caught is CancellationException)
                }
            }
        }

    // ---------------------------------------------------------------- receipt-backed runtime

    @Test
    fun applyReceiptOnlyBecomesTheRuntimeSnapshotWhenItConfirmsTheRunningInstance() {
        val content =
            """{"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":2080}]}"""
        val revision = ProfileApply.revisionOf(content)
        ActiveCoreRuntime.clearAll()

        // A succeeding receipt for ANOTHER document must not be adopted.
        val other = """{"inbounds":[]}"""
        ActiveCoreRuntime.recordApplyOutcome(
            content,
            """{"ok":true,"report":{"instanceId":"i-0","activeRevision":"${ProfileApply.revisionOf(other)}"}}""",
        )
        assertNull(ActiveCoreRuntime.appliedProfile())

        ActiveCoreRuntime.recordApplyOutcome(
            content,
            """{"ok":true,"report":{"instanceId":"i-1","activeRevision":"$revision"}}""",
        )
        assertEquals("i-1", ActiveCoreRuntime.appliedProfile()?.instanceId)
        assertEquals(revision, ActiveCoreRuntime.appliedProfile()?.activeRevision)

        // A retained refusal keeps the old snapshot only when the receipt still names it.
        ActiveCoreRuntime.recordApplyOutcome(
            other,
            """{"ok":false,"report":{"instanceId":"i-1","activeRevision":"$revision","retained":true}}""",
        )
        assertEquals("i-1", ActiveCoreRuntime.appliedProfile()?.instanceId)

        // A receipt for a new instance / different revision means the old generation is gone.
        ActiveCoreRuntime.recordApplyOutcome(
            content,
            """{"ok":false,"report":{"instanceId":"i-2","activeRevision":"$revision"}}""",
        )
        assertNull(ActiveCoreRuntime.appliedProfile())
        ActiveCoreRuntime.clearAll()
    }

    @Test
    fun receiptSnapshotSourceParsesTheConfirmedDocumentAndOldKernelStillWorks() {
        val content =
            """{"inbounds":[{"type":"mixed","tag":"mixed-in","listen":"127.0.0.1","listen_port":2080,
               "users":[{"username":"u","password":"p"}]}]}"""
        val revision = ProfileApply.revisionOf(content)
        ActiveCoreRuntime.clearAll()
        ActiveCoreRuntime.recordApplyOutcome(
            content,
            """{"ok":true,"report":{"instanceId":"i-1","activeRevision":"$revision"}}""",
        )
        val snapshot = AppRuntimeProxySource.current()
        assertNotNull(snapshot)
        assertEquals("applied-profile", snapshot!!.source)
        assertEquals("i-1", snapshot.instanceId)
        assertEquals(2080, snapshot.inbounds.single().port)
        assertEquals("u", snapshot.inbounds.single().users.single().username)
        ActiveCoreRuntime.clearAll()
    }
}
