package io.nekohasekai.sfa.utils

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * S-A real-kernel traffic evidence (host JVM, real sing-box binary built from the read-only kernel
 * worktree, real TCP exits with request counters).
 *
 * Opt-in: only runs when S_A_KERNEL_BIN points at a sing-box executable and S_A_OUT_DIR is set.
 * Normal unit tests skip it. It proves, with counts rather than logs:
 *   - the active mixed inbound on 2080 with Basic auth is really used as an explicit HTTP proxy;
 *   - domain suffix routing sends sub.proxy.test to the test node exit (PROXY-EXIT counter) and
 *     sub.directexit.test to the direct outbound (DIRECT-EXIT counter);
 *   - wrong / missing credentials are HTTP 407 and never fall back;
 *   - a second generation with only a custom http inbound on 7890 works the same way;
 *   - an unreachable proxy with fallback disabled leaves DIRECT-EXIT at zero, with fallback
 *     allowed makes exactly one direct request and reports the reason.
 */
class RealKernelTrafficTest {
    private val kernelBin: String? =
        System.getenv("S_A_KERNEL_BIN")?.takeIf { it.isNotBlank() }
            ?: listOf(
                File("build/s-a-tools/sing-box.exe"),
                File("app/build/s-a-tools/sing-box.exe"),
            ).firstOrNull { it.exists() }?.absolutePath
    private val outDir: File =
        System.getenv("S_A_OUT_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File("build/s-a-real-kernel").absoluteFile

    private fun awaitPort(host: String, port: Int, timeoutMs: Long = 20_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), 250) }
                return true
            } catch (_: Exception) {
                Thread.sleep(100)
            }
        }
        return false
    }

    private fun startKernel(config: File, log: File, vararg ports: Int): Process {
        val command = listOf(kernelBin!!, "run", "-c", config.absolutePath, "--disable-color")
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log)
        val process = builder.start()
        // Wait for the kernel's own "started" line first: waiting on the port can race a previous
        // generation that is still closing its listener (the port would answer for the wrong one).
        val startedDeadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < startedDeadline) {
            val text = if (log.exists()) log.readText() else ""
            if (text.contains("sing-box started")) break
            check(process.isAlive) { "sing-box exited before starting; log: " + text.takeLast(800) }
            Thread.sleep(100)
        }
        check(log.readText().contains("sing-box started")) {
            "sing-box did not report started; log tail: " + log.readLines().takeLast(20).joinToString("\n")
        }
        for (port in ports) {
            // The host's own sing-box-daemon already owns 127.0.0.1:7890, so the test kernel binds
            // the custom http inbound on the loopback alias 127.0.0.2:7890 (same port number).
            val host = if (port == 7890) "127.0.0.2" else "127.0.0.1"
            check(awaitPort(host, port)) {
                "sing-box did not open $host:$port; log tail: " + log.readLines().takeLast(20).joinToString("\n")
            }
        }
        return process
    }

    private fun awaitPortClosed(host: String, port: Int, timeoutMs: Long = 8_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), 150) }
                Thread.sleep(100)
            } catch (_: Exception) {
                return
            }
        }
    }

    private fun stopKernel(process: Process?) {
        process ?: return
        runCatching {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private fun snapshotOf(
        config: String,
        instanceId: String = "gen-1",
        revision: String = ProfileApply.revisionOf(config),
    ): RuntimeInboundSnapshot {
        val inbounds = SubscriptionInboundParser.inboundsFromContent(config)
        assertNotNull("config inbounds must parse", inbounds)
        return RuntimeInboundSnapshot(instanceId, revision, inbounds!!, "applied-profile")
    }

    private suspend fun failureOf(
        url: String,
        snapshot: () -> RuntimeInboundSnapshot?,
        allow: Boolean,
    ): SubscriptionFetcher.SubscriptionFetchException {
        try {
            SubscriptionFetcher.fetch(url, snapshot = snapshot, allowDirectFallback = allow)
        } catch (e: SubscriptionFetcher.SubscriptionFetchException) {
            return e
        }
        throw AssertionError("expected SubscriptionFetchException for $url")
    }

    @Test
    fun realKernelTraffic() {
        assumeTrue("S_A_KERNEL_BIN is not set", !kernelBin.isNullOrBlank() && File(kernelBin!!).exists())
        outDir.mkdirs()
        val evidence = StringBuilder()
        fun record(line: String) {
            evidence.append(line).append('\n')
            println("[S-A] $line")
            File(outDir, "host-kernel-traffic-evidence.txt").writeText(evidence.toString())
        }

        val config1 =
            """
            {
              "log": {"level": "info"},
              "dns": {
                "servers": [
                  {"type": "hosts", "tag": "hosts-dns",
                   "predefined": {"sub.directexit.test": ["127.0.0.1"]}}
                ]
              },
              "inbounds": [
                {"type": "mixed", "tag": "mixed-2080", "listen": "127.0.0.1", "listen_port": 2080,
                 "users": [{"username": "alice", "password": "s3cret"}]},
                {"type": "http", "tag": "http-7890", "listen": "127.0.0.2", "listen_port": 7890}
              ],
              "outbounds": [
                {"type": "http", "tag": "test-node", "server": "127.0.0.1", "server_port": 18002},
                {"type": "direct", "tag": "direct-out"}
              ],
              "route": {
                "default_domain_resolver": "hosts-dns",
                "rules": [
                  {"domain_suffix": ["proxy.test"], "outbound": "test-node"},
                  {"domain_suffix": ["directexit.test"], "outbound": "direct-out"}
                ],
                "final": "direct-out"
              }
            }
            """.trimIndent()
        val config2 =
            """
            {
              "log": {"level": "info"},
              "inbounds": [
                {"type": "http", "tag": "http-7890", "listen": "127.0.0.2", "listen_port": 7890,
                 "users": [{"username": "bob", "password": "custom-pass"}]}
              ],
              "outbounds": [
                {"type": "http", "tag": "test-node", "server": "127.0.0.1", "server_port": 18002},
                {"type": "direct", "tag": "direct-out"}
              ],
              "route": {
                "rules": [
                  {"domain_suffix": ["proxy.test"], "outbound": "test-node"}
                ],
                "final": "direct-out"
              }
            }
            """.trimIndent()
        File(outDir, "s-a-kernel-config-v1.json").writeText(config1)
        File(outDir, "s-a-kernel-config-v2.json").writeText(config2)

        CountingHttpServer("DIRECT-EXIT", requestedPort = 18001).use { directExit ->
            CountingConnectExit(18002, "PROXY-EXIT").use { nodeExit ->
                var kernel: Process? = null
                try {
                    val v1File = File(outDir, "s-a-kernel-config-v1.json")
                    kernel = startKernel(v1File, File(outDir, "kernel-v1.log"), 2080, 7890)
                    record("v1 kernel started mixed 2080 (users alice) + http 7890; node exit=18002 direct exit=18001")

                    // The app's receipt-backed runtime snapshot (old AAR path): only a receipt whose
                    // activeRevision equals sha256(content)[:16] is adopted.
                    ActiveCoreRuntime.clearAll()
                    val rev1 = ProfileApply.revisionOf(config1)
                    ActiveCoreRuntime.recordApplyOutcome(
                        config1,
                        """{"version":1,"ok":true,"status":"started","report":{"instanceId":"gen-1","activeRevision":"$rev1","status":"started"}}""",
                    )
                    val snap1 = AppRuntimeProxySource.current()
                    assertNotNull("receipt snapshot must exist", snap1)
                    assertEquals("applied-profile", snap1!!.source)
                    assertEquals(listOf(2080, 7890), snap1.inbounds.map { it.port })
                    val selection = RuntimeInboundSelector.select(snap1) as RuntimeInboundSelector.Selection.Selected
                    assertEquals(2080, selection.endpoint.port)
                    assertEquals("alice", selection.endpoint.username)
                    record("runtime snapshot: instance=${snap1.instanceId} rev=${snap1.activeRevision} inbounds=${snap1.inbounds.map { "${it.type}[${it.tag}] port=${it.port} users=${it.users.map { u -> u.username }}" }}; selected=${selection.endpoint.label} authenticated=${selection.endpoint.authenticated}")

                    val direct0 = directExit.requests.get()
                    val node0 = nodeExit.requests.get()

                    // (1) mixed 2080 + Basic auth -> domain rule -> node exit.
                    val viaProxy =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://sub.proxy.test/sub",
                                allowDirectFallback = false,
                                snapshot = { snap1 },
                            )
                        }
                    assertEquals("PROXY-EXIT", viaProxy.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, viaProxy.route)
                    assertEquals(node0 + 1, nodeExit.requests.get())
                    assertEquals(direct0, directExit.requests.get())
                    record("1) mixed2080+Basic via domain rule: route=${viaProxy.routeLabel} content=${viaProxy.content} nodeExit=${nodeExit.requests.get()} directExit=${directExit.requests.get()} nodeRequests=${nodeExit.requestLines}")
                    val nodeAfterProxy = nodeExit.requests.get()

                    // (2) wrong password -> 407, terminal, no direct.
                    val badUser =
                        snap1.copy(
                            inbounds = snap1.inbounds.map { it.copy(users = listOf(RuntimeInboundUser("alice", "wrong-pass"))) },
                        )
                    val authError = runBlocking { failureOf("http://10.0.2.2:18001/wrong", { badUser }, allow = true) }
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_AUTH, authError.kind)
                    assertTrue(authError.message!!.contains("407"))
                    assertEquals(direct0, directExit.requests.get())
                    assertEquals(nodeAfterProxy, nodeExit.requests.get())
                    record("2) wrong proxy password: kind=${authError.kind} msg=${authError.message} directExit=${directExit.requests.get()} (unchanged)")

                    // (3) missing credential -> 407, no direct.
                    val noUser = snap1.copy(inbounds = snap1.inbounds.map { it.copy(users = emptyList()) })
                    val missingError = runBlocking { failureOf("http://10.0.2.2:18001/nocreds", { noUser }, allow = true) }
                    assertEquals(SubscriptionFetcher.FailureKind.PROXY_AUTH, missingError.kind)
                    assertEquals(direct0, directExit.requests.get())
                    record("3) missing proxy credential: kind=${missingError.kind} msg=${missingError.message} directExit=${directExit.requests.get()} (unchanged)")

                    // (4) domain rule to direct outbound -> DIRECT-EXIT counter, through kernel.
                    val viaDirectRule =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://sub.directexit.test:18001/sub",
                                allowDirectFallback = false,
                                snapshot = { snap1 },
                            )
                        }
                    assertEquals("DIRECT-EXIT", viaDirectRule.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.PROXY, viaDirectRule.route)
                    assertEquals(direct0 + 1, directExit.requests.get())
                    assertEquals(nodeAfterProxy, nodeExit.requests.get())
                    record("4) domain rule directexit.test->direct-out through kernel: content=${viaDirectRule.content} directExit=${directExit.requests.get()} nodeExit=${nodeExit.requests.get()}")

                    // (5) a dead proxy endpoint with fallback disabled: DIRECT-EXIT must stay unchanged.
                    val deadPort = 18099
                    val deadSnap = snap1.copy(inbounds = listOf(snap1.inbounds.first().copy(port = deadPort, addresses = listOf("127.0.0.1"))))
                    val beforeDeny = directExit.requests.get()
                    val denied = runBlocking { failureOf("http://127.0.0.1:18001/deny-fallback", { deadSnap }, allow = false) }
                    assertTrue(
                        denied.kind == SubscriptionFetcher.FailureKind.PROXY_UNREACHABLE ||
                            denied.kind == SubscriptionFetcher.FailureKind.PROXY_PROTOCOL,
                    )
                    assertEquals("fallback disabled must not touch DIRECT-EXIT", beforeDeny, directExit.requests.get())
                    record("5) dead proxy port $deadPort, fallback disabled: kind=${denied.kind} msg=${denied.message} directExit=${directExit.requests.get()} (unchanged)")

                    // (6) the same dead endpoint with fallback allowed: exactly one direct request.
                    val allowed =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://127.0.0.1:18001/allow-fallback",
                                allowDirectFallback = true,
                                snapshot = { deadSnap },
                            )
                        }
                    assertEquals("DIRECT-EXIT", allowed.content)
                    assertEquals(SubscriptionFetcher.UsedRoute.DIRECT_FALLBACK, allowed.route)
                    assertEquals("fallback must add exactly one direct request", beforeDeny + 1, directExit.requests.get())
                    assertEquals(1, allowed.directAttempts)
                    assertNotNull(allowed.notice)
                    record("6) dead proxy port $deadPort, fallback allowed: content=${allowed.content} fallbackReason=${allowed.fallbackReason} notice=${allowed.notice} directExit=${directExit.requests.get()} directAttempts=${allowed.directAttempts}")

                    // (7) 7890 custom http inbound with bob/custom-pass (same generation snapshot, second inbound).
                    val http7890 =
                        snap1.copy(
                            inbounds =
                                listOf(
                                    RuntimeInbound(
                                        tag = "http-7890",
                                        type = "http",
                                        listen = "127.0.0.2",
                                        addresses = listOf("127.0.0.2"),
                                        port = 7890,
                                        network = listOf("tcp"),
                                        tls = false,
                                        users = listOf(RuntimeInboundUser("bob", "custom-pass")),
                                    ),
                                ),
                        )
                    val nodeBefore7890 = nodeExit.requests.get()
                    val directBefore7890 = directExit.requests.get()
                    val via7890 =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://sub.proxy.test/custom-7890",
                                allowDirectFallback = false,
                                snapshot = { http7890 },
                            )
                        }
                    assertEquals("PROXY-EXIT", via7890.content)
                    assertEquals(nodeBefore7890 + 1, nodeExit.requests.get())
                    assertEquals(directBefore7890, directExit.requests.get())
                    record("7) custom http inbound 7890 with bob/custom-pass: content=${via7890.content} route=${via7890.routeLabel} nodeExit=${nodeExit.requests.get()} directExit=${directExit.requests.get()}")

                    // (8) second generation: only 7890, new instance id / revision, parse from document.
                    stopKernel(kernel)
                    kernel = null
                    awaitPortClosed("127.0.0.2", 7890)
                    val v2File = File(outDir, "s-a-kernel-config-v2.json")
                    kernel = startKernel(v2File, File(outDir, "kernel-v2.log"), 7890)
                    val snap2 = snapshotOf(config2, "gen-2", ProfileApply.revisionOf(config2))
                    assertEquals(7890, (RuntimeInboundSelector.select(snap2) as RuntimeInboundSelector.Selection.Selected).endpoint.port)
                    val nodeBeforeGen2 = nodeExit.requests.get()
                    val directBeforeGen2 = directExit.requests.get()
                    val gen2 =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://sub.proxy.test/gen-2",
                                allowDirectFallback = false,
                                snapshot = { snap2 },
                            )
                        }
                    assertEquals("PROXY-EXIT", gen2.content)
                    assertEquals(nodeBeforeGen2 + 1, nodeExit.requests.get())
                    assertEquals(directBeforeGen2, directExit.requests.get())
                    record("8) generation 2 (only http 7890, user bob): instance=${snap2.instanceId} rev=${snap2.activeRevision} content=${gen2.content} route=${gen2.routeLabel} nodeExit=${nodeExit.requests.get()} directExit=${directExit.requests.get()}")

                    // (9) multi-user + auth_user routing: the deterministic first declared user is
                    // alice (route -> test node); a snapshot whose users order puts bob first selects
                    // bob's credential and the same domain then routes to the direct outbound.
                    stopKernel(kernel)
                    kernel = null
                    awaitPortClosed("127.0.0.1", 2080)
                    val config3 =
                        """
                        {
                          "log": {"level": "info"},
                          "dns": {"servers": [{"type": "hosts", "tag": "hosts-dns",
                            "predefined": {"sub.proxy.test": ["127.0.0.1"]}}]},
                          "inbounds": [
                            {"type": "mixed", "tag": "mixed-auth", "listen": "127.0.0.1", "listen_port": 2080,
                             "users": [{"username": "alice", "password": "s3cret"},
                                       {"username": "bob", "password": "bobpass"}]}
                          ],
                          "outbounds": [
                            {"type": "http", "tag": "test-node", "server": "127.0.0.1", "server_port": 18002},
                            {"type": "direct", "tag": "direct-out"}
                          ],
                          "route": {
                            "default_domain_resolver": "hosts-dns",
                            "rules": [
                              {"auth_user": ["alice"], "outbound": "test-node"},
                              {"auth_user": ["bob"], "outbound": "direct-out"}
                            ],
                            "final": "direct-out"
                          }
                        }
                        """.trimIndent()
                    val v3File = File(outDir, "s-a-kernel-config-v3.json").also { it.writeText(config3) }
                    kernel = startKernel(v3File, File(outDir, "kernel-v3.log"), 2080)
                    val snap3 = snapshotOf(config3, "gen-3", ProfileApply.revisionOf(config3))
                    val selectedAlice =
                        RuntimeInboundSelector.select(snap3) as RuntimeInboundSelector.Selection.Selected
                    assertEquals("alice", selectedAlice.endpoint.username)
                    val nodeBeforeAuth = nodeExit.requests.get()
                    val directBeforeAuth = directExit.requests.get()
                    val aliceRoute =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://sub.proxy.test:18001/auth-user",
                                allowDirectFallback = false,
                                snapshot = { snap3 },
                            )
                        }
                    assertEquals("PROXY-EXIT", aliceRoute.content)
                    assertEquals(nodeBeforeAuth + 1, nodeExit.requests.get())
                    assertEquals(directBeforeAuth, directExit.requests.get())
                    record("9a) multi-user selector picked first declared user alice -> auth_user rule -> node exit: content=${aliceRoute.content} nodeExit=${nodeExit.requests.get()} directExit=${directExit.requests.get()}")

                    val bobFirst =
                        snap3.copy(
                            inbounds =
                                snap3.inbounds.map {
                                    it.copy(users = listOf(RuntimeInboundUser("bob", "bobpass"), RuntimeInboundUser("alice", "s3cret")))
                                },
                        )
                    val selectedBob =
                        RuntimeInboundSelector.select(bobFirst) as RuntimeInboundSelector.Selection.Selected
                    assertEquals("bob", selectedBob.endpoint.username)
                    val bobRoute =
                        runBlocking {
                            SubscriptionFetcher.fetch(
                                "http://sub.proxy.test:18001/auth-user",
                                allowDirectFallback = false,
                                snapshot = { bobFirst },
                            )
                        }
                    assertEquals("DIRECT-EXIT", bobRoute.content)
                    assertEquals(nodeBeforeAuth + 1, nodeExit.requests.get())
                    assertEquals(directBeforeAuth + 1, directExit.requests.get())
                    record("9b) same domain, users reordered so bob is selected -> auth_user rule -> direct out: content=${bobRoute.content} nodeExit=${nodeExit.requests.get()} directExit=${directExit.requests.get()}")

                    record("SUMMARY nodeExitTotal=${nodeExit.requests.get()} directExitTotal=${directExit.requests.get()} assertions=PASS")
                } finally {
                    stopKernel(kernel)
                    ActiveCoreRuntime.clearAll()
                }
            }
        }
    }
}
