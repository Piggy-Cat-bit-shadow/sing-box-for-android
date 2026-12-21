package io.nekohasekai.sfa.vendor

import io.nekohasekai.sfa.update.InstallCallbackPolicy
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Raised when a privileged (Root/Shizuku) install request was committed, but a definitive result
 * could not be established: waiting for the package-manager callback timed out, the waiting thread
 * was interrupted, or the Binder transaction failed after the call was sent. It extends
 * IllegalStateException so Binder can carry its message across processes; the message contains
 * [MARKER] because `Parcel.readException` reconstructs a plain IllegalStateException and loses the
 * subclass.
 */
class InstallOutcomeUnknownException(detail: String, cause: Throwable? = null) :
    IllegalStateException(MARKER + detail, cause) {
    val detail: String get() = message.orEmpty().removePrefix(MARKER)

    companion object {
        const val MARKER = "__SFA_INSTALL_OUTCOME_UNKNOWN__:"

        fun isUnknown(error: Throwable?): Boolean {
            var current = error
            var depth = 0
            while (current != null && depth < 8) {
                if (current is InstallOutcomeUnknownException) return true
                if (current.message?.contains(MARKER) == true) return true
                current = current.cause
                depth += 1
            }
            return false
        }
    }
}

sealed interface PrivilegedInstallOutcome {
    data object Success : PrivilegedInstallOutcome
    data class ExplicitFailure(val status: Int, val message: String?) : PrivilegedInstallOutcome
    data class Unknown(val reason: String) : PrivilegedInstallOutcome
}

/**
 * Pure post-commit result waiter used by [PrivilegedServiceUtils]: first callback wins, waiting is
 * bounded, and a timeout / interrupt / missing result is explicitly Unknown instead of a known
 * failure. A callback arriving after the wait already returned Unknown is simply ignored.
 */
class PrivilegedInstallResultWaiter(private val timeoutMillis: Long = 60_000L) {
    private val delivered = CountDownLatch(1)
    private val first = AtomicReference<Callback?>()
    private val abandoned = AtomicBoolean(false)
    private val ignoredAdditionalCallbacks = AtomicInteger(0)

    private data class Callback(val status: Int, val message: String?)

    fun onCallback(status: Int, message: String?) {
        if (abandoned.get() || !first.compareAndSet(null, Callback(status, message))) {
            ignoredAdditionalCallbacks.incrementAndGet()
        } else {
            delivered.countDown()
        }
    }

    fun awaitOutcome(): PrivilegedInstallOutcome {
        val gotResult = try {
            delivered.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            abandoned.set(true)
            return PrivilegedInstallOutcome.Unknown("Interrupted while waiting for installation result")
        }
        if (!gotResult) {
            // From now on a late callback is ignored entirely (the caller already recorded
            // Unknown); it can neither be reinterpreted as success nor replace the outcome.
            abandoned.set(true)
            return PrivilegedInstallOutcome.Unknown(
                "Installation timed out after ${timeoutMillis}ms waiting for package manager result",
            )
        }
        val callback = first.get()
            ?: return PrivilegedInstallOutcome.Unknown("Installation finished without a result")
        return if (callback.status == InstallCallbackPolicy.STATUS_SUCCESS) {
            PrivilegedInstallOutcome.Success
        } else {
            PrivilegedInstallOutcome.ExplicitFailure(callback.status, callback.message)
        }
    }

    internal fun ignoredCallbackCount(): Int = ignoredAdditionalCallbacks.get()
}

/**
 * The single mapping from a post-commit outcome to the exception the server throws:
 *  - success -> null;
 *  - explicit final non-success callback -> ordinary IOException (known Failed, retry allowed);
 *    STATUS_PENDING_USER_ACTION keeps the previous explicit-failure message (privileged services
 *    have no confirmation UI);
 *  - timeout / interrupt / no result -> InstallOutcomeUnknownException (unknown recovery).
 */
object PrivilegedInstallResultPolicy {
    fun exceptionFor(outcome: PrivilegedInstallOutcome): Throwable? = when (outcome) {
        PrivilegedInstallOutcome.Success -> null
        is PrivilegedInstallOutcome.ExplicitFailure ->
            if (outcome.status == InstallCallbackPolicy.STATUS_PENDING_USER_ACTION) {
                IOException("Installation requires user confirmation (status ${outcome.status})")
            } else {
                IOException("Installation failed (${outcome.status}): ${outcome.message}")
            }
        is PrivilegedInstallOutcome.Unknown -> InstallOutcomeUnknownException(outcome.reason)
    }

    /**
     * Client-side classification after receiving an exception from the privileged service:
     * marker-bearing server unknowns and transport RemoteExceptions become
     * [InstallResultUnknownException]; ordinary failures (e.g. copy failed before commit, explicit
     * server status failure) stay ordinary so the flow records a retryable Failed state.
     */
    fun mapClientFailure(error: Throwable): Throwable =
        if (InstallOutcomeUnknownException.isUnknown(error)) {
            InstallResultUnknownException("Privileged install outcome unknown: ${error.message}", error)
        } else {
            error
        }
}
