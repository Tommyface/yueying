package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * LissAV（日本区 asian）：由阅读书源「LissAV 视频书源 v1.1」转写。
 * 游客可看、无登录。国产区（domestic）书源注明 CDN 分片伪装致播放器
 * 无法播放，已移除，只接 asian 区（与书源 LS_zone() 一致）。
 *
 * 线路池：发布页 x99dh.github.io 的 encodedData（base64+URL 编码 JSON）
 * 给出 23+ 条镜像域名（2026-12-28 实测 madou8.one/madou8.nl/lissav.sbs/
 * lissav1.com/lissav.my/lissav.nl/lissav.one/lissav.com 的 /status.html
 * 均 200 "ok"）；manifest.baseUrls 放前几条作镜像池，逐镜像单次尝试、
 * 成功记住可用镜像（书源的发布页取线路+测速面板不转写：镜像轮换已覆盖，
 * 域名全失效时回发布页取新线路更新 sources.json）。
 *
 * 页面（2026-12-28 curl 实测 200）：
 *  - 列表 /asian/zh-CN/videos/{new-releases|recent|hot/today|hot/week|
 *    hot/month|tag/<标签>|genre/<类型>}/page/<n>，卡片
 *    .streamit-video-card（data-video-uid、封面 img.streamit-video-card__thumb、
 *    标题 .streamit-video-card__title a、时长 .streamit-video-card__time p、
 *    详情链 /asian/zh-CN/video/{cid|vid}/<id>）
 *  - 搜索 /asian/zh-CN/videos/search/<kw>[/page/<n>]，同卡片
 *  - 类型总览 /asian/zh-CN/genres → genre 链接（动态分类来源）
 *  - 详情 /asian/zh-CN/video/{cid|vid}/<id>：var videoUid、og:image/
 *    og:description、dt/dd 元信息（发行日期/番号/女优/类型/发行商/标签）
 *  - 取流 GET /asian/zh-CN/api/video/stream?video_uid=<uid>
 *    → playlist[]{url,urlType,urlSign?,playMode=fetchm3u8}
 * 播放：fetchm3u8 协议，带 urlSign 的线路请求须带
 * Accept 头带 sign={urlSign} 参数（书源 ruleContent 同款注入；实测带头
 * 清单 200、首分片 206 video/mp2t）。playlist 多条为多线路：逐条探测
 * 清单（#EXTM3U 且不含 tip.ts 试看段，书源同款判据），带 sign 且探测
 * 通过的排最前，其余作备用线路，headers 随 Stream 下发给播放器
 * （清单与分片同头）。分片为 .jpeg 伪装名、内容实为 TS（魔数 0x47）。
 * 封面明文 jpg（魔数 ff d8 实测），spic2-110 域名按书源改写 spic2-47
 * （旧收藏/历史兼容）；现行列表/详情封面域名为 imgcdn10.vcwinford.cc
 * （2026-12-28 实测），该 CDN 按 UA 拦截：okhttp 默认 UA 403、浏览器
 * UA 200（Referer 有无均可），真机无封面根因是 CoverImage 未设 UA，
 * 已在 CoverCard 统一补浏览器 UA（自测 Java UA 直读故一直能过）。
 */
class LissavAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30000L // 详情+取流接口+逐线路探测（P2-31）
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var activeBase: String? = null
    private val categoryCache = CategoryCache()

    private fun bases(): List<String> {
        val pool = manifest.basePool(
            "https://lissav.sbs", "https://madou8.one", "https://madou8.nl",
            "https://lissav1.com", "https://lissav.my", "https://lissav.nl",
            "https://lissav.one", "https://lissav.com")
        val active = activeBase
        return if (active != null && active in pool) {
            listOf(active) + pool.filter { it != active }
        } else pool
    }

    private fun headers(base: String) = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Referer" to "$base/",
    )

    /** GET 路径（逐镜像单次尝试）：404 是内容结论直接抛，其余失败换线。 */
    private suspend fun fetch(path: String): Pair<String, String> {
        var last: SourceException? = null
        for (base in bases()) {
            try {
                val body = context.get(base + path, headers(base)).body
                activeBase = base
                return base to body
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "LissAV 全部线路不可达")
    }

    private fun fixCover(url: String?, base: String): String? {
        val u = url?.trim()?.takeIf { it.isNotBlank() } ?: return null
        // 协议相对/站内相对封面补全（og:image 形态不保证绝对地址；
        // 列表 abs:src 已绝对，此处幂等兜底）
        val abs = when {
            u.startsWith("http://", true) || u.startsWith("https://", true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> base.trimEnd('/') + u
            else -> base.trimEnd('/') + "/" + u
        }
        return abs.replace("spic2-110.vcwinford.cc", "spic2-47.vcwinford.cc")
    }

    private fun parseCards(html: String, base: String): List<Item> {
        val doc = Jsoup.parse(html, base)
        return doc.select(".streamit-video-card").mapNotNull { card ->
            val href = card.selectFirst("a.streamit-video-card__media-link")
                ?.attr("href")?.ifBlank { null } ?: return@mapNotNull null
            // rawId 只存 cid/<id> 或 vid/<id>，与镜像域名解耦
            val rawId = Regex("""/video/((?:cid|vid)/[\w-]+)""")
                .find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            val title = card.selectFirst(".streamit-video-card__title a")
                ?.attr("title")?.trim()?.ifBlank { null }
                ?: card.selectFirst(".streamit-video-card__title a")
                    ?.text()?.trim()?.ifBlank { null }
                ?: card.selectFirst("img.streamit-video-card__thumb")
                    ?.attr("alt")?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val cover = fixCover(
                card.selectFirst("img.streamit-video-card__thumb")
                    ?.attr("abs:src")?.ifBlank { null }, base)
            val duration = card.selectFirst(".streamit-video-card__time p")
                ?.text()?.trim()?.ifBlank { null }
            Item(ItemRef(manifest.id, rawId), title, cover, subtitle = duration)
        }.dedupedItems()
    }

    override suspend fun categories(): List<Category> {
        categoryCache.get()?.let { return it }
        val dynamic = runCatchingCancellable {
            val (base, html) = fetch("/asian/zh-CN/genres")
            Jsoup.parse(html, base)
                .select("a[href*=/videos/genre/]")
                .mapNotNull { a ->
                    val seg = a.attr("href").substringAfter("/videos/genre/")
                        .substringBefore('/').ifBlank { return@mapNotNull null }
                    val name = runCatching {
                        URLDecoder.decode(seg, "UTF-8")
                    }.getOrDefault(seg).trim()
                    if (name.isBlank()) null
                    else Category("genre/$seg", name)
                }.dedupedCategories()
        }.getOrDefault(emptyList())
        val all = (BASE_CATEGORIES + dynamic).dedupedCategories()
        categoryCache.put(all, dynamic.isNotEmpty())
        return all
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cat = query.categoryId?.takeIf { it.isNotBlank() } ?: "new-releases"
        val page = query.page.coerceAtLeast(1)
        val (base, html) = fetch("/asian/zh-CN/videos/$cat/page/$page")
        val items = parseCards(html, base)
        return Page(items, htmlHasNextPage(html, page, items.size >= 12))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val page = query.page.coerceAtLeast(1)
        val kw = URLEncoder.encode(query.keyword.trim(), "UTF-8")
            .replace("+", "%20")
        val path = "/asian/zh-CN/videos/search/$kw" +
            if (page > 1) "/page/$page" else ""
        val (base, html) = fetch(path)
        val items = parseCards(html, base)
        return Page(items, htmlHasNextPage(html, page, items.size >= 12))
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val (base, html) = fetch("/asian/zh-CN/video/${ref.rawId}")
        val doc = Jsoup.parse(html, base)
        val title = doc.selectFirst("meta[property=og:title]")
            ?.attr("content")?.substringAfter("|")?.trim()?.ifBlank { null }
            ?: doc.title().substringAfter("|").trim().ifBlank { null }
            ?: ref.rawId.substringAfter('/')
        val cover = fixCover(
            doc.selectFirst("meta[property=og:image]")
                ?.attr("content")?.ifBlank { null }, base)
        val desc = doc.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        // dt/dd 元信息拼进简介尾部（女优/类型/发行商/发行日期）
        val meta = doc.select("dt").mapNotNull { dt ->
            val k = dt.text().trim()
            val v = dt.nextElementSibling()?.takeIf { it.tagName() == "dd" }
                ?.text()?.replace(Regex("\\s+"), " ")?.trim()
                ?.trim(',', ' ')?.ifBlank { null }
            if (k.isBlank() || v == null || k == "标题") null else "$k：$v"
        }
        val description = listOfNotNull(desc,
            meta.takeIf { it.isNotEmpty() }?.joinToString(" · "))
            .joinToString("\n\n").ifBlank { null }
        val ep = Episode(
            EpisodeRef(manifest.id, ref.rawId, "1", ref.rawId), "播放", 0)
        return Detail(
            Item(ref, title, cover), description,
            listOf(PlayLine("1", "默认线路", listOf(ep))))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val (base, html) = fetch("/asian/zh-CN/video/${episode.itemId}")
        val uid = Regex("""var videoUid\s*=\s*"([^"]+)"""")
            .find(html)?.groupValues?.get(1)
            ?: throw SourceException(SourceError.PARSE, "LissAV 详情缺 videoUid")
        val (_, body) = fetch("/asian/zh-CN/api/video/stream?video_uid=$uid")
        val root = runCatching { json.parseToJsonElement(body) }
            .getOrNull() as? JsonObject
            ?: throw SourceException(SourceError.PARSE, "LissAV 取流返回非 JSON")
        val playlist = (root["playlist"] as? JsonArray).orEmpty()
        data class Cand(val url: String, val sign: String?)
        val cands = playlist.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val url = (o["url"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val sign = (o["urlSign"] as? JsonPrimitive)?.contentOrNull
                ?.ifBlank { null }
            Cand(url, sign)
        }
        if (cands.isEmpty()) {
            throw SourceException(SourceError.EMPTY, "LissAV 无播放线路")
        }
        fun streamHeaders(c: Cand): Map<String, String> = buildMap {
            put("User-Agent", UA)
            put("Referer", "$base/")
            // fetchm3u8 协议：sign 注入 Accept 头，清单与分片同头
            if (c.sign != null) put("Accept", "*/*;sign=${c.sign}")
        }
        // 逐线路探测清单：#EXTM3U 且无 tip.ts 试看段才算可用（书源判据）；
        // 带 sign 的可用线路优先（分片 content-type 正常），其余作备用。
        val probed = cands.map { c ->
            val ok = runCatchingCancellable {
                val text = context.get(c.url, streamHeaders(c)).body
                text.trimStart().startsWith("#EXTM3U") && "tip.ts" !in text
            }.getOrDefault(false)
            c to ok
        }
        val ordered = probed.sortedWith(
            compareByDescending<Pair<Cand, Boolean>> { it.second }
                .thenByDescending { it.first.sign != null })
        if (ordered.none { it.second }) {
            throw SourceException(SourceError.BLOCKED,
                "LissAV 播放线路探测失败（可能需换线路/网络）")
        }
        return ordered.map { (c, _) ->
            Stream(c.url, streamHeaders(c), quality = "720p")
        }
    }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        // 书源 exploreUrl 分类（2026-12-28 实测有卡片；genre/Diva 与
        // genre/自拍流出当前为空页，未收录，类型走 /genres 动态抓取）
        val BASE_CATEGORIES = listOf(
            Category("new-releases", "最新上架"),
            Category("recent", "最近更新"),
            Category("hot/today", "今日热门"),
            Category("hot/week", "本周热门"),
            Category("hot/month", "本月热门"),
            Category("tag/%E4%B8%AD%E6%96%87%E5%AD%97%E5%B9%95", "中文字幕"),
            Category("tag/%E6%97%A0%E7%A0%81%E6%B5%81%E5%87%BA", "无码流出"),
        )
    }
}
