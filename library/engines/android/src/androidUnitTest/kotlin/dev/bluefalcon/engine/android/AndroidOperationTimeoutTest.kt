package dev.bluefalcon.engine.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class AndroidOperationTimeoutTest {

    @Test
    fun `default operation timeout stays ten seconds`() {
        assertEquals(10.seconds, AndroidEngine.DEFAULT_OPERATION_TIMEOUT)
        assertEquals(10_000L, gattOperationWatchdogMillis(AndroidEngine.DEFAULT_OPERATION_TIMEOUT))
    }

    @Test
    fun `finite operation timeout becomes whole milliseconds`() {
        assertEquals(40_000L, gattOperationWatchdogMillis(40.seconds))
        assertEquals(1_500L, gattOperationWatchdogMillis(1_500.milliseconds))
    }

    @Test
    fun `sub millisecond operation timeout still schedules a watchdog`() {
        assertEquals(1L, gattOperationWatchdogMillis(500.microseconds))
    }

    @Test
    fun `infinite operation timeout disables the watchdog`() {
        assertNull(gattOperationWatchdogMillis(Duration.INFINITE))
    }

    @Test
    fun `zero and negative operation timeouts are rejected`() {
        assertFailsWith<IllegalArgumentException> { gattOperationWatchdogMillis(Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { gattOperationWatchdogMillis((-1).seconds) }
        assertFailsWith<IllegalArgumentException> { gattOperationWatchdogMillis(-Duration.INFINITE) }
    }
}
