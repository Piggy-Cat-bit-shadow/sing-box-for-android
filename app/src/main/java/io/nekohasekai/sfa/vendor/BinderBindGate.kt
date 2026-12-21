package io.nekohasekai.sfa.vendor

/**
 * Pure single-shot gate for one Android Binder bind attempt.
 *
 * [RootInstaller] and [ShizukuPrivilegedServiceClient] route every callback (connected, null
 * binding, binding died, disconnected, async start failure, timeout, cancellation) through it, so
 * exactly one outcome can ever win and everything after that is classified as late. Android types
 * stay out of this class so the whole matrix can be run as a plain JVM test.
 */
class BinderBindGate {
    enum class ConnectResult {
        ACCEPTED,
        ALREADY_SETTLED,
        LATE,
    }

    private var settled = false
    private var invalidated = false

    val isSettled: Boolean
        @Synchronized get() = settled

    /** True only after [acceptConnected] won the race; a failed attempt is never connected. */
    val isConnected: Boolean
        @Synchronized get() = settled && !invalidated

    val isInvalidated: Boolean
        @Synchronized get() = invalidated

    /**
     * First failure before a connection (permission denied, null binding, bind exception, died,
     * disconnected, timeout). Returns false when an outcome was already chosen.
     */
    @Synchronized
    fun fail(): Boolean {
        if (settled) return false
        settled = true
        invalidated = true
        return true
    }

    /** Cancellation before the connection is accepted. Same single-shot rule as [fail]. */
    @Synchronized
    fun cancel(): Boolean {
        if (settled) return false
        settled = true
        invalidated = true
        return true
    }

    @Synchronized
    fun acceptConnected(): ConnectResult = when {
        invalidated -> ConnectResult.LATE
        settled -> ConnectResult.ALREADY_SETTLED
        else -> {
            settled = true
            ConnectResult.ACCEPTED
        }
    }
}
