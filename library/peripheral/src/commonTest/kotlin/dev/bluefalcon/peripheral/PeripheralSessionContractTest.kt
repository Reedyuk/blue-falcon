package dev.bluefalcon.peripheral

import dev.bluefalcon.core.toUuid
import dev.bluefalcon.peripheral.fake.FakePeripheralBackend
import dev.bluefalcon.peripheral.internal.DefaultBlueFalconPeripheral
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PeripheralSessionContractTest {

    @Test
    fun sessionOpenAndDuplicateOpenPublishOneStableSession() = runTest {
        val (backend, peripheral) = startedPeripheral()

        backend.openSession(SessionId, maximumUpdateValueLength = 20)
        runCurrent()
        val session = peripheral.sessions.value.single()

        backend.openSession(SessionId, maximumUpdateValueLength = 42)
        runCurrent()

        assertEquals(1, peripheral.sessions.value.size)
        assertSame(session, peripheral.sessions.value.single())
        assertEquals(42, session.maximumUpdateValueLength.value)
    }

    @Test
    fun subscriptionAndMtuUpdatesAreScopedAndCopiedAtCallbackBoundary() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        backend.openSession(OtherSessionId)
        runCurrent()
        val session = peripheral.sessions.value.single { it.id == SessionId }
        val other = peripheral.sessions.value.single { it.id == OtherSessionId }
        val mutableSubscriptions = mutableSetOf(CharacteristicId)

        backend.updateSubscriptions(SessionId, mutableSubscriptions)
        mutableSubscriptions.clear()
        backend.updateMaximumValueLength(SessionId, 61)
        runCurrent()

        assertEquals(setOf(CharacteristicId), session.subscriptions.value)
        assertEquals(61, session.maximumUpdateValueLength.value)
        assertTrue(other.subscriptions.value.isEmpty())
        assertEquals(null, other.maximumUpdateValueLength.value)
    }

    @Test
    fun notifyCopiesValueAndTargetsOwningSession() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()
        val value = byteArrayOf(1, 2, 3)
        backend.mutateNotificationInput = true

        val result = session.notify(
            characteristic = CharacteristicId,
            value = value,
            mode = NotificationMode.Indication,
        )

        assertEquals(NotificationResult.Sent, result)
        assertContentEquals(byteArrayOf(1, 2, 3), value)
        assertEquals(SessionId, backend.lastNotificationSessionId)
        assertEquals(CharacteristicId, backend.lastNotificationCharacteristic)
        assertContentEquals(byteArrayOf(1, 2, 3), backend.lastNotificationValue)
        assertEquals(NotificationMode.Indication, backend.lastNotificationMode)
    }

    @Test
    fun disconnectTargetsOwningSession() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()
        backend.closeSessionOnDisconnect = true

        assertEquals(DisconnectResult.Disconnected, session.disconnect())
        assertEquals(listOf(SessionId), backend.disconnectSessionIds)
        assertTrue(session.state.value != SessionState.Active)
    }

    @Test
    fun disconnectReturnsOnlyAfterThePlatformReportsClosure() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()

        val result = async { session.disconnect() }
        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(result.isCompleted)
        assertEquals(SessionState.Active, session.state.value)

        backend.closeSession(SessionId)
        runCurrent()

        assertEquals(DisconnectResult.Disconnected, result.await())
        assertEquals(SessionState.Closed, session.state.value)
    }

    @Test
    fun disconnectWithoutClosureReportFailsAndKeepsTheSessionActive() = runTest {
        val (backend, peripheral) = startedPeripheral(
            PeripheralConfig(AdvertiseConfig(), disconnectConfirmationTimeout = 2.seconds),
        )
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()

        val result = async { session.disconnect() }
        advanceTimeBy(2.seconds + 1.milliseconds)
        runCurrent()

        val failure = assertIs<DisconnectResult.Failed>(result.await())
        val timeout = assertIs<PeripheralDisconnectTimeoutException>(failure.cause)
        assertEquals(SessionId, timeout.sessionId)
        assertEquals(2.seconds, timeout.timeout)
        assertEquals(SessionState.Active, session.state.value)
        assertSame(session, peripheral.sessions.value.single())
        assertEquals(
            NotificationResult.Sent,
            session.notify(CharacteristicId, byteArrayOf(1)),
        )
    }

    @Test
    fun disconnectDoesNotWaitWhereThePlatformReportsNoClosure() = runTest {
        val backend = FakePeripheralBackend(capabilities = NoLifecycleCapabilities)
        val peripheral = DefaultBlueFalconPeripheral(backend, coroutineContext)
        peripheral.start(PeripheralConfig(AdvertiseConfig()))
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()

        assertEquals(DisconnectResult.Disconnected, session.disconnect())
        assertEquals(SessionState.Active, session.state.value)
    }

    @Test
    fun failedDisconnectRequestDoesNotWait() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()
        val cause = IllegalStateException("refused")
        backend.disconnectResult = DisconnectResult.Failed(cause)

        assertEquals(DisconnectResult.Failed(cause), session.disconnect())
        assertEquals(SessionState.Active, session.state.value)
    }

    @Test
    fun disconnectConfirmationTimeoutMustBePositiveAndFinite() {
        assertFailsWith<IllegalArgumentException> {
            PeripheralConfig(AdvertiseConfig(), disconnectConfirmationTimeout = Duration.ZERO)
        }
        assertFailsWith<IllegalArgumentException> {
            PeripheralConfig(AdvertiseConfig(), disconnectConfirmationTimeout = Duration.INFINITE)
        }
        assertEquals(5.seconds, PeripheralConfig(AdvertiseConfig()).disconnectConfirmationTimeout)
    }

    @Test
    fun readinessReachesManagerAndMatchingSession() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()
        val managerReadiness = async(UnconfinedTestDispatcher(testScheduler)) {
            peripheral.notificationReadiness.first()
        }
        val sessionReadiness = async(UnconfinedTestDispatcher(testScheduler)) {
            session.notificationReady.first()
        }

        backend.signalNotificationReady(NotificationReadiness.Session(SessionId))
        runCurrent()

        assertEquals(NotificationReadiness.Session(SessionId), managerReadiness.await())
        assertEquals(Unit, sessionReadiness.await())
    }

    @Test
    fun managerReadinessIsBroadcastToEveryCollector() = runTest {
        val (backend, peripheral) = startedPeripheral()
        val firstReadiness = async(UnconfinedTestDispatcher(testScheduler)) {
            withTimeoutOrNull(1.milliseconds) {
                peripheral.notificationReadiness.first()
            }
        }
        val secondReadiness = async(UnconfinedTestDispatcher(testScheduler)) {
            withTimeoutOrNull(1.milliseconds) {
                peripheral.notificationReadiness.first()
            }
        }

        backend.signalNotificationReady(NotificationReadiness.Manager)
        runCurrent()

        assertEquals(NotificationReadiness.Manager, firstReadiness.await())
        assertEquals(NotificationReadiness.Manager, secondReadiness.await())
    }

    @Test
    fun readinessStateRetainsEpochsWhenHintCollectorIsSlow() = runTest {
        val backend = FakePeripheralBackend()
        val peripheral = DefaultBlueFalconPeripheral(
            backend = backend,
            coroutineContext = coroutineContext,
            eventCapacity = 1,
        )
        peripheral.start(PeripheralConfig(AdvertiseConfig()))
        backend.openSession(SessionId)
        runCurrent()
        val releaseCollector = CompletableDeferred<Unit>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            peripheral.notificationReadiness.collect {
                releaseCollector.await()
            }
        }

        repeat(100) {
            backend.signalNotificationReady(NotificationReadiness.Session(SessionId))
        }
        runCurrent()

        assertEquals(
            100L,
            peripheral.notificationReadinessState.value.sessionEpochs[SessionId],
        )
        collector.cancelAndJoin()
    }

    @Test
    fun sessionReadinessEpochDoesNotRepeatWhenSessionIdIsReused() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        backend.signalNotificationReady(NotificationReadiness.Session(SessionId))
        runCurrent()
        val firstEpoch = peripheral.notificationReadinessState.value.sessionEpochs[SessionId]

        backend.closeSession(SessionId)
        backend.openSession(SessionId)
        backend.signalNotificationReady(NotificationReadiness.Session(SessionId))
        runCurrent()

        assertEquals(
            firstEpoch?.plus(1L),
            peripheral.notificationReadinessState.value.sessionEpochs[SessionId],
        )
    }

    @Test
    fun managerReadinessFlowCompletesWhenPeripheralCloses() = runTest {
        val (_, peripheral) = startedPeripheral()
        val collected = backgroundScope.async(UnconfinedTestDispatcher(testScheduler)) {
            peripheral.notificationReadiness.toList()
        }

        peripheral.close()
        runCurrent()

        assertTrue(collected.isCompleted)
        assertEquals(emptyList(), collected.await())
    }

    @Test
    fun closeDoesNotWaitForSlowReadinessCollector() = runTest {
        val backend = FakePeripheralBackend()
        val peripheral = DefaultBlueFalconPeripheral(
            backend = backend,
            coroutineContext = coroutineContext,
            eventCapacity = 1,
        )
        peripheral.start(PeripheralConfig(AdvertiseConfig()))
        val releaseCollector = CompletableDeferred<Unit>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            peripheral.notificationReadiness.collect {
                releaseCollector.await()
            }
        }
        repeat(100) {
            backend.signalNotificationReady(NotificationReadiness.Manager)
        }
        runCurrent()

        val closing = async(UnconfinedTestDispatcher(testScheduler)) {
            peripheral.close()
        }
        runCurrent()

        assertTrue(closing.isCompleted)
        closing.await()
        collector.cancelAndJoin()
    }

    @Test
    fun slowReadinessCollectorDoesNotBlockLaterSessionClose() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val releaseCollector = CompletableDeferred<Unit>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            peripheral.notificationReadiness.collect {
                releaseCollector.await()
            }
        }
        repeat(100) {
            backend.signalNotificationReady(NotificationReadiness.Manager)
        }
        backend.closeSession(SessionId)
        runCurrent()

        assertTrue(peripheral.sessions.value.isEmpty())
        collector.cancelAndJoin()
    }

    @Test
    fun managerReadinessReachesEveryActiveSession() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        backend.openSession(OtherSessionId)
        runCurrent()
        val sessions = peripheral.sessions.value.associateBy { it.id }
        val firstReadiness = async(UnconfinedTestDispatcher(testScheduler)) {
            withTimeoutOrNull(1.milliseconds) {
                sessions.getValue(SessionId).notificationReady.first()
            }
        }
        val secondReadiness = async(UnconfinedTestDispatcher(testScheduler)) {
            withTimeoutOrNull(1.milliseconds) {
                sessions.getValue(OtherSessionId).notificationReady.first()
            }
        }

        backend.signalNotificationReady(NotificationReadiness.Manager)
        runCurrent()

        assertEquals(Unit, firstReadiness.await())
        assertEquals(Unit, secondReadiness.await())
    }

    @Test
    fun sessionCloseRemovesSessionAndRejectsLaterOperations() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()

        backend.closeSession(SessionId)
        runCurrent()

        assertTrue(peripheral.sessions.value.isEmpty())
        assertEquals(SessionState.Closed, session.state.value)
        assertEquals(
            NotificationResult.Disconnected,
            session.notify(CharacteristicId, byteArrayOf(1)),
        )
        assertEquals(DisconnectResult.AlreadyDisconnected, session.disconnect())
        assertEquals(null, backend.lastNotificationSessionId)
        assertTrue(backend.disconnectSessionIds.isEmpty())
    }

    @Test
    fun firstSubscriptionCreatesSessionAndInactivityWaitsForFinalUnsubscribe() = runTest {
        val backend = FakePeripheralBackend(
            capabilities = PeripheralCapabilities.Unsupported.copy(
                localGattServer = true,
                connectionLifecycleVisibility = false,
            ),
        )
        val peripheral = DefaultBlueFalconPeripheral(backend, coroutineContext)
        peripheral.start(
            PeripheralConfig(
                advertiseConfig = AdvertiseConfig(),
                inactiveSessionTimeout = 100.milliseconds,
            ),
        )

        backend.updateSubscriptions(SessionId, setOf(CharacteristicId))
        runCurrent()
        val session = peripheral.sessions.value.single()

        advanceTimeBy(500)
        runCurrent()
        assertEquals(SessionState.Active, session.state.value)

        backend.updateSubscriptions(SessionId, emptySet())
        runCurrent()
        advanceTimeBy(99)
        runCurrent()
        assertEquals(SessionState.Active, session.state.value)

        advanceTimeBy(1)
        runCurrent()
        assertTrue(peripheral.sessions.value.isEmpty())
        assertEquals(SessionState.Closed, session.state.value)
    }

    @Test
    fun stopCanReachBackendWhileNotificationIsSuspended() = runTest {
        val (backend, peripheral) = startedPeripheral()
        backend.openSession(SessionId)
        runCurrent()
        val session = peripheral.sessions.value.single()
        backend.blockNotificationsUntilStop()
        val notification = async(UnconfinedTestDispatcher(testScheduler)) {
            withTimeoutOrNull(100.milliseconds) {
                session.notify(CharacteristicId, byteArrayOf(1))
            }
        }
        runCurrent()

        val stop = async(UnconfinedTestDispatcher(testScheduler)) { peripheral.stop() }
        runCurrent()

        assertEquals(1, backend.stopCalls)
        stop.await()
        assertEquals(NotificationResult.Disconnected, notification.await())
        assertEquals(SessionState.Closed, session.state.value)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.startedPeripheral(
        config: PeripheralConfig = PeripheralConfig(AdvertiseConfig()),
    ): Pair<FakePeripheralBackend, DefaultBlueFalconPeripheral> {
        val backend = FakePeripheralBackend()
        val peripheral = DefaultBlueFalconPeripheral(backend, coroutineContext)
        peripheral.start(config)
        return backend to peripheral
    }

    private companion object {
        val NoLifecycleCapabilities = PeripheralCapabilities(
            localGattServer = true,
            connectableAdvertising = true,
            multiCentral = true,
            targetedNotifications = true,
            notificationReadiness = true,
            maximumUpdateValueLength = true,
            forcedDisconnect = true,
            connectionLifecycleVisibility = false,
            preparedWrites = true,
            stateRestoration = false,
        )
        val SessionId = PeripheralSessionId("central-1")
        val OtherSessionId = PeripheralSessionId("central-2")
        val CharacteristicId = GattCharacteristicId(
            "00002a37-0000-1000-8000-00805f9b34fb".toUuid(),
        )
    }
}
