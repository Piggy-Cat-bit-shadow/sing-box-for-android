package io.nekohasekai.sfa.compose.screen.dashboard.groups

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupSelectionLedgerTest {
    @Test
    fun resetClearsPendingAndRevisionsAndRejectsLateOldAnswer() {
        val ledger = GroupSelectionLedger()
        val old = ledger.begin("proxy", "old-choice")
        assertEquals(mapOf("proxy" to "old-choice"), ledger.pendingTagsIfCurrent(old.generation))
        val oldGeneration = old.generation

        val newGeneration = ledger.reset()
        assertTrue(newGeneration > oldGeneration)
        assertNull(ledger.pendingTagsIfCurrent(oldGeneration))
        assertEquals(emptyMap<String, String>(), ledger.pendingTagsIfCurrent(newGeneration))
        assertEquals(
            GroupSelectionLedger.Settlement.Ignored,
            ledger.settle(old, supported = true, unconfirmed = false, appliedOutboundTag = "old-applied", appliedRevision = 7),
        )
        assertFalse(ledger.fail(old))

        val fresh = ledger.begin("proxy", "new-choice")
        assertTrue(fresh.requestId > old.requestId)
        assertEquals(0L, fresh.expectedRevision)
        assertEquals(mapOf("proxy" to "new-choice"), ledger.pendingTagsIfCurrent(fresh.generation))
    }

    @Test
    fun lateOldAnswerCannotReplaceNewPendingAndCurrentAttemptFallsBackToAppliedTag() {
        val ledger = GroupSelectionLedger()
        val old = ledger.begin("proxy", "old-choice")
        ledger.reset()
        val current = ledger.begin("proxy", "new-choice")

        assertEquals(
            GroupSelectionLedger.Settlement.Ignored,
            ledger.settle(old, supported = true, unconfirmed = false, appliedOutboundTag = "old-applied", appliedRevision = 99),
        )
        assertEquals(mapOf("proxy" to "new-choice"), ledger.pendingTagsIfCurrent(current.generation))
        assertFalse(ledger.fail(old))
        assertEquals(mapOf("proxy" to "new-choice"), ledger.pendingTagsIfCurrent(current.generation))

        val applied =
            ledger.settle(
                current,
                supported = true,
                unconfirmed = false,
                appliedOutboundTag = "hard-switch-winner",
                appliedRevision = 5,
            )
        assertEquals(
            GroupSelectionLedger.Settlement.Applied("proxy", "hard-switch-winner", 5),
            applied,
        )
        assertEquals(emptyMap<String, String>(), ledger.pendingTagsIfCurrent(current.generation))

        val next = ledger.begin("proxy", "requested-only")
        assertEquals(5L, next.expectedRevision)
        assertEquals(
            GroupSelectionLedger.Settlement.Applied("proxy", "requested-only", 6),
            ledger.settle(next, supported = true, unconfirmed = false, appliedOutboundTag = null, appliedRevision = 6),
        )
    }

    @Test
    fun unconfirmedCapabilityAnswerConsumesCurrentPendingWithoutRevision() {
        val ledger = GroupSelectionLedger()
        val unsupported = ledger.begin("proxy", "choice")
        assertEquals(
            GroupSelectionLedger.Settlement.Unconfirmed,
            ledger.settle(unsupported, supported = false, unconfirmed = false, appliedOutboundTag = "x", appliedRevision = 9),
        )
        assertEquals(emptyMap<String, String>(), ledger.pendingTagsIfCurrent(unsupported.generation))
        assertEquals(
            GroupSelectionLedger.Settlement.Ignored,
            ledger.settle(unsupported, supported = true, unconfirmed = false, appliedOutboundTag = "x", appliedRevision = 9),
        )
        assertEquals(0L, ledger.begin("proxy", "retry").expectedRevision)

        val unconfirmed = ledger.begin("proxy2", "choice")
        assertEquals(
            GroupSelectionLedger.Settlement.Unconfirmed,
            ledger.settle(unconfirmed, supported = true, unconfirmed = true, appliedOutboundTag = "x", appliedRevision = 9),
        )
        assertEquals(0L, ledger.begin("proxy2", "retry").expectedRevision)
    }

    @Test
    fun replacedAttemptAndCurrentFailureRetryOnlyOwnThePendingSlot() {
        val ledger = GroupSelectionLedger()
        val first = ledger.begin("proxy", "first")
        val second = ledger.begin("proxy", "second")
        assertTrue(second.requestId > first.requestId)
        assertEquals(
            GroupSelectionLedger.Settlement.Ignored,
            ledger.settle(first, supported = true, unconfirmed = false, appliedOutboundTag = "first", appliedRevision = 1),
        )
        assertFalse(ledger.fail(first))
        assertEquals(mapOf("proxy" to "second"), ledger.pendingTagsIfCurrent(second.generation))

        assertTrue(ledger.fail(second))
        assertEquals(emptyMap<String, String>(), ledger.pendingTagsIfCurrent(second.generation))
        assertEquals(
            GroupSelectionLedger.Settlement.Ignored,
            ledger.settle(second, supported = true, unconfirmed = false, appliedOutboundTag = "second", appliedRevision = 2),
        )

        val retry = ledger.begin("proxy", "retry")
        assertTrue(retry.requestId > second.requestId)
        assertEquals(
            GroupSelectionLedger.Settlement.Applied("proxy", "retry", 3),
            ledger.settle(retry, supported = true, unconfirmed = false, appliedOutboundTag = "retry", appliedRevision = 3),
        )
    }

    @Test
    fun resetWaitsForInFlightGenerationSnapshotAndThenBlocksStaleGroupApply() {
        val ledger = GroupSelectionLedger()
        val old = ledger.begin("proxy", "optimistic")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val published = AtomicReference<Map<String, String>?>()
        val snapshotError = AtomicReference<Throwable?>()
        val snapshotThread =
            thread(name = "pending-snapshot") {
                try {
                    ledger.withPendingIfCurrent(old.generation) { pending ->
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        published.set(pending)
                    }
                } catch (t: Throwable) {
                    snapshotError.set(t)
                }
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val resetDone = CountDownLatch(1)
        val resetError = AtomicReference<Throwable?>()
        val resetThread =
            thread(name = "reset-generation") {
                try {
                    ledger.reset()
                } catch (t: Throwable) {
                    resetError.set(t)
                } finally {
                    resetDone.countDown()
                }
            }
        assertFalse(
            "reset must wait for the in-flight snapshot publication",
            resetDone.await(200, TimeUnit.MILLISECONDS),
        )
        release.countDown()
        snapshotThread.join(5000)
        assertTrue(resetDone.await(5, TimeUnit.SECONDS))
        resetThread.join(5000)
        assertNull(snapshotError.get())
        assertNull(resetError.get())
        assertEquals(mapOf("proxy" to "optimistic"), published.get())

        var staleApplied = false
        val staleResult =
            ledger.withPendingIfCurrent(old.generation) {
                staleApplied = true
                it
            }
        assertNull(staleResult)
        assertFalse(staleApplied)
        assertNotNull(ledger.pendingTagsIfCurrent(ledger.currentGeneration()))
        assertEquals(emptyMap<String, String>(), ledger.pendingTagsIfCurrent(ledger.currentGeneration()))
    }
}
