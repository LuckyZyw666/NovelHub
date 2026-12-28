// SPDX-License-Identifier: AGPL-3.0-only
package com.novelhub.engine

import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class Saved(val chapter: Chapter, val file: File)

internal object Export {
    fun write(output: File, format: String, title: String, author: String, items: List<Saved>) {
        require(items.isNotEmpty()) { "没有可导出的章节" }
        if (format == "txt") {
            output.bufferedWriter().use { writer ->
                writer.appendLine(title).appendLine(author)
                items.forEach {
                    writer.appendLine().appendLine(it.chapter.title)
                    it.file.bufferedReader().use { input -> input.copyTo(writer) }
                    writer.appendLine()
                }
            }
            return
        }
        require(format == "epub")
        ZipOutputStream(output.outputStream().buffered()).use { zip ->
            val mime = "application/epub+zip".toByteArray()
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zip.write(mime)
            zip.closeEntry()
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry("META-INF/container.xml", """<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            val manifest = StringBuilder()
            val spine = StringBuilder()
            val nav = StringBuilder()
            items.forEachIndexed { i, item ->
                val heading = xml(item.chapter.title)
                manifest.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""")
                spine.append("""<itemref idref="c$i"/>""")
                nav.append("""<li><a href="c$i.xhtml">$heading</a></li>""")
                val content = item.file.useLines { lines ->
                    lines.filter { it.isNotBlank() }.joinToString("") { "<p>"+xml(it.trim())+"</p>" }
                }
                entry("c$i.xhtml", xhtml(heading, "<h1>$heading</h1>$content"))
            }
            entry("nav.xhtml", xhtml("目录", """<nav epub:type="toc"><h1>目录</h1><ol>$nav</ol></nav>"""))
            entry("book.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">urn:uuid:${UUID.randomUUID()}</dc:identifier>
                <dc:title>${xml(title)}</dc:title><dc:creator>${xml(author.ifBlank { "佚名" })}</dc:creator><dc:language>zh-CN</dc:language>
                <meta property="dcterms:modified">${Instant.now().truncatedTo(ChronoUnit.SECONDS)}</meta>
              </metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
              $manifest</manifest><spine>$spine</spine></package>""")
        }
    }

    private fun xhtml(title: String, content: String) =
        """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-CN">
            <head><title>$title</title></head><body>$content</body></html>"""

    private fun xml(s: String) = s.filter { it >= ' ' || it == '\n' || it == '\t' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
