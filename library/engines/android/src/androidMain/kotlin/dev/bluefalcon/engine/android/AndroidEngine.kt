package dev.bluefalcon.engine.android

import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.os.Handler
import android.os.Looper
import dev.bluefalcon.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Android implementation of BlueFalconEngine using Android BLE APIs.
 * Provides full BLE support including bonding, L2CAP, connection priority, and GATT operations.
 *
 * @param operationTimeout how long the engine waits for the callback of a single GATT operation
 * (service discovery, MTU request, read, write, descriptor write such as a notification
 * subscription). If the callback does not arrive in time, the operation fails and the connection
 * is disconnected, because Android offers no way to tell a late callback from the next one.
 * The default is [DEFAULT_OPERATION_TIMEOUT] (10 seconds). Raise it when an operation can
 * legitimately take longer, for example when the first access to a protected attribute starts
 * passkey pairing and the callback only arrives after the user has entered the passkey.
 * [Duration.INFINITE] turns the watchdog off: an operation whose callback never arrives then
 * blocks the connection's GATT queue until the peripheral disconnects. Must be positive.
 */
class AndroidEngine(
    internal val context: Context,
    private val logger: Logger? = null,
    private val autoDiscoverAllServicesAndCharacteristics: Boolean = true,
    operationTimeout: Duration = DEFAULT_OPERATION_TIMEOUT,
) : ClosableBlueFalconEngine {

    /** Keeps the constructor from before `operationTimeout` existed, also for Java callers. */
    constructor(
        context: Context,
        logger: Logger?,
        autoDiscoverAllServicesAndCharacteristics: Boolean,
    ) : this(context, logger, autoDiscoverAllServicesAndCharacteristics, DEFAULT_OPERATION_TIMEOUT)

    private val gattOperationTimeoutMillis: Long? = gattOperationWatchdogMillis(operationTimeout)
    
    /**
     * Engine work runs off the main thread, consistent with every other platform
     * engine. Nothing here requires the main looper: the Android BLE APIs are safe to
     * call from any thread, their callbacks arrive on a binder thread, and the few
     * places that genuinely need the main looper post to it explicitly via [Handler].
     *
     * This scope is shared with core BlueFalcon bookkeeping and plugins (mesh relaying,
     * framing, proximity smoothing, bonding, ...), so dispatching it on the main thread
     * made that work contend with rendering and caused dropped frames. UI consumers are
     * unaffected - they observe StateFlow/SharedFlow and collect on their own
     * dispatcher.
     */
    private val lifetime = AndroidEngineLifecycle(SupervisorJob())
    override val scope: CoroutineScope = CoroutineScope(lifetime.job + Dispatchers.Default)
    
    private val peripheralRetention = AndroidPeripheralRetention<BluetoothPeripheral>(lock = lifetime.lock)
    /** Maximum 256 retained peers; oversize/newest scan rejection and inactive connection eviction counters. */
    val discoveryRetentionStatus = peripheralRetention.status

    private val _peripherals = MutableStateFlow<Set<BluetoothPeripheral>>(emptySet())
    override val peripherals: StateFlow<Set<BluetoothPeripheral>> = _peripherals.asStateFlow()
    
    private val _managerState = MutableStateFlow(BluetoothManagerState.NotReady)
    override val managerState: StateFlow<BluetoothManagerState> = _managerState.asStateFlow()

    private val _characteristicNotifications = MutableSharedFlow<CharacteristicNotification>(extraBufferCapacity = 64)
    override val characteristicNotifications: SharedFlow<CharacteristicNotification> = _characteristicNotifications

    private val _rssiUpdates = MutableSharedFlow<Pair<String, Float>>(extraBufferCapacity = 64)
    override val rssiUpdates: SharedFlow<Pair<String, Float>> = _rssiUpdates

    // Use DROP_OLDEST for connection state so the latest authoritative state (Connected/Disconnected)
    // always reaches consumers, even under backpressure. A stale "Connected" is worse than missing
    // an intermediate state.
    private val _connectionStateUpdates = MutableSharedFlow<ConnectionStateUpdate>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val connectionStateUpdates: SharedFlow<ConnectionStateUpdate> = _connectionStateUpdates

    // Use DROP_OLDEST for service discovery so the latest discovery phase is always delivered.
    private val _serviceDiscoveryUpdates = MutableSharedFlow<ServiceDiscoveryUpdate>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val serviceDiscoveryUpdates: SharedFlow<ServiceDiscoveryUpdate> = _serviceDiscoveryUpdates

    private val _notificationSubscriptionUpdates =
        MutableSharedFlow<NotificationSubscriptionUpdate>(extraBufferCapacity = 64)
    override val notificationSubscriptionUpdates: SharedFlow<NotificationSubscriptionUpdate> =
        _notificationSubscriptionUpdates

    private val _bondStateUpdates = MutableSharedFlow<BondStateUpdate>(extraBufferCapacity = 64)
    override val bondStateUpdates: SharedFlow<BondStateUpdate> = _bondStateUpdates

    private val centralWriteState = AndroidCentralWriteState()
    override val centralCapabilities = CentralCapabilities(
        reliableWriteResults = true,
        writeWithoutResponseReadiness = true,
        perConnectionMaximumWriteLength = true,
        notificationSubscriptionResults = true,
        restoration = false,
        bondCapability = BondCapability.Supported,
    )
    override val characteristicWriteCapabilities = centralWriteState.capabilities
    override val characteristicWriteReady = centralWriteState.writeReady
    
    override var isScanning: Boolean = false
        private set

    // Filters requested via scan(); matching is performed in software in the scan callback -
    // see the comment in scan() for why we don't rely on the native ScanFilter for this.
    @Volatile
    private var activeScanFilters: List<ServiceFilter> = emptyList()
    
    private val bluetoothManager: BluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    
    private var activeScanner: BluetoothLeScanner? = null
    private val scanCallback = BluetoothScanCallBack()
    private val gattCallback = GattClientCallback()
    
    var transportMethod: Int = BluetoothDevice.TRANSPORT_LE
    
    private var isBondReceiverRegistered = false
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            synchronized(lifetime.lock) {
                if (lifetime.isClosed) return

                if (intent?.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                    val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    } ?: return

                    val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    val mappedState = when (bondState) {
                        BluetoothDevice.BOND_BONDED -> BlueFalconBondState.Bonded
                        BluetoothDevice.BOND_BONDING -> BlueFalconBondState.Bonding
                        else -> BlueFalconBondState.None
                    }
                    logger?.debug("Bond state changed for ${device.address}: $mappedState")
                    if (!_bondStateUpdates.tryEmit(BondStateUpdate(device.address, mappedState))) {
                        logger?.warn("Dropped bond state update for ${device.address} (buffer full)")
                    }
                }
            }
        }
    }

    init {
        BluetoothStateMonitor.register(context, this)
        lifetime.retain(BluetoothStateMonitor) { BluetoothStateMonitor.unregister(context, this) }
        lifetime.retain(scanCallback) { stopNativeScan() }
        lifetime.retain(gattCallback) { gattCallback.closeAll() }
        lifetime.retain(bondStateReceiver) {
            if (isBondReceiverRegistered) {
                isBondReceiverRegistered = false
                context.unregisterReceiver(bondStateReceiver)
            }
        }
        lifetime.retain(centralWriteState) {
            peripheralRetention.clear()
            _peripherals.value = emptySet()
            _managerState.value = BluetoothManagerState.NotReady
        }
        _managerState.value = try {
            if (bluetoothManager.adapter?.isEnabled == true) BluetoothManagerState.Ready
            else BluetoothManagerState.NotReady
        } catch (_: SecurityException) {
            BluetoothManagerState.NotReady
        }
        logger?.info("AndroidEngine initialized")
    }
    
    internal fun onAdapterStateChanged(adapterOn: Boolean) {
        synchronized(lifetime.lock) {
            if (lifetime.isClosed) return

            _managerState.value = if (adapterOn) {
                BluetoothManagerState.Ready
            } else {
                gattCallback.disconnectAllOnAdapterOff()
                BluetoothManagerState.NotReady
            }
        }
    }
    
    override suspend fun scan(filters: List<ServiceFilter>) = scan(filters, ScanConfig())

    override suspend fun scan(filters: List<ServiceFilter>, config: ScanConfig) {
        synchronized(lifetime.lock) {
            check(!lifetime.isClosed) { "AndroidEngine is closed" }

            logger?.info("Starting scan with ${filters.size} filters")
            isScanning = true
            activeScanFilters = filters

            // Android's native ScanFilter.setServiceUuid() only matches the "complete/incomplete
            // service UUID list" AD structure. Many real devices (e.g. Xiaomi/Mi Home accessories,
            // which advertise 0000fe95-...) only put their service UUID in the "service data" AD
            // structure instead, so a hardware-level ScanFilter silently drops them before they ever
            // reach our callback - see https://github.com/Reedyuk/blue-falcon/issues/222. To match the
            // more lenient behaviour of CoreBluetooth (macOS/iOS) we always scan unfiltered at the
            // platform level and apply [ServiceFilter] matching in software against every advertised
            // service UUID we can observe (see [matchesActiveFilters]).
            // [ScanConfig.platformServiceFilter] opts in to platform service UUID filters, which
            // Android keeps running with the screen off; software matching still applies.
            val scanFilters: List<ScanFilter> = config.toAndroidScanFilterServiceUuids(filters).map { uuid ->
                val builder = ScanFilter.Builder()
                if (uuid != null) builder.setServiceUuid(ParcelUuid.fromString(uuid))
                builder.build()
            }

            val settingsSpec = config.toAndroidScanSettings()
            val settings = ScanSettings.Builder()
                .setScanMode(settingsSpec.scanMode)
                .setReportDelay(settingsSpec.reportDelayMillis)
                .build()
            val scanner = bluetoothManager.adapter?.bluetoothLeScanner
            scanner?.startScan(scanFilters, settings, scanCallback)
            activeScanner = scanner
        }
    }
    
    override suspend fun stopScanning() {
        lifetime.withOpen { stopNativeScan() }
    }

    private fun stopNativeScan() {
        isScanning = false
        activeScanFilters = emptyList()
        val scanner = activeScanner
        activeScanner = null
        scanner?.stopScan(scanCallback)
    }

    override fun clearPeripherals() {
        synchronized(lifetime.lock) {
            peripheralRetention.clearInactive(gattCallback.gatts.map { it.device.address }.toSet())
            _peripherals.value = peripheralRetention.snapshot().toSet()
        }
    }

    override suspend fun connect(peripheral: BluetoothPeripheral, autoConnect: Boolean) {
        synchronized(lifetime.lock) {
            check(!lifetime.isClosed) { "AndroidEngine is closed" }

            logger?.debug("Connecting to ${peripheral.name ?: peripheral.uuid}")
            val androidPeripheral = (peripheral as? AndroidBluetoothPeripheral) ?: return
            gattCallback.checkCapacity(androidPeripheral.device.address)
            // Ensure the peripheral we're about to connect is tracked in [_peripherals] *before*
            // issuing connectGatt. Callers may hand us an AndroidBluetoothPeripheral that was never
            // discovered via an active scan (e.g. reconstructed from a previously-known address), in
            // which case it's absent from [_peripherals]. Every downstream GATT callback
            // (onConnectionStateChange, onServicesDiscovered, onMtuChanged, onReadRemoteRssi) resolves
            // the peripheral solely via [peripheralFor], which only searches [_peripherals] - if the
            // address isn't tracked there, those callbacks silently no-op instead of surfacing the
            // connection, permanently stalling the caller (native GATT connects fine, but nothing
            // above this engine is ever notified).
            registerPeripheralIfNeeded(androidPeripheral)
            // Reset any stale per-connection state before reconnecting so consumers wait for the new
            // connection's discovery/MTU instead of being satisfied instantly by the previous session's
            // values. This also covers the case where the STATE_DISCONNECTED callback is delayed or never
            // arrives. Reset both the caller's instance and the tracked instance in [_peripherals]; they
            // are normally the same object, but a re-scan can produce a fresh instance.
            androidPeripheral.resetConnectionState()
            resetPeripheralState(androidPeripheral.device.address)
            val gatt = gattCallback.connect(androidPeripheral.device, autoConnect)
            // Track the returned handle IMMEDIATELY, not only once it reaches STATE_CONNECTED. A direct
            // (autoConnect=false) connect that never establishes never fires onConnectionStateChange, so
            // without this it would never enter [gatts] — meaning neither disconnect() nor a later
            // connect() could ever close it, and the Android stack keeps initiating it for ~30 s. Against
            // a peripheral that accepts only one connection, several such orphaned initiations overlap and
            // wedge it (it stops completing any new connection until power-cycled). Registering here lets
            // the next connect()/disconnect() tear the orphan down, so at most one initiation is ever
            // outstanding per address.
            if (gatt == null) logger?.warn("connectGatt returned null for ${androidPeripheral.device.address}")
        }
    }

    private fun peripheralFor(address: String): AndroidBluetoothPeripheral? =
        _peripherals.value.firstOrNull {
            (it as? AndroidBluetoothPeripheral)?.device?.address == address
        } as? AndroidBluetoothPeripheral

    // Adds [peripheral] to [_peripherals] if no entry for its address already exists, so that
    // [peripheralFor] (relied on by every GATT callback) can resolve it. A no-op when the address
    // is already tracked (e.g. from an earlier scan) - the existing, possibly richer (rssi,
    // manufacturer data, etc.), instance is left in place rather than being replaced.
    private fun registerPeripheralIfNeeded(peripheral: AndroidBluetoothPeripheral) {
        if (peripheralFor(peripheral.device.address) == null) {
            peripheralRetention.ensureActive(peripheral.uuid, peripheral, gattCallback.gatts.map { it.device.address }.toSet())
            _peripherals.value = peripheralRetention.snapshot().toSet()
        }
    }

    private fun resetPeripheralState(address: String) {
        peripheralFor(address)?.resetConnectionState()
    }
    
    override suspend fun disconnect(peripheral: BluetoothPeripheral) {
        logger?.debug("Disconnecting from ${peripheral.name ?: peripheral.uuid}")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        gattCallback.gattsForDevice(device).forEach { gatt ->
            gattCallback.withCurrent(gatt) {
                gatt.disconnect()
                gattCallback.scheduleDisconnectTimeout(gatt)
            }
        }
    }
    
    override fun connectionState(peripheral: BluetoothPeripheral): BluetoothPeripheralState {
        if (lifetime.isClosed) return BluetoothPeripheralState.Disconnected
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return BluetoothPeripheralState.Unknown
        return when (bluetoothManager.getConnectionState(device, BluetoothProfile.GATT)) {
            BluetoothProfile.STATE_CONNECTED -> BluetoothPeripheralState.Connected
            BluetoothProfile.STATE_CONNECTING -> BluetoothPeripheralState.Connecting
            BluetoothProfile.STATE_DISCONNECTED -> BluetoothPeripheralState.Disconnected
            BluetoothProfile.STATE_DISCONNECTING -> BluetoothPeripheralState.Disconnecting
            else -> BluetoothPeripheralState.Unknown
        }
    }
    
    override fun retrievePeripheral(identifier: String): BluetoothPeripheral? {
        if (lifetime.isClosed) return null
        return runCatching {
            bluetoothManager.adapter
                ?.getRemoteDevice(identifier)
                ?.let { AndroidBluetoothPeripheral(it) }
        }.onFailure { e ->
            logger?.error("retrievePeripheral error: ${e.message}")
        }.getOrNull()
    }
    
    override fun requestConnectionPriority(peripheral: BluetoothPeripheral, priority: ConnectionPriority) {
        logger?.debug("requestConnectionPriority: $priority")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        gattCallback.gattsForDevice(device).forEach { gatt ->
            gattCallback.withCurrent(gatt) { gatt.requestConnectionPriority(priority.toNative()) }
        }
    }

    override fun requestConnectionPriorityWithResult(
        peripheral: BluetoothPeripheral,
        priority: ConnectionPriority,
    ): ConnectionPriorityResult {
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device
            ?: return ConnectionPriorityResult.Disconnected
        val nativePriority = priority.toNative()
        val accepted = mutableListOf<Boolean>()
        try {
            gattCallback.gattsForDevice(device).forEach { gatt ->
                gattCallback.withCurrent(gatt) { accepted.add(gatt.requestConnectionPriority(nativePriority)) }
            }
        } catch (cause: SecurityException) {
            logger?.warn("requestConnectionPriority: $priority failed", cause)
            return ConnectionPriorityResult.Failed(cause)
        }
        return connectionPriorityResultOf(accepted).also {
            logger?.debug("requestConnectionPriority: $priority -> $it")
        }
    }
    
    override suspend fun discoverServices(peripheral: BluetoothPeripheral, serviceUUIDs: List<Uuid>) {
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        gattCallback.gattsForDevice(device).forEach { gatt ->
            gattCallback.enqueueOperation(gatt, CentralGattOperationType.DiscoverServices, "discoverServices") {
                it.discoverServices()
            }
        }
    }

    override suspend fun discoverCharacteristics(
        peripheral: BluetoothPeripheral,
        service: BluetoothService,
        characteristicUUIDs: List<Uuid>
    ) {
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        val androidPeripheral = peripheral as AndroidBluetoothPeripheral
        if (!androidPeripheral.services.any { it.uuid == service.uuid }) {
            gattCallback.gattsForDevice(device).forEach { gatt ->
                gattCallback.enqueueOperation(gatt, CentralGattOperationType.DiscoverServices, "discoverServices") {
                    it.discoverServices()
                }
            }
        }
    }

    override suspend fun readCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic
    ): ByteArray? {
        val androidPeripheral = peripheral as? AndroidBluetoothPeripheral
            ?: throw IllegalArgumentException("Peripheral must be an AndroidBluetoothPeripheral")
        val requestedCharacteristic =
            (characteristic as? AndroidBluetoothCharacteristic)?.characteristic
                ?: throw IllegalArgumentException(
                    "Characteristic must be an AndroidBluetoothCharacteristic"
                )
        val gatt = gattCallback.activeGattForDevice(androidPeripheral.device)
            ?: throw BluetoothUnknownException("No active GATT connection for characteristic read")
        val generation = gattCallback.generationFor(gatt)
            ?: throw BluetoothUnknownException("No active GATT connection for characteristic read")
        val targetCharacteristic =
            fetchCharacteristic(requestedCharacteristic, gatt, exactNativeIdentity = true)
                .firstOrNull()
                ?: throw IllegalArgumentException(
                    "Characteristic ${characteristic.uuid} is not part of the active GATT"
                )
        val operationKey = CentralGattOperationKey(
            generation = generation,
            type = CentralGattOperationType.ReadCharacteristic,
            identity = characteristicOperationIdentity(
                targetCharacteristic.service?.uuid?.toString(),
                targetCharacteristic.uuid.toString(),
            ),
        )
        val gate = gattCallback.operationGateFor(gatt, generation)
            ?: throw BluetoothUnknownException("No active GATT connection for characteristic read")

        // ADR 0014: suspend until onCharacteristicRead's completeOperation(...) signal actually
        // fires (or the operation gate times out/disconnects), mirroring writeCharacteristic's
        // existing trySubmitTyped + suspendCancellableCoroutine pattern one-for-one, instead of
        // returning as soon as the read request has been issued.
        return suspendCancellableCoroutine { continuation ->
            val accepted = gattCallback.trySubmitTyped(gatt, gate,
                key = operationKey,
                label = "readCharacteristic ${targetCharacteristic.uuid}",
                action = {
                    gatt.readCharacteristic(targetCharacteristic)
                },
                onComplete = { outcome ->
                    if (continuation.isActive) {
                        val value = gattCallback.takePendingReadValue(operationKey)
                        try {
                            continuation.resume(outcome.toReadValue(value))
                        } catch (failure: Throwable) {
                            continuation.resumeWithException(failure)
                        }
                    }
                },
            )
            if (accepted != true) {
                continuation.resumeWithException(
                    if (accepted == null || gate.isPoisoned) {
                        BluetoothUnknownException("GATT connection is poisoned")
                    } else {
                        BluetoothUnknownException("Another GATT operation is already in flight")
                    }
                )
            } else {
                continuation.invokeOnCancellation {
                    gate.abandon(operationKey)
                }
            }
        }
    }
    
    override suspend fun writeCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        value: String,
        writeType: Int?
    ) {
        writeCharacteristic(peripheral, characteristic, value.encodeToByteArray(), writeType)
    }
    
    @OptIn(ExperimentalStdlibApi::class)
    override suspend fun writeCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        value: ByteArray,
        writeType: Int?
    ) {
        logger?.debug("Writing value {length = ${value.size}, bytes = 0x${value.toHexString()}} with response $writeType")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        val androidChar = (characteristic as? AndroidBluetoothCharacteristic)?.characteristic ?: return

        // Snapshot the payload so a caller that reuses/mutates its array after this call cannot change
        // the bytes that get written when the queued operation is finally dispatched.
        val payload = value.copyOf()
        gattCallback.gattsForDevice(device).forEach { gatt ->
            fetchCharacteristic(androidChar, gatt).forEach { char ->
                gattCallback.enqueueOperation(
                    gatt,
                    CentralGattOperationType.WriteCharacteristic,
                    "writeCharacteristic ${char.uuid}",
                    identity = characteristicOperationIdentity(
                        char.service?.uuid?.toString(),
                        char.uuid.toString(),
                    ),
                    payloadBytes = payload.size,
                ) {
                    // Apply the value/writeType at dispatch time so a queued write never mutates the
                    // characteristic while a previously queued operation on it is still in flight.
                    val nativeWriteType = writeType ?: char.writeType
                    val ordinaryWriteType = when (nativeWriteType) {
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT -> CharacteristicWriteType.WithResponse
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE -> CharacteristicWriteType.WithoutResponse
                        else -> null
                    }
                    var accepted = false
                    val submit = {
                        writeType?.let { wt -> char.writeType = wt }
                        char.setValue(payload)
                        accepted = it.writeCharacteristic(char)
                        null
                    }
                    val rejection = if (ordinaryWriteType == null) {
                        submit()
                    } else {
                        centralWriteState.validateAndSubmitWrite(
                            peripheral.uuid,
                            gattCallback.generationFor(it) ?: return@enqueueOperation false,
                            ordinaryWriteType,
                            payload.size,
                            requireReady = false,
                            submit = submit,
                        )
                    }
                    check(rejection == null) { "Android ordinary write rejected: $rejection" }
                    accepted
                }
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    override suspend fun writeCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        value: ByteArray,
        writeType: CharacteristicWriteType,
    ): CharacteristicWriteResult {
        logger?.debug(
            "Writing typed value {length = ${value.size}, bytes = 0x${value.toHexString()}} " +
                "type=$writeType"
        )
        val androidPeripheral = peripheral as? AndroidBluetoothPeripheral
            ?: return CharacteristicWriteResult.Failed(
                IllegalArgumentException("Peripheral must be an AndroidBluetoothPeripheral")
            )
        val requestedCharacteristic =
            (characteristic as? AndroidBluetoothCharacteristic)?.characteristic
                ?: return CharacteristicWriteResult.Failed(
                    IllegalArgumentException(
                        "Characteristic must be an AndroidBluetoothCharacteristic"
                    )
                )
        val gatt = gattCallback.activeGattForDevice(androidPeripheral.device)
            ?: return CharacteristicWriteResult.Disconnected
        val generation = gattCallback.generationFor(gatt)
            ?: return CharacteristicWriteResult.Disconnected
        centralWriteState.validateWrite(
            peripheralUuid = peripheral.uuid,
            generation = generation,
            writeType = writeType,
            payloadSize = value.size,
        )?.let { return it }
        val targetCharacteristic =
            fetchCharacteristic(requestedCharacteristic, gatt, exactNativeIdentity = true)
                .firstOrNull()
            ?: return CharacteristicWriteResult.Failed(
                IllegalArgumentException(
                    "Characteristic ${characteristic.uuid} is not part of the active GATT"
                )
            )
        val operationKey = CentralGattOperationKey(
            generation = generation,
            type = CentralGattOperationType.WriteCharacteristic,
            identity = characteristicOperationIdentity(
                targetCharacteristic.service?.uuid?.toString(),
                targetCharacteristic.uuid.toString(),
            ),
        )
        val payload = value.copyOf()
        val nativeWriteType = when (writeType) {
            CharacteristicWriteType.WithResponse ->
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            CharacteristicWriteType.WithoutResponse ->
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val gate = gattCallback.operationGateFor(gatt, generation)
            ?: return CharacteristicWriteResult.Disconnected

        return suspendCancellableCoroutine { continuation ->
            val current = gattCallback.withCurrentResult(gatt) {
                val rejection = centralWriteState.validateAndSubmitWrite(
                    peripheralUuid = peripheral.uuid,
                    generation = generation,
                    writeType = writeType,
                    payloadSize = payload.size,
                ) {
                    val accepted = gattCallback.trySubmitTyped(gatt, gate,
                        key = operationKey,
                        label = "writeCharacteristic ${targetCharacteristic.uuid}",
                        action = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                gatt.writeCharacteristic(
                                    targetCharacteristic,
                                    payload,
                                    nativeWriteType,
                                ) == BluetoothStatusCodes.SUCCESS
                            } else {
                                @Suppress("DEPRECATION")
                                targetCharacteristic.writeType = nativeWriteType
                                @Suppress("DEPRECATION")
                                targetCharacteristic.value = payload
                                @Suppress("DEPRECATION")
                                gatt.writeCharacteristic(targetCharacteristic)
                            }
                        },
                        onComplete = { outcome ->
                            if (continuation.isActive) {
                                continuation.resume(outcome.toWriteResult())
                            }
                        },
                    )
                    if (accepted != true) {
                        return@validateAndSubmitWrite if (accepted == null || gate.isPoisoned) {
                            CharacteristicWriteResult.Disconnected
                        } else {
                            CharacteristicWriteResult.Backpressured
                        }
                    } else {
                        continuation.invokeOnCancellation {
                            gate.abandon(operationKey)
                        }
                    }
                    null
                }
                if (rejection != null && continuation.isActive) continuation.resume(rejection)
                true
            }
            if (current == null && continuation.isActive) {
                continuation.resume(CharacteristicWriteResult.Disconnected)
            }
        }
    }

    override suspend fun setNotificationSubscription(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        enabled: Boolean,
    ): NotificationSubscriptionResult {
        fun report(result: NotificationSubscriptionResult): NotificationSubscriptionResult {
            if (!_notificationSubscriptionUpdates.tryEmit(
                NotificationSubscriptionUpdate(
                    peripheralUuid = peripheral.uuid,
                    characteristicUuid = characteristic.uuid,
                    result = result,
                )
            )) {
                logger?.warn("Dropped notification subscription update for ${peripheral.uuid} (buffer full)")
            }
            return result
        }

        val androidPeripheral = peripheral as? AndroidBluetoothPeripheral
            ?: return report(
                NotificationSubscriptionResult.Failed(
                    IllegalArgumentException("Peripheral must be an AndroidBluetoothPeripheral")
                )
            )
        val requestedCharacteristic =
            (characteristic as? AndroidBluetoothCharacteristic)?.characteristic
                ?: return report(
                    NotificationSubscriptionResult.Failed(
                        IllegalArgumentException(
                            "Characteristic must be an AndroidBluetoothCharacteristic"
                        )
                    )
                )
        val gatt = gattCallback.activeGattForDevice(androidPeripheral.device)
            ?: return report(NotificationSubscriptionResult.Disconnected)
        val generation = gattCallback.generationFor(gatt)
            ?: return report(NotificationSubscriptionResult.Disconnected)
        val targetCharacteristic =
            fetchCharacteristic(requestedCharacteristic, gatt, exactNativeIdentity = true)
                .firstOrNull()
            ?: return report(
                NotificationSubscriptionResult.Failed(
                    IllegalArgumentException(
                        "Characteristic ${characteristic.uuid} is not part of the active GATT"
                    )
                )
            )
        val supportsNotify =
            targetCharacteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        val supportsIndicate =
            targetCharacteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        if (enabled && !supportsNotify && !supportsIndicate) {
            return report(NotificationSubscriptionResult.Unsupported)
        }
        // Some peripherals (e.g. characteristics that only advertise indications) don't set
        // PROPERTY_NOTIFY at all. Prefer notify when both are available, but fall back to
        // indicate so we don't incorrectly reject a perfectly valid subscription.
        val useIndication = enabled && !supportsNotify && supportsIndicate
        val cccd = targetCharacteristic.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG_UUID)
            ?: return report(NotificationSubscriptionResult.Unsupported)
        val operationKey = CentralGattOperationKey(
            generation = generation,
            type = CentralGattOperationType.WriteDescriptor,
            identity = descriptorOperationIdentity(
                targetCharacteristic.service?.uuid?.toString(),
                targetCharacteristic.uuid.toString(),
                cccd.uuid.toString(),
            ),
        )
        val gate = gattCallback.operationGateFor(gatt, generation)
            ?: return report(NotificationSubscriptionResult.Disconnected)

        return suspendCancellableCoroutine { continuation ->
            val action = AndroidNotificationSubscriptionAction(
                enabled = enabled,
                useIndication = useIndication,
                setLocalNotification = {
                    gatt.setCharacteristicNotification(targetCharacteristic, it)
                },
                writeCccd = { value ->
                    val payload = value.copyOf()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, payload) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = payload
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                },
            )
            val accepted = gattCallback.trySubmitTyped(gatt, gate,
                key = operationKey,
                label = "setNotificationSubscription ${targetCharacteristic.uuid} enabled=$enabled",
                action = action::submit,
                onComplete = { outcome ->
                    if (continuation.isActive) {
                        continuation.resume(report(outcome.toSubscriptionResult(enabled)))
                    }
                },
            )
            if (accepted != true) {
                continuation.resume(
                    report(
                        if (accepted == null || gate.isPoisoned) {
                            NotificationSubscriptionResult.Disconnected
                        } else {
                            NotificationSubscriptionResult.Failed(
                                IllegalStateException(
                                    "Another Android GATT operation is already in progress"
                                )
                            )
                        }
                    )
                )
            } else {
                continuation.invokeOnCancellation {
                    gate.abandon(operationKey)
                }
            }
        }
    }
    
    override suspend fun notifyCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        notify: Boolean
    ) {
        setCharacteristicNotification(
            peripheral,
            characteristic,
            notify,
            if (notify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        )
    }
    
    override suspend fun indicateCharacteristic(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        indicate: Boolean
    ) {
        setCharacteristicNotification(
            peripheral,
            characteristic,
            indicate,
            if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        )
    }
    
    override suspend fun readDescriptor(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        descriptor: BluetoothCharacteristicDescriptor
    ) {
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        val androidDesc = (descriptor as? AndroidBluetoothCharacteristicDescriptor)?.descriptor ?: return
        gattCallback.gattsForDevice(device).forEach { gatt ->
            gattCallback.enqueueOperation(
                gatt,
                CentralGattOperationType.ReadDescriptor,
                "readDescriptor ${androidDesc.uuid}",
                identity = descriptorOperationIdentity(
                    androidDesc.characteristic.service?.uuid?.toString(),
                    androidDesc.characteristic.uuid.toString(),
                    androidDesc.uuid.toString(),
                )
            ) {
                it.readDescriptor(androidDesc)
            }
        }
        logger?.debug("readDescriptor -> ${descriptor.uuid}")
    }

    override suspend fun writeDescriptor(
        peripheral: BluetoothPeripheral,
        descriptor: BluetoothCharacteristicDescriptor,
        value: ByteArray
    ) {
        logger?.debug("writeDescriptor ${descriptor.uuid} value: $value")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        val androidDesc = (descriptor as? AndroidBluetoothCharacteristicDescriptor)?.descriptor ?: return

        // Snapshot the payload so a caller that reuses/mutates its array after this call cannot change
        // the bytes that get written when the queued operation is finally dispatched.
        val payload = value.copyOf()
        gattCallback.gattsForDevice(device).forEach { gatt ->
            gattCallback.enqueueOperation(
                gatt,
                CentralGattOperationType.WriteDescriptor,
                "writeDescriptor ${androidDesc.uuid}",
                identity = descriptorOperationIdentity(
                    androidDesc.characteristic.service?.uuid?.toString(),
                    androidDesc.characteristic.uuid.toString(),
                    androidDesc.uuid.toString(),
                ),
                payloadBytes = payload.size,
            ) {
                androidDesc.value = payload
                it.writeDescriptor(androidDesc)
            }
        }
    }

    override suspend fun changeMTU(peripheral: BluetoothPeripheral, mtuSize: Int) {
        logger?.debug("changeMTU -> ${peripheral.uuid} mtuSize: $mtuSize")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        gattCallback.gattsForDevice(device).forEach { gatt ->
            gattCallback.enqueueOperation(gatt, CentralGattOperationType.ChangeMtu, "requestMtu $mtuSize") {
                it.requestMtu(mtuSize)
            }
        }
    }
    
    override fun refreshGattCache(peripheral: BluetoothPeripheral): Boolean {
        logger?.debug("refreshGattCache for ${peripheral.uuid}")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return false
        var result = false
        gattCallback.gattsForDevice(device).forEach { gatt ->
            try {
                val refreshed = gattCallback.withCurrentResult(gatt) {
                    val refreshMethod = gatt.javaClass.getMethod("refresh")
                    refreshMethod.invoke(gatt) as Boolean
                } ?: false
                logger?.debug("GATT cache refresh: $refreshed")
                result = result || refreshed
            } catch (e: Exception) {
                logger?.error("Failed to refresh GATT cache: ${e.message}", e)
            }
        }
        return result
    }
    
    override suspend fun openL2capChannel(
        peripheral: BluetoothPeripheral,
        psm: Int,
        secure: Boolean
    ): dev.bluefalcon.core.BluetoothSocket {
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device
            ?: throw L2capException("Peripheral must be an AndroidBluetoothPeripheral")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw L2capException("L2CAP channels require Android 10 (API 29) or higher")
        }
        val owner = try {
            openAndroidOwnedResource(
                lifetime, scope,
                create = {
                    if (secure) device.createL2capChannel(psm)
                    else device.createInsecureL2capChannel(psm)
                },
                connect = { it.connect() },
                close = { it.close() },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw L2capException("Failed to open L2CAP channel on PSM $psm", failure)
        }
        return try {
            lifetime.withOpen { L2CapSocket(owner, psm, peripheral, scope) }
                ?: throw L2capException("AndroidEngine is closed")
        } catch (failure: Throwable) {
            runCatching { owner.close() }
            throw failure
        }
    }

    override suspend fun createBond(peripheral: BluetoothPeripheral) {
        synchronized(lifetime.lock) {
            check(!lifetime.isClosed) { "AndroidEngine is closed" }

            logger?.debug("createBond ${peripheral.uuid}")
            ensureBondReceiverRegistered()
            val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
            device.createBond()
        }
    }
    
    override suspend fun removeBond(peripheral: BluetoothPeripheral) {
        synchronized(lifetime.lock) {
            check(!lifetime.isClosed) { "AndroidEngine is closed" }

            logger?.debug("removeBond ${peripheral.uuid}")
            ensureBondReceiverRegistered()
            val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
            try {
                device::class.java.getMethod("removeBond").invoke(device)
            } catch (e: NoSuchMethodException) {
                logger?.error("removeBond method not available on this device: ${e.message}")
            } catch (e: Exception) {
                logger?.error("Failed to remove bond: ${e.message}")
            }
        }
    }
    
    private fun ensureBondReceiverRegistered() {
        if (!isBondReceiverRegistered) {
            context.registerReceiver(bondStateReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            isBondReceiverRegistered = true
        }
    }
    
    private fun setCharacteristicNotification(
        peripheral: BluetoothPeripheral,
        characteristic: BluetoothCharacteristic,
        enable: Boolean,
        descriptorValue: ByteArray?
    ) {
        logger?.debug("setCharacteristicNotification for ${characteristic.uuid} enable: $enable")
        val device = (peripheral as? AndroidBluetoothPeripheral)?.device ?: return
        val androidChar = (characteristic as? AndroidBluetoothCharacteristic)?.characteristic ?: return
        
        gattCallback.gattsForDevice(device).forEach { gatt ->
            fetchCharacteristic(androidChar, gatt).forEach { char ->
                // setCharacteristicNotification only toggles local delivery; it issues no GATT
                // transaction and produces no callback, so it is safe to apply immediately. The CCC
                // descriptor write is the actual GATT operation and must be serialized through the
                // queue so it cannot race service discovery (the root cause of the reconnect bug).
                gattCallback.withCurrent(gatt) { gatt.setCharacteristicNotification(char, enable) }
                descriptorValue?.let { rawValue ->
                    val payload = rawValue.copyOf()
                    char.descriptors.forEach { descriptor ->
                        gattCallback.enqueueOperation(
                            gatt,
                            CentralGattOperationType.WriteDescriptor,
                            "writeDescriptor(CCC) ${descriptor.uuid} enable=$enable",
                            identity = descriptorOperationIdentity(
                                char.service?.uuid?.toString(),
                                char.uuid.toString(),
                                descriptor.uuid.toString(),
                            ),
                            payloadBytes = payload.size,
                        ) {
                            descriptor.value = payload
                            it.writeDescriptor(descriptor)
                        }
                    }
                }
            }
        }
    }
    
    private fun fetchCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        gatt: BluetoothGatt,
        exactNativeIdentity: Boolean = false,
    ): List<BluetoothGattCharacteristic> {
        val serviceUuid = characteristic.service?.uuid ?: return emptyList()
        val resolved = gatt.getService(serviceUuid)?.getCharacteristic(characteristic.uuid)
            ?: return emptyList()
        val target = if (exactNativeIdentity) {
            exactNativeAttribute(characteristic, resolved)
        } else {
            resolved
        }
        return listOfNotNull(target)
    }
    
    /** Immediately fence callbacks, close native owners and cancel engine work. */
    fun destroy() {
        lifetime.destroy()
    }

    /** Terminal close additionally waits for all engine-owned coroutine work. */
    override suspend fun close() {
        lifetime.close()
    }

    // Scan callback implementation
    private inner class BluetoothScanCallBack : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            addScanResult(result)
        }
        
        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { addScanResult(it) }
        }
        
        override fun onScanFailed(errorCode: Int) {
            logger?.error("Failed to scan with code $errorCode")
        }
        
        private fun addScanResult(result: ScanResult?) {
            synchronized(lifetime.lock) {
                if (lifetime.isClosed || !isScanning) return

                logger?.debug("addScanResult $result")
                result?.device?.let { device ->
                    val rawSize = result.scanRecord?.bytes?.size ?: 0
                    val record = result.scanRecord
                    val uuidCount = (record?.serviceUuids?.size ?: 0).toLong() + (record?.serviceData?.size ?: 0)
                    if (rawSize > MAX_SCAN_RECORD_BYTES || uuidCount > MAX_SCAN_RECORD_BYTES / 2) {
                        peripheralRetention.reject()
                        return
                    }
                    val advertisedServiceUUIDs = extractServiceUuids(result)
                    if (!matchesActiveFilters(advertisedServiceUUIDs)) return
                    val bluetoothPeripheral = AndroidBluetoothPeripheral(device)
                    val newRssi = result.rssi.toFloat()
                    bluetoothPeripheral.rssi = newRssi
                    val manufacturer = extractManufacturerData(result) ?: run { peripheralRetention.reject(); return }
                    val localName = extractLocalName(result)
                    val serviceData = extractServiceData(result) ?: run { peripheralRetention.reject(); return }
                    val existing = peripheralFor(device.address)
                    val retainedServiceData = serviceData.ifEmpty { existing?.serviceData ?: emptyMap() }
                    val retainedBytes = manufacturer.values.sumOf { it.size.toLong() } +
                        retainedServiceData.values.sumOf { it.size.toLong() } + advertisedServiceUUIDs.size * 16L
                    if (!peripheralRetention.offer(device.address, existing ?: bluetoothPeripheral, retainedBytes.toInt())) return
                    bluetoothPeripheral.manufacturerData = manufacturer
                    bluetoothPeripheral.advertisedServiceUUIDs = advertisedServiceUUIDs
                    bluetoothPeripheral.serviceData = serviceData
                    bluetoothPeripheral.isConnectable = extractConnectable(result)
                    bluetoothPeripheral.advertisedLocalName = localName
                    if (existing != null) {
                        (existing as? AndroidBluetoothPeripheral)?.rssi = newRssi
                        (existing as? AndroidBluetoothPeripheral)?.manufacturerData =
                            bluetoothPeripheral.manufacturerData
                        (existing as? AndroidBluetoothPeripheral)?.advertisedServiceUUIDs =
                            bluetoothPeripheral.advertisedServiceUUIDs
                        // A packet without service data keeps the last value seen.
                        if (serviceData.isNotEmpty()) (existing as? AndroidBluetoothPeripheral)?.serviceData = serviceData
                        (existing as? AndroidBluetoothPeripheral)?.isConnectable =
                            bluetoothPeripheral.isConnectable
                        // A passive scan can deliver a packet without the name. Keep the last known name.
                        if (localName != null) (existing as? AndroidBluetoothPeripheral)?.advertisedLocalName = localName
                        if (!_rssiUpdates.tryEmit(bluetoothPeripheral.uuid to newRssi)) {
                            logger?.debug("Dropped RSSI update for ${bluetoothPeripheral.uuid} (buffer full)")
                        }
                    } else {
                        _peripherals.value = peripheralRetention.snapshot().toSet()
                    }
                }
            }
        }

        /**
         * Matches [ServiceFilter]s in software against every service UUID we can observe in the
         * advertisement (service UUID list *and* service data), rather than relying on Android's
         * native `ScanFilter`, which only inspects the service UUID list AD structure. See
         * https://github.com/Reedyuk/blue-falcon/issues/222.
         */
        private fun matchesActiveFilters(advertisedServiceUUIDs: List<Uuid>): Boolean {
            val filters = activeScanFilters
            if (filters.isEmpty()) return true
            return filters.any { it.uuid in advertisedServiceUUIDs }
        }

        private fun extractServiceUuids(result: ScanResult): List<Uuid> {
            val scanRecord = result.scanRecord ?: return emptyList()
            val fromServiceUuidList = scanRecord.serviceUuids?.map { it.uuid.toString().toUuid() }
                ?: emptyList()
            val fromServiceData = scanRecord.serviceData?.keys?.map { it.uuid.toString().toUuid() }
                ?: emptyList()
            return (fromServiceUuidList + fromServiceData).distinct()
        }

        /** Returns `null` when the service data exceeds the scan record bounds, so the result is rejected. */
        private fun extractServiceData(result: ScanResult): Map<Uuid, ByteArray>? {
            val serviceData = result.scanRecord?.serviceData ?: return emptyMap()
            if (serviceData.size > MAX_SCAN_RECORD_BYTES / 2) return null
            var bytes = 0L
            for (value in serviceData.values) {
                bytes += value.size
                if (bytes > MAX_SCAN_RECORD_BYTES) return null
            }
            return serviceData.entries.associate { (key, value) -> key.uuid.toString().toUuid() to value.copyOf() }
        }

        /**
         * Reads the raw bytes because `ScanRecord.deviceName` keeps the last name AD structure in
         * the packet, which can be the shortened name. Falls back to `deviceName` without raw bytes.
         */
        private fun extractLocalName(result: ScanResult): String? {
            val scanRecord = result.scanRecord ?: return null
            val raw = scanRecord.bytes ?: return scanRecord.deviceName?.takeIf { it.isNotEmpty() }
            return parseAdvertisedLocalName(raw) ?: scanRecord.deviceName?.takeIf { it.isNotEmpty() }
        }

        private fun extractConnectable(result: ScanResult): Boolean? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) result.isConnectable else null

        private fun extractManufacturerData(result: ScanResult): Map<Int, ByteArray>? {
            val scanRecord = result.scanRecord ?: return emptyMap()
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val sparse = scanRecord.manufacturerSpecificData ?: return emptyMap()
                if (sparse.size() > MAX_SCAN_RECORD_BYTES / 2) return null
                var bytes = 0L
                for (i in 0 until sparse.size()) {
                    bytes += sparse.valueAt(i).size
                    if (bytes > MAX_SCAN_RECORD_BYTES) return null
                }
                (0 until sparse.size()).associate { i -> sparse.keyAt(i) to sparse.valueAt(i).copyOf() }
            } else {
                @Suppress("DEPRECATION")
                val raw = scanRecord.bytes ?: return emptyMap()
                parseManufacturerDataLegacy(raw)
            }
        }

        private fun parseManufacturerDataLegacy(raw: ByteArray): Map<Int, ByteArray> {
            var index = 0
            while (index < raw.size) {
                val length = raw[index].toUByte().toInt()
                index += 1
                if (length == 0) break
                if (index + length > raw.size) break
                val type = raw[index].toUByte().toInt()
                if (type == 0xFF && length >= 3) {
                    val companyId = (raw[index + 1].toInt() and 0xFF) or
                            ((raw[index + 2].toInt() and 0xFF) shl 8)
                    val payload = raw.copyOfRange(index + 3, index + length)
                    return mapOf(companyId to payload)
                }
                index += length
            }
            return emptyMap()
        }
    }
    
    // GATT callback implementation
    private inner class GattClientCallback : BluetoothGattCallback() {
        private val ownership = AndroidGattOwnership<BluetoothGatt>(lifetime.lock)
        internal val gatts: List<BluetoothGatt> get() = ownership.snapshot()
        private val disconnectHandler = Handler(Looper.getMainLooper())
        private val operationHandler = Handler(Looper.getMainLooper())
        private val pendingTimeouts = java.util.concurrent.ConcurrentHashMap<String, Runnable>()
        private val operationGates =
            java.util.concurrent.ConcurrentHashMap<BluetoothGatt, CentralGattOperationGate>()
        private val gattGenerations =
            java.util.concurrent.ConcurrentHashMap<BluetoothGatt, Long>()

        // ADR 0014: CentralGattOperationOutcome only carries a status code, not the byte value the
        // platform delivered - stash the value onCharacteristicRead observed for a given operation
        // key here so readCharacteristic()'s suspend point can retrieve it once trySubmitTyped's
        // onComplete callback fires.
        private val pendingReadValues = AndroidReadCallbackValues()

        fun takePendingReadValue(key: CentralGattOperationKey): ByteArray? =
            pendingReadValues.take(key)

        // Guards every compound read-modify-write over [gatts]/[operationGates] and the "is this the
        // last gatt for the address?" reset decision. These run on three different threads — GATT
        // callbacks on a binder thread, the disconnect watchdog on the main thread, and operation
        // enqueues on the caller's thread — so check-then-act sequences must be serialized. Lock order
        // is always gattLock -> queue monitor; no path takes them the other way, so there is no
        // deadlock with [CentralGattOperationGate]'s per-instance synchronization.
        private val gattLock = ownership.lock

        fun connect(device: BluetoothDevice, autoConnect: Boolean): BluetoothGatt? =
            synchronized(gattLock) {
                if (lifetime.isClosed) return@synchronized null
                // Admission is checked before native allocation. Retire same-address owners
                // first, so replacement never exceeds the native handle capacity transiently.
                cancelDisconnectTimeout(device.address)
                ownership.open(device.address,
                    create = { device.connectGatt(context, autoConnect, this, transportMethod) },
                    retire = { check(closeAndForget(it)) { "Previous native GATT could not be retired" } },
                )
            }

        fun checkCapacity(address: String) = ownership.checkCapacity(address)

        private fun addGatt(gatt: BluetoothGatt): Boolean = synchronized(gattLock) {
            if (gatts.none { it === gatt }) return@synchronized false
            try {
                gattGenerations.computeIfAbsent(gatt) { centralWriteState.onConnected(gatt.device.address) }
                true
            } catch (failure: IllegalStateException) {
                // Never wrap/reuse generation identities if the scalar sequence is exhausted.
                closeAndForget(gatt)
                logger?.error("Connection generation exhausted for ${gatt.device.address}", failure)
                peripheralFor(gatt.device.address)?.let { peer ->
                    if (!_connectionStateUpdates.tryEmit(ConnectionStateUpdate(peer, BluetoothPeripheralState.Disconnected))) {
                        logger?.warn("Dropped disconnect event for ${gatt.device.address} (buffer full)")
                    }
                }
                false
            }
        }

        /**
         * Removes, closes and forgets [gatt], clearing its operation queue and — only when no newer
         * gatt for the same address remains tracked — the reused peripheral's stale connection state.
         * Idempotent, so it is safe if both STATE_DISCONNECTED and the force-close watchdog fire.
         */
        private fun closeAndForget(gatt: BluetoothGatt): Boolean = synchronized(gattLock) {
            val wasCurrent = ownership.forget(gatt)
            if (wasCurrent) cancelDisconnectTimeout(gatt.device.address)
            val generation = gattGenerations.remove(gatt)
            operationGates.remove(gatt)?.disconnect()
            if (generation != null) {
                centralWriteState.onDisconnected(gatt.device.address, generation)
            }
            var nativeClosed = true
            try {
                gatt.close()
            } catch (e: Exception) {
                nativeClosed = false
                ownership.refuseNewOwners(e)
                lifetime.recordCleanupFailure(e)
                logger?.error("Error closing gatt for ${gatt.device.address}: ${e.message}")
            }
            if (gattsForDevice(gatt.device).isEmpty()) {
                resetPeripheralState(gatt.device.address)
            }
            nativeClosed
        }

        fun withCurrent(gatt: BluetoothGatt, action: () -> Unit): Boolean =
            ownership.withCurrent(gatt) { if (!lifetime.isClosed) action() }

        fun <T> withCurrentResult(gatt: BluetoothGatt, action: () -> T): T? = synchronized(gattLock) {
            if (lifetime.isClosed || gatts.none { it === gatt }) null else action()
        }

        fun gattsForDevice(device: BluetoothDevice): List<BluetoothGatt> =
            gatts.filter { it.device.address == device.address }

        fun activeGattForDevice(device: BluetoothDevice): BluetoothGatt? =
            gattsForDevice(device).firstOrNull { gattGenerations.containsKey(it) }

        fun generationFor(gatt: BluetoothGatt): Long? = gattGenerations[gatt]

        fun operationGateFor(
            gatt: BluetoothGatt,
            generation: Long,
        ): CentralGattOperationGate? = synchronized(gattLock) {
            if (lifetime.isClosed || gatts.none { it === gatt } || gattGenerations[gatt] != generation) {
                return@synchronized null
            }
            operationGates.computeIfAbsent(gatt) {
                createOperationGate(gatt, generation)
            }
        }

        fun trySubmitTyped(
            gatt: BluetoothGatt,
            gate: CentralGattOperationGate,
            key: CentralGattOperationKey,
            label: String,
            action: () -> Boolean,
            onComplete: (CentralGattOperationOutcome) -> Unit,
        ): Boolean? = synchronized(gattLock) {
            if (lifetime.isClosed || gatts.none { it === gatt } || operationGates[gatt] !== gate) {
                return@synchronized null
            }
            gate.trySubmitTyped(key, label, action, onComplete)
        }

        private fun createOperationGate(
            gatt: BluetoothGatt,
            generation: Long,
        ): CentralGattOperationGate =
            CentralGattOperationGate(
                timeoutMillis = gattOperationTimeoutMillis,
                timeoutScheduler = CentralGattTimeoutScheduler { delayMillis, onTimeout ->
                    val timeout = Runnable {
                        lifetime.withOpen { onTimeout() }
                    }
                    operationHandler.postDelayed(timeout, delayMillis)
                    CentralGattTimeoutHandle {
                        operationHandler.removeCallbacks(timeout)
                    }
                },
                onBusy = {
                    centralWriteState.onBusy(gatt.device.address, generation)
                },
                onReady = {
                    centralWriteState.onReady(gatt.device.address, generation)
                },
                onPoisoned = {
                    logger?.warn(
                        "GATT operation timeout or storage overload for ${gatt.device.address}; " +
                            "disconnecting the poisoned connection"
                    )
                    centralWriteState.onDisconnected(gatt.device.address, generation)
                    try {
                        gatt.disconnect()
                    } catch (failure: Throwable) {
                        logger?.error(
                            "Failed to disconnect poisoned GATT for " +
                                "${gatt.device.address}: ${failure.message}",
                            failure,
                        )
                    } finally {
                        scheduleDisconnectTimeout(gatt)
                    }
                },
            )

        /**
         * Append a GATT operation to this gatt's serialized FIFO queue. Android allows only one GATT
         * operation in flight per connection; a second issued before the first's callback returns is
         * silently dropped. The queue dispatches one at a time and advances from the matching callback
         * so descriptor writes cannot race service discovery / MTU / each other. A timeout poisons and
         * disconnects the connection because Android provides no operation token that could distinguish
         * its late callback from a retry.
         */
        fun enqueueOperation(
            gatt: BluetoothGatt,
            type: CentralGattOperationType,
            label: String,
            identity: String? = null,
            payloadBytes: Int = 0,
            action: (BluetoothGatt) -> Boolean
        ) {
            synchronized(gattLock) {
                // Don't (re)create a queue for a gatt that has already been forgotten; that would both
                // leak the queue and dispatch onto a dead connection.
                if (gatts.none { it === gatt }) {
                    logger?.debug("Skipping GATT op '$label' — gatt for ${gatt.device.address} is no longer tracked")
                    return
                }
                val generation = gattGenerations[gatt] ?: return
                operationGateFor(gatt, generation)?.enqueueLegacy(
                    key = CentralGattOperationKey(generation, type, identity),
                    label = label,
                    payloadBytes = payloadBytes,
                ) {
                    action(gatt)
                }
            }
        }

        private fun completeOperation(
            gatt: BluetoothGatt,
            type: CentralGattOperationType,
            identity: String? = null,
            status: Int,
        ) {
            val generation = gattGenerations[gatt] ?: return
            operationGates[gatt]?.complete(
                key = CentralGattOperationKey(generation, type, identity),
                status = status,
                successful = status == BluetoothGatt.GATT_SUCCESS,
            )
        }

        fun scheduleDisconnectTimeout(gatt: BluetoothGatt) = ownership.withCurrent(gatt) {
            val address = gatt.device.address
            cancelDisconnectTimeout(address)
            lateinit var timeoutRunnable: Runnable
            timeoutRunnable = Runnable {
                ownership.withCurrent(gatt) {
                    if (pendingTimeouts.remove(address, timeoutRunnable)) {
                        logger?.warn("Disconnect timeout for $address — forcing close")
                        closeAndForget(gatt)
                    }
                }
            }
            pendingTimeouts[address] = timeoutRunnable
            disconnectHandler.postDelayed(timeoutRunnable, DISCONNECT_TIMEOUT_MS)
        }

        private fun cancelDisconnectTimeout(address: String) {
            pendingTimeouts.remove(address)?.let { disconnectHandler.removeCallbacks(it) }
        }

        fun closeAll() = synchronized(gattLock) {
            pendingTimeouts.keys.toList().forEach { cancelDisconnectTimeout(it) }
            gatts.toList().forEach(::closeAndForget)
            operationGates.values.toList().forEach { it.disconnect() }
            operationGates.clear()
            gattGenerations.clear()
            pendingReadValues.clear()
            disconnectHandler.removeCallbacksAndMessages(null)
            operationHandler.removeCallbacksAndMessages(null)
        }

        fun disconnectAllOnAdapterOff() = synchronized(gattLock) {
            pendingTimeouts.keys.toList().forEach { cancelDisconnectTimeout(it) }
            gatts.toList().forEach { gatt ->
                logger?.info("Adapter off - forcing disconnect for ${gatt.device.address}")
                closeAndForget(gatt)
            }
        }
        
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onConnectionStateChange status: $status newState: $newState")
                gatt.device.let { device ->
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        logger?.info("Connected to ${device.address}")
                        if (!addGatt(gatt)) return@withCurrent
                        peripheralFor(device.address)?.let { peripheral ->
                            if (!_connectionStateUpdates.tryEmit(
                                ConnectionStateUpdate(peripheral, BluetoothPeripheralState.Connected)
                            )) {
                                logger?.warn("Dropped connect event for ${device.address} (buffer full)")
                            }
                        }
                        if (autoDiscoverAllServicesAndCharacteristics) {
                            // Serialize the post-connect service discovery and RSSI read; issued back to
                            // back without a queue, the second would race the first and be dropped.
                            // Discovery is enqueued first because it is the critical path consumers gate
                            // subscription work on — the best-effort RSSI read must not sit ahead of it,
                            // or a dropped RSSI callback would stall discovery for the full op watchdog.
                            enqueueOperation(gatt, CentralGattOperationType.DiscoverServices, "discoverServices") {
                                it.discoverServices()
                            }
                            enqueueOperation(gatt, CentralGattOperationType.ReadRssi, "readRemoteRssi") {
                                it.readRemoteRssi()
                            }
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        logger?.info("Disconnected from ${device.address}")
                        peripheralFor(device.address)?.let { peripheral ->
                            if (!_connectionStateUpdates.tryEmit(
                                ConnectionStateUpdate(peripheral, BluetoothPeripheralState.Disconnected)
                            )) {
                                logger?.warn("Dropped disconnect event for ${device.address} (buffer full)")
                            }
                        }
                        // closeAndForget removes/closes the gatt, clears its queue, and resets the reused
                        // peripheral's transient state so a later reconnect waits for the new connection's
                        // discovery/MTU instead of reading stale values — but only if no newer gatt for this
                        // address is already tracked (reconnect race).
                        closeAndForget(gatt)
                    }
                }
            }
        }
        
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.info("onServicesDiscovered status=$status")
                // Advance the queue regardless of status so a failed discovery does not stall it.
                gatt.let {
                    completeOperation(
                        it,
                        CentralGattOperationType.DiscoverServices,
                        status = status,
                    )
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    logger?.error("Service discovery failed with status $status")
                    return@withCurrent
                }
                gatt.device.let { device ->
                    val peripheral = peripheralFor(device.address) ?: return@let
                    val services = gatt.services.map { AndroidBluetoothService(it) }
                    peripheral._servicesFlow.value = services
                    // Android discovers services and characteristics atomically — emit both phases.
                    if (!_serviceDiscoveryUpdates.tryEmit(
                        ServiceDiscoveryUpdate(peripheral, ServiceDiscoveryPhase.ServicesDiscovered)
                    )) {
                        logger?.warn("Dropped service discovery event for ${device.address} (buffer full)")
                    }
                    services.forEach { service ->
                        if (!_serviceDiscoveryUpdates.tryEmit(
                            ServiceDiscoveryUpdate(peripheral, ServiceDiscoveryPhase.CharacteristicsDiscovered, service)
                        )) {
                            logger?.debug("Dropped characteristic discovery event for ${device.address} (buffer full)")
                        }
                    }
                }
            }
        }
        
        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onMtuChanged mtu=$mtu status=$status")
                gatt.device.let { device ->
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        peripheralFor(device.address)?.mtuSize = mtu
                    }
                    gattGenerations[gatt]?.let { generation ->
                        centralWriteState.onMtuChanged(
                            peripheralUuid = device.address,
                            generation = generation,
                            mtu = mtu,
                            successful = status == BluetoothGatt.GATT_SUCCESS,
                        )
                    }
                }
                gatt.let {
                    completeOperation(
                        it,
                        CentralGattOperationType.ChangeMtu,
                        status = status,
                    )
                }
            }
        }
        
        override fun onReadRemoteRssi(gatt: BluetoothGatt?, rssi: Int, status: Int) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onReadRemoteRssi $rssi")
                gatt.let {
                    completeOperation(
                        it,
                        CentralGattOperationType.ReadRssi,
                        status = status,
                    )
                }
                gatt.device.let { device ->
                    peripheralFor(device.address)?.rssi = rssi.toFloat()
                }
            }
        }
        
        override fun onCharacteristicRead(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onCharacteristicRead ${characteristic?.uuid} status=$status")
                gatt.let {
                    val identity = characteristicOperationIdentity(
                        characteristic?.service?.uuid?.toString(),
                        characteristic?.uuid?.toString(),
                    )
                    val generation = gattGenerations[it] ?: return@withCurrent
                    val key = CentralGattOperationKey(generation, CentralGattOperationType.ReadCharacteristic, identity)
                    pendingReadValues.withValue(key, characteristic?.value?.copyOf()) {
                        completeOperation(it, CentralGattOperationType.ReadCharacteristic, identity, status)
                    }
                }
            }
        }
        
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?
        ) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onCharacteristicChanged ${characteristic?.uuid}")
                if (characteristic == null) return@withCurrent

                val value = characteristic.value?.copyOf() ?: return@withCurrent
                val peripheral = peripheralFor(gatt.device.address) ?: AndroidBluetoothPeripheral(gatt.device)
                val bluetoothCharacteristic = AndroidBluetoothCharacteristic(characteristic)
                bluetoothCharacteristic.emitNotification(value)
                if (!_characteristicNotifications.tryEmit(
                    CharacteristicNotification(
                        peripheral = peripheral,
                        characteristic = bluetoothCharacteristic,
                        value = value
                    )
                )) {
                    logger?.debug("Dropped characteristic notification for ${gatt.device.address} (buffer full)")
                }
            }
        }
        
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onCharacteristicWrite ${characteristic?.uuid} status=$status")
                gatt.let {
                    completeOperation(
                        it,
                        CentralGattOperationType.WriteCharacteristic,
                        characteristicOperationIdentity(
                            characteristic?.service?.uuid?.toString(),
                            characteristic?.uuid?.toString(),
                        ),
                        status,
                    )
                }
            }
        }

        override fun onDescriptorRead(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int
        ) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onDescriptorRead ${descriptor?.uuid}")
                gatt.let {
                    completeOperation(
                        it,
                        CentralGattOperationType.ReadDescriptor,
                        descriptorOperationIdentity(
                            descriptor?.characteristic?.service?.uuid?.toString(),
                            descriptor?.characteristic?.uuid?.toString(),
                            descriptor?.uuid?.toString(),
                        ),
                        status,
                    )
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt?,
            descriptor: BluetoothGattDescriptor?,
            status: Int
        ) {
            ownership.withCurrent(gatt) { gatt ->
                logger?.debug("onDescriptorWrite ${descriptor?.uuid} status=$status")
                gatt.let {
                    completeOperation(
                        it,
                        CentralGattOperationType.WriteDescriptor,
                        descriptorOperationIdentity(
                            descriptor?.characteristic?.service?.uuid?.toString(),
                            descriptor?.characteristic?.uuid?.toString(),
                            descriptor?.uuid?.toString(),
                        ),
                        status,
                    )
                }
            }
        }

    }

    companion object {
        // ScanResult combines advertisement and scan response, each allowing 1650 extended bytes.
        private const val MAX_SCAN_RECORD_BYTES = 3_300
        private const val DISCONNECT_TIMEOUT_MS = 5_000L
        private val CLIENT_CHARACTERISTIC_CONFIG_UUID =
            java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * Default watchdog timeout for a single in-flight GATT operation (see the `operationTimeout`
         * constructor parameter). If its callback never arrives (the stack occasionally drops one),
         * the connection is quarantined and disconnected after this delay. Comfortably longer than
         * any normal read/write/discover/MTU exchange.
         */
        val DEFAULT_OPERATION_TIMEOUT: Duration = 10.seconds
    }
}

/**
 * Converts the engine's `operationTimeout` into the operation gate's watchdog delay: `null` for
 * [Duration.INFINITE] (no watchdog), otherwise whole milliseconds, at least one.
 */
internal fun gattOperationWatchdogMillis(operationTimeout: Duration): Long? {
    require(operationTimeout.isPositive()) { "Operation timeout must be positive, was $operationTimeout" }
    return if (operationTimeout.isInfinite()) null else operationTimeout.inWholeMilliseconds.coerceAtLeast(1)
}

private const val AD_TYPE_SHORTENED_LOCAL_NAME = 0x08
private const val AD_TYPE_COMPLETE_LOCAL_NAME = 0x09

/**
 * Returns the local name from raw advertisement bytes. The complete name (AD type 0x09) wins over
 * the shortened name (AD type 0x08), whatever their order. Returns `null` when no AD structure
 * carries a non-empty name. The parser stops at the first malformed AD structure.
 */
internal fun parseAdvertisedLocalName(raw: ByteArray): String? {
    var shortened: String? = null
    var index = 0
    while (index < raw.size) {
        val length = raw[index].toUByte().toInt()
        if (length == 0 || index + 1 + length > raw.size) break
        val type = raw[index + 1].toUByte().toInt()
        if (type == AD_TYPE_COMPLETE_LOCAL_NAME || type == AD_TYPE_SHORTENED_LOCAL_NAME) {
            val name = raw.decodeToString(index + 2, index + 1 + length).trimEnd('\u0000')
            if (name.isNotEmpty()) {
                if (type == AD_TYPE_COMPLETE_LOCAL_NAME) return name
                if (shortened == null) shortened = name
            }
        }
        index += 1 + length
    }
    return shortened
}

/** Framework-independent `ScanSettings` values, so the mapping is unit-testable. */
internal data class AndroidScanSettings(val scanMode: Int, val reportDelayMillis: Long)

/**
 * The service UUID of each platform `ScanFilter` the scan passes to Android, `null` for an empty
 * filter. Without [ScanConfig.platformServiceFilter], or without service filters, this is one empty
 * filter: the unfiltered platform scan of issue #222.
 */
internal fun ScanConfig.toAndroidScanFilterServiceUuids(filters: List<ServiceFilter>): List<String?> =
    if (platformServiceFilter && filters.isNotEmpty()) {
        filters.map { it.uuid.toString() }.distinct()
    } else {
        listOf(null)
    }

/**
 * Maps the return value of `BluetoothGatt.requestConnectionPriority` on each current GATT client
 * of a device. A device normally has one; the request counts as taken if any of them took it.
 */
internal fun connectionPriorityResultOf(accepted: List<Boolean>): ConnectionPriorityResult = when {
    accepted.isEmpty() -> ConnectionPriorityResult.Disconnected
    accepted.any { it } -> ConnectionPriorityResult.Requested
    else -> ConnectionPriorityResult.Rejected
}

/** [ScanConfig] defaults map to the previous hardcoded `SCAN_MODE_LOW_LATENCY` and no batching. */
internal fun ScanConfig.toAndroidScanSettings(): AndroidScanSettings = AndroidScanSettings(
    scanMode = when (mode) {
        ScanMode.Opportunistic -> ScanSettings.SCAN_MODE_OPPORTUNISTIC
        ScanMode.LowPower -> ScanSettings.SCAN_MODE_LOW_POWER
        ScanMode.Balanced -> ScanSettings.SCAN_MODE_BALANCED
        ScanMode.LowLatency -> ScanSettings.SCAN_MODE_LOW_LATENCY
    },
    reportDelayMillis = reportDelay.inWholeMilliseconds,
)
