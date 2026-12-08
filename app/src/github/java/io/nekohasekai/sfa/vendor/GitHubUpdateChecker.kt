package io.nekohasekai.sfa.vendor

import android.os.Build
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.ktx.unwrap
import io.nekohasekai.sfa.update.UpdateInfo
import io.nekohasekai.sfa.update.UpdateTrack
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable

class GitHubUpdateChecker : Closeable {
    companion object {
        // JiejieBox releases ship the ACCOUNT's own artifacts: the kernel repository is the release
        // channel for the Android client (its release job stages the AARs AND the APKs), so pointing
        // this at SagerNet would offer the user an upstream build that is a different product.
        private const val RELEASES_URL = "https://api.github.com/repos/Piggy-Cat-bit-shadow/JiejieBox/releases"
        private const val METADATA_FILENAME = "JiejieBox-version-metadata.json"

        // Which APK asset belongs to this device. The release matrix is one APK per native ABI for
        // API 24+, and the asset name carries the ABI: "JiejieBox-<version>-<abi>.apk".
        //
        // The former rule was a single boolean (`SDK_INT < 23`) plus a substring test for
        // "legacy-android-5", which cannot express a two-ABI matrix at all: with four or five APKs
        // in one release, `find {}` returned whichever matched first, so an arm64 device could be
        // handed the armeabi-v7a or the x86_64 build and the install would fail on ABI, not on
        // version. API 23 is now simply below the product floor: it is a negative control, not a
        // track, because the legacy (API 21) line is not shipped this round.
        private const val MIN_SUPPORTED_API = 24
        private const val ASSET_PREFIX = "JiejieBox-"
    }

    private val client = Libbox.newHTTPClient().apply {
        modernTLS()
        keepAlive()
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun checkUpdate(track: UpdateTrack, githubToken: String): UpdateInfo? {
        val request = client.newRequest()
        request.setURL(
            when (track) {
                UpdateTrack.STABLE -> "$RELEASES_URL/latest"
                UpdateTrack.BETA -> "$RELEASES_URL?per_page=3"
            },
        )
        request.setHeader("Accept", "application/vnd.github+json")
        val token = githubToken.trim()
        if (token.isNotEmpty()) {
            request.setHeader("Authorization", "Bearer $token")
        }
        request.setUserAgent(HTTPClient.userAgent)
        val content = request.execute().content.unwrap
        val releases = when (track) {
            UpdateTrack.STABLE -> listOf(json.decodeFromString<GitHubRelease>(content))
            UpdateTrack.BETA -> json.decodeFromString<List<GitHubRelease>>(content)
        }
        val release = releases.filter { !it.draft }.reduceOrNull { best, candidate ->
            if (Libbox.compareSemver(candidate.version, best.version)) candidate else best
        } ?: return null
        if (!Libbox.compareSemver(release.version, BuildConfig.VERSION_NAME)) {
            return null
        }
        val metadata = downloadMetadata(release) ?: return null

        val apkAsset = selectAsset(release, metadata)

        return UpdateInfo(
            versionCode = metadata.versionCode,
            versionName = release.version,
            downloadUrl = apkAsset?.browserDownloadUrl ?: release.htmlUrl,
            releaseUrl = release.htmlUrl,
            releaseNotes = release.body,
            isPrerelease = release.prerelease,
            fileSize = apkAsset?.size ?: 0,
        )
    }

    /**
     * Picks the one APK this device can install, or null when the release does not carry it.
     *
     * A missing asset returns null so the caller falls back to the release page instead of handing
     * the user an artifact for another architecture. The decision is made on the device's supported
     * ABI list (most preferred first) and on the product floor, which is what makes an API 23 device
     * - and an ABI the release does not ship - a refusal rather than a wrong download.
     */
    private fun selectAsset(release: GitHubRelease, metadata: VersionMetadata): GitHubAsset? {
        if (Build.VERSION.SDK_INT < MIN_SUPPORTED_API) return null
        val supported = Build.SUPPORTED_ABIS.toList()
        val candidates =
            release.assets.filter { asset ->
                asset.name.startsWith(ASSET_PREFIX) &&
                    asset.name.endsWith(".apk") &&
                    !asset.name.contains("play") &&
                    !asset.name.contains("legacy") &&
                    metadata.versionCode > 0
            }
        if (candidates.isEmpty()) return null
        for (abi in supported) {
            val exact = candidates.firstOrNull { it.name.contains(abi) }
            if (exact != null) return exact
        }
        // The split-per-ABI release is the shipping shape; the universal APK is only a fallback for
        // a device whose preferred ABI is not listed separately.
        return candidates.firstOrNull { it.name.contains("universal") }
    }

    private fun downloadMetadata(release: GitHubRelease): VersionMetadata? {
        val metadataAsset = release.assets.find { it.name == METADATA_FILENAME }
            ?: return null

        val request = client.newRequest()
        request.setURL(metadataAsset.browserDownloadUrl)
        request.setUserAgent(HTTPClient.userAgent)

        val response = request.execute()
        val content = response.content.unwrap

        return json.decodeFromString<VersionMetadata>(content)
    }

    override fun close() {
        client.close()
    }

    @Serializable
    data class GitHubRelease(
        @SerialName("tag_name") val tagName: String = "",
        val name: String = "",
        val body: String? = null,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        @SerialName("html_url") val htmlUrl: String = "",
        val assets: List<GitHubAsset> = emptyList(),
    ) {
        val version: String get() = tagName.removePrefix("v")
    }

    @Serializable
    data class GitHubAsset(
        val name: String = "",
        @SerialName("browser_download_url") val browserDownloadUrl: String = "",
        val size: Long = 0,
    )

    @Serializable
    data class VersionMetadata(
        @SerialName("version_code") val versionCode: Int = 0,
    )
}
