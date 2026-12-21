package io.nekohasekai.sfa.uv

import io.nekohasekai.sfa.update.InstallCallbackPolicy
import io.nekohasekai.sfa.update.UpdateEntryPolicy
import io.nekohasekai.sfa.update.VersionRowClickAction
import io.nekohasekai.sfa.vendor.InstallBackendPolicy
import io.nekohasekai.sfa.vendor.InstallMethod
import io.nekohasekai.sfa.vendor.SystemInstallConfirmationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * u-verify independent attack tests. Pure JVM, no production code touched.
 *
 * The "legacy" oracle is a transcription of the baseline getConfiguredMethod() from 3bf73ae:
 * hook/xposed active -> ROOT, else silent ? valueOf(setting) : PACKAGE_INSTALLER.
 */
class VerifyPolicyAttackTest {

    private fun legacyConfiguredMethod(
        silent: Boolean,
        selected: String,
        hookActive: Boolean,
        xposedActive: Boolean,
    ): String {
        if (hookActive || xposedActive) return "ROOT"
        if (!silent) return "PACKAGE_INSTALLER"
        return when (selected) {
            "ROOT" -> "ROOT"
            "SHIZUKU" -> "SHIZUKU"
            "PACKAGE_INSTALLER" -> "PACKAGE_INSTALLER"
            else -> throw IllegalArgumentException("unknown InstallMethod: $selected")
        }
    }

    @Test
    fun fieldCounterexampleLegacyOracleSaysRootWhileNewPolicySaysSystemInstaller() {
        // 0.1.66 field case: Hook active, silent switch off.
        assertEquals("ROOT", legacyConfiguredMethod(false, "ROOT", hookActive = true, xposedActive = false))
        assertEquals(
            InstallMethod.PACKAGE_INSTALLER,
            InstallBackendPolicy.resolve(false, "ROOT", hookActive = true, xposedActive = false),
        )
        // The policy really does discriminate: the transcription and the new rule disagree here.
        assertNotEquals(
            legacyConfiguredMethod(false, "ROOT", hookActive = true, xposedActive = false),
            InstallBackendPolicy.resolve(false, "ROOT", hookActive = true, xposedActive = false).name,
        )
    }

    @Test
    fun exhaustiveMatrixIncludingWeirdSelectedValuesNeverEscalates() {
        val selectedValues = listOf(
            "PACKAGE_INSTALLER", "ROOT", "SHIZUKU", "", " ", "ROOT ", " ROOT", "root",
            "Shizuku", "PACKAGE_INSTALLER\u0000", "ROOT\n", "UNKNOWN", "XPOSED", "null",
        )
        var checked = 0
        for (silent in listOf(false, true)) {
            for (hook in listOf(false, true)) {
                for (xposed in listOf(false, true)) {
                    for (selected in selectedValues) {
                        val expected = if (!silent) {
                            InstallMethod.PACKAGE_INSTALLER
                        } else {
                            when (selected) {
                                "PACKAGE_INSTALLER" -> InstallMethod.PACKAGE_INSTALLER
                                "ROOT" -> InstallMethod.ROOT
                                "SHIZUKU" -> InstallMethod.SHIZUKU
                                else -> InstallMethod.PACKAGE_INSTALLER
                            }
                        }
                        assertEquals(
                            "silent=$silent hook=$hook xposed=$xposed selected=[$selected]",
                            expected,
                            InstallBackendPolicy.resolve(silent, selected, hook, xposed),
                        )
                        // Silent off is an unconditional invariant, independent of the other inputs.
                        if (!silent) {
                            assertEquals(
                                InstallMethod.PACKAGE_INSTALLER,
                                InstallBackendPolicy.resolve(silent, selected, hook, xposed),
                            )
                        }
                        checked++
                    }
                }
            }
        }
        assertEquals(2 * 2 * 2 * selectedValues.size, checked)
    }

    @Test
    fun confirmationPolicyAcrossApiBoundariesAndAllMethods() {
        val apis = listOf(19, 21, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 100)
        for (sdk in apis) {
            for (silent in listOf(false, true)) {
                for (method in InstallMethod.values()) {
                    val actual = SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(silent, method, sdk)
                    val expected = silent && method == InstallMethod.PACKAGE_INSTALLER && sdk >= 31
                    assertEquals("sdk=$sdk silent=$silent method=$method", expected, actual)
                }
            }
        }
        // Boundary: 30 is still the old API, 31 is Android 12.
        assertFalse(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 30))
        assertTrue(SystemInstallConfirmationPolicy.mayRequestWithoutUserAction(true, InstallMethod.PACKAGE_INSTALLER, 31))
    }

    @Test
    fun callbackClassificationCoversEveryStatusAndNeverTurnsFailureIntoSuccess() {
        assertEquals(-1, InstallCallbackPolicy.STATUS_PENDING_USER_ACTION)
        assertEquals(0, InstallCallbackPolicy.STATUS_SUCCESS)
        assertEquals(1, InstallCallbackPolicy.STATUS_FAILURE)
        assertEquals(3, InstallCallbackPolicy.STATUS_FAILURE_ABORTED)
        for (status in -100..100) {
            val outcome = InstallCallbackPolicy.classify(status, "m-$status")
            when (status) {
                -1 -> assertEquals(InstallCallbackPolicy.Outcome.PendingUserAction, outcome)
                0 -> assertEquals(InstallCallbackPolicy.Outcome.Success, outcome)
                3 -> assertEquals(InstallCallbackPolicy.Outcome.Cancelled, outcome)
                else -> {
                    assertTrue("status=$status -> $outcome", outcome is InstallCallbackPolicy.Outcome.Failed)
                    assertEquals("m-$status", (outcome as InstallCallbackPolicy.Outcome.Failed).message)
                }
            }
        }
        for (blank in listOf(null, "", " ", "\t\n")) {
            val outcome = InstallCallbackPolicy.classify(1, blank)
            assertTrue(outcome is InstallCallbackPolicy.Outcome.Failed)
            assertTrue((outcome as InstallCallbackPolicy.Outcome.Failed).message.isNotBlank())
        }
        // Unknown positive codes (e.g. 2 INSTALL_FAILED, 5 CONFLICT) are failures with the code.
        assertTrue(InstallCallbackPolicy.classify(2, null) is InstallCallbackPolicy.Outcome.Failed)
        assertTrue(InstallCallbackPolicy.classify(7, "conflict") is InstallCallbackPolicy.Outcome.Failed)
    }

    @Test
    fun versionRowNeedsBothTheFlagAndThePayload() {
        assertEquals(
            VersionRowClickAction.OPEN_UPDATE_AVAILABLE_DIALOG,
            UpdateEntryPolicy.onVersionRowClick(hasUpdate = true, hasUpdateInfo = true),
        )
        for (hasUpdate in listOf(false, true)) {
            for (hasInfo in listOf(false, true)) {
                if (hasUpdate && hasInfo) continue
                assertEquals(
                    "hasUpdate=$hasUpdate hasInfo=$hasInfo",
                    VersionRowClickAction.NONE,
                    UpdateEntryPolicy.onVersionRowClick(hasUpdate, hasInfo),
                )
            }
        }
    }
}
