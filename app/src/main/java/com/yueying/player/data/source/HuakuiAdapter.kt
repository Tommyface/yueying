package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import org.jsoup.Jsoup

/** 花魁短剧（Next.js SSR）：首页卡片、/drama/<slug>/ 章节、章节页 videoUrl。 */
class HuakuiAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val searchLocalOnly = true // 首页本地过滤（P2-42）
    private val site = manifest.firstBase("https://huakui.net") // manifest 优先（P3-6）
    private val headers = mapOf("Referer" to "$site/")

    private suspend fun fetch(url: String) = context.get(url, headers).body

    private fun parseCards(html: String): List<Item> {
        // 封面在 RSC 数据里：slug ... "cover":"https://...jpg"
        val covers = mutableMapOf<String, String>()
        Regex("\\\\\"slug\\\\\":\\\\\"([A-Za-z0-9]{4,40})\\\\\"").findAll(html).forEach { m ->
            val seg = html.substring(m.range.last, minOf(html.length, m.range.last + 1200))
            Regex("\\\\\"cover\\\\\":\\\\\"(https?://[^\"\\\\]+)").find(seg)
                ?.let { covers[m.groupValues[1]] = it.groupValues[1] }
        }
        val doc = Jsoup.parse(html, site)
        val cards = doc.select("article.hk-drama-card").mapNotNull { card ->
            val a = card.selectFirst("a[href^=/drama/]") ?: return@mapNotNull null
            val slug = Regex("/drama/([A-Za-z0-9]{4,40})/").find(a.attr("href"))
                ?.groupValues?.get(1) ?: return@mapNotNull null
            val title = card.selectFirst("h3")?.text()?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val cover = covers[slug] ?: card.selectFirst("img")?.attr("abs:src")?.ifBlank { null }
            Item(ItemRef(manifest.id, slug), title, cover)
        }
        if (cards.isNotEmpty()) return cards.distinctBy { it.ref.rawId }
        // 兜底：任意 /drama/<slug>/ 链接
        return doc.select("a[href^=/drama/]").mapNotNull { a ->
            val slug = Regex("/drama/([A-Za-z0-9]{4,40})/?$").find(a.attr("href"))
                ?.groupValues?.get(1) ?: return@mapNotNull null
            val title = a.text().trim().ifBlank { null } ?: return@mapNotNull null
            Item(ItemRef(manifest.id, slug), title, null)
        }.distinctBy { it.ref.rawId }
    }

    // 2026-12-27 实测：题材分类 /dramas/<slug>/0/<page>/（0=全部状态），
    // /dramas/all/0/<page>/ 为全部；原实现只抓首页一页。锁定集仍在 resolve 报错。
    override suspend fun categories() = listOf(
        Category("all", "全部"), Category("gdhgdj", "后宫爽文"),
        Category("dsdjdj", "都市言情"), Category("xhxxdj", "修仙古装"),
        Category("hgyhju", "花魁原创"), Category("youxidongman", "游戏动漫"),
        Category("lmlldj", "家庭伦理"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf {
            it in setOf("all", "gdhgdj", "dsdjdj", "xhxxdj", "hgyhju",
                "youxidongman", "lmlldj")
        } ?: "all"
        val page = query.page.coerceAtLeast(1)
        val items = parseCards(fetch("$site/dramas/$cat/0/$page/"))
        return Page(items, items.isNotEmpty())
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val items = parseCards(fetch("$site/"))
            .filter { it.title.contains(query.keyword) }
        return Page(items, false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val html = fetch("$site/drama/${ref.rawId}/")
        val doc = Jsoup.parse(html, site)
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: ref.rawId
        val cover = Regex("""--cover:url\(&quot;([^&]+)&quot;\)""").find(html)
            ?.groupValues?.get(1)
        val desc = doc.selectFirst("[class*=description]")?.text()
        val seen = mutableSetOf<String>()
        val episodes = Regex("""href="/drama/[A-Za-z0-9]{4,40}/(\d{1,8})/"[^>]*>([\s\S]*?)</a>""")
            .findAll(html).mapNotNull { m ->
                val cid = m.groupValues[1]
                if (!seen.add(cid)) return@mapNotNull null
                val label = Jsoup.parse(m.groupValues[2]).text().trim()
                    .ifBlank { "第${seen.size}集" }
                Episode(EpisodeRef(manifest.id, ref.rawId, "1", cid), label, seen.size - 1)
            }.toList()
        return Detail(Item(ref, title, cover), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val pageUrl = "$site/drama/${episode.itemId}/${episode.episodeId}/"
        val html = fetch(pageUrl)
        if (html.contains("playback-player--locked") || html.contains("data-can-watch=\"0\"")) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "该集需要解锁或会员权限")
        }
        val plain = html.replace("\\\"", "\"").replace("\\/", "/")
            .replace("\\u0026", "&")
        Regex("""(?:https?://[^"'\s]+|v3/[^"'\s]+)\.m3u8\?id=\d+&t=\d+&ticket=[^"'\s]+""")
            .find(plain)?.value?.let { raw ->
                val url = if (raw.startsWith("http")) raw else "$site/h5/m3u8/$raw"
                return listOf(Stream(url, mapOf("Referer" to pageUrl)))
            }
        throw SourceException(SourceError.PARSE, "取不到播放地址")
    }
}
