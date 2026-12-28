package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.autoDetectAdult
import com.yueying.player.data.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 阅读 RSS 订阅源（源仓库直达类，如 yck 的
 * /yuedu/rss/json/id/594.json）原生适配：
 * 这类订阅在阅读里靠内嵌 JS 动态找发布页域名再浏览站点，
 * 悦影不执行/不转写其 JS，改为以订阅链接域名为基址原生抓取
 * 站点分类页（/yuedu/shuyuan/、shuyuans/、rss/、rsss/、tools/），
 * Jsoup 解析链接列表，点条目进详情页，点 .json 导入链接拉取后
 * 走既有 [LegadoImport] 转换预览/勾选安装（见 YckBrowsePage）。
 *
 * 纪律与书源订阅一致并更严：只 https、浏览/导入限订阅同域名
 * （www 前缀视为同域）、重定向 ≤5 且逐跳校验不降级不跨域、
 * HTML ≤4MB / JSON ≤10MB、超时 connect 8s/read 20s/call 30s、
 * 不带 Cookie/Authorization、不执行页面任何脚本。
 * RSS 型订阅单独存台账（yck_rss_subscriptions.json），不混入
 * 书源数组订阅的自动检查/差异更新流程。
 *
 * 普通 RSS 订阅源（id/616「AI风月」形态，2026-12-28 实测：
 * 单条、sourceUrl 为真实站点、sortUrl 为 data: 占位分类、
 * ruleArticles/injectJs 全 JS）与仓库型（id/594）结构不同：
 * [classifyText] 判为 [Kind.RSS_SOURCE] 并解析条目元信息
 * （[parseRssSources]），不按仓库浏览、不执行其 JS。
 */
object YckRss {

    const val MAX_HTML_BYTES = 4 * 1024 * 1024
    const val MAX_JSON_BYTES = LegadoSubscription.MAX_BYTES
    const val MAX_REDIRECTS = 5
    const val MAX_SUBSCRIPTIONS = 20
    const val MAX_LINKS = 500
    private const val CLASSIFY_PREFIX_BYTES = 128 * 1024
    private const val STORE_FILE = "yck_rss_subscriptions.json"
    private val lock = Any()

    /**
     * BOOK_ARRAY=书源数组订阅；RSS_WAREHOUSE=源仓库直达类
     * （id/594，sourceUrl 为 @js 动态域名、规则指向 /yuedu/
     * 仓库页）；RSS_SOURCE=普通阅读 RSS 订阅源（id/616
     * 「AI风月」形态：sourceUrl 为真实站点、sortUrl 分类、
     * ruleArticles 多为 @js）——不是仓库，不能按仓库浏览，
     * 其 JS 规则不执行、不硬转视频源。
     */
    enum class Kind { BOOK_ARRAY, RSS_WAREHOUSE, RSS_SOURCE }

    data class Classification(
        val kind: Kind,
        /** RSS JSON 里的 sourceName（识别到时），作默认订阅名。 */
        val sourceName: String? = null,
        /** 识别说明（联网识别/按路径/识别失败回退），展示给用户。 */
        val note: String = "",
        /** 解析出的 RSS 条目（内容完整时；前缀截断为空）。 */
        val rssSources: List<RssSourceInfo> = emptyList(),
    )

    /** sortUrl 分类一行：「名称::URL」（URL 可为 data: 占位）。 */
    data class RssSort(val name: String, val url: String)

    /** 一条阅读 RSS 订阅源的元信息（不含 jsLib/injectJs 正文）。 */
    data class RssSourceInfo(
        val name: String,
        val sourceUrl: String,
        val group: String = "",
        /** sourceComment 备注（压成单行截断，仅展示）。 */
        val comment: String = "",
        val singleUrl: Boolean = false,
        val sorts: List<RssSort> = emptyList(),
        /** ruleArticles/enableJs 等表明条目规则依赖 JS 执行。 */
        val jsDependent: Boolean = false,
        /** 源仓库直达类（见 [Kind.RSS_WAREHOUSE] 判据）。 */
        val warehouse: Boolean = false,
        val adultHint: Boolean = false,
    )

    data class RssSubscription(
        val id: String,
        val name: String,
        val url: String,
        /**
         * 仓库型还是普通 RSS 源（台账持久化，重开后不误按仓库
         * 浏览）；旧台账无此字段默认仓库（旧行为）。
         */
        val kind: Kind = Kind.RSS_WAREHOUSE,
        /** 添加时解析的条目元信息（名称/站点/分组/分类/备注）。 */
        val sources: List<RssSourceInfo> = emptyList(),
        /** 添加时判型说明（[Classification.note]，展示为备注）。 */
        val note: String = "",
    ) {
        /** 浏览基址：订阅链接的 scheme+host（+非默认端口）。 */
        val baseOrigin: String get() = originOf(url)
        val host: String get() = runCatching { URI(url).host ?: "" }
            .getOrDefault("")

        /**
         * 自动识别成人（条目 adultHint 或订阅名/链接关键词）；
         * 最终分组以手动备注优先（SubscriptionMarks）。
         */
        val detectedAdult: Boolean get() =
            sources.any { it.adultHint } || adultHint(name, url)
    }

    enum class LinkKind { IMPORT_JSON, BROWSE, PAGINATION }

    data class BrowseLink(
        val title: String,
        val url: String,
        val kind: LinkKind,
        val meta: String = "",
        /** 标题/元信息命中成人关键词：非成人模式整条隐藏。 */
        val adultHint: Boolean = false,
    )

    /** 源仓库分类 tab：名称+站内路径，动态抓取页面导航。 */
    data class Category(val name: String, val path: String)

    data class BrowsePage(
        val url: String,
        val title: String,
        val links: List<BrowseLink>,
        /** 本页导航里的全部分类（有几个列几个）；无导航为空，
         *  UI 保留上次/默认分类。 */
        val categories: List<Category> = emptyList(),
    )

    /** 默认分类（页面导航抓到前/抓不到时的兜底，默认进书源）。 */
    val CATEGORIES: List<Category> = listOf(
        Category("书源", "/yuedu/shuyuan/index.html"),
        Category("书源合集", "/yuedu/shuyuans/index.html"),
    )

    // 已知分类路径不进条目列表（分类行 tab 承担，动态分类同理）
    private val CATEGORY_PATHS: Set<String> =
        CATEGORIES.map { it.path }.toSet() + setOf(
            "/yuedu/rss/index.html", "/yuedu/rsss/index.html",
            "/yuedu/tools/index.html", "/yuedu/index/index.html")

    // ---- 纯逻辑（可离线单测） ----

    fun originOf(url: String): String {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase() ?: return ""
        val host = uri.host?.lowercase() ?: return ""
        val port = uri.port.takeIf {
            it > 0 && !(scheme == "https" && it == 443) &&
                !(scheme == "http" && it == 80)
        }
        return scheme + "://" + host + (port?.let { ":$it" } ?: "")
    }

    fun categoryUrl(baseOrigin: String, path: String): String =
        baseOrigin.trimEnd('/') + path

    /** URL 路径形态启发：/rss/、/rsss/ 段或文件名含 rss 视为 RSS 型。 */
    fun urlLooksRss(url: String): Boolean {
        val path = runCatching { URI(url.trim()).path ?: "" }
            .getOrDefault("").lowercase()
        return "/rss/" in path || "/rsss/" in path ||
            path.substringAfterLast('/').contains("rss")
    }

    /**
     * 按 JSON 文本（可为前缀）判型：书源数组含 bookSourceName/
     * bookSourceUrl；RSS 订阅源含 sourceName 且带 singleUrl/
     * sourceUrl/ruleArticles 等 RSS 专有键。两者都命中时以
     * 出现次数多者为准（RSS 的 JS 里偶提书源字段不误判）。
     * RSS 再分仓库/普通源：内容完整可解析出条目且无一条是
     * 仓库型时为 [Kind.RSS_SOURCE]（id/616 形态）；解析不出
     * 条目（前缀截断）或含仓库型条目时按仓库处理（id/594
     * 形态与旧行为一致）。
     */
    fun classifyText(text: String, url: String): Classification {
        val bookHits = countOf(text, "\"bookSourceName\"") +
            countOf(text, "\"bookSourceUrl\"")
        val rssHits = countOf(text, "\"sourceName\"") +
            countOf(text, "\"singleUrl\"") +
            countOf(text, "\"ruleArticles\"") +
            countOf(text, "\"sourceUrl\"")
        val name = extractRssName(text)
        return when {
            rssHits > 0 && rssHits >= bookHits -> {
                val sources = parseRssSources(text)
                if (sources.isNotEmpty() &&
                    sources.none { it.warehouse }) {
                    Classification(Kind.RSS_SOURCE,
                        sources.first().name,
                        "已识别为普通 RSS 订阅源（${sources.size} 条" +
                            "「${sources.first().name}」），非源仓库：" +
                            "其条目规则多依赖 JS，悦影不执行 JS、" +
                            "不硬转视频源",
                        sources)
                } else {
                    Classification(Kind.RSS_WAREHOUSE, name,
                        "已识别为 RSS 源仓库订阅", sources)
                }
            }
            bookHits > 0 ->
                Classification(Kind.BOOK_ARRAY, null, "已识别为书源数组订阅")
            urlLooksRss(url) ->
                Classification(Kind.RSS_WAREHOUSE, name,
                    "内容未识别出类型，按链接路径识别为 RSS 源仓库订阅")
            else ->
                Classification(Kind.BOOK_ARRAY, null,
                    "内容未识别出类型，按书源数组订阅处理")
        }
    }

    /**
     * 解析 RSS 订阅源 JSON（数组或单对象）为条目元信息；
     * 不是完整 JSON / 无 sourceName 条目返回空表（判型前缀
     * 截断时即如此，调用方回退仓库处理）。只读元信息，
     * jsLib/injectJs/ruleArticles 正文不保留、不执行。
     */
    fun parseRssSources(text: String): List<RssSourceInfo> {
        val root = runCatching {
            Json.parseToJsonElement(text.trim().trimStart('﻿'))
        }.getOrNull() ?: return emptyList()
        val objects = when (root) {
            is JsonArray -> root.mapNotNull {
                runCatching { it.jsonObject }.getOrNull()
            }
            else -> listOfNotNull(
                runCatching { root.jsonObject }.getOrNull())
        }
        return objects.mapNotNull { o ->
            fun str(key: String): String? =
                (o[key] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val name = str("sourceName")
                ?.replace(Regex("\\s+"), " ")?.trim()?.take(40)
                ?: return@mapNotNull null
            val sourceUrl = str("sourceUrl") ?: ""
            val group = str("sourceGroup") ?: ""
            val comment = str("sourceComment") ?: ""
            // 仓库判据材料：只看指向仓库页的字段，不扫全文
            // （普通源 injectJs 里偶提 /yuedu/ 不误判仓库）
            val warehouseBlob = listOfNotNull(
                str("jsLib"), str("header"), str("loginUrl"),
                str("sortUrl"), str("ruleArticles"),
            ).joinToString("\n").take(8192)
            val warehouse = "源仓库" in name ||
                "@js" in sourceUrl ||
                "/yuedu/shuyuan" in warehouseBlob ||
                "/yuedu/rss" in warehouseBlob ||
                "/yuedu/index" in warehouseBlob
            val sorts = (str("sortUrl") ?: "").lines()
                .map { it.trim() }.filter { it.isNotEmpty() }
                .take(64).mapNotNull { line ->
                    val sep = line.indexOf("::")
                    if (sep <= 0) null else RssSort(
                        line.substring(0, sep).trim().take(40),
                        line.substring(sep + 2).trim().take(512))
                }
            RssSourceInfo(
                name = name,
                sourceUrl = sourceUrl.take(512),
                group = group.take(40),
                comment = comment.replace(Regex("\\s+"), " ")
                    .trim().take(200),
                singleUrl = str("singleUrl") == "true",
                sorts = sorts,
                jsDependent = str("enableJs") == "true" ||
                    str("ruleArticles")?.contains("@js") == true ||
                    str("injectJs") != null,
                warehouse = warehouse,
                adultHint = adultHint(name, "$group $comment"),
            )
        }.take(100)
    }

    private fun countOf(text: String, needle: String): Int {
        var count = 0
        var idx = text.indexOf(needle)
        while (idx >= 0) {
            count++
            idx = text.indexOf(needle, idx + needle.length)
        }
        return count
    }

    /** 从 RSS JSON（全文或前缀）提取 sourceName，失败返回 null。 */
    fun extractRssName(text: String): String? {
        val m = Regex(""""sourceName"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .find(text) ?: return null
        val raw = m.groupValues[1]
        val decoded = runCatching {
            Json.parseToJsonElement("\"$raw\"").jsonPrimitive.contentOrNull
        }.getOrNull() ?: raw
        // 名称可含换行（如 id/616「AI风月\n💞」）：压成单行
        return decoded.replace(Regex("\\s+"), " ").trim()
            .take(40).takeIf { it.isNotBlank() }
    }

    /** 全文是否 RSS 订阅源 JSON（仓库型或普通源，浏览中点到
     *  订阅源 .json 时判型；两者区分用 [classifyText]）。 */
    fun isRssJsonText(text: String): Boolean =
        classifyText(text.take(CLASSIFY_PREFIX_BYTES), "")
            .kind != Kind.BOOK_ARRAY &&
            "\"bookSourceName\"" !in text.take(CLASSIFY_PREFIX_BYTES)

    private fun sameHost(a: String, b: String): Boolean =
        a.lowercase().removePrefix("www.") ==
            b.lowercase().removePrefix("www.")

    /** 链接是否允许浏览/导入：https、同域名、/yuedu/ 下或 .json。 */
    fun allowedUrl(url: String, baseHost: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https") return false
        val host = uri.host ?: return false
        if (!sameHost(host, baseHost)) return false
        if (!uri.userInfo.isNullOrBlank()) return false
        val path = (uri.path ?: "").lowercase()
        return path.startsWith("/yuedu/") || path.endsWith(".json")
    }

    fun isImportJsonUrl(url: String): Boolean {
        val path = runCatching { URI(url).path ?: "" }
            .getOrDefault("").lowercase()
        return path.endsWith(".json")
    }

    private val EXTRA_ADULT_HINTS = listOf(
        "🔞", "r18", "nsfw", "18禁", "18+", "jav", "探花", "约炮",
        "裸聊", "色站", "福利姬",
    )

    fun adultHint(title: String, meta: String): Boolean {
        val text = "$title $meta"
        if (autoDetectAdult(text)) return true
        val lower = text.lowercase()
        return EXTRA_ADULT_HINTS.any { it in lower }
    }

    /** 列表标题清理：去尾部站点 URL / http@js:… 残段、压空白。 */
    fun cleanTitle(raw: String): String {
        var t = raw.replace(Regex("\\s+"), " ").trim()
        t = t.replace(Regex("\\s+https?://\\S+$"), "")
        t = t.replace(Regex("\\s+http@js:.*$"), "")
        return t.trim().take(80)
    }

    /**
     * 解析仓库页面链接（Jsoup，不执行脚本）：
     * - a[href]：同域 https 且在 /yuedu/ 下才收；.json 为导入，
     *   ?page= 为分页，/content/ 详情与其它站内页为继续浏览；
     *   登录/新建/文章/发布页/外链一律不收；分类导航由 UI 的
     *   分类 chips 承担，页面内同路径链接去重滤掉；
     * - input#jsonurl 的 value（详情页网络导入地址）与
     *   yuedu://…/legado://… 一键导入链接的 src 参数：
     *   提取为 .json 导入链接（详情页合集常只有这两处）；
     * - 元信息取最近 .ylist 卡片文本（时间/用户/下载量），
     *   去掉标题本身；成人提示按标题+元信息判定。
     * 导入链接排最前（详情页先看到导入），分页排最后。
     */
    fun parsePage(html: String, pageUrl: String, baseHost: String):
        BrowsePage {
        val doc = Jsoup.parse(html, pageUrl)
        // 分类 tab 动态抓取：页面导航（#navsub / layui-tab-title）
        // 里有几个分类列几个，不写死；只收同域 /yuedu/*/index.html
        val categories = doc.select(
            "#navsub a[href], .layui-tab-title a[href]")
            .mapNotNull { a ->
                val abs = a.absUrl("href").ifBlank {
                    runCatching {
                        URI(pageUrl).resolve(a.attr("href")).toString()
                    }.getOrDefault("")
                }
                val uri = runCatching { URI(abs) }.getOrNull()
                    ?: return@mapNotNull null
                val path = uri.path ?: return@mapNotNull null
                val name = cleanTitle(a.text())
                if (name.isBlank() || !allowedUrl(abs, baseHost) ||
                    !path.startsWith("/yuedu/") ||
                    !path.endsWith("/index.html")) {
                    return@mapNotNull null
                }
                Category(name, path)
            }.distinctBy { it.path }
        val categoryPaths = CATEGORY_PATHS +
            categories.map { it.path }.toSet()
        val out = mutableListOf<BrowseLink>()
        val seen = mutableSetOf<String>()

        fun add(title: String, url: String, kind: LinkKind, meta: String) {
            val clean = cleanTitle(title).ifBlank {
                runCatching { URI(url).path ?: url }.getOrDefault(url)
            }
            val key = kind.name + "|" + url
            if (!seen.add(key)) return
            val cleanMeta = meta.replace(Regex("\\s+"), " ").trim()
                .removePrefix(clean).trim().take(90)
            out += BrowseLink(clean, url, kind, cleanMeta,
                adultHint(clean, cleanMeta))
        }

        // 详情页导入地址：#jsonurl 输入框 value
        doc.select("input#jsonurl[value]").forEach { el ->
            val v = el.attr("value").trim()
            if (v.isNotBlank() && allowedUrl(v, baseHost) &&
                isImportJsonUrl(v)) {
                add("导入此源（JSON）", v, LinkKind.IMPORT_JSON, "网络导入地址")
            }
        }
        doc.select("a[href]").forEach { a ->
            val href = a.attr("href").trim()
            if (href.isBlank() || href.startsWith("#") ||
                href.startsWith("javascript:", ignoreCase = true)) {
                return@forEach
            }
            // 阅读一键导入 scheme：只取 src 里的 https .json，不跳转
            if (href.startsWith("yuedu://", true) ||
                href.startsWith("legado://", true)) {
                val src = Regex("[?&]src=([^&]+)").find(href)
                    ?.groupValues?.get(1)
                    ?.let {
                        runCatching {
                            URLDecoder.decode(it, "UTF-8")
                        }.getOrDefault(it)
                    }
                if (src != null && allowedUrl(src, baseHost) &&
                    isImportJsonUrl(src)) {
                    add("导入此源（JSON）", src,
                        LinkKind.IMPORT_JSON, "一键导入地址")
                }
                return@forEach
            }
            val abs = a.absUrl("href").ifBlank {
                runCatching { URI(pageUrl).resolve(href).toString() }
                    .getOrDefault("")
            }
            if (abs.isBlank() || !allowedUrl(abs, baseHost)) {
                return@forEach
            }
            val uri = runCatching { URI(abs) }.getOrNull()
                ?: return@forEach
            val path = (uri.path ?: "").lowercase()
            // 新建/登录等写操作与账号页不进浏览列表
            if (path.endsWith("/add.html") || "/login" in path) {
                return@forEach
            }
            val title = a.text()
            val meta = a.closest(".ylist")?.text().orEmpty()
            when {
                isImportJsonUrl(abs) ->
                    add(title.ifBlank { "导入此源（JSON）" }, abs,
                        LinkKind.IMPORT_JSON,
                        meta.ifBlank { "JSON 导入链接" })
                path in categoryPaths -> Unit // 分类 chips 已承担
                uri.rawQuery?.contains("page=") == true ->
                    add("第 ${title.trim()} 页".takeIf {
                        title.trim().all { c -> c.isDigit() }
                    } ?: title, abs, LinkKind.PAGINATION, "")
                else -> add(title, abs, LinkKind.BROWSE, meta)
            }
        }
        val sorted = out.sortedBy {
            when (it.kind) {
                LinkKind.IMPORT_JSON -> 0
                LinkKind.BROWSE -> 1
                LinkKind.PAGINATION -> 2
            }
        }.take(MAX_LINKS)
        return BrowsePage(pageUrl,
            doc.title().replace(Regex("\\s+"), " ").trim(), sorted,
            categories)
    }

    // ---- 持久化（RSS 订阅台账，单文件原子写） ----

    fun subscriptionId(url: String): String =
        "rss:" + RulePack.sha256Hex(url.trim()).take(16)

    fun loadSubscriptions(context: Context): List<RssSubscription> =
        parseStore(File(context.filesDir, STORE_FILE))
            ?: parseStore(File(context.filesDir, "$STORE_FILE.bak"))
            ?: emptyList()

    private fun parseStore(f: File): List<RssSubscription>? =
        runCatching {
            if (!f.exists() || f.length() > 1024 * 1024) return null
            val root = Json.parseToJsonElement(f.readText()).jsonObject
            (root["subscriptions"] as? JsonArray)?.mapNotNull { el ->
                runCatching {
                    val o = el.jsonObject
                    val url = o["url"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                        ?: return@runCatching null
                    fun str(key: String): String =
                        o[key]?.jsonPrimitive?.contentOrNull ?: ""
                    RssSubscription(
                        id = str("id").takeIf { it.isNotBlank() }
                            ?: subscriptionId(url),
                        name = str("name").takeIf { it.isNotBlank() }
                            ?: url,
                        url = url,
                        // 旧台账无 kind：按仓库（旧行为）
                        kind = if (str("kind") == Kind.RSS_SOURCE.name) {
                            Kind.RSS_SOURCE
                        } else Kind.RSS_WAREHOUSE,
                        sources = parseStoredSources(o["sources"]),
                        note = str("note").take(300))
                }.getOrNull()
            }?.distinctBy { it.id }?.take(MAX_SUBSCRIPTIONS)
        }.getOrNull()

    /** 台账里持久化的条目元信息（损坏条目跳过，不拖垮整账）。 */
    private fun parseStoredSources(
        el: kotlinx.serialization.json.JsonElement?,
    ): List<RssSourceInfo> =
        (el as? JsonArray)?.mapNotNull { item ->
            runCatching {
                val o = item.jsonObject
                fun str(key: String): String =
                    o[key]?.jsonPrimitive?.contentOrNull ?: ""
                val name = str("name").takeIf { it.isNotBlank() }
                    ?: return@runCatching null
                RssSourceInfo(
                    name = name.take(40),
                    sourceUrl = str("sourceUrl").take(512),
                    group = str("group").take(40),
                    comment = str("comment").take(200),
                    singleUrl = str("singleUrl") == "true",
                    sorts = (o["sorts"] as? JsonArray)
                        ?.mapNotNull { s ->
                            runCatching {
                                val so = s.jsonObject
                                val sortName = so["name"]
                                    ?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it.isNotBlank() }
                                    ?: return@runCatching null
                                RssSort(sortName.take(40),
                                    (so["url"]?.jsonPrimitive
                                        ?.contentOrNull ?: "")
                                        .take(512))
                            }.getOrNull()
                        }?.take(64) ?: emptyList(),
                    jsDependent = str("jsDependent") == "true",
                    warehouse = str("warehouse") == "true",
                    adultHint = str("adultHint") == "true")
            }.getOrNull()
        }?.take(100) ?: emptyList()

    private fun saveSubscriptions(
        context: Context, subs: List<RssSubscription>,
    ) {
        val root = buildJsonObject {
            put("subscriptions", buildJsonArray {
                subs.forEach { s ->
                    add(buildJsonObject {
                        put("id", s.id); put("name", s.name)
                        put("url", s.url); put("kind", s.kind.name)
                        put("note", s.note.take(300))
                        put("sources", buildJsonArray {
                            s.sources.take(100).forEach { info ->
                                add(buildJsonObject {
                                    put("name", info.name)
                                    put("sourceUrl", info.sourceUrl)
                                    put("group", info.group)
                                    put("comment", info.comment)
                                    put("singleUrl", info.singleUrl)
                                    put("jsDependent", info.jsDependent)
                                    put("warehouse", info.warehouse)
                                    put("adultHint", info.adultHint)
                                    put("sorts", buildJsonArray {
                                        info.sorts.take(64)
                                            .forEach { sort ->
                                                add(buildJsonObject {
                                                    put("name", sort.name)
                                                    put("url", sort.url)
                                                })
                                            }
                                    })
                                })
                            }
                        })
                    })
                }
            })
        }
        val f = File(context.filesDir, STORE_FILE)
        if (parseStore(f) != null) runCatching {
            f.copyTo(File(context.filesDir, "$STORE_FILE.bak"),
                overwrite = true)
        }
        val tmp = File(context.filesDir,
            "$STORE_FILE.tmp-" + java.util.UUID.randomUUID())
        try {
            tmp.writeText(root.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString()); tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalStateException("保存 RSS 订阅失败：${e.message}", e)
        }
    }

    /**
     * 添加 RSS 订阅（同 URL 已存在则更新名称/kind/元信息）；
     * 名称空用 sourceName，再空用域名。只 https（复用书源
     * 订阅校验）。[kind]/[sources]/[note] 来自判型结果，
     * 普通 RSS 源（[Kind.RSS_SOURCE]）与仓库型同台账分 kind
     * 存，展示时按 kind 分流，不混走仓库浏览/书源检查。
     */
    fun addSubscription(
        context: Context, name: String, url: String,
        sourceName: String? = null,
        kind: Kind = Kind.RSS_WAREHOUSE,
        sources: List<RssSourceInfo> = emptyList(),
        note: String = "",
    ): RssSubscription = synchronized(lock) {
        val valid = LegadoSubscription.validateUrl(url)
        val id = subscriptionId(valid)
        val displayName = name.trim().take(40)
            .ifBlank { sourceName?.trim()?.take(40).orEmpty() }
            .ifBlank {
                runCatching { URI(valid).host }.getOrNull()
                    ?: if (kind == Kind.RSS_SOURCE) "RSS 订阅源"
                    else "源仓库订阅"
            }
        val subs = loadSubscriptions(context)
        val existing = subs.firstOrNull { it.id == id }
        val result = if (existing != null) {
            existing.copy(name = displayName, kind = kind,
                sources = sources.take(100), note = note.take(300))
        } else {
            if (subs.size >= MAX_SUBSCRIPTIONS) {
                throw IllegalArgumentException(
                    "RSS 订阅过多（上限 $MAX_SUBSCRIPTIONS）")
            }
            RssSubscription(id, displayName, valid, kind,
                sources.take(100), note.take(300))
        }
        saveSubscriptions(context,
            if (existing != null) {
                subs.map { if (it.id == id) result else it }
            } else subs + result)
        result
    }

    fun removeSubscription(context: Context, id: String) =
        synchronized(lock) {
            saveSubscriptions(context,
                loadSubscriptions(context).filterNot { it.id == id })
        }

    // ---- 拉取（只 https / 同域 / 限大小 / 超时 / 不带凭据） ----

    private val fetchClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }

    private data class FetchResult(
        val status: Int, val location: String?, val text: String?,
    )

    /**
     * 添加订阅时判型：拉前 128KB 看键名（不整仓下载）；仅
     * RSS 形态前缀截断解析不出条目时限额拉全文再判（防普通
     * RSS 源误判仓库）。联网失败不阻断添加：按 URL 路径
     * 启发回退并在 note 说明。
     */
    suspend fun classify(url: String): Classification {
        val valid = LegadoSubscription.validateUrl(url)
        val prefix = runCatchingCancellable {
            fetchText(valid, baseHost = null,
                maxBytes = CLASSIFY_PREFIX_BYTES, truncate = true,
                accept = "application/json,text/plain,*/*")
        }.getOrNull()
        if (prefix == null) {
            return if (urlLooksRss(valid)) {
                Classification(Kind.RSS_WAREHOUSE, null,
                    "联网识别失败，按链接路径识别为 RSS 源仓库订阅")
            } else {
                Classification(Kind.BOOK_ARRAY, null,
                    "联网识别失败，按书源数组订阅添加（检查更新时再验）")
            }
        }
        val cls = classifyText(prefix, valid)
        // 前缀截断时 parseRssSources 解析不出条目、普通 RSS 源
        // 会回退误判仓库：RSS 形态（有 sourceName）且无条目时
        // 限额拉全文（≤10MB，同 fetchJson）再判一次；书源数组
        // 不触发，不整仓下载。全文拉取失败保留前缀判型。
        if (cls.kind == Kind.RSS_WAREHOUSE &&
            cls.rssSources.isEmpty() && cls.sourceName != null) {
            val full = runCatchingCancellable {
                fetchText(valid, baseHost = null,
                    maxBytes = MAX_JSON_BYTES, truncate = false,
                    accept = "application/json,text/plain,*/*")
            }.getOrNull()
            if (full != null && full.length > prefix.length) {
                return classifyText(full, valid)
            }
        }
        return cls
    }

    /** 抓仓库页面并解析链接列表（限订阅同域名）。 */
    suspend fun fetchPage(url: String, baseHost: String): BrowsePage {
        if (!allowedUrl(url, baseHost)) {
            throw IllegalArgumentException(
                "只允许浏览订阅同域名的 https 页面：$url")
        }
        val html = fetchText(url, baseHost, MAX_HTML_BYTES,
            truncate = false, accept = "text/html,*/*")
        return withContext(Dispatchers.Default) {
            parsePage(html, url, baseHost)
        }
    }

    /** 拉 .json 导入链接全文（限同域名、≤10MB）。 */
    suspend fun fetchJson(url: String, baseHost: String): String {
        if (!allowedUrl(url, baseHost) || !isImportJsonUrl(url)) {
            throw IllegalArgumentException(
                "只允许导入订阅同域名的 https JSON 链接：$url")
        }
        return fetchText(url, baseHost, MAX_JSON_BYTES,
            truncate = false,
            accept = "application/json,text/plain,*/*")
    }

    /**
     * 通用拉取：只 https、重定向逐跳校验（禁降级；
     * [baseHost] 非空时禁跨域）、体积封顶（[truncate] 时
     * 读满即截断返回，判型用；否则超限抛错）、不带凭据。
     */
    private suspend fun fetchText(
        url: String, baseHost: String?, maxBytes: Int,
        truncate: Boolean, accept: String,
    ): String {
        var current = LegadoSubscription.validateUrl(url)
        if (baseHost != null) {
            val host = runCatching { URI(current).host ?: "" }
                .getOrDefault("")
            if (!sameHost(host, baseHost)) {
                throw IllegalArgumentException(
                    "链接域名与订阅不一致，已拒绝：$current")
            }
        }
        repeat(MAX_REDIRECTS + 1) { hop ->
            val request = Request.Builder().url(current)
                .header("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) " +
                        "AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Chrome/126.0 Mobile Safari/537.36")
                .header("Accept", accept)
                .build()
            val result = executeCapped(request, maxBytes, truncate)
            when {
                result.status in 300..399 -> {
                    val location = result.location
                        ?: throw IllegalArgumentException(
                            "页面重定向缺少 Location（HTTP ${result.status}）")
                    if (hop >= MAX_REDIRECTS) {
                        throw IllegalArgumentException(
                            "页面重定向过多（上限 $MAX_REDIRECTS）")
                    }
                    val next = runCatching {
                        URI(current).resolve(location).toString()
                    }.getOrNull() ?: throw IllegalArgumentException(
                        "页面重定向目标无效")
                    current = LegadoSubscription.validateUrl(next)
                    if (baseHost != null) {
                        val host = runCatching {
                            URI(current).host ?: ""
                        }.getOrDefault("")
                        if (!sameHost(host, baseHost)) {
                            throw IllegalArgumentException(
                                "页面重定向到其他域名，已拒绝" +
                                    "（域名已变更时请更新订阅链接）")
                        }
                    }
                }
                result.status in 200..299 ->
                    return result.text
                        ?: throw IllegalArgumentException("页面内容为空")
                else -> throw IllegalArgumentException(
                    "拉取失败 HTTP ${result.status}：$current")
            }
        }
        throw IllegalArgumentException("页面重定向过多（上限 $MAX_REDIRECTS）")
    }

    private suspend fun executeCapped(
        request: Request, maxBytes: Int, truncate: Boolean,
    ): FetchResult = suspendCancellableCoroutine { cont ->
        val call = fetchClient.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(
                    IllegalArgumentException(
                        "拉取失败：${e.message ?: "网络错误"}", e))
            }

            override fun onResponse(
                call: okhttp3.Call, response: okhttp3.Response,
            ) {
                val result = runCatching {
                    response.use { resp ->
                        if (resp.code in 300..399) {
                            FetchResult(resp.code,
                                resp.header("Location"), null)
                        } else {
                            val body = resp.body
                                ?: return@use FetchResult(
                                    resp.code, null, "")
                            if (!truncate &&
                                body.contentLength() > maxBytes) {
                                throw IllegalArgumentException(
                                    "内容过大（上限 " +
                                        "${maxBytes / 1024 / 1024}MB）")
                            }
                            val charset = body.contentType()?.charset()
                                ?: Charsets.UTF_8
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(16 * 1024)
                            body.byteStream().use { input ->
                                while (true) {
                                    val want = if (truncate) {
                                        minOf(buf.size,
                                            maxBytes - out.size())
                                    } else buf.size
                                    if (want <= 0) break
                                    val n = input.read(buf, 0, want)
                                    if (n < 0) break
                                    if (!truncate &&
                                        out.size() + n > maxBytes) {
                                        throw IllegalArgumentException(
                                            "内容过大（上限 " +
                                                "${maxBytes / 1024 / 1024}MB）")
                                    }
                                    out.write(buf, 0, n)
                                    if (truncate &&
                                        out.size() >= maxBytes) break
                                }
                            }
                            FetchResult(resp.code, null,
                                String(out.toByteArray(), charset))
                        }
                    }
                }
                if (!cont.isActive) return
                result.onSuccess { cont.resume(it) }
                    .onFailure { cont.resumeWithException(it) }
            }
        })
    }
}
