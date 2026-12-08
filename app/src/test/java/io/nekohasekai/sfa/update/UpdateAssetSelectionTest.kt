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
    fun anX86_64DeviceGetsTheX86_64Apk() {
        assertEquals("JiejieBox-0.1.60-x86_64.apk", select(abis = listOf("x86_64")))
    }

    @Test
    fun theDevicesPreferredAbiWinsOverItsFallbackList() {
        assertEquals(
            "JiejieBox-0.1.60-x86_64.apk",
            select(abis = listOf("x86_64", "arm64-v8a")),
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
