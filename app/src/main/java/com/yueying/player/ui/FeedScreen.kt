package com.yueying.player.ui

/**
 * 竖滑刷剧流（批次C）：发现页顶栏「刷剧」入口打开的全屏
 * VerticalPager，每页一部剧当前集自动播，上下滑切剧、集内
 * 播完自动下一集（无下一集滑下一部），按现有历史进度续播。
 *
 * 播放器池方案（降级说明）：Media3 1.11 的 PlayerPool /
 * rememberPooledPlayer 分别在 media3-common-ktx 与
 * media3-ui-compose 两个新构件里，本仓尚未声明、离线缓存与
 * deps-allowlist 也没有，且其确切签名无法在本机核实；强行
 * 引入会同时冲击手动离线流水线。故按任务允许的降级路线：
 * DefaultPreloadManager 磁盘预缓存（复用批次B
 * NextEpisodePreloader，+1 前 3 秒 / +2 清单首片）+ 双预取
 * （窗口内提前 resolve 详情/取流）+ 本文件维护的窗口播放器
 * 池（[-1,0,+1] 三实例，+2 只预缓存不占硬解；低端机
 * [0,+1]）。窗口/释放/跳过/隔离判定全走 data/FeedPolicy
 * 纯函数（单测覆盖），不在 UI 另写一套。
 *
 * 隔离：visibleAdapters 由 HomeScreen.visibleFor(adultMode)
 * 算好传入（分组修正 > AdultSourceIds > 自动识别，
 * fail-closed），本页只消费该名单 + FeedPolicy.isVisible
 * 做条目级 adultHint 二次收口；未知源不在名单内绝不进流。
 * 锁定/需登录集（ResolveOutcome.locked）不播预览、标记后
 * 跳过；取流失败标记后自动滑下一条并轻提示。不绕付费/登录，
 * 不做前台服务/通知栏/息屏保活。
 */

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.yueying.player.data.AppCache
import com.yueying.player.data.FeedPolicy
import com.yueying.player.data.PrivacySettings
import com.yueying.player.data.ProgressWriter
import com.yueying.player.data.SnapshotStore
import com.yueying.player.data.catalog.CatalogStore
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.dedupedItems
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.Stream
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.isDashUrl
import com.yueying.player.ui.icons.YueIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class FeedEntry(
    val adapter: SourceAdapter,
    val item: Item,
    val adultHint: Boolean? = null,
    /** works 多源数（阶段3，本地库无数据为 1）。 */
    val sourceCount: Int = 1,
) {
    val key: String get() = item.ref.sourceId + "|" + item.ref.rawId
}

internal sealed interface FeedPageState {
    data object Idle : FeedPageState
    data object Loading : FeedPageState
    data class Ready(
        val lines: List<PlayLine>,
        val lineIndex: Int,
        val epIndex: Int,
        val stream: Stream?,
        val streams: List<Stream> = listOfNotNull(stream),
        val streamIndex: Int = 0,
        val resumeMs: Long = 0L,
        val switching: Boolean = false,
        val lockedEps: Set<String> = emptySet(),
    ) : FeedPageState {
        val episodes get() = lines.getOrNull(lineIndex)?.episodes.orEmpty()
        val episode get() = episodes.getOrNull(epIndex)
    }
    data class Locked(val message: String) : FeedPageState
    data class Failed(val message: String) : FeedPageState
}

internal fun FeedPageState.kind(): FeedPolicy.PageKind = when (this) {
    FeedPageState.Idle -> FeedPolicy.PageKind.UNKNOWN
    FeedPageState.Loading -> FeedPolicy.PageKind.LOADING
    is FeedPageState.Ready -> FeedPolicy.PageKind.READY
    is FeedPageState.Locked -> FeedPolicy.PageKind.LOCKED
    is FeedPageState.Failed -> FeedPolicy.PageKind.FAILED
}

internal class FeedPlayer(
    val exo: ExoPlayer,
    val url: String,
    var firstFrame: Boolean = false,
    var onEnded: () -> Unit = {},
    var onError: (String) -> Unit = {},
)

@Composable
internal fun FeedScreen(
    visibleAdapters: List<SourceAdapter>,
    adultMode: Boolean,
    seedItems: List<Item>,
    active: Boolean,
    onClose: () -> Unit,
    onOpenDetail: (SourceAdapter, Item) -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val visibleIds = remember(visibleAdapters) {
        visibleAdapters.map { it.manifest.id }.toSet()
    }
    // 可播源：详情+播放能力齐全才进流（图文源不进刷剧流）
    val feedAdapters = remember(visibleAdapters) {
        visibleAdapters.filter {
            it.manifest.has(Capability.DETAIL) &&
                it.manifest.has(Capability.PLAY)
        }
    }
    val lowEnd = remember {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        am?.isLowRamDevice == true || (am?.memoryClass ?: 256) <= 128
    }

    var entries by remember { mutableStateOf<List<FeedEntry>>(emptyList()) }
    var initialLoading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var exhausted by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var controlsVisible by remember { mutableStateOf(true) }
    var immersive by remember { mutableStateOf(false) }
    var speed by remember { mutableStateOf(1f) }
    var longPressing by remember { mutableStateOf(false) }
    var userPausedKey by remember { mutableStateOf<String?>(null) }
    var epSheetKey by remember { mutableStateOf<String?>(null) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var playingUi by remember { mutableStateOf(false) }
    var playerTick by remember { mutableIntStateOf(0) }
    var skipStreak by remember { mutableIntStateOf(0) }

    val states = remember { mutableStateMapOf<String, FeedPageState>() }
    val players = remember { mutableStateMapOf<String, FeedPlayer>() }
    val favoriteFlags = remember { mutableStateMapOf<String, Boolean>() }
    val resolveJobs = remember { mutableMapOf<String, Job>() }
    val prepareMutex = remember { Mutex() }
    // 分页游标：目录库按源 offset、网络聚合页码（remember 跨重组保留）
    val catalogOffsets = remember { mutableMapOf<String, Int>() }
    var networkPage by remember { mutableIntStateOf(1) }
    var catalogDrained by remember { mutableStateOf(false) }

    val pagerState = rememberPagerState { entries.size }
    val currentPage = pagerState.currentPage
        .coerceIn(0, (entries.size - 1).coerceAtLeast(0))
    val currentEntry = entries.getOrNull(currentPage)

    fun stateOf(entry: FeedEntry): FeedPageState =
        states[entry.key] ?: FeedPageState.Idle

    // ---- 历史/进度（复用 PlayPage 口径：key 含 lineId、ProgressWriter
    // 串行落盘、无痕不落、收藏已看同步、源模式标记）----
    fun saveProgress(entry: FeedEntry, ready: FeedPageState.Ready,
                     pos: Long, dur: Long) {
        if (pos <= 0 && ready.resumeMs <= 0) return
        val ep = ready.episode ?: return
        val savePos = if (pos > 0) pos else ready.resumeMs
        if (PrivacySettings.incognito) return
        markAdultSource(context, entry.item.ref.sourceId, adultMode)
        if (isFavorite(context, entry.item)) {
            updateFavoriteProgress(context, entry.item,
                watched = ready.epIndex + 1,
                total = ready.episodes.size, adult = adultMode)
        }
        val key = listOf(entry.item.ref.sourceId, entry.item.ref.rawId,
            ep.ref.lineId, ep.ref.episodeId).joinToString("\u001F")
        val entity = HistoryEntity(key, entry.item.ref.sourceId,
            entry.item.ref.rawId, entry.item.title, entry.item.coverUrl,
            ep.name, ready.stream?.url ?: "", savePos,
            dur.coerceAtLeast(0), System.currentTimeMillis())
        val dao = AppDatabase.get(context).historyDao()
        ProgressWriter.submit(key) { dao.upsert(entity) }
    }

    fun captureSave(entry: FeedEntry) {
        val ready = stateOf(entry) as? FeedPageState.Ready ?: return
        val p = players[entry.key]?.exo ?: return
        val pos = p.currentPosition.coerceAtLeast(0)
        if (pos > 0) {
            states[entry.key] = ready.copy(resumeMs = pos)
            saveProgress(entry, ready, pos, p.duration.coerceAtLeast(0))
        }
    }

    // release 前用 holder 的位置落盘（players 已移除，captureSave 读不到）
    fun captureSaveBeforeRelease(entry: FeedEntry, holder: FeedPlayer) {
        val ready = stateOf(entry) as? FeedPageState.Ready ?: return
        val pos = holder.exo.currentPosition.coerceAtLeast(0)
        if (pos > 0) {
            states[entry.key] = ready.copy(resumeMs = pos)
            saveProgress(entry, ready, pos,
                holder.exo.duration.coerceAtLeast(0))
        }
    }

    fun releasePlayer(key: String, save: Boolean = true) {
        val holder = players.remove(key) ?: return
        // 切页立即停音频（防拖尾）：先 pause+静音再 release
        runCatching {
            holder.exo.pause(); holder.exo.volume = 0f
            holder.exo.playWhenReady = false
        }
        if (save) entries.firstOrNull { it.key == key }
            ?.let { captureSaveBeforeRelease(it, holder) }
        runCatching { holder.exo.release() }
        playerTick++
    }

    fun releaseAllPlayers() {
        players.keys.toList().forEach { releasePlayer(it) }
    }

    // ---- 数据加载：本地目录库优先，无本地数据用现有列表 seed +
    // 可见源聚合列表；分页续接目录 offset -> 网络页码 ----
    suspend fun catalogBatch(): List<FeedEntry> = withContext(Dispatchers.IO) {
        val store = runCatching { CatalogStore.open(context) }
            .getOrNull() ?: return@withContext emptyList()
        val perSource = feedAdapters.map { adapter ->
            val offset = catalogOffsets[adapter.manifest.id] ?: 0
            val rows = runCatching {
                store.queryItems(adapter.manifest.id, null, offset, 3,
                    adultMode)
            }.getOrDefault(emptyList())
            catalogOffsets[adapter.manifest.id] = offset + rows.size
            rows.filter { it.type == ContentType.VIDEO &&
                FeedPolicy.isVisible(it.sourceId, visibleIds,
                    it.adultHint, adultMode) }
                .map { FeedEntry(adapter, it.toItem(), it.adultHint) }
        }
        val flat = FeedPolicy.interleave(perSource)
        // works 多源徽标（阶段3）：批量查成员数，无数据恒 1
        val counts = runCatching {
            store.workGroupsFor(
                flat.map { it.item.ref.sourceId to it.item.ref.rawId },
                adultMode, visibleIds)
                .mapValues { (_, m) ->
                    m.map { it.sourceId }.distinct().size }
        }.getOrDefault(emptyMap())
        if (counts.isEmpty()) flat else flat.map {
            it.copy(sourceCount = counts[it.key] ?: 1) }
    }

    suspend fun networkBatch(): List<FeedEntry> {
        val targets = feedAdapters.filter {
            it.manifest.has(Capability.LIST) }
        if (targets.isEmpty()) return emptyList()
        val page = networkPage
        val semaphore = Semaphore(4)
        val perSource = coroutineScope {
            targets.map { adapter ->
                async {
                    semaphore.withPermit {
                        val result = runCatchingCancellable {
                            sourceCall(12_000, adapter) {
                                adapter.list(ListQuery(page = page))
                            }
                        }.getOrNull()
                        result?.items?.dedupedItems()
                            ?.filter { it.type == ContentType.VIDEO &&
                                it.ref.sourceId == adapter.manifest.id &&
                                FeedPolicy.isVisible(it.ref.sourceId,
                                    visibleIds, null, adultMode) }
                            ?.take(6)
                            ?.map { FeedEntry(adapter, it) }
                            ?: emptyList()
                    }
                }
            }.awaitAll()
        }
        networkPage = page + 1
        return FeedPolicy.interleave(perSource)
    }

    fun appendEntries(incoming: List<FeedEntry>): Int {
        // 按作品去重（阶段3）：同剧多源只刷一条，归一键保季/年份；
        // 空键（泛名）退回条目键不误并
        val merged = FeedPolicy.mergeDedup(entries, incoming) { e ->
            val norm = com.yueying.player.data.catalog.Works
                .normKey(e.item.title, e.item.type)
            if (norm.isEmpty()) e.key
            else norm + "|" + (e.item.year
                ?: com.yueying.player.data.catalog.Works
                    .yearOf(e.item.title) ?: "")
        }
        val added = merged.size - entries.size
        if (added > 0) entries = merged
        return added
    }

    fun loadMore() {
        if (loadingMore || exhausted) return
        loadingMore = true
        scope.launch {
            try {
                var added = 0
                if (!catalogDrained) {
                    added = appendEntries(catalogBatch())
                    if (added == 0) catalogDrained = true
                }
                if (added == 0) {
                    added = appendEntries(networkBatch())
                }
                if (added == 0) {
                    exhausted = true
                    if (entries.isNotEmpty()) notice = "已刷到底"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                loadError = e.message ?: "加载失败"
            } finally {
                loadingMore = false
            }
        }
    }

    LaunchedEffect(Unit) {
        // 首批：目录库优先；无本地数据才用发现页现有列表 seed，
        // 再聚合可见源列表补齐（隔离全程走 visibleIds 名单）
        try {
            var added = appendEntries(catalogBatch())
            if (added == 0) {
                catalogDrained = true
                val seed = seedItems
                    .filter { it.type == ContentType.VIDEO &&
                        FeedPolicy.isVisible(it.ref.sourceId, visibleIds,
                            null, adultMode) }
                    .mapNotNull { item ->
                        feedAdapters.firstOrNull {
                            it.manifest.id == item.ref.sourceId }
                            ?.let { FeedEntry(it, item) }
                    }
                added = appendEntries(seed)
                added += appendEntries(networkBatch())
            }
            if (entries.isEmpty()) {
                exhausted = true
                loadError = "当前模式暂无可刷的剧（本地目录为空且聚合列表无结果）"
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            loadError = e.message ?: "加载失败"
        } finally {
            initialLoading = false
        }
    }

    // ---- 取流：详情（快照/AppCache）-> 续播集 -> resolveOutcome；
    // 锁定/失败标记跳过，不播预览 ----
    fun scheduleSkip(index: Int, message: String) {
        if (index != pagerState.currentPage) return
        notice = message
        if (skipStreak >= 12) {
            notice = "$message（连续多条不可播，已停住，可手动下滑）"
            return
        }
        skipStreak++
        scope.launch {
            delay(650)
            if (pagerState.currentPage != index) return@launch
            val kinds = entries.map { stateOf(it).kind() }
            val target = FeedPolicy.nextPlayableIndex(kinds, index + 1)
            when {
                target > index -> pagerState.animateScrollToPage(target)
                FeedPolicy.shouldLoadMore(index, entries.size) &&
                    !exhausted -> loadMore()
                else -> notice = "$message（已到底）"
            }
        }
    }

    suspend fun resolveEpisode(
        entry: FeedEntry, lines: List<PlayLine>, lineIndex: Int,
        epIndex: Int, lockedEps: Set<String>,
        previous: FeedPageState.Ready? = null,
        advanceOnLocked: Boolean = true,
    ) {
        val episodes = lines.getOrNull(lineIndex)?.episodes.orEmpty()
        val ep = episodes.getOrNull(epIndex)
        if (ep == null) {
            states[entry.key] = FeedPageState.Failed("该剧暂无可播集")
            scheduleSkip(entries.indexOf(entry), "「${entry.item.title}」暂无可播集，已跳过")
            return
        }
        // 续播点：历史按 lineId+episodeId 精确匹配，旧冒号 key 兜底
        val history = runCatching {
            withContext(Dispatchers.IO) {
                queryHistory(context, entry.item.ref.sourceId,
                    entry.item.ref.rawId)
            }
        }.getOrDefault(emptyList())
        val saved = history.firstOrNull { h ->
            val parts = h.key.split("\u001F")
            if (parts.size >= 4) parts[2] == ep.ref.lineId &&
                parts[3] == ep.ref.episodeId
            else h.key == "${entry.item.ref.sourceId}:" +
                "${entry.item.ref.rawId}:${ep.ref.episodeId}"
        }
        val resume = FeedPolicy.resumeMs(saved?.positionMs ?: 0L,
            saved?.durationMs ?: 0L)
        val outcome = resolveOutcome(context, entry.adapter,
            entry.item, ep)
        val index = entries.indexOf(entry)
        when (FeedPolicy.resolveDecision(outcome.stream != null,
            outcome.locked)) {
            FeedPolicy.ResolveDecision.PLAY -> {
                states[entry.key] = FeedPageState.Ready(
                    lines, lineIndex, epIndex, outcome.stream,
                    outcome.streams, 0, resume,
                    lockedEps = lockedEps)
                if (index == pagerState.currentPage) skipStreak = 0
            }
            FeedPolicy.ResolveDecision.SKIP_LOCKED -> {
                if (previous != null && !advanceOnLocked) {
                    // 选集手动点到锁定集：标记该集并恢复原集，
                    // 不整剧跳过、不播预览
                    states[entry.key] = previous.copy(
                        lockedEps = lockedEps + ep.ref.episodeId)
                    if (index == pagerState.currentPage) {
                        notice = "「${ep.name}」需会员/登录，已标记"
                    }
                } else {
                    states[entry.key] = FeedPageState.Locked(
                        "「${ep.name}」需会员/登录，已跳过")
                    scheduleSkip(index,
                        "「${entry.item.title} ${ep.name}」需会员/登录，已跳过")
                }
            }
            FeedPolicy.ResolveDecision.SKIP_FAILED -> {
                val msg = outcome.failureMessage ?: "取流失败"
                if (previous != null && !advanceOnLocked) {
                    states[entry.key] = previous
                    if (index == pagerState.currentPage) {
                        notice = "「${ep.name}」$msg"
                    }
                } else {
                    states[entry.key] = FeedPageState.Failed(msg)
                    scheduleSkip(index,
                        "「${entry.item.title}」$msg，已跳过下一条")
                }
            }
        }
    }

    fun ensureResolved(index: Int) {
        val entry = entries.getOrNull(index) ?: return
        if (stateOf(entry) !is FeedPageState.Idle) return
        if (resolveJobs[entry.key]?.isActive == true) return
        states[entry.key] = FeedPageState.Loading
        resolveJobs[entry.key] = scope.launch {
            try {
                // 详情快照秒开优先，AppCache 后台口径与详情页一致
                val snapshot = SnapshotStore.loadDetailAsync(context,
                    entry.item.ref.sourceId, entry.item.ref.rawId)
                val detail: Detail = snapshot?.detail
                    ?: AppCache.detail.getOrLoad(
                        AppCache.detailKey(entry.item.ref.sourceId,
                            entry.item.ref.rawId)) {
                        sourceCall(adapter = entry.adapter) {
                            entry.adapter.detail(entry.item.ref)
                        }
                    }
                if (snapshot == null) SnapshotStore.saveDetail(context, detail)
                val lines = detail.lines.filter { it.episodes.isNotEmpty() }
                if (lines.isEmpty()) {
                    states[entry.key] =
                        FeedPageState.Failed("该剧暂无可播集")
                    scheduleSkip(index, "「${entry.item.title}」暂无可播集，已跳过")
                    return@launch
                }
                // 续播集：历史最新集名/episodeId 命中优先，否则第一集
                val history = runCatching {
                    withContext(Dispatchers.IO) {
                        queryHistory(context, entry.item.ref.sourceId,
                            entry.item.ref.rawId)
                    }
                }.getOrDefault(emptyList())
                val latest = history.maxByOrNull { it.updatedAt }
                val latestEpId = latest?.key?.let { k ->
                    val parts = k.split("\u001F")
                    if (parts.size >= 4) parts[3]
                    else k.removePrefix(
                        "${entry.item.ref.sourceId}:${entry.item.ref.rawId}:")
                }
                var lineIndex = 0
                var epIndex = 0
                lines.forEachIndexed { li, line ->
                    val ei = line.episodes.indexOfFirst {
                        (latestEpId != null &&
                            it.ref.episodeId == latestEpId) ||
                            it.name == latest?.episodeName
                    }
                    if (ei >= 0) { lineIndex = li; epIndex = ei }
                }
                resolveEpisode(entry, lines, lineIndex, epIndex, emptySet())
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (stateOf(entry) is FeedPageState.Loading) {
                    states[entry.key] = FeedPageState.Idle
                }
                throw e
            } catch (e: Throwable) {
                states[entry.key] =
                    FeedPageState.Failed(e.message ?: "加载失败")
                scheduleSkip(index,
                    "「${entry.item.title}」加载失败，已跳过下一条")
            }
        }
    }

    fun playEpisodeAt(entry: FeedEntry, epIndex: Int,
                      advanceOnLocked: Boolean = false) {
        val before = stateOf(entry) as? FeedPageState.Ready ?: return
        if (epIndex !in before.episodes.indices) return
        captureSave(entry)
        // captureSave 已把当前进度写回状态，重读拿到最新续播点
        val ready = stateOf(entry) as? FeedPageState.Ready ?: before
        releasePlayer(entry.key, save = false)
        states[entry.key] = ready.copy(epIndex = epIndex,
            stream = null, switching = true, resumeMs = 0L)
        userPausedKey = null
        scope.launch {
            resolveEpisode(entry, ready.lines, ready.lineIndex, epIndex,
                ready.lockedEps, previous = ready,
                advanceOnLocked = advanceOnLocked)
        }
    }

    fun onEpisodeEnded(entry: FeedEntry) {
        val ready = stateOf(entry) as? FeedPageState.Ready ?: return
        val index = entries.indexOf(entry)
        if (index != pagerState.currentPage) return
        saveProgress(entry, ready,
            players[entry.key]?.exo?.duration?.coerceAtLeast(0) ?: 0L,
            players[entry.key]?.exo?.duration?.coerceAtLeast(0) ?: 0L)
        when (FeedPolicy.onEpisodeEnded(ready.epIndex,
            ready.episodes.size, index + 1 < entries.size)) {
            FeedPolicy.Advance.NEXT_EPISODE ->
                playEpisodeAt(entry, ready.epIndex + 1,
                    advanceOnLocked = true)
            FeedPolicy.Advance.NEXT_ITEM -> scope.launch {
                val kinds = entries.map { stateOf(it).kind() }
                val target = FeedPolicy.nextPlayableIndex(kinds, index + 1)
                if (target > index) pagerState.animateScrollToPage(target)
                else if (!exhausted) loadMore()
            }
            FeedPolicy.Advance.STAY_END -> {
                if (!exhausted) loadMore()
                notice = "已播完，下滑看下一部"
            }
        }
    }

    fun onPlayerError(entry: FeedEntry, message: String) {
        val ready = stateOf(entry) as? FeedPageState.Ready ?: return
        val index = entries.indexOf(entry)
        // 备用流优先（与详情恢复阶梯同序的简化版）：有未试备用流先切
        val nextStream = ready.streams.getOrNull(ready.streamIndex + 1)
        if (nextStream != null) {
            releasePlayer(entry.key, save = false)
            states[entry.key] = ready.copy(stream = nextStream,
                streamIndex = ready.streamIndex + 1)
            if (index == pagerState.currentPage) notice = "播放出错，切换备用流…"
            return
        }
        releasePlayer(entry.key, save = false)
        states[entry.key] = FeedPageState.Failed(message)
        scheduleSkip(index, "「${entry.item.title}」播放失败，已跳过下一条")
    }

    // ---- 窗口播放器池：串行 prepare、离开释放、切页停旧音频 ----
    fun createPlayer(entry: FeedEntry, ready: FeedPageState.Ready,
                     isCurrent: Boolean): FeedPlayer? {
        val stream = ready.stream ?: return null
        if (isDashUrl(stream.url) &&
            runCatching { Class.forName(
                "androidx.media3.exoplayer.dash.DashMediaSource\$Factory",
                false, context.classLoader) }.isFailure) {
            states[entry.key] = FeedPageState.Failed("DASH 流暂不支持")
            scheduleSkip(entries.indexOf(entry),
                "「${entry.item.title}」为 DASH 流，已跳过")
            return null
        }
        val exo = ExoPlayer.Builder(context.applicationContext).build()
        val holder = FeedPlayer(exo, stream.url)
        holder.onEnded = { onEpisodeEnded(entry) }
        holder.onError = { msg -> onPlayerError(entry, msg) }
        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                holder.firstFrame = true; playerTick++
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED &&
                    players[entry.key] === holder) holder.onEnded()
                playerTick++
            }
            override fun onPlayerError(
                error: androidx.media3.common.PlaybackException) {
                if (players[entry.key] === holder) {
                    holder.onError(error.message ?: "播放出错")
                }
            }
        })
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true)
        exo.setHandleAudioBecomingNoisy(true)
        runCatching { exo.setWakeMode(C.WAKE_MODE_NETWORK) }
        val mediaSource =
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                context.applicationContext)
                .setDataSourceFactory(
                    MediaCache.dataSourceFactory(context, stream.headers))
                .createMediaSource(mediaItemFor(stream.url,
                    stream.subtitles))
        MediaCache.cancelPreloadIfTarget(stream.url)
        exo.setMediaSource(mediaSource)
        if (ready.resumeMs > 5_000) exo.seekTo(ready.resumeMs)
        exo.setPlaybackSpeed(speed)
        // 邻近页只 prepare 不出声；当前页自动播（用户暂停除外）
        exo.volume = if (isCurrent) 1f else 0f
        exo.prepare()
        exo.playWhenReady = isCurrent && userPausedKey != entry.key && active
        players[entry.key] = holder
        playerTick++
        return holder
    }

    // 切页立即停旧页音频 + 落盘（防拖尾），新页恢复音量自动播
    LaunchedEffect(currentPage, entries.size) {
        userPausedKey = null
        epSheetKey = null
        entries.forEachIndexed { index, entry ->
            val holder = players[entry.key] ?: return@forEachIndexed
            if (index != currentPage) {
                captureSave(entry)
                runCatching {
                    holder.exo.pause(); holder.exo.volume = 0f
                    holder.exo.playWhenReady = false
                }
            } else if (active) {
                runCatching {
                    holder.exo.volume = 1f
                    holder.exo.playWhenReady = true
                }
            }
        }
        // 落到已标记锁定/失败页（邻近预取时已判定）：自动滑下一条
        when (val cur = currentEntry?.let { stateOf(it) }) {
            is FeedPageState.Locked -> scheduleSkip(currentPage, cur.message)
            is FeedPageState.Failed -> scheduleSkip(currentPage, cur.message)
            else -> Unit
        }
        // 窗口内提前 resolve（双预取第一重：地址预解析）
        FeedPolicy.preloadWindow(currentPage, entries.size, lowEnd)
            .sortedBy { kotlin.math.abs(it - currentPage) }
            .forEach { ensureResolved(it) }
        if (FeedPolicy.shouldLoadMore(currentPage, entries.size)) {
            loadMore()
        }
    }

    // 窗口播放器保留/释放 + 串行 prepare（防并发硬解冲突）
    val windowReadyKey = FeedPolicy.playerWindow(currentPage,
        entries.size, lowEnd).sorted().joinToString(";") { index ->
        val entry = entries.getOrNull(index)
        val ready = entry?.let { stateOf(it) as? FeedPageState.Ready }
        "${entry?.key}:${ready?.stream?.url}:${ready?.epIndex}"
    }
    LaunchedEffect(windowReadyKey, active, lowEnd) {
        if (!active) {
            // 被详情覆盖：全停（进详情前已释放，此处兜底防后台出声）
            players.values.forEach { holder ->
                runCatching {
                    holder.exo.pause(); holder.exo.volume = 0f
                }
            }
            return@LaunchedEffect
        }
        val keep = FeedPolicy.playerWindow(currentPage, entries.size, lowEnd)
            .mapNotNull { entries.getOrNull(it)?.key }.toSet()
        players.keys.toList()
            .filter { it !in keep }
            .forEach { releasePlayer(it) }
        prepareMutex.withLock {
            for (index in FeedPolicy.prepareOrder(currentPage,
                entries.size, lowEnd)) {
                val entry = entries.getOrNull(index) ?: continue
                val ready = stateOf(entry) as? FeedPageState.Ready
                    ?: continue
                val stream = ready.stream ?: continue
                val existing = players[entry.key]
                if (existing != null && existing.url == stream.url) {
                    // 已在池中：只同步音量/播放意图
                    runCatching {
                        existing.exo.volume =
                            if (index == currentPage) 1f else 0f
                        existing.exo.playWhenReady =
                            index == currentPage &&
                                userPausedKey != entry.key
                    }
                    continue
                }
                if (existing != null) releasePlayer(entry.key, save = false)
                createPlayer(entry, ready, index == currentPage)
                delay(120) // 串行启动间隔，硬解会话逐个建立
            }
        }
    }

    // 双预取第二重：DefaultPreloadManager 磁盘预缓存 +1/+2
    // （复用 NextEpisodePreloader；计量网络其内降级只预备清单）
    val nextStreamsKey = listOf(currentPage + 1, currentPage + 2)
        .joinToString(";") { index ->
            val entry = entries.getOrNull(index)
            val ready = entry?.let { stateOf(it) as? FeedPageState.Ready }
            ready?.stream?.url ?: ""
        }
    LaunchedEffect(nextStreamsKey, active) {
        if (!active || lowEnd) return@LaunchedEffect
        fun streamAt(index: Int): Stream? {
            val entry = entries.getOrNull(index) ?: return null
            return (stateOf(entry) as? FeedPageState.Ready)?.stream
        }
        val next = streamAt(currentPage + 1) ?: return@LaunchedEffect
        val handled = NextEpisodePreloader.start(context, currentPage,
            next, streamAt(currentPage + 2), resolveOnly = false)
        if (!handled) MediaCache.preload(context, next.url, next.headers)
    }

    // 当前页进度轮询：进度条 + 5 秒落盘
    LaunchedEffect(currentPage, playerTick, active) {
        var tick = 0
        while (active) {
            val entry = entries.getOrNull(currentPage)
            val holder = entry?.let { players[it.key] }
            if (holder != null) {
                positionMs = holder.exo.currentPosition.coerceAtLeast(0)
                durationMs = holder.exo.duration.coerceAtLeast(0)
                playingUi = holder.exo.isPlaying
                if (++tick % 10 == 0 && holder.exo.isPlaying) {
                    entry.let { captureSave(it) }
                }
            } else {
                playingUi = false
            }
            delay(500)
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_600)
            notice = null
        }
    }

    // 沉浸全屏：藏系统栏（状态栏融合），退出/离开恢复
    LaunchedEffect(immersive) {
        val act = activity ?: return@LaunchedEffect
        val controller = WindowInsetsControllerCompat(
            act.window, act.window.decorView)
        if (immersive) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controlsVisible = false
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            controlsVisible = true
        }
    }

    // 生命周期：退后台暂停落盘，回前台续播（不做息屏保活）。
    // 用 Application.ActivityLifecycleCallbacks 纯 Android API，
    // 不引入 lifecycle 新依赖（手动旧栈同样可用）。
    DisposableEffect(activity) {
        val app = activity?.application
        val callbacks = object :
            android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityPaused(act: Activity) {
                if (act !== activity) return
                currentEntry?.let { captureSave(it) }
                players.values.forEach {
                    runCatching { it.exo.pause() }
                }
            }
            override fun onActivityResumed(act: Activity) {
                if (act !== activity) return
                if (active && userPausedKey == null) {
                    currentEntry?.let { players[it.key] }
                        ?.exo?.let { exo ->
                            exo.volume = 1f; exo.playWhenReady = true
                        }
                }
            }
            override fun onActivityCreated(act: Activity,
                state: android.os.Bundle?) = Unit
            override fun onActivityStarted(act: Activity) = Unit
            override fun onActivityStopped(act: Activity) = Unit
            override fun onActivitySaveInstanceState(act: Activity,
                outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(act: Activity) = Unit
        }
        app?.registerActivityLifecycleCallbacks(callbacks)
        onDispose { app?.unregisterActivityLifecycleCallbacks(callbacks) }
    }

    DisposableEffect(Unit) {
        onDispose {
            resolveJobs.values.forEach { it.cancel() }
            releaseAllPlayers()
            MediaCache.cancelPreload()
            activity?.let { act ->
                WindowInsetsControllerCompat(act.window, act.window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    BackHandler {
        when {
            epSheetKey != null -> epSheetKey = null
            immersive -> immersive = false
            else -> onClose()
        }
    }

    fun togglePlay(entry: FeedEntry) {
        val holder = players[entry.key] ?: return
        if (holder.exo.playWhenReady) {
            holder.exo.pause()
            userPausedKey = entry.key
            captureSave(entry)
            notice = "已暂停"
        } else {
            if (holder.exo.playbackState == Player.STATE_ENDED) {
                holder.exo.seekTo(0)
            }
            holder.exo.volume = 1f
            holder.exo.play()
            userPausedKey = null
        }
        playingUi = holder.exo.isPlaying
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            initialLoading && entries.isEmpty() -> {
                Column(Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color(0xFFE8B34B))
                    Text("正在聚合${if (adultMode) "成人" else "普通"}模式剧目…",
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 14.dp))
                }
            }
            entries.isEmpty() -> {
                Column(Modifier.align(Alignment.Center)
                    .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(YueIcons.Movie, contentDescription = null,
                        tint = Color.White.copy(alpha = 0.5f),
                        modifier = Modifier.size(44.dp))
                    Text(loadError ?: "暂无可刷的剧",
                        color = Color.White, fontSize = 15.sp,
                        modifier = Modifier.padding(top = 14.dp))
                    Row(Modifier.padding(top = 18.dp)) {
                        Button(onClick = onClose) { Text("返回发现") }
                    }
                }
            }
            else -> {
                VerticalPager(
                    state = pagerState,
                    beyondViewportPageCount = if (lowEnd) 1 else 2,
                    key = { index -> entries[index].key },
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    val entry = entries[page]
                    FeedPage(
                        entry = entry,
                        state = stateOf(entry),
                        holder = players[entry.key],
                        isCurrent = page == currentPage,
                        controlsVisible = controlsVisible && !immersive,
                        playing = if (page == currentPage) playingUi
                            else false,
                        positionMs = if (page == currentPage) positionMs
                            else 0L,
                        durationMs = if (page == currentPage) durationMs
                            else 0L,
                        speed = speed,
                        favorited = favoriteFlags[entry.key]
                            ?: isFavorite(context, entry.item)
                                .also { favoriteFlags[entry.key] = it },
                        onToggleControls = {
                            controlsVisible = !controlsVisible
                        },
                        onDoubleTap = { togglePlay(entry) },
                        onLongPressStart = {
                            longPressing = true
                            players[entry.key]?.exo?.setPlaybackSpeed(3f)
                            notice = "3.0x"
                        },
                        onLongPressEnd = {
                            if (longPressing) {
                                longPressing = false
                                players[entry.key]?.exo
                                    ?.setPlaybackSpeed(speed)
                                if (notice == "3.0x") notice = null
                            }
                        },
                        onToggleFavorite = {
                            val ready = stateOf(entry)
                                as? FeedPageState.Ready
                            favoriteFlags[entry.key] = toggleFavorite(
                                context, entry.item,
                                ready?.episodes?.size ?: 0, adultMode)
                        },
                        onOpenEpisodes = { epSheetKey = entry.key },
                        onOpenDetail = {
                            // 进详情前释放刷剧池，防与详情播放器
                            // 双硬解/双音频；返回后窗口效应重建
                            captureSave(entry)
                            releaseAllPlayers()
                            MediaCache.cancelPreload()
                            onOpenDetail(entry.adapter, entry.item)
                        },
                        onTogglePlay = { togglePlay(entry) },
                        onCycleSpeed = {
                            speed = when (speed) {
                                1f -> 1.25f; 1.25f -> 1.5f
                                1.5f -> 2f; else -> 1f
                            }
                            players.values.forEach {
                                it.exo.setPlaybackSpeed(speed)
                            }
                            notice = "${speed}x"
                        },
                        onSeek = { target ->
                            players[entry.key]?.exo?.seekTo(target)
                            positionMs = target
                            captureSave(entry)
                        },
                        onRetry = {
                            states[entry.key] = FeedPageState.Idle
                            skipStreak = 0
                            ensureResolved(page)
                        },
                    )
                }
            }
        }

        // 顶栏：返回 + 刷剧 + 当前源（玻璃胶囊，安全区内）
        if (!immersive) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 14.dp, end = 14.dp, top = 10.dp)
                    .fillMaxWidth()) {
                FeedGlassIcon(YueIcons.ArrowBack, "返回") { onClose() }
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text("刷剧", color = Color.White, fontSize = 17.sp,
                        fontWeight = FontWeight.Bold)
                    currentEntry?.let {
                        Text(it.adapter.manifest.name,
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 11.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                if (loadingMore) {
                    CircularProgressIndicator(
                        color = Color(0xFFE8B34B),
                        modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                }
                FeedGlassIcon(YueIcons.Fullscreen, "沉浸全屏") {
                    immersive = true
                }
            }
        }

        // 轻提示（锁定跳过/失败滑下一条/倍速等）
        notice?.let { text ->
            Text(text, color = Color.White, fontSize = 13.sp,
                modifier = Modifier.align(Alignment.TopCenter)
                    .statusBarsPadding().padding(top = 64.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .border(1.dp, Color.White.copy(alpha = 0.18f),
                        RoundedCornerShape(999.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp))
        }

        // 选集 sheet（当前剧集列表，锁定集标记不可点播预览）
        epSheetKey?.let { key ->
            val entry = entries.firstOrNull { it.key == key }
            val ready = entry?.let { stateOf(it) as? FeedPageState.Ready }
            if (entry != null && ready != null) {
                FeedEpisodeSheet(
                    title = entry.item.title,
                    ready = ready,
                    onPick = { epIndex ->
                        epSheetKey = null
                        if (epIndex != ready.epIndex) {
                            playEpisodeAt(entry, epIndex)
                        }
                    },
                    onClose = { epSheetKey = null },
                )
            }
        }
    }
}

/** 玻璃圆钮（顶栏/操作列共用，液态玻璃口径与播放器覆盖层一致）。 */
@Composable
internal fun FeedGlassIcon(icon: ImageVector, label: String,
                           onClick: () -> Unit) {
    Box(contentAlignment = Alignment.Center,
        modifier = Modifier.size(38.dp).clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.38f))
            .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
            .clickable { onClick() }) {
        Icon(icon, contentDescription = label, tint = Color.White,
            modifier = Modifier.size(19.dp))
    }
}

private fun fmtFeedTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0) / 1000).toInt()
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}

/**
 * 单页：封面占位防黑闪（首帧前封面全屏，首帧后隐藏）+
 * PlayerView 全屏填充 + 手势层（单击切控制栏、双击暂停/
 * 续播、长按 3 倍速松手复位，沿用现有手势规范）+ 右侧操作
 * 列（收藏/选集/详情）+ 底部标题/集名/进度条/暂停/倍速。
 * 非当前页不挂手势与控制层，只出封面/预备画面。
 */
@Composable
internal fun FeedPage(
    entry: FeedEntry,
    state: FeedPageState,
    holder: FeedPlayer?,
    isCurrent: Boolean,
    controlsVisible: Boolean,
    playing: Boolean,
    positionMs: Long,
    durationMs: Long,
    speed: Float,
    favorited: Boolean,
    onToggleControls: () -> Unit,
    onDoubleTap: () -> Unit,
    onLongPressStart: () -> Unit,
    onLongPressEnd: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenEpisodes: () -> Unit,
    onOpenDetail: () -> Unit,
    onTogglePlay: () -> Unit,
    onCycleSpeed: () -> Unit,
    onSeek: (Long) -> Unit,
    onRetry: () -> Unit,
) {
    val ready = state as? FeedPageState.Ready
    var scrubMs by remember(entry.key, ready?.epIndex) {
        mutableStateOf<Long?>(null)
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // 封面占位：首帧到达前全屏封面，防切页黑闪
        if (holder == null || !holder.firstFrame) {
            CoverImage(entry.item.coverUrl, entry.item.title,
                entry.adapter.manifest.baseUrls.firstOrNull() ?: "",
                Modifier.fillMaxSize().progressiveBlurBottom(),
                contentScale = ContentScale.Crop, tier = CoverTier.FULL)
            Box(Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.25f)))
        }
        if (holder != null) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = holder.exo
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        setShutterBackgroundColor(
                            android.graphics.Color.TRANSPARENT)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT)
                    }
                },
                update = { view ->
                    if (view.player !== holder.exo) {
                        view.player = holder.exo
                    }
                    view.useController = false
                },
                onRelease = { view -> view.player = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
        // 底部渐变压暗，保证标题/进度可读
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .height(220.dp)
            .background(Brush.verticalGradient(
                listOf(Color.Transparent,
                    Color.Black.copy(alpha = 0.72f)))))

        if (isCurrent) {
            // 手势层：单击控制栏 / 双击暂停续播 / 长按 3x
            Box(Modifier.fillMaxSize().pointerInput(entry.key) {
                detectTapGestures(
                    onTap = { onToggleControls() },
                    onDoubleTap = { onDoubleTap() },
                    onLongPress = { onLongPressStart() },
                    onPress = {
                        try { tryAwaitRelease() }
                        finally { onLongPressEnd() }
                    },
                )
            })
        }

        // 状态层：加载/锁定/失败标记（锁定不播预览，明确标注）
        when (state) {
            FeedPageState.Loading, FeedPageState.Idle -> {
                if (isCurrent) {
                    Column(Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            color = Color(0xFFE8B34B))
                        Text("正在取流…",
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 12.dp))
                    }
                }
            }
            is FeedPageState.Locked -> {
                if (isCurrent) {
                    Column(Modifier.align(Alignment.Center)
                        .padding(horizontal = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(YueIcons.Lock, contentDescription = null,
                            tint = Color(0xFFE8B34B),
                            modifier = Modifier.size(36.dp))
                        Text(state.message, color = Color.White,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(top = 12.dp))
                        Text("已标记跳过，不播放预览",
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
            is FeedPageState.Failed -> {
                if (isCurrent) {
                    Column(Modifier.align(Alignment.Center)
                        .padding(horizontal = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(YueIcons.Warning, contentDescription = null,
                            tint = Color(0xFFE8B34B),
                            modifier = Modifier.size(36.dp))
                        Text(state.message, color = Color.White,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(top = 12.dp))
                        OutlinedButton(onClick = onRetry,
                            modifier = Modifier.padding(top = 14.dp)) {
                            Text("重试本条", color = Color.White)
                        }
                    }
                }
            }
            is FeedPageState.Ready -> {
                if (isCurrent && state.switching) {
                    CircularProgressIndicator(color = Color(0xFFE8B34B),
                        modifier = Modifier.align(Alignment.Center))
                }
                // 暂停中央大播放钮（与详情播放器同式）
                if (isCurrent && !playing && holder?.firstFrame == true &&
                    !state.switching) {
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.align(Alignment.Center)
                            .size(70.dp).clip(CircleShape)
                            .background(Color(0xFFE8B34B)
                                .copy(alpha = 0.94f))
                            .clickable { onTogglePlay() }) {
                        Icon(YueIcons.PlayArrow, contentDescription = "播放",
                            tint = Color(0xFF221A08),
                            modifier = Modifier.size(36.dp))
                    }
                }
            }
        }

        if (isCurrent && controlsVisible) {
            // 右侧操作列：收藏 / 选集 / 详情
            Column(horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier.align(Alignment.CenterEnd)
                    .padding(end = 14.dp)) {
                FeedAction(
                    if (favorited) YueIcons.Favorite
                    else YueIcons.FavoriteBorder,
                    if (favorited) "已收藏" else "收藏",
                    tint = if (favorited) Color(0xFFE8B34B)
                        else Color.White,
                    onClick = onToggleFavorite)
                FeedAction(YueIcons.List, "选集",
                    onClick = onOpenEpisodes)
                FeedAction(YueIcons.Info, "详情",
                    onClick = onOpenDetail)
            }

            // 底部信息 + 进度/暂停/倍速（安全区内）
            Column(Modifier.align(Alignment.BottomStart)
                .fillMaxWidth().navigationBarsPadding()
                .padding(start = 16.dp, end = 84.dp, bottom = 14.dp)) {
                Text(entry.item.title +
                    if (entry.sourceCount > 1)
                        "  ·  ${entry.sourceCount}源" else "",
                    color = Color.White,
                    fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val epLabel = ready?.episode?.name?.let { name ->
                    val total = ready.episodes.size
                    if (total > 0) "$name · 共 $total 集" else name
                } ?: entry.item.subtitle
                epLabel?.takeIf { it.isNotBlank() }?.let {
                    Text(it, color = Color.White.copy(alpha = 0.75f),
                        fontSize = 12.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                        .padding(top = 6.dp)) {
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.size(36.dp)
                            .clickable { onTogglePlay() }) {
                        Icon(if (playing) YueIcons.Pause
                            else YueIcons.PlayArrow,
                            contentDescription =
                                if (playing) "暂停" else "播放",
                            tint = Color.White,
                            modifier = Modifier.size(24.dp))
                    }
                    Text(fmtFeedTime(scrubMs ?: positionMs),
                        color = Color.White, fontSize = 12.sp)
                    Slider(
                        value = (scrubMs ?: positionMs).toFloat()
                            .coerceIn(0f,
                                durationMs.toFloat().coerceAtLeast(1f)),
                        onValueChange = { scrubMs = it.toLong() },
                        onValueChangeFinished = {
                            scrubMs?.let { onSeek(it) }
                            scrubMs = null
                        },
                        valueRange = 0f..
                            durationMs.toFloat().coerceAtLeast(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = Color(0xFFE8B34B),
                            activeTrackColor = Color(0xFFE8B34B),
                            inactiveTrackColor =
                                Color.White.copy(alpha = 0.3f)),
                        modifier = Modifier.weight(1f)
                            .padding(horizontal = 8.dp))
                    Text(fmtFeedTime(durationMs), color = Color.White,
                        fontSize = 12.sp)
                    Spacer(Modifier.width(10.dp))
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.clip(RoundedCornerShape(999.dp))
                            .background(Color.Black.copy(alpha = 0.38f))
                            .border(1.dp, Color.White.copy(alpha = 0.2f),
                                RoundedCornerShape(999.dp))
                            .clickable { onCycleSpeed() }
                            .padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Text("${speed}x", color = Color.White,
                            fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedAction(icon: ImageVector, label: String,
                       tint: Color = Color.White,
                       onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onClick() }) {
        Box(contentAlignment = Alignment.Center,
            modifier = Modifier.size(48.dp).clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.38f))
                .border(1.dp, Color.White.copy(alpha = 0.2f),
                    CircleShape)) {
            Icon(icon, contentDescription = label, tint = tint,
                modifier = Modifier.size(23.dp))
        }
        Text(label, color = Color.White, fontSize = 11.sp,
            modifier = Modifier.padding(top = 5.dp))
    }
}

/** 选集 sheet：集名网格，当前集金色，锁定集带锁标记。 */
@Composable
internal fun FeedEpisodeSheet(
    title: String,
    ready: FeedPageState.Ready,
    onPick: (Int) -> Unit,
    onClose: () -> Unit,
) {
    Box(Modifier.fillMaxSize()
        .background(Color.Black.copy(alpha = 0.45f))
        .clickable { onClose() }) {
        Column(Modifier.align(Alignment.BottomCenter)
            .fillMaxWidth().fillMaxHeight(0.55f)
            .navigationBarsPadding()
            .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
            .glassSurface(RoundedCornerShape(26.dp),
                container = Color(0xFF22232E).copy(alpha = 0.94f),
                borderColor = Color.White.copy(alpha = 0.2f))
            .clickable(interactionSource = remember {
                androidx.compose.foundation.interaction
                    .MutableInteractionSource()
            }, indication = null) {}
            .padding(start = 16.dp, end = 16.dp, top = 14.dp,
                bottom = 16.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally)
                .size(width = 42.dp, height = 5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color.White.copy(alpha = 0.35f)))
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 12.dp, bottom = 10.dp)) {
                Text("选集 · $title", color = Color.White,
                    fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                FeedGlassIcon(YueIcons.Close, "关闭选集") { onClose() }
            }
            LazyVerticalGrid(columns = GridCells.Adaptive(76.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)) {
                items(ready.episodes.indices.toList(),
                    key = { ready.episodes[it].ref.episodeId + "|" + it }) { index ->
                    val ep = ready.episodes[index]
                    val selected = index == ready.epIndex
                    val locked = ep.ref.episodeId in ready.lockedEps
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected)
                                Color(0xFFE8B34B)
                            else Color.White.copy(alpha = 0.08f))
                            .border(1.dp, if (selected) Color.Transparent
                                else Color.White.copy(alpha = 0.16f),
                                RoundedCornerShape(14.dp))
                            .clickable { onPick(index) }
                            .padding(horizontal = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (locked) {
                                Icon(YueIcons.Lock,
                                    contentDescription = "需会员/登录",
                                    tint = if (selected)
                                        Color(0xFF221A08)
                                    else Color(0xFFE8B34B),
                                    modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(3.dp))
                            }
                            Text(ep.name,
                                color = if (selected) Color(0xFF221A08)
                                    else Color.White,
                                fontSize = 13.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (selected)
                                    FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
            }
            Text("锁定集只标记不播放预览；点选锁定集将提示并跳过",
                color = Color.White.copy(alpha = 0.55f), fontSize = 11.sp,
                modifier = Modifier.padding(top = 10.dp))
        }
    }
}
