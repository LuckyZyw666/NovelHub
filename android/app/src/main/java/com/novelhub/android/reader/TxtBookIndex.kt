package com.novelhub.android.reader

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Lightweight byte-offset TXT chapter indexer.
 * Avoids loading large novel files into memory; chapters are sliced on demand via RandomAccessFile.
 */
class TxtBookIndex private constructor(
    private val file: File,
    val charset: Charset,
    val chapters: List<Chapter>
) {
    data class Chapter(val title: String, val startOffset: Long, val endOffset: Long)

    fun readChapter(index: Int): String {
        val chapter = chapters.getOrNull(index) ?: error("章节不存在")
        val length = (chapter.endOffset - chapter.startOffset).coerceIn(0L, MAX_CHAPTER_BYTES.toLong()).toInt()
        if (length == 0) return ""
        val buffer = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(chapter.startOffset)
            var offset = 0
            while (offset < length) {
                val read = raf.read(buffer, offset, length - offset)
                if (read < 0) break
                offset += read
            }
            val actual = if (offset == length) buffer else buffer.copyOf(offset)
            var text = String(actual, charset)
            if (chapter.startOffset == 0L && text.startsWith('\uFEFF')) text = text.substring(1)
            return text.replace("\r\n", "\n").replace('\r', '\n').trim()
        }
    }

    companion object {
        private const val SAMPLE_BYTES = 64 * 1024
        private const val FALLBACK_CHUNK_BYTES = 40 * 1024
        private const val FALLBACK_THRESHOLD_BYTES = 60 * 1024L
        private const val MAX_HEADING_CHARS = 60
        private const val MAX_CHAPTER_BYTES = 1024 * 1024
        private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private val UTF16_LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        private val UTF16_BE_BOM = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
        private val HEADING_PATTERN = Regex(
            """^\s*(?:第[0-9零一二三四五六七八九十百千万两]+[章回节卷部集篇]|番外[0-9零一二三四五六七八九十]*|楔子|序章|序言|前言|引子|尾声|后记|终章|Chapter\s+\d+)(?:[\s:：、.\-—].*)?$""",
            RegexOption.IGNORE_CASE
        )

        fun build(file: File): TxtBookIndex {
            require(file.isFile) { "文件不存在" }
            val size = file.length()
            val charset = detectCharset(file)
            if (size == 0L) {
                return TxtBookIndex(file, charset, listOf(Chapter("正文", 0L, 0L)))
            }
            val headings = scanHeadings(file, charset)
            val chapters = when {
                headings.size >= 2 || (headings.size == 1 && headings[0].second > 0L) -> buildFromHeadings(headings, size)
                size > FALLBACK_THRESHOLD_BYTES -> buildChunked(file, size)
                else -> listOf(Chapter("正文", 0L, size))
            }
            return TxtBookIndex(file, charset, chapters)
        }

        private fun detectCharset(file: File): Charset {
            val sample = ByteArray(minOf(SAMPLE_BYTES.toLong(), file.length()).toInt())
            if (sample.isEmpty()) return Charsets.UTF_8
            RandomAccessFile(file, "r").use { it.readFully(sample) }
            if (sample.size >= 3 && sample[0] == UTF8_BOM[0] && sample[1] == UTF8_BOM[1] && sample[2] == UTF8_BOM[2]) {
                return Charsets.UTF_8
            }
            if (sample.size >= 2 && sample[0] == UTF16_LE_BOM[0] && sample[1] == UTF16_LE_BOM[1]) {
                return Charsets.UTF_16LE
            }
            if (sample.size >= 2 && sample[0] == UTF16_BE_BOM[0] && sample[1] == UTF16_BE_BOM[1]) {
                return Charsets.UTF_16BE
            }
            // Trim up to 3 trailing bytes in case the sample cut mid UTF-8 sequence.
            for (trim in 0..minOf(3, sample.size - 1)) {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val ok = runCatching {
                    decoder.decode(ByteBuffer.wrap(sample, 0, sample.size - trim))
                }.isSuccess
                if (ok) return Charsets.UTF_8
            }
            return runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
        }

        private fun scanHeadings(file: File, charset: Charset): List<Pair<String, Long>> {
            if (charset == Charsets.UTF_16LE || charset == Charsets.UTF_16BE) return emptyList()
            val results = ArrayList<Pair<String, Long>>()
            val buf = ByteArray(64 * 1024)
            val lineOut = ByteArrayOutputStream(256)
            var fileOffset = 0L
            var lineStart = 0L
            var overflow = false

            fun flushLine() {
                if (!overflow && lineOut.size() in 1..240) {
                    val bytes = lineOut.toByteArray()
                    val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                    if (end > 0) {
                        var text = String(bytes, 0, end, charset)
                        if (lineStart == 0L && text.startsWith('\uFEFF')) text = text.substring(1)
                        val trimmed = text.trim()
                        if (trimmed.isNotEmpty() && trimmed.length <= MAX_HEADING_CHARS && HEADING_PATTERN.matches(trimmed)) {
                            results.add(trimmed to lineStart)
                        }
                    }
                }
                lineOut.reset()
                overflow = false
            }

            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    for (i in 0 until read) {
                        val b = buf[i]
                        if (b == '\n'.code.toByte()) {
                            flushLine()
                            lineStart = fileOffset + i + 1
                        } else if (!overflow) {
                            if (lineOut.size() < 240) lineOut.write(b.toInt())
                            else overflow = true
                        }
                    }
                    fileOffset += read
                }
                if (lineOut.size() > 0) flushLine()
            }
            return results
        }

        private fun buildFromHeadings(headings: List<Pair<String, Long>>, size: Long): List<Chapter> {
            val out = ArrayList<Chapter>(headings.size + 1)
            val firstOffset = headings[0].second
            if (firstOffset > 80L) {
                out.add(Chapter("序言 / 开始", 0L, firstOffset))
            }
            for (i in headings.indices) {
                val (title, start) = headings[i]
                val end = if (i + 1 < headings.size) headings[i + 1].second else size
                if (end > start) out.add(Chapter(title, start, end))
            }
            return out.ifEmpty { listOf(Chapter("正文", 0L, size)) }
        }

        private fun buildChunked(file: File, size: Long): List<Chapter> {
            val out = ArrayList<Chapter>()
            var pos = 0L
            var part = 1
            RandomAccessFile(file, "r").use { raf ->
                val search = ByteArray(2048)
                while (pos < size) {
                    var end = minOf(size, pos + FALLBACK_CHUNK_BYTES)
                    if (end < size) {
                        raf.seek(end)
                        val read = raf.read(search)
                        if (read > 0) {
                            val nl = search.indexOfFirstUntil('\n'.code.toByte(), read)
                            if (nl >= 0) end += nl + 1
                        }
                    }
                    out.add(Chapter("第 $part 部分", pos, end))
                    pos = end
                    part++
                }
            }
            return out
        }

        private fun ByteArray.indexOfFirstUntil(target: Byte, limit: Int): Int {
            for (i in 0 until limit) if (this[i] == target) return i
            return -1
        }
    }
}
