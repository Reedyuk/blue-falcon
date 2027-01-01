package dev.bluefalcon.peripheral.android

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import dev.bluefalcon.core.BluetoothNotEnabledException
import dev.bluefalcon.core.BluetoothPermissionException
import dev.bluefalcon.core.L2capException
import dev.bluefalcon.core.Logger
import dev.bluefalcon.peripheral.AdvertiseConfig
import dev.bluefalcon.peripheral.AdvertiseMode
import dev.bluefalcon.peripheral.AdvertiseTxPower
import dev.bluefalcon.peripheral.CharacteristicProperty
import dev.bluefalcon.peripheral.GattCharacteristicConfig
import dev.bluefalcon.peripheral.GattCharacteristicId
import dev.bluefalcon.peripheral.GattDescriptorConfig
import dev.bluefalcon.peripheral.GattDescriptorId
import dev.bluefalcon.peripheral.GattResponseStatus
import dev.bluefalcon.peripheral.GattServiceConfig
import dev.bluefalcon.peripheral.GattServiceId
import dev.bluefalcon.peripheral.NotificationMode
import dev.bluefalcon.peripheral.PeripheralSessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import java.util.UUID as JavaUuid
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
internal class FrameworkAndroidBluetoothStack(
    context: Context,
    private val logger: Logger?,
) : AndroidBluetoothStack {
    private val applicationContext = context.applicationContext
    private val bluetoothManager =
        applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val lock = Any()
    private val payloadAdmission = AndroidPayloadAdmission()
    private val linkMtus = AndroidLinkMtus.memory

    private val lifecycleState = AndroidGattLifecycleState()
    private val serviceGate =
        AndroidGattServiceGate<BluetoothGattService, PendingService>()
    private var gattServer: BluetoothGattServer? = null
    private var currentAdvertiser: BluetoothLeAdvertiser? = null
    private var currentAdvertiseCallback: AdvertiseCallback? = null
    private var pendingAdvertising: CompletableDeferred<Unit>? = null
    private val targetsBySession = AndroidNativeSessionOwners<FrameworkSessionTarget>()
    private val devicesBySession = mutableMapOf<PeripheralSessionId, BluetoothDevice>()
    private val holds = AndroidSessionHolds<FrameworkSessionTarget> { target ->
        runCatching { target.server.cancelConnection(target.device) }
            .onFailure { logger?.warn("Failed to release the hold on an Android GATT connection", it) }
    }
    private val characteristicsById =
        mutableMapOf<GattCharacteristicId, BluetoothGattCharacteristic>()

    override val capabilities: AndroidStackCapabilities
        get() {
            val adapter = bluetoothManager.adapter
            return AndroidStackCapabilities(
                localGattServer = adapter != null,
                connectableAdvertising = adapter != null && runCatching {
                    adapter.isMultipleAdvertisementSupported
                }.getOrDefault(true),
                l2capServer = adapter != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            )
        }

    override fun validateStart() {
        val adapter = bluetoothManager.adapter ?: return
        validateAndroidPeripheralAccess(
            sdkInt = Build.VERSION.SDK_INT,
            connectGranted = applicationContext.hasPermission(Manifest.permission.BLUETOOTH_CONNECT),
            advertiseGranted = applicationContext.hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE),
            adapterEnabled = { adapter.isEnabled },
        )
    }

    override suspend fun open(listener: AndroidBluetoothStackListener) =
        openGattServer(listener)

    override suspend fun addService(service: GattServiceConfig) =
        addServiceAndAwaitCallback(service)

    override suspend fun startAdvertising(config: AdvertiseConfig) =
        startAdvertisingAndAwaitCallback(config)

    override fun sendResponse(response: AndroidGattResponse): Boolean =
        sendTargetedResponse(response)

    override fun notify(request: AndroidNotificationRequest): AndroidNotificationStartResult =
        sendTargetedNotification(request)

    override fun disconnect(sessionId: PeripheralSessionId): Boolean =
        cancelTargetedConnection(sessionId)

    override fun stopAdvertising() = stopCurrentAdvertisement()

    override fun clearServices() {
        val server = synchronized(lock) { gattServer }
        server?.clearServices()
    }

    override fun closeGattServer() = closeCurrentGattServer()

    override fun listenL2cap(secure: Boolean): AndroidL2capServerChannel {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw L2capException("Android L2CAP CoC server requires Android 10 (API 29)")
        }
        val adapter = bluetoothManager.adapter
            ?: throw L2capException("Android Bluetooth adapter is unavailable")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !applicationContext.hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            throw BluetoothPermissionException()
        }
        val server = try {
            if (secure) adapter.listenUsingL2capChannel() else adapter.listenUsingInsecureL2capChannel()
        } catch (cause: SecurityException) {
            throw BluetoothPermissionException().also { it.initCause(cause) }
        } catch (cause: IOException) {
            throw L2capException("Android refused to open an L2CAP server", cause)
        }
        return FrameworkL2capServerChannel(server)
    }

    private fun openGattServer(listener: AndroidBluetoothStackListener) {
        AndroidLinkMtus.observe(applicationContext, logger)
        val attempt = synchronized(lock) {
            check(gattServer == null) { "Android GATT server is already open" }
            lifecycleState.beginOpen()
        }

        val callback = createGattServerCallback(listener, attempt.generation)
        val openedServer = try {
            bluetoothManager.openGattServer(applicationContext, callback)
        } catch (cause: Throwable) {
            synchronized(lock) { lifecycleState.failOpen(attempt) }
            throw cause
        }

        if (openedServer == null) {
            synchronized(lock) { lifecycleState.failOpen(attempt) }
            throw IllegalStateException("Android failed to open a GATT server")
        }

        val accepted = synchronized(lock) {
            if (lifecycleState.publishOpen(attempt)) {
                gattServer = openedServer
                true
            } else {
                false
            }
        }
        if (!accepted) {
            openedServer.close()
            throw CancellationException("Android GATT server opening was cancelled")
        }
    }

    private suspend fun addServiceAndAwaitCallback(config: GattServiceConfig) {
        val characteristicIds = config.characteristics.map { Uuid.parse(it.uuid) }
        requireUniqueCharacteristicIds(emptySet(), characteristicIds)
        val built = buildService(config)
        val completion = CompletableDeferred<Unit>()
        val operationAndServer = synchronized(lock) {
            val currentServer = checkNotNull(gattServer) { "Android GATT server is not open" }
            val generation = checkNotNull(lifecycleState.activeGeneration) {
                "Android GATT server generation is not active"
            }
            requireUniqueCharacteristicIds(
                existing = characteristicsById.keys.mapTo(mutableSetOf()) { it.uuid },
                additions = characteristicIds,
            )
            val operation = serviceGate.begin(
                generation = generation,
                identity = built.service,
                payload = PendingService(built, completion),
            )
            operation to currentServer
        }
        val operation = operationAndServer.first
        val server = operationAndServer.second

        val accepted = try {
            server.addService(built.service)
        } catch (cause: Throwable) {
            synchronized(lock) { serviceGate.clear(operation) }
            throw cause
        }
        if (!accepted) {
            synchronized(lock) { serviceGate.clear(operation) }
            throw IllegalStateException("Android rejected GATT service ${config.uuid}")
        }

        completion.await()
    }

    private suspend fun startAdvertisingAndAwaitCallback(config: AdvertiseConfig) {
        val adapter = bluetoothManager.adapter
            ?: throw IllegalStateException("Android Bluetooth adapter is unavailable")
        val advertiser = adapter.bluetoothLeAdvertiser
            ?: throw IllegalStateException("Android BLE advertising is unavailable")
        val completion = CompletableDeferred<Unit>()
        val callback = createAdvertiseCallback(completion)

        synchronized(lock) {
            check(currentAdvertiseCallback == null) { "Android BLE advertising is already active" }
            currentAdvertiser = advertiser
            currentAdvertiseCallback = callback
            pendingAdvertising = completion
        }

        try {
            // Legacy Android BLE advertising caps each packet at 31 bytes. A 128-bit
            // service UUID alone consumes 18 of those, so putting the device name in the
            // *same* packet (as done previously) easily overflows the budget and fails
            // with ADVERTISE_FAILED_DATA_TOO_LARGE (error code 1). Splitting the device
            // name into a separate scan response packet gives each its own 31-byte
            // budget, which is the standard technique for this limitation.
            advertiser.startAdvertising(
                config.toAdvertiseSettings(),
                config.toAdvertiseData(),
                config.toScanResponseData(),
                callback,
            )
            completion.await()
        } catch (cause: Throwable) {
            val shouldStop = clearAdvertisementIfCurrent(callback)
            if (shouldStop) {
                runCatching { advertiser.stopAdvertising(callback) }
                    .onFailure { logger?.warn("Failed to stop Android BLE advertising", it) }
            }
            throw cause
        }
    }

    /** Captures the server and connection identity; invalidation and native submission share the lock. */
    private inner class FrameworkSessionTarget(
        val sessionId: PeripheralSessionId,
        val server: BluetoothGattServer,
        val device: BluetoothDevice,
    ) : AndroidSessionTarget {
        override fun isCurrent(): Boolean = synchronized(lock) {
            gattServer === server && targetsBySession[sessionId] === this
        }
        override fun sendResponse(response: AndroidGattResponse): Boolean = synchronized(lock) {
            if (!isCurrent()) return@synchronized false
            try {
                server.sendResponse(device, response.requestId, response.status.toAndroidGattStatus(), response.offset, response.value)
            } catch (cause: Throwable) {
                logger?.warn("Failed to send Android GATT response", cause)
                false
            }
        }
        override fun notify(request: AndroidNotificationRequest): AndroidNotificationStartResult = synchronized(lock) {
            if (!isCurrent()) AndroidNotificationStartResult.Rejected(IllegalStateException("Android notification connection has retired"))
            else sendTargetedNotification(request)
        }
        override fun retire() {
            val owned = synchronized(lock) {
                if (gattServer !== server || !targetsBySession.retire(sessionId, this)) false
                else {
                    devicesBySession.remove(sessionId)
                    holds.ended(this)
                    true
                }
            }
            if (owned) server.cancelConnection(device)
        }
        override fun disconnect(): Boolean = synchronized(lock) {
            if (!isCurrent()) return@synchronized false
            try {
                holds.givenUp(this)
                server.cancelConnection(device)
                true
            } catch (cause: Throwable) {
                logger?.warn("Failed to disconnect Android GATT session", cause)
                false
            }
        }
        override fun hold(): Boolean = synchronized(lock) {
            if (!isCurrent()) return@synchronized false
            try {
                // false: a direct connect. On an open connection it only makes this server one of its holders.
                holds.hold(this) { server.connect(device, false) }
            } catch (cause: Throwable) {
                logger?.warn("Failed to hold Android GATT session", cause)
                false
            }
        }
    }

    private fun sendTargetedResponse(response: AndroidGattResponse): Boolean {
        val target = synchronized(lock) {
            val server = gattServer ?: return@synchronized null
            val device = devicesBySession[response.sessionId] ?: return@synchronized null
            server to device
        } ?: return false

        return try {
            target.first.sendResponse(
                target.second,
                response.requestId,
                response.status.toAndroidGattStatus(),
                response.offset,
                response.value,
            )
        } catch (cause: Throwable) {
            logger?.warn("Failed to send Android GATT response", cause)
            false
        }
    }

    private fun sendTargetedNotification(
        request: AndroidNotificationRequest,
    ): AndroidNotificationStartResult {
        val target = synchronized(lock) {
            val server = gattServer ?: return@synchronized null
            val device = devicesBySession[request.sessionId] ?: return@synchronized null
            val characteristic = characteristicsById[request.characteristicId]
                ?: return@synchronized null
            NotificationTarget(server, device, characteristic)
        } ?: return AndroidNotificationStartResult.Rejected(
            IllegalStateException("Android notification target is unavailable"),
        )

        return try {
            val value = request.value
            val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                target.server.notifyCharacteristicChanged(
                    target.device,
                    target.characteristic,
                    request.mode.toAndroidConfirm(),
                    value,
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                target.characteristic.value = value.copyOf()
                @Suppress("DEPRECATION")
                target.server.notifyCharacteristicChanged(
                    target.device,
                    target.characteristic,
                    request.mode.toAndroidConfirm(),
                )
            }
            if (accepted) {
                AndroidNotificationStartResult.Accepted
            } else {
                AndroidNotificationStartResult.Rejected(
                    IllegalStateException("Android rejected the GATT notification"),
                )
            }
        } catch (cause: Throwable) {
            AndroidNotificationStartResult.Rejected(cause)
        }
    }

    private fun cancelTargetedConnection(sessionId: PeripheralSessionId): Boolean {
        val target = synchronized(lock) {
            val server = gattServer ?: return@synchronized null
            val device = devicesBySession[sessionId] ?: return@synchronized null
            targetsBySession[sessionId]?.let(holds::givenUp)
            server to device
        } ?: return false

        return try {
            target.first.cancelConnection(target.second)
            true
        } catch (cause: Throwable) {
            logger?.warn("Failed to disconnect Android GATT session ${sessionId.value}", cause)
            false
        }
    }

    private fun stopCurrentAdvertisement() {
        val stopped = synchronized(lock) {
            val advertiser = currentAdvertiser
            val callback = currentAdvertiseCallback
            val completion = pendingAdvertising
            currentAdvertiser = null
            currentAdvertiseCallback = null
            pendingAdvertising = null
            StoppedAdvertisement(advertiser, callback, completion)
        }

        stopped.completion?.completeExceptionally(
            CancellationException("Android BLE advertising was stopped"),
        )
        if (stopped.advertiser != null && stopped.callback != null) {
            runCatching { stopped.advertiser.stopAdvertising(stopped.callback) }
                .onFailure { logger?.warn("Failed to stop Android BLE advertising", it) }
        }
    }

    private fun closeCurrentGattServer() {
        val closed = synchronized(lock) {
            val server = gattServer
            val serviceCompletion = serviceGate.close()?.payload?.completion
            lifecycleState.close()
            gattServer = null
            holds.close()
            targetsBySession.clear()
            devicesBySession.clear()
            characteristicsById.clear()
            ClosedGattServer(server, serviceCompletion)
        }

        closed.serviceCompletion?.completeExceptionally(
            CancellationException("Android GATT server was closed"),
        )
        closed.server?.let { server ->
            runCatching { server.close() }
                .onFailure { logger?.warn("Failed to close Android GATT server", it) }
        }
    }

    private fun createGattServerCallback(
        listener: AndroidBluetoothStackListener,
        generation: Long,
    ): BluetoothGattServerCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            dispatchAndroidGattCallback(listener) {
                completePendingService(generation, status, service)
            }
        }

        override fun onConnectionStateChange(
            device: BluetoothDevice,
            status: Int,
            newState: Int,
        ) {
            dispatchAndroidGattCallback(listener) {
                val sessionId = device.toSessionId()
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        var attMtu: Int? = null
                        val target = synchronized(lock) {
                            if (lifecycleState.isActive(generation)) {
                                val server = gattServer ?: return@synchronized null
                                val owned = targetsBySession.admit(sessionId) { FrameworkSessionTarget(sessionId, server, device) }
                                if (owned == null) {
                                    server.cancelConnection(device)
                                    throw IllegalStateException("Android native connection owner retired or capacity exceeded")
                                }
                                devicesBySession[sessionId] = device
                                attMtu = linkMtus.recall(device.address)
                                owned
                            } else null
                        }
                        if (target != null) listener.onEvent(AndroidGattEvent.Connected(sessionId, target, attMtu))
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        val target = synchronized(lock) {
                            if (lifecycleState.isActive(generation)) {
                                devicesBySession.remove(sessionId)
                                targetsBySession.remove(sessionId)?.also(holds::ended)
                            } else null
                        }
                        if (target != null) listener.onEvent(AndroidGattEvent.Disconnected(sessionId, status, target))
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            dispatchAndroidGattCallback(listener) {
                val target = synchronized(lock) {
                    val current = if (lifecycleState.isActive(generation)) targetsBySession[device.toSessionId()]?.takeIf { it.device === device || it.device == device } else null
                    if (current != null) linkMtus.remember(device.address, mtu)
                    current
                } ?: return@dispatchAndroidGattCallback
                val sessionId = target.sessionId
                listener.onEvent(AndroidGattEvent.MtuChanged(sessionId, mtu, target))
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            dispatchAndroidGattCallback(listener) {
                val target = synchronized(lock) {
                    if (lifecycleState.isActive(generation)) targetsBySession[device.toSessionId()]?.takeIf { it.device === device || it.device == device } else null
                } ?: return@dispatchAndroidGattCallback
                val sessionId = target.sessionId
                val identity = characteristic.identityOrNull()
                    ?: return@dispatchAndroidGattCallback
                listener.onEvent(
                    AndroidGattEvent.CharacteristicRead(
                        sessionId = sessionId,
                        requestId = requestId,
                        serviceId = identity.serviceId,
                        characteristicId = identity.characteristicId,
                        offset = offset,
                        target = target,
                    ),
                )
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            dispatchAndroidGattCallback(listener) {
                val target = synchronized(lock) {
                    if (lifecycleState.isActive(generation)) targetsBySession[device.toSessionId()]?.takeIf { it.device === device || it.device == device } else null
                } ?: return@dispatchAndroidGattCallback
                val sessionId = target.sessionId
                val identity = characteristic.identityOrNull()
                    ?: return@dispatchAndroidGattCallback
                payloadAdmission.dispatch((value?.size ?: 0).toLong(), onRejected = {
                    if (responseNeeded || preparedWrite) target.sendResponse(AndroidGattResponse(sessionId, requestId, GattResponseStatus.UnlikelyError, offset, null))
                    listener.onResourceOverflow(dev.bluefalcon.peripheral.internal.PeripheralResourceOverflowException())
                }) {
                listener.onEvent(
                    AndroidGattEvent.CharacteristicWrite(
                        sessionId = sessionId,
                        requestId = requestId,
                        serviceId = identity.serviceId,
                        characteristicId = identity.characteristicId,
                        offset = offset,
                        preparedWrite = preparedWrite,
                        responseNeeded = responseNeeded,
                        value = value ?: ByteArray(0),
                        target = target,
                    ),
                )
                }
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor,
        ) {
            dispatchAndroidGattCallback(listener) {
                val target = synchronized(lock) {
                    if (lifecycleState.isActive(generation)) targetsBySession[device.toSessionId()]?.takeIf { it.device === device || it.device == device } else null
                } ?: return@dispatchAndroidGattCallback
                val sessionId = target.sessionId
                val identity = descriptor.identityOrNull()
                    ?: return@dispatchAndroidGattCallback
                listener.onEvent(
                    AndroidGattEvent.DescriptorRead(
                        sessionId = sessionId,
                        requestId = requestId,
                        serviceId = identity.serviceId,
                        characteristicId = identity.characteristicId,
                        descriptorId = identity.descriptorId,
                        offset = offset,
                        target = target,
                    ),
                )
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            dispatchAndroidGattCallback(listener) {
                val target = synchronized(lock) {
                    if (lifecycleState.isActive(generation)) targetsBySession[device.toSessionId()]?.takeIf { it.device === device || it.device == device } else null
                } ?: return@dispatchAndroidGattCallback
                val sessionId = target.sessionId
                val identity = descriptor.identityOrNull()
                    ?: return@dispatchAndroidGattCallback
                payloadAdmission.dispatch((value?.size ?: 0).toLong(), onRejected = {
                    if (responseNeeded || preparedWrite) target.sendResponse(AndroidGattResponse(sessionId, requestId, GattResponseStatus.UnlikelyError, offset, null))
                    listener.onResourceOverflow(dev.bluefalcon.peripheral.internal.PeripheralResourceOverflowException())
                }) {
                listener.onEvent(
                    AndroidGattEvent.DescriptorWrite(
                        sessionId = sessionId,
                        requestId = requestId,
                        serviceId = identity.serviceId,
                        characteristicId = identity.characteristicId,
                        descriptorId = identity.descriptorId,
                        offset = offset,
                        preparedWrite = preparedWrite,
                        responseNeeded = responseNeeded,
                        value = value ?: ByteArray(0),
                        target = target,
                    ),
                )
                }
            }
        }

        override fun onExecuteWrite(
            device: BluetoothDevice,
            requestId: Int,
            execute: Boolean,
        ) {
            dispatchAndroidGattCallback(listener) {
                val target = synchronized(lock) {
                    if (lifecycleState.isActive(generation)) targetsBySession[device.toSessionId()]?.takeIf { it.device === device || it.device == device } else null
                } ?: return@dispatchAndroidGattCallback
                val sessionId = target.sessionId
                listener.onEvent(AndroidGattEvent.ExecuteWrite(sessionId, requestId, execute, target))
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            dispatchAndroidGattCallback(listener) {
                if (synchronized(lock) { lifecycleState.isActive(generation) }) {
                    listener.onEvent(AndroidGattEvent.NotificationSent(device.toSessionId(), status))
                }
            }
        }
    }

    private fun createAdvertiseCallback(
        completion: CompletableDeferred<Unit>,
    ): AdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            val pending = synchronized(lock) {
                if (currentAdvertiseCallback === this && pendingAdvertising === completion) {
                    pendingAdvertising = null
                    completion
                } else {
                    null
                }
            }
            pending?.complete(Unit)
        }

        override fun onStartFailure(errorCode: Int) {
            val pending = synchronized(lock) {
                if (currentAdvertiseCallback === this && pendingAdvertising === completion) {
                    currentAdvertiser = null
                    currentAdvertiseCallback = null
                    pendingAdvertising = null
                    completion
                } else {
                    null
                }
            }
            pending?.completeExceptionally(
                IllegalStateException("Android BLE advertising failed with code $errorCode"),
            )
        }
    }

    private fun completePendingService(
        generation: Long,
        status: Int,
        service: BluetoothGattService,
    ) {
        val operation = synchronized(lock) {
            val completed = serviceGate.complete(generation, service) ?: return@synchronized null
            if (status == BluetoothGatt.GATT_SUCCESS && lifecycleState.isActive(generation)) {
                characteristicsById.putAll(completed.payload.built.characteristics)
            }
            completed
        } ?: return
        val pending = operation.payload

        if (status == BluetoothGatt.GATT_SUCCESS && isActiveGeneration(generation)) {
            pending.completion.complete(Unit)
        } else {
            pending.completion.completeExceptionally(
                IllegalStateException(
                    "Android failed to add GATT service ${service.uuid} with status $status",
                ),
            )
        }
    }

    private fun clearAdvertisementIfCurrent(callback: AdvertiseCallback): Boolean =
        synchronized(lock) {
            if (currentAdvertiseCallback === callback) {
                currentAdvertiser = null
                currentAdvertiseCallback = null
                pendingAdvertising = null
                true
            } else {
                false
            }
        }

    private fun connectedSessionId(
        generation: Long,
        device: BluetoothDevice,
    ): PeripheralSessionId? {
        val sessionId = device.toSessionId()
        return synchronized(lock) {
            if (lifecycleState.isActive(generation) &&
                devicesBySession.containsKey(sessionId)
            ) {
                sessionId
            } else {
                null
            }
        }
    }

    private fun isActiveGeneration(generation: Long): Boolean =
        synchronized(lock) { lifecycleState.isActive(generation) }

    private fun buildService(config: GattServiceConfig): BuiltService {
        val service = BluetoothGattService(
            Uuid.parse(config.uuid).toJavaUuid(),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val characteristics = mutableMapOf<GattCharacteristicId, BluetoothGattCharacteristic>()

        config.characteristics.forEach { characteristicConfig ->
            val characteristicId = GattCharacteristicId(Uuid.parse(characteristicConfig.uuid))
            val characteristic = BluetoothGattCharacteristic(
                characteristicId.uuid.toJavaUuid(),
                characteristicConfig.properties.toAndroidProperties(),
                characteristicConfig.toAndroidPermissions(),
            )
            characteristicConfig.initialValue?.let { initialValue ->
                @Suppress("DEPRECATION")
                characteristic.value = initialValue.copyOf()
            }
            characteristicConfig.descriptors.forEach { descriptorConfig ->
                characteristic.addDescriptor(descriptorConfig.toBluetoothGattDescriptor())
            }
            characteristicConfig.addCccdIfRequired(characteristic)
            check(service.addCharacteristic(characteristic)) {
                "Android rejected GATT characteristic ${characteristicConfig.uuid}"
            }
            characteristics[characteristicId] = characteristic
        }

        return BuiltService(service, characteristics)
    }

    private fun GattDescriptorConfig.toBluetoothGattDescriptor(): BluetoothGattDescriptor =
        BluetoothGattDescriptor(
            Uuid.parse(uuid).toJavaUuid(),
            toAndroidPermissions(),
        ).also { descriptor ->
            initialValue?.let { initialValue ->
                @Suppress("DEPRECATION")
                descriptor.value = initialValue.copyOf()
            }
        }

    private fun GattCharacteristicConfig.addCccdIfRequired(
        characteristic: BluetoothGattCharacteristic,
    ) {
        if (CharacteristicProperty.NOTIFY !in properties &&
            CharacteristicProperty.INDICATE !in properties
        ) {
            return
        }
        val cccdUuid = Uuid.parse(CCCD_UUID).toJavaUuid()
        if (characteristic.getDescriptor(cccdUuid) != null) return

        val cccd = BluetoothGattDescriptor(
            cccdUuid,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        @Suppress("DEPRECATION")
        cccd.value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE.copyOf()
        characteristic.addDescriptor(cccd)
    }

    private fun AdvertiseConfig.toAdvertiseSettings(): AdvertiseSettings {
        val spec = toAndroidAdvertiseSettings()
        return AdvertiseSettings.Builder()
            .setAdvertiseMode(spec.advertiseMode)
            .setConnectable(spec.connectable)
            .setTxPowerLevel(spec.txPowerLevel)
            .build()
    }

    private fun AdvertiseConfig.toAdvertiseData(): AdvertiseData =
        toAndroidAdvertisementPacket().toAdvertiseData()

    private fun AdvertiseConfig.toScanResponseData(): AdvertiseData =
        toAndroidScanResponsePacket().toAdvertiseData()

    private fun AndroidAdvertisementPacket.toAdvertiseData(): AdvertiseData =
        AdvertiseData.Builder().apply {
            setIncludeDeviceName(includeDeviceName)
            setIncludeTxPowerLevel(includeTxPowerLevel)
            serviceUuids.forEach { uuid ->
                addServiceUuid(ParcelUuid(uuid.toJavaUuid()))
            }
            manufacturerData.forEach { (id, data) ->
                addManufacturerData(id, data.copyOf())
            }
            serviceData.forEach { (uuid, data) ->
                addServiceData(ParcelUuid(uuid.toJavaUuid()), data.copyOf())
            }
        }.build()

    private fun BluetoothDevice.toSessionId(): PeripheralSessionId =
        PeripheralSessionId(address)

    private fun BluetoothGattCharacteristic.identityOrNull(): CharacteristicIdentity? {
        val serviceUuid = service?.uuid ?: return null
        return CharacteristicIdentity(
            serviceId = GattServiceId(serviceUuid.toKotlinUuid()),
            characteristicId = GattCharacteristicId(uuid.toKotlinUuid()),
        )
    }

    private fun BluetoothGattDescriptor.identityOrNull(): DescriptorIdentity? {
        val characteristic = characteristic ?: return null
        val characteristicIdentity = characteristic.identityOrNull() ?: return null
        return DescriptorIdentity(
            serviceId = characteristicIdentity.serviceId,
            characteristicId = characteristicIdentity.characteristicId,
            descriptorId = GattDescriptorId(uuid.toKotlinUuid()),
        )
    }

    private data class PendingService(
        val built: BuiltService,
        val completion: CompletableDeferred<Unit>,
    )

    private data class BuiltService(
        val service: BluetoothGattService,
        val characteristics: Map<GattCharacteristicId, BluetoothGattCharacteristic>,
    )

    private data class NotificationTarget(
        val server: BluetoothGattServer,
        val device: BluetoothDevice,
        val characteristic: BluetoothGattCharacteristic,
    )

    private data class StoppedAdvertisement(
        val advertiser: BluetoothLeAdvertiser?,
        val callback: AdvertiseCallback?,
        val completion: CompletableDeferred<Unit>?,
    )

    private data class ClosedGattServer(
        val server: BluetoothGattServer?,
        val serviceCompletion: CompletableDeferred<Unit>?,
    )

    private data class CharacteristicIdentity(
        val serviceId: GattServiceId,
        val characteristicId: GattCharacteristicId,
    )

    private data class DescriptorIdentity(
        val serviceId: GattServiceId,
        val characteristicId: GattCharacteristicId,
        val descriptorId: GattDescriptorId,
    )

    private companion object {
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    }
}

private fun Context.hasPermission(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

internal fun validateAndroidPeripheralAccess(
    sdkInt: Int,
    connectGranted: Boolean,
    advertiseGranted: Boolean,
    adapterEnabled: () -> Boolean,
) {
    if (sdkInt >= Build.VERSION_CODES.S && (!connectGranted || !advertiseGranted)) {
        throw BluetoothPermissionException()
    }
    if (!adapterEnabled()) throw BluetoothNotEnabledException()
}

internal inline fun dispatchAndroidGattCallback(
    listener: AndroidBluetoothStackListener,
    callback: () -> Unit,
) {
    try {
        callback()
    } catch (cause: Throwable) {
        val reported = if (cause is SecurityException) {
            BluetoothPermissionException().also { it.initCause(cause) }
        } else {
            cause
        }
        runCatching { listener.onPlatformFailure(reported) }
    }
}

internal class AndroidGattLifecycleState {
    private var nextGeneration = 0L
    private var opening: AndroidGattOpenAttempt? = null

    var activeGeneration: Long? = null
        private set

    fun beginOpen(): AndroidGattOpenAttempt {
        check(opening == null && activeGeneration == null) {
            "Android GATT server is already opening or active"
        }
        return AndroidGattOpenAttempt(++nextGeneration).also { opening = it }
    }

    fun publishOpen(attempt: AndroidGattOpenAttempt): Boolean {
        if (opening !== attempt) return false
        opening = null
        activeGeneration = attempt.generation
        return true
    }

    fun failOpen(attempt: AndroidGattOpenAttempt) {
        if (opening === attempt) {
            opening = null
        }
    }

    fun close() {
        opening = null
        activeGeneration = null
    }

    fun isActive(generation: Long): Boolean = activeGeneration == generation
}

internal class AndroidGattOpenAttempt internal constructor(
    val generation: Long,
)

internal class AndroidGattServiceGate<I : Any, P> {
    private var pending: Operation<I, P>? = null

    fun begin(generation: Long, identity: I, payload: P): Operation<I, P> {
        check(pending == null) { "Another Android GATT service is still being added" }
        return Operation(generation, identity, payload).also { pending = it }
    }

    fun complete(generation: Long, identity: I): Operation<I, P>? {
        val current = pending
        if (current == null || current.generation != generation || current.identity !== identity) {
            return null
        }
        pending = null
        return current
    }

    fun clear(operation: Operation<I, P>): Boolean {
        if (pending !== operation) return false
        pending = null
        return true
    }

    fun close(): Operation<I, P>? = pending.also { pending = null }

    internal class Operation<I : Any, P> internal constructor(
        val generation: Long,
        val identity: I,
        val payload: P,
    )
}

internal fun requireUniqueCharacteristicIds(
    existing: Set<Uuid>,
    additions: List<Uuid>,
) {
    val seen = existing.toMutableSet()
    additions.forEach { id ->
        require(seen.add(id)) { "Duplicate GATT characteristic UUID: $id" }
    }
}

internal fun GattResponseStatus.toAndroidGattStatus(): Int = when (this) {
    GattResponseStatus.Success -> BluetoothGatt.GATT_SUCCESS
    GattResponseStatus.InvalidHandle -> 0x01
    GattResponseStatus.ReadNotPermitted -> BluetoothGatt.GATT_READ_NOT_PERMITTED
    GattResponseStatus.WriteNotPermitted -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
    GattResponseStatus.InvalidOffset -> BluetoothGatt.GATT_INVALID_OFFSET
    GattResponseStatus.InvalidAttributeValueLength -> 0x0d
    GattResponseStatus.InsufficientAuthentication -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
    GattResponseStatus.InsufficientAuthorization -> 0x08
    GattResponseStatus.InsufficientEncryption -> 0x0f
    GattResponseStatus.RequestNotSupported -> 0x06
    GattResponseStatus.PrepareQueueFull -> 0x09
    GattResponseStatus.UnlikelyError -> BluetoothGatt.GATT_FAILURE
}

internal fun Set<CharacteristicProperty>.toAndroidProperties(): Int =
    fold(0) { properties, property ->
        properties or when (property) {
            CharacteristicProperty.READ -> BluetoothGattCharacteristic.PROPERTY_READ
            CharacteristicProperty.WRITE -> BluetoothGattCharacteristic.PROPERTY_WRITE
            CharacteristicProperty.WRITE_NO_RESPONSE ->
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
            CharacteristicProperty.NOTIFY -> BluetoothGattCharacteristic.PROPERTY_NOTIFY
            CharacteristicProperty.INDICATE -> BluetoothGattCharacteristic.PROPERTY_INDICATE
            CharacteristicProperty.SIGNED_WRITE -> BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE
            CharacteristicProperty.EXTENDED_PROPERTIES ->
                BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS
        }
    }

internal fun Set<CharacteristicProperty>.toAndroidPermissions(): Int =
    fold(0) { permissions, property ->
        permissions or when (property) {
            CharacteristicProperty.READ -> BluetoothGattCharacteristic.PERMISSION_READ
            CharacteristicProperty.WRITE,
            CharacteristicProperty.WRITE_NO_RESPONSE,
            CharacteristicProperty.SIGNED_WRITE,
            -> BluetoothGattCharacteristic.PERMISSION_WRITE
            CharacteristicProperty.NOTIFY,
            CharacteristicProperty.INDICATE,
            CharacteristicProperty.EXTENDED_PROPERTIES,
            -> 0
        }
    }

internal fun GattCharacteristicConfig.toAndroidPermissions(): Int =
    permissions.takeIf { it != 0 } ?: properties.toAndroidPermissions()

internal fun GattDescriptorConfig.toAndroidPermissions(): Int =
    permissions.takeIf { it != 0 }
        ?: (BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE)

internal fun Uuid.toJavaUuid(): JavaUuid = JavaUuid.fromString(toString())

@OptIn(ExperimentalUuidApi::class)
internal fun JavaUuid.toKotlinUuid(): Uuid = Uuid.parse(toString())

internal fun NotificationMode.toAndroidConfirm(): Boolean =
    this == NotificationMode.Indication

/** Framework-independent `AdvertiseSettings` values, so the mapping is unit-testable. */
internal data class AndroidAdvertiseSettings(
    val advertiseMode: Int,
    val txPowerLevel: Int,
    val connectable: Boolean,
)

/** Defaults map to the previous hardcoded `ADVERTISE_MODE_BALANCED` / `ADVERTISE_TX_POWER_MEDIUM`. */
internal fun AdvertiseConfig.toAndroidAdvertiseSettings(): AndroidAdvertiseSettings = AndroidAdvertiseSettings(
    advertiseMode = when (advertiseMode) {
        AdvertiseMode.LowPower -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
        AdvertiseMode.Balanced -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
        AdvertiseMode.LowLatency -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
    },
    txPowerLevel = when (txPowerLevel) {
        AdvertiseTxPower.UltraLow -> AdvertiseSettings.ADVERTISE_TX_POWER_ULTRA_LOW
        AdvertiseTxPower.Low -> AdvertiseSettings.ADVERTISE_TX_POWER_LOW
        AdvertiseTxPower.Medium -> AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
        AdvertiseTxPower.High -> AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
    },
    connectable = services.isNotEmpty(),
)

/** Framework-independent description of one legacy Android advertising packet. */
@OptIn(ExperimentalUuidApi::class)
internal class AndroidAdvertisementPacket(
    val includeDeviceName: Boolean,
    val includeTxPowerLevel: Boolean,
    val serviceUuids: List<Uuid>,
    val manufacturerData: Map<Int, ByteArray>,
    val serviceData: Map<Uuid, ByteArray>,
)

/**
 * Primary advertising packet. It never carries the device name, so the name cannot compete with
 * service UUIDs, manufacturer data and service data for the 31-byte legacy budget.
 */
@OptIn(ExperimentalUuidApi::class)
internal fun AdvertiseConfig.toAndroidAdvertisementPacket(): AndroidAdvertisementPacket =
    AndroidAdvertisementPacket(
        includeDeviceName = false,
        includeTxPowerLevel = includeTxPower,
        serviceUuids = serviceUuids.map(Uuid::parse),
        manufacturerData = manufacturerData,
        serviceData = serviceData.mapKeys { (uuid, _) -> Uuid.parse(uuid) },
    )

/**
 * Scan response packet. Android can only advertise the system adapter name, not [AdvertiseConfig.localName],
 * so the name is included only when the caller opts in with [AdvertiseConfig.includeSystemDeviceName].
 */
internal fun AdvertiseConfig.toAndroidScanResponsePacket(): AndroidAdvertisementPacket =
    AndroidAdvertisementPacket(
        includeDeviceName = includeSystemDeviceName,
        includeTxPowerLevel = false,
        serviceUuids = emptyList(),
        manufacturerData = emptyMap(),
        serviceData = emptyMap(),
    )
