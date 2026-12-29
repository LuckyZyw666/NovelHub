package com.novelhub.android.update

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URI

const val RELEASES = "https://github.com/LuckyZyw666/NovelHub/releases"
const val MANIFEST = "$RELEASES/latest/download/latest.json"

internal fun https(raw: String): String {
    val uri = URI(raw)
    require(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
        uri.fragment == null && uri.port != 0 && raw.toHttpUrl().isHttps) { "需要有效的 HTTPS 地址" }
    return raw
}

internal fun prefix(raw: String): String {
    if (raw.isBlank()) return ""
    val value = https(raw.trim())
    require('?' !in value)
    return value.trimEnd('/') + "/"
}

internal data class Endpoint(val url: String, val mirror: String = "") {
    val label get() = if (mirror.isEmpty()) "直连" else url.toHttpUrl().host
}

internal class MirrorResolver(private val custom: String = "", private val last: String = "") {
    fun urls(original: String, exact: List<String> = emptyList(), mirrors: List<String> = emptyList()): List<Endpoint> {
        val direct = Endpoint(https(original))
        val candidates = buildList {
            fun addPrefix(value: String) {
                val base = prefix(value)
                if (base.isNotEmpty()) add(Endpoint(base + original, base))
            }
            addPrefix(custom)
            exact.forEach { add(Endpoint(https(it), it)) }
            mirrors.forEach { addPrefix(it) }
        }
        return (candidates.sortedByDescending { it.mirror == last } + direct).distinctBy { it.url }
    }
}

internal class UpdateConfig(context: Context) {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    var autoCheck: Boolean
        get() = prefs.getBoolean("autoCheck", true)
        set(value) = prefs.edit().putBoolean("autoCheck", value).apply()
    var lastCheckMs: Long
        get() = prefs.getLong("lastCheckMs", 0)
        set(value) = prefs.edit().putLong("lastCheckMs", value).apply()
    var ignoredVersionCode: Long
        get() = prefs.getLong("ignoredVersionCode", 0)
        set(value) = prefs.edit().putLong("ignoredVersionCode", value).apply()
    var customMirrorPrefix: String
        get() = prefs.getString("customMirrorPrefix", "").orEmpty()
        set(value) = prefs.edit().putString("customMirrorPrefix", prefix(value)).remove("lastWorkingMirror").apply()
    private val defaultMirrors = emptyList<String>()
    fun resolver() = MirrorResolver(customMirrorPrefix, prefs.getString("lastWorkingMirror", "").orEmpty())
    fun manifests() = resolver().urls(MANIFEST, mirrors = defaultMirrors)
    fun remember(endpoint: Endpoint) {
        if (endpoint.mirror.isNotEmpty()) prefs.edit().putString("lastWorkingMirror", endpoint.mirror).apply()
    }
}
