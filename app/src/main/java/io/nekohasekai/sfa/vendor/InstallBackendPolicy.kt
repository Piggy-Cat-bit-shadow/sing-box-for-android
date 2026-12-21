package io.nekohasekai.sfa.vendor

/**
 * The installation backends the app knows about. The enum lives in the shared (main) source set so
 * the manual update flow, the background worker and the settings screen all name the same value;
 * `otherLegacy` compiles it too even though it has no Shizuku implementation.
 */
enum class InstallMethod {
    PACKAGE_INSTALLER,
    SHIZUKU,
    ROOT,
}

/**
 * The single answer to "which installer runs for this update?".
 *
 * It is a pure function on purpose: the old bug could only be seen on a device where Xposed reported
 * active, and the regression matrix (Hook active/inactive x silent switch x chosen method) is cheap
 * to exercise here.
 *
 * The product rule is: when silent install is OFF the user gets the ordinary system installer, no
 * matter what the Hook reports. When it is ON the method the user selected is honoured exactly; Hook
 * state never rewrites that choice and no privileged fallback is chosen on the user's behalf.
 * [hookActive] and [xposedActive] remain explicit inputs so callers cannot "forget" them and so the
 * matrix can pin that they are deliberately ignored.
 */
object InstallBackendPolicy {
    const val SETTING_PACKAGE_INSTALLER = "PACKAGE_INSTALLER"
    const val SETTING_SHIZUKU = "SHIZUKU"
    const val SETTING_ROOT = "ROOT"

    fun resolve(
        silentInstallEnabled: Boolean,
        selectedMethod: String,
        hookActive: Boolean,
        xposedActive: Boolean,
    ): InstallMethod {
        // Hook/Xposed state is reported by the UI as information only. It must never choose a
        // backend: a reporting hook does not prove Root is granted, and with silent install off the
        // user explicitly expects the normal confirmation dialog. Keep the parameters referenced so
        // an accidental future use is a deliberate change to this policy and its matrix.
        if (hookActive || xposedActive) {
            // no-op: documented above
        }
        if (!silentInstallEnabled) return InstallMethod.PACKAGE_INSTALLER
        return when (selectedMethod) {
            SETTING_SHIZUKU -> InstallMethod.SHIZUKU
            SETTING_ROOT -> InstallMethod.ROOT
            SETTING_PACKAGE_INSTALLER -> InstallMethod.PACKAGE_INSTALLER
            // Unknown values fall back to the ordinary installer - the only backend that asks the
            // user, never to a privileged one.
            else -> InstallMethod.PACKAGE_INSTALLER
        }
    }
}
