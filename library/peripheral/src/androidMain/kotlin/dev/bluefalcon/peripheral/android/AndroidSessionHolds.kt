package dev.bluefalcon.peripheral.android

/**
 * The connections that this app's GATT server holds. Called under the framework lock only, the native calls included,
 * so that a hold cannot slip in beside the end of its connection.
 *
 * [cancel] is `BluetoothGattServer.cancelConnection`. It also stops the dial that `connect` starts when the connection
 * was gone before Android told us.
 */
internal class AndroidSessionHolds<T : Any>(private val cancel: (T) -> Unit) {
    private val held = mutableSetOf<T>()

    fun hold(target: T, connect: () -> Boolean): Boolean =
        target in held || connect().also { if (it) held += target }

    /** The app disconnects: the caller calls `cancelConnection` itself. A later [hold] takes the connection again. */
    fun givenUp(target: T) {
        held -= target
    }

    /** The connection ended or its session was retired. */
    fun ended(target: T) {
        if (held.remove(target)) cancel(target)
    }

    /** The server closes. */
    fun close() {
        val targets = held.toList()
        held.clear()
        targets.forEach(cancel)
    }
}
