package io.nekohasekai.sfa.vendor

import io.nekohasekai.libbox.newHTTPClient
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.update.UpdateApkCache
import io.nekohasekai.sfa.update.UpdateInfo
import io.nekohasekai.sfa.update.UpdateState
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException

class ApkDownloader : Closeable {
    private val client = checkNotNull(newHTTPClient()).apply {
        modernTLS()
        keepAlive()
    }

    /**
     * Downloads [info] to a `.part` file, checks the declared size, computes the SHA-256 identity and
     * only then atomically moves it to `update.apk` with its identity sidecar. It deliberately does
     * not register the file in [UpdateState.cachedApkFile]: the caller verifies the archive
     * (package/version/signature/ABI) before making it reusable.
     */
    suspend fun download(info: UpdateInfo, operationId: Long): File = withContext(Dispatchers.IO) {
        val cacheDir = UpdateApkCache.cacheDir(Application.application.cacheDir)
        if (!cacheDir.isDirectory && !cacheDir.mkdirs()) {
            throw IOException("Unable to create update cache directory")
        }
        UpdateApkCache.deletePartials(cacheDir)
        // Per-operation part file: a cancelled old coroutine's catch/finally only ever deletes its
        // own partial file and can never remove the new attempt's .part.
        val partFile = File(cacheDir, UpdateApkCache.partFileName(operationId))
        val apkFile = File(cacheDir, UpdateApkCache.FILE_NAME)

        try {
            checkNotNull(client.newRequest()).use { request ->
                request.setUserAgent(HTTPClient.userAgent)
                request.setURL(info.downloadUrl)
                checkNotNull(request.execute()).use { response ->
                    response.writeToWithProgress(partFile.absolutePath) { progress, total ->
                        if (!UpdateState.isCurrentOperation(operationId)) {
                            throw CancellationException("Update download cancelled (operation $operationId is stale)")
                        }
                        UpdateState.downloadProgress.value =
                            if (total > 0) progress.toFloat() / total.toFloat() else null
                    }
                }
            }

            if (!UpdateState.isCurrentOperation(operationId)) {
                throw CancellationException("Update download cancelled before completion")
            }
            val length = partFile.length()
            if (length <= 0) {
                throw IOException("Download failed: empty file")
            }
            if (info.fileSize > 0 && length != info.fileSize) {
                throw IOException("Download incomplete: got $length of ${info.fileSize} bytes")
            }
            val identity = UpdateApkCache.identityFor(
                info = info,
                packageName = BuildConfig.APPLICATION_ID,
                abi = UpdateApkCache.assetAbi(info.downloadUrl),
                length = length,
                sha256 = UpdateApkCache.sha256(partFile),
            )
            UpdateApkCache.writeCompleted(partFile, apkFile, identity)
            apkFile
        } catch (e: Throwable) {
            // Only our own partial download is removed; other cache files are left alone.
            partFile.delete()
            throw e
        }
    }

    override fun close() {
        client.use { it.goClose() }
    }
}
