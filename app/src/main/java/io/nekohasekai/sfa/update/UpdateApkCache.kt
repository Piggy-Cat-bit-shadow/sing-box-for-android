package io.nekohasekai.sfa.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Identity of the APK currently sitting in the update cache.
 *
 * The old check was `exists() && length() > 0`, so the complete 0.1.65 download (41,179,040 bytes)
 * was happily reused as the 0.1.66 payload. The identity binds the file to the version / URL /
 * declared asset size the offered update carries, this app's package name and the ABI encoded in the
 * asset name, plus the exact length and SHA-256 of the bytes that finished downloading. All of it is
 * written only after the download reached its final path from the `.part` file.
 */
@Serializable
data class CachedApkIdentity(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val declaredSize: Long,
    val packageName: String,
    val abi: String? = null,
    val length: Long,
    val sha256: String,
)

object UpdateApkCache {
    const val DIR_NAME = "updates"
    const val FILE_NAME = "update.apk"
    const val PART_NAME = "update.apk.part"
    const val META_SUFFIX = ".meta.json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun cacheDir(baseCacheDir: File): File = File(baseCacheDir, DIR_NAME)

    fun metaFileFor(apkFile: File): File = File(apkFile.parentFile, apkFile.name + META_SUFFIX)

    fun artifactsDir(baseCacheDir: File): File = File(cacheDir(baseCacheDir), "artifacts")

    private fun safeOperationName(operationId: String): String =
        operationId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /**
     * Every operation owns a unique final artifact path and a unique `.part` path. A completed
     * download publishes to its own file; no later download/cancel ever overwrites or deletes the
     * APK another operation is installing.
     */
    fun artifactFile(baseCacheDir: File, operationId: String): File =
        File(artifactsDir(baseCacheDir), "update-${safeOperationName(operationId)}.apk")

    fun partFile(baseCacheDir: File, operationId: String): File =
        File(artifactsDir(baseCacheDir), "update-${safeOperationName(operationId)}.apk.part")

    fun cacheKey(info: UpdateInfo): String =
        "${info.versionCode}|${info.versionName}|${info.downloadUrl}|${info.fileSize}"

    /** The ABI suffix of a release asset URL, or null when the name does not carry a shipped ABI. */
    fun assetAbi(url: String): String? {
        val path = url.substringBefore('#').substringBefore('?').substringAfterLast('/')
        return UpdateAssetSelection.SHIPPED_ABIS.firstOrNull { path.endsWith("-$it.apk") }
    }

    fun identityFor(
        info: UpdateInfo,
        packageName: String,
        abi: String?,
        length: Long,
        sha256: String,
    ): CachedApkIdentity = CachedApkIdentity(
        versionCode = info.versionCode,
        versionName = info.versionName,
        downloadUrl = info.downloadUrl,
        declaredSize = info.fileSize,
        packageName = packageName,
        abi = abi,
        length = length,
        sha256 = sha256,
    )

    fun matches(
        identity: CachedApkIdentity,
        info: UpdateInfo,
        packageName: String,
        abi: String?,
    ): Boolean = identity.versionCode == info.versionCode &&
        identity.versionName == info.versionName &&
        identity.downloadUrl == info.downloadUrl &&
        identity.declaredSize == info.fileSize &&
        identity.packageName == packageName &&
        identity.abi == abi

    fun readIdentity(apkFile: File): CachedApkIdentity? = runCatching {
        val meta = metaFileFor(apkFile)
        if (!meta.isFile) return null
        json.decodeFromString<CachedApkIdentity>(meta.readText())
    }.getOrNull()

    fun writeIdentity(apkFile: File, identity: CachedApkIdentity) {
        val meta = metaFileFor(apkFile)
        val temp = File(meta.parentFile, meta.name + ".tmp")
        temp.writeText(json.encodeToString(identity))
        moveReplacing(temp, meta)
    }

    /**
     * Cheap metadata check used when a newly offered update replaces the cached one: the pointer may
     * stay only while the identity still names the same asset. Does not hash the file.
     */
    fun matchesMetadata(
        apkFile: File,
        info: UpdateInfo,
        packageName: String,
        abi: String?,
    ): Boolean {
        if (!apkFile.isFile) return false
        val identity = readIdentity(apkFile) ?: return false
        if (!matches(identity, info, packageName, abi)) return false
        if (identity.length != apkFile.length()) return false
        if (info.fileSize > 0 && apkFile.length() != info.fileSize) return false
        return true
    }

    /** Full validation: identity, declared and actual length, and the SHA-256 of the bytes. */
    fun validateCachedApk(
        apkFile: File,
        info: UpdateInfo,
        packageName: String,
        abi: String?,
    ): CachedApkIdentity? {
        if (!apkFile.isFile) return null
        val length = apkFile.length()
        if (length <= 0) return null
        val identity = readIdentity(apkFile) ?: return null
        if (!matches(identity, info, packageName, abi)) return null
        if (identity.length != length) return null
        if (info.fileSize > 0 && length != info.fileSize) return null
        if (!identity.sha256.equals(sha256(apkFile), ignoreCase = true)) return null
        return identity
    }

    /**
     * Finalises a completed `.part` download. Only after the bytes are at their final path is the
     * identity sidecar written; a crash in between leaves an unidentifiable file that is rejected.
     */
    fun writeCompleted(partFile: File, finalFile: File, identity: CachedApkIdentity) {
        moveReplacing(partFile, finalFile)
        writeIdentity(finalFile, identity)
    }

    /**
     * Explicit housekeeping helper (NOT called when a download starts): removes the updater's own
     * partial files only - legacy generic `.part` names and per-operation `*.apk.part`. A running
     * download never invokes this, so an old operation can never delete a new operation's part.
     */
    fun deletePartials(cacheDirectory: File) {
        File(cacheDirectory, PART_NAME).delete()
        File(cacheDirectory, PART_NAME + META_SUFFIX).delete()
        File(cacheDirectory, PART_NAME + META_SUFFIX + ".tmp").delete()
        File(cacheDirectory, "artifacts").listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("update-") && file.name.endsWith(".apk.part")) {
                file.delete()
            }
        }
    }

    private fun isOwnArtifactFile(name: String): Boolean =
        name.startsWith("update-") && (
            name.endsWith(".apk") ||
                name.endsWith(".apk.part") ||
                name.endsWith(".apk.meta.json") ||
                name.endsWith(".apk.meta.json.tmp")
            )

    /**
     * Deletes only updater-owned artifacts/parts under `updates/artifacts` that are neither owned by
     * a kept operation id nor referenced by a kept path (the validated `Settings.cachedApkPath` and
     * the current operation). The legacy `updates/update.apk` and any unrelated cache file are never
     * touched. Returns the deleted file names for logging/tests.
     */
    fun pruneArtifacts(
        baseCacheDir: File,
        keepOperationIds: Set<String>,
        keepPaths: Set<String>,
    ): List<String> {
        val dir = artifactsDir(baseCacheDir)
        if (!dir.isDirectory) return emptyList()
        val keep = mutableSetOf<String>()
        for (operationId in keepOperationIds) {
            val artifact = artifactFile(baseCacheDir, operationId)
            val meta = metaFileFor(artifact)
            val part = partFile(baseCacheDir, operationId)
            keep += artifact.absolutePath
            keep += meta.absolutePath
            keep += meta.absolutePath + ".tmp"
            keep += part.absolutePath
        }
        for (path in keepPaths) {
            if (path.isBlank()) continue
            val file = File(path)
            keep += file.absolutePath
            keep += metaFileFor(file).absolutePath
        }
        val deleted = mutableListOf<String>()
        dir.listFiles()?.forEach { file ->
            if (file.isFile && isOwnArtifactFile(file.name) && file.absolutePath !in keep) {
                if (file.delete()) deleted += file.name
            }
        }
        return deleted
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun moveReplacing(source: File, target: File) {
        if (source.renameTo(target)) return
        // Rename replaces atomically on Android/Linux. On a Windows JVM (unit tests) the target must
        // be removed first; the fallback is only reached when the atomic move was not possible.
        if (target.exists() && !target.delete()) {
            throw java.io.IOException("Unable to replace $target")
        }
        if (!source.renameTo(target)) {
            throw java.io.IOException("Unable to move $source to $target")
        }
    }
}
