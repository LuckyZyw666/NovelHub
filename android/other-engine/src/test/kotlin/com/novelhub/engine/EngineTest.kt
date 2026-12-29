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

    private fun JSONArray.objectsLast() = getJSONObject(length()-1)
}
