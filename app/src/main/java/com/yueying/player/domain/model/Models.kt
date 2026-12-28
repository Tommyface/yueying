package com.yueying.player.domain.model

enum class ContentType { VIDEO, ARTICLE, GALLERY, FEED }

data class SourceManifest(
    val id: String,
    val name: String,
    val type: String,
    val baseUrls: List<String>,
    val enabled: Boolean = true,
    val note: String? = null,
    val capabilities: Set<Capability> = setOf(Capability.LIST, Capability.SEARCH, Capability.DETAIL, Capability.PLAY),
    /**
     * 适配器工厂键（P1-11 注册表去 if 链）：manifest 声明、注册表按表分发。
     * 形态：`template:maccms` / `template:jsonapi` / `template:rss` /
     * `rule` / `code:<key>`（模板配置见 docs/ADAPTER_TEMPLATES.md）；
     * null = 未接入（诊断页「未接入」列出，不静默丢弃）。
     * TVBox/手动/导入源在构造 manifest 时直接填 template:maccms 等。
     */
    val adapter: String? = null,
    /** 工厂参数（如 maccms 的 apiPath/defaultType），域名只在 baseUrls 出现一次。 */
    val options: Map<String, String> = emptyMap(),
)

enum class Capability { LIST, SEARCH, DETAIL, PLAY, ARTICLE, RANKINGS, SUGGESTIONS }

/** 能力声明驱动 UI（P1-15）：显隐/过滤统一走这里，不再散写 `in capabilities`。 */
fun SourceManifest.has(capability: Capability): Boolean = capability in capabilities

/**
 * 分类是否属排行榜/热门榜（P1-15）：仅声明 RANKINGS 的源在 UI 展示这类分类，
 * 未声明的源即使分类名带「热门」也不冒充榜单入口。名称判定与各适配器
 * categories() 的榜单命名对齐（排行榜/精选榜/潜力榜/热播榜/热搜榜/热门）。
 */
fun Category.isRankingLike(): Boolean =
    name.contains("榜") || name.contains("排行") || name == "热门" ||
        id.contains("rank", ignoreCase = true)

fun SourceManifest.isRankingCategory(category: Category): Boolean =
    has(Capability.RANKINGS) && category.isRankingLike()

data class ItemRef(val sourceId: String, val rawId: String)
data class EpisodeRef(val sourceId: String, val itemId: String, val lineId: String, val episodeId: String)

data class Item(
    val ref: ItemRef,
    val title: String,
    val coverUrl: String? = null,
    val type: ContentType = ContentType.VIDEO,
    val subtitle: String? = null,
    val updatedAt: Long? = null,
    // 目录库扩字段（批次D）：适配器能供则供，works 合并佐证用；
    // 旧构造点默认 null 不受影响，不进 UI 展示契约。
    val year: Int? = null,
    val area: String? = null,
    val epCount: Int? = null,
    val remarks: String? = null,
)

data class Category(val id: String, val name: String)
data class Page<T>(val items: List<T>, val hasMore: Boolean, val nextCursor: String? = null)
data class ListQuery(val categoryId: String? = null, val page: Int = 1, val cursor: String? = null)
data class SearchQuery(val keyword: String, val page: Int = 1)

data class Episode(val ref: EpisodeRef, val name: String, val index: Int)
data class PlayLine(val id: String, val name: String, val episodes: List<Episode>)
data class Detail(val item: Item, val description: String? = null, val lines: List<PlayLine> = emptyList())

/**
 * 外挂字幕轨（P2-19）：适配器/提取器随流带回，播放器以
 * MediaItem.SubtitleConfiguration 挂载、PlayerView 的 SubtitleView 渲染。
 * mimeType 可空：播放层按扩展名推断（见 [inferSubtitleMimeType]），
 * 推断不出（如无扩展名且未声明）的轨播放层跳过，不拖垮整条流。
 */
data class SubtitleTrack(
    val url: String,
    val language: String? = null,
    val label: String? = null,
    val mimeType: String? = null,
    val isDefault: Boolean = false,
)

/** 字幕 MIME 推断（P2-19）：声明优先，其次扩展名；未知返回 null。 */
fun inferSubtitleMimeType(url: String, declared: String? = null): String? {
    declared?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { d ->
        return when (d) {
            "vtt", "webvtt" -> "text/vtt"
            "srt", "subrip" -> "application/x-subrip"
            "ass", "ssa" -> "text/x-ssa"
            "ttml", "dfxp" -> "application/ttml+xml"
            else -> d.takeIf { '/' in it }
        }
    }
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        path.endsWith(".vtt") -> "text/vtt"
        path.endsWith(".srt") -> "application/x-subrip"
        path.endsWith(".ass") || path.endsWith(".ssa") -> "text/x-ssa"
        path.endsWith(".ttml") || path.endsWith(".dfxp") -> "application/ttml+xml"
        else -> null
    }
}

/** 是否 DASH 清单地址（P2-18）：.mpd 结尾或路径含 .mpd/（带 token 子路径）。 */
fun isDashUrl(url: String): Boolean {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return path.endsWith(".mpd") || ".mpd/" in path
}

data class Stream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val quality: String? = null,
    val expiresAt: Long? = null,
    /** 外挂字幕轨（P2-19），无字幕源恒空，旧构造点不受影响。 */
    val subtitles: List<SubtitleTrack> = emptyList(),
)

sealed interface ContentBlock {
    data class Heading(val text: String) : ContentBlock
    data class Paragraph(val text: String) : ContentBlock
    data class Image(val url: String) : ContentBlock
    data class Video(val url: String, val poster: String? = null) : ContentBlock
}
