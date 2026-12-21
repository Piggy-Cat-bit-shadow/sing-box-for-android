package io.nekohasekai.sfa.vendor

/**
 * Default value of the silent-install method when the setting has never been written.
 *
 * `otherLegacy` does not link Shizuku at all (and its method list below API 31 contains only
 * ROOT), so the historical `SHIZUKU` default made "enable silent install" fail immediately on that
 * flavor. The flavor-aware default chooses ROOT there; it is only the initial selected value, not
 * a silent runtime fallback - every actual install still uses exactly the stored selection and
 * shows an explicit error if authorization for it fails.
 */
object DefaultSilentInstallMethodPolicy {
    const val PACKAGE_INSTALLER = "PACKAGE_INSTALLER"
    const val SHIZUKU = "SHIZUKU"
    const val ROOT = "ROOT"
    const val FLAVOR_LEGACY = "otherLegacy"

    fun default(sdkInt: Int, flavor: String): String = when {
        sdkInt >= 31 -> PACKAGE_INSTALLER
        flavor == FLAVOR_LEGACY -> ROOT
        else -> SHIZUKU
    }
}
