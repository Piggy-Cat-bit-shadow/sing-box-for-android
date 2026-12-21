package io.nekohasekai.sfa.vendor

import android.content.Context
import com.topjohnwu.superuser.Shell
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.xposed.XposedActivation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

object ApkInstaller {
    private const val ROOT_PROBE_TIMEOUT_MS = 20_000L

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
        if (!UpdateState.isCurrentOperation(operationId)) {
            throw CancellationException("Install operation $operationId was cancelled before commit")
        }
        when (method) {
            InstallMethod.ROOT -> {
                if (!UpdateState.isCurrentOperation(operationId) || !UpdateState.markCommitStarted(operationId)) {
                    throw CancellationException("Install operation $operationId is no longer current")
                }
                RootInstaller.install(apkFile)
            }
            InstallMethod.PACKAGE_INSTALLER ->
                // Re-checks atomically right before session.commit inside SystemPackageInstaller.
                SystemPackageInstaller.install(context, apkFile, operationId, silentInstallEnabled)
            // The API 21 build does not link Shizuku. Selecting it must fail loudly instead of
            // silently turning into a Root install the user never chose.
            InstallMethod.SHIZUKU -> throw IllegalStateException("Shizuku is not supported in this build")
        }
    }

    suspend fun unavailableReason(context: Context, method: InstallMethod): String? = when (method) {
        InstallMethod.PACKAGE_INSTALLER ->
            if (SystemPackageInstaller.canRequestPackageInstalls(context)) {
                null
            } else {
                "Install permission not granted"
            }
        InstallMethod.ROOT -> {
            val granted = Shell.isAppGrantedRoot()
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
        InstallMethod.SHIZUKU -> "Shizuku is not supported in this build"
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
            InstallMethod.SHIZUKU -> false
            InstallMethod.ROOT ->
                withTimeoutOrNull(ROOT_PROBE_TIMEOUT_MS) { RootClient.checkRootAvailable() } == true
        }
    }
}
