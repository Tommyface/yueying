package com.yueying.player.data.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/**
 * 规则包 zip 容器（批次I）：把「一个 JSON」升级成「一个可分文件的包」，
 * 但**不引入第二套校验逻辑** —— 解包后拼回与单 JSON 包完全同构的文本，
 * 交给 [RulePack.parsePack] 走原来的 sha256/签名/结构校验。
 *
 * 包结构：
 * ```
 * yueying-sources-v2.zip
 * ├── manifest.json      { "version":2, "sha256":"<hex>", 可选签名字段 }
 * ├── domains.json       { "<sourceId>": ["https://...", ...] }        可选
 * ├── profiles.json      { "<sourceId>": { "seg_base":"..." } }        可选
 * ├── rules/<id>.json    单个源一份声明式规则                           可选
 * └── profiles/<id>.json 单个源的参数覆盖                               可选
 * ```
 * `profiles.json` 与 `profiles/<id>.json` 两种写法都支持（合并时后者优先），
 * 便于一个源参数多时拆文件。
 *
 * sha256 口径不变：`sha256(canonical({domains, profiles, rules}))`
 * （哪一段为空就按空对象计，与 [RulePack.parsePack] 三段式完全一致）。
 * 发布端用 `tools/gen_rulepack.mjs --zip` 生成，不要手搓。
 *
 * 安全边界（解压前逐条校验，不合规整包拒绝）：
 *  - 单条目 ≤ 1MB、解压总量 ≤ 5MB（防解压炸弹）；
 *  - 条目名不许绝对路径、不许 `..`、不许反斜杠，只允许上表里的形状；
 *  - 未知条目一律拒绝（不静默忽略，避免「以为改了其实没生效」）；
 *  - 不支持加密条目（`ZipEntry` 加密位直接拒），本场景不需要。
 */
internal object RulePackBundle {

    /** 单条目上限：单源规则/参数远小于此，1MB 足够且能挡住爆炸式条目。 */
    private const val MAX_ENTRY_BYTES = 1 * 1024 * 1024

    /** 解压总量上限：与 [RulePack] 的 5MB 包体上限对齐。 */
    private const val MAX_TOTAL_BYTES = 5 * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }
    private val ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")

    /** zip 魔数判定：本地文件/网络响应先看这四个字节决定走哪条解析。 */
    fun isZip(bytes: ByteArray): Boolean = bytes.size >= 4 &&
        bytes[0] == 0x50.toByte() && // P
        bytes[1] == 0x4B.toByte() && // K
        bytes[2] == 0x03.toByte() &&
        bytes[3] == 0x04.toByte()

    /**
     * 解包并拼成单 JSON 包文本。
     *
     * @throws IllegalArgumentException 结构/大小/条目名不合规，带具体原因
     */
    fun unpack(bytes: ByteArray): String {
        if (bytes.size > MAX_TOTAL_BYTES) {
            throw IllegalArgumentException("规则包过大（上限 5MB）")
        }
        // 1) 读出全部条目（边读边限流）
        val entries = HashMap<String, String>()
        var total = 0
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name
                    if (entry.isDirectory) { zis.closeEntry(); continue }
                    // 条目名形状校验（见类注释）
                    validateEntryName(name)
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8 * 1024)
                    var entryBytes = 0
                    while (true) {
                        val n = zis.read(buf)
                        if (n <= 0) break
                        entryBytes += n
                        if (entryBytes > MAX_ENTRY_BYTES) {
                            throw IllegalArgumentException(
                                "条目 $name 超过 1MB（疑似解压炸弹）")
                        }
                        total += n
                        if (total > MAX_TOTAL_BYTES) {
                            throw IllegalArgumentException("解压总量超过 5MB")
                        }
                        out.write(buf, 0, n)
                    }
                    zis.closeEntry()
                    if (entries.put(name, out.toString(Charsets.UTF_8.name())) != null) {
                        throw IllegalArgumentException("条目重名：$name")
                    }
                }
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("zip 解析失败：${e.message}", e)
        }
        if (entries.isEmpty()) throw IllegalArgumentException("zip 包内没有任何条目")

        // 2) manifest 必需
        val manifestText = entries["manifest.json"]
            ?: throw IllegalArgumentException("zip 包缺少 manifest.json")
        val manifest = runCatching { json.parseToJsonElement(manifestText).jsonObject }
            .getOrElse {
                throw IllegalArgumentException("manifest.json 不是合法 JSON 对象")
            }
        val version = manifest["version"]?.let {
            runCatching { it.toString().trim('"').toInt() }.getOrNull()
        } ?: throw IllegalArgumentException("manifest.json 缺少 version")

        // 3) rules：单文件 rules/<id>.json + 可选汇总 rules.json
        val rules = LinkedHashMap<String, JsonElement>()
        entries["rules.json"]?.let { text ->
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }
                .getOrElse { throw IllegalArgumentException("rules.json 不是对象") }
            obj.forEach { (id, v) -> rules[id] = v }
        }
        // 4) profiles：单文件 profiles/<id>.json + 可选汇总 profiles.json
        val profiles = LinkedHashMap<String, JsonElement>()
        entries["profiles.json"]?.let { text ->
            val obj = runCatching { json.parseToJsonElement(text).jsonObject }
                .getOrElse { throw IllegalArgumentException("profiles.json 不是对象") }
            obj.forEach { (id, v) -> profiles[id] = v }
        }

        // 逐条目收集分文件写法的 rules/<id>.json 与 profiles/<id>.json
        for ((name, text) in entries) {
            when {
                name.startsWith("rules/") && name.endsWith(".json") -> {
                    val id = name.removePrefix("rules/").removeSuffix(".json")
                    requireId(id, name)
                    if (id in rules) {
                        throw IllegalArgumentException("rules/$id.json 与 rules.json 重复定义")
                    }
                    rules[id] = runCatching { json.parseToJsonElement(text) }
                        .getOrElse { throw IllegalArgumentException("$name 不是合法 JSON") }
                }
                name.startsWith("profiles/") && name.endsWith(".json") -> {
                    val id = name.removePrefix("profiles/").removeSuffix(".json")
                    requireId(id, name)
                    // 分文件写法覆盖 profiles.json 里的同源条目
                    profiles[id] = runCatching { json.parseToJsonElement(text) }
                        .getOrElse { throw IllegalArgumentException("$name 不是合法 JSON") }
                }
            }
        }

        // 5) domains
        val domains: JsonObject? = entries["domains.json"]?.let { text ->
            runCatching { json.parseToJsonElement(text).jsonObject }
                .getOrElse { throw IllegalArgumentException("domains.json 不是对象") }
        }

        // 6) 拼回单 JSON 包（字段名与 [RulePack.parsePack] 完全一致）
        val root = LinkedHashMap<String, JsonElement>()
        root["version"] = JsonPrimitive(version)
        if (!rules.isEmpty()) root["rules"] = JsonObject(rules)
        if (domains != null && domains.isNotEmpty()) root["domains"] = domains
        if (!profiles.isEmpty()) root["profiles"] = JsonObject(profiles)
        // sha256 与可选签名字段原样透传：校验仍在 parsePack 里做
        for (key in listOf("sha256", "sigAlg", "keyId", "signature")) {
            manifest[key]?.let { root[key] = it }
        }
        return JsonObject(root).toString()
    }

    /** 条目名白名单：只允许上表里那些形状。 */
    private fun validateEntryName(name: String) {
        if (name.startsWith("/") || name.contains("..") || name.contains('\\')) {
            throw IllegalArgumentException("条目名非法：$name")
        }
        if (name.length > 128) throw IllegalArgumentException("条目名过长：$name")
        if (name in KNOWN_FILES) return
        if (name.startsWith("rules/") && name.endsWith(".json")) return
        if (name.startsWith("profiles/") && name.endsWith(".json")) return
        throw IllegalArgumentException("未知条目：$name（只允许 manifest.json/domains.json/rules.json/profiles.json/rules/<id>.json/profiles/<id>.json）")
    }

    private val KNOWN_FILES = setOf(
        "manifest.json", "domains.json", "rules.json", "profiles.json",
    )

    private fun requireId(id: String, name: String) {
        if (!ID_RE.matches(id)) {
            throw IllegalArgumentException("条目 $name 的源 id 不合规：$id")
        }
    }
}
