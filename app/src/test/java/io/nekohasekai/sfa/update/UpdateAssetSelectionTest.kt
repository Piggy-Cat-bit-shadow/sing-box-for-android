package io.nekohasekai.sfa.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The release selection rules, with the negative controls the plan calls for: API 23 and below must
 * select nothing (the legacy line is not shipped this round), an ABI the release does not carry must
 * not fall through to another architecture, and a release without valid metadata must not select an
 * artifact it cannot install as an update.
 */
class UpdateAssetSelectionTest {
    private val release =
        listOf(
            "JiejieBox-0.1.60-arm64-v8a.apk",
            "JiejieBox-0.1.60-x86_64.apk",
            "JiejieBox-0.1.60-universal.apk",
            "JiejieBox-0.1.60-play-arm64-v8a.apk",
            "JiejieBox-0.1.60-legacy-android-5-arm64-v8a.apk",
            "JiejieBox-version-metadata.json",
        )

    private fun select(
        abis: List<String> = listOf("arm64-v8a"),
        sdkInt: Int = 34,
        versionCode: Int = 748,
        assets: List<String> = release,
    ) = UpdateAssetSelection.select(assets, abis, sdkInt, versionCode)

    @Test
    fun anArm64DeviceGetsTheArm64Apk() {
        assertEquals("JiejieBox-0.1.60-arm64-v8a.apk", select(abis = listOf("arm64-v8a")))
    }

    @Test
    fun theVariantNamesAreMatchedRegardlessOfCase() {
        // The flavor is `otherLegacy`, so the asset is `...-otherLegacy-arm64-v8a.apk`. The previous
        // predicate tested `contains("legacy")`, which does not match that spelling: an API 21
        // legacy artifact would have been offered to an API 24+ arm64 device as a regular update.
        // The old test only used the lowercase `legacy-android-5` form, so it could not tell.
        val mixedCase =
            listOf(
                "JiejieBox-0.1.60-otherLegacy-arm64-v8a.apk",
                "JiejieBox-0.1.60-other-arm64-v8a.apk",
            )
        assertEquals(
            "JiejieBox-0.1.60-other-arm64-v8a.apk",
            select(assets = mixedCase),
        )
        // A release that carries ONLY the legacy artifact selects nothing, instead of the legacy APK.
        assertNull(select(assets = listOf("JiejieBox-0.1.60-otherLegacy-arm64-v8a.apk")))
        // Play assets are excluded by the same case-insensitive rule.
        assertNull(select(assets = listOf("JiejieBox-0.1.60-Play-arm64-v8a.apk")))
    }

    @Test
    fun aDeviceWhosePrimaryAbiHasNoKernelIsNeverGivenAnotherArchitecture() {
        // The kernel AAR ships ONE jni/<abi>/libbox.so (arm64-v8a today), so only the device's
        // PRIMARY ABI decides. An x86_64 emulator advertises arm64-v8a through binary translation;
        // measured, the arm64 APK installs there and the Go core dies inside libbox.so on first
        // launch - so falling through to arm64 would be worse than offering nothing.
        assertNull(select(abis = listOf("x86_64")))
        assertNull(select(abis = listOf("x86_64", "arm64-v8a")))
        assertNull(select(abis = listOf("armeabi-v7a", "arm64-v8a")))
        assertEquals(
            "JiejieBox-0.1.60-arm64-v8a.apk",
            select(abis = listOf("arm64-v8a", "armeabi-v7a")),
        )
    }

    @Test
    fun theDevicesPreferredAbiWinsAmongTheShippedOnes() {
        assertEquals(
            "JiejieBox-0.1.60-arm64-v8a.apk",
            select(abis = listOf("arm64-v8a", "armeabi-v7a")),
        )
    }

    @Test
    fun api23IsANegativeControlNotALegacyTrack() {
        assertNull(select(sdkInt = 23))
        assertNull(select(sdkInt = 21))
        assertEquals("JiejieBox-0.1.60-arm64-v8a.apk", select(sdkInt = 24))
    }

    @Test
    fun anAbiTheReleaseDoesNotCarrySelectsNothing() {
        assertNull(select(abis = listOf("armeabi-v7a")))
        assertNull(select(abis = listOf("x86")))
    }

    @Test
    fun aDeviceWithNoPublishedAbiDoesNotFallBackToAnotherArchitectureOrToTheUniversalApk() {
        // The universal APK merges the Java libraries of every ABI, but the kernel packages ONE
        // libbox.so per AAR - so a universal APK built from the arm64 AAR carries no x86_64 core.
        // Offering it would install and then fail to load libbox.
        val assets = listOf("JiejieBox-0.1.60-arm64-v8a.apk", "JiejieBox-0.1.60-universal.apk")
        assertNull(select(abis = listOf("riscv64"), assets = assets))
        assertNull(select(abis = listOf("riscv64")))
    }

    @Test
    fun thePlayFlavorAndTheLegacyLineAreNeverSelected() {
        assertEquals("JiejieBox-0.1.60-arm64-v8a.apk", select(abis = listOf("arm64-v8a")))
        assertNull(select(abis = listOf("arm64-v8a"), assets = listOf("JiejieBox-0.1.60-play-arm64-v8a.apk")))
        assertNull(
            select(
                abis = listOf("arm64-v8a"),
                assets = listOf("JiejieBox-0.1.60-legacy-android-5-arm64-v8a.apk"),
            ),
        )
    }

    @Test
    fun aReleaseWithoutMetadataSelectsNothing() {
        assertNull(select(versionCode = 0))
    }

    @Test
    fun anEmptyReleaseSelectsNothing() {
        assertNull(select(assets = emptyList()))
    }
}
