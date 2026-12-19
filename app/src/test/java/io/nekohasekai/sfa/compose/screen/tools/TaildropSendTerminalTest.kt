package io.nekohasekai.sfa.compose.screen.tools

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaildropSendTerminalTest {
    @Test
    fun sendFailureReturnsFirstAndServerTerminalIsPresentedOnceAfterBarrier() = runBlocking {
        val serverTerminal = CompletableDeferred<String>()
        val sendEntered = CompletableDeferred<Unit>()
        var awaits = 0
        val job = launch {
            val result = pumpTaildropSend(
                listOf({ ByteArrayInputStream("file".encodeToByteArray()) }),
                { sendEntered.complete(Unit); throw IOException("local Send EOF") },
                { throw AssertionError("finishFile must not follow a failed write") },
                { awaits++; serverTerminal.await() },
                chunkSize = 64,
            )
            assertEquals("server says permission denied", result)
        }
        sendEntered.await()
        assertFalse("local send failure must return before server terminal", job.isCompleted)
        assertEquals(1, awaits)
        serverTerminal.complete("server says permission denied")
        job.join()
        assertEquals(1, awaits)
    }

    @Test
    fun localReadFailureDoesNotWaitForServerTerminal() = runBlocking {
        val badInput = object : InputStream() {
            override fun read(): Int = throw IOException("local file vanished")
        }
        var awaited = false
        try {
            pumpTaildropSend(listOf({ badInput }), {}, {}, { awaited = true; awaitCancellation() },
                chunkSize = 64,
            )
            throw AssertionError("local read failure must propagate")
        } catch (e: IOException) {
            assertEquals("local file vanished", e.message)
        }
        assertFalse("a local file failure must not await a terminal the stream will not publish", awaited)
    }

    @Test
    fun activeCancellationWhileWaitingForServerTerminalIsNotLocalError() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var awaited = 0
        val job = launch {
            try {
                pumpTaildropSend(
                    listOf({ ByteArrayInputStream("file".encodeToByteArray()) }),
                    { throw IOException("local Send EOF") },
                    {},
                    { entered.complete(Unit); awaited++; awaitCancellation() },
                    chunkSize = 64,
                )
            } catch (_: CancellationException) {
                throw CancellationException("cancelled active wait")
            }
        }
        withTimeout(1000) { entered.await() }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, awaited)
    }
}
