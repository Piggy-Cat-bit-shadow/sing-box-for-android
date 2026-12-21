package io.nekohasekai.sfa.update

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * U-07 cache identity matrix. The old rule was `exists() && length() > 0`, which accepted the
 * complete-but-old 0.1.65 APK for the offered 0.1.66 update. These tests exercise the real
 * [UpdateApkCache] file format on a temporary directory.
 */
class UpdateApkCacheTest {
    private lateinit var baseDir: File
    private val packageName = "io.github.piggycatbitshadow.jiejiebox"

    private val oldInfo = UpdateInfo(
        versionCode = 753,
        versionName = "0.1.65",
        downloadUrl = "https://example.invalid/JiejieBox-0.1.65-arm64-v8a.apk",
        releaseUrl = "https://example.invalid/release/753",
        releaseNotes = null,
        isPrerelease = false,
        fileSize = 32L,
    )
    private val newInfo = UpdateInfo(
        versionCode = 754,
        versionName = "0.1.66",
        downloadUrl = "https://example.invalid/JiejieBox-0.1.66-arm64-v8a.apk",
        releaseUrl = "https://example.invalid/release/754",
        releaseNotes = null,
        isPrerelease = false,
        fileSize = 48L,
    )

    private val oldBytes = ByteArray(32) { 0x11 }
    private val newBytes = ByteArray(48) { 0x22 }

    @Before
    fun setUp() {
        baseDir = Files.createTempDirectory("sfa-update-cache-test").toFile()
    }

    @After
    fun tearDown() {
        baseDir.deleteRecursively()
    }

    private fun writeCompleted(info: UpdateInfo, bytes: ByteArray, pkg: String = packageName): File {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        val part = File(dir, UpdateApkCache.PART_NAME)
        part.writeBytes(bytes)
        val finalFile = File(dir, UpdateApkCache.FILE_NAME)
        val identity = UpdateApkCache.identityFor(
            info,
            pkg,
            UpdateApkCache.assetAbi(info.downloadUrl),
            bytes.size.toLong(),
            UpdateApkCache.sha256(part),
        )
        UpdateApkCache.writeCompleted(part, finalFile, identity)
        return finalFile
    }

    private fun validate(
        file: File,
        info: UpdateInfo,
        pkg: String = packageName,
        abi: String? = UpdateApkCache.assetAbi(info.downloadUrl),
    ) = UpdateApkCache.validateCachedApk(file, info, pkg, abi)

    @Test
    fun oldVersionCacheIsRejectedForTheNewOfferAndReplacedAfterANewCompleteDownload() {
        val file = writeCompleted(oldInfo, oldBytes)
        // exists() && length() > 0 is exactly what the legacy rule accepted.
        assertEquals(32L, file.length())
        assertNull("0.1.65 cache must never validate as the 0.1.66 asset", validate(file, newInfo))
        val staleIdentity = UpdateApkCache.readIdentity(file)
        assertNotNull(staleIdentity)
        assertEquals(753, staleIdentity!!.versionCode)

        // A fresh complete 0.1.66 download at the same path validates as the new asset.
        writeCompleted(newInfo, newBytes)
        val fresh = validate(file, newInfo)
        assertNotNull(fresh)
        assertEquals(754, fresh!!.versionCode)
        assertEquals("0.1.66", fresh.versionName)
        assertNull(validate(file, oldInfo))
    }

    @Test
    fun sameAssetRetryReusesTheCompleteIdenticalApk() {
        val file = writeCompleted(newInfo, newBytes)
        val first = validate(file, newInfo)
        val second = validate(file, newInfo)
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(first, second)
        assertEquals(48L, file.length())
        assertEquals(UpdateApkCache.sha256(file), second!!.sha256)
        // The retry path did not need to change the bytes.
        assertEquals(0x22.toByte(), file.readBytes().first())
    }

    @Test
    fun partialDownloadIsNeverTreatedAsComplete() {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        File(dir, UpdateApkCache.PART_NAME).writeBytes(newBytes.copyOf(20))
        val finalFile = File(dir, UpdateApkCache.FILE_NAME)
        assertNull("only a .part file exists", validate(finalFile, newInfo))

        // A complete file later truncated (interrupted) no longer matches its identity.
        writeCompleted(newInfo, newBytes)
        finalFile.writeBytes(newBytes.copyOf(20))
        assertNull("truncated file with stale sidecar", validate(finalFile, newInfo))
    }

    @Test
    fun aFileWithoutIdentitySidecarIsRejectedEvenIfItLooksLikeAnApk() {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        val finalFile = File(dir, UpdateApkCache.FILE_NAME)
        finalFile.writeBytes(newBytes)
        assertNull(validate(finalFile, newInfo))
    }

    @Test
    fun crashBetweenApkMoveAndIdentityWriteLeavesTheOldIdentityInvalid() {
        val file = writeCompleted(oldInfo, oldBytes)
        // Simulate replacing the APK bytes first, before the sidecar is written.
        file.writeBytes(newBytes)
        assertNull("new bytes + old identity must not be reusable", validate(file, newInfo))
        assertNull(validate(file, oldInfo))
    }

    @Test
    fun wrongPackageWrongAbiWrongSizeAndWrongDigestAreRejected() {
        val file = writeCompleted(newInfo, newBytes)
        assertNull(validate(file, newInfo, pkg = "io.example.other"))
        assertNull(validate(file, newInfo, abi = "x86_64"))
        assertNull(validate(file, newInfo.copy(fileSize = 49L)))
        assertNull(validate(file, newInfo.copy(downloadUrl = newInfo.downloadUrl + "?changed=1")))
        // Change the bytes while keeping the identity: SHA-256 catches it.
        val changed = newBytes.copyOf()
        changed[0] = 0x23
        file.writeBytes(changed)
        assertNull(validate(file, newInfo))
    }

    @Test
    fun declaredSizeMismatchIsRejectedEvenWhenTheIdentityWasBuiltFromTheShortFile() {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        val file = File(dir, UpdateApkCache.FILE_NAME)
        file.writeBytes(newBytes.copyOf(40))
        val identity = UpdateApkCache.identityFor(
            newInfo,
            packageName,
            "arm64-v8a",
            40L,
            UpdateApkCache.sha256(file),
        )
        UpdateApkCache.writeIdentity(file, identity)
        assertNull(validate(file, newInfo))
    }

    @Test
    fun assetAbiComesFromThePublishedFileName() {
        assertEquals(
            "arm64-v8a",
            UpdateApkCache.assetAbi("https://github.com/x/releases/download/v0.1.66/JiejieBox-0.1.66-arm64-v8a.apk"),
        )
        assertEquals(
            "x86_64",
            UpdateApkCache.assetAbi("https://example.invalid/JiejieBox-0.1.66-x86_64.apk?download=1"),
        )
        assertNull(UpdateApkCache.assetAbi("https://example.invalid/JiejieBox-0.1.66-universal.apk"))
        assertNull(UpdateApkCache.assetAbi("https://example.invalid/latest.apk"))
    }

    @Test
    fun eachOperationHasItsOwnPartialAndArtifactFilesAndCleanupLeavesOtherFilesAlone() {
        val firstPart = UpdateApkCache.partFile(baseDir, "epoch-a-1")
        val secondPart = UpdateApkCache.partFile(baseDir, "epoch-b-1")
        val firstArtifact = UpdateApkCache.artifactFile(baseDir, "epoch-a-1")
        val secondArtifact = UpdateApkCache.artifactFile(baseDir, "epoch-b-1")
        assertNotEquals("same counter in two process epochs must not share a part", firstPart, secondPart)
        assertNotEquals(firstArtifact, secondArtifact)
        firstPart.parentFile.mkdirs()
        firstPart.writeBytes(ByteArray(10))
        secondPart.writeBytes(ByteArray(12))
        val legacy = File(UpdateApkCache.cacheDir(baseDir), UpdateApkCache.PART_NAME).apply {
            writeBytes(ByteArray(8))
        }
        val user = File(UpdateApkCache.artifactsDir(baseDir), "user-data.bin").apply { writeText("keep me") }

        UpdateApkCache.deletePartials(UpdateApkCache.cacheDir(baseDir))

        assertFalse("old operation's part is removed", firstPart.exists())
        assertFalse(secondPart.exists())
        assertFalse(legacy.exists())
        assertTrue("unrelated user data is never touched", user.exists())
        assertEquals("keep me", user.readText())
    }

    @Test
    fun publishedArtifactOfAnOldOperationIsNeverOverwrittenByTheNewOperation() {
        val newInfo2 = newInfo.copy(versionCode = 755, versionName = "0.1.67")
        val firstPart = UpdateApkCache.partFile(baseDir, "epoch-a-1").apply {
            parentFile.mkdirs()
            writeBytes(newBytes)
        }
        val firstArtifact = UpdateApkCache.artifactFile(baseDir, "epoch-a-1")
        UpdateApkCache.writeCompleted(
            firstPart,
            firstArtifact,
            UpdateApkCache.identityFor(newInfo, packageName, "arm64-v8a", 48L, UpdateApkCache.sha256(firstPart)),
        )

        val changed = newBytes.copyOf()
        changed[0] = 0x33
        val secondPart = UpdateApkCache.partFile(baseDir, "epoch-b-1").apply { writeBytes(changed) }
        val secondArtifact = UpdateApkCache.artifactFile(baseDir, "epoch-b-1")
        UpdateApkCache.writeCompleted(
            secondPart,
            secondArtifact,
            UpdateApkCache.identityFor(newInfo2, packageName, "arm64-v8a", 48L, UpdateApkCache.sha256(secondPart)),
        )

        assertEquals("the old artifact bytes are untouched", 0x22.toByte(), firstArtifact.readBytes().first())
        assertNotNull(validate(firstArtifact, newInfo))
        assertNotNull(validate(secondArtifact, newInfo2))
        assertNull(validate(firstArtifact, newInfo2))
        assertNull(validate(secondArtifact, newInfo))
    }

    @Test
    fun pruneRemovesOnlyOldOwnedArtifactsAndKeepsCurrentCachedAndUnrelatedData() {
        val artifacts = UpdateApkCache.artifactsDir(baseDir)
        artifacts.mkdirs()
        val oldId = "epoch-old-1"
        val currentId = "epoch-current-2"
        val cachedId = "epoch-cached-3"
        val oldArtifact = UpdateApkCache.artifactFile(baseDir, oldId).apply { writeBytes(newBytes) }
        val oldMeta = UpdateApkCache.metaFileFor(oldArtifact).apply { writeText("{}") }
        val oldMetaTmp = File(oldMeta.absolutePath + ".tmp").apply { writeText("tmp") }
        val oldPart = UpdateApkCache.partFile(baseDir, oldId).apply { writeBytes(ByteArray(8)) }
        val currentArtifact = UpdateApkCache.artifactFile(baseDir, currentId).apply { writeBytes(newBytes) }
        val currentMeta = UpdateApkCache.metaFileFor(currentArtifact).apply { writeText("{}") }
        val currentPart = UpdateApkCache.partFile(baseDir, currentId).apply { writeBytes(ByteArray(9)) }
        val cachedArtifact = UpdateApkCache.artifactFile(baseDir, cachedId).apply { writeBytes(newBytes) }
        val cachedMeta = UpdateApkCache.metaFileFor(cachedArtifact).apply { writeText("{}") }
        val userFile = File(artifacts, "user-data.bin").apply { writeText("keep me") }
        val legacyFile = File(UpdateApkCache.cacheDir(baseDir), UpdateApkCache.FILE_NAME).apply { writeText("legacy") }

        val deleted = UpdateApkCache.pruneArtifacts(
            baseDir,
            keepOperationIds = setOf(currentId),
            keepPaths = setOf(cachedArtifact.absolutePath),
        )

        assertFalse(oldArtifact.exists())
        assertFalse(oldMeta.exists())
        assertFalse(oldMetaTmp.exists())
        assertFalse(oldPart.exists())
        assertTrue(deleted.contains(oldArtifact.name))
        assertTrue(currentArtifact.exists())
        assertTrue(currentMeta.exists())
        assertTrue(currentPart.exists())
        assertTrue("validated cached path APK is kept", cachedArtifact.exists())
        assertTrue("validated cached path sidecar is kept", cachedMeta.exists())
        assertTrue("unrelated artifact-directory data is kept", userFile.exists())
        assertEquals("keep me", userFile.readText())
        assertTrue("legacy updates/update.apk is never touched by prune", legacyFile.exists())
    }

    @Test
    fun identityListsTheAssetFactsThatTheOfferMustMatch() {
        val identity = UpdateApkCache.identityFor(newInfo, packageName, "arm64-v8a", 48L, "ab".repeat(32))
        assertEquals(754, identity.versionCode)
        assertEquals("0.1.66", identity.versionName)
        assertEquals(newInfo.downloadUrl, identity.downloadUrl)
        assertEquals(48L, identity.declaredSize)
        assertEquals(packageName, identity.packageName)
        assertEquals("arm64-v8a", identity.abi)
        assertEquals(48L, identity.length)
        assertEquals(64, identity.sha256.length)
    }
}
