package dev.bluefalcon.peripheral.android

import android.bluetooth.BluetoothGatt
import dev.bluefalcon.core.NoOpLogger
import dev.bluefalcon.peripheral.AdvertiseConfig
import dev.bluefalcon.peripheral.DisconnectResult
import dev.bluefalcon.peripheral.PeripheralConfig
import dev.bluefalcon.peripheral.PeripheralDisconnectTimeoutException
import dev.bluefalcon.peripheral.PeripheralSessionId
import dev.bluefalcon.peripheral.SessionState
import dev.bluefalcon.peripheral.internal.DefaultBlueFalconPeripheral
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `BluetoothGattServer.cancelConnection` returns nothing and only releases this app's hold on the
 * link. `disconnect()` reports [DisconnectResult.Disconnected] only once Android's
 * `onConnectionStateChange(STATE_DISCONNECTED)` closed the session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidPeripheralDisconnectConfirmationTest {

    @Test
    fun disconnectWaitsForAndroidConnectionStateCallback() = runTest {
        val stack = FakeAndroidBluetoothStack()
        val manager = DefaultBlueFalconPeripheral(AndroidPeripheralBackend(stack, NoOpLogger), coroutineContext)
        try {
            manager.start(PeripheralConfig(AdvertiseConfig()))
            stack.emit(AndroidGattEvent.Connected(Id))
            runCurrent()
            val session = manager.sessions.value.single()

            val result = async { session.disconnect() }
            advanceTimeBy(500.milliseconds)
            runCurrent()

            assertEquals(listOf(Id), stack.disconnectedSessions)
            assertFalse(result.isCompleted, "cancelConnection alone must not report Disconnected")
            assertEquals(SessionState.Active, session.state.value)

            stack.emit(AndroidGattEvent.Disconnected(Id, BluetoothGatt.GATT_SUCCESS))
            runCurrent()

            assertEquals(DisconnectResult.Disconnected, result.await())
            assertEquals(SessionState.Closed, session.state.value)
        } finally { manager.close() }
    }

    @Test
    fun linkHeldByAnotherGattServerReportsTimeoutAndKeepsSessionActive() = runTest {
        val stack = FakeAndroidBluetoothStack()
        val manager = DefaultBlueFalconPeripheral(AndroidPeripheralBackend(stack, NoOpLogger), coroutineContext)
        try {
            manager.start(PeripheralConfig(AdvertiseConfig(), disconnectConfirmationTimeout = 3.seconds))
            stack.emit(AndroidGattEvent.Connected(Id))
            runCurrent()
            val session = manager.sessions.value.single()

            val result = async { session.disconnect() }
            advanceTimeBy(3.seconds + 1.milliseconds)
            runCurrent()

            val failed = assertIs<DisconnectResult.Failed>(result.await())
            assertEquals(3.seconds, assertIs<PeripheralDisconnectTimeoutException>(failed.cause).timeout)
            assertEquals(SessionState.Active, session.state.value)

            // The late callback still closes the session.
            stack.emit(AndroidGattEvent.Disconnected(Id, BluetoothGatt.GATT_SUCCESS))
            runCurrent()
            assertEquals(SessionState.Closed, session.state.value)
        } finally { manager.close() }
    }

    private companion object {
        val Id = PeripheralSessionId("AA:BB:CC:DD:EE:FF")
    }
}
