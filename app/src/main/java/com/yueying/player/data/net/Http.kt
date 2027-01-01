package com.yueying.player.data.net

import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.data.source.httpStatusError
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HttpResponse(
    val status: Int,
    val body: String,
    val finalUrl: String,
    val headers: Map<String, List<String>> = emptyMap(),
    val bodyBytes: ByteArray = ByteArray(0),
) {
    val isSuccessful: Boolean get() = status in 200..299
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()
}

/**
 * Cookie 存储（P2-33）：按 OkHttp 官方域名/路径/secure 匹配（Cookie.matches），
 * https 的 secure Cookie 不发 http、子域规则与浏览器一致，不再按 host 裸存串站；
 * 过期即清、单域与总量设上限防膨胀；列表操作同步防并发 CME/丢数据。
 * PoW 类源用 [shared] 按源名取进程内共享实例：适配器重建（规则/订阅刷新）
 * 不丢已解出的 PoW Cookie（进程重启后重新求解）。
 */
class SourceCookieJar : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val now = System.currentTimeMillis()
        for (cookie in cookies) {
            val list = store.getOrPut(cookie.domain) { mutableListOf() }
            synchronized(list) {
                list.removeAll {
                    it.name == cookie.name && it.path == cookie.path ||
                        it.expiresAt <= now
                }
                if (cookie.expiresAt > now) list.add(cookie)
                while (list.size > MAX_PER_DOMAIN) list.removeAt(0)
            }
        }
        // 总量上限：超限时整域淘汰最旧写入的域（近似 LRU，足够防膨胀）
        if (store.size > MAX_DOMAINS) {
            store.keys.take(store.size - MAX_DOMAINS).forEach { store.remove(it) }
        }
    }

    /**
     * 手动验证 Cookie 回填（M 批 #17）：把 WebView 拿到的
     * "k=v; k2=v2" 按目标 host 写入本 jar，后续该源请求自动携带。
     */
    fun importHeader(url: String, header: String) {
        val httpUrl = runCatching {
            okhttp3.HttpUrl.Builder()
                .scheme(if (url.startsWith("http://")) "http" else "https")
                .host(java.net.URI(url).host ?: return)
                .build()
        }.getOrNull() ?: return
        val cookies = header.split(";").mapNotNull { part ->
            val kv = part.trim().split("=", limit = 2)
            if (kv.size != 2 || kv[0].isBlank()) null
            else runCatching {
                Cookie.Builder().name(kv[0].trim()).value(kv[1].trim())
                    .domain(httpUrl.host).path("/").build()
            }.getOrNull()
        }
        if (cookies.isNotEmpty()) saveFromResponse(httpUrl, cookies)
    }

    /** 清除某 URL host 及其父域的 Cookie（Park 插件 this.cookies.clear 用）。 */
    fun clearFor(url: String) {
        val host = runCatching { java.net.URI(url).host?.lowercase() }
            .getOrNull() ?: return
        var domain: String? = host
        while (domain != null) {
            store.remove(domain)
            val dot = domain.indexOf('.')
            domain = if (dot in 1 until domain.length - 1) domain.substring(dot + 1) else null
            if (domain != null && !domain.contains('.')) domain = null
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val out = mutableListOf<Cookie>()
        // 候选域：host 本身及其父域（hostOnly 由 Cookie.matches 再判定）
        var domain: String? = url.host
        while (domain != null) {
            store[domain]?.let { list ->
                synchronized(list) {
                    list.removeAll { it.expiresAt <= now }
                    list.filterTo(out) { it.matches(url) }
                }
            }
            val dot = domain.indexOf('.')
            domain = if (dot in 1 until domain.length - 1) domain.substring(dot + 1) else null
            if (domain != null && !domain.contains('.')) domain = null
        }
        return out
    }

    companion object {
        private const val MAX_PER_DOMAIN = 50
        private const val MAX_DOMAINS = 64
        private val sharedJars = ConcurrentHashMap<String, SourceCookieJar>()

        /** 按源名共享的 jar：同一源适配器重建后 PoW Cookie 仍在。 */
        fun shared(sourceKey: String): SourceCookieJar =
            sharedJars.getOrPut(sourceKey) { SourceCookieJar() }
    }
}

/**
 * 全 App 唯一 OkHttp 栈（P0-9 超时/取消纪律）：
 * - callTimeout 12s 封顶单请求全程（含慢速滴流），connect/read 只作分段上限；
 * - 全部请求走 enqueue + suspendCancellableCoroutine，协程取消即 call.cancel()，
 *   UI/sourceCall 的 withTimeout 真正能停掉在途请求，不再等阻塞 execute 返回；
 * - [get] 最多 2 次尝试，且只重试连接类失败（NETWORK）与 5xx；
 *   超时已等满 callTimeout 不重试，4xx 不重试；
 * - 多镜像适配器必须用 [getOnce]/[execute] 单次尝试，靠镜像循环换线，
 *   禁止镜像 × 重试叠加（黑桃 15 域名曾达 45 次、黄果AI 16 镜像曾达 48 次）。
 */
object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        // 网络收口（M 批 #18）：全局并发上限，全源搜索/封面/取流共用
        // 同一分发器时不无限排队打站点；单 host 6 与全源搜索并发同档
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 6
        })
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        // DNS 收口（批次H）：手动开 DoH 全程走 DoH；默认只在系统 DNS
        // 出现污染特征（Meta/Twitter 网段、Teredo、回环）时自动改为 DoH
        // 复查，见 data/net/SourceDns.kt / PoisonIp.kt
        .dns(SourceDns)
        .cookieJar(SourceCookieJar())
        .build()

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResponse =
        getWithHeaders(url) { headers }

    /** 按源 client 版（P1-9 SourceContext 注入）：重试纪律与 [get] 完全一致。 */
    suspend fun get(
        url: String, headers: Map<String, String>, client: OkHttpClient,
    ): HttpResponse = getWithHeaders(url, client) { headers }

    /**
     * 带动态请求头的 GET（P2-30）：每次尝试都重新调用 [headers] 生成，
     * 签名类源（金牌 t/sign）重试时用新签名，不复用旧 t/sign 被拒。
     * 只重试连接类失败与 408/429/5xx（P2-29），404/403 立即抛分类错误。
     */
    suspend fun getWithHeaders(
        url: String,
        headers: () -> Map<String, String>,
    ): HttpResponse = getWithHeaders(url, client, headers)

    suspend fun getWithHeaders(
        url: String,
        client: OkHttpClient,
        headers: () -> Map<String, String>,
    ): HttpResponse {
        var last: SourceException? = null
        repeat(2) { attempt ->
            try {
                return getOnce(url, headers(), client)
            } catch (e: SourceException) {
                if (!e.isRetryable) throw e
                last = e
                if (attempt < 1) delay(600L)
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "网络错误 $url")
    }

    /**
     * POST JSON（游客登录等，P2-30）：连接类失败重试 1 次（一次抖动不整源失败）；
     * 超时不重试（可能已在服务端生效且已等满 callTimeout），状态码不重试。
     */
    suspend fun postJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse = postJson(url, json, headers, client)

    suspend fun postJson(
        url: String,
        json: String,
        headers: Map<String, String>,
        client: OkHttpClient,
    ): HttpResponse {
        var last: SourceException? = null
        repeat(2) { attempt ->
            val body = json.toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(url).post(body)
                .header("User-Agent", UA)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            try {
                val resp = execute(request, client)
                if (!resp.isSuccessful) {
                    throw SourceException(httpStatusError(resp.status),
                        "HTTP ${resp.status} $url", httpStatus = resp.status)
                }
                return resp
            } catch (e: SocketTimeoutException) {
                throw SourceException(SourceError.TIMEOUT, "请求超时 $url", e)
            } catch (e: SourceException) {
                throw e
            } catch (e: IOException) {
                last = SourceException(SourceError.NETWORK,
                    "网络错误 $url: ${e.message}", e)
                if (attempt < 1) delay(600L)
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "网络错误 $url")
    }

    /** 单次 GET 不重试：多镜像适配器的镜像循环专用，换线即下一次尝试。 */
    suspend fun getOnce(url: String, headers: Map<String, String> = emptyMap()): HttpResponse =
        getOnce(url, headers, client)

    suspend fun getOnce(
        url: String, headers: Map<String, String>, client: OkHttpClient,
    ): HttpResponse {
        // 显式 Cookie 头并入 cookie jar（批次H，黑桃短剧真机取证）：
        // OkHttp 的 BridgeInterceptor 在 jar 有该域 Cookie 时会用 jar 结果**覆盖**
        // 请求自带的 Cookie 头，规则 Cookie（heitao_age_confirmed=1）被整条丢掉，
        // 于是内页/播放器页回年龄确认页（player_aaaa=false，len 3068 而非 1876）。
        // 先写进 jar 再发，两个 Cookie 合并送出。
        headers["Cookie"]?.let { runCatching {
            (client.cookieJar as? SourceCookieJar)?.importHeader(url, it) } }
        val request = Request.Builder().url(url).apply {
            header("User-Agent", UA)
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        val resp = try {
            execute(request, client)
        } catch (e: SocketTimeoutException) {
            throw SourceException(SourceError.TIMEOUT, "请求超时 $url", e)
        } catch (e: IOException) {
            throw SourceException(SourceError.NETWORK, "网络错误 $url: ${e.message}", e)
        }
        if (!resp.isSuccessful) {
            throw SourceException(httpStatusError(resp.status),
                "HTTP ${resp.status} $url", httpStatus = resp.status)
        }
        return resp
    }

    /**
     * 可取消地执行任意请求（适配器自带 client/签名头/POST 共用）：
     * enqueue 异步执行，协程取消时 call.cancel()；响应体在 OkHttp 线程读完再恢复。
     * 传输失败抛原始 [IOException]（callTimeout 抛 SocketTimeoutException 子类），
     * 状态码不判读，交调用方按原有逻辑处理。
     */
    suspend fun execute(request: Request, client: OkHttpClient = this.client): HttpResponse =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isActive) return // 已取消：取消异常由协程侧抛出
                    cont.resumeWithException(
                        if (e is InterruptedIOException && e !is SocketTimeoutException)
                            SocketTimeoutException(e.message ?: "timeout").apply { initCause(e) }
                        else e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            val charset = resp.body.contentType()?.charset() // OkHttp5 body 非空
                                ?: Charsets.UTF_8
                            // 响应体上限（P2-41）：异常大响应不全量入内存 OOM
                            val bytes = readCapped(resp)
                            HttpResponse(
                                status = resp.code,
                                body = String(bytes, charset),
                                finalUrl = resp.request.url.toString(),
                                headers = resp.headers.toMultimap(),
                                bodyBytes = bytes,
                            )
                        }
                    } catch (e: SourceException) {
                        if (cont.isActive) cont.resumeWithException(e)
                        return
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resumeWithException(
                            if (e is InterruptedIOException && e !is SocketTimeoutException)
                                SocketTimeoutException(e.message ?: "timeout")
                                    .apply { initCause(e) }
                            else e)
                        return
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    /** 响应体上限 8MB：列表/详情/配置足够，超限按解析错误抛（不重试、不换镜像）。 */
    const val MAX_BODY_BYTES = 8 * 1024 * 1024

    private fun readCapped(resp: Response): ByteArray {
        val body = resp.body // OkHttp5 body 非空
        if (body.contentLength() > MAX_BODY_BYTES) {
            throw SourceException(SourceError.PARSE,
                "响应过大（${body.contentLength() / 1024}KB）${resp.request.url}")
        }
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > MAX_BODY_BYTES) {
                    throw SourceException(SourceError.PARSE,
                        "响应过大（>${MAX_BODY_BYTES / 1024 / 1024}MB）${resp.request.url}")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
}
