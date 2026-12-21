package io.nekohasekai.sfa.vendor

/**
 * Pure decision for `PackageInstaller.SessionParams.setRequireUserAction` (API 31+).
 *
 * Only when the user actually enabled silent install, selected the system PackageInstaller and
 * runs Android 12+ may the app ask to skip the confirmation. In every other case the platform is
 * explicitly asked for the normal user confirmation. Even when we ask for no user action the OS
 * can still answer STATUS_PENDING_USER_ACTION; that is a normal result handled by the receiver.
 */
object SystemInstallConfirmationPolicy {
    const val API_S = 31

    fun mayRequestWithoutUserAction(
        silentInstallEnabled: Boolean,
        method: InstallMethod,
        sdkInt: Int,
    ): Boolean = silentInstallEnabled &&
        method == InstallMethod.PACKAGE_INSTALLER &&
        sdkInt >= API_S
}
