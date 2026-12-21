package io.nekohasekai.sfa.vendor

import android.app.Activity
import android.content.Context
import androidx.camera.core.ImageAnalysis
import io.nekohasekai.sfa.compose.screen.qrscan.QRCodeCropArea
import io.nekohasekai.sfa.update.UpdateInfo
import io.nekohasekai.sfa.update.UpdateSource

interface VendorInterface {
    fun checkUpdate(activity: Activity, byUser: Boolean)

    fun createQRCodeAnalyzer(
        onSuccess: (String) -> Unit,
        onFailure: (Exception) -> Unit,
        onCropArea: ((QRCodeCropArea?) -> Unit)? = null,
    ): ImageAnalysis.Analyzer?

    fun isPerAppProxyAvailable(): Boolean = true

    val hasCustomUpdate: Boolean get() = false

    /** True only in flavors that link a Shizuku implementation (currently `other`). */
    val supportsShizuku: Boolean get() = false

    val updateSources: List<UpdateSource> get() = listOf(UpdateSource.GITHUB)

    fun checkUpdateAsync(): UpdateInfo? = null

    fun scheduleAutoUpdate() {}

    suspend fun verifySilentInstallMethod(method: String): Boolean = false

    /** Whether the ordinary system installer may install this app (unknown-sources grant). */
    fun canInstallFromUnknownSources(context: Context): Boolean = true

    /** Opens the system "install unknown apps" screen; false when it could not be opened. */
    fun openInstallPermissionSettings(context: Context): Boolean = false

    suspend fun downloadAndInstall(context: Context, updateInfo: UpdateInfo): Unit =
        throw UnsupportedOperationException("Not supported in this flavor")
}
