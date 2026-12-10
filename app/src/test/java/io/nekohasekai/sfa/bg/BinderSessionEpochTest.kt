package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BinderSessionEpochTest {
    @Test
    fun lateConnectAfterCancelIsStale() {
        val sessions = BinderSessionEpoch()
        val epoch = sessions.begin()
        sessions.cancel(epoch)
        assertFalse(sessions.isCurrent(epoch))
        // A late onServiceConnected for the cancelled epoch must not satisfy a later prepare.
        assertFalse(sessions.matchesPrepared(epoch))
        val next = sessions.begin()
        assertTrue(sessions.isCurrent(next))
    }

    @Test
    fun oldDisconnectDoesNotClearTheNewSession() {
        val sessions = BinderSessionEpoch()
        val first = sessions.begin()
        val second = sessions.begin()
        assertFalse(sessions.disconnected(first))
        assertTrue(sessions.isCurrent(second))
        assertEquals(second, sessions.current)
    }

    @Test
    fun readyCredentialDoesNotSurviveAReplacement() {
        val sessions = BinderSessionEpoch()
        val prepared = sessions.begin()
        assertTrue(sessions.matchesPrepared(prepared))
        val replacement = sessions.begin()
        assertFalse(sessions.matchesPrepared(prepared))
        assertTrue(sessions.matchesPrepared(replacement))
    }

    @Test
    fun recheckRejectsAReplacementBetweenPrepareAndRecheck() {
        // First preparation: no saved session yet.
        assertTrue(preparationSessionMatches(0L, 7L))
        // Same session on recheck.
        assertTrue(preparationSessionMatches(7L, 7L))
        // A replaced before the recheck started: the saved session is no longer current.
        assertFalse(preparationSessionMatches(7L, 8L))
    }

    @Test
    fun freshApplyAfterDisconnectAndRebindIsAllowed() {
        val sessions = BinderSessionEpoch()
        val a = sessions.begin()
        // A disconnected while B was not connected; the epoch advanced.
        sessions.disconnected(a)
        // The next independent apply binds B; that is a second advance.
        val b = sessions.begin()
        // A fresh apply has no saved credential (expected 0), so B is allowed.
        assertTrue(preparationSessionMatches(0L, b))
        // The old apply's recheck of A is still rejected.
        assertFalse(preparationSessionMatches(a, b))
    }
}
