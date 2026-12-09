package dev.bluefalcon.engine.android

import android.bluetooth.le.ScanSettings
import dev.bluefalcon.core.ScanConfig
import dev.bluefalcon.core.ScanMode
import dev.bluefalcon.core.ServiceFilter
import dev.bluefalcon.core.toUuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class AndroidScanSettingsTest {
    @Test
    fun defaultConfigKeepsLowLatencyWithoutBatching() {
        assertEquals(
            AndroidScanSettings(ScanSettings.SCAN_MODE_LOW_LATENCY, reportDelayMillis = 0),
            ScanConfig().toAndroidScanSettings(),
        )
    }

    @Test
    fun everyModeAndReportDelayMapsToFrameworkValues() {
        val expected = mapOf(
            ScanMode.Opportunistic to ScanSettings.SCAN_MODE_OPPORTUNISTIC,
            ScanMode.LowPower to ScanSettings.SCAN_MODE_LOW_POWER,
            ScanMode.Balanced to ScanSettings.SCAN_MODE_BALANCED,
            ScanMode.LowLatency to ScanSettings.SCAN_MODE_LOW_LATENCY,
        )
        expected.forEach { (mode, androidMode) ->
            assertEquals(androidMode, ScanConfig(mode = mode).toAndroidScanSettings().scanMode)
        }
        assertEquals(2_000L, ScanConfig(reportDelay = 2.seconds).toAndroidScanSettings().reportDelayMillis)
    }

    @Test
    fun defaultConfigKeepsOneEmptyPlatformFilterWithServiceFilters() {
        // Issue #222: software matching only, so service-data-only advertisers are still found.
        assertEquals(listOf<String?>(null), ScanConfig().toAndroidScanFilterServiceUuids(Filters))
        assertEquals(listOf<String?>(null), ScanConfig().toAndroidScanFilterServiceUuids(emptyList()))
    }

    @Test
    fun platformServiceFilterPassesOneFilterPerServiceUuid() {
        val config = ScanConfig(platformServiceFilter = true)

        assertEquals(
            listOf<String?>(
                "0000180d-0000-1000-8000-00805f9b34fb",
                "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
            ),
            config.toAndroidScanFilterServiceUuids(Filters + Filters.first()),
        )
    }

    @Test
    fun platformServiceFilterWithoutServiceFiltersStaysUnfiltered() {
        assertEquals(
            listOf<String?>(null),
            ScanConfig(platformServiceFilter = true).toAndroidScanFilterServiceUuids(emptyList()),
        )
    }

    private companion object {
        val Filters = listOf(
            ServiceFilter("180D".toUuid()),
            ServiceFilter("6E400001-B5A3-F393-E0A9-E50E24DCCA9E".toUuid()),
        )
    }
}
