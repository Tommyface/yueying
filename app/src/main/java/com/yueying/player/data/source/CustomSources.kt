package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.net.Http
import com.yueying.player.domain.model.SourceManifest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Request
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 裸 MacCMS 地址手动添加源：用户输入地址（域名/站点根/完整采集接口均可）+ 名称，
 * 自动识别候选 base，逐个探测 /api.php/provide/vod/?ac=list，
 * 成功后本地持久化（filesDir/custom_sources.json），复用 MacCmsAdapter，可删除。
 */
object CustomSources {
    private const val FILE = "custom_sources.json"
    /** 读-改-写串行锁：添加/删除/备份导入并发不互相覆盖。 */
    private val lock = Any()

    private val probeClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 读手动源：主文件损坏/超大时回退 .bak 上一版（save 覆盖前轮转），
     * 不再整表丢源后被下一次添加覆盖成只剩新源。逐条容错：单条损坏
     * 只丢该条；base 归一化剥 userinfo。
     */
    fun load(context: Context): List<SourceManifest> =
        parseFile(File(context.filesDir, FILE))
            ?: parseFile(File(context.filesDir, "$FILE.bak"))
            ?: emptyList()

    private fun parseFile(f: File): List<SourceManifest>? = runCatching {
        if (!f.exists() || f.length() > 2 * 1024 * 1024) return null
        Json.parseToJsonElement(f.readText()).jsonArray.mapNotNull { el ->
            runCatching {
                val o = el.jsonObject
                // 只认 custom- 前缀：crafted 文件/备份不能冒充内置源 id
                val id = o["id"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("custom-") } ?: return@runCatching null
                val name = o["name"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: return@runCatching null
                val base = o["base"]?.jsonPrimitive?.contentOrNull
                    ?.let { normalizeBase(it) } ?: return@runCatching null
                SourceManifest(id, name.take(40), "custom", listOf(base),
                    note = "手动添加 MacCMS", adapter = "template:maccms")
            }.getOrNull()
        }.distinctBy { it.id }
    }.getOrNull()

    /**
     * base 归一化：scheme/host 小写、剥 userinfo、去默认端口、去尾斜杠。
     * 非 http(s) 或无 host 返回 null。
     */
    internal fun normalizeBase(raw: String): String? {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf {
            it > 0 && !(scheme == "http" && it == 80) && !(scheme == "https" && it == 443)
        }
        val path = (uri.path ?: "").trimEnd('/')
        return "$scheme://$host" + (port?.let { ":$it" } ?: "") + path
    }

    /** 重复判定键：scheme 不敏感的 host[:port]+path（http/https 同站视为同一源）。 */
    private fun dupKey(base: String): String =
        normalizeBase(base)?.substringAfter("://") ?: base.lowercase()

    /**
     * 识别 + 探测 + 保存，返回新源 manifest。
     * 地址无法识别/探测不通/已存在时抛 IllegalArgumentException（消息可直接展示）。
     */
    suspend fun add(context: Context, nameInput: String, addressInput: String): SourceManifest {
        if (addressInput.length > 2048) throw IllegalArgumentException("地址过长")
        val candidates = candidateBases(addressInput)
        if (candidates.isEmpty()) throw IllegalArgumentException("地址无法识别，请输入域名或采集接口地址")
        val existing = load(context)
        if (candidates.any { c -> existing.any { dupKey(it.baseUrls.first()) == dupKey(c) } }) {
            throw IllegalArgumentException("该源已存在")
        }
        // 探测总时限 20s（UI 超时 30s 内完成）：超时/取消后绝不落盘（P1-28）
        val foundBase = withTimeoutOrNull(20_000) {
            var found: String? = null
            for (candidate in candidates) {
                currentCoroutineContext().ensureActive()
                if (probe(candidate)) { found = candidate; break }
            }
            found
        }
        val base = foundBase
            ?: throw IllegalArgumentException("探测失败：该地址未返回 MacCMS 采集接口（ac=list）")
        currentCoroutineContext().ensureActive() // 落盘前再确认未被取消/超时
        val host = runCatching { URI(base).host }.getOrNull() ?: base
        val name = nameInput.trim().take(40).ifEmpty { host }
        // id 用归一化键的 SHA-256 前 16 位，替代 32 位 hashCode 碰撞（删一个删两个）
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(dupKey(base).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        val manifest = SourceManifest(
            id = "custom-$digest",
            name = name, type = "custom", baseUrls = listOf(base),
            note = "手动添加 MacCMS",
        )
        // 落盘时锁内重读合并：探测期间另一路添加/导入不被覆盖
        synchronized(lock) {
            val current = load(context)
            if (current.any { dupKey(it.baseUrls.first()) == dupKey(base) }) {
                throw IllegalArgumentException("该源已存在")
            }
            save(context, current + manifest) // 写盘失败抛错，不再假报已添加
        }
        return manifest
    }

    fun remove(context: Context, id: String) {
        synchronized(lock) {
            save(context, load(context).filterNot { it.id == id })
        }
    }

    /**
     * 备份导入合并（P0-1）：按 id/base 去重 union，导入条目须过
     * normalizeBase 校验，返回实际新增数。不探测网络（恢复不依赖站点在线）。
     */
    fun importMerge(context: Context, imported: List<SourceManifest>): Int =
        synchronized(lock) { importMergeLocked(context, imported) }

    private fun importMergeLocked(context: Context, imported: List<SourceManifest>): Int {
        val existing = load(context)
        val knownIds = existing.map { it.id }.toMutableSet()
        val knownBases = existing.map { dupKey(it.baseUrls.first()) }.toMutableSet()
        val added = imported.mapNotNull { m ->
            val base = m.baseUrls.firstOrNull()?.let { normalizeBase(it) }
                ?: return@mapNotNull null
            // 只收 custom- 前缀 id：防 crafted 备份冒充内置/TVBox 源 id
            if (!m.id.startsWith("custom-") || m.name.isBlank()) {
                return@mapNotNull null
            }
            if (!knownIds.add(m.id) || !knownBases.add(dupKey(base))) {
                return@mapNotNull null
            }
            SourceManifest(m.id, m.name.take(40), "custom", listOf(base),
                note = "手动添加 MacCMS")
        }
        if (added.isNotEmpty()) save(context, existing + added)
        return added.size
    }

    /**
     * 候选 base（MacCmsAdapter 自行拼 /api.php/provide/vod/）：
     * - 完整采集接口 xxx/api.php/provide/vod/... → xxx
     * - xxx/api.php → xxx
     * - 站点根/子目录 → 原样；带路径时再试域名根
     * - 无 scheme 自动补 https://，探测失败再试 http://
     */
    internal fun candidateBases(input: String): List<String> {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty() || s.length > 2048) return emptyList()
        // 大写 scheme 也识别（HTTPS://…），统一小写
        val schemeMatch = Regex("^(?i)(https?)://").find(s)
        val hadScheme = schemeMatch != null
        s = if (hadScheme) schemeMatch!!.groupValues[1].lowercase() + "://" +
            s.substring(schemeMatch.value.length) else "https://$s"
        s = s.substringBefore('?').substringBefore('#').trimEnd('/')
        val raw = linkedSetOf<String>()
        when {
            s.contains("/api.php/provide/vod") ->
                raw += s.substringBefore("/api.php").trimEnd('/')
            s.endsWith("/api.php") ->
                raw += s.removeSuffix("/api.php").trimEnd('/')
            else -> {
                raw += s
                // 子目录安装时原样优先，再退域名根
                runCatching {
                    val uri = URI(s)
                    if (!uri.path.isNullOrEmpty() && uri.path != "/") {
                        raw += "${uri.scheme}://${uri.host}" +
                            if (uri.port > 0) ":${uri.port}" else ""
                    }
                }
            }
        }
        if (!hadScheme) raw += raw.map { it.replaceFirst("https://", "http://") }
        // 归一化：剥 userinfo、host 小写、去默认端口；无法归一化的候选丢弃
        return raw.mapNotNull { normalizeBase(it) }.distinct()
    }

    /** 探测 provide/vod ac=list 返回含 class/list 的 JSON（同 TvBoxImport.probe，可取消）。 */
    private suspend fun probe(base: String): Boolean = runCatchingCancellable {
        val url = "$base/api.php/provide/vod/?ac=list"
        val req = Request.Builder().url(url).header("User-Agent", "okhttp/4.12.0").build()
        val resp = Http.execute(req, probeClient)
        if (!resp.isSuccessful) return@runCatchingCancellable false
        val root = Json.parseToJsonElement(resp.body).jsonObject
        (root["class"] as? JsonArray)?.isNotEmpty() == true ||
            (root["list"] as? JsonArray)?.isNotEmpty() == true
    }.getOrDefault(false)

    /** 原子写（tmp+rename）；失败抛 IllegalStateException，调用方如实报失败。 */
    private fun save(context: Context, manifests: List<SourceManifest>) {
        val arr = buildJsonArray {
            manifests.forEach { m ->
                add(buildJsonObject {
                    put("id", m.id); put("name", m.name); put("base", m.baseUrls.first())
                })
            }
        }
        val f = File(context.filesDir, FILE)
        // 覆盖前把可解析的现版轮转 .bak（主文件已损坏时不覆盖好备份）
        if (parseFile(f) != null) runCatching {
            f.copyTo(File(context.filesDir, "$FILE.bak"), overwrite = true)
        }
        val tmp = File(context.filesDir,
            "$FILE.tmp-" + java.util.UUID.randomUUID())
        try {
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString()); tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalStateException("保存手动源失败：${e.message}", e)
        }
    }
}
