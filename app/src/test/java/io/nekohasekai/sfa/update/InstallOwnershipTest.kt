package io.nekohasekai.sfa.update

import io.nekohasekai.sfa.BuildConfig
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
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicReference

/**
 * U-06/U-07/U-08 second-round ownership contract, exercised against the production [UpdateState]
 * admission/cancel/journal methods with real barriers (no Android framework calls).
 */
class InstallOwnershipTest {
    private lateinit var dir: File
    private lateinit var journalFile: File

    // These fixtures must be newer than the installed client: InstallJournalPolicy clears a
    // journal whose target is already installed. Deriving them from the build keeps a version bump
    // from turning the recovery tests into "already installed" tests.
    private val futureInfo = UpdateInfo(
        versionCode = BuildConfig.VERSION_CODE + 1,
        versionName = "test-next",
        downloadUrl = "https://example.invalid/JiejieBox-test-next-arm64-v8a.apk",
        releaseUrl = "https://example.invalid/r/test-next",
        releaseNotes = null,
        isPrerelease = false,
        fileSize = 48L,
    )
    private val laterInfo = futureInfo.copy(
        versionCode = futureInfo.versionCode + 1,
        versionName = "test-next-2",
        downloadUrl = "https://example.invalid/JiejieBox-test-next-2-arm64-v8a.apk",
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("sfa-install-ownership-test").toFile()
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

    private fun claim(
        info: UpdateInfo = futureInfo,
        origin: UpdateState.InstallOrigin = UpdateState.InstallOrigin.MANUAL,
    ): UpdateState.InstallClaim = UpdateState.claimInstallOperation(info, origin)

    private fun journalRecord(): InstallJournalRecord? = InstallJournal(journalFile).read()

    private fun status(): UpdateState.InstallStatus = UpdateState.installStatus.value

    @Test
    fun manualAndWorkerRacingAtABarrierHaveExactlyOneClaimWinner() {
        repeat(200) { round ->
            UpdateState.resetForTests(journalFile)
            val barrier = CyclicBarrier(2)
            val results = arrayOfNulls<UpdateState.InstallClaim>(2)
            val error = AtomicReference<Throwable?>()
            val origins = listOf(UpdateState.InstallOrigin.MANUAL, UpdateState.InstallOrigin.WORKER)
            val threads = origins.mapIndexed { index, origin ->
                Thread {
                    try {
                        barrier.await()
                        results[index] = claim(futureInfo, origin)
                    } catch (t: Throwable) {
                        error.set(t)
                    }
                }.also { it.start() }
            }
            threads.forEach { it.join() }
            assertNull("round $round: ${error.get()}", error.get())
            val claimed = results.filterIsInstance<UpdateState.InstallClaim.Claimed>()
            val rejected = results.filterIsInstance<UpdateState.InstallClaim.AlreadyInProgress>()
            assertEquals("round $round: exactly one claim may win", 1, claimed.size)
            assertEquals("round $round: the loser must be rejected", 1, rejected.size)
            assertEquals(claimed[0].operationId, rejected[0].operationId)
            assertEquals(claimed[0].operationId, UpdateState.activeOperationId.value)
            assertEquals(UpdateState.InstallStatus.Downloading, status())
        }
    }

    @Test
    fun aSubmittedSessionCannotBeSilentlyReplacedByManualOrWorkerUntilItsOwnTerminalResult() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.recordSessionPrepared(op1, 101))
        assertEquals(InstallJournalPhase.PREPARED, journalRecord()!!.phase)
        var commits = 0
        assertTrue(UpdateState.commitIfCurrent(op1, 101) { commits++ })
        assertEquals(1, commits)
        assertEquals(UpdateState.InstallStatus.Submitted, status())
        assertEquals(InstallJournalPhase.COMMITTED, journalRecord()!!.phase)
        assertEquals(101, journalRecord()!!.sessionId)

        val worker = claim(futureInfo, UpdateState.InstallOrigin.WORKER)
        assertTrue(worker is UpdateState.InstallClaim.AlreadyInProgress)
        assertEquals(op1, (worker as UpdateState.InstallClaim.AlreadyInProgress).operationId)
        assertEquals(UpdateState.InstallStatus.Submitted, worker.status)
        val manual = claim(futureInfo)
        assertTrue(manual is UpdateState.InstallClaim.AlreadyInProgress)
        assertEquals("no second commit may start", 1, commits)
        assertEquals(op1, UpdateState.activeOperationId.value)

        assertFalse("Submitted is not cancellable", UpdateState.cancelActiveInstall())
        UpdateState.resetInstallStatus()
        assertEquals(UpdateState.InstallStatus.Submitted, status())

        // Only the receiver's own terminal result releases the slot and clears the journal record.
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))
        assertNull(journalRecord())
        UpdateState.resetInstallStatus()
        assertEquals(UpdateState.InstallStatus.Idle, status())
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
    }

    @Test
    fun cancellingPendingUserActionReallyAbandonsTheSessionThenAllowsRetry() {
        val abandoned = Collections.synchronizedList(mutableListOf<Int>())
        UpdateState.sessionAbandoner = { id ->
            abandoned.add(id)
            true
        }
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing)
        UpdateState.recordSessionPrepared(op1, 202)
        assertTrue(UpdateState.commitIfCurrent(op1, 202) {})
        assertTrue(UpdateState.setPendingUserAction(op1, 202, null))
        assertEquals(UpdateState.InstallStatus.PendingUserAction, status())
        val pending = UpdateState.pendingUserAction.value
        assertNotNull(pending)
        assertEquals(op1, pending!!.operationId)
        assertEquals(202, pending.sessionId)
        assertEquals(InstallJournalPhase.PENDING_USER_ACTION, journalRecord()!!.phase)
        assertEquals(202, journalRecord()!!.sessionId)
        assertTrue(claim(futureInfo) is UpdateState.InstallClaim.AlreadyInProgress)

        assertTrue("Cancel must abandon the real session first", UpdateState.cancelActiveInstall())
        assertEquals(listOf(202), abandoned)
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        assertNull(UpdateState.pendingUserAction.value)
        assertNull("journal is cleared only after abandon succeeded", journalRecord())
        assertEquals("", UpdateState.activeOperationId.value)

        // The old system broadcast (status success/failure) with the old id cannot touch the new op.
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Failed("late broadcast")))
        assertEquals(UpdateState.InstallStatus.Downloading, status())
        assertEquals(op2, UpdateState.activeOperationId.value)
        assertNull(journalRecord())
    }

    @Test
    fun failedSessionAbandonKeepsPendingStateAndJournalHonestAndRetryCanSucceed() {
        val abandoned = mutableListOf<Int>()
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing)
        UpdateState.recordSessionPrepared(op1, 203)
        assertTrue(UpdateState.commitIfCurrent(op1, 203) {})
        assertTrue(UpdateState.setPendingUserAction(op1, 203, null))

        UpdateState.sessionAbandoner = { false }
        assertFalse("abandon failure must not claim a definite cancellation", UpdateState.cancelActiveInstall())
        assertEquals(UpdateState.InstallStatus.PendingUserAction, status())
        assertNotNull(UpdateState.pendingUserAction.value)
        assertEquals(InstallJournalPhase.PENDING_USER_ACTION, journalRecord()!!.phase)
        assertEquals(op1, UpdateState.activeOperationId.value)

        UpdateState.sessionAbandoner = {
            abandoned.add(it)
            true
        }
        assertTrue(UpdateState.cancelActiveInstall())
        assertEquals(listOf(203), abandoned)
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        assertNull(journalRecord())
    }

    @Test
    fun cancelThenImmediateRetryGetsANewIdentityAndOldProgressOrResultCannotTouchIt() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.downloadProgress.value = 0.25f
        assertTrue(UpdateState.cancelActiveInstall())
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals("new claim after cancel must have a fresh id", op1, op2)
        assertEquals(UpdateState.InstallStatus.Downloading, status())
        assertEquals(op2, UpdateState.activeOperationId.value)

        UpdateState.downloadProgress.value = 0.5f
        UpdateState.clearDownloadProgressIfCurrent(op1)
        assertEquals("old finally must not clear new progress", 0.5f, UpdateState.downloadProgress.value)
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Downloading, status())
        assertEquals(op2, UpdateState.activeOperationId.value)
        UpdateState.clearDownloadProgressIfCurrent(op2)
        assertNull(UpdateState.downloadProgress.value)

        var oldPublished = 0
        assertFalse(UpdateState.publishIfCurrent(op1) { oldPublished++ })
        assertEquals(0, oldPublished)
        var newPublished = 0
        assertTrue(UpdateState.publishIfCurrent(op2) { newPublished++ })
        assertEquals(1, newPublished)
    }

    @Test
    fun cancelAndImmediateClaimRaceStillHasAtMostOneOwner() {
        repeat(200) { round ->
            UpdateState.resetForTests(journalFile)
            val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
            val barrier = CyclicBarrier(2)
            var cancelled = false
            val claimed = AtomicReference<UpdateState.InstallClaim?>()
            val error = AtomicReference<Throwable?>()
            val t1 = Thread {
                try {
                    barrier.await()
                    cancelled = UpdateState.cancelActiveInstall()
                } catch (t: Throwable) {
                    error.set(t)
                }
            }
            val t2 = Thread {
                try {
                    barrier.await()
                    claimed.set(claim(laterInfo))
                } catch (t: Throwable) {
                    error.set(t)
                }
            }
            t1.start(); t2.start(); t1.join(); t2.join()
            assertNull("round $round: ${error.get()}", error.get())
            assertTrue("cancel of the Downloading op must win in every interleaving", cancelled)
            val result = claimed.get()!!
            when (result) {
                is UpdateState.InstallClaim.Claimed -> {
                    assertNotEquals(op1, result.operationId)
                    assertEquals(result.operationId, UpdateState.activeOperationId.value)
                    assertEquals(UpdateState.InstallStatus.Downloading, status())
                }
                is UpdateState.InstallClaim.AlreadyInProgress -> {
                    assertEquals(op1, result.operationId)
                    assertEquals("", UpdateState.activeOperationId.value)
                    assertEquals(UpdateState.InstallStatus.Cancelled, status())
                }
                is UpdateState.InstallClaim.BlockedByRecovery -> throw AssertionError("no journal expected")
            }
        }
    }

    @Test
    fun processDeathWithPendingSystemSessionBlocksNewClaimsUntilUserAbandonsIt() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing)
        UpdateState.recordSessionPrepared(op1, 303)
        assertTrue(UpdateState.commitIfCurrent(op1, 303) {})
        assertTrue(UpdateState.setPendingUserAction(op1, 303, null))

        // Simulated process restart: all in-memory ownership is gone, only the journal remains.
        UpdateState.resetForTests(journalFile)
        val abandoned = mutableListOf<Int>()
        UpdateState.sessionAbandoner = {
            abandoned.add(it)
            true
        }
        val recovery = UpdateState.recoverFromJournal()
        assertTrue(recovery is InstallRecovery.PendingSystemSession)
        recovery as InstallRecovery.PendingSystemSession
        assertEquals(op1, recovery.operationId)
        assertEquals(303, recovery.sessionId)
        assertTrue(status() is UpdateState.InstallStatus.Recovering)
        assertTrue(claim(futureInfo, UpdateState.InstallOrigin.MANUAL) is UpdateState.InstallClaim.BlockedByRecovery)
        assertTrue(claim(futureInfo, UpdateState.InstallOrigin.WORKER) is UpdateState.InstallClaim.BlockedByRecovery)
        assertFalse("There is no live client op whose cancellation could be claimed", UpdateState.cancelActiveInstall())
        UpdateState.resetInstallStatus()
        assertTrue(status() is UpdateState.InstallStatus.Recovering)

        assertTrue(UpdateState.resolveRecoveryByAbandon())
        assertEquals(listOf(303), abandoned)
        assertNull(journalRecord())
        assertEquals(UpdateState.InstallStatus.Idle, status())
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals("post-restart id must not collide with the dead process' id", op1, op2)
        // Legacy numeric/old id broadcast after restart cannot match the new String id.
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))
        assertEquals(UpdateState.InstallStatus.Downloading, status())
    }

    @Test
    fun processDeathAfterPrivilegedCommitSurfacesUnknownResultNotCancelled() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing)
        assertTrue(UpdateState.markCommitStarted(op1))
        assertEquals(UpdateState.InstallStatus.Installing, status())
        assertEquals(InstallJournalPhase.PRIVILEGED_STARTED, journalRecord()!!.phase)
        // Once the privileged commit started, client Cancel / Cancelled status must be refused.
        assertFalse(UpdateState.cancelActiveInstall())
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Installing, status())

        UpdateState.resetForTests(journalFile)
        val recovery = UpdateState.recoverFromJournal()
        assertTrue(recovery is InstallRecovery.UnknownResult)
        recovery as InstallRecovery.UnknownResult
        assertEquals(op1, recovery.operationId)
        assertTrue(status() is UpdateState.InstallStatus.Recovering)
        assertTrue(claim(laterInfo, UpdateState.InstallOrigin.WORKER) is UpdateState.InstallClaim.BlockedByRecovery)
        assertFalse(UpdateState.cancelActiveInstall())
        assertTrue("explicit user acknowledgement is required", UpdateState.acknowledgeUnknownResult())
        assertNull(journalRecord())
        assertEquals(UpdateState.InstallStatus.Idle, status())
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
    }

    @Test
    fun markResultUnknownMovesTheAttemptToRecoveryAndLeavesOldCallbacksStale() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing)
        assertTrue(UpdateState.markCommitStarted(op1))
        assertTrue(UpdateState.markResultUnknown(op1, "binder call timed out"))
        val status = status()
        assertTrue(status is UpdateState.InstallStatus.Recovering)
        val recovery = (status as UpdateState.InstallStatus.Recovering).recovery
        assertTrue(recovery is InstallRecovery.UnknownResult)
        assertEquals(op1, recovery.operationId)
        assertEquals(InstallJournalPhase.UNKNOWN_RESULT, journalRecord()!!.phase)
        assertEquals("", UpdateState.activeOperationId.value)
        assertFalse(UpdateState.isCurrentOperation(op1))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Success))
        assertTrue(status() is UpdateState.InstallStatus.Recovering)
        assertTrue(UpdateState.acknowledgeUnknownResult())
        assertEquals(UpdateState.InstallStatus.Idle, status())
    }

    @Test
    fun journalPolicyTreatsTargetAlreadyInstalledAsCompletedAndPrivilegedAsUnknown() {
        val installed = BuildConfig.VERSION_CODE
        val pending = InstallJournalRecord(
            "op",
            installed,
            "test-current",
            "k",
            InstallJournalPhase.PENDING_USER_ACTION,
            11,
        )
        assertNull(InstallJournalPolicy.recoveryFor(pending, installed))
        assertTrue(
            InstallJournalPolicy.recoveryFor(pending, installed - 1) is InstallRecovery.PendingSystemSession,
        )
        val privileged = pending.copy(phase = InstallJournalPhase.PRIVILEGED_STARTED, sessionId = null)
        assertTrue(
            InstallJournalPolicy.recoveryFor(privileged, installed - 1) is InstallRecovery.UnknownResult,
        )
        val unknown = pending.copy(phase = InstallJournalPhase.UNKNOWN_RESULT, sessionId = null)
        assertTrue(
            InstallJournalPolicy.recoveryFor(unknown, installed - 1) is InstallRecovery.UnknownResult,
        )
        val noSessionPrepared = pending.copy(phase = InstallJournalPhase.PREPARED, sessionId = null)
        assertTrue(
            InstallJournalPolicy.recoveryFor(noSessionPrepared, installed - 1) is InstallRecovery.UnknownResult,
        )
    }

    @Test
    fun submittedReceivesSystemAbortedCallbackAsCancelledButUserCancelStaysRefused() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.recordSessionPrepared(op1, 505))
        assertTrue(UpdateState.commitIfCurrent(op1, 505) {})
        assertEquals(UpdateState.InstallStatus.Submitted, status())
        // A client-initiated cancel is still refused and cannot turn Submitted into Cancelled.
        assertFalse(UpdateState.cancelActiveInstall())
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Submitted, status())
        assertFalse("non-terminal system callback status is ignored", UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Committing))
        // The platform's own STATUS_FAILURE_ABORTED -> Cancelled is authoritative and accepted.
        assertTrue(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        assertNull(journalRecord())
        assertNull(UpdateState.pendingUserAction.value)

        // Old operation ids remain stale after a new claim.
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
        assertFalse(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Success))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Failed("late")))
        assertEquals(UpdateState.InstallStatus.Downloading, status())
        assertEquals(op2, UpdateState.activeOperationId.value)
    }

    @Test
    fun systemAbortedCallbackFromPendingUserActionAlsoClearsPendingAndJournal() {
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.recordSessionPrepared(op1, 507))
        assertTrue(UpdateState.commitIfCurrent(op1, 507) {})
        assertTrue(UpdateState.setPendingUserAction(op1, 507, null))
        assertEquals(UpdateState.InstallStatus.PendingUserAction, status())
        assertEquals(InstallJournalPhase.PENDING_USER_ACTION, journalRecord()!!.phase)
        assertTrue(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        assertNull(UpdateState.pendingUserAction.value)
        assertNull(journalRecord())
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
        assertEquals(UpdateState.InstallStatus.Downloading, status())
    }

    @Test
    fun oldValidationFinishingAfterNewCachePointerPublishCannotOverwriteOrClearIt() {
        val persisted = mutableListOf<String>()
        UpdateState.persistCachedApkPath = { persisted.add(it) }
        val oldOp = (claim() as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(oldOp, UpdateState.InstallStatus.Verifying))

        // Deterministic interleaving: old op is cancelled while "verifying"; new op claims and
        // publishes its own validated cache pointer.
        assertTrue(UpdateState.cancelActiveInstall())
        val newOp = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        val newFile = File(dir, "new-validated-artifact.apk")
        assertTrue(UpdateState.publishApkPathIfCurrent(newOp, newFile))
        assertEquals(newFile, UpdateState.cachedApkFile.value)
        assertEquals(listOf(newFile.absolutePath), persisted)

        // Old verification finishes (success path) and tries to publish -> refused, no overwrite.
        val oldFile = File(dir, "old-validated-artifact.apk")
        assertFalse(UpdateState.publishApkPathIfCurrent(oldOp, oldFile))
        assertEquals(newFile, UpdateState.cachedApkFile.value)
        // Old verification fails -> its invalidation is refused, new pointer stays.
        assertFalse(UpdateState.invalidateCachedApkIfCurrent(oldOp))
        assertEquals(newFile, UpdateState.cachedApkFile.value)
        assertEquals(listOf(newFile.absolutePath), persisted)
        // Old result callbacks are stale too.
        assertFalse(UpdateState.applySystemCallbackOutcome(oldOp, UpdateState.InstallStatus.Success))
        assertFalse(UpdateState.updateInstallStatus(oldOp, UpdateState.InstallStatus.Failed("verified too late")))
        assertEquals(UpdateState.InstallStatus.Downloading, status())

        // The current owner can still invalidate its own pointer if its verification fails.
        assertTrue(UpdateState.invalidateCachedApkIfCurrent(newOp))
        assertNull(UpdateState.cachedApkFile.value)
        assertEquals(listOf(newFile.absolutePath, ""), persisted)
    }

    @Test
    fun cachePointerOwnedByAnotherOperationIsNotClearedByTheCurrentOperation() {
        val oldOp = (claim() as UpdateState.InstallClaim.Claimed).operationId
        val pointer = File(dir, "old-owners-validated.apk")
        assertTrue(UpdateState.publishApkPathIfCurrent(oldOp, pointer))
        assertTrue(UpdateState.cancelActiveInstall())
        val newOp = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertFalse(
            "a new op must not invalidate a pointer still owned by another operation",
            UpdateState.invalidateCachedApkIfCurrent(newOp),
        )
        assertEquals(pointer, UpdateState.cachedApkFile.value)
        val replacement = File(dir, "new-owners-validated.apk")
        assertTrue(UpdateState.publishApkPathIfCurrent(newOp, replacement))
        assertEquals(replacement, UpdateState.cachedApkFile.value)
        assertTrue(UpdateState.invalidateCachedApkIfCurrent(newOp))
        assertNull(UpdateState.cachedApkFile.value)
    }

    @Test
    fun terminalOutcomeIsStickyAndDuplicateOrLateCallbacksCannotRewriteIt() {
        // success -> later failure/aborted/pending must be ignored.
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing))
        assertTrue(UpdateState.recordSessionPrepared(op1, 701))
        assertTrue(UpdateState.commitIfCurrent(op1, 701) {})
        assertTrue(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Success))
        assertEquals(UpdateState.InstallStatus.Success, status())
        assertFalse(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Failed("late failure")))
        assertFalse(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Cancelled))
        assertFalse(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Failed("late internal")))
        assertFalse(UpdateState.setPendingUserAction(op1, 701, null))
        assertFalse(UpdateState.markResultUnknown(op1, "late unknown"))
        assertEquals(UpdateState.InstallStatus.Success, status())
        assertNull(journalRecord())
        assertNull(UpdateState.pendingUserAction.value)

        // After reset + new claim, old op ids are stale and cannot touch the new operation.
        UpdateState.resetInstallStatus()
        val op2 = (claim(laterInfo) as UpdateState.InstallClaim.Claimed).operationId
        assertNotEquals(op1, op2)
        assertFalse(UpdateState.applySystemCallbackOutcome(op1, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Downloading, status())
        assertEquals(op2, UpdateState.activeOperationId.value)

        // pending -> terminal cancel, then repeated aborted/success/failure are all ignored.
        UpdateState.resetForTests(journalFile)
        val op3 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op3, UpdateState.InstallStatus.Committing)
        UpdateState.recordSessionPrepared(op3, 702)
        assertTrue(UpdateState.commitIfCurrent(op3, 702) {})
        assertTrue(UpdateState.setPendingUserAction(op3, 702, null))
        assertTrue(UpdateState.applySystemCallbackOutcome(op3, UpdateState.InstallStatus.Cancelled))
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        assertNull(journalRecord())
        assertNull(UpdateState.pendingUserAction.value)
        assertFalse(UpdateState.applySystemCallbackOutcome(op3, UpdateState.InstallStatus.Cancelled))
        assertFalse(UpdateState.applySystemCallbackOutcome(op3, UpdateState.InstallStatus.Success))
        assertFalse(UpdateState.applySystemCallbackOutcome(op3, UpdateState.InstallStatus.Failed("late")))
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
        assertNull(journalRecord())
        assertNull(UpdateState.pendingUserAction.value)

        // Failed -> Cancelled/Success must not rewrite the settled failure.
        UpdateState.resetForTests(journalFile)
        val op4 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        UpdateState.updateInstallStatus(op4, UpdateState.InstallStatus.Committing)
        UpdateState.recordSessionPrepared(op4, 703)
        assertTrue(UpdateState.commitIfCurrent(op4, 703) {})
        assertTrue(UpdateState.applySystemCallbackOutcome(op4, UpdateState.InstallStatus.Failed("signature")))
        assertFalse(UpdateState.applySystemCallbackOutcome(op4, UpdateState.InstallStatus.Cancelled))
        assertFalse(UpdateState.applySystemCallbackOutcome(op4, UpdateState.InstallStatus.Success))
        assertEquals(UpdateState.InstallStatus.Failed("signature"), status())
    }

    @Test
    fun corruptJournalIsTreatedAsUnknownRecoveryNotAsNoRecord() {
        for (bad in listOf("", "{broken", "{}", "{\"operationId\":\"\"}")) {
            journalFile.writeText(bad)
            UpdateState.resetForTests(journalFile)
            val recovery = UpdateState.recoverFromJournal()
            assertTrue("corrupt journal must recover conservatively, input=$bad", recovery is InstallRecovery.UnknownResult)
            recovery as InstallRecovery.UnknownResult
            assertEquals("corrupt-journal", recovery.operationId)
            assertTrue(status() is UpdateState.InstallStatus.Recovering)
            assertTrue(claim(futureInfo) is UpdateState.InstallClaim.BlockedByRecovery)
            assertTrue(claim(futureInfo, UpdateState.InstallOrigin.WORKER) is UpdateState.InstallClaim.BlockedByRecovery)
            assertTrue(UpdateState.acknowledgeUnknownResult())
            assertFalse(journalFile.exists())
            assertEquals(UpdateState.InstallStatus.Idle, status())
            assertTrue(claim(futureInfo) is UpdateState.InstallClaim.Claimed)
        }
    }

    @Test
    fun pendingJournalIoFailureIsCaughtAndKeepsHonestInMemoryPendingState() {
        val blocker = File(dir, "blocker-file").apply { writeText("not a directory") }
        val badJournal = File(blocker, "journal.json")
        UpdateState.resetForTests(badJournal)
        UpdateState.logSink = {}
        val abandoned = mutableListOf<Int>()
        UpdateState.sessionAbandoner = {
            abandoned.add(it)
            true
        }
        val op1 = (claim() as UpdateState.InstallClaim.Claimed).operationId
        assertTrue(UpdateState.updateInstallStatus(op1, UpdateState.InstallStatus.Committing))
        // This is the path InstallResultReceiver invokes. Its journal write fails (parent is a
        // file), but it must return true with pending kept in memory and must not throw.
        assertTrue(UpdateState.setPendingUserAction(op1, 404, null))
        assertEquals(UpdateState.InstallStatus.PendingUserAction, status())
        assertEquals(404, UpdateState.pendingUserAction.value!!.sessionId)
        assertEquals(op1, UpdateState.pendingUserAction.value!!.operationId)
        assertTrue(UpdateState.cancelActiveInstall())
        assertEquals(listOf(404), abandoned)
        assertEquals(UpdateState.InstallStatus.Cancelled, status())
    }

    @Test
    fun operationIdsCarryARandomProcessEpochSoRestartedProcessesNeverCollide() {
        val first = OperationIdentityFactory()
        val second = OperationIdentityFactory()
        val firstIds = (1..1000).map { first.next() }
        val secondIds = (1..1000).map { second.next() }
        assertEquals(1000, firstIds.toSet().size)
        assertEquals(1000, secondIds.toSet().size)
        assertTrue("even the same local counter must differ across epochs", firstIds[0] != secondIds[0])
        assertTrue(firstIds.intersect(secondIds.toSet()).isEmpty())
        assertTrue(firstIds[0].startsWith(firstIds[0].substringBeforeLast('-')))
    }
}
