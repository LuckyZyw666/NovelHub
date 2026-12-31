// SPDX-License-Identifier: AGPL-3.0-only
// Kotlin port of so-novel v1.12.1's search, book, toc and chapter rule handling.
package com.novelhub.engine

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.security.cert.CertificateException
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

internal class SourceHttpException(val code: Int, message: String, val retryAfterMs: Long? = null) : IOException(message)

internal fun httpErrorMessage(code: Int): String = when (code) {
    403 -> "HTTP 403，站点拒绝当前网络/IP 访问，可稍后重试、切换网络或暂时关闭该源"
    404 -> "HTTP 404，页面不存在，请检查链接或换源"
    429 -> "HTTP 429，访问过于频繁，请稍后再试"
    else -> "HTTP $code，书源响应异常，请稍后重试或换源"
}

internal data class Chapter(val title: String, val url: String)
internal data class Book(val url: String, val title: String, val author: String, val intro: String,
                         val source: BookSource, val chapters: List<Chapter>)

internal interface BookSource {
    val name: String
    val url: String
    val host: String
    val concurrency: Int
    val minIntervalMs: Long
    val maxAttempts: Int
    val retryMinIntervalMs: Long
    val retryMaxIntervalMs: Long
    val checkTimeoutMs: Long
    val defaultEnabled: Boolean get() = true
    val tag: String get() = ""
    val note: String get() = ""
    fun owns(value: String): Boolean
    fun cooldown(waitMs: Long)
    fun probe()
    fun search(query: String, key: Any): List<JSONObject>
    fun preview(value: String, key: Any, hint: JSONObject? = null, deadline: Long? = null): Book
    fun chapter(chapter: Chapter, key: Any, pageCache: MutableMap<String, Source.CachedPage>? = null): String
}

internal class Source(private val rule: JSONObject, private val http: OkHttpClient) : BookSource {
    override val name = rule.getString("name")
    override val url = rule.getString("url")
    // Some mobile layouts redirect POST searches to a different host, losing the form data.
    private val userAgent = if (rule.optBoolean("desktopLayout"))
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36"
    else "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"
    private val home = url.toHttpUrl().newBuilder().scheme("https").port(443).build()
    override val host: String get() = home.host
    private val crawl = rule.optJSONObject("crawl")
    override val concurrency: Int = (crawl?.optInt("concurrency", DEFAULT_CONCURRENCY) ?: DEFAULT_CONCURRENCY)
        .coerceIn(1, MAX_CONCURRENCY)
    override val minIntervalMs: Long = (crawl?.optLong("minInterval", 0L) ?: 0L).coerceAtLeast(0L)
    override val maxAttempts: Int = (crawl?.optInt("maxAttempts", DEFAULT_MAX_ATTEMPTS) ?: DEFAULT_MAX_ATTEMPTS)
        .coerceIn(1, MAX_ATTEMPTS)
    override val retryMinIntervalMs: Long = (crawl?.optLong("retryMinInterval", DEFAULT_RETRY_MIN_MS) ?: DEFAULT_RETRY_MIN_MS)
        .coerceIn(100L, MAX_RETRY_MS)
    override val retryMaxIntervalMs: Long = (crawl?.optLong("retryMaxInterval",
        maxOf(retryMinIntervalMs * 4L, DEFAULT_RETRY_MAX_MS)) ?: maxOf(retryMinIntervalMs * 4L, DEFAULT_RETRY_MAX_MS))
        .coerceIn(retryMinIntervalMs, MAX_RETRY_MS)
    override val checkTimeoutMs: Long = TimeUnit.SECONDS.toMillis(
        (crawl?.optLong("checkTimeout", DEFAULT_CHECK_TIMEOUT_SEC) ?: DEFAULT_CHECK_TIMEOUT_SEC).coerceIn(3L, 30L)
    )
    override val defaultEnabled: Boolean = rule.optBoolean("defaultEnabled", true)
    override val tag: String = rule.optString("tag").trim()
    override val note: String = rule.optString("note").trim()
    @Volatile private var cooldownUntilNs = 0L
    private val paceLock = Any()
    private var lastReserved = false
    private var nextRequestAtNs = 0L
    override fun owns(value: String) = runCatching { checked(value); true }.getOrDefault(false)

    override fun cooldown(waitMs: Long) {
        if (waitMs <= 0L) return
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        synchronized(paceLock) {
            if (until - cooldownUntilNs > 0L) cooldownUntilNs = until
            if (until - nextRequestAtNs > 0L) {
                lastReserved = true
                nextRequestAtNs = until
            }
        }
    }

    private fun pace() {
        val waitNs = synchronized(paceLock) {
            val now = System.nanoTime()
            val base = if (cooldownUntilNs - now > 0L) cooldownUntilNs else now
            val start = if (lastReserved && nextRequestAtNs - base > 0L) nextRequestAtNs else base
            if (minIntervalMs > 0L) {
                lastReserved = true
                nextRequestAtNs = start + TimeUnit.MILLISECONDS.toNanos(minIntervalMs)
            }
            start - now
        }
        if (waitNs > 0L) {
            Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
        }
    }

    private fun checked(value: String): HttpUrl {
        val link = value.toHttpUrl()
        require(link.host == home.host) { "站点跳转到其他域名（${link.host}），暂不支持自动跟随" }
        require(link.username.isEmpty() && link.password.isEmpty() &&
            link.port == link.defaultPortCompat()) { "书源地址不匹配" }
        return link.newBuilder().scheme("https").port(443).fragment(null).build()
    }

    private fun HttpUrl.defaultPortCompat() = if (isHttps) 443 else 80

    private fun networkErrorMessage(e: IOException): String {
        var cause: Throwable? = e
        while (cause != null) {
            when (cause) {
                is SSLException, is CertificateException -> return "证书或 TLS 连接异常"
                is InterruptedIOException -> return "连接超时（可能受当前网络环境影响或站点波动），可切换网络或在运行状态取消勾选"
                is UnknownHostException -> return "域名解析失败"
                is SocketException -> return "连接中断"
            }
            cause = cause.cause
        }
        return e.message?.takeIf { it.isNotBlank() && it != "Canceled" } ?: "网络请求失败"
    }

    private fun parseRetryAfterMs(header: String?): Long? {
        val seconds = header?.trim()?.toLongOrNull() ?: return null
        if (seconds <= 0L) return null
        return TimeUnit.SECONDS.toMillis(seconds).coerceAtMost(15_000L)
    }

    private fun page(value: String, key: Any, search: JSONObject? = null, keyword: String = "",
                     deadline: Long? = null): Document {
        var link = checked(value)
        repeat(5) { hop ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val request = Request.Builder().url(link).tag(key).header("Referer", home.toString())
                .header("User-Agent", userAgent)
            if (search != null && hop == 0) {
                if (search.has("cookies")) request.header("Cookie", search.getString("cookies"))
                if (search.optString("method") == "post") {
                    val form = FormBody.Builder(searchCharset(search))
                    search.getString("data").trim('{','}').split(',').forEach {
                        form.add(it.substringBefore(':').trim(), it.substringAfter(':').trim().replace("%s", keyword))
                    }
                    request.post(form.build())
                }
            }
            val call = http.newCall(request.build())
            if (deadline != null) {
                if (System.nanoTime() - deadline >= 0) throw InterruptedIOException("目录检测超时")
                call.timeout().deadlineNanoTime(deadline)
            }
            val response = try {
                call.execute()
            } catch (e: IOException) {
                if (call.isCanceled() || Thread.currentThread().isInterrupted) throw e
                throw IOException(networkErrorMessage(e), e)
            }
            response.use { res ->
                if (res.isRedirect) {
                    val target = link.resolve(res.header("Location").orEmpty()) ?: error("重定向地址无效")
                    link = checked(target.toString())
                } else {
                    if (!res.isSuccessful) {
                        val retryAfter = if (res.code == 429) parseRetryAfterMs(res.header("Retry-After")) else null
                        throw SourceHttpException(res.code, httpErrorMessage(res.code), retryAfter)
                    }
                    val body = checkNotNull(res.body)
                    val stream = body.source()
                    check(!stream.request(5L * 1024 * 1024)) { "网页过大" }
                    return Jsoup.parse(body.byteStream(), body.contentType()?.charset()?.name(), link.toString())
                }
            }
        }
        error("重定向过多")
    }

    override fun probe() { page(url, "probe") }

    private fun searchCharset(spec: JSONObject): Charset {
        val raw = spec.optString("charset").trim()
        return if (raw.isEmpty()) Charsets.UTF_8 else Charset.forName(raw)
    }

    private fun String.cleanAuthor(): String =
        replace(AUTHOR_PREFIX, "").trim()

    private fun Element.field(spec: JSONObject, key: String): String {
        val selector = spec.optString(key).substringBefore('@')
        if (selector.isBlank()) return ""
        val item = selectFirst(selector) ?: return ""
        return if (item.tagName() == "meta") item.attr("content") else item.text()
    }

    override fun search(query: String, key: Any): List<JSONObject> {
        val spec = rule.getJSONObject("search")
        val charset = searchCharset(spec)
        val start = spec.getString("url").replace("%s", URLEncoder.encode(query, charset.name()))
        val doc = page(start, key, spec, query)
        val results = linkedMapOf<String, JSONObject>()
        fun parse(document: Document) {
            for (row in document.select(spec.getString("result"))) {
                val linkEl = if (spec.has("bookUrl")) {
                    row.selectFirst(spec.getString("bookUrl").substringBefore('@'))
                } else {
                    row.selectFirst(spec.getString("bookName").substringBefore('@'))
                } ?: continue
                val href = linkEl.absUrl("href")
                val rawTitle = row.field(spec, "bookName").ifBlank { linkEl.text() }
                if (!owns(href) || rawTitle.isBlank()) continue
                results[href] = json("url" to href, "sourceName" to name,
                    "bookName" to rawTitle.replace(Regex("^\\[[^]]*]"), "").trim(),
                    "author" to row.field(spec, "author").cleanAuthor(),
                    "latestChapter" to row.field(spec, "latestChapter"))
            }
        }
        parse(doc)
        val bookSpec = rule.optJSONObject("book")
        if (results.isEmpty() && bookSpec != null) {
            val ogName = doc.meta("book_name")
            val canonicalUrl = doc.selectFirst("meta[property=og:url]")?.attr("content")?.trim()
                ?.takeIf { owns(it) } ?: doc.location()
            val pattern = bookSpec.optString("url")
            val matchedBook = pattern.isNotBlank() &&
                Regex(pattern).containsMatchIn(canonicalUrl.replace("https:", url.substringBefore(':') + ":"))
            if (ogName.isNotBlank() || matchedBook) {
                val title = doc.field(bookSpec, "bookName").ifBlank { ogName }
                    .ifBlank { doc.selectFirst("h1")?.text().orEmpty() }
                if (title.isNotBlank()) {
                    results[canonicalUrl] = json("url" to canonicalUrl, "sourceName" to name,
                        "bookName" to title,
                        "author" to doc.field(bookSpec, "author").cleanAuthor().ifBlank { doc.meta("author") })
                }
            }
        }
        if (spec.has("nextPage")) {
            doc.select(spec.getString("nextPage")).map { it.absUrl("href") }.distinct()
                .filter { owns(it) && it != doc.location() }.take(2).forEach { parse(page(it, key)) }
        }
        return results.values.take(100)
    }

    private fun Document.meta(key: String) =
        selectFirst("meta[property=og:novel:$key]")?.attr("content").orEmpty()

    override fun preview(value: String, key: Any, hint: JSONObject?, deadline: Long?): Book {
        val doc = page(value, key, deadline = deadline)
        val book = rule.getJSONObject("book")
        val toc = rule.getJSONObject("toc")
        val title = doc.field(book, "bookName").ifBlank { doc.meta("book_name") }
            .ifBlank { hint?.optString("bookName").orEmpty() }.ifBlank { doc.selectFirst("h1")?.text().orEmpty() }
        require(title.isNotBlank()) { "未找到书名" }
        val author = doc.field(book, "author").cleanAuthor().ifBlank { doc.meta("author") }
            .ifBlank { hint?.optString("author").orEmpty() }
        val intro = doc.field(book, "intro").ifBlank { doc.selectFirst("meta[property=og:description]")?.attr("content").orEmpty() }
        val id = Regex(book.optString("url")).find(value.replace("https:", url.substringBefore(':') + ":"))
            ?.groupValues?.getOrNull(1).orEmpty()
        if (toc.has("url")) require(id.isNotEmpty()) { "无法匹配目录地址" }
        val pending = linkedSetOf(toc.optString("url", value).replace("%s", id))
        val visited = hashSetOf<String>()
        val chapters = linkedMapOf<String, Chapter>()
        while (pending.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val next = pending.first()
            pending.remove(next)
            if (!visited.add(next)) continue
            check(visited.size <= 250) { "目录页数过多" }
            val current = if (next == value) doc else page(next, key, deadline = deadline)
            if (toc.has("baseUri")) current.setBaseUri(toc.getString("baseUri").replace("%s", id))
            // Implement the two bundled section-list transformations without executing remote scripts.
            val nodes = if (toc.has("list")) {
                val styleText = current.select("style").joinToString("\n") { it.data() }
                fun hidden(side: String) = Regex("li:nth-"+side+"child\\((\\d+)\\)\\s*\\{\\s*display\\s*:\\s*none")
                    .findAll(styleText).maxOfOrNull { it.groupValues[1].toInt() } ?: 0
                val list = current.select("ul.section-list").maxByOrNull { it.childrenSize() } ?: error("目录为空")
                list.children().drop(hidden("")).dropLast(hidden("last-")).mapNotNull { it.selectFirst("a") }
            } else current.select(toc.getString("item")).toList()
            for (a in if (toc.optBoolean("isDesc")) nodes.reversed() else nodes) {
                val num = Regex("read_tz\\((\\d+)\\)").find(a.attr("onclick"))?.groupValues?.get(1)
                val href = if (num != null) home.toString()+"book_"+id+"/"+num+".html" else a.absUrl("href")
                if (owns(href) && a.text().isNotBlank()) chapters[href] = Chapter(a.text(), href)
            }
            if (toc.has("nextPage")) current.select(toc.getString("nextPage")).forEach {
                val href = it.absUrl(if (it.tagName() == "option") "value" else "href")
                if (owns(href) && href !in visited) pending.add(href)
            }
        }
        require(chapters.isNotEmpty()) { "未找到目录，请切换书源" }
        return Book(value, title, author, intro, this, chapters.values.toList())
    }

    data class CachedPage(val text: String, val nextUrl: String?)

    override fun chapter(chapter: Chapter, key: Any, pageCache: MutableMap<String, CachedPage>?): String {
        val spec = rule.getJSONObject("chapter")
        val filter = Regex(spec.getString("filterTxt"))
        val pages = mutableListOf<String>()
        var next: String? = chapter.url
        val visited = hashSetOf<String>()
        while (next != null && visited.add(next)) {
            check(visited.size <= 30) { "正文分页异常" }
            val cached = pageCache?.get(next)
            if (cached != null) {
                pages.add(cached.text)
                next = cached.nextUrl
                continue
            }
            pace()
            val doc = page(next, key)
            val selector = spec.getString("content")
            val content = doc.select(selector.substringBefore('@'))
            val text = if (selector.contains("base64.decode")) {
                val encoded = Regex("writeln\\([^']*'([^']+)'\\)").findAll(content.html()).map { it.groupValues[1] }
                encoded.joinToString("\n") { Jsoup.parse(String(Base64.getMimeDecoder().decode(it), Charsets.UTF_8)).wholeText() }
            } else {
                if (spec.has("filterTag")) content.select(spec.getString("filterTag")).remove()
                content.select("br").before("\n")
                content.select("p").after("\n")
                content.joinToString("\n") { it.wholeText() }
            }.replace(filter, "").trim()
            check(text.isNotBlank()) { "章节内容为空" }
            var nextHref: String? = null
            if (spec.has("nextPage")) {
                val a = doc.selectFirst(spec.getString("nextPage"))
                var href = a?.absUrl("href").orEmpty()
                if (spec.has("nextPageInJs")) {
                    var path: String? = null
                    for (script in doc.select("script")) {
                        val data = script.data()
                        if (!data.contains("39")) continue
                        val variable = Regex("key\\s*==\\s*39\\)\\s*location\\s*=\\s*(\\w+)").find(data)?.groupValues?.get(1) ?: continue
                        path = Regex("var\\s+$variable\\s*=\\s*'([^']+_\\d+\\.html)'").find(data)?.groupValues?.get(1)
                        if (path != null) break
                    }
                    if (path != null) href = home.resolve(path).toString()
                }
                if (owns(href) && (a?.text()?.contains("下一页") == true || Regex("_\\d+\\.html$").containsMatchIn(href))) {
                    nextHref = href
                }
            }
            pages.add(text)
            pageCache?.put(next, CachedPage(text, nextHref))
            next = nextHref
        }
        return pages.joinToString("\n")
    }

    companion object {
        private val AUTHOR_PREFIX = Regex("^作[\\s\\u00a0]*者[:：]\\s*")
        private const val DEFAULT_CONCURRENCY = 2
        private const val MAX_CONCURRENCY = 6
        private const val DEFAULT_MAX_ATTEMPTS = 3
        private const val MAX_ATTEMPTS = 6
        private const val DEFAULT_RETRY_MIN_MS = 400L
        private const val DEFAULT_RETRY_MAX_MS = 3_000L
        private const val DEFAULT_CHECK_TIMEOUT_SEC = 6L
        private const val MAX_RETRY_MS = 15_000L

        fun client() = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(16, 3, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 8
            })
            .build()
    }
}
