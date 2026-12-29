package com.novelhub.android.update

import com.novelhub.engine.OtherBooksEngine
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

internal data class RuleSet(val schema: Int, val version: Int, val count: Int, val text: String, val remote: Boolean) {
    companion object {
        fun read(meta: JSONObject, data: ByteArray, remote: Boolean): RuleSet {
            require(meta.getString("source") == if (remote) "remote" else "bundled")
            require(meta.getString("sha256") == sha256(data))
            val text = data.toString(Charsets.UTF_8)
            val count = OtherBooksEngine.validateRulesText(text)
            require(meta.getInt("count") == count)
            return RuleSet(meta.getInt("schemaVersion"), meta.getInt("rulesVersion"), count, text, remote)
        }
    }
}

/** All writes run on the update worker. Move the pair together, keeping the previous directory until reload succeeds. */
internal class RulesUpdater(root: File, private val appCode: Long, asset: (String) -> ByteArray) {
    private val installed = root.resolve("rules")
    private val backup = root.resolve("rules.previous")
    private val staging = root.resolve("rules.next")
    private val bundled = RuleSet.read(JSONObject(asset("meta.json").toString(Charsets.UTF_8)), asset("main.json"), false)
    @Volatile var active: RuleSet = load()
        private set

    private fun move(from: File, to: File) {
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
    }

    private fun load(): RuleSet {
        staging.deleteRecursively()
        if (!installed.exists() && backup.exists()) runCatching { move(backup, installed) }
        if (!installed.exists()) return bundled
        val local = runCatching {
            val file = installed.resolve("main.json")
            require(file.length() in 1..MAX_RULE_BYTES)
            val meta = JSONObject(installed.resolve("meta.json").readText())
            require(meta.getInt("schemaVersion") == bundled.schema && meta.getInt("rulesVersion") >= bundled.version)
            require(meta.optLong("minAppVersionCode", 1) <= appCode)
            RuleSet.read(meta, file.readBytes(), true)
        }.getOrNull()
        if (local == null) installed.deleteRecursively()
        backup.deleteRecursively()
        return local ?: bundled
    }

    fun compatible(rule: RuleRelease) = rule.schema == bundled.schema && rule.minimum <= appCode

    fun update(http: UpdateHttp, rule: RuleRelease, urls: List<Endpoint>, engine: OtherBooksEngine,
               force: Boolean = false): Endpoint {
        require(compatible(rule) && (rule.version > active.version || force && rule.version == active.version))
        val meta = JSONObject().put("schemaVersion", rule.schema).put("rulesVersion", rule.version)
            .put("minAppVersionCode", rule.minimum).put("count", rule.count).put("source", "remote")
            .put("updatedAt", rule.date).put("sha256", rule.asset.sha256)
        val part = staging.resolve("main.json.part")
        try {
            val result = http.downloadFile(urls, part, null, rule.asset.sha256)
            val next = RuleSet.read(meta, part.readBytes(), true)
            move(part, staging.resolve("main.json"))
            staging.resolve("meta.json").writeText(meta.toString())
            http.ensureActive()
            activate(next, engine)
            return result.source
        } finally { staging.deleteRecursively() }
    }

    fun reset(engine: OtherBooksEngine) = activate(bundled, engine)

    private fun activate(next: RuleSet, engine: OtherBooksEngine) {
        if (backup.exists()) check(backup.deleteRecursively())
        if (installed.exists()) move(installed, backup)
        try {
            if (next.remote) move(staging, installed)
            engine.reloadRules(next.text)
            active = next
        } catch (e: Exception) {
            installed.deleteRecursively()
            if (backup.exists()) move(backup, installed)
            throw e
        }
        backup.deleteRecursively()
    }
}
