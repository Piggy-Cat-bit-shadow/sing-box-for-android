package io.nekohasekai.sfa.update

/**
 * Pure classification of a PackageInstaller result callback.
 *
 * The numeric values mirror `android.content.pm.PackageInstaller` (compile-time constants on
 * Android). Keeping the mapping free of Android types lets the JVM tests cover success, pending
 * user action, user abort and concrete failure messages without a device.
 */
object InstallCallbackPolicy {
    const val STATUS_SUCCESS = 0
    const val STATUS_FAILURE = 1
    const val STATUS_FAILURE_ABORTED = 3
    const val STATUS_PENDING_USER_ACTION = -1

    sealed interface Outcome {
        data object PendingUserAction : Outcome

        data object Success : Outcome

        data object Cancelled : Outcome

        data class Failed(val message: String) : Outcome

        /** The receipt had no EXTRA_STATUS (or an otherwise unusable status): never a failure. */
        data class Unknown(val reason: String) : Outcome
    }

    fun classify(status: Int?, message: String?): Outcome = when (status) {
        null -> Outcome.Unknown("Install result callback had no EXTRA_STATUS")
        STATUS_PENDING_USER_ACTION -> Outcome.PendingUserAction
        STATUS_SUCCESS -> Outcome.Success
        STATUS_FAILURE_ABORTED -> Outcome.Cancelled
        else -> Outcome.Failed(
            message?.takeIf { it.isNotBlank() } ?: "Install failed (status=$status)",
        )
    }
}
