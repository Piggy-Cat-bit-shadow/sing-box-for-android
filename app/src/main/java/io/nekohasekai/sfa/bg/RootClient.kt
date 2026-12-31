package io.nekohasekai.sfa.bg

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.vendor.RootPermissionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object RootClient {
    init {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_MOUNT_MASTER)
                .setTimeout(10),
        )
    }

    private val _rootAvailable = MutableStateFlow<Boolean?>(null)
    val rootAvailable: StateFlow<Boolean?> = _rootAvailable

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected: StateFlow<Boolean> = _serviceConnected

    // Every bind attempt gets a monotonically increasing epoch. A callback whose epoch is not the
    // current one is a late answer from a connection that was already unbound/replaced; it must not
    // clear the new connection or publish a service. The auto-redirect credential stores the epoch
    // and the exact service it was prepared on, so the TUN start cannot silently use a new session.
    private val sessions = BinderSessionEpoch()
    private val autoRedirect = PreparedAutoRedirect<IRootService>()

    fun currentConnectionEpoch(): Long = sessions.current

    fun markAutoRedirectPrepared(epoch: Long, service: IRootService) {
        autoRedirect.mark(epoch, service)
    }

    fun preparedAutoRedirectEpoch(): Long = autoRedirect.expectedEpoch()

    fun clearAutoRedirectPrepared() {
        autoRedirect.clear()
    }

    fun isServiceConnected(): Boolean = service != null && _serviceConnected.value

    private var service: IRootService? = null
    private var connection: ServiceConnection? = null
    private val connectionMutex = Mutex()
    // Serializes shell probes. The async warm-up and the explicit Root preparation both ask; two
    // concurrent su round trips would close each other's cached shell and interleave the answer.
    private val probeMutex = Mutex()

    suspend fun checkRootAvailable(): Boolean = probeMutex.withLock {
        Shell.getCachedShell()?.close()
        suspendCancellableCoroutine { continuation ->
            Shell.getShell { shell ->
                val available = shell.isRoot
                _rootAvailable.value = available
                continuation.resume(available)
            }
        }
    }

    val rootDenied: Boolean
        get() = RootPermissionPolicy.decide(Shell.isAppGrantedRoot()) == RootPermissionPolicy.Decision.DENIED

    suspend fun bindService(): IRootService = connectionMutex.withLock {
        service?.let { return it }

        if (rootDenied) {
            throw IOException("permission denied")
        }

        val epoch = sessions.begin()
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { continuation ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        if (!sessions.isCurrent(epoch)) {
                            // A timed-out/cancelled bind answered late. It must not publish a
                            // service or satisfy a later preparation.
                            RootService.unbind(this)
                            return
                        }
                        val svc = IRootService.Stub.asInterface(binder)
                        service = svc
                        connection = this
                        _serviceConnected.value = true
                        continuation.resume(svc)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (!sessions.isCurrent(epoch)) {
                            // An old connection's death arriving after a replacement is not the
                            // current session's death.
                            return
                        }
                        sessions.disconnected(epoch)
                        service = null
                        connection = null
                        _serviceConnected.value = false
                    }
                }

                val intent = Intent(Application.application, RootServer::class.java)
                val task = RootService.bindOrTask(
                    intent,
                    ContextCompat.getMainExecutor(Application.application),
                    conn,
                )

                if (task == null) {
                    // Already connected, onServiceConnected will fire
                } else {
                    Shell.EXECUTOR.execute {
                        try {
                            val shell = Shell.getShell()
                            if (shell.isRoot) {
                                shell.execTask(task)
                            } else {
                                continuation.resumeWithException(
                                    IOException("permission denied"),
                                )
                            }
                        } catch (e: Exception) {
                            continuation.resumeWithException(e)
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    sessions.cancel(epoch)
                    RootService.unbind(conn)
                }
            }
        }
    }

    fun unbindService() {
        connection?.let {
            sessions.invalidate()
            RootService.unbind(it)
            connection = null
            service = null
            _serviceConnected.value = false
        }
    }

    suspend fun getInstalledPackages(flags: Int): List<PackageInfo> {
        val userId = android.os.Process.myUserHandle().hashCode()
        val svc = bindService()
        return try {
            val slice = svc.getInstalledPackages(flags, userId)

            @Suppress("UNCHECKED_CAST")
            val list = slice.list as List<PackageInfo>
            list
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun registerNeighborTableCallback(callback: INeighborTableCallback) {
        val svc = bindService()
        try {
            svc.registerNeighborTableCallback(callback)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun lookupSFTPServer(): String {
        val svc = bindService()
        try {
            return svc.lookupSFTPServer()
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun openShellSession(
        user: String,
        command: String?,
        env: Array<String>,
        term: String?,
        rows: Int,
        cols: Int,
    ): IRootShellSession {
        val svc = bindService()
        try {
            return svc.openShellSession(user, command, env, term, rows, cols)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun openBridge(
        bridgeName: String,
        mtu: Int,
        inet4Port: String,
        inet6Port: String,
        ruleIndex: Int,
        routeTable: Int,
    ): IBridgeSession {
        val svc = bindService()
        try {
            return svc.openBridge(bridgeName, mtu, inet4Port, inet6Port, ruleIndex, routeTable)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun startAutoRedirect(options: ByteArray, handler: IAutoRedirectHandler): IAutoRedirectSession {
        // Consume the exact session the preparation/recheck observed. Calling bindService() here
        // could silently attach to a replacement connection; the TUN must not be created on a
        // Binder that was never prepared.
        val (preparedEpoch, svc) = autoRedirect.take()
            ?: throw IOException("the Root capability was not prepared for this start")
        if (!sessions.matchesPrepared(preparedEpoch) || !isServiceConnected()) {
            throw IOException("the Root Binder session changed after the capability was prepared")
        }
        try {
            return svc.startAutoRedirect(options, handler)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    suspend fun unregisterNeighborTableCallback(callback: INeighborTableCallback) {
        try {
            service?.unregisterNeighborTableCallback(callback)
        } catch (e: RemoteException) {
            throw e.rethrowAsRuntime()
        }
    }

    private fun RemoteException.rethrowAsRuntime(): RuntimeException = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        rethrowFromSystemServer()
    } else {
        RuntimeException(this)
    }
}
