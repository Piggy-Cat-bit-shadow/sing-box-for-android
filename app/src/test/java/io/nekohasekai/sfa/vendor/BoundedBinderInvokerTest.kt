package io.nekohasekai.sfa.vendor

import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.update.InstallJournal
import io.nekohasekai.sfa.update.InstallJournalPhase
import io.nekohasekai.sfa.update.InstallRecovery
import io.nekohasekai.sfa.update.UpdateInfo
import io.nekohasekai.sfa.update.UpdateState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * U-04/U-05 contrived blocking-Binder counterexample: the privileged `installPackage()` call is
 * modelled by a blocking lambda (fake backend). The caller must recover at the timeout even while
 * the backend thread is still blocked; a late result must not be auto-retried or touch a new op.
 */
class BoundedBinderInvokerTest {
    private lateinit var dir: File
    private lateinit var journalFile: File
    // The recovery policy clears a journal whose target is already installed; keep this fixture
    // ahead of the app version so a version bump does not silently change what this test covers.
    private val futureInfo = UpdateInfo(
        versionCode = BuildConfig.VERSION_CODE + 1,
        versionName = "test-next",
        downloadUrl = "https://example.invalid/JiejieBox-test-next-arm64-v8a.apk",
        releaseUrl = "https://example.invalid/r/test-next",
        releaseNotes = null,
        isPrerelease = false,
        fileSize = 48L,
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("sfa-blocking-binder-test").toFile()
        journalFile = File(dir, "install-journal.json")
        UpdateState.logSink = {}
        UpdateState.resetForTests(journalFile)
        UpdateState.sessionAbandoner = { true }
    }

    @After
    fun tearDown() {
        UpdateState.resetForTests(null)
        UpdateState.logSink = null
        dir.deleteRecursively()
    }

    @Test
    fun callerRecoversAtTimeoutWhileBinderThreadIsStillBlockedAndLateResultIsDiscarded() = runBlocking {
        val invoker = BoundedBinderInvoker(timeoutMs = 150, executor = Executors.newCachedThreadPool())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val commits = AtomicInteger(0)
        val old = async(Dispatchers.Default) {
            runCatching {
                invoker.invoke {
                    entered.countDown()
                    // Fake blocking Binder transaction: does not return until the test releases it.
                    release.await(10, TimeUnit.SECONDS)
                    commits.incrementAndGet()
                    "old-result"
                }
            }
        }
        assertTrue("fake binder call never started", entered.await(2, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val oldResult = withTimeout(3_000) { old.await() }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("expected InstallResultUnknownException", oldResult.exceptionOrNull() is InstallResultUnknownException)
        assertTrue("caller must recover while backend still blocked (took $elapsedMs ms)", elapsedMs < 2_000)
        assertEquals("the blocked fake commit has not completed", 0, commits.get())

        // A new explicit attempt gets a fresh token and is not blocked by the old worker thread.
        val fresh = withTimeout(2_000) { invoker.invoke { "fresh-result" } }
        assertEquals("fresh-result", fresh)

        // Release the old blocked transaction. Its late result must be counted stale, not consumed.
        release.countDown()
        val deadline = System.nanoTime() + 2_000_000_000
        while (invoker.staleResultCount < 1 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(1, invoker.staleResultCount)
        assertEquals(1, commits.get())
        // The new attempt and its outcome remain intact after the late old result arrives.
        assertEquals("another-result", invoker.invoke { "another-result" })
        assertEquals(1, invoker.staleResultCount)
    }

    @Test
    fun boundedPoolCapsBlockedWorkersAndQueuedTaskNeverCommitsAfterItsCallerTimedOut() = runBlocking {
        val invoker = BoundedBinderInvoker(timeoutMs = 200, maxParallelism = 2)
        assertEquals(2, invoker.maxParallelism)
        val entered = Array(2) { CountDownLatch(1) }
        val release = Array(2) { CountDownLatch(1) }
        val commits = AtomicInteger(0)
        val first = async(Dispatchers.Default) {
            runCatching {
                invoker.invoke {
                    entered[0].countDown()
                    release[0].await(10, TimeUnit.SECONDS)
                    commits.incrementAndGet()
                    "one"
                }
            }
        }
        assertTrue(entered[0].await(2, TimeUnit.SECONDS))
        val second = async(Dispatchers.Default) {
            runCatching {
                invoker.invoke {
                    entered[1].countDown()
                    release[1].await(10, TimeUnit.SECONDS)
                    commits.incrementAndGet()
                    "two"
                }
            }
        }
        assertTrue(entered[1].await(2, TimeUnit.SECONDS))

        // Both bounded workers are blocked. The third invoke is queued; its caller still recovers at timeout.
        val started = System.nanoTime()
        val third = async(Dispatchers.Default) {
            runCatching {
                invoker.invoke {
                    commits.incrementAndGet()
                    "three"
                }
            }
        }
        val thirdResult = withTimeout(3_000) { third.await() }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(thirdResult.exceptionOrNull() is InstallResultUnknownException)
        assertTrue("queued caller must still recover at timeout (took $elapsedMs ms)", elapsedMs < 2_000)
        assertEquals("a queued task whose caller gave up must not start a commit", 0, commits.get())

        // Free one worker: the already-timed-out queued task is skipped without running its block.
        release[0].countDown()
        val deadline = System.nanoTime() + 2_000_000_000
        while (invoker.staleResultCount < 1 && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(invoker.staleResultCount >= 1)
        assertEquals("only the first already-started worker completed", 1, commits.get())

        // A fresh invocation gets the freed worker and completes normally.
        assertEquals("after", withTimeout(2_000) { invoker.invoke { "after" } })
        release[1].countDown()
        withTimeout(3_000) { first.await() }
        withTimeout(3_000) { second.await() }
        assertEquals("no queued/stale block ran: only the two initially started workers", 2, commits.get())
    }

    @Test
    fun timeoutAfterPrivilegedCommitBecomesUnknownRecoveryWithoutAutoRetryOrNewOpPollution() = runBlocking {
        val claim = UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.MANUAL)
        val op1 = (claim as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.markCommitStarted(op1))
        assertEquals(UpdateState.InstallStatus.Installing, UpdateState.installStatus.value)
        assertEquals(InstallJournalPhase.PRIVILEGED_STARTED, InstallJournal(journalFile).read()!!.phase)

        val invoker = BoundedBinderInvoker(timeoutMs = 150, executor = Executors.newCachedThreadPool())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val commitAttempts = AtomicInteger(0)
        val call = async(Dispatchers.Default) {
            runCatching {
                invoker.invoke {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    commitAttempts.incrementAndGet() // represents the one commit actually sent
                    "committed"
                }
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val timeoutResult = withTimeout(3_000) { call.await() }
        val error = timeoutResult.exceptionOrNull()
        assertTrue(error is InstallResultUnknownException)
        // This mirrors UpdateInstallFlow's catch (InstallResultUnknownException):
        assertTrue(UpdateState.markResultUnknown(op1, error!!.message ?: "timeout"))
        val recovering = UpdateState.installStatus.value
        assertTrue(recovering is UpdateState.InstallStatus.Recovering)
        val recovery = (recovering as UpdateState.InstallStatus.Recovering).recovery
        assertTrue(recovery is InstallRecovery.UnknownResult)
        assertEquals(op1, recovery.operationId)
        assertEquals(InstallJournalPhase.UNKNOWN_RESULT, InstallJournal(journalFile).read()!!.phase)

        // No automatic retry: Worker/manual claims are blocked while recovery is unresolved.
        assertTrue(
            UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.WORKER)
                is UpdateState.InstallClaim.BlockedByRecovery,
        )
        assertTrue(
            UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.MANUAL)
                is UpdateState.InstallClaim.BlockedByRecovery,
        )
        assertEquals("timeout itself must not send a second commit", 0, commitAttempts.get())
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Cancelled))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))

        // Release the original blocked binder thread: its late result is discarded and does not
        // change the recovery state or start a new operation.
        release.countDown()
        val deadline = System.nanoTime() + 2_000_000_000
        while (invoker.staleResultCount < 1 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(1, invoker.staleResultCount)
        assertEquals("only the original in-flight commit ran", 1, commitAttempts.get())
        assertTrue(UpdateState.installStatus.value is UpdateState.InstallStatus.Recovering)
        assertFalse(UpdateState.isCurrentOperation(op1))

        // Explicit acknowledgement is required; then a new id may be claimed and old results ignored.
        assertTrue(UpdateState.acknowledgeUnknownResult())
        assertEquals(UpdateState.InstallStatus.Idle, UpdateState.installStatus.value)
        val op2 = (UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.MANUAL)
            as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Failed("late")))
        assertEquals(UpdateState.InstallStatus.Downloading, UpdateState.installStatus.value)
        assertEquals(op2, UpdateState.activeOperationId.value)
        assertTrue(InstallJournal(journalFile).read() == null)
    }
}
