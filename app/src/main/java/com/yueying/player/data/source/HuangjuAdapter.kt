package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.UUID

/**
 * 黄剧（huangju.net）：游客 Bearer + JSON API，移植自 WeftLite HuangjuAdapter。
 *  - 访客授权 POST /auth/guest {"deviceId":uuid} → token（Authorization: Bearer）
 *  - 目录 GET /dramas?page=N&sort=new；搜索 GET /dramas?q=<kw>&page=N
 *  - 详情 GET /dramas/<slug-id> → episodes[]（playable=false 为锁定集）
 *  - 播放 GET /play/<episodeId> → url（视频走 video.huangju.net，CloudFront 签名 Cookie，
 *    故把 /play 响应的 Set-Cookie 转发进 Stream headers）
 * 接口基址 api.huangju.net 无代理可能被 RST/超时，兜底 CloudFront
 * d29xyfpap7lij5.cloudfront.net；游客与业务请求都双基址尝试并记住可用基址。
 * 只接公开下发内容：锁定集在详情中标注，resolve 抛 LOGIN_REQUIRED，不做解锁。
 * 封面 coverUrl 原样透传（相对路径补站点域名）；2026-12-26 本机实测 API 超时、
 * CloudFront 游客 502，未能取到封面样本验魔数，若为加密图需在 CoverImage 加分支。
 */
class HuangjuAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30000L // 游客授权+请求两段（P2-31）
    private val json = Json { ignoreUnknownKeys = true }
    private val deviceId = UUID.randomUUID().toString()
    @Volatile private var token = ""
    @Volatile private var apiBase = API
    // P1-9：游客授权偶发慢（实测 6.7s）用 LONG_CONNECT profile（connect 10s），
    // callTimeout 仍 12s 封顶（P0-9）；不再自建 client。
    override val context: SourceContext = SourceContexts.forManifest(
        manifest, SourceContext.Profile.LONG_CONNECT)

    private data class Raw(val status: Int, val body: String, val setCookies: List<String>)
    private data class Resp(val json: JsonObject, val setCookies: List<String>)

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

    // ---------------- 请求 ----------------

    private fun basesOrdered(): List<String> =
        if (apiBase == API) listOf(API, CF) else listOf(CF, API)

    private suspend fun execute(req: Request, label: String): Raw =
        withContext(Dispatchers.IO) {
            try {
                val resp = context.execute(req)
                Raw(resp.status, resp.body, resp.headers.entries
                    .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                    .flatMap { it.value })
            } catch (e: SocketTimeoutException) {
                throw SourceException(SourceError.TIMEOUT, "请求超时 ${label}", e)
            } catch (e: IOException) {
                throw SourceException(SourceError.NETWORK, "网络错误 ${label}: ${e.message}", e)
            }
        }

    private fun baseHeaders(): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Referer" to "$SITE/",
        "Origin" to SITE,
    )

    private suspend fun guestOn(base: String): String {
        val body = """{"deviceId":"$deviceId"}"""
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("$base/auth/guest").post(body).apply {
            baseHeaders().forEach { (k, v) -> header(k, v) }
        }.build()
        val raw = execute(req, "黄剧游客授权")
        if (raw.status !in 200..299) {
            throw SourceException(httpStatusError(raw.status), "HTTP ${raw.status} 黄剧游客授权 $base", httpStatus = raw.status)
        }
        val root = parseOrNull(raw.body) as? JsonObject
            ?: throw SourceException(SourceError.PARSE, "黄剧游客授权返回非 JSON")
        val t = root.str("token") ?: root.str("accessToken")
            ?: root.obj("data")?.let { it.str("token") ?: it.str("accessToken") }
        if (t.isNullOrBlank()) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "黄剧未返回有效的访客授权")
        }
        return t
    }

    private suspend fun ensureToken() {
        if (token.isNotBlank()) return
        var last: SourceException? = null
        // 每基址单次尝试（P0-9）：主 API 失败即落 CloudFront 兜底，不在同基址重试
        for (base in listOf(API, CF)) {
            try {
                token = guestOn(base)
                apiBase = base
                return
            } catch (e: SourceException) {
                if (e.kind == SourceError.LOGIN_REQUIRED) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄剧游客授权失败")
    }

    private suspend fun request(base: String, path: String): Raw {
        val req = Request.Builder().url(base + path).apply {
            baseHeaders().forEach { (k, v) -> header(k, v) }
            if (token.isNotBlank()) header("Authorization", "Bearer $token")
        }.build()
        return execute(req, "黄剧 $path")
    }

    private fun parseOrNull(body: String): JsonElement? =
        runCatching { json.parseToJsonElement(body) }.getOrNull()

    private fun messageOf(o: JsonObject?): String? =
        o?.let { it.str("message") ?: it.str("msg") ?: it.str("error") }
            ?.takeIf { it.isNotBlank() }

    private fun isLockMessage(msg: String?): Boolean {
        if (msg.isNullOrBlank()) return false
        val m = msg.lowercase()
        return listOf("登录", "解锁", "会员", "金币", "付费", "购买", "vip", "login", "unlock")
            .any { m.contains(it) }
    }

    private fun hasPayload(o: JsonObject): Boolean =
        listOf("items", "id", "url", "episodes", "title", "m3u8Url", "playUrl", "videoUrl")
            .any { o.containsKey(it) }

    /** 兼容 {data:{...}} / {data:[...]} / 裸对象三种包法。 */
    private fun unwrap(el: JsonElement): JsonObject = when (el) {
        is JsonArray -> JsonObject(mapOf("items" to el))
        is JsonObject -> {
            val data = el["data"]
            when {
                data is JsonArray -> JsonObject(mapOf("items" to data))
                data is JsonObject && hasPayload(data) -> data
                hasPayload(el) -> el
                data is JsonObject -> data
                else -> el
            }
        }
        else -> JsonObject(emptyMap())
    }

    private suspend fun call(path: String): Resp {
        ensureToken()
        var last: SourceException? = null
        for (base in basesOrdered()) {
            try {
                var effectiveBase = base
                var raw = request(base, path)
                var parsed = parseOrNull(raw.body)
                if (raw.status == 401 || raw.status == 403) {
                    // token 失效或该内容锁定：重取游客 token 再试一次，仍 401/403 视为锁定
                    token = ""
                    ensureToken()
                    effectiveBase = apiBase
                    raw = request(apiBase, path)
                    parsed = parseOrNull(raw.body)
                    if (raw.status == 401 || raw.status == 403) {
                        throw SourceException(
                            SourceError.LOGIN_REQUIRED,
                            messageOf(parsed as? JsonObject) ?: "该内容需要登录/解锁")
                    }
                }
                if (raw.status == 404) {
                    throw SourceException(SourceError.NOT_FOUND, "黄剧内容不存在 $path")
                }
                if (raw.status !in 200..299) {
                    last = SourceException(
                        httpStatusError(raw.status), "HTTP ${raw.status} 黄剧 $path ($effectiveBase)", httpStatus = raw.status)
                    continue
                }
                if (parsed == null) {
                    last = SourceException(SourceError.PARSE, "黄剧返回非 JSON $path")
                    continue
                }
                val el = parsed
                val target = unwrap(el)
                if (!hasPayload(target)) {
                    val msg = messageOf(el as? JsonObject) ?: messageOf(target)
                    if (isLockMessage(msg)) {
                        throw SourceException(SourceError.LOGIN_REQUIRED, msg!!)
                    }
                    last = SourceException(
                        SourceError.PARSE, msg ?: "黄剧接口未返回数据 $path")
                    continue
                }
                apiBase = effectiveBase
                return Resp(target, raw.setCookies)
            } catch (e: SourceException) {
                if (e.kind == SourceError.LOGIN_REQUIRED ||
                    e.kind == SourceError.NOT_FOUND) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄剧请求失败 $path")
    }

    // ---------------- 解析 ----------------

    private fun absCover(raw: String?): String? {
        val u = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> SITE + u
            else -> "$SITE/$u"
        }
    }

    private fun parseItem(o: JsonObject): Item? {
        val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val title = o.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val slug = o.str("slug")?.trim()?.takeIf { it.isNotEmpty() }
        val rawId = when {
            slug == null -> id
            slug == id || slug.endsWith("-$id") -> slug
            else -> "$slug-$id"
        }
        val total = o.int("totalEpisodes") ?: o.int("episodeCount") ?: 0
        return Item(
            ItemRef(manifest.id, rawId), title,
            absCover(o.str("coverUrl") ?: o.str("cover")),
            subtitle = if (total > 0) "共${total}集" else null)
    }

    private fun parsePage(resp: Resp, page: Int): Page<Item> {
        val o = resp.json
        val arr = o.arr("items") ?: o.arr("list") ?: o.arr("dramas") ?: o.arr("records")
        val items = arr?.mapNotNull { (it as? JsonObject)?.let(::parseItem) } ?: emptyList()
        val total = o.int("total") ?: 0
        val pageSize = (o.int("pageSize") ?: 20).takeIf { it > 0 } ?: 20
        val totalPages = o.int("totalPages") ?: 0
        val hasMore = o.bool("hasMore") ?: when {
            totalPages > 0 -> page < totalPages
            total > 0 -> page * pageSize < total
            else -> items.size >= pageSize
        }
        return Page(items, hasMore = hasMore && items.isNotEmpty())
    }

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ---------------- SourceAdapter ----------------

    // 2026-12-27 实测：GET /categories 返回 442 个分类（含 dramaCount），
    // /dramas?category=<slug> 过滤、sort=hot 热门序。分类太多，只取剧数 >=10 的
    // 前 30 个（按剧数降序），前面加全部/热门。
    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val head = listOf(Category("all", "全部"), Category("sort:hot", "热门"))
        val cats = runCatchingCancellable { call("/categories").json.arr("items") }.getOrNull()
            ?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val slug = o.str("slug")?.takeIf { it.matches(Regex("[a-z0-9-]{1,40}")) }
                    ?: return@mapNotNull null
                val name = o.str("name")?.trim()?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                Triple(slug, name, o.int("dramaCount") ?: 0)
            }
            ?.filter { it.third >= 10 }
            ?.sortedByDescending { it.third }
            ?.take(30)
            ?.map { Category(it.first, it.second) }
            .orEmpty()
        return (head + cats).also { categoryCache.put(it, complete = cats.isNotEmpty()) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "all"
        val path = when {
            cat == "sort:hot" -> "/dramas?page=${query.page}&sort=hot"
            cat != "all" && cat.matches(Regex("[a-z0-9-]{1,40}")) ->
                "/dramas?page=${query.page}&sort=new&category=$cat"
            else -> "/dramas?page=${query.page}&sort=new"
        }
        return parsePage(call(path), query.page)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return Page(emptyList(), hasMore = false)
        return parsePage(call("/dramas?page=${query.page}&q=${enc(kw)}"), query.page)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val sid = ref.rawId.trim()
        if (sid.isEmpty()) throw SourceException(SourceError.PARSE, "黄剧剧集地址无效")
        val target = call("/dramas/${enc(sid)}").json
        val drama = target.obj("drama") ?: target
        val epArr = target.arr("episodes") ?: drama.arr("episodes")
        val episodes = (epArr?.mapIndexedNotNull { i, el ->
            val e = el as? JsonObject ?: return@mapIndexedNotNull null
            val eid = (e.str("id") ?: e.str("episodeId"))
                ?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val no = (e.int("epNo") ?: e.int("episodeNo") ?: e.int("no")
                ?: e.int("index") ?: e.int("number") ?: (i + 1)).takeIf { it > 0 } ?: (i + 1)
            val locked = e.bool("playable") == false || e.bool("locked") == true ||
                e.bool("isLocked") == true || e.bool("isFree") == false ||
                e.bool("free") == false || e.bool("needLogin") == true ||
                e.bool("needUnlock") == true
            val name = (e.str("title") ?: e.str("name"))?.trim()?.takeIf { it.isNotEmpty() }
                ?: "第${no}集"
            Triple(no, i, Episode(
                EpisodeRef(manifest.id, ref.rawId, "1",
                    if (locked) "locked:$eid" else eid),
                if (locked) "$name（需解锁）" else name, i))
        } ?: emptyList())
            .sortedWith(compareBy({ it.first }, { it.second }))
            .mapIndexed { idx, t -> t.third.copy(index = idx) }
        return Detail(
            Item(ref, drama.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: sid,
                absCover(drama.str("coverUrl") ?: drama.str("cover"))),
            (drama.str("description") ?: drama.str("desc"))?.trim()
                ?.takeIf { it.isNotEmpty() },
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val eid = episode.episodeId
        if (eid.startsWith("locked:")) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "该集需要解锁或会员权限")
        }
        val resp = call("/play/${enc(eid)}")
        val o = resp.json
        val rawUrl = listOf("url", "m3u8Url", "playUrl", "videoUrl", "m3u8")
            .firstNotNullOfOrNull { o.str(it)?.takeIf { u -> u.isNotBlank() } }
            ?: throw SourceException(
                SourceError.LOGIN_REQUIRED,
                messageOf(o) ?: "该集未下发播放地址（可能需登录/解锁）")
        val url = when {
            rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
            rawUrl.startsWith("//") -> "https:$rawUrl"
            rawUrl.startsWith("/") -> SITE + rawUrl
            else -> "https://$rawUrl"
        }
        val headers = mutableMapOf("Referer" to "$SITE/", "User-Agent" to UA)
        // CloudFront 签名 Cookie：/play 的 Set-Cookie 或 JSON cookie 字段转发给播放器
        val cookies = resp.setCookies.map { it.substringBefore(';').trim() }
            .filter { it.contains('=') }.toMutableList()
        listOf("cookie", "cookies", "setCookie").forEach { k ->
            o.str(k)?.takeIf { it.isNotBlank() }?.let { cookies += it.trim() }
        }
        if (cookies.isNotEmpty()) headers["Cookie"] = cookies.distinct().joinToString("; ")
        o.obj("headers")?.forEach { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { headers[k] = it }
        }
        return listOf(Stream(url, headers))
    }

    private companion object {
        const val SITE = "https://huangju.net"
        const val API = "https://api.huangju.net"
        const val CF = "https://d29xyfpap7lij5.cloudfront.net"
        const val UA = "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}
