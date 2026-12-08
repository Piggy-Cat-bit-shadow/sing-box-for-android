package io.nekohasekai.sfa.bg

/**
 * Which "what is the default interface?" answer is still the truth.
 *
 * Resolving an interface is slow and fallible: `getLinkProperties` returns null and
 * `NetworkInterface.getByName` throws while an interface is still coming up, so the monitor retries
 * with a pause between attempts. Retrying introduces the classic stale-writer bug: a loop started for
 * network A can finish after the device has moved to network B and overwrite B's answer with A's.
 *
 * An `epoch` counter that each writer compares against a value it captured itself is not enough,
 * because it is the check-then-act shape that races, and because the "no network" branch historically
 * returned before bumping it - a loop still running for the previous network then saw a matching epoch
 * and announced an interface the device had already left.
 *
 * Here a writer must *win* through [beginAttempt], and [isWinner] is the single authority on whether
 * its result may be published. Every method is a plain lock-and-compare: no dispatcher, no coroutine
 * and no Android type, so the cancellation rules are testable on the JVM.
 *
 * All methods are safe from any thread.
 */
internal class InterfaceResolutionEpoch {

    private val lock = Any()
    private var current = 0L

    /**
     * Open a new attempt: every older attempt becomes a loser from this moment.
     *
     * Called for **every** event that changes the answer, *including* a lost network and an explicit
     * `null`. Omitting that was the defect above.
     */
    fun beginAttempt(): Long = synchronized(lock) { ++current }

    /**
     * May the attempt holding [token] publish its result?
     *
     * False once any newer event has been seen, whatever that event was. A loser must drop its result
     * silently: publishing it would announce an interface the device has left.
     */
    fun isWinner(token: Long): Boolean = synchronized(lock) { token == current }

    /** The id of the newest event, for diagnostics and tests. */
    val currentAttempt: Long get() = synchronized(lock) { current }
}
