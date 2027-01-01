package com.yueying.player.data.source

import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 源参数覆盖（批次I，规则包 `profiles` 段）：让 `code:` 适配器里
 * 硬编码的可变参数也能免发版更新。
 *
 * 背景：域名已经能靠 [DomainOverrides] 热替换（换站不发版），但适配器里
 * 还有一批硬编码常量，站点微调就要发版：
 *  - 春色短剧 `tsBase = "https://segs.vuvtrnw.com"`（分片 CDN 独立换域）
 *  - 野果短剧 `BODY_KEY` / `BODY_IV`（响应体 AES 密钥轮换）
 *  - 黄果短剧 `PROTOCOL` / `CANON`（协议标识）
 *
 * 语义：构建适配器时把 profiles 里的键值**并入** manifest.options
 * （与模板源的 options 同一个载体，适配器统一读
 * `manifest.options["键"] ?: 默认值`）。manifest 自带的 options 优先于
 * 规则包 —— 清单是随包编译的基线，规则包只做覆盖，不回写清单。
 *
 * 安全边界（沿用 [DomainOverrides] 的纪律，不放宽）：
 *  - 键名只允许小写字母/数字/下划线，长度 ≤ 32，最多 32 个/源；
 *  - 值长度 ≤ 512，不含控制字符（JSON 值必须是字符串）；
 *  - 覆盖只改参数值，不改源 id/名称/能力/模式分类/适配器工厂键
 *    （`adapter` 不在白名单内，包不能把源换成别的工厂）；
 *  - 包的 sha256/签名/试解析纪律由 [RulePack] 统一把关，本文件只做
 *    结构与格式校验（纯逻辑，离线可单测）。
 */
object ProfileOverrides {

    /** 单源最多覆盖键数：现有适配器最多用 3 个，32 足够且防包膨胀。 */
    const val MAX_KEYS = 32
    /** 整包最多覆盖源数：与 [DomainOverrides.MAX_SOURCES] 同档。 */
    const val MAX_SOURCES = 128
    private const val MAX_KEY_LEN = 32
    private const val MAX_VALUE_LEN = 512

    private val KEY_RE = Regex("^[a-z][a-z0-9_]{0,31}$")
    private val ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")

    /**
     * 保留键：这些是清单/注册表自己使用的 options 键，规则包不得覆盖，
     * 否则等于让包改适配器选型与模板行为。
     */
    private val RESERVED = setOf("adapter")

    /**
     * 允许被覆盖的键（白名单）。不在表内的键整包拒绝，不静默忽略 ——
     * 静默忽略会让发布端以为改成了、实际没生效。
     *
     * 新增可热更参数时在这里加一行，并在对应适配器里改成
     * `manifest.options["键"] ?: 原常量`。
     */
    val ALLOWED_KEYS: Set<String> = setOf(
        // 域名类（与 baseUrls 分开的独立 CDN / 分片域）
        "api_base",
        "seg_base",
        "cdn_base",
        "img_base",
        // 协议类
        "protocol",
        "canon",
        // 请求头类
        "ua",
        "referer",
        // 密钥类（站点轮换响应体加密密钥时免发版）
        "body_key",
        "body_iv",
        // 全局类（只在 [_global] 条目下生效，见下）
        "img_proxy",
    )

    /**
     * 全局配置条目 id：`{ "_global": { "img_proxy": "https://..." } }`。
     * 它不对应任何源，[applyTo] 不会匹配到 manifest；由调用方（SourceRegistry）
     * 单独读取。RulePack 的未知 id 过滤会保留它。
     */
    const val GLOBAL_ID = "_global"

    /** 全局条目只允许这些键（其余键即使是白名单也必须在源条目下）。 */
    val GLOBAL_KEYS: Set<String> = setOf("img_proxy")

    /**
     * 解析包内 profiles 对象：
     * `{ "<sourceId>": { "<key>": "<value>", ... }, ... }`
     *
     * 任一条目不合规抛 [IllegalArgumentException]（整包不启用，与规则
     * 结构校验同一纪律）。返回规范化后的表。
     */
    fun parse(obj: JsonObject): Map<String, Map<String, String>> {
        if (obj.size > MAX_SOURCES) {
            throw IllegalArgumentException(
                "规则包 profiles 覆盖源过多（${obj.size} > $MAX_SOURCES）")
        }
        return obj.mapValues { (id, el) ->
            if (!ID_RE.matches(id)) {
                throw IllegalArgumentException("规则包 profiles 源 id 不合规：$id")
            }
            val src = el as? JsonObject
                ?: throw IllegalArgumentException("源参数 $id 不是对象")
            if (src.isEmpty()) {
                throw IllegalArgumentException("源参数 $id 为空对象")
            }
            if (src.size > MAX_KEYS) {
                throw IllegalArgumentException(
                    "源参数 $id 键过多（${src.size} > $MAX_KEYS）")
            }
            src.mapValues { (key, v) ->
                if (key.length > MAX_KEY_LEN || !KEY_RE.matches(key)) {
                    throw IllegalArgumentException(
                        "源参数 $id 的键不合规：$key（小写字母开头，字母/数字/下划线）")
                }
                if (key in RESERVED) {
                    throw IllegalArgumentException("源参数 $id 不得覆盖保留键：$key")
                }
                if (key !in ALLOWED_KEYS) {
                    throw IllegalArgumentException(
                        "源参数 $id 的键不在白名单：$key（允许：${ALLOWED_KEYS.sorted().joinToString(",")}）")
                }
                // 全局条目只收全局类键：防把 img_proxy 挂在某个源上还静默生效
                if (id == GLOBAL_ID && key !in GLOBAL_KEYS) {
                    throw IllegalArgumentException(
                        "全局条目 $GLOBAL_ID 只允许 ${GLOBAL_KEYS.sorted().joinToString(",")}，不接受：$key")
                }
                if (id != GLOBAL_ID && key in GLOBAL_KEYS) {
                    throw IllegalArgumentException(
                        "键 $key 只能放在 $GLOBAL_ID 条目下（当前在 $id）")
                }
                val value = v.jsonPrimitive.contentOrNull
                    ?: throw IllegalArgumentException("源参数 $id.$key 必须是字符串")
                if (value.length > MAX_VALUE_LEN) {
                    throw IllegalArgumentException(
                        "源参数 $id.$key 过长（${value.length} > $MAX_VALUE_LEN）")
                }
                if (value.any { it < ' ' || it == '\u007F' }) {
                    throw IllegalArgumentException("源参数 $id.$key 含控制字符")
                }
                value
            }
        }
    }

    /**
     * 应用覆盖：返回带新 options 的 manifest。
     *
     * 合并方向：清单自带 options **优先**（覆盖包值），包只补充清单没有
     * 的键 —— 清单随包编译、是可信基线，规则包不该把它改掉。
     * 无该源覆盖时原样返回，行为与外置前完全一致。
     */
    fun applyTo(
        manifest: SourceManifest,
        profiles: Map<String, Map<String, String>>,
    ): SourceManifest {
        val over = profiles[manifest.id] ?: return manifest
        if (over.isEmpty()) return manifest
        val merged = HashMap(over)
        merged.putAll(manifest.options) // 清单优先
        if (merged == manifest.options) return manifest
        return manifest.copy(options = merged)
    }
}
