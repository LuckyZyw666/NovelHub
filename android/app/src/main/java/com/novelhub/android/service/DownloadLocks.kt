package com.novelhub.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.concurrent.TimeUnit

/** All lock transitions and callbacks run on the main thread. */
internal class DownloadLocks(private val context: Context, private val log: (String) -> Unit = {}) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelHub:download").apply {
        setReferenceCounted(false)
    }
    private var wifiLock: WifiManager.WifiLock? = null
    private var active = false
    private var closed = false
    private var network: Network? = null
    private var state = DownloadNetwork(false, false, power.isPowerSaveMode)

    private fun update(net: Network?, caps: NetworkCapabilities?) {
        network = net
        val next = DownloadNetwork(
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
            power.isPowerSaveMode
        )
        if (next == state) return
        state = next
        applyWifi()
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update(network, null)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == this@DownloadLocks.network) update(network, caps)
        }
        override fun onLost(network: Network) {
            if (network == this@DownloadLocks.network) update(null, null)
        }
    }

    private val saver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            state = state.copy(powerSave = power.isPowerSaveMode)
            applyWifi()
        }
    }

    fun start() {
        runCatching {
            connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        }.onFailure {
            Log.w(TAG, "Network monitoring unavailable", it)
            log("网络监听不可用: ${it.message}")
        }
        ContextCompat.registerReceiver(context, saver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun setActive(downloading: Boolean, pendingExport: Boolean = false) {
        if (closed) return
        // Keep local file export alive after the last network request, without holding Wi-Fi.
        if (downloading || pendingExport) {
            if (!cpu.isHeld) cpu.acquire(TimeUnit.HOURS.toMillis(6))
        } else if (cpu.isHeld) cpu.release()
        if (active == downloading) return
        active = downloading
        applyWifi()
    }

    @Suppress("DEPRECATION")
    private fun applyWifi() {
        val wanted = !closed && state.needsWifiLock(active)
        if (wanted && wifiLock == null) {
            runCatching {
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return
                // Android only activates low latency for a foreground app with the screen on.
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wifi.createWifiLock(mode, "NovelHub:download").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onFailure {
                Log.w(TAG, "Wi-Fi lock unavailable", it)
                log("Wi-Fi 锁不可用: ${it.message}")
            }
        } else if (!wanted) {
            wifiLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
            wifiLock = null
        }
        val msg = "$state active=$active wifiLockRequested=${wifiLock != null}"
        Log.i(TAG, msg)
        log("锁状态 $msg")
    }

    fun close() {
        if (closed) return
        setActive(false)
        closed = true
        runCatching { connectivity.unregisterNetworkCallback(callback) }
        runCatching { context.unregisterReceiver(saver) }
    }

    private companion object {
        const val TAG = "NovelHubDownload"
    }
}
