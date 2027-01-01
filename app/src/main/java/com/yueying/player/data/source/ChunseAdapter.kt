package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.net.URLEncoder

/**
 * 春色短剧：游客 Bearer + JSON API。
 * 分类实测（2026-12-27 curl）：/dramas sortBy 支持 HOT/PUBLISHED_AT/VIEW_COUNT/
 * LIKE_COUNT/FAVORITE_COUNT（其余 SORT_INVALID），tagId=<uuid> 按标签过滤（total 随之变化）；
 * /tags 返回全部标签（77 个）。/categories 树仅 2 个一级且内容稀疏（奇幻 total=4），不用。
 * categories() = 排序榜单 + 标签（动态抓取、失败回基础榜单）；只接公开内容。
 */
class ChunseAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val api = manifest.firstBase("https://mobile.yznmje.com/app-api/v1") // manifest 优先（P3-6）
    @Volatile private var token = ""
    private val tokenMutex = Mutex() // 登录单飞，防并发互相覆盖 token（P1-14）
    // 分片 CDN 与 API 常分开换域：允许规则包 profiles.seg_base 覆盖（批次I），
    // 站点换分片域名时不用发版
    private val tsBase = manifest.options["seg_base"]
        ?.trimEnd('/')?.takeIf { it.startsWith("https://") }
        ?: "https://segs.vuvtrnw.com"
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun ensureToken(): String {
        token.takeIf { it.isNotBlank() }?.let { return it }
        return tokenMutex.withLock {
            token.takeIf { it.isNotBlank() } ?: run {
                val body = context.postJson("$api/auth/guest", "{}").body
                (json.parseToJsonElement(body).jsonObject["data"]?.jsonObject
                    ?.get("accessToken")?.jsonPrimitive?.contentOrNull ?: "")
                    .also { token = it }
            }
        }
    }

    private suspend fun get(path: String): JsonObject {
        val tok = ensureToken()
        try {
            val body = context.get(api + path, mapOf("Authorization" to "Bearer $tok")).body
            return json.parseToJsonElement(body).jsonObject
        } catch (e: SourceException) {
            // token 失效自愈（P2-38）：401/403 清 token 重登一次再试
            if (e.httpStatus != 401 && e.httpStatus != 403) throw e
            if (token == tok) token = ""
            val fresh = ensureToken()
            val body = context.get(api + path,
                mapOf("Authorization" to "Bearer $fresh")).body
            return json.parseToJsonElement(body).jsonObject
        }
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    private fun parseDrama(o: JsonObject): Item? {
        val id = o.str("id") ?: return null
        val title = o.str("title") ?: return null
        return Item(ItemRef(manifest.id, "d_$id"), title, o.str("coverUrl"))
    }

    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = BASE_CATEGORIES.toMutableList()
        runCatchingCancellable {
            // /tags 的 data 是数组
            (get("/tags")["data"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.forEach { o ->
                    val id = o.str("id")?.takeIf { v -> v.matches(UUID_RE) } ?: return@forEach
                    val name = o.str("name")?.takeIf { it.isNotBlank() } ?: return@forEach
                    result += Category("tag:$id", name)
                }
        }
        return result.also { categoryCache.put(it, complete = it.size > BASE_CATEGORIES.size) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "HOT"
        val filter = when {
            cat.startsWith("tag:") -> {
                val id = cat.removePrefix("tag:")
                if (!id.matches(UUID_RE)) {
                    throw SourceException(SourceError.CONFIG, "春色分类无效")
                }
                "&sortBy=HOT&tagId=$id"
            }
            cat in SORTS -> "&sortBy=$cat"
            else -> "&sortBy=HOT"
        }
        val data = get("/dramas?page=${query.page}&pageSize=20$filter").obj("data")
        val items = data?.arr("items")?.mapNotNull { parseDrama(it.jsonObject) } ?: emptyList()
        val total = data?.str("total")?.toIntOrNull() ?: -1
        return Page(items, hasMore = if (total >= 0) query.page * 20 < total else items.size >= 20)
    }

    private companion object {
        val UUID_RE = Regex("[0-9a-fA-F-]{36}")
        val SORTS = setOf("HOT", "PUBLISHED_AT", "VIEW_COUNT", "LIKE_COUNT", "FAVORITE_COUNT")
        val BASE_CATEGORIES = listOf(
            Category("HOT", "热门"),
            Category("PUBLISHED_AT", "最新"),
            Category("VIEW_COUNT", "播放榜"),
            Category("LIKE_COUNT", "点赞榜"),
            Category("FAVORITE_COUNT", "收藏榜"),
        )
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        val data = get("/search?keyword=$kw&page=${query.page}&pageSize=20&sortBy=VIEW_COUNT")
            .obj("data")
        val items = data?.obj("dramas")?.arr("items")
            ?.mapNotNull { parseDrama(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val id = ref.rawId.removePrefix("d_")
        val data = get("/dramas/$id").obj("data")
            ?: throw SourceException(SourceError.PARSE, "未返回详情")
        val drama = data.obj("drama") ?: throw SourceException(SourceError.PARSE, "未返回作品")
        val episodes = data.arr("episodes")?.mapIndexedNotNull { i, el ->
            val e = el.jsonObject
            val epId = e.str("id") ?: return@mapIndexedNotNull null
            val seq = e.str("episodeNo")?.toIntOrNull() ?: (i + 1)
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", epId),
                e.str("title")?.takeIf { it.isNotBlank() } ?: "第${seq}集", i)
        } ?: emptyList()
        return Detail(
            Item(ref, drama.str("title") ?: ref.rawId, drama.str("coverUrl")),
            drama.str("summary"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val data = get("/episodes/${episode.episodeId}/playback-access").obj("data")
        val m3u8 = data?.str("m3u8Url") ?: data?.str("url")
            ?: throw SourceException(SourceError.EMPTY, "该集未下发播放清单")
        val url = if (m3u8.startsWith("http")) m3u8
        else tsBase.trimEnd('/') + "/" + m3u8.trimStart('/')
        return listOf(Stream(url, mapOf("Referer" to "https://mobile.opcbzrh.com/")))
    }
}
