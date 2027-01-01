package dev.bluefalcon.peripheral.android

import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidSessionHoldsTest {
    private val cancelled = mutableListOf<String>()
    private val holds = AndroidSessionHolds<String>(cancelled::add)
    private var connects = 0

    private fun hold(target: String = "a", taken: Boolean = true) = holds.hold(target) { connects++; taken }

    @Test fun nothingIsHeldOrCancelledByItself() {
        holds.ended("a")
        holds.close()
        assertEquals(0, connects)
        assertEquals(emptyList(), cancelled)
    }

    @Test fun aSecondHoldCallsAndroidOnlyOnce() {
        assertTrue(hold())
        assertTrue(hold())
        assertEquals(1, connects)
    }

    @Test fun aRefusedHoldIsNotKeptAndCanBeTriedAgain() {
        assertFalse(hold(taken = false))
        holds.ended("a")
        assertEquals(emptyList(), cancelled)
        assertTrue(hold())
        assertEquals(2, connects)
    }

    @Test fun theEndOfAHeldConnectionTakesTheDialBackOnce() {
        hold()
        holds.ended("a")
        holds.ended("a")
        assertEquals(listOf("a"), cancelled)
    }

    @Test fun afterADisconnectTheEndCancelsNothingMore() {
        hold()
        holds.givenUp("a")
        holds.ended("a")
        assertEquals(emptyList(), cancelled)
    }

    @Test fun aConnectionThatOutlivedADisconnectCanBeHeldAgain() {
        hold()
        holds.givenUp("a")
        assertTrue(hold())
        assertEquals(2, connects)
    }

    @Test fun closingTheServerGivesUpEveryHoldAndOnlyThose() {
        hold("a")
        hold("b")
        hold("c", taken = false)
        holds.close()
        holds.close()
        assertEquals(listOf("a", "b"), cancelled)
    }

    /** As in the framework stack: a live check and the hold under the lock, the end of the connection under the same. */
    @Test fun aHoldRacingTheEndOfItsConnectionNeverStays() = repeat(500) {
        val lock = Any()
        val dials = mutableSetOf<String>()
        val raced = AndroidSessionHolds<String>(dials::remove)
        var live = true
        val together = CyclicBarrier(2)
        val holder = thread {
            together.await()
            synchronized(lock) { if (live) raced.hold("a") { dials.add("a") } }
        }
        val end = thread {
            together.await()
            synchronized(lock) { live = false; raced.ended("a") }
        }
        holder.join()
        end.join()
        assertEquals(emptySet(), dials)
    }
}
