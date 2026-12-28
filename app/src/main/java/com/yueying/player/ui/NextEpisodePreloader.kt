package com.yueying.player.ui

/**
 * 下一集预缓存（批次B）：DefaultPreloadManager 磁盘预缓存接入
 * 详情页播放会话，替代手写 CacheWriter 分片预载作为第二重
 * 预取的主路径。按 Media3 1.11 API 写（批次B第一部分已升
 * 1.11.2；下列 API 已核 1.11 官方文档/发布说明，其中
 * setCache/setDataSourceFactory/specifiedRangeCached 为
 * 1.10 新增、旧版 1.5.1 不存在）：
 * - DefaultPreloadManager.Builder(context, TargetPreloadStatusControl)
 *   .setCache(Cache) / .setDataSourceFactory(DataSource.Factory)
 *   .setMediaSourceFactorySupplier(MediaSourceFactorySupplier)
 *   .setLoadControl(LoadControl) / .build()
 *   （setCache/setDataSourceFactory 为 1.10 新增的预缓存配套；
 *   旧 setMediaSourceFactory 已弃用，不用）
 * - PreloadStatus.specifiedRangeCached(durationMs)：磁盘预缓存
 *   指定时长（1.10 新增，1.11 保留；须先 setCache 非空）
 * - PreloadStatus.PRELOAD_STATUS_SOURCE_PREPARED：只预备源
 * - add(MediaItem, rankingData) / setCurrentPlayingIndex(Int) /
 *   invalidate() / release() / addListener(PreloadManagerListener)
 * - DefaultLoadControl.Builder.setPlayerTargetBufferBytes(
 *   "preload", bytes)：给预载内存封顶（1.10 新增）
 * 全部为 @UnstableApi，升级 Media3 时须复核签名变化。
 *
 * 与现有双预取协调（不冲突）：
 * - 第一重地址预解析不变（PrefetchGate 门控 + resolveOutcome，
 *   切集复用/过期判定都在 PlayPage）；本管理器只消费已解析
 *   的 N+1（及完整档下顺带预解析的 N+2）流地址。
 * - 第二重只跑一条：管理器建得起来就用它（N+1 预缓存前
 *   3 秒、N+2 清单+首片，策略见 data/PreloadPolicy）；建不
 *   起来（缓存初始化失败/构建异常）才回退 MediaCache 手写
 *   CacheWriter 预载。MediaCache.cancelPreload 统一取消两条。
 * - 预缓存写 MediaCache 的同一 SimpleCache 单例，播放数据源
 *   本就读同一缓存，切集直接命中，不需要 getMediaSource
 *   取回预载源、也不用 buildExoPlayer 建播放器：SharedPlayer
 *   有自己的复用/恢复/每集 headers 语义，强行共享 builder
 *   会破坏它；磁盘缓存共享已拿到预缓存的全部收益（内存
 *   预载 specifiedRangeLoaded 才需要同 builder 取源，本批
 *   不用）。清单仍走 PlaylistBypass 直连不进缓存（直播列表
 *   过期纪律不变），进缓存的只有分片/key/init。
 * - headers：管理器的 DataSource.Factory build 时定死，故
 *   按当前集会话重建管理器、headers 取 N+1 的；N+2 headers
 *   与 N+1 不同则 N+2 不加入（防 Referer/Cookie 串集），
 *   等它升为 N+1 时再预缓存。
 * - 计量网络降级：PrefetchGate 计量时直接放弃预取；预解析
 *   后网络切计量时，PreloadPolicy 把 N+1 降为只预备清单、
 *   N+2 不做（start 内二次判定）。
 * - 线程：管理器方法须在主线程（默认 preload looper）调用，
 *   本对象所有入口自动切主线程，IO 线程的清缓存等调用安全。
 */

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.MediaSourceFactorySupplier
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import com.yueying.player.data.PreloadPolicy
import com.yueying.player.domain.model.Stream
import com.yueying.player.domain.model.isDashUrl

@androidx.media3.common.util.UnstableApi
internal object NextEpisodePreloader {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var manager: DefaultPreloadManager? = null
    private var generation = 0

    /** 本会话目标：url -> (距离, 策略档, 是否已完成) */
    private data class Entry(
        val distance: Int,
        val target: PreloadPolicy.Target,
        var done: Boolean = false,
        var failed: Boolean = false,
    )

    private val entries = mutableMapOf<String, Entry>()

    /** 已完成预缓存的 URL 与时刻：管理器释放后仍保留（切到
     *  N+1 后 N+2 的首片命中判定/打点靠它），10 分钟过期。 */
    private val completedAt = mutableMapOf<String, Long>()

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    /** DASH 依赖未就绪时不把 .mpd 交给管理器（与播放侧
     *  SharedPlayer.dashSupported 同一反射判定）。 */
    private val dashSupported: Boolean by lazy {
        runCatching {
            Class.forName(
                "androidx.media3.exoplayer.dash.DashMediaSource\$Factory",
                false, javaClass.classLoader)
        }.isSuccess
    }

    /**
     * 启动本集会话的预缓存。返回 true=管理器已接管（或明确
     * 无需预缓存）；false=管理器建不起来，调用方回退手写预载。
     * 须在主线程调用（PlayPage 的 LaunchedEffect 即主线程）。
     */
    fun start(
        context: Context,
        currentIndex: Int,
        next: Stream,
        next2: Stream?,
        resolveOnly: Boolean,
    ): Boolean {
        cancelInternal()
        if (isDashUrl(next.url) && !dashSupported) {
            MediaCache.recordPreload(MediaCache.PreloadState(
                next.url, MediaCache.PreloadStatus.FAILED, 0,
                System.currentTimeMillis(),
                "DASH 未启用，跳过预缓存"))
            return true // 明确不做，不回退手写（手写同样跳过 mpd）
        }
        val appContext = context.applicationContext
        val cache = MediaCache.simpleCache(appContext) ?: return false
        val metered = MediaCache.isMetered(appContext)
        val nextTarget = PreloadPolicy.target(1, metered, resolveOnly)
        // N+2 headers 与 N+1 不同不加入（见文件头）；同 URL
        // （异常源同集地址）也不重复 add
        val next2Usable = next2?.takeIf {
            it.url != next.url && it.headers == next.headers &&
                !(isDashUrl(it.url) && !dashSupported)
        }
        val next2Target = if (next2Usable == null) PreloadPolicy.Target.NONE
            else PreloadPolicy.target(2, metered, resolveOnly)
        if (nextTarget == PreloadPolicy.Target.NONE &&
            next2Target == PreloadPolicy.Target.NONE) return true

        val gen = ++generation
        val control = object :
            TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
            override fun getTargetPreloadStatus(
                rankingData: Int,
            ): DefaultPreloadManager.PreloadStatus =
                when (PreloadPolicy.target(
                    rankingData - currentIndex, metered, resolveOnly)) {
                    PreloadPolicy.Target.CACHE_3S ->
                        DefaultPreloadManager.PreloadStatus
                            .specifiedRangeCached(PreloadPolicy.NEXT_CACHE_MS)
                    PreloadPolicy.Target.CACHE_FIRST_SEGMENT ->
                        DefaultPreloadManager.PreloadStatus
                            .specifiedRangeCached(PreloadPolicy.NEXT2_CACHE_MS)
                    PreloadPolicy.Target.SOURCE_PREPARED ->
                        DefaultPreloadManager.PreloadStatus
                            .PRELOAD_STATUS_SOURCE_PREPARED
                    // Media3 1.11 接口返回非空：NONE 用缓存 0ms
                    // 表达（不预载），等价旧版返回 null
                    PreloadPolicy.Target.NONE ->
                        DefaultPreloadManager.PreloadStatus
                            .specifiedRangeCached(0L)
                }
        }
        // 自定义 supplier：保住「清单直连、分片进缓存」的既有
        // 数据源语义。builder 传播进来的 cache/上游工厂与我们
        // 显式设置的是同一 SimpleCache/headers 工厂，忽略传播
        // 值、每次 get() 按当前 headers 组装，避免默认 supplier
        // 把 m3u8 清单也写进缓存。
        val supplier = object : MediaSourceFactorySupplier {
            override fun setCache(cache: Cache?): MediaSourceFactorySupplier =
                this

            override fun setDataSourceFactory(
                dataSourceFactory: DataSource.Factory?,
            ): MediaSourceFactorySupplier = this

            override fun get(): MediaSource.Factory =
                DefaultMediaSourceFactory(appContext)
                    .setDataSourceFactory(
                        MediaCache.dataSourceFactory(appContext, next.headers))
        }
        val built = runCatching {
            DefaultPreloadManager.Builder(appContext, control)
                .setCache(cache)
                .setDataSourceFactory(
                    MediaCache.upstreamFactory(next.headers))
                .setMediaSourceFactorySupplier(supplier)
                // 预载内存封顶 32MB：本批以磁盘预缓存为主，
                // 内存里只有清单预备，防管理器默认 144MB 预算
                // 与播放缓冲抢内存（playerName 见 1.11 发布说明）
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setPlayerTargetBufferBytes(
                            "preload", 32 * 1024 * 1024)
                        .build())
                .build()
        }.getOrNull() ?: return false

        manager = built
        entries[next.url] = Entry(1, nextTarget)
        if (next2Usable != null &&
            next2Target != PreloadPolicy.Target.NONE) {
            entries[next2Usable.url] = Entry(2, next2Target)
        }
        built.addListener(object : PreloadManagerListener {
            override fun onCompleted(mediaItem: MediaItem) {
                if (gen != generation) return
                val url = mediaItem.localConfiguration?.uri?.toString()
                    ?: return
                val entry = entries[url] ?: return
                entry.done = true
                if (entry.target == PreloadPolicy.Target.CACHE_3S ||
                    entry.target ==
                    PreloadPolicy.Target.CACHE_FIRST_SEGMENT) {
                    completedAt[url] = System.currentTimeMillis()
                }
                if (entry.distance == 1) {
                    MediaCache.recordPreload(MediaCache.PreloadState(
                        url, MediaCache.PreloadStatus.DONE, 0,
                        System.currentTimeMillis(),
                        when (entry.target) {
                            PreloadPolicy.Target.CACHE_3S ->
                                "已预缓存下一集前 3 秒" +
                                    if (entries.size > 1)
                                        "（含再下一集清单/首片）" else ""
                            else -> "已预备下一集清单（降级档）"
                        }))
                }
            }

            override fun onError(exception: PreloadException) {
                if (gen != generation) return
                val url = exception.mediaItem.localConfiguration
                    ?.uri?.toString() ?: return
                val entry = entries[url] ?: return
                entry.failed = true
                // 预缓存失败不影响播放、不回退手写重下（同一
                // 地址大概率同因失败），切集正常联网起播
                if (entry.distance == 1) {
                    MediaCache.recordPreload(MediaCache.PreloadState(
                        url, MediaCache.PreloadStatus.FAILED, 0,
                        System.currentTimeMillis(),
                        "预缓存失败：${exception.cause?.message
                            ?: exception.message
                            ?: exception.javaClass.simpleName}"))
                }
            }
        })
        val added = runCatching {
            built.setCurrentPlayingIndex(currentIndex)
            built.add(mediaItemFor(next.url, next.subtitles),
                currentIndex + 1)
            if (next2Usable != null &&
                next2Target != PreloadPolicy.Target.NONE) {
                built.add(
                    mediaItemFor(next2Usable.url, next2Usable.subtitles),
                    currentIndex + 2)
            }
            built.invalidate()
        }.isSuccess
        if (!added) {
            cancelInternal()
            return false
        }
        MediaCache.recordPreload(MediaCache.PreloadState(
            next.url,
            if (metered) MediaCache.PreloadStatus.SKIPPED_METERED
            else MediaCache.PreloadStatus.RUNNING,
            0, System.currentTimeMillis(),
            when {
                metered -> "计量网络降级：仅预备下一集清单"
                resolveOnly -> "临近片尾：仅预备下一集清单"
                entries.size > 1 -> "预缓存下一集前 3 秒 + 再下一集清单/首片"
                else -> "预缓存下一集前 3 秒"
            }))
        return true
    }

    /** 该 URL 是否已完成磁盘预缓存（10 分钟内），切集打点用。 */
    fun isCached(url: String): Boolean {
        val at = completedAt[url] ?: return false
        if (System.currentTimeMillis() - at >= 600_000) {
            completedAt.remove(url)
            return false
        }
        return true
    }

    /** 取消并释放管理器（已落盘分片保留在 SimpleCache）。 */
    fun cancel() = runOnMain { cancelInternal() }

    /** 播放接管某预缓存目标时停管理器，防与播放抢同一分片。 */
    fun cancelIfTarget(url: String) = runOnMain {
        val entry = entries[url]
        if (entry != null && !entry.done && !entry.failed) {
            cancelInternal()
        }
    }

    private fun cancelInternal() {
        generation++
        runCatching { manager?.release() }
        manager = null
        entries.clear()
    }
}
