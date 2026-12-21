package io.nekohasekai.sfa.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-06 F-4: Cancel may only be offered while the commit has not started. Once Root/Shizuku
 * (`Installing`) or PackageInstaller (`Submitted`) crossed the point of no return, the UI shows no
 * Cancel button and `UpdateState.cancelActiveInstall()` refuses.
 */
class UpdateInstallCancelPolicyTest {
    private val cancellable = listOf(
        UpdateState.InstallStatus.Downloading,
        UpdateState.InstallStatus.Verifying,
        UpdateState.InstallStatus.Committing,
        UpdateState.InstallStatus.AwaitingPermission,
        UpdateState.InstallStatus.PendingUserAction,
    )

    private val notCancellable = listOf(
        UpdateState.InstallStatus.Idle,
        UpdateState.InstallStatus.Installing,
        UpdateState.InstallStatus.Submitted,
        UpdateState.InstallStatus.Success,
        UpdateState.InstallStatus.Failed("boom"),
        UpdateState.InstallStatus.Cancelled,
        UpdateState.InstallStatus.Recovering(
            io.nekohasekai.sfa.update.InstallRecovery.UnknownResult("op", 755, "0.1.67"),
        ),
    )

    @Test
    fun everyPreCommitStateIsCancellable() {
        for (status in cancellable) {
            assertTrue("expected cancellable: $status", status.canCancel)
        }
    }

    @Test
    fun installingSubmittedAndTerminalStatesRefuseCancel() {
        for (status in notCancellable) {
            assertFalse("expected non-cancellable: $status", status.canCancel)
        }
    }
}
