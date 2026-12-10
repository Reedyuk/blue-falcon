package dev.bluefalcon.core

import kotlin.time.Duration

/**
 * Optional scan settings for [BlueFalcon.scan]. The defaults are the settings Blue Falcon used
 * before this type existed, so `ScanConfig()` does not change behavior.
 *
 * Use it for duty cycling, for example [ScanMode.LowLatency] in the foreground and
 * [ScanMode.LowPower] in the background.
 *
 * Platform support:
 *
 * | Field | Android | iOS / macOS | Other engines |
 * |---|---|---|---|
 * | [mode] | `ScanSettings.setScanMode` | Ignored: Core Bluetooth controls the duty cycle | Ignored |
 * | [reportDelay] | `ScanSettings.setReportDelay` (batch scan) | Ignored | Ignored |
 * | [allowDuplicates] | Ignored: Android always reports every advertisement | `CBCentralManagerScanOptionAllowDuplicatesKey` | Ignored |
 * | [platformServiceFilter] | `ScanFilter.Builder().setServiceUuid` | Ignored: Core Bluetooth always filters by service | Ignored |
 *
 * @property mode Scan duty cycle. Default [ScanMode.LowLatency].
 * @property reportDelay Android only. When positive, results are delivered in batches after this
 *   delay. The device must support offloaded batching
 *   (`BluetoothAdapter.isOffloadedScanBatchingSupported`); otherwise Android rejects the scan.
 *   Default [Duration.ZERO] (immediate delivery).
 * @property allowDuplicates Apple only. Whether every advertisement of a device is reported, which
 *   keeps RSSI and advertisement data fresh at the cost of power. Default `true`. iOS ignores this
 *   in the background.
 * @property platformServiceFilter Android only. When `true` and the scan has service filters, the
 *   scan passes one platform `ScanFilter` per [ServiceFilter] (`setServiceUuid`), so the
 *   Bluetooth controller filters advertisements. Android keeps a filtered scan running while the
 *   screen is off and does not downgrade it to opportunistic after 30 minutes, which it does to an
 *   unfiltered scan. A platform service UUID filter only matches the service UUID list of an
 *   advertisement, so devices that put their UUID only in service data are no longer found
 *   (see issue #222). Software filtering still applies. Default `false`: one empty platform filter
 *   and software filtering only, as before.
 */
data class ScanConfig(
    val mode: ScanMode = ScanMode.LowLatency,
    val reportDelay: Duration = Duration.ZERO,
    val allowDuplicates: Boolean = true,
    val platformServiceFilter: Boolean = false,
) {
    /**
     * Keeps the 3.8 constructor for callers compiled against it. The default values keep its
     * synthetic default-arguments constructor, which call sites that omit arguments link to.
     */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        mode: ScanMode = ScanMode.LowLatency,
        reportDelay: Duration = Duration.ZERO,
        allowDuplicates: Boolean = true,
    ) : this(
        mode = mode,
        reportDelay = reportDelay,
        allowDuplicates = allowDuplicates,
        platformServiceFilter = false,
    )

    /** Keeps the 3.8 `copy` for callers compiled against it. */
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    fun copy(
        mode: ScanMode = this.mode,
        reportDelay: Duration = this.reportDelay,
        allowDuplicates: Boolean = this.allowDuplicates,
    ): ScanConfig = copy(
        mode = mode,
        reportDelay = reportDelay,
        allowDuplicates = allowDuplicates,
        platformServiceFilter = platformServiceFilter,
    )

    init {
        require(reportDelay >= Duration.ZERO && reportDelay.isFinite()) {
            "Scan report delay must be zero or positive and finite"
        }
    }
}

/** Scan duty cycle, mapped to `ScanSettings.SCAN_MODE_*` on Android. */
enum class ScanMode {
    /** `SCAN_MODE_OPPORTUNISTIC`: only receives results from scans started by other apps. */
    Opportunistic,

    /** `SCAN_MODE_LOW_POWER`: lowest power; the recommended background mode. */
    LowPower,

    /** `SCAN_MODE_BALANCED`. */
    Balanced,

    /** `SCAN_MODE_LOW_LATENCY`: highest duty cycle; the previous hardcoded value. */
    LowLatency,
}
