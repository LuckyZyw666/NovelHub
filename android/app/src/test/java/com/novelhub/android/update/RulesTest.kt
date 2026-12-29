package com.novelhub.android.update

import com.novelhub.engine.OtherBooksEngine
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class RulesTest {
    @Test fun installRecoverResetAndUpgrade() {
        val root = Files.createTempDirectory("rules-test").toFile()
        val bundled = """[{"url":"https://a.example/","name":"内置"}]"""
        val remote = bundled.replace("内置", "远程")
        fun store(version: Int = 1) = RulesUpdater(root, 2) { name ->
            if (name == "main.json") bundled.toByteArray()
            else JSONObject().put("rulesVersion", version).put("schemaVersion", 1).put("count", 1)
                .put("source", "bundled").put("sha256", sha256(bundled.toByteArray())).toString().toByteArray()
        }
        val url = "https://example.org/main.json"
        fun rule(body: String) = RuleRelease(2, 1, 2, "today", 1, "", Asset(url, emptyList(), sha256(body.toByteArray())))
        val updater = store()
        assertFalse(updater.compatible(rule(remote).copy(schema = 2)))
        assertFalse(updater.compatible(rule(remote).copy(minimum = 3)))
        try {
            OtherBooksEngine(bundled, root.resolve("books"), root.resolve("cache"), root.resolve("queue"), {}).use { engine ->
                fun apply(text: String, force: Boolean = false) {
                    val client = OkHttpClient.Builder().addInterceptor {
                        Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(text.toResponseBody()).build()
                    }.build()
                    updater.update(UpdateHttp(client), rule(text), listOf(Endpoint(url)), engine, force)
                }
                apply(remote)
                assertEquals(remote, updater.active.text)
                assertEquals(remote, store(2).active.text)
                assertThrows(Exception::class.java) { apply("[]", true) }
                assertThrows(Exception::class.java) { apply(remote) }
                assertEquals(remote, store().active.text)
                assertTrue(root.resolve("rules").renameTo(root.resolve("rules.previous")))
                assertEquals(remote, store().active.text)
                root.resolve("rules/main.json").writeText("invalid")
                assertEquals(bundled, store().active.text)
                apply(remote, true)
                updater.reset(engine)
                assertFalse(store().active.remote)
                apply(remote)
                assertEquals(3, store(3).active.version)
                assertFalse(root.resolve("rules").exists())
            }
        } finally { root.deleteRecursively() }
    }
}
