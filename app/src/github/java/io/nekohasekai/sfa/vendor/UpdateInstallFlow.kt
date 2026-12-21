package io.nekohasekai.sfa.vendor

import android.content.Context
import android.util.Log
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.update.ApkArchiveVerifier
import io.nekohasekai.sfa.update.ApkVerificationException
import io.nekohasekai.sfa.update.UpdateApkCache
import io.nekohasekai.sfa.update.UpdateInfo
import io.nekohasekai.sfa.update.UpdateState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** The selected method is not currently usable (authorization, service, or flavor support). */
class InstallMethodUnavailableException(message: String) : IllegalStateException(message)

sealed interface InstallSubmission {
    data class Submitted(
        val operationId: Long,
        val method: InstallMethod,
        val apkFile: File,
    ) : InstallSubmission

    data class AlreadyInProgress(val operationId: Long) : InstallSubmission
}

/**
 * One update install path for the manual entry points and the background worker.
 *
 * Stages: Downloading -> Verifying -> Committing -> (async) PendingUserAction / Success / Failed /
 * Cancelled. Authorization and real availability of the selected backend are checked before any
 * download. The operation id is checked at every asynchronous boundary so a late download callback
 * or PackageInstaller broadcast from an older attempt cannot overwrite the current state.
 */
object UpdateInstallFlow {
    private const val TAG = "UpdateInstallFlow"

    suspend fun downloadAndInstall(context: Context, info: UpdateInfo): InstallSubmission =
        withContext(Dispatchers.IO) {
            val currentId = UpdateState.activeOperationId.value
            val currentStatus = UpdateState.installStatus.value
            if (currentId != 0L &&
                UpdateState.isCurrentOperation(currentId) &&
                UpdateState.activeOperationAsset.value == UpdateApkCache.cacheKey(info) &&
                UpdateState.isOperationBlockingRetry(currentStatus)
            ) {
                Log.d(TAG, "Install operation $currentId is already in progress for ${info.versionName}")
                return@withContext InstallSubmission.AlreadyInProgress(currentId)
            }

            val operationId = UpdateState.beginInstallOperation(info)
            try {
                val method = ApkInstaller.getConfiguredMethod()
                val silentEnabled = Settings.silentInstallEnabled
                Log.i(
                    TAG,
                    "op=$operationId start version=${info.versionName} (${info.versionCode}) method=$method silent=$silentEnabled",
                )
                if (info.versionCode <= BuildConfig.VERSION_CODE) {
                    throw IOException(
                        "Offered update ${info.versionCode} is not newer than installed ${BuildConfig.VERSION_CODE}",
                    )
                }

                // 1. Authorization and real availability of exactly the selected backend.
                // A missing unknown-sources grant has its own recoverable state: the dialog offers
                // the system settings entry and resumes after the grant is re-verified.
                if (method == InstallMethod.PACKAGE_INSTALLER &&
                    !SystemPackageInstaller.canRequestPackageInstalls(context)
                ) {
                    throw InstallPermissionRequiredException("Install permission not granted")
                }
                ApkInstaller.unavailableReason(context, method)?.let { reason ->
                    Log.w(TAG, "op=$operationId method $method unavailable: $reason")
                    throw InstallMethodUnavailableException(reason)
                }

                // 2. Verified cache or fresh download + archive verification.
                val apkFile = obtainApk(context, info, operationId)
                if (!UpdateState.isCurrentOperation(operationId)) {
                    throw CancellationException("Install operation $operationId was cancelled or replaced")
                }

                // 3. Commit only after the archive itself has been verified.
                UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Committing)
                Log.i(TAG, "op=$operationId committing with $method")
                ApkInstaller.install(
                    context = context,
                    apkFile = apkFile,
                    method = method,
                    operationId = operationId,
                    silentInstallEnabled = silentEnabled,
                )

                when (method) {
                    InstallMethod.ROOT, InstallMethod.SHIZUKU -> {
                        // Both backends return only after their server observed the session result.
                        UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Success)
                    }
                    InstallMethod.PACKAGE_INSTALLER -> {
                        // Do not turn commit success into "installed": the platform reports the real
                        // result asynchronously to InstallResultReceiver (and installing this app's
                        // own package may replace the process before a callback is delivered).
                        Log.d(TAG, "op=$operationId PackageInstaller session committed; awaiting system callback")
                    }
                }
                InstallSubmission.Submitted(operationId, method, apkFile)
            } catch (e: CancellationException) {
                UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Cancelled)
                throw e
            } catch (e: Exception) {
                val status = when (e) {
                    is InstallPermissionRequiredException -> UpdateState.InstallStatus.AwaitingPermission
                    else -> UpdateState.InstallStatus.Failed(
                        e.message?.takeIf { it.isNotBlank() } ?: e.toString(),
                    )
                }
                UpdateState.updateInstallStatus(operationId, status)
                Log.e(TAG, "op=$operationId failed: ${e.message}", e)
                throw e
            } finally {
                // An older operation must never clear the progress of a newer one.
                UpdateState.clearDownloadProgressIfCurrent(operationId)
            }
        }

    private suspend fun obtainApk(context: Context, info: UpdateInfo, operationId: Long): File {
        fun ensureCurrent() {
            if (!UpdateState.isCurrentOperation(operationId)) {
                throw CancellationException("Install operation $operationId was cancelled or replaced")
            }
        }
        ensureCurrent()
        val expectedAbi = UpdateApkCache.assetAbi(info.downloadUrl)
        val cached = UpdateState.cachedApkFile.value
        if (cached != null) {
            UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Verifying)
            val usable = UpdateApkCache.validateCachedApk(
                cached,
                info,
                BuildConfig.APPLICATION_ID,
                expectedAbi,
            ) != null && runCatching {
                ApkArchiveVerifier.verifyUpdateApk(context, cached, info)
            }.onFailure { Log.w(TAG, "op=$operationId cached APK archive rejected", it) }.isSuccess
            if (usable) {
                Log.i(TAG, "op=$operationId reusing verified cache ${cached.absolutePath}")
                return cached
            }
            Log.w(TAG, "op=$operationId cached APK is invalid for ${info.versionName}; re-downloading")
            UpdateState.invalidateCachedApk()
        }

        ensureCurrent()
        UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Downloading)
        UpdateState.isDownloading.value = true
        val downloaded = ApkDownloader().use { it.download(info, operationId) }
        ensureCurrent()
        UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Verifying)
        try {
            if (UpdateApkCache.validateCachedApk(downloaded, info, BuildConfig.APPLICATION_ID, expectedAbi) == null) {
                throw ApkVerificationException("Downloaded APK identity does not match ${info.versionName}")
            }
            ApkArchiveVerifier.verifyUpdateApk(context, downloaded, info)
        } catch (e: Exception) {
            UpdateState.invalidateCachedApk()
            downloaded.delete()
            UpdateApkCache.metaFileFor(downloaded).delete()
            throw e
        }
        UpdateState.saveApkPath(downloaded)
        Log.i(TAG, "op=$operationId downloaded and verified ${downloaded.length()} bytes")
        return downloaded
    }
}
