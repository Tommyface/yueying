package com.yueying.player.data.source

import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * 51爆料：Typecho + Mirages 主题图文站（与 911爆料同模板，卡片结构不同）。
 * 现行线路（2026-12-27 实测）：中转页 wyblw.com / 51blk20.com 给出
 * <词>.cpziarsf.cc（主）、<词>.mosomkcr.cc（备）、cloudfront 线路四，
 * 海外永久 www.51baoliao01.com；均为同一站。直连先返 403 PoW 挑战页
 * （sha256("<c>:<n>") 前 3 位十六进制为 0，解出后写 Cookie 重请求），
 * 本适配器按挑战页模板通用求解并按 host 缓存 Cookie。
 * 列表 /category/<slug>/[n/]（默认 jrbl 今日爆料），搜索 /search/<kw>/[n/]，
 * 详情 /archives/<id>/；卡片 h2.post-card-title + loadBannerDirect 封面
 * （pic.ljsjlr.cn AES 加密图，CoverImage 已支持解密），正文 .post-content，
 * 正文图 img[data-xkrkllgl]（同加密图），视频 .dplayer data-config 的
 * video.url（hls.wobiuy.cn AES-128 HLS，auth_key 在 URL 内）。
 * 只接公开内容，登录/付费锁定抛 LOGIN_REQUIRED，不做任何绕过。
 */
class Baoliao51Adapter(override val manifest: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30000L // PoW 求解+页面两段（P2-31）
    // P1-9：PoW Cookie 按源共享走注入的 context，不再自建 client。
    override val context: SourceContext = SourceContexts.forManifest(
        manifest, SourceContext.Profile.POW)
    private val powCookies = ConcurrentHashMap<String, String>()

    override suspend fun categories(): List<Category> = CATEGORIES

    override suspend fun list(query: ListQuery): Page<Item> {
        val slug = query.categoryId?.takeIf { it.matches(Regex("[a-z0-9]+")) } ?: "jrbl"
        val path = if (query.page <= 1) "/category/$slug/"
        else "/category/$slug/${query.page}/"
        val html = fetch(path)
        val items = parseCards(html)
        return Page(items, hasMore = htmlHasNextPage(html, query.page, items.size >= 10))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8").replace("+", "%20")
        val path = if (query.page <= 1) "/search/$kw/" else "/search/$kw/${query.page}/"
        val html = fetch(path)
        val items = parseCards(html)
        return Page(items, hasMore = htmlHasNextPage(html, query.page, items.size >= 10))
    }

    private fun parseCards(html: String): List<Item> {
        val doc = Jsoup.parse(html)
        val seen = mutableSetOf<String>()
        return doc.select("article").mapNotNull { art ->
            if (art.hasClass("ad-item")) return@mapNotNull null
            val href = art.selectFirst("a[href]")?.attr("href") ?: return@mapNotNull null
            val id = Regex("""/archives/(\d+)/?""").find(href)?.groupValues?.get(1)
                ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = art.selectFirst("h2.post-card-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = Regex("""loadBannerDirect\('([^']+)'""")
                .find(art.html())?.groupValues?.get(1)
            Item(ItemRef(manifest.id, id), title, cover?.takeIf { it.startsWith("http") })
        }
    }

    private suspend fun detailHtml(id: String): String {
        if (!id.matches(Regex("""\d{1,12}"""))) {
            throw SourceException(SourceError.CONFIG, "51爆料文章 ID 无效")
        }
        return fetch("/archives/$id/")
    }

    private fun isLocked(html: String): Boolean = LOCK_MARKERS.any { html.contains(it) }

    private fun parseVideos(html: String): List<Pair<String, String>> =
        DPlayerExtractor.extractPairs(html) // P1-10 跨源提取器

    override suspend fun detail(ref: ItemRef): Detail {
        val html = detailHtml(ref.rawId)
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() } ?: ref.rawId
        val desc = doc.selectFirst("meta[property=og:description]")?.attr("content")
        val videos = parseVideos(html)
        if (videos.isEmpty() && isLocked(html)) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "该内容需登录/付费解锁")
        }
        // og:image 恒为 social.png 占位图；video.pic 实测为 null，封面取正文首图
        var cover = videos.firstOrNull()?.second ?: ""
        if (cover.isBlank()) {
            cover = doc.selectFirst(".post-content img[data-xkrkllgl]")
                ?.attr("data-xkrkllgl") ?: ""
        }
        val episodes = videos.mapIndexed { i, _ ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", (i + 1).toString()),
                if (videos.size > 1) "第${i + 1}段" else "播放", i)
        }
        return Detail(Item(ref, title, cover.takeIf { it.startsWith("http") }), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val html = detailHtml(episode.itemId)
        val videos = parseVideos(html)
        val idx = (episode.episodeId.toIntOrNull() ?: 1) - 1
        val url = videos.getOrNull(idx)?.first ?: run {
            if (isLocked(html)) {
                throw SourceException(SourceError.LOGIN_REQUIRED, "该内容需登录/付费解锁")
            }
            throw SourceException(SourceError.PARSE, "未解析到播放地址")
        }
        val referer = manifest.baseUrls.firstOrNull()?.trimEnd('/') + "/"
        return listOf(Stream(url, mapOf("Referer" to referer)))
    }

    /** 图文正文：.post-content 内 h/p/img 按文档序提取；跳广告槽/blockquote/播放器。 */
    override suspend fun article(ref: ItemRef): List<ContentBlock> {
        val html = detailHtml(ref.rawId)
        val doc = Jsoup.parse(html)
        val body = doc.selectFirst(".post-content[itemprop=articleBody]")
            ?: doc.selectFirst(".post-content")
            ?: throw SourceException(SourceError.PARSE, "未找到正文")
        val blocks = mutableListOf<ContentBlock>()
        val seenImg = mutableSetOf<String>()
        for (el in body.select("h1, h2, h3, h4, p, img")) {
            if (el.parents().any { it.hasClass("pgx-slot") || it.hasAttr("data-ssp-slot-id") ||
                    it.hasClass("dplayer") || it.hasClass("opt-video") ||
                    it.hasClass("article-ads-btn") || it.tagName() == "blockquote" ||
                    it.tagName() == "template" }) continue
            when (el.tagName()) {
                "h1", "h2", "h3", "h4" -> el.text().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Heading(it) }
                "p" -> el.ownText().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Paragraph(it) }
                "img" -> {
                    // 真图在 data-xkrkllgl（ljsjlr 加密图，CoverImage 已支持解密），src 是占位图
                    val url = listOf("data-xkrkllgl", "z-image-loader-url", "data-src",
                        "data-original", "src")
                        .firstNotNullOfOrNull { el.attr(it).takeIf { u -> u.startsWith("http") } }
                    if (url != null && seenImg.add(url)) blocks += ContentBlock.Image(url)
                }
            }
        }
        parseVideos(html).forEach { (url, pic) ->
            blocks += ContentBlock.Video(url, pic.takeIf { it.isNotBlank() })
        }
        if (blocks.isEmpty()) {
            if (isLocked(html)) {
                throw SourceException(SourceError.LOGIN_REQUIRED, "该内容需登录/付费解锁")
            }
            throw SourceException(SourceError.EMPTY, "正文为空")
        }
        return blocks
    }

    // ---- HTTP + PoW 挑战 ----

    private data class Resp(val code: Int, val body: String)

    private suspend fun fetch(path: String): String {
        var last: Exception? = null
        for (base in manifest.baseUrls) {
            try {
                return fetchFrom(base.trimEnd('/'), path)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is SourceException && !e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "无可用域名")
    }

    private suspend fun fetchFrom(base: String, path: String): String {
        var r = raw(base, path)
        if (isChallenge(r.body)) {
            val cookie = solvePow(r.body)
                ?: throw SourceException(SourceError.BLOCKED, "51爆料人机验证未通过，请稍后重试")
            powCookies[hostOf(base)] = cookie
            r = raw(base, path)
            if (isChallenge(r.body)) {
                throw SourceException(SourceError.BLOCKED, "51爆料人机验证未通过，请稍后重试")
            }
        }
        // 中转/跳转桩页不是内容页，视为该线路失效
        if (r.body.contains("document.write(Base64.decode") || r.body.length < 1000) {
            throw SourceException(SourceError.BLOCKED, "51爆料线路返回中转页 $base")
        }
        if (r.code !in 200..399) {
            throw SourceException(httpStatusError(r.code), "51爆料请求失败：${r.code} $base$path", httpStatus = r.code)
        }
        return r.body
    }

    private fun isChallenge(body: String): Boolean =
        body.contains("document.cookie") && body.contains("sha256") &&
            body.contains("var c=")

    private fun hostOf(base: String): String =
        base.removePrefix("https://").removePrefix("http://").substringBefore('/')

    /** 按挑战页模板通用求解：sha256("<c>:<n>") 前 diff 位十六进制为 0。 */
    private suspend fun solvePow(html: String): String? {
        val c = Regex("""var c="([^"]{1,64})"""").find(html)?.groupValues?.get(1)
            ?: return null
        val tmpl = Regex("""document\.cookie="([^";]{1,64})"\+n""")
            .find(html)?.groupValues?.get(1)?.takeIf { it.contains('=') } ?: return null
        val diff = Regex("""slice\(0,(\d+)\)==="0+"""")
            .find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 3
        if (diff !in 1..5) return null // 难度过高直接失败，不烧 CPU
        val n = withTimeoutOrNull(10_000) {
            withContext(Dispatchers.Default) {
                val md = MessageDigest.getInstance("SHA-256")
                var i = 0L
                while (i < (1L shl 26)) {
                    if (i % 8192L == 0L) coroutineContext.ensureActive()
                    val h = md.digest("$c:$i".toByteArray(Charsets.UTF_8))
                    var ok = true
                    for (k in 0 until diff) {
                        val nibble = if (k % 2 == 0) (h[k / 2].toInt() ushr 4) and 0xF
                            else h[k / 2].toInt() and 0xF
                        if (nibble != 0) { ok = false; break }
                    }
                    if (ok) return@withContext i
                    i++
                }
                null
            }
        } ?: return null
        return tmpl + n
    }

    private suspend fun raw(base: String, path: String): Resp = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(base + path)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Referer", "$base/")
            .apply { powCookies[hostOf(base)]?.let { header("Cookie", it) } }
            .build()
        try {
            val r = context.execute(request)
            Resp(r.status, r.body)
        } catch (e: IOException) {
            throw SourceException(SourceError.NETWORK, "51爆料网络错误 $base$path: ${e.message}", e)
        }
    }

    private companion object {
        const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
        val LOCK_MARKERS = listOf(
            "请登录后", "登录后查看", "登录后阅读", "会员专享", "付费阅读",
            "隐藏内容", "购买后查看", "开通会员后",
        )
        // 首页导航实测分类（slug -> 名称）
        val CATEGORIES = listOf(
            Category("jrbl", "今日爆料"), Category("bljp", "必撸精品"),
            Category("rmdg", "热搜爆料"), Category("rmdj", "AI短剧"),
            Category("xsxy", "校园爆料"), Category("hjll", "海角乱伦"),
            Category("mrds", "每日大赛"), Category("thjp", "探花精选"),
            Category("mxhl", "网红明星"), Category("fccg", "反差吃瓜"),
            Category("cgxw", "吃瓜猎奇"), Category("dmwm", "成人动漫"),
            Category("dyfjx", "混剪PMV"), Category("cztz", "寸止挑战"),
            Category("wmav", "无码AV"), Category("omjp", "欧美精品"),
            Category("yctg", "原创投稿"), Category("bkdg", "吃瓜榜单"),
        )
    }
}
