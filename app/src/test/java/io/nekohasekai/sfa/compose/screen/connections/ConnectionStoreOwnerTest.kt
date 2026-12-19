package io.nekohasekai.sfa.compose.screen.connections

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStoreOwnerTest {
    private class FakeStore(val id: Int) {
        val events = mutableListOf<String>()
        val closes = AtomicInteger(0)
        var onApply: ((String) -> Unit)? = null

        fun close() {
            closes.incrementAndGet()
        }
    }

    private fun storeOwner(): ConnectionStoreOwner<FakeStore, String> {
        val nextId = AtomicInteger(1)
        return ConnectionStoreOwner(
            create = { FakeStore(nextId.getAndIncrement()) },
            apply = { store, event ->
                store.onApply?.invoke(event)
                store.events.add(event)
            },
        )
    }

    @Test
    fun delayedClearOfOldGenerationCannotRemoveNewGenerationEvents() = runBlocking {
        val owner = storeOwner()
        owner.write("old-1")
        val reset = owner.detach()
        val oldStore = reset.store!!
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        var clearedUi = false
        val cleanup =
            launch(Dispatchers.Default) {
                cleanupStarted.complete(Unit)
                releaseCleanup.await()
                oldStore.close()
                if (owner.isCurrent(reset)) {
                    clearedUi = true
                }
            }
        cleanupStarted.await()

        val newRevision = owner.write("new-baseline")
        val finalRevision = owner.write("new-delta")
        assertFalse(owner.isCurrent(reset))
        releaseCleanup.complete(Unit)
        cleanup.join()

        assertEquals(1, oldStore.closes.get())
        assertFalse(clearedUi)
        val snapshot = owner.snapshot { store ->
            assertNotSame(oldStore, store)
            assertEquals(0, store!!.closes.get())
            store.events.toList()
        }
        assertEquals(finalRevision, snapshot.revision)
        assertTrue(newRevision < finalRevision)
        assertEquals(listOf("new-baseline", "new-delta"), snapshot.value)
        assertEquals(finalRevision, owner.revisions.value)
    }

    @Test
    fun detachWaitsForInFlightOldWriteAndNewGenerationUsesOnlyNewStore() = runBlocking {
        val owner = storeOwner()
        owner.write("old")
        val oldStore = owner.read { it!! }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        oldStore.onApply = { event ->
            if (event == "old-inflight") {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
        }
        val writeError = AtomicReference<Throwable?>()
        val writer =
            thread(name = "old-writer") {
                try {
                    owner.write("old-inflight")
                } catch (t: Throwable) {
                    writeError.set(t)
                }
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val detached = AtomicReference<ConnectionStoreOwner.Reset<FakeStore>?>()
        val detachStarted = CountDownLatch(1)
        val detachError = AtomicReference<Throwable?>()
        val detacher =
            thread(name = "detach") {
                detachStarted.countDown()
                try {
                    detached.set(owner.detach())
                } catch (t: Throwable) {
                    detachError.set(t)
                }
            }
        assertTrue(detachStarted.await(5, TimeUnit.SECONDS))
        assertNull("detach must wait for the in-flight apply", detached.get())
        release.countDown()
        writer.join(5000)
        detacher.join(5000)
        assertNull(writeError.get())
        assertNull(detachError.get())
        assertSame(oldStore, detached.get()!!.store)
        assertEquals(listOf("old", "old-inflight"), oldStore.events)

        owner.write("new")
        val newStore = owner.read { it!! }
        assertNotSame(oldStore, newStore)
        assertEquals(listOf("new"), newStore.events)
        oldStore.close()
        assertEquals(listOf("new"), owner.read { it!!.events.toList() })
        assertEquals(0, newStore.closes.get())
        assertFalse(owner.isCurrent(detached.get()!!))
    }

    @Test
    fun detachBumpsRevisionEvenWithoutStoreSoOldUiClearIsStale() {
        val owner = storeOwner()
        val reset = owner.detach()
        assertNull(reset.store)
        owner.write("new")
        assertFalse(owner.isCurrent(reset))
        assertTrue(owner.currentRevision > reset.revision)
        assertEquals(owner.currentRevision, owner.revisions.value)
    }
}
