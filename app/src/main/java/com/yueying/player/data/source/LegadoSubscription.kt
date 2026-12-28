package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 阅读（Legado）书源网络订阅（插件化阶段一，见
 * files/PLUGIN_STRATEGY.md 与 docs/LEGADO_IMPORT.md）：
 * 用户自填订阅 URL（内置不预置第三方仓库，可多个）→ 拉取整仓 JSON
 * → [LegadoImport.convertRepository] 转换 → 与已安装源做差异预览
 * （新增/更新/未变/阻断/本地已手改/仓库已失效）→ 用户勾选才落盘
 * 为本地规则源。更新纪律照 RulePack：已安装源新版先试解析列表
 * 非空才替换、失败保留旧版；整批落盘前留 previous 快照可回滚；
 * 自动检查只提示、绝不自动落盘，更绝不自动新增（新增永远预览
 * 勾选，防仓库投毒把源塞进普通模式）。
 *
 * 模式隔离 fail-closed 不放宽：成人识别沿用转换器；落盘时逐源按
 * 草稿 adultGroup 落分组修正（不走「全部本地源归当前模式」）；
 * UI 层在普通模式隐藏成人条目名称（见 LegadoSubscriptionSection）。
 * header Cookie 只发同域、Authorization 不转等纪律在转换器内，
 * 网络入口不放宽：订阅拉取只 https、限 10MB、重定向 ≤5 且不许
 * 降级 http、不带任何 Cookie/Authorization。
 */
object LegadoSubscription {

    const val MAX_BYTES = 10 * 1024 * 1024
    const val MAX_REDIRECTS = 5
    const val MAX_SUBSCRIPTIONS = 20
    /** 自动检查最小间隔：进页面触发时距上次不足此值不重复拉。 */
    const val AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    private const val STORE_FILE = "legado_subscriptions.json"
    private const val PREV_RULES_FILE = "legado_previous_local_rules.json"
    private val lock = Any()

    data class Subscription(
        val id: String,
        val name: String,
        val url: String,
        val lastHash: String = "",
        val lastCheckedAt: Long = 0,
        val lastSourceCount: Int = 0,
    )

    /** 已安装订阅源台账：身份键 → 本地规则源。draftHash 为安装时
     *  草稿导出文本哈希，本地手改后与现草稿哈希不一致即判已修改。 */
    data class InstalledRecord(
        val identityKey: String,
        val sourceId: String,
        val subscriptionId: String,
        val contentHash: String,
        val draftHash: String,
        val adult: Boolean,
        val name: String,
    )

    enum class Kind { NEW, UPDATE, UNCHANGED, BLOCKED, MODIFIED, REMOVED }

    data class DiffItem(
        val kind: Kind,
        val identityKey: String,
        val result: LegadoImport.Result?,
        val installed: InstalledRecord?,
        val note: String = "",
    ) {
        val name: String get() = result?.name ?: installed?.name ?: identityKey
        val adult: Boolean get() = result?.adult ?: installed?.adult ?: false
        /** 只有新增/更新可勾选落盘；阻断/已手改/失效/未变一律不可。 */
        val selectable: Boolean get() = kind == Kind.NEW || kind == Kind.UPDATE
    }

    data class Diff(val items: List<DiffItem>, val duplicates: Int)

    data class Preview(
        val subscription: Subscription,
        val items: List<DiffItem>,
        val duplicates: Int,
        val fromCache: Boolean,
        val hashChanged: Boolean,
    ) {
        /** 当前模式可见条目：非成人模式隐藏成人条目（名称不泄漏）。 */
        fun visibleItems(adultMode: Boolean?): List<DiffItem> =
            if (adultMode == true) items else items.filter { !it.adult }

        fun hiddenAdultCount(adultMode: Boolean?): Int =
            if (adultMode == true) 0 else items.count { it.adult }
    }

    data class AppliedEntry(val name: String, val adult: Boolean, val kind: Kind)

    data class ApplyReport(
        val applied: List<AppliedEntry>,
        val trialFailed: List<AppliedEntry>,
        val modifiedSkipped: Int,
        val removedKept: Int,
    )

    // ---- 纯逻辑（可离线单测） ----

    /** 订阅 URL 校验：只 https、有 host、无 userinfo。返回 trim 后 URL。 */
    fun validateUrl(url: String): String {
        val u = url.trim()
        if (u.isEmpty() || u.length > 2048) {
            throw IllegalArgumentException("订阅地址为空或过长")
        }
        val uri = runCatching { URI(u) }.getOrNull()
            ?: throw IllegalArgumentException("订阅地址格式无效")
        if (uri.scheme?.lowercase() != "https") {
            throw IllegalArgumentException("书源订阅只支持 https 地址")
        }
        if (uri.host.isNullOrBlank()) {
            throw IllegalArgumentException("订阅地址缺少域名")
        }
        if (!uri.userInfo.isNullOrBlank()) {
            throw IllegalArgumentException("订阅地址不应含账号密码")
        }
        return u
    }

    /** 拉取体积上限校验（Content-Length 预检与流式读共用）。 */
    fun checkSize(bytes: Long) {
        if (bytes > MAX_BYTES) {
            throw IllegalArgumentException(
                "书源仓库过大（${bytes / 1024 / 1024}MB，上限 10MB）")
        }
    }

    /**
     * 身份键：bookSourceUrl 规范化。scheme/host 小写、去默认端口、
     * 路径去尾斜杠；query/fragment 保留（Legado 用 #后缀区分同站
     * 多源，抹掉会串源）。无 scheme 按 https 补（与转换器一致）。
     * 无法解析返回空串，调用方以名称+内容哈希兜底区分阻断条目。
     */
    fun identityKey(sourceUrl: String): String {
        val raw = sourceUrl.lines().firstOrNull()?.trim().orEmpty()
        if (raw.isBlank() || "{{" in raw) return ""
        val withScheme = if ("://" in raw) raw else "https://$raw"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase() ?: return ""
        val host = uri.host?.lowercase() ?: return ""
        if (scheme !in setOf("http", "https")) return ""
        val port = uri.port.takeIf {
            it > 0 && !(scheme == "https" && it == 443) &&
                !(scheme == "http" && it == 80)
        }
        val path = (uri.rawPath ?: "").trimEnd('/')
        return buildString {
            append(scheme).append("://").append(host)
            port?.let { append(":").append(it) }
            append(path)
            uri.rawQuery?.let { append("?").append(it) }
            uri.rawFragment?.let { append("#").append(it) }
        }
    }

    fun subscriptionId(url: String): String =
        RulePack.sha256Hex(url.trim()).take(16)

    fun draftHash(draft: RuleDraft): String =
        RulePack.sha256Hex(draft.exportText())

    /**
     * 差异合并（纯函数）：[results] 为仓库转换结果，[installed] 为
     * 台账，[localDraftHashes] 为现本地规则源 id→草稿哈希（判手改
     * 与台账是否还对应真实存在的源）。
     * - 台账有、本地源还在、内容哈希变了、未手改 → UPDATE
     * - 台账有、内容变了、本地已手改 → MODIFIED（跳过并提示）
     * - 台账有、新版转换阻断 → BLOCKED（保留旧版）
     * - 台账无、本地已有同 id 规则源（粘贴导入/手建撞 id）→ UPDATE
     *   并注明覆盖，同样先试解析才替换
     * - 本订阅台账有、仓库已无 → REMOVED（本地保留，不自动删除）
     */
    fun diff(
        results: List<LegadoImport.Result>,
        installed: List<InstalledRecord>,
        localDraftHashes: Map<String, String>,
        subscriptionId: String,
    ): Diff {
        val byIdentity = installed.associateBy { it.identityKey }
        val seen = mutableSetOf<String>()
        var duplicates = 0
        val items = mutableListOf<DiffItem>()
        for (result in results) {
            val identity = identityKey(result.sourceUrl).ifBlank {
                "invalid:${result.name}:${result.contentHash.take(8)}"
            }
            if (!seen.add(identity)) { duplicates++; continue }
            val record = byIdentity[identity]
                ?.takeIf { it.sourceId in localDraftHashes }
            val draft = result.draft
            val item = when {
                record == null && draft == null ->
                    DiffItem(Kind.BLOCKED, identity, result, null)
                record == null && draft!!.sourceId() in localDraftHashes ->
                    DiffItem(Kind.UPDATE, identity, result, null,
                        "覆盖已有本地源（非订阅安装）")
                record == null ->
                    DiffItem(Kind.NEW, identity, result, null)
                draft == null ->
                    DiffItem(Kind.BLOCKED, identity, result, record,
                        "新版需人工适配，保留已安装旧版")
                result.contentHash == record.contentHash ->
                    DiffItem(Kind.UNCHANGED, identity, result, record,
                        if (localDraftHashes[record.sourceId] !=
                            record.draftHash) "本地已手改" else "")
                localDraftHashes[record.sourceId] != record.draftHash ->
                    DiffItem(Kind.MODIFIED, identity, result, record,
                        "本地已手改，跳过更新")
                else ->
                    DiffItem(Kind.UPDATE, identity, result, record,
                        if (record.subscriptionId.isNotBlank() &&
                            record.subscriptionId != subscriptionId) {
                            "原属其他订阅"
                        } else "")
            }
            items += item
        }
        installed.filter {
            it.subscriptionId == subscriptionId &&
                it.identityKey !in seen &&
                it.sourceId in localDraftHashes
        }.forEach { record ->
            items += DiffItem(Kind.REMOVED, record.identityKey, null, record,
                "仓库已无此源，本地保留（不自动删除）")
        }
        val order = listOf(Kind.UPDATE, Kind.NEW, Kind.MODIFIED,
            Kind.BLOCKED, Kind.REMOVED, Kind.UNCHANGED)
        return Diff(
            items.sortedWith(compareBy<DiffItem> { order.indexOf(it.kind) }
                .thenBy { it.name }),
            duplicates)
    }

    /** 自动更新候选：只含已安装源的 UPDATE，绝不含 NEW。 */
    fun autoUpdateItems(items: List<DiffItem>): List<DiffItem> =
        items.filter { it.kind == Kind.UPDATE && it.installed != null }

    /** 勾选 → 可落盘条目：未勾选/阻断/已手改/失效/未变一律滤掉。 */
    fun applyable(items: List<DiffItem>, selected: Set<String>):
        List<DiffItem> =
        items.filter { it.identityKey in selected && it.selectable &&
            it.result?.draft != null }

    // ---- 持久化（订阅列表/台账/自动检查开关，单文件原子写） ----

    data class Store(
        val autoCheck: Boolean = false,
        val lastAutoCheckAt: Long = 0,
        val subscriptions: List<Subscription> = emptyList(),
        val installed: List<InstalledRecord> = emptyList(),
        val prevInstalled: List<InstalledRecord>? = null,
        val prevAt: Long = 0,
    )

    fun loadStore(context: Context): Store =
        parseStore(File(context.filesDir, STORE_FILE))
            ?: parseStore(File(context.filesDir, "$STORE_FILE.bak"))
            ?: Store()

    private fun parseStore(f: File): Store? = runCatching {
        if (!f.exists() || f.length() > 4 * 1024 * 1024) return null
        val root = Json.parseToJsonElement(f.readText()).jsonObject
        fun subs(key: String): List<Subscription> =
            (root[key] as? JsonArray)?.mapNotNull { el ->
                runCatching {
                    val o = el.jsonObject
                    val url = o.str("url") ?: return@runCatching null
                    Subscription(
                        id = o.str("id") ?: subscriptionId(url),
                        name = o.str("name") ?: url,
                        url = url,
                        lastHash = o.str("lastHash") ?: "",
                        lastCheckedAt = o["lastCheckedAt"]?.jsonPrimitive
                            ?.longOrNull ?: 0,
                        lastSourceCount = o["lastSourceCount"]?.jsonPrimitive
                            ?.contentOrNull?.toIntOrNull() ?: 0,
                    )
                }.getOrNull()
            } ?: emptyList()
        fun records(key: String): List<InstalledRecord>? =
            (root[key] as? JsonArray)?.mapNotNull { el ->
                runCatching {
                    val o = el.jsonObject
                    InstalledRecord(
                        identityKey = o.str("identityKey")
                            ?: return@runCatching null,
                        sourceId = o.str("sourceId")
                            ?: return@runCatching null,
                        subscriptionId = o.str("subscriptionId") ?: "",
                        contentHash = o.str("contentHash") ?: "",
                        draftHash = o.str("draftHash") ?: "",
                        adult = o.str("adult") == "true",
                        name = o.str("name") ?: "",
                    )
                }.getOrNull()
            }
        Store(
            autoCheck = root.str("autoCheck") == "true",
            lastAutoCheckAt = root["lastAutoCheckAt"]?.jsonPrimitive
                ?.longOrNull ?: 0,
            subscriptions = subs("subscriptions")
                .distinctBy { it.id }.take(MAX_SUBSCRIPTIONS),
            installed = records("installed") ?: emptyList(),
            prevInstalled = records("prevInstalled"),
            prevAt = root["prevAt"]?.jsonPrimitive?.longOrNull ?: 0,
        )
    }.getOrNull()

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun saveStore(context: Context, store: Store) {
        fun subJson(s: Subscription) = buildJsonObject {
            put("id", s.id); put("name", s.name); put("url", s.url)
            put("lastHash", s.lastHash)
            put("lastCheckedAt", s.lastCheckedAt)
            put("lastSourceCount", s.lastSourceCount)
        }
        fun recordJson(r: InstalledRecord) = buildJsonObject {
            put("identityKey", r.identityKey); put("sourceId", r.sourceId)
            put("subscriptionId", r.subscriptionId)
            put("contentHash", r.contentHash); put("draftHash", r.draftHash)
            put("adult", r.adult.toString()); put("name", r.name)
        }
        val root = buildJsonObject {
            put("autoCheck", store.autoCheck.toString())
            put("lastAutoCheckAt", store.lastAutoCheckAt)
            put("subscriptions", buildJsonArray {
                store.subscriptions.forEach { add(subJson(it)) }
            })
            put("installed", buildJsonArray {
                store.installed.forEach { add(recordJson(it)) }
            })
            store.prevInstalled?.let { prev ->
                put("prevInstalled", buildJsonArray {
                    prev.forEach { add(recordJson(it)) }
                })
            }
            put("prevAt", store.prevAt)
        }
        val f = File(context.filesDir, STORE_FILE)
        if (parseStore(f) != null) runCatching {
            f.copyTo(File(context.filesDir, "$STORE_FILE.bak"),
                overwrite = true)
        }
        val tmp = File(context.filesDir,
            "$STORE_FILE.tmp-" + java.util.UUID.randomUUID())
        try {
            tmp.writeText(root.toString())
            if (!tmp.renameTo(f)) { f.writeText(root.toString()); tmp.delete() }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalStateException("保存订阅失败：${e.message}", e)
        }
    }

    private fun updateStore(context: Context, transform: (Store) -> Store):
        Store = synchronized(lock) {
        val next = transform(loadStore(context))
        saveStore(context, next)
        next
    }

    /** 添加订阅（同 URL 已存在则更新名称并返回已有）；名称空用域名。 */
    fun addSubscription(context: Context, name: String, url: String):
        Subscription {
        val valid = validateUrl(url)
        val id = subscriptionId(valid)
        val displayName = name.trim().take(40).ifBlank {
            runCatching { URI(valid).host }.getOrNull() ?: "书源订阅"
        }
        var result: Subscription? = null
        updateStore(context) { store ->
            val existing = store.subscriptions.firstOrNull { it.id == id }
            if (existing != null) {
                result = existing.copy(name = displayName)
                store.copy(subscriptions = store.subscriptions.map {
                    if (it.id == id) result!! else it
                })
            } else {
                if (store.subscriptions.size >= MAX_SUBSCRIPTIONS) {
                    throw IllegalArgumentException(
                        "订阅过多（上限 $MAX_SUBSCRIPTIONS）")
                }
                result = Subscription(id, displayName, valid)
                store.copy(subscriptions = store.subscriptions + result!!)
            }
        }
        return result!!
    }

    /** 删除订阅与其缓存；已安装源保留，台账解除订阅归属。 */
    fun removeSubscription(context: Context, id: String) {
        updateStore(context) { store ->
            store.copy(
                subscriptions = store.subscriptions.filterNot { it.id == id },
                installed = store.installed.map {
                    if (it.subscriptionId == id) {
                        it.copy(subscriptionId = "")
                    } else it
                })
        }
        runCatching { cacheFile(context, id).delete() }
    }

    fun setAutoCheck(context: Context, enabled: Boolean) {
        updateStore(context) { it.copy(autoCheck = enabled) }
    }

    fun shouldAutoCheck(context: Context, now: Long): Boolean {
        val store = loadStore(context)
        return store.autoCheck && store.subscriptions.isNotEmpty() &&
            now - store.lastAutoCheckAt >= AUTO_CHECK_INTERVAL_MS
    }

    fun markAutoChecked(context: Context, now: Long) {
        updateStore(context) { it.copy(lastAutoCheckAt = now) }
    }

    fun hasPrevious(context: Context): Boolean =
        loadStore(context).prevAt > 0 &&
            File(context.filesDir, PREV_RULES_FILE).exists()

    private fun cacheFile(context: Context, id: String): File =
        File(context.filesDir, "legado_sub_cache_$id.json")

    private fun readCache(context: Context, id: String): String? =
        runCatching {
            val f = cacheFile(context, id)
            if (!f.exists() || f.length() > MAX_BYTES) null
            else f.readText()
        }.getOrNull()

    private fun writeCache(context: Context, id: String, text: String) {
        runCatching {
            val f = cacheFile(context, id)
            val tmp = File(f.parentFile,
                f.name + ".tmp-" + java.util.UUID.randomUUID())
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
        }
    }

    // ---- 拉取（只 https / 限大小 / 重定向限制 / 不带凭据） ----

    private val fetchClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            // 手动跟重定向：逐跳校验 https，禁降级 http
            .followRedirects(false)
            .followSslRedirects(false)
            // 订阅仓不带任何 Cookie（不泄漏站点登录态给仓库域名）
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }

    private data class FetchResult(
        val status: Int, val location: String?, val text: String?,
    )

    /**
     * 拉订阅整仓文本。只 https（重定向逐跳同校验、禁降级）、
     * 重定向 ≤[MAX_REDIRECTS]、体积 ≤[MAX_BYTES]（Content-Length
     * 预检 + 流式封顶）、超时 connect 8s/read 20s/call 30s、
     * 不带 Cookie/Authorization。失败抛带文案异常。
     */
    suspend fun fetchText(url: String): String {
        var current = validateUrl(url)
        repeat(MAX_REDIRECTS + 1) { hop ->
            val request = Request.Builder().url(current)
                .header("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36")
                .header("Accept", "application/json,text/plain,*/*")
                .build()
            val result = executeCapped(request)
            when {
                result.status in 300..399 -> {
                    val location = result.location
                        ?: throw IllegalArgumentException(
                            "订阅地址重定向缺少 Location（HTTP ${result.status}）")
                    if (hop >= MAX_REDIRECTS) {
                        throw IllegalArgumentException(
                            "订阅地址重定向过多（上限 $MAX_REDIRECTS）")
                    }
                    val next = runCatching {
                        URI(current).resolve(location).toString()
                    }.getOrNull() ?: throw IllegalArgumentException(
                        "订阅地址重定向目标无效")
                    // validateUrl 保证 https：https→http 降级在此被拒
                    current = validateUrl(next)
                }
                result.status in 200..299 ->
                    return result.text
                        ?: throw IllegalArgumentException("订阅内容为空")
                else -> throw IllegalArgumentException(
                    "订阅拉取失败 HTTP ${result.status}")
            }
        }
        throw IllegalArgumentException("订阅地址重定向过多（上限 $MAX_REDIRECTS）")
    }

    /** 可取消执行 + 10MB 封顶读（Http.execute 上限 8MB 不够仓库用）。 */
    private suspend fun executeCapped(request: Request): FetchResult =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val call = fetchClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(
                        IllegalArgumentException(
                            "订阅拉取失败：${e.message ?: "网络错误"}", e))
                }

                override fun onResponse(
                    call: okhttp3.Call, response: okhttp3.Response,
                ) {
                    val result = runCatching {
                        response.use { resp ->
                            if (resp.code in 300..399) {
                                FetchResult(resp.code,
                                    resp.header("Location"), null)
                            } else {
                                val body = resp.body
                                    ?: return@use FetchResult(resp.code,
                                        null, "")
                                checkSize(body.contentLength())
                                val charset = body.contentType()?.charset()
                                    ?: Charsets.UTF_8
                                val out = java.io.ByteArrayOutputStream()
                                val buf = ByteArray(16 * 1024)
                                body.byteStream().use { input ->
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        if (out.size() + n > MAX_BYTES) {
                                            checkSize(
                                                (out.size() + n).toLong())
                                        }
                                        out.write(buf, 0, n)
                                    }
                                }
                                FetchResult(resp.code, null,
                                    String(out.toByteArray(), charset))
                            }
                        }
                    }
                    if (!cont.isActive) return
                    result.onSuccess { cont.resume(it) }
                        .onFailure { cont.resumeWithException(it) }
                }
            })
        }

    // ---- 检查更新（拉取→转换→差异预览；不落盘任何源） ----

    /**
     * 检查一个订阅：拉取（或读上次缓存）→ Default 线程转换 →
     * 差异合并。只更新订阅的缓存/上次哈希/检查时间，不安装、
     * 不更新任何源（自动检查与手动检查同一纪律）。
     */
    suspend fun check(
        context: Context,
        subscription: Subscription,
        useCacheOnly: Boolean = false,
    ): Preview {
        val text = withContext(Dispatchers.IO) {
            if (useCacheOnly) {
                readCache(context, subscription.id)
                    ?: throw IllegalArgumentException("该订阅暂无缓存，先检查更新拉取")
            } else {
                fetchText(subscription.url)
            }
        }
        checkSize(text.toByteArray(Charsets.UTF_8).size.toLong())
        val hash = RulePack.sha256Hex(text)
        // 大仓库转换纯 CPU：Default 线程，不卡 UI
        val results = withContext(Dispatchers.Default) {
            LegadoImport.convertRepository(text)
        }
        return withContext(Dispatchers.IO) {
            val store = loadStore(context)
            val localHashes = LocalRules.load(context)
                .associate { it.manifest.id to draftHash(it.draft) }
            val diff = diff(results, store.installed, localHashes,
                subscription.id)
            val updated = subscription.copy(
                lastHash = hash,
                lastCheckedAt = System.currentTimeMillis(),
                lastSourceCount = results.size)
            if (!useCacheOnly) {
                writeCache(context, subscription.id, text)
                updateStore(context) { s ->
                    s.copy(subscriptions = s.subscriptions.map {
                        if (it.id == subscription.id) updated else it
                    })
                }
            }
            Preview(updated, diff.items, diff.duplicates,
                fromCache = useCacheOnly,
                hashChanged = hash != subscription.lastHash)
        }
    }

    // ---- 落盘（勾选才装；试解析才替换；整批快照可回滚） ----

    /**
     * 应用勾选条目：只对勾选源试解析（列表非空、并发 4、单源
     * 15s 封顶），试解析失败不落盘（更新失败保留旧版）；整批
     * 落盘前留 previous 快照（local_rules 整表 + 台账）；逐源按
     * adultGroup 落分组修正后才写规则源（fail-closed）。
     */
    suspend fun apply(
        context: Context,
        subscription: Subscription,
        items: List<DiffItem>,
        selected: Set<String>,
        onProgress: ((String) -> Unit)? = null,
    ): ApplyReport {
        val targets = applyable(items, selected)
        val modifiedSkipped = items.count { it.kind == Kind.MODIFIED }
        val removedKept = items.count { it.kind == Kind.REMOVED }
        if (targets.isEmpty()) {
            return ApplyReport(emptyList(), emptyList(),
                modifiedSkipped, removedKept)
        }
        val semaphore = Semaphore(4)
        val tried = coroutineScope {
            targets.map { item ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        onProgress?.invoke("试解析「${item.name}」")
                        val draft = item.result!!.draft!!
                        val ok = withTimeoutOrNull(15_000) {
                            runCatchingCancellable { draft.trial() }
                        }?.getOrNull()?.isNotEmpty() == true
                        item to ok
                    }
                }
            }.awaitAll()
        }
        val passed = tried.filter { it.second }.map { it.first }
        val failed = tried.filter { !it.second }.map { it.first }
        if (passed.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                // 分组修正先落（占位行可先于源存在）：写失败整批不装，
                // 成人源不会以未分组状态进普通模式
                passed.forEach { item ->
                    val draft = item.result!!.draft!!
                    UserDataStore.setGroupOverride(
                        context, draft.sourceId(), draft.adultGroup == true)
                }
                if (!LocalRules.snapshotTo(context, PREV_RULES_FILE)) {
                    throw IllegalStateException("留回滚快照失败，未落盘")
                }
                updateStore(context) { store ->
                    store.copy(prevInstalled = store.installed,
                        prevAt = System.currentTimeMillis())
                }
                LocalRules.saveAll(context,
                    passed.map { it.result!!.draft!! })
                updateStore(context) { store ->
                    val passedIdentities =
                        passed.map { it.identityKey }.toSet()
                    val passedIds = passed.map {
                        it.result!!.draft!!.sourceId()
                    }.toSet()
                    val kept = store.installed.filterNot {
                        it.identityKey in passedIdentities ||
                            it.sourceId in passedIds
                    }
                    val added = passed.map { item ->
                        val draft = item.result!!.draft!!
                        InstalledRecord(
                            identityKey = item.identityKey,
                            sourceId = draft.sourceId(),
                            subscriptionId = subscription.id,
                            contentHash = item.result.contentHash,
                            draftHash = draftHash(draft),
                            adult = item.adult,
                            name = item.name)
                    }
                    store.copy(installed = kept + added)
                }
            }
        }
        return ApplyReport(
            applied = passed.map {
                AppliedEntry(it.name, it.adult, it.kind)
            },
            trialFailed = failed.map {
                AppliedEntry(it.name, it.adult, it.kind)
            },
            modifiedSkipped = modifiedSkipped,
            removedKept = removedKept)
    }

    /**
     * 回滚上次订阅整批落盘：恢复 local_rules 整表快照 + 台账，
     * 并按恢复后草稿 adultGroup 重落分组修正。返回恢复的本地
     * 规则源数。无快照抛异常。
     */
    suspend fun rollback(context: Context): Int = withContext(Dispatchers.IO) {
        val store = loadStore(context)
        if (store.prevAt <= 0) {
            throw IllegalArgumentException("暂无可回滚的订阅更新")
        }
        if (!LocalRules.restoreFrom(context, PREV_RULES_FILE)) {
            throw IllegalStateException("回滚快照损坏，未恢复")
        }
        val restored = LocalRules.load(context)
        restored.forEach { entry ->
            entry.draft.adultGroup?.let { adult ->
                runCatching {
                    UserDataStore.setGroupOverride(
                        context, entry.manifest.id, adult)
                }
            }
        }
        updateStore(context) { s ->
            s.copy(installed = s.prevInstalled ?: s.installed,
                prevInstalled = null, prevAt = 0)
        }
        restored.size
    }
}
