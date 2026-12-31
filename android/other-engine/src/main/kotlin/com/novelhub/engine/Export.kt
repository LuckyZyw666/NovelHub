// SPDX-License-Identifier: AGPL-3.0-only
package com.novelhub.engine

import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class Saved(val chapter: Chapter, val file: File)

internal object Export {
    fun write(
        output: File,
        format: String,
        title: String,
        author: String,
        items: List<Saved>,
        transform: ((String) -> String)? = null
    ) {
        require(items.isNotEmpty()) { "没有可导出的章节" }
        val conv: (String) -> String = transform ?: { it }
        if (format == "txt") {
            BufferedWriter(OutputStreamWriter(BufferedOutputStream(output.outputStream(), 64 * 1024), Charsets.UTF_8), 64 * 1024).use { writer ->
                writer.write(conv(title))
                writer.write("\n")
                writer.write(conv(author))
                writer.write("\n")
                items.forEach {
                    writer.write("\n")
                    writer.write(conv(it.chapter.title))
                    writer.write("\n")
                    if (transform == null) {
                        it.file.bufferedReader(Charsets.UTF_8, 16 * 1024).use { input -> input.copyTo(writer, 16 * 1024) }
                    } else {
                        it.file.bufferedReader(Charsets.UTF_8, 16 * 1024).useLines { lines ->
                            lines.forEach { line ->
                                writer.write(transform(line))
                                writer.write("\n")
                            }
                        }
                    }
                    writer.write("\n")
                }
            }
            return
        }
        require(format == "epub")
        ZipOutputStream(BufferedOutputStream(output.outputStream(), 64 * 1024)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)
            val mime = "application/epub+zip".toByteArray(Charsets.UTF_8)
            zip.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mime.size.toLong()
                crc = CRC32().apply { update(mime) }.value
            })
            zip.write(mime)
            zip.closeEntry()
            val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                writer.write(text)
                writer.flush()
                zip.closeEntry()
            }
            val bookId = "urn:uuid:${UUID.randomUUID()}"
            val bookTitle = xml(conv(title))
            val bookAuthor = xml(conv(author).ifBlank { "佚名" })
            entry("META-INF/container.xml", """<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            val manifest = StringBuilder()
            val spine = StringBuilder()
            val nav = StringBuilder()
            val ncxNav = StringBuilder()
            items.forEachIndexed { i, item ->
                val heading = xml(conv(item.chapter.title))
                manifest.append("""<item id="c$i" href="c$i.xhtml" media-type="application/xhtml+xml"/>""")
                spine.append("""<itemref idref="c$i"/>""")
                nav.append("""<li><a href="c$i.xhtml">$heading</a></li>""")
                ncxNav.append("""<navPoint id="np$i" playOrder="${i + 1}"><navLabel><text>$heading</text></navLabel><content src="c$i.xhtml"/></navPoint>""")
                zip.putNextEntry(ZipEntry("c$i.xhtml"))
                writer.write("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-CN"><head><title>$heading</title><style>body{line-height:1.7}p{margin:0 0 .8em;text-indent:2em}</style></head><body><h1>$heading</h1>""")
                item.file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            writer.write("<p>")
                            writer.write(xml(conv(trimmed)))
                            writer.write("</p>")
                        }
                    }
                }
                writer.write("</body></html>")
                writer.flush()
                zip.closeEntry()
            }
            entry("nav.xhtml", xhtml("目录", """<nav epub:type="toc"><h1>目录</h1><ol>$nav</ol></nav>"""))
            entry("toc.ncx", """<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
              <head><meta name="dtb:uid" content="$bookId"/><meta name="dtb:depth" content="1"/></head>
              <docTitle><text>$bookTitle</text></docTitle><navMap>$ncxNav</navMap></ncx>""")
            entry("book.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="uid">$bookId</dc:identifier>
                <dc:title>$bookTitle</dc:title><dc:creator>$bookAuthor</dc:creator><dc:language>zh-CN</dc:language>
                <meta property="dcterms:modified">${Instant.now().truncatedTo(ChronoUnit.SECONDS)}</meta>
              </metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
              <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
              $manifest</manifest><spine toc="ncx">$spine</spine></package>""")
        }
    }

    private fun xhtml(title: String, content: String) =
        """<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-CN">
            <head><title>$title</title></head><body>$content</body></html>"""

    private fun xml(s: String) = s.filter { it >= ' ' || it == '\n' || it == '\t' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
