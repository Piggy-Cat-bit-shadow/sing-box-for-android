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
     * Downloads [info] into this operation's own `.part` file and publishes it to this operation's
     * own artifact path (never a shared `update.apk`). It deliberately does not register the file
     * in [UpdateState.cachedApkFile]: the caller verifies the archive before reuse/commit.
     *
     * Old-operation safety: this function never deletes another operation's files. Publication
     * happens inside [UpdateState.publishIfCurrent] (atomic with Cancel); even a worker that
     * finishes late only ever writes its own unique path, which no new operation reads.
     */
    suspend fun download(info: UpdateInfo, operationId: String): File = withContext(Dispatchers.IO) {
        val baseCacheDir = Application.application.cacheDir
        val partFile = UpdateApkCache.partFile(baseCacheDir, operationId)
        val artifactFile = UpdateApkCache.artifactFile(baseCacheDir, operationId)
        val parent = partFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Unable to create update artifact directory")
        }
        partFile.delete() // only this operation's own stale partial file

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
            // Publish only if the same operation still owns the slot; Cancel wins atomically.
            val published = UpdateState.publishIfCurrent(operationId) {
                UpdateApkCache.writeCompleted(partFile, artifactFile, identity)
            }
            if (!published) {
                throw CancellationException("Update download cancelled at publish time (operation $operationId)")
            }
            artifactFile
        } catch (e: Throwable) {
            // Only this operation's own partial file is removed; other artifacts are left alone.
            partFile.delete()
            throw e
        }
    }

    override fun close() {
        client.use { it.goClose() }
    }
}
