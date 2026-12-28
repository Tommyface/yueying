package com.yueying.player.data.source

import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.ContentType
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
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * RSS/Atom 模板源（P2-21）：`adapter: "template:rss"`，新源只在
 * sources.json 加一条清单 + options，不写代码。配置说明与示例见
 * docs/ADAPTER_TEMPLATES.md。
 *
 * 形态：feed 条目即列表；带视频/音频 enclosure（或 media:content）
 * 的条目是 VIDEO，详情出一集直链、resolve 直接回该直链；其余条目
 * 是 ARTICLE，正文走 article()（content:encoded / Atom content /
 * description 的 HTML 转结构化块）。搜索为 feed 内本地过滤
 * （[searchLocalOnly]，UI 标注本地匹配）；分类来自 options 配置的
 * 多 feed 或条目自带 category。
 *
 * options（sources.json 的 options 均为字符串）：
 * - feedPath：feed 路径（默认 /feed），与 baseUrls 逐个拼镜像；
 * - feedUrl：feed 绝对地址（优先于 feedPath，只用这一条）；
 * - pagePath：分页路径模板含 {page}（如 /feed?paged={page}），
 *   不配则单页（page>1 返回空）；
 * - categories：`名称:路径;名称2:路径2` 多 feed 分类；
 * - itemType：auto（默认，按 enclosure 判定）/ video / article；
 * - headers：`K:V;K2:V2` 附加请求头（如 Referer）。
 */
class RssAdapter(override val manifest: SourceManifest) : SourceAdapter {

    private val options: Map<String, String> = manifest.options
    private val headers: Map<String, String> = parseHeaders(options["headers"])
    private val feedPath: String = options["feedPath"]?.takeIf {
        it.isNotBlank()
    } ?: "/feed"
    private val feedUrl: String? = options["feedUrl"]?.takeIf {
        it.startsWith("http")
    }
    private val pagePath: String? = options["pagePath"]?.takeIf {
        it.contains("{page}")
    }
    private val forcedType: ContentType? = when (options["itemType"]) {
        "video" -> ContentType.VIDEO
        "article" -> ContentType.ARTICLE
        else -> null
    }
    /** options 配置的多 feed 分类：(分类 id, 名称, 路径)。 */
    private val configuredCategories: List<Triple<String, String, String>> =
        options["categories"]?.split(';')?.mapNotNull { part ->
            val name = part.substringBefore(':', "").trim()
            val path = part.substringAfter(':', "").trim()
            if (name.isEmpty() || path.isEmpty()) null
            else Triple("feed:$path", name, path)
        } ?: emptyList()

    override val searchLocalOnly: Boolean get() = true

    /** feed 解析缓存：详情/正文/搜索复用最近一次列表的解析结果。 */
    @Volatile private var cachedFeed: Pair<String, FeedData>? = null
    private val categoryCache = CategoryCache()

    data class FeedEntry(
        val id: String,
        val title: String,
        val link: String?,
        val coverUrl: String?,
        val summary: String?,
        val contentHtml: String?,
        val publishedAt: Long?,
        val categories: List<String>,
        val mediaUrl: String?,
    )

    data class FeedData(val title: String?, val entries: List<FeedEntry>)

    private fun entryType(entry: FeedEntry): ContentType =
        forcedType ?: if (entry.mediaUrl != null) {
            ContentType.VIDEO
        } else {
            ContentType.ARTICLE
        }

    private fun FeedEntry.toItem(): Item = Item(
        ref = ItemRef(manifest.id, id),
        title = title,
        coverUrl = coverUrl,
        type = entryType(this),
        subtitle = categories.firstOrNull(),
        updatedAt = publishedAt,
    )

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val configured = configuredCategories.map { Category(it.first, it.second) }
        if (configured.isNotEmpty()) {
            categoryCache.put(configured, complete = true)
            return configured
        }
        // 无配置分类时从条目 category 归纳；抓取失败回退「全部」且不缓存
        val fromFeed = runCatchingCancellable {
            fetchFeed(feedPath, page = 1).entries
                .flatMap { it.categories }.distinct()
                .map { Category("cat:$it", it) }
        }.getOrNull()
        val result = listOf(Category("", "全部")) + (fromFeed ?: emptyList())
        categoryCache.put(result, complete = fromFeed != null)
        return result
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val catId = query.categoryId.orEmpty()
        val configured = configuredCategories.firstOrNull { it.first == catId }
        // 分页只对默认 feed 生效（pagePath 模板）；配置分类 feed 单页
        if (query.page > 1 && (pagePath == null || configured != null)) {
            return Page(emptyList(), hasMore = false)
        }
        val path = when {
            configured != null -> configured.third
            query.page > 1 && pagePath != null ->
                pagePath.replace("{page}", query.page.toString())
            else -> feedPath
        }
        val feed = fetchFeed(path, query.page)
        val entries = if (catId.startsWith("cat:")) {
            feed.entries.filter { catId.removePrefix("cat:") in it.categories }
        } else {
            feed.entries
        }
        return Page(
            entries.map { it.toItem() }.dedupedItems(),
            hasMore = pagePath != null && configured == null &&
                entries.isNotEmpty(),
        )
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        // feed 无站内搜索：本地过滤标题/摘要（searchLocalOnly 已声明）
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return Page(emptyList(), hasMore = false)
        val feed = fetchFeed(feedPath, page = 1)
        val hits = feed.entries.filter {
            it.title.contains(kw, ignoreCase = true) ||
                (it.summary?.contains(kw, ignoreCase = true) == true)
        }
        return Page(hits.map { it.toItem() }.dedupedItems(), hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val entry = findEntry(ref.rawId)
            ?: throw SourceException(SourceError.NOT_FOUND, "feed 中无此条目")
        val item = entry.toItem()
        val lines = if (item.type == ContentType.VIDEO &&
            entry.mediaUrl != null
        ) {
            listOf(PlayLine("0", "播放", listOf(
                Episode(
                    EpisodeRef(manifest.id, ref.rawId, "0", entry.mediaUrl),
                    "播放", 0,
                ),
            )))
        } else {
            emptyList()
        }
        return Detail(item, entry.summary?.let { stripHtml(it) }, lines)
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        // episodeId 即 enclosure 直链（detail 写入）；非直链时回 feed 查
        val url = if (episode.episodeId.startsWith("http")) {
            episode.episodeId
        } else {
            findEntry(episode.itemId)?.mediaUrl
                ?: throw SourceException(SourceError.PARSE, "条目无媒体直链")
        }
        val referer = manifest.baseUrls.firstOrNull()
        return listOf(Stream(url,
            if (referer != null) mapOf("Referer" to "$referer/") else emptyMap()))
    }

    override suspend fun article(ref: ItemRef): List<ContentBlock> {
        val entry = findEntry(ref.rawId)
            ?: throw SourceException(SourceError.NOT_FOUND, "feed 中无此条目")
        val blocks = withContext(Dispatchers.Default) {
            htmlToBlocks(entry.contentHtml ?: entry.summary.orEmpty(),
                manifest.baseUrls.firstOrNull().orEmpty())
        }
        if (blocks.isEmpty()) {
            throw SourceException(SourceError.EMPTY, "条目无正文")
        }
        return blocks
    }

    // ---- 内部 ----

    private suspend fun findEntry(rawId: String): FeedEntry? {
        cachedFeed?.second?.entries?.firstOrNull { it.id == rawId }
            ?.let { return it }
        // 缓存未命中（冷启动直达详情/收藏）：重抓默认 feed 与配置分类
        val paths = listOf(feedPath) + configuredCategories.map { it.third }
        for (path in paths.distinct()) {
            val feed = runCatchingCancellable { fetchFeed(path, page = 1) }
                .getOrNull() ?: continue
            feed.entries.firstOrNull { it.id == rawId }?.let { return it }
        }
        return null
    }

    private suspend fun fetchFeed(path: String, page: Int): FeedData {
        val urls = when {
            feedUrl != null && path == feedPath -> listOf(feedUrl)
            path.startsWith("http") -> listOf(path)
            else -> manifest.basePool().map {
                it + "/" + path.trimStart('/')
            }
        }
        if (urls.isEmpty()) {
            throw SourceException(SourceError.CONFIG, "RSS 源缺少 baseUrls/feedUrl")
        }
        var last: Exception? = null
        for (url in urls) {
            try {
                val body = context.getOnce(url, headers).body
                val feed = withContext(Dispatchers.Default) {
                    parseFeed(body, url)
                }
                if (feed.entries.isEmpty()) {
                    throw SourceException(SourceError.PARSE,
                        "feed 解析为空（非 RSS/Atom？）")
                }
                if (page == 1) cachedFeed = url to feed
                return feed
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "无可用域名")
    }

    companion object {
        /** `K:V;K2:V2` 请求头解析（JsonApi 模板共用同一格式）。 */
        fun parseHeaders(raw: String?): Map<String, String> =
            raw?.split(';')?.mapNotNull { part ->
                val k = part.substringBefore(':', "").trim()
                val v = part.substringAfter(':', "").trim()
                if (k.isEmpty() || v.isEmpty()) null else k to v
            }?.toMap() ?: emptyMap()

        /**
         * RSS 2.0 / Atom / RDF 纯解析（单测与样本入口）：Jsoup XML
         * 模式保留命名空间标签名（media:content、content:encoded），
         * 按标签名直查，不依赖 CSS 命名空间语法。
         */
        fun parseFeed(xml: String, feedUrl: String): FeedData {
            val doc = Jsoup.parse(xml, feedUrl, Parser.xmlParser())
            val channel = doc.getElementsByTag("channel").firstOrNull()
                ?: doc.getElementsByTag("feed").firstOrNull()
            val feedTitle = channel?.let { childText(it, "title") }
            val entryEls = doc.getElementsByTag("item").ifEmpty {
                doc.getElementsByTag("entry")
            }
            val entries = entryEls.mapNotNull { el ->
                val title = childText(el, "title")?.let { stripHtml(it) }
                    ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val link = childText(el, "link")
                    ?: childElements(el, "link").firstOrNull {
                        it.attr("rel").let { r -> r.isEmpty() || r == "alternate" }
                    }?.attr("href")?.takeIf { it.isNotBlank() }
                val guid = childText(el, "guid", "id")
                val id = (guid ?: link ?: title).trim().take(512)
                val contentHtml = childText(el,
                    "content:encoded", "content")
                val summary = childText(el, "description", "summary")
                val mediaUrl = mediaUrlOf(el, feedUrl)
                FeedEntry(
                    id = id,
                    title = title,
                    link = link?.let { FieldTransforms.absUrl(it, feedUrl) },
                    coverUrl = coverOf(el, contentHtml, feedUrl),
                    summary = summary,
                    contentHtml = contentHtml,
                    publishedAt = parseDate(childText(el,
                        "pubDate", "published", "updated", "dc:date")),
                    categories = childElements(el, "category")
                        .mapNotNull {
                            (it.text().trim().ifBlank { it.attr("term") })
                                .takeIf { c -> c.isNotBlank() }
                        }.distinct(),
                    mediaUrl = mediaUrl,
                )
            }
            return FeedData(feedTitle, entries)
        }

        private fun childElements(el: Element, tag: String): List<Element> =
            el.children().filter { it.tagName().equals(tag, ignoreCase = true) }

        private fun childText(el: Element, vararg tags: String): String? {
            for (tag in tags) {
                val node = childElements(el, tag).firstOrNull() ?: continue
                // 正文三种形态：CDATA 原始 HTML（data）、转义 HTML
                // （text 还原）、Atom xhtml 嵌套元素（html 序列化）
                val text = when {
                    node.data().isNotBlank() -> node.data().trim()
                    node.children().isNotEmpty() -> node.html().trim()
                    else -> node.text().trim()
                }
                if (text.isNotBlank()) return text
            }
            return null
        }

        private fun mediaUrlOf(el: Element, feedUrl: String): String? {
            val candidates = mutableListOf<Pair<String, String>>()
            childElements(el, "enclosure").forEach {
                candidates += it.attr("url") to it.attr("type")
            }
            el.getAllElements()
                .filter { it.tagName().equals("media:content", true) }
                .forEach {
                    candidates += it.attr("url") to
                        (it.attr("type") + " " + it.attr("medium"))
                }
            return candidates.firstNotNullOfOrNull { (url, type) ->
                val u = url.trim()
                val isMedia = type.contains("video") ||
                    type.contains("audio") ||
                    Regex("""\.(mp4|m3u8|mov|mp3|m4a)(\?|$)""",
                        RegexOption.IGNORE_CASE).containsMatchIn(u)
                if (u.isNotBlank() && isMedia) {
                    FieldTransforms.absUrl(u, feedUrl)
                } else {
                    null
                }
            }
        }

        private fun coverOf(
            el: Element,
            contentHtml: String?,
            feedUrl: String,
        ): String? {
            val fromTags = el.getAllElements().firstNotNullOfOrNull { node ->
                when (node.tagName().lowercase()) {
                    "media:thumbnail", "itunes:image" ->
                        node.attr("url").ifBlank { node.attr("href") }
                    "media:content" ->
                        if (node.attr("medium") == "image" ||
                            node.attr("type").startsWith("image")
                        ) node.attr("url") else null
                    "enclosure" ->
                        if (node.attr("type").startsWith("image")) {
                            node.attr("url")
                        } else {
                            null
                        }
                    else -> null
                }?.trim()?.takeIf { it.isNotBlank() }
            }
            val raw = fromTags ?: contentHtml?.let {
                Jsoup.parse(it).selectFirst("img[src]")?.attr("src")
            }
            return raw?.let { FieldTransforms.absUrl(it, feedUrl) }
        }

        /** RFC 1123（RSS pubDate）/ ISO 8601（Atom、dc:date）→ epoch ms。 */
        fun parseDate(raw: String?): Long? {
            val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching {
                ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli()
            }.getOrNull() ?: runCatching {
                OffsetDateTime.parse(s).toInstant().toEpochMilli()
            }.getOrNull() ?: runCatching {
                Instant.parse(s).toEpochMilli()
            }.getOrNull()
        }

        fun stripHtml(html: String): String =
            Jsoup.parse(html).text().trim()

        /** 正文 HTML → 结构化块（标题/段落/图片/视频），阅读器原生渲染。 */
        fun htmlToBlocks(html: String, baseUrl: String): List<ContentBlock> {
            if (html.isBlank()) return emptyList()
            val doc = Jsoup.parse(html, baseUrl)
            val blocks = mutableListOf<ContentBlock>()
            fun addText(text: String, heading: Boolean = false) {
                val t = text.trim()
                if (t.isEmpty()) return
                blocks += if (heading) {
                    ContentBlock.Heading(t)
                } else {
                    ContentBlock.Paragraph(t)
                }
            }
            // 只走块级元素，避免嵌套 div/p 重复计入
            val blockTags = setOf(
                "p", "h1", "h2", "h3", "h4", "h5", "h6",
                "blockquote", "li", "pre",
            )
            doc.body().getAllElements().forEach { el ->
                when {
                    el.tagName() == "img" -> {
                        val src = el.attr("src").ifBlank {
                            el.attr("data-src")
                        }
                        if (src.isNotBlank()) {
                            blocks += ContentBlock.Image(
                                FieldTransforms.absUrl(src, baseUrl))
                        }
                    }
                    el.tagName() == "video" -> {
                        val src = el.attr("src").ifBlank {
                            el.selectFirst("source[src]")?.attr("src")
                                .orEmpty()
                        }
                        if (src.isNotBlank()) {
                            blocks += ContentBlock.Video(
                                FieldTransforms.absUrl(src, baseUrl),
                                el.attr("poster").takeIf { it.isNotBlank() }
                                    ?.let {
                                        FieldTransforms.absUrl(it, baseUrl)
                                    },
                            )
                        }
                    }
                    el.tagName() in blockTags &&
                        el.parents().none { it.tagName() in blockTags } ->
                        addText(el.text(),
                            heading = el.tagName().startsWith("h"))
                }
            }
            if (blocks.isEmpty()) addText(doc.body().text())
            return blocks
        }
    }
}
