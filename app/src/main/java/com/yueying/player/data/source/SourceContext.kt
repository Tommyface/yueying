package com.yueying.player.data.source

import com.yueying.player.data.net.Http
import com.yueying.player.data.net.HttpResponse
import com.yueying.player.data.net.SourceCookieJar
import com.yueying.player.domain.model.SourceManifest
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * SourceContext 注入（P1-9）：适配器统一从这里拿 Http/Cookie/限流，
 * 不再直用 Http 单例或自建 client（花果 PoW、黄剧长连接、51爆料 PoW
 * 此前各建一份 newBuilder，Cookie/超时纪律散落各源）。
 *
 * 纪律不变：底层仍是全 App 唯一 OkHttp 栈（Http.client 的连接池/分发器
 * 经 newBuilder 共享），callTimeout 12s 封顶、重试只一层、镜像单次尝试
 * 全部由 Http 实现，本类只做「按源选 client 变体 + 按源限流」的转发。
 *
 * 实例按源 id 进程内共享（[SourceContexts]）：适配器重建（规则热更新/
 * 订阅刷新）不丢 PoW Cookie 与限流状态，与旧 SourceCookieJar.shared
 * 语义一致。profile 决定 client 变体，同一源 profile 不变（代码声明）。
 */
class SourceContext private constructor(
    val manifest: SourceManifest,
    val profile: Profile,
    val cookieJar: CookieJar,
    val client: OkHttpClient,
    private val minIntervalMs: Long,
    private val semaphore: Semaphore,
) {
    /** client 变体：差异只在 Cookie 隔离/重定向/连接超时，callTimeout 恒 12s。 */
    enum class Profile {
        /** 默认：共享 Http.client（全局 CookieJar 按域匹配）。 */
        DEFAULT,

        /** PoW 源（花果）：按源共享 CookieJar + 不自动跟随重定向（手动跟随防环）。 */
        POW_NO_REDIRECT,

        /** PoW 源（51爆料）：按源共享 CookieJar，正常重定向。 */
        POW,

        /** 游客授权偶发慢（黄剧）：connect 10s，其余同默认。 */
        LONG_CONNECT,
    }

    @Volatile private var lastRequestAt = 0L
    private val throttleMutex = Mutex()

    /**
     * 按源限流（最小请求间隔）：花果单 IP 限速严，旧实现适配器内 throttle
     * 1.2s，现收编到这里（profile 外由工厂按源声明 minIntervalMs）。
     * 串行化等待防并发请求同时算出同一等待而齐发。
     */
    suspend fun throttle() {
        if (minIntervalMs <= 0) return
        throttleMutex.withLock {
            val wait = minIntervalMs - (System.currentTimeMillis() - lastRequestAt)
            if (lastRequestAt > 0 && wait > 0) delay(wait)
            lastRequestAt = System.currentTimeMillis()
        }
    }

    /** 按源并发上限内执行（默认 4，与图片下载 Semaphore 同档；0/负数=不限）。 */
    suspend fun <T> limited(block: suspend () -> T): T = semaphore.withPermit { block() }

    // ---- Http 转发：签名与 Http 一一对应，适配器把 Http. 换成 context. 即可 ----
    // 网络收口（M 批 #18）：转发层统一过 throttle（最小间隔）+
    // limited（按源并发上限，默认 4），此前 limited 零调用是假限流。
    // 注意嵌套：适配器不要在 limited 块内再调 context 请求（会占双名额），
    // 现有适配器均未用 limited，无此问题；重试在 Http 内部完成，
    // 一次转发只占一个名额。

    /** 手动验证 Cookie 回填（M 批 #17）：写入本源 jar（共享 jar 时按域匹配）。 */
    fun importCookies(baseUrl: String, cookieHeader: String) {
        (cookieJar as? SourceCookieJar)?.importHeader(baseUrl, cookieHeader)
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResponse {
        throttle(); return limited { Http.get(url, headers, client) }
    }

    suspend fun getWithHeaders(
        url: String,
        headers: () -> Map<String, String>,
    ): HttpResponse {
        throttle(); return limited { Http.getWithHeaders(url, client, headers) }
    }

    suspend fun getOnce(url: String, headers: Map<String, String> = emptyMap()): HttpResponse {
        throttle(); return limited { Http.getOnce(url, headers, client) }
    }

    suspend fun postJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse {
        throttle(); return limited { Http.postJson(url, json, headers, client) }
    }

    /** 任意请求（签名头/POST form 等）：状态码不判读，交调用方，与 Http.execute 同义。 */
    suspend fun execute(request: Request): HttpResponse {
        throttle(); return limited { Http.execute(request, client) }
    }

    companion object {
        internal fun create(
            manifest: SourceManifest,
            profile: Profile,
            minIntervalMs: Long = 0,
            maxConcurrent: Int = 4,
        ): SourceContext {
            val jar: CookieJar = when (profile) {
                Profile.POW, Profile.POW_NO_REDIRECT ->
                    SourceCookieJar.shared(manifest.id)
                else -> Http.client.cookieJar
            }
            val client = when (profile) {
                Profile.DEFAULT -> Http.client
                Profile.POW -> Http.client.newBuilder()
                    .cookieJar(jar)
                    .callTimeout(12, TimeUnit.SECONDS).build()
                Profile.POW_NO_REDIRECT -> Http.client.newBuilder()
                    .cookieJar(jar).followRedirects(false)
                    .callTimeout(12, TimeUnit.SECONDS).build()
                Profile.LONG_CONNECT -> Http.client.newBuilder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .callTimeout(12, TimeUnit.SECONDS).build()
            }
            return SourceContext(
                manifest, profile, jar, client, minIntervalMs,
                Semaphore(maxConcurrent.coerceAtLeast(1)),
            )
        }
    }
}

/**
 * 按源 id 共享的 SourceContext 注册表。适配器经 SourceAdapter.context
 * 默认实现取 DEFAULT；特殊源在类内 override context 声明 profile
 * （花果/黄剧/51爆料），注册表与 UI 不感知。
 */
object SourceContexts {
    private val cache = ConcurrentHashMap<String, SourceContext>()

    fun forManifest(
        manifest: SourceManifest,
        profile: SourceContext.Profile = SourceContext.Profile.DEFAULT,
        minIntervalMs: Long = 0,
    ): SourceContext {
        // key 带 profile：同源误用两种 profile 时不串 client（正常不会发生）
        val key = manifest.id + "|" + profile.name
        return cache.getOrPut(key) {
            SourceContext.create(manifest, profile, minIntervalMs)
        }
    }
}
