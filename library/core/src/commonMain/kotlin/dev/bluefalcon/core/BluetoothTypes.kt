package dev.bluefalcon.core

import kotlinx.coroutines.flow.SharedFlow

/**
 * Represents a Bluetooth Low Energy peripheral device
 */
interface BluetoothPeripheral {
    /**
     * Device name, may be null if not advertised
     */
    val name: String?
    
    /**
     * Platform-specific unique identifier
     * - Android: MAC address (e.g., "00:11:22:33:44:55")
     * - iOS/Native: UUID string
     */
    val uuid: String
    
    /**
     * Received Signal Strength Indicator in dBm
     */
    val rssi: Float?
    
    /**
     * Maximum Transmission Unit size in bytes
     */
    val mtuSize: Int?
    
    /**
     * Discovered services on this peripheral
     */
    val services: List<BluetoothService>
    
    /**
     * All discovered characteristics across all services
     */
    val characteristics: List<BluetoothCharacteristic>

    /**
     * Manufacturer-specific advertisement data, keyed by company ID (little-endian 16-bit value).
     * Populated from scan results; empty when not advertised or not yet scanned.
     *
     * - Android: sourced from `ScanRecord.manufacturerSpecificData` (API 33+) or parsed from raw bytes
     * - iOS/macOS: sourced from `kCBAdvDataManufacturerData` (NSData → company ID + payload)
     */
    val manufacturerData: Map<Int, ByteArray>
        get() = emptyMap()

    /**
     * Service data advertised by this peripheral, keyed by service UUID. Populated from scan
     * results; empty when not advertised or not yet scanned. A scan result that carries no
     * service data keeps the last value seen, as scan responses can omit it.
     *
     * - Android: sourced from `ScanRecord.serviceData`
     * - iOS/macOS: sourced from `CBAdvertisementDataServiceDataKey`
     */
    val serviceData: Map<Uuid, ByteArray>
        get() = emptyMap()

    /**
     * Service UUIDs advertised by this peripheral, gathered from every advertisement AD
     * structure that carries a service UUID: the complete/incomplete service UUID list *and*
     * the service data structure. Populated from scan results; empty when not advertised or
     * not yet scanned.
     *
     * Many real-world devices (e.g. Xiaomi/Mi Home accessories) only advertise their service
     * UUID inside the service-data AD structure rather than the service UUID list, so this is
     * a superset of what a platform's native scan-filter UUID matching considers.
     */
    val advertisedServiceUUIDs: List<Uuid>
        get() = emptyList()

    /**
     * Whether the peripheral's advertisement indicated it is connectable, or `null` when the
     * platform/advertisement does not expose this information.
     */
    val isConnectable: Boolean?
        get() = null

    /**
     * The local name in the peripheral's advertisement (AD type 0x09 Complete Local Name, or
     * 0x08 Shortened Local Name when no complete name is present). Populated from scan results;
     * `null` when no scan result carried a local name.
     *
     * This value differs from [name]. [name] is the platform's GAP device name, which the OS can
     * cache. For example, Android returns the cached name of a bonded device after the peripheral
     * changes its advertised name. A later scan result without a local name keeps the last known value.
     *
     * - Android: parsed from the raw `ScanRecord` bytes, falling back to `ScanRecord.deviceName`
     * - iOS/macOS: sourced from `CBAdvertisementDataLocalNameKey`
     * - Windows: sourced from `BluetoothLEAdvertisement.LocalName`, which can be the complete or
     *   the shortened name. On Windows, [name] is the local name of the first scan result, so the
     *   two values differ only after the peripheral changes its advertised name.
     */
    val advertisedLocalName: String?
        get() = null
}

/**
 * Represents a GATT service on a BLE peripheral
 */
interface BluetoothService {
    /**
     * Service UUID
     */
    val uuid: Uuid
    
    /**
     * Human-readable service name (if known)
     */
    val name: String?
    
    /**
     * Characteristics belonging to this service
     */
    val characteristics: List<BluetoothCharacteristic>
}

/**
 * Represents a GATT characteristic within a service
 */
interface BluetoothCharacteristic {
    /**
     * Characteristic UUID
     */
    val uuid: Uuid
    
    /**
     * Human-readable characteristic name (if known)
     */
    val name: String?
    
    /**
     * Current value of the characteristic
     */
    val value: ByteArray?

    /**
     * Stream of subscribed notification/indication payloads.
     */
    val notifications: SharedFlow<ByteArray>
    
    /**
     * Descriptors for this characteristic
     */
    val descriptors: List<BluetoothCharacteristicDescriptor>
    
    /**
     * Whether notifications are currently enabled
     */
    val isNotifying: Boolean
    
    /**
     * The service this characteristic belongs to
     */
    val service: BluetoothService?
}

/**
 * Represents a GATT characteristic descriptor
 */
interface BluetoothCharacteristicDescriptor {
    /**
     * Descriptor UUID
     */
    val uuid: Uuid
    
    /**
     * Descriptor value
     */
    val value: ByteArray?
    
    /**
     * The characteristic this descriptor belongs to
     */
    val characteristic: BluetoothCharacteristic?
}
