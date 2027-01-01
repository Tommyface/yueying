package com.yueying.player.data.source

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * 宽松 JSON 解析（批次H，真机取证后的修复）。
 *
 * 玉兔资源（apiyutu.com，tvbox-290162fe）实测：接口在**合法 JSON 之后**
 * 又拼了一段 HTML 尾巴：
 *
 * ...{"type_id":4,"type_name":"网曝系列"}]} <script src="/template/default/assets/js/user.js" defer></script>
 *
 * 严格解析直接抛 JsonDecodingException: Unexpected JSON token at offset
 * 17998: Expected EOF after parsing, but had < instead，整个源被判失败；
 * 而把尾巴切掉后 list=10、pagecount=23469 完全正常。
 *
 * 策略：先按原样严格解析（正常响应零额外开销）；失败时用括号配平扫出
 * **第一个完整的 JSON 对象/数组**再解一次。只做截断，不改写内容。
 */
internal object JsonLenient {

    /** 解析为 JsonObject；彻底解析不了返回 null（由调用方分类报错）。 */
    fun parseObject(text: String): JsonObject? = try {
        parse(text).jsonObject
    } catch (e: Exception) {
        null
    }

    fun parse(text: String): JsonElement {
        val s = text.trim().removePrefix("\uFEFF").trim()
        // 1) 严格解析（正常响应走这里，零额外开销）
        try {
            return Json.parseToJsonElement(s)
        } catch (e: Exception) {
            // 落到容错分支
        }
        // 2) 括号配平截出第一个完整 JSON 值再解
        val cut = firstCompleteValue(s)
        if (cut != null && cut.length < s.length) {
            try {
                return Json.parseToJsonElement(cut)
            } catch (e: Exception) {
                // 继续抛原始异常
            }
        }
        // 3) 都失败：抛出严格解析的原始异常，交上层按 PARSE 分类
        return Json.parseToJsonElement(s)
    }

    /**
     * 从左往右扫，返回第一个括号配平的完整 JSON 值。
     * 尊重字符串内的花括号与转义符，避免把 JSON 内容里的括号算成层级。
     */
    private fun firstCompleteValue(s: String): String? {
        var depth = 0
        var inString = false
        var escaped = false
        var start = -1
        for (i in s.indices) {
            val c = s[i]
            if (start < 0) {
                if (c == '{' || c == '[') {
                    start = i
                    depth = 1
                }
                continue
            }
            when {
                escaped -> escaped = false
                inString && c == '\\' -> escaped = true
                c == '"' -> inString = !inString
                inString -> Unit
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> {
                    depth--
                    if (depth == 0) return s.substring(start, i + 1)
                }
            }
        }
        return null
    }
}
