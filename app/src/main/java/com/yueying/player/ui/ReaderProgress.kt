package com.yueying.player.ui

import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Item
import com.yueying.player.data.safeString

/**
 * 阅读器章节切分与进度持久化（P1-8 自 MainActivity 拆出，行为不变）：
 * 纯逻辑/偏好读写与 NovelReader 组合分离，可独立回归。
 * NovelReader 组合本身与详情状态耦合，暂留 MainActivity。
 */
/** 小说章节：正文块已按 Heading 切分，title 为章名。 */
internal data class ReaderChapter(val title: String, val blocks: List<ContentBlock>)

/**
 * 由 article() 的 ContentBlock 切章（黄桃小说 novel: 即「简介段 + Heading 章名 + 段落」形态）：
 * 首个 Heading 前的块作简介返回；无 Heading 时整篇为一章。章名为空时依次兜底详情剧集名
 * （detail lines 集名）与「第N章」——article() 无按章取正文接口，剧集只能作章名/目录兜底，
 * 正文始终来自 article() 已加载的块。
 */
internal fun splitReaderChapters(blocks: List<ContentBlock>, episodeNames: List<String>):
    Pair<List<ContentBlock>, List<ReaderChapter>> {
    val intro = mutableListOf<ContentBlock>()
    val chapters = mutableListOf<ReaderChapter>()
    var title: String? = null
    var cur = mutableListOf<ContentBlock>()
    fun flush() {
        val t = title ?: return
        // 尾部空章（只有标题无正文）不生成空章（P2-27）
        if (cur.isEmpty() && chapters.isNotEmpty()) { title = null; return }
        chapters += ReaderChapter(
            t.ifBlank { episodeNames.getOrNull(chapters.size) ?: "第${chapters.size + 1}章" },
            cur)
        cur = mutableListOf()
    }
    for (b in blocks) when (b) {
        is ContentBlock.Heading -> {
            val h = b.text.trim()
            // 连续 Heading（章+节）合并标题，不产生空章（P2-27）
            if (title != null && cur.isEmpty() && title!!.isNotBlank() && h.isNotBlank())
                title = "$title · $h"
            else { flush(); title = h }
        }
        else -> if (title == null) intro += b else cur += b
    }
    flush()
    if (chapters.isEmpty() && blocks.isNotEmpty()) {
        return emptyList<ContentBlock>() to listOf(
            ReaderChapter(episodeNames.firstOrNull() ?: "正文", blocks))
    }
    return intro to chapters
}

/**
 * 阅读进度：SharedPreferences「reader」，键含源+书。
 * chapter/scroll/percent = 续读点（最远章 furthest 的位置，P1-23）；
 * positions/percents = 每章独立位置，跳回旧章重读不覆盖续读点。
 */
internal data class ReaderProgress(val chapter: Int, val scroll: Int, val percent: Int,
    val chapterTitle: String, val furthest: Int, val updatedAt: Long,
    val read: Set<Int> = emptySet(),
    val positions: Map<Int, Int> = emptyMap(),
    val percents: Map<Int, Int> = emptyMap(),
    val titles: Map<Int, String> = emptyMap()) // 章下标->章名，源站增删章时校准（P2-26）

internal fun loadReaderProgress(context: android.content.Context,
    sourceId: String, rawId: String): ReaderProgress? {
    val raw = context.getSharedPreferences("reader", android.content.Context.MODE_PRIVATE)
        .safeString("pos|$sourceId|$rawId", null) ?: return null
    return runCatching {
        val o = org.json.JSONObject(raw)
        val readArr = o.optJSONArray("r")
        val read = if (readArr == null) emptySet()
            else (0 until readArr.length()).map { readArr.optInt(it) }.toSet()
        fun intMap(key: String): Map<Int, Int> {
            val obj = o.optJSONObject(key) ?: return emptyMap()
            return obj.keys().asSequence()
                .mapNotNull { k -> k.toIntOrNull()?.let { it to obj.optInt(k) } }
                .toMap()
        }
        val titlesObj = o.optJSONObject("titles")
        val titles = if (titlesObj == null) emptyMap()
            else titlesObj.keys().asSequence()
                .mapNotNull { k -> k.toIntOrNull()?.let { it to titlesObj.optString(k) } }
                .toMap()
        val chapter = o.optInt("c")
        // 旧格式无每章位置：以续读点播种
        val positions = intMap("pos").ifEmpty { mapOf(chapter to o.optInt("s")) }
        val percents = intMap("pct").ifEmpty { mapOf(chapter to o.optInt("p")) }
        ReaderProgress(chapter, o.optInt("s"), o.optInt("p"), o.optString("t"),
            o.optInt("m", chapter), o.optLong("u"), read, positions, percents, titles)
    }.getOrNull()
}

internal fun saveReaderProgress(context: android.content.Context, item: Item,
    chapter: Int, scroll: Int, percent: Int, chapterTitle: String, furthest: Int,
    read: Set<Int> = emptySet(),
    positions: Map<Int, Int> = emptyMap(),
    percents: Map<Int, Int> = emptyMap(),
    titles: Map<Int, String> = emptyMap()) {
    // 无痕模式不记阅读进度（M 批 #10）
    if (com.yueying.player.data.PrivacySettings.incognito) return
    fun jsonMap(m: Map<Int, Int>) = org.json.JSONObject().apply {
        m.forEach { (k, v) -> put(k.toString(), v) } }
    val o = org.json.JSONObject()
        .put("c", chapter).put("s", scroll).put("p", percent.coerceIn(0, 100))
        .put("t", chapterTitle).put("m", maxOf(furthest, chapter))
        .put("r", org.json.JSONArray(read.sorted()))
        .put("pos", jsonMap(positions)).put("pct", jsonMap(percents))
        .put("titles", org.json.JSONObject().apply {
            titles.forEach { (k, v) -> put(k.toString(), v) } })
        .put("u", System.currentTimeMillis())
        // 条目标题/封面（M 批 #9 继续看聚合用，旧记录无此字段则跳过聚合）
        .put("title", item.title).put("cover", item.coverUrl ?: "")
    // commit 同步落盘：apply 异步在杀进程时丢最后一笔（P2-26）
    context.getSharedPreferences("reader", android.content.Context.MODE_PRIVATE).edit()
        .putString("pos|${item.ref.sourceId}|${item.ref.rawId}", o.toString()).commit()
}


/** 继续看聚合用的一条阅读进度（M 批 #9）。 */
internal data class ReaderContinue(
    val sourceId: String, val rawId: String, val title: String,
    val coverUrl: String?, val chapterTitle: String,
    val percent: Int, val updatedAt: Long,
)

/** 列全部阅读进度（新→旧）；无标题的旧记录跳过（无法展示/定位模式）。 */
internal fun listReaderContinue(context: android.content.Context):
    List<ReaderContinue> {
    val prefs = context.getSharedPreferences("reader",
        android.content.Context.MODE_PRIVATE)
    return prefs.all.entries.mapNotNull { (key, value) ->
        if (!key.startsWith("pos|") || value !is String) return@mapNotNull null
        val parts = key.split("|", limit = 3)
        if (parts.size < 3) return@mapNotNull null
        runCatching {
            val o = org.json.JSONObject(value)
            val title = o.optString("title")
            if (title.isBlank()) return@runCatching null
            ReaderContinue(parts[1], parts[2], title,
                o.optString("cover").takeIf { it.isNotBlank() },
                o.optString("t"), o.optInt("p"), o.optLong("u"))
        }.getOrNull()
    }.sortedByDescending { it.updatedAt }
}
