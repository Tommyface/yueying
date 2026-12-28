package com.yueying.player.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val SNIFF_UA =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

/** 嗅探串行互斥：预取/手动/恢复不同时开多个 WebView（P1-19/P1-21） */
private val sniffMutex = Mutex()

private val AD_TOKEN = Regex(
    """(^|[/_\-.])(ads?|advert\w*|preview|trailer|teaser|sample|promo\w*|pre[-_]?roll)([/_\-.]|$)""")

/**
 * m3u8 候选评分：广告/预览/参数误判返回 null；主清单优先（P1-21）。
 * 首个候选不直接返回（除主清单），等短宽限取更优者。
 */
private fun m3u8Score(url: String): Int? {
    val path = url.lowercase().substringBefore('?').substringBefore('#')
    if (".m3u8" !in path) return null // 仅 query 里带 .m3u8 多为参数误判
    if (AD_TOKEN.containsMatchIn(path)) return null
    var score = 0
    if ("master" in path) score += 100
    if ("playlist" in path) score += 60
    if (path.endsWith("index.m3u8")) score += 50
    if ("main" in path) score += 30
    when {
        "2160" in path || "1080" in path -> score += 25
        "720" in path -> score += 18
        "480" in path -> score += 8
        "360" in path || "240" in path -> score -= 10
    }
    if (Regex("""(^|[/_\-.])low([/_\-.]|$)""").containsMatchIn(path)) score -= 15
    return score
}

/**
 * 隐形嗅探：后台 WebView 加载播放页，拦截 m3u8 请求后销毁。
 * 返回带 Referer/UA/Cookie 的 Stream（CDN 校验时防 403）；cookie 由调用方
 * 按源配置传入（规则 cookie），不再对所有源写死注入。页面错误/加载完无流
 * 提前结束，不等满超时；总时限由调用方在取流预算内分配（timeoutMs）。
 */
@SuppressLint("SetJavaScriptEnabled")
suspend fun sniffM3u8(
    context: Context, url: String, cookie: String?, timeoutMs: Long = 15_000,
): Stream? =
    withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000)) {
        sniffMutex.withLock {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val handler = Handler(Looper.getMainLooper())
                    val webView = WebView(context)
                    webView.settings.javaScriptEnabled = true
                    webView.settings.domStorageEnabled = true
                    webView.settings.mediaPlaybackRequiresUserGesture = false
                    webView.settings.userAgentString = SNIFF_UA
                    if (cookie != null) {
                        android.webkit.CookieManager.getInstance().setCookie(url, cookie)
                    }
                    var best: Stream? = null
                    var bestScore = Int.MIN_VALUE
                    var finished = false
                    var graceScheduled = false
                    fun mute() {
                        runCatching {
                            webView.evaluateJavascript(
                                "document.querySelectorAll('video,audio')" +
                                    ".forEach(function(m){m.muted=true;m.volume=0;})", null)
                        }
                    }
                    // WebView 只能在主线程销毁：所有收尾统一 post 主线程，
                    // 取消/超时发生在其他线程时也不跨线程 destroy（P2-21）
                    fun destroyWebView() {
                        if (Looper.myLooper() != Looper.getMainLooper()) {
                            handler.post { destroyWebView() }
                            return
                        }
                        runCatching {
                            webView.stopLoading()
                            webView.webViewClient = WebViewClient() // 断回调防迟到拦截
                            (webView.parent as? android.view.ViewGroup)
                                ?.removeView(webView)
                            webView.destroy()
                        }
                    }
                    fun finish() {
                        if (Looper.myLooper() != Looper.getMainLooper()) {
                            handler.post { finish() }
                            return
                        }
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        mute()
                        if (cont.isActive) cont.resume(best)
                        destroyWebView()
                    }
                    fun consider(stream: Stream, score: Int) {
                        if (finished) return
                        if (score > bestScore) { best = stream; bestScore = score }
                        mute() // 嗅探页静音，防预取时后台出声（P1-19）
                        when {
                            bestScore >= 100 -> finish() // 已是主清单，不再等
                            !graceScheduled -> {
                                graceScheduled = true
                                handler.postDelayed({ finish() }, 2_500)
                            }
                        }
                    }
                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView, request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val u = request.url.toString()
                            val score = m3u8Score(u)
                            if (score != null && cont.isActive) {
                                // 随流带回请求头：Referer/UA/Cookie/Origin（P1-21）
                                val reqHeaders = request.requestHeaders ?: emptyMap()
                                fun pick(name: String): String? =
                                    reqHeaders.entries.firstOrNull {
                                        it.key.equals(name, ignoreCase = true)
                                    }?.value?.takeIf { it.isNotBlank() }
                                val headers = buildMap {
                                    put("Referer", pick("Referer") ?: url)
                                    put("User-Agent", pick("User-Agent") ?: SNIFF_UA)
                                    // 只带该流请求自身的 Cookie，不把规则 Cookie
                                    // 发给跨域 CDN（与 P1-13 同域纪律一致）
                                    (pick("Cookie")
                                        ?: android.webkit.CookieManager.getInstance()
                                            .getCookie(u))?.let { put("Cookie", it) }
                                    pick("Origin")?.let { put("Origin", it) }
                                }
                                val stream = Stream(u, headers)
                                view.post { consider(stream, score) } // 回主线程处理
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView, pageUrl: String?) {
                            mute()
                            if (finished || graceScheduled) return
                            graceScheduled = true
                            // 加载完仍无流只等 JS 播放器初始化宽限，不等满超时
                            handler.postDelayed({ finish() }, if (best != null) 1_500 else 6_000)
                        }

                        override fun onReceivedError(
                            view: WebView, request: WebResourceRequest,
                            error: WebResourceError,
                        ) {
                            if (request.isForMainFrame) handler.post { finish() }
                        }

                        override fun onReceivedHttpError(
                            view: WebView, request: WebResourceRequest,
                            errorResponse: WebResourceResponse,
                        ) {
                            if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                                handler.post { finish() }
                            }
                        }
                    }
                    cont.invokeOnCancellation {
                        // 取消可能来自任意线程：只标记并 post 主线程收尾（P2-21）
                        finished = true
                        handler.post {
                            handler.removeCallbacksAndMessages(null)
                            destroyWebView()
                        }
                    }
                    webView.loadUrl(url)
                }
            }
        }
    }

/**
 * 嗅探提取器（P1-10 注册表成员）：与 data 层 StreamExtractor 同属提取器
 * 家族，但依赖 WebView 故留在 ui 层、为 suspend。调用方（取流兜底）
 * 经此入口，不再直调 sniffM3u8；id 与 StreamExtractors.byId 的
 * html 提取器并列登记于此。
 */
object SniffExtractor {
    const val id = "sniff"

    suspend fun extract(
        context: Context, url: String, cookie: String?, timeoutMs: Long = 15_000,
    ): Stream? = sniffM3u8(context, url, cookie, timeoutMs)
}
