package com.novelhub.android.update

import com.novelhub.android.MainActivity
import java.security.DigestInputStream
import java.security.MessageDigest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import com.novelhub.android.Hub
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.Executors

internal data class ApkSpec(val code: Long, val size: Long, val hash: String) {
    constructor(release: Release) : this(release.code, release.size, release.asset.sha256)

    fun verify(file: File, current: AppVersion, samePackage: Boolean, archiveCode: Long, sameSigners: Boolean) {
        require(!current.debug && file.isFile && file.length() == size && size > 0)
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), digest).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (input.read(buffer) >= 0) Unit
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == hash)
        require(samePackage && archiveCode == code && code > current.code && sameSigners)
    }
}

@Suppress("DEPRECATION")
internal class ApkUpdater(private val hub: Hub) {
    private val pm = hub.packageManager
    private val directory = File(hub.cacheDir, "updates")
    private val prefs = hub.getSharedPreferences("pendingInstall", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor()
    private val current = AppVersion.read(hub)
    private val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    private fun apk(code: Long) = File(directory, "novelhub-$code.apk")

    private val cleanup = worker.submit {
        directory.listFiles().orEmpty().forEach { file ->
            if (file.name == "checking.apk" || file.extension == "part" || file.extension == "apk" &&
                (runCatching { pm.getPackageArchiveInfo(file.path, 0)?.code }.getOrNull() ?: 0) <= current.code) {
                file.delete()
            }
        }
    }

    private fun signers(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28)
        info.signingInfo?.apkContentsSigners.orEmpty().toSet() else info.signatures.orEmpty().toSet()

    private fun verify(file: File, spec: ApkSpec) {
        val info = requireNotNull(pm.getPackageArchiveInfo(file.path, flags))
        val local = signers(pm.getPackageInfo(hub.packageName, flags))
        spec.verify(file, current, info.packageName == hub.packageName, info.code,
            local.isNotEmpty() && signers(info) == local)
    }

    fun download(http: UpdateHttp, release: Release, urls: List<Endpoint>, progress: Progress): Endpoint {
        cleanup.get()
        require(release.available(current))
        val part = File(directory, "novelhub.part")
        // Some package parsers expect an .apk extension even for archive inspection.
        val checking = File(directory, "checking.apk")
        try {
            val result = http.downloadFile(urls, part, release.size, release.asset.sha256, progress) {
                Files.move(it.toPath(), checking.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                verify(checking, ApkSpec(release))
            }
            http.ensureActive()
            Files.move(checking.toPath(), apk(release.code).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return result.source
        } finally {
            checking.delete()
            part.delete()
        }
    }

    fun install(activity: MainActivity, spec: ApkSpec) {
        if (!pm.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity).setTitle("允许安装更新")
                .setMessage("请在系统设置中允许 NovelHub 安装应用。返回后将继续验证安装包。")
                .setNegativeButton("取消", null).setPositiveButton("打开设置") { _, _ ->
                    prefs.edit().putLong("code", spec.code).putLong("size", spec.size).putString("hash", spec.hash).apply()
                    runCatching {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${hub.packageName}")))
                    }.onFailure {
                        prefs.edit().clear().apply()
                        notify("无法打开安装权限设置，可使用浏览器下载")
                    }
                }.show()
            return
        }
        worker.execute {
            val file = apk(spec.code)
            val valid = runCatching { verify(file, spec) }.isSuccess
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || !activity.resumed) return@runOnUiThread
                if (!valid) {
                    notify("安装包校验失败，请重新下载")
                    return@runOnUiThread
                }
                if (hub.downloading || hub.hasRunningOther()) {
                    AlertDialog.Builder(activity).setTitle("要中断下载吗？")
                        .setMessage("当前有下载任务正在运行，覆盖安装将中断任务。")
                        .setNegativeButton("稍后", null).setPositiveButton("继续安装") { _, _ -> launch(activity, file) }.show()
                } else launch(activity, file)
            }
        }
    }

    fun resume(activity: MainActivity) {
        if (!prefs.contains("code")) return
        val spec = ApkSpec(prefs.getLong("code", 0), prefs.getLong("size", 0), prefs.getString("hash", "").orEmpty())
        prefs.edit().clear().apply()
        if (spec.code <= current.code) return
        if (pm.canRequestPackageInstalls()) install(activity, spec) else notify("未授权安装，可稍后重试")
    }

    private fun launch(activity: MainActivity, file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(hub, "${hub.packageName}.books", file)
            activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { notify("无法启动系统安装器，请使用浏览器下载") }
    }

    private fun notify(text: String) = Toast.makeText(hub, text, Toast.LENGTH_LONG).show()
}
