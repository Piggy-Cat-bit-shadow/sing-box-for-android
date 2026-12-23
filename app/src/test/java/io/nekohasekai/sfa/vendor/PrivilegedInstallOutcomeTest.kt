package io.nekohasekai.sfa.vendor

import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.update.InstallCallbackPolicy
import io.nekohasekai.sfa.update.InstallJournal
import io.nekohasekai.sfa.update.InstallJournalPhase
import io.nekohasekai.sfa.update.InstallRecovery
import io.nekohasekai.sfa.update.UpdateInfo
import io.nekohasekai.sfa.update.UpdateState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Codex review-2 #1: every post-commit uncertainty from the privileged service (60s wait timeout,
 * interrupted wait, transport failure) must be Unknown/Recovering, while an explicit final failure
 * (status != success) and any pre-commit failure remain ordinary retryable Failed. Late callbacks
 * after the timeout must be ignored and never trigger a second submit.
 */
class PrivilegedInstallOutcomeTest {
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
        dir = Files.createTempDirectory("sfa-privileged-outcome-test").toFile()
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

    private fun claim(): String =
        (UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.MANUAL)
            as UpdateState.InstallClaim.Claimed).operationId

    private fun journalRecord(): io.nekohasekai.sfa.update.InstallJournalRecord? =
        InstallJournal(journalFile).read()

    @Test
    fun a_postCommitTimeoutIsUnknownRecoveryLateSuccessIgnoredAndNeverAutoRetried() {
        val waiter = PrivilegedInstallResultWaiter(timeoutMillis = 120)
        val op = claim()
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.markCommitStarted(op))
        assertEquals(InstallJournalPhase.PRIVILEGED_STARTED, journalRecord()!!.phase)

        // No package-manager callback during the wait (the 60s production timeout shortened here).
        val outcome = waiter.awaitOutcome()
        assertTrue(outcome is PrivilegedInstallOutcome.Unknown)
        val serverException = PrivilegedInstallResultPolicy.exceptionFor(outcome)
        assertTrue(serverException is InstallOutcomeUnknownException)

        // Binder carries only IllegalStateException(message): the marker must survive readException.
        val wireFailure = IllegalStateException(serverException!!.message, serverException)
        val clientMapped = PrivilegedInstallResultPolicy.mapClientFailure(wireFailure)
        assertTrue(clientMapped is InstallResultUnknownException)

        // Client flow catch (InstallResultUnknownException) -> markResultUnknown.
        assertTrue(UpdateState.markResultUnknown(op, clientMapped.message ?: "unknown"))
        val recovering = UpdateState.installStatus.value
        assertTrue(recovering is UpdateState.InstallStatus.Recovering)
        val recovery = (recovering as UpdateState.InstallStatus.Recovering).recovery
        assertTrue(recovery is InstallRecovery.UnknownResult)
        assertEquals(op, recovery.operationId)
        assertEquals(InstallJournalPhase.UNKNOWN_RESULT, journalRecord()!!.phase)
        assertTrue(
            UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.MANUAL)
                is UpdateState.InstallClaim.BlockedByRecovery,
        )
        assertTrue(
            UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.WORKER)
                is UpdateState.InstallClaim.BlockedByRecovery,
        )

        // Success callback arrives only AFTER the waiter already timed out: ignored completely.
        waiter.onCallback(InstallCallbackPolicy.STATUS_SUCCESS, null)
        assertEquals(1, waiter.ignoredCallbackCount())
        assertTrue(UpdateState.installStatus.value is UpdateState.InstallStatus.Recovering)
        assertTrue(journalRecord()!!.phase == InstallJournalPhase.UNKNOWN_RESULT)
        assertTrue(
            "late success must not allow an automatic resubmit",
            UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.WORKER)
                is UpdateState.InstallClaim.BlockedByRecovery,
        )
        // The old op id cannot apply the late success either.
        assertFalse(UpdateState.applySystemCallbackOutcome(op, UpdateState.InstallStatus.Success))
        assertTrue(UpdateState.installStatus.value is UpdateState.InstallStatus.Recovering)

        // Only explicit acknowledgement opens the slot, with a fresh operation id.
        assertTrue(UpdateState.acknowledgeUnknownResult())
        val op2 = claim()
        assertNotEquals(op, op2)
        assertEquals(UpdateState.InstallStatus.Downloading, UpdateState.installStatus.value)
        assertFalse(UpdateState.applySystemCallbackOutcome(op, UpdateState.InstallStatus.Success))
        assertEquals(UpdateState.InstallStatus.Downloading, UpdateState.installStatus.value)
        assertEquals(op2, UpdateState.activeOperationId.value)
    }

    @Test
    fun b_explicitServerFinalFailureIsAOrdinaryRetryableFailedState() {
        val waiter = PrivilegedInstallResultWaiter(timeoutMillis = 1_000)
        waiter.onCallback(InstallCallbackPolicy.STATUS_FAILURE, "INSTALL_FAILED_VERSION_DOWNGRADE")
        val outcome = waiter.awaitOutcome()
        assertTrue(outcome is PrivilegedInstallOutcome.ExplicitFailure)

        val serverException = PrivilegedInstallResultPolicy.exceptionFor(outcome)
        assertTrue(serverException is IOException)
        assertFalse(serverException is InstallOutcomeUnknownException)
        val mapped = PrivilegedInstallResultPolicy.mapClientFailure(
            IllegalStateException(serverException!!.message, serverException),
        )
        assertFalse(mapped is InstallResultUnknownException)
        assertTrue(mapped.message.orEmpty().contains("Installation failed"))

        val op = claim()
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.markCommitStarted(op))
        assertEquals(InstallJournalPhase.PRIVILEGED_STARTED, journalRecord()!!.phase)
        // Flow generic-failure path for an explicit final failure.
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Failed(serverException.message ?: "failed")))
        assertTrue(UpdateState.installStatus.value is UpdateState.InstallStatus.Failed)
        assertNull("explicit final failure clears the unknown journal", journalRecord())
        UpdateState.resetInstallStatus()
        assertEquals(UpdateState.InstallStatus.Idle, UpdateState.installStatus.value)
        val op2 = claim()
        assertNotEquals(op, op2)
        assertEquals(UpdateState.InstallStatus.Downloading, UpdateState.installStatus.value)
    }

    @Test
    fun c_preCommitFailureStaysOrdinaryFailedAndAllowsRetry() {
        val preCommitFailure = IOException("Installation failed before commit: copy/fsync failed")
        val mapped = PrivilegedInstallResultPolicy.mapClientFailure(
            IllegalStateException(preCommitFailure.message, preCommitFailure),
        )
        assertFalse(mapped is InstallResultUnknownException)
        assertTrue(mapped.message.orEmpty().contains("before commit"))

        val op = claim()
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.markCommitStarted(op))
        // Pre-commit failure thrown from the privileged backend before session.commit succeeded.
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Failed(preCommitFailure.message ?: "pre-commit failed")))
        assertTrue(UpdateState.installStatus.value is UpdateState.InstallStatus.Failed)
        assertNull(journalRecord())
        UpdateState.resetInstallStatus()
        val op2 = claim()
        assertNotEquals(op, op2)
        assertEquals(UpdateState.InstallStatus.Downloading, UpdateState.installStatus.value)
    }

    @Test
    fun d_pendingUserActionIsDistinctAndConfirmedAbandonAllowsRetryableFailure() {
        val waiter = PrivilegedInstallResultWaiter(timeoutMillis = 1_000)
        waiter.onCallback(InstallCallbackPolicy.STATUS_PENDING_USER_ACTION, null)
        val outcome = waiter.awaitOutcome()
        assertEquals(PrivilegedInstallOutcome.PendingUserAction, outcome)

        // abandonSession returned and getSessionInfo(sessionId) == null (session gone):
        // ordinary retryable failure, with a clear message.
        val ex = PrivilegedPendingAbandonPolicy.exceptionFor(
            sessionId = 77,
            abandonError = null,
            sessionStillExists = false,
        )
        assertTrue(ex is IOException)
        assertFalse(ex is InstallOutcomeUnknownException)
        assertTrue(ex.message.orEmpty().contains("requires user confirmation"))
        assertTrue(ex.message.orEmpty().contains("abandoned"))
        assertTrue(ex.message.orEmpty().contains("77"))
        val clientMapped = PrivilegedInstallResultPolicy.mapClientFailure(IllegalStateException(ex.message, ex))
        assertFalse(clientMapped is InstallResultUnknownException)

        // Flow semantics after a confirmed abandoned pending session: ordinary Failed clears the
        // journal and a new claim can retry.
        val op = claim()
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.markCommitStarted(op))
        assertEquals(InstallJournalPhase.PRIVILEGED_STARTED, journalRecord()!!.phase)
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Failed(ex.message ?: "pending abandoned")))
        assertTrue(UpdateState.installStatus.value is UpdateState.InstallStatus.Failed)
        assertNull(journalRecord())
        UpdateState.resetInstallStatus()
        val op2 = claim()
        assertNotEquals(op, op2)
    }

    @Test
    fun d2_pendingUserActionAbandonThrowOrUnconfirmedLookupIsUnknownRecovery() {
        val failureModes = listOf(
            Triple(77, "SecurityException: abandon denied", null),
            Triple(77, null, true),
            Triple(77, null, null),
        )
        for ((sessionId, abandonError, stillExists) in failureModes) {
            val ex = PrivilegedPendingAbandonPolicy.exceptionFor(sessionId, abandonError, stillExists)
            assertTrue("expected Unknown for abandonError=$abandonError stillExists=$stillExists", ex is InstallOutcomeUnknownException)
            val wire = IllegalStateException(ex.message, ex)
            val mapped = PrivilegedInstallResultPolicy.mapClientFailure(wire)
            assertTrue(mapped is InstallResultUnknownException)
        }

        // Exercise one failure through the recovery contract: journal kept, blocked until ack.
        val ex = PrivilegedPendingAbandonPolicy.exceptionFor(88, null, true)
        val op = claim()
        assertTrue(UpdateState.updateInstallStatus(op, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.markCommitStarted(op))
        assertTrue(UpdateState.markResultUnknown(op, ex.message ?: "pending abandon unconfirmed"))
        val recovering = UpdateState.installStatus.value
        assertTrue(recovering is UpdateState.InstallStatus.Recovering)
        val recovery = (recovering as UpdateState.InstallStatus.Recovering).recovery
        assertTrue(recovery is InstallRecovery.UnknownResult)
        assertEquals(op, recovery.operationId)
        assertEquals(InstallJournalPhase.UNKNOWN_RESULT, journalRecord()!!.phase)
        assertTrue(
            UpdateState.claimInstallOperation(futureInfo, UpdateState.InstallOrigin.MANUAL)
                is UpdateState.InstallClaim.BlockedByRecovery,
        )
        assertTrue(UpdateState.acknowledgeUnknownResult())
        val op2 = claim()
        assertNotEquals(op, op2)
    }

    @Test
    fun d3_missingStatusExtraInCallbackIsUnknownNotExplicitFailure() {
        val waiter = PrivilegedInstallResultWaiter(timeoutMillis = 1_000)
        // No EXTRA_STATUS: hasExtra == false -> waiter gets null; must never default to FAILURE.
        waiter.onCallback(null, null)
        val outcome = waiter.awaitOutcome()
        assertTrue(outcome is PrivilegedInstallOutcome.Unknown)
        assertTrue((outcome as PrivilegedInstallOutcome.Unknown).reason.contains("EXTRA_STATUS"))
        val ex = PrivilegedInstallResultPolicy.exceptionFor(outcome)
        assertTrue(ex is InstallOutcomeUnknownException)
        val mapped = PrivilegedInstallResultPolicy.mapClientFailure(IllegalStateException(ex!!.message, ex))
        assertTrue(mapped is InstallResultUnknownException)

        // The shared callback classifier has the same rule.
        val classified = InstallCallbackPolicy.classify(null, null)
        assertTrue(classified is InstallCallbackPolicy.Outcome.Unknown)
        // ...while PendingUserAction stays distinct.
        assertEquals(
            InstallCallbackPolicy.Outcome.PendingUserAction,
            InstallCallbackPolicy.classify(InstallCallbackPolicy.STATUS_PENDING_USER_ACTION, null),
        )
    }

    @Test
    fun e_interruptedWaitAfterCommitIsUnknownNotOrdinaryFailure() {
        val waiter = PrivilegedInstallResultWaiter(timeoutMillis = 5_000)
        val outcome = java.util.concurrent.atomic.AtomicReference<PrivilegedInstallOutcome>()
        val started = java.util.concurrent.CountDownLatch(1)
        val thread = Thread {
            started.countDown()
            outcome.set(waiter.awaitOutcome())
        }
        thread.start()
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(100)
        thread.interrupt()
        thread.join(2_000)
        val got = outcome.get()
        assertTrue("interrupted wait must be Unknown", got is PrivilegedInstallOutcome.Unknown)
        assertTrue(PrivilegedInstallResultPolicy.exceptionFor(got) is InstallOutcomeUnknownException)
    }
}
