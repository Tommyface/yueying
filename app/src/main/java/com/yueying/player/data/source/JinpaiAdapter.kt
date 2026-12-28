package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

/** 金牌影视：签名 JSON API + Next.js 详情页。sign=sha1(md5hex(qs&key&t)) */
class JinpaiAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val searchLocalOnly = true // 无搜索接口，本地标题匹配（P2-42）
    private val site = manifest.baseUrls.firstOrNull()?.trimEnd('/') ?: "https://www.jiabaide.cn"
    private val json = Json { ignoreUnknownKeys = true }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun digest(algo: String, s: String) =
        hex(MessageDigest.getInstance(algo).digest(s.toByteArray(Charsets.UTF_8)))

    private fun signedHeaders(qs: String): Map<String, String> {
        val t = System.currentTimeMillis()
        val sign = digest("SHA-1", digest("MD5", "$qs&key=$SIGN_KEY&t=$t"))
        return mapOf(
            "User-Agent" to UA, "deviceId" to UUID.randomUUID().toString(),
            "t" to t.toString(), "sign" to sign,
            "Referer" to "$site/", "Origin" to site,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "zh-CN,zh;q=0.9")
    }

    private suspend fun apiGet(path: String, qs: String): JsonObject? {
        val body = context.getWithHeaders("$site$path?$qs") { signedHeaders(qs) }.body // 重试重签（P2-30）
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.BLOCKED, "金牌接口被拦截")
        val code = root["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (code != 200) {
            if (code == 122012) throw SourceException(SourceError.BLOCKED, "签名被拒，密钥可能已更换")
            throw SourceException(SourceError.PARSE, "金牌接口 code=$code ${root["msg"]?.jsonPrimitive?.contentOrNull ?: ""}")
        }
        return root["data"] as? JsonObject
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    private fun cardOf(o: JsonObject): Item? {
        val id = o.str("vodId") ?: return null
        val title = o.str("vodName")?.trim()?.takeIf { it.isNotEmpty() && !it.contains("预告") } ?: return null
        return Item(ItemRef(manifest.id, id), title, o.str("vodPic"),
            subtitle = o.str("vodRemarks")?.takeIf { it.isNotBlank() })
    }

    // 分类即列表接口 type1（2026-12-27 导航 /vod/show/id/<n> 与接口逐一实测）；
    // 原实现只拉 type1=1 电影。
    override suspend fun categories(): List<Category> = listOf(
        Category("1", "电影"), Category("2", "电视剧"), Category("3", "综艺"),
        Category("4", "动漫"), Category("88", "短剧"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val type1 = query.categoryId?.takeIf { it in setOf("1", "2", "3", "4", "88") } ?: "1"
        val qs = "area=&filterStatus=1&lang=&pageNum=${query.page}&pageSize=30" +
            "&sort=1&sortBy=1&type=&type1=$type1&v_class=&year="
        val data = apiGet("/api/mw-movie/anonymous/video/list", qs)
        val items = (data?.get("list") as? JsonArray)
            ?.mapNotNull { cardOf(it.jsonObject) } ?: emptyList()
        return Page(items, hasMore = items.size >= 30)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        // 无搜索接口：列表首页标题本地匹配
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return Page(emptyList(), hasMore = false)
        val items = runCatchingCancellable { list(ListQuery(page = 1)).items }
            .getOrDefault(emptyList()).filter { it.title.contains(kw) }
        return Page(items, hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val id = ref.rawId
        val html = context.get("$site/detail/$id", mapOf(
            "User-Agent" to UA, "Accept" to "text/html,application/xhtml+xml",
            "Accept-Language" to "zh-CN,zh;q=0.9", "Referer" to "$site/")).body
        if (html.contains("/GE/CC/VALIDATOR"))
            throw SourceException(SourceError.BLOCKED, "详情被 WAF 拦截，请稍后重试")
        val title = Regex("<title>([^<]+)</title>").find(html)?.groupValues?.get(1)
            ?.replace(Regex("[-_|].*$"), "")?.trim()?.takeIf { it.isNotEmpty() } ?: "作品$id"
        var cover: String? = null
        val selfAt = html.indexOf("\\\"vodId\\\":$id")
        if (selfAt >= 0) {
            val seg = html.substring(selfAt, minOf(html.length, selfAt + 900))
            cover = Regex("\\\\\"vodPic\\\\\":\\\\\"([^\"\\\\]+)\\\\\"").find(seg)?.groupValues?.get(1)
        }
        if (cover == null)
            cover = Regex("\\\\\"vodPic\\\\\":\\\\\"([^\"\\\\]+)\\\\\"").find(html)?.groupValues?.get(1)
        val nameMap = Regex("\\\\\"nid\\\\\":(\\d+),\\\\\"name\\\\\":\\\\\"([^\"\\\\]*)\\\\\"")
            .findAll(html).associate { it.groupValues[1] to it.groupValues[2] }
        val seen = mutableSetOf<String>()
        val episodes = mutableListOf<Episode>()
        Regex("/vod/play/${Regex.escape(id)}/(\\d+)/(\\d+)").findAll(html).forEach { m ->
            val nid = m.groupValues[2]
            if (seen.add(nid)) episodes += Episode(
                EpisodeRef(manifest.id, id, "1", nid),
                nameMap[nid]?.takeIf { it.isNotBlank() } ?: "第${episodes.size + 1}集",
                episodes.size)
        }
        if (episodes.isEmpty()) nameMap.forEach { (nid, name) ->
            if (seen.add(nid)) episodes += Episode(
                EpisodeRef(manifest.id, id, "1", nid),
                name.takeIf { it.isNotBlank() } ?: "第${episodes.size + 1}集", episodes.size)
        }
        return Detail(Item(ref, title, cover), null,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val qs = "id=${episode.itemId}&nid=${episode.episodeId}"
        val data = apiGet("/api/mw-movie/anonymous/v2/video/episode/url", qs)
        val rows = (data?.get("list") as? JsonArray)?.map { it.jsonObject } ?: emptyList()
        // 只用免登录清晰度（标清），蓝光/高清 needLogin 不绕
        val free = rows.filter {
            it["needLogin"]?.jsonPrimitive?.booleanOrNull != true && !it.str("url").isNullOrBlank()
        }
        if (free.isEmpty())
            throw SourceException(SourceError.LOGIN_REQUIRED, "该集需登录观看")
        return free.map {
            Stream(it.str("url")!!, mapOf("Referer" to "$site/", "User-Agent" to UA),
                quality = it.str("resolutionName"))
        }
    }

    companion object {
        private const val SIGN_KEY = "cb808529bae6b6be45ecfab29a4889bc"
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    }
}
