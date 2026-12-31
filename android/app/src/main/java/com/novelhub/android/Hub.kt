package com.novelhub.android

import android.app.Application
import com.novelhub.android.update.ApkUpdater
import com.novelhub.android.update.UpdateController
import com.novelhub.android.update.RulesUpdater
import com.novelhub.android.update.AppVersion
import com.novelhub.android.bridge.AndroidBridge
import com.novelhub.android.core.TomatoCoreRunner
import com.novelhub.android.storage.DownloadLog
import com.novelhub.engine.OtherBooksEngine
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class Hub : Application() {
    internal lateinit var apkUpdater: ApkUpdater
        private set
    override fun onCreate() {
        super.onCreate()
        apkUpdater = ApkUpdater(this)
    }

    internal val updates by lazy { UpdateController(this) }
    val core by lazy { TomatoCoreRunner(this) }
    @Volatile var downloading = false
    @Volatile var monitoringTomato = false
    @Volatile var monitoringOther = false
    @Volatile var finishing = false
    @Volatile var appInForeground = false
    @Volatile var diagnostics = JSONObject()
    val commands = Executors.newSingleThreadExecutor()
    @Volatile var bridge: AndroidBridge? = null
    val otherFolder by lazy { File(filesDir, "books/其他小说") }
    internal val logs by lazy { DownloadLog(this) }
    @Volatile private var engineRef: OtherBooksEngine? = null
    internal val rules by lazy {
        RulesUpdater(filesDir, AppVersion.read(this).code) { name ->
            assets.open("rules/$name").use { it.readBytes() }
        }
    }
    val engine by lazy {
        OtherBooksEngine(rules.active.text,
            otherFolder, File(cacheDir, "chapters"), File(filesDir, "queue.json"),
            { message -> bridge?.emit(message) },
            log = { id, line ->
                if (id == OtherBooksEngine.SEARCH_LOG_ID) logs.search(line)
                else logs.jobEvent(id, line, "其他小说")
            }).also { engineRef = it }
    }

    fun hasRunningOther(): Boolean = engineRef?.running() != null

    fun dispatch(message: String) {
        commands.execute {
            runCatching { engine.handle(JSONObject(message)) }.onFailure {
                bridge?.emit(JSONObject().put("type", "error").put("data", "书源加载失败"))
            }
        }
    }
}
