package dev.bluefalcon.peripheral.internal

import dev.bluefalcon.peripheral.DisconnectResult
import dev.bluefalcon.peripheral.GattCharacteristicId
import dev.bluefalcon.peripheral.HoldResult
import dev.bluefalcon.peripheral.NotificationMode
import dev.bluefalcon.peripheral.NotificationResult
import dev.bluefalcon.peripheral.PeripheralDisconnectTimeoutException
import dev.bluefalcon.peripheral.PeripheralSession
import dev.bluefalcon.peripheral.PeripheralLifecycleException
import dev.bluefalcon.peripheral.PeripheralSessionId
import dev.bluefalcon.peripheral.SessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

internal class DefaultPeripheralSession(
    override val id: PeripheralSessionId,
    private val backend: PeripheralBackend,
    internal val token: BackendSessionToken = BackendSessionToken(id),
    parentJob: Job,
    maximumUpdateValueLength: Int?,
    /** How long [disconnect] waits for the platform's closure report; null where none comes. */
    private val disconnectConfirmationTimeout: Duration? = null,
) : PeripheralSession {

    private val stateMutex = Mutex()
    private val backendOperationMutex = Mutex()
    private val sessionJob = SupervisorJob(parentJob)

    private val mutableState = MutableStateFlow<SessionState>(SessionState.Active)
    override val state: StateFlow<SessionState> = mutableState.asStateFlow()

    private val mutableSubscriptions = MutableStateFlow<Set<GattCharacteristicId>>(emptySet())
    override val subscriptions: StateFlow<Set<GattCharacteristicId>> =
        mutableSubscriptions.asStateFlow()

    private val mutableMaximumUpdateValueLength = MutableStateFlow(maximumUpdateValueLength)
    override val maximumUpdateValueLength: StateFlow<Int?> =
        mutableMaximumUpdateValueLength.asStateFlow()

    private val readinessChannel = Channel<Unit>(Channel.CONFLATED)
    override val notificationReady: Flow<Unit> = readinessChannel.receiveAsFlow()

    internal val hasActiveSubscriptions: Boolean
        get() = mutableSubscriptions.value.isNotEmpty()

    override suspend fun notify(
        characteristic: GattCharacteristicId,
        value: ByteArray,
        mode: NotificationMode,
    ): NotificationResult {
        val copiedValue = value.copyOf()
        val callerContext = currentCoroutineContext()
        val operation = stateMutex.withLock {
            if (mutableState.value != SessionState.Active || !token.isCurrent()) {
                return@withLock null
            }

            CoroutineScope(callerContext.minusKey(Job) + sessionJob).async(
                start = CoroutineStart.LAZY,
            ) {
                backendOperationMutex.withLock {
                    if (!token.isCurrent()) return@withLock NotificationResult.Disconnected
                    backend.notify(
                        token = token,
                        characteristic = characteristic,
                        value = copiedValue,
                        mode = mode,
                    )
                }
            }
        } ?: return NotificationResult.Disconnected
        operation.start()
        return try {
            operation.await()
        } catch (cause: CancellationException) {
            if (mutableState.value != SessionState.Active || !token.isCurrent()) {
                NotificationResult.Disconnected
            } else {
                throw cause
            }
        } finally {
            operation.cancel()
        }
    }

    override suspend fun disconnect(): DisconnectResult =
        confirmClosure(whileActive(DisconnectResult.AlreadyDisconnected) { backend.disconnect(token) })

    override suspend fun hold(): HoldResult =
        whileActive(HoldResult.Failed(PeripheralLifecycleException("The session has ended"))) { backend.hold(token) }

    /** Runs [request] in turn with the other backend operations; [ended] if the session is over before it answers. */
    private suspend fun <T> whileActive(ended: T, request: suspend () -> T): T {
        val callerContext = currentCoroutineContext()
        val operation = stateMutex.withLock {
            if (mutableState.value != SessionState.Active || !token.isCurrent()) {
                return@withLock null
            }

            CoroutineScope(callerContext.minusKey(Job) + sessionJob).async(
                start = CoroutineStart.LAZY,
            ) {
                backendOperationMutex.withLock {
                    if (!token.isCurrent()) return@withLock ended
                    request()
                }
            }
        } ?: return ended
        operation.start()
        return try {
            operation.await()
        } catch (cause: CancellationException) {
            if (mutableState.value != SessionState.Active || !token.isCurrent()) {
                ended
            } else {
                throw cause
            }
        } finally {
            operation.cancel()
        }
    }

    /**
     * A backend answers [DisconnectResult.Disconnected] once the platform took the request (Android:
     * `BluetoothGattServer.cancelConnection`). Where the platform reports closure, wait for that
     * report outside the operation lock, so the result matches [state].
     */
    private suspend fun confirmClosure(result: DisconnectResult): DisconnectResult {
        if (result != DisconnectResult.Disconnected) return result
        val timeout = disconnectConfirmationTimeout ?: return result
        withTimeoutOrNull(timeout) { mutableState.first { it != SessionState.Active } }
        return if (mutableState.value != SessionState.Active) {
            result
        } else {
            DisconnectResult.Failed(PeripheralDisconnectTimeoutException(id, timeout))
        }
    }

    internal suspend fun updateSubscriptions(
        subscriptions: Set<GattCharacteristicId>,
    ) = stateMutex.withLock {
        if (mutableState.value == SessionState.Active) {
            mutableSubscriptions.value = subscriptions.toSet()
        }
    }

    internal suspend fun updateMaximumUpdateValueLength(value: Int?) =
        stateMutex.withLock {
            if (mutableState.value == SessionState.Active) {
                mutableMaximumUpdateValueLength.value = value
            }
        }

    internal fun signalNotificationReady() {
        if (mutableState.value == SessionState.Active) {
            readinessChannel.trySend(Unit)
        }
    }

    internal suspend fun beginClose() = stateMutex.withLock {
        if (mutableState.value != SessionState.Active) return@withLock
        mutableState.value = SessionState.Closing
        readinessChannel.close()
        sessionJob.cancel()
    }

    internal suspend fun finishClose() {
        sessionJob.join()
        stateMutex.withLock {
            mutableState.value = SessionState.Closed
        }
    }

    internal suspend fun close() {
        beginClose()
        finishClose()
    }
}
