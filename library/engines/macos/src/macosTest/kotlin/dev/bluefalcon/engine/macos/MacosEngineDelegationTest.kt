package dev.bluefalcon.engine.macos

import dev.bluefalcon.engine.apple.AppleEngineConfiguration
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MacosEngineDelegationTest {

    @Test
    fun `public wrapper exposes shared Apple central capabilities`() {
        val engine = MacosEngine()

        assertTrue(engine.centralCapabilities.reliableWriteResults)
        assertTrue(engine.centralCapabilities.writeWithoutResponseReadiness)
        assertTrue(engine.centralCapabilities.perConnectionMaximumWriteLength)
        assertTrue(engine.centralCapabilities.notificationSubscriptionResults)
    }

    @Test
    fun `engine accepts a configuration`() {
        val engine = MacosEngine(AppleEngineConfiguration(operationTimeout = 40.seconds))

        assertFalse(engine.isScanning)
        assertTrue(engine.centralCapabilities.notificationSubscriptionResults)
    }
}
