package dev.bluefalcon.engine.watchos

import kotlin.test.Test
import kotlin.test.assertTrue

class WatchosEngineDelegationTest {

    @Test
    fun `public wrapper exposes shared Apple central capabilities`() {
        val engine = WatchosEngine()

        assertTrue(engine.centralCapabilities.reliableWriteResults)
        assertTrue(engine.centralCapabilities.writeWithoutResponseReadiness)
        assertTrue(engine.centralCapabilities.perConnectionMaximumWriteLength)
        assertTrue(engine.centralCapabilities.notificationSubscriptionResults)
    }
}
