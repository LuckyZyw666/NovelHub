// SPDX-License-Identifier: AGPL-3.0-only
package com.novelhub.engine

import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

class OtherBooksEngine(
    rules: String, private val folder: File, private val cache: File, private val stateFile: File,
    private val emit: (JSONObject) -> Unit, private val http: OkHttpClient = Source.client()
) : AutoCloseable {
    private val sources = JSONArray(rules).objects().map { Source(it, http) }
    private val pool = Executors.newFixedThreadPool(5)
    private val downloads = Executors.newSingleThreadExecutor()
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

    private fun load() {
        if (loaded) return
        folder.mkdirs()
        stateFile.parentFile?.mkdirs()
        if (stateFile.exists()) {
            val state = JSONObject(stateFile.readText())
            format = state.getString("format")
            history.addAll(state.getJSONArray("history").objects())
            jobs.addAll(state.getJSONArray("jobs").objects())
            jobs.filter { active(it) }.forEach { it.put("state", "paused") }
            val list = state.getJSONArray("disabled")
            for (i in 0 until list.length()) disabled.add(list.getString(i))
        }
        loaded = true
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
            tmp.writeText(state.toString())
            Files.move(tmp.toPath(), stateFile.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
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
        sources.forEach { source ->
            pool.submit {
                val start = System.nanoTime()
                val result = runCatching { source.probe() }
                synchronized(this) {
                    send("probeResult", json("url" to source.url, "ok" to result.isSuccess,
                        "status" to (result.exceptionOrNull()?.message ?: "可访问"),
                        "ms" to (System.nanoTime()-start)/1000000))
                    if (++count == sources.size) { probing = false; send("probeDone", count) }
                }
            }
        }
    }

    @Synchronized fun handle(m: JSONObject) {
        val seq = m.optInt("seq")
        try {
            load()
            val id = m.optString("id")
            val url = m.optString("url")
            val job = jobs.find { it.getString("id") == id }
            when (m.getString("action")) {
                "sources" -> send("sources", JSONArray(sources.map { json("name" to it.name, "url" to it.url) }))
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
                    val task = json("id" to UUID.randomUUID().toString(), "url" to url, "title" to book.title,
                        "source" to book.source.name, "start" to first, "end" to last, "format" to validFormat(m),
                        "skipFailed" to m.optBoolean("skipFailed"), "done" to 0, "state" to "queued", "time" to now())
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
                            http.dispatcher.runningCalls().filter { it.request().tag() == id }.forEach { it.cancel() }
                        }
                        "queued", "paused" -> job.put("state", "cancelled")
                    }
                    publish()
                }
                "clear" -> { jobs.removeAll { it.getString("id") == id && !active(it) }; publish() }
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
                val tmp = File(file.path + ".tmp")
                tmp.writeText(text)
                Files.move(tmp.toPath(), file.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
                return Saved(chapter, file)
            } catch (e: Exception) {
                ensureActive(id)
                if (attempt == 2) throw e
                Thread.sleep(400L shl attempt)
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
        val missing = JSONArray()
        val temp = File(folder, ".$id.part")
        try {
            val book = preview ?: book(request.getString("url"), id)
            val start = request.getInt("start")
            val end = request.getInt("end")
            val format = request.getString("format")
            val saved = mutableListOf<Saved>()
            for (n in start..end) {
                ensureActive(id)
                try {
                    saved.add(cached(book, book.chapters[n-1], id))
                } catch (e: Exception) {
                    ensureActive(id)
                    missing.put(n)
                    if (!request.optBoolean("skipFailed")) error("第 $n 章下载失败：" + e.message)
                }
                synchronized(this) {
                    task.put("done", n-start+1).put("failed", missing.length())
                    if (n % 10 == 0 || n == end) publish(false)
                    else send("progress", json("id" to id, "done" to n-start+1, "failed" to missing.length()))
                }
            }
            Export.write(temp, format, book.title, book.author, saved)
            synchronized(this) {
                ensureActive(id)
                val base = book.title.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_").take(60) +
                    (if (missing.length() > 0) "（缺章）" else "")
                var out = File(folder, "$base.$format")
                var index = 1
                while (out.exists()) out = File(folder, "$base (${index++}).$format")
                Files.move(temp.toPath(), out.toPath())
                task.put("file", out.name).put("missing", missing).put("time", now())
                    .put("state", if (missing.length() == 0) "done" else "partial")
                history.add(0, JSONObject(task.toString()))
                if (history.size > 200) history.removeAt(history.lastIndex)
            }
        } catch (e: Exception) {
            synchronized(this) {
                if (e is CancellationException || id in cancelled) task.put("state", "cancelled")
                else task.put("state", "failed").put("error", e.message ?: "下载失败")
            }
        } finally {
            temp.delete()
            cancelled.remove(id)
            publish()
        }
    }

    override fun close() {
        pool.shutdownNow()
        downloads.shutdownNow()
        http.dispatcher.cancelAll()
    }
}
