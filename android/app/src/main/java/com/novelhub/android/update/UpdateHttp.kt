package com.novelhub.android.update

import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit.SECONDS

internal fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).hex()
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal data class Fetch<T>(val value: T, val source: Endpoint, val report: String)
internal typealias Progress = (Long, Endpoint) -> Unit
internal const val MAX_RULE_BYTES = 2L * 1024 * 1024

/** One operation per instance. A cancelled operation never retries on another mirror. */
internal class UpdateHttp(base: OkHttpClient = shared) {
    companion object {
        private val shared = OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .followSslRedirects(false)
            .connectTimeout(5, SECONDS).readTimeout(8, SECONDS).callTimeout(15, SECONDS)
            .build()
    }

    private val small = base
    private val large = base.newBuilder().readTimeout(45, SECONDS).callTimeout(15, java.util.concurrent.TimeUnit.MINUTES).build()
    @Volatile private var current: Call? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        current?.cancel()
    }

    fun ensureActive() {
        if (cancelled) throw CancellationException("已取消")
    }

    private fun <T> fetch(urls: List<Endpoint>, client: OkHttpClient,
                          read: (ResponseBody, Endpoint) -> T): Fetch<T> {
        val report = mutableListOf<String>()
        for (source in urls) {
            ensureActive()
            val begin = System.nanoTime()
            fun record(status: String) {
                report += "${source.label} ${(System.nanoTime() - begin) / 1_000_000} ms · $status"
            }
            try {
                val call = client.newCall(Request.Builder().url(https(source.url)).build())
                current = call
                ensureActive()
                val result = call.execute().use {
                    if (it.code != 200) throw IOException("HTTP ${it.code}")
                    read(requireNotNull(it.body), source)
                }
                ensureActive()
                record("成功")
                return Fetch(result, source, report.joinToString("\n"))
            } catch (e: Exception) {
                ensureActive()
                record(when (e) {
                    is java.io.InterruptedIOException -> "超时"
                    is IOException -> e.message?.take(90) ?: "网络错误"
                    else -> "格式或校验错误"
                })
            } finally {
                current = null
            }
        }
        throw IOException(report.joinToString("\n"))
    }

    private fun copy(body: ResponseBody, out: OutputStream, limit: Long, progress: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        var bytes = 0L
        var last = 0L
        body.byteStream().use { stream ->
            while (true) {
                ensureActive()
                val n = stream.read(buffer)
                if (n < 0) break
                bytes += n
                if (bytes > limit) throw IOException("文件过大")
                digest.update(buffer, 0, n)
                out.write(buffer, 0, n)
                val now = System.nanoTime()
                if (now - last >= 150_000_000L) {
                    progress(bytes)
                    last = now
                }
            }
        }
        progress(bytes)
        return digest.digest().hex()
    }

    fun fetchManifest(urls: List<Endpoint>) = fetch(urls, small) { body, _ ->
        val out = ByteArrayOutputStream()
        copy(body, out, 256 * 1024L) {}
        UpdateManifest.parse(out.toString("UTF-8"))
    }

    // APKs also have a package signature. Rules have no signature of their own, so a
    // single proxy must never get to choose both the digest and the rule bytes.
    fun fetchRulesManifest(urls: List<Endpoint>): Fetch<UpdateManifest> {
        val result = fetchManifest(urls)
        if (result.source.url == MANIFEST) return result
        val official = fetchManifest(listOf(Endpoint(MANIFEST)))
        if (official.value.rules != result.value.rules) throw IOException("镜像与官方书源清单不一致")
        return official.copy(report = result.report + "\n" + official.report)
    }

    fun downloadFile(urls: List<Endpoint>, part: File, size: Long?, expectedHash: String,
                     progress: Progress = { _, _ -> }, validate: (File) -> Unit = {}): Fetch<File> {
        part.parentFile?.mkdirs()
        try {
            return fetch(urls, if (size == null) small else large) { body, source ->
                progress(0, source)
                val actual = part.outputStream().use { out ->
                    copy(body, out, size ?: MAX_RULE_BYTES) { progress(it, source) }
                }
                if (size != null && part.length() != size) throw IOException("文件大小不匹配")
                if (actual != expectedHash) throw IOException("SHA-256 不匹配")
                ensureActive()
                validate(part)
                part
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }
}
