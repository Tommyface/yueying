package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.net.Http
import com.yueying.player.domain.model.SourceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import com.yueying.player.data.safeString

/**
 * TVBox 多订阅导入：内置几个验证可用的公开订阅 + 自定义 URL，
 * 拉配置后提取 type=1 且 api 含 provide/vod 的 MacCMS 站，按站名去重，
 * 并发探测 ac=list 可达后取前 [MAX_SITES] 个，缓存到本地 JSON
 * （按订阅 URL 隔离缓存文件），首页源 chips 与内置源并列，复用 MacCmsAdapter。
 * spider jar 站（type=3）不导入，故内置订阅只选含 type1 站的
 * （肥猫全 type3、饭太硬图片隐写加密，均不适合提取，未内置）。
 * 多仓配置（只有 urls 无 sites）逐条线路试到含 sites 为止。
 * 删除（任务C）：单站走 [deleteSite] 黑名单、整订阅走
 * [deleteSubscription] 清缓存停用，记录在 [SourceDeletion]。
 */
object TvBoxImport {
    data class Subscription(val name: String, val url: String)

    /** 内置订阅（2026-12-26 curl 验证可用，见 tvbox-sources.md）。 */
    val BUILTIN = listOf(
        Subscription("喵喵", "https://anaer.github.io/Meow/meow.json"),
        Subscription("刺桐", "https://www.cttv.vip/ys/json/ctys.json"),
        Subscription("王二小", "https://9280.kstore.vip/newwex.json"),
        Subscription("老刘备", "https://raw.liucn.cc/box/m.json"),
    )

    private const val MAX_SITES = 20
    private const val PREFS = "tvbox"
    private const val LEGACY_CACHE = "tvbox_sources.json" // 单订阅时代的喵喵缓存

    private val probeClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    /** 当前订阅（SharedPreferences 持久化，默认喵喵）。 */
    fun current(context: Context): Subscription {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = prefs.safeString("url", null)?.takeIf { it.isNotBlank() }
            ?: return BUILTIN.first()
        val name = prefs.safeString("name", null)?.takeIf { it.isNotBlank() }
            ?: BUILTIN.firstOrNull { it.url == url }?.name ?: "自定义"
        return Subscription(name, url)
    }

    /** 安全模式恢复：清全部订阅缓存并恢复默认订阅（坏订阅/坏缓存一键清除）。
     *  整订阅删除标记一并清除（恢复默认订阅可用）；单站黑名单与内置
     *  禁用名单是逐源显式删除，不在此清除。 */
    fun clearCacheAndReset(context: Context) {
        runCatching {
            context.filesDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.startsWith("tvbox_") ||
                        f.name == LEGACY_CACHE)) {
                    runCatching { f.delete() }
                }
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("url").remove("name").remove("customUrl").apply()
            SourceDeletion.clearTvBoxSubscriptionDeletedAny(context)
        }
    }

    fun setCurrent(context: Context, sub: Subscription) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("name", sub.name).putString("url", sub.url).apply()
        // 显式切换/重新导入 = 恢复该订阅：清除整订阅删除标记
        // （启动自动刷新不走这里，删后不会自己回来）
        SourceDeletion.clearTvBoxSubscriptionDeleted(context, sub.url)
    }

    /**
     * 删除单个 TVBox 站（任务C）：记黑名单（订阅+站 id，刷新提取与
     * 读缓存都过滤，刷新后不回来）并立即从该订阅缓存文件剔除，
     * .bak 一并删（防主文件损坏回退时旧站名残留；黑名单本已兜底）。
     * 文件 IO，调用方放 IO 线程。
     */
    fun deleteSite(context: Context, sub: Subscription, siteId: String) {
        SourceDeletion.blacklistTvBoxSite(context, sub.url, siteId)
        runCatching {
            val kept = loadCached(context, sub) // 已按黑名单过滤
            saveCacheSync(context, sub, kept)
            File(cacheFile(context, sub).parentFile,
                cacheFile(context, sub).name + ".bak").delete()
        }
    }

    /**
     * 删除整个订阅（任务C）：清该订阅缓存（含 .bak 与旧版单文件
     * 缓存）并记删除标记停用 TVBox——启动自动刷新/读缓存不再
     * 导入；当前订阅记录保留，订阅管理页显式切换/重新导入即恢复
     * （单站黑名单保留，逐站删除不因整删重导而复活）。
     * 文件 IO，调用方放 IO 线程。
     */
    fun deleteSubscription(context: Context, sub: Subscription) {
        SourceDeletion.markTvBoxSubscriptionDeleted(context, sub.url)
        runCatching {
            val f = cacheFile(context, sub)
            f.delete()
            File(f.parentFile, f.name + ".bak").delete()
            if (sub.url == BUILTIN.first().url) {
                File(context.filesDir, LEGACY_CACHE).delete()
                File(context.filesDir, "$LEGACY_CACHE.bak").delete()
            }
        }
    }

    /** 该订阅是否已被整删停用（管理页状态展示）。 */
    fun isSubscriptionDeleted(context: Context, sub: Subscription): Boolean =
        SourceDeletion.isTvBoxSubscriptionDeleted(context, sub.url)

    /** 上次输入的自定义订阅 URL（回填输入框用）。 */
    fun customUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString("customUrl", "") ?: ""

    fun setCustomUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("customUrl", url).apply()
    }

    private fun cacheFile(context: Context, sub: Subscription): File {
        // SHA-256 文件名：hashCode 碰撞会串订阅缓存
        val name = java.security.MessageDigest.getInstance("SHA-256")
            .digest(sub.url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(context.filesDir, "tvbox_$name.json")
    }

    /**
     * 读某订阅的本地缓存（启动即用，不等网络）；无缓存返回空。
     * 主文件损坏（写一半被杀/备份恢复异型）时回退 saveCache 留的
     * .bak 上一版，不整表丢站；条目校验 id 前缀与 base 合法性，
     * 防备份/缓存被改坏后冒充内置源 id 或塞入非 http 地址。
     */
    fun loadCached(context: Context, sub: Subscription = current(context)): List<SourceManifest> {
        // 整订阅已删停用：缓存即使残留也不再导入（任务C）
        if (SourceDeletion.isTvBoxSubscriptionDeleted(context, sub.url)) {
            return emptyList()
        }
        var f = cacheFile(context, sub)
        // 兼容旧版单文件缓存：喵喵无隔离缓存时回退读旧文件
        if (!f.exists() && sub.url == BUILTIN.first().url) {
            f = File(context.filesDir, LEGACY_CACHE)
        }
        val cached = parseCacheFile(f, sub)
            ?: parseCacheFile(File(f.parentFile, f.name + ".bak"), sub)
            ?: emptyList()
        // 单站黑名单过滤：已删站不因缓存/.bak 回退复活
        return SourceDeletion.filterTvBoxSites(context, sub.url, cached)
    }

    private fun parseCacheFile(f: File, sub: Subscription): List<SourceManifest>? =
        runCatching {
            if (!f.exists() || f.length() > 1024 * 1024) return null
            // 逐条容错（P2-37）：单个元素损坏只丢该条，不整表清空
            Json.parseToJsonElement(f.readText()).jsonArray.mapNotNull { el ->
                runCatching {
                    val o = el.jsonObject
                    val id = o.str("id")?.takeIf { it.startsWith("tvbox-") }
                        ?: return@runCatching null
                    val name = o.str("name") ?: return@runCatching null
                    val base = o.str("base")?.let { CustomSources.normalizeBase(it) }
                        ?: return@runCatching null
                    SourceManifest(id, name.take(40), "tvbox", listOf(base),
                        note = "TVBox ${sub.name}订阅", adapter = "template:maccms")
                }.getOrNull()
            }.distinctBy { it.id }.takeIf { it.isNotEmpty() }
        }.getOrNull()

    /**
     * 拉订阅 → 提取 → 探测 → 写该订阅的隔离缓存，返回可用站 manifest。
     * 失败抛异常，调用方保留缓存结果。单站黑名单在探测前过滤
     * （已删站不回来、也不占 MAX_SITES 名额）；整订阅删除标记不在
     * 此拦截——显式切换/重新导入走 refreshTvBoxFresh+setCurrent
     * 恢复，启动自动刷新由 SourceRegistry.refreshTvBox 拦截。
     */
    suspend fun refresh(
        context: Context,
        sub: Subscription = current(context),
    ): List<SourceManifest> {
        validateUrl(sub.url)
        val candidates = SourceDeletion.filterTvBoxSites(
            context, sub.url, extract(fetchConfig(sub.url), sub.name))
        // 限并发 8 + 凑满 MAX_SITES 即停（P2-37）：数百站不再全探完才取 20
        val semaphore = Semaphore(8)
        val found = java.util.concurrent.atomic.AtomicInteger(0)
        val reachable = coroutineScope {
            candidates.map { m ->
                async(Dispatchers.IO) {
                    if (found.get() >= MAX_SITES) return@async m to false
                    semaphore.withPermit {
                        if (found.get() >= MAX_SITES) return@withPermit m to false
                        val ok = probe(m)
                        if (ok) found.incrementAndGet()
                        m to ok
                    }
                }
            }.awaitAll()
        }.filter { it.second }.map { it.first }.take(MAX_SITES)
        if (reachable.isNotEmpty()) saveCache(context, sub, reachable)
        return reachable
    }

    /** 导入前校验 URL（P2-37）：只收 http/https 且有 host、无 userinfo，报错说清原因。 */
    internal fun validateUrl(url: String) {
        val u = runCatching { java.net.URI(url.trim()) }.getOrNull()
            ?: throw IllegalArgumentException("订阅地址格式无效：$url")
        if (u.scheme?.lowercase() !in setOf("http", "https") || u.host.isNullOrBlank()) {
            throw IllegalArgumentException("订阅地址须为 http/https 链接：$url")
        }
        if (!u.userInfo.isNullOrBlank()) {
            throw IllegalArgumentException("订阅地址不应含账号密码")
        }
    }

    /**
     * 拉配置；多仓（urls 无 sites）逐条线路试（最多 5 条），
     * 第一条含 sites 的即用，不再只跟第一条（P2-37）。
     */
    private suspend fun fetchConfig(url: String): String {
        val body = Http.getOnce(url.trim()).body
        val root = runCatching { Json.parseToJsonElement(sanitize(body)).jsonObject }
            .getOrNull() ?: return body
        if (root["sites"] != null) return body
        val urls = (root["urls"] as? JsonArray)
            ?.mapNotNull { runCatching { it.jsonObject.str("url") }.getOrNull() }
            ?.take(5) ?: return body
        var last: Exception? = null
        for (next in urls) {
            try {
                validateUrl(next)
                val nextBody = Http.getOnce(next.trim()).body
                val nextRoot = runCatching {
                    Json.parseToJsonElement(sanitize(nextBody)).jsonObject
                }.getOrNull()
                if (nextRoot?.get("sites") != null) return nextBody
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) { last = e }
        }
        if (last != null) throw last
        return body
    }

    /** 去尾逗号（部分公开配置非严格 JSON）。 */
    private fun sanitize(json: String): String =
        json.replace(Regex(""",(\s*[}\]])"""), "$1")

    /** 纯提取：type=1、api 含 provide/vod、站名去重（同名多镜像只留首个），再按 id 去重（同 api 不同站名 id 相同，P1-15）。 */
    internal fun extract(configJson: String, subName: String = "喵喵"): List<SourceManifest> {
        val sites = runCatching {
            Json.parseToJsonElement(sanitize(configJson)).jsonObject["sites"]?.jsonArray
        }.getOrNull() ?: return emptyList()
        val seen = mutableSetOf<String>()
        return sites.mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            // type 可能是数字 1 或字符串 "1"（P2-37）
            val typeEl = o["type"]?.jsonPrimitive
            if (typeEl?.intOrNull != 1 && typeEl?.contentOrNull != "1") {
                return@mapNotNull null
            }
            val api = o.str("api")?.trim()?.trimEnd('/') ?: return@mapNotNull null
            if (!api.contains("provide/vod")) return@mapNotNull null
            // MacCmsAdapter 自行拼 /api.php/provide/vod/，base 只留站根：
            // api 含 provide/vod 但不含 /api.php（如 /index.php/provide/vod、
            // /provide/vod）时同样剥到站根，不再整条当 base 必 404
            val base = api
                .substringBefore("/api.php/provide/vod")
                .substringBefore("/index.php/provide/vod")
                .substringBefore("/provide/vod")
                .trimEnd('/')
            val uri = runCatching { java.net.URI(base) }.getOrNull()
            if (uri?.scheme?.lowercase() !in setOf("http", "https") ||
                uri?.host.isNullOrBlank() || !uri?.userInfo.isNullOrBlank()) {
                return@mapNotNull null
            }
            val name = (o.str("name") ?: return@mapNotNull null)
                .replace(Regex("^\\d+[-_ ]*"), "").trim()
            if (name.isEmpty() || !seen.add(name)) return@mapNotNull null
            SourceManifest(
                id = "tvbox-" + Integer.toHexString(api.hashCode()),
                name = name,
                type = "tvbox",
                baseUrls = listOf(base),
                note = "TVBox ${subName}订阅", adapter = "template:maccms",
            )
        }.distinctBy { it.id }
    }

    /** 探测 provide/vod ac=list 返回含 class/list 的 JSON（可取消，单次尝试）。 */
    private suspend fun probe(manifest: SourceManifest): Boolean = runCatchingCancellable {
        val url = manifest.baseUrls.first() + "/api.php/provide/vod/?ac=list"
        val req = Request.Builder().url(url).header("User-Agent", "okhttp/4.12.0").build()
        val resp = Http.execute(req, probeClient)
        if (!resp.isSuccessful) return@runCatchingCancellable false
        val root = Json.parseToJsonElement(resp.body).jsonObject
        (root["class"] as? JsonArray)?.isNotEmpty() == true ||
            (root["list"] as? JsonArray)?.isNotEmpty() == true
    }.getOrDefault(false)

    /** 备份导入恢复订阅站点缓存（P0-1）：直接落隔离缓存，不拉网络。
     *  只收 tvbox- 前缀 id + http(s) 有 host 无 userinfo 的 base，
     *  防 crafted 备份注入冒充内置 id / 怪异地址的站点。 */
    suspend fun restoreCache(
        context: Context, sub: Subscription, manifests: List<SourceManifest>,
    ) = saveCache(context, sub, SourceDeletion.filterTvBoxSites(
        context, sub.url, manifests).filter { m ->
        m.id.startsWith("tvbox-") && m.name.isNotBlank() &&
            m.baseUrls.firstOrNull()?.let { base ->
                val uri = runCatching { java.net.URI(base.trim()) }.getOrNull()
                uri?.scheme?.lowercase() in setOf("http", "https") &&
                    !uri?.host.isNullOrBlank() && uri?.userInfo.isNullOrBlank()
            } == true
    }.distinctBy { it.id }.take(MAX_SITES))

    private suspend fun saveCache(
        context: Context,
        sub: Subscription,
        manifests: List<SourceManifest>,
    ) = withContext(Dispatchers.IO) { saveCacheSync(context, sub, manifests) }

    /** 同步写缓存（deleteSite 剔站复用；调用方保证 IO 线程）。 */
    private fun saveCacheSync(
        context: Context,
        sub: Subscription,
        manifests: List<SourceManifest>,
    ) {
        val arr = buildJsonArray {
            manifests.forEach { m ->
                add(buildJsonObject {
                    put("id", m.id); put("name", m.name); put("base", m.baseUrls.first())
                })
            }
        }
        // 原子写且失败不影响本次刷新结果（P2-37）：写坏只丢缓存，不丢新站。
        // 覆盖前把上一版留 .bak（loadCached 损坏回退）；tmp 名唯一防并发写坏。
        runCatching {
            val f = cacheFile(context, sub)
            if (f.exists()) runCatching {
                f.copyTo(File(f.parentFile, f.name + ".bak"), overwrite = true)
            }
            val tmp = File(f.parentFile,
                f.name + ".tmp-" + java.util.UUID.randomUUID())
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) { f.writeText(arr.toString()); tmp.delete() }
        }
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
}
