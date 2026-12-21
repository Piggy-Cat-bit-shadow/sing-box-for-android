package io.nekohasekai.sfa.sa

import android.app.Activity
import android.net.ConnectivityManager
import android.os.Bundle
import android.util.Log
import io.nekohasekai.libbox.AutoRedirectHandlerRef
import io.nekohasekai.libbox.AutoRedirectSession
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListenerRef
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import io.nekohasekai.libbox.newCommandServer
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.utils.ActiveCoreRuntime
import io.nekohasekai.sfa.utils.AppRuntimeProxySource
import io.nekohasekai.sfa.utils.HTTPClient
import io.nekohasekai.sfa.utils.RuntimeInboundUser
import io.nekohasekai.sfa.utils.SubscriptionFetcher
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * S-A debug-only real-traffic lab. Not part of a release build: it lives in the debug source set and
 * is launched from adb only (exported activity in the debug manifest).
 *
 * It starts a real in-process libbox CommandServer with a configuration that has a usable mixed
 * inbound (127.0.0.1:2080, Basic auth). It then:
 *  - calls the OLD download path (`HTTPClient().getString(url, SUBSCRIPTION_USER_AGENT)`) with an
 *    ordinary host address and lets the host-side request counters say where it went (expected:
 *    direct exit, NOT the mixed inbound / node exit);
 *  - records the apply receipt through ActiveCoreRuntime (the exact call BoxService makes);
 *  - calls the NEW unified SubscriptionFetcher with the receipt-backed runtime snapshot and lets
 *    the host counters prove the request went through the active mixed inbound, authenticated, and
 *    was routed by the kernel's domain rule to the node exit;
 *  - checks wrong password (407), unreachable proxy with fallback disabled (direct count unchanged)
 *    and with fallback allowed (exactly one direct request plus the reason);
 *  - writes every step to [getExternalFilesDir]/sa/sa-traffic-result.txt and logcat tag SaTrafficLab.
 *
 * The host side must be running tools/sa_device_servers.py: direct exit 18001 (DIRECT-EXIT) and
 * node exit 18002 (CONNECT-capable, PROXY-EXIT).
 */
class SaTrafficLabActivity : Activity() {
    private val tag = "SaTrafficLab"
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var resultFile: File

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dir = File(getExternalFilesDir("sa") ?: filesDir, "")
        dir.mkdirs()
        resultFile = File(dir, "sa-traffic-result.txt")
        resultFile.writeText("")
        executor.execute {
            try {
                runLab()
            } catch (t: Throwable) {
                record("LAB FATAL ${t.javaClass.name}: ${t.message}\n${Log.getStackTraceString(t)}")
            } finally {
                record("LAB DONE")
            }
        }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun record(line: String) {
        Log.i(tag, line)
        runCatching { resultFile.appendText(line + "\n") }
    }

    private fun runLab() {
        // The real VPN/Proxy service path calls this before newCommandServer (BoxService does it
        // in onStartCommand). Without it libbox's command socket path is not the app's base path.
        runBlocking { (applicationContext as Application).setupLibbox() }
        val config =
            """
            {
              "log": {"level": "warn"},
              "inbounds": [
                {"type": "mixed", "tag": "mixed-2080", "listen": "127.0.0.1", "listen_port": 2080,
                 "users": [{"username": "alice", "password": "s3cret"}]}
              ],
              "outbounds": [
                {"type": "http", "tag": "test-node", "server": "10.0.2.2", "server_port": 18002},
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
        File(resultFile.parentFile, "sa-kernel-config.json").writeText(config)
        record("CONFIG " + config.replace("\n", " "))
        record("app package=${applicationContext.packageName} version=${applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0).versionName}")

        val server = checkNotNull(newCommandServer(LabHandler(), LabPlatformInterface()))
        server.start()
        try {
            val hasRuntimeMethod = server.javaClass.methods.any { it.name == "runningInboundsSnapshot" }
            record("kernel runtime snapshot method present=$hasRuntimeMethod (old AAR => must use receipt snapshot fallback)")
            val outcome =
                server.applyServiceChangeReportWithRequest(
                    "sa-lab-1",
                    config,
                    OverrideOptions(false, emptyList(), emptyList(), emptyList()),
                )
            record("APPLY OUTCOME $outcome")
            ActiveCoreRuntime.recordApplyOutcome(config, outcome)

            val snapshot = AppRuntimeProxySource.current()
            record(
                "RUNTIME SNAPSHOT source=${snapshot?.source} instance=${snapshot?.instanceId} rev=${snapshot?.activeRevision} " +
                    "inbounds=" +
                    snapshot?.inbounds?.joinToString(";") {
                        "${it.type}[${it.tag}] listen=${it.listen} port=${it.port} tls=${it.tls} " +
                            "users=${it.users.joinToString(",") { u -> u.username }}"
                    },
            )
            if (snapshot == null) {
                record("LAB ABORT no runtime snapshot")
                return
            }

            // 1. OLD download path: top-level libbox newHTTPClient() with the subscription UA.
            val baseline =
                runCatching {
                    HTTPClient().use {
                        it.getString("http://10.0.2.2:18001/baseline-httpclient", HTTPClient.SUBSCRIPTION_USER_AGENT)
                    }
                }
            record(
                "BASELINE_HTTPCLIENT url=http://10.0.2.2:18001/baseline-httpclient result=" +
                    (baseline.getOrNull()?.let { "BODY:$it" } ?: "ERROR:${baseline.exceptionOrNull()?.message}"),
            )
            Thread.sleep(150)

            // 2. NEW unified fetcher through the active mixed inbound (no direct fallback).
            val proxied =
                runCatching {
                    runBlocking {
                        SubscriptionFetcher.fetch(
                            "http://sub.proxy.test/sub",
                            allowDirectFallback = false,
                            snapshot = { snapshot },
                        )
                    }
                }
            record(
                "NEW_FETCHER_PROXY result=" +
                    proxied.fold(
                        { "content=${it.content} route=${it.routeLabel} routeKind=${it.route} fallback=${it.fallbackReason} attempts=${it.directAttempts}" },
                        { "ERROR:${it.javaClass.simpleName}: ${it.message}" },
                    ),
            )
            Thread.sleep(150)

            // 3. wrong password -> 407 terminal, no direct request even when fallback is allowed.
            val wrong =
                snapshot.copy(
                    inbounds = snapshot.inbounds.map { it.copy(users = listOf(RuntimeInboundUser("alice", "wrong-password"))) },
                )
            val wrongResult =
                runCatching {
                    runBlocking {
                        SubscriptionFetcher.fetch(
                            "http://10.0.2.2:18001/wrong-password",
                            allowDirectFallback = true,
                            snapshot = { wrong },
                        )
                    }
                }
            record(
                "WRONG_PASSWORD result=" +
                    wrongResult.fold(
                        { "UNEXPECTED success content=${it.content} route=${it.routeLabel}" },
                        { "ERROR:${it.javaClass.simpleName}: ${it.message}" },
                    ),
            )
            Thread.sleep(150)

            // 4. dead proxy endpoint, fallback DISABLED: must report and leave direct count unchanged.
            val dead =
                snapshot.copy(
                    inbounds =
                        listOf(
                            snapshot.inbounds.first().copy(
                                listen = "127.0.0.1",
                                addresses = listOf("127.0.0.1"),
                                port = 18099,
                            ),
                        ),
                )
            val denied =
                runCatching {
                    runBlocking {
                        SubscriptionFetcher.fetch(
                            "http://10.0.2.2:18001/deny-fallback",
                            allowDirectFallback = false,
                            snapshot = { dead },
                        )
                    }
                }
            record(
                "DEAD_PROXY_FALLBACK_DISABLED result=" +
                    denied.fold(
                        { "UNEXPECTED success content=${it.content} route=${it.routeLabel}" },
                        { "ERROR:${it.javaClass.simpleName}: ${it.message}" },
                    ),
            )
            Thread.sleep(150)

            // 5. dead proxy endpoint, fallback ALLOWED: exactly one direct request + reason.
            val allowed =
                runCatching {
                    runBlocking {
                        SubscriptionFetcher.fetch(
                            "http://10.0.2.2:18001/allow-fallback",
                            allowDirectFallback = true,
                            snapshot = { dead },
                        )
                    }
                }
            record(
                "DEAD_PROXY_FALLBACK_ALLOWED result=" +
                    allowed.fold(
                        { "content=${it.content} route=${it.routeLabel} routeKind=${it.route} fallbackReason=${it.fallbackReason} notice=${it.notice} directAttempts=${it.directAttempts} proxyFailures=${it.proxyFailures}" },
                        { "ERROR:${it.javaClass.simpleName}: ${it.message}" },
                    ),
            )
            Thread.sleep(200)
            record("LAB STEPS COMPLETE")
        } finally {
            runCatching { server.closeService() }
            runCatching { server.goClose() }
            ActiveCoreRuntime.clearAll()
        }
    }

    private class LabHandler : CommandServerHandler {
        override fun connectSSHAgent(): Int = -1

        override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus(available = false, enabled = false)

        override fun serviceReload() {}

        override fun serviceStop() {}

        override fun setSystemProxyEnabled(enabled: Boolean) {}

        override fun triggerNativeCrash() {}

        override fun writeDebugMessage(message: String) {
            Log.i("SaTrafficLab", "libbox: $message")
        }
    }

    private class LabPlatformInterface : PlatformInterface {
        override fun autoDetectInterfaceControl(fd: Int) {}

        override fun cancelNotification(identifier: String, typeID: Int) {}

        override fun checkPlatformShell() {}

        override fun clearDNSCache() {}

        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {}

        override fun closeNeighborMonitor(listener: NeighborUpdateListenerRef?) {}

        override fun createAutoRedirect(options: ByteArray, handler: AutoRedirectHandlerRef?): AutoRedirectSession? = null

        override fun createBridge(options: BridgeOptions): BridgeSession? = null

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): ConnectionOwner = ConnectionOwner(-1, "", "", emptyList(), emptyList())

        override fun getInterfaces(): List<io.nekohasekai.libbox.NetworkInterface> = emptyList()

        override fun includeAllNetworks(): Boolean = false

        override fun localDNSTransport(): LocalDNSTransport? = null

        override fun lookupSFTPServer(): String = ""

        override fun lookupUser(username: String): PlatformUser = throw UnsupportedOperationException("S-A lab has no shell users")

        override fun openShellSession(
            user: PlatformUser,
            command: String,
            environ: List<String>,
            term: String,
            rows: Int,
            cols: Int,
        ): ShellSession? = null

        override fun openTun(options: TunOptions): Int = throw UnsupportedOperationException("S-A lab has no TUN")

        override fun readSystemSSHHostKey(): String = ""

        override fun readWIFIState(): WIFIState = WIFIState("", "")

        override fun registerMyInterface(name: String) {}

        override fun sendNotification(notification: Notification) {}

        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
            if (listener == null) return
            try {
                val cm = Application.application.getSystemService(ConnectivityManager::class.java)
                val name = cm?.getLinkProperties(cm.activeNetwork)?.interfaceName ?: return
                val index = NetworkInterface.getByName(name).index
                listener.updateDefaultInterface(name, index, false, false)
            } catch (t: Throwable) {
                Log.w("SaTrafficLab", "default interface report failed: ${t.message}")
            }
        }

        override fun startNeighborMonitor(listener: NeighborUpdateListenerRef?) {}

        override fun tailscaleHostname(): String = ""

        override fun underAppStore(): Boolean = false

        override fun underNetworkExtension(): Boolean = false

        override fun usePlatformAutoDetectInterfaceControl(): Boolean = false

        override fun usePlatformAutoRedirect(): Boolean = false

        override fun usePlatformBridge(): Boolean = false

        override fun usePlatformShell(): Boolean = false
    }
}
