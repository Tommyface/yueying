package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * 河马剧场：Next.js __NEXT_DATA__ 列表/详情 + SEO 搜索接口。
 * 只接网页公开下发的 chapterVideoVo（约前几集）；无网页播放地址的集抛 LOGIN_REQUIRED，
 * 不走 App 门户解锁全集。
 * 分类实测（2026-12-27 curl）：/browse/0 的 pageProps.typeThreeList 即全部分类
 * （实测 126 个，typeThreeIds 可为多 id 组合），列表 /browse/{ids 以 - 连接}[/{page}]。
 * categories() 动态抓取、失败回「全部」。
 */
class HemaAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val base = manifest.baseUrls.firstOrNull()?.trimEnd('/') ?: "https://www.kuaikaw.cn"
    private val json = Json { ignoreUnknownKeys = true }
    private val headers = mapOf("Referer" to "$base/")

    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = runCatchingCancellable {
            val pp = nextData(context.get("$base/browse/0", headers).body)
            (pp["typeThreeList"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.mapNotNull { o ->
                    val ids = (o["typeThreeIds"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?.filter { it.matches(Regex("\\d+")) }
                        ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val name = o.str("name") ?: return@mapNotNull null
                    Category(ids.joinToString("-"), name)
                }
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull() ?: listOf(Category("0", "全部"))
        return result.also { categoryCache.put(it, complete = it.size > 1 || it.firstOrNull()?.id != "0") }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "0"
        if (!cat.matches(Regex("\\d+(-\\d+)*"))) {
            throw SourceException(SourceError.CONFIG, "河马剧场分类无效")
        }
        val url = if (query.page <= 1) "$base/browse/$cat" else "$base/browse/$cat/${query.page}"
        val pp = nextData(context.get(url, headers).body)
        val rows = pp["bookList"] as? JsonArray ?: JsonArray(emptyList())
        val items = rows.mapNotNull { toItem(it as? JsonObject) }
        val pages = pp.str("pages")?.toIntOrNull() ?: -1
        return Page(items, hasMore = if (pages > 0) query.page < pages else items.size >= 10)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return Page(emptyList(), false)
        val payload = buildJsonObject {
            put("sourceType", 1); put("keyword", kw); put("index", query.page)
        }.toString()
        val body = postJson("$base/seo/video/6007", payload, mapOf(
            "Origin" to base, "Referer" to "$base/search", "pname" to "www.kuaikaw.cn"))
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.PARSE, "河马剧场搜索响应异常")
        val code = root.str("retCode")
        if (!code.isNullOrEmpty() && code != "0") {
            throw SourceException(SourceError.PARSE, "河马剧场搜索失败（错误码 $code）")
        }
        val rows = (root["data"] as? JsonObject)?.get("bookList") as? JsonArray
            ?: JsonArray(emptyList())
        return Page(rows.mapNotNull { toItem(it as? JsonObject) }, hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val (info, chapters) = fetchDetail(ref.rawId)
        val episodes = chapters.mapIndexed { i, ch ->
            val name = ch.str("chapterName") ?: "第${i + 1}集"
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", ch.str("chapterId") ?: ""), name, i)
        }
        return Detail(
            Item(ref, info.str("bookName") ?: ref.rawId, coverOf(info)),
            (info.str("introduction") ?: info.str("desc") ?: "") +
                "\n（网页仅公开前几集，其余需官方 App）",
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val (_, chapters) = fetchDetail(episode.itemId)
        val ch = chapters.firstOrNull { it.str("chapterId") == episode.episodeId }
            ?: throw SourceException(SourceError.NOT_FOUND, "河马剧场分集不存在")
        val vo = ch["chapterVideoVo"] as? JsonObject
        val url = listOf("m3u8", "mp4", "m3u8720p", "mp4720p", "videoUrl", "playUrl", "url")
            .firstNotNullOfOrNull { vo?.str(it) }?.takeIf { it.startsWith("http") }
            ?: throw SourceException(SourceError.LOGIN_REQUIRED, "该集网页未公开，需官方 App")
        return listOf(Stream(url, headers))
    }

    private suspend fun fetchDetail(id: String): Pair<JsonObject, List<JsonObject>> {
        if (!id.matches(Regex("\\d{1,20}"))) {
            throw SourceException(SourceError.CONFIG, "河马剧场剧集 ID 无效")
        }
        val pp = nextData(context.get("$base/drama/$id", headers).body)
        val info = pp["bookInfoVo"] as? JsonObject
            ?: throw SourceException(SourceError.PARSE, "河马剧场未返回作品详情")
        val chapters = (pp["chapterList"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .filter { it.str("chapterId")?.matches(Regex("\\d+")) == true }
            .sortedBy { it["chapterIndex"]?.jsonPrimitive?.intOrNull ?: Int.MAX_VALUE }
        return info to chapters
    }

    private fun toItem(row: JsonObject?): Item? {
        if (row == null) return null
        val id = row.str("bookId") ?: return null
        val title = row.str("bookName") ?: return null
        val count = row.str("totalChapterNum") ?: row.str("chapterNum") ?: row.str("totalChapter")
        return Item(ItemRef(manifest.id, id), title, coverOf(row),
            subtitle = count?.let { "共${it}集" })
    }

    private fun coverOf(obj: JsonObject): String? {
        val raw = obj.str("coverWap") ?: obj.str("cover") ?: obj.str("coverUrl") ?: return null
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> base + raw
            raw.startsWith("http") -> raw
            else -> null
        }
    }

    private fun nextData(html: String): JsonObject {
        val raw = Regex("""<script[^>]*id=["']__NEXT_DATA__["'][^>]*>([\s\S]*?)</script>""")
            .find(html)?.groupValues?.get(1)
            ?: throw SourceException(SourceError.NOT_FOUND, "河马剧场页面结构异常（未找到页面数据）")
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.PARSE, "河马剧场页面数据解析失败")
        return ((root["props"] as? JsonObject)?.get("pageProps") as? JsonObject)
            ?: throw SourceException(SourceError.PARSE, "河马剧场页面数据不完整")
    }

    private suspend fun postJson(url: String, payload: String, extra: Map<String, String>): String =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json, text/plain, */*")
                .apply { extra.forEach { (k, v) -> header(k, v) } }
                .build()
            try {
                val resp = context.execute(request)
                if (!resp.isSuccessful) throw SourceException(httpStatusError(resp.status),
                    "HTTP ${resp.status} $url", httpStatus = resp.status)
                resp.body
            } catch (e: IOException) {
                throw SourceException(SourceError.NETWORK, "网络错误 $url: ${e.message}", e)
            }
        }

    private fun JsonObject.str(k: String): String? =
        this[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
}
