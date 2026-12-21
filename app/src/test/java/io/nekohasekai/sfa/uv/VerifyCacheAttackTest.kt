package io.nekohasekai.sfa.uv

import io.nekohasekai.sfa.update.UpdateApkCache
import io.nekohasekai.sfa.update.UpdateInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** u-verify extra cache attacks beyond the lane's own matrix. */
class VerifyCacheAttackTest {
    private lateinit var baseDir: File
    private val pkg = "io.github.piggycatbitshadow.jiejiebox"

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

    @Before
    fun setUp() {
        baseDir = Files.createTempDirectory("uv-cache-attack").toFile()
    }

    @After
    fun tearDown() {
        baseDir.deleteRecursively()
    }

    private fun write(info: UpdateInfo, bytes: ByteArray, declaredLength: Long? = null): File {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        val part = File(dir, UpdateApkCache.PART_NAME)
        part.writeBytes(bytes)
        val finalFile = File(dir, UpdateApkCache.FILE_NAME)
        val identity = UpdateApkCache.identityFor(
            info,
            pkg,
            UpdateApkCache.assetAbi(info.downloadUrl),
            declaredLength ?: bytes.size.toLong(),
            UpdateApkCache.sha256(part),
        )
        UpdateApkCache.writeCompleted(part, finalFile, identity)
        return finalFile
    }

    @Test
    fun old065CompleteFileIsRejectedForNewAndPointerCannotBeReusedEvenWithSameLength() {
        // Make the old and new files the same length so only the identity separates them.
        val a = ByteArray(48) { 0x11 }
        val b = ByteArray(48) { 0x22 }
        val oldFile = write(oldInfo.copy(fileSize = 48L), a)
        assertNull(UpdateApkCache.validateCachedApk(oldFile, newInfo, pkg, "arm64-v8a"))
        // Simulate what UpdateState.setUpdate(newInfo) does: metadata must disagree.
        assertFalse(UpdateApkCache.matchesMetadata(oldFile, newInfo, pkg, "arm64-v8a"))
        // A fresh valid write at the same path fully replaces the old identity.
        val newFile = write(newInfo, b)
        val identity = UpdateApkCache.validateCachedApk(newFile, newInfo, pkg, "arm64-v8a")
        assertNotNull(identity)
        assertEquals("0.1.66", identity!!.versionName)
        assertEquals(754, identity.versionCode)
        assertEquals(UpdateApkCache.sha256(newFile), identity.sha256)
    }

    @Test
    fun sameVersionDifferentUrlOrVersionNameOrAbiOrPackageDoesNotMatch() {
        val file = write(newInfo, ByteArray(48) { 0x22 })
        assertNotNull(UpdateApkCache.validateCachedApk(file, newInfo, pkg, "arm64-v8a"))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo.copy(downloadUrl = newInfo.downloadUrl + "?v=2"), pkg, "arm64-v8a"))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo.copy(versionName = "0.1.66b"), pkg, "arm64-v8a"))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo.copy(fileSize = 49L), pkg, "arm64-v8a"))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo, pkg, "x86_64"))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo, pkg, null))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo, "other.pkg", "arm64-v8a"))
        // matchesMetadata is the cheap check used by UpdateState.setUpdate
        assertTrue(UpdateApkCache.matchesMetadata(file, newInfo, pkg, "arm64-v8a"))
        assertFalse(UpdateApkCache.matchesMetadata(file, newInfo.copy(downloadUrl = "https://example.invalid/other"), pkg, "arm64-v8a"))
    }

    @Test
    fun tamperedTryCounterValidatesAgainstTheOldIdentity() {
        val file = write(oldInfo, ByteArray(32) { 0x11 })
        val oldIdentity = UpdateApkCache.readIdentity(file)
        assertNotNull(oldIdentity)
        assertNotNull(UpdateApkCache.validateCachedApk(file, oldInfo, pkg, "arm64-v8a"))
        // Overwrite the bytes with a new-version-looking payload but keep the old sidecar.
        file.writeBytes(ByteArray(32) { 0x33 })
        assertNull(UpdateApkCache.validateCachedApk(file, oldInfo, pkg, "arm64-v8a"))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo, pkg, "arm64-v8a"))
        // Corrupt / truncate the sidecar itself.
        UpdateApkCache.metaFileFor(file).writeText("{not json")
        assertNull(UpdateApkCache.validateCachedApk(file, oldInfo, pkg, "arm64-v8a"))
        assertNull(UpdateApkCache.readIdentity(file))
    }

    @Test
    fun partFileAloneAndZeroDeclaredSizeStillNeedMatchingHash() {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        File(dir, UpdateApkCache.PART_NAME).writeBytes(ByteArray(48) { 0x22 })
        assertNull(UpdateApkCache.validateCachedApk(File(dir, UpdateApkCache.FILE_NAME), newInfo, pkg, "arm64-v8a"))
        // fileSize == 0 means "size unknown"; the SHA-256 and recorded length still bind the bytes.
        val zeroInfo = newInfo.copy(fileSize = 0L)
        val file = write(zeroInfo, ByteArray(48) { 0x22 })
        assertNotNull(UpdateApkCache.validateCachedApk(file, zeroInfo, pkg, "arm64-v8a"))
        file.writeBytes(ByteArray(47) { 0x22 })
        assertNull(UpdateApkCache.validateCachedApk(file, zeroInfo, pkg, "arm64-v8a"))
        val again = write(zeroInfo, ByteArray(48) { 0x22 })
        val bytes = again.readBytes()
        bytes[7] = 0x23
        again.writeBytes(bytes)
        assertNull(UpdateApkCache.validateCachedApk(again, zeroInfo, pkg, "arm64-v8a"))
    }

    @Test
    fun declaredLengthBiggerThanActualNeverValidates() {
        val dir = UpdateApkCache.cacheDir(baseDir)
        dir.mkdirs()
        val file = File(dir, UpdateApkCache.FILE_NAME)
        file.writeBytes(ByteArray(48) { 0x22 })
        val identity = UpdateApkCache.identityFor(
            newInfo, pkg, "arm64-v8a", 48L, UpdateApkCache.sha256(file),
        )
        // A lie in the identity.length field: valid SHA, wrong declared length.
        UpdateApkCache.writeIdentity(file, identity.copy(length = 49L))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo, pkg, "arm64-v8a"))
        UpdateApkCache.writeIdentity(file, identity.copy(length = 48L, sha256 = "0".repeat(64)))
        assertNull(UpdateApkCache.validateCachedApk(file, newInfo, pkg, "arm64-v8a"))
        UpdateApkCache.writeIdentity(file, identity.copy(sha256 = identity.sha256.uppercase()))
        assertNotNull("uppercase hex of the same digest is the same digest", UpdateApkCache.validateCachedApk(file, newInfo, pkg, "arm64-v8a"))
    }

    @Test
    fun assetAbiParsingTrickyUrls() {
        assertNull(UpdateApkCache.assetAbi("https://x.invalid/JiejieBox-0.1.66-arm64-v8a.apk.sha256"))
        assertNull(UpdateApkCache.assetAbi("https://x.invalid/JiejieBox-0.1.66-arm64-v8a"))
        assertNull(UpdateApkCache.assetAbi(""))
        // The parser deliberately requires the "-<abi>.apk" suffix (a bare file name gets null,
        // which makes the archive verifier fall back to "some shipped ABI the device supports").
        assertNull(UpdateApkCache.assetAbi("https://x.invalid/download/arm64-v8a.apk"))
        assertEquals("arm64-v8a", UpdateApkCache.assetAbi("https://x.invalid/download/JiejieBox-arm64-v8a.apk"))
        assertEquals("x86_64", UpdateApkCache.assetAbi("https://x.invalid/JiejieBox-0.1.66-x86_64.apk#frag"))
        assertNull(UpdateApkCache.assetAbi("https://x.invalid/arm64-v8a.apk?x=JiejieBox-x86_64.apk"))
    }
}
