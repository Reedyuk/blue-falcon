package dev.bluefalcon.engine.apple

import dev.bluefalcon.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** [AppleEngineConfiguration.operationTimeout] as applied by [AppleCentralWriteController]. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppleCentralOperationTimeoutTest {
    @Test fun configurationDefaultsToTenSecondsAndKeepsTheOneArgumentConstructor() {
        assertEquals(10.seconds, AppleEngineConfiguration.DEFAULT_OPERATION_TIMEOUT)
        assertEquals(10.seconds, AppleEngineConfiguration().operationTimeout)
        assertEquals(10.seconds, AppleEngineConfiguration("mesh.central").operationTimeout)
        assertEquals(10.seconds, AppleEngineConfiguration(restorationIdentifier = null).operationTimeout)
        assertEquals(45.seconds, AppleEngineConfiguration(operationTimeout = 45.seconds).operationTimeout)
        assertEquals(Duration.INFINITE, AppleEngineConfiguration(operationTimeout = Duration.INFINITE).operationTimeout)
    }

    @Test fun configurationRejectsZeroAndNegativeTimeouts() {
        assertFailsWith<IllegalArgumentException> { AppleEngineConfiguration(operationTimeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { AppleEngineConfiguration(operationTimeout = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { AppleEngineConfiguration(operationTimeout = -Duration.INFINITE) }
    }

    @Test fun configurationEqualityIncludesTheTimeout() {
        assertEquals(AppleEngineConfiguration("id", 30.seconds), AppleEngineConfiguration("id", 30.seconds))
        assertEquals(AppleEngineConfiguration("id", 30.seconds).hashCode(), AppleEngineConfiguration("id", 30.seconds).hashCode())
        assertNotEquals(AppleEngineConfiguration("id", 30.seconds), AppleEngineConfiguration("id"))
        assertTrue("operationTimeout=30s" in AppleEngineConfiguration("id", 30.seconds).toString())
    }

    @Test fun defaultTimeoutStillQuarantinesAfterTenSeconds() = runTest {
        val controller = AppleCentralWriteController(backgroundScope)
        controller.connected(Target())
        val subscription = async { controller.setNotificationSubscription(Subscription(), true) }
        runCurrent(); advanceTimeBy(9_999); runCurrent()
        assertFalse(subscription.isCompleted)
        advanceTimeBy(2); runCurrent()
        assertIs<NotificationSubscriptionResult.Failed>(subscription.await())
        assertNull(controller.currentConnection("peer"))
    }

    /** A pairing dialog answered after 25.8 s, as measured on a device, no longer drops the link. */
    @Test fun longerTimeoutLetsASlowSubscriptionCallbackComplete() = runTest {
        val controller = AppleCentralWriteController(backgroundScope, operationTimeout = 40.seconds)
        controller.connected(Target())
        val subscription = async { controller.setNotificationSubscription(Subscription(), true) }
        runCurrent(); advanceTimeBy(25_800); runCurrent()
        assertFalse(subscription.isCompleted)
        assertNotNull(controller.currentConnection("peer"))
        assertTrue(controller.onNotificationStateUpdated("peer", "characteristic", true, null))
        assertEquals(NotificationSubscriptionResult.Updated(true), subscription.await())
        advanceTimeBy(40_000); runCurrent()
        assertNotNull(controller.currentConnection("peer"), "A completed operation must not leave its watchdog running")
    }

    @Test fun longerTimeoutAppliesToReadsAndWritesAndStillBoundsThem() = runTest {
        val controller = AppleCentralWriteController(backgroundScope, operationTimeout = 40.seconds)
        controller.connected(Target("read"))
        controller.connected(Target("write"))
        val read = async { controller.read(Target("read")) }
        val write = async { controller.write(Target("write"), byteArrayOf(1), CharacteristicWriteType.WithResponse) }
        runCurrent(); advanceTimeBy(39_999); runCurrent()
        assertFalse(read.isCompleted)
        assertFalse(write.isCompleted)
        advanceTimeBy(2); runCurrent()
        assertIs<AppleReadOutcome.Failed>(read.await())
        assertIs<CharacteristicWriteResult.Failed>(write.await())
        assertNull(controller.currentConnection("read"))
        assertNull(controller.currentConnection("write"))
    }

    @Test fun subMillisecondTimeoutIsHonoured() = runTest {
        val controller = AppleCentralWriteController(backgroundScope, operationTimeout = 1.milliseconds)
        controller.connected(Target())
        val read = async { controller.read(Target()) }
        runCurrent(); advanceTimeBy(2); runCurrent()
        assertIs<AppleReadOutcome.Failed>(read.await())
    }

    @Test fun infiniteTimeoutSchedulesNoWatchdog() = runTest {
        var scheduled = 0
        val controller = AppleCentralWriteController(
            backgroundScope,
            operationTimeout = Duration.INFINITE,
        )
        controller.connected(Target())
        val subscription = async { controller.setNotificationSubscription(Subscription(), true) }
        runCurrent(); advanceTimeBy(24.hours); runCurrent()
        assertFalse(subscription.isCompleted)
        assertNotNull(controller.currentConnection("peer"))
        assertTrue(controller.onNotificationStateUpdated("peer", "characteristic", true, null))
        assertEquals(NotificationSubscriptionResult.Updated(true), subscription.await())

        val counting = AppleCentralWriteController(
            backgroundScope,
            operationTimeout = Duration.INFINITE,
            scheduleTimeout = { scheduled++; Job() },
        )
        counting.connected(Target())
        val read = async { counting.read(Target()) }
        runCurrent()
        assertEquals(1, scheduled, "An injected scheduler still owns the timer; INFINITE only changes the default")
        assertTrue(counting.onCharacteristicValueReceived("peer", "characteristic", byteArrayOf(1), null))
        assertIs<AppleReadOutcome.Success>(read.await())
    }

    @Test fun infiniteTimeoutLeavesALostCallbackPendingUntilDisconnect() = runTest {
        val controller = AppleCentralWriteController(backgroundScope, operationTimeout = Duration.INFINITE)
        controller.connected(Target())
        val read = async { controller.read(Target()) }
        runCurrent(); advanceTimeBy(24.hours); runCurrent()
        assertFalse(read.isCompleted)
        assertTrue(controller.disconnected("peer"))
        assertEquals(AppleReadOutcome.Disconnected, read.await())
    }

    private class Subscription(override val peripheralUuid: String = "peer") : AppleNotificationTarget {
        override val characteristicUuid = Uuid.parse("00000000-0000-0000-0000-000000000001")
        override val characteristicIdentity = "characteristic"
        override val connected = true
        override suspend fun setNotifyValue(enabled: Boolean) = Unit
    }

    private class Target(override val peripheralUuid: String = "peer") : AppleCentralWriteTarget, AppleCentralReadTarget {
        override val characteristicUuid = "characteristic"
        override val connected = true
        override val canSendWithoutResponse = true
        override fun maximumWriteValueLength(writeType: CharacteristicWriteType) = 512
        override fun writeValue(payload: ByteArray, writeType: CharacteristicWriteType) = Unit
        override fun readValue() = Unit
    }
}
