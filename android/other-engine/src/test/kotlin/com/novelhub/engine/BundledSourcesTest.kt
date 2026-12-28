package com.novelhub.engine

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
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
}
