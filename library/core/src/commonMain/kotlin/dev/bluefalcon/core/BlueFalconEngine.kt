package dev.bluefalcon.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Core engine interface that all platform engines must implement.
 * This defines the contract for BLE operations across all platforms.
 */
interface BlueFalconEngine {
    /**
     * Coroutine scope for engine operations
     */
    val scope: CoroutineScope
    
    /**
     * Currently discovered peripherals
     */
    val peripherals: StateFlow<Set<BluetoothPeripheral>>
    
    /**
     * Current Bluetooth manager state
     */
    val managerState: StateFlow<BluetoothManagerState>

    /**
     * Characteristic notification/indication events emitted by platform callbacks.
     */
    val characteristicNotifications: SharedFlow<CharacteristicNotification>

    /**
     * RSSI update events emitted whenever a peripheral's signal strength is refreshed.
     * Emits a pair of (peripheralUuid, rssi) so collectors can update UI without waiting
     * for a structural change to the [peripherals] StateFlow.
     *
     * Engines that do not support this may leave the default no-op implementation.
     */
    val rssiUpdates: SharedFlow<Pair<String, Float>>
        get() = MutableSharedFlow()

    /**
     * Reactive stream of peripheral connection state changes.
     *
     * Use this instead of polling [connectionState] to receive immediate notifications
     * when a peripheral connects or disconnects. Polling [connectionState] immediately
     * after calling [connect] will return [BluetoothPeripheralState.Disconnected] because
     * BLE connection establishment is asynchronous — the first emission on this flow signals
     * that the connection (or disconnection) has actually occurred.
     *
     * Engines that do not support this may leave the default no-op implementation.
     */
    val connectionStateUpdates: SharedFlow<ConnectionStateUpdate>
        get() = MutableSharedFlow()

    /**
     * Reactive stream of GATT service and characteristic discovery events.
     *
     * Emits a [ServiceDiscoveryUpdate] each time:
     * - [ServiceDiscoveryPhase.ServicesDiscovered] — the peripheral's service list is populated
     *   after a call to [discoverServices].
     * - [ServiceDiscoveryPhase.CharacteristicsDiscovered] — characteristics for one service are
     *   populated after a call to [discoverCharacteristics]. The [ServiceDiscoveryUpdate.service]
     *   field identifies which service is ready.
     *
     * Use this flow instead of polling [BluetoothPeripheral.services] or inserting arbitrary
     * delays after [discoverServices] / [discoverCharacteristics].
     *
     * Engines that do not support this may leave the default no-op implementation.
     */
    val serviceDiscoveryUpdates: SharedFlow<ServiceDiscoveryUpdate>
        get() = MutableSharedFlow()

    val centralCapabilities: CentralCapabilities
        get() = CentralCapabilities.None

    val characteristicWriteCapabilities:
        StateFlow<Map<CharacteristicWriteKey, CharacteristicWriteCapability>>
        get() = EmptyCharacteristicWriteCapabilities

    val characteristicWriteReady: SharedFlow<CharacteristicWriteReady>
        get() = EmptyCharacteristicWriteReady

    val notificationSubscriptionUpdates: SharedFlow<NotificationSubscriptionUpdate>
        get() = EmptyNotificationSubscriptionUpdates

    /**
     * Reactive stream of bond/pairing state changes.
     *
     * Engines that support bonding (e.g. Android) emit [BondStateUpdate] events when
     * the bond state of a peripheral changes. Engines that don't support bonding leave
     * the default no-op implementation.
     */
    val bondStateUpdates: SharedFlow<BondStateUpdate>
        get() = EmptyBondStateUpdates
    
    /**
     * Check if currently scanning
     */
    val isScanning: Boolean

    /**
     * Whether the platform can enumerate Bluetooth adapters and switch between them.
     *
     * Only desktop platforms (currently Windows) expose more than one radio; mobile
     * platforms leave the default `false` implementation.
     */
    val supportsAdapterSelection: Boolean
        get() = false

    /**
     * The adapter currently used by this engine, or null when the platform does not expose
     * adapter selection.
     */
    val selectedAdapter: BluetoothAdapter?
        get() = null

    /**
     * Enumerate the Bluetooth adapters available on the host.
     *
     * Returns an empty list on platforms that do not support adapter enumeration
     * (see [supportsAdapterSelection]).
     */
    suspend fun adapters(): List<BluetoothAdapter> = emptyList()

    /**
     * Select the adapter that subsequent Bluetooth operations should use.
     *
     * @param identifier The [BluetoothAdapter.identifier] of an adapter returned by [adapters]
     * @return the outcome of the request; [AdapterSelectionResult.Unsupported] on platforms
     *   without adapter selection support
     */
    suspend fun selectAdapter(identifier: String): AdapterSelectionResult =
        AdapterSelectionResult.Unsupported
    
    /**
     * Start scanning for BLE devices
     * @param filters Optional service UUID filters
     */
    suspend fun scan(filters: List<ServiceFilter> = emptyList())

    /**
     * Start scanning with explicit [ScanConfig] settings. Engines that cannot apply a setting
     * ignore it (see [ScanConfig]). The default implementation ignores [config] and calls [scan].
     *
     * [BlueFalcon] calls this overload only for a non-default config; `ScanConfig()` still goes
     * through `scan(filters)`. A wrapper engine that delegates with `by` and overrides
     * `scan(filters)` should also override this overload to intercept configured scans.
     */
    suspend fun scan(filters: List<ServiceFilter>, config: ScanConfig) = scan(filters)
    
    /**
     * Stop scanning for devices
     */
    suspend fun stopScanning()
    
    /**
     * Clear all discovered peripherals from cache
     */
    fun clearPeripherals()
    
    /**
     * Connect to a peripheral
     * @param peripheral The peripheral to connect to
     * @param autoConnect Whether to automatically reconnect on disconnection
     */
    suspend fun connect(peripheral: BluetoothPeripheral, autoConnect: Boolean = false)
    
    /**
     * Disconnect from a peripheral
     * @param peripheral The peripheral to disconnect from
     */
    suspend fun disconnect(peripheral: BluetoothPeripheral)
    
    /**
     * Get the current connection state of a peripheral
     */
    fun connectionState(peripheral: BluetoothPeripheral): BluetoothPeripheralState
    
    /**
     * Retrieve a peripheral by its platform-specific identifier
     * @param identifier MAC address (Android) or UUID (iOS/Native)
     */
    fun retrievePeripheral(identifier: String): BluetoothPeripheral?
    
    /**
     * Request a connection priority change (Android-specific, no-op on other platforms)
     */
    fun requestConnectionPriority(peripheral: BluetoothPeripheral, priority: ConnectionPriority)

    /**
     * Request a connection priority change and report whether the platform took it.
     *
     * Engines without a connection priority API leave the default, which requests nothing and
     * returns [ConnectionPriorityResult.Unsupported]. An engine that implements
     * [requestConnectionPriority] should also override this function.
     */
    fun requestConnectionPriorityWithResult(
        peripheral: BluetoothPeripheral,
        priority: ConnectionPriority,
    ): ConnectionPriorityResult = ConnectionPriorityResult.Unsupported
    
    /**
     * Discover services on a connected peripheral
     * @param peripheral The peripheral to discover services on
     * @param serviceUUIDs Optional list of specific service UUIDs to discover
     */
    suspend fun discoverServices(peripheral: BluetoothPeripheral, serviceUUIDs: List<Uuid> = emptyList())
    
    /**
     * Discover characteristics for a service
     * @param peripheral The peripheral
     * @param service The service to discover characteristics for
     * @param characteristicUUIDs Optional list of specific characteristic UUIDs
     */
    suspend fun discoverCharacteristics(
        peripheral: BluetoothPeripheral,
        service: BluetoothService,
        characteristicUUIDs: List<Uuid> = emptyList()
    )
    
    /**
     * Read a characteristic value.
     *
     * ADR 0014: implementations must suspend until the platform has actually delivered the
     * value (or a definitive failure) and return it directly, rather than returning as soon as
     * the read request has been issued. [BluetoothCharacteristic.value] remains a valid,
     * best-effort "last known value" getter, but callers of this function must be able to rely
     * on the returned [ByteArray] instead of racing that live getter.
     */
    suspend fun readCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic
    ): ByteArray?
    
    /**
     * Write a string value to a characteristic
     */
    suspend fun writeCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        value: String,
        writeType: Int? = null
    )
    
    /**
     * Write a byte array to a characteristic
     */
    suspend fun writeCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        value: ByteArray,
        writeType: Int? = null
    )

    suspend fun writeCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        value: ByteArray,
        writeType: CharacteristicWriteType,
    ): CharacteristicWriteResult = CharacteristicWriteResult.Unsupported

    suspend fun setNotificationSubscription(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        enabled: Boolean,
    ): NotificationSubscriptionResult = NotificationSubscriptionResult.Unsupported

    fun maximumWriteValueLength(
        peripheral: BluetoothPeripheral,
        writeType: CharacteristicWriteType,
    ): Int? = characteristicWriteCapabilities.value[
        CharacteristicWriteKey(peripheral.uuid, writeType)
    ]?.maximumLength
    
    /**
     * Enable/disable notifications for a characteristic
     */
    suspend fun notifyCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        notify: Boolean
    )
    
    /**
     * Enable/disable indications for a characteristic
     */
    suspend fun indicateCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        indicate: Boolean
    )
    
    /**
     * Read a descriptor value
     */
    suspend fun readDescriptor(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        descriptor: BluetoothCharacteristicDescriptor
    )
    
    /**
     * Write a descriptor value
     */
    suspend fun writeDescriptor(
        peripheral: BluetoothPeripheral,
        descriptor: BluetoothCharacteristicDescriptor,
        value: ByteArray
    )
    
    /**
     * Request MTU size change
     */
    suspend fun changeMTU(peripheral: BluetoothPeripheral, mtuSize: Int)
    
    /**
     * Refresh GATT cache (Android-specific)
     */
    fun refreshGattCache(peripheral: BluetoothPeripheral): Boolean
    
    /**
     * Open an L2CAP connection-oriented channel.
     * @param peripheral The peripheral to open the channel to
     * @param psm The Protocol/Service Multiplexer to connect on
     * @param secure Whether to open a bonded/encrypted channel; boards are typically unbonded
     * @return A connected, readable/writable [BluetoothSocket]
     * @throws L2capException if the channel cannot be opened
     */
    suspend fun openL2capChannel(
        peripheral: BluetoothPeripheral,
        psm: Int,
        secure: Boolean = false
    ): BluetoothSocket
    
    /**
     * Create a bond/pairing with a peripheral
     */
    suspend fun createBond(peripheral: BluetoothPeripheral)
    
    /**
     * Remove a bond/pairing with a peripheral
     */
    suspend fun removeBond(peripheral: BluetoothPeripheral)
}

data class CharacteristicNotification(
    val peripheral: BluetoothPeripheral,
    val characteristic: BluetoothCharacteristic,
    val value: ByteArray
)
