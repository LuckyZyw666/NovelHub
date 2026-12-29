package com.novelhub.android.update

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.novelhub.android.Hub
import com.novelhub.android.MainActivity
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

/** Serialized update operations survive WebView recreation without holding an Activity. */
internal class UpdateController(private val hub: Hub) {
    private val worker = Executors.newSingleThreadExecutor()
    private val settings = UpdateConfig(hub)
    private val app = AppVersion.read(hub)
    @Volatile private var automatic: UpdateHttp? = null
    @Volatile private var operation: UpdateHttp? = null
    @Volatile private var manifest: UpdateManifest? = null
    @Volatile private var ready: ApkSpec? = null
    private var diagnostic = ""
    private var message = ""
    private var phase = ""
    private var bytes = 0L
    private var source = ""
    private var notified = 0L

    fun receive(activity: MainActivity, command: String) {
        if (command != "update:status") automatic?.cancel()
        when (command) {
            "update:cancel" -> operation?.cancel()
            "update:install" -> ready?.let { hub.apkUpdater.install(activity, it) }
            "update:browser" -> {
                val page = manifest?.android?.page?.takeIf { it.startsWith("$RELEASES/tag/") } ?: "$RELEASES/latest"
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page))) }
                    .onFailure { Toast.makeText(hub, "无法打开浏览器", Toast.LENGTH_SHORT).show() }
            }
            else -> worker.execute { handle(command) }
        }
    }

    private fun status(show: Boolean = false) {
        val active = hub.rules.active
        val data = JSONObject().put("name", app.name).put("code", app.code).put("debug", app.debug)
            .put("auto", settings.autoCheck).put("mirror", settings.customMirrorPrefix)
            .put("diagnostic", diagnostic).put("message", message).put("phase", phase)
            .put("remote", active.remote).put("version", active.version).put("count", active.count)
            .put("bytes", bytes).put("source", source).put("show", show)
        manifest?.let { latest ->
            val rule = latest.rules
            if (rule.version > active.version) {
                data.put("ruleUpdate", rule.version).put("compatible", hub.rules.compatible(rule))
                    .put("ruleNotes", rule.notes)
            }
            val release = latest.android
            if (release.available(app)) {
                data.put("release", JSONObject().put("name", release.name).put("size", release.size)
                    .put("date", release.date).put("notes", release.notes).put("required", release.required(app))
                    .put("ready", ready == ApkSpec(release)).put("ignored", ignored(release)))
            }
        }
        hub.bridge?.emit(JSONObject().put("type", "update").put("data", data))
    }

    private fun ignored(release: Release) = !release.required(app) && settings.ignoredVersionCode == release.code

    private fun fetch(http: UpdateHttp, applyRules: Boolean = false): UpdateManifest {
        settings.lastCheckMs = System.currentTimeMillis()
        val result = if (applyRules) http.fetchRulesManifest(settings.manifests()) else http.fetchManifest(settings.manifests())
        diagnostic = result.report
        settings.remember(result.source)
        manifest = result.value
        if (ready != ApkSpec(result.value.android)) ready = null
        return result.value
    }

    private fun urls(asset: Asset, latest: UpdateManifest) =
        settings.resolver().urls(asset.url, asset.mirrors, latest.mirrors)

    private fun handle(command: String) {
        val silent = command == "update:status"
        if (silent) {
            status()
            val age = System.currentTimeMillis() - settings.lastCheckMs
            if (!settings.autoCheck || age in 0 until 12 * 60 * 60 * 1000L) return
        }
        val http = UpdateHttp()
        if (silent) automatic = http
        operation = http
        var show = false
        message = ""
        fun start(value: String) {
            phase = value
            status()
        }
        try {
            when {
                silent || command == "update:check" || command == "rules:check" -> {
                    if (!silent) start("check")
                    val latest = fetch(http)
                    val release = latest.android
                    val available = release.available(app)
                    show = available && command != "rules:check" &&
                        (!silent || !ignored(release) && notified != release.code)
                    if (show) notified = release.code
                    if (!silent) message = when {
                        command == "rules:check" -> "书源检查完成"
                        app.debug -> "检查完成，测试版不安装正式包"
                        available -> "可更新至 v${release.name}"
                        else -> "当前已是最新版本"
                    }
                }
                command == "update:download" -> {
                    val latest = requireNotNull(manifest)
                    val release = latest.android
                    bytes = 0
                    source = ""
                    ready = null
                    start("download")
                    val used = hub.apkUpdater.download(http, release, urls(release.asset, latest)) { n, via ->
                        bytes = n
                        source = via.label
                        status()
                    }
                    settings.remember(used)
                    ready = ApkSpec(release)
                    message = "校验通过，可以安装"
                }
                command == "update:ignore" -> manifest?.android?.let {
                    if (!it.required(app)) settings.ignoredVersionCode = it.code
                }
                command.startsWith("update:auto:") -> settings.autoCheck = command.endsWith(":true")
                command.startsWith("update:mirror:") -> {
                    settings.customMirrorPrefix = command.substringAfter("update:mirror:")
                    diagnostic = ""
                    message = if (settings.customMirrorPrefix.isBlank()) "已清空自定义镜像" else "已保存镜像"
                }
                command.startsWith("update:test:") -> {
                    val custom = prefix(command.substringAfter("update:test:"))
                    start("test")
                    diagnostic = MirrorResolver(custom).urls(MANIFEST, mirrors = manifest?.mirrors.orEmpty())
                        .joinToString("\n") { endpoint ->
                            try { http.fetchManifest(listOf(endpoint)).report }
                            catch (e: IOException) { e.message.orEmpty() }
                        }
                    message = "连接测试完成"
                }
                command == "rules:reset" -> {
                    start("rules")
                    hub.rules.reset(hub.engine)
                    message = "已恢复内置规则"
                }
                command == "rules:update" || command == "rules:update:force" -> {
                    start("rules")
                    val latest = fetch(http, applyRules = true)
                    val rule = latest.rules
                    val force = command.endsWith(":force")
                    message = when {
                        !hub.rules.compatible(rule) -> "请先升级应用再更新书源"
                        rule.version < hub.rules.active.version -> "已保留更高版本的本地规则"
                        rule.version == hub.rules.active.version && !force -> "书源规则已是最新版本"
                        else -> {
                            val used = hub.rules.update(http, rule, urls(rule.asset, latest), hub.engine, force)
                            settings.remember(used)
                            "书源 v${rule.version} 已生效"
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (!silent) message = when {
                e is CancellationException -> "已取消"
                command.startsWith("update:mirror:") || command.startsWith("update:test:") ->
                    "请输入有效的 HTTPS 镜像前缀，不含账号、查询参数或片段"
                e is IOException -> "更新失败，${e.message}"
                else -> "更新失败，请检查文件和版本信息"
            }
        } finally {
            automatic = null
            phase = ""
            operation = null
            status(show)
        }
    }
}
