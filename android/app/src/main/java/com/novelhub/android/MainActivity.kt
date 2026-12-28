package com.novelhub.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.webkit.*
import android.widget.TextView
import androidx.core.view.WindowCompat
import com.novelhub.android.bridge.AndroidBridge
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val hub get() = application as Hub
    private val core get() = hub.core
    private var browser: WebView? = null

    private lateinit var bridge: AndroidBridge
    private val prefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }

    private fun theme(dark: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    private fun receive(message: String) {
        when (message) {
            "books", "so:{\"action\":\"folder\"}" -> browser?.evaluateJavascript("location.hash='library'", null)
            "theme:dark", "theme:light" -> {
                prefs.edit().putString("theme", message.substringAfter(':')).apply()
                theme(message == "theme:dark")
            }
            else -> if (message.startsWith("so:")) hub.dispatch(message.removePrefix("so:"))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val message = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "正在启动 NovelHub…"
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
                        "desktop.css" -> "text/css"
                        "bridge.js", "desktop.js", "other.js" -> "application/javascript"
                        "theme.js" -> return WebResourceResponse("application/javascript", "UTF-8",
                            (if (style == "dark" || style == "light") "localStorage.setItem('tnd.theme','$style')" else "").byteInputStream())
                        else -> return denied()
                    }
                    return WebResourceResponse(type, if (type.startsWith("image")) null else "UTF-8", assets.open("web/$name"))
                }
                if (request.isForMainFrame) {
                    if (path != "/" || request.method != "GET") return denied()
                    return runCatching {
                        val html = core.index()
                            .replace("</head>", """<script src="/hub/theme.js"></script>
                                <link rel="stylesheet" href="/hub/desktop.css"></head>""")
                            .replace("</body>", """<script src="/hub/bridge.js"></script>
                                <script src="/hub/desktop.js"></script>
                                <script src="/hub/other.js"></script></body>""")
                        WebResourceResponse("text/html", "UTF-8", html.byteInputStream()).apply {
                            responseHeaders = mapOf("Content-Security-Policy" to
                                "default-src 'self'; frame-src 'none'; object-src 'none'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'")
                        }
                    }.getOrElse { denied() }
                }
                return null
            }
        }
        setContentView(web)
        web.loadUrl("$origin/#search")
    }

    override fun onDestroy() {
        if (::bridge.isInitialized && hub.bridge === bridge) hub.bridge = null
        browser?.destroy()
        if (isFinishing) hub.commands.execute { if (hub.engine.running() == null) core.close() }
        super.onDestroy()
    }
}
