package io.nekohasekai.sfa.vendor

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import io.nekohasekai.sfa.update.InstallCallbackPolicy
import io.nekohasekai.sfa.update.UpdateState

class InstallResultReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_INSTALL_COMPLETE = "io.nekohasekai.sfa.INSTALL_COMPLETE"
        const val EXTRA_OPERATION_ID = "io.nekohasekai.sfa.extra.INSTALL_OPERATION_ID"
        const val EXTRA_SESSION_ID = "io.nekohasekai.sfa.extra.INSTALL_SESSION_ID"
        private const val TAG = "InstallResultReceiver"

        /**
         * Foreground is determined from the process importance, not from catching an exception of
         * startActivity: Android 10+ simply drops background activity starts without throwing.
         */
        internal fun isAppInForeground(): Boolean = try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Throwable) {
            false
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_COMPLETE) return

        // Never default a missing EXTRA_STATUS to STATUS_FAILURE: an unreadable receipt is Unknown.
        val status: Int? = if (intent.hasExtra(PackageInstaller.EXTRA_STATUS)) {
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        } else {
            null
        }
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        // Operation ids are process-unique strings (UUID epoch + local counter). A broadcast from
        // a previous process, or with the legacy numeric extra, cannot collide with a new id.
        val operationId = intent.getStringExtra(EXTRA_OPERATION_ID).orEmpty()
        val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, -1)
        Log.d(TAG, "Install result: status=$status, message=$message, operationId=$operationId, sessionId=$sessionId")

        // A result for a cancelled/dismissed/superseded operation must not overwrite the current one.
        if (operationId.isEmpty() || !UpdateState.isCurrentOperation(operationId)) {
            Log.w(TAG, "Ignoring stale install result for operation $operationId")
            return
        }

        when (val outcome = InstallCallbackPolicy.classify(status, message)) {
            InstallCallbackPolicy.Outcome.PendingUserAction -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent == null || sessionId < 0) {
                    Log.e(TAG, "Missing package installer confirmation intent or session id (session=$sessionId)")
                    UpdateState.applySystemCallbackOutcome(
                        operationId,
                        UpdateState.InstallStatus.Failed("Missing package installer confirmation intent or session"),
                    )
                    return
                }
                UpdateState.setPendingUserAction(operationId, sessionId, confirmIntent)
                if (isAppInForeground()) {
                    val launch = Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(launch)
                        Log.d(TAG, "Started system install confirmation (foreground)")
                    } catch (e: Throwable) {
                        // Keep PendingUserAction: the shared update dialog has a "Continue" button.
                        Log.w(TAG, "Foreground confirmation start failed; pending state retained", e)
                    }
                } else {
                    Log.d(TAG, "App is in background; keeping pending user action for recovery")
                }
            }
            InstallCallbackPolicy.Outcome.Success -> {
                UpdateState.applySystemCallbackOutcome(operationId, UpdateState.InstallStatus.Success)
            }
            InstallCallbackPolicy.Outcome.Cancelled -> {
                // System STATUS_FAILURE_ABORTED is authoritative even from Submitted: this is not a
                // client-side cancel and must not be refused by the canCancel policy.
                Log.d(TAG, "Installation cancelled by system callback")
                UpdateState.applySystemCallbackOutcome(operationId, UpdateState.InstallStatus.Cancelled)
            }
            is InstallCallbackPolicy.Outcome.Failed -> {
                Log.e(TAG, "Installation failed: ${outcome.message}")
                UpdateState.applySystemCallbackOutcome(operationId, UpdateState.InstallStatus.Failed(outcome.message))
            }
            is InstallCallbackPolicy.Outcome.Unknown -> {
                Log.e(TAG, "Unknown install result: ${outcome.reason}")
                // A committed session whose receipt cannot be parsed may have succeeded or failed:
                // keep the journal and require explicit acknowledgement (no automatic retry).
                UpdateState.markResultUnknown(operationId, outcome.reason)
            }
        }
    }
}
