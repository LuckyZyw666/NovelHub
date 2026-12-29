package com.novelhub.android.update

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

class UpdateTest {
    private val url = "https://github.com/a"
    private val mirror = "https://m.example/prefix"
    private val endpoints = MirrorResolver(mirror).urls(url)
    private val hash = sha256("ok".toByteArray())
    private val manifest = """{"schemaVersion":1,"mirrors":[],"ios":null,
        "android":{"versionCode":2,"versionName":"1.2.0","minSupportedVersionCode":1,
        "forceUpdate":false,"publishedAt":"today","url":"$url","releasePageUrl":"$url","size":2,"sha256":"$hash"},
        "rules":{"schemaVersion":1,"version":2,"minAppVersionCode":1,"updatedAt":"today",
        "count":16,"url":"$url","sha256":"$hash"}}"""

    @Test fun mirrorOrderAndValidation() {
        assertEquals(listOf("$mirror/$url", url), endpoints.map { it.url })
        assertEquals("https://alt.example/a", MirrorResolver(mirror, "https://alt.example/a")
            .urls(url, listOf("https://alt.example/a"), listOf(mirror)).first().url)
        for (bad in listOf("http://x", "https:/bad", "https://a@b", "https://@b", "https://x?q",
            "https://x#fragment", "https://x:99999", "https://a\\b", "https://bad host")) {
            assertThrows(Exception::class.java) { prefix(bad) }
        }
    }

    @Test fun versionsAndChannel() {
        val release = UpdateManifest.parse(manifest).android
        assertTrue(release.available(AppVersion(1, "older", false)))
        assertFalse(release.available(AppVersion(1, "older", true)))
        assertFalse(release.available(AppVersion(2, "equal", false)))
        assertFalse(release.available(AppVersion(3, "newer", false)))
        for (bad in listOf(manifest.replace(url, "http://insecure"), manifest.replace(hash, "abc"),
            manifest.replace("\"size\":2", "\"size\":0"))) {
            assertThrows(Exception::class.java) { UpdateManifest.parse(bad) }
        }
    }

    private fun fake(body: (Request) -> String) = UpdateHttp(OkHttpClient.Builder().addInterceptor {
        Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body(it.request()).toResponseBody()).build()
    }.build())

    @Test fun mirroredRulesRequireIndependentDigest() {
        val sources = MirrorResolver(mirror).urls(MANIFEST)
        val divergent = fake { if (it.url.host == "m.example") manifest.replace(hash, "a".repeat(64)) else manifest }
        assertThrows(IOException::class.java) { divergent.fetchRulesManifest(sources) }
        val offline = fake { if (it.url.host != "m.example") throw IOException("offline") else manifest }
        assertThrows(IOException::class.java) { offline.fetchRulesManifest(sources) }
        assertEquals(hash, fake { manifest }.fetchRulesManifest(sources).value.rules.asset.sha256)
    }

    @Test fun fallbackIntegrityAndCancel() {
        val result = fake { if (it.url.host == "m.example") throw java.net.SocketTimeoutException() else manifest }
            .fetchManifest(endpoints)
        assertTrue(result.report.contains("超时"))
        assertEquals(url, result.source.url)
        val part = File.createTempFile("update", ".part")
        try {
            val http = fake { if (it.url.host == "m.example") "no" else "ok" }
            assertEquals(url, http.downloadFile(endpoints, part, 2, hash).source.url)
            assertEquals("ok", part.readText())
            for (size in listOf(1L, 3L, 2L)) {
                assertThrows(IOException::class.java) { http.downloadFile(endpoints, part, size, "0".repeat(64)) }
                assertFalse(part.exists())
            }
            assertThrows(CancellationException::class.java) {
                http.downloadFile(endpoints, part, 2, hash, { n, _ -> if (n > 0) http.cancel() })
            }
            assertFalse(part.exists())
        } finally { part.delete() }
    }
}
