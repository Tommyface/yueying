package com.yueying.player.data.ai

import com.yueying.player.data.catalog.CatalogItem
import com.yueying.player.data.catalog.Works
import com.yueying.player.data.db.LocalSearchText
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/**
* 端侧 AI 增强包（批次 F4）纯逻辑层：语义搜索、合并佐证、分类兜底。
*
* 纪律（路线 F4）：纯本地、不上传、不做云推荐；能力门禁 + 规则降级。
* 本层是规则降级的完整实现——无可用端侧模型时也必须完整可用：
* 同义词扩展 + 拼音首字母 + 模糊（编辑距离/bigram）语义搜索、
* works 合并佐证评分、分类关键词兜底。有端侧模型能力时
* （见 AiSettings.capability）只在此之上增强排序，不改变隔离口径：
* 调用方仍须先按当前模式可见集过滤，本层永不跨模式取数。
*/
object AiEnhance {

/** 题材/类型同义词组：组内互为扩展词（短剧语境）。 */
private val synonymGroups: List<List<String>> = listOf(
listOf("总裁", "霸总", "豪门", "ceo"),
listOf("重生", "穿越", "逆袭", "复仇"),
listOf("甜宠", "宠妻", "撒糖", "恋爱"),
listOf("战神", "兵王", "龙王", "赘婿"),
listOf("神医", "医术", "妙手"),
listOf("古装", "宫廷", "王妃", "王爷", "皇后"),
listOf("都市", "现代", "职场"),
listOf("悬疑", "推理", "破案", "刑侦"),
listOf("喜剧", "搞笑", "幽默"),
listOf("动漫", "动画", "番剧"),
listOf("小说", "网文", "原著"),
listOf("短剧", "微短剧", "竖屏剧"),
listOf("电影", "影片", "大片"),
listOf("电视剧", "剧集", "连续剧"),
listOf("完结", "全集", "已完结"),
listOf("新剧", "最新", "更新"),
)

private val synonymIndex: Map<String, List<String>> = buildMap {
for (group in synonymGroups) for (word in group) {
put(word, group.filter { it!= word})
}
}

fun normalize(text: String): String =
Normalizer.normalize(text, Normalizer.Form.NFKC)
.lowercase()
.replace(Regex("""[\s\-_·:：,，.。!！?？'’"“”/\\|~～\[\]()（）]+"""), "")

/**
* 查询扩展：原词 + 命中的同义词（整词替换与子串替换两种），
* 上限 6 个防本地搜索扇出过大。无命中只回原词。
*/
fun expandQuery(keyword: String): List<String> {
val kw = keyword.trim()
if (kw.isEmpty()) return emptyList()
val out = linkedSetOf(kw)
val lower = kw.lowercase()
for ((word, syns) in synonymIndex) {
if (lower == word) syns.forEach { out += it}
else if (lower.contains(word)) {
syns.forEach { out += lower.replace(word, it)}
}
if (out.size >= 6) break
}
return out.take(6)
}

/** 编辑距离（有界：超限早停返回 limit+1）。 */
fun editDistance(a: String, b: String, limit: Int = 3): Int {
if (a == b) return 0
if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
var prev = IntArray(b.length + 1) { it}
for (i in 1..a.length) {
val cur = IntArray(b.length + 1)
cur[0] = i
var rowMin = cur[0]
for (j in 1..b.length) {
val cost = if (a[i - 1] == b[j - 1]) 0 else 1
cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
rowMin = min(rowMin, cur[j])
}
if (rowMin > limit) return limit + 1
prev = cur
}
return prev[b.length]
}

private fun bigrams(s: String): Set<String> =
if (s.length < 2) setOf(s) else (0 until s.length - 1).map { s.substring(it, it + 2)}.toSet()

/** bigram Dice 相似度 0..1。 */
fun bigramSimilarity(a: String, b: String): Double {
val x = normalize(a); val y = normalize(b)
if (x.isEmpty() || y.isEmpty()) return 0.0
if (x == y) return 1.0
val bx = bigrams(x); val by = bigrams(y)
val inter = bx.intersect(by).size
return 2.0 * inter / (bx.size + by.size)
}

/**
* 语义相关分 0..100：精确/子串 > 同义词命中 > 拼音首字母 >
* 模糊（bigram + 编辑距离）。标题权重高于副标题/分类。
*/
fun semanticScore(
keyword: String,
title: String,
subtitle: String? = null,
categoryName: String? = null,
): Int {
val kw = normalize(keyword)
if (kw.isEmpty()) return 0
val t = normalize(title)
var score = 0
when {
t == kw -> score = max(score, 100)
t.startsWith(kw) -> score = max(score, 92)
t.contains(kw) -> score = max(score, 85)
}
// 同义词：扩展词命中标题
for (exp in expandQuery(keyword).drop(1)) {
val e = normalize(exp)
if (e.isNotEmpty() && t.contains(e)) score = max(score, 72)
}
// 拼音首字母（查询为拉丁字母时）
if (kw.all { it in 'a'..'z'} && kw.length >= 2) {
val initials = LocalSearchText.pinyinInitials(title)
when {
initials == kw -> score = max(score, 80)
initials.startsWith(kw) -> score = max(score, 74)
initials.contains(kw) -> score = max(score, 64)
}
}
// 模糊：错别字/顺序差异
val sim = bigramSimilarity(kw, t)
if (sim >= 0.45) score = max(score, (sim * 70).toInt())
if (kw.length in 2..12 && t.length in 2..24) {
val d = editDistance(kw, t, limit = 2)
if (d == 1) score = max(score, 62)
else if (d == 2 && kw.length >= 5) score = max(score, 52)
}
// 副标题/分类命中弱加分（不压过标题命中）
val sub = normalize((subtitle?: "") + (categoryName?: ""))
if (sub.isNotEmpty() && sub.contains(kw)) score = max(score, 48)
return score.coerceIn(0, 100)
}

/** 按语义分重排（稳定排序，同分保原序）；分 0 的沉底不删除。 */
fun <T> rerank(
keyword: String,
items: List<T>,
titleOf: (T) -> String,
subtitleOf: (T) -> String? = { null},
): List<T> = items
.mapIndexed { idx, item ->
Triple(semanticScore(keyword, titleOf(item), subtitleOf(item)), idx, item)
}
.sortedWith(compareByDescending<Triple<Int, Int, T>> { it.first}.thenBy { it.second})
.map { it.third}

/**
* works 合并佐证分 0..100：同 normKey 前提下，年份/集数/地区/
* 分类/副标题越一致分越高，冲突扣分。Works.compatible 的硬否决
* 不变；本分只在增强开启时作附加否决（< [MERGE_EVIDENCE_MIN]
* 且有明确冲突证据时不合并），宁可不合并不可误合并。
*/
const val MERGE_EVIDENCE_MIN = 35

fun mergeEvidence(a: CatalogItem, b: CatalogItem): Int {
var score = 50
val ya = Works.effectiveYear(a); val yb = Works.effectiveYear(b)
if (ya!= null && yb!= null) score += if (ya == yb) 18 else -40
val ea = Works.effectiveEpCount(a); val eb = Works.effectiveEpCount(b)
if (ea!= null && eb!= null) {
val ratio = min(ea, eb).toDouble() / max(ea, eb)
score += when {
ratio >= 0.9 -> 14
ratio >= 0.7 -> 8
ratio >= 0.5 -> 0
else -> -22
}
}
if (!a.area.isNullOrBlank() &&!b.area.isNullOrBlank()) {
score += if (a.area == b.area) 6 else -10
}
if (!a.categoryName.isNullOrBlank() &&!b.categoryName.isNullOrBlank()) {
val ca = classifyCategory(a.categoryName, null)?: a.categoryName
val cb = classifyCategory(b.categoryName, null)?: b.categoryName
score += if (ca == cb) 6 else -8
}
val sa = a.subtitle; val sb = b.subtitle
if (!sa.isNullOrBlank() &&!sb.isNullOrBlank()) {
val sim = bigramSimilarity(sa, sb)
score += when {
sim >= 0.6 -> 8
sim >= 0.3 -> 3
else -> -4
}
}
if (a.type!= b.type) score -= 30
return score.coerceIn(0, 100)
}

/** 增强合并判定：硬否决 + 佐证分门槛（无冲突证据时不误杀）。 */
fun mergeAllowed(a: CatalogItem, b: CatalogItem): Boolean =
Works.compatible(a, b) && mergeEvidence(a, b) >= MERGE_EVIDENCE_MIN

private val categoryRules: List<Pair<String, List<String>>> = listOf(
"动漫" to listOf("动漫", "动画", "番剧", "里番", "anime"),
"短剧" to listOf("短剧", "微短剧", "竖屏", "总裁", "赘婿", "战神", "重生", "甜宠"),
"电影" to listOf("电影", "影片", "大片", "movie", "film"),
"电视剧" to listOf("电视剧", "连续剧", "剧集", "国产剧", "韩剧", "美剧", "日剧", "港剧", "台剧"),
"综艺" to listOf("综艺", "真人秀", "脱口秀"),
"纪录片" to listOf("纪录", "纪实"),
"小说" to listOf("小说", "网文", "有声书", "听书"),
"漫画" to listOf("漫画", "条漫", "comic"),
"图文" to listOf("图文", "图集", "写真", "文章"),
)

/**
* 分类兜底：源分类名缺失/泛化（其他/全部/未分类）时按标题+
* 副标题关键词推断；推断不出返回原名（可能为 null），不臆造。
*/
fun classifyCategory(
categoryName: String?,
title: String?,
subtitle: String? = null,
): String? {
val raw = categoryName?.trim().orEmpty()
val generic = raw.isEmpty() ||
raw in setOf("其他", "其它", "全部", "未分类", "默认", "综合", "other")
val haystack = normalize(raw + " " + (title?: "") + " " + (subtitle?: ""))
if (haystack.isEmpty()) return categoryName
// 非泛化分类名先按规则归一（韩剧->电视剧），命中即回规范名
for ((name, words) in categoryRules) {
if (words.any { haystack.contains(normalize(it))}) {
// 标题里偶然含关键词不应覆盖明确的源分类：
// 只有泛化分类或分类名本身命中时才采用推断
val rawHit = raw.isNotEmpty() &&
words.any { normalize(raw).contains(normalize(it))}
if (generic || rawHit) return name
}
}
return categoryName?.takeIf { it.isNotBlank()}
}
}
