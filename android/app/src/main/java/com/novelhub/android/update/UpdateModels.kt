package com.novelhub.android.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import org.json.JSONObject

@Suppress("DEPRECATION")
internal val PackageInfo.code: Long
    get() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

internal data class AppVersion(val code: Long, val name: String, val debug: Boolean) {
    companion object {
        fun read(context: Context): AppVersion {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            return AppVersion(info.code, info.versionName.orEmpty(), context.packageName.endsWith(".debug") ||
                context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        }
    }
}

internal data class Asset(val url: String, val mirrors: List<String>, val sha256: String)
internal data class Release(val code: Long, val name: String, val minimum: Long, val force: Boolean,
    val date: String, val notes: String, val size: Long, val page: String, val asset: Asset) {
    fun available(app: AppVersion) = !app.debug && code > app.code
    fun required(app: AppVersion) = force || app.code < minimum
}
internal data class RuleRelease(val version: Int, val schema: Int, val minimum: Long, val date: String,
    val count: Int, val notes: String, val asset: Asset)

internal data class UpdateManifest(val mirrors: List<String>, val android: Release, val rules: RuleRelease) {
    companion object {
        private fun JSONObject.urls(key: String): List<String> {
            if (!has(key)) return emptyList()
            val values = getJSONArray(key)
            require(values.length() <= 6)
            return List(values.length()) { https(values.getString(it)) }
        }

        private fun JSONObject.asset() = Asset(https(getString("url")), urls("mirrorUrls"),
            getString("sha256").also { require(it.matches(Regex("[0-9a-f]{64}"))) })

        private fun JSONObject.positive(key: String): Int {
            val n = get(key)
            require((n is Int || n is Long) && getLong(key) in 1..Int.MAX_VALUE.toLong())
            return getInt(key)
        }

        fun parse(text: String): UpdateManifest {
            val root = JSONObject(text)
            require(root.positive("schemaVersion") == 1)
            val app = with(root.getJSONObject("android")) {
                Release(positive("versionCode").toLong(), getString("versionName").also { require(it.isNotBlank()) },
                    positive("minSupportedVersionCode").toLong(), getBoolean("forceUpdate"),
                    getString("publishedAt"), optString("notes"), positive("size").toLong(),
                    https(getString("releasePageUrl")), asset())
            }
            val rules = with(root.getJSONObject("rules")) {
                RuleRelease(positive("version"), positive("schemaVersion"), positive("minAppVersionCode").toLong(),
                    getString("updatedAt"), positive("count"), optString("notes"), asset())
            }
            return UpdateManifest(root.urls("mirrors").map(::prefix), app, rules)
        }
    }
}
