package io.nekohasekai.sfa.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

class ApkVerificationException(message: String) : IllegalStateException(message)

/**
 * Verifies that a cached/downloaded APK really is the offered update for this installed app before
 * any installer commits it: package name, version code, signing certificate lineage and the ABI
 * payload the release asset name promises. The SHA-256 / size identity is checked separately by
 * [UpdateApkCache].
 */
object ApkArchiveVerifier {
    private fun archiveFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    fun apkContainsAbi(apkFile: File, abi: String): Boolean = runCatching {
        ZipFile(apkFile).use { zip -> zip.getEntry("lib/$abi/libbox.so") != null }
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun archiveInfo(pm: PackageManager, apkFile: File): ArchiveInfo? {
        val info = pm.getPackageArchiveInfo(apkFile.absolutePath, archiveFlags()) ?: return null
        val versionCode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                info.versionCode.toLong()
            }
        val signers =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                info.signatures
            }
        val digests = signers?.mapNotNull { it?.toByteArray()?.let(::sha256Hex) }?.toSet().orEmpty()
        return ArchiveInfo(info.packageName.orEmpty(), versionCode, digests)
    }

    @Suppress("DEPRECATION")
    private fun installedSignerDigests(pm: PackageManager, packageName: String): Set<String> {
        val info = pm.getPackageInfo(packageName, archiveFlags())
        val signers =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signing = info.signingInfo ?: return emptySet()
                if (signing.hasMultipleSigners()) {
                    signing.apkContentsSigners
                } else {
                    // A rotated signing key keeps the old certificate in the history; an update
                    // signed by a certificate that never signed this app is rejected.
                    signing.signingCertificateHistory
                }
            } else {
                info.signatures
            }
        return signers?.mapNotNull { it?.toByteArray()?.let(::sha256Hex) }?.toSet().orEmpty()
    }

    fun verifyUpdateApk(context: Context, apkFile: File, info: UpdateInfo) {
        val pm = context.packageManager
        val archive =
            archiveInfo(pm, apkFile)
                ?: throw ApkVerificationException("Downloaded file is not a readable APK")
        if (archive.packageName != context.packageName) {
            throw ApkVerificationException(
                "APK package ${archive.packageName} does not match ${context.packageName}",
            )
        }
        if (archive.versionCode != info.versionCode.toLong()) {
            throw ApkVerificationException(
                "APK version ${archive.versionCode} does not match offered version ${info.versionCode}",
            )
        }
        if (archive.signerDigests.isEmpty()) {
            throw ApkVerificationException("APK has no signing certificate")
        }
        val trusted = installedSignerDigests(pm, context.packageName)
        if (trusted.isEmpty() || archive.signerDigests.any { it !in trusted }) {
            throw ApkVerificationException("APK is not signed by the installed app's signing certificate")
        }
        val expectedAbi = UpdateApkCache.assetAbi(info.downloadUrl)
        if (expectedAbi != null) {
            if (!apkContainsAbi(apkFile, expectedAbi)) {
                throw ApkVerificationException("APK does not contain libbox.so for $expectedAbi")
            }
        } else if (Build.SUPPORTED_ABIS.none { abi ->
                abi in UpdateAssetSelection.SHIPPED_ABIS && apkContainsAbi(apkFile, abi)
            }
        ) {
            throw ApkVerificationException("APK does not contain a kernel library for this device ABI")
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private data class ArchiveInfo(
        val packageName: String,
        val versionCode: Long,
        val signerDigests: Set<String>,
    )
}
