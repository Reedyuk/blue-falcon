package dev.bluefalcon.engine.apple

import kotlinx.coroutines.flow.*
import dev.bluefalcon.core.Uuid
import dev.bluefalcon.core.toUuid
import kotlinx.cinterop.convert
import platform.CoreBluetooth.CBAdvertisementDataLocalNameKey
import platform.CoreBluetooth.CBAdvertisementDataServiceDataKey
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSData

/** Bounds the library's retained discovery payload independently of native advertising format. */
data class AppleDiscoveryStorageStatus(val retainedPeers: Int, val retainedPayloadBytes: Long, val rejectedDiscoveries: Long)

internal class AppleDiscoveryStore<T : Any>(
    private val maximumPeers: Int = 256,
    private val maximumValueBytes: Int = 4096,
    private val keyOf: (T) -> String,
    private val payloadSize: (T) -> Long,
    private val isPinned: (T) -> Boolean,
) {
    init { require(maximumPeers > 0); require(maximumValueBytes >= 0) }
    private val values = MutableStateFlow<Set<T>>(emptySet())
    private val rejected = MutableStateFlow(0L)
    val peripherals: StateFlow<Set<T>> = values.asStateFlow()
    val status: AppleDiscoveryStorageStatus get() = values.value.let { current ->
        AppleDiscoveryStorageStatus(current.size, current.sumOf(payloadSize), rejected.value)
    }
    fun valueFor(uuid: String): T? = values.value.firstOrNull { keyOf(it) == uuid }
    fun put(value: T, payloadBytes: Long, evictInactive: Boolean = false): Boolean {
        require(payloadBytes >= 0)
        if (payloadBytes > maximumValueBytes) { reject(); return false }
        val uuid = keyOf(value)
        while (true) {
            val current = values.value
            var retained = current.filterNot { keyOf(it) == uuid }.toSet()
            if (retained.size >= maximumPeers) {
                val victim = if (evictInactive) retained.firstOrNull { !isPinned(it) } else null
                if (victim == null) { reject(); return false }
                retained = retained - victim
            }
            val next = retained + value
            if (values.compareAndSet(current, next)) return true
        }
    }
    fun reject() { rejected.update { if (it == Long.MAX_VALUE) it else it + 1 } }
    fun clear() { values.value = emptySet() }
}

/** Reads `CBAdvertisementDataLocalNameKey`; `null` when absent or empty. */
internal fun decodeAppleLocalName(advertisementData: Map<Any?, *>): String? =
    (advertisementData[CBAdvertisementDataLocalNameKey] as? String)?.takeIf { it.isNotEmpty() }

/** Length admission occurs before any native NSData copy or payload allocation. */
internal fun decodeAppleManufacturerData(length: ULong, copy: () -> ByteArray): Map<Int, ByteArray>? {
    if (length > 4098uL) return null
    if (length < 2uL) return emptyMap()
    val bytes = copy()
    if (bytes.size < 2) return emptyMap()
    val companyId = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
    return mapOf(companyId to bytes.copyOfRange(2, bytes.size))
}

/**
 * Reads `CBAdvertisementDataServiceDataKey`. Returns `null` when the payload exceeds the same
 * bound used for manufacturer data, so the discovery is rejected before it is retained.
 */
internal fun decodeAppleServiceData(advertisementData: Map<Any?, *>): Map<Uuid, ByteArray>? {
    val raw = advertisementData[CBAdvertisementDataServiceDataKey] as? Map<*, *> ?: return emptyMap()
    var total = 0uL
    for (value in raw.values) {
        total += (value as? NSData)?.length?.convert<ULong>() ?: 0uL
        if (total > MAX_APPLE_SERVICE_DATA_BYTES) return null
    }
    return raw.entries.mapNotNull { (key, value) ->
        val uuid = (key as? CBUUID)?.toUuid() ?: return@mapNotNull null
        val data = value as? NSData ?: return@mapNotNull null
        uuid to data.toByteArray()
    }.toMap()
}

private const val MAX_APPLE_SERVICE_DATA_BYTES = 4098uL
