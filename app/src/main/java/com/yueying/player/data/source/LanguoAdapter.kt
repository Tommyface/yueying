package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.serialization.json.*
import java.net.URLEncoder

/**
 * 蓝果短剧（languodrama.com，旧域名 languo.ai 301 跳转至此；languo2.com 实测 404）。
 * 服务端渲染 HTML：列表 /duanju/、热门 /duanju/hot/、排行 /ranking/、标签 /duanju/tags/{slug}/、
 * 搜索 /search/video/{关键词}/（/search/?q= 实测返回无关推荐，不用）。
 * 详情 /video/{id}/、分集 /video/{id}/ep-{n}/ 内嵌 videoInitialData JSON，
 * epPlaySrcs 只含当前集附近窗口（详情页仅前 2 集），故取流必须即时抓对应 ep 页，
 * 且 auth_key 时效短（约 1~2 小时），不可长缓存。播放为标准 HLS（AES-128 密钥在 m3u8 内），
 * m3u8/密钥/分片实测均无需 Referer、无签名算法。
 * 封面在 pic.bnghgs.cn，为 AES 加密图（MainActivity 封面解密名单已含 bnghgs.cn），此处只给 URL。
 * 只接网页公开内容：ep 页未下发该集播放地址时抛 LOGIN_REQUIRED，不做任何解锁。
 * 国内网络可能需代理/VPN 才能访问本站，网络失败时给出可操作提示。
 */
class LanguoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    private val bases = manifest.baseUrls.map { it.trimEnd('/') }
        .ifEmpty { listOf("https://languodrama.com") }
    @Volatile private var workingBase: String? = null
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun categories(): List<Category> = listOf(
        Category("all", "最新"),
        Category("hot", "热门"),
        Category("ranking", "排行榜"),
        Category("original", "蓝果原创"),
        Category("tag:ai-drama", "AI短剧"),
        Category("tag:urban", "都市"),
        Category("tag:xiaoyuan", "校园"),
        Category("tag:qihuan", "奇幻"),
        Category("tag:zhichang", "职场"),
        Category("tag:sm", "SM"),
        Category("tag:gufeng", "古风"),
        Category("tag:xianxia", "仙侠"),
        Category("tag:rural", "乡村"),
        Category("tag:youth", "青春"),
        Category("tag:mystery", "悬疑"),
        Category("tag:dananzhu", "大男主"),
    )

    override suspend fun list(query: ListQuery): Page<Item> {
        val page = query.page.coerceAtLeast(1)
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "all"
        if (cat == "ranking") {
            if (page > 1) return Page(emptyList(), hasMore = false)
            return Page(parseRankItems(fetch("/ranking/")), hasMore = false)
        }
        val root = when {
            cat == "hot" -> "/duanju/hot/"
            cat == "original" -> "/original/"
            cat.startsWith("tag:") -> {
                val slug = cat.removePrefix("tag:")
                if (!slug.matches(Regex("[a-z0-9-]{1,32}"))) {
                    throw SourceException(SourceError.CONFIG, "蓝果分类无效")
                }
                "/duanju/tags/$slug/"
            }
            else -> "/duanju/"
        }
        val html = fetch(if (page <= 1) root else "$root$page/")
        val items = parseCards(html)
        val totalPages = PAGER_MAX_RE.find(html)?.groupValues?.get(1)?.toIntOrNull()
        return Page(items, hasMore = if (totalPages != null) page < totalPages else items.size >= 12)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = query.keyword.trim()
        if (kw.isEmpty() || query.page > 1) return Page(emptyList(), hasMore = false)
        val html = fetch("/search/video/${URLEncoder.encode(kw, "UTF-8")}/")
        return Page(parseCards(html), hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val id = validId(ref.rawId)
        val html = fetch("/video/$id/")
        val data = initialData(html)
        val title = data?.str("title") ?: htmlTitle(html) ?: "蓝果短剧 $id"
        val cover = data?.str("coverSrc") ?: data?.str("posterSrc")
        val desc = data?.str("description")
        val tags = (data?.get("tags") as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { t -> t.isNotBlank() } }
            .orEmpty()
        val count = episodeCount(html, id, data)
        if (count <= 0) throw SourceException(SourceError.NOT_FOUND, "蓝果该剧未提供可播放剧集")
        val episodes = (1..count).map { n ->
            Episode(EpisodeRef(manifest.id, id, "1", n.toString()), "第${n}集", n - 1)
        }
        val subtitle = listOfNotNull(
            "更新至${count}集",
            tags.takeIf { it.isNotEmpty() }?.joinToString(" · "),
        ).joinToString(" · ")
        return Detail(
            Item(ref, title, cover, subtitle = subtitle),
            desc,
            listOf(PlayLine("1", "默认线路", episodes)),
        )
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val id = validId(episode.itemId)
        val n = episode.episodeId.toIntOrNull()?.takeIf { it >= 1 }
            ?: throw SourceException(SourceError.CONFIG, "蓝果分集编号无效")
        val path = if (n == 1) "/video/$id/" else "/video/$id/ep-$n/"
        val html = fetch(path)
        val data = initialData(html)
            ?: throw SourceException(SourceError.PARSE, "蓝果播放页结构异常（未找到页面数据）")
        val pageUrl = (workingBase ?: bases.first()) + path
        val headers = mapOf("Referer" to pageUrl)
        val expiresAt = System.currentTimeMillis() + 50 * 60 * 1000L
        val streams = mutableListOf<Stream>()
        playSrc(data, "epPlaySrcs", n)?.let {
            streams += Stream(it, headers, expiresAt = expiresAt)
        }
        playSrc(data, "epPlaySrcsHevc", n)?.let {
            streams += Stream(it, headers, quality = "HEVC", expiresAt = expiresAt)
        }
        if (streams.isEmpty()) {
            throw SourceException(SourceError.LOGIN_REQUIRED, "该集网页未公开播放地址，可能需登录/会员")
        }
        return streams
    }

    // ---- 解析 ----

    private fun parseCards(html: String): List<Item> {
        val seen = mutableSetOf<String>()
        return CARD_RE.findAll(html).mapNotNull { m ->
            val card = m.value
            val id = VIDEO_LINK_RE.find(card)?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = listOf(TRACK_TITLE_RE, H3_RE, IMG_ALT_RE)
                .firstNotNullOfOrNull { re ->
                    re.find(card)?.groupValues?.get(1)?.let { unescape(it).trim() }
                        ?.takeIf { it.isNotBlank() }
                } ?: return@mapNotNull null
            val cover = IMG_DATA_SRC_RE.find(card)?.groupValues?.get(1)
                ?.let { unescape(it).substringBefore('#') }
                ?.takeIf { it.startsWith("http") }
            val ep = CARD_EP_RE.find(card)?.groupValues?.get(1)?.let { unescape(it).trim() }
            val score = CARD_SCORE_RE.find(card)?.groupValues?.get(1)?.trim()
            val subtitle = listOfNotNull(ep, score).joinToString(" · ").takeIf { it.isNotBlank() }
            Item(ItemRef(manifest.id, id), title, cover, subtitle = subtitle)
        }.toList()
    }

    private fun parseRankItems(html: String): List<Item> {
        val seen = mutableSetOf<String>()
        return RANK_ITEM_RE.findAll(html).mapNotNull { m ->
            val block = m.groupValues[1]
            val id = VIDEO_LINK_RE.find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = H3_LINK_RE.find(block)?.groupValues?.get(1)
                ?.let { unescape(it).trim() }?.takeIf { it.isNotBlank() }
                ?: IMG_ALT_RE.find(block)?.groupValues?.get(1)
                    ?.let { unescape(it).trim() }?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val cover = IMG_DATA_SRC_RE.find(block)?.groupValues?.get(1)
                ?.let { unescape(it).substringBefore('#') }
                ?.takeIf { it.startsWith("http") }
            val ep = RANK_EP_RE.find(block)?.groupValues?.get(1)?.let { unescape(it).trim() }
            Item(ItemRef(manifest.id, id), title, cover, subtitle = ep)
        }.toList()
    }

    private fun initialData(html: String): JsonObject? {
        val raw = INITIAL_DATA_RE.find(html)?.groupValues?.get(1) ?: return null
        return runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }

    private fun playSrc(data: JsonObject, field: String, n: Int): String? =
        ((data[field] as? JsonObject)?.get(n.toString()) as? JsonPrimitive)
            ?.contentOrNull?.takeIf { it.startsWith("https://") && it.contains(".m3u8") }

    private fun episodeCount(html: String, id: String, data: JsonObject?): Int {
        var count = 0
        Regex("""/video/$id/ep-(\d+)/""").findAll(html).forEach {
            count = maxOf(count, it.groupValues[1].toIntOrNull() ?: 0)
        }
        (data?.get("epPlaySrcs") as? JsonObject)?.keys?.forEach {
            count = maxOf(count, it.toIntOrNull() ?: 0)
        }
        // 选集区声明的集数（页面其他位置的「全N集」多为推荐卡片，不可信）
        EP_COUNT_RE.find(html)?.groupValues?.get(1)?.toIntOrNull()?.let {
            count = maxOf(count, it)
        }
        return count
    }

    private fun htmlTitle(html: String): String? =
        TITLE_RE.find(html)?.groupValues?.get(1)
            ?.let { unescape(it).split('-', '|').first().trim() }
            ?.takeIf { it.isNotBlank() }

    private fun validId(raw: String): String {
        val id = raw.trim()
        if (!id.matches(Regex("\\d{1,20}"))) {
            throw SourceException(SourceError.CONFIG, "蓝果剧集 ID 无效")
        }
        return id
    }

    private fun unescape(s: String): String = s
        .replace("&quot;", "\"").replace("&#34;", "\"")
        .replace("&#39;", "'").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")
        .replace("&amp;", "&")

    private fun JsonObject.str(k: String): String? =
        this[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    // ---- HTTP：多镜像依次回退 ----

    private suspend fun fetch(path: String): String {
        val ordered = listOfNotNull(workingBase) + bases.filter { it != workingBase }
        var last: SourceException? = null
        for (base in ordered) {
            try {
                val resp = context.getOnce(base + path, mapOf("Referer" to "$base/"))
                workingBase = base
                return resp.body
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e
                last = e
            }
        }
        val cause = last
        if (cause != null && cause.kind in setOf(
                SourceError.NETWORK, SourceError.TIMEOUT, SourceError.HTTP)) {
            throw SourceException(
                cause.kind,
                "蓝果站点在当前网络下不可访问，该站国内可能需要代理/VPN，请开启后重试（${cause.message}）",
                cause, httpStatus = cause.httpStatus,
            )
        }
        throw cause ?: SourceException(SourceError.NETWORK, "蓝果站点访问失败")
    }

    private companion object {
        val CARD_RE = Regex("""<article class="ll-card"[^>]*>[\s\S]*?</article>""")
        val RANK_ITEM_RE = Regex("""<li class="llb-rank-item[^"]*">([\s\S]*?)</li>""")
        val VIDEO_LINK_RE = Regex("""href="/video/(\d{1,20})/"""")
        val TRACK_TITLE_RE = Regex("""data-track-title="([^"]{1,200})"""")
        val H3_RE = Regex("""<h3[^>]*>([^<]{1,200})</h3>""")
        val H3_LINK_RE = Regex("""<h3[^>]*><a[^>]*>([^<]{1,200})</a>""")
        val IMG_ALT_RE = Regex("""<img[^>]*\balt="([^"]{1,200})"""")
        val IMG_DATA_SRC_RE = Regex("""<img[^>]*\bdata-src="([^"]+)"""")
        val CARD_EP_RE = Regex("""ll-card__ep">([^<]{1,40})<""")
        val CARD_SCORE_RE = Regex("""ll-card__score">([^<]{1,20})<""")
        val RANK_EP_RE = Regex("""<small>([^<]{1,40})</small>""")
        val PAGER_MAX_RE = Regex("""ll-pager__jump-input"[^>]*\bmax="(\d+)"""")
        val INITIAL_DATA_RE =
            Regex("""<script[^>]*id=["']videoInitialData["'][^>]*>([\s\S]*?)</script>""")
        val EP_COUNT_RE = Regex("""选集\s*·\s*更新至\s*(\d{1,4})\s*集""")
        val TITLE_RE = Regex("""<title>([^<]{1,200})</title>""")
    }
}
