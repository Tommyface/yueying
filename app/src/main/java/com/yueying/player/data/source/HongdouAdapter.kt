package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.serialization.json.*
import java.net.URLEncoder
import java.util.UUID

/**
 * 红豆短剧：App 接口 api.hongdou-duanju.vip。
 * 设备游客登录拿 token；列表走 rankings 游标分页，搜索/详情/播放均为 App 接口。
 * 封面为 .bnc AES-128-ECB 加密图，解密在 CoverImage（lsj1-bnc-v1 协议）。
 * 分类实测（2026-12-27 curl）：/v1/rankings type=recommend/hot/new/hotword/video/tag
 * （非法值错误信息自带可用列表），period=day/week/month；type=tag 需 tagId，
 * 无标签列表接口，categories() 从推荐/热播榜条目的 tagItems 收割标签（失败回基础榜单）。
 * 只接公开内容。
 */
class HongdouAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val base = "https://api.hongdou-duanju.vip"
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var token: String? = null

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    private suspend fun login(): String {
        token?.let { return it }
        val payload = """{"deviceId":"${UUID.randomUUID()}","platform":"android"}"""
        val body = context.postJson("$base/v1/auth/device-login", payload).body
        val t = json.parseToJsonElement(body).jsonObject.obj("data")?.str("token")
            ?: throw SourceException(SourceError.BLOCKED, "红豆游客登录失败")
        token = t
        return t
    }

    private suspend fun apiGet(path: String): JsonObject {
        suspend fun once(): JsonObject {
            val headers = mapOf(
                "Authorization" to "Bearer ${login()}",
                "X-Media-Image-Protocol" to "lsj1-bnc-v1",
            )
            return json.parseToJsonElement(context.get("$base$path", headers).body).jsonObject
        }
        var j = once()
        if (j.str("code") != "0") { // token 失效重登一次
            token = null
            j = once()
        }
        if (j.str("code") != "0") {
            throw SourceException(SourceError.PARSE, "红豆接口错误 code=${j.str("code")}")
        }
        return j
    }

    private fun mapItem(x: JsonObject): Item? {
        val id = x.str("contentId") ?: return null
        return Item(ItemRef(manifest.id, id), x.str("title") ?: "红豆短剧 $id",
            x.str("coverUrl")?.takeIf { it.startsWith("http") })
    }

    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = BASE_CATEGORIES.toMutableList()
        runCatchingCancellable {
            // 无标签列表接口：从推荐/热播月榜条目的 tagItems 收割（dimension=1 为频道类，排前）
            val tags = linkedMapOf<String, Pair<String, Int>>()
            for (type in listOf("recommend", "hot")) {
                val data = apiGet("/v1/rankings?period=month&type=$type&limit=24&cursor=0")
                    .obj("data") ?: continue
                data.arr("items")?.forEach { el ->
                    (el as? JsonObject)?.arr("tagItems")?.forEach { t ->
                        val o = t as? JsonObject ?: return@forEach
                        val id = o.str("tagId")?.takeIf { v -> v.matches(Regex("\\d+")) }
                            ?: return@forEach
                        val name = o.str("name")?.takeIf { it.isNotBlank() } ?: return@forEach
                        tags.putIfAbsent(id, name to (o.str("dimension")?.toIntOrNull() ?: 2))
                    }
                }
            }
            tags.entries.sortedBy { it.value.second }
                .forEach { (id, v) -> result += Category("tag:$id", v.first) }
        }
        return result.also { categoryCache.put(it, complete = it.size > BASE_CATEGORIES.size) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "video:month"
        val board = when {
            cat.startsWith("tag:") -> {
                val id = cat.removePrefix("tag:")
                if (!id.matches(Regex("\\d+"))) {
                    throw SourceException(SourceError.CONFIG, "红豆分类无效")
                }
                "type=tag&tagId=$id&period=month"
            }
            cat in BOARDS -> {
                val (type, period) = cat.split(":")
                "type=$type&period=$period"
            }
            else -> "type=video&period=month"
        }
        val cursor = (query.page.coerceAtLeast(1) - 1) * 24
        val data = apiGet("/v1/rankings?$board&limit=24&cursor=$cursor").obj("data")
            ?: throw SourceException(SourceError.PARSE, "列表获取失败")
        val items = data.arr("items")?.mapNotNull { mapItem(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = data.str("hasMore") == "true")
    }

    private companion object {
        val BOARDS = setOf(
            "recommend:month", "hot:month", "new:month", "video:month", "hotword:month",
            "hot:day", "hot:week", "video:day", "video:week",
        )
        val BASE_CATEGORIES = listOf(
            Category("recommend:month", "推荐榜"),
            Category("hot:month", "热播榜"),
            Category("new:month", "最新"),
            Category("video:month", "播放榜"),
            Category("hotword:month", "热搜榜"),
            Category("hot:day", "日热播"),
            Category("hot:week", "周热播"),
            Category("video:day", "日播放"),
            Category("video:week", "周播放"),
        )
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        val data = apiGet("/v1/search?keyword=$kw&page=${query.page}").obj("data")
        val items = mutableListOf<Item>()
        data?.arr("sections")?.forEach { sec ->
            val s = sec.jsonObject
            if (s.str("type") == "video") {
                s.arr("list")?.forEach { el -> mapItem(el.jsonObject)?.let { items += it } }
            }
        }
        return Page(items.distinctBy { it.ref.rawId }, hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val data = apiGet("/v1/videos/${ref.rawId}").obj("data")
            ?: throw SourceException(SourceError.PARSE, "详情获取失败")
        val det = data.obj("detail")
            ?: throw SourceException(SourceError.PARSE, "详情获取失败")
        val episodes = data.arr("episodes")?.mapIndexedNotNull { i, el ->
            val e = el.jsonObject
            val epId = e.str("episodeId") ?: return@mapIndexedNotNull null
            val idx = e.str("index")?.toIntOrNull() ?: (i + 1)
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", epId),
                e.str("title")?.takeIf { it.isNotBlank() } ?: "第${idx}集", i)
        } ?: emptyList()
        if (episodes.isEmpty()) throw SourceException(SourceError.EMPTY, "暂无分集")
        return Detail(
            Item(ref, det.str("title") ?: ref.rawId,
                det.str("coverUrl")?.takeIf { it.startsWith("http") }),
            det.str("description")?.trim(),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val data = apiGet("/v1/videos/${episode.itemId}/play?episodeId=${episode.episodeId}")
            .obj("data")
        val url = data?.str("playUrl")?.takeIf { it.startsWith("http") }
            ?: data?.str("url")?.takeIf { it.startsWith("http") }
            ?: throw SourceException(SourceError.LOGIN_REQUIRED, "该集需要解锁")
        return listOf(Stream(url))
    }
}
