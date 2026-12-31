// SPDX-License-Identifier: AGPL-3.0-only
package com.novelhub.engine

import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URI
import org.json.JSONTokener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal fun json(vararg pairs: Pair<String, Any>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }
private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
private fun now() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    .joinToString("") { "%02x".format(it) }

internal fun validateRules(jsonText: String, http: OkHttpClient = Source.client()): List<Source> {
    val parser = JSONTokener(jsonText)
    val array = parser.nextValue()
    require(array is JSONArray && array.length() > 0 && parser.nextClean() == 0.toChar()) { "书源列表无效" }
    val urls = mutableSetOf<String>()
    return array.objects().map { row ->
        require(row.get("name") is String && row.getString("name").isNotBlank() && row.get("url") is String)
        val uri = URI(row.getString("url"))
        require(uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null)
        require(urls.add(uri.toString().toHttpUrl().toString())) { "书源地址重复" }
        Source(row, http)
    }
}

class OtherBooksEngine(
    rules: String, private val folder: File, private val cache: File, private val stateFile: File,
    private val emit: (JSONObject) -> Unit, private val http: OkHttpClient = Source.client(),
    private val log: (String, String) -> Unit = { _, _ -> }
) : AutoCloseable {
    companion object {
        fun validateRulesText(text: String): Int = validateRules(text).size

        private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val TMP_TTL_MS = 60L * 60 * 1000
        private const val ACTIVE_GRACE_MS = 10L * 60 * 1000
        private const val MAX_CACHE_BYTES = 128L * 1024 * 1024
        private val CHECK_NS = TimeUnit.SECONDS.toNanos(6)
        private val SOURCE_CHECK_NS = TimeUnit.SECONDS.toNanos(12)
        private const val MAX_ACTIVE_BOOKS = 2
        private const val AIMD_RAMP_STREAK = 12
        private val HEX_DIR = Regex("^[a-f0-9]{64}$")
        private val CACHE_FILE = Regex("^[a-f0-9]{64}\\.txt(?:\\.\\d+)?(?:\\.tmp)?$")
        private val JOB_ID = Regex("^[a-fA-F0-9-]{8,64}$")
    }

    private data class ChapterAttempt(val number: Int, val attempt: Int)
    private data class QueuedBook(val task: JSONObject, val preview: Book?, val host: String)

    @Volatile private var sources = validateRules(rules, http)
    private val snapshots = File(stateFile.parentFile ?: folder, "queue")
    private val searchSnapshots = File(cache, "previews")
    private val checks = Executors.newFixedThreadPool(5)
    private val pool = Executors.newFixedThreadPool(5)
    private val downloads = Executors.newFixedThreadPool(MAX_ACTIVE_BOOKS)
    private val retryScheduler = Executors.newSingleThreadScheduledExecutor()
    private val downloadPools = ConcurrentHashMap<String, ExecutorService>()
    private val completedFiles = ConcurrentLinkedQueue<File>()
    private val queuedBooks = ArrayDeque<QueuedBook>()
    private val activeHosts = mutableSetOf<String>()
    private val queries = mutableListOf<Future<*>>()
    private data class CheckedEdition(val id: String, val hint: JSONObject)
    private val editions = ConcurrentHashMap<String, CheckedEdition>()
    private val previews = ConcurrentHashMap<String, Book>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val jobs = mutableListOf<JSONObject>()
    private val history = mutableListOf<JSONObject>()
    private val disabled = mutableSetOf<String>()
    private var format = "epub"
    @Volatile private var lookup = 0
    @Volatile private var probing = false
    @Volatile private var loaded = false

    fun consumeCompletedFiles(): List<File> {
        val out = mutableListOf<File>()
        while (true) {
            val file = completedFiles.poll() ?: break
            out.add(file)
        }
        return out
    }

    private fun hostOf(url: String): String =
        runCatching { url.toHttpUrl().host.lowercase() }.getOrDefault(url)

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), REPLACE_EXISTING)
        }
    }

    private fun snapshotFile(id: String, directory: File = snapshots) = File(directory, "$id.json")

    private fun saveSnapshot(id: String, book: Book, directory: File = snapshots) {
        runCatching {
            directory.mkdirs()
            val chapters = JSONArray()
            book.chapters.forEach { chapters.put(json("title" to it.title, "url" to it.url)) }
            val payload = json(
                "url" to book.url,
                "title" to book.title,
                "author" to book.author,
                "intro" to book.intro,
                "chapters" to chapters
            )
            val target = snapshotFile(id, directory)
            val tmp = File(target.path + ".tmp")
            try {
                tmp.writeText(payload.toString())
                moveAtomic(tmp, target)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun loadSnapshot(id: String, expectedUrl: String, directory: File = snapshots): Book? = runCatching {
        if (!JOB_ID.matches(id)) return null
        val file = snapshotFile(id, directory)
        if (!file.isFile) return null
        val data = JSONObject(file.readText())
        val url = data.getString("url")
        if (url != expectedUrl) return null
        val source = sources.firstOrNull { it.owns(url) } ?: return null
        val arr = data.getJSONArray("chapters")
        val chapters = (0 until arr.length()).map {
            val row = arr.getJSONObject(it)
            Chapter(row.getString("title"), row.getString("url"))
        }
        if (chapters.isEmpty()) return null
        Book(url, data.getString("title"), data.optString("author"), data.optString("intro"), source, chapters)
    }.getOrNull()

    private fun deleteSnapshot(id: String) {
        if (!JOB_ID.matches(id)) return
        runCatching { snapshotFile(id).delete() }
    }

    private fun expireCache() {
        runCatching {
            if (!cache.isDirectory || Files.isSymbolicLink(cache.toPath())) return
            val nowMs = System.currentTimeMillis()
            val cutoff = nowMs - CACHE_TTL_MS
            val tmpCutoff = nowMs - TMP_TTL_MS
            val recentCutoff = nowMs - ACTIVE_GRACE_MS
            val live = mutableListOf<File>()
            var totalBytes = 0L
            cache.listFiles().orEmpty().forEach { dir ->
                if (!HEX_DIR.matches(dir.name) || !dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return@forEach
                dir.listFiles().orEmpty().forEach { file ->
                    if (!CACHE_FILE.matches(file.name) || !file.isFile || Files.isSymbolicLink(file.toPath())) return@forEach
                    val mtime = file.lastModified()
                    if (file.name.endsWith(".tmp")) {
                        if (mtime < tmpCutoff) file.delete()
                    } else if (mtime < cutoff) {
                        file.delete()
                    } else {
                        live.add(file)
                        totalBytes += file.length()
                    }
                }
                if (dir.listFiles().isNullOrEmpty()) dir.delete()
            }
            if (totalBytes > MAX_CACHE_BYTES) {
                live.sortBy { it.lastModified() }
                for (file in live) {
                    if (totalBytes <= MAX_CACHE_BYTES) break
                    if (file.lastModified() >= recentCutoff) continue
                    val size = file.length()
                    if (file.delete()) totalBytes -= size
                }
            }
        }
    }

    private fun load() {
        if (loaded) return
        folder.mkdirs()
        stateFile.parentFile?.mkdirs()
        if (stateFile.exists()) {
            try {
                val state = JSONObject(stateFile.readText())
                state.optString("format").takeIf { it == "txt" || it == "epub" }?.let { format = it }
                state.optJSONArray("history")?.let { arr ->
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { history.add(it) }
                }
                state.optJSONArray("jobs")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optString("id")
                        val url = item.optString("url")
                        val fmt = item.optString("format")
                        val start = item.optInt("start", 0)
                        val end = item.optInt("end", 0)
                        if (!JOB_ID.matches(id) || url.isBlank() || (fmt != "txt" && fmt != "epub") ||
                            start < 1 || end < start) continue
                        if (active(item)) item.put("state", "paused")
                        jobs.add(item)
                    }
                }
                state.optJSONArray("disabled")?.let { list ->
                    for (i in 0 until list.length()) list.optString(i).takeIf { it.isNotBlank() }?.let { disabled.add(it) }
                }
            } catch (_: Exception) {
                format = "epub"
                history.clear()
                jobs.clear()
                disabled.clear()
                runCatching {
                    moveAtomic(stateFile, File(stateFile.path + ".bak"))
                }.onFailure {
                    runCatching { stateFile.delete() }
                }
                send("notice", "本地任务记录已损坏，已重置并备份为 queue.json.bak")
            }
        }
        disabled.retainAll(sources.map { it.url }.toSet())
        // A previous process may have left temporary search snapshots behind.
        searchSnapshots.listFiles()?.filter { JOB_ID.matches(it.name.substringBefore('.')) }?.forEach { it.delete() }
        loaded = true
        runCatching { pool.submit { expireCache() } }
    }

    private fun send(type: String, data: Any, seq: Int = 0) =
        emit(json("type" to type, "data" to data, "seq" to seq))

    private fun active(job: JSONObject) = job.optString("state") in listOf("queued", "running")

    @Synchronized fun running(): JSONObject? =
        (jobs.firstOrNull { it.optString("state") == "running" } ?: jobs.firstOrNull(::active))
            ?.let { JSONObject(it.toString()) }

    @Synchronized private fun publish(save: Boolean = true) {
        val state = json("format" to format, "disabled" to JSONArray(disabled), "jobs" to JSONArray(jobs),
            "history" to JSONArray(history), "folder" to "其他小说", "busy" to jobs.any(::active))
        if (save) {
            val tmp = File(stateFile.path + ".tmp")
            try {
                tmp.writeText(state.toString())
                moveAtomic(tmp, stateFile)
            } finally {
                tmp.delete()
            }
        }
        send("state", JSONObject(state.toString()))
    }

    private fun enqueueBook(task: JSONObject, preview: Book?) {
        synchronized(this) {
            queuedBooks.addLast(QueuedBook(task, preview, hostOf(task.getString("url"))))
            scheduleQueuedBooks()
        }
    }

    @Synchronized private fun scheduleQueuedBooks() {
        if (downloads.isShutdown) return
        val deferred = ArrayDeque<QueuedBook>()
        while (activeHosts.size < MAX_ACTIVE_BOOKS && queuedBooks.isNotEmpty()) {
            val item = queuedBooks.removeFirst()
            if (item.task.optString("state") != "queued") continue
            if (item.host in activeHosts) {
                deferred.addLast(item)
                continue
            }
            activeHosts.add(item.host)
            runCatching {
                downloads.submit { execute(item.task, item.preview, item.host) }
            }.onFailure {
                activeHosts.remove(item.host)
            }
        }
        while (deferred.isNotEmpty()) queuedBooks.addFirst(deferred.removeLast())
    }

    private fun stopLookup() {
        lookup++
        queries.forEach { it.cancel(true) }
        queries.clear()
        http.dispatcher.runningCalls().filter { it.request().tag() is Int }.forEach { it.cancel() }
    }

    private fun clearSearch() {
        editions.values.forEach { snapshotFile(it.id, searchSnapshots).delete() }
        editions.clear()
        previews.clear()
    }

    private fun search(query: String, seq: Int) {
        stopLookup()
        clearSearch()
        val token = lookup
        val selected = sources.filter { it.url !in disabled }
        require(query.isNotBlank() && selected.isNotEmpty()) { "请输入关键词并启用书源" }
        var count = 0
        selected.forEach { source ->
            queries.add(pool.submit {
                val batch = json("source" to source.name, "total" to selected.size, "items" to JSONArray())
                val rows = try { source.search(query, token) } catch (e: Exception) {
                    batch.put("issue", e.message ?: "请求失败")
                    emptyList()
                }
                fun report(row: JSONObject?) = synchronized(this) {
                    if (lookup == token) {
                        if (row == null) {
                            send("results", batch.put("checked", ++count), seq)
                            if (count == selected.size) send("searched", count, seq)
                        } else {
                            send("results", json("source" to source.name, "total" to selected.size,
                                "checked" to count, "items" to JSONArray(listOf(row))), seq)
                        }
                    }
                }
                if (rows.isEmpty()) report(null)
                else synchronized(this) {
                    if (lookup == token) queries.add(checks.submit {
                        checkEditions(source, query, rows, token, batch) { report(it) }
                        report(null)
                    })
                }
            })
        }
    }

    // Serialize requests to each site without blocking searches on other sites.
    private fun checkEditions(source: Source, query: String, rows: List<JSONObject>, token: Int,
                              batch: JSONObject, report: (JSONObject) -> Unit) {
        val until = System.nanoTime() + SOURCE_CHECK_NS
        val ordered = rows.sortedByDescending {
            it.optString("bookName").equals(query, true) || it.optString("author").equals(query, true)
        }
        var rejected = 0
        for ((index, row) in ordered.withIndex()) {
            if (lookup != token || Thread.currentThread().isInterrupted) return
            val now = System.nanoTime()
            if (now - until >= 0) {
                batch.put("skipped", rows.size - index)
                break
            }
            val deadline = now + minOf(CHECK_NS, until - now)
            val url = row.getString("url")
            val result = try {
                source.preview(url, token, row, deadline)
            } catch (e: Exception) {
                if (e is SourceHttpException && e.code == 429) {
                    rejected++
                    batch.put("issue", e.message).put("skipped", rows.size - index - 1)
                    break
                }
                null
            }
            if (result == null || System.nanoTime() - deadline >= 0) {
                rejected++
                continue
            }
            // Keep large tables of contents off the heap and separate from queued downloads.
            val id = UUID.randomUUID().toString()
            saveSnapshot(id, result, searchSnapshots)
            synchronized(this) {
                if (lookup != token) {
                    snapshotFile(id, searchSnapshots).delete()
                    return
                }
                editions[url] = CheckedEdition(id, row)
                report(row)
            }
        }
        batch.put("rejected", rejected)
    }

    private fun book(url: String, key: Any): Book {
        previews[url]?.let { return it }
        val edition = editions[url]
        if (edition != null) loadSnapshot(edition.id, url, searchSnapshots)?.let { return it }
        val source = sources.firstOrNull { it.owns(url) } ?: error("不支持该书源地址")
        return source.preview(url, key, edition?.hint,
            if (edition != null && key is Int) System.nanoTime() + CHECK_NS else null)
    }

    private fun preview(url: String, seq: Int) {
        stopLookup()
        val token = lookup
        queries.add(pool.submit {
            try {
                val result = book(url, token)
                synchronized(this) {
                    if (token == lookup) {
                        if (previews.size >= 8) previews.clear()
                        previews[url] = result
                        val chapters = result.chapters
                        send("preview", json("title" to result.title, "author" to result.author,
                            "url" to url, "intro" to result.intro, "source" to result.source.name,
                            "count" to chapters.size, "titles" to JSONArray(chapters.take(8).map { it.title }),
                            "latest" to JSONArray(chapters.takeLast(4).map { it.title })), seq)
                    }
                }
            } catch (e: Exception) {
                if (token == lookup) send("error", e.message ?: "预览失败", seq)
            }
        })
    }

    private fun probe() {
        if (probing) return
        probing = true
        var count = 0
        val selected = sources
        selected.forEach { source ->
            pool.submit {
                val start = System.nanoTime()
                val result = runCatching { source.probe() }
                synchronized(this) {
                    send("probeResult", json("url" to source.url, "ok" to result.isSuccess,
                        "status" to (result.exceptionOrNull()?.message ?: "可访问"),
                        "ms" to (System.nanoTime() - start) / 1_000_000L))
                    if (++count == selected.size) { probing = false; send("probeDone", count) }
                }
            }
        }
    }

    private fun sendSources() =
        send("sources", JSONArray(sources.map { json("name" to it.name, "url" to it.url) }))

    @Synchronized fun reloadRules(rulesText: String): Int {
        val next = validateRules(rulesText, http)
        load()
        stopLookup()
        clearSearch()
        sources = next
        disabled.retainAll(next.map { it.url }.toSet())
        sendSources()
        publish(false)
        return next.size
    }

    @Synchronized fun handle(m: JSONObject) {
        val seq = m.optInt("seq")
        try {
            load()
            val id = m.optString("id")
            val url = m.optString("url")
            val job = jobs.find { it.getString("id") == id }
            when (m.getString("action")) {
                "sources" -> sendSources()
                "state" -> publish(false)
                "search" -> search(m.getString("query").trim(), seq)
                "preview" -> preview(url, seq)
                "stop" -> stopLookup()
                "probe" -> probe()
                "toggleSource" -> {
                    require(sources.any { it.url == url })
                    if (!disabled.add(url)) disabled.remove(url)
                    publish()
                }
                "format" -> { format = validFormat(m); publish() }
                "library" -> send("library", JSONArray(folder.listFiles().orEmpty().filter {
                    it.isFile && it.extension in listOf("txt", "epub")
                }.sortedByDescending { it.lastModified() }.map {
                    json("name" to it.name, "bytes" to it.length(), "time" to java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(it.lastModified())))
                }))
                "download" -> {
                    val book = previews[url] ?: error("请重新预览")
                    val first = m.getInt("start")
                    val last = m.getInt("end")
                    require(first in 1..last && last <= book.chapters.size)
                    val taskId = UUID.randomUUID().toString()
                    val task = json("id" to taskId, "url" to url, "title" to book.title,
                        "source" to book.source.name, "start" to first, "end" to last, "format" to validFormat(m),
                        "skipFailed" to m.optBoolean("skipFailed"), "done" to 0, "state" to "queued", "time" to now())
                    saveSnapshot(taskId, book)
                    jobs.add(task)
                    publish()
                    send("queued", true, seq)
                    enqueueBook(task, book)
                }
                "resume" -> if (job != null && job.optString("state") in setOf("paused", "failed")) {
                    job.put("state", "queued").put("done", 0).put("failed", 0)
                    job.remove("error")
                    job.remove("missing")
                    publish()
                    enqueueBook(job, null)
                }
                "retryMissing" -> {
                    val origin = job ?: history.find { it.getString("id") == id }
                        ?: error("找不到需要补下的任务记录")
                    val missingArr = origin.optJSONArray("missing")
                    require(missingArr != null && missingArr.length() > 0) { "该任务没有缺失章节" }
                    val originUrl = origin.getString("url")
                    val taskId = UUID.randomUUID().toString()
                    val cachedBook = loadSnapshot(origin.getString("id"), originUrl)
                    val task = json(
                        "id" to taskId,
                        "url" to originUrl,
                        "title" to origin.getString("title"),
                        "source" to origin.getString("source"),
                        "start" to origin.getInt("start"),
                        "end" to origin.getInt("end"),
                        "format" to origin.getString("format"),
                        "skipFailed" to true,
                        "done" to 0,
                        "state" to "queued",
                        "time" to now()
                    )
                    if (cachedBook != null) saveSnapshot(taskId, cachedBook)
                    jobs.add(task)
                    publish()
                    send("queued", true, seq)
                    enqueueBook(task, cachedBook)
                }
                "cancel" -> if (job != null) {
                    when (job.optString("state")) {
                        "running" -> {
                            cancelled.add(id)
                            downloadPools[id]?.shutdownNow()
                            http.dispatcher.runningCalls().filter { it.request().tag() == id }.forEach { it.cancel() }
                        }
                        "queued", "paused" -> {
                            job.put("state", "cancelled")
                            queuedBooks.removeIf { it.task.getString("id") == id }
                            deleteSnapshot(id)
                        }
                    }
                    publish()
                }
                "clear" -> {
                    val removed = jobs.filter { it.getString("id") == id && !active(it) }
                    removed.forEach {
                        val rid = it.getString("id")
                        if (history.none { h -> h.optString("id") == rid }) deleteSnapshot(rid)
                    }
                    jobs.removeAll { it.getString("id") == id && !active(it) }
                    publish()
                }
                "clearDone" -> {
                    val removed = jobs.filter { it.optString("state") == "done" }
                    removed.forEach { deleteSnapshot(it.getString("id")) }
                    jobs.removeAll { it.optString("state") == "done" }
                    publish()
                }
                "clearHistory" -> {
                    history.forEach {
                        val hid = it.optString("id")
                        if (jobs.none { j -> j.optString("id") == hid }) deleteSnapshot(hid)
                    }
                    history.clear()
                    publish()
                }
                "deleteHistory" -> {
                    val removed = history.filter { it.getString("id") == id }
                    removed.forEach {
                        if (jobs.none { j -> j.optString("id") == id }) deleteSnapshot(id)
                    }
                    history.removeAll { it.getString("id") == id }
                    publish()
                }
            }
        } catch (e: Exception) { send("error", e.message ?: "操作失败", seq) }
    }

    private fun validFormat(m: JSONObject) = m.getString("format").also { require(it == "txt" || it == "epub") }

    private fun ensureActive(id: String) {
        if (id in cancelled || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    private fun fetchChapterOnce(
        book: Book,
        chapter: Chapter,
        id: String,
        pageCache: MutableMap<String, Source.CachedPage>? = null
    ): Saved {
        val directory = File(cache, hash(book.url)).apply { mkdirs() }
        val file = File(directory, hash(chapter.url) + ".txt")
        if (file.length() > 0) return Saved(chapter, file)
        ensureActive(id)
        val text = book.source.chapter(chapter, id, pageCache)
        val tmp = File(file.path + ".${Thread.currentThread().id}.tmp")
        try {
            tmp.writeText(text)
            moveAtomic(tmp, file)
        } finally {
            tmp.delete()
        }
        return Saved(chapter, file)
    }

    private fun isRetryable(e: Exception): Boolean =
        !(e is SourceHttpException && e.code in 400..499 && e.code != 429)

    private fun isTimeout(e: Throwable): Boolean {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is InterruptedIOException) return true
            cause = cause.cause
        }
        return false
    }

    private fun errorReason(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    private fun retryDelayMs(source: Source, e: Exception, attempt: Int): Long {
        if (e is SourceHttpException && e.code == 429) {
            return e.retryAfterMs ?: (maxOf(1000L, source.retryMinIntervalMs) shl attempt.coerceAtMost(4)).coerceAtMost(15_000L)
        }
        val shift = attempt.coerceAtMost(4)
        return (source.retryMinIntervalMs shl shift).coerceIn(source.retryMinIntervalMs, source.retryMaxIntervalMs)
    }

    private fun downloadChapters(book: Book, id: String, start: Int, end: Int, skipFailed: Boolean, task: JSONObject): Pair<Map<Int, Saved>, MutableList<Int>> {
        val total = end - start + 1
        val maxWorkers = book.source.concurrency.coerceAtMost(total).coerceAtLeast(1)
        val maxRetries = (book.source.maxAttempts - 1).coerceAtLeast(0)
        val savedByNumber = ConcurrentHashMap<Int, Saved>()
        val pageCaches = ConcurrentHashMap<Int, MutableMap<String, Source.CachedPage>>()
        val missing = mutableListOf<Int>()
        val chapterPool = Executors.newFixedThreadPool(maxWorkers)
        downloadPools[id] = chapterPool
        val pending = ArrayDeque<ChapterAttempt>()
        for (n in start..end) pending.addLast(ChapterAttempt(n, 0))
        val gate = Any()
        val pendingScheduled = mutableListOf<ScheduledFuture<*>>()
        val inFlight = AtomicInteger(0)
        val completed = AtomicInteger(0)
        val effectiveLimit = AtomicInteger(maxWorkers)
        val consecutiveOk = AtomicInteger(0)
        val finished = AtomicBoolean(false)
        val doneLatch = CountDownLatch(1)
        val fatalError = AtomicReference<Exception?>(null)

        fun finishWith(error: Exception? = null) {
            if (!finished.compareAndSet(false, true)) return
            if (error != null) fatalError.compareAndSet(null, error)
            synchronized(gate) {
                pendingScheduled.forEach { it.cancel(false) }
                pendingScheduled.clear()
                pending.clear()
            }
            pageCaches.clear()
            chapterPool.shutdownNow()
            http.dispatcher.runningCalls().filter { it.request().tag() == id }.forEach { it.cancel() }
            doneLatch.countDown()
        }

        fun reportProgress(done: Int, failedCount: Int) {
            synchronized(this) {
                task.put("done", done).put("failed", failedCount)
            }
            send("progress", json("id" to id, "done" to done, "failed" to failedCount))
        }

        lateinit var dispatchReady: () -> Unit
        dispatchReady = {
            if (!finished.get()) {
                synchronized(gate) {
                    while (!finished.get() && pending.isNotEmpty() && inFlight.get() < effectiveLimit.get()) {
                        if (id in cancelled) {
                            finishWith(CancellationException())
                            break
                        }
                        val next = pending.removeFirst()
                        inFlight.incrementAndGet()
                        try {
                            chapterPool.submit {
                                var releasedEarly = false
                                val chapterStartNs = System.nanoTime()
                                try {
                                    ensureActive(id)
                                    val pageCache = pageCaches.computeIfAbsent(next.number) { ConcurrentHashMap() }
                                    val saved = fetchChapterOnce(book, book.chapters[next.number - 1], id, pageCache)
                                    pageCaches.remove(next.number)
                                    savedByNumber[next.number] = saved
                                    val streak = consecutiveOk.incrementAndGet()
                                    if (streak >= AIMD_RAMP_STREAK) {
                                        consecutiveOk.set(0)
                                        effectiveLimit.updateAndGet { cur -> (cur + 1).coerceAtMost(maxWorkers) }
                                    }
                                    val done = completed.incrementAndGet()
                                    val failedCount = synchronized(missing) { missing.size }
                                    reportProgress(done, failedCount)
                                    if (done >= total) finishWith()
                                } catch (e: Exception) {
                                    val elapsedMs = (System.nanoTime() - chapterStartNs) / 1_000_000L
                                    if (finished.get() || e is CancellationException || e is InterruptedException || id in cancelled) {
                                        finishWith(CancellationException())
                                    } else if (isRetryable(e) && next.attempt < maxRetries && !finished.get()) {
                                        // Non-blocking retry: free this worker slot immediately and re-enqueue later.
                                        val waitMs = retryDelayMs(book.source, e, next.attempt)
                                        consecutiveOk.set(0)
                                        val prevLimit = effectiveLimit.get()
                                        if (e is SourceHttpException && e.code == 429) {
                                            book.source.cooldown(waitMs)
                                            effectiveLimit.updateAndGet { cur -> (cur / 2).coerceAtLeast(1) }
                                        } else if (isTimeout(e)) {
                                            effectiveLimit.updateAndGet { cur -> (cur - 1).coerceAtLeast(1) }
                                        }
                                        log(id, "第 ${next.number} 章重试(${next.attempt + 1}/$maxRetries) 耗时=${elapsedMs}ms 延迟=${waitMs}ms 原因=${errorReason(e)} 并发=${prevLimit}->${effectiveLimit.get()}")
                                        inFlight.decrementAndGet()
                                        releasedEarly = true
                                        try {
                                            val f = retryScheduler.schedule({
                                                if (!finished.get()) {
                                                    synchronized(gate) { pending.addFirst(ChapterAttempt(next.number, next.attempt + 1)) }
                                                    dispatchReady()
                                                }
                                            }, waitMs, TimeUnit.MILLISECONDS)
                                            synchronized(gate) { pendingScheduled.add(f) }
                                        } catch (_: RejectedExecutionException) {
                                            finishWith(CancellationException())
                                        }
                                        dispatchReady()
                                    } else if (!finished.get()) {
                                        pageCaches.remove(next.number)
                                        val reason = errorReason(e)
                                        val failedCount = synchronized(missing) {
                                            missing.add(next.number)
                                            missing.size
                                        }
                                        log(id, "第 ${next.number} 章失败 耗时=${elapsedMs}ms 原因=$reason")
                                        if (!skipFailed) {
                                            finishWith(IllegalStateException("第 ${next.number} 章下载失败：$reason", e))
                                        } else {
                                            val done = completed.incrementAndGet()
                                            reportProgress(done, failedCount)
                                            if (done >= total) finishWith()
                                        }
                                    }
                                } finally {
                                    if (!releasedEarly) inFlight.decrementAndGet()
                                    if (!finished.get()) dispatchReady()
                                }
                            }
                        } catch (_: RejectedExecutionException) {
                            inFlight.decrementAndGet()
                            finishWith(CancellationException())
                        }
                    }
                }
            }
        }

        try {
            dispatchReady()
            doneLatch.await()
            fatalError.get()?.let { throw it }
            ensureActive(id)
        } catch (e: InterruptedException) {
            finishWith(CancellationException())
            throw CancellationException()
        } finally {
            finishWith()
            downloadPools.remove(id)
        }
        return savedByNumber to missing
    }

    private fun execute(task: JSONObject, preview: Book?, host: String) {
        val request = synchronized(this) {
            if (task.optString("state") != "queued") {
                activeHosts.remove(host)
                scheduleQueuedBooks()
                return
            }
            task.put("state", "running")
            publish()
            JSONObject(task.toString())
        }
        val id = request.getString("id")
        val temp = File(folder, ".$id.part")
        val taskStartNs = System.nanoTime()
        var keepSnapshot = false
        try {
            val url = request.getString("url")
            val fromSnapshot = if (preview == null) loadSnapshot(id, url) else null
            val book = preview ?: fromSnapshot ?: book(url, id).also { saveSnapshot(id, it) }
            val start = request.getInt("start")
            val end = request.getInt("end")
            val format = request.getString("format")
            val skipFailed = request.optBoolean("skipFailed")
            log(id, "开始抓取 《${book.title}》 来源=${book.source.name}($host) 范围=$start-$end 共=${end - start + 1}章 格式=$format 规则并发=${book.source.concurrency} 间隔=${book.source.minIntervalMs}ms 重试=${book.source.maxAttempts - 1}次(${book.source.retryMinIntervalMs}-${book.source.retryMaxIntervalMs}ms) 复用快照=${preview != null || fromSnapshot != null}")
            val fetchStartNs = System.nanoTime()
            val (savedByNumber, missing) = downloadChapters(book, id, start, end, skipFailed, task)
            val fetchMs = (System.nanoTime() - fetchStartNs) / 1_000_000L
            missing.sort()
            val saved = (start..end).mapNotNull { savedByNumber[it] }
            val missingJson = JSONArray().apply { missing.forEach { put(it) } }
            val exportStartNs = System.nanoTime()
            Export.write(temp, format, book.title, book.author, saved)
            val exportMs = (System.nanoTime() - exportStartNs) / 1_000_000L
            synchronized(this) {
                ensureActive(id)
                val base = book.title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").take(60) +
                    (if (missing.isNotEmpty()) "（缺章）" else "")
                var out = File(folder, "$base.$format")
                var index = 1
                while (out.exists()) out = File(folder, "$base (${index++}).$format")
                Files.move(temp.toPath(), out.toPath())
                completedFiles.add(out)
                keepSnapshot = missing.isNotEmpty()
                task.put("file", out.name).put("missing", missingJson).put("time", now())
                    .put("state", if (missing.isEmpty()) "done" else "partial")
                history.add(0, JSONObject(task.toString()))
                if (history.size > 200) history.removeAt(history.lastIndex)
                val totalMs = (System.nanoTime() - taskStartNs) / 1_000_000L
                val chCount = saved.size
                val avgRate = if (fetchMs > 0) String.format(java.util.Locale.ROOT, "%.1f", chCount * 60_000.0 / fetchMs) else "0.0"
                log(id, "导出完成 文件=${out.name} 大小=${out.length()}B 成功=$chCount 缺章=${missing.size} 抓取=${fetchMs}ms(${avgRate}章/分) 打包=${exportMs}ms 总耗时=${totalMs}ms 状态=${task.optString("state")}")
            }
        } catch (e: Exception) {
            synchronized(this) {
                if (e is CancellationException || e is InterruptedException || id in cancelled) {
                    task.put("state", "cancelled")
                    log(id, "任务已取消")
                } else {
                    val reason = errorReason(e)
                    task.put("state", "failed").put("error", reason)
                    log(id, "任务失败 原因=$reason")
                    keepSnapshot = true
                }
            }
        } finally {
            temp.delete()
            cancelled.remove(id)
            if (!keepSnapshot) deleteSnapshot(id)
            synchronized(this) {
                activeHosts.remove(host)
                scheduleQueuedBooks()
                publish()
            }
        }
    }

    @Synchronized override fun close() {
        stopLookup()
        clearSearch()
        checks.shutdownNow()
        pool.shutdownNow()
        retryScheduler.shutdownNow()
        downloadPools.values.forEach { it.shutdownNow() }
        downloadPools.clear()
        downloads.shutdownNow()
        http.dispatcher.cancelAll()
    }
}
