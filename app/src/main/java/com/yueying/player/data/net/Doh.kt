package com.yueying.player.data.net

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.yueying.player.data.safeBoolean

/**
 * DoH 防 DNS 污染开关（默认关，手动开启才生效）。
 *
 * 评估结论（2026-12-27）：现有 51 源（141 个 baseUrl / 125 个域名，
 * 以轮换 .cc/.com 与 cloudfront 为主）已知失败里没有确认的 DNS
 * 污染案例——E站不可达、网果/发果拦云出口 IP、51爆料/花果 PoW
 * 403、蓝果疑似 SNI/IP 层拦截、封面 cloudfront 域名是分发已删除
 * 的全球 NODATA，这些 DoH 都救不了。DoH 只对「本地运营商 DNS
 * 劫持/投毒/NXDOMAIN 注入」有效，且把查询信任从本地解析器转移
 * 给 DoH 服务商（阿里/360，国内端点本身也可能对部分域名返回
 * 过滤结果），故只作默认关的可选兜底，不默认开启、不改变现有
 * 任何源的默认行为。
 *
 * 依赖核查：okhttp-dnsoverhttps 与 media3-datasource-okhttp 均不在
 * 离线 Gradle 缓存，手动流水线无法打包，故手写 JSON API 查询 +
 * 自定义 [Dns]（见 [DohDns]），零新依赖、不动 deps-allowlist。
 */
object DohSettings {
    private const val PREFS = "net"
    private const val KEY_ENABLED = "doh_enabled"

    // Compose 状态供设置页开关重组；JVM selftest 无 android.os.Looper，
    // mutableStateOf 初始化会抛 ExceptionInInitializerError 拖垮全部源的
    // 网络栈（DohDns 在 Http.client 内），故创建失败时降级普通 volatile，
    // Android 上行为不变。
    private val state: MutableState<Boolean>? =
        runCatching { mutableStateOf(false) }.getOrNull()
    @Volatile private var plainEnabled = false
    var enabled: Boolean
        get() = state?.value ?: plainEnabled
        private set(value) {
            plainEnabled = value
            state?.value = value
        }

    @Volatile private var loaded = false

    /** 启动载入（MainActivity.onCreate 最先调用，赶在首个请求前）。 */
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        // 偏好损坏不许在 onCreate 抛错：降级默认关
        enabled = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .safeBoolean(KEY_ENABLED, false)
        }.getOrDefault(false)
    }

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, on).apply()
        // 切换即时生效于新连接：清 DoH 缓存 + 淘汰空闲连接池，
        // 否则已池化连接继续走旧解析结果直到自然过期。
        // evictAll 只关空闲连接，不打断在途请求/播放。
        DohDns.clearCache()
        runCatching { Http.client.connectionPool.evictAll() }
    }
}

/** DoH JSON 应答解析结果（纯逻辑可单测，不依赖 org.json 桩）。 */
internal data class DohAnswer(
    val status: Int,
    val addresses: List<InetAddress>,
    val cname: String?,
    val ttlSec: Long,
)

/**
 * 解析 dns-json 应答（阿里 dns.alidns.com/resolve、360
 * doh.360.cn/resolve 同格式）：只取 [wantType]（1=A / 28=AAAA）
 * 的 IP 字面量记录，CNAME（type=5）单独返回供递归查询。
 * data 非 IP 字面量一律丢弃——绝不把域名交给 InetAddress
 * 触发系统 DNS（那正是要绕开的解析路径）。
 */
internal fun parseDohAnswer(body: String, wantType: Int): DohAnswer {
    val status = Regex(""""Status"\s*:\s*(\d+)""")
        .find(body)?.groupValues?.get(1)?.toIntOrNull() ?: -1
    val addresses = mutableListOf<InetAddress>()
    var cname: String? = null
    var ttl = Long.MAX_VALUE
    // Answer 数组元素为扁平对象，逐个 {...} 提取字段（字段序不限）
    for (obj in Regex("""\{[^{}]*\}""").findAll(body)) {
        val s = obj.value
        val type = Regex(""""type"\s*:\s*(\d+)""")
            .find(s)?.groupValues?.get(1)?.toIntOrNull() ?: continue
        val data = Regex(""""data"\s*:\s*"([^"]*)"""")
            .find(s)?.groupValues?.get(1) ?: continue
        val recTtl = Regex(""""TTL"\s*:\s*(\d+)""")
            .find(s)?.groupValues?.get(1)?.toLongOrNull()
        when {
            type == wantType && isIpLiteral(data) -> {
                runCatching { InetAddress.getByName(data) }
                    .getOrNull()?.let { addresses += it }
                if (recTtl != null) ttl = minOf(ttl, recTtl)
            }
            type == 5 && cname == null -> cname = data.trimEnd('.')
        }
    }
    return DohAnswer(status, addresses, cname,
        if (ttl == Long.MAX_VALUE) 60 else ttl)
}

/** IP 字面量判定（v4 四段数字 / v6 含冒号），防域名混入触发系统解析。 */
internal fun isIpLiteral(host: String): Boolean {
    if (host.contains(':')) return host.all {
        it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
    }
    val parts = host.split('.')
    return parts.size == 4 && parts.all { p ->
        p.isNotEmpty() && p.all { it.isDigit() } &&
            (p.toIntOrNull() ?: 256) in 0..255
    }
}

/**
 * 委托式 Dns：挂在全 App 唯一 OkHttp 栈 [Http.client] 上，
 * 所有 newBuilder 派生 client（SourceContext 各 profile、封面
 * CoverLoader、TVBox/自定义源导入）自动继承，开关切换无需
 * 重建任何 client，封面与源 API 流量一并覆盖。播放器流量
 * 默认走 DefaultHttpDataSource（系统 DNS），DoH 开启时
 * MediaCache 改走 OkHttp 数据源才覆盖（见 ui/MediaCache.kt）；
 * WebView 嗅探/手动验证走 Chromium 自身解析，不覆盖。
 *
 * 查询：阿里 DoH（bootstrap 固定 IP，见下）优先、360 备选，
 * A/AAAA 并行、TTL 缓存。任何失败/空结果回退系统 DNS——
 * 可用性优先于纯净性：端点不可达时不拖垮全部源，代价是
 * 该域名本次仍可能吃到污染结果（回退结果只缓存 60s）。
 * 国内端点选型：Cloudflare/Google DoH 在国内常不可达/被干扰；
 * 阿里/360 国内可达、延迟低，但查询域名可见于服务商，且其
 * 应答可能受合规过滤——防的是本地运营商劫持，不是全域封锁。
 * ECS：JSON API 不带 client subnet，CDN 可能返回非最优节点，
 * 这也是默认关的原因之一。
 */
object DohDns : Dns {
    // 阿里 DoH 主机名 bootstrap：固定 IP 直连（SNI/证书校验仍按
    // dns.alidns.com），不经可能被污染的系统 DNS 解析端点本身，
    // 同 OkHttp DnsOverHttps 的 bootstrapDnsHosts 做法。
    private val bootstrapIps = listOf("223.5.5.5", "223.6.6.6")
        .map { InetAddress.getByName(it) }

    private val endpoints = listOf(
        "https://dns.alidns.com/resolve",
        "https://doh.360.cn/resolve",
    )

    /** DoH 查询专用 client：独立于 Http 栈防递归，短超时不吃 callTimeout 预算。 */
    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns { override fun lookup(hostname: String) =
                if (hostname == "dns.alidns.com") bootstrapIps
                else Dns.SYSTEM.lookup(hostname) })
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3000, TimeUnit.MILLISECONDS)
            .build()
    }

    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "doh-query").apply { isDaemon = true }
    }

    private data class CacheEntry(
        val addresses: List<InetAddress>, val expiresAtMs: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun clearCache() = cache.clear()

    /**
     * 不受开关影响的一次 DoH 解析（[SourceDns] 的污染兜底用）。
     * 失败返回空表，调用方自己决定回退策略；不走 [cache]，
     * 避免把“污染命中才查”的结果当成全局缓存。
     */
    fun remoteLookup(hostname: String): List<InetAddress> =
        runCatching { dohLookup(hostname).first }.getOrDefault(emptyList())

    override fun lookup(hostname: String): List<InetAddress> {
        if (!DohSettings.enabled || hostname == "localhost" ||
            isIpLiteral(hostname)) {
            return Dns.SYSTEM.lookup(hostname)
        }
        val key = hostname.lowercase()
        cache[key]?.let {
            if (it.expiresAtMs > System.currentTimeMillis()) {
                return it.addresses
            }
            cache.remove(key, it)
        }
        val doh = runCatching { dohLookup(hostname) }.getOrNull()
        if (doh != null && doh.first.isNotEmpty()) {
            putCache(key, doh.first,
                doh.second.coerceIn(30, 300) * 1000)
            return doh.first
        }
        // 回退系统 DNS（失败抛 UnknownHostException，与系统行为一致）
        val system = Dns.SYSTEM.lookup(hostname)
        if (system.isEmpty()) throw UnknownHostException(hostname)
        putCache(key, system, 60_000)
        return system
    }

    private fun putCache(key: String, addresses: List<InetAddress>,
                         ttlMs: Long) {
        if (cache.size > 256) cache.clear()
        cache[key] = CacheEntry(addresses,
            System.currentTimeMillis() + ttlMs)
    }

    /** A/AAAA 并行查询合并（A 在前：无 v6 网络不先撞 v6 连接超时）。 */
    private fun dohLookup(hostname: String): Pair<List<InetAddress>, Long> {
        val aFuture = executor.submit<DohAnswer?> { queryType(hostname, 1) }
        val aaaaFuture = executor.submit<DohAnswer?> { queryType(hostname, 28) }
        // 总截止 5s：Http callTimeout 12s 还要留给建连与响应
        val deadline = System.currentTimeMillis() + 5000
        fun await(f: java.util.concurrent.Future<DohAnswer?>): DohAnswer? =
            runCatching {
                f.get((deadline - System.currentTimeMillis())
                    .coerceAtLeast(1), TimeUnit.MILLISECONDS)
            }.getOrElse { f.cancel(true); null }
        val a = await(aFuture)
        val aaaa = await(aaaaFuture)
        val addresses = (a?.addresses.orEmpty() + aaaa?.addresses.orEmpty())
            .distinct()
        val ttl = listOfNotNull(
            a?.takeIf { it.addresses.isNotEmpty() }?.ttlSec,
            aaaa?.takeIf { it.addresses.isNotEmpty() }?.ttlSec,
        ).minOrNull() ?: 60
        return addresses to ttl
    }

    /** 单类型查询：端点逐个试，CNAME 无地址记录时递归查目标（限深 2）。 */
    private fun queryType(name: String, type: Int, depth: Int = 0): DohAnswer? {
        val typeName = if (type == 1) "A" else "AAAA"
        for (endpoint in endpoints) {
            val answer = runCatching {
                val url = endpoint + "?name=" +
                    URLEncoder.encode(name, "UTF-8") + "&type=" + typeName
                val request = Request.Builder().url(url)
                    .header("Accept", "application/dns-json")
                    .build()
                bootstrapClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else resp.body.string().let { parseDohAnswer(it, type) }
                }
            }.getOrNull() ?: continue
            if (answer.addresses.isNotEmpty()) return answer
            val cname = answer.cname
            if (cname != null && depth < 2 && cname != name) {
                queryType(cname, type, depth + 1)?.let {
                    if (it.addresses.isNotEmpty()) return it
                }
            }
            // NXDOMAIN（Status=3）两端点结论一致，不再试备选，
            // 直接回退系统 DNS 做最后确认
            if (answer.status == 3) return answer
        }
        return null
    }
}
