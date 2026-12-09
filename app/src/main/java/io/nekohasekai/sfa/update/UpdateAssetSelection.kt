package io.nekohasekai.sfa.update

/**
 * Which APK in a release belongs to this device.
 *
 * The rule used to be one boolean, `SDK_INT < 23`, plus a substring test for `legacy-android-5`,
 * applied with `find {}` over the release assets. That cannot express the shipping matrix: with one
 * APK per native ABI, the first asset that matched the legacy predicate could be any architecture,
 * so a correct-looking choice could still fail at install time on ABI, and an API 23 device was
 * classified as "not legacy" even though every non-legacy APK has `minSdk 24`.
 *
 * This is a pure function on purpose: the decision is the part that has to be testable without a
 * device, a network call or a release. [select] returns the asset NAME so the caller keeps the
 * download URL, and null means "nothing here can be installed" - which the caller renders as the
 * release page instead of an artifact for another architecture.
 */
object UpdateAssetSelection {
    /** The product floor. API 23 and below is a negative control, not a supported track. */
    const val MIN_SUPPORTED_API = 24

    /**
     * The ABIs whose APK actually contains a kernel.
     *
     * `app/build.gradle.kts` splits the APK into four ABIs plus a universal one, but the kernel is
     * packaged for two of them: arm64-v8a (the AAR dependency) and x86_64 (its `jni/x86_64/libbox.so`
     * extracted from a second AAR, because one AAR graph cannot carry two sets of libbox.* classes).
     * The other two ABIs build an APK with no `libbox.so` at all. An APK selected for an ABI with no
     * kernel would install and then fail to load the core, which is exactly the failure the ABI match
     * was supposed to prevent. ABI selection is therefore intersection with this set, not "the device
     * prefers it", and the universal APK stays excluded for the same reason.
     */
    val SHIPPED_ABIS = setOf("arm64-v8a", "x86_64")

    /** Product brand prefix of every APK this product publishes. */
    const val ASSET_PREFIX = "JiejieBox-"

    /**
     * Picks one asset name.
     *
     * @param assetNames names of the release's APK assets in the order the release lists them.
     * @param supportedAbis the device's ABI preference order, most preferred first.
     * @param sdkInt the device's API level.
     * @param versionCode the version code the release metadata declares; a release without valid
     *   metadata cannot be installed as an update, so it selects nothing.
     */
    fun select(
        assetNames: List<String>,
        supportedAbis: List<String>,
        sdkInt: Int,
        versionCode: Int,
    ): String? {
        if (sdkInt < MIN_SUPPORTED_API) return null
        if (versionCode <= 0) return null
        // Flavor exclusion is case-insensitive on purpose. The variants are `play`, `other` and
        // `otherLegacy` (see app/build.gradle.kts), and the asset naming follows the FLAVOR, so a
        // release carries `...-otherLegacy-arm64-v8a.apk`. A case-sensitive `contains("legacy")`
        // does not match that string, which would have offered an API 21 legacy artifact to an API
        // 24+ device as a regular update. The test that pinned the old behaviour used the lowercase
        // `legacy-android-5` spelling, so it could not see the difference.
        val candidates =
            assetNames.filter { name ->
                val normalized = name.lowercase()
                name.startsWith(ASSET_PREFIX) &&
                    name.endsWith(".apk") &&
                    !normalized.contains("play") &&
                    !normalized.contains("legacy")
            }
        if (candidates.isEmpty()) return null
        // Only the device's PRIMARY ABI is considered. Falling through to a lower-priority ABI would
        // pick the arm64 APK on an x86_64 emulator that advertises arm64-v8a through binary
        // translation - measured: that APK installs and the Go core dies inside libbox.so on the
        // first launch. "Nothing compatible" is the honest answer there.
        val primaryAbi = supportedAbis.firstOrNull() ?: return null
        if (primaryAbi !in SHIPPED_ABIS) return null
        // No universal fallback, deliberately. The universal APK merges the Java libraries of every
        // ABI, but the kernel ships ONE libbox.so per AAR, so a universal APK built from the arm64
        // AAR has no x86_64 native library inside it: offering it to a device whose ABI is not
        // published would download an APK that installs and then fails to load the core. "Nothing
        // compatible is published" is the honest answer, and the caller shows the release page.
        return candidates.firstOrNull { it.endsWith("-$primaryAbi.apk") }
    }
}
