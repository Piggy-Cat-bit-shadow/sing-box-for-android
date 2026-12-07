package io.nekohasekai.sfa.compose.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two-field terminal contract, exercised on the pure data layer.
 *
 * Ported from `satelite-one` `core/UrlTestResultTest.kt` (`933365e7`) and adapted to this client's
 * `GroupItem`. The kernel reuses `urlTestDelay` (int) and `urlTestTime` (seconds) with this meaning:
 * a positive delay is a success, a zero delay WITH a time is a genuine failure, and no time is
 * "never tested". No `-1` sentinel and no magic delay threshold exists in this model, so the only
 * ways to get these wrong are reading the fields from different results or treating zero as
 * "missing". Both are pinned here.
 */
class UrlTestResultTest {

    private fun item(tag: String, delay: Int = 0, completedAt: Long = 0L) =
        GroupItem(
            tag = tag,
            type = "vless",
            displayType = "VLESS",
            urlTestTime = completedAt,
            urlTestDelay = delay,
        )

    @Test
    fun `a snapshot entry keeps its own delay and completion time together`() {
        val results = urlTestResultsOf(
            listOf(
                item("ok", delay = 123, completedAt = 1_700_000_000L),
                item("failed", delay = 0, completedAt = 1_700_000_010L),
                item("untested", delay = 0, completedAt = 0L),
            ),
        )

        assertEquals(UrlTestResult(123, 1_700_000_000L), results["ok"])
        assertEquals(
            "a failure is a terminal result, not a missing one",
            UrlTestResult(0, 1_700_000_010L),
            results["failed"],
        )
        assertTrue(
            "0/0 means never tested; mapping it to a zero result would fake a timeout",
            "untested" !in results,
        )
    }

    @Test
    fun `a new failure carries only the new time, never an older success`() {
        val first = urlTestResultsOf(listOf(item("n", delay = 42, completedAt = 1_000L)))
        val second = urlTestResultsOf(listOf(item("n", delay = 0, completedAt = 2_000L)))

        assertTrue(first.getValue("n").isSuccess)
        assertEquals(
            "the failure's delay must be paired with the failure's own completion time",
            UrlTestResult(0, 2_000L),
            second["n"],
        )
        assertTrue(second.getValue("n").isTimeout)
    }

    @Test
    fun `one snapshot replaces the map instead of accumulating old tags`() {
        val results = urlTestResultsOf(listOf(item("kept", delay = 5, completedAt = 10L)))
        assertEquals(setOf("kept"), results.keys)

        val next = urlTestResultsOf(listOf(item("other", delay = 7, completedAt = 20L)))
        assertEquals("a tag absent from the snapshot has no result any more", setOf("other"), next.keys)
    }

    @Test
    fun `the stop frame is not a measurement and must not erase the last results`() {
        // SubscribeOutbounds sends a zero-length list once the service is not STARTED. A running
        // config always has at least one outbound, so this frame carries no information - and
        // treating it as one would wipe an offline test's result when its temporary core stops.
        assertNull(urlTestResultsUpdate(emptyList()))

        val freshInstance = urlTestResultsUpdate(listOf(item("n", delay = 0, completedAt = 0L)))
        assertTrue("a running instance that has not measured anything has no results", freshInstance!!.isEmpty())
    }

    @Test
    fun `the display decision is the two-field rule`() {
        assertEquals(UrlTestDisplay.Untested, urlTestDisplay(null))
        assertEquals(UrlTestDisplay.Untested, urlTestDisplay(UrlTestResult(0, 0L)))
        assertEquals(UrlTestDisplay.Timeout, urlTestDisplay(UrlTestResult(0, 1_700_000_000L)))
        assertEquals(UrlTestDisplay.Delay, urlTestDisplay(UrlTestResult(1, 1_700_000_000L)))
        assertEquals(UrlTestDisplay.Delay, urlTestDisplay(UrlTestResult(120, 1_700_000_000L)))
    }

    @Test
    fun `a legitimate large delay is a success, not a timeout`() {
        // 65000/65535 used to be hard-coded failure sentinels in the UI. The kernel caps a positive
        // RTT at 65535, and with a completion time it is still a successful measurement.
        assertEquals(UrlTestDisplay.Delay, urlTestDisplay(UrlTestResult(65_535, 1_700_000_000L)))
    }

    @Test
    fun `the raw-field overload agrees with the result overload`() {
        assertEquals(UrlTestDisplay.Untested, urlTestDisplay(0, 0L))
        assertEquals(UrlTestDisplay.Timeout, urlTestDisplay(0, 10L))
        assertEquals(UrlTestDisplay.Delay, urlTestDisplay(12, 10L))
    }

    @Test
    fun `a positive delay without a time is still a measurement`() {
        // The kernel writes the pair together, so this state only comes from an older producer or a
        // fixture. It must not be read as "never tested": that would hide a delay the user already
        // paid for. It is not a timeout either, because a delay exists.
        assertEquals(UrlTestDisplay.Delay, urlTestDisplay(12, 0L))
        assertTrue(UrlTestResult(12, 0L).isTerminal)
        assertTrue(UrlTestResult(12, 0L).isSuccess)
        assertFalse(UrlTestResult(12, 0L).isTimeout)
        assertEquals(
            UrlTestResult(12, 0L),
            urlTestResultsOf(listOf(item("n", delay = 12, completedAt = 0L)))["n"],
        )
    }

    @Test
    fun `a urltest group prefers its own scoped pair over a tag-level one`() {
        val scoped = UrlTestResult(80, 2_000L)
        val global = UrlTestResult(30, 1_000L)

        assertEquals(
            "a url-test group measured each member against its own target",
            scoped,
            resultForMember("urltest", scoped, global),
        )
        assertEquals(
            "without a scoped pair the tag-level result is the fallback",
            global,
            resultForMember("urltest", null, global),
        )
    }

    @Test
    fun `every other group keeps the newer complete pair`() {
        val older = UrlTestResult(30, 1_000L)
        val newer = UrlTestResult(0, 2_000L)

        assertEquals(
            "a fresh failure must not be replaced by an older success",
            newer,
            resultForMember("selector", older, newer),
        )
        assertEquals(older, resultForMember("selector", older, UrlTestResult(10, 500L)))
        assertEquals(older, resultForMember("selector", older, null))
        assertNull(resultForMember("selector", null, null))
    }
}
