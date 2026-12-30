package com.novelhub.android.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset
import java.nio.file.Files

class TxtBookIndexTest {
    @Test fun indexesUtf8ChineseChaptersAndPreservesPreface() {
        val file = Files.createTempFile("novelhub-utf8-", ".txt").toFile()
        try {
            val prefix = "书名：测试小说\n作者：匿名\n" + "这是一段足够长的简介文字用来触发序言识别。".repeat(5) + "\n"
            val ch1 = "第一章 重返校园\n阳光洒在操场上。\n第二行内容。\n"
            val ch2 = "第二章 旧友重逢\n熟悉的笑声响起。\n"
            file.writeText(prefix + ch1 + ch2, Charsets.UTF_8)

            val index = TxtBookIndex.build(file)
            assertEquals(Charsets.UTF_8, index.charset)
            assertEquals(3, index.chapters.size)
            assertEquals("序言 / 开始", index.chapters[0].title)
            assertEquals("第一章 重返校园", index.chapters[1].title)
            assertEquals("第二章 旧友重逢", index.chapters[2].title)
            assertTrue(index.readChapter(1).contains("阳光洒在操场上。"))
            assertTrue(index.readChapter(2).contains("熟悉的笑声响起。"))
        } finally {
            file.delete()
        }
    }

    @Test fun detectsGb18030AndReadsExactText() {
        val file = Files.createTempFile("novelhub-gbk-", ".txt").toFile()
        try {
            val gb = Charset.forName("GB18030")
            val content = "第1章 初见\n窗外下着小雨，街道安静下来。\n第2章 启程\n天亮之后出发。\n"
            file.writeBytes(content.toByteArray(gb))

            val index = TxtBookIndex.build(file)
            assertEquals("GB18030", index.charset.name())
            assertEquals(2, index.chapters.size)
            assertTrue(index.readChapter(0).contains("窗外下着小雨"))
            assertTrue(index.readChapter(1).contains("天亮之后出发"))
        } finally {
            file.delete()
        }
    }

    @Test fun chunksLargePlainTextWithoutHeadings() {
        val file = Files.createTempFile("novelhub-plain-", ".txt").toFile()
        try {
            val line = "这是一行没有章节标题的正文内容用来测试自动分段切片功能。\n"
            file.writeText(line.repeat(1200), Charsets.UTF_8)

            val index = TxtBookIndex.build(file)
            assertTrue("expected multiple chunks, got ${index.chapters.size}", index.chapters.size >= 2)
            assertEquals("第 1 部分", index.chapters[0].title)
            assertTrue(index.readChapter(0).contains("没有章节标题的正文内容"))
        } finally {
            file.delete()
        }
    }
}
