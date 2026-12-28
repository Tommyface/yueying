package com.yueying.player.data.source

import com.yueying.player.domain.model.Stream
import com.yueying.player.domain.model.SubtitleTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import java.net.URLDecoder

/**
 * Extractor 注册表（P1-10）：player_aaaa / DPlayer data-config / 直链 /
 * iframe / 嗅探从各适配器与 MainActivity 散点收编为跨源提取器。
 *
 * 分工（Provider/Extractor 分离）：适配器（Provider）只负责拿到播放页
 * HTML/URL，提取器负责从页面里抽 Stream；新站同类播放器只选提取器，
 * 不再复制正则。提取器为纯函数（嗅探除外，见 ui/Sniff.kt 的
 * SniffExtractor），可用样本离线回归。
 *
 * 顺序即优先级：结构化配置（player_aaaa/DPlayer）先于裸直链正则，
 * 防广告/预览 m3u8 抢先命中。
 */
data class ExtractRequest(
    val html: String,
    /** 页面 URL（相对地址补全/Referer 兜底），未知可空。 */
    val pageUrl: String = "",
    /** 随流带回的请求头（Referer/UA；Cookie 由调用方按同域纪律决定是否带）。 */
    val headers: Map<String, String> = emptyMap(),
    /** player_aaaa 取值字段（规则 urlFields），默认 url/playurl。 */
    val urlFields: List<String> = listOf("url", "playurl"),
    /** 规则 playRegex（已过 DeclarativeAdapter.isSafeRegex 的才传入）。 */
    val playRegex: Regex? = null,
)

interface StreamExtractor {
    val id: String
    fun extract(request: ExtractRequest): List<Stream>
}

/**
 * 外挂字幕提取（P2-19）：HTML `<track>` 标签 + 结构化配置里的
 * subtitle/subtitles 字段（字符串 / 对象 / 数组三种形态）。
 * 纯函数、按 URL 去重；相对地址按 pageUrl 补全。无字幕返回空，
 * 不影响既有流提取结果。
 */
object SubtitleExtractor {

    fun fromHtml(html: String, pageUrl: String = ""): List<SubtitleTrack> {
        if (!html.contains("<track", ignoreCase = true)) return emptyList()
        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return emptyList()
        return doc.select("track[src]").mapNotNull { el ->
            val kind = el.attr("kind").lowercase()
            if (kind.isNotEmpty() && kind != "subtitles" && kind != "captions") {
                return@mapNotNull null
            }
            val url = resolve(el.attr("src"), pageUrl) ?: return@mapNotNull null
            SubtitleTrack(
                url = url,
                language = el.attr("srclang").takeIf { it.isNotBlank() },
                label = el.attr("label").takeIf { it.isNotBlank() },
                isDefault = el.hasAttr("default"),
            )
        }.distinctBy { it.url }
    }

    /** 配置字段值：字符串 URL / {url,label,language,type} / 上述数组。 */
    fun fromJsonValue(value: JsonElement?, pageUrl: String = ""): List<SubtitleTrack> {
        return when (value) {
            is JsonArray -> value.flatMap { fromJsonValue(it, pageUrl) }
                .distinctBy { it.url }
            is JsonObject -> {
                fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
                    (value[k] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                val url = str("url", "src", "file")?.let { resolve(it, pageUrl) }
                    ?: return emptyList()
                listOf(SubtitleTrack(
                    url = url,
                    language = str("language", "lang", "srclang"),
                    label = str("label", "name", "title"),
                    mimeType = str("type", "mimeType", "mime"),
                ))
            }
            is kotlinx.serialization.json.JsonPrimitive -> {
                val raw = value.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return emptyList()
                // 裸字符串只认带字幕扩展名的地址，防把开关/语言码误当 URL
                val path = raw.substringBefore('?').lowercase()
                if (!listOf(".vtt", ".srt", ".ass", ".ssa", ".ttml")
                        .any { path.endsWith(it) }) return emptyList()
                resolve(raw, pageUrl)?.let { listOf(SubtitleTrack(url = it)) }
                    ?: emptyList()
            }
            else -> emptyList()
        }
    }

    /** 合并多来源字幕并去重（先到优先，保留其 label/language）。 */
    fun merge(vararg lists: List<SubtitleTrack>): List<SubtitleTrack> =
        lists.flatMap { it }.distinctBy { it.url }

    fun resolve(raw: String, pageUrl: String): String? {
        val u = raw.trim().replace("\\/", "/")
            .takeIf { it.isNotBlank() } ?: return null
        return when {
            u.startsWith("http://") || u.startsWith("https://") -> u
            u.startsWith("//") -> "https:$u"
            pageUrl.startsWith("http") -> runCatching {
                java.net.URI(pageUrl).resolve(u).toString()
            }.getOrNull()?.takeIf { it.startsWith("http") }
            else -> null
        }
    }
}

/** MacCMS player_aaaa JSON：encrypt 0=明文 1=URLDecode 2=Base64+URLDecode。 */
object PlayerAaaaExtractor : StreamExtractor {
    override val id = "player_aaaa"

    override fun extract(request: ExtractRequest): List<Stream> {
        val jsonText = extractJsonObject(request.html, "player_aaaa") ?: return emptyList()
        val obj = runCatching { Json.parseToJsonElement(jsonText).jsonObject }
            .getOrNull()
        if (obj == null) {
            // JSON 不规范（尾逗号/单引号等）时正则兜底（花果旧 parsePlayMedia 语义）
            for (field in request.urlFields.ifEmpty { listOf("url") }) {
                val u = Regex(""""$field"\s*:\s*"([^"]+)"""").find(jsonText)
                    ?.groupValues?.get(1)?.replace("\\/", "/")
                    ?.takeIf { it.startsWith("http") }
                if (u != null) return listOf(Stream(u, request.headers,
                    subtitles = SubtitleExtractor.fromHtml(
                        request.html, request.pageUrl)))
            }
            return emptyList()
        }
        val encrypt = obj["encrypt"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        // 字幕字段（P2-19）：不同 MacCMS 模板字段名不一，逐个试
        val subtitles = SubtitleExtractor.merge(
            listOf("subtitle", "subtitles", "subtitle_url", "sub_url")
                .flatMap { SubtitleExtractor.fromJsonValue(obj[it], request.pageUrl) },
            SubtitleExtractor.fromHtml(request.html, request.pageUrl),
        )
        for (field in request.urlFields.ifEmpty { listOf("url") }) {
            val raw = obj[field]?.jsonPrimitive?.contentOrNull ?: continue
            val url = decodePlayUrl(raw, encrypt)
            if (url.startsWith("http")) {
                return listOf(Stream(url, request.headers, subtitles = subtitles))
            }
        }
        return emptyList()
    }

    fun decodePlayUrl(raw: String, encrypt: Int): String = when (encrypt) {
        1 -> runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        2 -> runCatching {
            URLDecoder.decode(String(java.util.Base64.getMimeDecoder().decode(raw)), "UTF-8")
        }.getOrDefault(raw)
        else -> raw
    }

    /** 从 marker 后第一个 { 开始按括号配平提取完整 JSON 对象（处理嵌套对象）。 */
    fun extractJsonObject(html: String, marker: String): String? {
        val start = html.indexOf(marker)
        if (start < 0) return null
        val brace = html.indexOf('{', start)
        if (brace < 0) return null
        var depth = 0; var inString = false; var escaped = false
        for (i in brace until html.length) {
            val c = html[i]
            when {
                escaped -> escaped = false
                c == '\\' && inString -> escaped = true
                c == '"' -> inString = !inString
                !inString && c == '{' -> depth++
                !inString && c == '}' -> {
                    depth--; if (depth == 0) return html.substring(brace, i + 1)
                }
            }
        }
        return null
    }
}

/** DPlayer `.dplayer[data-config]`：video.url + video.pic（图文站多段视频）。 */
object DPlayerExtractor : StreamExtractor {
    override val id = "dplayer"

    /** 返回 (url, pic) 对，去重、只留 http；pic 缺失为空串（与旧 parseVideos 一致）。 */
    fun extractPairs(html: String): List<Pair<String, String>> {
        val doc = Jsoup.parse(html)
        val seen = mutableSetOf<String>()
        return doc.select(".dplayer").mapNotNull { el ->
            val cfg = runCatching {
                Json.parseToJsonElement(el.attr("data-config")) as JsonObject
            }.getOrNull() ?: return@mapNotNull null
            val video = cfg["video"] as? JsonObject ?: return@mapNotNull null
            fun str(k: String) = (video[k] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.takeIf { it.isNotBlank() }
            val url = str("url") ?: return@mapNotNull null
            if (!url.startsWith("http") || !seen.add(url)) return@mapNotNull null
            url to (str("pic") ?: "")
        }
    }

    override fun extract(request: ExtractRequest): List<Stream> {
        // 与 extractPairs 同序去重，但逐个带上该 DPlayer 配置里的字幕
        // （subtitle: {url,type}，P2-19）；页面级 <track> 兜底合并
        val pageSubs = SubtitleExtractor.fromHtml(request.html, request.pageUrl)
        val doc = Jsoup.parse(request.html)
        val seen = mutableSetOf<String>()
        return doc.select(".dplayer").mapNotNull { el ->
            val cfg = runCatching {
                Json.parseToJsonElement(el.attr("data-config")) as JsonObject
            }.getOrNull() ?: return@mapNotNull null
            val video = cfg["video"] as? JsonObject ?: return@mapNotNull null
            val url = (video["url"] as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (!url.startsWith("http") || !seen.add(url)) return@mapNotNull null
            val subs = SubtitleExtractor.merge(
                SubtitleExtractor.fromJsonValue(cfg["subtitle"], request.pageUrl),
                SubtitleExtractor.fromJsonValue(cfg["subtitles"], request.pageUrl),
                SubtitleExtractor.fromJsonValue(video["subtitle"], request.pageUrl),
                pageSubs,
            )
            Stream(url, request.headers, subtitles = subs)
        }
    }
}

/**
 * 直链：规则 playRegex 优先，其次页面内任意 m3u8/mp4/mpd
 * （旧 Declarative/花果兜底）。mpd 为 DASH 清单（P2-18）：先提取
 * 成流，播放层按 DASH 依赖是否就绪决定播放或明确报错，不在此丢弃。
 */
object DirectMediaExtractor : StreamExtractor {
    override val id = "direct"

    private val M3U8 = Regex("""https?://[^"'\s]+\.m3u8[^"'\s]*""")
    private val MPD = Regex("""https?://[^"'\s]+\.mpd[^"'\s]*""")
    private val MEDIA = Regex("""(https?://[^\s"'<>]+?\.(?:m3u8|mp4|mpd)(?:\?[^\s"'<>]*)?)""")

    override fun extract(request: ExtractRequest): List<Stream> {
        val subs = SubtitleExtractor.fromHtml(request.html, request.pageUrl)
        request.playRegex?.find(request.html.take(512 * 1024))
            ?.groupValues?.getOrNull(1)?.let {
                return listOf(Stream(it.replace("\\/", "/"), request.headers,
                    subtitles = subs))
            }
        // m3u8 优先于 mpd：同页双格式时 HLS 已有依赖可直接播（P2-18）
        (M3U8.find(request.html) ?: MPD.find(request.html))?.value?.let {
            return listOf(Stream(it.replace("\\/", "/"), request.headers,
                subtitles = subs))
        }
        return emptyList()
    }

    /** m3u8+mp4+mpd 版（花果旧 parsePlayMedia 兜底语义）。 */
    fun extractAnyMedia(request: ExtractRequest): List<Stream> {
        MEDIA.find(request.html.replace("\\/", "/"))?.groupValues?.get(1)?.let {
            return listOf(Stream(it, request.headers,
                subtitles = SubtitleExtractor.fromHtml(
                    request.html, request.pageUrl)))
        }
        return emptyList()
    }
}

/** iframe 播放框：只负责找出内层页 URL，跟进抓取仍由适配器/Provider 做。 */
object IframeExtractor : StreamExtractor {
    override val id = "iframe"

    private val IFRAME = Regex("""<iframe[^>]+src=["']?([^"'\s>]+)""", RegexOption.IGNORE_CASE)

    /** 首个 iframe src（相对地址按 pageUrl 补全）；无则 null。 */
    fun iframeUrl(html: String, pageUrl: String = ""): String? {
        val raw = IFRAME.find(html)?.groupValues?.get(1)
            ?.replace("&amp;", "&")?.takeIf { it.isNotBlank() } ?: return null
        return when {
            raw.startsWith("http") -> raw
            raw.startsWith("//") -> "https:$raw"
            pageUrl.startsWith("http") -> runCatching {
                java.net.URI(pageUrl).resolve(raw).toString()
            }.getOrNull()
            else -> null
        }
    }

    /** iframe 本身不是 Stream：extract 恒空，调用方用 [iframeUrl] 跟进一层再提取。 */
    override fun extract(request: ExtractRequest): List<Stream> = emptyList()
}

/**
 * 提取器注册表：按 id 取、按序试。嗅探提取器在 ui 层注册
 * （ui/Sniff.kt SniffExtractor，依赖 WebView 不进 data 层）。
 */
object StreamExtractors {
    val htmlExtractors: List<StreamExtractor> =
        listOf(PlayerAaaaExtractor, DPlayerExtractor, DirectMediaExtractor)

    fun byId(id: String): StreamExtractor? =
        (htmlExtractors + IframeExtractor).firstOrNull { it.id == id }

    /** 按注册序试提取，首个非空即返回（结构化优先于裸直链）。 */
    fun extractFirst(request: ExtractRequest): List<Stream> {
        for (extractor in htmlExtractors) {
            val streams = runCatching { extractor.extract(request) }
                .getOrDefault(emptyList())
            if (streams.isNotEmpty()) return streams
        }
        return emptyList()
    }
}
