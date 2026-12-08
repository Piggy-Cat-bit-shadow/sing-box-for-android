package io.nekohasekai.sfa.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The epoch is the single authority on whether a resolving loop may publish.
 *
 * These are the two defects the class exists for, written as cases:
 *
 *  1. a later event must beat an older loop (the stale-writer bug), and
 *  2. a "no network" event must ALSO beat it - the historical epoch returned before bumping, so a
 *     loop for the previous network still looked like the winner and announced an interface the
 *     device had left.
 */
class InterfaceResolutionEpochTest {

    @Test
    fun aNewAttemptBeatsEveryOlderOne() {
        val epoch = InterfaceResolutionEpoch()
        val first = epoch.beginAttempt()
        val second = epoch.beginAttempt()

        assertFalse(epoch.isWinner(first))
        assertTrue(epoch.isWinner(second))
        assertEquals(second, epoch.currentAttempt)
    }

    @Test
    fun theLostNetworkEventAlsoBeatstheOlderLoop() {
        // The defect: the "no network" branch published "" without opening an attempt, so a loop for
        // the network that had just gone away was still a winner and announced it afterwards.
        val epoch = InterfaceResolutionEpoch()
        val loopForTheOldNetwork = epoch.beginAttempt()

        val lostNetwork = epoch.beginAttempt()

        assertFalse(epoch.isWinner(loopForTheOldNetwork))
        assertTrue(epoch.isWinner(lostNetwork))
    }

    @Test
    fun aListenerRegistrationChangeBeatsAnInFlightResolution() {
        val epoch = InterfaceResolutionEpoch()
        val inFlight = epoch.beginAttempt()

        // startListener/stopListener open an attempt: who may publish changed, and the in-flight
        // answer was computed for the previous set of listeners.
        val afterRegistration = epoch.beginAttempt()

        assertFalse(epoch.isWinner(inFlight))
        assertTrue(epoch.isWinner(afterRegistration))
    }

    @Test
    fun concurrentAttemptsHaveExactlyOneWinner() {
        val epoch = InterfaceResolutionEpoch()
        val tokens = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val threads = (1..8).map {
            Thread { tokens.add(epoch.beginAttempt()) }.apply { start() }
        }
        threads.forEach { it.join() }

        val current = epoch.currentAttempt
        assertEquals(1, tokens.count { it == current })
        assertEquals(8, tokens.size)
    }
}
