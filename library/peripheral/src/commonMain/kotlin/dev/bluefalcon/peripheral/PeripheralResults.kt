package dev.bluefalcon.peripheral

enum class NotificationMode {
    Notification,
    Indication,
}

sealed interface NotificationResult {
    data object Sent : NotificationResult
    data object Busy : NotificationResult
    data object Disconnected : NotificationResult
    data object Unsupported : NotificationResult
    data class Failed(val cause: Throwable) : NotificationResult
}

/**
 * The outcome of [PeripheralSession.disconnect].
 *
 * On a platform that reports connection closure ([PeripheralCapabilities.connectionLifecycleVisibility]),
 * [Disconnected] means the platform reported the connection closed, so the session is no longer
 * [SessionState.Active]. If the report does not come within
 * [PeripheralConfig.disconnectConfirmationTimeout], the result is [Failed] with a
 * [PeripheralDisconnectTimeoutException] and the session stays active.
 */
sealed interface DisconnectResult {
    data object Disconnected : DisconnectResult
    data object AlreadyDisconnected : DisconnectResult
    data object Unsupported : DisconnectResult
    data class Failed(val cause: Throwable) : DisconnectResult
}

/** The outcome of [PeripheralSession.hold]. */
sealed interface HoldResult {
    /** The platform took the request: this app's server holds the connection. */
    data object Held : HoldResult

    /** Nothing was done: this platform has no hold, and its server does not need one. */
    data object NotRequired : HoldResult

    /** The connection is not held: the session ended, or the platform refused. */
    data class Failed(val cause: Throwable) : HoldResult
}

sealed interface GattResponseResult {
    data object Responded : GattResponseResult
    data object AlreadyResponded : GattResponseResult
    data object Expired : GattResponseResult
}

enum class GattResponseStatus {
    Success,
    InvalidHandle,
    ReadNotPermitted,
    WriteNotPermitted,
    InvalidOffset,
    InvalidAttributeValueLength,
    InsufficientAuthentication,
    InsufficientAuthorization,
    InsufficientEncryption,
    RequestNotSupported,
    PrepareQueueFull,
    UnlikelyError,
}

class PeripheralUnsupportedException(operation: String) :
    UnsupportedOperationException("Peripheral operation is unsupported: $operation")

class PeripheralLifecycleException(message: String) : IllegalStateException(message)

/**
 * The platform took a disconnect request, but did not report the connection closed within
 * [timeout]. The connection is still up and the session is still active. On Android this happens
 * when another GATT server on the device, such as Google Play services, holds the same link:
 * `BluetoothGattServer.cancelConnection` only releases this app's hold.
 */
class PeripheralDisconnectTimeoutException(
    val sessionId: PeripheralSessionId,
    val timeout: kotlin.time.Duration,
) : IllegalStateException("The connection did not close within $timeout after the disconnect request")
