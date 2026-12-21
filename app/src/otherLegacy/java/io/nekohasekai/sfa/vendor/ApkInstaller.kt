package io.nekohasekai.sfa.vendor

import android.content.Context
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.bg.RootClient
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.HookStatusClient
import io.nekohasekai.sfa.xposed.XposedActivation
import java.io.File

object ApkInstaller {

    fun getConfiguredMethod(): InstallMethod = InstallBackendPolicy.resolve(
        silentInstallEnabled = Settings.silentInstallEnabled,
        selectedMethod = Settings.silentInstallMethod,
        hookActive = HookStatusClient.status.value?.active == true,
        xposedActive = XposedActivation.isActivated(Application.application),
    )

    suspend fun install(context: Context, apkFile: File, method: InstallMethod = getConfiguredMethod()) {
        when (method) {
            InstallMethod.ROOT -> RootInstaller.install(apkFile)
            InstallMethod.PACKAGE_INSTALLER -> SystemPackageInstaller.install(context, apkFile)
            // The API 21 build does not link Shizuku. Selecting it must fail loudly instead of
            // silently turning into a Root install the user never chose.
            InstallMethod.SHIZUKU -> throw IllegalStateException("Shizuku is not supported in this build")
        }
    }

    fun canSystemSilentInstall(): Boolean = SystemPackageInstaller.canSystemSilentInstall()

    suspend fun canSilentInstall(): Boolean {
        val method = getConfiguredMethod()
        return when (method) {
            InstallMethod.PACKAGE_INSTALLER -> canSystemSilentInstall()
            InstallMethod.ROOT -> RootClient.checkRootAvailable()
            InstallMethod.SHIZUKU -> false
        }
    }
}
