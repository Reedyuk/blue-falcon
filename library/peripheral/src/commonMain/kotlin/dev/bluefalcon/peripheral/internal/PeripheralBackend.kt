package dev.bluefalcon.peripheral.internal

import dev.bluefalcon.peripheral.DisconnectResult
import dev.bluefalcon.peripheral.GattCharacteristicId
import dev.bluefalcon.peripheral.GattDescriptorId
import dev.bluefalcon.peripheral.GattRequestType
import dev.bluefalcon.peripheral.GattResponseStatus
import dev.bluefalcon.peripheral.GattServiceId
import dev.bluefalcon.peripheral.HoldResult
import dev.bluefalcon.peripheral.NotificationMode
import dev.bluefalcon.peripheral.NotificationReadiness
import dev.bluefalcon.peripheral.NotificationResult
import dev.bluefalcon.peripheral.PeripheralCapabilities
import dev.bluefalcon.peripheral.PeripheralConfig
import dev.bluefalcon.peripheral.PeripheralSessionId
import dev.bluefalcon.peripheral.PeripheralUnsupportedException

internal class BackendSessionToken(
    val sessionId: PeripheralSessionId,
    private val original: BackendSessionToken? = null,
    private val nativeCurrent: () -> Boolean = { true },
) {
    val backendToken: BackendSessionToken get() = original?.backendToken ?: this
    private val active = kotlinx.coroutines.flow.MutableStateFlow(true)
    fun isCurrent(): Boolean = active.value && nativeCurrent()
    fun retire() { active.value = false }
}

internal interface PeripheralBackend {
    val capabilities: PeripheralCapabilities

    suspend fun start(
        config: PeripheralConfig,
        eventSink: PeripheralBackendEventSink,
    )

    suspend fun stop()

    suspend fun close()

    suspend fun retireSession(token: BackendSessionToken) { token.retire() }

    suspend fun notify(
        sessionId: PeripheralSessionId,
        characteristic: GattCharacteristicId,
        value: ByteArray,
        mode: NotificationMode,
    ): NotificationResult

    suspend fun notify(token: BackendSessionToken, characteristic: GattCharacteristicId, value: ByteArray, mode: NotificationMode): NotificationResult =
        if (token.isCurrent()) notify(token.sessionId, characteristic, value, mode) else NotificationResult.Disconnected

    suspend fun disconnect(token: BackendSessionToken): DisconnectResult =
        if (token.isCurrent()) disconnect(token.sessionId) else DisconnectResult.AlreadyDisconnected

    /**
     * Asks the platform to drop the connection. [DisconnectResult.Disconnected] means the platform
     * took the request; on a backend with connection lifecycle visibility the session closes on
     * the platform's later report, and [DefaultPeripheralSession.disconnect] waits for it.
     */
    suspend fun disconnect(sessionId: PeripheralSessionId): DisconnectResult

    /** See [dev.bluefalcon.peripheral.PeripheralSession.hold]. */
    suspend fun hold(token: BackendSessionToken): HoldResult =
        HoldResult.Failed(PeripheralUnsupportedException("session hold"))

    /**
     * Publishes a native L2CAP CoC server and routes its accepted sockets to [sink]. Called only
     * while the manager is Running. On failure the backend releases everything it created.
     */
    suspend fun publishL2capChannel(secure: Boolean, sink: BackendL2capSink): BackendL2capServer =
        throw dev.bluefalcon.core.L2capException("L2CAP channel server is not supported by this backend")
}

internal interface PeripheralBackendEventSink {
    fun onSessionClosed(token: BackendSessionToken, cause: Throwable? = null) = onSessionClosed(token.sessionId, cause)
    fun onSubscriptionsChanged(token: BackendSessionToken, subscriptions: Set<GattCharacteristicId>) = onSubscriptionsChanged(token.sessionId, subscriptions)
    fun onMaximumUpdateValueLengthChanged(token: BackendSessionToken, maximumUpdateValueLength: Int?) = onMaximumUpdateValueLengthChanged(token.sessionId, maximumUpdateValueLength)
    fun onNotificationReady(token: BackendSessionToken) = onNotificationReady(NotificationReadiness.Session(token.sessionId))
    fun onRequest(token: BackendSessionToken, request: BackendGattServerRequest) = onRequest(request)
    fun onSessionOpened(token: BackendSessionToken, maximumUpdateValueLength: Int?) =
        onSessionOpened(token.sessionId, maximumUpdateValueLength)

    fun onSessionOpened(
        sessionId: PeripheralSessionId,
        maximumUpdateValueLength: Int? = null,
    )

    fun onSessionClosed(
        sessionId: PeripheralSessionId,
        cause: Throwable? = null,
    )

    fun onSubscriptionsChanged(
        sessionId: PeripheralSessionId,
        subscriptions: Set<GattCharacteristicId>,
    )

    fun onMaximumUpdateValueLengthChanged(
        sessionId: PeripheralSessionId,
        maximumUpdateValueLength: Int?,
    )

    fun onNotificationReady(readiness: NotificationReadiness)

    fun onRequest(request: BackendGattServerRequest)

    fun onPlatformFailure(token: BackendSessionToken, cause: Throwable) = onPlatformFailure(cause)

    fun onResourceOverflow(cause: Throwable) = onPlatformFailure(cause)

    fun onPlatformFailure(cause: Throwable)
}

internal fun interface BackendGattResponder {
    fun respond(status: GattResponseStatus, value: ByteArray?)
}

internal sealed interface BackendGattServerRequest {
    val sessionId: PeripheralSessionId
    val requestType: GattRequestType
    val responder: BackendGattResponder?
    val payloadBytes: Long get() = 0
}

internal sealed interface BackendGattAttributeRequest : BackendGattServerRequest {
    val serviceId: GattServiceId
    val characteristicId: GattCharacteristicId
    val descriptorId: GattDescriptorId?
    val offset: Int
}

internal class BackendCharacteristicReadRequest(
    override val sessionId: PeripheralSessionId,
    override val serviceId: GattServiceId,
    override val characteristicId: GattCharacteristicId,
    override val offset: Int,
    override val responder: BackendGattResponder,
) : BackendGattAttributeRequest {
    override val requestType = GattRequestType.CharacteristicRead
    override val descriptorId: GattDescriptorId? = null
}

internal class BackendCharacteristicWriteRequest(
    override val sessionId: PeripheralSessionId,
    override val serviceId: GattServiceId,
    override val characteristicId: GattCharacteristicId,
    override val offset: Int,
    value: ByteArray,
    val preparedWrite: Boolean,
    override val responder: BackendGattResponder?,
    val requestId: Int = -1,
) : BackendGattAttributeRequest {
    private val copiedValue = value.copyOf()

    override val requestType = GattRequestType.CharacteristicWrite
    override val descriptorId: GattDescriptorId? = null
    val value: ByteArray
        get() = copiedValue.copyOf()
    override val payloadBytes: Long get() = copiedValue.size.toLong()

    init {
        require(!preparedWrite || responder != null) {
            "Prepared characteristic writes require a responder"
        }
    }
}

internal class BackendCharacteristicWrite(
    val serviceId: GattServiceId,
    val characteristicId: GattCharacteristicId,
    val offset: Int,
    value: ByteArray,
) {
    private val copiedValue = value.copyOf()

    val payloadBytes: Long get() = copiedValue.size.toLong()

    val value: ByteArray
        get() = copiedValue.copyOf()
}

internal class BackendCharacteristicWriteBatchRequest(
    override val sessionId: PeripheralSessionId,
    writes: List<BackendCharacteristicWrite>,
    override val responder: BackendGattResponder,
) : BackendGattServerRequest {
    private val copiedWrites = writes.map { write -> write.copyForRequest() }

    override val payloadBytes: Long get() = copiedWrites.sumOf { it.payloadBytes }
    override val requestType = GattRequestType.CharacteristicWriteBatch

    val writes: List<BackendCharacteristicWrite>
        get() = copiedWrites.map { write -> write.copyForRequest() }

    init {
        require(copiedWrites.isNotEmpty()) {
            "Backend characteristic write batch must not be empty"
        }
    }

    private fun BackendCharacteristicWrite.copyForRequest() = BackendCharacteristicWrite(
        serviceId = serviceId,
        characteristicId = characteristicId,
        offset = offset,
        value = value,
    )
}
internal class BackendDescriptorReadRequest(
    override val sessionId: PeripheralSessionId,
    override val serviceId: GattServiceId,
    override val characteristicId: GattCharacteristicId,
    override val descriptorId: GattDescriptorId,
    override val offset: Int,
    override val responder: BackendGattResponder,
) : BackendGattAttributeRequest {
    override val requestType = GattRequestType.DescriptorRead
}

internal class BackendDescriptorWriteRequest(
    override val sessionId: PeripheralSessionId,
    override val serviceId: GattServiceId,
    override val characteristicId: GattCharacteristicId,
    override val descriptorId: GattDescriptorId,
    override val offset: Int,
    value: ByteArray,
    val preparedWrite: Boolean,
    override val responder: BackendGattResponder?,
) : BackendGattAttributeRequest {
    private val copiedValue = value.copyOf()

    override val requestType = GattRequestType.DescriptorWrite
    val value: ByteArray
        get() = copiedValue.copyOf()
    override val payloadBytes: Long get() = copiedValue.size.toLong()

    init {
        require(!preparedWrite || responder != null) {
            "Prepared descriptor writes require a responder"
        }
    }
}

internal class BackendExecuteWriteRequest(
    override val sessionId: PeripheralSessionId,
    val execute: Boolean,
    override val responder: BackendGattResponder,
) : BackendGattServerRequest {
    override val requestType = GattRequestType.ExecuteWrite
}
