// SPDX-License-Identifier: AGPL-3.0-only
package com.novelhub.engine

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.URLDecoder
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Public-domain book adapter backed by Wikimedia Wikisource API and clean render HTML. */
internal class WikisourceSource(
    override val name: String,
    override val host: String,
    private val http: OkHttpClient,
    private val variant: String? = null
) : BookSource {
    override val url = "https://$host/"
    override val concurrency = 1
    override val minIntervalMs = 250L
    override val maxAttempts = 3
    override val retryMinIntervalMs = 600L
    override val retryMaxIntervalMs = 4_000L
    override val checkTimeoutMs = 14_000L

    @Volatile private var cooldownUntilNs = 0L
    private val paceLock = Any()
    private var lastReserved = false
    private var nextRequestAtNs = 0L

    override fun owns(value: String): Boolean = runCatching {
        val link = value.toHttpUrl()
        link.scheme == "https" && link.host.equals(host, ignoreCase = true) &&
            link.username.isEmpty() && link.password.isEmpty() &&
            link.port == 443 &&
            (link.encodedPath.startsWith("/wiki/") || link.encodedPath == "/w/index.php")
    }.getOrDefault(false)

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
            lastReserved = true
            nextRequestAtNs = start + TimeUnit.MILLISECONDS.toNanos(minIntervalMs)
            start - now
        }
        if (waitNs > 0L) {
            Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
        }
    }

    private fun networkErrorMessage(e: IOException): String {
        var cause: Throwable? = e
        while (cause != null) {
            when (cause) {
                is SSLException, is CertificateException -> return "证书或 TLS 连接异常"
                is InterruptedIOException -> return "连接维基文库超时"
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

    private fun fetchString(link: HttpUrl, key: Any, deadline: Long? = null): String {
        val request = Request.Builder()
            .url(link)
            .tag(key)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", if (variant != null) "zh-CN,zh;q=0.9" else "en;q=0.9")
            .build()
        val call = http.newCall(request)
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
            if (!res.isSuccessful) {
                val retryAfter = if (res.code == 429) parseRetryAfterMs(res.header("Retry-After")) else null
                throw SourceHttpException(res.code, httpErrorMessage(res.code), retryAfter)
            }
            val body = checkNotNull(res.body)
            val stream = body.source()
            check(!stream.request(5L * 1024 * 1024)) { "页面过大" }
            return body.string()
        }
    }

    private fun wikiUrl(title: String): HttpUrl =
        "https://$host/wiki/".toHttpUrl().newBuilder()
            .addPathSegments(title.replace(' ', '_'))
            .build()

    private fun renderUrl(title: String): HttpUrl =
        "https://$host/w/index.php".toHttpUrl().newBuilder()
            .addQueryParameter("title", title)
            .addQueryParameter("action", "render")
            .apply { if (variant != null) addQueryParameter("variant", variant) }
            .build()

    private fun titleFromUrl(value: String): String {
        val link = value.toHttpUrl()
        require(link.host.equals(host, ignoreCase = true)) { "跨域名地址不支持" }
        val raw = if (link.encodedPath == "/w/index.php") {
            link.queryParameter("title").orEmpty()
        } else {
            require(link.encodedPath.startsWith("/wiki/")) { "无效的维基文库链接" }
            URLDecoder.decode(link.encodedPath.removePrefix("/wiki/"), "UTF-8")
        }
        return raw.replace('_', ' ').trim().also { require(it.isNotBlank()) { "未找到页面标题" } }
    }

    override fun probe() {
        val ping = "https://$host/w/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "query")
            .addQueryParameter("meta", "siteinfo")
            .addQueryParameter("format", "json")
            .build()
        fetchString(ping, "probe")
    }

    private fun searchApi(term: String, key: Any): List<JSONObject> {
        val api = "https://$host/w/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "query")
            .addQueryParameter("list", "search")
            .addQueryParameter("srnamespace", "0")
            .addQueryParameter("srlimit", "12")
            .addQueryParameter("srsearch", term)
            .addQueryParameter("format", "json")
            .apply { if (variant != null) addQueryParameter("variant", variant) }
            .build()
        val data = JSONObject(fetchString(api, key))
        val hits = data.optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
        val out = linkedMapOf<String, JSONObject>()
        for (i in 0 until hits.length()) {
            val row = hits.getJSONObject(i)
            val pageTitle = row.optString("title").trim()
            if (pageTitle.isBlank() || '/' in pageTitle) continue
            if (NOISE_TITLE.containsMatchIn(pageTitle)) continue
            val pageUrl = wikiUrl(pageTitle).toString()
            val snippet = Jsoup.parse(row.optString("snippet")).text().trim().take(48)
            out[pageUrl] = json(
                "url" to pageUrl,
                "sourceName" to name,
                "bookName" to pageTitle,
                "author" to "",
                "latestChapter" to if (snippet.isNotBlank()) snippet else "公版作品"
            )
        }
        return out.values.toList()
    }

    override fun search(query: String, key: Any): List<JSONObject> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        // Prefer title matches so classic works appear first, falling back to full-text search.
        val focused = searchApi("intitle:$trimmed", key)
        if (focused.isNotEmpty()) return focused.take(12)
        return searchApi(trimmed, key).take(12)
    }

    private fun extractAuthor(doc: Document): String {
        val authorLink = doc.selectFirst("#headerContainer a[href*=/Author:], .headerContainer a[href*=/Author:], .contributor-text a[href*=/Author:], a[href*=/wiki/Author:]")
        if (authorLink != null && authorLink.text().isNotBlank()) return authorLink.text().trim()
        val headerText = doc.selectFirst("#headerContainer")?.text().orEmpty()
        val m = AUTHOR_LINE.find(headerText)
        return m?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun extractIntro(doc: Document): String {
        val rows = doc.select("#headerContainer table")
        if (rows.size >= 2) {
            val copy = rows[1].clone()
            copy.select("#plainSister, .noprint, style, script").remove()
            val text = copy.text().trim()
            if (text.isNotBlank()) return text.take(240)
        }
        val clean = doc.clone()
        clean.select(CHROME_SELECTORS).remove()
        return clean.selectFirst("p")?.text()?.trim().orEmpty().take(240)
    }

    private fun subpageChapters(doc: Document, pageTitle: String): List<Chapter> {
        val prefix = "${pageTitle.replace(' ', '_')}/"
        val prefixAlt = "$pageTitle/"
        val chapters = linkedMapOf<String, Chapter>()
        for (a in doc.select("a[href]")) {
            if (a.hasClass("new")) continue
            val hrefRaw = a.attr("href")
            if ("redlink=1" in hrefRaw) continue
            val resolved = a.absUrl("href").substringBefore('#')
            if (resolved.isBlank()) continue
            val parsed = runCatching { resolved.toHttpUrl() }.getOrNull() ?: continue
            if (!parsed.host.equals(host, ignoreCase = true) || !parsed.encodedPath.startsWith("/wiki/")) continue
            val decoded = runCatching { URLDecoder.decode(parsed.encodedPath.removePrefix("/wiki/"), "UTF-8") }.getOrNull() ?: continue
            val isChild = decoded.startsWith(prefix) || decoded.replace('_', ' ').startsWith(prefixAlt)
            if (!isChild) continue
            val normalizedTitle = decoded.replace('_', ' ')
            if (IGNORED_NAMESPACES.any { normalizedTitle.startsWith(it) }) continue
            val label = a.text().trim().ifBlank { normalizedTitle.substringAfterLast('/') }
            val canonical = wikiUrl(normalizedTitle).toString()
            chapters.putIfAbsent(canonical, Chapter(label, canonical))
        }
        return chapters.values.toList()
    }

    private fun firstEditionTitle(doc: Document, pageTitle: String): String? {
        val prefix = "${pageTitle.replace(' ', '_')} ("
        val prefixAlt = "$pageTitle ("
        for (a in doc.select("a[href]")) {
            if (a.hasClass("new")) continue
            val hrefRaw = a.attr("href")
            if ("redlink=1" in hrefRaw) continue
            val resolved = a.absUrl("href").substringBefore('#')
            val parsed = runCatching { resolved.toHttpUrl() }.getOrNull() ?: continue
            if (!parsed.host.equals(host, ignoreCase = true) || !parsed.encodedPath.startsWith("/wiki/")) continue
            val decoded = runCatching { URLDecoder.decode(parsed.encodedPath.removePrefix("/wiki/"), "UTF-8") }.getOrNull() ?: continue
            val normalized = decoded.replace('_', ' ')
            if (decoded.startsWith(prefix) || normalized.startsWith(prefixAlt)) {
                if (IGNORED_TITLE_SUFFIX.containsMatchIn(normalized)) continue
                return normalized
            }
        }
        return null
    }

    private fun cleanBodyText(doc: Document): String {
        val body = doc.body().clone()
        body.select(CHROME_SELECTORS).remove()
        body.select("br").before("\n")
        body.select("p, div, h1, h2, h3, h4, h5, h6, li, tr").after("\n")
        return body.wholeText()
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    override fun preview(value: String, key: Any, hint: JSONObject?, deadline: Long?): Book {
        val rawTitle = titleFromUrl(value)
        var pageTitle = rawTitle
        var doc = Jsoup.parse(fetchString(renderUrl(pageTitle), key, deadline), url)
        var chapters = subpageChapters(doc, pageTitle)
        if (chapters.isEmpty()) {
            val edition = firstEditionTitle(doc, pageTitle)
            if (edition != null) {
                pageTitle = edition
                doc = Jsoup.parse(fetchString(renderUrl(pageTitle), key, deadline), url)
                chapters = subpageChapters(doc, pageTitle)
            }
        }
        val author = extractAuthor(doc).ifBlank { hint?.optString("author").orEmpty() }
        val intro = extractIntro(doc)
        if (chapters.isEmpty()) {
            val text = cleanBodyText(doc)
            require(text.length >= 150) { "未找到可导出的章节目录" }
            val canonical = wikiUrl(pageTitle).toString()
            chapters = listOf(Chapter(pageTitle, canonical))
        }
        val displayTitle = doc.selectFirst("#headerContainer b")?.text()?.trim().takeIf { !it.isNullOrBlank() } ?: pageTitle
        return Book(wikiUrl(pageTitle).toString(), displayTitle, author, intro, this, chapters)
    }

    override fun chapter(chapter: Chapter, key: Any, pageCache: MutableMap<String, Source.CachedPage>?): String {
        pace()
        val pageTitle = titleFromUrl(chapter.url)
        val doc = Jsoup.parse(fetchString(renderUrl(pageTitle), key), url)
        val text = cleanBodyText(doc)
        check(text.isNotBlank()) { "章节内容为空" }
        return text
    }

    companion object {
        internal const val USER_AGENT = "NovelHub/2.1 (https://github.com/LuckyZyw666/NovelHub)"
        private val AUTHOR_LINE = Regex("作者[:：]\\s*([^\\s/·]+)")
        private val NOISE_TITLE = Regex("(消歧義|消歧义|disambiguation|判决书|裁定书|民事|行政)")
        private val IGNORED_TITLE_SUFFIX = Regex("(消歧義|消歧义|disambiguation)")
        private val IGNORED_NAMESPACES = listOf(
            "Talk:", "Author:", "Category:", "Special:", "Portal:", "File:", "Help:", "Template:", "Wikisource:"
        )
        private const val CHROME_SELECTORS =
            "#headerContainer, .headerContainer, #footerContainer, .footerContainer, " +
                "#plainSister, .sisitem, .noprint, .mw-editsection, .ws-noexport, " +
                ".mw-empty-elt, .mw-cite-backlink, table.navbox, .toc, style, script, noscript, sup.reference"

        fun defaults(http: OkHttpClient): List<WikisourceSource> = listOf(
            WikisourceSource("中文维基文库", "zh.wikisource.org", http, variant = "zh-hans"),
            WikisourceSource("英文维基文库", "en.wikisource.org", http, variant = null)
        )
    }
}
