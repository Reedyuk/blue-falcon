package dev.bluefalcon.engine.android

import dev.bluefalcon.core.ConnectionPriorityResult
import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectionPriorityResultTest {
    @Test
    fun noCurrentGattIsDisconnected() {
        assertEquals(ConnectionPriorityResult.Disconnected, connectionPriorityResultOf(emptyList()))
    }

    @Test
    fun androidTrueIsRequestedAndFalseIsRejected() {
        assertEquals(ConnectionPriorityResult.Requested, connectionPriorityResultOf(listOf(true)))
        assertEquals(ConnectionPriorityResult.Rejected, connectionPriorityResultOf(listOf(false)))
    }

    @Test
    fun anyAcceptingGattCountsAsRequested() {
        assertEquals(ConnectionPriorityResult.Requested, connectionPriorityResultOf(listOf(false, true)))
        assertEquals(ConnectionPriorityResult.Rejected, connectionPriorityResultOf(listOf(false, false)))
    }
}
