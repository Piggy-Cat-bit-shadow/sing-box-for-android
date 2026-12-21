package io.nekohasekai.sfa.update

/**
 * Monotonic identity for one update install attempt.
 *
 * Download progress callbacks, the platform PackageInstaller broadcast and the manual retry path all
 * run at different times. Each of them carries the id returned by [begin]; once the user cancels,
 * dismisses the terminal state or a newer operation starts, [isCurrent] is false for the old id and
 * its late result is ignored instead of overwriting the new operation's state.
 *
 * A real ON_RESUME race (two launchers, a fast second click) can call [begin] from several threads
 * at once. An unsynchronized `next += 1; current = next` hands the same id to more than one caller;
 * both would then pass every isCurrent check and both could download/commit. The monitor makes
 * begin/invalidate atomic and [current] volatile so the read in [isCurrent] sees the latest id.
 */
class InstallOperationGate {
    private var next = 0L

    @Volatile
    var current: Long = 0L
        private set

    @Synchronized
    fun begin(): Long {
        next += 1
        current = next
        return current
    }

    fun isCurrent(id: Long): Boolean {
        val observed = current
        return id != 0L && id == observed
    }

    /** Makes the current id stale without starting a new operation. */
    @Synchronized
    fun invalidate() {
        next += 1
        current = 0L
    }
}
