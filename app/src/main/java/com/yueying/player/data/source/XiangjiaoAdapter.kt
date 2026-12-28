package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 香蕉短剧（xj8.ai 入口）：AI 成人短剧站（Next.js SSR + 同源 JSON API）。
 * xj8.ai 本身只是「回家页」：301 到随机中转域（80ja/i2ui/jn34 等），页面给出
 * 线路一 lsj43.xyz / 线路二 liaz.xyz / 线路三 xjai7.com（三镜像同站，2026-12-27
 * curl 实测均 200、内容一致），canonical 为 xiangjiao01.com（同为回家页）。
 * 故 baseUrls 只放内容镜像，不放 xj8.ai（其 API 路径只会返回回家页 HTML）。
 *
 * API（未登录可读，实测 200）：
 *  - GET /api/categories → 29 个题材（id=uuid、slug、name、drama_count）
 *  - GET /api/theater?limit=&cursor=&category_id=|charge=coin/membership|sort=latest
 *    → data{items,next_cursor,total}（total≈13436；charge=free 实测被忽略，不用；
 *    sort=latest 即「本周上新」，新剧初期 charge_type=free）
 *  - GET /api/rankings/{hot|trending|new|reputation|fresh|paid}?limit=&cursor=
 *    → data{items[{rank,drama}],next_cursor,total}
 *  - GET /api/search?q=&limit= → data{items,total}（无分页参数，只取第一页）
 *  - GET /api/dramas/<uuid>、GET /api/dramas/<uuid>/episodes
 *    → episodes[].commerce{charge_type,price_coins,can_play,reason,preview_seconds}
 * 播放需游客会话（网页同款公开流程，非绕过）：
 *  - POST /api/guest-sessions {device_id:uuid}（Idempotency-Key）→ access_token
 *  - POST /api/playback/sessions {episode_id} + Bearer → data.media.manifest_url
 *    （mediacms.pyvtsq.cn 签名 720p m3u8，AES-128 key 为 data: URI 内嵌，
 *    分片同域签名；实测清单与分片均可打开）
 *
 * 付费模型（实测）：charge_type=free 全集可播；coin/membership 仅第 1 集
 * can_play=true（price_coins=0），其余集 can_play=false
 * （reason=purchase_required / membership_required），playback 返回
 * 403 PAYMENT_REQUIRED。只接 can_play 的免费集：锁定集在详情标注 🔒，
 * resolve 抛 LOGIN_REQUIRED；不调用 /api/v1/playback/trial/sessions
 * 30 秒试看（预览不当正片），不做任何解锁。
 * 封面 mediacms.pyvtsq.cn / lsj.pyvtsq.cn 明文 jpg/png（魔数实测 ff d8），
 * 无需 CoverImage 解密分支，SelfTest 通用魔数判定即可。
 * 无图文正文（社区帖子不接入），不声明 ARTICLE。
 */
class XiangjiaoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30000L // 游客授权+播放会话两段（P2-31）
    private val json = Json { ignoreUnknownKeys = true }
    private val deviceId = UUID.randomUUID().toString()
    @Volatile private var token = ""
    @Volatile private var activeBase: String? = null
    private val tokenMutex = Mutex() // 游客登录单飞（P1-14）
    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）
    /** cursor 分页缓存：分类键 -> (页码 -> 该页 cursor)，UI 只给 page 不给 cursor。 */
    private val cursors = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()

    private fun bases(): List<String> {
        val pool = manifest.basePool(
            "https://lsj43.xyz", "https://liaz.xyz", "https://xjai7.com")
        val active = activeBase
        return if (active != null && active in pool) {
            listOf(active) + pool.filter { it != active }
        } else pool
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray
    private fun JsonObject.int(k: String) = str(k)?.toDoubleOrNull()?.toInt()
    private fun JsonObject.bool(k: String): Boolean? {
        val p = this[k]?.jsonPrimitive ?: return null
        return p.booleanOrNull ?: when (p.contentOrNull?.lowercase()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> null
        }
    }

    private data class Raw(val status: Int, val body: String)

    /** 单次尝试（镜像循环换线，禁止镜像×重试叠加，P0-9）。 */
    private suspend fun execute(req: Request, label: String): Raw =
        withContext(Dispatchers.IO) {
            try {
                val resp = context.execute(req)
                Raw(resp.status, resp.body)
            } catch (e: SocketTimeoutException) {
                throw SourceException(SourceError.TIMEOUT, "请求超时 ${label}", e)
            } catch (e: IOException) {
                throw SourceException(SourceError.NETWORK, "网络错误 ${label}: ${e.message}", e)
            }
        }

    private fun parseOrNull(body: String): JsonElement? =
        runCatching { json.parseToJsonElement(body) }.getOrNull()

    /** 错误体 {error:{code,message}} 的 code（无则 null）。 */
    private fun errorCode(body: String): String? =
        (parseOrNull(body) as? JsonObject)?.obj("error")?.str("code")

    /**
     * GET JSON（公开接口，未登录可读）：逐镜像单次尝试，成功记住可用镜像；
     * 404 是内容结论（换镜像也一样）直接抛，其余失败换线。
     */
    private suspend fun getJson(path: String): JsonObject {
        var last: SourceException? = null
        for (base in bases()) {
            try {
                val req = Request.Builder().url(base + path)
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .header("Referer", "$base/")
                    .build()
                val raw = execute(req, "香蕉短剧 $path")
                if (raw.status == 404) {
                    throw SourceException(SourceError.NOT_FOUND,
                        "香蕉短剧内容不存在 $path", httpStatus = 404)
                }
                if (raw.status !in 200..299) {
                    throw SourceException(httpStatusError(raw.status),
                        "香蕉短剧请求失败：${raw.status} $base$path",
                        httpStatus = raw.status)
                }
                val root = parseOrNull(raw.body) as? JsonObject
                    ?: throw SourceException(SourceError.PARSE,
                        "香蕉短剧返回非 JSON $base$path")
                activeBase = base
                return root
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "香蕉短剧无可用线路")
    }

    // ---------------- 分类 / 列表 / 搜索 ----------------

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = BASE_CATEGORIES.toMutableList()
        runCatchingCancellable {
            (getJson("/api/categories")["data"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.forEach { o ->
                    val id = o.str("id")?.takeIf { it.matches(UUID_RE) }
                        ?: return@forEach
                    val name = o.str("name")?.takeIf { it.isNotBlank() }
                        ?: return@forEach
                    result += Category("cat:$id", name)
                }
        }
        return result.also {
            categoryCache.put(it, complete = it.size > BASE_CATEGORIES.size)
        }
    }

    private fun parseDrama(o: JsonObject): Item? {
        val id = o.str("id")?.takeIf { it.matches(UUID_RE) } ?: return null
        val title = o.str("title")?.takeIf { it.isNotBlank() } ?: return null
        val cover = o.str("cover_url")?.takeIf { it.startsWith("http") }
        val charge = when (o.obj("commerce")?.str("charge_type")) {
            "coin" -> "金币"
            "membership" -> "VIP"
            "free" -> "免费"
            else -> null
        }
        val eps = o.int("episode_count")?.takeIf { it > 0 }
        val subtitle = listOfNotNull(charge, eps?.let { "更新至${it}集" })
            .joinToString(" · ").takeIf { it.isNotBlank() }
        return Item(ItemRef(manifest.id, id), title, cover, subtitle = subtitle)
    }

    /** 某分类某页的请求路径（cursor 为空串表示第一页）。 */
    private fun listPath(cat: String, cursor: String): String {
        val cur = if (cursor.isBlank()) "" else
            "&cursor=" + URLEncoder.encode(cursor, "UTF-8")
        return when {
            cat.startsWith("rank:") -> {
                val type = cat.removePrefix("rank:")
                if (type !in RANK_TYPES) {
                    throw SourceException(SourceError.CONFIG, "香蕉短剧榜单无效")
                }
                "/api/rankings/$type?limit=$PAGE_SIZE$cur"
            }
            cat == "latest" -> "/api/theater?limit=$PAGE_SIZE&sort=latest$cur"
            cat == "charge:coin" || cat == "charge:membership" ->
                "/api/theater?limit=$PAGE_SIZE&charge=" +
                    cat.removePrefix("charge:") + cur
            cat.startsWith("cat:") -> {
                val id = cat.removePrefix("cat:")
                if (!id.matches(UUID_RE)) {
                    throw SourceException(SourceError.CONFIG, "香蕉短剧分类无效")
                }
                "/api/theater?limit=$PAGE_SIZE&category_id=$id$cur"
            }
            else -> "/api/theater?limit=$PAGE_SIZE$cur"
        }
    }

    private suspend fun fetchListPage(cat: String, cursor: String):
        Pair<List<Item>, String?> {
        val data = getJson(listPath(cat, cursor)).obj("data")
            ?: throw SourceException(SourceError.PARSE, "香蕉短剧列表未返回 data")
        val items = data.arr("items")?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            // 榜单条目包一层 drama，剧场条目即 drama 本身
            parseDrama(o.obj("drama") ?: o)
        } ?: emptyList()
        return items to data.str("next_cursor")?.takeIf { it.isNotBlank() }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "all"
        val page = query.page.coerceAtLeast(1)
        val cache = cursors.getOrPut(cat) { ConcurrentHashMap() }
        var cursor = query.cursor?.takeIf { it.isNotBlank() }
            ?: if (page == 1) "" else cache[page]
        if (cursor == null) {
            // 未顺序翻页到过（如恢复位置直达深页）：从第一页逐页补 cursor，
            // 上限 20 页防失控请求；仍拿不到则按无更多处理
            var cur: String? = ""
            var p = 1
            while (p < page && p <= 20 && cur != null) {
                val (_, next) = fetchListPage(cat, cur)
                cur = next
                p++
                if (cur != null) cache[p] = cur
            }
            cursor = if (p == page) cur else null
            if (cursor == null) return Page(emptyList(), hasMore = false)
        }
        val (items, next) = fetchListPage(cat, cursor)
        if (next != null) cache[page + 1] = next
        return Page(items, hasMore = next != null, nextCursor = next)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        // /api/search 无分页参数（网页端亦只取一页），第 2 页起返回空
        if (query.page > 1) return Page(emptyList(), hasMore = false)
        val kw = URLEncoder.encode(query.keyword.trim(), "UTF-8")
        val data = getJson("/api/search?q=$kw&limit=30").obj("data")
        val items = data?.arr("items")?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            if (o.str("type")?.let { it != "drama" } == true) {
                return@mapNotNull null
            }
            parseDrama(o)
        } ?: emptyList()
        return Page(items, hasMore = false)
    }

    // ---------------- 详情 / 播放 ----------------

    override suspend fun detail(ref: ItemRef): Detail {
        if (!ref.rawId.matches(UUID_RE)) {
            throw SourceException(SourceError.CONFIG, "香蕉短剧作品 ID 无效")
        }
        val drama = getJson("/api/dramas/${ref.rawId}").obj("data")
            ?: throw SourceException(SourceError.PARSE, "香蕉短剧未返回详情")
        val episodes = (getJson("/api/dramas/${ref.rawId}/episodes")["data"]
            as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.sortedBy { it.int("episode_number") ?: Int.MAX_VALUE }
            ?.mapIndexedNotNull { i, e ->
                val epId = e.str("id")?.takeIf { it.matches(UUID_RE) }
                    ?: return@mapIndexedNotNull null
                val num = e.int("episode_number")?.takeIf { it > 0 } ?: (i + 1)
                val canPlay = e.obj("commerce")?.bool("can_play")
                Episode(
                    EpisodeRef(manifest.id, ref.rawId, "1", epId),
                    "第${num}集" + if (canPlay == false) " 🔒" else "", i)
            } ?: emptyList()
        if (episodes.isEmpty()) {
            throw SourceException(SourceError.EMPTY, "香蕉短剧该作品暂无剧集")
        }
        val item = parseDrama(drama)
            ?: Item(ref, drama.str("title") ?: ref.rawId,
                drama.str("cover_url")?.takeIf { it.startsWith("http") })
        return Detail(item.copy(ref = ref), drama.str("description"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    /** 游客会话（网页同款）：逐镜像单次尝试，成功记住镜像。 */
    private suspend fun guestToken(): String {
        token.takeIf { it.isNotBlank() }?.let { return it }
        return tokenMutex.withLock {
            token.takeIf { it.isNotBlank() } ?: run {
                var last: SourceException? = null
                var got = ""
                for (base in bases()) {
                    try {
                        val body = """{"device_id":"$deviceId"}"""
                            .toRequestBody("application/json".toMediaType())
                        val req = Request.Builder()
                            .url("$base/api/guest-sessions").post(body)
                            .header("User-Agent", UA)
                            .header("Accept", "application/json")
                            .header("Referer", "$base/")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .build()
                        val raw = execute(req, "香蕉短剧游客会话")
                        if (raw.status !in 200..299) {
                            throw SourceException(httpStatusError(raw.status),
                                "香蕉短剧游客会话失败：${raw.status} $base",
                                httpStatus = raw.status)
                        }
                        got = (parseOrNull(raw.body) as? JsonObject)
                            ?.obj("data")?.str("access_token") ?: ""
                        if (got.isBlank()) {
                            throw SourceException(SourceError.PARSE,
                                "香蕉短剧游客会话未返回 token")
                        }
                        activeBase = base
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: SourceException) {
                        if (!e.mirrorRetryable) throw e
                        last = e
                    }
                }
                if (got.isBlank()) {
                    throw last
                        ?: SourceException(SourceError.NETWORK, "香蕉短剧游客会话失败")
                }
                got.also { token = it }
            }
        }
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        if (!episode.episodeId.matches(UUID_RE)) {
            throw SourceException(SourceError.CONFIG, "香蕉短剧剧集 ID 无效")
        }
        // 同一 resolve 跨镜像/重登重试共用幂等键，防重复建播放会话
        val idem = UUID.randomUUID().toString()
        var retriedAuth = false
        while (true) {
            val tok = guestToken()
            var last: SourceException? = null
            var authExpired = false
            for (base in bases()) {
                val body = """{"episode_id":"${episode.episodeId}"}"""
                    .toRequestBody("application/json".toMediaType())
                val req = Request.Builder()
                    .url("$base/api/playback/sessions").post(body)
                    .header("User-Agent", UA)
                    .header("Accept", "application/json")
                    .header("Referer", "$base/")
                    .header("Authorization", "Bearer $tok")
                    .header("Idempotency-Key", idem)
                    .build()
                val raw = try {
                    execute(req, "香蕉短剧播放会话")
                } catch (e: SourceException) {
                    last = e
                    continue
                }
                if (raw.status in 200..299) {
                    val data = (parseOrNull(raw.body) as? JsonObject)?.obj("data")
                    // 只认 full 正片；trial 试看不当正片播
                    if (data?.str("play_mode") == "trial") {
                        throw SourceException(SourceError.LOGIN_REQUIRED,
                            "该集需会员/金币解锁")
                    }
                    val url = data?.obj("media")?.str("manifest_url")
                        ?.takeIf { it.startsWith("http") }
                        ?: throw SourceException(SourceError.PARSE,
                            "香蕉短剧播放会话未返回播放地址")
                    activeBase = base
                    return listOf(Stream(url, mapOf(
                        "Referer" to "$base/", "User-Agent" to UA)))
                }
                when (errorCode(raw.body)) {
                    // 付费/会员锁定与游客日限额都是全站结论，换镜像无意义
                    "PAYMENT_REQUIRED" -> throw SourceException(
                        SourceError.LOGIN_REQUIRED, "该集需会员/金币解锁")
                    "GUEST_DAILY_LIMIT_REACHED" -> throw SourceException(
                        SourceError.LOGIN_REQUIRED, "游客今日观看次数已达上限")
                }
                if (raw.status == 401) {
                    authExpired = true
                    break
                }
                last = SourceException(httpStatusError(raw.status),
                    "香蕉短剧播放会话失败：${raw.status} $base",
                    httpStatus = raw.status)
            }
            // token 失效自愈（P2-38）：清 token 重登一次再试
            if (authExpired && !retriedAuth) {
                retriedAuth = true
                if (token == tok) token = ""
                continue
            }
            throw last
                ?: SourceException(SourceError.NETWORK, "香蕉短剧播放会话失败")
        }
    }

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
        const val PAGE_SIZE = 30
        val UUID_RE = Regex(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
                "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val RANK_TYPES = setOf(
            "hot", "trending", "new", "reputation", "fresh", "paid")
        val BASE_CATEGORIES = listOf(
            Category("all", "全部"),
            Category("latest", "本周上新"),
            Category("rank:hot", "热播榜"),
            Category("rank:new", "新剧榜"),
            Category("charge:membership", "会员剧"),
            Category("charge:coin", "金币剧"),
        )
    }
}
