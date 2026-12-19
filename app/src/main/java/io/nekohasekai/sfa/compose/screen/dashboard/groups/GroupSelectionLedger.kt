package io.nekohasekai.sfa.compose.screen.dashboard.groups

/**
 * Owns the pending selection attempts and the kernel revision expectations for one Groups
 * connection generation.
 *
 * A selection attempt carries both the generation and its own request id. Ending a connection
 * generation synchronously resets the pending attempts and revisions; an answer from an older
 * generation can neither settle a row nor write a revision into the new generation. Request ids
 * stay monotonic across resets, so a late answer can never match a newer attempt for the same
 * group tag.
 *
 * The generation check and the state publication are done under the same lock. That lets the
 * view model publish UI derived from a snapshot only while its generation is still current.
 */
internal class GroupSelectionLedger {
    data class Attempt(
        val generation: Long,
        val requestId: Long,
        val groupTag: String,
        val requestedTag: String,
        val expectedRevision: Long,
    )

    sealed class Settlement {
        data object Ignored : Settlement()

        data object Unconfirmed : Settlement()

        data class Applied(
            val groupTag: String,
            val appliedTag: String,
            val revision: Long,
        ) : Settlement()
    }

    private data class Pending(val requestId: Long, val tag: String)

    private val lock = Any()
    private var generation = 0L
    private var nextRequestId = 0L
    private val pending = mutableMapOf<String, Pending>()
    private val appliedRevisions = mutableMapOf<String, Long>()

    /** Ends the current generation and returns the new one. */
    fun reset(): Long =
        synchronized(lock) {
            generation++
            pending.clear()
            appliedRevisions.clear()
            generation
        }

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun begin(groupTag: String, requestedTag: String): Attempt =
        synchronized(lock) {
            val requestId = ++nextRequestId
            val expectedRevision = appliedRevisions[groupTag] ?: 0L
            pending[groupTag] = Pending(requestId, requestedTag)
            Attempt(generation, requestId, groupTag, requestedTag, expectedRevision)
        }

    fun <T> withCurrentGeneration(expectedGeneration: Long, block: () -> T): T? =
        synchronized(lock) {
            if (generation != expectedGeneration) null else block()
        }

    fun pendingTagsIfCurrent(expectedGeneration: Long): Map<String, String>? =
        synchronized(lock) {
            if (generation != expectedGeneration) {
                null
            } else {
                pending.mapValues { it.value.tag }
            }
        }

    fun <T> withPendingIfCurrent(
        expectedGeneration: Long,
        block: (Map<String, String>) -> T,
    ): T? =
        synchronized(lock) {
            if (generation != expectedGeneration) {
                null
            } else {
                block(pending.mapValues { it.value.tag })
            }
        }

    /**
     * Settles [attempt] only while it is still the current pending attempt of this generation.
     * An unconfirmed capability answer still consumes the current pending attempt but changes no
     * revision or selection state.
     */
    fun settle(
        attempt: Attempt,
        supported: Boolean,
        unconfirmed: Boolean,
        appliedOutboundTag: String?,
        appliedRevision: Long,
    ): Settlement =
        synchronized(lock) {
            val current = pending[attempt.groupTag]
            if (generation != attempt.generation || current?.requestId != attempt.requestId) {
                return@synchronized Settlement.Ignored
            }
            pending.remove(attempt.groupTag)
            if (!supported || unconfirmed) {
                return@synchronized Settlement.Unconfirmed
            }
            val appliedTag = appliedOutboundTag ?: attempt.requestedTag
            appliedRevisions[attempt.groupTag] = appliedRevision
            Settlement.Applied(attempt.groupTag, appliedTag, appliedRevision)
        }

    /** Returns true only for the current attempt of the current generation. */
    fun fail(attempt: Attempt): Boolean =
        synchronized(lock) {
            val current = pending[attempt.groupTag]
            if (generation != attempt.generation || current?.requestId != attempt.requestId) {
                return@synchronized false
            }
            pending.remove(attempt.groupTag)
            true
        }
}
