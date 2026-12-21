package io.nekohasekai.sfa.vendor

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller as AndroidPackageInstaller
import android.os.Build
import android.util.Log
import io.nekohasekai.sfa.update.UpdateState
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileInputStream

class InstallPermissionRequiredException(message: String) : IllegalStateException(message)

object SystemPackageInstaller {
    private const val TAG = "SystemPackageInstaller"

    /** A setting that skips the confirmation UI exists only from Android 12 (API 31). */
    fun canSystemSilentInstall(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /**
     * "Install unknown apps" grant for this app (API 26+). Before Android 8 the allow-unknown-
     * sources switch is global and is handled by the system confirmation, so there is no per-app
     * check to make here.
     */
    fun canRequestPackageInstalls(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /**
     * Commits a PackageInstaller session. Success here means "the session was handed to the
     * platform": the real outcome arrives later in [InstallResultReceiver] (possibly after the app
     * process was replaced). `silentUserAction` is true only when the user enabled silent install
     * and selected this backend; otherwise the platform is explicitly asked for the normal
     * confirmation, and even with USER_ACTION_NOT_REQUIRED it may answer STATUS_PENDING_USER_ACTION.
     */
    fun install(
        context: Context,
        apkFile: File,
        operationId: String,
        silentInstallEnabled: Boolean,
    ) {
        require(operationId.isNotBlank()) { "Installing requires an operation identity" }
        if (!canRequestPackageInstalls(context)) {
            throw InstallPermissionRequiredException("Install permission not granted")
        }

        val installer = context.packageManager.packageInstaller
        val params = AndroidPackageInstaller.SessionParams(
            AndroidPackageInstaller.SessionParams.MODE_FULL_INSTALL,
        )
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tryWithoutUserAction = SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(
                silentInstallEnabled = silentInstallEnabled,
                method = InstallMethod.PACKAGE_INSTALLER,
                sdkInt = Build.VERSION.SDK_INT,
            )
            if (tryWithoutUserAction) {
                try {
                    params.setRequireUserAction(
                        AndroidPackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED,
                    )
                } catch (e: SecurityException) {
                    // The platform may refuse to skip confirmation (e.g. the app-op is not granted).
                    // That is not a reason to fail: continue with a user-confirmed install.
                    Log.w(TAG, "Silent system install not permitted; requiring user action", e)
                    params.setRequireUserAction(
                        AndroidPackageInstaller.SessionParams.USER_ACTION_REQUIRED,
                    )
                }
            } else {
                params.setRequireUserAction(
                    AndroidPackageInstaller.SessionParams.USER_ACTION_REQUIRED,
                )
            }
        }

        val sessionId = installer.createSession(params)
        var committed = false
        try {
            // Persist the real session id before writing/committing bytes: if this process dies,
            // the next start can show the unfinished session and truly abandon it by id.
            if (!UpdateState.recordSessionPrepared(operationId, sessionId)) {
                throw CancellationException("Install operation $operationId is no longer current before session prep")
            }
            installer.openSession(sessionId).use { session ->
                session.openWrite("update.apk", 0, apkFile.length()).use { outputStream ->
                    FileInputStream(apkFile).use { inputStream ->
                        inputStream.copyTo(outputStream)
                    }
                    session.fsync(outputStream)
                }

                val intent = Intent(context, InstallResultReceiver::class.java).apply {
                    action = InstallResultReceiver.ACTION_INSTALL_COMPLETE
                    putExtra(InstallResultReceiver.EXTRA_OPERATION_ID, operationId)
                    putExtra(InstallResultReceiver.EXTRA_SESSION_ID, sessionId)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                // Atomically with Cancel: either the operation is still current and the state
                // becomes non-cancellable Submitted BEFORE session.commit(), or Cancel won and
                // the block is not run (the session is abandoned below).
                val started = UpdateState.commitIfCurrent(operationId, sessionId) {
                    session.commit(pendingIntent.intentSender)
                }
                if (!started) {
                    throw CancellationException(
                        "Install operation $operationId was cancelled before session commit",
                    )
                }
                committed = true
                Log.d(TAG, "PackageInstaller session $sessionId committed for op=$operationId")
            }
        } catch (e: Throwable) {
            if (!committed) {
                runCatching { installer.abandonSession(sessionId) }
                    .onFailure { Log.w(TAG, "abandonSession($sessionId) failed", it) }
            }
            throw e
        }
    }
}
