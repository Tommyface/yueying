package com.yueying.player

/**
 * 成人站自动识别关键词（站名/域名/备注/分类名命中任一即判成人；
 * 手动修正优先于自动判定）。
 * 从 MainActivity 抽出（P1-17）：MacCmsAdapter 与单测/样本回归在 JVM 上
 * 直接复用同一判定，不再被迫连带编译整个 UI 文件。
 */
internal val AdultKeywords = listOf(
    "成人", "情色", "色情", "里番", "无码", "有码", "番号", "福利", "伦理",
    "黑料", "麻豆", "花魁", "香奶", "白嫖", "美少女", "淫", "porn", "hentai",
    "adult", "sex", "theporndude", "黄果", "黄桃", "春色", "禁果", "黑桃", "奶香",
    "女优", "三级",
)

internal fun autoDetectAdult(text: String): Boolean {
    val s = text.lowercase()
    // AV 只认独立词（前后非英文字母），避免域名/id 子串误伤普通源
    return AdultKeywords.any { it in s } || Regex("(?<![a-z])av(?![a-z])").containsMatchIn(s)
}
