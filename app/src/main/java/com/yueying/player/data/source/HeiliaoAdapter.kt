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
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * 黑料不打烊：Typecho + Mirages 主题图文站（与 911爆料同模板、URL 形态不同）。
 * 列表 /category/<slug>/[n/]，搜索 /search/<kw>/[n/]，详情 /archives/<id>.html；
 * 正文 .post-content，图片在 img[z-image-loader-url]（pic.biacea.cn AES 加密图，
 * CoverImage 已支持解密），视频在 .dplayer 的 data-config JSON 的 video.url
 * （同 JSON 内 video_ads_url 等为广告流，必须忽略）。只接公开内容，
 * 登录/付费锁定内容抛 LOGIN_REQUIRED，不做任何绕过。
 */
class HeiliaoAdapter(override val manifest: SourceManifest) : SourceAdapter {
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
        val slug = query.categoryId?.takeIf { it.matches(Regex("[a-z0-9]+")) } ?: "24hcg"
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
            val url = art.selectFirst("[itemprop='url mainEntityOfPage']")
                ?.attr("content") ?: return@mapNotNull null
            val id = Regex("""/archives/(\d+)\.html""").find(url)?.groupValues?.get(1)
                ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = art.selectFirst("[itemprop=headline]")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = art.selectFirst("img[z-image-loader-url]")?.attr("z-image-loader-url")
                ?: art.selectFirst("meta[itemprop=image]")?.attr("content")
            Item(ItemRef(manifest.id, id), title, cover?.takeIf { it.startsWith("http") })
        }
    }

    private suspend fun detailHtml(id: String): String = fetch("/archives/$id.html")

    /** 锁定标记：命中且无公开视频/正文时按登录锁定处理。 */
    private fun isLocked(html: String): Boolean =
        LOCK_MARKERS.any { html.contains(it) }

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
        // og:image 恒为站点 social.png 占位图，封面取视频 pic，次取正文首图
        var cover = videos.firstOrNull()?.second ?: ""
        if (cover.isBlank()) {
            cover = doc.selectFirst(".post-content img[z-image-loader-url]")
                ?.attr("z-image-loader-url") ?: ""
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

    /** 图文正文：.post-content 内 h/p/img 按文档序提取；跳广告槽/blockquote/播放器 UI。 */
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
                    // 真图在 z-image-loader-url（biacea 加密图，CoverImage 已支持解密）
                    val url = listOf("z-image-loader-url", "data-xkrkllgl", "data-src",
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

    private companion object {
        val LOCK_MARKERS = listOf(
            "请登录后", "登录后查看", "登录后阅读", "会员专享", "付费阅读",
            "隐藏内容", "购买后查看", "开通会员后",
        )
        // 首页导航实测分类（slug -> 名称）
        val CATEGORIES = listOf(
            Category("24hcg", "今日看料"), Category("mrrg", "每日热瓜"),
            Category("rgtj", "热门吃瓜"), Category("hlda", "黑料大事"),
            Category("whhl", "网红吃瓜"), Category("mxbg", "明星吃瓜"),
            Category("xyrg", "学院热瓜"), Category("fcns", "反差女神"),
            Category("mrds", "每日大赛"), Category("hlzt", "黑料杂谈"),
            Category("thdq", "探花大全"), Category("whzj", "网黄专辑"),
            Category("lydt", "撸友看片"), Category("avjs", "av解说"),
            Category("swdj", "成人短剧"), Category("mrst", "禁播动漫"),
            Category("qgzq", "原创投稿"), Category("gcmw", "官场秘闻"),
            Category("llsq", "海角乱伦"), Category("chjlb", "偷拍盗摄"),
            Category("wyxs", "性爱技巧"), Category("youxuan", "优选投放"),
        )
    }
}
