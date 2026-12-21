package io.nekohasekai.sfa.vendor

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.BinderSessionEpoch
import io.nekohasekai.sfa.bg.IRootService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One-shot Root installer lifecycle.
 *
 * libsu 6.0.0's `RootService.bind(intent, conn)` returns without any callback when Root is
 * impossible, and its `asRunnable` silently ignores a non-root shell / only logs async IOException.
 * This installer therefore uses `bindOrTask` with an explicit root shell check (the same primitive
 * [io.nekohasekai.sfa.bg.RootClient] uses) and owns a bounded session:
 *  - only a live binder accepted in [onServiceConnected] completes the bind;
 *  - permission denied, start task failure, null binding, binding death, disconnect, timeout and
 *    cancellation all close the wait with a concrete error;
 *  - callbacks arriving after timeout/cancel are stale (BinderSessionEpoch) and are unbound without
 *    touching the new attempt.
 */
object RootInstaller {
    private const val TAG = "RootInstaller"
    private const val BIND_TIMEOUT_MS = 20_000L

    // PrivilegedServiceUtils waits up to 60 s for the package manager result; leave headroom for
    // transferring the APK before the commit.
    private const val INSTALL_TIMEOUT_MS = 75_000L

    // Runs the synchronous Binder transaction on a worker; a timed-out/cancelled caller recovers
    // on time and a late result is discarded by its token (see BoundedBinderInvoker).
    private val binderInvoker = BoundedBinderInvoker(INSTALL_TIMEOUT_MS)

    suspend fun install(apkFile: File) {
        // libsu reports null (unknown) on a rooted cold process: only explicit false is a denial.
        // null/true proceed to the bounded bind below, whose explicit root shell check decides.
        if (RootPermissionPolicy.decide(Shell.isAppGrantedRoot()) == RootPermissionPolicy.Decision.DENIED) {
            throw IOException("Root permission not granted")
        }
        withContext(Dispatchers.IO) {
            bindRootService().use { handle ->
                ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    val userId = android.os.Process.myUserHandle().hashCode()
                    try {
                        binderInvoker.invoke {
                            try {
                                handle.service.installPackage(pfd, apkFile.length(), userId)
                            } catch (e: RemoteException) {
                                // The transaction failed after it was sent: the server may or may
                                // not have committed the session. Never report this as a clean
                                // failure or auto-retry it.
                                throw InstallResultUnknownException(
                                    "Root install result unknown: binder transaction failed (${e.message})",
                                    e,
                                )
                            } catch (e: Exception) {
                                // Server-side IllegalStateException messages carry the unknown
                                // marker for post-commit timeout/interruption; plain failures
                                // (pre-commit copy/commit error, explicit status failure) stay
                                // ordinary and become a retryable Failed in the flow.
                                val mapped = PrivilegedInstallResultPolicy.mapClientFailure(e)
                                if (mapped is InstallResultUnknownException) throw mapped
                                throw e
                            }
                        }
                    } catch (e: InstallResultUnknownException) {
                        throw e
                    }
                    // IOException / server RuntimeExceptions are explicit results from
                    // PrivilegedServiceUtils (latch expiry, status failure) -> known failure.
                }
            }
        }
    }

    private suspend fun bindRootService(): RootServiceHandle = withContext(Dispatchers.Main) {
        val sessions = BinderSessionEpoch()
        val epoch = sessions.begin()
        suspendCancellableCoroutine<RootServiceHandle> { continuation ->
            val mainHandler = Handler(Looper.getMainLooper())
            val gate = BinderBindGate()
            val unbindRequested = AtomicBoolean(false)
            lateinit var conn: ServiceConnection
            lateinit var timeout: Runnable

            fun unbindPosted(force: Boolean = false) {
                if (!force && !unbindRequested.compareAndSet(false, true)) return
                if (force) unbindRequested.set(true)
                mainHandler.post {
                    try {
                        RootService.unbind(conn)
                    } catch (t: Throwable) {
                        Log.w(TAG, "unbind failed", t)
                    }
                }
            }

            fun fail(error: Throwable) {
                if (gate.fail()) {
                    sessions.cancel(epoch)
                    mainHandler.removeCallbacks(timeout)
                    continuation.resumeWithException(error)
                    unbindPosted()
                }
            }

            timeout = Runnable {
                Log.w(TAG, "Timed out waiting for root service after $BIND_TIMEOUT_MS ms")
                fail(IOException("Timed out waiting for root service ($BIND_TIMEOUT_MS ms)"))
            }

            conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (!sessions.isCurrent(epoch)) {
                        // Late answer from a timed-out/cancelled attempt: release it, never publish it.
                        Log.w(TAG, "Ignoring late root service connection")
                        unbindPosted(force = true)
                        return
                    }
                    if (binder == null || !binder.pingBinder()) {
                        fail(IOException("Root service returned an invalid binder"))
                        return
                    }
                    val svc = try {
                        IRootService.Stub.asInterface(binder)
                    } catch (t: Throwable) {
                        null
                    }
                    if (svc == null) {
                        fail(IOException("Root service binder is not an IRootService"))
                        return
                    }
                    when (gate.acceptConnected()) {
                        BinderBindGate.ConnectResult.ACCEPTED -> {
                            mainHandler.removeCallbacks(timeout)
                            continuation.resume(RootServiceHandle(svc) { unbindPosted() })
                        }
                        BinderBindGate.ConnectResult.ALREADY_SETTLED,
                        BinderBindGate.ConnectResult.LATE,
                        -> {
                            Log.w(TAG, "Ignoring duplicate or late root service connection")
                            unbindPosted(force = true)
                        }
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    fail(IOException("Root service returned a null binding"))
                }

                override fun onBindingDied(name: ComponentName?) {
                    fail(IOException("Root service binding died"))
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (gate.fail()) {
                        sessions.cancel(epoch)
                        mainHandler.removeCallbacks(timeout)
                        continuation.resumeWithException(IOException("Root service disconnected"))
                        unbindPosted()
                    } else {
                        // Connected handle: mark the session dead; a pending AIDL call fails with
                        // DeadObjectException and the handle is released by close().
                        sessions.disconnected(epoch)
                    }
                }
            }

            continuation.invokeOnCancellation {
                gate.cancel()
                mainHandler.removeCallbacks(timeout)
                sessions.cancel(epoch)
                unbindPosted()
            }
            mainHandler.postDelayed(timeout, BIND_TIMEOUT_MS)

            try {
                val intent = Intent(Application.application, Class.forName("io.nekohasekai.sfa.bg.RootServer"))
                val task = RootService.bindOrTask(
                    intent,
                    ContextCompat.getMainExecutor(Application.application),
                    conn,
                )
                if (task != null) {
                    try {
                        Shell.EXECUTOR.execute {
                            try {
                                val shell = Shell.getShell()
                                if (!shell.isRoot) {
                                    fail(IOException("Root permission not granted"))
                                    return@execute
                                }
                                if (!sessions.isCurrent(epoch) || gate.isSettled) {
                                    return@execute
                                }
                                shell.execTask(task)
                            } catch (t: Throwable) {
                                fail(t)
                            }
                        }
                    } catch (t: Throwable) {
                        fail(t)
                    }
                }
            } catch (t: Throwable) {
                fail(t)
            }
        }
    }

    private class RootServiceHandle(
        val service: IRootService,
        private val release: () -> Unit,
    ) : java.io.Closeable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }
}
