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
        assertTrue((selection as RuntimeInboundSelector.Selection.Unavailable).reason.contains("no-http1"))
    }

    @Test
    fun h2OnlyInboundIsUnavailableBecauseThereIsNoHttp11ConnectProxy() {
        val fromDocument =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"h2","listen":"127.0.0.1","listen_port":8443,"version":[2]}]}""",
            )!!
        val a = RuntimeInboundSelector.select(snapshotWith(fromDocument))
        assertTrue(a is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((a as RuntimeInboundSelector.Selection.Unavailable).reason.contains("no-http1"))

        val fromKernel =
            SubscriptionInboundParser.parseKernelSnapshot(
                """{"supported":true,"apiVersion":1,"instanceId":"i","activeRevision":"r",
                   "inbounds":[{"tag":"h2","type":"http","listen":"127.0.0.1","addresses":["127.0.0.1"],
                     "port":8443,"network":["tcp"],"tls":false,"httpVersions":[2],"users":[]}]}""",
            )
        val b = RuntimeInboundSelector.select(fromKernel)
        assertTrue(b is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((b as RuntimeInboundSelector.Selection.Unavailable).reason.contains("no-http1"))
    }

    @Test
    fun missingHttpVersionsIsUnavailableNotAssumedToBeHttp11() {
        val parsed =
            SubscriptionInboundParser.parseKernelSnapshot(
                """{"supported":true,"apiVersion":1,"instanceId":"i","activeRevision":"r",
                   "inbounds":[{"tag":"old","type":"mixed","listen":"127.0.0.1","addresses":["127.0.0.1"],
                     "port":2080,"network":["tcp"],"tls":false,"users":[]}]}""",
            )
        val selection = RuntimeInboundSelector.select(parsed)
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((selection as RuntimeInboundSelector.Selection.Unavailable).reason.contains("no-http1"))
    }

    @Test
    fun ipv6OnlyKernelAddressIsDialledAsIpv6NotGuessedAsIpv4() {
        val parsed =
            SubscriptionInboundParser.parseKernelSnapshot(
                """{"supported":true,"apiVersion":1,"instanceId":"i","activeRevision":"r",
                   "inbounds":[{"tag":"v6","type":"mixed","listen":"::","addresses":["::1"],
                     "port":2080,"network":["tcp"],"tls":false,"httpVersions":[1,2],"users":[]}]}""",
            )
        val endpoint =
            (RuntimeInboundSelector.select(parsed) as RuntimeInboundSelector.Selection.Selected).endpoint
        assertEquals("::1", endpoint.host)
        assertEquals("[::1]:2080", endpoint.label.substringAfter(" "))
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
               "port":7890,"network":["tcp"],"tls":false,"httpVersions":[1,2],
               "users":[{"username":"u","password":"p"}]}]}
            """.trimIndent()
        val parsed = SubscriptionInboundParser.parseKernelSnapshot(document)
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
    fun kernelDocumentSchemaErrorsAreRuntimeSnapshotExceptions() {
        val badDocuments =
            listOf(
                """{"supported":false,"apiVersion":1,"instanceId":"","activeRevision":"","inbounds":[]}""",
                "not json",
                """{"supported":true,"instanceId":"i","activeRevision":"r","inbounds":[]}""",
                """{"supported":true,"apiVersion":2,"instanceId":"i","activeRevision":"r","inbounds":[]}""",
                """{"supported":true,"apiVersion":1,"instanceId":"i","activeRevision":"r","inbounds":"nope"}""",
                """{"supported":true,"apiVersion":1,"instanceId":"i","activeRevision":"r","inbounds":[42]}""",
                "[]",
            )
        for (document in badDocuments) {
            var threw = false
            try {
                SubscriptionInboundParser.parseKernelSnapshot(document)
            } catch (e: RuntimeSnapshotException) {
                threw = true
                assertTrue(e.message!!.isNotBlank())
            }
            assertTrue("schema rejection expected for $document", threw)
        }
        val empty =
            SubscriptionInboundParser.parseKernelSnapshot(
                """{"supported":true,"apiVersion":1,"instanceId":"","activeRevision":"","inbounds":[]}""",
            )
        assertEquals("", empty.instanceId)
        assertTrue(empty.inbounds.isEmpty())
        assertTrue(RuntimeInboundSelector.select(empty) is RuntimeInboundSelector.Selection.Unavailable)
    }

    @Test
    fun credentialBearingDataClassesRedactPasswordsInToString() {
        val inbound = snapshot(2080, listOf(user("alice", "top-secret-password"))).inbounds.single()
        val snap = snapshot(2080, listOf(user("alice", "top-secret-password")))
        val endpoint =
            (RuntimeInboundSelector.select(snap) as RuntimeInboundSelector.Selection.Selected).endpoint
        for (text in listOf(inbound.toString(), snap.toString(), endpoint.toString())) {
            assertTrue(text.contains("alice") || !text.contains("password"))
            assertTrue("password leaked in $text", !text.contains("top-secret-password"))
        }
    }

    @Test
    fun firstValidUserInDeclaredOrderIsChosenDeterministicallyForAuthUserRouting() {
        val alice = user("alice", "a-pass")
        val bob = user("bob", "b-pass")
        val ab = snapshot(2080, listOf(alice, bob))
        val ba = snapshot(2080, listOf(bob, alice))
        assertEquals(
            "alice",
            (RuntimeInboundSelector.select(ab) as RuntimeInboundSelector.Selection.Selected).endpoint.username,
        )
        assertEquals(
            "bob",
            (RuntimeInboundSelector.select(ba) as RuntimeInboundSelector.Selection.Selected).endpoint.username,
        )
        // A user with a blank name is not a credential; the next valid user is chosen.
        val blankFirst = snapshot(2080, listOf(RuntimeInboundUser("", "x"), bob))
        assertEquals(
            "bob",
            (RuntimeInboundSelector.select(blankFirst) as RuntimeInboundSelector.Selection.Selected).endpoint.username,
        )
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
                assertEquals("without-subscription-proxy", result.routeLabel)
                assertNotNull(result.fallbackReason)
                assertTrue(result.fallbackReason!!.contains("unreachable"))
                assertNotNull(result.notice)
                assertTrue(result.notice!!.contains("without the subscription proxy"))
                assertTrue(!result.notice!!.contains("bypass", ignoreCase = true))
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
    fun proxyDroppingTheConnectionAfterAcceptIsTerminalAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy(mode = TestHttpProxy.Mode.CLOSE).use { proxy ->
                    val snap = snapshot(proxy.port)
                    // The TCP connection to the proxy came up, so this is NOT "proxy unreachable":
                    // a reachable proxy that drops the connection is a terminal protocol failure.
                    val error = failure(direct.url, { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_PROTOCOL, error.kind)
                    assertEquals(0, direct.requests.get())
                    assertEquals(1, proxy.accepted.get())
                }
            }
        }

    @Test
    fun malformedProxyResponseIsTerminalAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy(mode = TestHttpProxy.Mode.GARBAGE).use { proxy ->
                    val snap = snapshot(proxy.port)
                    val error = failure(direct.url, { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.TARGET_PROTOCOL, error.kind)
                    assertEquals(0, direct.requests.get())
                }
            }
        }

    @Test
    fun redirectLoopIsTerminalAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy().use { proxy ->
                    proxy.redirectTo = "http://loop.invalid/loop"
                    val snap = snapshot(proxy.port)
                    val error = failure(direct.url, { snap }, allowDirectFallback = true)
                    // OkHttp fails after its redirect budget with ProtocolException; that is a
                    // target-side protocol failure, terminal, with no fallback request.
                    assertEquals(SubscriptionFetcher.FailureKind.TARGET_PROTOCOL, error.kind)
                    assertEquals(0, direct.requests.get())
                    assertTrue(error.message!!.contains("follow-up", ignoreCase = true))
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
                                fakeTls.accept().use { socket ->
                                    // Do not answer or close before OkHttp has parsed the CONNECT
                                    // response and sent its ClientHello. Closing with that request
                                    // still unread makes the OS reset the relay's upstream socket,
                                    // which can discard the garbage and turn the expected TLS error
                                    // into a 30 second read timeout.
                                    val input = socket.getInputStream()
                                    check(input.read() >= 0)
                                    socket.getOutputStream().write("this is not tls\r\n".toByteArray())
                                    socket.getOutputStream().flush()
                                    // Drain the rest of the ClientHello until the client closes
                                    // after rejecting the garbage. Otherwise the close itself can
                                    // reset the relay before it has delivered those bytes.
                                    val drain = ByteArray(8192)
                                    while (input.read(drain) >= 0) {}
                                }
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

    // ---------------------------------------------------------------- runtime source compatibility rules

    @Test
    fun appRuntimeSourceUsesKernelSnapshotWhenTheMethodExists() {
        val applied = ActiveCoreRuntime.AppliedProfile("a-1", "ar-1", """{"inbounds":[]}""")
        val doc =
            """{"supported":true,"apiVersion":1,"instanceId":"k-1","activeRevision":"kr-1",
               "inbounds":[{"tag":"m","type":"mixed","listen":"127.0.0.1","addresses":["127.0.0.1"],
                 "port":2080,"network":["tcp"],"tls":false,"httpVersions":[1,2],
                 "users":[{"username":"u","password":"p"}]}]}"""
        val resolved = AppRuntimeProxySource.resolve(SaFakeSnapshotServer { doc }, applied)!!
        assertEquals("kernel", resolved.source)
        assertEquals("k-1", resolved.instanceId)
        assertEquals(2080, resolved.inbounds.single().port)
    }

    @Test
    fun appRuntimeSourceFallsBackToReceiptOnlyWhenTheMethodIsMissing() {
        val content = """{"inbounds":[{"type":"mixed","tag":"m","listen":"127.0.0.1","listen_port":2080}]}"""
        val applied = ActiveCoreRuntime.AppliedProfile("a-1", ProfileApply.revisionOf(content), content)
        val resolved = AppRuntimeProxySource.resolve(SaNoSnapshotMethod(), applied)!!
        assertEquals("applied-profile", resolved.source)
        assertEquals("a-1", resolved.instanceId)
        assertEquals(2080, resolved.inbounds.single().port)
    }

    @Test
    fun appRuntimeSourceTreatsKernelFailureOrBadSchemaAsExplicitErrorNotFallback() {
        val applied = ActiveCoreRuntime.AppliedProfile("a-1", "ar-1", """{"inbounds":[]}""")
        val servers =
            listOf(
                SaFakeSnapshotServer { throw IllegalStateException("kernel invocation exploded") },
                SaFakeSnapshotServer { "not json" },
                SaFakeSnapshotServer { """{"supported":false,"apiVersion":1,"inbounds":[]}""" },
                SaFakeSnapshotServer { """{"supported":true,"apiVersion":2,"inbounds":[]}""" },
                SaFakeSnapshotServer { """{"supported":true,"instanceId":"k","activeRevision":"r"}""" },
                SaFakeSnapshotServer { """{"supported":true,"apiVersion":1,"inbounds":[42]}""" },
            )
        for (server in servers) {
            var threw = false
            try {
                AppRuntimeProxySource.resolve(server, applied)
            } catch (e: RuntimeSnapshotException) {
                threw = true
                assertTrue(e.message!!.isNotBlank())
            }
            assertTrue("RuntimeSnapshotException expected instead of a receipt fallback", threw)
        }
    }

    @Test
    fun appRuntimeSourceEmptyInstanceIdMeansNoRunningCoreEvenWithAnAppliedProfile() {
        val applied = ActiveCoreRuntime.AppliedProfile("a-1", "ar-1", """{"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":2080}]}""")
        val doc = """{"supported":true,"apiVersion":1,"instanceId":"","activeRevision":"","inbounds":[]}"""
        assertNull(AppRuntimeProxySource.resolve(SaFakeSnapshotServer { doc }, applied))
    }

    @Test
    fun appRuntimeSourceEmptyInboundsIsAuthoritativeNotAReceiptFallback() {
        val applied = ActiveCoreRuntime.AppliedProfile("a-1", "ar-1", """{"inbounds":[{"type":"mixed","listen":"127.0.0.1","listen_port":2080}]}""")
        val doc = """{"supported":true,"apiVersion":1,"instanceId":"k-1","activeRevision":"kr-1","inbounds":[]}"""
        val resolved = AppRuntimeProxySource.resolve(SaFakeSnapshotServer { doc }, applied)!!
        assertEquals("kernel", resolved.source)
        assertTrue(resolved.inbounds.isEmpty())
        assertTrue(RuntimeInboundSelector.select(resolved) is RuntimeInboundSelector.Selection.Unavailable)
    }

    @Test
    fun runtimeSnapshotSchemaFailureDuringFetchIsTerminalNotAFallback() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val error =
                    failure(
                        direct.url,
                        { throw RuntimeSnapshotException("unsupported kernel runtime inbound snapshot apiVersion=2") },
                        allowDirectFallback = true,
                    )
                assertEquals(SubscriptionFetcher.FailureKind.RUNTIME_UNAVAILABLE, error.kind)
                assertEquals(0, direct.requests.get())
            }
        }

    // ---------------------------------------------------------------- tightened classification

    @Test
    fun httpsConnectRejectionWithAnExplicitStatusIsTerminalAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    proxy.connectStatus = 403
                    val snap = snapshot(proxy.port, listOf(user()))
                    val error = failure("https://127.0.0.1:443/probe", { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_CONNECT_REJECTED, error.kind)
                    assertTrue(error.message!!.contains("403"))
                    assertEquals(0, direct.requests.get())
                    assertTrue(proxy.methods.contains("CONNECT"))
                }
            }
        }

    @Test
    fun bodyReadInterruptionAfter200IsTerminalAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret", mode = TestHttpProxy.Mode.TRUNCATE_BODY).use { proxy ->
                    val snap = snapshot(proxy.port, listOf(user()))
                    val error = failure(direct.url, { snap }, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.TARGET_READ, error.kind)
                    assertTrue(error.message!!.contains("response", ignoreCase = true))
                    assertEquals(0, direct.requests.get())
                    assertEquals(1, proxy.requests.get())
                }
            }
        }

    @Test
    fun cancellationDuringBodyReadCancelsAndNeverFallsBack() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret", mode = TestHttpProxy.Mode.HANG_BODY).use { proxy ->
                    val snap = snapshot(proxy.port, listOf(user()))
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
                        while (proxy.requests.get() == 0) delay(10)
                    }
                    // Let OkHttp receive the 200 headers and start reading the stalled body.
                    delay(250)
                    job.cancel()
                    withTimeout(2_000) { job.join() }
                    delay(150)
                    assertTrue(job.isCancelled)
                    assertEquals(0, direct.requests.get())
                    assertEquals(1, proxy.authenticated.get())
                    assertTrue(caught == null || caught is CancellationException)
                }
            }
        }

    // ---------------------------------------------------------------- generation covers the request

    @Test
    fun samePortGenerationChangeWithNewPasswordDiscardsTheOldResponse() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "old-pass").use { proxy ->
                    val gen1 =
                        snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-1", activeRevision = "rev-1")
                    val gen2 =
                        snapshot(proxy.port, listOf(user("alice", "new-pass")), instanceId = "gen-2", activeRevision = "rev-2")
                    val state = java.util.concurrent.atomic.AtomicReference(gen1)
                    proxy.bodyFor = { count -> if (count == 1) "OLD-GEN-RESPONSE" else "NEW-GEN-RESPONSE" }
                    proxy.onRequest = {
                        if (proxy.authenticated.get() == 1) {
                            // same port, same tag/type: only the password and the generation changed
                            state.set(gen2)
                            proxy.expectedPassword = "new-pass"
                        }
                    }
                    val result =
                        SubscriptionFetcher.fetch(
                            direct.url,
                            snapshot = { state.get() },
                            allowDirectFallback = true,
                        )
                    assertEquals("NEW-GEN-RESPONSE", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals(2, proxy.authenticated.get())
                    assertEquals(0, direct.requests.get())
                }
            }
        }

    @Test
    fun samePortGenerationChangeWithNewRouteDiscardsTheOldResponse() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    val gen1 =
                        snapshot(proxy.port, listOf(user()), instanceId = "gen-1", activeRevision = "rev-1")
                    val gen2 =
                        snapshot(proxy.port, listOf(user()), instanceId = "gen-2", activeRevision = "rev-2")
                    val state = java.util.concurrent.atomic.AtomicReference(gen1)
                    proxy.bodyFor = { count -> if (count == 1) "OLD-ROUTE-RESPONSE" else "NEW-ROUTE-RESPONSE" }
                    proxy.onRequest = {
                        if (proxy.authenticated.get() == 1) {
                            // same port and same credential: the new generation's route rule sends
                            // the request elsewhere; the old response must not be committed.
                            state.set(gen2)
                        }
                    }
                    val result =
                        SubscriptionFetcher.fetch(
                            direct.url,
                            snapshot = { state.get() },
                            allowDirectFallback = true,
                        )
                    assertEquals("NEW-ROUTE-RESPONSE", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals(2, proxy.authenticated.get())
                    assertEquals(0, direct.requests.get())
                }
            }
        }

    // ---------------------------------------------------------------- credentials never reach the origin

    @Test
    fun crossHostRedirectDropsOriginAuthorizationAndProxyAuthorizationNeverReachesTheTarget() =
        runBlocking {
            CountingHttpServer("TARGET-FINAL").use { target ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    proxy.forwardToPort = target.port
                    target.redirectLocation = "http://other.example:80/final"
                    val snap = snapshot(proxy.port, listOf(user()))
                    val result =
                        SubscriptionFetcher.fetch(
                            "http://user:origin-secret@origin.example:80/start",
                            snapshot = { snap },
                            allowDirectFallback = true,
                        )
                    assertEquals("TARGET-FINAL", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals(2, target.requests.get())
                    // URL userinfo Basic auth was sent to its own origin once and dropped on the
                    // cross-host redirect (same as OkHttp's Authorization-on-host-change rule).
                    assertEquals(1, target.authorizationHeaders.size)
                    assertEquals(
                        java.util.Base64.getEncoder().encodeToString("user:origin-secret".toByteArray()),
                        target.authorizationHeaders.single().removePrefix("Basic "),
                    )
                    assertEquals(0, target.proxyAuthorizationHeaders.size)
                    assertEquals(listOf("sing-box/1.15.0"), target.userAgents.distinct())
                    assertTrue(proxy.proxyAuthorizationValues.isNotEmpty())
                }
            }
        }

    @Test
    fun httpToHttpsRedirectDoesNotLeakProxyAuthorizationToTheTlsOrigin() =
        runBlocking {
            CountingHttpServer().use { direct ->
                CountingHttpServer().use { origin ->
                    val keystore = javaClass.getResourceAsStream("/sa-test-tls.p12") ?: error("sa-test-tls.p12 missing")
                    TlsRecordingServer(keystore).use { tls ->
                        TestHttpProxy("alice", "s3cret").use { proxy ->
                            proxy.forwardToPort = origin.port
                            origin.redirectLocation = "https://127.0.0.1:${tls.port}/final"
                            val snap = snapshot(proxy.port, listOf(user()))
                            val result =
                                SubscriptionFetcher.fetch(
                                    direct.url,
                                    snapshot = { snap },
                                    allowDirectFallback = true,
                                    clientConfig = { builder ->
                                        builder.sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
                                    },
                                )
                            assertEquals("TLS-OK", result.content)
                            assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                            assertEquals(0, direct.requests.get())
                            assertEquals(1, origin.requests.get())
                            assertEquals(0, origin.proxyAuthorizationHeaders.size)
                            assertEquals(1, tls.requests.get())
                            val tlsHeaders = tls.headers.single()
                            assertTrue(
                                "Proxy-Authorization leaked to the TLS origin: $tlsHeaders",
                                !tlsHeaders.containsKey("proxy-authorization"),
                            )
                            assertTrue(proxy.proxyAuthorizationValues.isNotEmpty())
                            assertTrue(proxy.methods.contains("CONNECT"))
                        }
                    }
                }
            }
        }

    @Test
    fun httpsThroughAuthenticatedProxyNeverLeaksProxyAuthorizationToTheTlsOrigin() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val keystore = javaClass.getResourceAsStream("/sa-test-tls.p12") ?: error("sa-test-tls.p12 missing")
                TlsRecordingServer(keystore).use { tls ->
                    TestHttpProxy("alice", "s3cret").use { proxy ->
                        val snap = snapshot(proxy.port, listOf(user()))
                        val result =
                            SubscriptionFetcher.fetch(
                                "https://127.0.0.1:${tls.port}/direct-tls",
                                snapshot = { snap },
                                allowDirectFallback = true,
                                clientConfig = { builder ->
                                    builder.sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
                                },
                            )
                        assertEquals("TLS-OK", result.content)
                        assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                        assertEquals(0, direct.requests.get())
                        assertEquals(1, tls.requests.get())
                        assertTrue(tls.headers.single().filterKeys { it == "proxy-authorization" }.isEmpty())
                        assertTrue(proxy.methods.contains("CONNECT"))
                        assertTrue(proxy.authenticated.get() >= 1)
                    }
                }
            }
        }

    @Test
    fun directHttpsToTlsRecordingServerWorksWithInjectedTrust() =
        runBlocking {
            val keystore = javaClass.getResourceAsStream("/sa-test-tls.p12") ?: error("sa-test-tls.p12 missing")
            TlsRecordingServer(keystore).use { tls ->
                val result =
                    SubscriptionFetcher.fetch(
                        "https://127.0.0.1:${tls.port}/direct",
                        snapshot = { null },
                        allowDirectFallback = true,
                        clientConfig = { builder -> builder.sslSocketFactory(tls.sslSocketFactory, tls.trustManager) },
                    )
                assertEquals("TLS-OK", result.content)
                assertEquals(SubscriptionFetcher.UsedRoute.DIRECT_FALLBACK, result.route)
                assertEquals(1, tls.requests.get())
            }
        }

    @Test
    fun multiUserInboundUsesTheFirstDeclaredCredentialAndSendsItOnlyToTheProxy() =
        runBlocking {
            TestHttpProxy("alice", "a-pass").use { proxy ->
                val snap = snapshot(proxy.port, listOf(user("alice", "a-pass"), user("bob", "b-pass")))
                val result =
                    SubscriptionFetcher.fetch(
                        "http://multi-user.invalid/sub",
                        snapshot = { snap },
                        allowDirectFallback = false,
                    )
                assertEquals("PROXY-BODY", result.content)
                assertEquals(1, proxy.authenticated.get())
                assertEquals(
                    "Basic " + java.util.Base64.getEncoder().encodeToString("alice:a-pass".toByteArray()),
                    proxy.proxyAuthorizationValues.last(),
                )
            }
        }

    @Test
    fun proxyPathSendsTheTargetHostnameToTheProxyWithoutLocalDns() =
        runBlocking {
            TestHttpProxy().use { proxy ->
                val snap = snapshot(proxy.port)
                val result =
                    SubscriptionFetcher.fetch(
                        "http://this-host-does-not-resolve.invalid/sub",
                        snapshot = { snap },
                        allowDirectFallback = false,
                    )
                assertEquals("PROXY-BODY", result.content)
                assertTrue(proxy.targets.contains("http://this-host-does-not-resolve.invalid/sub"))
            }
        }

    @Test
    fun unreachableProxyWithFallbackDisabledDoesNoDnsLookupAndTouchesNoTarget() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val snap = snapshot(closedPort())
                val error =
                    failure(
                        "http://no-such-host.invalid:${direct.port}/sub",
                        { snap },
                        allowDirectFallback = false,
                    )
                // The failure is the proxy TCP connect (ConnectException), not a target DNS error
                // and not a request to the target server.
                assertEquals(SubscriptionFetcher.FailureKind.PROXY_UNREACHABLE, error.kind)
                assertTrue(error.message!!.contains("unreachable"))
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun kernelSnapshotDynamicPortIsUnavailableNotGuessed() {
        val parsed =
            SubscriptionInboundParser.parseKernelSnapshot(
                """{"supported":true,"apiVersion":1,"instanceId":"i","activeRevision":"r",
                   "inbounds":[{"tag":"dyn","type":"mixed","listen":"127.0.0.1","addresses":["127.0.0.1"],
                     "port":0,"network":["tcp"],"tls":false,"httpVersions":[1,2],"users":[]}]}""",
            )
        val selection = RuntimeInboundSelector.select(parsed)
        assertTrue(selection is RuntimeInboundSelector.Selection.Unavailable)
        assertTrue((selection as RuntimeInboundSelector.Selection.Unavailable).reason.contains("dynamic-port"))
    }

    // ---------------------------------------------------------------- fix2 polish (E1 + nits)

    @Test
    fun httpsConnectGenerationChangeWithNewPasswordRetriesTheNewGeneration() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val keystore = javaClass.getResourceAsStream("/sa-test-tls.p12") ?: error("sa-test-tls.p12 missing")
                TlsRecordingServer(keystore).use { tls ->
                    TestHttpProxy("alice", "old-pass").use { proxy ->
                        val gen1 =
                            snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-1", activeRevision = "rev-1")
                        val gen2 =
                            snapshot(proxy.port, listOf(user("alice", "new-pass")), instanceId = "gen-2", activeRevision = "rev-2")
                        val state = java.util.concurrent.atomic.AtomicReference(gen1)
                        val firstRequest = java.util.concurrent.atomic.AtomicBoolean(true)
                        proxy.beforeAuth = {
                            if (firstRequest.compareAndSet(true, false)) {
                                // The generation switches after the initial snapshot was read but
                                // BEFORE the HTTPS CONNECT is authorized (CONNECT precedes the
                                // network interceptor, so this path cannot rely on that check).
                                state.set(gen2)
                                proxy.expectedPassword = "new-pass"
                            }
                        }
                        val result =
                            SubscriptionFetcher.fetch(
                                "https://127.0.0.1:${tls.port}/connect-gen",
                                snapshot = { state.get() },
                                allowDirectFallback = true,
                                clientConfig = { builder ->
                                    builder.sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
                                },
                            )
                        assertEquals("TLS-OK", result.content)
                        assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                        assertEquals(0, direct.requests.get())
                        assertEquals(1, proxy.authenticated.get())
                        assertEquals(1, tls.requests.get())
                        assertTrue(tls.headers.single().filterKeys { it == "proxy-authorization" }.isEmpty())
                        // OkHttp sends proxy credentials preemptively on CONNECT, so the first
                        // CONNECT carried the (now stale) old-generation credential and got one
                        // 407; the generation re-check then retried with the new credential.
                        assertEquals(1, proxy.rejected407.get())
                        assertTrue(
                            proxy.proxyAuthorizationValues.any {
                                it == "Basic " + java.util.Base64.getEncoder().encodeToString("alice:old-pass".toByteArray())
                            },
                        )
                        assertTrue(
                            proxy.proxyAuthorizationValues.any {
                                it == "Basic " + java.util.Base64.getEncoder().encodeToString("alice:new-pass".toByteArray())
                            },
                        )
                    }
                }
            }
        }

    @Test
    fun httpsConnectWrongPasswordWithUnchangedGenerationRemainsTerminal() =
        runBlocking {
            val keystore = javaClass.getResourceAsStream("/sa-test-tls.p12") ?: error("sa-test-tls.p12 missing")
            TlsRecordingServer(keystore).use { tls ->
                TestHttpProxy("alice", "s3cret").use { proxy ->
                    val snap = snapshot(proxy.port, listOf(user("alice", "wrong-password")))
                    val error =
                        failure(
                            "https://127.0.0.1:${tls.port}/wrong-connect",
                            { snap },
                            allowDirectFallback = true,
                        )
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_AUTH, error.kind)
                    assertTrue(error.message!!.contains("407"))
                    // No fallback request reached the TLS origin directly.
                    assertEquals(0, tls.requests.get())
                }
            }
        }

    @Test
    fun anyFailureKindRechecksTheGenerationAndRetriesOnceOnANewGeneration() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "s3cret", status = 404, body = "missing").use { proxy ->
                    val gen1 = snapshot(proxy.port, listOf(user()), instanceId = "gen-1", activeRevision = "rev-1")
                    val gen2 = snapshot(proxy.port, listOf(user()), instanceId = "gen-2", activeRevision = "rev-2")
                    val state = java.util.concurrent.atomic.AtomicReference(gen1)
                    proxy.onRequest = {
                        if (proxy.authenticated.get() == 1) state.set(gen2)
                    }
                    val error = failure(direct.url, { state.get() }, allowDirectFallback = true)
                    // TARGET_HTTP is terminal, but the generation had changed after the first
                    // response: it was retried once against gen2 (second 404, same generation now).
                    assertEquals(SubscriptionFetcher.FailureKind.TARGET_HTTP, error.kind)
                    assertEquals(2, proxy.requests.get())
                    assertEquals(0, direct.requests.get())
                }
            }
        }

    @Test
    fun appliedProfileToStringRedactsTheContentWithCredentials() {
        val profile =
            ActiveCoreRuntime.AppliedProfile(
                "i-1",
                "rev-1",
                """{"inbounds":[{"type":"mixed","users":[{"username":"alice","password":"super-secret"}]}]}""",
            )
        val text = profile.toString()
        assertTrue(text.contains("AppliedProfile"))
        assertTrue(text.contains("i-1"))
        assertTrue(!text.contains("super-secret"))
        assertTrue(!text.contains("users"))
    }

    @Test
    fun emptyVersionListMeansTheKernelDefaultHttp11LikeAnAbsentField() {
        val explicitEmpty =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"empty","listen":"127.0.0.1","listen_port":7890,"version":[]}]}""",
            )!!
        assertEquals(listOf(1, 2), explicitEmpty.single().httpVersions)
        assertTrue(
            RuntimeInboundSelector.select(snapshotWith(explicitEmpty)) is RuntimeInboundSelector.Selection.Selected,
        )
        val absent =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"absent","listen":"127.0.0.1","listen_port":7890}]}""",
            )!!
        assertEquals(listOf(1, 2), absent.single().httpVersions)
        val one =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"v1","listen":"127.0.0.1","listen_port":7890,"version":[1]}]}""",
            )!!
        assertEquals(listOf(1), one.single().httpVersions)
        assertTrue(RuntimeInboundSelector.select(snapshotWith(one)) is RuntimeInboundSelector.Selection.Selected)
        val two =
            SubscriptionInboundParser.inboundsFromContent(
                """{"inbounds":[{"type":"http","tag":"v2","listen":"127.0.0.1","listen_port":7890,"version":[2]}]}""",
            )!!
        assertTrue(RuntimeInboundSelector.select(snapshotWith(two)) is RuntimeInboundSelector.Selection.Unavailable)
    }

    // ---------------------------------------------------------------- fix3: generation gate before any write

    @Test
    fun httpsGenerationChangeBeforeConnectWriteAbortsBeforeAnyByteEvenIfNewListenerAcceptsOldPassword() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val keystore = javaClass.getResourceAsStream("/sa-test-tls.p12") ?: error("sa-test-tls.p12 missing")
                TlsRecordingServer(keystore).use { tls ->
                    TestHttpProxy("alice", "old-pass").use { proxy ->
                        val gen1 =
                            snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-1", activeRevision = "rev-1")
                        val gen2 =
                            snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-2", activeRevision = "rev-2")
                        val calls = java.util.concurrent.atomic.AtomicInteger()
                        val provider: () -> RuntimeInboundSnapshot? = {
                            if (calls.incrementAndGet() == 1) gen1 else gen2
                        }
                        val result =
                            SubscriptionFetcher.fetch(
                                "https://127.0.0.1:${tls.port}/before-connect-write",
                                snapshot = provider,
                                allowDirectFallback = true,
                                clientConfig = { builder ->
                                    builder.sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
                                },
                            )
                        assertEquals("TLS-OK", result.content)
                        assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                        assertEquals(0, direct.requests.get())
                        // gen2 accepts the SAME old password, but the gen1 CONNECT was never written:
                        // the listener saw only the gen2 retry's CONNECT and no 407 at all.
                        assertEquals(listOf("CONNECT"), proxy.methods.toList())
                        assertEquals(0, proxy.rejected407.get())
                        assertEquals(1, proxy.authenticated.get())
                        assertEquals(1, tls.requests.get())
                        assertTrue(tls.headers.single().filterKeys { it == "proxy-authorization" }.isEmpty())
                    }
                }
            }
        }

    @Test
    fun plainHttpGenerationChangeBetweenAdmissionCheckAndWriteIsStillCaughtByTheSocketGate() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "old-pass", body = "NEW-GEN-RESPONSE").use { proxy ->
                    val gen1 =
                        snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-1", activeRevision = "rev-1")
                    val gen2 =
                        snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-2", activeRevision = "rev-2")
                    val calls = java.util.concurrent.atomic.AtomicInteger()
                    // call 1 = loop snapshot, call 2 = network interceptor (still gen1), call 3 = the
                    // first socket write gate -> gen2: the interceptor check already passed, so only
                    // the pre-write socket gate can stop the old-generation HTTP request.
                    val provider: () -> RuntimeInboundSnapshot? = {
                        if (calls.incrementAndGet() <= 2) gen1 else gen2
                    }
                    val result =
                        SubscriptionFetcher.fetch(
                            direct.url,
                            snapshot = provider,
                            allowDirectFallback = true,
                        )
                    assertEquals("NEW-GEN-RESPONSE", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals(0, direct.requests.get())
                    // Exactly one request reached the proxy (the gen2 retry); the admission-passed
                    // gen1 request was aborted before its first byte was written.
                    assertEquals(1, proxy.requests.get())
                    assertEquals(1, proxy.authenticated.get())
                    assertEquals(1, proxy.rejected407.get())
                }
            }
        }

    @Test
    fun proxyChallengeGenerationChangeNeverSendsTheOldCredentialToTheNewListener() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy("alice", "old-pass").use { proxy ->
                    val gen1 =
                        snapshot(proxy.port, listOf(user("alice", "old-pass")), instanceId = "gen-1", activeRevision = "rev-1")
                    val gen2 =
                        snapshot(proxy.port, listOf(user("alice", "new-pass")), instanceId = "gen-2", activeRevision = "rev-2")
                    val state = java.util.concurrent.atomic.AtomicReference(gen1)
                    // Flip after the first 407 challenge was written: the credential-bearing retry
                    // must NOT send the old password to the new listener.
                    proxy.onRejected = {
                        if (proxy.rejected407.get() == 1) {
                            state.set(gen2)
                            proxy.expectedPassword = "new-pass"
                        }
                    }
                    val result =
                        SubscriptionFetcher.fetch(
                            direct.url,
                            snapshot = { state.get() },
                            allowDirectFallback = true,
                        )
                    assertEquals("PROXY-BODY", result.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, result.route)
                    assertEquals(0, direct.requests.get())
                    assertEquals(2, proxy.rejected407.get())
                    assertEquals(1, proxy.authenticated.get())
                    assertEquals(1, proxy.requests.get())
                    val oldPassHeader =
                        "Basic " + java.util.Base64.getEncoder().encodeToString("alice:old-pass".toByteArray())
                    assertTrue(
                        "old credential was sent to the new listener: ${proxy.proxyAuthorizationValues}",
                        proxy.proxyAuthorizationValues.none { it == oldPassHeader },
                    )
                }
            }
        }

    @Test
    fun generationRetryWindowWithoutAStartedInstanceNeverFallsBackToNoProxy() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val gen1 = snapshot(closedPort(), listOf(user()), instanceId = "gen-1", activeRevision = "rev-1")
                val calls = java.util.concurrent.atomic.AtomicInteger()
                val provider: () -> RuntimeInboundSnapshot? = {
                    if (calls.incrementAndGet() == 1) gen1 else null
                }
                val error = failure(direct.url, provider, allowDirectFallback = true)
                assertEquals(SubscriptionFetcher.FailureKind.CONFIG_CHANGED, error.kind)
                assertTrue(error.message!!.contains("temporarily unavailable"))
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun generationRetryWindowWithEmptyInboundsNeverFallsBackToNoProxy() =
        runBlocking {
            CountingHttpServer().use { direct ->
                val gen1 = snapshot(closedPort(), listOf(user()), instanceId = "gen-1", activeRevision = "rev-1")
                val emptyGen = RuntimeInboundSnapshot("gen-2", "rev-2", emptyList(), "kernel")
                val calls = java.util.concurrent.atomic.AtomicInteger()
                val provider: () -> RuntimeInboundSnapshot? = {
                    if (calls.incrementAndGet() == 1) gen1 else emptyGen
                }
                val error = failure(direct.url, provider, allowDirectFallback = true)
                assertEquals(SubscriptionFetcher.FailureKind.CONFIG_CHANGED, error.kind)
                assertEquals(0, direct.requests.get())
            }
        }

    @Test
    fun admissionGateSeeingNoStartedInstanceDuringRetryNeverFallsBackToNoProxy() =
        runBlocking {
            CountingHttpServer().use { direct ->
                TestHttpProxy().use { proxy ->
                    val gen1 = snapshot(proxy.port, emptyList(), instanceId = "gen-1", activeRevision = "rev-1")
                    val calls = java.util.concurrent.atomic.AtomicInteger()
                    val provider: () -> RuntimeInboundSnapshot? = {
                        if (calls.incrementAndGet() == 1) gen1 else null
                    }
                    val error = failure(direct.url, provider, allowDirectFallback = true)
                    assertEquals(SubscriptionFetcher.FailureKind.CONFIG_CHANGED, error.kind)
                    assertEquals(0, direct.requests.get())
                    assertEquals(0, proxy.requests.get())
                }
            }
        }
}

/** Reflection fakes for AppRuntimeProxySource.resolve: public classes/methods like CommandServer. */
class SaFakeSnapshotServer(private val answer: () -> String) {
    fun runningInboundsSnapshot(): String = answer()
}

class SaNoSnapshotMethod
