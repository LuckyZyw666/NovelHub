package com.novelhub.android.bridge

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

class AndroidBridge(private val web: WebView, private val origin: String, private val receive: (String) -> Unit) {
    @JavascriptInterface fun post(message: String) {
        if (message.length <= 16384) web.post {
            if (web.url?.startsWith("$origin/") == true) receive(message)
        }
    }

    fun emit(message: JSONObject) {
        val encoded = JSONObject.quote(message.toString())
        web.post {
            if (web.url?.startsWith("$origin/") == true)
                web.evaluateJavascript("window.__hubEmit?.(JSON.parse($encoded))", null)
        }
    }
}
