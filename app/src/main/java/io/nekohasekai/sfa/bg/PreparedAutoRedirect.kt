package io.nekohasekai.sfa.bg

/**
 * The Root auto-redirect credential. It is held across Prepare and Recheck, consumed by the TUN
 * start, and cleared when a preparation fails. Clearing on failure is what lets the NEXT apply
 * recover: a rejected replacement must not leave the old epoch pinned forever.
 */
internal class PreparedAutoRedirect<T> {
    private var epoch = 0L
    private var value: T? = null

    fun mark(epoch: Long, value: T) {
        this.epoch = epoch
        this.value = value
    }

    fun expectedEpoch(): Long = epoch

    fun clear() {
        epoch = 0L
        value = null
    }

    /** Consumes the credential; a failed validation must not leave it usable. */
    fun take(): Pair<Long, T>? {
        val takenEpoch = epoch
        val takenValue = value
        clear()
        if (takenEpoch == 0L || takenValue == null) return null
        return takenEpoch to takenValue
    }
}
