package com.novelhub.android.service

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import com.novelhub.android.Hub
import com.novelhub.android.MainActivity
import com.novelhub.android.storage.BookStore
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DownloadForegroundService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 100
        private const val DONE_NOTIFICATION_ID = 101
        private const val MAX_IDLE_TICKS = 5
        private const val MAX_TOMATO_FAILURES = 30
    }

    private val hub get() = application as Hub
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val exporter = Executors.newSingleThreadExecutor()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private lateinit var lock: PowerManager.WakeLock
    @Volatile private var lastStart = 0
    @Volatile private var tomato = false
    @Volatile private var other = false
    @Volatile private var idle = 0
    @Volatile private var stopped = false
    private var foreground = false
    private var tomatoFailures = 0
    private var tomatoHadDone = false
    private var tomatoError = false
    @Volatile private var exporting = false
    @Volatile private var exportError = false
    @Volatile private var published = 0
    private var lastNotificationKey = ""
    @Volatile private var unchangedTicks = 0

    override fun onBind(intent: Intent?) = null

    private data class Progress(
        val id: String,
        val title: String,
        val done: Int,
        val total: Int,
        val indeterminate: Boolean,
        val detail: String
    )

    private fun notification(
        title: String,
        text: String? = null,
        job: Progress? = null,
        ongoing: Boolean = job != null
    ): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val builder = Notification.Builder(this, "downloads")
            .setSmallIcon(if (ongoing || job != null) android.R.drawable.stat_sys_download
                else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags))
        if (!text.isNullOrEmpty()) builder.setContentText(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (ongoing) builder.setOngoing(true)
        if (job != null) {
            val cancel = Intent(this, javaClass).setAction("cancel").putExtra("id", job.id)
            builder.setProgress(job.total, job.done, job.indeterminate)
                .addAction(Notification.Action.Builder(null, "取消",
                    PendingIntent.getService(this, job.id.hashCode(), cancel, flags)).build())
        }
        return builder.build()
    }

    private fun promoteForeground(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        foreground = true
    }

    private fun updateNotification(title: String, text: String, job: Progress?, ongoing: Boolean = job != null) {
        val key = "$title|$text|${job?.id}|${job?.done}|${job?.total}|${job?.indeterminate}|$ongoing"
        if (key == lastNotificationKey) {
            unchangedTicks++
            return
        }
        unchangedTicks = 0
        lastNotificationKey = key
        manager.notify(NOTIFICATION_ID, notification(title, text, job, ongoing))
    }

    private fun nextPollDelayMs(): Long {
        if (exporting) return 1500L
        if (tomatoFailures >= 5) return 2000L
        val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(true)
        return when {
            !screenOn && unchangedTicks >= 2 -> 3000L
            !screenOn -> 2000L
            unchangedTicks > 8 -> 3000L
            unchangedTicks >= 3 -> 2000L
            else -> 1000L
        }
    }

    private fun scheduleNextPoll() {
        if (stopped || worker.isShutdown) return
        runCatching {
            worker.schedule({
                try {
                    poll()
                } catch (_: Exception) {
                    // Keep the foreground service alive across unexpected transient errors.
                } finally {
                    scheduleNextPoll()
                }
            }, nextPollDelayMs(), TimeUnit.MILLISECONDS)
        }
    }

    private fun refreshWakeLock() {
        if (::lock.isInitialized) lock.acquire(TimeUnit.HOURS.toMillis(6))
    }

    private fun cancelJob(id: String) {
        runCatching {
            if (id.startsWith("t:")) hub.core.api("/api/jobs/" + id.drop(2).toLong() + "/cancel", true)
            else hub.engine.handle(JSONObject().put("action", "cancel").put("id", id))
        }
    }

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel("downloads", "书籍下载", NotificationManager.IMPORTANCE_LOW))
        promoteForeground(notification("正在准备下载", ongoing = true))
        hub.downloading = true
        lock = powerManager
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelHub:download").apply {
                setReferenceCounted(false)
            }
        refreshWakeLock()
        scheduleNextPoll()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foreground) promoteForeground(notification("正在准备下载", ongoing = true))
        lastStart = startId
        when (intent?.action) {
            "tomato" -> {
                tomato = true
                hub.monitoringTomato = true
                idle = 0
                unchangedTicks = 0
                refreshWakeLock()
                worker.execute {
                    tomatoFailures = 0
                    tomatoError = false
                }
            }
            "other" -> {
                other = true
                hub.monitoringOther = true
                idle = 0
                unchangedTicks = 0
                refreshWakeLock()
            }
            "cancel" -> {
                val id = intent.getStringExtra("id")
                if (id != null) worker.execute { cancelJob(id) }
            }
        }
        return START_NOT_STICKY
    }

    private fun pollTomato(): Pair<Progress?, Boolean> {
        val items = hub.core.api("/api/jobs").getJSONArray("items")
        var running: Progress? = null
        var queued: Progress? = null
        var activeCount = 0
        var hasDone = false
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val state = item.optString("state")
            if (state == "done") hasDone = true
            if (state == "running" || state == "queued") {
                activeCount++
                val id = item.getLong("id")
                val p = item.optJSONObject("progress")
                val chapterTotal = p?.optInt("chapter_total") ?: 0
                val savedChapters = p?.optInt("saved_chapters") ?: 0
                val groupTotal = p?.optInt("group_total") ?: 0
                val groupDone = p?.optInt("group_done") ?: 0
                val rawTitle = item.optString("title")
                val title = if (item.isNull("title") || rawTitle.isBlank()) item.optString("book_id") else rawTitle
                val progress = when {
                    state == "queued" -> Progress("t:$id", title, 0, 0, true, "排队中")
                    savedChapters > 0 && chapterTotal > 0 -> {
                        val clamped = savedChapters.coerceAtMost(chapterTotal)
                        val detail = if (clamped >= chapterTotal) "正在保存 · $clamped/$chapterTotal 章"
                            else "$clamped/$chapterTotal 章"
                        Progress("t:$id", title, clamped, chapterTotal, false, detail)
                    }
                    groupDone > 0 && groupTotal > 0 -> {
                        val clamped = groupDone.coerceAtMost(groupTotal)
                        Progress("t:$id", title, clamped, groupTotal, false, "抓取中 · $clamped/$groupTotal 组")
                    }
                    chapterTotal > 0 -> Progress("t:$id", title, 0, chapterTotal, true, "准备中 · 共 $chapterTotal 章")
                    else -> Progress("t:$id", title, 0, 0, true, "准备中")
                }
                if (state == "running") running = progress else if (queued == null) queued = progress
            }
        }
        val selected = running ?: queued
        val display = if (selected != null && activeCount > 1) {
            selected.copy(detail = "${selected.detail} · 共 $activeCount 个任务")
        } else selected
        return display to hasDone
    }

    private fun poll() {
        val stopId = lastStart
        if (stopId == 0) return
        var current: Progress? = null
        var tomatoPollFailed = false
        if (tomato) {
            try {
                val (job, hasDone) = pollTomato()
                tomatoFailures = 0
                tomatoError = false
                if (hasDone) tomatoHadDone = true
                current = job
            } catch (_: Exception) {
                tomatoPollFailed = true
                tomatoFailures++
                if (stopId == lastStart && (!hub.core.alive || tomatoFailures >= MAX_TOMATO_FAILURES)) {
                    tomatoError = true
                    tomato = false
                    hub.monitoringTomato = false
                }
            }
        }
        if (current == null) {
            val active = if (other) hub.engine.running() else runCatching {
                if (hub.hasRunningOther()) hub.engine.running() else null
            }.getOrNull()
            if (active != null) {
                other = true
                hub.monitoringOther = true
                val total = (active.getInt("end") - active.getInt("start") + 1).coerceAtLeast(0)
                val done = active.optInt("done").coerceIn(0, total)
                val detail = when {
                    total == 0 -> "准备中"
                    done >= total -> "正在合并 · $done/$total 章"
                    done == 0 -> "准备中 · 0/$total 章"
                    else -> "$done/$total 章"
                }
                current = Progress(active.getString("id"), active.getString("title"), done, total, total == 0, detail)
            }
        }
        if (current != null) {
            idle = 0
            updateNotification(current.title, current.detail, current)
            return
        }
        if (tomatoPollFailed && tomato) {
            idle = 0
            if (tomatoFailures >= 3) {
                updateNotification("正在等待番茄核心响应…", "后台下载仍在保持运行", null, ongoing = true)
            }
            return
        }
        if (exporting) return
        if (stopId != lastStart) return
        if (++idle < MAX_IDLE_TICKS) return
        val exportTomato = tomato && tomatoHadDone
        val exportOther = other
        if (!exportTomato && !exportOther) {
            finish(completionText(), stopId)
            return
        }
        startExport(stopId, exportTomato, exportOther)
    }

    private fun completionText() = when {
        exportError -> "导出异常，请在应用书库中查看"
        tomatoError -> "无法读取番茄下载进度，请打开书库检查"
        published > 0 -> "下载完成，已保存 $published 个文件到 Download/NovelHub"
        else -> "任务已结束，点击查看书库"
    }

    private fun startExport(stopId: Int, exportTomato: Boolean, exportOther: Boolean) {
        exporting = true
        updateNotification("正在导出到 Download/NovelHub…", "完成后即可在系统文件管理器查看", null, ongoing = true)
        exporter.execute {
            try {
                if (exportTomato) publish(hub.core.books)
                if (exportOther) publish(hub.otherFolder)
            } finally {
                exporting = false
                if (!worker.isShutdown) runCatching {
                    worker.execute {
                        if (lastStart == stopId && idle >= MAX_IDLE_TICKS) finish(completionText(), stopId)
                    }
                }
            }
        }
    }

    private fun publish(folder: File) {
        runCatching {
            val result = BookStore.publishAll(this, folder)
            published += result.exported
            if (result.failed > 0) exportError = true
        }.onFailure { exportError = true }
    }

    private fun finish(text: String, stopId: Int) {
        if (!stopSelfResult(stopId)) return
        stopped = true
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
            manager.notify(DONE_NOTIFICATION_ID, notification(text))
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopped = true
        stopSelf()
    }

    override fun onDestroy() {
        stopped = true
        worker.shutdownNow()
        exporter.shutdown()
        if (::lock.isInitialized && lock.isHeld) lock.release()
        foreground = false
        hub.downloading = false
        hub.monitoringTomato = false
        hub.monitoringOther = false
        if (hub.bridge == null && hub.finishing) hub.commands.execute { hub.core.close() }
        super.onDestroy()
    }
}
