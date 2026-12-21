package io.nekohasekai.sfa.update

import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.database.Settings
import java.io.File

object UpdateState {
    private const val TAG = "UpdateState"

    /** Test hook: lets plain JVM tests silence android.util.Log (whose stub throws). */
    @Volatile
    internal var logSink: ((String) -> Unit)? = null

    private fun log(message: String) {
        logSink?.invoke(message) ?: runCatching { Log.d(TAG, message) }
    }

    private fun warn(message: String) {
        logSink?.invoke("W/$message") ?: runCatching { Log.w(TAG, message) }
    }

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

        /** A dead process left an unfinished system session / privileged result; user decides. */
        data class Recovering(val recovery: InstallRecovery) : InstallStatus() {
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

    /** The system confirmation Intent is valid only for the operation/session it was issued for. */
    data class PendingConfirmation(
        val operationId: String,
        val sessionId: Int,
        val confirmIntent: Intent?,
    )

    enum class InstallOrigin { MANUAL, WORKER }

    /** Result of the atomic admission decision. */
    sealed interface InstallClaim {
        data class Claimed(val operationId: String, val info: UpdateInfo) : InstallClaim
        data class AlreadyInProgress(val operationId: String, val status: InstallStatus) : InstallClaim
        data class BlockedByRecovery(val recovery: InstallRecovery) : InstallClaim
    }

    val installStatus = mutableStateOf<InstallStatus>(InstallStatus.Idle)
    val pendingUserAction = mutableStateOf<PendingConfirmation?>(null)
    val activeOperationId = mutableStateOf("")
    val activeOperationAsset = mutableStateOf<String?>(null)
    private var activeInfo: UpdateInfo? = null
    private var identityFactory = OperationIdentityFactory()

    @Volatile
    private var journalStore: InstallJournal? = null

    /** Injectable system-session abandoner (JVM tests replace it). */
    @Volatile
    internal var sessionAbandoner: (Int) -> Boolean = { sessionId -> abandonSystemSession(sessionId) }

    /** Owner of the current validated cached-path pointer (null for legacy/unscoped pointers). */
    private var cachedApkOwnerOperationId: String? = null

    /** Injectable Settings.cachedApkPath writer (JVM tests replace it). */
    @Volatile
    internal var persistCachedApkPath: (String) -> Unit = { path -> Settings.cachedApkPath = path }

    private fun journal(): InstallJournal =
        journalStore ?: InstallJournal(File(Application.application.filesDir, InstallJournal.FILE_NAME))
            .also { journalStore = it }

    /** Test-only reset of in-memory ownership + an isolated journal file. */
    internal fun resetForTests(journalFile: File? = null) {
        synchronized(this) {
            journalStore = journalFile?.let { InstallJournal(it) }
            identityFactory = OperationIdentityFactory()
            activeOperationId.value = ""
            activeOperationAsset.value = null
            activeInfo = null
            pendingUserAction.value = null
            installStatus.value = InstallStatus.Idle
            isDownloading.value = false
            downloadProgress.value = null
            downloadError.value = null
            sessionAbandoner = { true }
            cachedApkFile.value = null
            cachedApkOwnerOperationId = null
            persistCachedApkPath = {}
        }
    }

    /**
     * Atomically checks eligibility and claims the one install slot. Manual Update and the Worker
     * both go through this single synchronized method:
     *  - a live download/verify/commit/Installing/Submitted/PendingUserAction blocks a second claim;
     *  - an unfinished persisted session from a dead process blocks until the user explicitly
     *    abandons it (system session) or acknowledges the unknown privileged result;
     *  - only then is a new process-unique id issued and all old ids become stale.
     */
    @Synchronized
    fun claimInstallOperation(info: UpdateInfo, origin: InstallOrigin): InstallClaim {
        val currentId = activeOperationId.value
        if (currentId.isNotEmpty() && isCurrentOperation(currentId)) {
            val status = installStatus.value
            if (isOperationBlockingRetry(status)) {
                log("claim($origin) rejected: $currentId already in progress ($status)")
                return InstallClaim.AlreadyInProgress(currentId, status)
            }
        }
        recoverFromJournalLocked()?.let { recovery ->
            log("claim($origin) blocked by previous install recovery: ${recovery::class.simpleName}")
            return InstallClaim.BlockedByRecovery(recovery)
        }

        val id = identityFactory.next()
        activeOperationId.value = id
        activeInfo = info
        activeOperationAsset.value = UpdateApkCache.cacheKey(info)
        pendingUserAction.value = null
        downloadProgress.value = null
        downloadError.value = null
        isDownloading.value = true
        installStatus.value = InstallStatus.Downloading
        log("install operation $id claimed by $origin for ${info.versionName} (${info.versionCode})")
        return InstallClaim.Claimed(id, info)
    }

    fun isCurrentOperation(operationId: String): Boolean =
        operationId.isNotEmpty() && activeOperationId.value == operationId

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
        is InstallStatus.Recovering,
        -> true
        else -> false
    }

    private fun isTerminal(status: InstallStatus): Boolean =
        status is InstallStatus.Success || status is InstallStatus.Failed || status is InstallStatus.Cancelled

    private fun clearJournalIfOwned(operationId: String) {
        val record = journal().read() ?: return
        if (record.operationId == operationId) journal().clear()
    }

    @Synchronized
    fun updateInstallStatus(operationId: String, status: InstallStatus): Boolean =
        updateInstallStatusLocked(operationId, status, systemCallback = false)

    /**
     * Applies a terminal outcome reported by the platform's PackageInstaller callback. Unlike a
     * client-side Cancel (which must stay refused from Submitted/Installing), the system's own
     * STATUS_FAILURE_ABORTED -> Cancelled is authoritative and must be accepted even from
     * Submitted/PendingUserAction: the platform has already terminated the session. It clears the
     * journal/pending exactly like any other terminal transition; old operation ids stay stale.
     */
    @Synchronized
    fun applySystemCallbackOutcome(operationId: String, status: InstallStatus): Boolean {
        if (status != InstallStatus.Success &&
            status != InstallStatus.Cancelled &&
            status !is InstallStatus.Failed
        ) {
            warn("Ignoring non-terminal system callback status $status for $operationId")
            return false
        }
        return updateInstallStatusLocked(operationId, status, systemCallback = true)
    }

    @Synchronized
    private fun updateInstallStatusLocked(
        operationId: String,
        status: InstallStatus,
        systemCallback: Boolean,
    ): Boolean {
        if (!isCurrentOperation(operationId)) {
            warn("Ignoring stale install status $status for operation $operationId")
            return false
        }
        val previous = installStatus.value
        if (isTerminal(previous)) {
            // Terminal is sticky: a duplicate or late callback (success/failure/aborted/pending)
            // must never rewrite the confirmed outcome or re-run journal/pending cleanup.
            warn("Ignoring $status for $operationId: terminal $previous is already settled")
            return false
        }
        if (status == InstallStatus.Cancelled && !previous.canCancel && !systemCallback) {
            // Installing/Submitted mean a commit may already be running; a *client* Cancel must
            // stay refused. Only an authoritative system callback (or markResultUnknown) applies.
            warn("Refusing to turn irreversible $previous into Cancelled for $operationId")
            return false
        }
        installStatus.value = status
        if (status != InstallStatus.PendingUserAction) pendingUserAction.value = null
        if (status != InstallStatus.Downloading) {
            isDownloading.value = false
            downloadProgress.value = null
        }
        if (isTerminal(status)) {
            clearJournalIfOwned(operationId)
            activeInfo = null
        }
        log("install operation $operationId -> $status${if (systemCallback) " (system callback)" else ""}")
        return true
    }

    @Synchronized
    fun setPendingUserAction(operationId: String, sessionId: Int, confirmIntent: Intent?): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (installStatus.value != InstallStatus.Submitted && installStatus.value != InstallStatus.Committing) {
            warn("Ignoring pending user action in state ${installStatus.value} for $operationId")
            return false
        }
        val existing = journal().read()
        val record = if (existing != null && existing.operationId == operationId) {
            existing.copy(phase = InstallJournalPhase.PENDING_USER_ACTION, sessionId = sessionId)
        } else {
            val info = activeInfo ?: run {
                warn("Cannot persist pending user action for $operationId: no active info")
                return false
            }
            InstallJournalRecord(
                operationId = operationId,
                versionCode = info.versionCode,
                versionName = info.versionName,
                assetKey = UpdateApkCache.cacheKey(info),
                phase = InstallJournalPhase.PENDING_USER_ACTION,
                sessionId = sessionId,
            )
        }
        pendingUserAction.value = PendingConfirmation(operationId, sessionId, confirmIntent)
        installStatus.value = InstallStatus.PendingUserAction
        // A full disk / IO failure must never throw through BroadcastReceiver.onReceive or undo
        // the honest in-memory PendingUserAction state (Cancel still has the real sessionId).
        runCatching { journal().write(record) }.onFailure {
            warn("Unable to persist PENDING_USER_ACTION journal for $operationId; in-memory state kept: $it")
        }
        log("install operation $operationId awaits user confirmation (session=$sessionId)")
        return true
    }

    @Synchronized
    fun failActiveOperation(message: String): Boolean {
        val id = activeOperationId.value
        if (id.isEmpty()) return false
        return updateInstallStatus(id, InstallStatus.Failed(message))
    }

    /** PackageInstaller session created: record its id before any bytes are written/committed. */
    @Synchronized
    fun recordSessionPrepared(operationId: String, sessionId: Int): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (installStatus.value != InstallStatus.Committing) return false
        val info = activeInfo ?: return false
        journal().write(
            InstallJournalRecord(
                operationId = operationId,
                versionCode = info.versionCode,
                versionName = info.versionName,
                assetKey = UpdateApkCache.cacheKey(info),
                phase = InstallJournalPhase.PREPARED,
                sessionId = sessionId,
            ),
        )
        log("install operation $operationId prepared PackageInstaller session $sessionId")
        return true
    }

    /**
     * Root/Shizuku point of no return: called after every cancellable preparation step and right
     * before the blocking privileged backend call. Persists PRIVILEGED_STARTED so a process death
     * surfaces an honest "unknown result" recovery instead of forgetting the attempt.
     */
    @Synchronized
    fun markCommitStarted(operationId: String): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (installStatus.value != InstallStatus.Committing) return false
        val info = activeInfo ?: return false
        journal().write(
            InstallJournalRecord(
                operationId = operationId,
                versionCode = info.versionCode,
                versionName = info.versionName,
                assetKey = UpdateApkCache.cacheKey(info),
                phase = InstallJournalPhase.PRIVILEGED_STARTED,
            ),
        )
        installStatus.value = InstallStatus.Installing
        isDownloading.value = false
        downloadProgress.value = null
        log("install operation $operationId -> Installing (privileged commit started, irreversible)")
        return true
    }

    /**
     * PackageInstaller commit decision, atomic with [cancelActiveInstall]: either Cancel wins and
     * the block is not run (false -> abandon the session), or the state becomes Submitted (journal
     * COMMITTED with sessionId) before session.commit() and Cancel becomes impossible.
     */
    @Synchronized
    fun commitIfCurrent(operationId: String, sessionId: Int, commit: () -> Unit): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (installStatus.value != InstallStatus.Committing) return false
        val info = activeInfo ?: return false
        journal().write(
            InstallJournalRecord(
                operationId = operationId,
                versionCode = info.versionCode,
                versionName = info.versionName,
                assetKey = UpdateApkCache.cacheKey(info),
                phase = InstallJournalPhase.COMMITTED,
                sessionId = sessionId,
            ),
        )
        installStatus.value = InstallStatus.Submitted
        isDownloading.value = false
        downloadProgress.value = null
        log("install operation $operationId -> Submitted (system session commit starts, session=$sessionId)")
        commit()
        return true
    }

    /**
     * A blocking privileged call timed out / was interrupted after it started: the result is
     * unknown. Do not show Failed/Cancelled and do not allow an automatic retry; persist
     * UNKNOWN_RESULT and surface an explicit recovery dialog until the user acknowledges it.
     */
    @Synchronized
    fun markResultUnknown(operationId: String, reason: String): Boolean {
        if (!isCurrentOperation(operationId)) return false
        if (isTerminal(installStatus.value)) {
            warn("Ignoring unknown result for $operationId: terminal ${installStatus.value} is already settled")
            return false
        }
        val info = activeInfo ?: return false
        val sessionId = journal().read()?.sessionId
        runCatching {
            journal().write(
                InstallJournalRecord(
                    operationId = operationId,
                    versionCode = info.versionCode,
                    versionName = info.versionName,
                    assetKey = UpdateApkCache.cacheKey(info),
                    phase = InstallJournalPhase.UNKNOWN_RESULT,
                    sessionId = sessionId,
                ),
            )
        }.onFailure { warn("Unable to persist UNKNOWN_RESULT journal for $operationId: $it") }
        activeOperationId.value = ""
        activeOperationAsset.value = null
        activeInfo = null
        pendingUserAction.value = null
        isDownloading.value = false
        downloadProgress.value = null
        installStatus.value = InstallStatus.Recovering(
            InstallRecovery.UnknownResult(operationId, info.versionCode, info.versionName),
        )
        log("install operation $operationId -> Recovering UnknownResult: $reason")
        return true
    }

    /**
     * Reads a persisted record from a previous process. A target version already installed clears
     * the record; otherwise a still-possible system session / unknown privileged result becomes
     * `Recovering` and blocks new claims until the user explicitly resolves it.
     */
    @Synchronized
    fun recoverFromJournal(): InstallRecovery? = recoverFromJournalLocked()

    private fun recoverFromJournalLocked(): InstallRecovery? {
        val recovery: InstallRecovery
        var recordInfo: String
        when (val read = journal().readResult()) {
            InstallJournalRead.Missing -> return null
            InstallJournalRead.Corrupt -> {
                // A corrupt journal may describe a committed system session we can no longer read.
                // Never treat it as "no record" (which would allow a new claim and orphan a real
                // session): require an explicit user acknowledgement instead.
                recovery = InstallRecovery.UnknownResult("corrupt-journal", 0, "unknown")
                recordInfo = "corrupt journal"
            }
            is InstallJournalRead.Present -> {
                val record = read.record
                val resolved = InstallJournalPolicy.recoveryFor(record, BuildConfig.VERSION_CODE)
                if (resolved == null) {
                    journal().clear()
                    log("Clearing journal for ${record.operationId}: target ${record.versionCode} already installed")
                    return null
                }
                recovery = resolved
                recordInfo = "${record.operationId} (${record.phase})"
            }
        }
        val currentId = activeOperationId.value
        if (currentId.isNotEmpty() && isCurrentOperation(currentId) && isOperationBlockingRetry(installStatus.value)) {
            return recovery
        }
        activeOperationId.value = ""
        activeOperationAsset.value = null
        activeInfo = null
        pendingUserAction.value = null
        isDownloading.value = false
        downloadProgress.value = null
        installStatus.value = InstallStatus.Recovering(recovery)
        log("Recovered unfinished install $recordInfo as ${recovery::class.simpleName}")
        return recovery
    }

    /** Explicit user action: truly abandon the persisted PackageInstaller session, then clear. */
    @Synchronized
    fun resolveRecoveryByAbandon(): Boolean {
        val recovery = (installStatus.value as? InstallStatus.Recovering)?.recovery ?: return false
        if (recovery !is InstallRecovery.PendingSystemSession) return false
        if (!sessionAbandoner(recovery.sessionId)) {
            warn("Unable to abandon pending system session ${recovery.sessionId}; recovery state kept")
            return false
        }
        journal().clear()
        pendingUserAction.value = null
        activeOperationId.value = ""
        activeOperationAsset.value = null
        activeInfo = null
        installStatus.value = InstallStatus.Idle
        log("Abandoned recovered system session ${recovery.sessionId}; recovery cleared")
        return true
    }

    /** Explicit user acknowledgement of an unknown privileged result (never auto-retried). */
    @Synchronized
    fun acknowledgeUnknownResult(): Boolean {
        val recovery = (installStatus.value as? InstallStatus.Recovering)?.recovery ?: return false
        if (recovery !is InstallRecovery.UnknownResult) return false
        journal().clear()
        pendingUserAction.value = null
        activeOperationId.value = ""
        activeOperationAsset.value = null
        activeInfo = null
        installStatus.value = InstallStatus.Idle
        log("Unknown privileged result ${recovery.operationId} acknowledged by user; journal cleared")
        return true
    }

    private fun abandonSystemSession(sessionId: Int): Boolean = try {
        val installer = Application.application.packageManager.packageInstaller
        try {
            installer.abandonSession(sessionId)
            true
        } catch (e: Exception) {
            // If the session is already gone there is nothing to abandon. PackageInstaller.
            // getSessionInfo(int) exists since API 21, so this check is valid on every supported
            // API (the old SDK>=Q gate left API 21-28 stuck in Recovering forever).
            val sessionInfoFound: Boolean? = runCatching {
                installer.getSessionInfo(sessionId) != null
            }.getOrNull()
            if (io.nekohasekai.sfa.vendor.SessionAbandonPolicy.isAlreadyGone(sessionInfoFound, Build.VERSION.SDK_INT)) {
                log("abandonSession($sessionId) failed but the session no longer exists; recovery cleared")
                true
            } else {
                warn("abandonSession($sessionId) failed: $e")
                false
            }
        }
    } catch (t: Throwable) {
        warn("abandonSession($sessionId) failed: $t")
        false
    }

    @Synchronized
    fun cancelActiveInstall(): Boolean {
        val id = activeOperationId.value
        if (id.isEmpty()) return false
        val status = installStatus.value
        if (!status.canCancel) {
            log("install operation $id cannot be cancelled in state $status")
            return false
        }
        if (status == InstallStatus.PendingUserAction) {
            val pending = pendingUserAction.value
            if (pending == null || pending.operationId != id) {
                warn("Cannot cancel pending operation $id: confirmation/session identity missing")
                return false
            }
            // The system session was already committed: cancelling the client alone would lie.
            // Abandon the real PackageInstaller session first; only then clear the client state.
            if (!sessionAbandoner(pending.sessionId)) {
                warn("Cannot cancel pending operation $id: abandonSession(${pending.sessionId}) failed")
                return false
            }
        }
        clearJournalIfOwned(id)
        activeOperationId.value = ""
        activeOperationAsset.value = null
        activeInfo = null
        pendingUserAction.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Cancelled
        log("install operation $id cancelled by user")
        return true
    }

    /** Leaves a terminal state (success / failure / cancel) and makes late callbacks stale. */
    @Synchronized
    fun resetInstallStatus() {
        val status = installStatus.value
        if (status is InstallStatus.Idle) return
        if (!isTerminal(status)) {
            warn("Refusing to reset non-terminal install state $status")
            return
        }
        activeOperationId.value = ""
        activeOperationAsset.value = null
        activeInfo = null
        pendingUserAction.value = null
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
        installStatus.value = InstallStatus.Idle
    }

    /** Only the operation that still owns the state may clear shared download progress. */
    @Synchronized
    fun clearDownloadProgressIfCurrent(operationId: String) {
        if (!isCurrentOperation(operationId)) return
        isDownloading.value = false
        downloadProgress.value = null
    }

    /**
     * Atomically runs [publish] only while [operationId] is still current. Used for publishing a
     * downloaded artifact: a cancelled/superseded operation cannot publish after Cancel wins.
     */
    @Synchronized
    fun publishIfCurrent(operationId: String, publish: () -> Unit): Boolean {
        if (!isCurrentOperation(operationId)) return false
        publish()
        return true
    }

    /**
     * Publishes the validated cached-path pointer only if [operationId] still owns the slot. An
     * old operation whose verification finishes after Cancel + a new claim must not overwrite the
     * newer operation's cached pointer.
     */
    @Synchronized
    fun publishApkPathIfCurrent(operationId: String, file: File): Boolean {
        if (!isCurrentOperation(operationId)) {
            warn("Ignoring stale cache pointer publish for $operationId (current=${activeOperationId.value})")
            return false
        }
        cachedApkFile.value = file
        cachedApkOwnerOperationId = operationId
        persistCachedApkPath(file.absolutePath)
        log("install operation $operationId published validated cache pointer ${file.absolutePath}")
        return true
    }

    /**
     * Invalidates the cached-path pointer only if [operationId] still owns the slot and the pointer
     * is not owned by a different (newer) operation. An old operation whose verification fails
     * after a new operation saved its own valid cache pointer must not clear that pointer.
     */
    @Synchronized
    fun invalidateCachedApkIfCurrent(operationId: String): Boolean {
        if (!isCurrentOperation(operationId)) {
            warn("Ignoring stale cache pointer invalidation for $operationId")
            return false
        }
        val owner = cachedApkOwnerOperationId
        if (owner != null && owner != operationId) {
            warn("Ignoring cache pointer invalidation from $operationId: pointer belongs to $owner")
            return false
        }
        cachedApkFile.value = null
        cachedApkOwnerOperationId = null
        persistCachedApkPath("")
        log("install operation $operationId invalidated the cached-path pointer")
        return true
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
                log("Cached APK does not belong to the offered update; dropping cache pointer")
                invalidateCachedApk()
            }
        }
    }

    @Synchronized
    fun clear() {
        val status = installStatus.value
        val keepInstall = status is InstallStatus.Installing ||
            status is InstallStatus.Submitted ||
            status is InstallStatus.Recovering ||
            status is InstallStatus.PendingUserAction
        if (!keepInstall) {
            val activeId = activeOperationId.value
            if (activeId.isNotEmpty()) clearJournalIfOwned(activeId)
            activeOperationId.value = ""
            activeOperationAsset.value = null
            activeInfo = null
            pendingUserAction.value = null
            isDownloading.value = false
            downloadProgress.value = null
            downloadError.value = null
            installStatus.value = InstallStatus.Idle
        }
        hasUpdate.value = false
        updateInfo.value = null
        cachedApkFile.value = null
        clearCache()
    }

    @Synchronized
    fun resetDownload() {
        isDownloading.value = false
        downloadProgress.value = null
        downloadError.value = null
    }

    /**
     * Safe-time cache hygiene: removes old updater artifacts/parts that no current operation,
     * journal record or validated cached-path pointer references. Never touches the legacy
     * `updates/update.apk` or unrelated cache data.
     */
    @Synchronized
    fun pruneOldArtifacts() {
        val keepIds = mutableSetOf<String>()
        if (activeOperationId.value.isNotEmpty()) keepIds += activeOperationId.value
        when (val read = journal().readResult()) {
            InstallJournalRead.Corrupt -> return // conservative: do not delete while journal unknown
            InstallJournalRead.Missing -> Unit
            is InstallJournalRead.Present -> keepIds += read.record.operationId
        }
        val keepPaths = mutableSetOf<String>()
        cachedApkFile.value?.absolutePath?.let { keepPaths += it }
        val settingsPath = Settings.cachedApkPath
        if (settingsPath.isNotBlank()) keepPaths += settingsPath
        val deleted = UpdateApkCache.pruneArtifacts(Application.application.cacheDir, keepIds, keepPaths)
        if (deleted.isNotEmpty()) log("Pruned ${deleted.size} old update artifact/part files")
    }

    fun loadFromCache() {
        // A record left by a dead process is surfaced explicitly, never silently dropped.
        recoverFromJournal()
        runCatching { pruneOldArtifacts() }.onFailure { warn("Unable to prune old update artifacts: $it") }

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
                cachedApkOwnerOperationId = null
                log("Cached APK metadata matches ${info.versionName} (digest verified before use)")
            } else {
                warn("Ignoring cached APK that does not belong to ${info.versionName} (${info.versionCode})")
                cachedApkOwnerOperationId = null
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
        cachedApkOwnerOperationId = null
    }

    /** Drops only our pointer to the unusable APK; never touches unrelated cache files. */
    fun invalidateCachedApk() {
        cachedApkFile.value = null
        cachedApkOwnerOperationId = null
        Settings.cachedApkPath = ""
    }

    private fun clearCache() {
        Settings.cachedUpdateInfo = ""
        Settings.cachedApkPath = ""
        Settings.lastShownUpdateVersion = 0
        cachedApkFile.value = null
        cachedApkOwnerOperationId = null
    }
}
