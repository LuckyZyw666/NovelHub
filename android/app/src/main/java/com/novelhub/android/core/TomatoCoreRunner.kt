package com.novelhub.android.core

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TomatoCoreRunner(private val context: Context) : AutoCloseable {
    private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .callTimeout(6, TimeUnit.SECONDS).followRedirects(false).build()
    // Long merges can delay the local jobs endpoint. Keep UI and cancel calls short.
    private val backgroundHttp = http.newBuilder()
        .readTimeout(18, TimeUnit.SECONDS).callTimeout(18, TimeUnit.SECONDS).build()
    private val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    @Volatile private var process: Process? = null
    val books = File(context.filesDir, "books/番茄小说")
    lateinit var origin: String
        private set
    val alive get() = process?.isAlive == true

    @Synchronized fun start(): String {
        val home = File(context.filesDir, "core").apply { mkdirs() }
        books.mkdirs()
        if (!alive) {
            val binary = File(context.applicationInfo.nativeLibraryDir, "libtomatocore.so")
            var started = false
            for (attempt in 1..3) {
                val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val addr = "127.0.0.1:$port"
                origin = "http://$addr"
                val child = ProcessBuilder(binary.path, "--server", "--data-dir", home.path)
                    .directory(books).redirectErrorStream(true).apply {
                        environment().putAll(mapOf("TOMATO_WEB_ADDR" to addr, "TOMATO_WEB_PASSWORD" to secret,
                            "CARGO" to "android-managed", "HOME" to home.path, "TMPDIR" to context.cacheDir.path))
                    }.start()
                process = child
                child.outputStream.close()
                val ready = CountDownLatch(1)
                val log = StringBuffer()
                thread(isDaemon = true, name = "tomato-output") {
                    runCatching {
                        child.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach {
                                if (it.contains("listening on http://$addr/ (LOCKED)")) ready.countDown()
                                if (log.length < 1200) log.append(it.replace(secret, "***").take(300)).append('\n')
                            }
                        }
                    }
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
                while (child.isAlive && System.nanoTime() < deadline && !ready.await(100, TimeUnit.MILLISECONDS)) Unit
                if (!child.isAlive && ready.count > 0L && attempt < 3) {
                    close()
                    Thread.sleep(100L)
                    continue
                }
                try {
                    check(child.isAlive && ready.count == 0L) { "番茄核心启动失败\n$log" }
                    http.newCall(Request.Builder().url("$origin/api/status").build()).execute().use {
                        check(it.code == 401) { "核心未开启访问保护" }
                    }
                    val status = api("/api/status")
                    check(status.getBoolean("locked") && status.getString("version") == "2.5.3"
                        && status.getString("bind_addr") == addr) { "核心版本或地址不匹配" }
                    started = true
                    break
                } catch (e: Exception) {
                    close()
                    throw e
                }
            }
            check(started) { "番茄核心启动失败" }
        }
        val body = JSONObject().put("password", secret).toString().toRequestBody("application/json".toMediaType())
        val login = Request.Builder().url("$origin/api/login").post(body).build()
        return http.newCall(login).execute().use {
            check(it.isSuccessful) { "登录失败 ${it.code}" }
            it.headers("Set-Cookie").first { value ->
                value.startsWith("tomato_session=") && value.contains("HttpOnly", true)
            }
        }
    }

    fun api(path: String, post: Boolean = false, background: Boolean = false): JSONObject {
        check(alive)
        val req = Request.Builder().url(origin + path).header("x-tomato-password", secret)
        if (post) req.post(ByteArray(0).toRequestBody())
        val client = if (background && path == "/api/jobs" && !post) backgroundHttp else http
        return client.newCall(req.build()).execute().use {
            check(it.isSuccessful) { "请求失败 ${it.code}" }
            JSONObject(it.body!!.string())
        }
    }

    fun index(): String = http.newCall(Request.Builder().url("$origin/").build()).execute().use {
        check(it.isSuccessful)
        it.body!!.string()
    }

    @Synchronized override fun close() {
        process?.destroyForcibly()
        process = null
    }
}
