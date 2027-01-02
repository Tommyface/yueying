package com.yueying.player.ui

import android.content.Context
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import okio.Path.Companion.toOkioPath
import com.yueying.player.data.ImageProxyInterceptor
import com.yueying.player.data.net.Http
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 封面网络收口（M 批 #18）：Coil 自定义 ImageLoader，与源请求共用
 * Http.client 的连接池/分发器（newBuilder 共享），不再自建第三套栈；
 * CookieJar 置空防封面请求带源 Cookie 串站（Referer/UA 由请求头给）。
 *
 * 加密封面（荔枝图床等 AES/XOR）走 OkHttp 拦截器解密：Coil 的
 * NetworkFetcher 照常做内存/磁盘缓存，磁盘里存的是解密后字节，
 * 不再整图字节进 32MB LRU 与位图双占（DecryptedCoverCache 退役，
 * 仅保留记账兼容）。缓存键为 url+refererHost（见 CoverImage 的
 * coverCacheKey，阶段0 起不再含 Referer/UA 全文），同 URL 不同
 * Referer host 不串图；旧键条目自然被磁盘 LRU 淘汰。
 */
object CoverCrypto {
    /** 加密图判定（全站唯一名单，CoverImage/保存图片/拦截器共用）。 */
    fun isEncrypted(url: String): Boolean =
        url.contains("xnimgtopaiser") || url.contains("/v3/image/") ||
            url.contains("ymkizv84.work") || url.contains("rlkfus.cn") ||
            url.contains("lkkwip.cn") || url.contains("zdmhyg.cn") ||
            url.contains("biacea.cn") || url.contains("ljsjlr.cn") ||
            url.contains("elcvgx.com") || url.contains("bnghgs.cn") ||
            url.contains("changheai.com") ||
            // 黄果/春色的新封面图床（2027-01-02 实测）：真实 JPEG/WEBP
            // 字节前加了同套 AES-CBC 密文头，不解密就是 250KB 的黑图，
            // Skia 报 "Failed to create image decoder with message 'unimplemented'"
            url.contains("dntjno.com") ||
            url.contains(".bnc")

    /** 按域名规则解密图片字节；非加密域名原样返回。失败抛异常。 */
    fun decrypt(url: String, raw0: ByteArray): ByteArray {
        fun hex(s: String) = ByteArray(s.length / 2) {
            s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun aesCbc(key: ByteArray, iv: ByteArray): ByteArray =
            javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                init(javax.crypto.Cipher.DECRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(key, "AES"),
                    javax.crypto.spec.IvParameterSpec(iv))
            }.doFinal(raw0)
        return when {
            url.contains(".bnc") ->
                javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
                    init(javax.crypto.Cipher.DECRYPT_MODE,
                        javax.crypto.spec.SecretKeySpec(
                            "525202f9149e061d".toByteArray(), "AES"))
                }.doFinal(raw0)
            url.contains("changheai.com") || url.contains("dntjno.com") -> aesCbc(
                hex("88ce35562a6f085b53a00145444c445f"),
                hex("d005d14d7ce6312ae54527a659be2c55"))
            url.contains("biacea.cn") || url.contains("ljsjlr.cn") ||
                url.contains("elcvgx.com") || url.contains("bnghgs.cn") -> aesCbc(
                "f5d965df75336270".toByteArray(), "97b60394abc2fbe1".toByteArray())
            url.contains("/v3/image/") || url.contains("ymkizv84.work") ||
                url.contains("rlkfus.cn") || url.contains("lkkwip.cn") ||
                url.contains("zdmhyg.cn") -> {
                val k = (if (url.contains("ymkizv84.work")) "2020-zq3-888"
                    else "2019ysapp7527").toByteArray()
                val raw = raw0.copyOf()
                for (i in 0 until minOf(100, raw.size)) {
                    raw[i] = (raw[i].toInt() xor k[i % k.size].toInt()).toByte()
                }
                raw
            }
            url.contains("xnimgtopaiser") -> aesCbc(
                hex("ea19c21e85d768da4165f5964ab886b2"),
                hex("f4d53ecbc273901e0d9cd7848233c702"))
            else -> raw0
        }
    }
}

object CoverLoader {
    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
    const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0 Mobile Safari/537.36"

    /** 图片下载限并发：图文页多图不再无限并发打站点。 */
    private val semaphore = Semaphore(4)

    /**
     * 解密拦截器：加密域名响应体解密后交回 Coil 缓存/解码。
     * Park 插件 imageDecrypt（aes-cbc/xor/base-envelope）：图片 URL 不带
     * 源 id，先 peek 魔数，非图片且有已装插件规则时逐条试解密；
     * 明文图片零拷贝直通，试解密失败原样交回（Coil 报错占位，不误伤他源图）。
     */
    private val decryptInterceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val url = request.url.toString()
        if (!response.isSuccessful) return@Interceptor response
        val parkRules = com.yueying.player.data.source.park.ParkImageRules.current()
        if (!CoverCrypto.isEncrypted(url) && parkRules.isEmpty()) {
            return@Interceptor response
        }
        val body = response.body // OkHttp5：body 非空
        if (!CoverCrypto.isEncrypted(url)) {
            val peek = runCatching {
                body.source().peek().readByteArray(16)
            }.getOrNull()
            if (peek == null ||
                com.yueying.player.data.source.park.parkLooksLikeImage(peek)) {
                return@Interceptor response
            }
        }
        if (body.contentLength() > MAX_IMAGE_BYTES) {
            body.close()
            throw IOException("图片过大")
        }
        val raw = body.bytes()
        if (raw.size > MAX_IMAGE_BYTES) throw IOException("图片过大")
        val decoded = if (CoverCrypto.isEncrypted(url)) {
            try {
                CoverCrypto.decrypt(url, raw)
            } catch (e: Exception) {
                throw IOException("图片解密失败：${e.message ?: e.javaClass.simpleName}", e)
            }
        } else {
            com.yueying.player.data.source.park.ParkImageRules.tryDecrypt(raw)
                ?: return@Interceptor response.newBuilder()
                    .body(raw.toResponseBody(body.contentType()))
                    .removeHeader("Content-Length")
                    .build()
        }
        response.newBuilder()
            .body(decoded.toResponseBody(body.contentType()))
            .removeHeader("Content-Length")
            .build()
    }

    /** 与 Http.client 共享连接池/分发器；无 Cookie、带解密/反代拦截器。 */
    val client: OkHttpClient by lazy {
        Http.client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            // 顺序关键（批次J）：解密拦截器在外层（先看到**原始** URL，
            // CoverCrypto.isEncrypted 靠域名判定，改写后就会失效）；
            // 反代拦截器在内层做 URL 改写。两者都只对图片生效。
            .addInterceptor(decryptInterceptor)
            .addInterceptor(ImageProxyInterceptor())
            .build()
    }

    @Volatile private var loader: ImageLoader? = null

    /** 全 App 唯一 ImageLoader：内存 20% 堆、磁盘 128MB 明示上限。 */
    fun get(context: Context): ImageLoader = loader ?: synchronized(this) {
        loader ?: ImageLoader.Builder(context.applicationContext)
            // Coil3：okHttpClient() 已移除，改 components 注册
            // OkHttp fetcher 并注入共享 client（连接池/分发器/
            // 解密拦截器/无 Cookie 全部保留）；缺 coil-network-okhttp
            // 依赖时网络图会静默失败，故 build.gradle 显式声明。
            // 注：Coil3 磁盘缓存目录/格式与 Coil2 不同，升级后旧
            // 封面缓存一次性失效重下（covers 目录同名新格式）。
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { client }))
            }
            .memoryCache {
                // Coil3：Builder 无 Context 参，maxSizePercent 带 Context
                MemoryCache.Builder()
                    .maxSizePercent(context.applicationContext, 0.20).build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.applicationContext.cacheDir
                        .resolve("covers").toOkioPath())
                    .maxSizeBytes(128L * 1024 * 1024)
                    .build()
            }
            // 全局关 crossfade（阶段0，与 CoverImage 请求级一致）：
            // 列表封面滚动/缓存命中不淡入闪烁；个别页面要淡入时
            // 在自己的 ImageRequest 上单独开
            .crossfade(false)
            .build().also { loader = it }
    }

    /**
     * 保存图片/图文下载统一入口：共享 client（解密拦截器已处理加密图）、
     * 限并发、状态码校验、20MB 上限、可取消。失败抛 IllegalStateException。
     */
    suspend fun fetchBytes(url: String, referer: String,
                           userAgent: String? = null): ByteArray =
        semaphore.withPermit {
            suspendCancellableCoroutine { cont ->
                val request = Request.Builder().url(url)
                    .header("User-Agent", userAgent ?: UA)
                    .header("Accept", "image/*,*/*;q=0.8")
                    .apply {
                        referer.takeIf { it.isNotBlank() }
                            ?.let { header("Referer", it) }
                    }
                    .build()
                val call = client.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(
                            IllegalStateException(
                                "图片下载失败：${e.message ?: e.javaClass.simpleName}", e))
                    }

                    override fun onResponse(call: okhttp3.Call, response: Response) {
                        val result = runCatching {
                            response.use { resp ->
                                if (!resp.isSuccessful) {
                                    throw IllegalStateException(
                                        "图片下载失败 HTTP ${resp.code}")
                                }
                                val body = resp.body // OkHttp5：body 非空
                                if (body.contentLength() > MAX_IMAGE_BYTES) {
                                    throw IllegalStateException("图片过大")
                                }
                                val bytes = body.bytes()
                                if (bytes.isEmpty()) {
                                    throw IllegalStateException("图片下载为空")
                                }
                                if (bytes.size > MAX_IMAGE_BYTES) {
                                    throw IllegalStateException("图片过大")
                                }
                                bytes
                            }
                        }
                        if (!cont.isActive) return
                        result.onSuccess { cont.resume(it) }
                            .onFailure { cont.resumeWithException(it) }
                    }
                })
            }
        }
}
