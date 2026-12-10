package io.nekohasekai.sfa.bg

/**
 * The epoch of the Root Binder session. A bind attempt takes [begin]; any callback carrying an
 * epoch other than [current] belongs to a session that was cancelled, replaced or unbound. The
 * auto-redirect credential stores the epoch it was prepared on, so a TUN start cannot consume a
 * replacement session.
 *
 * This is deliberately a small pure class: the three lifecycle races (late connect after a
 * timeout, an old disconnect after a replacement, and a replacement after Ready) are testable
 * without an Android device.
 */
internal class BinderSessionEpoch {
    private var next = 0L

    var current = 0L
        private set

    fun begin(): Long {
        next += 1
        current = next
        return current
    }

    fun isCurrent(epoch: Long): Boolean = epoch != 0L && epoch == current

    /** Returns true when this disconnect belongs to the current session and clears it. */
    fun disconnected(epoch: Long): Boolean {
        if (!isCurrent(epoch)) return false
        next += 1
        current = next
        return true
    }

    /** A timed-out/cancelled bind must make its late callback stale. */
    fun cancel(epoch: Long) {
        if (isCurrent(epoch)) {
            next += 1
            current = next
        }
    }

    fun invalidate() {
        next += 1
        current = next
    }

    fun matchesPrepared(prepared: Long): Boolean = prepared != 0L && prepared == current
}
