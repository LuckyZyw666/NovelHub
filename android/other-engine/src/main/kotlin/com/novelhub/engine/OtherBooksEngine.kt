// SPDX-License-Identifier: AGPL-3.0-only
package com.novelhub.engine

import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URI
import org.json.JSONTokener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.*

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
    private val emit: (JSONObject) -> Unit, private val http: OkHttpClient = Source.client()
) : AutoCloseable {
    companion object {
        fun validateRulesText(text: String): Int = validateRules(text).size

        private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val TMP_TTL_MS = 60L * 60 * 1000
        private const val ACTIVE_GRACE_MS = 10L * 60 * 1000
        private const val MAX_CACHE_BYTES = 128L * 1024 * 1024
        private val HEX_DIR = Regex("^[a-f0-9]{64}$")
        private val CACHE_FILE = Regex("^[a-f0-9]{64}\\.txt(?:\\.\\d+)?(?:\\.tmp)?$")
        private val JOB_ID = Regex("^[a-fA-F0-9-]{8,64}$")
    }

    @Volatile private var sources = validateRules(rules, http)
    private val snapshots = File(stateFile.parentFile ?: folder, "queue")
    private val pool = Executors.newFixedThreadPool(5)
    private val downloads = Executors.newSingleThreadExecutor()
    private val downloadPools = ConcurrentHashMap<String, ExecutorService>()
    private val queries = mutableListOf<Future<*>>()
    private val hints = ConcurrentHashMap<String, JSONObject>()
    private val previews = ConcurrentHashMap<String, Book>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val jobs = mutableListOf<JSONObject>()
    private val history = mutableListOf<JSONObject>()
    private val disabled = mutableSetOf<String>()
    private var format = "epub"
    @Volatile private var lookup = 0
    @Volatile private var probing = false
    @Volatile private var loaded = false

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), REPLACE_EXISTING)
        }
    }

    private fun snapshotFile(id: String) = File(snapshots, "$id.json")

    private fun saveSnapshot(id: String, book: Book) {
        runCatching {
            snapshots.mkdirs()
            val chapters = JSONArray()
            book.chapters.forEach { chapters.put(json("title" to it.title, "url" to it.url)) }
            val payload = json(
                "url" to book.url,
                "title" to book.title,
                "author" to book.author,
                "intro" to book.intro,
                "chapters" to chapters
            )
            val target = snapshotFile(id)
            val tmp = File(target.path + ".tmp")
            try {
                tmp.writeText(payload.toString())
                moveAtomic(tmp, target)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun loadSnapshot(id: String, expectedUrl: String): Book? = runCatching {
        if (!JOB_ID.matches(id)) return null
        val file = snapshotFile(id)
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

    private fun stopLookup() {
        lookup++
        queries.forEach { it.cancel(true) }
        queries.clear()
        http.dispatcher.runningCalls().filter { it.request().tag() is Int }.forEach { it.cancel() }
    }

    private fun search(query: String, seq: Int) {
        stopLookup()
        hints.clear()
        previews.clear()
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
                synchronized(this) {
                    if (lookup == token) {
                        rows.forEach { hints[it.getString("url")] = it }
                        batch.put("items", JSONArray(rows)).put("checked", ++count)
                        send("results", batch, seq)
                        if (count == selected.size) send("searched", count, seq)
                    }
                }
            })
        }
    }

    private fun book(url: String, key: Any): Book {
        previews[url]?.let { return it }
        val source = sources.firstOrNull { it.owns(url) } ?: error("不支持该书源地址")
        return source.preview(url, key, hints[url])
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
                        "ms" to (System.nanoTime()-start)/1000000))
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
        hints.clear()
        previews.clear()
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
                    it.isFile && it.extension in listOf("txt","epub")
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
                    downloads.submit { execute(task, book) }
                }
                "resume" -> if (job != null && job.optString("state") == "paused") {
                    job.put("state", "queued").put("done", 0)
                    publish()
                    downloads.submit { execute(job, null) }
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
                            deleteSnapshot(id)
                        }
                    }
                    publish()
                }
                "clear" -> {
                    val removed = jobs.filter { it.getString("id") == id && !active(it) }
                    removed.forEach { deleteSnapshot(it.getString("id")) }
                    jobs.removeAll { it.getString("id") == id && !active(it) }
                    publish()
                }
                "clearDone" -> { jobs.removeAll { it.optString("state") == "done" }; publish() }
                "clearHistory" -> { history.clear(); publish() }
                "deleteHistory" -> { history.removeAll { it.getString("id") == id }; publish() }
            }
        } catch (e: Exception) { send("error", e.message ?: "操作失败", seq) }
    }

    private fun validFormat(m: JSONObject) = m.getString("format").also { require(it == "txt" || it == "epub") }

    private fun ensureActive(id: String) {
        if (id in cancelled || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    private fun cached(book: Book, chapter: Chapter, id: String): Saved {
        val directory = File(cache, hash(book.url)).apply { mkdirs() }
        val file = File(directory, hash(chapter.url) + ".txt")
        if (file.length() > 0) return Saved(chapter, file)
        for (attempt in 0..2) {
            ensureActive(id)
            try {
                val text = book.source.chapter(chapter, id)
                val tmp = File(file.path + ".${Thread.currentThread().id}.tmp")
                try {
                    tmp.writeText(text)
                    moveAtomic(tmp, file)
                } finally {
                    tmp.delete()
                }
                return Saved(chapter, file)
            } catch (e: Exception) {
                ensureActive(id)
                if (e is SourceHttpException && e.code in 400..499 && e.code != 429) throw e
                if (attempt == 2) throw e
                val waitMs = if (e is SourceHttpException && e.code == 429) {
                    e.retryAfterMs ?: (1000L shl attempt)
                } else {
                    400L shl attempt
                }
                Thread.sleep(waitMs)
            }
        }
        error("章节读取失败")
    }

    private fun execute(task: JSONObject, preview: Book?) {
        val request = synchronized(this) {
            if (task.optString("state") != "queued") return
            task.put("state", "running")
            publish()
            JSONObject(task.toString())
        }
        val id = request.getString("id")
        val missing = mutableListOf<Int>()
        val temp = File(folder, ".$id.part")
        try {
            val url = request.getString("url")
            val book = preview ?: loadSnapshot(id, url) ?: book(url, id).also { saveSnapshot(id, it) }
            val start = request.getInt("start")
            val end = request.getInt("end")
            val format = request.getString("format")
            val total = end - start + 1
            val workers = book.source.concurrency.coerceAtMost(total).coerceAtLeast(1)
            val savedByNumber = ConcurrentHashMap<Int, Saved>()
            if (workers == 1) {
                for (n in start..end) {
                    ensureActive(id)
                    try {
                        savedByNumber[n] = cached(book, book.chapters[n - 1], id)
                    } catch (e: Exception) {
                        ensureActive(id)
                        missing.add(n)
                        if (!request.optBoolean("skipFailed")) error("第 $n 章下载失败：" + e.message)
                    }
                    synchronized(this) {
                        val done = n - start + 1
                        task.put("done", done).put("failed", missing.size)
                        if (done % 10 == 0 || done == total) publish(false)
                        else send("progress", json("id" to id, "done" to done, "failed" to missing.size))
                    }
                }
            } else {
                val chapterPool = Executors.newFixedThreadPool(workers)
                downloadPools[id] = chapterPool
                val completion = ExecutorCompletionService<Pair<Int, Exception?>>(chapterPool)
                val futures = mutableListOf<Future<Pair<Int, Exception?>>>()
                try {
                    for (n in start..end) {
                        futures.add(completion.submit(Callable {
                            ensureActive(id)
                            try {
                                savedByNumber[n] = cached(book, book.chapters[n - 1], id)
                                n to null
                            } catch (e: Exception) {
                                if (e is CancellationException || e is InterruptedException || id in cancelled) throw e
                                n to e
                            }
                        }))
                    }
                    var completed = 0
                    while (completed < total) {
                        ensureActive(id)
                        val (chapterNum, failure) = try {
                            completion.take().get()
                        } catch (e: ExecutionException) {
                            throw (e.cause ?: e)
                        }
                        completed++
                        if (failure != null) {
                            missing.add(chapterNum)
                            if (!request.optBoolean("skipFailed")) {
                                chapterPool.shutdownNow()
                                http.dispatcher.runningCalls().filter { it.request().tag() == id }.forEach { it.cancel() }
                                error("第 $chapterNum 章下载失败：" + failure.message)
                            }
                        }
                        synchronized(this) {
                            task.put("done", completed).put("failed", missing.size)
                            if (completed % 10 == 0 || completed == total) publish(false)
                            else send("progress", json("id" to id, "done" to completed, "failed" to missing.size))
                        }
                    }
                } finally {
                    futures.forEach { it.cancel(true) }
                    chapterPool.shutdownNow()
                    downloadPools.remove(id)
                }
            }
            missing.sort()
            val saved = (start..end).mapNotNull { savedByNumber[it] }
            val missingJson = JSONArray().apply { missing.forEach { put(it) } }
            Export.write(temp, format, book.title, book.author, saved)
            synchronized(this) {
                ensureActive(id)
                val base = book.title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").take(60) +
                    (if (missing.isNotEmpty()) "（缺章）" else "")
                var out = File(folder, "$base.$format")
                var index = 1
                while (out.exists()) out = File(folder, "$base (${index++}).$format")
                Files.move(temp.toPath(), out.toPath())
                task.put("file", out.name).put("missing", missingJson).put("time", now())
                    .put("state", if (missing.isEmpty()) "done" else "partial")
                history.add(0, JSONObject(task.toString()))
                if (history.size > 200) history.removeAt(history.lastIndex)
            }
        } catch (e: Exception) {
            synchronized(this) {
                if (e is CancellationException || e is InterruptedException || id in cancelled) task.put("state", "cancelled")
                else task.put("state", "failed").put("error", e.message ?: "下载失败")
            }
        } finally {
            temp.delete()
            cancelled.remove(id)
            deleteSnapshot(id)
            publish()
        }
    }

    override fun close() {
        pool.shutdownNow()
        downloadPools.values.forEach { it.shutdownNow() }
        downloadPools.clear()
        downloads.shutdownNow()
        http.dispatcher.cancelAll()
    }
}
