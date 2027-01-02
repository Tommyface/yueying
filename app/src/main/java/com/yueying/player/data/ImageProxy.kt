package com.yueying.player.data

import com.yueying.player.data.net.Http
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

/**
 * 图片/媒体反代（批次J）：**直连优先，直连失败才走 Cloudflare Worker**。
 *
 * 为什么不是「命中域名就直接改走代理」：
 * 2027-01-02 真机实测——Worker 自定义域本身能通，但单张图耗时
 * 6.7s / 10.8s / 20.3s / 29.3s（边缘回源抖动），超过 OkHttp 的
 * 12s callTimeout，封面直接超时空白；而同一条 URL **直连只要 0.25s**。
 * 把正常请求也改走代理，反而把原本好的封面拖坏了。
 *
 * 现行语义：
 *  - 先按原 URL 直连（绝大多数情况 0.2~1s 完成，不碰 Worker）；
 *  - 直连抛 IOException（超时/重置）或返回非 2xx（403 等）时，
 *    若该 host 在 [PROXIED_HOSTS] 内，则改写为 `https://worker/h/<host><path>`
 *    再请求一次；
 *  - 反代前缀为空 = 只直连，行为与接入前一致（默认关）。
 *
 * 解密拦截器在外层（见 CoverLoader），它按**原始 URL** 判定
 * `CoverCrypto.isEncrypted`，所以无论直连还是回退代理，解密的
 * 域名判定都正确。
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
     * 允许回退到代理的 host 后缀（与 Worker 侧白名单对齐）。
     * 只有直连失败时才会用到它们，正常请求不经过代理。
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
 * OkHttp 拦截器：**直连优先，失败回退代理**（批次J）。
 *
 * 只挂在图片 client 上（见 CoverLoader）。
 *
 * 实现要点：
 *  - OkHttp 的 `chain.proceed()` 只能调一次，所以「直连」用 chain，
 *    「回退」用独立 client 的新 call（同步 execute，运行在 OkHttp
 *    分发线程上，不占异步名额）；
 *  - 回退 client 不带本拦截器（防递归），但仍共享 Http.client 的
 *    DNS/连接池配置；
 *  - 直连返回非 2xx 也算失败（防盗链 403 换代理可能就通了）；
 *  - host 不在 [ImageProxy.PROXIED_HOSTS] 内则不做回退，直接抛原错误。
 */
class ImageProxyInterceptor : Interceptor {

    /** 回退用 client：继承 Http.client 的 DNS/超时，独立实例防递归。 */
    private val fallbackClient: OkHttpClient by lazy {
        Http.client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val url = req.url.toString()
        if (ImageProxy.prefix == null) return chain.proceed(req)

        // 1) 直连优先
        var direct: Response? = null
        var directErr: IOException? = null
        try {
            direct = chain.proceed(req)
        } catch (e: IOException) {
            directErr = e
        }
        if (direct != null && direct.isSuccessful) return direct
        val directCode = direct?.code
        direct?.close()

        // 2) 直连失败 → 命中名单才回退代理
        if (!ImageProxy.shouldProxy(url)) {
            if (directErr != null) throw directErr
            throw IOException("图片直连失败 HTTP $directCode：$url")
        }
        val target = ImageProxy.rewrite(url)
        val newUrl = target?.toHttpUrlOrNull()
        if (newUrl == null) {
            if (directErr != null) throw directErr
            throw IOException("图片直连失败 HTTP $directCode，且无法改写代理：$url")
        }
        return fallbackClient.newCall(req.newBuilder().url(newUrl).build()).execute()
    }
}
