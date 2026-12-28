package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URLEncoder

/**
 * 黄果剧场（huangguo.video / huangguoai.world / huangguoai.fit，同一后端多线路）：
 * SSR HTML 卡片。列表 /videos?category=all|3|2&page=n（20 条/页，article.video-card），
 * 搜索 /search?q=&content_page=n（article.search-content-card，24 条/页），
 * 详情 /series/<code>（选集 a.series-ep-chip，has-vip 为会员集）或 /video/<code>（单剧），
 * 播放页 div.player-shell 的 data-hls=/uploads/content/video/<id>/master.m3u8。
 * master 的 variant 带 AES-128 KEY（/api/hls_key/...），取 key 需先 GET /api/preview-token
 * 拿播放凭证并以 X-Preview-Token 头携带（公开集同样需要）；凭证按线路缓存至过期前 90 秒。
 * 只接公开内容：会员集服务端只下发试看片段（约前 1/5），resolve 直接抛 LOGIN_REQUIRED，
 * 不返回试看流。封面为站内相对路径的明文 WebP，按实际命中的线路域名补全。
 * 线路逐条试：2026-12-27 云端实测 huangguoai.world 200、huangguoai.fit 301 跳 .world、
 * huangguo.video 被 Cloudflare 403；/api/星 在云端 IP 上回 403「访问被拒绝」（风控），
 * 手机网络预计可过，凭证失败抛 BLOCKED 说明换网络。
 */
class HuangguoVideoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val bases = manifest.baseUrls.map { it.trimEnd('/') }
        .ifEmpty { listOf("https://huangguoai.world", "https://huangguoai.fit", "https://huangguo.video") }
    @Volatile private var base: String = bases.first()
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var tokenOrigin: String = ""
    @Volatile private var tokenValue: String = ""
    @Volatile private var tokenExpiresAtMs: Long = 0L

    override suspend fun categories(): List<Category> = listOf(
        Category("", "全部视频"),
        Category("3", "连续剧"),
        Category("2", "单剧"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val cate = query.categoryId?.takeIf { it == "2" || it == "3" } ?: "all"
        val page = query.page.coerceAtLeast(1)
        val (html, origin) = fetch("/videos?category=$cate&page=$page")
        val items = parseCards(Jsoup.parse(html, origin))
        val maxPage = Regex("""[?&]page=(\d+)""").findAll(html)
            .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: page
        return Page(items, hasMore = page < maxPage || items.size >= 20)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return Page(emptyList(), false)
        val page = query.page.coerceAtLeast(1)
        val path = "/search?q=${URLEncoder.encode(kw, "UTF-8")}&content_page=$page"
        val (html, origin) = fetch(path)
        val items = parseCards(Jsoup.parse(html, origin))
        val maxPage = Regex("""content_page=(\d+)""").findAll(html)
            .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: page
        return Page(items, hasMore = page < maxPage)
    }

    private fun parseCards(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Item>()
        for (card in doc.select("article.video-card, article.search-content-card")) {
            val href = card.selectFirst("a[href]")?.attr("href").orEmpty()
            val m = Regex("""^/(series|video)/([A-Za-z0-9_-]+)""").find(href) ?: continue
            val rawId = "${m.groupValues[1]}/${m.groupValues[2]}"
            if (!seen.add(rawId)) continue
            val img = card.selectFirst("img.video-cover-img") ?: card.selectFirst("img")
            val title = card.selectFirst(".font-card-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val cover = img?.attr("abs:src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:data-src")?.takeIf { it.startsWith("http") }
            val vip = card.selectFirst(".hg-card-tag--vip") != null
            val badge = card.selectFirst("span[class*=bg-black]")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            val meta = card.select("p.font-mono-meta").lastOrNull()?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            val subtitle = listOfNotNull(
                if (vip) "会员" else null,
                badge ?: meta,
            ).joinToString(" · ").takeIf { it.isNotBlank() }
            out += Item(ItemRef(manifest.id, rawId), title, cover, subtitle = subtitle)
        }
        return out
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val rawId = normalizeId(ref.rawId)
        val (html, origin) = fetch("/$rawId")
        val doc = Jsoup.parse(html, origin)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore("·").trim().ifBlank { rawId }
        val cover = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { absolutize(it, origin) }
        var desc = doc.selectFirst("p[class*=whitespace-pre-wrap]")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val chips = doc.select("a.series-ep-chip").mapNotNull { chip ->
            val href = chip.attr("href")
            val code = Regex("""^/video/([A-Za-z0-9_-]+)""").find(href)
                ?.groupValues?.get(1) ?: return@mapNotNull null
            val num = Regex("""第(\d+)集""").find(chip.attr("title"))
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: chip.selectFirst(".series-ep-chip-text")?.text()?.trim()?.toIntOrNull()
                ?: return@mapNotNull null
            val vip = chip.hasClass("has-vip") || chip.selectFirst(".is-vip") != null
            Triple(num, code, vip)
        }.distinctBy { it.first }.sortedBy { it.first }
        val episodes = if (chips.isNotEmpty()) {
            chips.map { (num, code, vip) ->
                Episode(
                    EpisodeRef(manifest.id, rawId, "1", "video/$code" + if (vip) "|vip" else ""),
                    if (vip) "第${num}集 · 会员" else "第${num}集",
                    num - 1,
                )
            }
        } else {
            listOf(Episode(EpisodeRef(manifest.id, rawId, "1", rawId), "正片", 0))
        }
        if (chips.any { it.third }) {
            desc = listOfNotNull(desc, "标「会员」的集为会员专享，非会员仅试看，本应用只接公开集。")
                .joinToString("\n")
        }
        return Detail(Item(ref, title, cover), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        if (episode.episodeId.endsWith("|vip")) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "该集为会员专享，未公开完整版")
        }
        val path = normalizeId(episode.episodeId)
        var last: Exception? = null
        for (candidate in candidates()) {
            val (html, origin) = try {
                fetchFrom(candidate, "/$path")
            } catch (e: SourceException) {
                if (e.kind == SourceError.NOT_FOUND) throw e
                last = e
                continue
            }
            val doc = Jsoup.parse(html, origin)
            val hls = doc.selectFirst("[data-hls]")?.attr("data-hls")?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: throw SourceException(
                    if (html.contains("会员专享") || html.contains("试看"))
                        SourceError.LOGIN_REQUIRED else SourceError.PARSE,
                    "黄果剧场未下发播放地址")
            val pageUrl = "$origin/$path"
            val (token, expiresAtMs) = try {
                previewToken(origin, pageUrl)
            } catch (e: SourceException) {
                // 凭证按线路发放：这条线被风控时换下一条线重试整条取流链。
                last = e
                continue
            }
            base = origin
            return listOf(Stream(
                absolutize(hls, origin) ?: hls,
                mapOf(
                    "Referer" to pageUrl,
                    "Origin" to origin,
                    "X-Preview-Token" to token,
                    "User-Agent" to UA,
                ),
                expiresAt = expiresAtMs,
            ))
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果剧场线路不可达")
    }

    /** GET {origin}/api/preview-token -> {ok, token, expires_at, expires_in}，按线路缓存。 */
    private suspend fun previewToken(origin: String, referer: String): Pair<String, Long> {
        val now = System.currentTimeMillis()
        if (tokenOrigin == origin && tokenValue.isNotBlank() && tokenExpiresAtMs - now > 90_000) {
            return tokenValue to tokenExpiresAtMs
        }
        val resp = rawGet("$origin/api/preview-token", mapOf(
            "Referer" to referer,
            "Origin" to origin,
            "Accept" to "application/json",
        ))
        val root = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
        val token = root?.get("token")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
        if (resp.status != 200 || token == null) {
            throw SourceException(SourceError.BLOCKED,
                "黄果剧场播放凭证获取失败（HTTP ${resp.status}，当前网络被站点风控），换网络重试")
        }
        val expiresAtSec = root["expires_at"]?.jsonPrimitive?.longOrNull ?: 0L
        val expiresInSec = root["expires_in"]?.jsonPrimitive?.longOrNull ?: 600L
        val expiresAtMs = if (expiresAtSec > 0) expiresAtSec * 1000
            else now + expiresInSec.coerceIn(30, 1800) * 1000
        tokenOrigin = origin
        tokenValue = token
        tokenExpiresAtMs = expiresAtMs
        return token to expiresAtMs
    }

    private fun normalizeId(raw: String): String {
        val id = raw.trim().trim('/')
        if (Regex("""(series|video)/[A-Za-z0-9_-]+""").matches(id)) return id
        if (Regex("""[A-Za-z0-9_-]+""").matches(id)) return "series/$id"
        throw SourceException(SourceError.CONFIG, "黄果剧场作品 ID 无效")
    }

    private fun absolutize(url: String, origin: String): String? = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> origin + url
        else -> null
    }

    private fun candidates(): List<String> = listOf(base) + bases.filter { it != base }

    /** 逐线路拉页面，命中后记住实际域名（.fit 会 301 到 .world，取流/封面都按实际域名）。 */
    private suspend fun fetch(path: String): Pair<String, String> {
        var last: Exception? = null
        for (candidate in candidates()) {
            try {
                val result = fetchFrom(candidate, path)
                base = result.second
                return result
            } catch (e: SourceException) {
                if (e.kind == SourceError.NOT_FOUND) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "黄果剧场线路不可达")
    }

    private suspend fun fetchFrom(origin: String, path: String): Pair<String, String> {
        val resp = rawGet(origin + path, mapOf("Referer" to "$origin/"))
        if (resp.status == 404) {
            throw SourceException(SourceError.NOT_FOUND, "黄果剧场内容不存在 $path")
        }
        if (resp.status != 200 || !resp.body.contains("黄果剧场")) {
            throw SourceException(httpStatusError(resp.status),
                "HTTP ${resp.status} $origin$path（线路被拦截或页面异常）", httpStatus = resp.status)
        }
        val finalOrigin = Regex("""^https?://[^/]+""").find(resp.finalUrl)?.value ?: origin
        return resp.body to finalOrigin
    }

    private data class RawResponse(val status: Int, val body: String, val finalUrl: String)

    /** 单次请求不重试：多线路靠 fetch 逐条试，避免与 context.get 重试叠加等待；可取消。 */
    private suspend fun rawGet(url: String, headers: Map<String, String>): RawResponse =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            try {
                val resp = context.execute(request)
                RawResponse(resp.status, resp.body, resp.finalUrl)
            } catch (e: IOException) {
                throw SourceException(SourceError.NETWORK, "网络错误 $url: ${e.message}", e)
            }
        }

    private companion object {
        const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
    }
}
