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
        val operationId: String,
        val method: InstallMethod,
        val apkFile: File,
    ) : InstallSubmission

    data class AlreadyInProgress(val operationId: String) : InstallSubmission

    data class BlockedByRecovery(val recovery: io.nekohasekai.sfa.update.InstallRecovery) : InstallSubmission
}

/**
 * One update install path for the manual entry points and the background worker.
 *
 * Claim: [UpdateState.claimInstallOperation] does the eligibility check and the id assignment in one
 * synchronized step. Manual Update and Worker racing each other therefore yield exactly one
 * `Claimed`; the other gets AlreadyInProgress/BlockedByRecovery. A committed system session stays
 * owned until its receiver reports a terminal result or the user explicitly cancels/abandons it.
 *
 * Stages: Downloading -> Verifying -> Committing -> (async) PendingUserAction / Success / Failed /
 * Cancelled; Root/Shizuku switch to Installing; PackageInstaller switches to Submitted at commit.
 */
object UpdateInstallFlow {
    private const val TAG = "UpdateInstallFlow"

    suspend fun downloadAndInstall(
        context: Context,
        info: UpdateInfo,
        origin: UpdateState.InstallOrigin = UpdateState.InstallOrigin.MANUAL,
    ): InstallSubmission = withContext(Dispatchers.IO) {
        val claim = UpdateState.claimInstallOperation(info, origin)
        val operationId = when (claim) {
            is UpdateState.InstallClaim.AlreadyInProgress -> {
                Log.d(TAG, "Install operation ${claim.operationId} already in progress for ${info.versionName} (${claim.status})")
                return@withContext InstallSubmission.AlreadyInProgress(claim.operationId)
            }
            is UpdateState.InstallClaim.BlockedByRecovery -> {
                Log.w(TAG, "Install claim blocked by previous unfinished install: ${claim.recovery::class.simpleName}")
                return@withContext InstallSubmission.BlockedByRecovery(claim.recovery)
            }
            is UpdateState.InstallClaim.Claimed -> claim.operationId
        }

        try {
            // Safe time: a fresh operation now owns the slot; prune only old artifacts/parts that
            // are not the current op, the journal op or the validated cached-path APK.
            runCatching { UpdateState.pruneOldArtifacts() }
                .onFailure { Log.w(TAG, "op=$operationId artifact pruning failed", it) }
            val method = ApkInstaller.getConfiguredMethod()
            val silentEnabled = Settings.silentInstallEnabled
            Log.i(
                TAG,
                "op=$operationId ($origin) start version=${info.versionName} (${info.versionCode}) method=$method silent=$silentEnabled",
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
        } catch (e: InstallResultUnknownException) {
            // The blocking privileged call was started and its outcome is unknown. Never retry
            // automatically; persist UNKNOWN_RESULT and let the user acknowledge recovery.
            UpdateState.markResultUnknown(operationId, e.message ?: "privileged install result unknown")
            Log.w(TAG, "op=$operationId result unknown: ${e.message}", e)
            throw e
        } catch (e: CancellationException) {
            val currentStatus = UpdateState.installStatus.value
            if (UpdateState.isCurrentOperation(operationId) && currentStatus == UpdateState.InstallStatus.Installing) {
                // The privileged commit already started; a client cancellation must not be shown
                // as a definite cancellation. Surface unknown result.
                UpdateState.markResultUnknown(operationId, "cancelled while privileged install call was running")
            } else {
                UpdateState.updateInstallStatus(operationId, UpdateState.InstallStatus.Cancelled)
            }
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

    private suspend fun obtainApk(context: Context, info: UpdateInfo, operationId: String): File {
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
            // Ownership-scoped invalidation: a stale old operation cannot clear a newer pointer;
            // a pointer owned by an earlier operation is left until this current operation
            // publishes its own validated artifact below.
            UpdateState.invalidateCachedApkIfCurrent(operationId)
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
            // Only a still-current owner may clear the cache pointer (never a newer op's pointer).
            UpdateState.invalidateCachedApkIfCurrent(operationId)
            downloaded.delete()
            UpdateApkCache.metaFileFor(downloaded).delete()
            throw e
        }
        // Publishing the cache pointer is part of the same operation ownership: if this op was
        // cancelled or replaced while verification ran, it must not overwrite the new pointer.
        if (!UpdateState.publishApkPathIfCurrent(operationId, downloaded)) {
            throw CancellationException("Install operation $operationId was cancelled before publishing cache pointer")
        }
        Log.i(TAG, "op=$operationId downloaded and verified ${downloaded.length()} bytes")
        return downloaded
    }
}
