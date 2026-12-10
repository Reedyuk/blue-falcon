package dev.bluefalcon.core

import dev.bluefalcon.core.mocks.FakeBlueFalconEngine
import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectionPriorityResultTest {

    @Test
    fun facadeReturnsTheEngineResult() {
        val engine = FakeBlueFalconEngine()
        val client = BlueFalcon(engine)
        val peer = engine.createFakePeripheral("peer")

        engine.connectionPriorityResult = ConnectionPriorityResult.Rejected
        assertEquals(
            ConnectionPriorityResult.Rejected,
            client.requestConnectionPriorityWithResult(peer, ConnectionPriority.High),
        )
        assertEquals(ConnectionPriority.High, engine.lastConnectionPriority)

        engine.connectionPriorityResult = ConnectionPriorityResult.Requested
        assertEquals(
            ConnectionPriorityResult.Requested,
            client.requestConnectionPriorityWithResult(peer, ConnectionPriority.Balanced),
        )
        assertEquals(ConnectionPriority.Balanced, engine.lastConnectionPriority)
    }

    @Test
    fun engineWithoutTheOverrideReportsUnsupported() {
        val inner = FakeBlueFalconEngine()
        val engine = object : BlueFalconEngine by inner {
            override fun requestConnectionPriorityWithResult(
                peripheral: BluetoothPeripheral,
                priority: ConnectionPriority,
            ): ConnectionPriorityResult = super<BlueFalconEngine>.requestConnectionPriorityWithResult(peripheral, priority)
        }

        assertEquals(
            ConnectionPriorityResult.Unsupported,
            BlueFalcon(engine).requestConnectionPriorityWithResult(
                inner.createFakePeripheral("peer"),
                ConnectionPriority.High,
            ),
        )
        assertEquals(null, inner.lastConnectionPriority)
    }

    @Test
    fun wrapperEngineDelegatesTheResult() {
        val inner = FakeBlueFalconEngine().apply { connectionPriorityResult = ConnectionPriorityResult.Disconnected }
        val wrapper = object : BlueFalconEngine by inner {}

        assertEquals(
            ConnectionPriorityResult.Disconnected,
            BlueFalcon(wrapper).requestConnectionPriorityWithResult(
                inner.createFakePeripheral("peer"),
                ConnectionPriority.Low,
            ),
        )
    }
}
