package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * U-02 regression matrix: Hook state x silent switch x selected method.
 *
 * The first group is the exact counterexample from the field: Xposed reports active while the user
 * has silent install switched off. The old rule returned ROOT there; the required rule is always
 * PACKAGE_INSTALLER (the ordinary, user-confirmed system installer).
 */
class InstallBackendPolicyTest {
    private fun resolve(
        silent: Boolean,
        method: String,
        hookActive: Boolean = false,
        xposedActive: Boolean = false,
    ) = InstallBackendPolicy.resolve(
        silentInstallEnabled = silent,
        selectedMethod = method,
        hookActive = hookActive,
        xposedActive = xposedActive,
    )

    @Test
    fun hookActiveWithSilentOffUsesTheOrdinarySystemInstaller() {
        for (method in listOf("PACKAGE_INSTALLER", "ROOT", "SHIZUKU")) {
            assertEquals(
                "Hook active must not override the silent switch (selected=$method)",
                InstallMethod.PACKAGE_INSTALLER,
                resolve(silent = false, method = method, hookActive = true),
            )
        }
        assertEquals(
            InstallMethod.PACKAGE_INSTALLER,
            resolve(silent = false, method = "ROOT", xposedActive = true),
        )
        assertEquals(
            InstallMethod.PACKAGE_INSTALLER,
            resolve(silent = false, method = "ROOT", hookActive = true, xposedActive = true),
        )
    }

    @Test
    fun silentOffAlwaysUsesTheSystemInstaller() {
        for (hook in listOf(false, true)) {
            for (xposed in listOf(false, true)) {
                for (method in listOf("PACKAGE_INSTALLER", "ROOT", "SHIZUKU")) {
                    assertEquals(
                        InstallMethod.PACKAGE_INSTALLER,
                        resolve(silent = false, method = method, hookActive = hook, xposedActive = xposed),
                    )
                }
            }
        }
    }

    @Test
    fun silentOnHonoursTheSelectedMethodEvenWhenAHookIsActive() {
        val cases = mapOf(
            "PACKAGE_INSTALLER" to InstallMethod.PACKAGE_INSTALLER,
            "ROOT" to InstallMethod.ROOT,
            "SHIZUKU" to InstallMethod.SHIZUKU,
        )
        for ((setting, expected) in cases) {
            for (hook in listOf(false, true)) {
                for (xposed in listOf(false, true)) {
                    assertEquals(
                        "selected=$setting hook=$hook xposed=$xposed",
                        expected,
                        resolve(silent = true, method = setting, hookActive = hook, xposedActive = xposed),
                    )
                }
            }
        }
    }

    @Test
    fun anUnknownOrEmptyStoredMethodNeverEscalatesToAPrivilegedBackend() {
        for (bad in listOf("", "root", "package_installer", "bogus")) {
            assertEquals(
                InstallMethod.PACKAGE_INSTALLER,
                resolve(silent = true, method = bad, hookActive = true, xposedActive = true),
            )
        }
    }
}
