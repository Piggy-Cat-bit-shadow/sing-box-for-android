package io.nekohasekai.sfa.bg

import io.nekohasekai.libbox.PlatformAutoRedirectPreparer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * The explicit Android Root preparation the kernel asks for before it closes a healthy instance.
 *
 * The return value is the closed vocabulary in libbox's PlatformAutoRedirectPreparer:
 * 0 ready, 1 no Root service, 2 authorization refused, 3 timeout, 4 Root service disconnected,
 * 5 could not confirm. A non-ready result must be an error the daemon reports while retaining the
 * running instance; it is never a reason to fall back to the process-internal redirect.
 *
 * The budget covers su and the RootService bind together. The caller is the daemon's preparation
 * thread, not the main thread; runBlocking here is deliberate and bounded.
 */
object RootAutoRedirectPreparer : PlatformAutoRedirectPreparer {
    const val READY = 0
    const val NO_ROOT = 1
    const val DENIED = 2
    const val TIMEOUT = 3
    const val BINDER_DISCONNECTED = 4
    const val UNKNOWN = 5

    private const val PREPARE_TIMEOUT_MS = 10_000L

    // One preparation at a time. A slow su round trip must not be raced by the next apply or by
    // the async root probe; the kernel's token already rejects a stale answer, but overlapping
    // platform calls are still a real cost and a real source of interleaving.
    private val prepareMutex = Mutex()

    override fun prepareAutoRedirect(): Int = runBlocking(Dispatchers.IO) {
        // The budget covers both queuing behind an earlier preparation and the su/bind work. It
        // must not start after the mutex is acquired, or a queued request could wait minutes.
        val result = withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
            prepareMutex.withLock {
                fun fail(code: Int): Int {
                    // A rejected preparation must not pin the old epoch: the next apply has to be
                    // free to bind the current session.
                    RootClient.clearAutoRedirectPrepared()
                    return code
                }
                val rootAvailable = try {
                    RootClient.checkRootAvailable()
                } catch (_: Exception) {
                    return@withLock fail(UNKNOWN)
                }
                if (!rootAvailable) {
                    return@withLock fail(NO_ROOT)
                }
                // Recheck must verify the session the FIRST call saved, not silently adopt a
                // session that replaced it between Prepare and Recheck.
                val expectedEpoch = RootClient.preparedAutoRedirectEpoch()
                if (!preparationSessionMatches(expectedEpoch, RootClient.currentConnectionEpoch())) {
                    return@withLock fail(BINDER_DISCONNECTED)
                }
                val service = try {
                    RootClient.bindService()
                } catch (e: IOException) {
                    return@withLock fail(when {
                        e.message?.contains("permission", ignoreCase = true) == true -> DENIED
                        e.message?.contains("binder", ignoreCase = true) == true -> BINDER_DISCONNECTED
                        else -> UNKNOWN
                    })
                } catch (_: SecurityException) {
                    return@withLock fail(DENIED)
                } catch (_: Exception) {
                    return@withLock fail(UNKNOWN)
                }
                // A Binder that died or was replaced while the bind returned is not a ready
                // capability. The second (recheck) call must see the exact same session it
                // prepared; a replacement is a failure, never a silent re-bind.
                if (!RootClient.isServiceConnected()) {
                    return@withLock fail(BINDER_DISCONNECTED)
                }
                val epochAfterBind = RootClient.currentConnectionEpoch()
                if (!preparationSessionMatches(expectedEpoch, epochAfterBind)) {
                    return@withLock fail(BINDER_DISCONNECTED)
                }
                // A fresh apply (expectedEpoch == 0) may legitimately bind after the previous
                // session was disconnected: the disconnect advanced the epoch and this bind
                // advanced it again. Only a recheck of an existing credential is pinned to the
                // exact session A it prepared.
                RootClient.markAutoRedirectPrepared(epochAfterBind, service)
                READY
            }
        }
        result ?: run {
            RootClient.clearAutoRedirectPrepared()
            TIMEOUT
        }
    }
}

/**
 * The first preparation may create the session; every later recheck must see that exact session.
 * A session that replaced it between the two calls is a failure, not a new credential.
 */
internal fun preparationSessionMatches(expectedEpoch: Long, currentEpoch: Long): Boolean =
    expectedEpoch == 0L || expectedEpoch == currentEpoch
