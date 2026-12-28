package com.novelhub.android.service

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import com.novelhub.android.Hub
import com.novelhub.android.MainActivity
import com.novelhub.android.storage.BookStore
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DownloadForegroundService : Service() {
    private val hub get() = application as Hub
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private lateinit var lock: PowerManager.WakeLock
    private var lastStart = 0
    private var idle = 0
    private var failures = 0
    private var tomato = false
    private var other = false
    private var lastTomato = ""
    private var error = false
    private var published = 0

    override fun onBind(intent: Intent?) = null

    private data class Progress(val id: String, val title: String, val done: Int, val total: Int)

    private fun notification(text: String, job: Progress? = null): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val builder = Notification.Builder(this, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(text).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags))
        if (job != null) {
            val cancel = Intent(this, javaClass).setAction("cancel").putExtra("id", job.id)
            builder.setOngoing(true).setProgress(job.total, job.done, job.total == 0)
                .addAction(Notification.Action.Builder(null, "取消",
                    PendingIntent.getService(this, job.id.hashCode(), cancel, flags)).build())
        }
        return builder.build()
    }

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel("downloads", "书籍下载", NotificationManager.IMPORTANCE_LOW))
        startForeground(100, notification("正在准备下载"))
        hub.downloading = true
        lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelHub:download")
        lock.acquire(TimeUnit.HOURS.toMillis(6))
        worker.scheduleWithFixedDelay({
            try {
                poll()
                failures = 0
            } catch (_: Exception) {
                if (++failures >= 6) {
                    error = true
                    tomato = false
                    if (hub.engine.running() == null) finish("无法读取下载进度，请打开书库检查")
                }
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        worker.execute {
            lastStart = startId
            idle = 0
            when (intent?.action) {
                "tomato" -> tomato = true
                "other" -> other = true
                "cancel" -> runCatching {
                    val id = intent.getStringExtra("id") ?: return@runCatching
                    if (id.startsWith("t:")) hub.core.api("/api/jobs/" + id.drop(2).toLong() + "/cancel", true)
                    else hub.engine.handle(JSONObject().put("action", "cancel").put("id", id))
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun poll() {
        if (lastStart == 0) return
        var current: Progress? = null
        if (tomato) {
            val items = hub.core.api("/api/jobs").getJSONArray("items")
            var newest = -1L
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val state = item.getString("state")
                val id = item.getLong("id")
                if (id > newest) { newest = id; lastTomato = state }
                if (state == "running" || state == "queued") {
                    val p = item.optJSONObject("progress")
                    current = Progress("t:$id", if (item.isNull("title")) item.getString("book_id") else item.getString("title"),
                        p?.optInt("saved_chapters") ?: 0, p?.optInt("chapter_total") ?: 0)
                }
            }
        }
        if (other && current == null) hub.engine.running()?.let {
            current = Progress(it.getString("id"), it.getString("title"), it.optInt("done"),
                it.getInt("end") - it.getInt("start") + 1)
        }
        current?.let {
            idle = 0
            val detail = if (it.total == 0) "准备中" else "${it.done}/${it.total} 章"
            startForeground(100, notification(it.title + " · " + detail, it))
            return
        }
        if (++idle < 2) return
        if (tomato && lastTomato == "done") publish(hub.core.books)
        if (other) publish(hub.otherFolder)
        finish(when {
            error -> "导出异常，请在应用书库中查看"
            published > 0 -> "下载完成，已保存 $published 个文件到 Download/NovelHub"
            else -> "任务已结束，点击查看书库"
        })
    }

    private fun publish(folder: java.io.File) {
        runCatching { published += BookStore.publish(this, folder) }.onFailure { error = true }
    }

    private fun finish(text: String) {
        if (!stopSelfResult(lastStart)) return
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
            manager.notify(101, notification(text))
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        if (lock.isHeld) lock.release()
        hub.downloading = false
        if (hub.bridge == null && hub.finishing) hub.commands.execute { hub.core.close() }
        super.onDestroy()
    }
}
