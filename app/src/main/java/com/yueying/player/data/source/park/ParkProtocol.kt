package com.yueying.player.data.source.park

import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hentai-Park 插件协议的纯逻辑层（自写兼容实现，只借协议规格，不含上游代码）：
 * manifest 解析/校验、域名白名单、结果映射、错误码映射、仓库 index 解析、
 * imageDecrypt 解密。全部可离线单测，不依赖 Android/WebView。
 *
 * 插件源 id 恒为 `park-<key>` 前缀：模式隔离 fail-closed 靠前缀判定
 * （见 LibraryStore.inScope / HomeScreen.isAdultSource），普通模式连名称都不出现。
 */

const val PARK_ID_PREFIX = "park-"
const val PARK_MAX_SCRIPT_BYTES = 2 * 1024 * 1024
const val PARK_MAX_INDEX_BYTES = 4 * 1024 * 1024

fun isParkSourceId(id: String): Boolean = id.startsWith(PARK_ID_PREFIX)

/** 插件 manifest（沙盒执行 Park.register 后由垫片抽取的 JSON 形态）。 */
data class ParkManifest(
    val key: String,
    val name: String,
    val version: String,
    val type: String, // comic | video | voice | novel | tavern | game | article
    val category: String?,
    val homepage: String?,
    val domains: List<String>,
    val defaultFeed: String?,
    val feeds: List<ParkFeed>,
    val methods: Set<String>,
    val settingsDefaults: Map<String, JsonElement>,
    val imageDecrypt: ParkImageDecrypt?,
    val imageHeaders: Map<String, String>,
    /** MVP 未实现但插件声明了的能力（account/subscription/webVideo/动态筛选…），安装确认时明示降级。 */
    val degraded: List<String>,
    /** 原始 manifest JSON（落盘，启动时免 WebView 重建）。 */
    val rawJson: String,
) {
    val sourceId: String get() = PARK_ID_PREFIX + key

    /** 能力声明驱动 UI：只声明 MVP 真正实现的能力，未实现不冒充。 */
    fun capabilities(): Set<Capability> {
        val caps = mutableSetOf<Capability>()
        if ("feed" in methods) caps += Capability.LIST
        if ("search" in methods) caps += Capability.SEARCH
        if ("detail" in methods) caps += Capability.DETAIL
        if ("videos" in methods) caps += Capability.PLAY
        if (type == "article" || type == "comic" || type == "novel" ||
            "chapter" in methods || "textChapter" in methods) caps += Capability.ARTICLE
        return caps
    }

    fun toSourceManifest(): SourceManifest = SourceManifest(
        id = sourceId,
        name = name,
        type = "park",
        baseUrls = listOfNotNull(homepage).ifEmpty {
            domains.firstOrNull()?.let { listOf("https://$it") } ?: emptyList()
        },
        note = "Park 插件 v$version" +
            if (degraded.isNotEmpty()) "（降级：${degraded.joinToString("、")}）" else "",
        capabilities = capabilities(),
        adapter = "park",
        options = mapOf("key" to key, "version" to version, "parkType" to type),
    )

    fun contentType(): ContentType = when (type) {
        "article" -> ContentType.ARTICLE
        "comic" -> ContentType.GALLERY
        "novel" -> ContentType.ARTICLE
        else -> ContentType.VIDEO
    }
}

data class ParkFeed(val key: String, val label: String, val hasDynamicOptions: Boolean)

sealed interface ParkImageDecrypt {
    data class AesCbc(val key: String, val iv: String) : ParkImageDecrypt
    data class Xor(val key: String) : ParkImageDecrypt
    data object BaseEnvelope : ParkImageDecrypt
}

private val PARK_KEY_RE = Regex("^[A-Za-z0-9_-]{1,100}$")
private val PARK_DOMAIN_RE = Regex(
    "^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")
private val PARK_VERSION_RE = Regex("^\\d+\\.\\d+\\.\\d+$")

/** MVP 已实现方法集；其余声明方法进 degraded 明示，不静默假装支持。 */
val PARK_MVP_METHODS = setOf(
    "feed", "search", "detail", "videos", "chapter", "textChapter", "init",
)
private val PARK_DEGRADED_LABELS = mapOf(
    "account" to "账号登录", "subscription" to "订阅", "webVideo" to "网页播放",
    "filterOptions" to "动态筛选", "searchSuggestions" to "搜索联想",
    "comments" to "评论", "interaction" to "原站互动", "related" to "关联作品",
    "resolveImage" to "延迟图片解析", "thumbnails" to "预览缩略图",
    "onlineGame" to "在线游戏", "gameResources" to "游戏资源",
    "reverseSearch" to "图片反搜", "rankings" to "排行榜",
    "updateSubscriptions" to "更新订阅", "searchLink" to "链接直达",
    "resolveLink" to "分享链接解析", "random" to "随机作品",
    "voiceDirectory" to "音声目录",
)

/**
 * 解析垫片抽取的 manifest JSON。校验失败抛 IllegalArgumentException（消息可直接展示）：
 * key 形态、domains 非空且为可注册域名形态、feeds/methods 基本形态。
 * domains 缺省时从 homepage 推导（协议允许省略）；推导不出则拒绝安装——
 * 白名单是安全边界，不能没有。
 */
fun parseParkManifest(jsonText: String): ParkManifest {
    val root = runCatching { Json.parseToJsonElement(jsonText).jsonObject }
        .getOrElse { throw IllegalArgumentException("插件 manifest 不是有效 JSON") }
    fun str(k: String): String? = root[k]?.jsonPrimitive?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
    val key = str("key")?.takeIf { PARK_KEY_RE.matches(it) && it != "_app" }
        ?: throw IllegalArgumentException("插件 key 无效（须为 1–100 位字母/数字/_/-）")
    val name = str("name")?.take(60)
        ?: throw IllegalArgumentException("插件缺少名称")
    val version = str("version")?.takeIf { PARK_VERSION_RE.matches(it) }
        ?: throw IllegalArgumentException("插件版本无效（须为三段数字）")
    val type = str("type") ?: "video"
    val homepage = str("homepage")?.takeIf {
        it.startsWith("https://") || it.startsWith("http://")
    }
    var domains = (root["domains"] as? JsonArray).orEmpty()
        .mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.lowercase() }
        .map { it.removePrefix("*.").trimEnd('.') }
        .filter { PARK_DOMAIN_RE.matches(it) }
        .distinct().take(32)
    if (domains.isEmpty()) {
        val host = homepage?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }
        if (host != null && PARK_DOMAIN_RE.matches(host)) domains = listOf(host)
    }
    if (domains.isEmpty()) throw IllegalArgumentException(
        "插件未声明有效 domains，无法建立域名白名单，拒绝安装")
    val feeds = (root["feeds"] as? JsonArray).orEmpty().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val fk = o["key"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val label = o["label"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: fk
        val dynamic = (o["options"] as? JsonArray).orEmpty().any { opt ->
            (opt as? JsonObject)?.get("dynamic")?.jsonPrimitive?.booleanOrNull == true
        }
        ParkFeed(fk, label.take(40), dynamic)
    }.distinctBy { it.key }.take(64)
    val methods = (root["methods"] as? JsonArray).orEmpty()
        .mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
    if (methods.none { it in setOf("feed", "search", "detail") }) {
        throw IllegalArgumentException("插件未实现 feed/search/detail 任一方法，MVP 无法接入")
    }
    val settingsDefaults = (root["settings"] as? JsonArray).orEmpty()
        .mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val k = o["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val d = o["default"] ?: return@mapNotNull null
            k to d
        }.toMap()
    val imageDecrypt = (root["imageDecrypt"] as? JsonObject)?.let { o ->
        when (o["type"]?.jsonPrimitive?.contentOrNull) {
            "aes-cbc" -> {
                val k = o["key"]?.jsonPrimitive?.contentOrNull
                val iv = o["iv"]?.jsonPrimitive?.contentOrNull
                if (k != null && iv != null &&
                    k.toByteArray(Charsets.UTF_8).size in setOf(16, 24, 32) &&
                    iv.toByteArray(Charsets.UTF_8).size == 16)
                    ParkImageDecrypt.AesCbc(k, iv) else null
            }
            "xor" -> o["key"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.toByteArray(Charsets.UTF_8).size in 1..256 }
                ?.let { ParkImageDecrypt.Xor(it) }
            "base-envelope" -> ParkImageDecrypt.BaseEnvelope
            else -> null
        }
    }
    val imageHeaders = (root["imageHeaders"] as? JsonObject)?.entries
        ?.mapNotNull { (k, v) ->
            v.jsonPrimitive.contentOrNull?.let { k to it }
        }?.toMap() ?: emptyMap()
    val degraded = buildList {
        for ((m, label) in PARK_DEGRADED_LABELS) {
            if (m in methods || root[m] != null) add(label)
        }
        if (feeds.any { it.hasDynamicOptions } && "动态筛选" !in this) add("动态筛选")
        if (root["searchFilters"] != null) add("搜索筛选")
        if (type !in setOf("video", "article", "comic", "novel")) add("类型 $type")
    }.distinct()
    return ParkManifest(
        key = key, name = name, version = version, type = type,
        category = str("category"), homepage = homepage, domains = domains,
        defaultFeed = str("defaultFeed"), feeds = feeds, methods = methods,
        settingsDefaults = settingsDefaults, imageDecrypt = imageDecrypt,
        imageHeaders = imageHeaders, degraded = degraded, rawJson = jsonText,
    )
}

/**
 * 域名白名单校验（Kotlin 侧强制，不信任 JS 自律）：
 * 仅 https（http 仅当域名在白名单内也放行——部分站发布页/镜像仍 http；
 * 但拒绝 userinfo、非默认端口、私网/localhost 形态）。
 * host 须等于声明域名或其子域。
 */
fun parkUrlAllowed(url: String, domains: List<String>): Boolean {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "https" && scheme != "http") return false
    if (uri.userInfo != null) return false
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
    if (host == "localhost" || host.endsWith(".local")) return false
    if (host.all { it.isDigit() || it == '.' } || ':' in host) return false // IP 直连拒绝
    val port = uri.port
    if (port > 0 && port != 443 && port != 80) return false
    return domains.any { d -> host == d || host.endsWith(".$d") }
}

/** 仓库 index.json 条目。 */
data class ParkIndexEntry(
    val key: String, val name: String, val version: String,
    val url: String, val sha256: String?, val description: String?,
    /** 官方 index 字段：type/category/minAppVersion/metadataOnly，
     * 旧仓缺失时为空/false，浏览页据此标注类型与宿主支持情况。 */
    val type: String? = null, val category: String? = null,
    val minAppVersion: String? = null, val metadataOnly: Boolean = false,
) {
    /** 宿主已实现内容类型（与 manifest degraded 判定一致）。 */
    val hostSupported: Boolean
        get() = type == null ||
            type in setOf("video", "article", "comic", "novel")
}

fun parseParkIndex(jsonText: String, indexUrl: String): List<ParkIndexEntry> {
    val root = runCatching { Json.parseToJsonElement(jsonText).jsonObject }
        .getOrElse { throw IllegalArgumentException("仓库 index.json 不是有效 JSON") }
    val sources = (root["sources"] as? JsonArray)
        ?: throw IllegalArgumentException("仓库 index.json 缺少 sources 数组")
    return sources.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
        val key = s("key")?.takeIf { PARK_KEY_RE.matches(it) } ?: return@mapNotNull null
        val rawUrl = s("url") ?: s("file")?.let { file ->
            runCatching { URI(indexUrl).resolve(file).toString() }.getOrNull()
        } ?: return@mapNotNull null
        if (!rawUrl.startsWith("https://")) return@mapNotNull null
        ParkIndexEntry(
            key = key,
            name = (s("name") ?: key).take(60),
            version = s("version") ?: "",
            url = rawUrl,
            sha256 = s("sha256")?.lowercase()
                ?.takeIf { it.matches(Regex("^[0-9a-f]{64}$")) },
            description = s("description")?.take(120),
            type = s("type")?.take(24),
            category = s("category")?.take(24),
            minAppVersion = s("minAppVersion")?.take(24),
            metadataOnly = o["metadataOnly"]?.jsonPrimitive
                ?.contentOrNull == "true",
        )
    }.distinctBy { it.key }.take(500)
}

/** 三段版本比较：a>b 正、a<b 负、相等 0；格式无效按字符串比。 */
fun compareParkVersions(a: String, b: String): Int {
    val pa = a.split('.').map { it.toIntOrNull() }
    val pb = b.split('.').map { it.toIntOrNull() }
    if (pa.size != 3 || pb.size != 3 || pa.any { it == null } || pb.any { it == null }) {
        return a.compareTo(b)
    }
    for (i in 0..2) {
        val c = pa[i]!!.compareTo(pb[i]!!)
        if (c != 0) return c
    }
    return 0
}

fun parkSha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/** Park 错误码 → SourceError（协议错误码表映射）。 */
fun parkErrorToSource(code: String?, message: String, httpStatus: Int? = null): SourceException {
    val kind = when (code?.uppercase()) {
        "NETWORK", "TIMEOUT" -> if (code.equals("TIMEOUT", true))
            SourceError.TIMEOUT else SourceError.NETWORK
        "NOT_FOUND" -> SourceError.NOT_FOUND
        "LOGIN_REQUIRED" -> SourceError.LOGIN_REQUIRED
        "BLOCKED", "CLOUDFLARE", "CONFIRM_REQUIRED" -> SourceError.BLOCKED
        "PARSE" -> SourceError.PARSE
        "CONFIG" -> SourceError.CONFIG
        "UNSUPPORTED" -> SourceError.UNSUPPORTED
        "HTTP" -> SourceError.HTTP
        else -> SourceError.UNKNOWN
    }
    val msg = when (code?.uppercase()) {
        "CLOUDFLARE" -> "站点需要人机验证（插件宿主暂不支持验证页）"
        "CONFIRM_REQUIRED" -> "站点需要访问确认（插件宿主暂不支持确认页）"
        else -> message.ifBlank { "插件调用失败" }
    }
    return SourceException(kind, msg, httpStatus = httpStatus)
}

// ---- 结果映射（插件 JSON → 悦影模型）----

private fun JsonObject.str(k: String): String? =
    this[k]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.strOrNum(k: String): String? {
    val p = this[k]?.jsonPrimitive ?: return null
    return (p.contentOrNull ?: p.doubleOrNull?.let {
        if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString()
    })?.trim()?.takeIf { it.isNotEmpty() }
}

fun parkItemFromJson(o: JsonObject, manifest: ParkManifest): Item? {
    val id = o.strOrNum("id") ?: return null
    val title = o.str("title") ?: return null
    val cover = o.str("cover")?.takeIf {
        it.startsWith("https://") || it.startsWith("http://")
    } ?: (o["coverImages"] as? JsonArray)?.firstOrNull()
        ?.jsonPrimitive?.contentOrNull
        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    val subtitle = o.str("subtitle") ?: listOfNotNull(
        (o["duration"] as? JsonPrimitive)?.takeIf { it.isString }
            ?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: o["duration"]?.jsonPrimitive?.doubleOrNull
            ?.let { parkFormatDuration(it.toLong()) },
        o.str("badge"),
        (o["authors"] as? JsonArray)?.mapNotNull {
            it.jsonPrimitive.contentOrNull
        }?.takeIf { it.isNotEmpty() }?.joinToString("、"),
    ).joinToString(" · ").takeIf { it.isNotEmpty() }
    val mediaKind = o.str("mediaKind")
    val type = when (mediaKind) {
        "article", "novel" -> ContentType.ARTICLE
        "comic" -> ContentType.GALLERY
        "video", "voice" -> ContentType.VIDEO
        else -> manifest.contentType()
    }
    return Item(
        ref = ItemRef(manifest.sourceId, id),
        title = title,
        coverUrl = cover,
        type = type,
        subtitle = subtitle,
    )
}

fun parkFormatDuration(sec: Long): String {
    if (sec <= 0) return ""
    val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** feed/search 返回 {items,hasNext,cursor} 或 {sections:[{title,items}]}。 */
fun parkPageFromJson(root: JsonElement, manifest: ParkManifest): Page<Item> {
    val o = root as? JsonObject
        ?: throw SourceException(SourceError.PARSE, "插件列表返回格式无效")
    val items = mutableListOf<Item>()
    (o["items"] as? JsonArray)?.forEach { el ->
        (el as? JsonObject)?.let { parkItemFromJson(it, manifest)?.let(items::add) }
    }
    if (items.isEmpty()) {
        (o["sections"] as? JsonArray)?.forEach { sec ->
            ((sec as? JsonObject)?.get("items") as? JsonArray)?.forEach { el ->
                (el as? JsonObject)?.let { parkItemFromJson(it, manifest)?.let(items::add) }
            }
        }
    }
    val hasNext = o["hasNext"]?.jsonPrimitive?.booleanOrNull ?: false
    val cursor = o.strOrNum("cursor")
    return Page(items, hasNext, cursor)
}

/**
 * detail 映射：chapters → 单线路剧集（video/novel/comic 通用）；
 * article 的 blocks 不进 Detail（由 article() 单独取，DetailScreen 按
 * ARTICLE 能力调 article()）；无 chapters 时给单集占位（videos(id,'_')）。
 */
fun parkDetailFromJson(root: JsonElement, manifest: ParkManifest, itemId: String): Detail {
    val o = root as? JsonObject
        ?: throw SourceException(SourceError.PARSE, "插件详情返回格式无效")
    val item = parkItemFromJson(o, manifest)
        ?: Item(ItemRef(manifest.sourceId, itemId), o.str("title") ?: itemId,
            type = manifest.contentType())
    val chapters = (o["chapters"] as? JsonArray).orEmpty().mapNotNull { el ->
        val c = el as? JsonObject ?: return@mapNotNull null
        val cid = c.strOrNum("id") ?: return@mapNotNull null
        cid to (c.str("title") ?: cid)
    }
    // article 正文视频块 → 选集线路（DetailScreen 点海报播首集，
    // resolve 以 episodeId=块视频 id 调 videos(itemId, episodeId)）
    val blockVideos = (o["blocks"] as? JsonArray).orEmpty().mapNotNull { el ->
        val b = el as? JsonObject ?: return@mapNotNull null
        if (b.str("type") != "video") null else b.strOrNum("id")
    }
    val lines = when {
        chapters.isNotEmpty() -> listOf(PlayLine("park", "播放", chapters.mapIndexed { i, (cid, title) ->
            Episode(EpisodeRef(manifest.sourceId, itemId, "park", cid), title, i)
        }))
        blockVideos.isNotEmpty() -> listOf(PlayLine("park", "视频",
            blockVideos.mapIndexed { i, vid ->
                Episode(EpisodeRef(manifest.sourceId, itemId, "park", vid),
                    if (blockVideos.size == 1) "播放" else "视频${i + 1}", i)
            }))
        manifest.type == "article" -> emptyList()
        else -> {
            val single = o.strOrNum("singleChapterId") ?: "_"
            listOf(PlayLine("park", "播放", listOf(
                Episode(EpisodeRef(manifest.sourceId, itemId, "park", single), "播放", 0))))
        }
    }
    val desc = o.str("description") ?: (o["tags"] as? JsonArray)?.flatMap { g ->
        ((g as? JsonObject)?.get("tags") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("name") }
    }?.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    return Detail(item, desc, lines)
}

/** videos() 返回 [{quality,label,url,headers,format,preferred}] → Stream 列表（preferred 优先）。 */
fun parkStreamsFromJson(root: JsonElement): List<Stream> {
    val arr = root as? JsonArray
        ?: throw SourceException(SourceError.PARSE, "插件取流返回格式无效")
    val streams = arr.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val url = o.str("url")?.takeIf {
            it.startsWith("https://") || it.startsWith("http://")
        } ?: return@mapNotNull null
        val headers = (o["headers"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            v.jsonPrimitive.contentOrNull?.let { k to it }
        }?.toMap() ?: emptyMap()
        val label = o.str("label") ?: o["quality"]?.jsonPrimitive?.intOrNull
            ?.let { "${it}P" }
        val preferred = o["preferred"]?.jsonPrimitive?.booleanOrNull == true
        Triple(preferred, o["quality"]?.jsonPrimitive?.intOrNull ?: 0,
            Stream(url, headers, quality = label))
    }
    if (streams.isEmpty()) {
        throw SourceException(SourceError.EMPTY, "插件未返回可用播放地址")
    }
    return streams.sortedWith(
        compareByDescending<Triple<Boolean, Int, Stream>> { it.first }
            .thenByDescending { it.second }
    ).map { it.third }
}

/** detail.blocks（article）→ ContentBlock；video 块以 episodeId 编码进 url 占位，resolve 时还原。 */
const val PARK_VIDEO_BLOCK_PREFIX = "park-video://"

fun parkBlocksFromDetail(root: JsonElement): List<ContentBlock> {
    val o = root as? JsonObject ?: return emptyList()
    val blocks = (o["blocks"] as? JsonArray).orEmpty().mapNotNull { el ->
        val b = el as? JsonObject ?: return@mapNotNull null
        when (b.str("type")) {
            "text" -> b.str("text")?.let { ContentBlock.Paragraph(it) }
            "image" -> b.str("url")?.takeIf {
                it.startsWith("https://") || it.startsWith("http://")
            }?.let { ContentBlock.Image(it) }
            "video" -> b.strOrNum("id")?.let { vid ->
                ContentBlock.Video(PARK_VIDEO_BLOCK_PREFIX + vid,
                    b.str("preview")?.takeIf { it.startsWith("http") })
            }
            else -> null
        }
    }
    return blocks
}

/** chapter() {pages:[{url}]} → 图片块；textChapter() {title,paragraphs} → 段落块。 */
fun parkChapterBlocks(root: JsonElement): List<ContentBlock> {
    val o = root as? JsonObject
        ?: throw SourceException(SourceError.PARSE, "插件章节返回格式无效")
    (o["paragraphs"] as? JsonArray)?.let { paras ->
        val out = mutableListOf<ContentBlock>()
        o.str("title")?.let { out += ContentBlock.Heading(it) }
        paras.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
            .filter { it.isNotEmpty() }
            .forEach { out += ContentBlock.Paragraph(it) }
        if (out.isEmpty()) throw SourceException(SourceError.EMPTY, "章节正文为空")
        return out
    }
    val pages = (o["pages"] as? JsonArray).orEmpty().mapNotNull { el ->
        val p = el as? JsonObject ?: return@mapNotNull null
        p.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?.let { ContentBlock.Image(it) }
    }
    if (pages.isEmpty()) throw SourceException(
        SourceError.UNSUPPORTED, "章节图片需延迟解析（resolveImage），MVP 暂不支持")
    return pages
}

fun parkCategories(manifest: ParkManifest): List<Category> {
    if (manifest.feeds.isEmpty()) return listOf(Category("", "推荐"))
    val ordered = manifest.feeds.sortedByDescending { it.key == manifest.defaultFeed }
    return ordered.map { Category(it.key, it.label) }
}

// ---- imageDecrypt ----

/** 图片魔数判定（明文直接放行，密文才解密）。 */
fun parkLooksLikeImage(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    fun u(i: Int) = bytes[i].toInt() and 0xFF
    return when {
        u(0) == 0xFF && u(1) == 0xD8 -> true // JPEG
        u(0) == 0x89 && u(1) == 0x50 && u(2) == 0x4E && u(3) == 0x47 -> true // PNG
        bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "GIF8" -> true
        bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
            bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP" -> true
        bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp" -> true // AVIF/HEIC
        else -> false
    }
}

/**
 * 按 imageDecrypt 规则解密；明文图片原样返回，解密后仍非图片抛异常。
 * aes-cbc：UTF-8 key/iv；xor：Base64 文本逐字节循环 XOR（协议定义）；
 * base-envelope：`base:<key>:<mime>:<urlsafe-base64-ct>`，SHA-256(key) 作
 * AES-256-ECB 密钥。
 */
fun parkDecryptImage(rule: ParkImageDecrypt, raw: ByteArray): ByteArray {
    if (parkLooksLikeImage(raw)) return raw
    val out = when (rule) {
        is ParkImageDecrypt.AesCbc -> Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE,
                SecretKeySpec(rule.key.toByteArray(Charsets.UTF_8), "AES"),
                IvParameterSpec(rule.iv.toByteArray(Charsets.UTF_8)))
        }.doFinal(raw)
        is ParkImageDecrypt.Xor -> {
            val text = raw.toString(Charsets.UTF_8).trim()
            val decoded = runCatching { Base64.getDecoder().decode(text) }
                .getOrElse { raw }
            val k = rule.key.toByteArray(Charsets.UTF_8)
            ByteArray(decoded.size) { i ->
                (decoded[i].toInt() xor k[i % k.size].toInt()).toByte()
            }
        }
        is ParkImageDecrypt.BaseEnvelope -> {
            val text = raw.toString(Charsets.UTF_8).trim()
            val parts = text.split(":", limit = 4)
            require(parts.size == 4 && parts[0] == "base") { "base-envelope 格式无效" }
            val key = MessageDigest.getInstance("SHA-256")
                .digest(parts[1].toByteArray(Charsets.UTF_8))
            val ct = Base64.getUrlDecoder().decode(parts[3])
            Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            }.doFinal(ct)
        }
    }
    require(parkLooksLikeImage(out)) { "图片解密后仍非图片格式" }
    return out
}

/**
 * 已装插件 imageDecrypt 规则注册表：封面/正文图 URL 不带源 id，
 * 拦截器在响应非图片魔数时逐条试解密（规则数=已装插件数，通常个位数）。
 */
object ParkImageRules {
    @Volatile private var rules: List<ParkImageDecrypt> = emptyList()
    fun set(newRules: List<ParkImageDecrypt>) { rules = newRules.distinct() }
    fun current(): List<ParkImageDecrypt> = rules
    fun tryDecrypt(raw: ByteArray): ByteArray? {
        if (parkLooksLikeImage(raw)) return null
        for (rule in rules) {
            runCatching { return parkDecryptImage(rule, raw) }
        }
        return null
    }
}
