package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * 橙果短剧：Nuxt SSR，payload 含 slug/title/cover，播放页直含 m3u8。封面 pic.ljsjlr.cn 为 AES 加密图（CoverImage 解密）。
 * 分类实测（2026-12-27 curl）：频道 /browse（全部）/yuanchuang（橙果原创）/aiduanju（AI短剧）
 * /manju（AI漫剧）/mogai（AI魔改），标签 /tag/{slug}（/tags 页共 15 个），
 * 分页统一 /{频道}/page-{n}、/tag/{slug}/page-{n}（?page= 实测被忽略）。
 * /feed（刷剧）、/wish（心愿榜）无 drama 卡片，不接入。只接公开内容。
 */
class ChengguoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    // 域名池优先 manifest（P3-6），实测可用域名排首位
    private val bases = (listOf("https://chengguodj.com") + manifest.baseUrls)
        .map { it.trim().trimEnd('/') }.distinct()
    private val base: String get() = bases.first()

    private suspend fun fetch(path: String): String {
        var last: Exception? = null
        for (b in bases) {
            try {
                return context.getOnce(b + path).body
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                if (e is SourceException && !e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "橙果全部域名不可用")
    }

    override suspend fun categories(): List<Category> = CATEGORIES

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "browse"
        val root = when {
            cat in CHANNELS -> "/$cat"
            cat.startsWith("tag:") -> {
                val slug = cat.removePrefix("tag:")
                if (!slug.matches(Regex("[a-z0-9-]{1,32}"))) {
                    throw SourceException(SourceError.CONFIG, "橙果分类无效")
                }
                "/tag/$slug"
            }
            else -> "/browse"
        }
        val page = query.page.coerceAtLeast(1)
        val html = fetch(if (page <= 1) root else "$root/page-$page")
        val items = parseCards(html)
        val maxPage = Regex("""${Regex.escape(root)}/page-(\d+)""").findAll(html)
            .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
        return Page(items, hasMore = if (maxPage != null) page < maxPage else items.size >= 12)
    }

    private companion object {
        val CHANNELS = setOf("browse", "yuanchuang", "aiduanju", "manju", "mogai")
        val CATEGORIES = listOf(
            Category("browse", "全部"),
            Category("yuanchuang", "橙果原创"),
            Category("aiduanju", "AI短剧"),
            Category("manju", "AI漫剧"),
            Category("mogai", "AI魔改"),
            Category("tag:dushi", "都市邻里"),
            Category("tag:tag-d2d363", "乱伦精选"),
            Category("tag:xuanhuan", "古装玄幻"),
            Category("tag:tianchong", "霸总激情"),
            Category("tag:tag", "甜宠恋爱"),
            Category("tag:nixi", "屌丝逆袭"),
            Category("tag:tag-06118f", "虐恋情深"),
            Category("tag:chuanyue", "穿越重生"),
            Category("tag:xuanyi", "惊悚悬疑"),
            Category("tag:zhanshen", "末世生存"),
            Category("tag:tag-c83717", "校园恋爱"),
            Category("tag:fuchou", "复仇翻盘"),
            Category("tag:tag-474939", "网红明星"),
            Category("tag:tag-88650e", "战神归来"),
            Category("tag:tag-120544", "天菜男同"),
        )
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        return Page(parseCards(fetch("/search?keyword=$kw")), hasMore = false)
    }

    private fun parseCards(html: String): List<Item> {
        val plain = html.replace("\\u002F", "/").replace("\\/", "/")
        val seen = mutableSetOf<String>()
        val items = mutableListOf<Item>()
        // Nuxt payload: "slug","title",{cover...},"https://pic.../x.jpg"
        Regex(""""([a-z]+-[a-z0-9-]+)","([^"]{1,80})",\{"url":\d+[^}]*\},"(https?://[^"]+)"""")
            .findAll(plain).forEach { m ->
                val slug = m.groupValues[1]
                if (seen.add(slug)) {
                    items += Item(ItemRef(manifest.id, slug), m.groupValues[2], m.groupValues[3])
                }
            }
        if (items.isNotEmpty()) return items
        val doc = Jsoup.parse(html, base)
        return doc.select("a[href^=/drama/]").mapNotNull { a ->
            val slug = a.attr("href").removePrefix("/drama/").trim('/')
            if (slug.isBlank() || !seen.add(slug)) return@mapNotNull null
            val img = a.selectFirst("img")
            val title = img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.text().trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = img?.attr("abs:src")?.takeIf { it.contains("/_img/") }
            Item(ItemRef(manifest.id, slug), title, cover)
        }
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val html = fetch("/drama/${ref.rawId}")
        val doc = Jsoup.parse(html, base)
        val title = doc.title().substringBefore("在线观看").trim()
            .ifBlank { ref.rawId }
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
        val cover = Regex("""https:\\?/\\?/pic\.ljsjlr\.cn[^"\\ ]+""").find(html)
            ?.value?.replace("\\/", "/")
        val eps = Regex("""/play/${Regex.escape(ref.rawId)}/(\d+)""").findAll(html)
            .map { it.groupValues[1].toInt() }.toSortedSet()
        val episodes = eps.mapIndexed { i, e ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", e.toString()), "第${e}集", i)
        }
        return Detail(Item(ref, title, cover), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val pageUrl = "$base/play/${episode.itemId}/${episode.episodeId}"
        val html = context.get(pageUrl).body
        val plain = html.replace("\\u0026", "&").replace("\\/", "/")
        val url = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""").find(plain)?.value
            ?: throw SourceException(SourceError.PARSE, "播放页未找到播放地址")
        return listOf(Stream(url, mapOf("Referer" to pageUrl)))
    }
}
