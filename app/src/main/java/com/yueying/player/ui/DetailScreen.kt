package com.yueying.player.ui

/** 详情/播放合一页（猫爪式）：顶部内嵌播放器，下方信息/选集/演职员；
 * 取流/恢复/手势/续播逻辑在 EmbeddedPlaySession 与 PlayerScreen 内不变。 */

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import com.yueying.player.ui.icons.YueIcons
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.AliasStore
import com.yueying.player.data.AppCache
import com.yueying.player.data.CrashLog
import com.yueying.player.data.CrossSource
import com.yueying.player.data.SnapshotStore
import com.yueying.player.data.sortedBySourceHealth
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.dedupedItems
import com.yueying.player.data.source.looksLikeChallenge
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.ui.CoverTier
import com.yueying.player.ui.Perf
import com.yueying.player.ui.Diagnostics
import com.yueying.player.ui.ResolveOutcome
import com.yueying.player.ui.appScope
import com.yueying.player.ui.resolveOutcome
import com.yueying.player.ui.loadReaderProgress
import com.yueying.player.ui.sourceCall
import com.yueying.player.ui.splitReaderChapters
import com.yueying.player.ui.SharedPlayer
import com.yueying.player.PipState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

@Composable
internal fun DetailScreen(visibleAdapters: List<SourceAdapter>, adapter: SourceAdapter, item: Item,
    adultMode: Boolean, onBack: () -> Unit = {},
    onSwitch: (SourceAdapter, Item) -> Unit) {
    // 按条目键控：换源找回切条目时不残留上一条的详情/正文
    var detail by remember(item.ref) { mutableStateOf<Detail?>(null) }
    // 详情加载打点（批次A）：进详情->detail 首次就绪（快照秒开亦计，
    // 口径见 docs/PERF_BASELINE.md）；换源切换的完成点也在此落账
    val detailMarkAt = remember(item.ref) {
        android.os.SystemClock.elapsedRealtime() }
    var detailRecorded by remember(item.ref) { mutableStateOf(false) }
    LaunchedEffect(detail) {
        if (detail != null && !detailRecorded) {
            detailRecorded = true
            Perf.recordEvent("详情加载",
                android.os.SystemClock.elapsedRealtime() - detailMarkAt,
                adapter.manifest.name)
            Perf.onSourceContentReady("详情就绪")
        }
    }
    var error by remember(item.ref) { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var resolving by remember(item.ref) { mutableStateOf(false) }
    var notice by remember(item.ref) { mutableStateOf<String?>(null) }
    var blocks by remember(item.ref) { mutableStateOf<List<ContentBlock>>(emptyList()) }
    var galleryIndex by remember(item.ref) { mutableStateOf<Int?>(null) }
    // 小说阅读 / 图文混排（设计稿 16-18 屏）
    var readerOpen by remember(item.ref) { mutableStateOf(false) }
    var readerToc by remember(item.ref) { mutableStateOf(false) }
    var articleLoading by remember(item.ref) { mutableStateOf(false) }
    var articleError by remember(item.ref) { mutableStateOf<String?>(null) }
    var savingImageIdx by remember(item.ref) { mutableStateOf<Int?>(null) }
    var savingAll by remember(item.ref) { mutableStateOf<Int?>(null) }
    var detailRetryNonce by remember(item.ref) { mutableStateOf(0) } // 详情重试清缓存重拉（P2-10）
    // 章节由 article() 的 Heading 切分；章名兜底详情剧集名（见 splitReaderChapters）
    val episodeNames = detail?.lines?.maxByOrNull { it.episodes.size }
        ?.episodes?.map { it.name } ?: emptyList()
    val (introBlocks, readerChapters) = remember(blocks, episodeNames) {
        splitReaderChapters(blocks, episodeNames)
    }
    val articleImages = blocks.filterIsInstance<ContentBlock.Image>()
    // 每块对应的图序（-1 为非图），供「i / N」与图集定位，重复 URL 也不串位
    val blockImageIndex = remember(blocks) {
        var n = 0
        blocks.map { if (it is ContentBlock.Image) n++ else -1 }
    }
    // 小说判定收紧（P2-28）：启发式只对图文型条目生效，视频条目带 Heading
    // 正文不误判为小说而藏起图文
    val isNovel = item.ref.rawId.startsWith("novel:") ||
        (item.type == ContentType.ARTICLE && readerChapters.size >= 2 &&
            articleImages.isEmpty() && blocks.none { it is ContentBlock.Video })
    // 选集四态：已看进度（episodeId->0..1）、锁定集、当前集
    var watched by remember(item.ref) { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var latestEpName by remember(item.ref) { mutableStateOf<String?>(null) }
    var latestEpId by remember(item.ref) { mutableStateOf<String?>(null) }
    var lockedEps by remember(item.ref) { mutableStateOf<Set<String>>(emptySet()) }
    var currentEpId by remember(item.ref) { mutableStateOf<String?>(null) }
    var resolvingEpId by remember(item.ref) { mutableStateOf<String?>(null) }
    // 合一页播放状态：非空即顶部内嵌播放器在播，切集/切线/恢复只换此状态
    var playState by remember(item.ref) { mutableStateOf<Screen.Play?>(null) }
    var fullscreen by remember(item.ref) { mutableStateOf(false) }
    var showCross by remember(item.ref) { mutableStateOf(false) }
    var historyLoaded by remember(item.ref) { mutableStateOf(false) }
    var autoTried by remember(item.ref) { mutableStateOf(false) }
    var descExpanded by remember(item.ref) { mutableStateOf(false) }
    var selectedLineIdx by remember(item.ref) { mutableStateOf(0) }
    var lineTouched by remember(item.ref) { mutableStateOf(false) }
    var epPage by remember(item.ref) { mutableStateOf(0) }
    var epPageTouched by remember(item.ref) { mutableStateOf(false) }
    LaunchedEffect(item.ref) {
        runCatchingCancellable {
            AppDatabase.get(context).historyDao().observeAll()
                .collect {
                    val mine = withContext(Dispatchers.IO) {
                        queryHistory(context, item.ref.sourceId, item.ref.rawId) }
                    watched = mine.associate { h ->
                        // 新 key：sourceId␟rawId␟lineId␟episodeId（␟=\u001F），
                        // 按 lineId+episodeId 键控防不同线路同集互覆（P2-20）；
                        // 旧冒号 key 剥已知前缀 source:item: 取 episodeId，
                        // episodeId 含冒号（MacCMS URL）也能匹配（P2-8）
                        val parts = h.key.split("\u001F")
                        val watchKey = if (parts.size >= 4)
                            "${parts[2]}\u001F${parts[3]}"
                        else h.key.removePrefix(
                            "${item.ref.sourceId}:${item.ref.rawId}:")
                        watchKey to
                            if (h.durationMs > 0) (h.positionMs.toFloat() / h.durationMs).coerceIn(0f, 1f) else 0f
                    }
                    val latest = mine.maxByOrNull { it.updatedAt }
                    latestEpName = latest?.episodeName
                    // 续播按 episodeId 匹配（P3-8）：同名集不取错第一条
                    historyLoaded = true
                    latestEpId = latest?.key?.let { k ->
                        val parts = k.split("\u001F")
                        if (parts.size >= 4) parts[3]
                        else k.removePrefix("${item.ref.sourceId}:${item.ref.rawId}:")
                    }
                }
        }.onFailure { historyLoaded = true }
    }
    val scope = rememberCoroutineScope()
    // 导航协程世代（P1-27）：不按 item.ref 键控，换源切条目时旧选集/换源搜索
    // 协程被取消且迟到结果作废，不把用户拽去旧剧播放页
    var navGen by remember { mutableStateOf(0) }
    var navJob by remember { mutableStateOf<Job?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    fun playEpisode(lines: List<PlayLine>, lineIndex: Int, ep: Episode,
                    auto: Boolean = false) {
        if (!adapter.manifest.has(Capability.PLAY)) return // P1-15 无播放能力不取流
        if (resolving) return // 同步守卫，极快双击不双发（P2-25）
        // 标签细分（批次A）：自动起播/合一页选集切集/首次点播，
        // 切集归切集聚合（Perf.Session.isSwitch），余归起播
        Perf.markIntent(when {
            auto -> "自动起播"
            playState != null -> "切集"
            else -> "点播"
        }) // 起播计时含取流（P0-5）
        navJob?.cancel()
        val gen = ++navGen
        resolving = true; resolvingEpId = ep.ref.episodeId; notice = null
        navJob = scope.launch {
            val outcome = resolveOutcome(context, adapter, item, ep)
            if (gen != navGen) return@launch // 已换源/新选集，迟到结果丢弃
            resolving = false; resolvingEpId = null
            when {
                outcome.stream != null -> {
                    currentEpId = ep.ref.episodeId
                    // 导航用列表位置而非 ep.index：部分源 index=seq-1，
                    // 集号缺口时下一集/标题/历史全错位（P2-20）
                    val position = lines.getOrNull(lineIndex)?.episodes
                        ?.indexOfFirst {
                            it.ref.lineId == ep.ref.lineId &&
                                it.ref.episodeId == ep.ref.episodeId
                        }?.takeIf { it >= 0 }
                        ?: ep.index.coerceIn(0,
                            (lines.getOrNull(lineIndex)?.episodes?.lastIndex ?: 0)
                                .coerceAtLeast(0))
                    val stream = outcome.stream!!
                    playState = Screen.Play(adapter, item,
                        lines[lineIndex].episodes, position,
                        stream.url, stream.headers, lines, lineIndex,
                        outcome.streams, 0,
                        visibleIds = visibleAdapters.map { it.manifest.id },
                        adultMode = adultMode, subtitles = stream.subtitles)
                }
                outcome.locked -> {
                    lockedEps = lockedEps + ep.ref.episodeId
                    notice = "「${ep.name}」需会员/登录，无法播放"
                }
                else -> notice = outcome.failureMessage
                    ?.let { "「${ep.name}」$it" }
                    ?: "「${ep.name}」取流失败，请重试"
            }
        }
    }
    LaunchedEffect(item.ref, detailRetryNonce) {
        CrashLog.breadcrumb("详情", adapter.manifest.id)
        navGen++; navJob?.cancel(); searchJob?.cancel()
        // 无小窗：切到其他剧释放旧实例；同剧从播放页返回则暂停保留（进度已落盘），
        // 防详情页后台出声、按 Home 误进 PiP（P0-5）
        val owner = "${item.ref.sourceId}:${item.ref.rawId}"
        if (SharedPlayer.ownerKey != null && SharedPlayer.ownerKey != owner) SharedPlayer.release()
        else if (SharedPlayer.ownerKey == owner && playState == null)
            SharedPlayer.pause()
        // 详情/剧集本地快照秒加载：先渲染落盘快照，后台增量刷新比对哈希，
        // 有变化才换 UI 并回写快照，无变化不重组；刷新失败保留快照不报错页
        val cacheKey = AppCache.detailKey(item.ref.sourceId, item.ref.rawId)
        val snapshot = if (detailRetryNonce == 0) {
            SnapshotStore.loadDetailAsync(context, item.ref.sourceId, item.ref.rawId)
        } else null // 手动重试绕过快照，强制拉新
        if (snapshot != null && detail == null) {
            detail = snapshot.detail
            // 回填为已过期条目：getOrLoad 仍走后台刷新，失败时 stale 兜底快照
            AppCache.detail.put(cacheKey, snapshot.detail,
                System.currentTimeMillis() - 1)
        }
        // P1-15：无 DETAIL 能力不拉详情（纯图文源只走下方 article）
        runCatchingCancellable {
            if (!adapter.manifest.has(Capability.DETAIL)) null
            else AppCache.detail.getOrLoad(cacheKey) { sourceCall(adapter = adapter) { adapter.detail(item.ref) } }
        }.onSuccess { d ->
            if (d == null) return@onSuccess
            val freshHash = SnapshotStore.detailHash(d)
            if (snapshot == null || freshHash != snapshot.hash) {
                detail = d // 增量变化才刷新 UI
                SnapshotStore.saveDetail(context, d)
            } else if (System.currentTimeMillis() - snapshot.savedAt > 60 * 60_000L) {
                SnapshotStore.saveDetail(context, d) // 无变化只续期快照时间
            }
            val total = d.lines.maxOfOrNull { it.episodes.size } ?: 0
            // onSuccess 内 DB 写失败只丢进度回写，不打崩详情/恢复启动
            if (total > 0) runCatching {
                updateFavoriteProgress(context, item, total = total,
                    confirmLatest = true, adult = adultMode)
            }
        }
            .onFailure {
                // 有快照兜底只提示不进错误页；无快照才报错（双 null 不无限转圈 P2-10）
                if (detail == null) error = it.message ?: "未知错误"
                else notice = "刷新失败，已显示本地快照"
            }
        if (Capability.ARTICLE in adapter.manifest.capabilities) {
            articleLoading = true
            runCatchingCancellable {
                AppCache.article.getOrLoad(cacheKey) { sourceCall(adapter = adapter) { adapter.article(item.ref) } }
            }.onSuccess { blocks = it }
                .onFailure { articleError = it.message ?: "未知错误" }
            articleLoading = false
        }
    }
    // 合一页自动起播（猫爪式）：详情+历史就绪后自动播续播集/第一集，
    // 只试一次；锁定/取流失败停在封面舞台并提示，手动选集可重试
    LaunchedEffect(item.ref, detail, historyLoaded) {
        if (autoTried || playState != null || detail == null || !historyLoaded)
            return@LaunchedEffect
        if (item.type != ContentType.VIDEO ||
            !adapter.manifest.has(Capability.PLAY)) return@LaunchedEffect
        val lines = detail!!.lines.filter { it.episodes.isNotEmpty() }
        if (lines.isEmpty()) return@LaunchedEffect
        autoTried = true
        val target = lines.firstNotNullOfOrNull { line ->
            (line.episodes.firstOrNull {
                latestEpId != null && it.ref.episodeId == latestEpId }
                ?: line.episodes.firstOrNull { it.name == latestEpName })
                ?.let { line to it }
        } ?: (lines.first() to lines.first().episodes.first())
        playEpisode(detail!!.lines, detail!!.lines.indexOf(target.first),
            target.second, auto = true)
    }
    // 详情失败且自动兜底开：自动展开跨源面板找回（M 批 #15，原行为保留）
    LaunchedEffect(item.ref, error) {
        if (error != null && detail == null &&
            withContext(Dispatchers.IO) { AliasStore.autoRecover(context) })
            showCross = true
    }
    var favorited by remember(item.ref) { mutableStateOf(isFavorite(context, item)) }
    LaunchedEffect(readerChapters.isEmpty()) {
        if (readerChapters.isEmpty()) readerOpen = false
    }
    val detailListState = remember(item.ref) { LazyListState() }
    // 进全屏滚到顶部让播放器占满；PiP 时只渲染播放器
    LaunchedEffect(fullscreen) {
        if (fullscreen) detailListState.scrollToItem(0)
    }
    if (PipState.inPip) {
        playState?.let { ps ->
            EmbeddedPlaySession(ps, Modifier.fillMaxSize(),
                onFullscreenChanged = { fullscreen = it }) { next ->
                if (next is Screen.Play) playState = next
            }
        }
        return
    }
    val referer = adapter.manifest.baseUrls.firstOrNull() ?: ""
    fun retryDetail() {
        // 清缓存重拉（P2-10）
        val k = AppCache.detailKey(item.ref.sourceId, item.ref.rawId)
        AppCache.detail.invalidate(k); AppCache.article.invalidate(k)
        error = null; articleError = null; detailRetryNonce++
    }
    LazyColumn(state = detailListState,
        modifier = Modifier.fillMaxSize().yueBackground().yueSafePadding(),
        // 设计稿 screen 内边距 14；底部留白避开手势条，末行选集/按钮不贴边
        // 大屏兜底（批次B）：正文最大宽 960 居中（全屏播放除外，
        // 舞台占满窗口）；背景 yueBackground 仍全屏延伸
        contentPadding = if (fullscreen) PaddingValues(0.dp)
            else PaddingValues(
                start = yueContentSidePadding(),
                end = yueContentSidePadding(),
                top = 8.dp, bottom = 24.dp)) {
        if (!fullscreen) item(key = "detail-header") {
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 4.dp)) {
            // 可见返回按钮（P2-16），不只靠系统返回；离开合一页先暂停
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.size(36.dp).clickable {
                    SharedPlayer.pause(); onBack() }) {
                Icon(YueIcons.ArrowBack, contentDescription = "返回",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(24.dp))
            }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(if (item.type == ContentType.ARTICLE) "图文详情"
                    else item.title,
                    fontSize = 19.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.type == ContentType.VIDEO) Text(
                    listOfNotNull(adapter.manifest.name,
                        item.subtitle?.takeIf { it.isNotBlank() })
                        .distinct().joinToString(" | "),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // 跨源搜索（截图右上胶囊）：同模式可见源找回同名剧
            if (item.type == ContentType.VIDEO) OutlinedButton(
                shape = RoundedCornerShape(999.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.onSurface
                        .copy(alpha = 0.06f),
                    contentColor = MaterialTheme.colorScheme.onSurface),
                border = BorderStroke(1.dp,
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)),
                onClick = { showCross = !showCross }) {
                Text("跨源搜索", fontSize = 13.sp)
            }
            // 图文/小说收藏在顶栏；视频收藏在信息区爱心（截图式）
            if (item.type != ContentType.VIDEO) OutlinedButton(
                shape = RoundedCornerShape(999.dp),
                contentPadding = PaddingValues(horizontal = 13.dp, vertical = 7.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                    contentColor = MaterialTheme.colorScheme.onSurface),
                border = BorderStroke(1.dp,
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)),
                onClick = { favorited = toggleFavorite(context, item,
                detail?.lines?.maxOfOrNull { it.episodes.size } ?: 0, adultMode) }) {
                Icon(if (favorited) YueIcons.Favorite else YueIcons.FavoriteBorder,
                    contentDescription = if (favorited) "已收藏" else "收藏",
                    modifier = Modifier.size(18.dp),
                    tint = if (favorited) MaterialTheme.colorScheme.primary
                           else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (favorited) " 已收藏" else " 收藏")
            }
        }
        }
        if (showCross && !fullscreen) item(key = "detail-cross") {
            CrossSourcePanel(visibleAdapters, adapter, item, adultMode,
                autoRecover = error != null, errorText = error,
                onRetryDetail = { retryDetail() },
                onSwitch = { a, i -> showCross = false; onSwitch(a, i) })
        }
        when {
            error != null && detail == null && blocks.isEmpty() -> item(key = "detail-error") {
            Column(Modifier.padding(top = 16.dp)) {
                Text("详情加载失败：$error")
                Row(Modifier.padding(top = 8.dp)) {
                    OutlinedButton(onClick = { retryDetail() }) { Text("重试") }
                    Button(onClick = { showCross = true },
                        modifier = Modifier.padding(start = 8.dp)) {
                        Text("换源找回")
                    }
                }
            }
            }
            detail == null && blocks.isEmpty() -> item(key = "detail-loading") {
                CircularProgressIndicator(Modifier.padding(top = 24.dp))
            }
            else -> {
                item(key = "detail-main") { Column {
                // 详情失败但正文已到：错误横幅+重试，正文独立展示不被吞（P2-10）
                if (error != null) Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 12.dp)) {
                    Text("详情加载失败：$error",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { retryDetail() }) { Text("重试") }
                }
                if (detail == null && error == null) Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 12.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("详情加载中…", style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 10.dp))
                }
                notice?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp))
                }
                // 继续播放：有历史时一键续播最近集；无历史播第一集
                val continueEp = detail?.lines?.firstNotNullOfOrNull { line ->
                    (line.episodes.firstOrNull {
                        latestEpId != null && it.ref.episodeId == latestEpId }
                        ?: line.episodes.firstOrNull { it.name == latestEpName })
                        ?.let { line to it }
                }
                // P1-15：无 PLAY 能力时无播放目标（小窗不可点、继续播放行隐藏）
                val playTarget = if (!adapter.manifest.has(Capability.PLAY)) null
                    else continueEp ?: detail?.lines
                    ?.firstOrNull { it.episodes.isNotEmpty() }
                    ?.let { it to it.episodes.first() }
                if (item.type == ContentType.VIDEO) {
                    // 顶部内嵌播放器（截图式）：已取流直接播；未起播/失败时
                    // 封面舞台点按播放（自动起播失败的兜底入口）
                    val ps = playState
                    if (ps != null) {
                        EmbeddedPlaySession(ps,
                            Modifier.fillMaxWidth().padding(top = 6.dp),
                            onFullscreenChanged = { fullscreen = it }) { next ->
                            if (next is Screen.Play) {
                                playState = next
                                currentEpId =
                                    next.episodes.getOrNull(next.index)
                                        ?.ref?.episodeId
                            }
                        }
                    } else {
                        val heroProgress = playTarget?.second?.let { ep ->
                            watched["${ep.ref.lineId}\u001F${ep.ref.episodeId}"]
                                ?: watched[ep.ref.episodeId] }
                        Box(Modifier.fillMaxWidth().padding(top = 6.dp)
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(18.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant
                                .copy(alpha = 0.5f))
                            .clickable(enabled = playTarget != null && !resolving) {
                                val (line, ep) = playTarget!!
                                detail?.let { d ->
                                    playEpisode(d.lines, d.lines.indexOf(line), ep) }
                            }) {
                            CoverImage(detail?.item?.coverUrl ?: item.coverUrl,
                                item.title, referer,
                                Modifier.fillMaxSize().progressiveBlurBottom(),
                                tier = CoverTier.HERO)
                            Box(Modifier.matchParentSize().background(
                                Brush.verticalGradient(listOf(
                                    Color.Black.copy(alpha = 0.10f),
                                    Color.Black.copy(alpha = 0.35f)))))
                            Box(contentAlignment = Alignment.Center,
                                modifier = Modifier.align(Alignment.Center)
                                    .size(58.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f))) {
                                if (resolving) CircularProgressIndicator(
                                    Modifier.size(24.dp), strokeWidth = 2.dp,
                                    color = Color.White)
                                else Icon(YueIcons.PlayArrow,
                                    contentDescription = "播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp))
                            }
                            if (heroProgress != null && heroProgress > 0f) {
                                Box(Modifier.align(Alignment.BottomStart)
                                    .padding(horizontal = 14.dp, vertical = 12.dp)
                                    .fillMaxWidth().height(4.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color.White.copy(alpha = 0.25f))) {
                                    Box(Modifier
                                        .fillMaxWidth(heroProgress.coerceIn(0f, 1f))
                                        .fillMaxHeight()
                                        .background(Color(0xFFFF7A1A)))
                                }
                            }
                        }
                    }
                    if (!fullscreen) {
                    // 信息区（截图式）：封面 + 标题/年份地区/更新徽标/简介展开，
                    // 右侧爱心收藏
                    val totalEps = detail?.lines?.maxOfOrNull { it.episodes.size } ?: 0
                    Row(Modifier.fillMaxWidth().padding(top = 18.dp)) {
                        CoverImage(detail?.item?.coverUrl ?: item.coverUrl,
                            item.title, referer,
                            Modifier.size(width = 92.dp, height = 128.dp)
                                .clip(RoundedCornerShape(14.dp)),
                            tier = CoverTier.POSTER)
                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                            Text(item.title, fontSize = 20.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val meta = listOfNotNull(
                                item.subtitle?.takeIf { it.isNotBlank() },
                                adapter.manifest.name)
                                .distinct().joinToString(" · ")
                            if (meta.isNotBlank()) Text(meta, fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (totalEps > 0) Text("更新至第${totalEps}集",
                                fontSize = 12.sp, color = Color(0xFFFF7A1A),
                                modifier = Modifier.padding(top = 8.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFFFF7A1A).copy(alpha = 0.16f))
                                    .padding(horizontal = 8.dp, vertical = 3.dp))
                            detail?.description?.takeIf { it.isNotBlank() }?.let { desc ->
                                Text(desc, fontSize = 13.sp, lineHeight = 19.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = if (descExpanded) Int.MAX_VALUE else 3,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 10.dp))
                                Text(if (descExpanded) "收起" else "展开",
                                    fontSize = 13.sp, color = Color(0xFFFF7A1A),
                                    modifier = Modifier.padding(top = 4.dp)
                                        .clickable { descExpanded = !descExpanded })
                            }
                        }
                        Box(contentAlignment = Alignment.Center,
                            modifier = Modifier.size(44.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .border(1.dp,
                                    MaterialTheme.colorScheme.onSurface
                                        .copy(alpha = 0.16f),
                                    androidx.compose.foundation.shape.CircleShape)
                                .clickable {
                                    favorited = toggleFavorite(context, item,
                                        totalEps, adultMode) }) {
                            Icon(if (favorited) YueIcons.Favorite
                                else YueIcons.FavoriteBorder,
                                contentDescription = if (favorited) "已收藏" else "收藏",
                                tint = if (favorited) Color(0xFFFF7A1A)
                                    else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(22.dp))
                        }
                    }
                    // 选集（截图式）：标题+共N集、右侧线路下拉、分页 20/页、
                    // 五列网格；当前播放集橙底
                    val lines = detail?.lines.orEmpty()
                    if (lines.isNotEmpty()) {
                        // 线路跟随当前播放（用户手动选线后不再抢）
                        LaunchedEffect(playState?.lineIndex) {
                            if (!lineTouched) playState?.let {
                                selectedLineIdx = it.lineIndex }
                        }
                        val lineIndex = selectedLineIdx
                            .coerceIn(0, lines.lastIndex)
                        val line = lines[lineIndex]
                        val pageSize = 20
                        val pageCount = (line.episodes.size + pageSize - 1) /
                            pageSize
                        // 分页默认定位当前/续播集所在页（手动翻页后不抢）
                        LaunchedEffect(currentEpId, latestEpName, lineIndex) {
                            if (!epPageTouched) {
                                val idx = line.episodes.indexOfFirst {
                                    it.ref.episodeId == currentEpId ||
                                        it.name == latestEpName }
                                if (idx >= 0) epPage = idx / pageSize
                            }
                        }
                        val page = epPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 22.dp)) {
                            Text("选集", fontSize = 18.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                            Text(" 共 ${line.episodes.size} 集", fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Box(Modifier.weight(1f))
                            var lineMenuOpen by remember(item.ref) {
                                mutableStateOf(false) }
                            Box {
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(MaterialTheme.colorScheme
                                            .onSurface.copy(alpha = 0.07f))
                                        .clickable(enabled = lines.size > 1) {
                                            lineMenuOpen = true }
                                        .padding(horizontal = 14.dp, vertical = 8.dp)) {
                                    Text("线路 ", fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant)
                                    Text(line.name, fontSize = 13.sp,
                                        fontWeight = androidx.compose.ui.text
                                            .font.FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    if (lines.size > 1) Icon(YueIcons.ExpandMore,
                                        contentDescription = "选择线路",
                                        modifier = Modifier.size(18.dp))
                                }
                                DropdownMenu(expanded = lineMenuOpen,
                                    onDismissRequest = { lineMenuOpen = false },
                                    properties = yuePopupProperties()) {
                                    lines.forEachIndexed { i, l ->
                                        DropdownMenuItem(
                                            text = { Text(l.name) },
                                            onClick = {
                                                lineMenuOpen = false
                                                lineTouched = true
                                                selectedLineIdx = i
                                                epPage = 0; epPageTouched = false
                                                // 正在播：同集切到新线路续播
                                                val curName = playState?.episodes
                                                    ?.getOrNull(playState!!.index)?.name
                                                val target = l.episodes
                                                    .firstOrNull { it.name == curName }
                                                if (playState != null && target != null)
                                                    playEpisode(lines, i, target)
                                            })
                                    }
                                }
                            }
                        }
                        if (pageCount > 1) Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 12.dp)) {
                            Text("第 ${page + 1} / $pageCount 页 · " +
                                "${page * pageSize + 1}-${minOf(
                                    (page + 1) * pageSize, line.episodes.size)} 集",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Box(Modifier.weight(1f))
                            Box(contentAlignment = Alignment.Center,
                                modifier = Modifier.size(38.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(MaterialTheme.colorScheme.onSurface
                                        .copy(alpha = if (page > 0) 0.10f else 0.04f))
                                    .clickable(enabled = page > 0) {
                                        epPage = page - 1; epPageTouched = true }) {
                                Icon(YueIcons.ChevronRight,
                                    contentDescription = "上一页",
                                    modifier = Modifier.size(20.dp)
                                        .alpha(if (page > 0) 1f else 0.3f)
                                        .rotate(180f))
                            }
                            Box(contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(start = 10.dp).size(38.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(MaterialTheme.colorScheme.onSurface
                                        .copy(alpha = if (page < pageCount - 1)
                                            0.10f else 0.04f))
                                    .clickable(enabled = page < pageCount - 1) {
                                        epPage = page + 1; epPageTouched = true }) {
                                Icon(YueIcons.ChevronRight,
                                    contentDescription = "下一页",
                                    modifier = Modifier.size(20.dp)
                                        .alpha(if (page < pageCount - 1) 1f else 0.3f))
                            }
                        }
                        val shownEps = line.episodes
                            .drop(page * pageSize).take(pageSize)
                        shownEps.chunked(5).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(top = 10.dp)) {
                                row.forEach { ep: Episode ->
                                    val isCurrent =
                                        ep.ref.episodeId == currentEpId ||
                                        (currentEpId == null &&
                                            ep.name == latestEpName)
                                    val progress = watched[
                                        "${ep.ref.lineId}\u001F${ep.ref.episodeId}"]
                                        ?: watched[ep.ref.episodeId]
                                    val isLocked = ep.ref.episodeId in lockedEps
                                    Box(Modifier.weight(1f).height(46.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(when {
                                            isCurrent -> Color(0xFFFF7A1A)
                                            else -> MaterialTheme.colorScheme
                                                .onSurface.copy(alpha = 0.07f)
                                        })
                                        .clickable(enabled = !resolving) {
                                            if (isLocked) {
                                                notice = "「${ep.name}」需会员/登录，无法播放"
                                            } else detail?.let {
                                                playEpisode(it.lines, lineIndex, ep) }
                                        },
                                        contentAlignment = Alignment.Center) {
                                        if (resolvingEpId == ep.ref.episodeId) {
                                            CircularProgressIndicator(
                                                Modifier.size(18.dp),
                                                strokeWidth = 2.dp)
                                        } else {
                                            Text(ep.name, maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = when {
                                                    isCurrent -> Color.White
                                                    isLocked -> MaterialTheme
                                                        .colorScheme.onSurface
                                                        .copy(alpha = 0.4f)
                                                    progress != null -> MaterialTheme
                                                        .colorScheme.onSurfaceVariant
                                                    else -> MaterialTheme
                                                        .colorScheme.onSurface
                                                },
                                                modifier = Modifier
                                                    .padding(horizontal = 4.dp))
                                        }
                                        when {
                                            isLocked -> Icon(YueIcons.Lock,
                                                contentDescription = "锁定",
                                                modifier = Modifier.size(14.dp)
                                                    .align(Alignment.TopEnd)
                                                    .padding(2.dp))
                                            progress != null && !isCurrent ->
                                                Icon(YueIcons.Check,
                                                    contentDescription = "已看",
                                                    tint = MaterialTheme
                                                        .colorScheme.tertiary,
                                                    modifier = Modifier.size(14.dp)
                                                        .align(Alignment.TopEnd)
                                                        .padding(2.dp))
                                        }
                                        if (progress != null && progress > 0f &&
                                            !isCurrent) {
                                            Box(Modifier.align(Alignment.BottomStart)
                                                .fillMaxWidth(
                                                    progress.coerceIn(0f, 1f))
                                                .height(2.dp)
                                                .background(if (progress > 0.9f)
                                                    MaterialTheme.colorScheme.tertiary
                                                    else Color(0xFFFF7A1A)))
                                        }
                                    }
                                }
                                repeat(5 - row.size) { Box(Modifier.weight(1f)) }
                            }
                        }
                    }
                    // 演职员：仅当简介含导演/演员信息时展示（无数据不编造）
                    val credits = remember(detail?.description) {
                        parseCredits(detail?.description) }
                    if (credits.isNotEmpty()) {
                        Text("演职员", fontSize = 15.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            modifier = Modifier.padding(top = 22.dp))
                        credits.forEach { (role, names) ->
                            Text("$role · $names", fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                    }
                } else {
                    detail?.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 2.dp,
                                end = 2.dp))
                    }
                }
                if (blocks.isNotEmpty() && isNovel) {
                    // 小说入口卡（设计稿 16 屏）：进度提示 + 继续阅读/目录，正文进阅读页按章排版
                    val savedProgress = remember(item.ref, readerOpen) {
                        loadReaderProgress(context, item.ref.sourceId, item.ref.rawId)
                    }
                    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)
                        .glassSurface(RoundedCornerShape(26.dp))
                        .padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("小说阅读", style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f))
                            Text("共 ${readerChapters.size} 章",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        introBlocks.filterIsInstance<ContentBlock.Paragraph>()
                            .firstOrNull()?.let {
                                Text(it.text, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(vertical = 8.dp))
                            }
                        Text(
                            if (savedProgress != null)
                                "✓ 上次读到第${savedProgress.chapter + 1}章 ${savedProgress.percent}% · " +
                                    "${savedProgress.chapterTitle}，打开自动续读"
                            else "滚动即自动保存进度，下次打开自动续读",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(vertical = 4.dp))
                        // .prog 阅读进度条（有存档才显）
                        savedProgress?.let { sp ->
                            Box(Modifier.fillMaxWidth()
                                .padding(top = 4.dp, bottom = 2.dp)
                                .height(5.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(MaterialTheme.colorScheme.onSurface
                                    .copy(alpha = 0.18f))) {
                                Box(Modifier.fillMaxHeight()
                                    .fillMaxWidth(sp.percent.coerceIn(0, 100)
                                        / 100f)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(MaterialTheme.colorScheme
                                        .primary))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 10.dp)) {
                            Button(onClick = { readerToc = false; readerOpen = true },
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier.weight(1f).height(48.dp)) {
                                Text(if (savedProgress != null)
                                    "继续阅读 · 第${savedProgress.chapter + 1}章" else "开始阅读")
                            }
                            OutlinedButton(onClick = { readerToc = true; readerOpen = true },
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier.height(48.dp)) { Text("目录") }
                        }
                    }
                } else if (blocks.isNotEmpty()) {
                    // 图文混排详情（设计稿 18 屏）：dt 大标题 + cs 元信息，混排正文在下方
                    // 独立 items 中按原文顺序渲染；打开图集/保存全部在正文末尾 btnrow
                    if (item.type == ContentType.ARTICLE) {
                        Text(item.title, fontSize = 20.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            modifier = Modifier.padding(top = 16.dp, start = 2.dp, end = 2.dp))
                        Text(listOfNotNull(adapter.manifest.name, "图文",
                            if (articleImages.isNotEmpty())
                                "${articleImages.size} 张图" else null)
                            .joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                top = 4.dp, bottom = 8.dp, start = 2.dp, end = 2.dp))
                    } else {
                        Text("图文正文" + if (articleImages.isNotEmpty())
                            " · ${articleImages.size} 张图" else "",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 14.dp, bottom = 8.dp, start = 2.dp))
                    }
                } else if (item.type == ContentType.ARTICLE ||
                    item.ref.rawId.startsWith("novel:")) {
                    // 纯图文/小说条目才提示正文状态；短剧条目 article() 本就拒绝，不误报
                    when {
                        articleLoading -> Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 16.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("正文加载中…", style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(start = 10.dp))
                        }
                        articleError != null -> Column(Modifier.padding(vertical = 16.dp)) {
                            Text("正文加载失败：$articleError",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium)
                            OutlinedButton(onClick = { retryDetail() },
                                modifier = Modifier.padding(top = 8.dp)) { Text("重试") }
                        }
                    }
                }
                } }
                if (blocks.isNotEmpty() && !isNovel) {
                    itemsIndexed(blocks, key = { bi, _ -> "block-$bi" }) { bi, block ->
                        when (block) {
                            is ContentBlock.Heading -> Text(block.text,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
                            is ContentBlock.Paragraph -> Text(block.text.trim(),
                                fontSize = 15.sp, lineHeight = 27.75.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Justify,
                                modifier = Modifier.padding(vertical = 6.dp))
                            is ContentBlock.Image -> {
                                val idx = blockImageIndex[bi]
                                // 真实宽高比展示（加载后校准，上限钳制），不固定 3:4 裁切（P2-28）
                                var imgAspect by remember(block.url) {
                                    mutableStateOf(0.75f) }
                                Box(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                    CoverImage(block.url, item.title, referer,
                                        Modifier.fillMaxWidth()
                                            .aspectRatio(imgAspect.coerceIn(0.4f, 2f))
                                            .clip(RoundedCornerShape(20.dp))
                                            .clickable { galleryIndex = idx },
                                        onIntrinsicAspect = { imgAspect = it },
                                        tier = CoverTier.ARTICLE)
                                    Row(verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.align(Alignment.BottomCenter)
                                            .fillMaxWidth().padding(12.dp)) {
                                        Text("${idx + 1} / ${articleImages.size}",
                                            color = Color.White, fontSize = 12.sp,
                                            modifier = Modifier.clip(RoundedCornerShape(999.dp))
                                                .background(Color.Black.copy(alpha = 0.45f))
                                                .border(1.dp, Color.White.copy(alpha = 0.25f),
                                                    RoundedCornerShape(999.dp))
                                                .padding(horizontal = 12.dp, vertical = 6.dp))
                                        Box(Modifier.weight(1f))
                                        Text(if (savingImageIdx == idx) "保存中…" else "保存图片",
                                            color = Color.White, fontSize = 12.sp,
                                            modifier = Modifier.clip(RoundedCornerShape(999.dp))
                                                .background(Color.Black.copy(alpha = 0.45f))
                                                .border(1.dp, Color.White.copy(alpha = 0.25f),
                                                    RoundedCornerShape(999.dp))
                                                .clickable(enabled = savingImageIdx == null &&
                                                    savingAll == null) {
                                                    // 同步置位+捕获目标 URL+独立 scope（P2-25）：
                                                    // 双击不重复存，离开页面不取消
                                                    savingImageIdx = idx
                                                    val targetUrl = block.url
                                                    appScope.launch {
                                                        val err = saveGalleryImage(
                                                            context, targetUrl, referer)
                                                        savingImageIdx = null
                                                        android.widget.Toast.makeText(context,
                                                            if (err == null) "已保存到相册 Pictures/YueYing"
                                                            else "保存失败：$err",
                                                            android.widget.Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                                .padding(horizontal = 12.dp, vertical = 6.dp))
                                    }
                                }
                            }
                            is ContentBlock.Video -> Column(Modifier.padding(vertical = 4.dp)) {
                                // 海报可点：播第一条线路第一集（或续播集），无选集给提示（P2-28）
                                Box(Modifier.fillMaxWidth().clickable {
                                    val lines = detail?.lines.orEmpty()
                                    val ep = lines.firstNotNullOfOrNull { line ->
                                        line.episodes.firstOrNull { it.name == latestEpName }
                                            ?.let { line to it } }
                                        ?: lines.firstOrNull()?.episodes?.firstOrNull()
                                            ?.let { lines.first() to it }
                                    if (ep != null) playEpisode(
                                        lines, lines.indexOf(ep.first), ep.second)
                                    else notice = "该视频暂无可播放选集"
                                }) {
                                    block.poster?.let { poster ->
                                        CoverImage(poster, item.title, referer,
                                            Modifier.fillMaxWidth().aspectRatio(1.78f)
                                                .clip(RoundedCornerShape(20.dp)),
                                            tier = CoverTier.HERO)
                                    }
                                    Icon(YueIcons.PlayArrow, contentDescription = "播放",
                                        tint = Color.White,
                                        modifier = Modifier.size(44.dp)
                                            .align(Alignment.Center)
                                            .clip(androidx.compose.foundation.shape.CircleShape)
                                            .background(Color.Black.copy(alpha = 0.45f))
                                            .padding(8.dp))
                                }
                                Text("视频（点海报播放）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp, start = 2.dp))
                            }
                        }
                    }
                    // 正文末尾 btnrow（18 屏）：金色打开图集 + 玻璃保存全部
                    if (articleImages.isNotEmpty()) item(key = "article-actions") {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(vertical = 14.dp)) {
                            Button(onClick = { galleryIndex = 0 },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 18.dp, vertical = 11.dp),
                                modifier = Modifier.weight(1f).height(46.dp)) {
                                Text("打开图集")
                            }
                            OutlinedButton(
                                enabled = savingAll == null && savingImageIdx == null,
                                onClick = {
                                    savingAll = 0 // 同步置位防双击双存（P2-25）
                                    val targets = articleImages.map { it.url }
                                    appScope.launch {
                                        var ok = 0
                                        val failed = mutableListOf<Int>()
                                        targets.forEachIndexed { i, url ->
                                            savingAll = i
                                            if (saveGalleryImage(context, url, referer) == null) ok++
                                            else failed += i + 1
                                        }
                                        savingAll = null
                                        android.widget.Toast.makeText(context,
                                            "已保存 $ok/${targets.size} 张到相册 Pictures/YueYing" +
                                                if (failed.isEmpty()) ""
                                                else "，失败第 ${failed.take(10).joinToString("、")} 张",
                                            android.widget.Toast.LENGTH_LONG).show()
                                    }
                                },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(
                                    horizontal = 18.dp, vertical = 11.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = MaterialTheme.colorScheme.onSurface
                                        .copy(alpha = 0.06f),
                                    contentColor = MaterialTheme.colorScheme.onSurface),
                                border = BorderStroke(1.dp,
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)),
                                modifier = Modifier.weight(1f).height(46.dp)) {
                                Text(savingAll?.let {
                                    "保存中 ${it + 1}/${articleImages.size}" }
                                    ?: "保存全部图片")
                            }
                        }
                    }
                }
            }
        }
    }
    galleryIndex?.let { start ->
        val images = blocks.filterIsInstance<ContentBlock.Image>().map { it.url }
        if (images.isNotEmpty()) ImageGallery(
            images = images, startIndex = start, title = item.title,
            referer = adapter.manifest.baseUrls.firstOrNull() ?: "",
            onClose = { galleryIndex = null })
    }
    if (readerOpen && readerChapters.isNotEmpty()) NovelReader(
        adapter = adapter, item = item, intro = introBlocks,
        chapters = readerChapters, startWithToc = readerToc,
        onClose = { readerOpen = false })
}

/**
 * 跨源搜索面板（截图右上「跨源搜索」展开）：只搜同模式可见源，
 * 多变体查询+打分排序+别名记忆+切源进度迁移（M 批 #15）；
 * autoRecover 时自动搜索且高置信（>=90）直接切源（详情失败兜底）。
 */
@Composable
private fun CrossSourcePanel(visibleAdapters: List<SourceAdapter>,
    adapter: SourceAdapter, item: Item, adultMode: Boolean,
    autoRecover: Boolean, errorText: String? = null,
    onRetryDetail: () -> Unit,
    onSwitch: (SourceAdapter, Item) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var searching by remember(item.ref) { mutableStateOf(false) }
    var found by remember(item.ref) {
        mutableStateOf<List<Pair<SourceAdapter, CrossSource.Candidate>>>(
            emptyList()) }
    var searchDone by remember(item.ref) { mutableStateOf(0) }
    var searchTotal by remember(item.ref) { mutableStateOf(0) }
    var showChallenge by remember(item.ref) { mutableStateOf(false) }
    var gen by remember(item.ref) { mutableStateOf(0) }
    var job by remember(item.ref) { mutableStateOf<Job?>(null) }
    // works 同作品其他源（阶段3）：本地库即时给出，不发网络请求；
    // 成员过可见集 SQL 过滤，绝不跨模式
    var workMembers by remember(item.ref) {
        mutableStateOf<List<Pair<SourceAdapter, Item>>>(emptyList()) }
    LaunchedEffect(item.ref) {
        val members = runCatchingCancellable {
            withContext(Dispatchers.IO) {
                com.yueying.player.data.catalog.CatalogStore
                    .open(context).workGroupsFor(
                        listOf(item.ref.sourceId to item.ref.rawId),
                        adultMode,
                        visibleAdapters.map { it.manifest.id }.toSet())
                    .values.firstOrNull().orEmpty()
            }
        }.getOrDefault(emptyList())
        val health = Diagnostics.healthSnapshot()
        val nowMs = System.currentTimeMillis()
        workMembers = members
            .filter { it.sourceId != item.ref.sourceId ||
                it.rawId != item.ref.rawId }
            .sortedByDescending {
                health[it.sourceId]?.score(nowMs) ?: 70 }
            .mapNotNull { m ->
                visibleAdapters.firstOrNull {
                    it.manifest.id == m.sourceId }
                    ?.let { it to m.toItem() }
            }
    }
    fun runCrossSearch(auto: Boolean) {
        if (searching) return
        searching = true; found = emptyList(); searchDone = 0
        val targets = visibleAdapters
            .filter { it.manifest.id != adapter.manifest.id }
            .sortedBySourceHealth(Diagnostics.healthSnapshot()) {
                it.manifest.id }
        searchTotal = targets.count { it.manifest.has(Capability.SEARCH) }
        job?.cancel()
        val g = ++gen
        job = scope.launch {
            val searchStartAt = android.os.SystemClock.elapsedRealtime()
            val results = searchCrossSource(
                context, adultMode, item.title, targets) { d, total ->
                if (g == gen) { searchDone = d; searchTotal = total }
            }
            if (g != gen) return@launch
            Perf.recordEvent("换源搜索",
                android.os.SystemClock.elapsedRealtime() - searchStartAt,
                "${results.size} 候选")
            found = results; searching = false
            val top = results.firstOrNull()
            if (auto && top != null && top.second.score >= 90) {
                confirmCrossSourceSwitch(context, adultMode, item,
                    top.first, top.second.item)
                if (g == gen) {
                    Perf.markSourceSwitch(top.first.manifest.name)
                    onSwitch(top.first, top.second.item)
                }
            }
        }
    }
    LaunchedEffect(item.ref) { if (autoRecover) runCrossSearch(auto = true) }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)
        .glassSurface(RoundedCornerShape(20.dp)).padding(14.dp)) {
        if (workMembers.isNotEmpty()) {
            Text("同作品其他源（本地库 · ${workMembers.size + 1} 源）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            workMembers.forEach { (a, member) ->
                Text("${a.manifest.name} · ${member.title}" +
                    (member.subtitle?.let { " · $it" } ?: ""),
                    modifier = Modifier.fillMaxWidth().clickable {
                        scope.launch {
                            confirmCrossSourceSwitch(context, adultMode,
                                item, a, member)
                            Perf.markSourceSwitch(a.manifest.name)
                            onSwitch(a, member)
                        }
                    }.padding(vertical = 10.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(enabled = !searching,
                onClick = { runCrossSearch(auto = false) }) {
                Text(if (searching) "跨源搜索中 $searchDone/$searchTotal 源…"
                    else "搜索其他源")
            }
            // 验证码/挑战手动验证（M 批 #17）
            if (adapter.looksLikeChallenge(
                    errorText?.let { IllegalStateException(it) })) {
                OutlinedButton(onClick = { showChallenge = true },
                    modifier = Modifier.padding(start = 8.dp)) {
                    Text("手动验证")
                }
            }
        }
        if (showChallenge) {
            ChallengeVerifyDialog(adapter,
                onDone = { ok ->
                    showChallenge = false
                    if (ok) onRetryDetail()
                },
                onDismiss = { showChallenge = false })
        }
        found.forEach { (a, candidate) ->
            Text("${a.manifest.name} · ${candidate.item.title}" +
                "（匹配 ${candidate.score}）",
                modifier = Modifier.fillMaxWidth().clickable {
                    scope.launch {
                        confirmCrossSourceSwitch(context, adultMode,
                            item, a, candidate.item)
                        Perf.markSourceSwitch(a.manifest.name)
                        onSwitch(a, candidate.item)
                    }
                }.padding(vertical = 10.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!searching && searchTotal > 0 && found.isEmpty()) {
            Text("其他源未找到同名内容",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp))
        }
    }
}

/** 从简介解析演职员（导演/演员/主演行）；无此信息返回空，不编造。 */
private fun parseCredits(description: String?): List<Pair<String, String>> {
    if (description.isNullOrBlank()) return emptyList()
    val roles = listOf("导演", "演员", "主演", "编剧")
    return description.lines().mapNotNull { line ->
        val trimmed = line.trim()
        roles.firstOrNull { trimmed.startsWith(it) }?.let { role ->
            val names = trimmed.removePrefix(role)
                .trimStart('：', ':', ' ', '·')
                .takeIf { it.isNotBlank() && it.length <= 80 }
            names?.let { role to it }
        }
    }.distinctBy { it.first }
}
