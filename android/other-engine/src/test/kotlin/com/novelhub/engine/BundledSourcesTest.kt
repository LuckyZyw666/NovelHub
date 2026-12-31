package com.novelhub.engine

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.util.Base64

class BundledSourcesTest {
    private val rules = JSONArray(File("../app/src/main/assets/rules/main.json").readText())

    private fun source(name: String, page: (Request) -> String): Source {
        val rule = (0 until rules.length()).map { rules.getJSONObject(it) }.single { it.getString("name") == name }
        val client = Source.client().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            assertTrue(request.url.isHttps)
            assertEquals(rule.getString("url"), "https://${request.url.host}/")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(page(request).toResponseBody()).build()
        }.build()
        return Source(rule, client)
    }

    @Test fun fsshu() {
        val source = source("笔趣屋") { req ->
            when (val path = req.url.encodedPath) {
                "/search.php" -> {
                    assertEquals("西游记", req.url.queryParameter("q"))
                    """<div class="box hot"><dl><dd><h3><a href="/biquge/1_2/">[其他]西游记</a></h3></dd>
                        <dd class="book_other">作者：<span>吴承恩</span></dd></dl></div>"""
                }
                "/biquge/1_2/" -> """<meta property="og:novel:book_name" content="西游记">
                    <div class="book_list2"><ul><li><a href="c1.html">第一回</a></li></ul></div>
                    <ul class="pagination"><li class="page-item active">1</li><li><a href="index_2.html">2</a></li></ul>"""
                "/biquge/1_2/index_2.html" -> """<div class="book_list2"><ul><li><a href="c2.html">第二回</a></li></ul></div>"""
                "/biquge/1_2/c1.html" -> """<article class="font_max">第(1/2)页甲</article><a id="next1" href="c1_2.html">下一章</a>"""
                "/biquge/1_2/c1_2.html" -> """<article class="font_max">乙</article><a id="next1" href="c2.html">下一章</a>"""
                else -> error(path)
            }
        }
        val row = source.search("西游记", 1).single()
        assertEquals("西游记", row.getString("bookName"))
        assertEquals("吴承恩", row.getString("author"))
        val book = source.preview(row.getString("url"), 2, row)
        assertEquals(listOf("第一回", "第二回"), book.chapters.map { it.title })
        assertEquals("甲\n乙", source.chapter(book.chapters.first(), 3))
    }

    @Test fun suduguu() {
        val source = source("速读谷") { req ->
            val author = "<p>完结</p><p><a>作者：甲</a></p>"
            when (val path = req.url.encodedPath) {
                "/i/sor.aspx" -> {
                    assertEquals("甲", req.url.queryParameter("key"))
                    """<div class="container"><div class="item"><div class="itemtxt"><h3><a href="/42/">测试书</a></h3>$author</div></div></div>"""
                }
                "/42/" -> """<div class="itemtxt"><h1><a>测试书</a></h1>$author</div>
                    <div id="list"><ul><li><a href="/42/1.html">第一章</a></li></ul></div>"""
                "/42/1.html" -> """<div class="con"><p>甲</p></div><div class="prenext"><span></span><a>目录</a><span><a href="1-2.html">下一页</a></span></div>"""
                "/42/1-2.html" -> """<div class="con"><p>乙</p></div><div class="prenext"><span></span><a>目录</a><span><a href="2.html">下一章</a></span></div>"""
                else -> error(path)
            }
        }
        val row = source.search("甲", 1).single()
        assertEquals("甲", row.getString("author"))
        val book = source.preview(row.getString("url"), 2)
        assertEquals("甲", book.author)
        assertEquals("甲\n乙", source.chapter(book.chapters.single(), 3))
    }

    @Test fun ranwen() {
        fun chapters(n: Int) = """<ul class="chapterlist"><li><a href="/book/42/$n.html">第${n}章</a></li></ul>"""
        val source = source("燃文小说网") { req ->
            assertFalse(req.header("User-Agent")!!.contains("Mobile"))
            when (val path = req.url.encodedPath) {
                "/search.html" -> {
                    val form = req.body as FormBody
                    assertEquals(mapOf("s" to "测试书", "submit" to "搜索"), (0 until form.size).associate { form.name(it) to form.value(it) })
                    """<table class="grid"><tr><td><a href="/book/42/">测试书</a></td><td><a>第三章</a></td><td>甲</td></tr></table>"""
                }
                "/book/42/" -> """<meta property="og:title" content="测试书"><div id="info"><h1>测试书<small><a>甲</a></small></h1></div>
                    ${chapters(1)}<a class="btn" href="index_1.html">查看更多章节...</a>"""
                "/book/42/index_1.html" -> """${chapters(2)}<select class="form-control"><option selected>2</option><option>3</option></select>
                    <span><a href="index_2.html">下一页</a></span>"""
                "/book/42/index_2.html" -> chapters(3)
                "/book/42/1.html" -> {
                    val data = Base64.getEncoder().encodeToString("<br />正文".toByteArray())
                    """<div id="htmlContent"><script>document.writeln(qsbs.bb('$data'));</script></div>"""
                }
                else -> error(path)
            }
        }
        val row = source.search("测试书", 1).single()
        assertEquals("第三章", row.getString("latestChapter"))
        val book = source.preview(row.getString("url"), 2)
        assertEquals("测试书", book.title)
        assertEquals(listOf("第1章","第2章","第3章"), book.chapters.map { it.title })
        assertEquals("正文", source.chapter(book.chapters.first(), 3))
    }

    @Test fun luoxiadushu() {
        val source = source("落霞读书") { req ->
            when (val path = req.url.encodedPath) {
                "/" -> {
                    assertEquals("平凡的世界", req.url.queryParameter("s"))
                    """<div class="search-list-cat"><ul><li class="cat-search-item"><a href="https://luoxiadushu.com/pingfan/">平凡的世界</a></li></ul></div>"""
                }
                "/pingfan/" -> """<div class="book-describe"><h1>平凡的世界</h1><p>作者：路遥</p><div class="describe-html">简介</div></div>
                    <div class="book-list clearfix"><ul><li><a href="https://luoxiadushu.com/pingfan/1.htm">第一章</a></li></ul></div>"""
                "/pingfan/1.htm" -> """<h1 id="nr_title">第一章</h1><div id="nr1"><p>👻 落·霞^读·书-l u o x i a d u s h u . c o m- …</p><p>正文第一段</p></div>"""
                else -> error(path)
            }
        }
        val row = source.search("平凡的世界", 1).single()
        assertEquals("平凡的世界", row.getString("bookName"))
        val book = source.preview(row.getString("url"), 2, row)
        assertEquals("路遥", book.author)
        assertEquals("简介", book.intro)
        assertEquals("正文第一段", source.chapter(book.chapters.single(), 3))
    }

    @Test fun luoxia123() {
        val source = source("落霞小说") { req ->
            assertFalse(req.header("User-Agent")!!.contains("Mobile"))
            when (val path = req.url.encodedPath) {
                "/e/search/index.php" -> """<table class="table"><tbody><tr><td><a href="/pingfan/">平凡的世界</a></td><td><a>终章</a></td><td>路遥</td></tr></tbody></table>"""
                "/pingfan/" -> """<meta property="og:title" content="平凡的世界"/><div class="panel-heading"><h1>平凡的世界 <small>作者:<a>路遥</a></small></h1></div>
                    <p class="m-summary">简介</p><ul class="list-group"><li><a href="/pingfan/1.html">第一章</a></li></ul>"""
                "/pingfan/1.html" -> """<div class="panel-footer"><h1>第一章</h1></div><div id="content" class="panel-body">第一段<br /><br />第二段<div>广告</div></div>"""
                else -> error(path)
            }
        }
        val row = source.search("平凡的世界", 1).single()
        assertEquals("路遥", row.getString("author"))
        val book = source.preview(row.getString("url"), 2, row)
        assertEquals("平凡的世界", book.title)
        assertEquals("路遥", book.author)
        assertEquals("第一段\n\n第二段", source.chapter(book.chapters.single(), 3).replace(Regex("\\n{2,}"), "\n\n"))
    }

    @Test fun nunubook() {
        val source = source("努努书坊") { req ->
            when (val path = req.url.encodedPath) {
                "/e/search/index.php" -> """<div class="s-nv-list"><ul><li><a href="https://www.nunubook.com/xiandai/3692/">
                    <div class="book-base-info"><h3 class="book-title"><span class="title">活着</span></h3><h5 class="book-author">作者:余华</h5><p>长长简介</p></div></a></li></ul></div>"""
                "/xiandai/3692/" -> """<meta property="og:title" content="活着"/><div class="detail-book-author"><span>作者：余华</span></div>
                    <div class="cover-book-desc"><p>简介</p></div><ul class="list"><li><a href="/xiandai/3692/1.html">前言</a></li></ul>"""
                "/xiandai/3692/1.html" -> """<h2 id="title">前言</h2><div class="read_page_con" id="text"><script>ad()</script><p>正文内容</p></div>"""
                else -> error(path)
            }
        }
        val row = source.search("活着", 1).single()
        assertEquals("活着", row.getString("bookName"))
        assertEquals("余华", row.getString("author"))
        val book = source.preview(row.getString("url"), 2, row)
        assertEquals("活着", book.title)
        assertEquals("余华", book.author)
        assertEquals("正文内容", source.chapter(book.chapters.single(), 3))
    }

    @Test fun piaotiaGbkSearchAndSingleHit() {
        val gbk = Charset.forName("GBK")
        var mode = "multi"
        val source = source("飘天文学") { req ->
            when (val path = req.url.encodedPath) {
                "/modules/article/search.php" -> {
                    val raw = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
                    assertTrue("expected GBK encoded 凡人 in $raw", raw.contains("searchkey=%B7%B2%C8%CB"))
                    if (mode == "single") {
                        """<h1>凡人修仙传</h1><table><tr><td>作&nbsp;&nbsp;&nbsp; 者：忘语</td></tr></table>"""
                    } else {
                        """<table class="grid"><tr><th>文章名称</th><th>最新章节</th><th>作者</th></tr>
                           <tr><td><a href="https://www.piaotia.com/bookinfo/9/9102.html">凡人修仙传</a></td><td><a>终章</a></td><td>忘语</td></tr></table>"""
                    }
                }
                "/bookinfo/9/9102.html" -> """<h1>凡人修仙传</h1><table><tr><td>作&nbsp;&nbsp;&nbsp; 者：忘语</td></tr></table>"""
                "/html/9/9102/index.html" -> """<div class="centent"><ul><li><a href="1.html">第一章</a></li></ul></div>"""
                "/html/9/9102/1.html" -> """<html><div id="guild">导航</div><a id="st">繁體中文</a><H1>凡人修仙传 第一章</H1><script>ad()</script>&nbsp;&nbsp;&nbsp;&nbsp;“正文开始”<br /><br />第二段<div id="feit2">页脚</div></html>"""
                else -> error(path)
            }
        }
        val row = source.search("凡人", 1).single()
        assertEquals("凡人修仙传", row.getString("bookName"))
        assertEquals("忘语", row.getString("author"))
        val book = source.preview(row.getString("url"), 2, row)
        assertEquals("第一章", book.chapters.single().title)
        val text = source.chapter(book.chapters.single(), 3)
        assertTrue(text.contains("“正文开始”") && text.contains("第二段") && !text.contains("繁體中文") && !text.contains("页脚"))
        assertEquals(gbk, Charset.forName("GBK"))

        mode = "single"
        val singleClient = Source.client().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/modules/article/search.php") {
                val target = "https://www.piaotia.com/bookinfo/9/9102.html"
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                    .header("Location", target).body("".toResponseBody()).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""<h1>凡人修仙传</h1><table><tr><td>作&nbsp;&nbsp;&nbsp; 者：忘语</td></tr></table>""".toResponseBody()).build()
            }
        }.build()
        val rule = (0 until rules.length()).map { rules.getJSONObject(it) }.single { it.getString("name") == "飘天文学" }
        val singleHit = Source(rule, singleClient).search("凡人", 2).single()
        assertEquals("https://www.piaotia.com/bookinfo/9/9102.html", singleHit.getString("url"))
        assertEquals("凡人修仙传", singleHit.getString("bookName"))
        assertEquals("忘语", singleHit.getString("author"))
    }

    @Test fun hjwzwSingleAndMultiHit() {
        val source = source("黄金屋中文") { req ->
            when (val path = req.url.encodedPath) {
                "/List/%E5%A6%82%E6%9E%9C%E5%AE%85" -> """
                    <meta property="og:url" content="https://tw.hjwzw.com/Book/2003"/>
                    <meta property="og:novel:book_name" content="如果，宅"/>
                    <meta property="og:novel:author" content="有時右逝"/>
                    <meta property="og:description" content="经典回忆录"/>"""
                "/List/%E5%87%A1%E4%BA%BA" -> """
                    <div class="list-book"><div class="list-book-name"><a href="/Book/1644">凡人修仙傳</a></div></div>"""
                "/Book/2003" -> """
                    <meta property="og:novel:book_name" content="如果，宅"/>
                    <meta property="og:novel:author" content="有時右逝"/>
                    <meta property="og:description" content="经典回忆录"/>"""
                "/Book/Chapter/2003" -> """<table><tr><td><a href="/Book/Read/2003,583556">如果，宅（前言）</a></td></tr></table>"""
                "/Book/Read/2003,583556" -> """<h1>如果，宅（前言）</h1>
                    <div style="font-size: 20px; text-indent: 2em;">請記住本站域名: <b>黃金屋</b><p/>我要搜書：<p/>我在高考以后加入的第一個WOW的工會。</div>
                    <div style="font-size: 20px; text-indent: 2em;">請記住本站域名: <b>黃金屋</b></div>"""
                else -> error(path)
            }
        }
        val single = source.search("如果宅", 1).single()
        assertEquals("https://tw.hjwzw.com/Book/2003", single.getString("url"))
        assertEquals("如果，宅", single.getString("bookName"))
        assertEquals("有時右逝", single.getString("author"))
        val multi = source.search("凡人", 2).single()
        assertEquals("https://tw.hjwzw.com/Book/1644", multi.getString("url"))
        val book = source.preview(single.getString("url"), 3, single)
        assertEquals(listOf("如果，宅（前言）"), book.chapters.map { it.title })
        val text = source.chapter(book.chapters.single(), 4)
        assertTrue(text.contains("WOW") && !text.contains("黃金屋") && !text.contains("我要搜書"))
    }

    @Test fun networkSensitiveDefaultsAndTimeouts() {
        val byName = (0 until rules.length()).map { rules.getJSONObject(it) }.associateBy { it.getString("name") }
        val d8 = Source(byName.getValue("第八中文网"), Source.client())
        assertEquals(12_000L, d8.checkTimeoutMs)

        val bqg52Rule = byName.getValue("笔趣阁52")
        assertTrue(bqg52Rule.getBoolean("desktopLayout"))
        assertFalse(bqg52Rule.getBoolean("defaultEnabled"))
        assertTrue(bqg52Rule.getString("tag").isNotBlank() && bqg52Rule.getString("note").isNotBlank())
        val bqg52Client = Source.client().newBuilder().addInterceptor { chain ->
            val req = chain.request()
            assertFalse("笔趣阁52 should use desktop UA", req.header("User-Agent")!!.contains("Mobile"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                .body("".toResponseBody()).build()
        }.build()
        val err = runCatching { Source(bqg52Rule, bqg52Client).search("凡人", 1) }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err!!.message!!.contains("HTTP 403") && err.message!!.contains("网络/IP"))

        for (name in listOf("飘天文学", "黄金屋中文")) {
            val s = Source(byName.getValue(name), Source.client())
            assertFalse("$name should default to disabled", s.defaultEnabled)
            assertTrue("$name should have tag", s.tag.isNotBlank())
            assertTrue("$name should have note", s.note.isNotBlank())
        }
    }
}
