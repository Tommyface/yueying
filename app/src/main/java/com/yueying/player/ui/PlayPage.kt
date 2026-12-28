package com.yueying.player.ui

/** 内嵌播放会话（详情/播放合一）：取流后组装 PlayerScreen、历史落盘、
 * 切集/切流/恢复/预取逻辑不变；导航回调只更新详情页内播放状态，不再跳页。 */

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import com.yueying.player.ui.icons.YueIcons
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.PrefetchGate
import com.yueying.player.data.ProgressWriter
import com.yueying.player.data.RecoveryBudget
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.ui.MediaCache
import com.yueying.player.ui.Perf
import com.yueying.player.ui.PlayerScreen
import com.yueying.player.ui.ResolveOutcome
import com.yueying.player.ui.resolveOutcome
import com.yueying.player.ui.SharedPlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.yueying.player.PipState

@Composable
internal fun EmbeddedPlaySession(s: Screen.Play,
    modifier: Modifier = Modifier,
    onFullscreenChanged: (Boolean) -> Unit = {},
    onNavigate: (Screen) -> Unit) {
    val context = LocalContext.current
    val dao = remember { AppDatabase.get(context).historyDao() }
    val scope = rememberCoroutineScope()
    val episode = s.episodes.getOrNull(s.index)
    // 历史 key 含 lineId 且用 \u001F 分隔：不同线路同 episodeId 不互覆，
    // episodeId/rawId 含冒号（MacCMS URL）不串位（P2-20）
    val key = listOf(s.item.ref.sourceId, s.item.ref.rawId,
        episode?.ref?.lineId ?: "", episode?.ref?.episodeId ?: "")
        .joinToString("\u001F")
    val legacyKey = "${s.item.ref.sourceId}:${s.item.ref.rawId}:${episode?.ref?.episodeId}"
    // 状态键绑集身份（集名，跨线路一致）而非下标：换线路同集不重置恢复预算
    // 防乒乓死循环；手动切到同下标不同集则预算/续播重置（P0-7）
    val epIdentity = episode?.name?.takeIf { it.isNotBlank() }
        ?: episode?.ref?.episodeId ?: s.index.toString()
    val stateKey = "${s.item.ref.sourceId}:${s.item.ref.rawId}:$epIdentity"
    var resumeMs by remember(stateKey) { mutableStateOf(0L) }
    var ready by remember(stateKey) { mutableStateOf(false) }
    var notice by remember(stateKey) { mutableStateOf<String?>(null) }
    var switching by remember(stateKey) { mutableStateOf(false) }
    // 下一集预取：(目标集标识, 预取时刻, 结果)，过期/失败不复用（P1-19）
    var prefetched by remember(stateKey) {
        mutableStateOf<Triple<String, Long, ResolveOutcome>?>(null)
    }
    // 播放恢复预算（每集重置）：备用流（逐个）→备用线路（逐个）→重新取址，
    // 退避 1/3/6 秒，全部试完后停（P1-20）
    var recovering by remember(stateKey) { mutableStateOf(false) }
    // 恢复预算状态机（候选顺序/退避/记账在 RecoveryBudget，单测覆盖 P1-17）
    val recoveryBudget = remember(stateKey) { RecoveryBudget() }
    var recoveryJob by remember(stateKey) { mutableStateOf<Job?>(null) }
    var navJob by remember(stateKey) { mutableStateOf<Job?>(null) }
    var navGen by remember(stateKey) { mutableStateOf(0) }
    var nextBusy by remember(stateKey) { mutableStateOf(false) } // 下一集防重入（P2-25）
    var lastNextAt by remember { mutableStateOf(0L) } // 跨集保留，防双击跳两集
    var lastStreamSwitchAt by remember { mutableStateOf(0L) } // 切流 chip 防连点
    var watchedSynced by remember(stateKey) { mutableStateOf(false) } // 收藏已看同步（P2-7）
    var lastSavedPos by remember(stateKey) { mutableStateOf(0L) }
    var lastSavedDur by remember(stateKey) { mutableStateOf(0L) }
    LaunchedEffect(stateKey) {
        // 新 key 查不到时退回旧冒号 key，升级后续播点不丢（P2-20）
        val saved = dao.get(key) ?: dao.get(legacyKey)
        val pos = saved?.positionMs ?: 0L
        val dur = saved?.durationMs ?: 0L
        lastSavedPos = pos; lastSavedDur = dur
        // 续播钳制：接近片尾/占比过高从 0 开始，防重进即跳下一集（P1-18）
        resumeMs = if (dur > 0 && (pos > dur - 10_000 || pos > dur * 95 / 100)) 0L else pos
        ready = true
    }
    // 预取门控（S 批 PrefetchGate，评审 #8）：不再固定 delay 6 秒，
    // 等当前集 READY 播放中、无再缓冲、已缓冲领先 ≥12 秒且非计量
    // 网络才预取，弱网不与当前集抢带宽；临近片尾只预解析地址不
    // 预载分片；计量网络/等待超时放弃，切集按需取流。
    // 切线路/切集（lineIndex/index 变）清旧预取重跑（P1-19）
    LaunchedEffect(stateKey, s.lineIndex, s.index) {
        prefetched = null
        // 换集/换线路后旧预载目标作废，取消在途预载/预缓存
        // （P0-6/批次B；已落盘分片保留，新会话按新距离重排）
        MediaCache.cancelPreload()
        val next = s.episodes.getOrNull(s.index + 1) ?: return@LaunchedEffect
        val cm = context.applicationContext
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager
        var waitedMs = 0L
        var decision = PrefetchGate.Decision.WAIT
        while (decision == PrefetchGate.Decision.WAIT) {
            delay(1_000); waitedMs += 1_000
            val snap = SharedPlayer.playbackSnapshot()
            decision = PrefetchGate.decide(
                isPlaying = snap.isPlaying,
                buffering = snap.buffering,
                bufferedAheadMs = snap.bufferedAheadMs,
                remainingMs = snap.remainingMs,
                metered = cm?.isActiveNetworkMetered == true,
                waitedMs = waitedMs)
        }
        if (decision == PrefetchGate.Decision.GIVE_UP) return@LaunchedEffect
        val outcome = resolveOutcome(context, s.adapter, s.item, next)
        prefetched = Triple(
            "${next.ref.lineId}:${next.ref.episodeId}:${next.name}",
            System.currentTimeMillis(), outcome)
        // 双预取后半（P0-6 + 批次B）：DefaultPreloadManager
        // 磁盘预缓存 N+1 前 3 秒；完整预取档再顺带预解析 N+2
        // 并预缓存其清单+首片（串行在 N+1 之后，不与当前集/
        // N+1 抢带宽；N+2 地址只用于预缓存、切集时仍按既有
        // 过期规则复核，不绕过 PrefetchGate.reusable）。
        // 临近片尾档（RESOLVE_ONLY）只预备 N+1 清单、不下分片。
        // 管理器建不起来才回退手写 CacheWriter 预载，两条
        // 第二重路径同一时刻只跑一条（NextEpisodePreloader）。
        val nextStream = outcome.stream
        if (nextStream != null) {
            val resolveOnly =
                decision == PrefetchGate.Decision.RESOLVE_ONLY
            val next2Stream = if (resolveOnly) null
                else s.episodes.getOrNull(s.index + 2)?.let { next2 ->
                    resolveOutcome(context, s.adapter, s.item, next2)
                        .stream
                }
            val handled = NextEpisodePreloader.start(
                context, s.index, nextStream, next2Stream, resolveOnly)
            if (!handled && !resolveOnly) {
                MediaCache.preload(context, nextStream.url,
                    nextStream.headers)
            }
        }
    }
    var sourceMarked by remember(s.item.ref.sourceId) { mutableStateOf(false) }
    fun save(positionMs: Long, durationMs: Long, updateResume: Boolean = true) {
        // position=0 不覆盖已有进度、duration≤0 保留旧值（P0-8）
        val pos = if (positionMs > 0) positionMs else lastSavedPos
        val dur = if (durationMs > 0) durationMs else lastSavedDur
        if (pos > 0) lastSavedPos = pos
        if (dur > 0) lastSavedDur = dur
        if (updateResume && pos > 0) resumeMs = pos
        // 无痕模式（M 批 #10）：只保留内存续播点，不落历史/收藏进度/模式标记
        if (com.yueying.player.data.PrivacySettings.incognito) return
        // 播放保存同步收藏已看集数（P2-7），每集只同步一次
        if (pos > 0 && !watchedSynced && episode != null) {
            watchedSynced = true
            if (isFavorite(context, s.item)) updateFavoriteProgress(
                context, s.item, watched = s.index + 1,
                total = s.episodes.size, adult = s.adultMode)
        }
        // 写历史时落源模式标记：源被删后历史仍按此隔离（每源只写一次）
        if (!sourceMarked) {
            sourceMarked = true
            markAdultSource(context, s.item.ref.sourceId, s.adultMode)
        }
        val k = key; val epName = episode?.name ?: ""; val url = s.url
        val entity = HistoryEntity(k, s.item.ref.sourceId, s.item.ref.rawId,
            s.item.title, s.item.coverUrl, epName, url, pos, dur,
            updatedAt = System.currentTimeMillis())
        // 串行合并落盘（S 批 ProgressWriter，评审 #8）：同集待写只留
        // 最新一笔且单线程执行，旧位置不再晚于新位置落库致续播回退；
        // 应用级队列不随页面离开取消最后一笔（P1-16）
        ProgressWriter.submit(k) { dao.upsert(entity) }
    }
    /** 切换/返回前同步捕获当前进度传入新页，防回退 ≤5 秒（P0-8） */
    fun capturePosition(updateResume: Boolean = true) {
        val pos = SharedPlayer.currentPosition()
        if (pos > 0 || lastSavedPos > 0) save(pos, SharedPlayer.durationMs(), updateResume)
    }
    /** 手动操作取消恢复协程，防恢复覆盖用户选择（P1-20） */
    fun cancelRecovery() {
        if (recoveryJob?.isActive == true) {
            recoveryJob?.cancel(); recovering = false; notice = null
        }
        recoveryJob = null
    }
    fun beginNav(): Int {
        navJob?.cancel(); navGen += 1; return navGen
    }
    fun playOutcome(lines: List<PlayLine>, lineIndex: Int, index: Int, outcome: ResolveOutcome) {
        val stream = outcome.stream ?: return
        // 导航前同步捕获进度：同集（切线路/恢复）传入新页续播，
        // 切下一集只落盘当前集不污染下一集续播点（P0-8）
        val target = lines.getOrNull(lineIndex)?.episodes?.getOrNull(index)
        capturePosition(updateResume = target != null && episode != null &&
            target.name == episode.name)
        nextBusy = false // 已导航，防同名集 stateKey 不变时锁死下一集
        onNavigate(Screen.Play(s.adapter, s.item, lines[lineIndex].episodes, index,
            stream.url, stream.headers, lines, lineIndex, outcome.streams, 0, s.nonce + 1,
            visibleIds = s.visibleIds, adultMode = s.adultMode,
            subtitles = stream.subtitles))
    }
    fun goNext(auto: Boolean = false) {
        val next = s.episodes.getOrNull(s.index + 1) ?: return
        // 防重入+防双击跳两集（P2-25）：在途 resolve 中或 800ms 内重复触发忽略
        val nowMs = System.currentTimeMillis()
        if (nextBusy || nowMs - lastNextAt < 800) return
        lastNextAt = nowMs; nextBusy = true
        val tapAt = android.os.SystemClock.elapsedRealtime() // 切集打点（P0-5）
        cancelRecovery(); notice = null // 手动/连播取消恢复（P1-20）
        switching = false // 取代在途切线路导航，防 switching 残留禁用 chips
        val gen = beginNav()
        navJob = scope.launch {
            // 预取仅在目标一致、4 分钟内、成功且流未临近过期时复用
            // （S 批 PrefetchGate.reusable 查 expiresAt，评审 #8）；
            // 过期/失败/locked 重新 resolve（P1-19）
            val nextKey = "${next.ref.lineId}:${next.ref.episodeId}:${next.name}"
            val cached = prefetched?.takeIf { (targetKey, atMs, outcome) ->
                targetKey == nextKey && outcome.stream != null &&
                    PrefetchGate.reusable(atMs,
                        outcome.streams.mapNotNull { it.expiresAt }.minOrNull(),
                        System.currentTimeMillis())
            }?.third
            // 自动连播与手动下一集分开标签（批次A），聚合仍归切集
            Perf.markIntent(if (auto) "自动连播" else "切下一集",
                prefetchHit = cached != null,
                preloadHit = cached?.stream?.url
                    ?.let { MediaCache.isPreloaded(it) } ?: false,
                atElapsed = tapAt)
            val outcome = cached ?: resolveOutcome(context, s.adapter, s.item, next)
            if (gen != navGen) return@launch // 已被更新的导航取代
            when {
                outcome.stream != null -> playOutcome(
                    s.lines.ifEmpty { listOf(PlayLine(episode?.ref?.lineId ?: "1", "默认线路", s.episodes)) },
                    s.lineIndex, s.index + 1, outcome)
                outcome.locked -> { nextBusy = false
                    notice = "下一集「${next.name}」需会员/登录，无法播放" }
                else -> { nextBusy = false
                    notice = outcome.failureMessage
                        ?.let { "下一集「${next.name}」$it" }
                        ?: "下一集「${next.name}」取流失败，请重试" }
            }
        }
    }
    // 切换线路：同集在目标线路取流（按集名匹配，退回同序号）。
    // 手动切换取消恢复并取代在途导航；恢复切换遇手动切换进行中则让路（P1-20）
    fun switchLine(lineIndex: Int, onFail: (() -> Unit)? = null,
                   fromRecovery: Boolean = false) {
        if (lineIndex == s.lineIndex) { onFail?.invoke(); return }
        val line = s.lines.getOrNull(lineIndex)
            ?: run { onFail?.invoke(); return }
        val targetIndex = line.episodes.indexOfFirst { it.name == episode?.name }
            .takeIf { it >= 0 } ?: s.index.coerceAtMost(line.episodes.lastIndex)
        val target = line.episodes.getOrNull(targetIndex)
            ?: run { onFail?.invoke(); return }
        if (!fromRecovery) {
            if (switching) return // 手动切线路同步守卫，chip 禁用前的双击不双发（P2-25）
            cancelRecovery(); nextBusy = false
        }
        if (switching && fromRecovery) { notice = null; return }
        switching = true; notice = null
        Perf.markIntent(if (fromRecovery) "恢复" else "切线路") // P0-5
        val gen = beginNav()
        navJob = scope.launch {
            val outcome = resolveOutcome(context, s.adapter, s.item, target)
            if (gen != navGen) return@launch // 已被更新的导航取代，不动 switching
            switching = false
            when {
                outcome.stream != null -> { prefetched = null
                    playOutcome(s.lines, lineIndex, targetIndex, outcome) }
                outcome.locked -> { notice = "「${line.name}」该集需会员/登录，无法播放"
                    onFail?.invoke() }
                else -> { notice = outcome.failureMessage
                        ?.let { "「${line.name}」$it" }
                        ?: "「${line.name}」取流失败，请重试"; onFail?.invoke() }
            }
        }
    }
    fun switchStream(streamIndex: Int, fromRecovery: Boolean = false) {
        val stream = s.streams.getOrNull(streamIndex) ?: return
        if (streamIndex == s.streamIndex) return
        if (!fromRecovery) {
            // 切流 chip 连点防抖，不反复重建播放器（P2-25）
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastStreamSwitchAt < 600) return
            lastStreamSwitchAt = nowMs
            cancelRecovery() // 手动切流取消恢复（P1-20）
        }
        navGen += 1; navJob?.cancel(); navJob = null; switching = false
        notice = null
        Perf.markIntent(if (fromRecovery) "恢复" else "切流") // P0-5
        capturePosition(updateResume = true) // 切换前同步捕获，防回退（P0-8）
        onNavigate(s.copy(url = stream.url, headers = stream.headers,
            streamIndex = streamIndex, nonce = s.nonce + 1,
            subtitles = stream.subtitles))
    }
    // 播放出错恢复：预算内候选逐个尝试（备用流→备用线路→重新取址），
    // 全部试完后停并提示；Job 存档，手动操作可取消（P1-20）
    fun onPlayerError(message: String, httpStatus: Int? = null) {
        if (recovering || episode == null || switching) return
        // 导入直链 401/403/404/410 是确定性结论：重新取址仍是同一 URL，
        // 不烧恢复预算（备用流/线路/重取）直接提示；其他源 403 可能是
        // token 过期，仍走下面的重新取址恢复。
        if ((httpStatus == 401 || httpStatus == 403 ||
                httpStatus == 404 || httpStatus == 410) &&
            s.adapter is com.yueying.player.data.source.PlaylistAdapter) {
            notice = "播放失败：$message"
            return
        }
        recovering = true
        recoveryJob = scope.launch {
            try {
                // 预算决策：备用流→备用线路→重新取址→耗尽（RecoveryBudget 记账）
                when (val decision = recoveryBudget.next(
                    streamUrls = s.streams.map { it.url },
                    currentStreamIndex = s.streamIndex,
                    currentUrl = s.url,
                    lineCount = s.lines.size,
                    currentLineIndex = s.lineIndex)) {
                    is RecoveryBudget.Decision.AltStream -> {
                        notice = "播放出错，切换备用流…"
                        delay(decision.backoffMs); recovering = false
                        switchStream(decision.streamIndex, fromRecovery = true)
                    }
                    is RecoveryBudget.Decision.AltLine -> {
                        notice = "播放出错，切换备用线路…"
                        delay(decision.backoffMs); recovering = false
                        switchLine(decision.lineIndex,
                            { onPlayerError(message, httpStatus) },
                            fromRecovery = true)
                    }
                    is RecoveryBudget.Decision.Refresh -> {
                        notice = "播放出错，重新取址…"
                        // 恢复重新取址补打点（批次A，原缺：首帧无
                        // 意图标记会被记成无名起播）；含退避时长
                        Perf.markIntent("恢复")
                        delay(decision.backoffMs)
                        val outcome = resolveOutcome(context, s.adapter, s.item,
                            episode, force = true)
                        recovering = false
                        if (outcome.stream != null) {
                            playOutcome(
                                s.lines.ifEmpty { listOf(PlayLine(
                                    episode.ref.lineId, "默认线路", s.episodes)) },
                                s.lineIndex, s.index, outcome)
                        } else {
                            notice = "播放失败（$message），恢复预算已用尽，请手动重试"
                        }
                    }
                    RecoveryBudget.Decision.Exhausted ->
                        notice = "播放失败（$message），恢复预算已用尽，请手动重试"
                }
            } finally {
                recovering = false
            }
        }
    }
    var fullscreen by remember { mutableStateOf(false) }
    Column(modifier) {
        if (ready) {
            key(s.url, s.nonce) {
                PlayerScreen(
                    url = s.url,
                    headers = s.headers,
                    subtitles = s.subtitles,
                    startPositionMs = resumeMs,
                    hasNext = s.index + 1 < s.episodes.size,
                    onNext = { goNext() },
                    onProgress = { pos, dur -> save(pos, dur) },
                    onEnded = { goNext(auto = true) },
                    onPlayingChanged = { PipState.playing = it },
                    onError = { msg, code -> onPlayerError(msg, code) },
                    ownerKey = "${s.item.ref.sourceId}:${s.item.ref.rawId}",
                    recreateNonce = s.nonce,
                    onFullscreenChanged = { fs ->
                        fullscreen = fs; onFullscreenChanged(fs) },
                    overlayTitle = listOfNotNull(
                        s.lines.getOrNull(s.lineIndex)?.name,
                        episode?.name).joinToString(" · "),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f),
                contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        // PiP 内不显示 notice/chips/下一集（小窗只留画面，P2-22）
        if (!PipState.inPip && !fullscreen) {
            notice?.let {
                Text(it, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp, end = 2.dp))
            }
            if (s.streams.size > 1) {
                // 线路 + 清晰度同一 chips 行（04 屏），倍速/画中画在控制覆盖层
                LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.padding(top = 12.dp)) {
                    if (s.streams.size > 1) items(s.streams.indices.toList(),
                        key = { "stream-$it" }) { i ->
                        YueChip(selected = i == s.streamIndex, enabled = !switching,
                            onClick = { switchStream(i) },
                            label = { Text(s.streams[i].quality ?: "流${i + 1}") })
                    }
                }
            }
        }
    }
}
