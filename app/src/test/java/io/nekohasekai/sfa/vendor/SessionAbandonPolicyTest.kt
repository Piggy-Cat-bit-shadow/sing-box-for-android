package io.nekohasekai.sfa.vendor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Polish #1: `PackageInstaller.getSessionInfo(int)` exists since API 21, so an already-gone session
 * must clear the recovery on API 21-28 too (the old SDK>=Q gate left those versions stuck forever).
 */
class SessionAbandonPolicyTest {
    @Test
    fun api21To28AlsoConfirmAnAlreadyGoneSession() {
        for (sdk in 21..28) {
            assertTrue("lookup is available on API $sdk", SessionAbandonPolicy.shouldConfirmGone(sdk))
            assertTrue(
                "an explicit 'no such session' lookup must clear recovery on API $sdk",
                SessionAbandonPolicy.isAlreadyGone(sessionInfoFound = false, sdkInt = sdk),
            )
        }
    }

    @Test
    fun existingOrUnknownSessionNeverClearsRecoveryOnAnyApi() {
        for (sdk in 21..37) {
            assertFalse(SessionAbandonPolicy.isAlreadyGone(sessionInfoFound = true, sdkInt = sdk))
            assertFalse("a failed lookup must stay conservative on API $sdk", SessionAbandonPolicy.isAlreadyGone(null, sdk))
        }
    }

    @Test
    fun theOldSdk29GateWouldHaveReturnedFalseForTheSameApi28Observation() {
        val oldGateResult = 28 >= 29 && false == false
        assertFalse(oldGateResult)
        assertTrue(SessionAbandonPolicy.isAlreadyGone(sessionInfoFound = false, sdkInt = 28))
    }
}
