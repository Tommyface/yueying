package com.yueying.player.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.Build
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.yueying.player.data.PlaybackSettings
import com.yueying.player.data.SkipIntroOutro
import com.yueying.player.data.SkipLogic
import com.yueying.player.domain.model.SubtitleTrack
import com.yueying.player.domain.model.inferSubtitleMimeType
import com.yueying.player.domain.model.isDashUrl
import com.yueying.player.ui.icons.YueIcons
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * 共享播放器持有者：播放页返回详情时暂停保留实例（无小窗），
 * 同剧重进同址可复用（不重新解析/缓冲），不同 url 释放旧实例重建。
 * 回调走可变委托：实例创建时绑定的 Listener 始终调用最新页面注册的回调；
 * Listener 捕获实例与代次，旧实例迟到回调（error/ended 等）直接丢弃，
 * 不误耗新集恢复预算（P2-17）。
 * 释放时机由调用方决定（回首页/切剧时 release），页面 dispose 不释放。
 */
object SharedPlayer {
    const val ACTION_PIP_TOGGLE = "com.yueying.player.PIP_TOGGLE"
    const val ACTION_PIP_NEXT = "com.yueying.player.PIP_NEXT"

    private var player: ExoPlayer? = null
    private var url: String? = null
    private var headers: Map<String, String> = emptyMap()
    /** 当前流外挂字幕（P2-19），复用判定的一部分：同址换字幕须重建 */
    private var subtitles: List<SubtitleTrack> = emptyList()
    private var lastError: String? = null
    /**
     * acquire 时已确定的错误（如 DASH 依赖未就绪，P2-18）：此时页面
     * onError 回调尚未注册，先存档，PlayerContent 注册后 consume 一次。
     */
    private var pendingError: Pair<String, Int?>? = null
    /** 实例代次：每次 acquire/release 递增，Listener 据此校验是否仍是当前实例 */
    private var generation = 0
    /** 待钳制的续播位置：duration 已知后若接近片尾则回 0（P1-18） */
    private var pendingStartMs: Long = 0L
    /** 倍速存共享层，复用实例时 UI 显示与实际一致（P1-17） */
    var speed: Float = 1f
    /** 当前实例归属（sourceId:rawId），切到其他剧详情时据此释放，防后台出声 */
    var ownerKey: String? = null
    /** 是否有下一集（PiP RemoteAction 用），PlayerScreen 同步 */
    var hasNext: Boolean = false
    /** 播放区在窗口中的位置，PiP sourceRectHint 用 */
    var sourceRectHint: Rect? = null
    /** 用户手势调的亮度（会话内记住，切集重进自动恢复；离开播放页恢复系统亮度） */
    var userBrightness: Float? = null
    /** 当前视频宽高比（宽/高）：内嵌窗口按此自适应高度，竖屏自动扩展 */
    var videoAspect by mutableStateOf(16f / 9f)
    /** 横屏全屏偏好（会话内记住，切集重进自动恢复） */
    var landscapePref: Boolean = false
    var onEnded: () -> Unit = {}
    var onPlayingChanged: (Boolean) -> Unit = {}
    /** (文案, HTTP 状态码)：403/404 等确定性拒绝由上层决定是否烧恢复预算 */
    var onError: (String, Int?) -> Unit = { _, _ -> }
    var onPlaybackState: (Int) -> Unit = {}

    /** 取走 acquire 阶段存档的错误（只消费一次），PlayerContent 注册回调后调用。 */
    fun consumePendingError(): Pair<String, Int?>? =
        pendingError.also { pendingError = null }

    /**
     * DASH 依赖是否就绪（P2-18）：media3-exoplayer-dash 未进 Gradle
     * 缓存，当前未声明依赖（见 libs.versions.toml 预留注释与
     * docs/DASH_AND_SUBTITLES.md）。反射探测类是否存在，依赖一旦
     * 加入并打包，此处自动放行、DefaultMediaSourceFactory 自动
     * 推断 DASH，无需改播放代码。
     */
    private val dashSupported: Boolean by lazy {
        // 探 Factory 而非 DashMediaSource 本体：DefaultMediaSourceFactory
        // 反射加载的正是 DashMediaSource$Factory（已核 1.5.1 核心 aar
        // DelegateFactoryLoader 的类名字符串），探它才与实际可用性一致；
        // initialize=false 只查类存在，不触发静态初始化。
        runCatching {
            Class.forName(
                "androidx.media3.exoplayer.dash.DashMediaSource\$Factory",
                false,
                javaClass.classLoader,
            )
        }.isSuccess
    }

    fun acquire(
        context: Context,
        url: String,
        headers: Map<String, String>,
        startPositionMs: Long,
        ownerKey: String? = null,
        forceNew: Boolean = false, // 恢复/切换时同址也要重建，避开已出错实例
        subtitles: List<SubtitleTrack> = emptyList(), // 外挂字幕（P2-19）
    ): ExoPlayer {
        // 无条件设置归属（含 null），防旧 owner 残留误判（P0-5）
        this.ownerKey = ownerKey
        player?.let {
            // 复用条件：同址 + headers/字幕未变 + 未出错（P1-17/P2-19）；否则重建
            if (this.url == url && !forceNew && this.headers == headers &&
                this.subtitles == subtitles && lastError == null) {
                // 性能打点（P0-5）：复用实例单独成会话，不混入起播预算
                Perf.onAcquire(reused = true,
                    alreadyReady = it.playbackState == Player.STATE_READY)
                applyAudioPolicy(it)
                it.setPlaybackSpeed(speed)
                when {
                    it.playbackState == Player.STATE_ENDED -> { it.seekTo(0) } // 播完重进从头（P1-18）
                    // 仅向前跳到更靠后的保存点，不因旧周期值回退（P0-8）
                    startPositionMs > 5_000 && startPositionMs > it.currentPosition + 2_000 ->
                        it.seekTo(startPositionMs)
                }
                it.playWhenReady = true // 返回详情暂停后重进恢复播放
                return it
            }
        }
        // acquire 内部释放旧实例不清预载：恢复重建时下一集预载保留，
        // 播放接管预载目标时下方单独取消（P0-6）
        release(cancelPreload = false)
        this.ownerKey = ownerKey // release 会清 owner，恢复本次归属
        val gen = ++generation
        // DASH 预留（P2-18）：依赖未就绪时不把 .mpd 交给
        // DefaultMediaSourceFactory（缺 dash 工厂会抛异常闪退），
        // 改为建空播放器 + 存档明确错误，页面注册回调后走既有
        // 恢复阶梯（备用流/线路/重新取址），全失败才提示用户。
        val dashBlocked = isDashUrl(url) && !dashSupported
        // SimpleCache 分片缓存数据源（P0-6）：分片进缓存、m3u8 列表
        // 直连、缓存出错回退直连；初始化失败回退纯 HTTP（MediaCache 内）
        val mediaSource = if (dashBlocked) null else {
            val dataSourceFactory = MediaCache.dataSourceFactory(context, headers)
            // DefaultMediaSourceFactory 按 MIME/扩展名推断 HLS/MP4/DASH 等，
            // 不再强制 HLS（P0-6）；外挂字幕随 MediaItem 一并挂载（P2-19）
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(context.applicationContext)
                .setDataSourceFactory(dataSourceFactory)
                .createMediaSource(mediaItemFor(url, subtitles))
        }
        MediaCache.cancelPreloadIfTarget(url)
        Perf.onAcquire(reused = false) // 性能打点：起播/首帧计时起点（P0-5）
        pendingStartMs = if (startPositionMs > 5_000) startPositionMs else 0L
        // 新视频尺寸未到前用默认宽高比，防 PiP 用上一部比例（P1-22）
        com.yueying.player.PipState.aspectNum = 16
        com.yueying.player.PipState.aspectDen = 9
        videoAspect = 16f / 9f
        val created = ExoPlayer.Builder(context.applicationContext).build()
        // 先登记为当前实例再 prepare，Listener 身份校验才成立（P2-17）
        player = created
        this.url = url
        this.headers = headers.toMap()
        this.subtitles = subtitles
        lastError = if (dashBlocked) {
            "该集为 DASH（.mpd）流，当前版本未启用 DASH 支持"
        } else null
        pendingError = lastError?.let { it to null }
        created.addListener(object : Player.Listener {
            private fun isCurrentInstance(): Boolean =
                player === created && gen == generation && this@SharedPlayer.url == url

            override fun onRenderedFirstFrame() {
                if (isCurrentInstance()) Perf.onFirstFrame() // P0-5 首帧
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (!isCurrentInstance()) return
                Perf.onPlaybackState(state) // P0-5 缓冲次数/时长
                if (state == Player.STATE_READY) {
                    lastError = null
                    // duration 已知后钳制续播点：近片尾从 0 开始（P1-18）
                    val dur = created.duration
                    if (pendingStartMs > 0 && dur > 0 &&
                        (pendingStartMs > dur - 10_000 || pendingStartMs > dur * 95 / 100)) {
                        created.seekTo(0)
                    }
                    pendingStartMs = 0L
                }
                onPlaybackState(state)
                if (state == Player.STATE_ENDED) onEnded()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isCurrentInstance()) onPlayingChanged(isPlaying)
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (!isCurrentInstance()) return // 旧实例迟到错误不耗新集预算（P2-17）
                // 从 cause 链提取 HTTP 状态码：403=未免费/被拒、404=不存在/下架，
                // 文案说清结论而非笼统「播放出错」（导入直链实测失败全属这两类）
                val httpStatus = generateSequence(error.cause) { it.cause }
                    .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()?.responseCode
                Perf.onError(error.message ?: "播放出错") // P0-5
                lastError = when (httpStatus) {
                    401, 403 -> "该集未免费开放或被服务器拒绝（HTTP $httpStatus）"
                    404, 410 -> "内容不存在或已下架（HTTP $httpStatus）"
                    null -> error.message ?: "播放出错"
                    else -> "播放出错（HTTP $httpStatus）"
                }
                onError(lastError!!, httpStatus)
            }
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (!isCurrentInstance()) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    com.yueying.player.PipState.aspectNum = videoSize.width
                    com.yueying.player.PipState.aspectDen = videoSize.height
                    // 旋转元数据：90/270 度时宽高互换才是显示比例
                    videoAspect = if (videoSize.unappliedRotationDegrees % 180 == 90)
                        videoSize.height.toFloat() / videoSize.width
                    else videoSize.width.toFloat() / videoSize.height
                }
            }
        })
        applyAudioPolicy(created)
        if (mediaSource != null) {
            created.setMediaSource(mediaSource)
            if (pendingStartMs > 0) created.seekTo(pendingStartMs)
            created.prepare()
            created.playWhenReady = true
        } else {
            // DASH 被拦（P2-18）：不 prepare，错误经 pendingError 上报恢复阶梯
            Perf.onError(lastError ?: "DASH 未启用")
            pendingStartMs = 0L
        }
        created.setPlaybackSpeed(speed)
        return created
    }

    /** 音频焦点/拔耳机自动暂停/网络唤醒锁（P2-18；WAKE_LOCK 已在 Manifest 声明） */
    private fun applyAudioPolicy(p: ExoPlayer) {
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true,
        )
        p.setHandleAudioBecomingNoisy(true)
        // 手动流水线底包 manifest 可能缺 WAKE_LOCK（源码已声明但底包未同步），
        // 缺权限时 setWakeMode 抛 SecurityException 会让所有源点播闪退，兜底吞掉
        runCatching { p.setWakeMode(C.WAKE_MODE_NETWORK) }
    }

    fun currentPosition(): Long = player?.currentPosition ?: 0L
    fun durationMs(): Long = player?.duration?.coerceAtLeast(0) ?: 0L

    /**
     * 预取门控快照（S 批 PrefetchGate）：是否正在播放、是否再缓冲、
     * 已缓冲领先量、剩余时长。无播放器时全为保守值（不预取）。
     */
    data class PlaybackSnapshot(
        val isPlaying: Boolean,
        val buffering: Boolean,
        val bufferedAheadMs: Long,
        val remainingMs: Long,
    )

    fun playbackSnapshot(): PlaybackSnapshot {
        val p = player ?: return PlaybackSnapshot(false, true, 0L, 0L)
        val dur = p.duration.coerceAtLeast(0L)
        val pos = p.currentPosition.coerceAtLeast(0L)
        return PlaybackSnapshot(
            isPlaying = p.isPlaying,
            buffering = p.playbackState == Player.STATE_BUFFERING ||
                p.playbackState == Player.STATE_IDLE,
            bufferedAheadMs = (p.bufferedPosition - pos).coerceAtLeast(0L),
            remainingMs = if (dur > 0) (dur - pos).coerceAtLeast(0L) else 0L,
        )
    }
    fun isCurrent(p: ExoPlayer): Boolean = player === p

    /**
     * PiP 参数：宽高比钳制 + sourceRectHint + 播放/暂停（及下一集）RemoteAction
     * + 播放中 auto-enter（API 31+，P2-22）。reset=true 时清 actions 并关
     * auto-enter（离开播放页时调用，防详情页按 Home 误进 PiP）。
     */
    fun pipParams(context: Context, reset: Boolean = false): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(com.yueying.player.PipState.aspectRatio())
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(!reset && com.yueying.player.PipState.playing)
        }
        if (!reset) {
            sourceRectHint?.let { builder.setSourceRectHint(it) }
            fun action(code: Int, action: String, iconRes: Int, title: String): RemoteAction {
                val intent = Intent(action).setPackage(context.packageName)
                val pi = PendingIntent.getBroadcast(
                    context, code, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                return RemoteAction(Icon.createWithResource(context, iconRes), title, title, pi)
            }
            val actions = mutableListOf(
                if (com.yueying.player.PipState.playing)
                    action(1, ACTION_PIP_TOGGLE, android.R.drawable.ic_media_pause, "暂停")
                else
                    action(1, ACTION_PIP_TOGGLE, android.R.drawable.ic_media_play, "播放")
            )
            if (hasNext) {
                actions += action(2, ACTION_PIP_NEXT, android.R.drawable.ic_media_next, "下一集")
            }
            builder.setActions(actions)
        }
        return builder.build()
    }

    /** 暂停并清 PiP 播放标记：返回详情/退后台/PiP 关闭时防后台出声（P0-5/P1-22） */
    fun pause() {
        player?.pause()
        com.yueying.player.PipState.playing = false
    }

    fun release(cancelPreload: Boolean = true) {
        Perf.onRelease() // P0-5 缓冲计时落账
        // 回首页/切剧取消在途预载；acquire 内部释放传 false（P0-6）
        if (cancelPreload) MediaCache.cancelPreload()
        generation++ // 旧 Listener 迟到回调全部作废（P2-17）
        player?.release()
        player = null
        url = null
        headers = emptyMap()
        subtitles = emptyList()
        lastError = null
        pendingError = null
        pendingStartMs = 0L
        ownerKey = null
        hasNext = false
        sourceRectHint = null
        onEnded = {}
        onPlayingChanged = {}
        onError = { _, _ -> }
        onPlaybackState = {}
        // 同步清 PiP 状态，不等异步 effect（P2-19）
        com.yueying.player.PipState.playing = false
        com.yueying.player.PipState.aspectNum = 16
        com.yueying.player.PipState.aspectDen = 9
        videoAspect = 16f / 9f
    }

    /**
     * 按扩展名标注 MIME，带 token 的无扩展名地址靠 .m3u8/.mp4 子串兜底（P0-6）；
     * 外挂字幕挂 SubtitleConfiguration（P2-19）：MIME 推断不出的轨跳过，
     * 默认轨优先级 isDefault > 中文 > 首条，并打 SELECTION_FLAG_DEFAULT
     * 让 ExoPlayer 自动选中渲染（字幕数据源走同一 dataSourceFactory，
     * 带源 headers、进 SimpleCache）。
     */
    private fun mediaItemFor(url: String,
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
}

@Composable
fun PlayerScreen(
    url: String,
    headers: Map<String, String> = emptyMap(),
    subtitles: List<SubtitleTrack> = emptyList(), // 外挂字幕（P2-19）
    startPositionMs: Long = 0,
    hasNext: Boolean = false,
    onNext: () -> Unit = {},
    onProgress: (positionMs: Long, durationMs: Long) -> Unit = { _, _ -> },
    onEnded: () -> Unit = {},
    onPlayingChanged: (Boolean) -> Unit = {},
    onError: (String, Int?) -> Unit = { _, _ -> },
    ownerKey: String? = null,
    recreateNonce: Int = 0,
    onFullscreenChanged: (Boolean) -> Unit = {},
    overlayTitle: String? = null, // 左上「线路 · 集名」（截图式）
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    val context = LocalContext.current
    val latestOnProgress by rememberUpdatedState(onProgress)
    // acquire 与 DisposableEffect 配对：组合被放弃时不创建/不释放实例，
    // 不在组合体内执行副作用（P2-17）。首帧 player 为 null 显示黑底加载圈。
    // 跳过片头片尾配置进播放页时读一次（P2-20），改设置下一集/重进生效
    val skipConfig = remember(url, recreateNonce) { PlaybackSettings.load(context) }
    var player by remember(url, recreateNonce) { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(url, recreateNonce, subtitles) {
        val acquired = SharedPlayer.acquire(
            context, url, headers, startPositionMs, ownerKey,
            forceNew = recreateNonce > 0, subtitles = subtitles)
        player = acquired
        onDispose {
            // 不释放实例（返回详情暂停保留）；仅落盘进度，释放由回首页/切剧统一处理。
            // 已被新实例替换/释放时跳过，防 release 后读到 0 覆盖进度（P0-8）
            if (SharedPlayer.isCurrent(acquired)) {
                latestOnProgress(acquired.currentPosition, acquired.duration.coerceAtLeast(0))
            }
        }
    }
    val current = player
    if (current == null) {
        Box(modifier.clip(RoundedCornerShape(22.dp)).background(Color.Black),
            contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color(0xFFE8B34B))
        }
    } else {
        PlayerContent(
            player = current,
            subtitles = subtitles,
            skipConfig = skipConfig,
            hasNext = hasNext,
            onNext = onNext,
            onProgress = onProgress,
            onEnded = onEnded,
            onPlayingChanged = onPlayingChanged,
            onError = onError,
            onFullscreenChanged = onFullscreenChanged,
            overlayTitle = overlayTitle,
            modifier = modifier,
        )
    }
}

@SuppressLint("UnspecifiedRegisterReceiverFlag")
@Composable
private fun PlayerContent(
    player: ExoPlayer,
    subtitles: List<SubtitleTrack>,
    skipConfig: SkipIntroOutro,
    hasNext: Boolean,
    onNext: () -> Unit,
    onProgress: (positionMs: Long, durationMs: Long) -> Unit,
    onEnded: () -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onError: (String, Int?) -> Unit,
    onFullscreenChanged: (Boolean) -> Unit = {},
    overlayTitle: String? = null,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val inPip = com.yueying.player.PipState.inPip
    val latestOnNext by rememberUpdatedState(onNext)
    val latestOnProgress by rememberUpdatedState(onProgress)
    val latestOnEnded by rememberUpdatedState(onEnded)
    val latestOnPlayingChanged by rememberUpdatedState(onPlayingChanged)
    val latestOnError by rememberUpdatedState(onError)
    // 初值取实际播放器/共享倍速，复用实例时图标与倍速不说谎（P1-17）
    var speed by remember(player) { mutableFloatStateOf(SharedPlayer.speed) }
    var playing by remember(player) { mutableStateOf(player.isPlaying) }
    var buffering by remember(player) {
        mutableStateOf(player.playbackState == Player.STATE_BUFFERING ||
            player.playbackState == Player.STATE_IDLE)
    }
    var positionMs by remember(player) { mutableLongStateOf(player.currentPosition.coerceAtLeast(0)) }
    var durationMs by remember(player) { mutableLongStateOf(player.duration.coerceAtLeast(0)) }
    var scrubMs by remember(player) { mutableStateOf<Long?>(null) }
    var controlsVisible by remember(player) { mutableStateOf(true) }
    var landscape by remember(player) { mutableStateOf(SharedPlayer.landscapePref) }
    var longPressActive by remember(player) { mutableStateOf(false) }
    // 外挂字幕开关（P2-19）：初值读播放器实际文本轨禁用状态，
    // 复用实例重进时开关与实际一致（同倍速 P1-17 纪律）
    var subtitleOn by remember(player) {
        mutableStateOf(C.TRACK_TYPE_TEXT !in
            player.trackSelectionParameters.disabledTrackTypes)
    }
    // 跳过片头片尾每集只自动触发一次（P2-20），手动拖回区间不重跳
    var introSkipDone by remember(player) { mutableStateOf(false) }
    var outroSkipDone by remember(player) { mutableStateOf(false) }
    // hint 带 nonce：相同文案连发也重启消失计时（P2-23）
    var hint by remember(player) { mutableStateOf<Pair<Int, String>?>(null) }
    var hintSeq by remember(player) { mutableStateOf(0) }
    fun showHint(text: String) { hint = ++hintSeq to text }
    var dragStartX by remember(player) { mutableFloatStateOf(0f) }
    var playerView by remember(player) { mutableStateOf<PlayerView?>(null) }
    // 进入播放页前的窗口亮度（-1=跟随系统），离开时恢复（P2-23）
    val originalBrightness = remember(player) {
        activity?.window?.attributes?.screenBrightness ?: -1f
    }

    fun applyBrightness(value: Float) {
        activity?.window?.let { w ->
            w.attributes = w.attributes.apply { screenBrightness = value }
        }
    }
    fun togglePlay() {
        // 按 playWhenReady（用户意图）判断，缓冲中 isPlaying=false 不会误判方向（P2-23）
        if (player.playWhenReady) {
            player.pause(); showHint("暂停")
        } else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0) // P1-18
            player.play(); showHint("播放")
        }
    }
    fun seekClamped(target: Long) {
        val dur = player.duration
        // 钳制到片尾前 1 秒，双击 +10s/拖动不直接触发 ENDED 跳集（P2-23）
        val clamped = if (dur > 0) target.coerceIn(0, (dur - 1_000).coerceAtLeast(0))
            else target.coerceAtLeast(0)
        player.seekTo(clamped)
        positionMs = clamped
        latestOnProgress(clamped, dur.coerceAtLeast(0)) // seek 即落盘（P0-8）
    }
    fun setLandscape(on: Boolean) {
        landscape = on
        SharedPlayer.landscapePref = on
        activity?.let { act ->
            act.requestedOrientation = if (on)
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            val controller = WindowInsetsControllerCompat(act.window, act.window.decorView)
            if (on) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // 回调委托在 SideEffect 注册（组合成功后才生效），且仅当前实例的页面可注册，
    // 旧页面/被放弃的组合不覆盖新页回调（P2-17）
    SideEffect {
        if (SharedPlayer.isCurrent(player)) {
            SharedPlayer.hasNext = hasNext
            SharedPlayer.onEnded = { latestOnEnded() }
            SharedPlayer.onPlayingChanged = { isPlaying ->
                playing = isPlaying
                com.yueying.player.PipState.playing = isPlaying
                latestOnPlayingChanged(isPlaying)
                // 暂停即落盘，不等 5 秒周期（P0-8）
                if (!isPlaying) {
                    latestOnProgress(SharedPlayer.currentPosition(), SharedPlayer.durationMs())
                }
            }
            SharedPlayer.onError = { msg, code -> latestOnError(msg, code) }
            SharedPlayer.onPlaybackState = { state ->
                buffering = state == Player.STATE_BUFFERING
            }
            // acquire 阶段存档错误（DASH 未启用，P2-18）：回调注册后
            // 上报一次，走上层恢复阶梯；consume 后恒 null 不重复触发
            SharedPlayer.consumePendingError()?.let { (msg, code) ->
                latestOnError(msg, code)
            }
        }
    }
    // PiP 参数随播放状态更新：RemoteAction 图标/auto-enter 同步（P2-22）
    LaunchedEffect(player, playing, hasNext, inPip) {
        activity?.let { act ->
            runCatching { act.setPictureInPictureParams(SharedPlayer.pipParams(act)) }
        }
    }
    // 切集/重进恢复会话内亮度与横屏偏好（P2-23/P2-24）
    LaunchedEffect(player) {
        SharedPlayer.userBrightness?.let { applyBrightness(it) }
        if (SharedPlayer.landscapePref) setLandscape(true)
    }
    // 进度轮询：驱动进度条/缓冲态，5 秒周期落盘（P2-18/P2-24）
    LaunchedEffect(player) {
        var tick = 0
        while (true) {
            delay(500)
            if (!SharedPlayer.isCurrent(player)) break
            positionMs = player.currentPosition.coerceAtLeast(0)
            durationMs = player.duration.coerceAtLeast(0)
            playing = player.isPlaying
            buffering = player.playbackState == Player.STATE_BUFFERING
            // 自动跳过片头片尾（P2-20）：判定纯逻辑在 SkipLogic，
            // 每集各触发一次；片尾无下一集不触发、自然播完
            if (player.isPlaying && skipConfig.enabled) {
                val introTarget = SkipLogic.introSeekTarget(
                    positionMs, durationMs, skipConfig, introSkipDone)
                if (introTarget != null) {
                    introSkipDone = true
                    seekClamped(introTarget)
                    showHint("已跳过片头")
                } else if (SkipLogic.shouldSkipOutro(
                        positionMs, durationMs, skipConfig,
                        hasNext, outroSkipDone)) {
                    outroSkipDone = true
                    showHint("已跳过片尾")
                    latestOnNext()
                }
            }
            if (++tick % 10 == 0 && player.isPlaying) {
                latestOnProgress(positionMs, durationMs)
            }
        }
    }
    // 控制栏播放中 3 秒自动隐藏，单击切换（P2-24）
    LaunchedEffect(controlsVisible, playing, inPip) {
        if (controlsVisible && playing && !inPip) {
            delay(3_000)
            controlsVisible = false
        }
    }
    // 全屏状态上报详情页（隐藏顶栏/滚到顶部）；全屏时返回先退出全屏
    LaunchedEffect(landscape) { onFullscreenChanged(landscape) }
    BackHandler(enabled = landscape && !inPip) { setLandscape(false) }
    // 自动沉浸：播放中控制栏隐藏后系统栏一并隐藏，点按唤出控制栏时恢复
    // （横屏全屏的系统栏由 setLandscape 管，此处不插手）
    LaunchedEffect(controlsVisible, playing, landscape, inPip) {
        val act = activity ?: return@LaunchedEffect
        if (landscape || inPip) return@LaunchedEffect
        val controller = WindowInsetsControllerCompat(act.window, act.window.decorView)
        if (!controlsVisible && playing) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    LaunchedEffect(hint) {
        val current = hint ?: return@LaunchedEffect
        if (current.second != "3.0x") {
            delay(900)
            if (hint?.first == current.first) hint = null
        }
    }
    // PiP RemoteAction 接收 + 离开播放页的统一复位（P2-19/P2-22/P2-23）
    DisposableEffect(player) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    SharedPlayer.ACTION_PIP_TOGGLE -> togglePlay()
                    SharedPlayer.ACTION_PIP_NEXT -> latestOnNext()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(SharedPlayer.ACTION_PIP_TOGGLE)
            addAction(SharedPlayer.ACTION_PIP_NEXT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            // 长按倍速残留复位（滑动/返回后不保持 3x，P2-23）
            if (SharedPlayer.isCurrent(player)) player.setPlaybackSpeed(SharedPlayer.speed)
            longPressActive = false
            // PlayerView 解绑，不持有已离开页面的播放器引用（P2-19）
            playerView?.player = null
            // 恢复进入前亮度/方向/系统栏，整 App 不被播放页设置污染（P2-23/P2-24）
            applyBrightness(originalBrightness)
            activity?.let { act ->
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowInsetsControllerCompat(act.window, act.window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
                // 清 PiP actions/auto-enter，详情页按 Home 不误进 PiP（P2-22）
                runCatching {
                    act.setPictureInPictureParams(SharedPlayer.pipParams(act, reset = true))
                }
            }
        }
    }

    // 内嵌窗口高度按视频比例自适应：横屏视频 16:9，竖屏视频自动
    // 扩展窗口（最高 72% 屏高，超出部分画面内 letterbox）；全屏/PiP 满高。
    // 高度变化带动画，比例到达时窗口平滑伸缩不跳变
    val config = LocalConfiguration.current
    val aspect = SharedPlayer.videoAspect.coerceIn(9f / 16f, 21f / 9f)
    val targetHeight = when {
        inPip || landscape -> config.screenHeightDp.dp
        else -> ((config.screenWidthDp - 28).coerceAtLeast(1) / aspect).dp
            .coerceAtMost((config.screenHeightDp * 0.72f).dp)
    }
    val stageHeight by animateDpAsState(targetHeight, label = "stageHeight")
    // 舞台圆角 22（设计稿 04 屏 .stage）；横屏全屏/PiP 不裁角
    Box(modifier.height(stageHeight)
        .then(if (!landscape && !inPip)
            Modifier.clip(RoundedCornerShape(22.dp)) else Modifier)
        .background(Color.Black)
        .onGloballyPositioned { coords ->
            val pos = coords.positionInWindow()
            SharedPlayer.sourceRectHint = Rect(
                pos.x.toInt(), pos.y.toInt(),
                (pos.x + coords.size.width).toInt(),
                (pos.y + coords.size.height).toInt())
        }) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = false // 手势层接管，控制按钮在底部覆盖层
                    styleSubtitles(this) // 外挂字幕样式（P2-19）
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    playerView = this
                }
            },
            update = { view ->
                if (view.player !== player) view.player = player
                view.useController = false
                playerView = view
            },
            onRelease = { view -> view.player = null }, // P2-19
            modifier = Modifier.fillMaxSize(),
        )
        // 手势层（V3 §4.1）：左右滑进度、左半上下亮度、右半上下音量、
        // 双击左/右快退快进10s、双击中间暂停、长按3倍速、单击切控制栏、
        // 顶部 60dp 禁滑（dp 而非物理像素，P2-23）；PiP 内不挂手势（P2-22）
        if (!inPip) Box(Modifier.fillMaxSize()
            .pointerInput(player) {
                var mode = 0 // 0未定 1进度 2亮度 3音量
                var accX = 0f; var accY = 0f; var startPos = 0L
                var startBright = 0.5f; var startVol = 0
                val topGuardPx = 60.dp.toPx()
                val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val maxVol = audio.getStreamMaxVolume(
                    AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                fun dragTarget(): Long {
                    val dur = player.duration
                    if (dur <= 0) return startPos
                    // 横滑灵敏度分段：全宽最多 3 分钟，长视频一滑不再几十分钟（P2-23）
                    val span = minOf(dur, 180_000L)
                    return startPos + (accX / size.width * span).toLong()
                }
                detectDragGestures(
                    onDragStart = { off ->
                        // 长按倍速中滑动：先复位倍速防残留（P2-23）
                        if (longPressActive) {
                            longPressActive = false
                            player.setPlaybackSpeed(speed)
                            if (hint?.second == "3.0x") hint = null
                        }
                        mode = if (off.y < topGuardPx) -1 else 0
                        accX = 0f; accY = 0f; startPos = player.currentPosition
                        startBright = activity?.window?.attributes?.screenBrightness
                            ?.takeIf { it >= 0f } ?: SharedPlayer.userBrightness ?: 0.5f
                        startVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                        dragStartX = off.x
                    },
                    onDragEnd = {
                        if (mode == 1 && player.duration > 0) seekClamped(dragTarget())
                        if (mode != 0 && mode != -1) hint = null
                        mode = 0
                    },
                    onDragCancel = { hint = null; mode = 0 },
                ) { change, drag ->
                    if (mode == -1) return@detectDragGestures
                    accX += drag.x; accY += drag.y
                    if (mode == 0 && (abs(accX) > 24f || abs(accY) > 24f)) {
                        mode = if (abs(accX) >= abs(accY)) 1
                            else if (dragStartX < size.width / 2) 2 else 3
                    }
                    when (mode) {
                        1 -> if (player.duration > 0) {
                            val dur = player.duration
                            val target = dragTarget()
                                .coerceIn(0, (dur - 1_000).coerceAtLeast(0))
                            showHint("${fmtTime(target)} / ${fmtTime(dur)}")
                        }
                        2 -> {
                            val b = (startBright - accY / size.height)
                                .coerceIn(0.01f, 1f)
                            SharedPlayer.userBrightness = b
                            applyBrightness(b)
                            showHint("亮度 ${(b * 100).toInt()}%")
                        }
                        3 -> {
                            val v = (startVol - accY / size.height * maxVol)
                                .toInt().coerceIn(0, maxVol)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                            showHint("音量 ${v * 100 / maxVol}%")
                        }
                    }
                    change.consume()
                }
            }
            .pointerInput(player) {
                detectTapGestures(
                    onTap = { controlsVisible = !controlsVisible }, // 单击切控制栏（P2-24）
                    onDoubleTap = { off ->
                        when {
                            off.x < size.width / 3 -> {
                                seekClamped(player.currentPosition - 10_000)
                                showHint("-10s")
                            }
                            off.x > size.width * 2 / 3 -> {
                                seekClamped(player.currentPosition + 10_000)
                                showHint("+10s")
                            }
                            else -> togglePlay()
                        }
                    },
                    onLongPress = {
                        longPressActive = true
                        player.setPlaybackSpeed(3f); showHint("3.0x")
                    },
                    onPress = {
                        try {
                            tryAwaitRelease()
                        } finally {
                            // 无论松手/取消/被拖动打断，长按倍速必复位（P2-23）
                            if (longPressActive) {
                                longPressActive = false
                                player.setPlaybackSpeed(speed)
                                if (hint?.second == "3.0x") hint = null
                            }
                        }
                    },
                )
            })
        // 缓冲指示：关控制栏弱网也不黑屏装死（P2-18）；PiP 内不显示（P2-22）
        if (buffering && !inPip) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center))
        }
        // 手势提示玻璃胶囊（04 屏 .hint）：右侧、黑半透明+描边、粗体
        if (!inPip) hint?.let { (_, text) ->
            Text(text, color = Color.White, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.CenterEnd)
                    .padding(end = 22.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.Black.copy(alpha = 0.5f))
                    .border(1.dp, Color.White.copy(alpha = 0.18f),
                        RoundedCornerShape(999.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp))
        }
        // 暂停时舞台中央金色大播放钮（04 屏 .play.big 70dp），点按续播
        if (!inPip && !playing && !buffering &&
            player.playbackState != Player.STATE_IDLE) {
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.align(Alignment.Center).size(70.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFE8B34B).copy(alpha = 0.94f))
                    .clickable { togglePlay() }) {
                Icon(YueIcons.PlayArrow, contentDescription = "播放",
                    tint = Color(0xFF221A08), modifier = Modifier.size(36.dp))
            }
        }
        // 控制覆盖层（猫爪式）：右上倍速/字幕/下一集/画中画胶囊，
        // 底部单行 播放·时间·进度·总时长·全屏；播放中自动沉浸隐藏。
        // PiP 内整层不显示（P2-22）
        if (controlsVisible && !inPip) {
            val shownPos = scrubMs ?: positionMs
            val capsule = RoundedCornerShape(999.dp)
            val glassBorder = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
            val whiteOutlined = ButtonDefaults.outlinedButtonColors(
                containerColor = Color.Black.copy(alpha = 0.35f),
                contentColor = Color.White)
            val compact = PaddingValues(horizontal = 11.dp, vertical = 6.dp)
            overlayTitle?.takeIf { it.isNotBlank() }?.let { title ->
                Text(title, color = Color.White, fontSize = 13.sp,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.TopStart)
                        .padding(top = 14.dp, start = 14.dp, end = 170.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.align(Alignment.TopEnd)
                    .padding(top = 10.dp, end = 12.dp)) {
                OutlinedButton(onClick = {
                    speed = when (speed) {
                        1f -> 1.25f; 1.25f -> 1.5f; 1.5f -> 2f; else -> 1f
                    }
                    SharedPlayer.speed = speed // 同步共享层，复用不丢（P1-17）
                    if (!longPressActive) player.setPlaybackSpeed(speed)
                }, shape = capsule, border = glassBorder,
                    contentPadding = compact, colors = whiteOutlined) {
                    Text("${speed}x", fontSize = 13.sp)
                }
                // 外挂字幕开关（P2-19）：仅本集带字幕轨时显示
                if (subtitles.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        subtitleOn = !subtitleOn
                        player.trackSelectionParameters =
                            player.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(
                                    C.TRACK_TYPE_TEXT, !subtitleOn)
                                .build()
                        showHint(if (subtitleOn) "字幕开" else "字幕关")
                    }, shape = capsule, border = glassBorder,
                        contentPadding = compact, colors = whiteOutlined) {
                        Text(if (subtitleOn) "字幕开" else "字幕关", fontSize = 13.sp)
                    }
                }
                if (hasNext) {
                    OutlinedButton(onClick = { latestOnNext() },
                        shape = capsule, border = glassBorder,
                        contentPadding = compact, colors = whiteOutlined) {
                        Icon(YueIcons.SkipNext, contentDescription = "下一集",
                            modifier = Modifier.size(18.dp))
                    }
                }
                OutlinedButton(onClick = {
                    val entered = activity != null && Build.VERSION.SDK_INT >= 26 &&
                        runCatching {
                            activity.enterPictureInPictureMode(
                                SharedPlayer.pipParams(activity))
                        }.getOrDefault(false)
                    if (!entered) { // PiP 失败暂停并提示，防后台出声（P1-22）
                        SharedPlayer.pause()
                        showHint("画中画不可用，已暂停")
                    }
                }, shape = capsule, border = glassBorder,
                    contentPadding = compact, colors = whiteOutlined) {
                    Icon(YueIcons.PictureInPicture, contentDescription = "画中画",
                        modifier = Modifier.size(18.dp))
                }
            }
            // 底部渐变压暗 + 单行控制（截图式）
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(androidx.compose.ui.graphics.Brush.verticalGradient(
                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))))
                .padding(horizontal = 12.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.size(36.dp)
                            .clickable { togglePlay() }) {
                        Icon(if (playing) YueIcons.Pause else YueIcons.PlayArrow,
                            contentDescription = if (playing) "暂停" else "播放",
                            tint = Color.White, modifier = Modifier.size(24.dp))
                    }
                    Text(fmtTime(shownPos), color = Color.White, fontSize = 12.sp)
                    Slider(
                        value = shownPos.toFloat()
                            .coerceIn(0f, durationMs.toFloat().coerceAtLeast(1f)),
                        onValueChange = { scrubMs = it.toLong() },
                        onValueChangeFinished = {
                            scrubMs?.let { seekClamped(it) }
                            scrubMs = null
                        },
                        valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
                        enabled = durationMs > 0,
                        colors = SliderDefaults.colors(
                            thumbColor = Color(0xFFFF7A1A),
                            activeTrackColor = Color(0xFFFF7A1A),
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f)),
                        modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    )
                    Text(if (durationMs > 0) fmtTime(durationMs) else "--:--",
                        color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp)
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.size(36.dp)
                            .clickable { setLandscape(!landscape) }) {
                        Icon(YueIcons.Fullscreen,
                            contentDescription = if (landscape) "退出全屏" else "全屏",
                            tint = Color.White, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }
    }
}

/**
 * 外挂字幕渲染样式（P2-19）：PlayerView 内置 SubtitleView，
 * 白字 + 半透明黑底 + 黑描边，字号固定 16sp 不随内嵌样式漂移。
 * PiP 小窗同样渲染（系统缩放），不单独处理。
 */
private fun styleSubtitles(view: PlayerView) {
    view.subtitleView?.apply {
        setApplyEmbeddedStyles(false)
        setApplyEmbeddedFontSizes(false)
        setFixedTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
        setStyle(androidx.media3.ui.CaptionStyleCompat(
            android.graphics.Color.WHITE,
            android.graphics.Color.argb(140, 0, 0, 0),
            android.graphics.Color.TRANSPARENT,
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            android.graphics.Color.BLACK,
            null,
        ))
    }
}

private fun fmtTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
}
