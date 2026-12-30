package com.novelhub.android.service

internal data class DownloadNetwork(val wifi: Boolean, val cellular: Boolean, val powerSave: Boolean) {
    fun needsWifiLock(active: Boolean) = active && wifi && !cellular && !powerSave
}

internal class TomatoPolling {
    private var failures = 0

    val retryDelayMs: Long?
        get() = when {
            failures >= 5 -> 5000L
            failures > 0 -> 3000L
            else -> null
        }

    fun reset() { failures = 0 }

    // Only a dead child confirms that a failed request cannot recover.
    fun shouldRetry(coreAlive: Boolean): Boolean {
        if (!coreAlive) {
            reset()
            return false
        }
        failures++
        return true
    }
}
