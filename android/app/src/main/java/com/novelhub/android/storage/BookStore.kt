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
import java.io.File

object BookStore {
    data class PublishResult(val exported: Int, val failed: Int)

    private val types = mapOf("txt" to "text/plain", "epub" to "application/epub+zip",
        "pdf" to "application/pdf", "mp3" to "audio/mpeg", "wav" to "audio/wav")

    fun open(activity: Activity, folder: File, relative: String, share: Boolean) {
        val file = File(folder, relative).canonicalFile
        require(file.path.startsWith(folder.canonicalPath + File.separator) && file.isFile)
        val type = types[file.extension.lowercase()] ?: error("暂不支持该文件类型")
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".books", file)
        val intent = if (share) Intent(Intent.ACTION_SEND).setType(type)
            .putExtra(Intent.EXTRA_STREAM, uri) else Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        intent.clipData = ClipData.newRawUri(file.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(intent, if (share) "分享书籍" else "选择阅读器"))
    }

    // Publish only finished files. The private original remains available for offline reading.
    fun publish(context: Context, folder: File): Int = publishAll(context, folder).exported

    fun publishFile(context: Context, folder: File, file: File): PublishResult {
        if (Build.VERSION.SDK_INT < 29) return PublishResult(0, 0)
        val mime = types[file.extension.lowercase()] ?: return PublishResult(0, 0)
        if (!file.isFile || file.length() == 0L || file.canonicalFile != file) return PublishResult(0, 0)
        val resolver = context.contentResolver
        val records = context.getSharedPreferences("exports", Context.MODE_PRIVATE)
        val stamp = "${file.length()}-${file.lastModified()}"
        if (records.getString(file.path, null) == stamp) return PublishResult(0, 0)
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/NovelHub/" + folder.name + "/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { out -> file.inputStream().buffered(64 * 1024).use { it.copyTo(out, 64 * 1024) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                check(resolver.update(uri, values, null, null) == 1)
                records.edit().putString(file.path, stamp).apply()
                PublishResult(1, 0)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } catch (_: Exception) {
            PublishResult(0, 1)
        }
    }

    fun publishAll(context: Context, folder: File): PublishResult {
        if (Build.VERSION.SDK_INT < 29) return PublishResult(0, 0)
        var count = 0
        var failed = 0
        folder.walkTopDown().onEnter { !it.name.startsWith(".") && it.canonicalFile == it }.forEach { file ->
            val result = publishFile(context, folder, file)
            count += result.exported
            failed += result.failed
        }
        return PublishResult(count, failed)
    }
}
