package io.nekohasekai.sfa.utils

/**
 * Owns the generation, target, replay cache and handler set of one [CommandClient].
 *
 * The admission check, the cache write and every handler notification happen under one monitor.
 * A callback therefore cannot pass a generation check and later publish into the next
 * generation: starting or ending a generation waits for an in-flight callback, and a later
 * callback from the old client sees a different ticket and does nothing.
 *
 * Handler callbacks run while the monitor is held. Production handlers only hand work to their
 * own scopes/flows, and calls back into CommandClient are safe because Java monitors are
 * reentrant. The loops re-check the ticket after each callback so a callback that starts or
 * ends the generation cannot leak the old event to handlers later in the same snapshot.
 */
internal class CommandGeneration<H : Any, G : Any, O : Any, C : Any>(
    private val primary: H,
    private val updateGroups: (H, MutableList<G>) -> Unit,
    private val updateOutbounds: (H, List<O>) -> Unit,
    private val targetIsCurrent: (Any?) -> Boolean = { true },
) {
    class Ticket internal constructor(
        internal val epoch: Long,
        internal val target: Any?,
    )

    class Begin<C> internal constructor(
        internal val ticket: Ticket,
        internal val previousClient: C?,
    )

    private val lock = Any()
    private var epoch = 0L
    private var target: Any? = null
    private var activeClient: C? = null
    private var cachedGroups: MutableList<G>? = null
    private var cachedOutbounds: List<O>? = null
    private val additionalHandlers = mutableListOf<H>()

    /**
     * Starts a new generation and invalidates the previous ticket and its replay caches.
     * If a client was active, [onPreviousClient] is notified in the same critical section.
     */
    fun begin(
        target: Any?,
        onPreviousClient: ((List<H>) -> Unit)? = null,
    ): Begin<C> =
        synchronized(lock) {
            val previousClient = activeClient
            activeClient = null
            epoch++
            this.target = target
            cachedGroups = null
            cachedOutbounds = null
            val ticket = Ticket(epoch, target)
            if (previousClient != null) onPreviousClient?.invoke(handlersLocked())
            Begin(ticket, previousClient)
        }

    /** Publishes [client] only if [ticket] is still the current generation and target. */
    fun attach(ticket: Ticket, client: C): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(ticket)) return@synchronized false
            activeClient = client
            true
        }

    /**
     * Ends the current generation. Returns the active client (if any) so its owner can release
     * it after the lock; handlers are notified before unlock if such a client existed.
     */
    fun disconnect(onActiveClient: ((List<H>) -> Unit)? = null): C? =
        synchronized(lock) {
            epoch++
            target = null
            cachedGroups = null
            cachedOutbounds = null
            val client = activeClient
            activeClient = null
            if (client != null) onActiveClient?.invoke(handlersLocked())
            client
        }

    fun isCurrent(ticket: Ticket): Boolean = synchronized(lock) { isCurrentLocked(ticket) }

    private fun isCurrentLocked(ticket: Ticket): Boolean =
        ticket.epoch == epoch && ticket.target === target && targetIsCurrent(target)

    /**
     * Runs [block] under the generation lock only if [ticket] is current. Used for events that
     * need their own ordering around a single handler (disconnect notifications and errors).
     */
    fun runIfCurrent(ticket: Ticket, block: (List<H>) -> Unit): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(ticket)) return@synchronized false
            block(handlersLocked())
            true
        }

    /**
     * Notifies every subscribed handler while re-checking the ticket before each callback.
     * Returns true only when the generation was still current through the last handler.
     */
    fun forEachCurrent(ticket: Ticket, action: (H) -> Unit): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(ticket)) return@synchronized false
            for (handler in handlersLocked()) {
                if (!isCurrentLocked(ticket)) return@synchronized false
                action(handler)
            }
            isCurrentLocked(ticket)
        }

    fun writeGroups(ticket: Ticket, groups: List<G>): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(ticket)) return@synchronized false
            val copy = groups.toMutableList()
            cachedGroups = copy
            for (handler in handlersLocked()) {
                if (!isCurrentLocked(ticket)) return@synchronized false
                updateGroups(handler, copy)
            }
            isCurrentLocked(ticket)
        }

    fun writeOutbounds(ticket: Ticket, outbounds: List<O>): Boolean =
        synchronized(lock) {
            if (!isCurrentLocked(ticket)) return@synchronized false
            val copy = outbounds.toList()
            cachedOutbounds = copy
            for (handler in handlersLocked()) {
                if (!isCurrentLocked(ticket)) return@synchronized false
                updateOutbounds(handler, copy)
            }
            isCurrentLocked(ticket)
        }

    /**
     * Adds a handler and replays only the caches of the current, still-matching generation.
     * A handler removed during that replay is not sent the second cached event.
     */
    fun addHandler(handler: H): Boolean =
        synchronized(lock) {
            if (additionalHandlers.contains(handler)) return@synchronized false
            additionalHandlers.add(handler)
            val replayEpoch = epoch
            if (targetIsCurrent(target)) {
                cachedGroups?.let { groups ->
                    if (epoch == replayEpoch && additionalHandlers.contains(handler)) {
                        updateGroups(handler, groups)
                    }
                }
                cachedOutbounds?.let { outbounds ->
                    if (epoch == replayEpoch &&
                        targetIsCurrent(target) &&
                        additionalHandlers.contains(handler)
                    ) {
                        updateOutbounds(handler, outbounds)
                    }
                }
            } else {
                // The target changed without a reconnect yet. These snapshots belong to the old
                // target and must not be replayed even if the same target is later selected.
                cachedGroups = null
                cachedOutbounds = null
            }
            true
        }

    fun removeHandler(handler: H): Boolean = synchronized(lock) { additionalHandlers.remove(handler) }

    private fun handlersLocked(): List<H> = listOf(primary) + additionalHandlers
}
