package io.nekohasekai.sfa.compose.screen.connections

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the connection store for one connection generation and publishes its revision.
 *
 * [detach] is the generation boundary: it synchronously removes the old store (and bumps the
 * revision) while holding the same lock as [write]. Consequently the first events of the next
 * generation can only create a new store. A delayed cleanup that holds a [Reset] can close or
 * clear only the store it detached; it cannot touch a newer store, and [isCurrent] tells it not
 * to clear the newer UI state.
 */
internal class ConnectionStoreOwner<S : Any, E : Any>(
    private val create: () -> S,
    private val apply: (S, E) -> Unit,
) {
    class Reset<S> internal constructor(
        internal val store: S?,
        val revision: Long,
    )

    class Snapshot<T> internal constructor(
        val revision: Long,
        val value: T,
    )

    private val lock = Any()
    private var store: S? = null
    private var revision = 0L
    private val _revisions = MutableStateFlow(0L)
    val revisions: StateFlow<Long> = _revisions.asStateFlow()

    val currentRevision: Long
        get() = synchronized(lock) { revision }

    fun write(events: E): Long =
        synchronized(lock) {
            val current = store ?: create().also { store = it }
            apply(current, events)
            bumpLocked()
        }

    fun <T> read(block: (S?) -> T): T = synchronized(lock) { block(store) }

    fun <T> snapshot(block: (S?) -> T): Snapshot<T> =
        synchronized(lock) { Snapshot(revision, block(store)) }

    /**
     * Detaches the store of the generation that is ending. Even when there is no store yet this
     * bumps the revision so an older pending UI clear cannot pass [isCurrent].
     */
    fun detach(): Reset<S> =
        synchronized(lock) {
            val detached = store
            store = null
            val newRevision = bumpLocked()
            Reset(detached, newRevision)
        }

    fun isCurrent(reset: Reset<S>): Boolean = synchronized(lock) { reset.revision == revision }

    private fun bumpLocked(): Long {
        revision++
        _revisions.value = revision
        return revision
    }
}
