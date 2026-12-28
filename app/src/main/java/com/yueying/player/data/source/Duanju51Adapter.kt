package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import java.net.URLEncoder

/**
 * 51短剧：SSR 列表 + 按集取流接口。
 * 分类实测（2026-12-27 curl）：频道 /newest（全部上新）/recommend（推荐）/ranks/hot（排行榜，单页）
 * /ai-duanju /51-yuanchuang /ai-manju /ai-huanlian /ai-mogai，分页 /{频道}/{n}/；
 * 题材标签 /tag/{slug}/，分页 /tag/{slug}/page/{n}/。/topics、/chigua 主列表无卡片，不接入。
 * 频道页含 latest/hot/original/random 多面板，parseCards 只取激活面板/主列表容器，
 * 避免页首推荐条与隐藏面板混入。只接公开内容。
 */
class Duanju51Adapter(override val manifest: SourceManifest) : SourceAdapter {
    // 域名池优先 manifest（P3-6），实测可用域名排首位
    private val bases = (listOf("https://dq8n1stgzdrm7.cloudfront.net") + manifest.baseUrls)
        .map { it.trim().trimEnd('/') }.distinct()
    @Volatile private var base = bases.first()

    private suspend fun fetch(path: String): String {
        var last: Exception? = null
        for (b in (listOf(base) + bases).distinct()) {
            try {
                val body = context.getOnce(b + path).body
                base = b
                return body
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                if (e is SourceException && !e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "51短剧全部域名不可用")
    }
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun categories(): List<Category> = CATEGORIES

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "newest"
        val page = query.page.coerceAtLeast(1)
        if (cat == "ranks/hot" && page > 1) return Page(emptyList(), hasMore = false)
        val (root, path) = when {
            cat in CHANNELS -> "/$cat/" to if (page <= 1) "/$cat/" else "/$cat/$page/"
            cat.startsWith("tag:") -> {
                val slug = cat.removePrefix("tag:")
                if (!slug.matches(Regex("[a-z0-9-]{1,32}"))) {
                    throw SourceException(SourceError.CONFIG, "51短剧分类无效")
                }
                "/tag/$slug/" to if (page <= 1) "/tag/$slug/" else "/tag/$slug/page/$page/"
            }
            else -> "/newest/" to if (page <= 1) "/newest/" else "/newest/$page/"
        }
        val html = fetch(path)
        val items = parseCards(html)
        // 分页上限取本分类的页码链接（频道 /{slug}/{n}/、标签 /tag/{slug}/page/{n}/）
        val pagerRe = if (root.startsWith("/tag/")) {
            Regex("""${Regex.escape(root)}page/(\d+)/""")
        } else {
            Regex("""${Regex.escape(root)}(\d+)/""")
        }
        val maxPage = pagerRe.findAll(html)
            .mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()
        return Page(items, hasMore = if (maxPage != null) page < maxPage else false)
    }

    private companion object {
        val CHANNELS = setOf(
            "newest", "recommend", "ranks/hot", "ai-duanju", "51-yuanchuang",
            "ai-manju", "ai-huanlian", "ai-mogai",
        )
        val CATEGORIES = listOf(
            Category("newest", "全部上新"),
            Category("recommend", "推荐"),
            Category("ranks/hot", "排行榜"),
            Category("ai-duanju", "AI短剧"),
            Category("51-yuanchuang", "51原创"),
            Category("ai-manju", "AI漫剧"),
            Category("ai-huanlian", "AI换脸"),
            Category("ai-mogai", "AI魔改"),
            Category("tag:doushi", "都市"),
            Category("tag:gufeng", "古风"),
            Category("tag:xiandai", "现代"),
            Category("tag:xianxia", "仙侠"),
            Category("tag:xuanhuan", "玄幻"),
            Category("tag:qihuan", "奇幻"),
            Category("tag:zhichang", "职场"),
            Category("tag:xiaoyuan", "校园"),
            Category("tag:nixi", "逆袭"),
            Category("tag:zhongsheng", "重生"),
            Category("tag:xitong", "系统"),
            Category("tag:dananzhu", "大男主"),
            Category("tag:hougong", "后宫"),
            Category("tag:naodong", "脑洞"),
            Category("tag:fancha", "反差"),
            Category("tag:jinji", "禁忌"),
            Category("tag:lunli", "伦理"),
            Category("tag:chugui", "出轨"),
            Category("tag:shunv", "熟女"),
            Category("tag:yujie", "御姐"),
            Category("tag:shaofu", "少妇"),
            Category("tag:renqi", "人妻"),
            Category("tag:youhuo", "诱惑"),
            Category("tag:xinggan", "性感"),
            Category("tag:jiqing", "激情"),
            Category("tag:lieqi", "猎奇"),
            Category("tag:mingxing", "明星"),
            Category("tag:yinluan", "淫乱"),
            Category("tag:gaochao", "高潮"),
            Category("tag:yinqi", "淫妻"),
            Category("tag:lvmao", "绿帽"),
            Category("tag:muzi", "母子"),
            Category("tag:luanlun", "乱伦"),
            Category("tag:diaojiao", "调教"),
            Category("tag:baihu", "白虎"),
        )
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        return Page(parseCards(fetch("/search/?keyword=$kw")), hasMore = false)
    }

    private fun parseCards(html: String): List<Item> {
        val doc = Jsoup.parse(html, base)
        // 频道页多面板（latest/hot/original/random）+ 页首推荐条：只取激活面板/主列表
        val scope = doc.selectFirst(".hg-card-grid.is-active")
            ?: doc.selectFirst(".hg-list-page") ?: doc
        val seen = mutableSetOf<String>()
        return scope.select("a[href*=/video/]").mapNotNull { a ->
            val href = a.attr("href")
            val id = Regex("""/video/(\d+)/""").find(href)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val img = a.selectFirst("img[data-src]") ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = a.attr("title").ifBlank { img?.attr("alt") ?: "" }
                .ifBlank { a.text().trim() }.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            var cover = img?.attr("data-src") ?: ""
            if (cover.isBlank() || cover.contains("placeholder")) {
                cover = img?.attr("abs:src") ?: ""
            }
            Item(ItemRef(manifest.id, id), title, cover.takeIf { it.startsWith("http") })
        }
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val html = fetch("/video/${ref.rawId}/")
        val dataJson = Regex(
            """<script[^>]*id="videoInitialData"[^>]*>([\s\S]*?)</script>""")
            .find(html)?.groupValues?.get(1)?.trim()
        val data = dataJson?.let {
            runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull()
        }
        fun str(k: String) = data?.get(k)?.jsonPrimitive?.contentOrNull
        val title = str("title")?.takeIf { it.isNotBlank() } ?: "短剧${ref.rawId}"
        var cover = str("coverSrc") ?: str("posterSrc") ?: ""
        if (cover.startsWith("/")) cover = base + cover
        val eps = Regex("""data-ep-id="(\d+)"""").findAll(html)
            .map { it.groupValues[1].toInt() }.toSortedSet()
        if (eps.isEmpty()) {
            val total = str("episodeCount")?.toIntOrNull() ?: 0
            for (i in 1..total) eps.add(i)
        }
        val episodes = eps.mapIndexed { i, e ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", e.toString()), "第${e}集", i)
        }
        return Detail(Item(ref, title, cover.takeIf { it.isNotBlank() }),
            str("description"), listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val body = context.get(
            "$base/api/videos/${episode.itemId}/play?ep=${episode.episodeId}" +
                "&playback_shell=1&page_texts=0",
            mapOf("Referer" to "$base/video/${episode.itemId}/")).body
        val data = json.parseToJsonElement(body).jsonObject["data"] as? JsonObject
        val url = data?.get("video_url")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: data?.get("video_url_hevc")?.jsonPrimitive?.contentOrNull
            ?: throw SourceException(SourceError.PARSE, "未返回播放地址")
        return listOf(Stream(url, mapOf("Referer" to "$base/video/${episode.itemId}/")))
    }
}
