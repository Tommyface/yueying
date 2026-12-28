package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URLEncoder

/**
 * 黄桃短剧（aihuangdou.com）：SSR 列表/搜索/详情 + POST 取流接口。
 * 与 WeftLite 黄豆（huangdou，AES-256 加密 API）不是同一站、不同协议。
 * 封面 pic.bnghgs.cn 为 AES 加密图，CoverImage 现有 bnghgs 分支可解。
 * 取流：POST /api/videos/{id}/episodes/{n}/playback {}，
 * 返回 streams.main/hevc 与 cdn 鉴权头（authKey/authValue/x-cdn-app）。
 *
 * 官网导航分类实测（2026-12-27 curl）：
 * 首页 /（31 张 drama-card，无分页）；AI短剧 /ai-duanju/、AI漫剧 /ai-manju/
 * （22 张/页，/n/ 分页）；成人小说 /novels/（novel-card 12/页，/n/ 分页，
 * 详情 /novel/{id}/ 目录 + /novel/{id}/{章}/ 正文 .reader-content，公开可读）；
 * 专题 /topics/（topic-card 12+4，聚合页，详情 /topic/{slug}/ 为 drama 列表）；
 * 短剧社区 /posts/（post-card 12/页，/posts/page/n/ 分页，
 * 详情 /posts/{id}/ 正文 .article-body，内嵌 post-video-player 为 JS 播放器占位）；
 * 排行榜 /rankings/（热播榜，另有 /rankings/week/ 精选榜、/rankings/rising/ 潜力榜，
 * 各 51 条 rank 列表、无分页，/rankings/2/ 实测 404）；
 * 热门标签 /tags/（聚合页：热门 pill 10 + 五个榜单共 74 个标签，
 * 详情 /tag/{slug}/ 为 drama 列表，/n/ 分页）；
 * 回家的路 /go-home/ 为官方地址发布页（外链镜像站），ThePornDude 为站外链接，
 * 两者均不接入。只接公开内容，锁定章节/内容抛 LOGIN_REQUIRED，不做绕过。
 *
 * 专题/标签以子分类展开（topic:{slug} / tag:{slug}，categories() 动态抓取、
 * 失败时只回基础分类）；list() 亦支持 "topics"/"tags" 聚合卡片。
 * 小说/社区条目 rawId 带 novel:/post: 前缀，detail() 出简介、article() 出正文；
 * 本适配器自带 ARTICLE 能力声明（注册表未给本源加），副作用是列表卡片
 * 会统一带「图文」角标（MainActivity 按能力而非条目类型打标）。
 */
class AihuangdouAdapter(manifestIn: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30_000L // 分类多页/取流多段（P2-31）
    override val manifest: SourceManifest =
        manifestIn.copy(capabilities = manifestIn.capabilities + Capability.ARTICLE)
    private val base = manifest.baseUrls.firstOrNull()?.trimEnd('/')
        ?: "https://aihuangdou.com"
    private val json = Json { ignoreUnknownKeys = true }

    private val categoryCache = CategoryCache() // 只缓存成功+TTL（P2-39）

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val result = BASE_CATEGORIES.toMutableList()
        // 专题子分类：/topics/ 共 2 页（rel=next 串联），抓取失败不影响基础分类
        runCatchingCancellable {
            var path: String? = "/topics/"
            var guard = 0
            while (path != null && guard++ < 4) {
                val doc = Jsoup.parse(context.get(base + path).body, base)
                parseTopics(doc).forEach { item ->
                    val slug = item.ref.rawId.removePrefix("topic:")
                    val name = item.title.removeSuffix("短剧专辑")
                        .removeSuffix("精选专辑").ifBlank { item.title }
                    result += Category("topic:$slug", "专题·$name")
                }
                path = doc.selectFirst("a[rel=next]")?.attr("href")
                    ?.takeIf { it.startsWith("/") }
            }
        }
        // 热门标签子分类：只取热门 pill（10 个）；其余标签 list("tag:{slug}") 仍可达
        runCatchingCancellable {
            val doc = Jsoup.parse(context.get("$base/tags/").body, base)
            doc.select("a.tag-pill.hot[href^=/tag/]").forEach { a ->
                val slug = TAG_SLUG_RE.find(a.attr("href"))?.groupValues?.get(1)
                    ?: return@forEach
                val name = a.text().trim().takeIf { it.isNotBlank() } ?: return@forEach
                result += Category("tag:$slug", "标签·$name")
            }
        }
        val distinct = result.distinctBy { it.id }
        // 动态子分类抓取失败时不缓存，下次进入本源可重试
        categoryCache.put(distinct, complete = distinct.size > BASE_CATEGORIES.size)
        return distinct
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val page = query.page.coerceAtLeast(1)
        val cate = query.categoryId?.takeIf { it.isNotBlank() } ?: "home"
        return when {
            cate == "home" -> {
                if (page > 1) return Page(emptyList(), hasMore = false)
                val doc = fetchDoc("/")
                Page(parseCards(doc), hasMore = false)
            }
            cate in DRAMA_CHANNELS -> {
                val doc = fetchDoc(pagedPath("/$cate/", page))
                Page(parseCards(doc), hasMore = hasNext(doc))
            }
            cate == "novels" -> {
                val doc = fetchDoc(pagedPath("/novels/", page))
                Page(parseNovels(doc), hasMore = hasNext(doc))
            }
            cate == "posts" -> {
                val path = if (page <= 1) "/posts/" else "/posts/page/$page/"
                val doc = fetchDoc(path)
                Page(parsePosts(doc), hasMore = hasNext(doc))
            }
            cate in RANKINGS -> {
                if (page > 1) return Page(emptyList(), hasMore = false)
                val doc = fetchDoc(RANKINGS.getValue(cate))
                Page(parseRankings(doc), hasMore = false)
            }
            cate == "topics" -> {
                val doc = fetchDoc(pagedPath("/topics/", page))
                Page(parseTopics(doc), hasMore = hasNext(doc))
            }
            cate == "tags" -> {
                if (page > 1) return Page(emptyList(), hasMore = false)
                val doc = fetchDoc("/tags/")
                Page(parseTags(doc), hasMore = false)
            }
            cate.startsWith("topic:") -> {
                val slug = validSlug(cate.removePrefix("topic:"))
                val doc = fetchDoc(pagedPath("/topic/$slug/", page))
                Page(parseCards(doc), hasMore = hasNext(doc))
            }
            cate.startsWith("tag:") -> {
                val slug = validSlug(cate.removePrefix("tag:"))
                val doc = fetchDoc(pagedPath("/tag/$slug/", page))
                Page(parseCards(doc), hasMore = hasNext(doc))
            }
            else -> throw SourceException(SourceError.CONFIG, "黄桃分类无效：$cate")
        }
    }

    private fun pagedPath(root: String, page: Int): String =
        if (page <= 1) root else "$root$page/"

    private suspend fun fetchDoc(path: String): Document =
        Jsoup.parse(context.get(base + path).body, base)

    /** 分页页均有 rel=next（实测），以此判断 hasMore，避免末页后继续请求 404。 */
    private fun hasNext(doc: Document): Boolean =
        doc.selectFirst("a[rel=next], link[rel=next]") != null

    private fun validSlug(slug: String): String {
        if (!slug.matches(SLUG_RE)) {
            throw SourceException(SourceError.CONFIG, "黄桃分类无效：$slug")
        }
        return slug
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        val doc = fetchDoc("/search/?q=$kw")
        return Page(parseCards(doc), hasMore = false)
    }

    private fun parseCards(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        return doc.select("article.drama-card a.poster-link[href*=/drama/]").mapNotNull { a ->
            val id = a.attr("data-track-item-id").ifBlank {
                Regex("""/drama/(\d+)/""").find(a.attr("href"))?.groupValues?.get(1) ?: ""
            }
            if (id.isBlank() || !seen.add(id)) return@mapNotNull null
            val img = a.selectFirst("img.poster-img")
            val title = a.attr("data-track-item-name").trim()
                .ifBlank { img?.attr("alt")?.removeSurrounding("《", "》封面")?.trim() ?: "" }
                .takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = img?.attr("data-src")?.takeIf { it.startsWith("http") }
            Item(ItemRef(manifest.id, id), title, cover)
        }
    }

    /** 排行榜：rank-lead/rank-runner/rank-row 的封面锚点均带 data-track-item-*。 */
    private fun parseRankings(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        val items = mutableListOf<Item>()
        for (a in doc.select("a[data-track-item-id][href*=/drama/]")) {
            val id = a.attr("data-track-item-id").trim()
            if (id.isBlank() || !seen.add(id)) continue
            val title = a.attr("data-track-item-name").trim()
                .takeIf { it.isNotBlank() } ?: continue
            val cover = a.selectFirst("img.poster-img")?.attr("data-src")
                ?.takeIf { it.startsWith("http") }
            items += Item(ItemRef(manifest.id, id), title, cover,
                subtitle = "第${items.size + 1}名")
        }
        return items
    }

    private fun parseNovels(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        return doc.select("article.novel-card a[href^=/novel/]").mapNotNull { a ->
            val id = Regex("""/novel/(\d+)/""").find(a.attr("href"))
                ?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = a.selectFirst("h3")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = a.selectFirst("img.novel-cover-img")?.attr("data-src")
                ?.takeIf { it.startsWith("http") }
            val subtitle = a.selectFirst("small")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            Item(ItemRef(manifest.id, "novel:$id"), title, cover,
                ContentType.ARTICLE, subtitle)
        }
    }

    private fun parsePosts(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        return doc.select("article.post-card a[href^=/posts/]").mapNotNull { a ->
            val id = Regex("""/posts/(\d+)/""").find(a.attr("href"))
                ?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = a.selectFirst("h3")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = a.selectFirst("img.post-cover-img")?.attr("data-src")
                ?.takeIf { it.startsWith("http") }
            val subtitle = a.selectFirst("footer span")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            Item(ItemRef(manifest.id, "post:$id"), title, cover,
                ContentType.ARTICLE, subtitle)
        }
    }

    private fun parseTopics(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        return doc.select("a.topic-card[href^=/topic/]").mapNotNull { a ->
            val slug = Regex("""/topic/([\w-]+)/""").find(a.attr("href"))
                ?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(slug)) return@mapNotNull null
            val title = a.selectFirst("h2")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val cover = a.selectFirst("img.topic-cover-img")?.attr("data-src")
                ?.takeIf { it.startsWith("http") }
            val subtitle = a.selectFirst(".topic-meta")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            Item(ItemRef(manifest.id, "topic:$slug"), title, cover,
                ContentType.ARTICLE, subtitle)
        }
    }

    private fun parseTags(doc: Document): List<Item> {
        val seen = mutableSetOf<String>()
        val items = mutableListOf<Item>()
        for (a in doc.select("a[href^=/tag/]")) {
            val slug = TAG_SLUG_RE.find(a.attr("href"))?.groupValues?.get(1) ?: continue
            if (!seen.add(slug)) continue
            val name = (a.selectFirst(".tag-board-name")?.text() ?: a.text())
                .trim().takeIf { it.isNotBlank() } ?: continue
            val subtitle = a.selectFirst(".tag-board-count")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            items += Item(ItemRef(manifest.id, "tag:$slug"), name, null,
                ContentType.ARTICLE, subtitle)
        }
        return items
    }

    override suspend fun detail(ref: ItemRef): Detail = when {
        ref.rawId.startsWith("novel:") -> textDetail(ref, "/novel/${numericId(ref)}/")
        ref.rawId.startsWith("post:") -> textDetail(ref, "/posts/${numericId(ref)}/")
        ref.rawId.startsWith("topic:") ->
            textDetail(ref, "/topic/${validSlug(ref.rawId.removePrefix("topic:"))}/")
        ref.rawId.startsWith("tag:") ->
            textDetail(ref, "/tag/${validSlug(ref.rawId.removePrefix("tag:"))}/",
                withCover = false)
        ref.rawId.contains(":") ->
            throw SourceException(SourceError.CONFIG, "黄桃条目无效：${ref.rawId}")
        else -> dramaDetail(ref)
    }

    private fun numericId(ref: ItemRef): String {
        val id = ref.rawId.substringAfter(":")
        if (!id.matches(Regex("""\d+"""))) {
            throw SourceException(SourceError.CONFIG, "黄桃条目无效：${ref.rawId}")
        }
        return id
    }

    /** 图文/聚合条目详情：标题/封面/简介，无播放线路，正文走 article()。 */
    private suspend fun textDetail(ref: ItemRef, path: String, withCover: Boolean = true): Detail {
        val html = context.get(base + path).body
        val doc = Jsoup.parse(html, base)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim().ifBlank { ref.rawId }
        val cover = if (withCover) {
            Regex("""data-src="(https://pic\.bnghgs\.cn[^"]+)"""")
                .find(html)?.groupValues?.get(1)
        } else null
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
        return Detail(Item(ref, title, cover, ContentType.ARTICLE), desc, emptyList())
    }

    private suspend fun dramaDetail(ref: ItemRef): Detail {
        val html = context.get("$base/drama/${ref.rawId}/").body
        val doc = Jsoup.parse(html, base)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim().ifBlank { ref.rawId }
        val cover = Regex("""data-src="(https://pic\.bnghgs\.cn[^"]+)"""")
            .find(html)?.groupValues?.get(1)
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")
        val epNums = sortedSetOf(1)
        Regex("""/video/${ref.rawId}/(\d+)/""").findAll(html)
            .forEach { epNums.add(it.groupValues[1].toInt()) }
        val episodes = epNums.mapIndexed { i, n ->
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", n.toString()), "第${n}集", i)
        }
        return Detail(Item(ref, title, cover), desc,
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun article(ref: ItemRef): List<ContentBlock> = when {
        ref.rawId.startsWith("novel:") -> novelArticle(numericId(ref))
        ref.rawId.startsWith("post:") -> postArticle(numericId(ref))
        ref.rawId.startsWith("topic:") ->
            aggregateArticle("/topic/${validSlug(ref.rawId.removePrefix("topic:"))}/")
        ref.rawId.startsWith("tag:") ->
            aggregateArticle("/tag/${validSlug(ref.rawId.removePrefix("tag:"))}/")
        // 纯短剧条目无图文正文；UI 因 ARTICLE 能力会对每条详情尝试调用，直接拒绝免请求
        else -> throw SourceException(SourceError.UNSUPPORTED, "短剧条目无图文正文")
    }

    /**
     * 小说正文：详情页目录 .novel-catalog 逐章抓 .reader-content。
     * 章节数不可控，上限 MAX_CHAPTERS 章并注明截断；锁定章停在此处不绕过。
     */
    private suspend fun novelArticle(id: String): List<ContentBlock> {
        val doc = fetchDoc("/novel/$id/")
        val blocks = mutableListOf<ContentBlock>()
        doc.selectFirst(".novel-detail-intro")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }?.let { blocks += ContentBlock.Paragraph(it) }
        val chapters = doc.select(".novel-catalog a[href^=/novel/$id/]")
            .mapNotNull { a ->
                val n = Regex("""/novel/$id/(\d+)/""").find(a.attr("href"))
                    ?.groupValues?.get(1) ?: return@mapNotNull null
                n to a.text().trim()
            }.distinctBy { it.first }
        if (chapters.isEmpty()) {
            throw SourceException(SourceError.EMPTY, "小说无公开目录")
        }
        var loaded = 0
        for ((n, name) in chapters.take(MAX_CHAPTERS)) {
            val chapterDoc = fetchDoc("/novel/$id/$n/")
            val paragraphs = chapterDoc.select(".reader-content p")
                .map { it.text().trim() }.filter { it.isNotBlank() }
            if (paragraphs.isEmpty()) {
                if (loaded == 0 && isLocked(chapterDoc.html())) {
                    throw SourceException(SourceError.LOGIN_REQUIRED, "该小说需登录/付费阅读")
                }
                blocks += ContentBlock.Paragraph("（后续章节未公开或需登录，已停止加载）")
                break
            }
            val heading = chapterDoc.selectFirst(".reader-chapter-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() } ?: name.ifBlank { "第${n}章" }
            blocks += ContentBlock.Heading(heading)
            paragraphs.forEach { blocks += ContentBlock.Paragraph(it) }
            loaded++
        }
        if (chapters.size > MAX_CHAPTERS) {
            blocks += ContentBlock.Paragraph(
                "（共 ${chapters.size} 章，此处仅加载前 $MAX_CHAPTERS 章）")
        }
        if (blocks.isEmpty()) throw SourceException(SourceError.EMPTY, "小说正文为空")
        return blocks
    }

    /** 社区帖子正文：.article-body 内 h/p/img 按文档序；JS 播放器占位无流地址，跳过。 */
    private suspend fun postArticle(id: String): List<ContentBlock> {
        val doc = fetchDoc("/posts/$id/")
        val body = doc.selectFirst(".article-body")
            ?: throw SourceException(SourceError.PARSE, "未找到帖子正文")
        val blocks = mutableListOf<ContentBlock>()
        val seenImg = mutableSetOf<String>()
        for (el in body.select("h2, h3, h4, p, img")) {
            when (el.tagName()) {
                "h2", "h3", "h4" -> el.text().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Heading(it) }
                "p" -> el.text().trim().takeIf { it.isNotBlank() }
                    ?.let { blocks += ContentBlock.Paragraph(it) }
                "img" -> {
                    val url = listOf("data-src", "src")
                        .firstNotNullOfOrNull { el.attr(it).takeIf { u -> u.startsWith("http") } }
                    if (url != null && seenImg.add(url)) blocks += ContentBlock.Image(url)
                }
            }
        }
        if (blocks.isEmpty()) {
            if (isLocked(doc.html())) {
                throw SourceException(SourceError.LOGIN_REQUIRED, "该帖子需登录/付费查看")
            }
            throw SourceException(SourceError.EMPTY, "帖子正文为空")
        }
        return blocks
    }

    /** 专题/标签聚合卡片被点开时：以图文形式列出本页作品（分类入口才是主路径）。 */
    private suspend fun aggregateArticle(path: String): List<ContentBlock> {
        val doc = fetchDoc(path)
        val blocks = mutableListOf<ContentBlock>()
        doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?.let { blocks += ContentBlock.Heading(it) }
        doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }?.let { blocks += ContentBlock.Paragraph(it) }
        parseCards(doc).forEach { blocks += ContentBlock.Paragraph(it.title) }
        if (blocks.isEmpty()) throw SourceException(SourceError.EMPTY, "聚合页为空")
        return blocks
    }

    private fun isLocked(html: String): Boolean =
        LOCK_MARKERS.any { html.contains(it) }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        // 直连 /api/videos/... POST 会被 CloudFront 挂起超时（实测 30s+），
        // 站点前端经 edge bridge 封装：POST /api/edge/request {method,path,body:base64}
        val url = "$base/api/edge/request"
        val bridge = """{"method":"POST","path":"/api/videos/${episode.itemId}/episodes/${episode.episodeId}/playback","body":"e30=","content_type":"application/json"}"""
        val body = withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .post(bridge.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("Origin", base)
                .header("Referer", "$base/video/${episode.itemId}/")
                .build()
            try {
                val resp = context.execute(request)
                if (resp.status == 401 || resp.status == 403) {
                    throw SourceException(SourceError.LOGIN_REQUIRED, "该集需登录/付费")
                }
                if (!resp.isSuccessful) {
                    throw SourceException(httpStatusError(resp.status), "HTTP ${resp.status} $url",
                        httpStatus = resp.status)
                }
                resp.body
            } catch (e: IOException) {
                throw SourceException(SourceError.NETWORK, "网络错误 $url: ${e.message}", e)
            }
        }
        val envelope = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw SourceException(SourceError.PARSE, "取流响应非 JSON")
        // 站点 http 层解包 data.data，streams/cdn 在 data 内层
        val root = (envelope["data"] as? JsonObject) ?: envelope
        val streams = root["streams"] as? JsonObject
        val main = streams?.get("main")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: throw SourceException(SourceError.EMPTY, "该集未下发播放地址")
        val headers = mutableMapOf("Referer" to "$base/video/${episode.itemId}/")
        val cdn = root["cdn"] as? JsonObject
        val authKey = cdn?.get("authKey")?.jsonPrimitive?.contentOrNull
        val authValue = cdn?.get("authValue")?.jsonPrimitive?.contentOrNull
        val app = cdn?.get("app")?.jsonPrimitive?.contentOrNull
        if (!authKey.isNullOrBlank() && !authValue.isNullOrBlank()) {
            headers[authKey] = authValue
            if (!app.isNullOrBlank()) headers["x-cdn-app"] = app
        }
        val result = mutableListOf(Stream(main, headers))
        streams?.get("hevc")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let { result.add(Stream(it, headers, quality = "HEVC")) }
        return result
    }

    private companion object {
        const val MAX_CHAPTERS = 30
        val SLUG_RE = Regex("[a-z0-9-]{1,64}")
        val TAG_SLUG_RE = Regex("""/tag/([\w-]+)/""")
        val LOCK_MARKERS = listOf(
            "登录后阅读", "登录后查看", "会员专享", "付费阅读", "开通会员后",
        )
        // 官网导航基础分类（回家的路/ThePornDude 为外链，不接）；
        // ai-mogai/ai-meinv/updates 为首页板块链接，list() 支持但不占分类位
        val BASE_CATEGORIES = listOf(
            Category("home", "首页"),
            Category("ai-duanju", "AI短剧"),
            Category("ai-manju", "AI漫剧"),
            Category("novels", "成人小说"),
            Category("posts", "短剧社区"),
            Category("rankings", "排行榜"),
            Category("rankings-week", "精选榜"),
            Category("rankings-rising", "潜力榜"),
        )
        val DRAMA_CHANNELS = setOf(
            "ai-duanju", "ai-manju", "ai-mogai", "ai-meinv", "updates",
        )
        val RANKINGS = mapOf(
            "rankings" to "/rankings/",
            "rankings-week" to "/rankings/week/",
            "rankings-rising" to "/rankings/rising/",
        )
    }
}
