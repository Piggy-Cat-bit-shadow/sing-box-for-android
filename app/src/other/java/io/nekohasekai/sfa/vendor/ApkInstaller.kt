package io.nekohasekai.sfa.vendor

import android.content.Context
import com.topjohnwu.superuser.Shell
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.xposed.XposedActivation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

object ApkInstaller {
    private const val ROOT_PROBE_TIMEOUT_MS = 20_000L

    private suspend fun stopServiceIfRunning() {
        val commandSocket = File(Application.application.filesDir, "command.sock")
        if (!commandSocket.exists()) {
            return
        }
        BoxService.stop()
        repeat(20) {
            delay(100)
            if (!commandSocket.exists()) {
                return
            }
        }
    }

    fun getConfiguredMethod(): InstallMethod = InstallBackendPolicy.resolve(
        silentInstallEnabled = Settings.silentInstallEnabled,
        selectedMethod = Settings.silentInstallMethod,
        hookActive = HookStatusClient.status.value?.active == true,
        xposedActive = XposedActivation.isActivated(Application.application),
    )

    suspend fun install(
        context: Context,
        apkFile: File,
        method: InstallMethod = getConfiguredMethod(),
        operationId: String = UpdateState.activeOperationId.value,
        silentInstallEnabled: Boolean,
    ) {
        stopServiceIfRunning()
        // stopServiceIfRunning() can wait up to 2 s: the user may have cancelled while we waited.
        if (!UpdateState.isCurrentOperation(operationId)) {
            throw CancellationException("Install operation $operationId was cancelled before commit")
        }
        when (method) {
            InstallMethod.SHIZUKU -> {
                markCommitStarted(operationId)
                ShizukuInstaller.install(apkFile)
            }
            InstallMethod.ROOT -> {
                markCommitStarted(operationId)
                RootInstaller.install(apkFile)
            }
            InstallMethod.PACKAGE_INSTALLER ->
                // SystemPackageInstaller re-checks atomically right before session.commit and
                // switches the state to Submitted (non-cancellable) only when that check won.
                SystemPackageInstaller.install(context, apkFile, operationId, silentInstallEnabled)
        }
    }

    private fun markCommitStarted(operationId: String) {
        if (!UpdateState.isCurrentOperation(operationId) || !UpdateState.markCommitStarted(operationId)) {
            throw CancellationException("Install operation $operationId is no longer current")
        }
    }

    /**
     * null when [method] is really usable right now, otherwise a user-facing reason. Checks the
     * selected backend only - never substitutes another privileged backend.
     */
    suspend fun unavailableReason(context: Context, method: InstallMethod): String? = when (method) {
        InstallMethod.PACKAGE_INSTALLER ->
            if (SystemPackageInstaller.canRequestPackageInstalls(context)) {
                null
            } else {
                "Install permission not granted"
            }
        InstallMethod.ROOT -> {
            val granted = Shell.isAppGrantedRoot()
            // libsu returns null on a rooted cold process (unknown, not denied): only an explicit
            // false may reject; null/true must run the bounded probe that actually starts su.
            if (RootPermissionPolicy.decide(granted) == RootPermissionPolicy.Decision.DENIED) {
                "Root permission not granted"
            } else {
                val available = withTimeoutOrNull(ROOT_PROBE_TIMEOUT_MS) {
                    RootClient.checkRootAvailable()
                } == true
                when {
                    available -> null
                    granted == null -> "Root authorization was not granted or timed out"
                    else -> "Root shell unavailable"
                }
            }
        }
        InstallMethod.SHIZUKU -> when {
            !ShizukuInstaller.isAvailable() -> "Shizuku is not installed or not running"
            !ShizukuInstaller.checkPermission() -> {
                runCatching { ShizukuInstaller.requestPermission() }
                "Shizuku permission not granted"
            }
            else -> null
        }
    }

    fun canSystemSilentInstall(): Boolean = SystemPackageInstaller.canSystemSilentInstall()

    fun canRequestPackageInstalls(context: Context): Boolean =
        SystemPackageInstaller.canRequestPackageInstalls(context)

    suspend fun canSilentInstall(): Boolean {
        val method = getConfiguredMethod()
        return when (method) {
            InstallMethod.PACKAGE_INSTALLER ->
                canSystemSilentInstall() &&
                    SystemPackageInstaller.canRequestPackageInstalls(Application.application)
            InstallMethod.SHIZUKU -> ShizukuInstaller.isAvailable() && ShizukuInstaller.checkPermission()
            InstallMethod.ROOT ->
                withTimeoutOrNull(ROOT_PROBE_TIMEOUT_MS) { RootClient.checkRootAvailable() } == true
        }
    }
}
