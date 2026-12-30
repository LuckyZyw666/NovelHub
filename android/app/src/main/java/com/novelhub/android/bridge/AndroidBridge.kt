package com.novelhub.android.bridge

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

class AndroidBridge(private val web: WebView, private val origin: String, private val receive: (String) -> Unit) {
    private val lock = Any()
    private val pendingProgress = LinkedHashMap<String, JSONObject>()
    private val lastEmitMs = HashMap<String, Long>()
    private var flushScheduled = false
    @Volatile var foreground = true

    private val flushRunnable = Runnable {
        val batch = synchronized(lock) {
            flushScheduled = false
            val copy = pendingProgress.values.toList()
            val now = System.currentTimeMillis()
            pendingProgress.keys.forEach { lastEmitMs[it] = now }
            pendingProgress.clear()
            if (lastEmitMs.size > 32) lastEmitMs.entries.removeIf { now - it.value > 60_000L }
            copy
        }
        if (web.url?.startsWith("$origin/") == true) {
            batch.forEach { dispatchJs(it) }
        }
    }

    fun onForeground() {
        foreground = true
        val hasPending = synchronized(lock) { pendingProgress.isNotEmpty() }
        if (hasPending) web.post(flushRunnable)
    }

    @JavascriptInterface fun post(message: String) {
        if (message.length <= 16384) web.post {
            if (web.url?.startsWith("$origin/") == true) receive(message)
        }
    }

    fun emit(message: JSONObject) {
        val type = message.optString("type")
        if (type == "progress") {
            val id = message.optJSONObject("data")?.optString("id").orEmpty()
            if (id.isNotEmpty()) {
                val delayMs: Long
                synchronized(lock) {
                    if (!foreground) {
                        // Coalesce silently while backgrounded to avoid waking WebView JS.
                        pendingProgress[id] = message
                        return
                    }
                    val now = System.currentTimeMillis()
                    val last = lastEmitMs[id] ?: 0L
                    val elapsed = now - last
                    if (elapsed >= PROGRESS_THROTTLE_MS && pendingProgress.isEmpty()) {
                        lastEmitMs[id] = now
                        delayMs = -1L
                    } else {
                        pendingProgress[id] = message
                        if (!flushScheduled) {
                            flushScheduled = true
                            delayMs = (PROGRESS_THROTTLE_MS - elapsed).coerceIn(16L, PROGRESS_THROTTLE_MS)
                        } else {
                            delayMs = 0L
                        }
                    }
                }
                if (delayMs > 0L) web.postDelayed(flushRunnable, delayMs)
                if (delayMs >= 0L) return
            }
        } else if (type == "state") {
            synchronized(lock) { pendingProgress.clear() }
        }
        web.post {
            if (web.url?.startsWith("$origin/") == true) dispatchJs(message)
        }
    }

    private fun dispatchJs(message: JSONObject) {
        val encoded = JSONObject.quote(message.toString())
        web.evaluateJavascript("window.__hubEmit?.(JSON.parse($encoded))", null)
    }

    companion object {
        private const val PROGRESS_THROTTLE_MS = 150L
    }
}
