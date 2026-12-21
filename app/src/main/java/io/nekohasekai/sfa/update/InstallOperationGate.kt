package io.nekohasekai.sfa.update

/**
 * Monotonic identity for one update install attempt.
 *
 * Download progress callbacks, the platform PackageInstaller broadcast and the manual retry path all
 * run at different times. Each of them carries the id returned by [begin]; once the user cancels,
 * dismisses the terminal state or a newer operation starts, [isCurrent] is false for the old id and
 * its late result is ignored instead of overwriting the new operation's state.
 */
class InstallOperationGate {
    private var next = 0L

    var current: Long = 0L
        private set

    fun begin(): Long {
        next += 1
        current = next
        return current
    }

    fun isCurrent(id: Long): Boolean = id != 0L && id == current

    /** Makes the current id stale without starting a new operation. */
    fun invalidate() {
        next += 1
        current = 0L
    }
}
