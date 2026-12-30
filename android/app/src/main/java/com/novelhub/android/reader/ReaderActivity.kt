package com.novelhub.android.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.novelhub.android.Hub
import com.novelhub.android.storage.BookStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class ReaderActivity : Activity() {
    private val hub get() = application as Hub
    private val progressPrefs by lazy { getSharedPreferences("reader_progress", MODE_PRIVATE) }
    private val settingsPrefs by lazy { getSharedPreferences("reader_settings", MODE_PRIVATE) }
    private val appPrefs by lazy { getSharedPreferences("hub", MODE_PRIVATE) }

    private lateinit var container: FrameLayout
    private var browser: WebView? = null
    private lateinit var baseFolder: File
    private lateinit var relativePath: String
    private lateinit var bookFile: File
    private lateinit var format: String
    private lateinit var bookKey: String
    private var isTomato = false
    private val txtLock = Any()
    @Volatile private var txtIndex: TxtBookIndex? = null
    private lateinit var logId: String
    private var openStartNs = 0L
    private val moduleHits = AtomicInteger(0)

    private fun rlog(line: String) {
        if (!::logId.isInitialized) return
        hub.logs.jobEvent(logId, line, "内置阅读器", "阅读 · ${if (::bookFile.isInitialized) bookFile.name else relativePath}")
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun applyReaderTheme(theme: String) {
        val (bg, isDark) = READER_THEMES[theme] ?: READER_THEMES.getValue("paper")
        val color = Color.parseColor(bg)
        if (::container.isInitialized) container.setBackgroundColor(color)
        browser?.setBackgroundColor(color)
        window.decorView.setBackgroundColor(color)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = color
            window.navigationBarColor = color
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
    }

    private fun initialSettings(): JSONObject {
        val appDark = appPrefs.getString("theme", null) == "dark"
        val defaultTheme = if (appDark) "dark" else "paper"
        val savedTheme = settingsPrefs.getString("theme", defaultTheme) ?: defaultTheme
        val theme = if (savedTheme in READER_THEMES) savedTheme else defaultTheme
        val savedFlow = settingsPrefs.getString("flow", "paginated").let { if (it == "scrolled") "scrolled" else "paginated" }
        val defaultMode = if (savedFlow == "scrolled") "scroll" else "slide"
        val savedMode = settingsPrefs.getString("pageMode", defaultMode) ?: defaultMode
        val pageMode = if (savedMode in PAGE_MODES) savedMode else defaultMode
        val flow = if (pageMode == "scroll") "scrolled" else "paginated"
        return JSONObject()
            .put("theme", theme)
            .put("fontSize", settingsPrefs.getInt("fontSize", 18).coerceIn(14, 28))
            .put("lineHeight", settingsPrefs.getString("lineHeight", "1.75")?.toDoubleOrNull()?.coerceIn(1.3, 2.3) ?: 1.75)
            .put("flow", flow)
            .put("pageMode", pageMode)
    }

    private fun loadProgress(): JSONObject {
        val raw = progressPrefs.getString(bookKey, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    private fun ensureTxtIndex(): TxtBookIndex {
        txtIndex?.let { return it }
        return synchronized(txtLock) {
            txtIndex ?: TxtBookIndex.build(bookFile).also { txtIndex = it }
        }
    }

    private fun resolveAssetPath(path: String): String? {
        val rel = path.removePrefix("/").ifEmpty { "reader.html" }
        if (rel.contains("..") || rel.contains('\\') || rel.startsWith('/')) return null
        if (!rel.matches(Regex("""^[a-zA-Z0-9._/\-]+$"""))) return null
        return rel
    }

    private fun mimeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html"
        "css" -> "text/css"
        "js", "mjs" -> "application/javascript"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }

    private fun jsonResponse(body: JSONObject, code: Int = 200): WebResourceResponse {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        return WebResourceResponse("application/json", "UTF-8", code, if (code == 200) "OK" else "Error",
            mapOf("Cache-Control" to "no-store", "Content-Length" to bytes.size.toString()),
            bytes.inputStream())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isTomato = intent.getBooleanExtra(EXTRA_TOMATO, false)
        relativePath = intent.getStringExtra(EXTRA_RELATIVE).orEmpty()
        baseFolder = if (isTomato) hub.core.books else hub.otherFolder
        val resolved = runCatching {
            val f = File(baseFolder, relativePath).canonicalFile
            check(f.path.startsWith(baseFolder.canonicalPath + File.separator) && f.isFile)
            f
        }.getOrNull()
        if (resolved == null) {
            Toast.makeText(this, "找不到该书籍文件", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        format = resolved.extension.lowercase()
        if (format !in SUPPORTED_FORMATS) {
            Toast.makeText(this, "内置阅读暂仅支持 EPUB 和 TXT", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        bookFile = resolved
        bookKey = sha256("${if (isTomato) "tomato" else "other"}:$relativePath")
        openStartNs = System.nanoTime()
        logId = "r-${UUID.randomUUID().toString().take(8)}"
        hub.logs.startJob(
            logId,
            "内置阅读器",
            "阅读 · ${bookFile.name}",
            "格式=$format 大小=${bookFile.length()}B 来源=${if (isTomato) "番茄小说" else "其他小说"} 文件=${bookFile.name}"
        )

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }

        val web = WebView(this)
        browser = web
        WindowCompat.setDecorFitsSystemWindows(window, false)
        container = FrameLayout(this).apply { addView(web) }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsetsCompat.CONSUMED
        }
        applyReaderTheme(initialSettings().optString("theme", "paper"))
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        rlog("WebView UA=${web.settings.userAgentString}")
        web.addJavascriptInterface(ReaderBridge(), "ReaderBridge")
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                val src = msg.sourceId()?.substringAfterLast('/') ?: ""
                rlog("[JS:${msg.messageLevel()}] ${msg.message()} ($src:${msg.lineNumber()})")
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                rlog("onPageStarted $url")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                rlog("onPageFinished $url")
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                rlog("[ERR] ${request.url.path} code=${error.errorCode} desc=${error.description}")
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                rlog("[HTTP ${errorResponse.statusCode}] ${request.url.path}")
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val raw = url.toString()
                if (raw.startsWith("$ORIGIN/")) return false
                if (!request.isForMainFrame && (raw.startsWith("blob:$ORIGIN/") || raw == "about:blank")) {
                    rlog("[ALLOW SUBFRAME] $raw")
                    return false
                }
                rlog("[BLOCK NAV] main=${request.isForMainFrame} url=$raw")
                if (request.isForMainFrame && request.hasGesture() && url.scheme == "https") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                fun denied(code: Int = 403, msg: String = "Forbidden"): WebResourceResponse {
                    rlog("[INTERCEPT $code] ${request.method} ${request.url}")
                    return WebResourceResponse("text/plain", "UTF-8", code, msg, emptyMap(), null)
                }
                val url = request.url
                val raw = url.toString()
                if (!request.isForMainFrame && raw.startsWith("blob:$ORIGIN/")) return null
                if (!raw.startsWith("$ORIGIN/")) return denied()
                val path = url.path ?: return denied()
                if (path == "/favicon.ico") {
                    return WebResourceResponse("image/x-icon", null, 204, "No Content", emptyMap(), null)
                }
                if (request.method != "GET") return denied(405, "Method Not Allowed")
                return when {
                    path == "/book" -> runCatching {
                        val t0 = System.nanoTime()
                        val mime = if (format == "epub") "application/epub+zip" else "text/plain"
                        val size = bookFile.length()
                        val stream = FileInputStream(bookFile)
                        rlog("GET /book ok size=${size}B mime=$mime openMs=${(System.nanoTime() - t0) / 1_000_000L}")
                        WebResourceResponse(
                            mime,
                            if (format == "txt") "UTF-8" else null,
                            200,
                            "OK",
                            mapOf(
                                "Cache-Control" to "no-store",
                                "Content-Length" to size.toString(),
                                "Access-Control-Allow-Origin" to ORIGIN
                            ),
                            stream
                        )
                    }.getOrElse {
                        rlog("GET /book fail ${it.javaClass.simpleName}: ${it.message}")
                        denied(404, "Not Found")
                    }
                    path == "/txt/toc" && format == "txt" -> runCatching {
                        val t0 = System.nanoTime()
                        val index = ensureTxtIndex()
                        val list = JSONArray()
                        index.chapters.forEach { list.put(JSONObject().put("title", it.title)) }
                        rlog("GET /txt/toc ok chapters=${index.chapters.size} charset=${index.charset.name()} elapsedMs=${(System.nanoTime() - t0) / 1_000_000L}")
                        jsonResponse(JSONObject()
                            .put("title", bookFile.nameWithoutExtension)
                            .put("charset", index.charset.name())
                            .put("chapters", list))
                    }.getOrElse {
                        rlog("GET /txt/toc fail ${it.message}")
                        jsonResponse(JSONObject().put("error", it.message ?: "读取目录失败"), 500)
                    }
                    path == "/txt/chapter" && format == "txt" -> runCatching {
                        val t0 = System.nanoTime()
                        val index = ensureTxtIndex()
                        val i = url.getQueryParameter("index")?.toIntOrNull()
                            ?: return denied(400, "Bad Request")
                        if (i !in index.chapters.indices) return denied(404, "Not Found")
                        val text = index.readChapter(i)
                        rlog("GET /txt/chapter?index=$i ok chars=${text.length} elapsedMs=${(System.nanoTime() - t0) / 1_000_000L}")
                        jsonResponse(JSONObject()
                            .put("index", i)
                            .put("total", index.chapters.size)
                            .put("title", index.chapters[i].title)
                            .put("text", text))
                    }.getOrElse {
                        rlog("GET /txt/chapter fail ${it.message}")
                        jsonResponse(JSONObject().put("error", it.message ?: "读取章节失败"), 500)
                    }
                    else -> {
                        val assetRel = resolveAssetPath(path) ?: return denied()
                        runCatching {
                            val mime = mimeFor(assetRel)
                            val stream = assets.open("reader/$assetRel")
                            val hits = moduleHits.incrementAndGet()
                            if (hits <= 25) rlog("GET /$assetRel mime=$mime")
                            val headers = if (assetRel == "reader.html") mapOf(
                                "Cache-Control" to "no-store",
                                "Content-Security-Policy" to
                                    "default-src 'self' blob: data:; frame-src 'self' blob:; img-src 'self' blob: data:; style-src 'self' 'unsafe-inline' blob:; script-src 'self' 'unsafe-inline' blob:; connect-src 'self' blob:; object-src 'none'"
                            ) else mapOf("Cache-Control" to "no-store")
                            WebResourceResponse(mime, if (mime.startsWith("image") && !mime.contains("svg")) null else "UTF-8", 200, "OK", headers, stream)
                        }.getOrElse { denied(404, "Not Found") }
                    }
                }
            }
        }
        setContentView(container)
        web.loadUrl("$ORIGIN/reader.html")
    }

    private fun handleBack() {
        val web = browser
        if (web == null) {
            finish()
            return
        }
        web.evaluateJavascript("window.__readerBack?.() === true") { result ->
            if (result != "true") finish()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    override fun onDestroy() {
        browser?.let { web ->
            web.stopLoading()
            web.removeJavascriptInterface("ReaderBridge")
            (web.parent as? FrameLayout)?.removeView(web)
            web.destroy()
        }
        if (::logId.isInitialized) {
            val totalMs = if (openStartNs > 0L) (System.nanoTime() - openStartNs) / 1_000_000L else 0L
            hub.logs.endJob(logId, "阅读页关闭 总时长=${totalMs}ms")
        }
        browser = null
        super.onDestroy()
    }

    inner class ReaderBridge {
        @JavascriptInterface
        fun log(line: String) {
            if (line.length <= 1024) rlog("[UI] $line")
        }

        @JavascriptInterface
        fun getBookInfo(): String = JSONObject()
            .put("title", bookFile.nameWithoutExtension)
            .put("fileName", bookFile.name)
            .put("format", format)
            .put("size", bookFile.length())
            .put("progress", loadProgress())
            .put("settings", initialSettings())
            .toString()

        @JavascriptInterface
        fun saveProgress(raw: String) {
            if (raw.length > 4096) return
            runCatching {
                val obj = JSONObject(raw)
                obj.put("updatedAt", System.currentTimeMillis())
                progressPrefs.edit().putString(bookKey, obj.toString()).apply()
            }
        }

        @JavascriptInterface
        fun saveSettings(raw: String) {
            if (raw.length > 1024) return
            runCatching {
                val obj = JSONObject(raw)
                val theme = obj.optString("theme", "paper").let { if (it in READER_THEMES) it else "paper" }
                val fontSize = obj.optInt("fontSize", 18).coerceIn(14, 28)
                val lineHeight = obj.optDouble("lineHeight", 1.75).coerceIn(1.3, 2.3)
                val legacyFlow = if (obj.optString("flow") == "scrolled") "scrolled" else "paginated"
                val fallbackMode = if (legacyFlow == "scrolled") "scroll" else "slide"
                val pageMode = obj.optString("pageMode", fallbackMode).let { if (it in PAGE_MODES) it else fallbackMode }
                val flow = if (pageMode == "scroll") "scrolled" else "paginated"
                settingsPrefs.edit()
                    .putString("theme", theme)
                    .putInt("fontSize", fontSize)
                    .putString("lineHeight", lineHeight.toString())
                    .putString("flow", flow)
                    .putString("pageMode", pageMode)
                    .apply()
                runOnUiThread { applyReaderTheme(theme) }
            }
        }

        @JavascriptInterface
        fun setTheme(theme: String) {
            if (theme !in READER_THEMES) return
            runOnUiThread { applyReaderTheme(theme) }
        }

        @JavascriptInterface
        fun openExternal() {
            runOnUiThread {
                runCatching { BookStore.open(this@ReaderActivity, baseFolder, relativePath, false) }
                    .onFailure { Toast.makeText(this@ReaderActivity, "无法打开外部阅读器", Toast.LENGTH_SHORT).show() }
            }
        }

        @JavascriptInterface
        fun share() {
            runOnUiThread {
                runCatching { BookStore.open(this@ReaderActivity, baseFolder, relativePath, true) }
                    .onFailure { Toast.makeText(this@ReaderActivity, "无法分享书籍", Toast.LENGTH_SHORT).show() }
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { finish() }
        }
    }

    companion object {
        private const val ORIGIN = "https://appassets.novelhub.local"
        private const val EXTRA_TOMATO = "tomato"
        private const val EXTRA_RELATIVE = "relative"
        val SUPPORTED_FORMATS = setOf("epub", "txt")
        private val READER_THEMES = mapOf(
            "light" to ("#fbf9f8" to false),
            "paper" to ("#f6f1e6" to false),
            "green" to ("#dbe9d4" to false),
            "sky" to ("#e3edf4" to false),
            "cream" to ("#f2e6c8" to false),
            "kraft" to ("#e0cfa9" to false),
            "slate" to ("#26292e" to true),
            "dark" to ("#171414" to true),
        )
        private val PAGE_MODES = setOf("slide", "curl", "cover", "none", "scroll")

        fun open(context: Context, tomato: Boolean, relative: String) {
            val intent = Intent(context, ReaderActivity::class.java)
                .putExtra(EXTRA_TOMATO, tomato)
                .putExtra(EXTRA_RELATIVE, relative)
            context.startActivity(intent)
        }
    }
}
