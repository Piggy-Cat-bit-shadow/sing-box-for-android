package io.nekohasekai.sfa.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The provider refresh answer is read from two serializers (protobuf on the CommandClient path, the
 * Go struct on the in-process path), so the parser must accept both spellings and must never turn an
 * unreadable answer into "no providers".
 */
class ProviderRefreshTest {
    @Test
    fun parsesTheSnakeCaseWireFormat() {
        val summary =
            ProviderRefreshSummary.parse(
                """
                {
                  "results": [
                    {
                      "tag": "pp",
                      "status": "published",
                      "requested_revision": 4,
                      "applied_revision": 4,
                      "pending_tags": ["grp"],
                      "restart_required": true,
                      "reason": ""
                    }
                  ],
                  "cancelled": false,
                  "box_changed": true
                }
                """.trimIndent(),
            )
        assertNotNull(summary)
        summary!!
        assertEquals(1, summary.total)
        assertEquals(1, summary.published)
        assertEquals(4L, summary.results.single().requestedRevision)
        assertEquals(4L, summary.results.single().appliedRevision)
        assertEquals(listOf("grp"), summary.results.single().pendingTags)
        assertTrue(summary.results.single().restartRequired)
        assertTrue(summary.boxChanged)
    }

    @Test
    fun parsesTheCamelCaseWireFormat() {
        val summary =
            ProviderRefreshSummary.parse(
                """
                {
                  "results": [
                    {
                      "tag": "pp",
                      "status": "unchanged",
                      "pendingTags": ["grp"],
                      "restartRequired": true,
                      "requestedRevision": 7,
                      "appliedRevision": 6
                    }
                  ],
                  "cancelled": true,
                  "boxChanged": true
                }
                """.trimIndent(),
            )
        assertNotNull(summary)
        summary!!
        assertEquals(1, summary.unchanged)
        assertTrue(summary.results.single().restartRequired)
        assertEquals(listOf("grp"), summary.results.single().pendingTags)
        assertEquals(7L, summary.results.single().requestedRevision)
        assertEquals(6L, summary.results.single().appliedRevision)
        assertTrue(summary.cancelled)
        assertTrue(summary.boxChanged)
    }

    @Test
    fun anEmptyBatchIsAZeroProviderAnswerNotAnUnreadableOne() {
        val summary = ProviderRefreshSummary.parse("""{"results":[]}""")
        assertNotNull(summary)
        assertEquals(0, summary!!.total)
        assertFalse(summary.partlyApplied)
    }

    @Test
    fun noAnswerIsNotAnEmptyAnswer() {
        assertNull(ProviderRefreshSummary.parse(null))
        assertNull(ProviderRefreshSummary.parse(""))
        assertNull(ProviderRefreshSummary.parse("not json"))
        assertNull(ProviderRefreshSummary.parse("[]"))
    }

    @Test
    fun anEmptyObjectIsTheRealZeroProviderAnswer() {
        // The Android path goes through the kernel gRPC `RefreshRemoteProviders`, whose response is
        // serialized with protobuf `omitempty`: a box with no remote providers answers `{}`, not
        // `{"results":[]}`. Treating `{}` as unreadable would report a failure for every plain
        // configuration.
        val summary = ProviderRefreshSummary.parse("{}")
        assertNotNull(summary)
        summary!!
        assertEquals(0, summary.total)
        assertTrue(summary.supported)
        assertFalse(summary.partlyApplied)
    }

    @Test
    fun anOldCoreCapabilityDocumentIsNotAReportWithZeroProviders() {
        // The kernel emits exactly this for a core without the RPC, precisely so the two are not
        // confused. It parses, and it says supported=false; the caller must branch on that instead
        // of reporting "no providers".
        val summary =
            ProviderRefreshSummary.parse(
                """{"supported":false,"reason":"provider refresh is not supported by this core"}""",
            )
        assertNotNull(summary)
        summary!!
        assertFalse(summary.supported)
        assertEquals("provider refresh is not supported by this core", summary.reason)
        assertEquals(0, summary.total)
    }

    @Test
    fun aRealReportDefaultsToSupported() {
        val summary = ProviderRefreshSummary.parse("""{"results":[]}""")!!
        assertTrue(summary.supported)
    }

    @Test
    fun aStatusThisClientDoesNotKnowIsCountedAsUnknownInsteadOfSuccess() {
        val summary =
            ProviderRefreshSummary.parse(
                """
                {"results":[{"tag":"pp","status":"teleported"}]}
                """.trimIndent(),
            )!!
        assertEquals(1, summary.unknown)
        assertEquals(0, summary.published)
        assertFalse(summary.partlyApplied)
    }

    @Test
    fun pendingOrRestartRequiredMakeTheBatchPartial() {
        val pending =
            ProviderRefreshSummary.parse(
                """{"results":[{"tag":"pp","status":"published","pending_tags":["grp"]}]}""",
            )!!
        assertTrue(pending.partlyApplied)
        assertEquals(1, pending.pending)

        val restart =
            ProviderRefreshSummary.parse(
                """{"results":[{"tag":"pp","status":"published","restart_required":true}]}""",
            )!!
        assertTrue(restart.partlyApplied)

        val settled =
            ProviderRefreshSummary.parse(
                """{"results":[{"tag":"pp","status":"published"}]}""",
            )!!
        assertFalse(settled.partlyApplied)
    }
}
