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
        val candidates =
            assetNames.filter { name ->
                name.startsWith(ASSET_PREFIX) &&
                    name.endsWith(".apk") &&
                    !name.contains("-play-") &&
                    !name.contains("play") &&
                    !name.contains("legacy")
            }
        if (candidates.isEmpty()) return null
        for (abi in supportedAbis) {
            val exact = candidates.firstOrNull { it.endsWith("-$abi.apk") }
            if (exact != null) return exact
        }
        // No universal fallback, deliberately. The universal APK merges the Java libraries of every
        // ABI, but the kernel ships ONE libbox.so per AAR, so a universal APK built from the arm64
        // AAR has no x86_64 native library inside it: offering it to a device whose ABI is not
        // published would download an APK that installs and then fails to load the core. "Nothing
        // compatible is published" is the honest answer, and the caller shows the release page.
        return null
    }
}
