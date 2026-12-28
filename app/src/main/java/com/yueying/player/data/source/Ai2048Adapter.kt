package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.serialization.json.*
import java.net.URLEncoder

/**
 * 2048AI：JSON API，videoUrl 为 /api/v1/m3u8/proxy 相对路径。封面 madou.ymkizv84.work 为 XOR 加密图（同花魁密钥，CoverImage 需加该域名）。
 * 分类实测（2026-12-27 curl）：/short-dramas sortBy 仅 latest/heat；/categories?productId=1 返回
 * 视频分类树（type=video/post，enabled 标记菜单开关），/videos?categoryId= 按分类分页。
 * categories() = 短剧热门/最新 + 启用的 video 分类（动态抓取、失败回基础分类）；只接公开内容。
 */
class Ai2048Adapter(override val manifest: SourceManifest) : SourceAdapter {
    private val api = "https://mdaiapi.2346dv1m.work/api/v1"
    private val site = manifest.firstBase("https://2048ai.vip") // manifest 优先（P3-6）；api 为独立接口域
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun get(path: String): JsonObject {
        val body = context.get(api + path, mapOf("Referer" to "$site/")).body
        val root = json.parseToJsonElement(body).jsonObject
        return root["data"] as? JsonObject ?: root
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject

    private fun toItem(o: JsonObject, kind: String): Item? {
        val id = o.str("id") ?: return null
        val title = o.str("title")?.takeIf { it.isNotBlank() } ?: return null
        return Item(ItemRef(manifest.id, kind + id), title, o.str("coverUrl"))
    }

    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = BASE_CATEGORIES.toMutableList()
        runCatchingCancellable {
            // /categories 的 data 是数组，get() 此时返回根对象
            (get("/categories?productId=1")["data"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.filter { it.str("type") == "video" && it.str("enabled") == "true" }
                ?.sortedBy { it.str("sortOrder")?.toIntOrNull() ?: Int.MAX_VALUE }
                ?.forEach { o ->
                    val id = o.str("id")?.takeIf { v -> v.matches(Regex("\\d+")) }
                        ?: return@forEach
                    val name = o.str("name")?.takeIf { it.isNotBlank() } ?: return@forEach
                    result += Category("video:$id", name)
                }
        }
        return result.also { categoryCache.put(it, complete = it.size > BASE_CATEGORIES.size) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "drama:heat"
        val (path, kind) = when {
            cat.startsWith("video:") -> {
                val id = cat.removePrefix("video:")
                if (!id.matches(Regex("\\d+"))) {
                    throw SourceException(SourceError.CONFIG, "2048AI 分类无效")
                }
                "/videos?productId=1&categoryId=$id&page=${query.page}&size=24" to "v"
            }
            cat == "drama:latest" ->
                "/short-dramas?productId=1&sortBy=latest&page=${query.page}&size=24" to "d"
            else -> "/short-dramas?productId=1&sortBy=heat&page=${query.page}&size=24" to "d"
        }
        val data = get(path)
        val items = data.arr("items")?.mapNotNull { toItem(it.jsonObject, kind) } ?: emptyList()
        val totalPages = data.str("totalPages")?.toIntOrNull() ?: 0
        return Page(items, hasMore = if (totalPages > 0) query.page < totalPages else items.size >= 24)
    }

    private companion object {
        val BASE_CATEGORIES = listOf(
            Category("drama:heat", "短剧·热门"),
            Category("drama:latest", "短剧·最新"),
        )
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        val data = get("/search?productId=1&q=$kw&page=${query.page}&size=24&contentType=all&sortBy=relevance")
        val items = data.arr("items")?.mapNotNull { el ->
            val o = el.jsonObject
            toItem(o, if (o.str("contentType")?.contains("video") == true) "v" else "d")
        } ?: emptyList()
        return Page(items, hasMore = items.size >= 24)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val kind = if (ref.rawId.startsWith("v")) "v" else "d"
        val num = ref.rawId.drop(1)
        val data = get((if (kind == "v") "/videos/" else "/short-dramas/") + "$num?productId=1")
        val episodes = mutableListOf<Episode>()
        data.arr("episodes")?.forEachIndexed { i, el ->
            val e = el.jsonObject
            val url = e.str("videoUrl")?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            val no = e.str("episodeNo")?.toIntOrNull() ?: (i + 1)
            episodes += Episode(
                EpisodeRef(manifest.id, ref.rawId, "1", url), "第${no}集", episodes.size)
        }
        if (episodes.isEmpty()) {
            data.str("videoUrl")?.takeIf { it.isNotBlank() }?.let { url ->
                episodes += Episode(EpisodeRef(manifest.id, ref.rawId, "1", url), "播放", 0)
            }
        }
        return Detail(
            Item(ref, data.str("title")?.takeIf { it.isNotBlank() } ?: ref.rawId,
                data.str("coverUrl")),
            data.str("description"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val raw = episode.episodeId
        val url = when {
            // 直连 m3u8 的 KEY 是占位域名 http://domain/enc.key，必须走代理重写
            raw.contains("ymkizv84.work/") && raw.endsWith(".m3u8") ->
                "https://mdaiapi.2346dv1m.work/api/v1/m3u8/proxy?path=" +
                    URLEncoder.encode(raw.substringAfter("ymkizv84.work/"), "UTF-8")
            raw.startsWith("http") -> raw
            raw.startsWith("/api/") -> "https://mdaiapi.2346dv1m.work$raw"
            raw.startsWith("/") -> "https://gwbe.jw5cqzrc.work/api/resource-pool/m3u8/decode/by/path?path=" +
                URLEncoder.encode(raw, "UTF-8")
            else -> throw SourceException(SourceError.PARSE, "未返回播放地址")
        }
        return listOf(Stream(url, mapOf("Referer" to "$site/")))
    }
}
