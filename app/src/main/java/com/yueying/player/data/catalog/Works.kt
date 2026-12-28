package com.yueying.player.data.catalog

import com.yueying.player.domain.model.ContentType
import java.text.Normalizer

/**
 * 相同剧集 works 派生分组（目录库阶段 3，纯逻辑可离线单测）。
 *
 * 纪律（FEASIBILITY_LOCAL_LIBRARY.md）：源行永不删改，works 只是
 * 派生层，可整表重建；匹配保守——宁可不合并，不可误合并。
 * 与 CrossSource.normalizeTitle 的区别：那是跨源搜索打分用，会剥掉
 * 季/部后缀；works 归一化必须保季、保年份区分（第一季≠第二季、
 * 2020 版≠2024 翻拍），只剥画质/集数/完结等噪声后缀。
 */

/** 一个作品分组：members 为各源条目（源行原样），title 取代表成员。 */
data class WorkGroup(
    val workId: String,
    val normKey: String,
    val title: String,
    val members: List<CatalogItem>,
) {
    val sourceCount: Int get() = members.map { it.sourceId }.distinct().size
    val multiSource: Boolean get() = sourceCount > 1
}

/** works 重建结果；completed=false 表示被暂停，旧派生表未动。 */
data class WorksRebuildResult(
    val works: Int,
    val members: Int,
    val multiSourceWorks: Int,
    val scanned: Int,
    val completed: Boolean,
)

object Works {

    private val bracketSeg = Regex("""[【\[(（][^】\])）]{0,24}[】\])）]""")
    private val yearInText = Regex("""(19|20)\d{2}""")
    private val seasonCn = Regex("""第([0-9一二三四五六七八九十]+)[季部期]""")
    private val seasonEn = Regex("""(?i)season\s*(\d{1,2})|\bs(\d{1,2})\b""")
    private val episodeSuffix = Regex(
        """(全[0-9一二三四五六七八九十百]+集|更新至第?\d+集|更新至\d+|已完结|完结|连载中|全集)$""")
    private val qualitySuffix = Regex(
        """(高清|超清|蓝光|hd|4k|1080p|720p|国语|粤语|中字|双字|未删减|完整版|修复版)$""",
        RegexOption.IGNORE_CASE)
    private val punct = Regex("""[\s\-_·:：,，.。!！?？'’"“”/\\|~～]+""")
    private val epCountPatterns = listOf(
        Regex("""(?:全|共)\s*(\d{1,4})\s*集"""),
        Regex("""更新至第?\s*(\d{1,4})\s*集"""),
        Regex("""(\d{1,4})\s*集全"""),
    )

    private val cnSeason = mapOf(
        '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
        '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10)

    /** 季号：第二季/第2部/Season 2/S02 → 2；无季标记返回 null（与第 1 季区分：
     *  无标记的本体与「第一季」视为同季，见 [seasonOf] 归一）。 */
    fun seasonOf(title: String): Int? {
        val s = Normalizer.normalize(title, Normalizer.Form.NFKC)
        seasonCn.find(s)?.let { m ->
            val raw = m.groupValues[1]
            return raw.toIntOrNull() ?: raw.firstOrNull()?.let { cnSeason[it] }
        }
        seasonEn.find(s)?.let { m ->
            return (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull()
        }
        return null
    }

    /** 标题内年份（括号段优先）：「剧名（2024）」→ 2024。 */
    fun yearOf(title: String): Int? {
        val s = Normalizer.normalize(title, Normalizer.Form.NFKC)
        val bracketed = bracketSeg.findAll(s).map { it.value }
            .firstNotNullOfOrNull { yearInText.find(it)?.value?.toIntOrNull() }
        return bracketed ?: yearInText.find(s)?.value?.toIntOrNull()
            ?.takeIf { it in 1950..2100 }
    }

    /** 从备注/副标题抽集数：「全80集」「更新至第40集」→ 80/40。 */
    fun epCountOf(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val s = Normalizer.normalize(text, Normalizer.Form.NFKC)
        for (p in epCountPatterns) {
            p.find(s)?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it in 1..5000 }?.let { return it }
        }
        return null
    }

    /**
     * works 归一化键：NFKC → 去括号段 → 剥集数/画质后缀（循环）→
     * 去标点空白小写 → 附季号（无标记与第 1 季同键，≥2 季单独成键）。
     * 尾部数字保留（「庆余年2」≠「庆余年」）。归一后过短（<2 字）
     * 返回空串，调用方按单例处理不合并（防「剧」这类泛名误并）。
     */
    fun normKey(title: String, type: ContentType = ContentType.VIDEO): String {
        var s = Normalizer.normalize(title, Normalizer.Form.NFKC).trim()
        val season = seasonOf(s)
        s = bracketSeg.replace(s, "")
        repeat(4) {
            val before = s
            s = s.trim().trimEnd(':', '：', '-', '·')
            s = episodeSuffix.replace(s, "")
            s = qualitySuffix.replace(s, "")
            if (s == before) return@repeat
        }
        // 季标记从本体剥掉后以规范形附回：第二季/S02/第2部同键
        s = seasonCn.replace(s, "")
        s = seasonEn.replace(s, "")
        s = punct.replace(s, "").lowercase()
        if (s.length < 2) return ""
        val seasonPart = if (season != null && season >= 2) "#s$season" else ""
        return type.name + "|" + s + seasonPart
    }

    /** 条目有效年份：扩字段优先，标题内年份兜底。 */
    fun effectiveYear(item: CatalogItem): Int? =
        item.year ?: yearOf(item.title)

    /** 条目有效集数：扩字段优先，备注/副标题抽取兜底。 */
    fun effectiveEpCount(item: CatalogItem): Int? =
        item.epCount ?: epCountOf(item.remarks) ?: epCountOf(item.subtitle)

    /**
     * 两条目能否同组（佐证冲突即否决）：
     * - adultHint 一真一假绝不合并（模式隔离，混合源条目级）；
     * - 年份都已知且不同 → 翻拍/不同版，不合并；
     * - 集数都已知且悬殊（小者不足大者一半且差 ≥10 集）→
     *   多半是同名不同剧或剪辑版，不合并；连载进度差（40 vs 60）
     *   不否决。
     */
    fun compatible(a: CatalogItem, b: CatalogItem): Boolean {
        if (a.adultHint != null && b.adultHint != null &&
            a.adultHint != b.adultHint) return false
        val ya = effectiveYear(a); val yb = effectiveYear(b)
        if (ya != null && yb != null && ya != yb) return false
        val ea = effectiveEpCount(a); val eb = effectiveEpCount(b)
        if (ea != null && eb != null) {
            val lo = minOf(ea, eb); val hi = maxOf(ea, eb)
            if (hi - lo >= 10 && lo * 2 < hi) return false
        }
        return true
    }

    /**
     * 全量分组（确定性、幂等：同输入同输出，与输入顺序无关）。
     * 同 normKey 内贪心分簇：条目须与簇内每个成员都兼容才入簇，
     * 否则另起一簇（防 A~B、B~C 链式把冲突的 A、C 并到一起）。
     * 空键条目各自单例。workId 由键+成员引用哈希派生，重建稳定。
     */
    fun group(
        items: List<CatalogItem>,
        evidenceGate: Boolean = false,
    ): List<WorkGroup> {
        val sorted = items
            .filter { it.rawId.isNotBlank() && it.title.isNotBlank() }
            .distinctBy { it.sourceId + "\u001F" + it.rawId }
            .sortedWith(compareBy({ it.sourceId }, { it.rawId }))
        val byKey = sorted.groupBy { normKey(it.title, it.type) }
        val out = mutableListOf<WorkGroup>()
        for ((key, bucket) in byKey) {
            if (key.isEmpty()) {
                bucket.forEach { out += singleton(it) }
                continue
            }
            val clusters = mutableListOf<MutableList<CatalogItem>>()
            for (item in bucket) {
                val target = clusters.firstOrNull { cluster ->
                    cluster.all {
                        compatible(it, item) && (!evidenceGate ||
                            com.yueying.player.data.ai.AiEnhance
                                .mergeAllowed(it, item))
                    }
                }
                if (target != null) target += item
                else clusters += mutableListOf(item)
            }
            for (cluster in clusters) out += makeGroup(key, cluster)
        }
        return out.sortedBy { it.workId }
    }

    private fun singleton(item: CatalogItem): WorkGroup = makeGroup(
        "single|" + item.sourceId + "|" + item.rawId, listOf(item))

    private fun makeGroup(key: String, members: List<CatalogItem>): WorkGroup {
        val ordered = members.sortedWith(
            compareBy({ it.sourceId }, { it.rawId }))
        val signature = key + "\u001F" + ordered.joinToString("\u001F") {
            it.sourceId + "|" + it.rawId
        }
        return WorkGroup(
            workId = "w" + CatalogHash.sha256(signature).take(24),
            normKey = key,
            title = ordered.first().title,
            members = ordered,
        )
    }

    /**
     * 默认最优源成员：健康分（0..100，未知按中性 70）为主，
     * 集数完整度为辅（已知集数多者优先），再比最近见到。
     * healthScores 由 UI 传 Diagnostics 快照，纯逻辑不依赖 UI。
     */
    fun bestMember(
        members: List<CatalogItem>,
        healthScores: Map<String, Int> = emptyMap(),
    ): CatalogItem? = members.maxWithOrNull(
        compareBy<CatalogItem> { healthScores[it.sourceId] ?: 70 }
            .thenBy { effectiveEpCount(it) ?: 0 }
            .thenBy { it.lastSeen }
            .thenBy { it.sourceId },
    )
}
