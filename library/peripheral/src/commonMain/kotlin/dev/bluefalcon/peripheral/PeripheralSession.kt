package dev.bluefalcon.peripheral

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface PeripheralSession {
    val id: PeripheralSessionId
    val state: StateFlow<SessionState>
    val subscriptions: StateFlow<Set<GattCharacteristicId>>
    val maximumUpdateValueLength: StateFlow<Int?>
    val notificationReady: Flow<Unit>

    suspend fun notify(
        characteristic: GattCharacteristicId,
        value: ByteArray,
        mode: NotificationMode = NotificationMode.Notification,
    ): NotificationResult

    suspend fun disconnect(): DisconnectResult

    /**
     * Keeps the connection up for this GATT server when this app's own GATT client to the same device closes.
     *
     * Android counts only the apps that asked for a connection. A server that a central connected to did not ask, so
     * when a GATT client of this app closes on the same link, Android starts its 4 s idle timer and ends the connection
     * under the server. Call this before that client closes. [disconnect] gives the hold up, and so does the end of the
     * connection or of the server. A second call changes nothing.
     *
     * Hold only sessions you know: a server also sees connections that other apps opened.
     */
    suspend fun hold(): HoldResult = HoldResult.Failed(PeripheralUnsupportedException("session hold"))
}
