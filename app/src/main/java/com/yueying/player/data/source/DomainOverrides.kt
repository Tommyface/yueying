package com.yueying.player.data.source

import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI

/**
 * 主力源域名外置（阶段三）：规则包可携带 per-source 域名覆盖池
 * （包格式见 [RulePack] 与 docs/DOMAIN_EXTERNALIZE.md），换域名不发版。
 *
 * 生效语义：构建适配器时以覆盖池**整体替换** manifest.baseUrls
 * （不是追加）——声明式规则的同域白名单、镜像轮换、首选域名都以
 * 新池为准，旧域名不再请求；试解析通过才启用、失败整包回滚，
 * 是替换语义的安全网。无规则包/无该源覆盖时 manifest 原样返回，
 * 行为与外置前完全一致。
 *
 * 安全边界（不放宽现有约束）：
 *  - 只接受 https（现有 http 源不强改，但覆盖池不许降级到 http）；
 *  - 拒 userinfo/query/fragment/非 443 端口/IP 字面量/localhost 与
 *    内网后缀，防规则包把源请求指向本机/局域网；
 *  - 覆盖只改域名池，不改源 id/名称/能力/模式分类，成人源覆盖
 *    不影响模式隔离（分类仍按 id 走原有判定）；
 *  - DeclarativeAdapter 的同域/Cookie 约束代码不变，只是白名单
 *    随 manifest 一起换成新域名（同站换域的预期行为），包的
 *    sha256/签名/试解析纪律是投毒防线，见 RulePack。
 *
 * 本文件只放纯逻辑（解析/校验/应用），离线单测可跑。
 */
object DomainOverrides {
    /** 单源覆盖池上限：现有最大池 16（黄果），32 足够且防包膨胀。 */
    const val MAX_POOL = 32
    /** 单包覆盖源数上限：清单 53 源，128 防异常包。 */
    const val MAX_SOURCES = 128
    private const val MAX_URL_LEN = 2048
    private val ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val LABEL_RE = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")

    /**
     * 解析包内 domains 对象：{ "<sourceId>": ["https://...", ...], ... }。
     * 任一条目格式不合规抛 IllegalArgumentException（整包不启用，
     * 与规则结构校验同一纪律）；未知 id 不在此判（RulePack.update
     * 按清单丢弃/签名拒绝）。返回规范化后的池（小写 scheme/host、
     * 去尾斜杠、去重保序）。
     */
    fun parse(obj: JsonObject): Map<String, List<String>> {
        if (obj.size > MAX_SOURCES) {
            throw IllegalArgumentException(
                "规则包 domains 覆盖源过多（${obj.size} > $MAX_SOURCES）")
        }
        return obj.mapValues { (id, el) ->
            if (!ID_RE.matches(id)) {
                throw IllegalArgumentException("规则包 domains 源 id 不合规：$id")
            }
            val arr = el as? JsonArray
                ?: throw IllegalArgumentException("域名覆盖 $id 不是数组")
            if (arr.isEmpty() || arr.size > MAX_POOL) {
                throw IllegalArgumentException(
                    "域名覆盖 $id 池大小不合规（${arr.size}，须 1..$MAX_POOL）")
            }
            arr.map { item ->
                val raw = item.jsonPrimitive.contentOrNull
                    ?: throw IllegalArgumentException("域名覆盖 $id 含非字符串条目")
                normalize(id, raw)
            }.distinct()
        }
    }

    /** 单条覆盖 URL 校验+规范化；不合规抛 IllegalArgumentException。 */
    fun normalize(id: String, raw: String): String {
        fun bad(why: String): Nothing =
            throw IllegalArgumentException("域名覆盖 $id 不合规（$why）：$raw")
        val s = raw.trim()
        if (s.isEmpty() || s.length > MAX_URL_LEN) bad("为空或过长")
        if (s.any { it <= ' ' || it == '\\' }) bad("含空白/反斜杠")
        val uri = runCatching { URI(s) }.getOrNull() ?: bad("URL 解析失败")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            bad("只接受 https")
        }
        if (uri.userInfo != null) bad("不接受 userinfo")
        if (uri.query != null) bad("不接受 query")
        if (uri.fragment != null) bad("不接受 fragment")
        if (uri.port != -1 && uri.port != 443) bad("只接受默认/443 端口")
        // 非 ASCII 域名 URI.host 为 null：发布端须写 punycode（xn--）
        val host = uri.host?.lowercase() ?: bad("host 缺失或非 ASCII（用 punycode）")
        validateHost(id, host, raw)
        val path = (uri.path ?: "").trimEnd('/')
        return "https://$host$path"
    }

    private fun validateHost(id: String, host: String, raw: String) {
        fun bad(why: String): Nothing =
            throw IllegalArgumentException("域名覆盖 $id 不合规（$why）：$raw")
        if (host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal") ||
            host.endsWith(".lan") || host.endsWith(".home")) {
            bad("内网/本机 host")
        }
        val labels = host.split('.')
        if (labels.size < 2) bad("host 须为完整域名")
        if (labels.any { it.isEmpty() || it.length > 63 || !LABEL_RE.matches(it) }) {
            bad("host 标签不合规")
        }
        // IP 字面量（v4 四段数字 / v6 含冒号已被标签校验挡下）与纯数字 TLD
        if (labels.all { it.all(Char::isDigit) } ||
            labels.last().all(Char::isDigit)) {
            bad("不接受 IP 字面量")
        }
        if (host.length > 253) bad("host 过长")
    }

    /**
     * 把覆盖池应用到 manifest：有覆盖则整体替换 baseUrls，
     * 无覆盖返回原实例（调用方可恒等判断、零行为变化）。
     */
    fun applyTo(
        manifest: SourceManifest,
        overrides: Map<String, List<String>>,
    ): SourceManifest {
        val pool = overrides[manifest.id]?.takeIf { it.isNotEmpty() }
            ?: return manifest
        if (pool == manifest.baseUrls) return manifest
        return manifest.copy(baseUrls = pool)
    }
}
