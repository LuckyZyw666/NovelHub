package com.novelhub.android

import android.annotation.SuppressLint
import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import com.novelhub.android.service.DownloadForegroundService
import com.novelhub.android.storage.BookStore
import org.json.JSONObject
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.webkit.*
import android.widget.TextView
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.graphics.Color
import com.novelhub.android.bridge.AndroidBridge
import com.novelhub.android.reader.ReaderActivity
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val hub get() = application as Hub
    private val core get() = hub.core
    private var browser: WebView? = null
    private lateinit var container: FrameLayout

    private lateinit var bridge: AndroidBridge
    private val prefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }
    private var checkingTomato = false
    private var recheckTomato = false
    @Volatile internal var resumed = false
        private set

    private fun theme(dark: Boolean) {
        container.setBackgroundColor(Color.parseColor(if (dark) "#171212" else "#f1eceb"))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    private fun monitor(source: String) {
        if (!prefs.getBoolean("downloadStarted", false)) {
            prefs.edit().putBoolean("downloadStarted", true).apply()
            emitBatteryStatus()
        }
        runCatching { startForegroundService(Intent(this, DownloadForegroundService::class.java).setAction(source)) }
            .onFailure { Toast.makeText(this, "无法启动后台服务，请保持应用打开", Toast.LENGTH_LONG).show() }
        if (resumed && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun ensureMonitor(source: String) {
        val needed = when (source) {
            "tomato" -> !hub.downloading || !hub.monitoringTomato
            "other" -> !hub.downloading || !hub.monitoringOther
            else -> false
        }
        if (needed) monitor(source)
    }

    private fun syncActiveDownloads() {
        if (hub.hasRunningOther()) ensureMonitor("other")
        if (!core.alive || (hub.downloading && hub.monitoringTomato)) return
        // Leave and pause can arrive together. Recheck if a job was queued during the first query.
        if (checkingTomato) {
            recheckTomato = true
            return
        }
        checkingTomato = true
        thread(isDaemon = true, name = "tomato-sync") {
            val active = runCatching { hasActiveTomatoJob() }.getOrDefault(false)
            runOnUiThread {
                checkingTomato = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                val retry = recheckTomato
                recheckTomato = false
                if (active) ensureMonitor("tomato")
                else if (retry) syncActiveDownloads()
            }
        }
    }

    private fun hasActiveTomatoJob(): Boolean {
        val items = core.api("/api/jobs", background = !resumed).optJSONArray("items") ?: return false
        for (i in 0 until items.length()) {
            val state = items.optJSONObject(i)?.optString("state")
            if (state == "running" || state == "queued") return true
        }
        return false
    }

    private fun emitBatteryStatus() {
        if (!::bridge.isInitialized) return
        val ignoring = runCatching {
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)
        val showHint = !ignoring && prefs.getBoolean("downloadStarted", false) &&
            !prefs.getBoolean("batteryDismissed", false)
        bridge.emit(JSONObject().put("type", "battery").put("data",
            JSONObject().put("ignoring", ignoring).put("showHint", showHint)))
    }

    private fun handleLogCommand(message: String) {
        when {
            message.startsWith("logs:view:") -> {
                val name = message.removePrefix("logs:view:")
                hub.commands.execute {
                    val result = runCatching { hub.logs.read(name) }
                    runOnUiThread {
                        if (::bridge.isInitialized) {
                            result.onSuccess { text ->
                                bridge.emit(JSONObject().put("type", "logContent")
                                    .put("data", JSONObject().put("name", name).put("content", text)))
                            }.onFailure { err ->
                                Toast.makeText(this, err.message ?: "无法读取日志", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            message.startsWith("logs:export:") -> {
                val name = message.removePrefix("logs:export:")
                hub.commands.execute {
                    val result = runCatching { hub.logs.export(name) }
                    runOnUiThread {
                        val text = result.getOrElse { "导出失败：${it.message ?: "未知错误"}" }
                        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                        if (::bridge.isInitialized) bridge.emit(JSONObject().put("type", "logNotice").put("data", text))
                    }
                }
            }
            message.startsWith("logs:search:") -> {
                val line = message.removePrefix("logs:search:").trim()
                if (line.isNotEmpty()) hub.commands.execute { hub.logs.search(line) }
            }
            message.startsWith("logs:share:") -> {
                val name = message.removePrefix("logs:share:")
                runCatching { hub.logs.share(this, name) }
                    .onFailure { Toast.makeText(this, it.message ?: "无法分享日志", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun emitDiagnostics() {
        if (!::bridge.isInitialized) return
        val pm = getSystemService(PowerManager::class.java)
        val data = JSONObject(hub.diagnostics.toString())
        if (!data.has("batteryUnrestricted")) {
            data.put("batteryUnrestricted", runCatching { pm.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false))
        }
        if (!data.has("powerSave")) {
            data.put("powerSave", runCatching { pm.isPowerSaveMode }.getOrDefault(false))
        }
        if (!data.has("doze")) {
            data.put("doze", runCatching { pm.isDeviceIdleMode }.getOrDefault(false))
        }
        bridge.emit(JSONObject().put("type", "diagnostics").put("data", data))
    }

    private fun openBatterySettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        runCatching { startActivity(intent) }
            .recoverCatching { startActivity(fallback) }
            .onFailure { Toast.makeText(this, "无法打开电池设置，请在系统设置中手动调整", Toast.LENGTH_LONG).show() }
    }

    private fun receive(message: String) {
        if (message.startsWith("update:") || message.startsWith("rules:")) {
            hub.updates.receive(this, message)
            return
        }
        if (message.startsWith("so:")) {
            val raw = message.removePrefix("so:")
            val body = runCatching { JSONObject(raw) }.getOrNull() ?: return
            val action = body.optString("action")
            when (action) {
                "folder" -> browser?.evaluateJavascript("location.hash='library'", null)
                "read" -> runCatching {
                    ReaderActivity.open(this, body.optBoolean("tomato"), body.getString("query"))
                }.onFailure { Toast.makeText(this, "无法打开内置阅读器", Toast.LENGTH_SHORT).show() }
                "convert" -> {
                    val fileName = body.getString("query")
                    hub.commands.execute {
                        val res = runCatching {
                            val out = hub.engine.convertLibraryFile(fileName)
                            BookStore.publishFile(this, hub.otherFolder, out)
                            out
                        }
                        runOnUiThread {
                            res.onSuccess { out ->
                                Toast.makeText(this, "已转为简体：${out.name}", Toast.LENGTH_SHORT).show()
                            }.onFailure { err ->
                                Toast.makeText(this, "转换失败：${err.message ?: "请检查文件"}", Toast.LENGTH_SHORT).show()
                            }
                            hub.dispatch("""{"action":"library"}""")
                        }
                    }
                }
                "open", "share" -> runCatching {
                    BookStore.open(this, if (body.optBoolean("tomato")) core.books else hub.otherFolder,
                        body.getString("query"), action == "share")
                }.onFailure { Toast.makeText(this, "无法打开文件，请检查文件和阅读器", Toast.LENGTH_SHORT).show() }
                else -> {
                    if (action == "download" || action == "resume" || action == "retryMissing") monitor("other")
                    hub.dispatch(raw)
                }
            }
            return
        }
        when (message) {
            "books" -> browser?.evaluateJavascript("location.hash='library'", null)
            "glass:airy", "glass:frosted" ->
                prefs.edit().putString("glass", message.substringAfter(':')).apply()
            "theme:dark", "theme:light" -> {
                prefs.edit().putString("theme", message.substringAfter(':')).apply()
                theme(message == "theme:dark")
            }
            "tomato:download" -> monitor("tomato")
            "tomato:active" -> if (resumed) ensureMonitor("tomato")
            "battery:status" -> emitBatteryStatus()
            "battery:dismiss" -> {
                prefs.edit().putBoolean("batteryDismissed", true).apply()
                emitBatteryStatus()
            }
            "battery:open" -> openBatterySettings()
            "diagnostics:status" -> emitDiagnostics()
            "logs:list" -> hub.commands.execute {
                val items = hub.logs.list()
                runOnUiThread {
                    if (::bridge.isInitialized) bridge.emit(JSONObject().put("type", "logs").put("data", items))
                }
            }
            "logs:clear" -> hub.commands.execute {
                hub.logs.clear()
                val items = hub.logs.list()
                runOnUiThread {
                    Toast.makeText(this, "已清空历史日志", Toast.LENGTH_SHORT).show()
                    if (::bridge.isInitialized) bridge.emit(JSONObject().put("type", "logs").put("data", items))
                }
            }
            else -> handleLogCommand(message)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hub.finishing = false
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
        val message = TextView(this).apply {
            gravity = Gravity.CENTER
            setText(R.string.starting)
        }
        setContentView(message)
        thread(name = "tomato-start") {
            try {
                val cookie = core.start()
                runOnUiThread {
                    if (!isDestroyed) CookieManager.getInstance().setCookie(core.origin, cookie) { ok ->
                        if (!isDestroyed && ok) showHub()
                        else message.text = "无法建立本地会话"
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { message.text = e.message ?: "启动失败" }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showHub() {
        val origin = core.origin
        val web = WebView(this)
        browser = web
        WindowCompat.setDecorFitsSystemWindows(window, false)
        container = FrameLayout(this).apply { addView(web) }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsetsCompat.CONSUMED
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        bridge = AndroidBridge(web, origin, ::receive)
        hub.bridge = bridge
        web.addJavascriptInterface(bridge, "AndroidBridge")
        val style = prefs.getString("theme", null)
        if (style != null) theme(style == "dark")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (request.isForMainFrame && url.toString().startsWith("$origin/") && url.path == "/") return false
                if (request.isForMainFrame && request.hasGesture() && url.scheme == "https") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                fun denied() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
                val path = request.url.path ?: return denied()
                if (!core.alive || !request.url.toString().startsWith("$origin/") ||
                    path == "/api/self_update" && request.method != "GET") return denied()
                if (path.startsWith("/hub/")) {
                    val name = path.removePrefix("/hub/")
                    val type = when (name) {
                        "landscape.jpg", "classics.jpg" -> "image/jpeg"
                        "desktop.css", "mobile.css" -> "text/css"
                        "bridge.js", "desktop.js", "other.js", "android.js" -> "application/javascript"
                        "theme.js" -> {
                            val theme = prefs.getString("theme", null)
                            val glass = prefs.getString("glass", null)
                            val script = buildString {
                                if (theme == "dark" || theme == "light") append("localStorage.setItem('tnd.theme','$theme');")
                                if (glass == "airy" || glass == "frosted") append("localStorage.setItem('tnd.glass','$glass');")
                            }
                            return WebResourceResponse("application/javascript", "UTF-8", script.byteInputStream())
                        }
                        else -> return denied()
                    }
                    return WebResourceResponse(type, if (type.startsWith("image")) null else "UTF-8", assets.open("web/$name"))
                }
                if (request.isForMainFrame) {
                    if (path != "/" || request.method != "GET") return denied()
                    return runCatching {
                        val html = core.index().replace("initial-scale=1", "initial-scale=1, viewport-fit=cover")
                            .replace("</head>", """<script src="/hub/theme.js"></script>
                                <link rel="stylesheet" href="/hub/desktop.css">
                                <link rel="stylesheet" href="/hub/mobile.css"></head>""")
                            .replace("</body>", """<script src="/hub/bridge.js"></script>
                                <script src="/hub/desktop.js"></script>
                                <script src="/hub/other.js"></script>
                                <script src="/hub/android.js"></script></body>""")
                        WebResourceResponse("text/html", "UTF-8", html.byteInputStream()).apply {
                            responseHeaders = mapOf("Content-Security-Policy" to
                                "default-src 'self'; frame-src 'none'; object-src 'none'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'")
                        }
                    }.getOrElse { denied() }
                }
                return null
            }
        }
        setContentView(container)
        web.loadUrl("$origin/#search")
        syncActiveDownloads()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hub.appInForeground = true
        if (::bridge.isInitialized) bridge.onForeground()
        if (prefs.getBoolean("downloadTimedOut", false)) {
            prefs.edit().remove("downloadTimedOut").apply()
            Toast.makeText(this, "已达到系统后台下载时限，请检查并恢复未完成的任务", Toast.LENGTH_LONG).show()
        }
        hub.apkUpdater.resume(this)
        syncActiveDownloads()
        emitBatteryStatus()
        emitDiagnostics()
    }

    override fun onPause() {
        resumed = false
        hub.appInForeground = false
        if (::bridge.isInitialized) bridge.foreground = false
        syncActiveDownloads()
        super.onPause()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        syncActiveDownloads()
    }

    @Deprecated("Legacy Android back button")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        val web = browser ?: return finish()
        web.evaluateJavascript("window.hubBack?.()") {
            if (it != "true") {
                if (hub.downloading || hub.hasRunningOther()) moveTaskToBack(true) else finish()
            }
        }
    }

    override fun onDestroy() {
        if (::bridge.isInitialized && hub.bridge === bridge) hub.bridge = null
        if (::container.isInitialized) container.removeAllViews()
        browser?.destroy()
        if (isFinishing) {
            hub.finishing = true
            hub.commands.execute { if (!hub.downloading && !hub.hasRunningOther() && hub.finishing) core.close() }
        }
        super.onDestroy()
    }
}
