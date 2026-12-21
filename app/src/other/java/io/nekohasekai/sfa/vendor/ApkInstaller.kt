package io.nekohasekai.sfa.vendor

import android.content.Context
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.BoxService
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.xposed.XposedActivation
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
        operationId: Long = UpdateState.activeOperationId.value,
        silentInstallEnabled: Boolean = false,
    ) {
        stopServiceIfRunning()
        when (method) {
            InstallMethod.SHIZUKU -> ShizukuInstaller.install(apkFile)
            InstallMethod.ROOT -> RootInstaller.install(apkFile)
            InstallMethod.PACKAGE_INSTALLER ->
                SystemPackageInstaller.install(context, apkFile, operationId, silentInstallEnabled)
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
        InstallMethod.ROOT ->
            if (!RootClient.rootGranted) {
                "Root permission not granted"
            } else {
                val available = withTimeoutOrNull(ROOT_PROBE_TIMEOUT_MS) {
                    RootClient.checkRootAvailable()
                } == true
                if (available) null else "Root permission not granted or root shell unavailable"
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
