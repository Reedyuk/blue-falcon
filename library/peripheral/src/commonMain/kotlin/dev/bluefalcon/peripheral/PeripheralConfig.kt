package dev.bluefalcon.peripheral

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * @property disconnectConfirmationTimeout How long [PeripheralSession.disconnect] waits for the
 *   platform to report that the connection closed, on platforms that report it (Android). If the
 *   report does not come in time, `disconnect` returns [DisconnectResult.Failed] with a
 *   [PeripheralDisconnectTimeoutException] and the session stays [SessionState.Active]: the
 *   connection is still up, for example because another app's GATT server holds the same link.
 *   Default 5 seconds.
 */
data class PeripheralConfig(
    val advertiseConfig: AdvertiseConfig,
    val responseDeadline: Duration = 30.seconds,
    val inactiveSessionTimeout: Duration = 5.minutes,
    // On Apple platforms, setting this requires the app's Info.plist to declare
    // "bluetooth-peripheral" in UIBackgroundModes, otherwise CBPeripheralManager
    // state restoration crashes with NSInternalInconsistencyException at launch.
    val restorationIdentifier: String? = null,
    val disconnectConfirmationTimeout: Duration = 5.seconds,
) {
    /**
     * Keeps the 3.8 constructor for callers compiled against it. The default values keep its
     * synthetic default-arguments constructor, which call sites that omit arguments link to.
     */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        advertiseConfig: AdvertiseConfig,
        responseDeadline: Duration = 30.seconds,
        inactiveSessionTimeout: Duration = 5.minutes,
        restorationIdentifier: String? = null,
    ) : this(
        advertiseConfig = advertiseConfig,
        responseDeadline = responseDeadline,
        inactiveSessionTimeout = inactiveSessionTimeout,
        restorationIdentifier = restorationIdentifier,
        disconnectConfirmationTimeout = 5.seconds,
    )

    /** Keeps the 3.8 `copy` for callers compiled against it. */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    fun copy(
        advertiseConfig: AdvertiseConfig = this.advertiseConfig,
        responseDeadline: Duration = this.responseDeadline,
        inactiveSessionTimeout: Duration = this.inactiveSessionTimeout,
        restorationIdentifier: String? = this.restorationIdentifier,
    ): PeripheralConfig = copy(
        advertiseConfig = advertiseConfig,
        responseDeadline = responseDeadline,
        inactiveSessionTimeout = inactiveSessionTimeout,
        restorationIdentifier = restorationIdentifier,
        disconnectConfirmationTimeout = disconnectConfirmationTimeout,
    )

    init {
        require(responseDeadline > Duration.ZERO && responseDeadline.isFinite()) {
            "Response deadline must be positive and finite"
        }
        require(inactiveSessionTimeout > Duration.ZERO && inactiveSessionTimeout.isFinite()) {
            "Inactive session timeout must be positive and finite"
        }
        require(restorationIdentifier == null || restorationIdentifier.isNotBlank()) {
            "Restoration identifier must not be blank"
        }
        require(disconnectConfirmationTimeout > Duration.ZERO && disconnectConfirmationTimeout.isFinite()) {
            "Disconnect confirmation timeout must be positive and finite"
        }
    }
}

internal fun PeripheralConfig.copyForBackend(): PeripheralConfig = copy(
    advertiseConfig = advertiseConfig.copy(
        serviceUuids = advertiseConfig.serviceUuids.toList(),
        manufacturerData = advertiseConfig.manufacturerData.mapValues { (_, value) ->
            value.copyOf()
        },
        serviceData = advertiseConfig.serviceData.mapValues { (_, value) ->
            value.copyOf()
        },
        services = advertiseConfig.services.map { service ->
            service.copy(
                characteristics = service.characteristics.map { characteristic ->
                    characteristic.copy(
                        properties = characteristic.properties.toSet(),
                        initialValue = characteristic.initialValue?.copyOf(),
                        descriptors = characteristic.descriptors.map { descriptor ->
                            descriptor.copy(initialValue = descriptor.initialValue?.copyOf())
                        },
                    )
                },
            )
        },
    ),
)
