package io.nekohasekai.sfa.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The revision identity has to be the kernel's, not a look-alike: `activeRevision` in the reload
 * answer is sha256(config bytes) in lowercase hex, truncated to 16 characters. If this client
 * computed anything else, every reload would classify as a mismatch and the check mark would never
 * be earned - or worse, would be earned against the wrong document.
 */
class ProfileApplyTest {
    @Test
    fun revisionIsTheKernelsSixteenCharacterSha256Prefix() {
        // sha256("{}") = 44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a
        // The kernel takes [:16] of the lowercase hex, so the first sixteen characters are
        // "44136fa355b3678a" - fifteen characters would collapse two documents into one revision.
        assertEquals("44136fa355b3678a", ProfileApply.revisionOf("{}"))
        assertEquals(16, ProfileApply.revisionOf("{}").length)
    }

    @Test
    fun aDifferentDocumentHasADifferentRevision() {
        assertTrue(ProfileApply.revisionOf("{}") != ProfileApply.revisionOf("{}\n"))
    }

    @Test
    fun aConfirmedReloadOfThisRevisionIsApplied() {
        val verdict =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "instance-1",
                    activeRevision = "44136fa355b3678",
                    status = "restarted",
                ),
                expectedRevision = "44136fa355b3678",
            )
        assertEquals(ProfileApply.ConfigVerdict.Applied("44136fa355b3678"), verdict)
    }

    @Test
    fun aReloadThatLandedOnAnotherRevisionIsAMismatch() {
        val verdict =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "instance-1",
                    activeRevision = "aaaaaaaaaaaaaaaa",
                ),
                expectedRevision = "44136fa355b3678",
            )
        assertTrue(verdict is ProfileApply.ConfigVerdict.Mismatch)
        assertEquals(
            "aaaaaaaaaaaaaaaa",
            (verdict as ProfileApply.ConfigVerdict.Mismatch).applied,
        )
    }

    @Test
    fun aStaleExpectationIsStillAnApply() {
        // The kernel says "stale" when the instance the caller expected had already been replaced,
        // and it says explicitly that the reload is still performed. Every first reload after a
        // service restart looks like this, so treating stale as a verdict would refuse the check
        // mark - and the provider refresh - for a configuration the core did apply.
        val verdict =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "instance-2",
                    activeRevision = "44136fa355b3678",
                    stale = true,
                ),
                expectedRevision = "44136fa355b3678",
            )
        assertEquals(
            ProfileApply.ConfigVerdict.Applied("44136fa355b3678", expectationWasStale = true),
            verdict,
        )
    }

    @Test
    fun aStaleAnswerThatLandedOnAnotherRevisionIsStillAMismatch() {
        val verdict =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "instance-2",
                    activeRevision = "bbbbbbbbbbbbbbbb",
                    stale = true,
                ),
                expectedRevision = "44136fa355b3678",
            )
        assertTrue(verdict is ProfileApply.ConfigVerdict.Mismatch)
    }

    @Test
    fun aReloadWithoutTheWrittenRevisionIsUnconfirmedNotApplied() {
        val verdict =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "instance-1",
                    activeRevision = "44136fa355b3678",
                ),
                expectedRevision = "",
            )
        assertTrue(verdict is ProfileApply.ConfigVerdict.Unconfirmed)
    }

    @Test
    fun aCoreWithoutTheRpcCannotConfirmAnything() {
        val legacy =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(supported = false),
                expectedRevision = "44136fa355b3678",
            )
        assertTrue(legacy is ProfileApply.ConfigVerdict.Unconfirmed)

        val unconfirmed =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(supported = true, unconfirmed = true),
                expectedRevision = "44136fa355b3678",
            )
        assertTrue(unconfirmed is ProfileApply.ConfigVerdict.Unconfirmed)
    }

    @Test
    fun aReloadThatStoppedTheCoreIsAFailure() {
        val stopped =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "",
                    activeRevision = "44136fa355b3678",
                    status = "stopped",
                ),
                expectedRevision = "44136fa355b3678",
            )
        assertTrue(stopped is ProfileApply.ConfigVerdict.Failed)

        val noInstance =
            ProfileApply.classifyReload(
                ServiceReloadReadBack(
                    supported = true,
                    instanceId = "",
                    activeRevision = "44136fa355b3678",
                    status = "restarted",
                ),
                expectedRevision = "44136fa355b3678",
            )
        assertTrue(noInstance is ProfileApply.ConfigVerdict.Failed)
    }

    @Test
    fun onlyAConfirmedApplyEarnsTheCheckMark() {
        assertTrue(
            ProfileApply.Report(
                ProfileApply.ConfigVerdict.Applied("44136fa355b3678"),
                ProfileApply.ProviderVerdict.Skipped("test"),
            ).configSettled,
        )
        // "The document did not change" confirms nothing about the RUNNING core: this client cannot
        // ask which revision it serves, so an interrupted earlier apply would otherwise show a check
        // mark for a configuration the core never loaded.
        assertTrue(
            !ProfileApply.Report(
                ProfileApply.ConfigVerdict.Unchanged("44136fa355b3678"),
                ProfileApply.ProviderVerdict.Skipped("test"),
            ).configSettled,
        )
        assertTrue(
            !ProfileApply.Report(
                ProfileApply.ConfigVerdict.Mismatch("aaaaaaaaaaaaaaaa", "44136fa355b3678"),
                ProfileApply.ProviderVerdict.Skipped("test"),
            ).configSettled,
        )
    }

    @Test
    fun aBusyProviderIsNotAFailure() {
        // The kernel documents a refresh that races the provider's own timer as "not an error".
        val summary = ProviderRefreshSummary.parse("""{"results":[{"tag":"pp","status":"busy"}]}""")!!
        val report =
            ProfileApply.Report(
                ProfileApply.ConfigVerdict.Applied("44136fa355b3678"),
                ProfileApply.ProviderVerdict.Summary(summary),
            )
        assertTrue(!report.isError)
    }

    @Test
    fun anOldCoresCapabilityAnswerIsNotAFailure() {
        // `Unavailable` means "the answer could not be read" and is a failure; `Unsupported` means
        // "this core predates the RPC" and must not turn a successful profile update into an error.
        val report =
            ProfileApply.Report(
                ProfileApply.ConfigVerdict.Applied("44136fa355b3678"),
                ProfileApply.ProviderVerdict.Unsupported("provider refresh is not supported"),
            )
        assertTrue(!report.isError)
        assertTrue(report.configSettled)
    }

    @Test
    fun aFailedProviderIsAFailure() {
        val summary = ProviderRefreshSummary.parse("""{"results":[{"tag":"pp","status":"failed"}]}""")!!
        val report =
            ProfileApply.Report(
                ProfileApply.ConfigVerdict.Applied("44136fa355b3678"),
                ProfileApply.ProviderVerdict.Summary(summary),
            )
        assertTrue(report.isError)
    }

    @Test
    fun aPartialProviderRefreshIsAnErrorEvenWhenTheConfigurationApplied() {
        val summary =
            ProviderRefreshSummary.parse(
                """
                {"results":[{"tag":"pp","status":"published","restart_required":true}]}
                """.trimIndent(),
            )!!
        val report =
            ProfileApply.Report(
                ProfileApply.ConfigVerdict.Applied("44136fa355b3678"),
                ProfileApply.ProviderVerdict.Summary(summary),
            )
        assertTrue(report.isError)
    }
}
