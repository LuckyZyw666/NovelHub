package com.novelhub.engine

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WikisourceTest {
    private fun client(handler: (Request) -> Pair<Int, String>): OkHttpClient =
        Source.client().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals(WikisourceSource.USER_AGENT, req.header("User-Agent"))
            val (code, body) = handler(req)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .body(body.toResponseBody()).build()
        }.build()

    @Test fun zhSearchEditionPreviewAndChapterClean() {
        val http = client { req ->
            when (req.url.encodedPath) {
                "/w/api.php" -> {
                    assertEquals("zh-hans", req.url.queryParameter("variant"))
                    val q = req.url.queryParameter("srsearch").orEmpty()
                    if (q.startsWith("intitle:")) {
                        200 to """{"query":{"search":[
                            {"title":"水滸傳","snippet":"四大名著之一"},
                            {"title":"水滸傳/第001回","snippet":"子页应过滤"},
                            {"title":"某金融借款纠纷判决书","snippet":"噪声应过滤"}
                        ]}}"""
                    } else 200 to """{"query":{"search":[]}}"""
                }
                "/w/index.php" -> {
                    assertEquals("render", req.url.queryParameter("action"))
                    assertEquals("zh-hans", req.url.queryParameter("variant"))
                    when (req.url.queryParameter("title")) {
                        "水滸傳" -> 200 to """<div id="headerContainer"><table><tr><td><b>水浒传</b></td></tr></table></div>
                            <ul><li><a href="/wiki/%E6%B0%B4%E6%BB%B8%E5%82%B3_(100%E5%9B%9E%E6%9C%AC)">100回本</a></li></ul>"""
                        "水滸傳 (100回本)" -> 200 to """<div id="headerContainer">
                            <table><tr><td><b>水浒传 (100回本)</b><a href="/wiki/Author:施耐庵">施耐庵</a></td></tr></table>
                            <table><tr><td>《水浒传》明代长篇小说。<ul id="plainSister"><li>姊妹计划</li></ul></td></tr></table></div>
                            <ol>
                              <li><a href="/wiki/%E6%B0%B4%E6%BB%B8%E5%82%B3_(100%E5%9B%9E%E6%9C%AC)/%E7%AC%AC001%E5%9B%9E">第一回</a></li>
                              <li><a href="/wiki/%E6%B0%B4%E6%BB%B8%E5%82%B3_(100%E5%9B%9E%E6%9C%AC)/%E7%AC%AC002%E5%9B%9E" class="new">缺失回</a></li>
                            </ol>"""
                        "水滸傳 (100回本)/第001回" -> 200 to """<div id="headerContainer">页眉</div>
                            <p>张天师祈禳瘟疫<sup class="reference">[1]</sup></p>
                            <p>洪太尉误走妖魔。</p>
                            <div class="noprint">导航</div><div id="footerContainer">页脚</div>"""
                        else -> 404 to ""
                    }
                }
                else -> 404 to ""
            }
        }
        val source = WikisourceSource("中文维基文库", "zh.wikisource.org", http, variant = "zh-hans")
        assertTrue(source.owns("https://zh.wikisource.org/wiki/水滸傳"))
        assertFalse(source.owns("https://en.wikisource.org/wiki/Pride_and_Prejudice"))
        val rows = source.search("水浒传", 1)
        assertEquals(1, rows.size)
        assertEquals("水滸傳", rows.single().getString("bookName"))

        val book = source.preview(rows.single().getString("url"), 2, rows.single())
        assertEquals("水浒传 (100回本)", book.title)
        assertEquals("施耐庵", book.author)
        assertTrue(book.intro.contains("《水浒传》") && !book.intro.contains("姊妹计划"))
        assertEquals(listOf("第一回"), book.chapters.map { it.title })

        val text = source.chapter(book.chapters.single(), 3)
        assertEquals("张天师祈禳瘟疫\n洪太尉误走妖魔。", text)
    }

    @Test fun classicCatalogEngineFlowIsolatesSourcesAndJobs() {
        val dir = Files.createTempDirectory("novelhub-classic").toFile()
        try {
            val prose = "It is a truth universally acknowledged, that a single man in possession of a good fortune, must be in want of a wife. ".repeat(4)
            val http = client { req ->
                when (req.url.encodedPath) {
                    "/w/api.php" -> {
                        assertNull(req.url.queryParameter("variant"))
                        200 to """{"query":{"search":[{"title":"Sample Essay","snippet":"Public domain"}]}}"""
                    }
                    "/w/index.php" -> 200 to """<div id="headerContainer"><table><tr><td><b>Sample Essay</b><a href="/wiki/Author:Jane_Austen">Jane Austen</a></td></tr></table></div>
                        <p>$prose</p>"""
                    else -> 404 to ""
                }
            }
            val events = LinkedBlockingQueue<org.json.JSONObject>()
            val webRules = """[{"name":"普通源","url":"https://other.example/","search":{"url":"https://other.example/s?q=%s","result":"a","bookName":"a"},"book":{},"toc":{"item":"a"},"chapter":{"content":"#b","filterTxt":""}}]"""
            val enClassic = WikisourceSource("英文维基文库", "en.wikisource.org", http, variant = null)
            OtherBooksEngine(webRules, dir.resolve("books"), dir.resolve("cache"), dir.resolve("queue.json"),
                { events.offer(it) }, http, { _, _ -> }, listOf(enClassic)).use { engine ->
                engine.handle(json("action" to "classicSources"))
                assertEquals("classicSources", events.poll(3, TimeUnit.SECONDS)?.getString("type"))

                engine.handle(json("action" to "search", "query" to "Sample", "catalog" to "classic", "seq" to 1))
                var items = 0
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                while (System.nanoTime() < deadline) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "results") {
                        assertEquals("classic", ev.getJSONObject("data").getString("catalog"))
                        items += ev.getJSONObject("data").getJSONArray("items").length()
                    }
                    if (ev.getString("type") == "searched") break
                }
                assertEquals(1, items)

                val url = "https://en.wikisource.org/wiki/Sample_Essay"
                engine.handle(json("action" to "preview", "url" to url, "seq" to 2))
                val prev = events.poll(5, TimeUnit.SECONDS)!!
                assertEquals("preview", prev.getString("type"))
                assertEquals("classic", prev.getJSONObject("data").getString("catalog"))
                assertEquals("Jane Austen", prev.getJSONObject("data").getString("author"))

                engine.handle(json("action" to "download", "url" to url, "format" to "txt",
                    "start" to 1, "end" to 1, "catalog" to "classic", "seq" to 3))
                var doneCatalog = ""
                var outName = ""
                val d2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                while (outName.isEmpty() && System.nanoTime() < d2) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        val jobs = ev.getJSONObject("data").getJSONArray("jobs")
                        if (jobs.length() > 0 && jobs.getJSONObject(0).optString("state") == "done") {
                            doneCatalog = jobs.getJSONObject(0).getString("catalog")
                            outName = jobs.getJSONObject(0).getString("file")
                        }
                    }
                }
                assertEquals("classic", doneCatalog)
                assertTrue(dir.resolve("books/$outName").readText().contains("single man"))

                engine.handle(json("action" to "toggleClassic", "url" to enClassic.url))
                var classicDisabledLen = 0
                val d3 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (classicDisabledLen == 0 && System.nanoTime() < d3) {
                    val ev = events.poll(3, TimeUnit.SECONDS) ?: break
                    if (ev.getString("type") == "state") {
                        classicDisabledLen = ev.getJSONObject("data").getJSONArray("classicDisabled").length()
                    }
                }
                assertEquals(1, classicDisabledLen)
            }
        } finally { dir.deleteRecursively() }
    }
}
