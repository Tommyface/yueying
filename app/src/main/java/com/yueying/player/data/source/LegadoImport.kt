package com.yueying.player.data.source

import com.yueying.player.autoDetectAdult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI

/**
 * 阅读（Legado）书源 JSON 导入转换器：把用户粘贴的书源（单个对象、
 * 数组或 {bookSources:[...]} 包裹）转成本地规则源 [RuleDraft]，
 * 落 LocalRules 后由 DeclarativeAdapter 直接运行。
 *
 * 可自动转换（声明式，无 JS 执行）：
 * - exploreUrl 分类（「名称::URL」多行 / JSON 数组）→ categories，
 *   {{page}}→{page}、<1,2,3> 页码表→{page}；searchUrl 的
 *   {{key}}→{kw}、{{page}}→{page}，搜索可翻页；
 * - ruleExplore/ruleSearch 的 bookList/name/coverUrl/kind/author/
 *   lastChapter/intro/bookUrl → 列表/搜索卡片字段（搜索列表与发现
 *   列表不同构时单独转换）；bookUrl 为链接选择器时详情路径="{id}"，
 *   为 {{$.field}} 模板时 id 选择器 + 详情路径模板；
 * - ruleBookInfo 的 name/coverUrl/intro/kind/author → 详情字段；
 * - ruleToc 的 chapterList/chapterName/chapterUrl → 选集（链接本身
 *   即播放页 playPath="{ep}"，或 {{$.field}} 模板）；
 * - ruleContent 的 video/source@src → 播放页选择器，$.url →
 *   JSONPath 取流，##正则## → 播放正则，iframe@src → 播放页
 *   iframe 跟进；无 ruleToc 按单集（详情页即播放页），无
 *   ruleContent 走页面直链/player_aaaa 提取；
 * - 选择器形态：@css:、Legado 默认链（class./id./tag./text./
 *   children/索引）、@XPath:（XPathLite 子集）、$. JSONPath、
 *   || 回退、##正则##替换##（转字段变换管道，可链式多对；
 *   非法正则只跳过该替换对并警告，不阻断字段/整源，单源
 *   转换异常亦只降级该源、不拖垮整批导入）；
 * - header 里的 Cookie（同域发送）；成人分组按 bookSourceGroup/
 *   名称/域名/分类名关键词自动识别（fail-closed 偏成人）。
 *
 * 不硬转（明确标记需人工适配，整源不保存）：
 * - 核心规则含 JS：bookList/name/bookUrl/chapterList/chapterUrl/
 *   ruleContent 取流逻辑含 @js:/<js>/java./@put/@get/{{未知模板}}。
 *   ruleContent JS 里若能静态提取 m3u8 正则，只转正则并警告
 *   签名/请求逻辑未转、需人工验证；
 * - &&/%% 拼接选择器、:正则选择器、XPathLite 子集外 XPath、
 *   跨域名列表/详情/播放 URL、POST 搜索（搜索单独丢弃并警告，
 *   列表仍可用）、登录依赖（不绕登录，只转游客部分并警告）。
 * 可选字段（封面/副标题/简介等）含 JS 或不支持时丢弃该字段并
 * 警告，不拖垮整源。转换结果逐源给出状态/警告/阻断原因，
 * 供导入界面展示；保存与模式分组由调用方按 adult 标记落盘。
 */
object LegadoImport {

    data class Result(
        val name: String,
        val adult: Boolean,
        val draft: RuleDraft?,
        val warnings: List<String>,
        val blockers: List<String>,
        /** 原始 bookSourceUrl 首行（订阅更新的身份键来源，见
         *  LegadoSubscription.identityKey 规范化）；缺失为空。 */
        val sourceUrl: String = "",
        /** 书源对象规范化 JSON 的 SHA-256：订阅判「有无新版」用，
         *  与 lastUpdateTime 无关（上游不填/乱填时间也能判变）。 */
        val contentHash: String = "",
    ) {
        val converted: Boolean get() = draft != null
        fun summary(): String = buildString {
            append(if (converted) "✓ 已转换" else "✗ 需人工适配")
            append("「").append(name).append("」")
            append(if (adult) "（成人分组）" else "（普通分组）")
            blockers.forEach { append("\n  阻断：").append(it) }
            warnings.forEach { append("\n  警告：").append(it) }
        }
    }

    private const val MAX_TEXT = 2 * 1024 * 1024
    private const val MAX_SOURCES = 50
    /** 链接全文作 id 的捕获正则（详情/播放路径 {id}/{ep} 还原）。 */
    private const val WHOLE_LINK_REGEX = "([^\\s\"']+)"

    private val EXTRA_ADULT_KEYWORDS = listOf(
        "🔞", "r18", "nsfw", "18禁", "jav", "探花", "约炮", "裸聊",
        "黄播", "色播", "福利姬", "国产区", "日本区", "av视频", "色站",
    )

    /** 粘贴文本是否像 Legado 书源（供导入入口分流）。 */
    fun isLegado(text: String): Boolean {
        val t = text.trim()
        return t.contains("bookSourceName") || t.contains("bookSourceUrl") ||
            t.contains("\"ruleSearch\"") || t.contains("\"ruleExplore\"")
    }

    /**
     * 转换粘贴文本中的全部书源。不是 JSON / 不是书源时抛
     * IllegalArgumentException（文案可直接展示）。
     */
    fun convert(text: String): List<Result> {
        var t = text.trim().trimStart('﻿')
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```")
                .removeSuffix("```").trim()
        }
        if (t.isEmpty()) throw IllegalArgumentException("粘贴内容为空")
        if (t.length > MAX_TEXT) throw IllegalArgumentException("书源文本过大（上限 2MB）")
        val objects = extractObjects(t)
        if (objects.size > MAX_SOURCES) {
            throw IllegalArgumentException("一次最多导入 $MAX_SOURCES 个书源")
        }
        return objects.map { convertOne(it) }
    }

    /** 从单个/数组/包装 JSON 提取书源对象（convert 与订阅共用）。 */
    private fun extractObjects(text: String): List<JsonObject> {
        var t = text.trim().trimStart('﻿')
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```")
                .removeSuffix("```").trim()
        }
        if (t.isEmpty()) throw IllegalArgumentException("书源内容为空")
        val root = runCatching { Json.parseToJsonElement(t) }
            .getOrElse { throw IllegalArgumentException("不是有效的 JSON：${it.message?.take(80)}") }
        val objects = when (root) {
            is JsonArray -> root.mapNotNull {
                runCatching { it.jsonObject }.getOrNull()
            }
            is JsonObject -> {
                val wrapped = listOf("bookSources", "sources", "data")
                    .firstNotNullOfOrNull { k ->
                        runCatching { root[k]?.jsonArray }.getOrNull()
                    }
                if (wrapped != null) {
                    wrapped.mapNotNull {
                        runCatching { it.jsonObject }.getOrNull()
                    }
                } else listOf(root)
            }
            else -> throw IllegalArgumentException("书源 JSON 须为对象或数组")
        }.filter { it.containsKey("bookSourceName") ||
            it.containsKey("bookSourceUrl") }
        if (objects.isEmpty()) {
            throw IllegalArgumentException("未识别到阅读书源（缺 bookSourceName/bookSourceUrl）")
        }
        return objects
    }

    /** 订阅仓库上限：源数与文本大小（拉取层另有 10MB 字节上限）。 */
    const val MAX_REPOSITORY_SOURCES = 3000
    const val MAX_REPOSITORY_TEXT = 10 * 1024 * 1024

    /**
     * 订阅仓库整文件转换（LegadoSubscription 用）：仓库可达数千源，
     * 超出粘贴导入的 2MB/50 源上限，故按源数+体积切块后逐块走
     * [convert]（同一转换逻辑、同一阻断纪律，不另开后门）。
     * 纯 CPU 解析，调用方须放 IO/Default 线程。
     */
    fun convertRepository(text: String): List<Result> {
        if (text.length > MAX_REPOSITORY_TEXT) {
            throw IllegalArgumentException("书源仓库过大（上限 10MB）")
        }
        val objects = extractObjects(text)
        if (objects.size > MAX_REPOSITORY_SOURCES) {
            throw IllegalArgumentException(
                "书源仓库源数过多（${objects.size}，上限 $MAX_REPOSITORY_SOURCES）")
        }
        val out = ArrayList<Result>(objects.size)
        var chunk = ArrayList<JsonObject>()
        var chunkChars = 0
        fun flush() {
            if (chunk.isEmpty()) return
            out += convert(JsonArray(chunk).toString())
            chunk = ArrayList(); chunkChars = 0
        }
        for (obj in objects) {
            val size = obj.toString().length
            // 单源本身超粘贴上限：只把该源降级为需人工适配，
            // 不拖垮整仓导入（预览计数仍与仓库一致，不静默丢源）
            if (size > MAX_TEXT) {
                flush()
                out += blockedResult(obj,
                    "单源体积过大（${size / 1024}KB，上限 " +
                        "${MAX_TEXT / 1024 / 1024}MB），需人工适配")
                continue
            }
            if (chunk.isNotEmpty() &&
                (chunk.size >= MAX_SOURCES || chunkChars + size > MAX_TEXT / 2)) {
                flush()
            }
            chunk += obj; chunkChars += size
        }
        flush()
        return out
    }

    // ---- 单源转换 ----

    private class Ctx(
        val origin: String,
        val basePathDir: String,
        val warnings: MutableList<String>,
        val blockers: MutableList<String>,
    ) {
        /** convertUrl 最近一次失败原因（供调用方拼警告/阻断文案）。 */
        var lastUrlReason: String? = null
        fun warn(msg: String) { if (msg !in warnings) warnings += msg }
        fun block(msg: String) { if (msg !in blockers) blockers += msg }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun JsonObject.obj(key: String): JsonObject? =
        runCatching { this[key]?.jsonObject }.getOrNull()

    /**
     * 单源转换隔离：任一源规则触发未预期异常（如非法正则的
     * PatternSyntaxException）只把该源降级为需人工适配，
     * 不冒泡拖垮整批/整仓导入（合集里一个坏源不能让其余源
     * 全部导不进来）。
     */
    private fun convertOne(src: JsonObject): Result =
        try {
            convertOneInternal(src)
        } catch (e: Exception) {
            blockedResult(src,
                "转换异常已降级为需人工适配（不影响同批其他源）：" +
                    "${e.javaClass.simpleName}: " +
                    (e.message ?: "").replace(Regex("\\s+"), " ")
                        .trim().take(160))
        }

    /** 降级结果：保留名称/成人判定/身份键/内容哈希供预览与差异。 */
    private fun blockedResult(src: JsonObject, reason: String): Result {
        val name = (src.str("bookSourceName") ?: "未命名书源").take(60)
        val group = src.str("bookSourceGroup") ?: ""
        val comment = src.str("bookSourceComment") ?: ""
        val sourceUrl = (src.str("bookSourceUrl") ?: "")
            .lines().firstOrNull()?.trim().orEmpty()
        val host = runCatching {
            URI(if ("://" in sourceUrl) sourceUrl
                else "https://$sourceUrl").host?.lowercase()
        }.getOrNull() ?: ""
        val contentHash = runCatching {
            RulePack.sha256Hex(RulePack.canonical(src))
        }.getOrDefault("")
        return Result(name,
            detectAdult(name, group, comment, host, emptyList()),
            null, emptyList(), listOf(reason), sourceUrl, contentHash)
    }

    private fun convertOneInternal(src: JsonObject): Result {
        val warnings = mutableListOf<String>()
        val blockers = mutableListOf<String>()
        val name = (src.str("bookSourceName") ?: "未命名书源").take(60)
        val group = src.str("bookSourceGroup") ?: ""
        val comment = src.str("bookSourceComment") ?: ""
        // 订阅身份/判变材料：原始 bookSourceUrl 首行 + 对象内容哈希
        val sourceUrl = (src.str("bookSourceUrl") ?: "")
            .lines().firstOrNull()?.trim().orEmpty()
        val contentHash = RulePack.sha256Hex(RulePack.canonical(src))

        if (src.str("enabled") == "false") {
            warnings += "书源在阅读里为禁用状态（enabled=false），仍按粘贴意图导入"
        }
        if (src.str("loginUrl") != null || src.str("loginUi") != null ||
            src.str("loginCheckJs") != null) {
            warnings += "含登录入口：不绕登录/付费，只转游客可看部分，需登录的内容打不开"
        }
        when (src.str("bookSourceType")) {
            "2" -> warnings += "图片/漫画类书源：列表/详情可转，章节播放提取不适用"
            "1" -> warnings += "音频类书源：按视频规则转换，播放提取需人工验证"
        }

        // 域名：bookSourceUrl 首行取 origin；模板/JS 域名无法自动转
        val rawBase = (src.str("bookSourceUrl") ?: "")
            .lines().firstOrNull()?.trim().orEmpty()
        if (rawBase.isBlank() || hasJs(rawBase) || "{{" in rawBase) {
            blockers += "bookSourceUrl 缺失或含 JS/模板，域名需人工确认"
            return finish(name, group, comment, "", emptyList(),
                null, warnings, blockers, sourceUrl, contentHash)
        }
        val baseWithScheme = if ("://" in rawBase) rawBase else "https://$rawBase"
        val baseUri = runCatching { URI(baseWithScheme) }.getOrNull()
        val host = baseUri?.host?.lowercase()
        if (baseUri == null || host.isNullOrBlank() ||
            baseUri.scheme?.lowercase() !in setOf("http", "https")) {
            blockers += "bookSourceUrl 不是有效域名：${rawBase.take(80)}"
            return finish(name, group, comment, "", emptyList(),
                null, warnings, blockers, sourceUrl, contentHash)
        }
        val origin = buildString {
            append(baseUri.scheme.lowercase()).append("://").append(host)
            if (baseUri.port > 0) append(":").append(baseUri.port)
        }
        val basePath = (baseUri.path ?: "").trimEnd('/')
        val basePathDir = if (basePath.isBlank()) "/" else "$basePath/"
        if (basePath.isNotBlank()) {
            warnings += "bookSourceUrl 带路径 $basePath，相对链接按该目录解析"
        }
        val ctx = Ctx(origin, basePathDir, warnings, blockers)

        // header：只转 Cookie（同域发送）；UA 用 App 固定浏览器 UA；
        // Authorization 等登录头不转
        var cookieText = ""
        src.str("header")?.let { header ->
            if (hasJs(header)) {
                ctx.warn("header 含 JS，未转换（自定义请求头需人工适配）")
            } else {
                val h = runCatching { Json.parseToJsonElement(header).jsonObject }
                    .getOrNull()
                if (h == null) {
                    ctx.warn("header 不是 JSON 对象，未转换")
                } else {
                    h.entries.firstOrNull {
                        it.key.equals("Cookie", true)
                    }?.let { (_, v) ->
                        val c = (v as? JsonPrimitive)?.contentOrNull
                        if (c != null && c.length <= 512 &&
                            c.none { it == '\r' || it == '\n' }) {
                            cookieText = c
                        } else ctx.warn("header Cookie 过长，未转换")
                    }
                    if (h.keys.any { it.equals("Authorization", true) }) {
                        ctx.warn("header 含 Authorization（登录态），未转换")
                    }
                    if (h.keys.any { it.equals("User-Agent", true) }) {
                        ctx.warn("header 自定义 User-Agent 未转，App 固定浏览器 UA")
                    }
                }
            }
        }

        // 分类（exploreUrl）
        val categories = parseExplore(src.str("exploreUrl"), ctx)
        val categoryNames = categories.map { it.first }

        // 列表规则：ruleExplore 优先，缺失用 ruleSearch
        val exploreRule = src.obj("ruleExplore")
        val searchRule = src.obj("ruleSearch")
        val listRule = exploreRule?.takeIf { it.str("bookList") != null }
            ?: searchRule?.takeIf { it.str("bookList") != null }
        if (listRule == null) {
            ctx.block("缺 ruleExplore/ruleSearch.bookList，列表规则需人工适配")
        }
        val listCfg = listRule?.let { extractList(it, "列表", ctx, required = true) }

        // 列表路径：首个分类路径；无分类用站点根 + 列表卡片选择器
        val listPath = categories.firstOrNull()?.second ?: run {
            if (listCfg != null) {
                ctx.warn("无可用 exploreUrl 分类，列表暂用站点首页，需人工确认列表路径")
            }
            "/"
        }
        val categoriesText = categories.joinToString("\n") { (n, p) ->
            n.replace("\t", " ").replace("\n", " ") + "\t" + p
        }

        // 搜索
        var searchPath = ""
        var searchCfg: ListCfg? = null
        val rawSearchUrl = src.str("searchUrl")
        if (rawSearchUrl.isNullOrBlank()) {
            ctx.warn("无 searchUrl，该源无搜索")
        } else {
            val converted = convertUrl(rawSearchUrl, ctx, "{id}")
            when {
                converted == null ->
                    ctx.warn("搜索未自动转（${ctx.lastUrlReason ?: "URL 不支持"}），需人工适配")
                "{kw}" !in converted ->
                    ctx.warn("searchUrl 未含 {{key}} 关键词占位，搜索未自动转")
                else -> {
                    searchPath = converted
                    // 搜索列表与发现列表不同构时单独转搜索卡片配置
                    if (searchRule != null && listRule != null &&
                        searchRule.str("bookList") != listRule.str("bookList")) {
                        searchCfg = extractList(searchRule, "搜索", ctx,
                            required = false)
                        if (searchCfg == null) {
                            ctx.warn("搜索列表规则未自动转，搜索暂复用发现列表选择器")
                        } else if (listCfg != null &&
                            searchCfg.detailPath != listCfg.detailPath) {
                            ctx.warn("搜索与发现的 bookUrl 详情路径不同，" +
                                "详情按发现规则，搜索条目详情需人工验证")
                        }
                    }
                }
            }
        }

        // 详情字段（ruleBookInfo，可选）
        val info = src.obj("ruleBookInfo")
        if (info?.str("init")?.let { hasJs(it) } == true) {
            ctx.warn("ruleBookInfo.init 含 JS，未执行，详情字段若依赖其变量需人工适配")
        }
        info?.str("tocUrl")?.let {
            ctx.warn("ruleBookInfo.tocUrl 目录页分离未转，选集在详情页内查找")
        }
        val detailTitle = info?.let {
            optionalField(it, "name", "详情标题", ctx) } ?: ""
        val detailCover = info?.let {
            optionalField(it, "coverUrl", "详情封面", ctx) } ?: ""
        val detailDesc = info?.let {
            optionalField(it, "intro", "详情简介", ctx).ifBlank {
                optionalField(it, "kind", "详情类型", ctx)
            }.ifBlank { optionalField(it, "author", "详情作者", ctx) }
        } ?: ""

        // 选集（ruleToc）
        var episodesSelector = "a.yueying-no-episodes"
        var episodeLabel = ""
        var episodeHref = ""
        var episodeIdSelector = ""
        var episodeIdRegex = ""
        var playPath = "{id}"
        val toc = src.obj("ruleToc")
        if (toc == null || toc.str("chapterList").isNullOrBlank()) {
            ctx.warn("无 ruleToc，按单集处理（详情页即播放页）")
        } else {
            val chapterList = convertSelector(toc.str("chapterList"), ctx)
            when {
                chapterList.reason != null ->
                    ctx.block("ruleToc.chapterList ${chapterList.reason}，选集需人工适配")
                chapterList.specs.isEmpty() ->
                    ctx.block("ruleToc.chapterList 为空，选集需人工适配")
                else -> {
                    if (chapterList.specs.size > 1) {
                        ctx.warn("chapterList 有多个回退选择器，只转第一个")
                    }
                    episodesSelector =
                        wrapCardSelector(chapterList.specs.first())
                }
            }
            episodeLabel = optionalField(toc, "chapterName", "选集标签", ctx)
            val chapterUrl = toc.str("chapterUrl")
            when {
                chapterUrl.isNullOrBlank() -> {
                    // 无 chapterUrl：选集元素 href 本身作播放页
                    episodeIdRegex = WHOLE_LINK_REGEX
                    playPath = "{ep}"
                    ctx.warn("无 chapterUrl，选集链接本身作播放页")
                }
                isUrlTemplate(chapterUrl) -> {
                    val converted = convertUrl(chapterUrl, ctx, "{ep}")
                    val idField = jsonFieldOf(chapterUrl)
                    if (converted == null || idField == null) {
                        ctx.block("ruleToc.chapterUrl 模板不支持" +
                            "（${ctx.lastUrlReason ?: "非 {{$.field}} 模板"}），选集需人工适配")
                    } else {
                        episodeIdSelector = idField
                        playPath = converted
                    }
                }
                hasJs(chapterUrl) ->
                    ctx.block("ruleToc.chapterUrl 含 JS，选集链接需人工适配")
                else -> {
                    val sel = convertSelector(chapterUrl, ctx)
                    if (sel.reason != null || sel.specs.isEmpty()) {
                        ctx.block("ruleToc.chapterUrl ${sel.reason ?: "为空"}，选集需人工适配")
                    } else {
                        episodeHref = sel.specs.joinToString("\n")
                        episodeIdRegex = WHOLE_LINK_REGEX
                        playPath = "{ep}"
                    }
                }
            }
        }

        // 播放提取（ruleContent）
        var playRegex = ""
        var playJsonPath = ""
        var playSelector = ""
        val contentRule = src.obj("ruleContent")
        val content = contentRule?.str("content")
        if (contentRule?.str("replaceRegex") != null) {
            ctx.warn("ruleContent.replaceRegex 未转")
        }
        when {
            content.isNullOrBlank() ->
                ctx.warn("无 ruleContent.content，播放走页面直链/player_aaaa 提取")
            hasJs(content) -> {
                val extracted = extractJsMediaRegex(content)
                if (extracted != null) {
                    playRegex = extracted
                    ctx.warn("ruleContent 含 JS：仅静态提取 m3u8 正则，" +
                        "签名/请求逻辑未转，播放需人工验证")
                } else {
                    ctx.block("ruleContent 含 JS 取流逻辑，不执行 JS，需人工适配" +
                        "（如 LissAV 需手写适配器）")
                }
            }
            "##" in content && Regex("m3u8|mp4|mpd|https?")
                .containsMatchIn(content.substringAfter("##")) -> {
                val regex = content.substringAfter("##")
                    .substringBefore("##").trim()
                val withGroup = ensureCaptureGroup(regex)
                if (withGroup != null &&
                    DeclarativeAdapter.isSafeRegex(withGroup)) {
                    playRegex = withGroup
                } else {
                    ctx.block("ruleContent 正则不支持或不合规，播放需人工适配")
                }
            }
            else -> {
                val sel = convertSelector(content, ctx)
                when {
                    sel.reason != null ->
                        ctx.block("ruleContent.content ${sel.reason}，播放需人工适配")
                    sel.specs.isEmpty() ->
                        ctx.block("ruleContent.content 为空，播放需人工适配")
                    sel.specs.all { it.startsWith("$.") } ->
                        playJsonPath = sel.specs.joinToString("\n")
                    sel.specs.any { it.contains("iframe@") } ->
                        ctx.warn("播放页为 iframe，自动跟进一层提取直链")
                    // 只认取 src/href 的选择器；正文文本选择器（小说
                    // content）不冒充取流规则
                    sel.specs.all {
                        it.contains("@src") || it.contains("@href") ||
                            it.startsWith("attr:src") ||
                            it.contains("/@src") || it.contains("/@href")
                    } -> playSelector = sel.specs.joinToString("\n")
                    else -> ctx.block(
                        "ruleContent.content 为正文/文本选择器，非视频取流，需人工适配")
                }
            }
        }

        val draft = if (listCfg == null || blockers.isNotEmpty()) null else {
            RuleDraft(
                name = name,
                base = origin,
                listPath = listPath,
                cardSelector = listCfg.card,
                titleSelector = listCfg.title,
                coverSelector = listCfg.cover.ifBlank {
                    "img@src\nimg@data-src" },
                idRegex = listCfg.idRegex,
                detailPath = listCfg.detailPath,
                episodesSelector = episodesSelector,
                searchPath = searchPath,
                playPath = playPath,
                adultGroup = null, // finish() 按识别结果回填
                idSalt = if (group.isBlank()) name else "$name|$group",
                subtitleSelector = listCfg.subtitle,
                idSelector = listCfg.idSelector,
                categoriesText = categoriesText,
                searchCardSelector = searchCfg?.card ?: "",
                searchTitleSelector = searchCfg?.title ?: "",
                searchCoverSelector = searchCfg?.cover ?: "",
                searchSubtitleSelector = searchCfg?.subtitle ?: "",
                searchIdSelector = searchCfg?.idSelector ?: "",
                searchIdRegex = searchCfg?.idRegex ?: "",
                detailTitleSelector = detailTitle,
                detailCoverSelector = detailCover,
                detailDescSelector = detailDesc,
                episodeLabelSelector = episodeLabel,
                episodeHrefSelector = episodeHref,
                episodeIdSelector = episodeIdSelector,
                episodeIdRegex = episodeIdRegex,
                playRegex = playRegex,
                playJsonPath = playJsonPath,
                playSelector = playSelector,
                cookieText = cookieText,
            )
        }
        return finish(name, group, comment, host, categoryNames,
            draft, warnings, blockers, sourceUrl, contentHash)
    }

    private fun finish(
        name: String, group: String, comment: String, host: String,
        categoryNames: List<String>, draft: RuleDraft?,
        warnings: List<String>, blockers: List<String>,
        sourceUrl: String, contentHash: String,
    ): Result {
        val adult = detectAdult(name, group, comment, host, categoryNames)
        var finalDraft = draft?.copy(adultGroup = adult)
        val allBlockers = blockers.toMutableList()
        finalDraft?.validate()?.let { err ->
            allBlockers += "转换结果校验失败：$err"
            finalDraft = null
        }
        return Result(name, adult, finalDraft,
            warnings.distinct(), allBlockers.distinct(),
            sourceUrl, contentHash)
    }

    /** 成人识别：分组/名称/备注/域名/分类名关键词，偏 fail-closed。 */
    private fun detectAdult(
        name: String, group: String, comment: String, host: String,
        categoryNames: List<String>,
    ): Boolean {
        val text = listOf(name, group, comment, host,
            categoryNames.joinToString(" ")).joinToString(" ")
        if (autoDetectAdult(text)) return true
        val lower = text.lowercase()
        if (EXTRA_ADULT_KEYWORDS.any { it in lower }) return true
        // 站名以 AV 结尾（如 LissAV/MissAV）：自动识别的独立词规则
        // 漏判此形态，成人误判只进成人模式，漏判会泄漏到普通模式
        val bareName = name.lowercase()
            .replace(Regex("[^a-z]"), "")
        return bareName.length > 2 && bareName.endsWith("av")
    }

    // ---- 列表规则 ----

    private data class ListCfg(
        val card: String,
        val title: String,
        val cover: String,
        val subtitle: String,
        val idSelector: String,
        val idRegex: String,
        val detailPath: String,
    )

    /**
     * 提取一套列表卡片配置。required=true 时核心字段失败记阻断；
     * false（搜索列表）失败只警告并返回 null，由调用方回退。
     */
    private fun extractList(
        rule: JsonObject, label: String, ctx: Ctx, required: Boolean,
    ): ListCfg? {
        fun fail(msg: String): ListCfg? {
            if (required) ctx.block(msg) else ctx.warn(msg)
            return null
        }
        val bookList = convertSelector(rule.str("bookList"), ctx)
        if (bookList.reason != null || bookList.specs.isEmpty()) {
            return fail("$label bookList ${bookList.reason ?: "为空"}，需人工适配")
        }
        if (bookList.specs.size > 1) {
            ctx.warn("$label bookList 有多个回退选择器，只转第一个")
        }
        val nameSel = convertSelector(rule.str("name"), ctx)
        if (nameSel.reason != null || nameSel.specs.isEmpty()) {
            return fail("$label name ${nameSel.reason ?: "为空"}，需人工适配")
        }
        val cover = optionalField(rule, "coverUrl", "$label 封面", ctx)
        val subtitle = listOf("kind", "lastChapter", "author", "intro")
            .firstNotNullOfOrNull { key ->
                optionalField(rule, key, "$label $key", ctx)
                    .takeIf { it.isNotBlank() }
            } ?: ""

        // bookUrl：详情链接选择器 / {{$.field}} 模板 / 缺失兜底
        var idSelector = ""
        var idRegex = WHOLE_LINK_REGEX
        var detailPath = "{id}"
        val bookUrl = rule.str("bookUrl")
        when {
            bookUrl.isNullOrBlank() ->
                ctx.warn("$label 无 bookUrl，详情按卡片首个链接")
            isUrlTemplate(bookUrl) -> {
                val converted = convertUrl(bookUrl, ctx, "{id}")
                val idField = jsonFieldOf(bookUrl)
                if (converted == null || idField == null ||
                    "{id}" !in converted) {
                    return fail("$label bookUrl 模板不支持" +
                        "（${ctx.lastUrlReason ?: "非 {{$.field}} 模板"}），详情需人工适配")
                }
                idSelector = idField
                idRegex = ""
                detailPath = converted
            }
            hasJs(bookUrl) ->
                return fail("$label bookUrl 含 JS，详情链接需人工适配")
            else -> {
                val sel = convertSelector(bookUrl, ctx)
                if (sel.reason != null || sel.specs.isEmpty()) {
                    return fail("$label bookUrl ${sel.reason ?: "为空"}，详情需人工适配")
                }
                idSelector = sel.specs.joinToString("\n")
            }
        }
        return ListCfg(
            card = wrapCardSelector(bookList.specs.first()),
            title = nameSel.specs.joinToString("\n"),
            cover = cover,
            subtitle = subtitle,
            idSelector = idSelector,
            idRegex = idRegex,
            detailPath = detailPath,
        )
    }

    /** 可选字段：转换失败丢弃并警告，返回多行规格或空串。 */
    private fun optionalField(
        rule: JsonObject, key: String, label: String, ctx: Ctx,
    ): String {
        val raw = rule.str(key) ?: return ""
        val sel = convertSelector(raw, ctx)
        if (sel.reason != null) {
            ctx.warn("$label 未自动转（${sel.reason}），已丢弃该字段")
            return ""
        }
        return sel.specs.joinToString("\n")
    }

    /** JSONPath 卡片定位补 jsonpath: 前缀（声明式 JSON 模式判据）。 */
    private fun wrapCardSelector(spec: String): String =
        if (spec.startsWith("$.") || spec.startsWith("$[")) {
            "jsonpath:$spec"
        } else spec

    // ---- exploreUrl 分类 ----

    private fun parseExplore(raw: String?, ctx: Ctx): List<Pair<String, String>> {
        if (raw.isNullOrBlank()) return emptyList()
        if (hasJs(raw)) {
            ctx.warn("exploreUrl 含 JS，分类未自动转（列表暂用首页）")
            return emptyList()
        }
        val entries = mutableListOf<Pair<String, String>>()
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            val arr = runCatching { Json.parseToJsonElement(trimmed).jsonArray }
                .getOrNull()
            if (arr == null) {
                ctx.warn("exploreUrl JSON 数组解析失败，分类未自动转")
                return emptyList()
            }
            arr.forEach { el ->
                val o = runCatching { el.jsonObject }.getOrNull()
                    ?: return@forEach
                val title = o.str("title") ?: o.str("name") ?: return@forEach
                val url = o.str("url") ?: return@forEach
                entries += title to url
            }
        } else {
            trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .forEachIndexed { i, line ->
                    val sep = line.indexOf("::")
                    if (sep > 0 && !line.startsWith("http")) {
                        entries += line.substring(0, sep).trim() to
                            line.substring(sep + 2).trim()
                    } else {
                        entries += "分类${i + 1}" to line
                    }
                }
        }
        val out = mutableListOf<Pair<String, String>>()
        for ((title, url) in entries.take(64)) {
            if (title.isBlank()) continue
            val path = convertUrl(url, ctx, "{id}")
            if (path == null) {
                ctx.warn("分类「$title」未自动转（${ctx.lastUrlReason ?: "URL 不支持"}）")
            } else {
                out += title.take(60) to path
            }
        }
        if (entries.size > 64) ctx.warn("分类超过 64 个，只转前 64 个")
        return out.distinctBy { it.second }
    }

    // ---- URL 转换 ----

    private fun isUrlTemplate(raw: String): Boolean =
        "{{" in raw && (raw.trimStart().startsWith("http") ||
            raw.trimStart().startsWith("/") ||
            raw.trimStart().startsWith("{{baseUrl}}") ||
            raw.trimStart().startsWith("{{"))

    /** 模板中第一个 {{$.field}} 的 JSONPath 字段规格。 */
    private fun jsonFieldOf(raw: String): String? =
        Regex("""\{\{\s*(\$[.\[].*?)\s*}}""").find(raw)
            ?.groupValues?.get(1)?.trim()
            ?.takeIf { JsonPath.isValid(it) }

    /**
     * Legado URL → 站内路径（{kw}/{page}/{id}/{ep} 占位）。
     * 跨域名/POST/JS/未知模板返回 null 并记 lastUrlReason。
     */
    private fun convertUrl(raw: String, ctx: Ctx, idPlaceholder: String): String? {
        ctx.lastUrlReason = null
        var url = raw.trim()
        if (url.isEmpty()) { ctx.lastUrlReason = "URL 为空"; return null }
        // URL 选项后缀 ,{"method":...,"body":...,"headers":{...}}
        val optMatch = Regex(""",\s*(\{.*})\s*$""", RegexOption.DOT_MATCHES_ALL)
            .find(url)
        if (optMatch != null && optMatch.range.first > 0) {
            val opts = runCatching {
                Json.parseToJsonElement(optMatch.groupValues[1]).jsonObject
            }.getOrNull()
            if (opts != null) {
                val method = opts.str("method")?.uppercase()
                if (method != null && method != "GET") {
                    ctx.lastUrlReason = "$method 请求未支持"
                    return null
                }
                if (opts.str("body") != null) {
                    ctx.lastUrlReason = "带请求体的 URL 未支持"
                    return null
                }
                if (opts.obj("headers") != null) {
                    ctx.warn("URL 自定义请求头未转")
                }
                if (opts.str("charset") != null) {
                    ctx.warn("URL charset 选项未转，按 UTF-8 编码关键词")
                }
                url = url.substring(0, optMatch.range.first).trim()
            }
        }
        if (hasJs(url)) {
            ctx.lastUrlReason = "URL 含 JS"
            return null
        }
        // 页码表 <1,2,3> → {page}
        if (Regex("""<[\d,\s-]+>""").containsMatchIn(url)) {
            url = url.replace(Regex("""<[\d,\s-]+>"""), "{page}")
            ctx.warn("explore 页码表 <...> 已近似转为 {page} 翻页")
        }
        // {{...}} 模板：只认 key/page/baseUrl/$.field
        var templateError: String? = null
        url = Regex("""\{\{(.*?)}}""").replace(url) { m ->
            val expr = m.groupValues[1].trim()
            when {
                expr == "key" -> "{kw}"
                expr == "page" -> "{page}"
                expr == "baseUrl" -> ctx.origin
                expr.startsWith("$.") || expr.startsWith("$[") ->
                    idPlaceholder
                expr.startsWith("page") -> {
                    templateError = "页码表达式 {{$expr}} 未支持"
                    "1"
                }
                else -> {
                    templateError = "模板 {{$expr}} 未支持"
                    ""
                }
            }
        }
        if (templateError != null) {
            // 页码表达式降级为第一页（无翻页）并警告；其余模板整体放弃
            if (templateError!!.startsWith("页码表达式")) {
                ctx.warn("$templateError，已降级为第一页且无翻页")
            } else {
                ctx.lastUrlReason = templateError
                return null
            }
        }
        if ("{{" in url || "}}" in url) {
            ctx.lastUrlReason = "URL 含未识别模板"
            return null
        }
        val path = when {
            url.startsWith("http://", true) || url.startsWith("https://", true) -> {
                // 手工拆 host/path：URI 解析对中文路径（如 tag/中文字幕）
                // 直接抛错，分类 URL 常见此形态
                val m = Regex("""(?i)^https?://([^/?#]+)(/[^?#]*)?(\?[^#]*)?""")
                    .find(url)
                val urlHost = m?.groupValues?.get(1)
                    ?.substringAfter("@")?.substringBefore(":")?.lowercase()
                if (m == null || urlHost.isNullOrBlank()) {
                    ctx.lastUrlReason = "URL 解析失败"
                    return null
                }
                if (!sameHost(urlHost, URI(ctx.origin).host ?: "")) {
                    ctx.lastUrlReason = "跨域名 URL（$urlHost）"
                    return null
                }
                val p = m.groupValues[2].ifBlank { "/" }
                p + m.groupValues[3]
            }
            url.startsWith("//") -> convertUrl("https:$url", ctx, idPlaceholder)
                ?: return null
            url.startsWith("/") -> url
            else -> ctx.basePathDir + url
        }
        if (path.length > 2048) {
            ctx.lastUrlReason = "URL 过长"
            return null
        }
        return path
    }

    private fun sameHost(a: String, b: String): Boolean =
        a.removePrefix("www.") == b.removePrefix("www.")

    // ---- 选择器转换 ----

    private data class Sel(val specs: List<String>, val reason: String?)

    private fun hasJs(raw: String): Boolean {
        val s = raw.lowercase()
        // 只认明确 JS 标记；book./source. 等会误伤 CSS 类名，不用
        return "@js:" in s || "<js>" in s || "java." in s ||
            "@put" in s || "@get" in s
    }

    /**
     * Legado 选择器 → 声明式字段规格列表（|| 回退逐条转换，
     * 任一条不支持则整体失败并给原因，不静默半转）。
     */
    private fun convertSelector(raw: String?, ctx: Ctx): Sel {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return Sel(emptyList(), null)
        if (hasJs(s) || "{{" in s) return Sel(emptyList(), "含 JS/模板")
        if (hasTopLevel(s, "&&") || hasTopLevel(s, "%%")) {
            return Sel(emptyList(), "含 &&/%% 拼接规则")
        }
        val specs = mutableListOf<String>()
        for (alt in splitTopLevel(s, "||")) {
            val one = convertSingleSelector(alt.trim(), ctx)
            if (one.reason != null) return Sel(emptyList(), one.reason)
            specs += one.specs
        }
        return Sel(specs.distinct(), null)
    }

    private fun convertSingleSelector(s0: String, ctx: Ctx): Sel {
        var s = s0.trim()
        if (s.isEmpty()) return Sel(emptyList(), "选择器为空")
        // ##正则##替换## 后缀 → 字段变换管道；可链式多对
        // （##p1##r1##p2##r2）。非法/不合规正则只跳过该替换对
        // 并警告，保留选择器本身——字段值少一次清洗远好于整源
        // 阻断（实测合集里单个坏正则曾让整批导入报错）。
        var pipeline = ""
        val hashIdx = indexOfHashSuffix(s)
        if (hashIdx >= 0) {
            val head = s.substring(0, hashIdx)
            val rest = s.substring(hashIdx + 2)
            var parts = rest.split("##")
            // 末尾 ### = Legado「只替换首个匹配」标记，split 后
            // 残留单个 "#" 段：近似为全替换并警告，不当正则用
            if (parts.size >= 2 && parts.last() == "#") {
                parts = parts.dropLast(1)
                ctx.warn("##正则## 只替换首个匹配（###）近似转为全替换")
            }
            var i = 0
            while (i < parts.size) {
                val regex = parts[i].trim()
                val replacement = parts.getOrNull(i + 1)?.trim() ?: ""
                i += 2
                if (regex.isEmpty()) continue
                if (!DeclarativeAdapter.isSafeRegex(regex) ||
                    "|>" in regex || "|>" in replacement ||
                    "=>" in regex ||
                    !replacementRefsValid(regex, replacement)) {
                    ctx.warn("##正则## 不合规已跳过该替换" +
                        "（保留选择器）：${regex.take(60)}")
                    continue
                }
                pipeline += if (replacement == "\$1") {
                    "|>regexExtract($regex)"
                } else {
                    "|>regexReplace($regex=>$replacement)"
                }
            }
            s = head.trim()
            if (s.isEmpty()) return Sel(emptyList(), "选择器只有 ##正则## 后缀")
        }
        val lower = s.lowercase()
        val spec: String = when {
            lower.startsWith("@css:") ->
                cssSpec(s.substring(5).trim(), ctx)
                    ?: return Sel(emptyList(), "CSS 选择器不支持或过长")
            lower.startsWith("@xpath:") || lower.startsWith("xpath:") -> {
                val expr = s.substringAfter(":").trim()
                if (!XPathLite.isValid(expr)) {
                    return Sel(emptyList(), "XPath 超出子集支持")
                }
                "xpath:$expr"
            }
            s.startsWith("//") || s.startsWith(".//") -> {
                if (!XPathLite.isValid(s)) {
                    return Sel(emptyList(), "XPath 超出子集支持")
                }
                "xpath:$s"
            }
            s.startsWith("$.") || s.startsWith("$[") || s == "$" -> {
                if (!JsonPath.isValid(s)) {
                    return Sel(emptyList(), "JSONPath 不支持")
                }
                s
            }
            s.startsWith(":") ->
                return Sel(emptyList(), ":正则选择器未支持")
            isLegadoChain(s) -> legadoChainSpec(s, ctx)
                ?: return Sel(emptyList(), "Legado 选择器链不支持")
            else -> cssSpec(s, ctx)
                ?: return Sel(emptyList(), "CSS 选择器不支持或过长")
        }
        if (spec.length + pipeline.length > 512 && pipeline.isNotEmpty()) {
            // 管道过长只丢清洗变换，不丢字段本身
            ctx.warn("##正则## 管道过长已跳过（保留选择器）")
            pipeline = ""
        }
        if (spec.length > 512) return Sel(emptyList(), "选择器过长")
        return Sel(listOf(spec + pipeline), null)
    }

    /**
     * 替换串的 $ 组引用是否合法（运行时 Matcher.replaceAll
     * 对非法 $ / 越界组号抛 IllegalArgumentException）：
     * \$ 转义、${name} 命名组、$n 组号不超捕获组数才合法。
     * 正则本身已过 isSafeRegex，编译失败按不合法处理。
     */
    private fun replacementRefsValid(
        regex: String, replacement: String,
    ): Boolean {
        if ('$' !in replacement) return true
        val groups = runCatching {
            java.util.regex.Pattern.compile(regex).matcher("")
                .groupCount()
        }.getOrNull() ?: return false
        var i = 0
        while (i < replacement.length) {
            when (replacement[i]) {
                '\\' -> i += 2
                '$' -> {
                    val next = replacement.getOrNull(i + 1)
                        ?: return false
                    when {
                        next == '{' -> {
                            val close = replacement.indexOf('}', i + 2)
                            if (close < 0) return false
                            i = close + 1
                        }
                        next.isDigit() -> {
                            if (next.digitToInt() > groups) return false
                            i += 2
                        }
                        else -> return false
                    }
                }
                else -> i++
            }
        }
        return true
    }

    private val TEXT_ATTRS = setOf(
        "text", "owntext", "textnodes", "all", "html")
    private val KNOWN_ATTRS = TEXT_ATTRS + setOf(
        "href", "src", "title", "alt", "value", "content", "poster",
        "data-src", "data-original", "data-url", "data-id", "id", "class")

    /**
     * CSS 选择器（可带 @attr 后缀）→ 声明式规格。
     * 后缀 text/html 等取文本；无后缀取文本；@attr 取属性。
     */
    private fun cssSpec(s: String, ctx: Ctx): String? {
        if (s.isEmpty()) return null
        val at = lastAttrAt(s)
        val css: String
        val attr: String?
        if (at >= 0) {
            css = s.substring(0, at).trim()
            attr = s.substring(at + 1).trim()
        } else {
            css = s.trim()
            attr = null
        }
        if (attr != null && attr.lowercase() in setOf("all", "html")) {
            ctx.warn("选择器 @$attr 近似转为取文本")
        }
        if (css.isEmpty()) {
            // @href 形态：当前元素属性
            return if (attr.isNullOrBlank() ||
                attr.lowercase() in TEXT_ATTRS) "text" else "attr:$attr"
        }
        if (css.length > 256) return null
        val valid = runCatching {
            org.jsoup.select.QueryParser.parse(css)
        }.isSuccess
        if (!valid) return null
        return if (attr.isNullOrBlank() || attr.lowercase() in TEXT_ATTRS) {
            css
        } else "$css@$attr"
    }

    /** 最后一个不在 []/引号内的 @attr 后缀位置；无则 -1。 */
    private fun lastAttrAt(s: String): Int {
        var depth = 0
        var quote: Char? = null
        var found = -1
        for (i in s.indices) {
            val c = s[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '\'' || c == '"' -> quote = c
                c == '[' -> depth++
                c == ']' -> depth--
                c == '@' && depth == 0 -> {
                    val suffix = s.substring(i + 1).trim()
                    if (suffix.matches(Regex("""[A-Za-z][\w-]*(:[\w-]+)?""")) &&
                        (suffix.lowercase() in KNOWN_ATTRS ||
                            suffix.startsWith("data-") ||
                            suffix.startsWith("aria-"))) {
                        found = i
                    }
                }
            }
        }
        return found
    }

    private fun isLegadoChain(s: String): Boolean {
        val first = s.substringBefore("@").trim().lowercase()
        return first.startsWith("class.") || first.startsWith("id.") ||
            first.startsWith("tag.") || first.startsWith("text.") ||
            first == "children" || first.startsWith("children.") ||
            first.toIntOrNull() != null
    }

    /**
     * Legado 默认链 → CSS：class.a.b→.a.b、id.x→#x、tag.a→a、
     * text.x→:contains(x)（近似）、children→> *、索引段忽略
     * （非 0 索引警告近似），末段属性决定取文本/属性。
     */
    private fun legadoChainSpec(s: String, ctx: Ctx): String? {
        val segments = s.split("@").map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        var attr: String? = null
        var elementSegments = segments
        val last = segments.last()
        val lastLower = last.lowercase()
        if (segments.size > 1 && !isElementSegment(last) &&
            last.matches(Regex("""[A-Za-z][\w-]*(:[\w-]+)?"""))) {
            attr = last
            elementSegments = segments.dropLast(1)
        }
        if (attr != null && attr.lowercase() in setOf("all", "html")) {
            ctx.warn("选择器 @$attr 近似转为取文本")
        }
        val parts = mutableListOf<String>()
        for (seg in elementSegments) {
            val lower = seg.lowercase()
            when {
                lower.startsWith("class.") -> {
                    val tokens = seg.substring(6).split(".")
                        .filter { it.isNotEmpty() }
                    val classes = tokens.filter { it.toIntOrNull() == null }
                    val index = tokens.firstOrNull { it.toIntOrNull() != null }
                    if (classes.isEmpty()) return null
                    if (index != null && index != "0") {
                        ctx.warn("选择器索引 .$index 近似忽略（取首个匹配）")
                    }
                    parts += classes.joinToString("") { ".$it" }
                }
                lower.startsWith("id.") -> {
                    val tokens = seg.substring(3).split(".")
                        .filter { it.isNotEmpty() }
                    val id = tokens.firstOrNull { it.toIntOrNull() == null }
                        ?: return null
                    parts += "#$id"
                }
                lower.startsWith("tag.") -> {
                    val tokens = seg.substring(4).split(".")
                        .filter { it.isNotEmpty() }
                    val tag = tokens.firstOrNull { it.toIntOrNull() == null }
                        ?: return null
                    val index = tokens.firstOrNull { it.toIntOrNull() != null }
                    if (index != null && index != "0") {
                        ctx.warn("选择器索引 .$index 近似忽略（取首个匹配）")
                    }
                    parts += tag.lowercase()
                }
                lower.startsWith("text.") -> {
                    val text = seg.substring(5).trim()
                    if (text.isEmpty() || text.any { it in "()'\"" }) return null
                    ctx.warn("text. 选择器近似转为 :contains()")
                    parts += ":contains($text)"
                }
                lower == "children" || lower.startsWith("children.") ->
                    parts += "> *"
                seg.toIntOrNull() != null -> {
                    if (seg != "0") {
                        ctx.warn("选择器索引 $seg 近似忽略（取首个匹配）")
                    }
                }
                else -> return null
            }
        }
        val css = parts.joinToString(" ").trim()
        if (css.isEmpty()) {
            return if (attr.isNullOrBlank() ||
                attr.lowercase() in TEXT_ATTRS) "text" else "attr:$attr"
        }
        if (css.length > 256) return null
        val valid = runCatching {
            org.jsoup.select.QueryParser.parse(css)
        }.isSuccess
        if (!valid) return null
        return if (attr.isNullOrBlank() || attr.lowercase() in TEXT_ATTRS) {
            css
        } else "$css@$attr"
    }

    private fun isElementSegment(seg: String): Boolean {
        val lower = seg.lowercase()
        return lower.startsWith("class.") || lower.startsWith("id.") ||
            lower.startsWith("tag.") || lower.startsWith("text.") ||
            lower == "children" || lower.startsWith("children.") ||
            seg.toIntOrNull() != null
    }

    /** ## 后缀起始位置（不在 []/引号内）；无则 -1。 */
    private fun indexOfHashSuffix(s: String): Int {
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < s.length - 1) {
            val c = s[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '\'' || c == '"' -> quote = c
                c == '[' -> depth++
                c == ']' -> depth--
                c == '#' && s[i + 1] == '#' && depth == 0 -> return i
            }
            i++
        }
        return -1
    }

    /** 顶层（不在 []/引号/##正则## 内）是否含分隔符。 */
    private fun hasTopLevel(s: String, sep: String): Boolean =
        splitTopLevel(s, sep).size > 1

    private fun splitTopLevel(s: String, sep: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var hashParity = 0
        var start = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '\'' || c == '"' -> quote = c
                c == '[' -> depth++
                c == ']' -> depth--
                c == '#' && i + 1 < s.length && s[i + 1] == '#' -> {
                    hashParity++
                    i++
                }
                depth == 0 && hashParity % 2 == 0 &&
                    s.startsWith(sep, i) -> {
                    out += s.substring(start, i)
                    i += sep.length
                    start = i
                    continue
                }
            }
            i++
        }
        out += s.substring(start)
        return out
    }

    // ---- ruleContent JS 正则静态提取 ----

    /**
     * 从 JS 取流代码里静态提取 m3u8/mp4 正则（不执行 JS）：
     * 认 /...m3u8.../ 字面量与 match(/.../) 形态；提取不到返回
     * null，整源标记需人工适配。
     */
    private fun extractJsMediaRegex(js: String): String? {
        val literal = Regex("""/((?:\\.|[^/\\\n])*(?:m3u8|mp4)(?:\\.|[^/\\\n])*)/[gimsuy]*""")
            .find(js)?.groupValues?.get(1)
            ?: Regex("""RegExp\(\s*["']([^"']*(?:m3u8|mp4)[^"']*)["']""")
                .find(js)?.groupValues?.get(1)
            ?: return null
        val pattern = literal.replace("\\/", "/")
        val withGroup = ensureCaptureGroup(pattern) ?: return null
        return withGroup.takeIf { DeclarativeAdapter.isSafeRegex(it) }
    }

    /** 正则无捕获组时整体包一层组（播放正则取 group 1 为流地址）。 */
    private fun ensureCaptureGroup(pattern: String): String? {
        val p = pattern.trim()
        if (p.isEmpty() || p.length > 250) return null
        val hasGroup = Regex("""(?<!\\)\((?!\?)""").containsMatchIn(p)
        return if (hasGroup) p else "($p)"
    }
}
