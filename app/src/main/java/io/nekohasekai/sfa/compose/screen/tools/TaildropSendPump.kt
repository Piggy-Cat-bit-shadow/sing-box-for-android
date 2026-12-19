package io.nekohasekai.sfa.compose.screen.tools

import java.io.InputStream
import kotlinx.coroutines.CancellationException

internal suspend fun pumpTaildropSend(
    sources: List<() -> InputStream>,
    writeChunk: (ByteArray) -> Unit,
    finishFile: () -> Unit,
    awaitFinish: suspend () -> String,
    chunkSize: Int,
): String {
    for (source in sources) {
        val sendFailed = source().use { input -> writeTaildropFile(input, writeChunk, finishFile, chunkSize) }
        if (sendFailed) break
    }
    return awaitFinish()
}

/** Returns true when the stream rejected a write/chunk-complete; local read failures throw. */
private fun writeTaildropFile(
    input: InputStream,
    writeChunk: (ByteArray) -> Unit,
    finishFile: () -> Unit,
    chunkSize: Int,
): Boolean {
        var reachedEnd = false
    while (!reachedEnd) {
        val chunk = ByteArray(chunkSize)
        var filled = 0
        while (filled < chunkSize) {
            val read = input.read(chunk, filled, chunkSize - filled)
            if (read < 0) {
                reachedEnd = true
                break
            }
            filled += read
        }
        if (filled > 0) {
            try {
                writeChunk(if (filled == chunkSize) chunk else chunk.copyOf(filled))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return true
            }
        }
    }
    return try {
        finishFile()
        false
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        true
    }
}
