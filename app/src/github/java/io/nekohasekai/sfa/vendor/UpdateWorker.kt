package io.nekohasekai.sfa.vendor

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.update.UpdateSource
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.update.UpdateTrack
import io.nekohasekai.sfa.update.checkFDroidUpdate
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class UpdateWorker(private val appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    companion object {
        private const val WORK_NAME = "AutoUpdate"
        private const val TAG = "UpdateWorker"

        fun schedule(context: Context) {
            if (!Settings.autoUpdateEnabled) {
                WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                Log.d(TAG, "Auto update disabled, cancelled scheduled work")
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<UpdateWorker>(
                24,
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest,
            )
            Log.d(TAG, "Auto update scheduled")
        }
    }

    override suspend fun doWork(): Result {
        if (!Settings.autoUpdateEnabled) {
            Log.d(TAG, "Auto update disabled, skipping")
            return Result.success()
        }

        Log.d(TAG, "Checking for updates...")

        return try {
            val updateInfo = when (UpdateSource.fromString(Settings.updateSource)) {
                UpdateSource.FDROID -> checkFDroidUpdate(appContext)
                UpdateSource.GITHUB -> {
                    val track = UpdateTrack.fromString(Settings.updateTrack)
                    GitHubUpdateChecker().use { it.checkUpdate(track, Settings.githubToken) }
                }
            }

            if (updateInfo == null) {
                Log.d(TAG, "No update available")
                return Result.success()
            }

            Log.d(TAG, "Update available: ${updateInfo.versionName}")
            UpdateState.setUpdate(updateInfo)

            if (!Settings.silentInstallEnabled) {
                Log.d(TAG, "Silent install disabled; update only offered to the UI")
                return Result.success()
            }

            // Same entry as the manual Update button: it checks authorization/availability of the
            // selected method, reuses only an identity-matching APK, verifies it, and commits with
            // an operation id. It never substitutes a different privileged backend.
            val submission = UpdateInstallFlow.downloadAndInstall(
                appContext,
                updateInfo,
                UpdateState.InstallOrigin.WORKER,
            )
            when (submission) {
                is InstallSubmission.AlreadyInProgress -> {
                    Log.d(TAG, "Auto update skipped: operation ${submission.operationId} already in progress")
                }
                is InstallSubmission.BlockedByRecovery -> {
                    // A previous unfinished system session / unknown privileged result owns the
                    // slot until the user explicitly resolves it. Do not retry or replace it.
                    Log.w(TAG, "Auto update blocked by unfinished install recovery (${submission.recovery::class.simpleName})")
                }
                is InstallSubmission.Submitted -> {
                    // PackageInstaller reports its outcome asynchronously. A commit is not an install:
                    // record and report the observable stage instead of "installed successfully".
                    val status = UpdateState.installStatus.value
                    Log.d(
                        TAG,
                        "Auto update op=${submission.operationId} method=${submission.method} submitted; status=$status",
                    )
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: InstallResultUnknownException) {
            // The call was committed and then timed out / lost its binder: result unknown. The flow
            // already persisted the recovery state for the user; never auto-retry (which could
            // double-install).
            Log.w(TAG, "Auto update result unknown: ${e.message}", e)
            Result.success()
        } catch (e: InstallPermissionRequiredException) {
            // The flow recorded AwaitingPermission; the user resumes from the UI. Do not retry in a
            // loop (which would keep re-posting the permission workflow).
            Log.w(TAG, "Auto update awaits install permission", e)
            Result.success()
        } catch (e: InstallMethodUnavailableException) {
            // The flow recorded Failed with the reason; retrying a denied/unavailable backend on a
            // schedule would only prompt again. A new day / manual attempt can retry after fixing it.
            Log.w(TAG, "Auto update method unavailable: ${e.message}", e)
            Result.success()
        } catch (e: SecurityException) {
            Log.w(TAG, "Auto update permission/security failure: ${e.message}", e)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Auto update failed", e)
            Result.retry()
        }
    }
}
