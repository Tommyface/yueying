package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.domain.model.Category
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

/**
 * 声明式规则适配器（M2）：规则 JSON 描述列表/搜索/详情/播放页的选择器与路径，
 * 一份引擎带起所有同类站点；规则可热更新（规则包版本/哈希/回滚见 RulePack）。
 * 规则格式兼容 WeftLite 的 assets/sites 下的 JSON。
 *
 * 选择器形态（P2-21 扩展，见 RuleSelectors 与 docs/ADAPTER_TEMPLATES.md）：
 * CSS 链（原有 `img@src`/`attr:title`/`text`）、`xpath:...` XPath 子集、
 * 响应为 JSON 时的 `jsonpath:$.data.items[*]`（card/episodes 定位数组，
 * 字段链写 `$.title`），字段规格均可带变换管道 `选择器|>absUrl|>trim`。
 */
class DeclarativeAdapter(
    override val manifest: SourceManifest,
    private val rule: JsonObject,
) : SourceAdapter {

    // 规则包无签名（只有自校验 sha256，见 RulePack），故规则给的 base/referer/cookie
    // 必须与 manifest 域名同域才采信，防劫持的规则把请求/Cookie 带到任意 host（P1-13）。
    // manifest 无 baseUrls 时无白名单可比（仅自测构造），退回规则 base。
    private val allowedHosts: List<String> = manifest.baseUrls.mapNotNull { hostOf(it) }
    private val base: String = rule.str("base")
        ?.takeIf { allowedHosts.isEmpty() || isAllowedHost(hostOf(it)) }
        ?: manifest.baseUrls.firstOrNull() ?: ""
    private val headers: Map<String, String> = buildMap {
        rule.str("referer")?.takeIf {
            allowedHosts.isEmpty() || isAllowedHost(hostOf(it))
        }?.let { put("Referer", it) }
        rule.str("cookie")?.takeIf { it.length <= 512 }?.let { put("Cookie", it) }
    }

    private fun hostOf(url: String): String? =
        runCatching { URI(url.trim()).host?.lowercase() }.getOrNull()

    /** 同域：去 www 后相等，或互为子域（如 www.heitaodj.com 与 heitaodj.com）。 */
    private fun isAllowedHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.removePrefix("www.")
        return allowedHosts.any { a ->
            val d = a.removePrefix("www.")
            h == d || h.endsWith(".$d") || d.endsWith(".$h")
        }
    }

    /** 播放地址多在 CDN 跨域，Stream 头不带规则 Cookie（Referer 保留，CDN 常校验）。 */
    private val streamHeaders: Map<String, String> get() = headers - "Cookie"

    /** 规则 Cookie/Referer 只发同域；跨域绝对 URL（iframe 第三方等）只带调用方 extra。 */
    private fun headersFor(url: String, extra: Map<String, String>): Map<String, String> =
        if (allowedHosts.isEmpty() || isAllowedHost(hostOf(url))) headers + extra else extra

    /** 规则配置的 Cookie（如黑桃年龄确认），嗅探时按源注入，不写死（P1-21） */
    val sniffCookie: String? = headers["Cookie"]

    // 规则可选 categories[]：[{id,name,path,pagedPath}]，list 按 categoryId
    // 选对应 path（{page} 占位）；无 categories 的规则（如韩小圈）保持单列表。
    private fun ruleCategories(): List<JsonObject> =
        (rule["categories"] as? JsonArray)
            ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            ?.filter { it.str("id") != null && it.str("path") != null }
            ?: emptyList()

    override suspend fun categories(): List<Category> =
        ruleCategories().mapNotNull { o ->
            val id = o.str("id") ?: return@mapNotNull null
            Category(id, o.str("name") ?: id)
        }.distinctBy { it.id }

    override suspend fun list(query: ListQuery): Page<Item> {
        val cfg = rule.obj("list") ?: throw SourceException(SourceError.CONFIG, "规则缺少 list")
        val cat = ruleCategories().firstOrNull { it.str("id") == query.categoryId }
        val basePath = cat?.str("path") ?: cfg.str("path")
        val pagedPath = cat?.str("pagedPath")
            ?: if (cat == null) cfg.str("pagedPath") else null
        val path = if (query.page > 1) pagedPath?.replace("{page}", query.page.toString())
            ?: basePath else basePath
        val html = fetch(path ?: "/")
        // 解析（含规则正则）放 Default 线程，恶意正则回溯不卡主线程（P1-13）
        val items = withContext(Dispatchers.Default) { parseCards(html, cfg) }
        return Page(items, hasMore = pagedPath != null &&
            htmlHasNextPage(html, query.page, items.isNotEmpty()))
    }

    /** 规则是否配了搜索路径：本地规则源 searchPath 可留空（=无搜索），
     *  但其 manifest 恒声明 SEARCH 能力，全源搜索靠本属性剔除这类源，
     *  不让注定 UNSUPPORTED 的源虚增「已搜 x/y」分母/占并发名额。 */
    val supportsSearch: Boolean
        get() = rule.obj("search")?.str("path")?.isNotBlank() == true

    override suspend fun search(query: SearchQuery): Page<Item> {
        val cfg = rule.obj("search") ?: throw SourceException(SourceError.UNSUPPORTED, "该源不支持搜索")
        // search.pagedPath 含 {page} 时支持搜索翻页（Legado searchUrl
        // 的 {{page}} 转换）；无 pagedPath 的旧规则行为不变
        val template = if (query.page > 1) {
            cfg.str("pagedPath") ?: cfg.str("path")
        } else cfg.str("path")
        val path = template
            ?.replace("{kw}", URLEncoder.encode(query.keyword, "UTF-8"))
            ?.replace("{page}", query.page.coerceAtLeast(1).toString())
            ?: throw SourceException(SourceError.CONFIG, "规则缺少 search.path")
        val listCfg = cfg.obj("list") ?: rule.obj("list")
            ?: throw SourceException(SourceError.CONFIG, "规则缺少 list")
        val html = fetch(path)
        val items = withContext(Dispatchers.Default) { parseCards(html, listCfg) }
        return Page(items, hasMore = cfg.str("pagedPath") != null &&
            htmlHasNextPage(html, query.page, items.isNotEmpty()))
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val cfg = rule.obj("detail") ?: throw SourceException(SourceError.CONFIG, "规则缺少 detail")
        val path = cfg.str("path")?.replace("{id}", ref.rawId) ?: "/"
        val html = fetch(path)
        return withContext(Dispatchers.Default) { parseDetailHtml(html, ref) }
    }

    /** 详情页纯解析（样本 golden 回归入口，P0-4）：不发请求。 */
    internal fun parseDetailHtml(html: String, ref: ItemRef): Detail {
        val cfg = rule.obj("detail") ?: throw SourceException(SourceError.CONFIG, "规则缺少 detail")
        if (isJsonBody(html, cfg)) return parseDetailJson(html, cfg, ref)
        val doc = Jsoup.parse(html, base)
        val title = pick(doc, cfg.strList("title")) ?: ref.rawId
        val cover = pick(doc, cfg.strList("cover"))?.let { abs(it) }
        val desc = pick(doc, cfg.strList("desc"))
        val epCfg = cfg.obj("episodes")
        val episodes = mutableListOf<Episode>()
        if (epCfg != null) {
            val selector = epCfg.str("selector")?.takeIf { it.length <= 256 } ?: "a"
            val regex = epCfg.str("idRegex")?.let { safeRegex(it) }
            val labelSpecs = epCfg.strList("label")
            val hrefSpecs = epCfg.strList("href")
            val idSpecs = epCfg.strList("id")
            val seen = mutableSetOf<String>()
            selectElements(doc, selector).forEach { el ->
                val href = pick(el, hrefSpecs) ?: el.attr("href")
                // episodes.id 选择器直给集 id（Legado chapterUrl 模板
                // {{$.id}} 转换）；缺省走 href + idRegex，旧行为不变
                val idVal = pick(el, idSpecs)
                val m = regex?.find(href.take(2048))
                val epKey = idVal
                    ?: if (m != null) m.groupValues.drop(1).joinToString("-") else href
                if (epKey.isBlank() || !seen.add(epKey)) return@forEach
                episodes += Episode(
                    ref = EpisodeRef(manifest.id, ref.rawId, "0", epKey),
                    name = pick(el, labelSpecs)
                        ?: el.text().trim().ifBlank { "第${episodes.size + 1}集" },
                    index = episodes.size,
                )
            }
        }
        if (episodes.isEmpty()) {
            episodes += Episode(EpisodeRef(manifest.id, ref.rawId, "0", ref.rawId), "立即播放", 0)
        }
        val item = Item(ref, title, cover)
        return Detail(item, desc, listOf(PlayLine("0", "播放", episodes)))
    }

    /** 列表页纯解析（样本 golden 回归入口，P0-4）：不发请求。 */
    internal fun parseListHtml(html: String): List<Item> {
        val cfg = rule.obj("list") ?: throw SourceException(SourceError.CONFIG, "规则缺少 list")
        return parseCards(html, cfg)
    }

    /** 播放页纯解析（样本 golden 回归入口，P0-4）：不发请求。 */
    internal fun parsePlayHtml(html: String): List<Stream> {
        val cfg = rule.obj("play") ?: throw SourceException(SourceError.CONFIG, "规则缺少 play")
        return extractStreams(html, cfg)
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val cfg = rule.obj("play") ?: throw SourceException(SourceError.CONFIG, "规则缺少 play")
        val parts = episode.episodeId.split("-")
        val sid = parts.getOrNull(1) ?: "1"
        val nid = parts.getOrNull(2) ?: "1"
        var path = cfg.str("path") ?: "/"
        // {ep}=选集 id 全文（Legado chapterUrl 链接本身即播放页时
        // play.path="{ep}"）；{id} 同理可作详情页本身。含 {ep} 或
        // 替换后为绝对 URL/非站内模板时只试该路径，不拼 MacCMS
        // 兜底候选（旧规则 play.path 为站内模板，行为不变）。
        val epTemplate = "{ep}" in path
        path = path.replace("{ep}", episode.episodeId)
            .replace("{id}", episode.itemId)
            .replace("{p1}", parts.getOrNull(0) ?: episode.itemId)
            .replace("{p2}", sid).replace("{p3}", nid)
        val candidates = if (epTemplate || path.startsWith("http")) {
            listOf(path)
        } else listOf(
            path,
            "/index.php/vod/play/id/${episode.itemId}/sid/$sid/nid/$nid.html",
            "/index.php/vod/player/id/${episode.itemId}/nid/$nid/sid/$sid.html",
        ).distinct()
        var lastError: Exception? = null
        var diag = ""
        val playPageUrl = when {
            path.startsWith("http") -> path
            epTemplate -> base.trimEnd('/') + "/" + path.trimStart('/')
            else -> base.trimEnd('/') +
                "/index.php/vod/play/id/${episode.itemId}/sid/$sid/nid/$nid.html"
        }
        for (candidate in candidates) {
            try {
                val html = fetch(candidate, mapOf("Referer" to playPageUrl))
                diag = "len=${html.length} player_aaaa=${html.contains("player_aaaa")} " +
                    "title=${Regex("<title>([^<]*)</title>").find(html)?.groupValues?.get(1) ?: "?"}"
                val streams = withContext(Dispatchers.Default) { extractStreams(html, cfg) }
                if (streams.isNotEmpty()) return streams
                // 完整播放页里嵌 iframe 播放器时，跟进一层
                val iframe = IframeExtractor.iframeUrl(html, playPageUrl)
                diag += " iframe=$iframe"
                if (iframe != null) {
                    val innerHtml = fetch(iframe, mapOf("Referer" to playPageUrl))
                    diag += " innerLen=${innerHtml.length} scripts=" +
                        Regex("<script[^>]+src=\"([^\"]+)\"").findAll(innerHtml)
                            .map { it.groupValues[1] }.joinToString(",").take(220)
                    val inner = withContext(Dispatchers.Default) {
                        extractStreams(innerHtml, cfg) }
                    if (inner.isNotEmpty()) return inner
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { lastError = e; diag = e.message ?: "" }
        }
        throw SourceException(SourceError.PARSE,
            "播放页未找到播放地址 [$diag]（${candidates.first()}）", lastError)
    }

    private fun extractStreams(html: String, cfg: JsonObject): List<Stream> {
        // P2-21：play.jsonPath 显式声明时先按 JSONPath 取流（响应为
        // JSON，或字段带管道如 $.data.url|>encryptDecode(2)）
        val jsonPaths = cfg.strList("jsonPath")
        if (jsonPaths.isNotEmpty()) {
            val root = runCatching {
                // 宽松解析（批次H）：容忍 JSON 尾部拼接的 HTML 垃圾
                JsonLenient.parse(html.trim())
            }.getOrNull()
            if (root != null) {
                pickJsonField(root, jsonPaths, base)
                    ?.let { abs(it) }
                    ?.takeIf { it.startsWith("http") }
                    ?.let { return listOf(Stream(it, streamHeaders)) }
            }
        }
        // play.selector：播放页内直链元素（Legado ruleContent 的
        // @css:video@src / source@src 转换）；只认 http(s) 结果，
        // iframe 页地址不冒充流（跟进逻辑在 resolve 的空结果分支）
        val playSelectors = cfg.strList("selector")
        if (playSelectors.isNotEmpty() && !isJsonBody(html, cfg)) {
            val doc = Jsoup.parse(html, base)
            pick(doc, playSelectors)?.let { abs(it) }
                ?.takeIf { it.startsWith("http") }
                ?.let { return listOf(Stream(it, streamHeaders)) }
        }
        // P1-10：提取走注册表（player_aaaa -> 规则正则/直链），顺序与旧实现一致；
        // jsonFrom 未声明时不试 player_aaaa（规则语义不变）。
        val request = ExtractRequest(
            html = html, headers = streamHeaders,
            urlFields = cfg.strList("urlFields").ifEmpty { listOf("url") },
            playRegex = cfg.str("playRegex")?.let { safeRegex(it) },
        )
        if (cfg.str("jsonFrom") != null) {
            PlayerAaaaExtractor.extract(request).takeIf { it.isNotEmpty() }
                ?.let { return it }
        }
        return DirectMediaExtractor.extract(request)
    }

    // ---- 内部 ----

    private suspend fun fetch(path: String, extraHeaders: Map<String, String> = emptyMap()): String {
        // 绝对 URL（含 iframe 第三方）：跨域不带规则 Cookie/Referer（P1-13）
        if (path.startsWith("http")) return context.getOnce(path, headersFor(path, extraHeaders)).body
        val bases = (listOf(base) + manifest.baseUrls).filter { it.isNotBlank() }.distinct()
        var last: Exception? = null
        for (b in bases) {
            try {
                val url = b.trimEnd('/') + "/" + path.trimStart('/')
                return context.getOnce(url, headersFor(url, extraHeaders)).body
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e // 内容不存在/需登录换域名也一样
                last = e
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "无可用域名")
    }

    private fun parseCards(html: String, cfg: JsonObject): List<Item> {
        if (isJsonBody(html, cfg)) return parseCardsJson(html, cfg)
        val doc = Jsoup.parse(html, base)
        val cardSelector = cfg.str("card")?.takeIf { it.length <= 256 } ?: "a"
        val idRegex = cfg.str("idRegex")?.let { safeRegex(it) }
        val seen = mutableSetOf<String>()
        return selectElements(doc, cardSelector).mapNotNull { card ->
            val link = if (card.tagName() == "a") card else card.selectFirst("a[href]") ?: card
            val href = link.attr("href")
            // id 可由字段链直接给（list.id，如 xpath:.//a/@data-id），
            // 缺省走链接 href + idRegex（旧规则行为不变）
            val rawId = pick(card, cfg.strList("id")) ?: href
            val id = if (idRegex != null) {
                idRegex.find(rawId.take(2048))?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null
            } else {
                rawId.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            }
            if (!seen.add(id)) return@mapNotNull null
            val title = pick(card, cfg.strList("title")) ?: return@mapNotNull null
            val cover = pick(card, cfg.strList("cover"))?.let { abs(it) }
            Item(ItemRef(manifest.id, id), title.trim(), cover,
                subtitle = pick(card, cfg.strList("subtitle")))
        }
    }

    /** card/episodes 元素定位：CSS 或 `xpath:` 前缀的 XPath 子集。 */
    private fun selectElements(root: Element, selector: String): List<Element> =
        if (selector.startsWith("xpath:")) {
            XPathLite.select(root, selector.removePrefix("xpath:"))
        } else {
            runCatching { root.select(selector).toList() }
                .getOrDefault(emptyList())
        }

    /**
     * 响应是否为 JSON 模式：正文以 {/[ 开头，或 card/selector 显式
     * 写了 jsonpath: 前缀（P2-21）。HTML 规则不误判。
     */
    private fun isJsonBody(body: String, cfg: JsonObject): Boolean {
        val card = cfg.str("card") ?: cfg.obj("episodes")?.str("selector")
        if (card?.startsWith("jsonpath:") == true) return true
        val t = body.trimStart()
        return t.startsWith("{") || t.startsWith("[")
    }

    /** JSON 列表解析：card 为 jsonpath:/JSONPath 数组定位，字段链写 $.x。 */
    private fun parseCardsJson(body: String, cfg: JsonObject): List<Item> {
        val root = runCatching { JsonLenient.parse(body.trim()) }
            .getOrNull() ?: return emptyList()
        val cardSpec = (cfg.str("card") ?: "$.data")
            .removePrefix("jsonpath:")
        val idRegex = cfg.str("idRegex")?.let { safeRegex(it) }
        val seen = mutableSetOf<String>()
        return jsonArrayAt(root, cardSpec).mapNotNull { el ->
            val rawId = pickJsonField(el, cfg.strList("id")
                .ifEmpty { listOf("id") }, base)
                ?: return@mapNotNull null
            val id = if (idRegex != null) {
                idRegex.find(rawId.take(2048))?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null
            } else {
                rawId
            }
            if (!seen.add(id)) return@mapNotNull null
            val title = pickJsonField(el, cfg.strList("title")
                .ifEmpty { listOf("title") }, base)
                ?: return@mapNotNull null
            val cover = pickJsonField(el, cfg.strList("cover"), base)
                ?.let { abs(it) }
            Item(ItemRef(manifest.id, id), title, cover,
                subtitle = pickJsonField(el, cfg.strList("subtitle"), base))
        }
    }

    /** JSON 详情解析：字段链写 $.x，episodes.selector 为数组定位。 */
    private fun parseDetailJson(
        body: String,
        cfg: JsonObject,
        ref: ItemRef,
    ): Detail {
        val root = runCatching { JsonLenient.parse(body.trim()) }
            .getOrNull()
            ?: throw SourceException(SourceError.PARSE, "详情 JSON 解析失败")
        val dataSpec = cfg.str("dataPath")
        val data = if (dataSpec != null) {
            JsonPath.eval(root, dataSpec.removePrefix("jsonpath:"))
                .firstOrNull() ?: root
        } else {
            root
        }
        val title = pickJsonField(data, cfg.strList("title"), base)
            ?: ref.rawId
        val cover = pickJsonField(data, cfg.strList("cover"), base)
            ?.let { abs(it) }
        val desc = pickJsonField(data, cfg.strList("desc"), base)
        val epCfg = cfg.obj("episodes")
        val episodes = mutableListOf<Episode>()
        if (epCfg != null) {
            val selector = (epCfg.str("selector") ?: "$.episodes")
                .removePrefix("jsonpath:")
            val regex = epCfg.str("idRegex")?.let { safeRegex(it) }
            val seen = mutableSetOf<String>()
            jsonArrayAt(data, selector).forEach { el ->
                val rawId = pickJsonField(el, epCfg.strList("id")
                    .ifEmpty { listOf("id") }, base)
                    ?: pickJsonField(el, epCfg.strList("href"), base)
                    ?: return@forEach
                val epKey = if (regex != null) {
                    regex.find(rawId.take(2048))?.groupValues
                        ?.drop(1)?.joinToString("-")
                        ?.takeIf { it.isNotBlank() } ?: return@forEach
                } else {
                    rawId
                }
                if (!seen.add(epKey)) return@forEach
                episodes += Episode(
                    ref = EpisodeRef(manifest.id, ref.rawId, "0", epKey),
                    name = pickJsonField(el, epCfg.strList("label"), base)
                        ?: "第${episodes.size + 1}集",
                    index = episodes.size,
                )
            }
        }
        if (episodes.isEmpty()) {
            episodes += Episode(
                EpisodeRef(manifest.id, ref.rawId, "0", ref.rawId),
                "立即播放", 0)
        }
        return Detail(Item(ref, title, cover), desc,
            listOf(PlayLine("0", "播放", episodes)))
    }

    /**
     * 选择器链：支持 "attr:title"、"img@alt"、".class"、"text"、
     * "meta[name=x]@content"、"xpath://a/@href"（XPath 子集），
     * 每条可带变换管道 "img@src|>absUrl"（P2-21）。
     * jsonpath: 在 HTML 上下文无 JSON 根，恒不命中（JSON 响应走
     * parseCardsJson/parseDetailJson 的字段链）。
     */
    private fun pick(root: Element, selectors: List<String>): String? {
        for (sel in selectors.filter { it.length <= 512 }) {
            val (head, pipeline) = FieldTransforms.splitPipeline(sel)
            if (head.length > 256) continue
            val value = when {
                head == "text" -> root.text()
                head.startsWith("xpath:") ->
                    XPathLite.selectStrings(root,
                        head.removePrefix("xpath:")).firstOrNull()
                head.startsWith("jsonpath:") -> null
                head.startsWith("attr:") ->
                    root.attr(head.removePrefix("attr:"))
                "@" in head -> {
                    val (css, attr) = head.split("@", limit = 2)
                    runCatching { root.selectFirst(css)?.attr(attr) }
                        .getOrNull()
                }
                else -> runCatching { root.selectFirst(head)?.text() }
                    .getOrNull()
            }
            FieldTransforms.apply(value, pipeline, base)?.let { return it }
        }
        return null
    }

    private fun abs(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        url.startsWith("/") -> base.trimEnd('/') + url
        else -> base.trimEnd('/') + "/" + url
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.obj(key: String): JsonObject? =
        runCatching { this[key]?.jsonObject }.getOrNull()

    private fun JsonObject.strList(key: String): List<String> =
        runCatching { this[key]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } }
            .getOrNull() ?: emptyList()

    companion object {
        /**
         * 规则正则安全闸（P1-13）：限长 256，拒绝嵌套量词（如 (a+)+）、
         * 回溯引用与环视——ReDoS 高危形态；不合规返回 null（该规则字段失效，
         * 不抛错拖垮整源）。规则包校验（RulePack）复用同一判定。
         */
        fun isSafeRegex(pattern: String): Boolean {
            if (pattern.isEmpty() || pattern.length > 256) return false
            if (Regex("""\\[1-9]""").containsMatchIn(pattern)) return false
            if (pattern.contains("(?=") || pattern.contains("(?!") ||
                pattern.contains("(?<=") || pattern.contains("(?<!")) return false
            // 括号组内含 +/* 量词且组外再跟量词：嵌套量词
            if (Regex("""\([^()]*[+*][^()]*\)\s*[+*{]""").containsMatchIn(pattern)) return false
            return runCatching { Regex(pattern) }.isSuccess
        }

        fun safeRegex(pattern: String): Regex? =
            if (isSafeRegex(pattern)) Regex(pattern) else null

        /**
         * 内置 assets 规则为基线，本地热更新规则包（filesDir/rules）按源 id 覆盖。
         * builtinOnly=true（启动安全模式）：跳过热更新规则包，
         * 坏规则包不能再次拖垮启动（S 批 StartupGuard）。
         */
        fun loadRules(context: Context, builtinOnly: Boolean = false):
            Map<String, JsonObject> {
            val names = context.assets.list("rules") ?: emptyArray()
            // 单个规则文件损坏只丢该源规则，不拖垮全部源构建（P2-43）
            val builtin = names.filter { it.endsWith(".json") }.mapNotNull { name ->
                runCatching {
                    val text = context.assets.open("rules/$name")
                        .bufferedReader().use { it.readText() }
                    name.removeSuffix(".json") to
                        Json.parseToJsonElement(text).jsonObject
                }.getOrNull()
            }.toMap()
            if (builtinOnly) return builtin
            val pack = RulePack.activePack(context) ?: return builtin
            return builtin + pack.rules
        }
    }
}
