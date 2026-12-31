package com.novelhub.engine

import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class ZhConverterTest {
    @Test fun convertsCharactersAndPhrasesWithoutCorruptingSimplified() {
        assertEquals("有时右逝", ZhConverter.toSimplified("有時右逝"))
        assertEquals("凡人修仙传", ZhConverter.toSimplified("凡人修仙傳"))
        assertEquals("这是一个测试，头发很长，简体字保持不变。", ZhConverter.toSimplified("這是一個測試，頭髮很長，简体字保持不变。"))
        assertEquals("乾隆皇帝与皇太后一目了然，不了解情况。", ZhConverter.toSimplified("乾隆皇帝與皇太后一目瞭然，不瞭解情況。"))
        assertEquals("如果，宅", ZhConverter.toSimplified("如果，宅"))
    }

    @Test fun detectsTraditionalAndSimplifiedAccurately() {
        val trad = "這是一段繁體中文小說內容，主角們在長安城裏經歷了無數風雨，最後終於找到了真正的答案與歸宿。"
        val simp = "这是一段简体中文小说内容，主角们在长安城里经历了无数风雨，乾隆年间终于找到了真正的答案与归宿。"
        assertTrue(ZhConverter.isTraditional(trad))
        assertFalse(ZhConverter.isTraditional(simp))
        assertFalse(ZhConverter.isTraditional("Hello world 123"))
        assertFalse(ZhConverter.isTraditional("如果，宅"))
    }

    @Test fun convertsTxtAndEpubPreservingOriginalAndMimetype() {
        val dir = Files.createTempDirectory("zhconv").toFile()
        try {
            val chFile = dir.resolve("c0.txt").apply {
                writeText("這是一段繁體中文正文內容，主角們在長安城裏經歷了無數風雨，最後終於找到了真正的答案與歸宿。乾隆皇帝也登場了。")
            }
            val saved = listOf(Saved(Chapter("第一章 開端", "https://example.org/c1"), chFile))

            // TXT with neutral title appends （简体）
            val txt = dir.resolve("如果，宅.txt")
            Export.write(txt, "txt", "如果，宅", "有時右逝", saved)
            assertTrue(ZhConverter.isTraditionalFile(txt))
            val txtOut = ZhConverter.convertFileToSimplified(txt, dir)
            assertEquals("如果，宅（简体）.txt", txtOut.name)
            assertFalse(ZhConverter.isTraditionalFile(txtOut))
            val txtBody = txtOut.readText()
            assertTrue(txtBody.contains("有时右逝") && txtBody.contains("第一章 开端") && txtBody.contains("乾隆皇帝也登场了"))
            assertTrue("original TXT must remain unchanged", txt.readText().contains("有時右逝"))

            // EPUB with Traditional filename renames cleanly and preserves STORED mimetype first
            val epub = dir.resolve("凡人修仙傳.epub")
            Export.write(epub, "epub", "凡人修仙傳", "有時右逝", saved)
            assertTrue(ZhConverter.isTraditionalFile(epub))
            val epubOut = ZhConverter.convertFileToSimplified(epub, dir)
            assertEquals("凡人修仙传.epub", epubOut.name)
            assertFalse(ZhConverter.isTraditionalFile(epubOut))
            ZipFile(epubOut).use { zip ->
                val entries = zip.entries().toList()
                assertEquals("mimetype", entries.first().name)
                assertEquals(ZipEntry.STORED, entries.first().method)
                val opf = zip.getInputStream(zip.getEntry("book.opf")).bufferedReader().readText()
                assertTrue(opf.contains("<dc:title>凡人修仙传</dc:title>"))
                assertTrue(opf.contains("<dc:creator>有时右逝</dc:creator>"))
                val nav = zip.getInputStream(zip.getEntry("nav.xhtml")).bufferedReader().readText()
                assertTrue(nav.contains("第一章 开端"))
                val chap = zip.getInputStream(zip.getEntry("c0.xhtml")).bufferedReader().readText()
                assertTrue(chap.contains("乾隆皇帝也登场了") && chap.contains("""xml:lang="zh-CN""""))
            }
            assertTrue("original EPUB must remain unchanged", ZhConverter.isTraditionalFile(epub))
        } finally { dir.deleteRecursively() }
    }

    @Test fun engineToggleDefaultsOffKeepsRawCacheAndTagsLibrary() {
        val dir = Files.createTempDirectory("zhconv-engine").toFile()
        val rules = """[{"name":"繁體源","url":"https://tw.example/",
            "search":{"url":"https://tw.example/s?q=%s","method":"get","result":"article","bookName":"a"},
            "book":{},"toc":{"item":"li a"},"chapter":{"content":"#c","filterTxt":""}}]"""
        val tradBody = "這是一段繁體中文正文內容，主角們在長安城裏經歷了無數風雨，最後終於找到了真正的答案與歸宿。"
        val client = Source.client().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val body = when (req.url.encodedPath) {
                "/s" -> """<article><a href="/book">凡人修仙傳</a></article>"""
                "/book" -> """<h1>凡人修仙傳</h1><meta property="og:novel:author" content="有時右逝"/><li><a href="/c1">第壹章 開端</a></li>"""
                "/c1" -> """<div id="c">$tradBody</div>"""
                else -> "ok"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val books = dir.resolve("books")
        val cache = dir.resolve("cache")
        val state = dir.resolve("queue.json")
        val events = LinkedBlockingQueue<JSONObject>()
        val logs = mutableListOf<String>()
        fun awaitDone(expectedHistoryCount: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                val ev = events.poll(2, TimeUnit.SECONDS) ?: continue
                if (ev.getString("type") == "error") fail("unexpected error: $ev\nlogs:\n${logs.joinToString("\n")}")
                if (ev.getString("type") == "state") {
                    val data = ev.getJSONObject("data")
                    val hist = data.getJSONArray("history")
                    if (hist.length() >= expectedHistoryCount) {
                        val last = hist.getJSONObject(hist.length() - 1)
                        assertEquals("job failed: $last\nlogs:\n${logs.joinToString("\n")}", "done", last.optString("state"))
                        return
                    }
                    val jobs = data.getJSONArray("jobs")
                    if (jobs.length() >= expectedHistoryCount) {
                        val last = jobs.getJSONObject(jobs.length() - 1)
                        if (last.optString("state") == "done") return
                        if (last.optString("state") == "failed") fail("job failed: $last\nlogs:\n${logs.joinToString("\n")}")
                    }
                }
            }
            fail("timed out waiting for job #$expectedHistoryCount\nlogs:\n${logs.joinToString("\n")}")
        }
        try {
            OtherBooksEngine(rules, books, cache, state, { events.offer(it) }, client, { id, line -> logs.add("[$id] $line") }).use { e ->
                // Default OFF
                e.handle(json("action" to "state"))
                assertFalse(events.take().getJSONObject("data").getBoolean("toSimplified"))

                e.handle(json("action" to "format", "format" to "txt"))
                events.take()
                e.handle(json("action" to "search", "query" to "凡人", "seq" to 1))
                while (events.poll(5, TimeUnit.SECONDS)?.getString("type") != "searched") {}
                e.handle(json("action" to "preview", "url" to "https://tw.example/book", "seq" to 2))
                var previewTitle = ""
                while (true) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: fail("preview timeout") as Nothing
                    if (ev.getString("type") == "preview") {
                        previewTitle = ev.getJSONObject("data").getString("title")
                        break
                    }
                }
                assertEquals("预览不应被繁转简修改", "凡人修仙傳", previewTitle)

                e.handle(json("action" to "download", "url" to "https://tw.example/book", "start" to 1, "end" to 1, "format" to "txt", "seq" to 3))
                awaitDone(1)
                e.handle(json("action" to "library"))
                var lib = JSONObject("""{"data":[]}""").getJSONArray("data")
                while (true) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: fail("library timeout") as Nothing
                    if (ev.getString("type") == "library") { lib = ev.getJSONArray("data"); break }
                }
                assertEquals(1, lib.length())
                assertEquals("凡人修仙傳.txt", lib.getJSONObject(0).getString("name"))
                assertTrue(lib.getJSONObject(0).getBoolean("traditional"))

                // Enable global toggle -> subsequent export converts without changing cache
                e.handle(json("action" to "toSimplified", "enabled" to true))
                var savedToggle = false
                while (true) {
                    val ev = events.poll(5, TimeUnit.SECONDS) ?: fail("state timeout") as Nothing
                    if (ev.getString("type") == "state") { savedToggle = ev.getJSONObject("data").getBoolean("toSimplified"); break }
                }
                assertTrue(savedToggle)
                assertTrue(JSONObject(state.readText()).getBoolean("toSimplified"))

                e.handle(json("action" to "download", "url" to "https://tw.example/book", "start" to 1, "end" to 1, "format" to "txt", "seq" to 4))
                awaitDone(2)
                val simpFile = File(books, "凡人修仙传.txt")
                assertTrue("expected simplified exported file", simpFile.isFile)
                assertTrue(simpFile.readText().contains("有时右逝") && simpFile.readText().contains("长安城里"))
                assertFalse(ZhConverter.isTraditionalFile(simpFile))

                // Cache file must still hold original Traditional text
                val cachedFiles = cache.walkTopDown().filter { it.isFile && it.extension == "txt" }.toList()
                assertEquals(1, cachedFiles.size)
                assertTrue("chapter cache must remain Traditional", cachedFiles.single().readText().contains("這是一段繁體中文"))

                // Manual conversion via library helper
                val manual = e.convertLibraryFile("凡人修仙傳.txt")
                assertTrue(manual.isFile && !ZhConverter.isTraditionalFile(manual))
            }
        } finally { dir.deleteRecursively() }
    }
}
