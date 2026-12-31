// SPDX-License-Identifier: AGPL-3.0-only
// Traditional-to-Simplified Chinese converter using bundled OpenCC dictionaries (Apache-2.0).
package com.novelhub.engine

import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal object ZhConverter {
    private const val MAX_SAMPLE_CHARS = 65_536
    private const val MAX_SAMPLE_CJK = 12_000
    private const val MAX_EPUB_SAMPLE_ENTRIES = 6
    private val XML_TEXT = Regex("(?<=>)[^<]+(?=<)")
    private val BAD_FILENAME = Regex("""[\\/:*?"<>|\p{Cntrl}]""")
    private val XML_EXTS = setOf("xhtml", "html", "htm", "opf", "ncx")

    private class Dict(
        val chars: HashMap<Int, String>,
        val phrases: HashMap<String, String>,
        val maxLenByFirst: IntArray,
        val tradOnly: HashSet<Int>,
        val simpOnly: HashSet<Int>
    )

    private val dict: Dict by lazy { loadDict() }
    private data class CacheKey(val path: String, val size: Long, val mtime: Long)
    private val fileScriptCache = ConcurrentHashMap<CacheKey, Boolean>()

    private fun readMap(resource: String): HashMap<String, String> {
        val stream = ZhConverter::class.java.classLoader?.getResourceAsStream(resource)
            ?: error("Missing OpenCC dictionary: $resource")
        val map = HashMap<String, String>()
        stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab + 1 >= line.length) continue
                val key = line.substring(0, tab)
                val first = line.substring(tab + 1).substringBefore(' ')
                if (key.isNotEmpty() && first.isNotEmpty()) map[key] = first
            }
        }
        return map
    }

    private fun loadDict(): Dict {
        val tsCharsRaw = readMap("opencc/TSCharacters.txt")
        val tsPhrases = readMap("opencc/TSPhrases.txt")
        val stCharsRaw = readMap("opencc/STCharacters.txt")

        val chars = HashMap<Int, String>(tsCharsRaw.size * 2)
        val tsKeys = HashSet<Int>(tsCharsRaw.size * 2)
        val stKeys = HashSet<Int>(stCharsRaw.size * 2)
        for ((k, v) in tsCharsRaw) {
            if (k.codePointCount(0, k.length) == 1) {
                val cp = k.codePointAt(0)
                chars[cp] = v
                tsKeys.add(cp)
            }
        }
        for (k in stCharsRaw.keys) {
            if (k.codePointCount(0, k.length) == 1) stKeys.add(k.codePointAt(0))
        }

        val maxLenByFirst = IntArray(65536)
        for (k in tsPhrases.keys) {
            if (k.length >= 2) {
                val idx = k[0].code
                if (k.length > maxLenByFirst[idx]) maxLenByFirst[idx] = k.length
            }
        }

        val tradOnly = HashSet<Int>()
        for ((k, v) in tsCharsRaw) {
            if (k != v && k.codePointCount(0, k.length) == 1) {
                val cp = k.codePointAt(0)
                if (cp !in stKeys) tradOnly.add(cp)
            }
        }
        val simpOnly = HashSet<Int>()
        for ((k, v) in stCharsRaw) {
            if (k != v && k.codePointCount(0, k.length) == 1) {
                val cp = k.codePointAt(0)
                if (cp !in tsKeys) simpOnly.add(cp)
            }
        }
        return Dict(chars, tsPhrases, maxLenByFirst, tradOnly, simpOnly)
    }

    fun toSimplified(text: String): String {
        if (text.isEmpty()) return text
        var hasNonAscii = false
        for (i in text.indices) {
            if (text[i].code > 0x7F) {
                hasNonAscii = true
                break
            }
        }
        if (!hasNonAscii) return text

        val d = dict
        val len = text.length
        var out: StringBuilder? = null
        var i = 0
        while (i < len) {
            val ch = text[i]
            val maxPhrase = d.maxLenByFirst[ch.code]
            var matchedPhrase = false
            if (maxPhrase >= 2) {
                var end = minOf(len, i + maxPhrase)
                while (end - i >= 2) {
                    val key = text.substring(i, end)
                    val repl = d.phrases[key]
                    if (repl != null) {
                        if (out == null) out = StringBuilder(len).append(text, 0, i)
                        out.append(repl)
                        i = end
                        matchedPhrase = true
                        break
                    }
                    end--
                }
            }
            if (matchedPhrase) continue

            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val repl = d.chars[cp]
            if (repl != null) {
                if (out == null) out = StringBuilder(len).append(text, 0, i)
                out.append(repl)
            } else {
                out?.append(text, i, i + charCount)
            }
            i += charCount
        }
        return out?.toString() ?: text
    }

    private fun isCjk(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0xF900..0xFAFF ||
            cp in 0x20000..0x2A6DF || cp in 0x2A700..0x2EBEF

    private class ScriptStats {
        var cjk = 0
        var tradOnly = 0
        var simpOnly = 0
    }

    private fun accumulate(stats: ScriptStats, text: String) {
        val d = dict
        var i = 0
        val len = text.length
        while (i < len && stats.cjk < MAX_SAMPLE_CJK) {
            val cp = text.codePointAt(i)
            if (isCjk(cp)) {
                stats.cjk++
                if (cp in d.tradOnly) stats.tradOnly++
                else if (cp in d.simpOnly) stats.simpOnly++
            }
            i += Character.charCount(cp)
        }
    }

    private fun decide(stats: ScriptStats): Boolean {
        if (stats.cjk < 10 || stats.tradOnly <= stats.simpOnly * 2) return false
        val ratio = stats.tradOnly.toDouble() / stats.cjk
        return (stats.tradOnly >= 10 && ratio >= 0.02) ||
            (stats.cjk < 500 && stats.tradOnly >= 5 && ratio >= 0.05)
    }

    fun isTraditional(text: String): Boolean {
        if (text.isEmpty()) return false
        val stats = ScriptStats()
        accumulate(stats, text)
        return decide(stats)
    }

    fun isTraditionalFile(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val ext = file.extension.lowercase()
        if (ext != "txt" && ext != "epub") return false
        val key = CacheKey(file.absolutePath, file.length(), file.lastModified())
        fileScriptCache[key]?.let { return it }
        val result = runCatching {
            val stats = ScriptStats()
            if (ext == "txt") {
                file.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(8192)
                    var total = 0
                    while (total < MAX_SAMPLE_CHARS && stats.cjk < MAX_SAMPLE_CJK) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        accumulate(stats, String(buf, 0, n))
                        total += n
                    }
                }
            } else {
                ZipFile(file).use { zip ->
                    var sampled = 0
                    var total = 0
                    val entries = zip.entries()
                    val textEntries = mutableListOf<ZipEntry>()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val eExt = entry.name.substringAfterLast('.', "").lowercase()
                        if (eExt in XML_EXTS) textEntries.add(entry)
                    }
                    textEntries.sortWith(compareBy({ it.name.endsWith(".opf") || it.name.endsWith(".ncx") }, { it.name }))
                    for (entry in textEntries) {
                        if (sampled >= MAX_EPUB_SAMPLE_ENTRIES || total >= MAX_SAMPLE_CHARS || stats.cjk >= MAX_SAMPLE_CJK) break
                        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
                            val raw = StringBuilder()
                            val buf = CharArray(4096)
                            while (raw.length < 16_384 && total + raw.length < MAX_SAMPLE_CHARS) {
                                val n = reader.read(buf)
                                if (n <= 0) break
                                raw.append(buf, 0, n)
                            }
                            if (raw.isNotEmpty()) {
                                sampled++
                                total += raw.length
                                XML_TEXT.findAll(raw).forEach { m ->
                                    if (stats.cjk < MAX_SAMPLE_CJK) accumulate(stats, m.value)
                                }
                            }
                        }
                    }
                }
            }
            decide(stats)
        }.getOrDefault(false)
        if (fileScriptCache.size > 512) fileScriptCache.clear()
        fileScriptCache[key] = result
        return result
    }

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), REPLACE_EXISTING)
        }
    }

    private fun convertXmlText(xml: String): String =
        XML_TEXT.replace(xml) { m -> toSimplified(m.value) }

    fun convertFileToSimplified(input: File, targetDir: File): File {
        require(input.isFile) { "文件不存在" }
        val ext = input.extension.lowercase()
        require(ext == "txt" || ext == "epub") { "暂仅支持转换 TXT 和 EPUB 文件" }
        targetDir.mkdirs()

        val rawBase = input.nameWithoutExtension
        val convertedBase = toSimplified(rawBase).replace(BAD_FILENAME, "_").take(60)
        val desiredBase = if (convertedBase.isNotBlank() && convertedBase != rawBase) convertedBase
        else "${rawBase.replace(BAD_FILENAME, "_").take(54)}（简体）"

        var out = File(targetDir, "$desiredBase.$ext")
        var index = 1
        while (out.exists()) out = File(targetDir, "$desiredBase (${index++}).$ext")

        val temp = File(targetDir, ".conv-${UUID.randomUUID()}.part")
        try {
            convertFile(input, temp, ext)
            moveAtomic(temp, out)
            return out
        } finally {
            temp.delete()
        }
    }

    fun convertFile(input: File, output: File, format: String = input.extension.lowercase()) {
        if (format == "txt") {
            BufferedWriter(OutputStreamWriter(BufferedOutputStream(output.outputStream(), 64 * 1024), Charsets.UTF_8), 64 * 1024).use { writer ->
                input.bufferedReader(Charsets.UTF_8, 16 * 1024).useLines { lines ->
                    lines.forEach { line ->
                        writer.write(toSimplified(line))
                        writer.write("\n")
                    }
                }
            }
            return
        }
        require(format == "epub") { "暂仅支持转换 TXT 和 EPUB 文件" }
        ZipFile(input).use { srcZip ->
            ZipOutputStream(BufferedOutputStream(output.outputStream(), 64 * 1024)).use { dstZip ->
                dstZip.setLevel(Deflater.BEST_SPEED)
                val all = srcZip.entries().toList()
                val mimeEntry = all.firstOrNull { it.name == "mimetype" }
                if (mimeEntry != null) {
                    val mimeBytes = srcZip.getInputStream(mimeEntry).use { it.readBytes() }
                    dstZip.putNextEntry(ZipEntry("mimetype").apply {
                        method = ZipEntry.STORED
                        size = mimeBytes.size.toLong()
                        crc = CRC32().apply { update(mimeBytes) }.value
                    })
                    dstZip.write(mimeBytes)
                    dstZip.closeEntry()
                }
                for (entry in all) {
                    if (entry.name == "mimetype") continue
                    if (entry.isDirectory) {
                        dstZip.putNextEntry(ZipEntry(entry.name))
                        dstZip.closeEntry()
                        continue
                    }
                    val entryExt = entry.name.substringAfterLast('.', "").lowercase()
                    dstZip.putNextEntry(ZipEntry(entry.name))
                    if (entryExt in XML_EXTS) {
                        val content = srcZip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val converted = convertXmlText(content)
                        dstZip.write(converted.toByteArray(Charsets.UTF_8))
                    } else {
                        srcZip.getInputStream(entry).use { it.copyTo(dstZip, 32 * 1024) }
                    }
                    dstZip.closeEntry()
                }
            }
        }
    }
}
