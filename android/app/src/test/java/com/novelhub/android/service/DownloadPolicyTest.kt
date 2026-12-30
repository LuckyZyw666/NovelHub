package com.novelhub.android.service

import org.junit.Assert.*
import org.junit.Test

class DownloadPolicyTest {
    @Test fun wifiFollowsActiveDownloadDefaultRouteAndBatterySaver() {
        val wifi = DownloadNetwork(wifi = true, cellular = false, powerSave = false)
        assertTrue(wifi.needsWifiLock(true))
        assertFalse(wifi.needsWifiLock(false))
        assertFalse(wifi.copy(powerSave = true).needsWifiLock(true))
        assertFalse(wifi.copy(wifi = false).needsWifiLock(true))
        assertFalse(wifi.copy(wifi = false, cellular = true).needsWifiLock(true))
        assertFalse(wifi.copy(cellular = true).needsWifiLock(true))
    }

    @Test fun longMergeKeepsMonitoringPastThirtyFailures() {
        val polling = TomatoPolling()
        assertNull(polling.retryDelayMs)
        repeat(60) {
            assertTrue(polling.shouldRetry(coreAlive = true))
            assertEquals(if (it < 4) 3000L else 5000L, polling.retryDelayMs)
        }
        polling.reset()
        assertNull(polling.retryDelayMs)
        assertTrue(polling.shouldRetry(coreAlive = true))
        assertEquals(3000L, polling.retryDelayMs)
    }

    @Test fun exitedCoreEndsPollingEvenDuringBackoff() {
        val polling = TomatoPolling()
        repeat(6) { polling.shouldRetry(coreAlive = true) }
        assertFalse(polling.shouldRetry(coreAlive = false))
        assertNull(polling.retryDelayMs)
    }
}
