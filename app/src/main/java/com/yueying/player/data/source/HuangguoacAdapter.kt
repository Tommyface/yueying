package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * 黄果漫剧（huangguoac.net 地址发布页 -> 线路站 *.eaojmjmco.cc）：
 * SSR 列表/详情 + PoW 浏览器检查（SHA-256 前两字节为 0，/__bg/verify 换 Cookie）。
 * 首页免验证；分类/详情/搜索需 PoW。云端 IP verify 返回 forbidden，手机网络预计可过。
 * 封面 pic.bnghgs.cn AES 加密图，CoverImage 现有分支可解。
 * 取流按同构站黄桃形态：POST /api/edge/request 封装 /api/videos/{id}/episodes/{n}/playback，
 * 失败再直连 playback。锁定集抛 LOGIN_REQUIRED。
 */
class HuangguoacAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30000L // PoW verify+页面两段（P2-31）
    private val bases = manifest.baseUrls.map { it.trimEnd('/') }
        .ifEmpty { listOf("https://dbzo.eaojmjmco.cc") }
    @Volatile private var base: String = bases.first()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun categories(): List<Category> = listOf(
        Category("", "首页"),
        Category("ai-manju", "AI漫剧"),
        Category("duanju", "短剧"),
        Category("riman", "日漫"),
        Category("hanman", "韩漫"),
        Category("lifan-dongman", "里番动漫"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val cate = query.categoryId.orEmpty()
        val path = when {
            cate.isBlank() -> "/"
            query.page <= 1 -> "/$cate/"
            else -> "/$cate/${query.page}/"
        }
        val html = fetch(path)
        val items = parseCards(html)
        return Page(items, hasMore = cate.isNotBlank() &&
            htmlHasNextPage(html, query.page, items.size >= 12))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        val items = parseCards(fetch("/search/?q=$kw"))
        return Page(items, hasMore = false)
    }

    private fun parseCards(html: String): List<Item> {
        val doc = Jsoup.parse(html, base)
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Item>()
        for (a in doc.select("a[href*=/video/]")) {
            val id = Regex("""/video/(\d+)/""").find(a.attr("href"))?.groupValues?.get(1)
                ?: continue
            val img = a.selectFirst("img[data-src]") ?: continue
            val cover = img.attr("data-src").takeIf { it.startsWith("http") } ?: continue
            val title = img.attr("alt").trim()
                .ifBlank { a.selectFirst("h3")?.text()?.trim().orEmpty() }
            if (title.isBlank() || !seen.add(id)) continue
            val ep = a.selectFirst("[class*=episode]")?.text()?.trim()
            out += Item(ItemRef(manifest.id, id), title, cover, subtitle = ep)
        }
        return out
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val html = fetch("/video/${ref.rawId}/")
        val doc = Jsoup.parse(html, base)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore("｜").substringBefore(" - ").trim()
                .ifBlank { ref.rawId }
        val cover = Regex("""data-src="(https://pic\.bnghgs\.cn[^"]+)"""")
            .find(html)?.groupValues?.get(1)
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
        val epNums = sortedSetOf(1)
        Regex("""/video/${ref.rawId}/(\d+)/""").findAll(html)
            .forEach { epNums.add(it.groupValues[1].toInt()) }
        Regex("""更新至(\d+)集|全(\d+)集""").find(html)?.let { m ->
            val n = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.toIntOrNull()
            if (n != null && n in 1..500) (1..n).forEach { epNums.add(it) }
        }
        val episodes = epNums.mapIndexed { i, n ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", n.toString()), "第${n}集", i)
        }
        return Detail(Item(ref, title, cover), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        fetch("/video/${episode.itemId}/") // 先过 PoW 拿 Cookie
        val path = "/api/videos/${episode.itemId}/episodes/${episode.episodeId}/playback"
        val bridge = """{"method":"POST","path":"$path","body":"e30=","content_type":"application/json"}"""
        val body = postJson("$base/api/edge/request", bridge)
            ?: postJson(base + path, "{}")
            ?: throw SourceException(SourceError.EMPTY, "该集未下发播放地址")
        val envelope = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.PARSE, "取流响应非 JSON")
        val root = (envelope["data"] as? JsonObject) ?: envelope
        val streams = root["streams"] as? JsonObject
        val headers = mutableMapOf("Referer" to "$base/video/${episode.itemId}/")
        val cdn = root["cdn"] as? JsonObject
        val authKey = cdn?.get("authKey")?.jsonPrimitive?.contentOrNull
        val authValue = cdn?.get("authValue")?.jsonPrimitive?.contentOrNull
        val app = cdn?.get("app")?.jsonPrimitive?.contentOrNull
        if (!authKey.isNullOrBlank() && !authValue.isNullOrBlank()) {
            headers[authKey] = authValue
        }
        if (!app.isNullOrBlank()) headers["x-cdn-app"] = app
        val out = listOf("main" to "高清", "hevc" to "HEVC").mapNotNull { (k, q) ->
            streams?.get(k)?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { Stream(it, headers, q) }
        }
        if (out.isEmpty()) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "该集需登录/付费")
        }
        return out
    }

    private suspend fun postJson(url: String, payload: String): String? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("Origin", base)
                .header("Referer", "$base/")
                .build()
            try {
                val resp = context.execute(request)
                if (resp.isSuccessful && resp.body.contains("streams")) resp.body else null
            } catch (e: IOException) {
                null
            }
        }

    /** 拉页面：遇 PoW 检查页则求解并 verify 换 Cookie 后重试；线路失败换下一条。 */
    private suspend fun fetch(path: String): String {
        var last: Exception? = null
        for (candidate in listOf(base) + bases.filter { it != base }) {
            try {
                val html = fetchOnce(candidate, path)
                base = candidate
                return html
            } catch (e: SourceException) {
                if (e.kind == SourceError.LOGIN_REQUIRED) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果漫剧线路不可达")
    }

    private suspend fun fetchOnce(origin: String, path: String): String {
        var html = rawGet(origin + path)
        val nonce = Regex("""var n="([^"]+)"""").find(html)?.groupValues?.get(1)
        if (html.contains("正在检查您的浏览器") && nonce != null) {
            val c = solvePow(nonce)
                ?: throw SourceException(SourceError.BLOCKED, "浏览器检查求解超时")
            val r = URLEncoder.encode(path, "UTF-8")
            html = rawGet("$origin/__bg/verify?n=${URLEncoder.encode(nonce, "UTF-8")}&c=$c&r=$r")
            if (html.trim() == "forbidden" || html.contains("正在检查您的浏览器")) {
                throw SourceException(SourceError.BLOCKED, "浏览器检查未通过（IP 风控），换网络重试")
            }
        }
        return html
    }

    private suspend fun rawGet(url: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", "$base/")
            .build()
        try {
            val resp = context.execute(request)
            if (!resp.isSuccessful && !resp.body.contains("正在检查您的浏览器")) {
                throw SourceException(httpStatusError(resp.status), "HTTP ${resp.status} $url",
                    httpStatus = resp.status)
            }
            resp.body
        } catch (e: IOException) {
            throw SourceException(SourceError.NETWORK, "网络错误 $url: ${e.message}", e)
        }
    }

    private suspend fun solvePow(nonce: String): Long? =
        withTimeoutOrNull(10_000) {
            withContext(Dispatchers.Default) {
                val md = MessageDigest.getInstance("SHA-256")
                var c = 0L
                while (true) {
                    if (c % 8192L == 0L) coroutineContext.ensureActive()
                    val d = md.digest("$nonce:$c".toByteArray(Charsets.UTF_8))
                    if (d[0].toInt() == 0 && d[1].toInt() == 0) return@withContext c
                    c++
                }
                @Suppress("UNREACHABLE_CODE") null
            }
        }

    private companion object {
        const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126 Mobile Safari/537.36"
    }
}
