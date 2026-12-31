package com.novelhub.engine

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

class EngineTest {
    @Test fun largeBook() {
        val dir = Files.createTempDirectory("novelhub-large").toFile()
        try {
            val chapter = dir.resolve("body").apply { writeText("一段正文。".repeat(1000)) }
            val entries = (1..1001).map { Saved(Chapter("第 $it 章", "c$it"), chapter) }
            val epub = dir.resolve("large.epub")
            Export.write(epub, "epub", "长篇 & 合集", "甲", entries)
            ZipFile(epub).use { zip ->
                assertEquals(1006, zip.size())
                assertNotNull(zip.getEntry("c1000.xhtml"))
                assertNotNull(zip.getEntry("toc.ncx"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun checksEditionsBeforePublishingAndCancelsOldSearch() {
        val dir = Files.createTempDirectory("novelhub-search").toFile()
        val rules = """[{"name":"甲","url":"https://test.example/",
            "search":{"url":"https://test.example/search?q=%s","result":"article","bookName":"a"},
            "book":{},"toc":{"item":"li a","nextPage":"a.next"}}]"""
        val events = LinkedBlockingQueue<JSONObject>()
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val bookCalls = AtomicInteger()
        val client = Source.client().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val body = when (path) {
                "/search" -> {
                    val links = when (request.url.queryParameter("q")) {
                        "book" -> listOf("empty", "slow", "book", "book", "missing", "pages")
                        "cancel" -> listOf("wait")
                        "limit" -> listOf("limit", "book")
                        else -> listOf("empty")
                    }
                    links.joinToString("") { "<article><a href='/$it'>$it</a></article>" }
                }
                "/book" -> {
                    assertTrue(chain.call().timeout().hasDeadline())
                    bookCalls.incrementAndGet()
                    "<li><a href='/chapter'>第一章</a></li>"
                }
                "/slow", "/page2" -> throw java.net.SocketTimeoutException()
                "/pages" -> "<li><a href='/c1'>第一章</a></li><a class=next href='/page2'>更多</a>"
                "/wait" -> {
                    started.countDown()
                    try { Thread.sleep(10000) } finally { cancelled.countDown() }
                    error("Not cancelled")
                }
                else -> "<h1>不可用</h1>"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(when (path) { "/missing" -> 404; "/limit" -> 429; else -> 200 })
                .message("test").body(body.toResponseBody()).build()
        }.build()
        fun next(seq: Int, type: String): JSONObject {
            val event = events.poll(5, TimeUnit.SECONDS) ?: error("Missing $type")
            assertEquals(event.toString(), seq, event.getInt("seq"))
            assertEquals(event.toString(), type, event.getString("type"))
            return event
        }
        try {
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), dir.resolve("state"),
                { events.offer(it) }, client).use { engine ->
                engine.handle(json("action" to "search", "query" to "book", "seq" to 1))
                val items = next(1, "results").getJSONObject("data").getJSONArray("items")
                assertEquals(1, items.length())
                val url = items.getJSONObject(0).getString("url")
                assertEquals("https://test.example/book", url)
                assertEquals(4, next(1, "results").getJSONObject("data").getInt("rejected"))
                next(1, "searched")
                engine.handle(json("action" to "preview", "url" to url, "seq" to 2))
                assertEquals(1, next(2, "preview").getJSONObject("data").getInt("count"))
                assertEquals(1, bookCalls.get())
                engine.handle(json("action" to "search", "query" to "cancel", "seq" to 3))
                assertTrue(started.await(5, TimeUnit.SECONDS))
                engine.handle(json("action" to "stop"))
                engine.handle(json("action" to "search", "query" to "empty", "seq" to 4))
                assertTrue(cancelled.await(5, TimeUnit.SECONDS))
                val result = next(4, "results").getJSONObject("data")
                assertEquals(0, result.getJSONArray("items").length())
                assertEquals(1, result.getInt("rejected"))
                next(4, "searched")
                assertTrue(dir.resolve("cache/previews").listFiles().orEmpty().isEmpty())
                engine.handle(json("action" to "search", "query" to "limit", "seq" to 5))
                val limit = next(5, "results").getJSONObject("data")
                assertTrue(limit.getString("issue").contains("429"))
                assertEquals(1, limit.getInt("skipped"))
                assertEquals(1, bookCalls.get())
                next(5, "searched")
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun workflow() {
        val dir = Files.createTempDirectory("novelhub").toFile()
        val rules = """[{"name":"甲","url":"http://test.example/",
            "search":{"url":"http://test.example/search?q=%s","method":"get","result":"article","bookName":"a","author":"i"},
            "book":{},"toc":{"item":"li a","nextPage":"a.next"},
            "chapter":{"content":"#body","filterTxt":"广告"}}]"""
        val url = "https://test.example/book"
        val calls = AtomicInteger()
        val toc = AtomicInteger()
        val events = LinkedBlockingQueue<JSONObject>()
        fun await(type: String, state: String = ""): JSONObject {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                val event = events.poll(12, TimeUnit.SECONDS) ?: error("missing $type")
                if (event.getString("type") == "error") error(event.toString())
                if (event.getString("type") != type) continue
                if (state.isEmpty()) return event
                val job = event.getJSONObject("data").getJSONArray("jobs").objectsLast()
                if (job.getString("state") == "failed") error(job.toString())
                if (job.getString("state") == state) return job
            }
            error("missing $state")
        }
        val client = Source.client().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps)
            if (request.url.encodedPath == "/c4") Thread.sleep(250)
            val body = when (request.url.encodedPath) {
                "/search" -> "<article><a href='/book'>西游记</a><i>吴承恩</i></article>"
                "/book", "/page2" -> {
                    val first = toc.incrementAndGet() == 1
                    (if (first) "<a class=next href='/page2'>下一页</a>" else "") +
                        (if (first) 1..8 else 9..12).joinToString("") { "<li><a href='/c$it'>第$it 章</a></li>" }
                }
                else -> {
                    if (calls.incrementAndGet() <= 2) throw java.io.IOException("offline")
                    "<div id=body>正文 &amp; 内容<br>广告</div>"
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val folder = dir.resolve("books")
        OtherBooksEngine(rules, folder, dir.resolve("cache"), dir.resolve("state"), { events.offer(it) }, client).use { e ->
            e.handle(json("action" to "search","query" to "西游记"))
            assertEquals(1, await("results").getJSONObject("data").getJSONArray("items").length())
            await("searched")
            e.handle(json("action" to "preview","url" to url))
            val preview = await("preview").getJSONObject("data")
            assertEquals(8, preview.getJSONArray("titles").length())
            assertEquals("第12 章", preview.getJSONArray("latest").getString(3))
            for (format in listOf("epub","txt","txt")) {
                e.handle(json("action" to "download","url" to url,"format" to format,"start" to 2,"end" to 3))
                await("state", "done")
            }
            assertEquals(2, toc.get())
            assertEquals(4, calls.get())
            val txt = folder.resolve("西游记 (1).txt").readText()
            assertTrue(txt.contains("正文 & 内容") && !txt.contains("广告") && !txt.contains("第1 章"))
            ZipFile(folder.resolve("西游记.epub")).use { zip ->
                assertEquals("mimetype", zip.entries().nextElement().name)
                assertEquals(0, zip.getEntry("mimetype").method)
                assertNotNull(zip.getEntry("c1.xhtml"))
                assertNull(zip.getEntry("c2.xhtml"))
                zip.entries().asSequence().drop(1).forEach {
                    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(zip.getInputStream(it))
                }
            }
            e.handle(json("action" to "download","url" to url,"format" to "txt","start" to 4,"end" to 12))
            val running = await("state","running")
            e.handle(json("action" to "cancel","id" to running.getString("id")))
            await("state","cancelled")
            assertEquals(3, folder.listFiles()!!.size)
            e.handle(json("action" to "preview", "url" to "https://example.org/"))
            assertEquals("error", events.take().getString("type"))
        }
        dir.deleteRecursively()
    }
    @Test fun reloadValidatesBeforeReplacingAndKeepsDisabledSources() {
        val dir = Files.createTempDirectory("reload").toFile()
        val a = """{"name":"甲","url":"https://a.example/"}"""
        val b = """{"name":"乙","url":"http://b.example/"}"""
        val events = mutableListOf<JSONObject>()
        try {
            OtherBooksEngine("[$a,$b]", dir, dir.resolve("cache"), dir.resolve("queue"), { events.add(it) }).use { engine ->
                for (url in listOf("https://a.example/", "http://b.example/")) {
                    engine.handle(json("action" to "toggleSource", "url" to url))
                }
                events.clear()
                for (invalid in listOf("{}", "[]", "[null]", "[$a,$a]", "[$a]garbage",
                    "[$a,{}]", "[$a]".replace("甲", " "), "[$a]".replace("https:", "file:"),
                    "[$a]".replace("a.example", "user@a.example"))) {
                    assertThrows(Exception::class.java) { engine.reloadRules(invalid) }
                }
                assertTrue(events.isEmpty())
                engine.handle(json("action" to "sources"))
                assertEquals(2, events.last().getJSONArray("data").length())
                assertEquals(1, engine.reloadRules("[$a]".replace("甲", "新源")))
                assertEquals("新源", events[1].getJSONArray("data").getJSONObject(0).getString("name"))
                val disabled = events[2].getJSONObject("data").getJSONArray("disabled")
                assertEquals(1, disabled.length())
                assertEquals("https://a.example/", disabled.getString(0))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun concurrencyOrderingAndErrors() {
        val dir = Files.createTempDirectory("novelhub-opt").toFile()
        try {
            val rules = """[{"name":"并发源","url":"http://test.example/",
                "crawl":{"concurrency":3},
                "search":{"url":"http://test.example/search?q=%s","method":"get","result":"article","bookName":"a","author":"i"},
                "book":{},"toc":{"item":"li a"},
                "chapter":{"content":"#body","filterTxt":"广告"}}]"""
            val url = "https://test.example/book"
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val started = CountDownLatch(1)
            val switched = CountDownLatch(1)
            val hits403 = AtomicInteger()
            val hits429 = AtomicInteger()
            val events = LinkedBlockingQueue<JSONObject>()
            fun await(type: String, state: String = ""): JSONObject {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
                while (System.nanoTime() < deadline) {
                    val event = events.poll(12, TimeUnit.SECONDS) ?: error("missing $type")
                    if (event.getString("type") == "error") error(event.toString())
                    if (event.getString("type") != type) continue
                    if (state.isEmpty()) return event
                    val job = event.getJSONObject("data").getJSONArray("jobs").objectsLast()
                    if (job.getString("state") == state) return job
                }
                error("missing $state")
            }
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val body = when (path) {
                    "/book" -> "<h1>并发测试</h1>" + (1..6).joinToString("") { "<li><a href='/c$it'>第$it 章</a></li>" }
                    else -> {
                        val now = inFlight.incrementAndGet()
                        peak.accumulateAndGet(now, Math::max)
                        started.countDown()
                        check(switched.await(5, TimeUnit.SECONDS))
                        try { Thread.sleep(120) } finally { inFlight.decrementAndGet() }
                        "<div id=body>正文$path</div>"
                    }
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            val folder = dir.resolve("books")
            OtherBooksEngine(rules, folder, dir.resolve("cache"), dir.resolve("state.json"), { events.offer(it) }, client).use { e ->
                e.handle(json("action" to "preview", "url" to url))
                await("preview")
                e.handle(json("action" to "download", "url" to url, "format" to "txt", "start" to 1, "end" to 6))
                assertTrue(started.await(5, TimeUnit.SECONDS))
                e.reloadRules(rules.replace("test.example", "different.example"))
                switched.countDown()
                val done = await("state", "done")
                assertTrue("expected concurrency > 1, got ${peak.get()}", peak.get() >= 2)
                val txt = folder.resolve(done.getString("file")).readText()
                val order = (1..6).map { txt.indexOf("正文/c$it") }
                assertTrue(order.all { it >= 0 })
                assertEquals(order.sorted(), order)
            }
            val errRules = """[{"name":"错误源","url":"http://test.example/",
                "crawl":{"concurrency":1},
                "search":{"url":"http://test.example/search?q=%s","method":"get","result":"article","bookName":"a","author":"i"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":"广告"}}]"""
            val stateFile = dir.resolve("err.json")
            val errEvents = LinkedBlockingQueue<JSONObject>()
            val errClient = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/book2" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>重试测试</h1><li><a href='/c403'>禁</a></li><li><a href='/c429'>限</a></li>".toResponseBody()).build()
                    "/c403" -> {
                        hits403.incrementAndGet()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                            .code(403).message("Forbidden").body("".toResponseBody()).build()
                    }
                    "/c429" -> {
                        if (hits429.incrementAndGet() == 1) Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                            .code(429).message("Too Many Requests").header("Retry-After", "1")
                            .body("".toResponseBody()).build()
                        else Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>限流恢复</div>".toResponseBody()).build()
                    }
                    else -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<div id=body>ok</div>".toResponseBody()).build()
                }
            }.build()
            OtherBooksEngine(errRules, dir.resolve("errBooks"), dir.resolve("errCache"), stateFile, { errEvents.offer(it) }, errClient).use { e ->
                e.handle(json("action" to "preview", "url" to "https://test.example/book2"))
                val preview = errEvents.poll(5, TimeUnit.SECONDS) ?: error("missing preview")
                assertEquals(preview.toString(), "preview", preview.getString("type"))
                e.handle(json("action" to "download", "url" to "https://test.example/book2",
                    "format" to "txt", "start" to 1, "end" to 2, "skipFailed" to true))
                var partial = false
                while (!partial) {
                    val ev = errEvents.poll(8, TimeUnit.SECONDS) ?: error("missing partial")
                    if (ev.getString("type") == "state") {
                        partial = ev.getJSONObject("data").getJSONArray("jobs").objectsLast().optString("state") == "partial"
                    }
                }
                assertEquals(1, hits403.get())
                assertEquals(2, hits429.get())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun snapshotResumeAndCorruptState() {
        val dir = Files.createTempDirectory("novelhub-snap").toFile()
        try {
            val tocHits = AtomicInteger()
            val url = "https://test.example/book"
            val rules = """[{"name":"甲","url":"http://test.example/",
                "crawl":{"concurrency":1},
                "search":{"url":"http://test.example/search?q=%s","method":"get","result":"article","bookName":"a","author":"i"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}}]"""
            val stateFile = dir.resolve("queue.json")
            val snapId = "12345678-1234-1234-1234-1234567890ab"
            val snapFile = dir.resolve("queue/$snapId.json").apply { parentFile.mkdirs() }
            snapFile.writeText(json("url" to url, "title" to "快照书", "author" to "作者", "intro" to "",
                "chapters" to JSONArray().put(json("title" to "第1章", "url" to "https://test.example/c1"))).toString())
            stateFile.writeText(json("format" to "txt", "disabled" to JSONArray(), "history" to JSONArray(),
                "jobs" to JSONArray().put(json("id" to snapId, "url" to url, "title" to "快照书", "source" to "甲",
                    "start" to 1, "end" to 1, "format" to "txt", "skipFailed" to false, "done" to 0, "state" to "paused"))).toString())
            val oldBookDir = dir.resolve("cache/" + "a".repeat(64)).apply { mkdirs() }
            val oldCache = oldBookDir.resolve("b".repeat(64) + ".txt").apply {
                writeText("stale")
                setLastModified(System.currentTimeMillis() - 9L * 24 * 60 * 60 * 1000)
            }
            val oldTmp = oldBookDir.resolve("c".repeat(64) + ".txt.tmp").apply {
                writeText("tmp")
                setLastModified(System.currentTimeMillis() - 2L * 60 * 60 * 1000)
            }
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                val body = if (req.url.encodedPath == "/book") {
                    tocHits.incrementAndGet()
                    "<li><a href='/c1'>第1章</a></li>"
                } else "<div id=body>快照正文</div>"
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            val doneLatch = CountDownLatch(1)
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), stateFile, {
                if (it.getString("type") == "state" &&
                    it.getJSONObject("data").getJSONArray("jobs").let { j -> j.length() > 0 && j.getJSONObject(0).optString("state") == "done" }) {
                    doneLatch.countDown()
                }
            }, client).use { e ->
                e.handle(json("action" to "resume", "id" to snapId))
                assertTrue(doneLatch.await(8, TimeUnit.SECONDS))
                assertEquals(0, tocHits.get())
                assertFalse(snapFile.exists())
                val waitExpiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while ((oldCache.exists() || oldTmp.exists()) && System.nanoTime() < waitExpiry) Thread.sleep(20)
                assertFalse(oldCache.exists())
                assertFalse(oldTmp.exists())
            }
            val badState = dir.resolve("bad.json").apply { writeText("{corrupt") }
            val noticeEvents = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books2"), dir.resolve("cache2"), badState, { noticeEvents.offer(it) }, client).use { e ->
                e.handle(json("action" to "state"))
                assertEquals("notice", noticeEvents.poll(3, TimeUnit.SECONDS)?.getString("type"))
                assertTrue(dir.resolve("bad.json.bak").exists())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun retryMissingReusesCacheAndExportsCleanFile() {
        val dir = Files.createTempDirectory("novelhub-retry").toFile()
        try {
            val c1Hits = AtomicInteger()
            val c2Hits = AtomicInteger()
            val failC2 = java.util.concurrent.atomic.AtomicBoolean(true)
            val rules = """[{"name":"补下源","url":"http://test.example/",
                "crawl":{"concurrency":2},
                "search":{"url":"http://test.example/search?q=%s","method":"get","result":"article","bookName":"a","author":"i"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}}]"""
            val url = "https://test.example/book"
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/book" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>补下测试</h1><li><a href='/c1'>第1章</a></li><li><a href='/c2'>第2章</a></li>".toResponseBody()).build()
                    "/c1" -> {
                        c1Hits.incrementAndGet()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第一章内容</div>".toResponseBody()).build()
                    }
                    "/c2" -> {
                        c2Hits.incrementAndGet()
                        if (failC2.get()) Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                            .code(404).message("Not Found").body("".toResponseBody()).build()
                        else Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第二章补全</div>".toResponseBody()).build()
                    }
                    else -> error(req.url.encodedPath)
                }
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            val folder = dir.resolve("books")
            OtherBooksEngine(rules, folder, dir.resolve("cache"), dir.resolve("queue.json"), { events.offer(it) }, client).use { e ->
                e.handle(json("action" to "preview", "url" to url))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "download", "url" to url, "format" to "txt", "start" to 1, "end" to 2, "skipFailed" to true))
                var partialJob: JSONObject? = null
                val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (partialJob == null && System.nanoTime() < deadline1) {
                    val ev = events.poll(8, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val j = ev.getJSONObject("data").getJSONArray("jobs")
                        if (j.length() > 0 && j.getJSONObject(0).optString("state") == "partial") partialJob = j.getJSONObject(0)
                    }
                }
                assertNotNull(partialJob)
                assertEquals(1, c1Hits.get())
                assertEquals(1, c2Hits.get())
                assertEquals(1, partialJob!!.getJSONArray("missing").length())
                assertEquals(2, partialJob.getJSONArray("missing").getInt(0))
                failC2.set(false)
                e.handle(json("action" to "retryMissing", "id" to partialJob.getString("id")))
                var doneJob: JSONObject? = null
                val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (doneJob == null && System.nanoTime() < deadline2) {
                    val ev = events.poll(8, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val j = ev.getJSONObject("data").getJSONArray("jobs")
                        if (j.length() >= 2 && j.getJSONObject(1).optString("state") == "done") doneJob = j.getJSONObject(1)
                    }
                }
                assertNotNull(doneJob)
                assertEquals(1, c1Hits.get())
                assertEquals(2, c2Hits.get())
                val file = folder.resolve(doneJob!!.getString("file"))
                assertFalse(file.name.contains("缺章"))
                val text = file.readText()
                assertTrue(text.contains("第一章内容") && text.contains("第二章补全"))
                assertTrue(e.consumeCompletedFiles().size >= 2)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun crossDomainBooksRunInParallel() {
        val dir = Files.createTempDirectory("novelhub-parallel").toFile()
        try {
            val rules = """[
                {"name":"甲","url":"http://a.example/","crawl":{"concurrency":1},
                 "search":{"url":"http://a.example/s?q=%s","method":"get","result":"a","bookName":"a","author":"a"},
                 "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}},
                {"name":"乙","url":"http://b.example/","crawl":{"concurrency":1},
                 "search":{"url":"http://b.example/s?q=%s","method":"get","result":"a","bookName":"a","author":"a"},
                 "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}}
            ]"""
            val inFlight = AtomicInteger()
            val peak = AtomicInteger()
            val bothStarted = CountDownLatch(2)
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                val body = when (req.url.encodedPath) {
                    "/book" -> "<h1>${req.url.host}</h1><li><a href='/c1'>第1章</a></li>"
                    else -> {
                        val n = inFlight.incrementAndGet()
                        peak.accumulateAndGet(n, Math::max)
                        bothStarted.countDown()
                        try { assertTrue(bothStarted.await(4, TimeUnit.SECONDS)) }
                        finally { inFlight.decrementAndGet() }
                        "<div id=body>ok</div>"
                    }
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), dir.resolve("q.json"), { events.offer(it) }, client).use { e ->
                e.handle(json("action" to "preview", "url" to "https://a.example/book"))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "preview", "url" to "https://b.example/book"))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "download", "url" to "https://a.example/book", "format" to "txt", "start" to 1, "end" to 1))
                e.handle(json("action" to "download", "url" to "https://b.example/book", "format" to "txt", "start" to 1, "end" to 1))
                var doneCount = 0
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (doneCount < 2 && System.nanoTime() < deadline) {
                    val ev = events.poll(10, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        doneCount = (0 until jobs.length()).count { jobs.getJSONObject(it).optString("state") == "done" }
                    }
                }
                assertEquals(2, doneCount)
                assertEquals(2, peak.get())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun timeoutDropsConcurrencyAndUsesRuleRetry() {
        val dir = Files.createTempDirectory("novelhub-timeout-aimd").toFile()
        try {
            val rules = """[{"name":"超时源","url":"http://timeout.example/",
                "crawl":{"concurrency":2,"maxAttempts":3,"retryMinInterval":150,"retryMaxInterval":300},
                "search":{"url":"http://timeout.example/s?q=%s","method":"get","result":"a","bookName":"a","author":"a"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}}]"""
            val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/book" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>超时测试</h1><li><a href='/c1'>第1章</a></li><li><a href='/c2'>第2章</a></li>".toResponseBody()).build()
                    "/c1" -> {
                        try { Thread.sleep(120) } catch (_: InterruptedException) { throw java.io.IOException("interrupted") }
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第一章</div>".toResponseBody()).build()
                    }
                    "/c2" -> throw java.net.SocketTimeoutException("read timed out")
                    else -> error(req.url.encodedPath)
                }
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), dir.resolve("q.json"),
                { events.offer(it) }, client, { _, line -> logs.add(line) }).use { e ->
                e.handle(json("action" to "preview", "url" to "https://timeout.example/book"))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "download", "url" to "https://timeout.example/book", "format" to "txt", "start" to 1, "end" to 2))
                var failedJob: JSONObject? = null
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (failedJob == null && System.nanoTime() < deadline) {
                    val ev = events.poll(10, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        if (jobs.length() > 0 && jobs.getJSONObject(0).optString("state") == "failed") failedJob = jobs.getJSONObject(0)
                    }
                }
                assertNotNull(failedJob)
                val joined = logs.joinToString("\n")
                assertTrue("missing retry 1 backoff in:\n$joined", joined.contains("第 2 章重试(1/2)") && joined.contains("延迟=150ms"))
                assertTrue("missing retry 2 backoff in:\n$joined", joined.contains("第 2 章重试(2/2)") && joined.contains("延迟=300ms"))
                assertTrue("missing elapsed time in:\n$joined", joined.contains("耗时="))
                assertTrue("AIMD did not drop concurrency in:\n$joined", joined.contains("并发=2->1"))
                assertTrue("missing start retry summary in:\n$joined", joined.contains("重试=2次(150-300ms)"))
                assertFalse("unexpected null error in:\n$joined", joined.contains("原因=null"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun abortSuppressesSiblingNullFailure() {
        val dir = Files.createTempDirectory("novelhub-abort-log").toFile()
        try {
            val rules = """[{"name":"中止源","url":"http://abort.example/",
                "crawl":{"concurrency":2},
                "search":{"url":"http://abort.example/s?q=%s","method":"get","result":"a","bookName":"a","author":"a"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}}]"""
            val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
            val ch1Entered = CountDownLatch(1)
            val ch1Exited = CountDownLatch(1)
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/book" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>中止测试</h1><li><a href='/c1'>第1章</a></li><li><a href='/c2'>第2章</a></li>".toResponseBody()).build()
                    "/c1" -> {
                        ch1Entered.countDown()
                        try {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
                            throw java.io.IOException(null as String?)
                        } catch (_: InterruptedException) {
                            throw java.io.IOException(null as String?)
                        } finally {
                            ch1Exited.countDown()
                        }
                    }
                    "/c2" -> {
                        assertTrue(ch1Entered.await(3, TimeUnit.SECONDS))
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                            .body("".toResponseBody()).build()
                    }
                    else -> error(req.url.encodedPath)
                }
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), dir.resolve("q.json"),
                { events.offer(it) }, client, { _, line -> logs.add(line) }).use { e ->
                e.handle(json("action" to "preview", "url" to "https://abort.example/book"))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "download", "url" to "https://abort.example/book", "format" to "txt", "start" to 1, "end" to 2))
                var failedJob: JSONObject? = null
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (failedJob == null && System.nanoTime() < deadline) {
                    val ev = events.poll(10, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        if (jobs.length() > 0 && jobs.getJSONObject(0).optString("state") == "failed") failedJob = jobs.getJSONObject(0)
                    }
                }
                assertNotNull(failedJob)
                assertTrue(ch1Exited.await(3, TimeUnit.SECONDS))
                Thread.sleep(50)
                val joined = logs.joinToString("\n")
                assertTrue("missing ch2 failure in:\n$joined", joined.contains("第 2 章失败"))
                assertFalse("sibling chapter logged failure:\n$joined", joined.contains("第 1 章失败"))
                assertFalse("unexpected null error in:\n$joined", joined.contains("原因=null"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun resumeFailedJobReusesCacheAndClearsError() {
        val dir = Files.createTempDirectory("novelhub-resume-failed").toFile()
        try {
            val c1Hits = AtomicInteger()
            val c2Hits = AtomicInteger()
            val failC2 = java.util.concurrent.atomic.AtomicBoolean(true)
            val rules = """[{"name":"断点源","url":"http://resume.example/",
                "crawl":{"concurrency":1},
                "search":{"url":"http://resume.example/s?q=%s","method":"get","result":"a","bookName":"a","author":"a"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","filterTxt":""}}]"""
            val url = "https://resume.example/book"
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/book" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>续传测试</h1><li><a href='/c1'>第1章</a></li><li><a href='/c2'>第2章</a></li>".toResponseBody()).build()
                    "/c1" -> {
                        c1Hits.incrementAndGet()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第一章</div>".toResponseBody()).build()
                    }
                    "/c2" -> {
                        c2Hits.incrementAndGet()
                        if (failC2.get()) Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                            .code(404).message("Not Found").body("".toResponseBody()).build()
                        else Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第二章</div>".toResponseBody()).build()
                    }
                    else -> error(req.url.encodedPath)
                }
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            val folder = dir.resolve("books")
            OtherBooksEngine(rules, folder, dir.resolve("cache"), dir.resolve("q.json"), { events.offer(it) }, client).use { e ->
                e.handle(json("action" to "preview", "url" to url))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "download", "url" to url, "format" to "txt", "start" to 1, "end" to 2))
                var failedJob: JSONObject? = null
                val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (failedJob == null && System.nanoTime() < deadline1) {
                    val ev = events.poll(8, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        if (jobs.length() > 0 && jobs.getJSONObject(0).optString("state") == "failed") failedJob = jobs.getJSONObject(0)
                    }
                }
                assertNotNull(failedJob)
                assertEquals(1, c1Hits.get())
                assertEquals(1, c2Hits.get())
                failC2.set(false)
                e.handle(json("action" to "resume", "id" to failedJob!!.getString("id")))
                var doneJob: JSONObject? = null
                val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (doneJob == null && System.nanoTime() < deadline2) {
                    val ev = events.poll(8, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        if (jobs.length() > 0 && jobs.getJSONObject(0).optString("state") == "done") doneJob = jobs.getJSONObject(0)
                    }
                }
                assertNotNull(doneJob)
                assertTrue(doneJob!!.optString("error").isEmpty())
                assertEquals(1, c1Hits.get())
                assertEquals(2, c2Hits.get())
                val text = folder.resolve(doneJob.getString("file")).readText()
                assertTrue(text.contains("第一章") && text.contains("第二章"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun paginatedChapterRetrySkipsFetchedSubPages() {
        val dir = Files.createTempDirectory("novelhub-subpage-cache").toFile()
        try {
            val p1Hits = AtomicInteger()
            val p2Hits = AtomicInteger()
            val rules = """[{"name":"分页源","url":"http://pages.example/",
                "crawl":{"concurrency":1,"maxAttempts":3,"retryMinInterval":100,"retryMaxInterval":200},
                "search":{"url":"http://pages.example/s?q=%s","method":"get","result":"a","bookName":"a","author":"a"},
                "book":{},"toc":{"item":"li a"},"chapter":{"content":"#body","nextPage":"#next","filterTxt":""}}]"""
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/book" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>分页测试</h1><li><a href='/c1.html'>第1章</a></li>".toResponseBody()).build()
                    "/c1.html" -> {
                        p1Hits.incrementAndGet()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第一页</div><a id=next href='/c1_2.html'>下一页</a>".toResponseBody()).build()
                    }
                    "/c1_2.html" -> {
                        if (p2Hits.incrementAndGet() == 1) throw java.net.SocketTimeoutException("page 2 timeout")
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<div id=body>第二页</div><a id=next href='/c2.html'>下一章</a>".toResponseBody()).build()
                    }
                    else -> error(req.url.encodedPath)
                }
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            val folder = dir.resolve("books")
            OtherBooksEngine(rules, folder, dir.resolve("cache"), dir.resolve("q.json"), { events.offer(it) }, client).use { e ->
                e.handle(json("action" to "preview", "url" to "https://pages.example/book"))
                assertEquals("preview", events.poll(5, TimeUnit.SECONDS)?.getString("type"))
                e.handle(json("action" to "download", "url" to "https://pages.example/book", "format" to "txt", "start" to 1, "end" to 1))
                var doneJob: JSONObject? = null
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (doneJob == null && System.nanoTime() < deadline) {
                    val ev = events.poll(8, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        if (jobs.length() > 0 && jobs.getJSONObject(0).optString("state") == "done") doneJob = jobs.getJSONObject(0)
                    }
                }
                assertNotNull(doneJob)
                assertEquals(1, p1Hits.get())
                assertEquals(2, p2Hits.get())
                val text = folder.resolve(doneJob!!.getString("file")).readText()
                assertTrue(text.contains("第一页") && text.contains("第二页"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun logsSearchCheckPreviewAndProbeDiagnostics() {
        val dir = Files.createTempDirectory("novelhub-search-log").toFile()
        try {
            val rules = """[{"name":"慢源","url":"https://slow.example/",
                "crawl":{"checkTimeout":15},
                "search":{"url":"https://slow.example/s?q=%s","result":"article","bookName":"a"},
                "book":{},"toc":{"item":"li a"}}]"""
            val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
            val client = Source.client().newBuilder().addInterceptor { chain ->
                val req = chain.request()
                when (req.url.encodedPath) {
                    "/s" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<article><a href='/ok'>好书</a></article><article><a href='/boom'>慢书</a></article>".toResponseBody()).build()
                    "/ok" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("<h1>好书</h1><li><a href='/c1'>第1章</a></li>".toResponseBody()).build()
                    "/boom" -> throw java.net.SocketTimeoutException("read timed out")
                    else -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("ok".toResponseBody()).build()
                }
            }.build()
            val events = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), dir.resolve("q.json"),
                { events.offer(it) }, client, { id, line -> if (id == OtherBooksEngine.SEARCH_LOG_ID) logs.add(line) }).use { e ->
                e.handle(json("action" to "search", "query" to "如果宅", "seq" to 1))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (System.nanoTime() < deadline) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "searched") break
                }
                e.handle(json("action" to "preview", "url" to "https://slow.example/ok", "seq" to 2))
                events.poll(5, TimeUnit.SECONDS)
                e.handle(json("action" to "probe"))
                val d2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < d2) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "probeDone") break
                }
                val joined = logs.joinToString("\n")
                assertTrue("missing search start:\n$joined", joined.contains("搜索开始") && joined.contains("如果宅"))
                assertTrue("missing candidate count:\n$joined", joined.contains("候选=2"))
                assertTrue("missing check pass:\n$joined", joined.contains("校验[慢源] 通过 《好书》(1章)"))
                assertTrue("missing check timeout root cause:\n$joined", joined.contains("校验[慢源] 失败") && joined.contains("SocketTimeoutException: read timed out"))
                assertTrue("missing search finish:\n$joined", joined.contains("搜索完成"))
                assertTrue("missing preview log:\n$joined", joined.contains("预览完成 《好书》"))
                assertTrue("missing probe log:\n$joined", joined.contains("测活[慢源] 可达") && joined.contains("测活完成"))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun defaultEnabledFalsePersistsOptInAndEmitsHints() {
        val dir = Files.createTempDirectory("default-disabled").toFile()
        val rules = """[
            {"name":"常驻源","url":"https://a.example/","search":{"url":"https://a.example/s?q=%s","method":"get","result":"article","bookName":"a"},"book":{},"toc":{"item":"li a"},"chapter":{"content":"#c"}},
            {"name":"受限源","url":"https://b.example/","defaultEnabled":false,"tag":"可能 403","note":"部分网络可能拒绝访问","search":{"url":"https://b.example/s?q=%s","method":"get","result":"article","bookName":"a"},"book":{},"toc":{"item":"li a"},"chapter":{"content":"#c"}}
        ]"""
        val requestedHosts = mutableListOf<String>()
        val client = Source.client().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            requestedHosts.add(req.url.host)
            val body = if (req.url.encodedPath == "/s") """<article><a href="/book">测试</a></article>"""
            else """<h1>测试</h1><li><a href="/c1">第一章</a></li>"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val stateFile = dir.resolve("queue.json")
        try {
            val events1 = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), stateFile, { events1.offer(it) }, client).use { e ->
                e.handle(json("action" to "sources"))
                val sources = events1.take().getJSONArray("data")
                assertTrue(sources.getJSONObject(0).getBoolean("defaultEnabled"))
                assertFalse(sources.getJSONObject(1).getBoolean("defaultEnabled"))
                assertEquals("可能 403", sources.getJSONObject(1).getString("tag"))
                assertEquals("部分网络可能拒绝访问", sources.getJSONObject(1).getString("note"))

                e.handle(json("action" to "state"))
                val initialDisabled = events1.take().getJSONObject("data").getJSONArray("disabled")
                assertEquals(listOf("https://b.example/"), (0 until initialDisabled.length()).map { initialDisabled.getString(it) })

                e.handle(json("action" to "search", "query" to "测试", "seq" to 1))
                val d1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < d1) {
                    if (events1.poll(5, TimeUnit.SECONDS)?.getString("type") == "searched") break
                }
                assertTrue(requestedHosts.contains("a.example"))
                assertFalse("defaultEnabled=false source should be skipped initially", requestedHosts.contains("b.example"))

                // Toggle ON and verify persistence across restart
                e.handle(json("action" to "toggleSource", "url" to "https://b.example/"))
                val enabledState = events1.take().getJSONObject("data").getJSONArray("disabled")
                assertEquals(0, enabledState.length())
            }
            val saved = JSONObject(stateFile.readText())
            assertEquals(listOf("https://b.example/"), (0 until saved.getJSONArray("enabled").length()).map { saved.getJSONArray("enabled").getString(it) })
            assertEquals(0, saved.getJSONArray("disabled").length())

            requestedHosts.clear()
            val events2 = LinkedBlockingQueue<JSONObject>()
            OtherBooksEngine(rules, dir.resolve("books"), dir.resolve("cache"), stateFile, { events2.offer(it) }, client).use { e ->
                e.handle(json("action" to "search", "query" to "测试", "seq" to 2))
                val d2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < d2) {
                    if (events2.poll(5, TimeUnit.SECONDS)?.getString("type") == "searched") break
                }
                assertTrue("opted-in source should remain enabled after reload", requestedHosts.contains("b.example"))

                e.handle(json("action" to "toggleSource", "url" to "https://b.example/"))
                val offState = events2.take().getJSONObject("data").getJSONArray("disabled")
                assertEquals(listOf("https://b.example/"), (0 until offState.length()).map { offState.getString(it) })
            }
        } finally { dir.deleteRecursively() }
    }

    private fun JSONArray.objectsLast() = getJSONObject(length()-1)
}
