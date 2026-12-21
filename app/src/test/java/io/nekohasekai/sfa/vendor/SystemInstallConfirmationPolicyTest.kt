package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** U-03: the system installer may only try "no user action" when the user enabled silent install. */
class SystemInstallConfirmationPolicyTest {
    @Test
    fun silentOffAlwaysRequiresUserConfirmation() {
        for (sdk in listOf(24, 30, 31, 34, 37)) {
            for (method in InstallMethod.values()) {
                assertFalse(
                    "silent off must request user action (sdk=$sdk method=$method)",
                    SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(false, method, sdk),
                )
            }
        }
    }

    @Test
    fun silentOnSystemInstallerFromApi31MayAskToSkipConfirmation() {
        assertTrue(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 31))
        assertTrue(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 34))
        assertTrue(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 37))
    }

    @Test
    fun belowApi31CannotRequestNoUserAction() {
        assertFalse(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 30))
        assertFalse(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 24))
    }

    @Test
    fun rootAndShizukuNeverUseTheSystemInstallerConfirmationFlag() {
        assertFalse(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.ROOT, 37))
        assertFalse(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.SHIZUKU, 37))
    }
}
