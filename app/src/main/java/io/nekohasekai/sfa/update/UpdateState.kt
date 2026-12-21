package io.nekohasekai.sfa.update

import android.content.Intent
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.database.Settings
import java.io.File

object UpdateState {
    private const val TAG = "UpdateState"

    val hasUpdate = mutableStateOf(false)
    val updateInfo = mutableStateOf<UpdateInfo?>(null)
    val isChecking = mutableStateOf(false)

    val isDownloading = mutableStateOf(false)
    val downloadProgress = mutableStateOf<Float?>(null)
    val downloadError = mutableStateOf<String?>(null)

    val cachedApkFile = mutableStateOf<File?>(null)

    sealed class InstallStatus {
        /** True only while no commit has been started; afterwards Cancel must not be offered. */
        abstract val canCancel: Boolean

        data object Idle : InstallStatus() {
            override val canCancel = false
        }

        data object Downloading : InstallStatus() {
            override val canCancel = true
        }

        data object Verifying : InstallStatus() {
            override val canCancel = true
        }

        /** Preparing the installer (stop service / copy APK); Cancel aborts before the commit. */
        data object Committing : InstallStatus() {
            override val canCancel = true
        }

        data object AwaitingPermission : InstallStatus() {
            override val canCancel = true
        }

        data object PendingUserAction : InstallStatus() {
            override val canCancel = true
        }

        /** Root/Shizuku commit started: the selected backend is being called, not cancellable. */
        data object Installing : InstallStatus() {
            override val canCancel = false
        }

        /** PackageInstaller session committed: waiting for the async system result, not cancellable. */
        data object Submitted : InstallStatus() {
            override val canCancel = false
        }

        data object Success : InstallStatus() {
            override val canCancel = false
        }

        data class Failed(val error: String) : InstallStatus() {
            override val canCancel = false
        }

        data object Cancelled : InstallStatus() {
            override val canCancel = false
        }
    }

    /** The system confirmation Intent is valid only for the operation id it was issued for. */
    data class PendingConfirmation(val operationId: Long, val confirmIntent: Intent)

    val installStatus = mutableStateOf<InstallStatus>(InstallStatus.Idle)
    val pendingUserAction = mutableStateOf<PendingConfirmation?>(null)
    val activeOperationId = mutableStateOf(0L)
    val activeOperationAsset = mutableStateOf<String?>(null)
    private val operationGate = InstallOperationGate()

    /** Starts a new attempt and makes every callback carrying an older id stale. */
    @Synchronized
    fun beginInstallOperation(info: UpdateInfo): Long {
        val id = operationGate.begin()
        activeOperationId.value = id
        activeOperationAsset.value = UpdateApkCache.cacheKey(info)
        pendingUserAction.value = null
        downloadProgress.value = null
        downloadError.value = null
        isDownloading.value = true
        installStatus.value = InstallStatus.Downloading
        Log.d(TAG, "install operation $id started for ${info.versionName} (${info.versionCode})")
        return id
    }

    fun isCurrentOperation(operationId: Long): Boolean =
        operationGate.isCurrent(operationId) && activeOperationId.value == operationId

    /**
     * An id that is still waiting for a running download / commit / user confirmation blocks a
     * second submit of the same asset. AwaitingPermission is deliberately not blocking: returning
     * from the settings screen starts a fresh operation after re-verifying the grant.
     */
    fun isOperationBlockingRetry(status: InstallStatus): Boolean = when (status) {
        InstallStatus.Downloading,
        InstallStatus.Verifying,
        InstallStatus.Committing,
        InstallStatus.Installing,
        InstallStatus.Submitted,
        InstallStatus.PendingUserAction,
        -> true
        else -> false
    }

    @Synchronized
    fun updateInstallStatus(operationId: Long, status: InstallStatus): Boolean {
        if (!isCurrentOperation(operationId)) {
            Log.w(TAG, "Ignoring stale install status $status for operation $operationId")
            return false
        }
        installStatus.value = status
        if (status != InstallStatus.PendingUserAction) pendingUserAction.value = null
        if (status != InstallStatus.Downloading) {
            isDownloading.value = false
            downloadProgress.value = null
        }
        Log.d(TAG, "install operation $operationId -> $status")
        return true
    }

    @Synchronized
    fun setPendingUserAction(operationId: Long, confirmIntent: Intent?): Boolean {
        if (!isCurrentOperation(operationId)) return false
        pendingUserAction.value = confirmIntent?.let { PendingConfirmation(operationId, it) }
        installStatus.value = InstallStatus.PendingUserAction
        Log.d(TAG, "install operation $operationId awaits user confirmation")
        return true
    }

    @Synchronized
    fun failActiveOperation(message: String): Boolean {
        val id = activeOperationId.value
        if (id == 0L) return false
        return updateInstallStatus(id, InstallStatus.Failed(message))
    }

    /**
     * Root/Shizuku point of no return: called after every cancellable preparation step and right
     * before the blocking privileged backend call. Refuses (false) when the attempt was cancelled
     * or replaced; otherwise makes the state non-cancellable.
     */
    @Synchronized
    fun markCommitStarted(operationId: Long): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (installStatus.value != InstallStatus.Committing) return false
        installStatus.value = InstallStatus.Installing
        isDownloading.value = false
        downloadProgress.value = null
        Log.d(TAG, "install operation $operationId -> Installing (commit started, irreversible)")
        return true
    }

    /**
     * PackageInstaller commit decision, atomic with [cancelActiveInstall]: either Cancel wins and
     * the block is not run (false -> abandon the session), or the state becomes Submitted before
     * session.commit() and Cancel becomes impossible (canCancel == false).
     */
    @Synchronized
    fun commitIfCurrent(operationId: Long, commit: () -> Unit): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (installStatus.value != InstallStatus.Committing) return false
        installStatus.value = InstallStatus.Submitted
        isDownloading.value = false
        downloadProgress.value = null
        Log.d(TAG, "install operation $operationId -> Submitted (system session commit starts)")
        commit()
        return true
    }

    @Synchronized
    fun cancelActiveInstall(): Boolean {
        val id = activeOperationId.value
        if (id == 0L) return false
        val status = installStatus.value
        if (!status.canCancel) {
            Log.d(TAG, "install operation $id cannot be cancelled in state $status")
            return false
        }
        operationGate.invalidate()
        activeOperationId.value = 0L
        activeOperationAsset.value = null
        pendingUserAction.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Cancelled
        Log.d(TAG, "install operation $id cancelled by user")
        return true
    }

    /** Leaves a terminal state (success / failure / cancel) and makes late callbacks stale. */
    @Synchronized
    fun resetInstallStatus() {
        if (installStatus.value is InstallStatus.Idle) return
        operationGate.invalidate()
        activeOperationId.value = 0L
        activeOperationAsset.value = null
        pendingUserAction.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Idle
    }

    /** Only the operation that still owns the state may clear shared download progress. */
    @Synchronized
    fun clearDownloadProgressIfCurrent(operationId: Long) {
        if (!isCurrentOperation(operationId)) return
        isDownloading.value = false
        downloadProgress.value = null
    }

    @Synchronized
    fun setUpdate(info: UpdateInfo?) {
        updateInfo.value = info
        hasUpdate.value = info != null
        saveToCache(info)
        val cached = cachedApkFile.value
        if (cached != null) {
            val stillMatches = info != null &&
                UpdateApkCache.matchesMetadata(
                    cached,
                    info,
                    BuildConfig.APPLICATION_ID,
                    UpdateApkCache.assetAbi(info.downloadUrl),
                )
            if (!stillMatches) {
                Log.d(TAG, "Cached APK does not belong to the offered update; dropping cache pointer")
                invalidateCachedApk()
            }
        }
    }

    @Synchronized
    fun clear() {
        operationGate.invalidate()
        activeOperationId.value = 0L
        activeOperationAsset.value = null
        pendingUserAction.value = null
        hasUpdate.value = false
        updateInfo.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Idle
        cachedApkFile.value = null
        clearCache()
    }

    @Synchronized
    fun resetDownload() {
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
    }

    fun loadFromCache() {
        val json = Settings.cachedUpdateInfo
        if (json.isBlank()) return

        val info = UpdateInfo.fromJson(json) ?: return
        if (info.versionCode <= BuildConfig.VERSION_CODE) {
            clearCache()
            return
        }

        updateInfo.value = info
        hasUpdate.value = true

        cachedApkFile.value = null
        val apkPath = Settings.cachedApkPath
        if (apkPath.isNotBlank()) {
            val apkFile = File(apkPath)
            val expectedAbi = UpdateApkCache.assetAbi(info.downloadUrl)
            // Fast identity/length check only: no 41 MB SHA-256 on the main thread. The full digest
            // and archive checks are performed on Dispatchers.IO in UpdateInstallFlow.obtainApk()
            // before any reuse or commit.
            if (UpdateApkCache.matchesMetadata(apkFile, info, BuildConfig.APPLICATION_ID, expectedAbi)) {
                cachedApkFile.value = apkFile
                Log.d(TAG, "Cached APK metadata matches ${info.versionName} (digest verified before use)")
            } else {
                Log.w(TAG, "Ignoring cached APK that does not belong to ${info.versionName} (${info.versionCode})")
                Settings.cachedApkPath = ""
            }
        }
    }

    private fun saveToCache(info: UpdateInfo?) {
        Settings.cachedUpdateInfo = info?.toJson() ?: ""
    }

    fun saveApkPath(file: File) {
        Settings.cachedApkPath = file.absolutePath
        cachedApkFile.value = file
    }

    /** Drops only our pointer to the unusable APK; never touches unrelated cache files. */
    fun invalidateCachedApk() {
        cachedApkFile.value = null
        Settings.cachedApkPath = ""
    }

    private fun clearCache() {
        Settings.cachedUpdateInfo = ""
        Settings.cachedApkPath = ""
        Settings.lastShownUpdateVersion = 0
        cachedApkFile.value = null
    }
}
