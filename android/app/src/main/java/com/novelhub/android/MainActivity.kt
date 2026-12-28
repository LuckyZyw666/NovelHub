package com.novelhub.android

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.webkit.*
import android.widget.TextView
import com.novelhub.android.core.TomatoCoreRunner
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val core by lazy { TomatoCoreRunner(applicationContext) }
    private var browser: WebView? = null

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
                if (request.isForMainFrame) {
                    if (path != "/" || request.method != "GET") return denied()
                    return runCatching {
                        val html = core.index()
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
        browser?.destroy()
        thread { core.close() }
        super.onDestroy()
    }
}
