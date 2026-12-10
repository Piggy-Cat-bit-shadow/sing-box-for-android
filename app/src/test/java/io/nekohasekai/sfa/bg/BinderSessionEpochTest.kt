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
}
