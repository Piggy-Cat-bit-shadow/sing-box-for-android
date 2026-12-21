package io.nekohasekai.sfa.vendor

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
 * Runs one synchronous Binder call (`installPackage`) on a bounded worker pool and lets the
 * coroutine caller stop waiting on timeout/cancellation.
 *
 * `withTimeout` around a blocking Binder call on the caller's dispatcher cannot interrupt the
 * call. Here the blocking call runs on [executor]; the coroutine is resumed (with a timeout error)
 * while that worker may still be blocked. The worker's eventual result is accepted only if its
 * token is still the active one. A late result from an old attempt can never resume or clear a
 * newer attempt's token; it is counted as a stale result and discarded.
 *
 * Thread hygiene: the default executor is a fixed pool of [maxParallelism] daemon threads (not an
 * unbounded cached pool). A timed-out Binder thread can stay blocked inside the kernel/binder
 * driver; the pool caps how many such workers can accumulate. A queued task whose caller already
 * timed out checks the token BEFORE running the blocking block, so it skips the commit instead of
 * executing it late. If every worker is blocked, a new caller still recovers at its timeout (and
 * its queued task is skipped when a worker eventually becomes free).
 */
class BoundedBinderInvoker private constructor(
    private val timeoutMs: Long,
    private val executor: Executor,
    val maxParallelism: Int,
) {
    constructor(timeoutMs: Long, executor: Executor) : this(timeoutMs, executor, -1)

    constructor(timeoutMs: Long, maxParallelism: Int = 4) : this(
        timeoutMs,
        boundedExecutor(maxParallelism),
        maxParallelism,
    )

    private val nextToken = AtomicLong(0)
    private val activeToken = AtomicLong(0)
    private val staleResults = AtomicLong(0)

    /** Number of results (or skipped queued calls) from attempts that had already given up. */
    val staleResultCount: Long get() = staleResults.get()

    suspend fun <T> invoke(block: () -> T): T {
        val token = nextToken.incrementAndGet()
        try {
            return withTimeout(timeoutMs) {
                suspendCancellableCoroutine { continuation: CancellableContinuation<T> ->
                    activeToken.set(token)
                    val task = Runnable {
                        // A queued task that only gets a worker after its caller timed out must not
                        // start the blocking (commit) call at all.
                        if (activeToken.get() != token) {
                            staleResults.incrementAndGet()
                            return@Runnable
                        }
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

    private companion object {
        fun boundedExecutor(maxParallelism: Int): Executor {
            require(maxParallelism > 0) { "maxParallelism must be positive" }
            val factory = ThreadFactory { runnable ->
                Thread(runnable, "privileged-binder-call").apply { isDaemon = true }
            }
            return ThreadPoolExecutor(
                maxParallelism,
                maxParallelism,
                30L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue<Runnable>(),
                factory,
            ).apply { allowCoreThreadTimeOut(true) }
        }
    }
}
