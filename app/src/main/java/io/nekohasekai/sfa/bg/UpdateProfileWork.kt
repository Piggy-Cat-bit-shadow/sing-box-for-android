package io.nekohasekai.sfa.bg

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.nekohasekai.libbox.checkConfig
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.compose.base.GlobalEventBus
import io.nekohasekai.sfa.compose.base.UiEvent
import io.nekohasekai.sfa.utils.AtomicConfigFile
import io.nekohasekai.sfa.utils.ProfileApply
import io.nekohasekai.sfa.utils.SubscriptionFetcher
import java.io.File
import java.util.Date
import java.util.concurrent.TimeUnit

class UpdateProfileWork {
    companion object {
        private const val WORK_NAME = "UpdateProfile"
        private const val TAG = "UpdateProfileWork"

        suspend fun reconfigureUpdater() {
            runCatching {
                reconfigureUpdater0()
            }.onFailure {
                Log.e(TAG, "reconfigureUpdater", it)
            }
        }

        private suspend fun reconfigureUpdater0() {
            val remoteProfiles =
                ProfileManager.list()
                    .filter { it.typed.type == TypedProfile.Type.Remote && it.typed.autoUpdate }
            if (remoteProfiles.isEmpty()) {
                WorkManager.getInstance(Application.application).cancelUniqueWork(WORK_NAME)
                return
            }

            val updateInterval = remoteProfiles.minOf { it.typed.autoUpdateInterval }.toLong()
            val nextUpdateTime =
                remoteProfiles.minOf { it.typed.lastUpdated.time + TimeUnit.MINUTES.toMillis(it.typed.autoUpdateInterval.toLong()) }
            WorkManager.getInstance(Application.application).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequest.Builder(UpdateTask::class.java, updateInterval, TimeUnit.MINUTES)
                    .setNextScheduleTimeOverride(nextUpdateTime)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
                    .build(),
            )
        }
    }

    class UpdateTask(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            var selectedProfileUpdated = false
            var selectedProfileFile: File? = null
            val remoteProfiles =
                ProfileManager.list()
                    .filter { it.typed.type == TypedProfile.Type.Remote && it.typed.autoUpdate }
            if (remoteProfiles.isEmpty()) return Result.success()
            var success = true
            val selectedProfile = Settings.selectedProfile
            for (profile in remoteProfiles) {
                val lastSeconds =
                    (System.currentTimeMillis() - profile.typed.lastUpdated.time) / 1000L
                if (lastSeconds < profile.typed.autoUpdateInterval * 60) {
                    continue
                }
                try {
                    val fetched =
                        SubscriptionFetcher.fetch(
                            profile.typed.remoteURL,
                            allowDirectFallback = Settings.subscriptionDirectFallback,
                        )
                    fetched.notice?.let {
                        Log.w(TAG, "update profile ${profile.name}: $it (route=${fetched.routeLabel})")
                        GlobalEventBus.tryEmit(UiEvent.Notice(it))
                    }
                    val content = fetched.content
                    checkConfig(content)
                    val file = File(profile.typed.path)
                    if (profile.id == selectedProfile) {
                        selectedProfileFile = file
                    }
                    if (file.readText() != content) {
                        AtomicConfigFile.write(File(profile.typed.path), content)
                        if (profile.id == selectedProfile) {
                            selectedProfileUpdated = true
                        }
                    }
                    profile.typed.lastUpdated = Date()
                    ProfileManager.update(profile)
                } catch (e: Exception) {
                    Log.e(TAG, "update profile ${profile.name}", e)
                    success = false
                }
            }
            // One batch, one outcome - the scheduled job has the same obligation as the button on
            // the dashboard. A document that did not change can still be serving a different node
            // list, so the providers are refreshed either way; a document that DID change is applied
            // with its revision identity first, exactly once, and the refresh follows only after the
            // core confirms it is serving that revision.
            //
            // The worker keeps its own failure contract: a download or validation failure is what
            // makes it retry. An apply that could not be confirmed is logged, not retried - the next
            // run is the retry, and a worker that retried on an unreachable command socket would
            // hammer it.
            // No `startedByUser` gate: that flag records an INTENT, not whether the core is running,
            // and a stale value would silently skip the refresh. ProfileApply already answers a
            // stopped core with SavedOnly(SERVICE_STOPPED) and a stopped-provider refresh with
            // Skipped("not running"), so the no-service case is reported rather than guessed at.
            run {
                selectedProfileFile?.let { file ->
                    val expected =
                        runCatching { ProfileApply.revisionOf(file.readText()) }
                            .getOrNull()
                            .orEmpty()
                    runCatching {
                        val report = ProfileApply.apply(selectedProfileUpdated, expected)
                        if (report.isError) {
                            Log.w(TAG, "apply selected profile after scheduled update: ${report.config} / ${report.providers}")
                        }
                    }.onFailure {
                        Log.e(TAG, "apply selected profile after scheduled update", it)
                    }
                }
            }
            return if (success) {
                Result.success()
            } else {
                Result.retry()
            }
        }
    }
}
