package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreparedAutoRedirectTest {
    @Test
    fun aRejectedCredentialIsClearedSoTheNextApplyCanUseTheNewSession() {
        val credential = PreparedAutoRedirect<String>()
        credential.mark(7L, "session-A")
        assertEquals(7L, credential.expectedEpoch())

        // The recheck rejected replacement B; the caller clears the stale A credential.
        credential.clear()
        assertEquals(0L, credential.expectedEpoch())

        // The next independent apply binds B and succeeds.
        credential.mark(8L, "session-B")
        val taken = credential.take()
        assertEquals(8L, taken?.first)
        assertEquals("session-B", taken?.second)
        assertNull(credential.take())
    }
}
