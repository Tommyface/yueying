package com.yueying.player.data.db

/**
 * 本地搜索文本处理（P2-26，纯函数无 Android 依赖，可离线单测）：
 * 拼音首字母、CJK 逐字分词、FTS MATCH 查询构造。
 *
 * 中文子串搜索口径：unicode61 分词器会把连续汉字当一个 token，
 * 故入库时把 CJK/假名/谚文逐字加空格，查询把关键词的连续 CJK
 * 段构造成短语（"短 剧"），即可子串命中且不依赖 trigram 分词器
 * （SQLite 3.34+ 才有，minSdk 26 设备多无）。拉丁/数字段用前缀
 * 匹配（term*），同时命中标题英文词与拼音首字母列。
 */
object LocalSearchText {

    private val FTS_OPERATORS = setOf("and", "or", "not", "near")

    /** 拼音首字母：GB2312 一级字库按拼音排序的区位边界表，无依赖。 */
    fun pinyinInitials(text: String): String {
        val bounds = intArrayOf(1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594,
            2787, 3106, 3212, 3472, 3635, 3722, 3730, 3858, 4027, 4086,
            4390, 4558, 4684, 4925, 5249, 5600)
        val letters = "abcdefghjklmnopqrstwxyz"
        val sb = StringBuilder()
        for (ch in text) {
            if (ch.code < 128) {
                if (ch.isLetterOrDigit()) sb.append(ch.lowercaseChar())
                continue
            }
            val b = runCatching { ch.toString().toByteArray(charset("GB2312")) }
                .getOrNull()
            if (b == null || b.size < 2) continue
            val code = ((b[0].toInt() and 0xFF) - 0xA0) * 100 +
                ((b[1].toInt() and 0xFF) - 0xA0)
            for (i in bounds.indices.reversed()) {
                if (code >= bounds[i]) { sb.append(letters[i]); break }
            }
        }
        return sb.toString()
    }

    private fun isCjk(ch: Char): Boolean =
        ch in '\u3400'..'\u4DBF' || ch in '\u4E00'..'\u9FFF' ||
            ch in '\uF900'..'\uFAFF' || ch in '\u3040'..'\u30FF' ||
            ch in '\uAC00'..'\uD7A3'

    /** 入库分词：CJK 逐字加空格，其余原样（FTS 分词器再切拉丁词）。 */
    fun spacedForFts(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            if (isCjk(ch)) sb.append(' ').append(ch).append(' ')
            else sb.append(ch)
        }
        return sb.toString()
    }

    /**
     * 关键词 -> FTS5/FTS4 MATCH 表达式；无可用词返回 null。
     * 规则：空白分段，段内再按 CJK 连续段 / 拉丁数字连续段切分，
     * CJK 段成短语、拉丁段成前缀词，全部 AND。FTS 运算符与标点
     * （" * ( ) : ^ 等）一律剥掉，用户输入永不拼出非法 MATCH 语法。
     * 例：短剧 -> "短 剧"；dj -> dj*；短剧2024 -> "短 剧" AND 2024*。
     */
    fun buildMatchQuery(keyword: String): String? {
        val terms = mutableListOf<String>()
        var i = 0
        val kw = keyword.trim().lowercase()
        while (i < kw.length) {
            val ch = kw[i]
            when {
                isCjk(ch) -> {
                    val sb = StringBuilder()
                    while (i < kw.length && isCjk(kw[i])) {
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(kw[i]); i++
                    }
                    terms += "\"$sb\""
                }
                ch.isLetterOrDigit() -> {
                    val sb = StringBuilder()
                    while (i < kw.length && kw[i].isLetterOrDigit() &&
                        !isCjk(kw[i])) {
                        sb.append(kw[i]); i++
                    }
                    // FTS 运算符词不作检索词（搜 or/and 本身时 MATCH 为空，
                    // 调用方降级 LIKE，仍能搜到）
                    if (sb.isNotEmpty() && sb.toString() !in FTS_OPERATORS) {
                        terms += "$sb*"
                    }
                }
                else -> i++ // 空白/标点/运算符：分隔符，跳过
            }
        }
        return terms.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
    }

    /** LIKE 兜底转义（无 FTS 设备）：% _ \ 加转义，配合 ESCAPE '\'。 */
    fun escapeLike(text: String): String =
        text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
