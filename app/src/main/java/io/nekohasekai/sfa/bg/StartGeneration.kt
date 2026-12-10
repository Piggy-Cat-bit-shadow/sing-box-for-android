package io.nekohasekai.sfa.bg

/**
 * The start epoch. It is allocated before the background start task is dispatched, so a Stop
 * that lands between `Starting` and the task running still makes that task's epoch stale. The
 * task re-checks [isCurrent] before closing/preparing and before publishing Started.
 */
internal class StartGeneration {
    private var next = 0L

    var current = 0L
        private set

    fun begin(): Long {
        next += 1
        current = next
        return current
    }

    fun cancel() {
        next += 1
        current = next
    }

    fun isCurrent(epoch: Long): Boolean = epoch != 0L && epoch == current
}
