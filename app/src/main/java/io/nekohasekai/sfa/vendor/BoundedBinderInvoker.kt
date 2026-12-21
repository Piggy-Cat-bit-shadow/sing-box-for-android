package io.nekohasekai.sfa.vendor

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Raised when a privileged install call was started but its outcome can no longer be known
 * (timeout/cancellation/dead binder). The operation must become an explicit "unknown result"
 * recovery state instead of a definitive failure or cancellation, and must not be auto-retried.
 */
class InstallResultUnknownException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Runs one synchronous Binder call (`installPackage`) on a worker executor and lets the coroutine
 * caller stop waiting on timeout/cancellation.
 *
 * `withTimeout` around a blocking Binder call on the caller's dispatcher cannot interrupt the
 * call: the thread stays blocked in the transaction and the caller does not recover until it
 * returns. Here the blocking call runs on [executor]; the coroutine is resumed (with a timeout
 * error) while that worker may still be blocked. The worker's eventual result is accepted only if
 * its token is still the active one. A late result from an old attempt can never resume or clear a
 * newer attempt's token; it is counted as a stale result and discarded. That binds the result to the
 * original operation/epoch and prevents a timed-out call from mutating a new operation.
 */
class BoundedBinderInvoker(
    private val timeoutMs: Long,
    private val executor: Executor,
) {
    constructor(timeoutMs: Long) : this(timeoutMs, Executors.newCachedThreadPool())

    private val nextToken = AtomicLong(0)
    private val activeToken = AtomicLong(0)
    private val staleResults = AtomicLong(0)

    /** Number of results that arrived after their caller had already given up. */
    val staleResultCount: Long get() = staleResults.get()

    suspend fun <T> invoke(block: () -> T): T {
        val token = nextToken.incrementAndGet()
        try {
            return withTimeout(timeoutMs) {
                suspendCancellableCoroutine { continuation: CancellableContinuation<T> ->
                    activeToken.set(token)
                    val task = Runnable {
                        val result = runCatching(block)
                        if (activeToken.compareAndSet(token, 0L)) {
                            result.fold(
                                onSuccess = { continuation.resume(it) },
                                onFailure = { continuation.resumeWithException(it) },
                            )
                        } else {
                            // Timed out, cancelled, or a newer invocation owns the slot now.
                            staleResults.incrementAndGet()
                        }
                    }
                    try {
                        executor.execute(task)
                    } catch (t: Throwable) {
                        activeToken.compareAndSet(token, 0L)
                        continuation.resumeWithException(t)
                    }
                    continuation.invokeOnCancellation {
                        activeToken.compareAndSet(token, 0L)
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw InstallResultUnknownException(
                "Timed out after $timeoutMs ms waiting for the privileged install call",
                e,
            )
        }
    }
}
