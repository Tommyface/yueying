package com.yueying.player.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import com.yueying.player.domain.model.SubtitleTrack
import com.yueying.player.domain.model.inferSubtitleMimeType
import com.yueying.player.domain.model.isDashUrl
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * SimpleCache 分片缓存 + 下一集分片预载（P0-6，补齐双预取后半）。
 *
 * 依赖核查：SimpleCache/CacheDataSource/CacheWriter 在
 * media3-datasource 1.5.1（media3-exoplayer 的传递依赖，Gradle 缓存
 * 已有该 aar，手动流水线 collect_deps 全量收 androidx aar），
 * StandaloneDatabaseProvider 在 media3-database 1.5.1（同为传递依赖
 * 且已缓存）。未引入未缓存新依赖；build.gradle 显式声明
 * media3-datasource 只是把传递依赖写明。
 *
 * 设计：
 * - 单例 SimpleCache，目录 filesDir/media-cache（不用 cacheDir：
 *   系统清缓存会删文件留索引；filesDir 靠 LRU 上限自控），
 *   LeastRecentlyUsedCacheEvictor 上限 512MB 自动淘汰最久未用分片，
 *   诊断页可看占用/一键清空。
 * - 播放数据源 = CacheDataSource(上游带本集 headers 的 HTTP)，
 *   FLAG_IGNORE_CACHE_ON_ERROR：缓存读/写出错自动回退直连，
 *   缓存永远不成为播放失败原因。初始化失败（磁盘满等）同样
 *   回退纯 HTTP，不拖垮播放。
 * - m3u8 播放列表不进缓存（直连）：直播列表会过期，缓存住会导致
 *   列表不刷新、播到缓存窗口末尾卡死；分片/key/init 段进缓存，
 *   这才是起播/切集速度的大头。渐进文件（mp4 等）整段进缓存，
 *   重播/seek 回拖命中。
 * - 缓存键 = URL（默认 CacheKeyFactory）：带 token 的地址换 token
 *   即新键、旧分片靠 LRU 淘汰；同 URL 不同 headers 共用分片
 *   （内容相同，无碍）。
 * - 预载：下一集预解析成功后，HLS 预载播放列表解析出的
 *   key/init + 前 3 个分片（单片上限 4MB，够首帧+起播缓冲），
 *   渐进文件预载前 8MB。不用 HlsDownloader（它下整集，与当前
 *   播放抢带宽且费流量）。计量网络（移动数据）跳过预载；
 *   切集/离开播放页取消在途预载，播放接管同一分片。
 * - 批次B：第二重预取主路径换 DefaultPreloadManager 磁盘
 *   预缓存（ui/NextEpisodePreloader，N+1 前 3 秒 + N+2 清单/
 *   首片，写本单例 SimpleCache）；本文件手写 CacheWriter 预载
 *   降为管理器建不起来时的兜底。cancelPreload/isPreloaded/
 *   cancelPreloadIfTarget 已统一覆盖两条路径，调用方无感，
 *   同一时刻只跑一条，绝不双下载同一分片。
 */
object MediaCache {
    const val MAX_BYTES = 512L * 1024 * 1024
    private const val PRELOAD_SEGMENTS = 3
    private const val PRELOAD_SEGMENT_CAP = 4L * 1024 * 1024
    private const val PRELOAD_PROGRESSIVE_BYTES = 8L * 1024 * 1024
    private const val PLAYLIST_READ_CAP = 2 * 1024 * 1024
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"

    @Volatile private var cache: SimpleCache? = null
    @Volatile private var initFailed = false

    private fun cacheDir(context: Context): File =
        File(context.applicationContext.filesDir, "media-cache")

    /** 懒初始化：首次播放/预载才建（扫目录+开 DB 不拖冷启动） */
    @Synchronized
    private fun cache(context: Context): SimpleCache? {
        cache?.let { return it }
        if (initFailed) return null
        return runCatching {
            val dir = cacheDir(context).apply { mkdirs() }
            SimpleCache(dir, LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                StandaloneDatabaseProvider(context.applicationContext))
        }.onSuccess { cache = it }
            .onFailure { initFailed = true }
            .getOrNull()
    }

    /**
     * 播放 HTTP 工厂：默认 DefaultHttpDataSource（HttpURLConnection，
     * 系统 DNS，行为与接入 DoH 前完全一致）；DoH 开启时改走
     * OkHttp 数据源，继承 Http 栈的委托解析，播放分片/列表/key
     * 一并防污染（media3-datasource-okhttp 不在离线缓存，手写
     * [OkHttpMediaDataSource]）。工厂在起播/预载时创建，开关
     * 切换对下一次起播生效，不打断正在播放的流。
     */
    private fun httpFactory(headers: Map<String, String>): DataSource.Factory =
        if (com.yueying.player.data.net.DohSettings.enabled) {
            OkHttpMediaFactory(UA, headers)
        } else {
            DefaultHttpDataSource.Factory()
                .setUserAgent(UA)
                .setDefaultRequestProperties(headers)
        }

    /**
     * 播放/预载共用数据源工厂：分片走缓存、m3u8 列表直连。
     * 缓存不可用时返回纯 HTTP 工厂（与接入缓存前行为一致）。
     */
    fun dataSourceFactory(context: Context,
                          headers: Map<String, String>): DataSource.Factory {
        val http = httpFactory(headers)
        val cacheFactory = cacheDataSourceFactory(context, headers)
            ?: return http
        return PlaylistBypassFactory(cacheFactory, http)
    }

    /** 共享 SimpleCache 单例（批次B预缓存管理器 setCache 用；
     *  与播放同一实例/目录，预缓存分片播放直接命中）。 */
    internal fun simpleCache(context: Context): SimpleCache? =
        cache(context)

    /** 当前是否计量网络（预取门控/预缓存降级共用判定）。 */
    internal fun isMetered(context: Context): Boolean {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager
        return cm?.isActiveNetworkMetered == true
    }

    /**
     * 带固定 headers 的上游 HTTP 工厂（批次B）：预缓存管理器
     * 的 DataSource.Factory 在 build 时定死、无法按集换 headers，
     * 故管理器按「当前集会话」重建，headers 取 N+1 的（N+2 与
     * N+1 headers 不同则不加入管理器，见 NextEpisodePreloader，
     * 防 Referer/Cookie 串集）。清单与分片请求都经此工厂。
     */
    internal fun upstreamFactory(
        headers: Map<String, String>,
    ): DataSource.Factory = httpFactory(headers)

    /** CacheWriter 需要 CacheDataSource 本体，预载写分片走这个工厂 */
    private fun cacheDataSourceFactory(
        context: Context, headers: Map<String, String>,
    ): CacheDataSource.Factory? {
        val c = cache(context) ?: return null
        return CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(httpFactory(headers))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /** m3u8 列表直连、其余走缓存的数据源（按 open 的 URI 分流） */
    private class PlaylistBypassFactory(
        private val cacheFactory: CacheDataSource.Factory,
        private val httpFactory: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            object : DataSource {
                private var delegate: DataSource? = null
                private val listeners = mutableListOf<TransferListener>()
                override fun addTransferListener(l: TransferListener) {
                    listeners += l
                    delegate?.addTransferListener(l)
                }
                override fun open(dataSpec: DataSpec): Long {
                    val path = dataSpec.uri.path?.lowercase() ?: ""
                    // m3u8 与 mpd 清单都直连不缓存（P2-18 DASH 预留：
                    // 动态清单会过期，缓存住与直播 m3u8 同理出问题）
                    val d = if (path.endsWith(".m3u8") || ".m3u8/" in path ||
                        path.endsWith(".mpd") || ".mpd/" in path)
                        httpFactory.createDataSource()
                    else cacheFactory.createDataSource()
                    listeners.forEach { d.addTransferListener(it) }
                    delegate = d
                    return d.open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int,
                                  length: Int): Int =
                    delegate?.read(buffer, offset, length)
                        ?: C.RESULT_END_OF_INPUT
                override fun getUri(): Uri? = delegate?.uri
                override fun getResponseHeaders(): Map<String, List<String>> =
                    delegate?.responseHeaders ?: emptyMap()
                override fun close() {
                    delegate?.close()
                    delegate = null
                }
            }
    }

    // ---------- 下一集分片预载 ----------

    enum class PreloadStatus { RUNNING, DONE, FAILED, SKIPPED_METERED, CANCELLED }

    data class PreloadState(
        val url: String,
        val status: PreloadStatus,
        val bytes: Long,
        val atMs: Long,
        val detail: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var preloadJob: Job? = null
    @Volatile private var activeWriter: CacheWriter? = null
    @Volatile var lastPreload: PreloadState? = null
        private set

    /** 该 URL 是否已预载/预缓存（10 分钟内），切集打点用；
     *  手写预载与 DefaultPreloadManager 预缓存两条路径都查。 */
    fun isPreloaded(url: String): Boolean {
        if (NextEpisodePreloader.isCached(url)) return true
        val p = lastPreload ?: return false
        return p.url == url && p.bytes > 0 &&
            (p.status == PreloadStatus.DONE ||
                p.status == PreloadStatus.RUNNING) &&
            System.currentTimeMillis() - p.atMs < 600_000
    }

    /** 预缓存管理器回写诊断状态（与手写预载同一 lastPreload，
     *  诊断页文案口径不变）。 */
    internal fun recordPreload(state: PreloadState) {
        lastPreload = state
    }

    /**
     * 预载下一集分片。同一 URL 已在预载/已完成不重复；
     * 新目标取消旧预载（只保一集，与预解析的单目标一致）。
     */
    fun preload(context: Context, url: String, headers: Map<String, String>) {
        val prev = lastPreload
        if (prev?.url == url && (prev.status == PreloadStatus.RUNNING ||
                prev.status == PreloadStatus.DONE)) return
        cancelLegacyPreload()
        if (isMetered(context)) {
            lastPreload = PreloadState(url, PreloadStatus.SKIPPED_METERED, 0,
                System.currentTimeMillis(), "计量网络跳过预载")
            return
        }
        if (cache(context) == null) {
            lastPreload = PreloadState(url, PreloadStatus.FAILED, 0,
                System.currentTimeMillis(), "缓存初始化失败")
            return
        }
        lastPreload = PreloadState(url, PreloadStatus.RUNNING, 0,
            System.currentTimeMillis(), "预载中")
        val appContext = context.applicationContext
        preloadJob = scope.launch {
            var bytes = 0L
            try {
                bytes = doPreload(appContext, url, headers)
                lastPreload = PreloadState(url, PreloadStatus.DONE, bytes,
                    System.currentTimeMillis(),
                    "已预载 ${bytes / 1024}KB")
            } catch (e: kotlinx.coroutines.CancellationException) {
                lastPreload = PreloadState(url, PreloadStatus.CANCELLED,
                    bytes, System.currentTimeMillis(), "已取消")
                throw e
            } catch (e: Throwable) {
                // 预载失败不影响播放：切集时正常联网起播
                lastPreload = PreloadState(url, PreloadStatus.FAILED, bytes,
                    System.currentTimeMillis(),
                    "预载失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                activeWriter = null
            }
        }
    }

    /** 取消全部在途预取第二重：手写预载 + 预缓存管理器。
     *  切集/回首页/清缓存都走这里，保证不残留后台下载。 */
    fun cancelPreload() {
        cancelLegacyPreload()
        NextEpisodePreloader.cancel()
    }

    private fun cancelLegacyPreload() {
        activeWriter?.cancel()
        preloadJob?.cancel()
        preloadJob = null
    }

    /** 播放接管预载目标时取消在途预载（已写分片由播放直接
     *  命中；管理器在缓存同一 URL 时一并停，防与播放抢同一
     *  分片的缓存锁/带宽）。 */
    fun cancelPreloadIfTarget(url: String) {
        if (lastPreload?.url == url &&
            lastPreload?.status == PreloadStatus.RUNNING) {
            cancelLegacyPreload()
        }
        NextEpisodePreloader.cancelIfTarget(url)
    }

    private suspend fun doPreload(context: Context, url: String,
                                  headers: Map<String, String>): Long {
        val cacheFactory = cacheDataSourceFactory(context, headers)
            ?: return 0L
        val path = url.substringBefore('?').lowercase()
        // DASH 清单不做分片预载（P2-18 预留）：mpd 需解析
        // AdaptationSet 才知分片地址，依赖就绪后再补；此处返回 0
        // 避免把清单本身当渐进文件写进缓存
        if (path.endsWith(".mpd") || ".mpd/" in path) return 0L
        val targets: List<Pair<String, Long>> = if (
            path.endsWith(".m3u8") || ".m3u8/" in path) {
            // 列表经分流工厂直连读取（带 headers、不进缓存）
            hlsPreloadTargets(dataSourceFactory(context, headers), url)
        } else {
            listOf(url to PRELOAD_PROGRESSIVE_BYTES)
        }
        var total = 0L
        for ((target, cap) in targets) {
            coroutineContext.ensureActive()
            total += cacheRange(cacheFactory, target, cap)
        }
        return total
    }

    /** 把 target 的前 cap 字节写进缓存，返回实际缓存字节数 */
    private fun cacheRange(factory: CacheDataSource.Factory, target: String,
                           cap: Long): Long {
        val cacheDs = factory.createDataSource()
        var cached = 0L
        val writer = CacheWriter(
            cacheDs,
            DataSpec.Builder().setUri(target).setLength(cap).build(),
            null,
        ) { _, bytesCached, _ -> cached = bytesCached }
        activeWriter = writer
        try {
            writer.cache()
        } finally {
            if (activeWriter === writer) activeWriter = null
        }
        return cached
    }

    /**
     * 解析 HLS 列表得到预载目标：主列表选最低码率变体（首帧最快，
     * ABR 起播后自行升档；若播放器起播选了更高变体，预载分片未命中
     * 也只是回到联网起播，不更差），媒体列表取 key/init + 前
     * [PRELOAD_SEGMENTS] 个分片。列表本身直连读取不进缓存。
     */
    private fun hlsPreloadTargets(factory: DataSource.Factory,
                                  playlistUrl: String): List<Pair<String, Long>> {
        var url = playlistUrl
        var text = fetchText(factory, url)
        // 主列表 -> 最低码率变体（最多跟两层，防异常列表死循环）
        repeat(2) {
            if ("#EXT-X-STREAM-INF" !in text) return@repeat
            val variant = pickVariant(text) ?: return@repeat
            url = resolveUrl(url, variant)
            text = fetchText(factory, url)
        }
        val aux = mutableListOf<String>()      // key/init 段
        val segments = mutableListOf<String>() // 媒体分片
        for (line in text.lineSequence()) {
            val t = line.trim()
            when {
                t.startsWith("#EXT-X-KEY:") && "METHOD=NONE" !in t ->
                    uriAttr(t)?.let { aux += resolveUrl(url, it) }
                t.startsWith("#EXT-X-MAP:") ->
                    uriAttr(t)?.let { aux += resolveUrl(url, it) }
                t.isNotEmpty() && !t.startsWith("#") ->
                    if (segments.size < PRELOAD_SEGMENTS)
                        segments += resolveUrl(url, t)
            }
            if (segments.size >= PRELOAD_SEGMENTS && aux.isNotEmpty()) break
        }
        return (aux.distinct() + segments)
            .map { it to PRELOAD_SEGMENT_CAP }
    }

    /** 主列表中 BANDWIDTH 最低的变体 URI（无标注取第一个） */
    private fun pickVariant(master: String): String? {
        var best: Pair<Long, String>? = null
        var pendingBandwidth: Long? = null
        for (line in master.lineSequence()) {
            val t = line.trim()
            when {
                t.startsWith("#EXT-X-STREAM-INF") ->
                    pendingBandwidth = Regex("BANDWIDTH=(\\d+)")
                        .find(t)?.groupValues?.get(1)?.toLongOrNull()
                t.isNotEmpty() && !t.startsWith("#") -> {
                    val bw = pendingBandwidth ?: Long.MAX_VALUE
                    if (best == null || bw < best.first) best = bw to t
                    pendingBandwidth = null
                }
            }
        }
        return best?.second
    }

    private fun uriAttr(tag: String): String? =
        Regex("URI=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)

    private fun resolveUrl(base: String, ref: String): String =
        runCatching { URL(URL(base), ref).toString() }.getOrDefault(ref)

    /** 经数据源读文本（列表直连带 headers，上限防异常大列表） */
    private fun fetchText(factory: DataSource.Factory, url: String): String {
        val ds = factory.createDataSource()
        try {
            ds.open(DataSpec.Builder().setUri(url).build())
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() < PLAYLIST_READ_CAP) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            runCatching { ds.close() }
        }
    }

    // ---------- 占用与清理（诊断页） ----------

    /** (已用字节, 条目数)；缓存未初始化返回 null */
    fun cacheInfo(): Pair<Long, Int>? =
        cache?.let { it.cacheSpace to it.keys.size }

    /** 磁盘实际占用（缓存未初始化时也能查，IO 线程调用） */
    fun diskBytes(context: Context): Long {
        val dir = cacheDir(context)
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /**
     * 清空分片缓存，返回清理前占用字节。正在播放的分片被占用时
     * removeResource 可能跳过被锁 span，停播后清最干净。
     * IO 线程调用。
     */
    @Synchronized
    fun clear(context: Context): Long {
        cancelPreload()
        val before = diskBytes(context)
        val c = cache
        if (c != null) {
            // 逐键移除（SimpleCache 无 clearAll；删目录需先 release
            // 且会连索引 DB 一起删，逐键移除可保持实例可用）
            c.keys.toList().forEach { runCatching { c.removeResource(it) } }
        } else {
            cacheDir(context).deleteRecursively()
        }
        // 清理可能已修复初始化失败原因（目录损坏/索引坏）：复位失败
        // 标记，下次播放重试建缓存，而不是整个进程永久无分片缓存
        if (c == null) initFailed = false
        lastPreload = null
        return before
    }
}

/**
 * 按扩展名标注 MIME，带 token 的无扩展名地址靠 .m3u8/.mp4 子串兜底（P0-6）；
 * 外挂字幕挂 SubtitleConfiguration（P2-19）：MIME 推断不出的轨跳过，
 * 默认轨优先级 isDefault > 中文 > 首条，并打 SELECTION_FLAG_DEFAULT
 * 让 ExoPlayer 自动选中渲染（字幕数据源走同一 dataSourceFactory，
 * 带源 headers、进 SimpleCache）。
 */
internal fun mediaItemFor(url: String,
                         subtitles: List<SubtitleTrack> = emptyList()): MediaItem {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    val mime = when {
        path.endsWith(".m3u8") || ".m3u8/" in path ->
            androidx.media3.common.MimeTypes.APPLICATION_M3U8
        isDashUrl(url) -> androidx.media3.common.MimeTypes.APPLICATION_MPD
        path.endsWith(".mp4") || path.endsWith(".m4v") ->
            androidx.media3.common.MimeTypes.VIDEO_MP4
        path.endsWith(".webm") -> androidx.media3.common.MimeTypes.VIDEO_WEBM
        path.endsWith(".mkv") -> androidx.media3.common.MimeTypes.VIDEO_MATROSKA
        path.endsWith(".mp3") -> androidx.media3.common.MimeTypes.AUDIO_MPEG
        else -> null // 交 DefaultMediaSourceFactory 推断（默认 progressive）
    }
    val builder = MediaItem.Builder().setUri(url)
    if (mime != null) builder.setMimeType(mime)
    val usable = subtitles.mapNotNull { track ->
        inferSubtitleMimeType(track.url, track.mimeType)
            ?.let { track to it }
    }
    if (usable.isNotEmpty()) {
        val defaultIndex = usable.indexOfFirst { it.first.isDefault }
            .takeIf { it >= 0 }
            ?: usable.indexOfFirst { (track, _) ->
                track.language?.startsWith("zh", ignoreCase = true) == true ||
                    track.label?.contains("中文") == true ||
                    track.label?.contains("简") == true
            }.takeIf { it >= 0 } ?: 0
        builder.setSubtitleConfigurations(usable.mapIndexed { i, (track, subMime) ->
            MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(track.url))
                .setMimeType(subMime)
                .apply {
                    track.language?.let { setLanguage(it) }
                    track.label?.let { setLabel(it) }
                    if (i == defaultIndex) {
                        setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    }
                }
                .build()
        })
    }
    return builder.build()
}

/**
 * DoH 开启时的播放数据源（手写，替代未缓存的
 * media3-datasource-okhttp）：语义对齐 DefaultHttpDataSource
 * 常用子集——Range 请求、服务器忽略 Range 时跳过已播字节、
 * 非 2xx 抛 InvalidResponseCodeException（上层按状态码分类
 * 403/404 的逻辑依赖它）、重定向由 OkHttp 跟随。
 * client 派生自 Http 栈（共享连接池/分发器/委托 Dns），但
 * 必须去掉 12s callTimeout（长分片/mp4 会被腰斩），无 Cookie
 * 与默认播放行为一致（鉴权靠显式 headers）。
 */
private class OkHttpMediaFactory(
    private val userAgent: String,
    private val defaultHeaders: Map<String, String>,
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        OkHttpMediaDataSource(userAgent, defaultHeaders)

    companion object {
        val client: okhttp3.OkHttpClient by lazy {
            com.yueying.player.data.net.Http.client.newBuilder()
                .cookieJar(okhttp3.CookieJar.NO_COOKIES)
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }
    }
}

private class OkHttpMediaDataSource(
    private val userAgent: String,
    defaultHeaders: Map<String, String>,
) : BaseDataSource(true), HttpDataSource {

    private val requestProperties = LinkedHashMap(defaultHeaders)
    private var dataSpec: DataSpec? = null
    private var response: okhttp3.Response? = null
    private var input: java.io.InputStream? = null
    private var openedUri: Uri? = null
    private var responseCode: Int = -1
    private var responseHeaders: Map<String, List<String>> = emptyMap()
    /** 剩余可读字节；C.LENGTH_UNSET = 未知长度读到 EOF */
    private var remaining: Long = C.LENGTH_UNSET.toLong()
    private var transferStarted = false

    override fun setRequestProperty(name: String, value: String) {
        requestProperties[name] = value
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() = requestProperties.clear()

    override fun getResponseCode(): Int = responseCode

    override fun getResponseHeaders(): Map<String, List<String>> =
        responseHeaders

    override fun getUri(): Uri? = openedUri

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        transferInitializing(dataSpec)
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = userAgent
        headers.putAll(requestProperties)
        headers.putAll(dataSpec.httpRequestHeaders)
        // Range 与 gzip 互斥：除非显式允许 gzip，强制 identity
        // 防 OkHttp 透明解压后 content-length/偏移语义错乱
        if (!dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP) &&
            headers.keys.none { it.equals("Accept-Encoding", true) }) {
            headers["Accept-Encoding"] = "identity"
        }
        if ((dataSpec.position != 0L ||
                dataSpec.length != C.LENGTH_UNSET.toLong()) &&
            headers.keys.none { it.equals("Range", true) }) {
            val end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) ""
                else (dataSpec.position + dataSpec.length - 1).toString()
            headers["Range"] = "bytes=${dataSpec.position}-$end"
        }
        val builder = okhttp3.Request.Builder()
            .url(dataSpec.uri.toString())
        headers.forEach { (k, v) -> builder.header(k, v) }
        when (dataSpec.httpMethod) {
            DataSpec.HTTP_METHOD_POST -> builder.post(
                (dataSpec.httpBody ?: ByteArray(0)).let {
                    with(okhttp3.RequestBody.Companion) { it.toRequestBody(null) }
                })
            DataSpec.HTTP_METHOD_HEAD -> builder.head()
            else -> builder.get()
        }
        val resp = try {
            OkHttpMediaFactory.client.newCall(builder.build()).execute()
        } catch (e: java.io.IOException) {
            throw HttpDataSource.HttpDataSourceException
                .createForIOException(e, dataSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        response = resp
        responseCode = resp.code
        responseHeaders = resp.headers.toMultimap()
        openedUri = Uri.parse(resp.request.url.toString())
        if (!resp.isSuccessful) {
            val body = runCatching {
                resp.body?.byteStream()?.use { stream ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (total < buf.size) {
                        val n = stream.read(buf, total, buf.size - total)
                        if (n == -1) break
                        total += n
                    }
                    buf.copyOf(total)
                }
            }.getOrNull()
            closeQuietly()
            throw HttpDataSource.InvalidResponseCodeException(
                resp.code, resp.message, null, responseHeaders,
                dataSpec, body ?: ByteArray(0))
        }
        val stream = resp.body?.byteStream()
            ?: java.io.ByteArrayInputStream(ByteArray(0))
        input = stream
        var contentLength = resp.body?.contentLength() ?: -1L
        // 服务器忽略 Range 返回 200 全量：跳过 position 字节对齐
        if (dataSpec.position != 0L && resp.code == 200) {
            try {
                skipFully(stream, dataSpec.position)
            } catch (e: java.io.IOException) {
                closeQuietly()
                throw HttpDataSource.HttpDataSourceException
                    .createForIOException(e, dataSpec,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN)
            }
            if (contentLength >= 0) contentLength -= dataSpec.position
        }
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() &&
                contentLength >= 0 ->
                minOf(dataSpec.length, contentLength)
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            contentLength >= 0 -> contentLength
            else -> C.LENGTH_UNSET.toLong()
        }
        transferStarted(dataSpec)
        transferStarted = true
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = if (remaining == C.LENGTH_UNSET.toLong()) length
            else minOf(length.toLong(), remaining).toInt()
        val read = try {
            input?.read(buffer, offset, toRead)
                ?: C.RESULT_END_OF_INPUT
        } catch (e: java.io.IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec!!, HttpDataSource.HttpDataSourceException.TYPE_READ)
        }
        if (read == C.RESULT_END_OF_INPUT) {
            remaining = 0
            return C.RESULT_END_OF_INPUT
        }
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun close() {
        closeQuietly()
        if (transferStarted) {
            transferStarted = false
            transferEnded()
        }
        dataSpec = null
        openedUri = null
        responseCode = -1
        responseHeaders = emptyMap()
        remaining = C.LENGTH_UNSET.toLong()
    }

    private fun closeQuietly() {
        runCatching { input?.close() }
        runCatching { response?.close() }
        input = null
        response = null
    }

    private fun skipFully(stream: java.io.InputStream, bytes: Long) {
        var left = bytes
        val buf = ByteArray(8192)
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                val read = stream.read(buf, 0,
                    minOf(buf.size.toLong(), left).toInt())
                if (read == -1) throw java.io.EOFException(
                    "Range 跳过时流已结束")
                left -= read
            }
        }
    }
}
