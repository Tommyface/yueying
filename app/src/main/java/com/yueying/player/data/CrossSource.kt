package com.yueying.player.data

import android.content.Context
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.Item
import java.text.Normalizer

/**
 * 跨源找回深化（M 批 #15）：标题规范化多变体查询 + 候选打分 + 别名记忆 +
 * 切源进度迁移。纯逻辑部分可离线单测；别名/开关走独立 prefs，不进备份
 * （别名含成人模式标题，与模式隔离同纪律：按模式分键存储、互不可见）。
 */
object CrossSource {

    private val bracketSeg = Regex("""[【\[(（][^】\])）]{0,24}[】\])）]""")
    private val seasonSuffix = Regex(
        """(第[0-9一二三四五六七八九十百]+[季部期]|season\s*\d+|s\d{1,2})$""",
        RegexOption.IGNORE_CASE)
    private val episodeSuffix = Regex(
        """(全[0-9一二三四五六七八九十百]+集|更新至第?\d+集|已完结|完结|连载中)$""")
    private val qualitySuffix = Regex(
        """(高清|超清|蓝光|hd|4k|1080p|720p|国语|粤语|中字|双字|未删减|完整版)$""",
        RegexOption.IGNORE_CASE)
    private val punct = Regex("""[\s\-_·:：,，.。!！?？'’"“”/\\|]+""")

    /**
     * 标题规范化：NFKC（全半角统一）→ 去括号段（【高清】/（2024）等）→
     * 循环剥季/集/画质后缀 → 去标点空白 → 小写。只用于匹配打分，
     * 不改展示标题。剥到空时回退原标题去空白，避免空键误配。
     */
    fun normalizeTitle(raw: String): String {
        var s = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
        s = bracketSeg.replace(s, "")
        repeat(4) {
            val before = s
            s = s.trim().trimEnd(':', '：', '-', '·')
            s = seasonSuffix.replace(s, "")
            s = episodeSuffix.replace(s, "")
            s = qualitySuffix.replace(s, "")
            if (s == before) return@repeat
        }
        s = punct.replace(s, "").lowercase()
        return s.ifEmpty { punct.replace(raw, "").lowercase() }
    }

    /**
     * 多变体查询词（按优先级去重，上限 4）：原标题 → 规范化前剥后缀的
     * 可读形 → 已记别名 → 规范化形。源站搜索对标点/后缀敏感不一，
     * 变体逐个查、命中即停由调用方控制（防请求爆炸）。
     */
    fun queryVariants(title: String, aliases: List<String> = emptyList()): List<String> {
        val readable = bracketSeg.replace(
            Normalizer.normalize(title, Normalizer.Form.NFKC), "").trim()
            .let { seasonSuffix.replace(it, "").trim() }
            .let { episodeSuffix.replace(it, "").trim() }
        return (listOf(title.trim(), readable) + aliases +
            listOf(normalizeTitle(title)))
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(4)
    }

    /** 候选打分 0..100：规范化相等 100、别名相等 95、包含按长度比、
     *  否则字符二元组 Dice 相似度。低于 60 视为不相关（调用方过滤）。 */
    fun score(title: String, candidate: String, aliases: List<String> = emptyList()): Int {
        val a = normalizeTitle(title)
        val b = normalizeTitle(candidate)
        if (a.isEmpty() || b.isEmpty()) return 0
        if (a == b) return 100
        if (aliases.any { normalizeTitle(it) == b }) return 95
        if (b.contains(a) || a.contains(b)) {
            val ratio = minOf(a.length, b.length).toFloat() /
                maxOf(a.length, b.length)
            return (60 + ratio * 35).toInt().coerceAtMost(94)
        }
        return (dice(a, b) * 85).toInt()
    }

    private fun dice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val gramsA = (0 until a.length - 1).map { a.substring(it, it + 2) }.toSet()
        val gramsB = (0 until b.length - 1).map { b.substring(it, it + 2) }.toSet()
        if (gramsA.isEmpty() || gramsB.isEmpty()) return 0.0
        return 2.0 * gramsA.intersect(gramsB).size / (gramsA.size + gramsB.size)
    }

    data class Candidate(val item: Item, val score: Int)

    /** 候选排序：分数降序，同分短标题优先（少带后缀的更像本体）。 */
    fun rank(title: String, items: List<Item>,
             aliases: List<String> = emptyList(),
             minScore: Int = 60): List<Candidate> =
        items.map { Candidate(it, score(title, it.title, aliases)) }
            .filter { it.score >= minScore }
            .sortedWith(compareByDescending<Candidate> { it.score }
                .thenBy { it.item.title.length })

    // ---- 集号解析与进度迁移 ----

    private val cnDigits = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)

    /** 中文数字（十/十一/二十三/一百零五）→ Int，解析不出返回 null。 */
    fun chineseNumber(s: String): Int? {
        if (s.isEmpty() || s.any { it !in cnDigits && it !in "十百千" }) return null
        var result = 0; var section = 0; var pending: Int? = null
        for (c in s) {
            when {
                c in cnDigits -> pending = cnDigits[c]
                c == '十' -> { section += (pending ?: 1) * 10; pending = null }
                c == '百' -> { section += (pending ?: 1) * 100; pending = null }
                c == '千' -> { section += (pending ?: 1) * 1000; pending = null }
            }
        }
        result += section + (pending ?: 0)
        return result.takeIf { it > 0 }
    }

    private val epPatterns = listOf(
        Regex("""第\s*(\d{1,4})\s*[集话期回]"""),
        Regex("""(?i)\bep(?:isode)?\.?\s*(\d{1,4})\b"""),
        Regex("""^\s*(\d{1,4})\s*$"""),
        Regex("""[\s\-_](\d{1,4})\s*$"""),
    )
    private val epCnPattern = Regex("""第([零一二两三四五六七八九十百千]+)[集话期回]""")

    /** 集名 → 集号（第12集/EP12/纯数字/第十二集），解析不出 null。 */
    fun episodeNumber(name: String): Int? {
        val s = Normalizer.normalize(name, Normalizer.Form.NFKC).trim()
        epCnPattern.find(s)?.let { return chineseNumber(it.groupValues[1]) }
        for (p in epPatterns) p.find(s)?.let {
            return it.groupValues[1].toIntOrNull()?.takeIf { n -> n > 0 }
        }
        return null
    }

    /**
     * 在新源详情里定位旧集：集号相等优先，其次集名规范化相等，
     * 最后同下标兜底（集数接近时才用，防错位迁移）。
     * 返回 (lineIndex, episode) 或 null。
     */
    fun matchEpisode(oldName: String, oldIndex: Int, detail: Detail):
        Pair<Int, Episode>? {
        val num = episodeNumber(oldName)
        val norm = normalizeTitle(oldName)
        var indexFallback: Pair<Int, Episode>? = null
        detail.lines.forEachIndexed { li, line ->
            for (ep in line.episodes) {
                if (num != null && episodeNumber(ep.name) == num) return li to ep
                if (norm.isNotEmpty() && normalizeTitle(ep.name) == norm) return li to ep
            }
            if (indexFallback == null && oldIndex in line.episodes.indices &&
                line.episodes.size >= oldIndex + 1) {
                indexFallback = li to line.episodes[oldIndex]
            }
        }
        // 下标兜底只在集号/集名都解析不出时用，避免把第 5 集迁到错集
        return if (num == null) indexFallback else null
    }

    /**
     * 进度迁移：旧源历史行 → 新源历史行（按集号/集名定位，位置/时长
     * 原样带过，streamUrl 清空防旧源直链被当新源流复用）。
     * 定位不到的集丢弃；同集多行取 updatedAt 最新。
     */
    fun migrateProgress(old: List<HistoryEntity>, newItem: Item,
                        detail: Detail): List<HistoryEntity> {
        val byKey = LinkedHashMap<String, HistoryEntity>()
        for (h in old.sortedBy { it.updatedAt }) {
            val (lineIndex, ep) = matchEpisode(h.episodeName, -1, detail)
                ?: continue
            val line = detail.lines[lineIndex]
            val key = listOf(newItem.ref.sourceId, newItem.ref.rawId,
                line.id, ep.ref.episodeId).joinToString("\u001F")
            byKey[key] = HistoryEntity(
                key = key, sourceId = newItem.ref.sourceId,
                itemId = newItem.ref.rawId, title = newItem.title,
                coverUrl = newItem.coverUrl ?: h.coverUrl,
                episodeName = ep.name, streamUrl = "",
                positionMs = h.positionMs, durationMs = h.durationMs,
                updatedAt = h.updatedAt)
        }
        return byKey.values.toList()
    }
}

/**
 * 别名记忆 + 自动找回开关：prefs「cross_source」，别名按模式分键
 * （alias_normal / alias_adult），行格式 规范化标题␟别名1␟别名2。
 * 只记用户实际点选过的候选标题（确认过的别名才可信），上限防膨胀。
 */
object AliasStore {
    private const val PREFS = "cross_source"
    private const val SEP = "\u001F"
    private const val MAX_TITLES = 200
    private const val MAX_ALIASES = 4

    private fun key(adultMode: Boolean) = if (adultMode) "alias_adult" else "alias_normal"

    private fun loadAll(context: Context, adultMode: Boolean):
        LinkedHashMap<String, MutableList<String>> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(key(adultMode), "") ?: ""
        val map = LinkedHashMap<String, MutableList<String>>()
        raw.lineSequence().forEach { line ->
            val parts = line.split(SEP).filter { it.isNotBlank() }
            if (parts.size >= 2) map[parts[0]] = parts.drop(1).toMutableList()
        }
        return map
    }

    fun aliasesFor(context: Context, adultMode: Boolean, title: String): List<String> =
        loadAll(context, adultMode)[CrossSource.normalizeTitle(title)] ?: emptyList()

    /** 记录确认过的别名（候选标题与原标题规范化不同才记）。 */
    fun record(context: Context, adultMode: Boolean, title: String, alias: String) {
        val norm = CrossSource.normalizeTitle(title)
        if (norm.isEmpty() || CrossSource.normalizeTitle(alias) == norm) return
        val map = loadAll(context, adultMode)
        val list = map.getOrPut(norm) { mutableListOf() }
        if (alias.trim() !in list) list += alias.trim()
        while (list.size > MAX_ALIASES) list.removeAt(0)
        while (map.size > MAX_TITLES) map.remove(map.keys.first())
        val text = map.entries.joinToString("\n") { (k, v) ->
            (listOf(k) + v).joinToString(SEP) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(key(adultMode), text).apply()
    }

    /** 自动兜底开关：详情失败/收藏失效时自动找回（高置信才切，见调用方）。 */
    fun autoRecover(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeBoolean("auto_recover", false)

    fun setAutoRecover(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("auto_recover", on).apply()
    }
}
