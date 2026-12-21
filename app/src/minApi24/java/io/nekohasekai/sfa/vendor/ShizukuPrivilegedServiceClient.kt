package io.nekohasekai.sfa.vendor

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.bg.BinderSessionEpoch
import io.nekohasekai.sfa.bg.IShizukuService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Connection to the Shizuku user service with a bounded, cancellable bind.
 *
 * Previously a bind that never called onServiceConnected (revoked permission, dead Shizuku binder,
 * null binding) made the caller wait forever. Every outcome now closes the wait with an error,
 * late callbacks from a timed-out/cancelled attempt are stale and unbound, and a cached service is
 * only reused while its Binder is alive.
 */
object ShizukuPrivilegedServiceClient {
    private const val TAG = "ShizukuServiceClient"
    private const val BIND_TIMEOUT_MS = 20_000L

    private val serviceMutex = Mutex()

    @Volatile
    private var service: IShizukuService? = null

    @Volatile
    private var connection: ServiceConnection? = null

    private val args = Shizuku.UserServiceArgs(
        ComponentName(Application.application, ShizukuPrivilegedService::class.java),
    )
        .tag("sfa-privileged")
        .processNameSuffix("privileged")
        .version(BuildConfig.VERSION_CODE)
        .debuggable(BuildConfig.DEBUG)

    private fun isAlive(svc: IShizukuService?): Boolean = try {
        val binder = svc?.asBinder() ?: return false
        binder.pingBinder() && binder.isBinderAlive
    } catch (_: Throwable) {
        false
    }

    suspend fun getService(): IShizukuService = serviceMutex.withLock {
        service?.let { cached ->
            if (isAlive(cached)) return cached
            reset()
        }
        if (!ShizukuInstaller.isAvailable()) {
            throw IOException("Shizuku is not installed or not running")
        }
        if (!ShizukuInstaller.checkPermission()) {
            throw SecurityException("Shizuku permission not granted")
        }
        return withContext(Dispatchers.Main) {
            try {
                withTimeout(BIND_TIMEOUT_MS) { bindNewService() }
            } catch (e: TimeoutCancellationException) {
                throw IOException("Timed out waiting for Shizuku service", e)
            }
        }
    }

    private suspend fun bindNewService(): IShizukuService = suspendCancellableCoroutine { continuation ->
        val sessions = BinderSessionEpoch()
        val epoch = sessions.begin()
        val gate = BinderBindGate()
        val unbound = AtomicBoolean(false)
        lateinit var conn: ServiceConnection

        fun unbindOnce(force: Boolean = false) {
            if (!force && !unbound.compareAndSet(false, true)) return
            if (force) unbound.set(true)
            try {
                Shizuku.unbindUserService(args, conn, false)
            } catch (t: Throwable) {
                Log.w(TAG, "unbindUserService failed", t)
            }
        }

        fun failOnce(error: Throwable) {
            if (!gate.fail()) return
            sessions.cancel(epoch)
            unbindOnce()
            continuation.resumeWithException(error)
        }

        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (!sessions.isCurrent(epoch)) {
                    // Late callback for an attempt that was cancelled/timed out: release only.
                    Log.w(TAG, "Ignoring late Shizuku service connection")
                    unbindOnce(force = true)
                    return
                }
                val svc = if (binder != null && binder.pingBinder()) {
                    try {
                        IShizukuService.Stub.asInterface(binder)
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
                if (svc == null) {
                    failOnce(IllegalStateException("Invalid Shizuku service binder"))
                    return
                }
                when (gate.acceptConnected()) {
                    BinderBindGate.ConnectResult.ACCEPTED -> {
                        service = svc
                        connection = conn
                        continuation.resume(svc)
                    }
                    BinderBindGate.ConnectResult.ALREADY_SETTLED,
                    BinderBindGate.ConnectResult.LATE,
                    -> {
                        Log.w(TAG, "Ignoring duplicate or late Shizuku service connection")
                        unbindOnce(force = true)
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (connection === conn) {
                    service = null
                    connection = null
                }
                if (gate.isConnected) {
                    // The cached service was already handed out: release it so the next attempt
                    // binds a fresh user service after the user restores Shizuku.
                    try {
                        Shizuku.unbindUserService(args, conn, false)
                    } catch (_: Throwable) {
                    }
                } else {
                    failOnce(IllegalStateException("Shizuku service disconnected"))
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                if (connection === conn) {
                    service = null
                    connection = null
                }
                if (gate.isConnected) {
                    try {
                        Shizuku.unbindUserService(args, conn, false)
                    } catch (_: Throwable) {
                    }
                } else {
                    failOnce(IllegalStateException("Shizuku service binding died"))
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                failOnce(IllegalStateException("Shizuku service returned a null binding"))
            }
        }

        try {
            Shizuku.bindUserService(args, conn)
        } catch (t: Throwable) {
            failOnce(t)
            return@suspendCancellableCoroutine
        }

        continuation.invokeOnCancellation {
            gate.cancel()
            sessions.cancel(epoch)
            if (connection === conn) {
                service = null
                connection = null
            }
            unbindOnce()
        }
    }

    fun reset() {
        val conn = connection
        service = null
        connection = null
        if (conn != null) {
            try {
                Shizuku.unbindUserService(args, conn, false)
            } catch (_: Throwable) {
            }
        }
    }
}
