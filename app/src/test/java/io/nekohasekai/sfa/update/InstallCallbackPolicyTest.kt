package io.nekohasekai.sfa.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** U-03/U-06: the PackageInstaller result mapping that drives UpdateState.InstallStatus. */
class InstallCallbackPolicyTest {
    @Test
    fun statusCodesMatchThePlatformConstantsTheyMirror() {
        assertEquals(0, InstallCallbackPolicy.STATUS_SUCCESS)
        assertEquals(1, InstallCallbackPolicy.STATUS_FAILURE)
        assertEquals(3, InstallCallbackPolicy.STATUS_FAILURE_ABORTED)
        assertEquals(-1, InstallCallbackPolicy.STATUS_PENDING_USER_ACTION)
    }

    @Test
    fun pendingUserActionAndSuccessAreDistinctOutcomes() {
        assertEquals(
            InstallCallbackPolicy.Outcome.PendingUserAction,
            InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_PENDING_USER_ACTION, null),
        )
        assertEquals(
            InstallCallbackPolicy.Outcome.Success,
            InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_SUCCESS, null),
        )
        assertEquals(
            InstallCallbackPolicy.Outcome.Cancelled,
            InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_FAILURE_ABORTED, "aborted"),
        )
    }

    @Test
    fun aMissingStatusExtraIsUnknownNotAFailure() {
        val outcome = InstallCallbackPolicy.classify(null, null)
        assertTrue(outcome is InstallCallbackPolicy.Outcome.Unknown)
        assertTrue((outcome as InstallCallbackPolicy.Outcome.Unknown).reason.contains("EXTRA_STATUS"))
        assertTrue(InstallCallbackPolicy.classify(null, "stale text") is InstallCallbackPolicy.Outcome.Unknown)
    }

    @Test
    fun pendingUserActionStaysDistinctFromUnknownAndFailure() {
        assertEquals(
            InstallCallbackPolicy.Outcome.PendingUserAction,
            InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_PENDING_USER_ACTION, null),
        )
        assertTrue(InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_PENDING_USER_ACTION, "msg") is InstallCallbackPolicy.Outcome.PendingUserAction)
    }

    @Test
    fun failuresKeepThePlatformMessageOrCarryTheStatusCode() {
        assertEquals(
            InstallCallbackPolicy.Outcome.Failed("signature mismatch"),
            InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_FAILURE, "signature mismatch"),
        )
        assertEquals(
            InstallCallbackPolicy.Outcome.Failed("Install failed (status=5)"),
            InstallCallbackPolicy.classify(5, null),
        )
        assertEquals(
            InstallCallbackPolicy.Outcome.Failed("Install failed (status=2)"),
            InstallCallbackPolicy.classify(2, "   "),
        )
        assertTrue(
            (InstallCallbackPolicy.classify(8, null) as InstallCallbackPolicy.Outcome.Failed)
                .message.isNotBlank(),
        )
    }
}
