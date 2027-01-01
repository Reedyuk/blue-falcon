package dev.bluefalcon.peripheral.android

import android.bluetooth.BluetoothGatt
import dev.bluefalcon.core.NoOpLogger
import dev.bluefalcon.peripheral.AdvertiseConfig
import dev.bluefalcon.peripheral.HoldResult
import dev.bluefalcon.peripheral.PeripheralConfig
import dev.bluefalcon.peripheral.PeripheralSession
import dev.bluefalcon.peripheral.PeripheralSessionId
import dev.bluefalcon.peripheral.internal.DefaultBlueFalconPeripheral
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidPeripheralHoldTest {
    private val stack = FakeAndroidBluetoothStack()
    private val target = Target()

    @Test fun aLiveSessionIsHeldOnRequestOnly() = session { session ->
        assertEquals(0, target.holds)
        assertEquals(HoldResult.Held, session.hold())
        assertEquals(1, target.holds)
    }

    @Test fun androidsRefusalIsReported() = session { session ->
        target.taken = false
        assertIs<HoldResult.Failed>(session.hold())
    }

    @Test fun anEndedSessionIsNotHeld() = session { session ->
        stack.emit(AndroidGattEvent.Disconnected(Id, BluetoothGatt.GATT_SUCCESS, target))
        runCurrent()
        assertIs<HoldResult.Failed>(session.hold())
        assertEquals(0, target.holds)
    }

    @Test fun anOldSessionDoesNotHoldTheNextOneOfTheSameAddress() = session { old ->
        stack.emit(AndroidGattEvent.Disconnected(Id, BluetoothGatt.GATT_SUCCESS, target))
        val next = Target()
        stack.emit(AndroidGattEvent.Connected(Id, next))
        runCurrent()
        assertIs<HoldResult.Failed>(old.hold())
        assertEquals(0, next.holds)
    }

    @Test fun aHoldAskedForAsTheConnectionEndsDoesNotHang() = session { session ->
        val result = async { session.hold() }
        stack.emit(AndroidGattEvent.Disconnected(Id, BluetoothGatt.GATT_SUCCESS, target))
        runCurrent()
        assertIs<HoldResult.Failed>(result.await())
    }

    private fun session(test: suspend TestScope.(PeripheralSession) -> Unit) = runTest {
        val manager = DefaultBlueFalconPeripheral(AndroidPeripheralBackend(stack, NoOpLogger), coroutineContext)
        try {
            manager.start(PeripheralConfig(AdvertiseConfig()))
            stack.emit(AndroidGattEvent.Connected(Id, target))
            runCurrent()
            test(manager.sessions.value.single())
        } finally {
            manager.close()
        }
    }

    private class Target : AndroidSessionTarget {
        var holds = 0
        var taken = true

        override fun isCurrent() = true
        override fun sendResponse(response: AndroidGattResponse) = true
        override fun notify(request: AndroidNotificationRequest) = AndroidNotificationStartResult.Accepted
        override fun disconnect() = true
        override fun hold() = taken.also { if (it) holds++ }
    }

    private companion object {
        val Id = PeripheralSessionId("AA:BB:CC:DD:EE:FF")
    }
}
