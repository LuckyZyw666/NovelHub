package com.novelhub.android.storage

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal object LogPolicy {
    private val NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.log$")
    private val SECRET_REGEX = Regex("(x-tomato-password[\"']?\\s*[:=]\\s*|password[\"']?\\s*[:=]\\s*[\"']?|tomato_session=)[^\\s,;\"'}]+", RegexOption.IGNORE_CASE)

    fun isSafeName(name: String): Boolean =
        NAME_REGEX.matches(name) && !name.contains("..")

    fun sanitize(text: String, maxLen: Int = 500): String =
        SECRET_REGEX.replace(text, "$1***").replace('\n', ' ').replace('\r', ' ').take(maxLen)

    fun slug(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9\\u4e00-\\u9fa5_-]+"), "_").trim('_').take(24)
        return cleaned.ifBlank { "task" }
    }

    fun safeFileName(prefix: String, id: String, stamp: String): String {
        val shortId = id.replace(Regex("[^A-Za-z0-9_-]"), "").take(16).ifBlank { "job" }
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { "dl" }
        return "${stamp}_${safePrefix}_${shortId}.log"
    }

    fun truncateTail(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else "…（前部日志已省略）\n" + text.takeLast(maxChars)
}

class DownloadLog(private val context: Context) {
    companion object {
        private const val MAX_FILES = 30
        private const val MAX_FILE_BYTES = 256L * 1024L
        private const val MAX_PREVIEW_CHARS = 120_000
    }

    private val dir = File(context.filesDir, "logs")
    private val lock = Any()
    private val jobFiles = ConcurrentHashMap<String, File>()
    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    }
    private val stampFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
    }
    private val listFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    }

    private fun ensureDir(): File {
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun deviceHeader(engine: String, title: String): String {
        val pkg = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val version = if (pkg != null) "${pkg.versionName} (${if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else @Suppress("DEPRECATION") pkg.versionCode})" else "unknown"
        return buildString {
            appendLine("=== NovelHub 下载日志 ===")
            appendLine("应用版本: $version")
            appendLine("设备系统: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("下载引擎: $engine")
            if (title.isNotBlank()) appendLine("任务名称: ${LogPolicy.sanitize(title, 120)}")
            appendLine("创建时间: ${timeFmt.get()!!.format(Date())}")
            appendLine("=========================")
        }
    }

    private fun pruneLocked() {
        val files = dir.listFiles().orEmpty()
            .filter { it.isFile && LogPolicy.isSafeName(it.name) }
            .sortedByDescending { it.lastModified() }
        if (files.size <= MAX_FILES) return
        val activePaths = jobFiles.values.map { it.path }.toSet()
        files.drop(MAX_FILES).forEach { file ->
            if (file.path !in activePaths && file.name != "system.log" && file.name != "search.log") file.delete()
        }
    }

    private fun appendTo(file: File, line: String, headerProvider: (() -> String)? = null) {
        val ts = timeFmt.get()!!.format(Date())
        val formatted = "[$ts] ${LogPolicy.sanitize(line)}\n"
        synchronized(lock) {
            runCatching {
                ensureDir()
                val isNew = !file.exists() || file.length() == 0L
                if (!isNew && file.length() >= MAX_FILE_BYTES) {
                    val kept = file.readText(Charsets.UTF_8).takeLast((MAX_FILE_BYTES / 2).toInt())
                    file.writeText("…（日志文件超出 256 KB，已滚动保留后半段）\n$kept", Charsets.UTF_8)
                }
                if (isNew && headerProvider != null) {
                    file.appendText(headerProvider(), Charsets.UTF_8)
                }
                file.appendText(formatted, Charsets.UTF_8)
            }
        }
    }

    fun startJob(jobId: String, engine: String, title: String, detail: String = ""): File {
        val existing = jobFiles[jobId]
        if (existing != null) return existing
        val prefix = when {
            engine.contains("番茄") -> "tomato"
            engine.contains("阅读") -> "reader"
            else -> "other"
        }
        val stamp = stampFmt.get()!!.format(Date())
        val file = File(ensureDir(), LogPolicy.safeFileName(prefix, jobId, stamp))
        jobFiles[jobId] = file
        synchronized(lock) { pruneLocked() }
        appendTo(file, "任务开始${if (detail.isNotBlank()) " · $detail" else ""}") {
            deviceHeader(engine, title)
        }
        return file
    }

    fun jobEvent(jobId: String, line: String, engine: String = "下载任务", title: String = "") {
        val file = jobFiles[jobId] ?: startJob(jobId, engine, title)
        appendTo(file, line) { deviceHeader(engine, title) }
    }

    fun endJob(jobId: String, summary: String) {
        val file = jobFiles.remove(jobId) ?: return
        appendTo(file, "任务结束 · $summary")
    }

    fun system(line: String) {
        val file = File(ensureDir(), "system.log")
        appendTo(file, line) { deviceHeader("系统 / 后台服务", "运行环境日志") }
        // Mirror major environment changes into every currently active download log.
        if (jobFiles.isNotEmpty()) {
            jobFiles.values.distinct().forEach { appendTo(it, "[环境] $line") }
        }
    }

    fun search(line: String) {
        val file = File(ensureDir(), "search.log")
        appendTo(file, line) { deviceHeader("搜索 / 预览 / 测活", "搜索与测活日志") }
    }

    fun list(): JSONArray {
        val result = JSONArray()
        val files = synchronized(lock) {
            ensureDir().listFiles().orEmpty()
                .filter { it.isFile && LogPolicy.isSafeName(it.name) && it.length() > 0L }
                .sortedByDescending { it.lastModified() }
        }
        files.forEach { file ->
            val label = runCatching {
                file.useLines(Charsets.UTF_8) { lines ->
                    lines.firstOrNull { it.startsWith("任务名称:") }?.removePrefix("任务名称:")?.trim()
                }
            }.getOrNull().orEmpty().ifBlank { file.name }
            result.put(JSONObject()
                .put("name", file.name)
                .put("label", label)
                .put("bytes", file.length())
                .put("time", listFmt.get()!!.format(Date(file.lastModified()))))
        }
        return result
    }

    private fun resolve(name: String): File {
        require(LogPolicy.isSafeName(name)) { "非法日志文件名" }
        val file = File(ensureDir(), name).canonicalFile
        require(file.path.startsWith(dir.canonicalPath + File.separator) && file.isFile) { "日志文件不存在" }
        return file
    }

    fun read(name: String): String {
        val file = resolve(name)
        return LogPolicy.truncateTail(file.readText(Charsets.UTF_8), MAX_PREVIEW_CHARS)
    }

    fun export(name: String): String {
        val file = resolve(name)
        if (Build.VERSION.SDK_INT < 29) {
            return "当前系统版本不支持直接写入 Download，请使用「分享」导出"
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NovelHub/日志/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out ->
                file.inputStream().buffered(16 * 1024).use { it.copyTo(out, 16 * 1024) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            return "已导出到 Download/NovelHub/日志/${file.name}"
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    fun share(activity: Activity, name: String) {
        val file = resolve(name)
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".books", file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
        intent.clipData = ClipData.newRawUri(file.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(intent, "分享下载日志"))
    }

    fun clear() {
        synchronized(lock) {
            val activePaths = jobFiles.values.map { it.path }.toSet()
            ensureDir().listFiles().orEmpty()
                .filter { it.isFile && LogPolicy.isSafeName(it.name) && it.path !in activePaths }
                .forEach { it.delete() }
        }
    }
}
