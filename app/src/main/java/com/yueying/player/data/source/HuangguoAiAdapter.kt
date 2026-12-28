package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

/**
 * 黄果AI（huangguoai）：公开 JSON API，无需登录/加密握手。
 * 与现有 huangguo（EdgeCrypto dx150-edge-v1 加密 API）同镜像池、不同协议：
 * 本源走明文接口，2026-12-27 实测各镜像均可直连。
 * - 列表：GET /api/videos/category/{ai-duanju|ai-manju}?sort=hot&page=&size=24
 *   （ai-huanlian / ai-mogai 已下线，HTTP 410「内容已下线」，不暴露）
 * - 搜索：GET /api/search?q=&page=&size=24（参数名必须是 q；向量模糊匹配）
 * - 详情：GET /api/videos/{id}，data.episodes[] 含 ep_num/title/status
 * - 取流：POST /api/videos/{id}/episodes/{n}/playback 空 JSON {}，
 *   读 data.streams.main/hevc（同 51 第二代）；第一代 GET play 的
 *   video_url 在本站恒为空，不走。cdn 鉴权头实测非必需，带上与黄桃一致。
 * - 封面 pic.bnghgs.cn 为 AES 加密图（无图片魔数），CoverImage 现有
 *   bnghgs 分支可解（实测解密后为 JPEG）。
 * 只接公开内容：取流被拒（401/403、status=0、无 main）抛 LOGIN_REQUIRED，
 * 不做登录/付费绕过。
 */
class HuangguoAiAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val json = Json { ignoreUnknownKeys = true }
    private val bases = manifest.baseUrls.map { it.trimEnd('/') }
        .filter { it.isNotBlank() }.distinct()
        .ifEmpty { listOf("https://huangguoai.io", "https://huangguoai.com") }
    @Volatile private var activeBase = bases.first()

    override suspend fun categories(): List<Category> = listOf(
        Category("ai-duanju", "AI短剧"),
        Category("ai-manju", "AI漫剧"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val cate = query.categoryId?.takeIf { it in CATEGORIES } ?: "ai-duanju"
        val page = query.page.coerceAtLeast(1)
        val (_, data) = getData(
            "/api/videos/category/$cate?sort=hot&page=$page&size=24", "/$cate/")
        return parsePage(data, page)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val page = query.page.coerceAtLeast(1)
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        val (_, data) = getData("/api/search?q=$kw&page=$page&size=24", "/")
        return parsePage(data, page)
    }

    private fun parsePage(data: JsonObject, page: Int): Page<Item> {
        val items = (data["items"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.let(::parseItem) }
            ?: emptyList()
        val pages = (data["pagination"] as? JsonObject)
            ?.get("pages")?.jsonPrimitive?.intOrNull
        return Page(items, hasMore = pages?.let { page < it } ?: (items.size >= 24))
    }

    private fun parseItem(o: JsonObject): Item? {
        val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val title = o.str("title")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val eps = o.int("episode_count") ?: o.int("total_episodes") ?: 0
        val subtitle = buildList {
            if (eps > 0) {
                add(if (o.bool("is_finished") == true) "全${eps}集" else "更新至${eps}集")
            }
            o.double("score")?.takeIf { it > 0 }?.let { add("${it}分") }
        }.joinToString(" · ").takeIf { it.isNotBlank() }
        return Item(ItemRef(manifest.id, id), title,
            o.str("cover")?.takeIf { it.startsWith("http") }, subtitle = subtitle)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val id = ref.rawId.trim('/')
        val (_, data) = getData("/api/videos/$id", "/video/$id/")
        val title = data.str("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: throw SourceException(SourceError.PARSE, "详情未返回标题")
        val epNums = (data["episodes"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.int("ep_num") }
            ?.filter { it > 0 }?.toSortedSet()
            ?: sortedSetOf()
        if (epNums.isEmpty()) {
            val total = data.int("episode_count") ?: data.int("total_episodes") ?: 0
            for (i in 1..total) epNums.add(i)
        }
        val episodes = epNums.mapIndexed { i, n ->
            Episode(EpisodeRef(manifest.id, id, "1", n.toString()), "第${n}集", i)
        }
        return Detail(
            Item(ref, title, data.str("cover")?.takeIf { it.startsWith("http") }),
            data.str("description")?.trim()?.takeIf { it.isNotBlank() },
            listOf(PlayLine("1", "默认线路", episodes)),
        )
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val path = "/api/videos/${episode.itemId}/episodes/${episode.episodeId}/playback"
        var last: Exception? = null
        for (base in orderedBases()) {
            try {
                val streams = postPlayback(base, path, episode.itemId)
                activeBase = base
                return streams
            } catch (e: SourceException) {
                if (e.kind == SourceError.LOGIN_REQUIRED) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果AI全部镜像不可用")
    }

    private suspend fun postPlayback(
        base: String, path: String, itemId: String,
    ): List<Stream> = withContext(Dispatchers.IO) {
        val referer = "$base/video/$itemId/"
        val request = Request.Builder().url(base + path)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .header("Origin", base)
            .header("Referer", referer)
            .build()
        val body = try {
            val resp = context.execute(request)
            if (resp.status == 401 || resp.status == 403) {
                throw SourceException(SourceError.LOGIN_REQUIRED, "该集需登录/付费")
            }
            if (!resp.isSuccessful) {
                throw SourceException(httpStatusError(resp.status), "HTTP ${resp.status} $base$path",
                    httpStatus = resp.status)
            }
            resp.body
        } catch (e: IOException) {
            throw SourceException(SourceError.NETWORK, "网络错误 $base$path: ${e.message}", e)
        }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.PARSE, "取流响应非 JSON")
        val data = root["data"] as? JsonObject
        val streams = data?.get("streams") as? JsonObject
        val main = streams?.str("main")?.takeIf { it.isNotBlank() }
            ?: throw SourceException(SourceError.LOGIN_REQUIRED,
                root.str("msg")?.takeIf { it.isNotBlank() } ?: "该集未下发播放地址")
        val headers = mutableMapOf("Referer" to referer)
        val cdn = data?.get("cdn") as? JsonObject
        val authKey = cdn?.str("authKey")
        val authValue = cdn?.str("authValue")
        if (!authKey.isNullOrBlank() && !authValue.isNullOrBlank()) {
            headers[authKey] = authValue
            cdn.str("app")?.takeIf { it.isNotBlank() }
                ?.let { headers["x-cdn-app"] = it }
        }
        val result = mutableListOf(Stream(main, headers))
        streams?.str("hevc")?.takeIf { it.isNotBlank() && it != main }
            ?.let { result.add(Stream(it, headers, quality = "HEVC")) }
        result
    }

    /** GET JSON 并校验 status；网络/HTTP/解析失败换下一镜像，业务拒绝直接抛。 */
    private suspend fun getData(path: String, refererPath: String): Pair<String, JsonObject> {
        var last: Exception? = null
        for (base in orderedBases()) {
            try {
                val body = context.getOnce(base + path,
                    mapOf("Referer" to base + refererPath)).body
                val root = runCatching { json.parseToJsonElement(body).jsonObject }
                    .getOrNull()
                    ?: throw SourceException(SourceError.PARSE, "响应非 JSON $base$path")
                val status = root["status"]?.jsonPrimitive?.intOrNull
                val data = root["data"] as? JsonObject
                if (status == 1 && data != null) {
                    activeBase = base
                    return base to data
                }
                val msg = root.str("msg")?.takeIf { it.isNotBlank() } ?: "接口返回异常"
                throw SourceException(
                    if (msg.contains("不存在")) SourceError.NOT_FOUND else SourceError.EMPTY,
                    msg)
            } catch (e: SourceException) {
                if (e.kind == SourceError.NOT_FOUND || e.kind == SourceError.EMPTY) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果AI全部镜像不可用")
    }

    private fun orderedBases(): List<String> =
        (listOf(activeBase) + bases).distinct()

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(k: String) = this[k]?.jsonPrimitive?.intOrNull
    private fun JsonObject.double(k: String) = this[k]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.bool(k: String) = this[k]?.jsonPrimitive?.booleanOrNull

    private companion object {
        val CATEGORIES = setOf("ai-duanju", "ai-manju")
        const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    }
}
