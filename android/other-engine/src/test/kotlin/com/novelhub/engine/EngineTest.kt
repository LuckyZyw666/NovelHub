package com.novelhub.engine

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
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
                assertEquals(1005, zip.size())
                assertNotNull(zip.getEntry("c1000.xhtml"))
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
    private fun JSONArray.objectsLast() = getJSONObject(length()-1)
}
