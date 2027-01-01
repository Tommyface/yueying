package com.yueying.player.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 图片/媒体反代（批次J）：把直连超时的图床经 Cloudflare Worker 中转。
 *
 * 真机取证（2027-01-02）：
 *  - `pic.elcvgx.com` 已彻底失效（TLS 握手超时，反代也 530）→ 不在代理名单，
 *    让它快速失败回落占位；代码侧已改用源返回的真实封面域
 *  - `mvimg.dntjno.com` 直连通但偶发慢，反代稳定 ~1.1s
 *  - 源站 `madou.club` / `huakui.net` / `www.naixxzy.com` 直连超时，
 *    反代后均 200 —— 这些走规则包 domains 覆盖，不走本拦截器
 *
 * 设计取舍：
 *  - **不改写全部图片**：反代吃 Worker 免费额度，只在「直连已知会失败/慢」的
 *    域名上改写（[PROXIED_HOSTS]），其它图床保持直连。
 *  - **前缀由规则包下发**：`https://<worker>/h/<host><path>`，对应
 *    `profiles._global.img_proxy`，换 Worker 域名不用发版。
 *  - **只作用于图片链路**：拦截器挂在 CoverLoader 的 client 上；源站 API
 *    走 Http.client，两条路互不干扰。
 *  - 前缀为空 = 完全关闭，行为与接入前一致（默认关）。
 */
object ImageProxy {

    /** Worker 根地址，如 `https://dhshe.tommyfac.ccwu.cc`；null = 不启用。 */
    @Volatile
    var prefix: String? = null
        private set

    /** 设置（null/空串/非 https 均视为关闭）。 */
    fun configure(value: String?) {
        prefix = value?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") }
    }

    /**
     * 需要走反代的 host 后缀（实测直连失败或明显慢的）。
     * 新增条目时先确认「直连确实不行」，别把正常图床也拖进代理。
     */
    private val PROXIED_HOSTS = listOf(
        "dntjno.com",     // 黄果/春色封面（mvimg.*）
        "xjqhgt.com",     // 黄果 v5/v6 封面与媒体
        "sdsh818.com",    // 黄果 m6 等
        "efzstic.cn",     // 封面图床
        "orwebn.cn",      // 野果分片 CDN
    )

    fun shouldProxy(url: String): Boolean {
        if (prefix == null) return false
        val h = runCatching { url.toHttpUrlOrNull()?.host?.lowercase() }.getOrNull() ?: return false
        return PROXIED_HOSTS.any { h == it || h.endsWith(".$it") }
    }

    /** 改写为 `https://worker/h/<host><path>?<query>`；不可改写返回 null。 */
    fun rewrite(url: String): String? {
        val p = prefix ?: return null
        val u = url.toHttpUrlOrNull() ?: return null
        if (u.scheme != "https") return null
        val path = u.encodedPath.ifEmpty { "/" }
        val q = u.encodedQuery?.let { "?$it" } ?: ""
        return "$p/h/${u.host}$path$q"
    }

    fun proxiedUrl(url: String): String? = if (shouldProxy(url)) rewrite(url) else null
}

/**
 * OkHttp 拦截器：命中 [ImageProxy.PROXIED_HOSTS] 的请求改写为目标反代地址。
 *
 * 只挂在图片 client 上。直连失败**不重试**：改写是事前的，避免一次请求
 * 打两遍把超时叠起来。
 *
 * 注意挂载顺序：解密拦截器必须在外层（先看到原始 URL，
 * `CoverCrypto.isEncrypted` 靠域名判定），本拦截器在内层改写。
 */
class ImageProxyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val target = ImageProxy.proxiedUrl(req.url.toString()) ?: return chain.proceed(req)
        val newUrl = runCatching { target.toHttpUrlOrNull() }.getOrNull()
            ?: return chain.proceed(req)
        return chain.proceed(req.newBuilder().url(newUrl).build())
    }
}
