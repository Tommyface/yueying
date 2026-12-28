package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 首批站点：WeftLite 内置 34 源的清单（assets/sources.json）。手动解析，避免序列化插件缺失导致运行时崩溃。
 * 解析结果进程内缓存（assets 不变，P2-43 不再每次构建/诊断重读重解析）；
 * 单条损坏只丢该条，不整表失败。
 */
object BuiltinSources {
    @Volatile private var cached: List<SourceManifest>? = null

    fun load(context: Context): List<SourceManifest> {
        cached?.let { return it }
        val text = context.assets.open("sources.json").bufferedReader().use { it.readText() }
        val list = Json.parseToJsonElement(text).jsonArray.mapNotNull { el ->
            runCatching {
                val o = el.jsonObject
                val id = o["id"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() } ?: return@runCatching null
                SourceManifest(
                    id = id,
                    name = o["name"]?.jsonPrimitive?.contentOrNull ?: id,
                    type = o["type"]?.jsonPrimitive?.contentOrNull ?: "api",
                    baseUrls = o["baseUrls"]?.jsonArray?.mapNotNull {
                        it.jsonPrimitive.contentOrNull
                    } ?: emptyList(),
                    enabled = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    note = o["note"]?.jsonPrimitive?.contentOrNull,
                    // 能力声明（P1-15）：未知能力名丢弃；缺省/空回退默认四能力，
                    // 旧清单（无 capabilities 字段）行为不变。
                    capabilities = o["capabilities"]?.jsonArray
                        ?.mapNotNull {
                            runCatching {
                                Capability.valueOf(it.jsonPrimitive.contentOrNull ?: "")
                            }.getOrNull()
                        }?.toSet()?.takeIf { it.isNotEmpty() }
                        ?: setOf(Capability.LIST, Capability.SEARCH,
                            Capability.DETAIL, Capability.PLAY),
                    // 工厂键 + 参数（P1-11）：缺省 null = 未接入/旧清单走注册表兼容映射
                    adapter = o["adapter"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() },
                    options = o["options"]?.jsonObject?.mapNotNull { (k, v) ->
                        v.jsonPrimitive.contentOrNull?.let { k to it }
                    }?.toMap() ?: emptyMap(),
                )
            }.getOrNull()
        }
        cached = list
        return list
    }
}
