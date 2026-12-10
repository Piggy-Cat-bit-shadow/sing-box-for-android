package io.nekohasekai.sfa.bg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartGenerationTest {
    @Test
    fun stopBeforeTheDispatchedTaskRunsMakesItStale() {
        val generations = StartGeneration()
        val dispatched = generations.begin()
        // Stop lands after Starting was published but before the coroutine gets to run.
        generations.cancel()
        assertFalse(generations.isCurrent(dispatched))
    }

    @Test
    fun aNewStartIsCurrentAfterTheCancelledOne() {
        val generations = StartGeneration()
        val first = generations.begin()
        generations.cancel()
        val second = generations.begin()
        assertFalse(generations.isCurrent(first))
        assertTrue(generations.isCurrent(second))
    }
}
