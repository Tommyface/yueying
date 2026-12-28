package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.safeString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 订阅源手动备注（成人源/普通源）：发现页订阅源抽屉里逐条备注，
 * 决定该订阅入口出现在哪个模式（模式隔离，与站源分组修正同纪律：
 * 手动备注 > 自动识别）。未备注走自动识别（名称/域名关键词）；
 * Park 插件仓恒成人锁定，备注也不能放进普通模式（fail-closed，
 * 与 park- 源恒成人一致）。
 *
 * 备注只决定订阅「入口」的可见模式，不改变订阅内部条目的隔离：
 * 书源/RSS 订阅内部成人条目在普通模式仍按既有规则隐藏名称、
 * 不可勾选；TVBox 站点仍逐站自动分组。把混合订阅备注为普通源
 * 不会把其中成人内容放进普通模式。
 *
 * 存储：SharedPreferences `subscription_marks` 单键 JSON
 * （key 为不透明标识，不含订阅名称/URL 明文），损坏时按无备注
 * 回退自动识别，不崩溃。文件/偏好 IO，调用方放 IO 线程。
 */
object SubscriptionMarks {

    private const val PREFS = "subscription_marks"
    private const val KEY = "marks"
    private const val MAX_MARKS = 500

    // ---- 入口 key（不透明：id 本身已是哈希，TVBox 用 URL 哈希） ----

    fun legadoKey(subscriptionId: String): String = "legado:$subscriptionId"

    fun rssKey(subscriptionId: String): String = "rss:$subscriptionId"

    fun parkKey(repoId: String): String = "park:$repoId"

    fun tvBoxKey(url: String): String =
        "tvbox:" + RulePack.sha256Hex(url.trim()).take(16)

    fun rulePackKey(): String = "rulepack:current"

    /**
     * 最终成人判定（纯逻辑）：锁定成人恒 true；否则手动备注
     * 优先于自动识别；无备注用自动识别结果。
     */
    fun resolveAdult(
        manual: Boolean?,
        detectedAdult: Boolean,
        lockedAdult: Boolean = false,
    ): Boolean = lockedAdult || (manual ?: detectedAdult)

    /** 全部手动备注：key → true=成人源 / false=普通源。 */
    fun load(context: Context): Map<String, Boolean> {
        val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY, null) ?: return emptyMap()
        return parse(text)
    }

    /**
     * 设置/清除一条备注：adult=true 备注成人源、false 备注普通源、
     * null 清除备注回自动识别。返回落盘后的全部备注。
     */
    fun set(context: Context, key: String, adult: Boolean?):
        Map<String, Boolean> {
        val next = load(context).toMutableMap()
        if (adult == null) next.remove(key) else next[key] = adult
        val trimmed = if (next.size > MAX_MARKS) {
            next.entries.take(MAX_MARKS).associate { it.key to it.value }
        } else next
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, serialize(trimmed)).apply()
        return trimmed
    }

    internal fun parse(text: String): Map<String, Boolean> =
        runCatching {
            val root = Json.parseToJsonElement(text).jsonObject
            root.entries.mapNotNull { (k, v) ->
                when ((v as? kotlinx.serialization.json.JsonPrimitive)
                    ?.contentOrNull) {
                    "adult" -> k to true
                    "normal" -> k to false
                    else -> null
                }
            }.toMap()
        }.getOrDefault(emptyMap())

    internal fun serialize(marks: Map<String, Boolean>): String =
        buildJsonObject {
            marks.forEach { (k, adult) ->
                put(k, if (adult) "adult" else "normal")
            }
        }.toString()
}
