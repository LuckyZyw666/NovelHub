package com.novelhub.android.service

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.novelhub.android.Hub
import com.novelhub.android.MainActivity
import com.novelhub.android.storage.BookStore
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DownloadForegroundService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 100
        private const val DONE_NOTIFICATION_ID = 101
        private const val MAX_IDLE_TICKS = 5
        private const val TIMEOUT_NOTIFICATION_ID = 102
        private const val ROLLING_WINDOW_MS = 60_000L
        private const val SCREEN_ON_NOTIFY_INTERVAL_MS = 1000L
        private const val SCREEN_OFF_NOTIFY_INTERVAL_MS = 2500L
    }

    private val hub get() = application as Hub
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val exporter = Executors.newSingleThreadExecutor()
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private val locks by lazy { DownloadLocks(applicationContext) { hub.logs.system(it) } }
    @Volatile private var lastStart = 0
    @Volatile private var tomato = false
    @Volatile private var other = false
    @Volatile private var idle = 0
    @Volatile private var stopped = false
    private var foreground = false
    private val polling = TomatoPolling()
    private var tomatoHadDone = false
    private var tomatoError = false
    @Volatile private var exporting = false
    @Volatile private var exportError = false
    @Volatile private var published = 0
    private var lastNotificationKey = ""
    private var lastNotifyMs = 0L
    private var lastNotifyId = ""
    private var lastNotifyPct = -1
    private var lastNotifyIndeterminate = true
    private var metricJobId = ""
    private var metricLastDone = 0
    private var lastLogJobId = ""
    private var lastLogMs = 0L
    private var lastLogDetail = ""
    private val metricSamples = ArrayDeque<Pair<Long, Int>>()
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
        ongoing: Boolean = job != null,
        timeout: Boolean = false
    ): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val builder = Notification.Builder(this, "downloads")
            .setSmallIcon(if (timeout) android.R.drawable.stat_notify_error
                else if (ongoing || job != null) android.R.drawable.stat_sys_download
                else android.R.drawable.stat_sys_download_done)
            .setAutoCancel(!ongoing)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(if (timeout) Notification.CATEGORY_ERROR else Notification.CATEGORY_PROGRESS)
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
        if (stopped) return
        val key = "$title|$text|${job?.id}|${job?.done}|${job?.total}|${job?.indeterminate}|$ongoing"
        if (key == lastNotificationKey) {
            unchangedTicks++
            return
        }
        val now = System.currentTimeMillis()
        val jobId = job?.id.orEmpty()
        val pct = if (job != null && job.total > 0) (job.done * 100 / job.total).coerceIn(0, 100) else -1
        val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(true)
        val minInterval = if (screenOn) SCREEN_ON_NOTIFY_INTERVAL_MS else SCREEN_OFF_NOTIFY_INTERVAL_MS
        val sameJob = jobId.isNotEmpty() && jobId == lastNotifyId && job?.indeterminate == lastNotifyIndeterminate
        if (sameJob && !job!!.indeterminate && pct < 100 && lastNotifyPct >= 0 &&
            kotlin.math.abs(pct - lastNotifyPct) < 2 && (now - lastNotifyMs) < minInterval) {
            unchangedTicks++
            return
        }
        unchangedTicks = 0
        lastNotificationKey = key
        lastNotifyMs = now
        lastNotifyId = jobId
        lastNotifyPct = pct
        lastNotifyIndeterminate = job?.indeterminate ?: true
        manager.notify(NOTIFICATION_ID, notification(title, text, job, ongoing))
    }

    private fun recordDiagnostics(job: Progress?, waitingForCore: Boolean) {
        val now = System.currentTimeMillis()
        if (job != null) {
            if (job.id != metricJobId) {
                metricJobId = job.id
                metricLastDone = job.done
                metricSamples.clear()
            } else if (job.done > metricLastDone) {
                metricSamples.addLast(now to (job.done - metricLastDone))
                metricLastDone = job.done
            }
        } else {
            metricJobId = ""
            metricLastDone = 0
            metricSamples.clear()
        }
        while (metricSamples.isNotEmpty() && now - metricSamples.first().first > ROLLING_WINDOW_MS) {
            metricSamples.removeFirst()
        }
        val delta = metricSamples.sumOf { it.second }
        val spanMs = if (metricSamples.size >= 2) (now - metricSamples.first().first).coerceAtLeast(10_000L) else ROLLING_WINDOW_MS
        val ratePerMin = if (delta > 0) Math.round(delta * 60_0000.0 / spanMs) / 10.0 else 0.0
        val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(true)
        val idleMode = runCatching { powerManager.isDeviceIdleMode }.getOrDefault(false)
        val powerSave = runCatching { powerManager.isPowerSaveMode }.getOrDefault(false)
        val unrestricted = runCatching { powerManager.isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        val engine = when {
            job?.id?.startsWith("t:") == true -> "tomato"
            job != null -> "other"
            exporting -> "export"
            else -> "idle"
        }
        hub.diagnostics = JSONObject()
            .put("active", job != null || exporting || waitingForCore)
            .put("engine", engine)
            .put("title", job?.title.orEmpty())
            .put("done", job?.done ?: 0)
            .put("total", job?.total ?: 0)
            .put("ratePerMin", ratePerMin)
            .put("screenOn", screenOn)
            .put("doze", idleMode)
            .put("powerSave", powerSave)
            .put("batteryUnrestricted", unrestricted)
            .put("waitingForCore", waitingForCore)
            .put("updatedAt", now)
        if (job != null) {
            val engineLabel = if (job.id.startsWith("t:")) "番茄小说" else "其他小说"
            val isNewJob = job.id != lastLogJobId
            if (isNewJob) {
                if (lastLogJobId.isNotEmpty()) hub.logs.endJob(lastLogJobId, "已切换或结束")
                lastLogJobId = job.id
                lastLogMs = 0L
                lastLogDetail = ""
                hub.logs.startJob(job.id, engineLabel, job.title,
                    "屏幕=${if (screenOn) "亮" else "息"} Doze=$idleMode 省电=$powerSave 豁免=$unrestricted")
            }
            val stageChanged = job.detail != lastLogDetail && (job.detail.contains("保存") || job.detail.contains("合并") || job.detail.contains("排队"))
            if (isNewJob || stageChanged || waitingForCore && (now - lastLogMs) >= 15_000L || (now - lastLogMs) >= 15_000L) {
                lastLogMs = now
                lastLogDetail = job.detail
                val speedText = if (ratePerMin > 0) "${ratePerMin}章/分" else "计算中"
                hub.logs.jobEvent(job.id,
                    "进度 ${job.done}/${job.total} (${job.detail}) | 速度=$speedText | 屏幕=${if (screenOn) "亮" else "息"} Doze=$idleMode 省电=$powerSave 等待核心=$waitingForCore",
                    engineLabel, job.title)
            }
        } else if (lastLogJobId.isNotEmpty() && !waitingForCore) {
            hub.logs.endJob(lastLogJobId, "前台监控已结束")
            lastLogJobId = ""
            lastLogMs = 0L
            lastLogDetail = ""
        }
    }

    private fun nextPollDelayMs(): Long {
        if (exporting) return 1500L
        polling.retryDelayMs?.let { return it }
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

    private fun syncLocks(startId: Int, active: Boolean) {
        val pendingExport = exporting || other || (tomato && tomatoHadDone)
        main.post {
            if (!stopped && lastStart == startId) locks.setActive(active, pendingExport)
        }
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
        locks.start()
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
                locks.setActive(true)
                worker.execute {
                    polling.reset()
                    tomatoError = false
                }
            }
            "other" -> {
                other = true
                hub.monitoringOther = true
                idle = 0
                unchangedTicks = 0
                locks.setActive(true)
            }
            "cancel" -> {
                val id = intent.getStringExtra("id")
                // A slow jobs poll must not block notification actions.
                if (id != null) hub.commands.execute { cancelJob(id) }
            }
        }
        return START_NOT_STICKY
    }

    private fun pollTomato(): Pair<Progress?, Boolean> {
        val items = hub.core.api("/api/jobs", background = true).getJSONArray("items")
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
        var waitingForCore = false
        if (tomato) {
            try {
                val (job, hasDone) = pollTomato()
                polling.reset()
                tomatoError = false
                if (hasDone) tomatoHadDone = true
                current = job
            } catch (_: Exception) {
                if (stopped || stopId != lastStart) return
                waitingForCore = polling.shouldRetry(hub.core.alive)
                if (!waitingForCore) {
                    tomatoError = true
                    tomato = false
                    hub.monitoringTomato = false
                }
            }
        }
        if (stopped || stopId != lastStart) return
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
        recordDiagnostics(current, waitingForCore)
        syncLocks(stopId, current != null || waitingForCore)
        if (current != null) {
            idle = 0
            val detail = if (waitingForCore) "${current.detail} · 等待番茄核心响应" else current.detail
            updateNotification(current.title, detail, current)
            return
        }
        if (waitingForCore) {
            idle = 0
            updateNotification("等待番茄核心响应", "正在保持后台下载", null, ongoing = true)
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
                if (exportOther) {
                    val files = hub.engine.consumeCompletedFiles()
                    if (files.isNotEmpty()) files.forEach { publishSingle(it) }
                    else publish(hub.otherFolder)
                }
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

    private fun publishSingle(file: File) {
        val t0 = System.nanoTime()
        runCatching {
            val result = BookStore.publishFile(this, hub.otherFolder, file)
            published += result.exported
            if (result.failed > 0) exportError = true
            hub.logs.system("导出单文件 ${file.name}: 成功=${result.exported} 失败=${result.failed} 耗时=${(System.nanoTime() - t0) / 1_000_000L}ms")
        }.onFailure {
            exportError = true
            hub.logs.system("导出单文件异常 ${file.name}: ${it.message}")
        }
    }

    private fun publish(folder: File) {
        val t0 = System.nanoTime()
        runCatching {
            val result = BookStore.publishAll(this, folder)
            published += result.exported
            if (result.failed > 0) exportError = true
            hub.logs.system("扫描导出 ${folder.name}: 成功=${result.exported} 失败=${result.failed} 耗时=${(System.nanoTime() - t0) / 1_000_000L}ms")
        }.onFailure {
            exportError = true
            hub.logs.system("扫描导出异常 ${folder.name}: ${it.message}")
        }
    }

    private fun finish(text: String, stopId: Int) {
        if (stopped || !stopSelfResult(stopId)) return
        stopped = true
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
            manager.notify(DONE_NOTIFICATION_ID, notification(text))
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopped = true
        hub.logs.system("前台服务触发系统时长上限 onTimeout(type=$fgsType)")
        if (lastLogJobId.isNotEmpty()) hub.logs.endJob(lastLogJobId, "达到系统后台下载时限，已停止")
        locks.close()
        stopSelf()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            manager.areNotificationsEnabled() && manager.getNotificationChannel("downloads")?.importance != NotificationManager.IMPORTANCE_NONE) {
            manager.notify(TIMEOUT_NOTIFICATION_ID, notification("已达到系统后台下载时限",
                "点此打开 NovelHub，检查并恢复未完成的任务", timeout = true))
        } else {
            getSharedPreferences("hub", MODE_PRIVATE).edit().putBoolean("downloadTimedOut", true).apply()
        }
    }

    override fun onDestroy() {
        stopped = true
        worker.shutdownNow()
        exporter.shutdown()
        locks.close()
        foreground = false
        hub.downloading = false
        hub.monitoringTomato = false
        hub.monitoringOther = false
        recordDiagnostics(null, false)
        if (hub.bridge == null && hub.finishing) hub.commands.execute { hub.core.close() }
        super.onDestroy()
    }
}
