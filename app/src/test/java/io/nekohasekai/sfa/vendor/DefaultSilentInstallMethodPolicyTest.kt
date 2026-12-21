package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** U-08 F-7: the legacy build must not default silent install to Shizuku, which it cannot run. */
class DefaultSilentInstallMethodPolicyTest {
    @Test
    fun legacyBelowApi31DefaultsToRootNotShizuku() {
        for (sdk in listOf(21, 24, 30)) {
            val value = DefaultSilentInstallMethodPolicy.default(sdk, "otherLegacy")
            assertEquals("ROOT", value)
            assertNotEquals("SHIZUKU", value)
            assertEquals("ROOT", DefaultSilentInstallMethodPolicy.default(sdk, "otherLegacy"))
        }
    }

    @Test
    fun otherBuildStillDefaultsToShizukuBelowApi31() {
        assertEquals("SHIZUKU", DefaultSilentInstallMethodPolicy.default(30, "other"))
        assertEquals("SHIZUKU", DefaultSilentInstallMethodPolicy.default(29, "github"))
    }

    @Test
    fun api31AndAboveDefaultsToTheSystemInstallerForEveryFlavor() {
        for (flavor in listOf("other", "otherLegacy", "play")) {
            for (sdk in listOf(31, 34, 37)) {
                assertEquals("PACKAGE_INSTALLER", DefaultSilentInstallMethodPolicy.default(sdk, flavor))
            }
        }
    }
}
