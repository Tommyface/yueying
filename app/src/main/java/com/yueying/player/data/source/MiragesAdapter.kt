package com.yueying.player.data.source

import com.yueying.player.domain.model.Capability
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
import org.jsoup.Jsoup
import java.net.URLEncoder

/** Mirages WordPress 站群：911爆料 / Mirages合集共用。 */
class MiragesAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private suspend fun fetch(path: String): String {
        var last: Exception? = null
        for (base in manifest.baseUrls) {
            try {
                return context.getOnce(base.trimEnd('/') + path).body
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is SourceException && !e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "无可用域名")
    }

    override suspend fun categories(): List<Category> = CATEGORIES

    override suspend fun list(query: ListQuery): Page<Item> {
        val slug = query.categoryId?.takeIf { it.matches(Regex("[a-z0-9-]+")) } ?: "jrgb"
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
        val covers = mutableMapOf<String, String>()
        Regex("""href="(?:https?://[^"]*)?/archives/(\d+)/?"[\s\S]{0,3400}?loadBannerDirect\('([^']+)'""")
            .findAll(html).forEach { covers[it.groupValues[1]] = it.groupValues[2] }
        val seen = mutableSetOf<String>()
        return doc.select("article").mapNotNull { art ->
            val url = art.selectFirst("[itemprop='url mainEntityOfPage']")
                ?.attr("content") ?: return@mapNotNull null
            val id = Regex("""/archives/(\d+)""").find(url)?.groupValues?.get(1)
                ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = art.selectFirst("[itemprop=headline]")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Item(ItemRef(manifest.id, id), title, covers[id]?.takeIf { it.startsWith("http") })
        }
    }

    private suspend fun detailHtml(id: String): String =
        runCatchingCancellable { fetch("/archives/$id/") }
            .getOrElse { fetch("/archives/$id.html") }

    private fun parseVideos(html: String): List<Pair<String, String>> =
        DPlayerExtractor.extractPairs(html) // P1-10 跨源提取器

    override suspend fun detail(ref: ItemRef): Detail {
        val html = detailHtml(ref.rawId)
        val doc = Jsoup.parse(html)
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf { it.isNotBlank() } ?: ref.rawId
        val desc = doc.selectFirst("meta[property=og:description]")?.attr("content")
        val videos = parseVideos(html)
        var cover = doc.selectFirst("meta[property=og:image]")?.attr("content") ?: ""
        if (cover.contains("social.png") || cover.contains("/usr/themes/") ||
            cover.contains("logo")) cover = ""
        if (cover.isBlank()) cover = videos.firstOrNull()?.second ?: ""
        val episodes = videos.mapIndexed { i, _ ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", (i + 1).toString()),
                if (videos.size > 1) "第${i + 1}段" else "播放", i)
        }
        return Detail(Item(ref, title, cover.takeIf { it.isNotBlank() }), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val videos = parseVideos(detailHtml(episode.itemId))
        val idx = (episode.episodeId.toIntOrNull() ?: 1) - 1
        val url = videos.getOrNull(idx)?.first
            ?: throw SourceException(SourceError.PARSE, "未解析到播放地址")
        val referer = manifest.baseUrls.firstOrNull()?.trimEnd('/') + "/"
        return listOf(Stream(url, mapOf("Referer" to referer)))
    }

    /** 图文正文：.post-content 内 p/h2/img 按文档序提取为块；跳广告槽/blockquote/dplayer。 */
    override suspend fun article(ref: ItemRef): List<ContentBlock> {
        val html = detailHtml(ref.rawId)
        val doc = Jsoup.parse(html)
        val body = doc.selectFirst(".post-content[itemprop=articleBody]")
            ?: doc.selectFirst(".post-content")
            ?: throw SourceException(SourceError.PARSE, "未找到正文")
        val blocks = mutableListOf<ContentBlock>()
        val seenImg = mutableSetOf<String>()
        for (el in body.select("h1, h2, h3, h4, p, img")) {
            // 跳过广告/导航/播放器容器内的元素
            if (el.parents().any { it.hasClass("pgx-slot") || it.hasAttr("data-ssp-slot-id") ||
                    it.hasClass("dplayer") || it.tagName() == "blockquote" ||
                    it.tagName() == "template" }) continue
            when (el.tagName()) {
                "h1", "h2", "h3", "h4" -> el.text().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Heading(it) }
                "p" -> el.ownText().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Paragraph(it) }
                "img" -> {
                    // 真图在 data-xkrkllgl（biacea 加密图，CoverImage 已支持解密），src 是占位图
                    val url = listOf("data-xkrkllgl", "data-src", "data-original", "src")
                        .firstNotNullOfOrNull { el.attr(it).takeIf { u -> u.startsWith("http") } }
                    if (url != null && seenImg.add(url)) blocks += ContentBlock.Image(url)
                }
            }
        }
        // 正文视频以 Video 块附在末尾（播放仍走详情选集）
        parseVideos(html).forEach { (url, pic) ->
            blocks += ContentBlock.Video(url, pic.takeIf { it.isNotBlank() })
        }
        if (blocks.isEmpty()) throw SourceException(SourceError.EMPTY, "正文为空")
        return blocks
    }

    companion object {
        // 2026-12-27 首页导航实测的公开分类（aidj 第 1/2 页卡片解析已验证）；
        // 不含「体育直播」「优先投放区」等非内容/广告入口。
        val CATEGORIES = listOf(
            Category("jrgb", "今日大瓜"), Category("aidj", "AI短剧"),
            Category("mrds", "每日大赛"), Category("ssdbl", "热点吃瓜"),
            Category("blqw", "猎奇吃瓜"), Category("hjsq", "海角社区"),
            Category("crfys", "午夜剧场"), Category("thjx", "探花经典"),
            Category("fljq", "福利视频"), Category("dmhv", "动漫天堂"),
            Category("crlz", "网黄专辑"), Category("bgzq", "反差爆料"),
            Category("tksm", "偷窥泄密"), Category("rmgb", "911独家爆料"),
            Category("xyss", "校园吃瓜"), Category("whbl", "网红黑料"),
            Category("zksr", "SM专区"), Category("slec", "影视床戏"),
            Category("sgpjs", "水果派解说"), Category("rlph", "黑料排行"),
            Category("mxhl", "明星吃瓜"), Category("kpzj", "看片专辑"),
            Category("ntll", "男男女女"),
        )
    }
}
