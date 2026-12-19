package io.nekohasekai.sfa.utils

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandGenerationTest {
    private data class Target(val name: String)

    private class TestHandler(val name: String = "handler") {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var onGroups: ((MutableList<String>) -> Unit)? = null
        var onOutbounds: ((List<Int>) -> Unit)? = null
    }

    private fun gate(
        primary: TestHandler,
        targetIsCurrent: (Any?) -> Boolean = { true },
    ) = CommandGeneration<TestHandler, String, Int, String>(
        primary = primary,
        updateGroups = { handler, groups ->
            handler.events.add("groups:${groups.joinToString(",")}")
            handler.onGroups?.invoke(groups)
        },
        updateOutbounds = { handler, outbounds ->
            handler.events.add("outbounds:${outbounds.joinToString(",")}")
            handler.onOutbounds?.invoke(outbounds)
        },
        targetIsCurrent = targetIsCurrent,
    )

    @Test
    fun oldTicketCannotWriteCacheOrNotifyAfterNextGenerationBegins() {
        val primary = TestHandler("primary")
        val late = TestHandler("late")
        val generation = gate(primary)
        val old = generation.begin("local")
        assertTrue(generation.attach(old.ticket, "client-old"))
        assertTrue(generation.writeGroups(old.ticket, listOf("old-a")))
        assertEquals(listOf("groups:old-a"), primary.events)

        val next =
            generation.begin("local") { handlers ->
                handlers.forEach { it.events.add("disconnected") }
            }
        assertEquals(listOf("groups:old-a", "disconnected"), primary.events)
        assertEquals("client-old", next.previousClient)
        assertFalse(generation.isCurrent(old.ticket))
        assertFalse(generation.writeGroups(old.ticket, listOf("stale")))
        assertFalse(generation.writeOutbounds(old.ticket, listOf(99)))
        assertFalse(generation.forEachCurrent(old.ticket) { it.events.add("stale-callback") })
        assertEquals(listOf("groups:old-a", "disconnected"), primary.events)

        assertTrue(generation.addHandler(late))
        assertTrue("old cache must not replay after begin", late.events.isEmpty())
        assertTrue(generation.writeGroups(next.ticket, listOf("new-a")))
        assertEquals(listOf("groups:new-a"), late.events)
        assertEquals(listOf("groups:old-a", "disconnected", "groups:new-a"), primary.events)
    }

    @Test
    fun callbackPausedInsideDispatchHoldsTheGenerationUntilPublishCompletes() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val primary = TestHandler("primary")
        val generation = gate(primary)
        val first = generation.begin("local")
        assertTrue(generation.attach(first.ticket, "client-old"))
        primary.onGroups = {
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
        }

        val writerError = AtomicReference<Throwable?>()
        val writer =
            thread(name = "old-writer") {
                try {
                    assertTrue(generation.writeGroups(first.ticket, listOf("old")))
                } catch (t: Throwable) {
                    writerError.set(t)
                }
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("groups:old"), primary.events)

        val started = CountDownLatch(1)
        val began = CountDownLatch(1)
        val beginError = AtomicReference<Throwable?>()
        val nextThread =
            thread(name = "next-generation") {
                started.countDown()
                try {
                    generation.begin("local") { handlers ->
                        handlers.forEach { it.events.add("disconnected") }
                    }
                } catch (t: Throwable) {
                    beginError.set(t)
                } finally {
                    began.countDown()
                }
            }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertFalse(
            "begin must wait for the in-flight generation-locked callback",
            began.await(200, TimeUnit.MILLISECONDS),
        )
        assertEquals(listOf("groups:old"), primary.events)

        release.countDown()
        writer.join(5000)
        assertTrue(began.await(5, TimeUnit.SECONDS))
        nextThread.join(5000)
        assertNull(writerError.get())
        assertNull(beginError.get())
        assertEquals(listOf("groups:old", "disconnected"), primary.events)
    }

    @Test
    fun cacheReplayIsBoundToCurrentGenerationAndTarget() {
        val targetA = Target("A")
        val targetB = Target("B")
        var currentTarget: Any? = targetA
        val primary = TestHandler("primary")
        val first = TestHandler("first")
        val second = TestHandler("second")
        val third = TestHandler("third")
        val generation = gate(primary) { target -> currentTarget === target }
        val a = generation.begin(targetA)
        assertTrue(generation.writeGroups(a.ticket, listOf("a-groups")))
        assertTrue(generation.writeOutbounds(a.ticket, listOf(1, 2)))

        assertTrue(generation.addHandler(first))
        assertEquals(listOf("groups:a-groups", "outbounds:1,2"), first.events)
        assertFalse(generation.addHandler(first))
        assertEquals(2, first.events.size)
        assertTrue(generation.removeHandler(first))
        assertTrue(generation.writeGroups(a.ticket, listOf("a-groups-2")))
        assertEquals(2, first.events.size)
        assertTrue(generation.addHandler(first))
        assertEquals(
            listOf("groups:a-groups", "outbounds:1,2", "groups:a-groups-2", "outbounds:1,2"),
            first.events,
        )

        currentTarget = targetB
        assertFalse(generation.writeGroups(a.ticket, listOf("stale")))
        assertTrue(generation.addHandler(second))
        assertTrue("old target cache must not replay after target switch", second.events.isEmpty())
        currentTarget = targetA
        assertTrue(generation.addHandler(third))
        assertTrue("invalidated cache must not be resurrected", third.events.isEmpty())
        val oldOutboundsReplayed =
            first.events.count { it == "outbounds:1,2" }

        currentTarget = targetB
        val b = generation.begin(targetB)
        assertTrue(generation.writeGroups(b.ticket, listOf("b-groups")))
        val late = TestHandler("late")
        assertTrue(generation.addHandler(late))
        assertEquals(listOf("groups:b-groups"), late.events)
        assertTrue(first.events.contains("groups:b-groups"))
        assertEquals(oldOutboundsReplayed, first.events.count { it == "outbounds:1,2" })
    }

    @Test
    fun handlerRemovedDuringReplayGetsNoSecondCachedEvent() {
        val primary = TestHandler("primary")
        val transient = TestHandler("transient")
        lateinit var generation: CommandGeneration<TestHandler, String, Int, String>
        generation = gate(primary)
        val first = generation.begin("local")
        assertTrue(generation.writeGroups(first.ticket, listOf("cached")))
        assertTrue(generation.writeOutbounds(first.ticket, listOf(7)))
        transient.onGroups = { generation.removeHandler(transient) }

        assertTrue(generation.addHandler(transient))
        assertEquals(listOf("groups:cached"), transient.events)
        assertTrue(generation.writeGroups(first.ticket, listOf("next")))
        assertEquals(listOf("groups:cached"), transient.events)
    }

    @Test
    fun reentrantGenerationChangeStopsOldEventForRemainingHandlers() {
        val primary = TestHandler("primary")
        val other = TestHandler("other")
        val generation = gate(primary)
        val first = generation.begin("local")
        assertTrue(generation.attach(first.ticket, "client"))
        assertTrue(generation.addHandler(other))
        primary.onGroups = {
            generation.disconnect { handlers ->
                handlers.forEach { it.events.add("disconnected") }
            }
        }

        assertFalse(generation.writeGroups(first.ticket, listOf("old")))
        assertEquals(listOf("groups:old", "disconnected"), primary.events)
        assertEquals(listOf("disconnected"), other.events)
        assertFalse(generation.isCurrent(first.ticket))
        primary.onGroups = null

        val second = generation.begin("local")
        val late = TestHandler("late")
        assertTrue(generation.addHandler(late))
        assertTrue(late.events.isEmpty())
        assertTrue(generation.writeGroups(second.ticket, listOf("new")))
        assertEquals(listOf("groups:new"), late.events)
    }
}
