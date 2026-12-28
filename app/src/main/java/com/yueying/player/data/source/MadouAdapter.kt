package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import org.jsoup.Jsoup
import java.net.URLEncoder

/** 麻豆社（WordPress）：详情页 iframe → dash 播放页 var token + var m3u8。 */
class MadouAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val site = manifest.firstBase("https://madou.club") // manifest 优先（P3-6）
    private val headers = mapOf("Referer" to "$site/")

    private suspend fun fetch(url: String) = context.get(url, headers).body

    private fun parseCards(html: String): List<Item> {
        val doc = Jsoup.parse(html, site)
        return doc.select("article.excerpt, article").mapNotNull { card ->
            val a = card.selectFirst("a[href]") ?: return@mapNotNull null
            val url = a.absUrl("href").ifBlank { return@mapNotNull null }
            val title = card.selectFirst("h2")?.text()?.trim()
                ?.ifBlank { null }
                ?: card.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val img = card.selectFirst("img")
            val cover = img?.attr("abs:data-src")?.ifBlank { null }
                ?: img?.attr("abs:src")?.ifBlank { null }
            Item(ItemRef(manifest.id, url), title, cover)
        }.distinctBy { it.ref.rawId }
    }

    override suspend fun categories() = CATEGORIES

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { id -> CATEGORIES.any { it.id == id } } ?: "all"
        val page = query.page.coerceAtLeast(1)
        val url = when {
            cat == "all" -> if (page <= 1) "$site/" else "$site/page/$page"
            page <= 1 -> "$site/category/${URLEncoder.encode(cat, "UTF-8")}"
            else -> "$site/category/${URLEncoder.encode(cat, "UTF-8")}/page/$page"
        }
        val html = fetch(url)
        val items = parseCards(html)
        return Page(items, htmlHasNextPage(html, page, items.size >= 10))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val url = "$site/page/${query.page}/?s=" + URLEncoder.encode(query.keyword, "UTF-8")
        val html = fetch(url)
        val items = parseCards(html)
        return Page(items, htmlHasNextPage(html, query.page, items.size >= 10))
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val html = fetch(ref.rawId)
        val doc = Jsoup.parse(html, site)
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.title().substringBefore("-").trim()
        val cover = doc.selectFirst("img[src*=covers], img[src*=uploads]")
            ?.attr("abs:src")?.ifBlank { null }
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
        val ep = Episode(EpisodeRef(manifest.id, ref.rawId, "1", ref.rawId), "播放", 0)
        return Detail(Item(ref, title, cover), desc, listOf(PlayLine("1", "默认线路", listOf(ep))))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val html = fetch(episode.itemId)
        val embed = IframeExtractor.iframeUrl(html, episode.itemId)
            ?.takeIf { it.startsWith("http") }
            ?: throw SourceException(SourceError.NOT_FOUND, "未找到播放框")
        val player = fetch(embed)
        val token = Regex("""var token = "([^"]*)"""").find(player)?.groupValues?.get(1)
        val path = Regex("""var m3u8 = ['"]([^'"]*)['"]""").find(player)?.groupValues?.get(1)
            ?: throw SourceException(SourceError.PARSE, "播放参数缺失")
        val origin = embed.substring(0, embed.indexOf("/", embed.indexOf("://") + 3))
        var url = if (path.startsWith("http")) path else origin + "/" + path.trimStart('/')
        if (!token.isNullOrBlank()) url += (if ("?" in url) "&" else "?") + "token=$token"
        return listOf(Stream(url, mapOf("Referer" to "$origin/")))
    }

    /**
     * 图文：实测详情 .article-content 只有播放 iframe，无正文段落/图。
     * 提取正文内 p/h/img（若有）+ 标签 + 封面大图 + 相关推荐大图作图集。
     * 封面 -240x180 缩略图去掉尺寸后缀即原图（实测 200 jpeg）。
     */
    override suspend fun article(ref: ItemRef): List<ContentBlock> {
        val doc = Jsoup.parse(fetch(ref.rawId), site)
        val blocks = mutableListOf<ContentBlock>()
        val seenImg = mutableSetOf<String>()
        fun fullSize(u: String) = u.replace(Regex("-\\d+x\\d+(?=\\.jpg)"), "")
        fun addImg(u: String?) {
            val url = u?.takeIf { it.startsWith("http") }?.let { fullSize(it) } ?: return
            if ("showcase/img" in url || "logo" in url) return
            if (seenImg.add(url)) blocks += ContentBlock.Image(url)
        }
        doc.selectFirst(".article-content")?.select("h1, h2, h3, h4, p, img")?.forEach { el ->
            when (el.tagName()) {
                "h1", "h2", "h3", "h4" -> el.text().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Heading(it) }
                "p" -> el.ownText().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Paragraph(it) }
                "img" -> addImg(el.attr("abs:data-src").ifBlank { el.attr("abs:src") })
            }
        }
        val tags = doc.select(".article-tags a").map { it.text().trim() }.filter { it.isNotBlank() }
        if (tags.isNotEmpty()) blocks += ContentBlock.Paragraph("标签：" + tags.joinToString(" / "))
        // 本作封面（详情页 covers 图）+ 相关推荐图，组成可浏览图集
        doc.select("img[src*=covers], img[data-src*=covers]").forEach { img ->
            addImg(img.attr("abs:data-src").ifBlank { img.attr("abs:src") })
        }
        if (blocks.none { it is ContentBlock.Image } && blocks.isEmpty())
            throw SourceException(SourceError.EMPTY, "图文为空")
        return blocks
    }

    companion object {
        // 2026-12-27 首页导航实测的 WordPress 分类（厂牌/系列），分类页与
        // /category/<slug>/page/<n> 分页卡片解析已验证（HongKongDoll、麻豆传媒）。
        val CATEGORIES = listOf(
            Category("all", "全部"), Category("麻豆传媒", "麻豆传媒"),
            Category("麻豆番外篇", "麻豆番外篇"), Category("麻豆花絮", "麻豆花絮"),
            Category("hongkongdoll", "HongKongDoll"),
            Category("psychoporntw", "PsychopornTW"),
            Category("91制片厂", "91制片厂"), Category("果冻传媒", "果冻传媒"),
            Category("蜜桃影像", "蜜桃影像"), Category("天美传媒", "天美传媒"),
            Category("皇家华人", "皇家华人"), Category("兔子先生", "兔子先生"),
            Category("星空无限传媒", "星空无限传媒"), Category("爱豆", "爱豆"),
            Category("麻豆导演系列", "麻豆导演系列"), Category("大象传媒", "大象传媒"),
            Category("猫爪影像", "猫爪影像"), Category("精东影业", "精东影业"),
            Category("杏吧", "杏吧"), Category("乐播传媒", "乐播传媒"),
            Category("草莓", "草莓"), Category("抖阴", "抖阴"),
            Category("SA国际传媒", "SA国际传媒"),
            Category("起点传媒-性视界传媒", "起点传媒/性视界传媒"),
            Category("大鸟十八", "大鸟十八"),
        )
    }
}
