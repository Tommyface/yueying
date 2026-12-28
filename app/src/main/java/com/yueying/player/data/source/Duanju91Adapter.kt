package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.Request
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 91短剧（91dj）：与野果同族 playlet 协议。form POST /api.php/api/...，
 * 响应信封 {errcode,timestamp,data}，data 为 AES-128-CBC 密文（前端公开密钥），
 * 解密后 {data,status,msg,crypt}。封面 pic.biacea.cn 为 AES 加密图，
 * CoverImage 现有 biacea 分支可解。仅公开/免费集，锁定集抛 LOGIN_REQUIRED。
 * 分类实测（2026-12-27 curl）：exploreList 响应自带 filters（theme 主题/setting 设定/
 * background 背景/time 时间/recommend 排序），同名参数回传即过滤（total 随之变化，
 * 未知参数报「未知筛选参数」）。categories() 动态展开 filters、失败回基础分类。
 */
class Duanju91Adapter(override val manifest: SourceManifest) : SourceAdapter {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var origin = "" // 成功线路记忆，并发写均为有效线路（P1-14）

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray

    /** 线路轮换：manifest.baseUrls + 备用域，成功线路记住；仅传输层失败才换线。 */
    private suspend fun api(path: String, params: Map<String, String>): JsonObject {
        val hosts = (listOf(origin) + manifest.baseUrls + FALLBACK)
            .map { it.trimEnd('/') }.filter { it.isNotBlank() }.distinct()
        var last: Exception? = null
        for (host in hosts) {
            try {
                val box = apiOn(host, path, params)
                origin = host
                return box
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e // 内容不存在/需登录换域名也一样（P2-29）
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "91短剧线路暂不可用")
    }

    private suspend fun apiOn(
        base: String, path: String, params: Map<String, String>,
    ): JsonObject = withContext(Dispatchers.IO) {
        val form = FormBody.Builder().apply {
            FIXED.forEach { (k, v) -> add(k, v) }
            params.forEach { (k, v) -> add(k, v) }
        }.build()
        val req = Request.Builder().url(base + "/api.php" + path)
            .post(form).header("Referer", "$base/")
            .header("Origin", base).build()
        val resp = context.execute(req)
        if (!resp.isSuccessful) {
            throw SourceException(httpStatusError(resp.status), "HTTP ${resp.status} $path",
                httpStatus = resp.status)
        }
        val text = resp.body
        val env = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.PARSE, "91短剧接口响应非 JSON")
        if (env.str("errcode")?.toIntOrNull() != 0) {
            throw SourceException(SourceError.PARSE,
                "91短剧：" + (env.str("msg") ?: "接口错误"))
        }
        val data = env.str("data")?.takeIf { it.isNotBlank() }
            ?: throw SourceException(SourceError.EMPTY, "91短剧接口未下发数据")
        val sealed = Base64.getDecoder().decode(data.replace(" ", "+"))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE,
            SecretKeySpec(BODY_KEY.toByteArray(), "AES"),
            IvParameterSpec(BODY_IV.toByteArray()))
        json.parseToJsonElement(String(cipher.doFinal(sealed), Charsets.UTF_8)).jsonObject
    }

    /** 取内层 data 对象；status!=1 视为接口错误（msg 透传）。 */
    private fun dataOf(box: JsonObject): JsonObject {
        if (box.str("status")?.toIntOrNull() != 1) {
            throw SourceException(SourceError.PARSE,
                "91短剧：" + (box.str("msg") ?: "接口错误"))
        }
        return box.obj("data")
            ?: throw SourceException(SourceError.EMPTY, "91短剧接口未下发数据")
    }

    private fun cardOf(o: JsonObject): Item? {
        val id = o.str("video_id") ?: o.str("id") ?: return null
        val title = o.str("title")?.takeIf { it.isNotBlank() } ?: return null
        val sub = o.obj("episode_status")?.str("text") ?: o.str("subtitle")
        return Item(ItemRef(manifest.id, id), title, o.str("cover"), subtitle = sub)
    }

    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = mutableListOf(Category("", "全部"))
        runCatchingCancellable {
            val data = dataOf(api("/api/theater/exploreList", mapOf("page" to "1")))
            data.arr("filters")?.mapNotNull { it as? JsonObject }?.forEach { group ->
                val key = group.str("key")?.takeIf { it in FILTER_KEYS } ?: return@forEach
                group.arr("options")?.mapNotNull { it as? JsonObject }?.forEach { opt ->
                    val value = opt.str("value")?.takeIf { v -> v.matches(Regex("\\d+")) }
                        ?: return@forEach
                    val name = opt.str("name")?.takeIf { it.isNotBlank() } ?: return@forEach
                    result += Category("$key:$value", name)
                }
            }
        }
        val complete = result.size > 1 // 动态 filters 抓到才算成功
        if (!complete) result += BASE_CATEGORIES
        return result.also { categoryCache.put(it, complete) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val params = mutableMapOf("page" to query.page.toString())
        val cat = query.categoryId?.takeIf { it.isNotBlank() }
        if (cat != null) {
            val key = cat.substringBefore(':')
            val value = cat.substringAfter(':', "")
            if (key !in FILTER_KEYS || !value.matches(Regex("\\d+"))) {
                throw SourceException(SourceError.CONFIG, "91短剧分类无效")
            }
            params[key] = value
        }
        val data = dataOf(api("/api/theater/exploreList", params))
        val items = data.arr("list")?.mapNotNull { cardOf(it.jsonObject) } ?: emptyList()
        val total = data.str("total")?.toIntOrNull() ?: 0
        val limit = data.str("limit")?.toIntOrNull() ?: items.size
        return Page(items, hasMore = items.isNotEmpty() && query.page * limit < total)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val data = dataOf(api("/api/search/result",
            mapOf("keyword" to query.keyword, "page" to query.page.toString())))
        val items = data.arr("list")?.mapNotNull { cardOf(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = data.str("has_more") == "true")
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val d = dataOf(api("/api/playlet/detail", mapOf("video_id" to ref.rawId)))
        if (d.str("video_id") == null) {
            throw SourceException(SourceError.PARSE, "91短剧未返回作品详情")
        }
        val seen = mutableSetOf<String>()
        val episodes = d.arr("episodes")?.mapIndexedNotNull { i, el ->
            val ep = el.jsonObject
            val eid = ep.str("id")?.takeIf { it.isNotBlank() && seen.add(it) }
                ?: return@mapIndexedNotNull null
            val sort = ep.str("sort")?.toIntOrNull() ?: (i + 1)
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", eid),
                ep.str("title")?.takeIf { it.isNotBlank() } ?: "第${sort}集", i)
        } ?: emptyList()
        return Detail(
            Item(ref, d.str("title")?.takeIf { it.isNotBlank() } ?: "作品 ${ref.rawId}",
                d.str("cover")),
            d.str("description"),
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val box = api("/api/playlet/play",
            mapOf("video_id" to episode.itemId, "episode_id" to episode.episodeId))
        val data = box.obj("data")
        val access = data?.obj("access")
        val canPlay = access?.str("can_play")?.toBooleanStrictOrNull()
        val url = data?.str("video_url")?.takeIf { it.isNotBlank() }
            ?: data?.str("video_url_h265")?.takeIf { it.isNotBlank() }
        if (box.str("status")?.toIntOrNull() != 1 || canPlay == false || url == null) {
            throw SourceException(SourceError.LOGIN_REQUIRED,
                "91短剧该集需登录/解锁：" + (box.str("msg") ?: access?.str("state") ?: "未下发播放地址"))
        }
        return listOf(Stream(url, mapOf("Referer" to origin.ifBlank { FALLBACK[0] } + "/")))
    }

    private companion object {
        val FILTER_KEYS = setOf("theme", "setting", "background", "time", "recommend")
        // filters 抓取失败时的基础分类（2026-12-27 实测值）
        val BASE_CATEGORIES = listOf(
            Category("recommend:2", "最热"), Category("recommend:1", "最新"),
            Category("theme:14", "91原创"), Category("theme:15", "AI短剧"),
            Category("theme:16", "真人短剧"), Category("theme:17", "AI魔改"),
            Category("theme:18", "AI漫剧"),
        )
        const val BODY_KEY = "2acf7e91e9864673"
        const val BODY_IV = "1c29882d3ddfcfd6"
        val FIXED = linkedMapOf(
            "bundleId" to "com.pwa.mater", "version" to "1.3.2",
            "oauth_type" to "web", "language" to "zh", "via" to "pwa",
            "oauth_id" to "7d05538c4b8a5e74e82f93c0dab0163c",
            "token" to "",
            "trace_id" to "7d05538c4b8a5e74e82f93c0dab0163c")
        // 永久海外入口 91dj1.com、最新地址 91dj22.com（官网 FAQ）、旧域 91dj5.com
        val FALLBACK = listOf(
            "https://91dj1.com", "https://91dj22.com", "https://91dj5.com")
    }
}
