package com.yueying.player.ui

/** 小说阅读页与图集查看/存图（L批自 MainActivity 拆出，行为不变）。 */

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Item
import com.yueying.player.ui.CoverTier
import com.yueying.player.ui.appScope
import com.yueying.player.ui.ReaderChapter
import com.yueying.player.ui.loadReaderProgress
import com.yueying.player.ui.saveReaderProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yueying.player.data.safeBoolean
import com.yueying.player.data.safeFloat
import com.yueying.player.data.safeString

/** 阅读页胶囊按钮（纸色/夜间两套底色下都可读，选中为影院金）。 */
@Composable
internal fun ReaderPill(text: String, selected: Boolean, ink: Color,
    enabled: Boolean = true, modifier: Modifier = Modifier,
    compact: Boolean = false, onClick: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(999.dp))
        .background(if (selected && enabled) Color(0xFFE8B34B)
            else ink.copy(alpha = 0.07f))
        .border(1.dp, ink.copy(alpha = if (selected && enabled) 0f else 0.18f),
            RoundedCornerShape(999.dp))
        .clickable(enabled = enabled) { onClick() }
        .padding(horizontal = if (compact) 10.dp else 14.dp,
            vertical = if (compact) 5.dp else 8.dp),
        contentAlignment = Alignment.Center) {
        Text(text, fontSize = if (compact) 12.sp else 13.sp, maxLines = 1,
            color = when {
                !enabled -> ink.copy(alpha = 0.35f)
                selected -> Color(0xFF221A08)
                else -> ink
            },
            fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.Bold
                else androidx.compose.ui.text.font.FontWeight.Normal)
    }
}

/**
 * 小说阅读页（设计稿 16-17 屏）：全屏 Dialog 独立滚动，章标题/首行缩进正文/字号/行距/
 * 纸色夜间/上一章下一章/右侧目录抽屉（已读/阅读中/未读）。滚动即自动保存进度
 * （源+书+章+滚动位置，SharedPreferences「reader」），重进按保存章与位置续读。
 */
@Composable
internal fun NovelReader(adapter: SourceAdapter, item: Item, intro: List<ContentBlock>,
    chapters: List<ReaderChapter>, startWithToc: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember {
        context.getSharedPreferences("reader", android.content.Context.MODE_PRIVATE)
    }
    // 打开阅读器时的续读点（最远章位置）：会话内不被滚动保存覆盖（P1-23）。
    // 章名校准（P2-26）：源站增删章后按保存的章名重映射下标，旧数据用续读章名推平移量
    val opening = remember(item.ref) {
        val raw = loadReaderProgress(context, item.ref.sourceId, item.ref.rawId)
        if (raw == null) null else {
            val resumeIdx = chapters.indexOfFirst { it.title == raw.chapterTitle }
            val delta = if (resumeIdx >= 0) resumeIdx - raw.chapter else 0
            fun mapIndex(old: Int): Int? {
                val t = raw.titles[old]
                    ?: if (old == raw.chapter) raw.chapterTitle else null
                if (!t.isNullOrBlank()) {
                    val idx = chapters.indexOfFirst { it.title == t }
                    if (idx >= 0) return idx
                }
                return (old + delta).takeIf { it in chapters.indices }
            }
            val newChapter = mapIndex(raw.chapter) ?: raw.chapter
                .coerceIn(0, chapters.lastIndex)
            raw.copy(chapter = newChapter,
                furthest = mapIndex(raw.furthest) ?: newChapter,
                read = raw.read.mapNotNull { mapIndex(it) }.toSet(),
                positions = raw.positions.entries.mapNotNull { (k, v) ->
                    mapIndex(k)?.let { it to v } }.toMap(),
                percents = raw.percents.entries.mapNotNull { (k, v) ->
                    mapIndex(k)?.let { it to v } }.toMap())
        }
    }
    var chapterIndex by remember(item.ref) {
        mutableStateOf((opening?.chapter ?: 0).coerceIn(0, chapters.lastIndex))
    }
    // 按 percent 恢复位置（P2-26）：像素 scroll 改字号/换屏漂移，percent 不漂移
    var restorePercent by remember(item.ref) { mutableStateOf(opening?.percent ?: 0) }
    var restorePending by remember(item.ref) {
        mutableStateOf((opening?.percent ?: 0) > 0) }
    var scrollNonce by remember(item.ref) { mutableStateOf(0) }
    var lastJumpAt by remember(item.ref) { mutableStateOf(0L) } // 连点跳章防抖（P2-25）
    var furthest by remember(item.ref) {
        mutableStateOf(maxOf(opening?.furthest ?: 0, chapterIndex)
            .coerceIn(0, chapters.lastIndex))
    }
    // 每章独立位置（非状态容器，目录打开时读取即可，不逐像素重组）
    val positions = remember(item.ref) {
        HashMap(opening?.positions ?: emptyMap()) }
    val percents = remember(item.ref) {
        HashMap(opening?.percents ?: emptyMap()) }
    // 已读章集合：仅读至 85% 标记，跳章/点下一章不误标（P2-26）
    var readChapters by remember(item.ref) {
        mutableStateOf(opening?.read ?: emptySet())
    }
    var percent by remember(item.ref) { mutableStateOf(opening?.percent ?: 0) }
    var tocOpen by remember(item.ref) { mutableStateOf(startWithToc) }
    var settingsOpen by remember(item.ref) { mutableStateOf(false) }
    // 书签（章下标 to 章内 percent），按源+书持久化，目录抽屉一键回位
    var bookmark by remember(item.ref) {
        mutableStateOf(prefs.safeString(
            "bookmark|${item.ref.sourceId}|${item.ref.rawId}", null)
            ?.split("|")?.let { parts ->
                val ch = parts.getOrNull(0)?.toIntOrNull()
                val pct = parts.getOrNull(1)?.toIntOrNull() ?: 0
                if (ch != null && ch in chapters.indices) ch to pct else null
            })
    }
    var fontSp by remember { mutableStateOf(prefs.safeFloat("font", 16f)) }
    var night by remember { mutableStateOf(prefs.safeBoolean("night", false)) }
    var spacious by remember { mutableStateOf(prefs.safeBoolean("spacious", true)) }
    // chapters 变短时钳制下标防越界崩溃（P2-27）
    LaunchedEffect(chapters.size) {
        if (chapterIndex > chapters.lastIndex) chapterIndex = chapters.lastIndex
        if (furthest > chapters.lastIndex) furthest = chapters.lastIndex
    }
    val chapter = chapters[chapterIndex.coerceIn(0, chapters.lastIndex)]
    // 整章 LazyColumn 按需组合（P2-27），长章不全量组合卡顿/OOM
    val listState = key(chapterIndex, scrollNonce) { rememberLazyListState() }
    val introItemCount = if (chapterIndex == 0 && intro.isNotEmpty())
        intro.size + 1 else 0
    val chapterItemCount = introItemCount + 1 +
        maxOf(chapter.blocks.size, 1) + 1
    // percent 恢复：布局后滚到对应 item（P2-26）
    LaunchedEffect(chapterIndex, scrollNonce) {
        if (restorePending && restorePercent > 0) {
            delay(50)
            val target = (restorePercent * (chapterItemCount - 1) / 100)
                .coerceIn(0, chapterItemCount - 1)
            runCatching { listState.scrollToItem(target) }
        }
        restorePending = false
    }

    fun saveNow(scroll: Int, pct: Int) {
        // 只更新当前章独立位置；续读点恒为最远章 furthest 的位置，
        // 跳回旧章重读后关闭，下次仍从最远章续读（P1-23）
        positions[chapterIndex] = scroll
        percents[chapterIndex] = pct.coerceIn(0, 100)
        val resumeChapter = furthest.coerceIn(0, chapters.lastIndex)
        saveReaderProgress(context, item, resumeChapter,
            positions[resumeChapter] ?: 0, percents[resumeChapter] ?: 0,
            chapters[resumeChapter].title, furthest, readChapters,
            positions, percents,
            chapters.mapIndexed { i, c -> i to c.title }.toMap())
    }
    fun jumpTo(index: Int) {
        // 下一章/目录连点防抖，不逐章连跳（P2-25）
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastJumpAt < 350) return
        lastJumpAt = nowMs
        val target = index.coerceIn(0, chapters.lastIndex)
        // 跳章不标已读（P2-26）：已读只认 percent>=85
        saveNow(listState.firstVisibleItemIndex, percent) // 先落盘当前章位置
        chapterIndex = target
        // 目标章按其 percent 恢复（读过一半的章不从顶部重来）
        percent = percents[target] ?: 0
        restorePercent = percent
        restorePending = percent > 0
        furthest = maxOf(furthest, chapterIndex)
        scrollNonce++
        tocOpen = false
        settingsOpen = false
        saveNow(positions[target] ?: 0, percent) // 新章位置立即落盘，关页也不丢
    }
    fun close() {
        saveNow(listState.firstVisibleItemIndex, percent)
        onClose()
    }
    // dispose 兜底落盘（P2-26）：Dialog 被系统回收/父级移除时不丢最后一笔
    val currentSave by rememberUpdatedState {
        saveNow(listState.firstVisibleItemIndex, percent) }
    DisposableEffect(Unit) { onDispose { currentSave() } }
    // 滚动自动保存：轮询滚动位置（不读入组合，避免逐像素重组），变化时节流落盘
    LaunchedEffect(chapterIndex, scrollNonce) {
        var lastSavedIndex = -1
        var lastSaveAt = 0L
        var hundredSince = 0L // 100% 候选确认计时，防布局未稳时闪跳 100
        val openedAt = System.currentTimeMillis()
        while (true) {
            delay(400)
            if (restorePending) continue // 恢复中不把 percent 冲成 0
            val layout = listState.layoutInfo
            val visible = layout.visibleItemsInfo
            // 布局未完成（无可见项/视口未定）时 canScrollForward 恒 false，
            // 旧逻辑据此误判「已到底」把进度闪跳 100% 并落盘
            if (visible.isEmpty() ||
                layout.viewportEndOffset <= layout.viewportStartOffset) continue
            val total = layout.totalItemsCount.takeIf { it > 0 } ?: continue
            val atBottom = visible.last().index == total - 1 &&
                !listState.canScrollForward
            val shortChapter = visible.first().index == 0 && atBottom &&
                !listState.canScrollBackward
            val rawPct = when {
                shortChapter || atBottom || total <= 1 -> 100
                else -> (listState.firstVisibleItemIndex * 100 / (total - 1))
                    .coerceIn(0, 99)
            }
            // 跳到 100 须连续两轮轮询确认（真到底/短章不受影响，仅晚 400ms 显示），
            // 切章/恢复/改字号引起的瞬时 atBottom 不再闪烁、不误标已读、不落盘
            val nowMs = System.currentTimeMillis()
            if (rawPct == 100 && percent < 100) {
                if (hundredSince == 0L) { hundredSince = nowMs; continue }
                if (nowMs - hundredSince < 400) continue
            } else hundredSince = 0L
            val pct = rawPct
            if (pct != percent) percent = pct
            // 短章打开即 100% 不立刻标已读，须停留 3 秒（P2-26）
            val newlyRead = pct >= 85 && chapterIndex !in readChapters &&
                (!shortChapter ||
                    System.currentTimeMillis() - openedAt >= 3000)
            if (newlyRead) readChapters = readChapters + chapterIndex
            val now = System.currentTimeMillis()
            if ((listState.firstVisibleItemIndex != lastSavedIndex || newlyRead) &&
                now - lastSaveAt >= 800) {
                lastSavedIndex = listState.firstVisibleItemIndex
                lastSaveAt = now
                saveNow(listState.firstVisibleItemIndex, pct)
            }
        }
    }

    val ink = if (night) Color(0xFFE3E3EA) else Color(0xFF2B2418)
    val meta = if (night) Color(0xFF9BA1B5) else Color(0xFF6E5F43) // 浅色 meta 加深至纸面 5.5:1+（P2-47，原 3.17:1）
    val accent = Color(0xFFE8B34B)
    val referer = adapter.manifest.baseUrls.firstOrNull() ?: ""
    // 章节/简介块统一渲染：简介图片/视频不丢弃（P2-27），图片真实宽高比
    @Composable
    fun readerBlock(block: ContentBlock, introStyle: Boolean = false) {
        when (block) {
            is ContentBlock.Heading -> Text(block.text.trim(),
                color = ink, fontSize = (fontSp + 1f).sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                modifier = Modifier.padding(top = 10.dp, bottom = 8.dp))
            is ContentBlock.Paragraph -> Text(
                if (introStyle) block.text.trim() else "　　" + block.text.trim(),
                color = if (introStyle) meta else ink,
                fontSize = (if (introStyle) fontSp - 1f else fontSp).sp,
                lineHeight = (fontSp * if (spacious) 1.95f else 1.6f).sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Justify,
                modifier = Modifier.padding(bottom = 12.dp))
            is ContentBlock.Image -> {
                var imgAspect by remember(block.url) { mutableStateOf(0.75f) }
                Box(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    CoverImage(block.url, item.title, referer,
                        Modifier.fillMaxWidth()
                            .aspectRatio(imgAspect.coerceIn(0.4f, 2f))
                            .clip(RoundedCornerShape(16.dp)),
                        onIntrinsicAspect = { imgAspect = it },
                        tier = CoverTier.ARTICLE)
                }
            }
            is ContentBlock.Video -> Column(Modifier.padding(vertical = 6.dp)) {
                block.poster?.let { poster ->
                    CoverImage(poster, item.title, referer,
                        Modifier.fillMaxWidth().aspectRatio(1.78f)
                            .clip(RoundedCornerShape(16.dp)),
                        tier = CoverTier.HERO)
                }
                Text("视频内容（回详情选集播放）",
                    color = meta, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
    // 目录/设置打开时返回先关浮层，不关整个阅读器（P2-27）
    // predictive back（批次B）：目录抽屉/设置面板跟手预览
    val readerBackState = rememberPredictiveBack(
        enabled = tocOpen || settingsOpen) {
        if (tocOpen) tocOpen = false else settingsOpen = false
    }
    val statusTop = WindowInsets.statusBars.asPaddingValues()
        .calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues()
        .calculateBottomPadding()
    // 进度条平滑动画，不随轮询跳变闪烁
    val animatedPercent by animateFloatAsState(
        targetValue = percent.coerceIn(0, 100) / 100f,
        animationSpec = tween(350), label = "readerProgress")
    androidx.compose.ui.window.Dialog(
        onDismissRequest = {
            when {
                tocOpen -> tocOpen = false
                settingsOpen -> settingsOpen = false
                else -> close()
            }
        },
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            // 状态栏沉浸：Dialog 窗口也 edge-to-edge，纸色/夜间背景延伸到
            // 状态栏与导航栏之下，栏本身透明（图标明暗在下方按主题设置）
            decorFitsSystemWindows = false)) {
        val dialogWindow =
            (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.let { w ->
                // edge-to-edge 复核（批次B）：decorFitsSystemWindows
                // =false 已使 Dialog 栏透明，弃用的栏色 setter 在
                // targetSdk 35+ 被忽略，删除；只保留图标明暗。
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    // 纸色底用深色状态栏图标，夜间用浅色；底部深色玻璃栏恒浅色图标
                    val lightStatus =
                        android.view.WindowInsetsController
                            .APPEARANCE_LIGHT_STATUS_BARS
                    w.insetsController?.setSystemBarsAppearance(
                        if (night) 0 else lightStatus, lightStatus)
                    val lightNav =
                        android.view.WindowInsetsController
                            .APPEARANCE_LIGHT_NAVIGATION_BARS
                    w.insetsController?.setSystemBarsAppearance(0, lightNav)
                } else {
                    @Suppress("DEPRECATION")
                    w.decorView.systemUiVisibility =
                        if (night) 0
                        else android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                }
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            if (night) listOf(Color(0xFF1A1C24), Color(0xFF0E0F14))
            else listOf(Color(0xFFF3EAD9), Color(0xFFEADFC8))))) {
            // 正文全屏沉浸：背景延伸到状态栏下，内容靠 contentPadding 避让
            // 浮动顶栏/底栏，滚动时文字从半透明玻璃栏下透过
            LazyColumn(state = listState,
                contentPadding = PaddingValues(
                    top = statusTop + 72.dp, bottom = navBottom + 96.dp),
                modifier = Modifier.fillMaxSize()
                    // 大屏限宽（批次B）：正文行长不横贯平板
                    .padding(horizontal = yueContentSidePadding(20.dp))) {
                    if (chapterIndex == 0 && intro.isNotEmpty()) {
                        item(key = "intro-title") {
                            Text("简介", color = meta, fontSize = 13.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 6.dp))
                        }
                        itemsIndexed(intro, key = { i, _ -> "intro-$i" }) { _, block ->
                            readerBlock(block, introStyle = true)
                        }
                    }
                    item(key = "chapter-head") {
                        Column {
                            Text(chapter.title, color = ink, fontSize = 19.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                            Text("${adapter.manifest.name} · 共 ${chapters.size} 章 · " +
                                "已读 ${readChapters.size} 章 · " +
                                "第 ${chapterIndex + 1} / ${chapters.size} 章",
                                color = meta, fontSize = 12.sp,
                                modifier = Modifier.padding(top = 4.dp, bottom = 14.dp))
                            if (chapter.blocks.isEmpty()) {
                                Text("（本章无正文，可能未公开或需登录）",
                                    color = meta, fontSize = fontSp.sp,
                                    modifier = Modifier.padding(bottom = 12.dp))
                            }
                        }
                    }
                    itemsIndexed(chapter.blocks,
                        key = { i, _ -> "block-$i" }) { _, block ->
                        readerBlock(block)
                    }
                    item(key = "chapter-end") { Box(Modifier.height(20.dp)) }
            }
            // 浮动顶栏：返回 / 书名 / 目录 / 书签（再点取消）/ 设置
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(top = statusTop + 8.dp, start = 12.dp, end = 12.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF14151C).copy(alpha = 0.82f))
                    .border(1.dp, Color.White.copy(alpha = 0.16f),
                        RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text("‹", color = accent, fontSize = 24.sp,
                    modifier = Modifier.clickable { close() }
                        .padding(horizontal = 4.dp))
                Text(item.title, color = Color.White, fontSize = 17.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                ReaderPill("目录", selected = false, ink = Color.White,
                    compact = true) { settingsOpen = false; tocOpen = true }
                ReaderPill("书签",
                    selected = bookmark?.first == chapterIndex,
                    ink = Color.White, compact = true) {
                    // 书签开关：本章已加书签再点取消，否则加/移到本章当前位置
                    if (bookmark?.first == chapterIndex) {
                        bookmark = null
                        prefs.edit().remove(
                            "bookmark|${item.ref.sourceId}|${item.ref.rawId}")
                            .apply()
                    } else {
                        bookmark = chapterIndex to percent
                        prefs.edit().putString(
                            "bookmark|${item.ref.sourceId}|${item.ref.rawId}",
                            "$chapterIndex|$percent").apply()
                    }
                }
                ReaderPill("设置", selected = settingsOpen,
                    ink = Color.White, compact = true) {
                    settingsOpen = !settingsOpen
                }
            }
            // 底部小控制栏：细进度 + 缩小版上一章/下一章，不占正文高度
            Column(modifier = Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = navBottom + 10.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xFF14151C).copy(alpha = 0.86f))
                .border(1.dp, Color.White.copy(alpha = 0.14f),
                    RoundedCornerShape(22.dp))
                .padding(horizontal = 14.dp, vertical = 9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("第 ${chapterIndex + 1}/${chapters.size} 章 · $percent% · 已保存",
                        color = accent, fontSize = 11.sp, maxLines = 1)
                    Box(Modifier.weight(1f).height(3.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.18f))) {
                        Box(Modifier.fillMaxHeight()
                            .fillMaxWidth(animatedPercent.coerceIn(0f, 1f))
                            .clip(RoundedCornerShape(999.dp))
                            .background(accent))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 8.dp)) {
                    ReaderPill("‹ 上一章", selected = false, ink = Color.White,
                        enabled = chapterIndex > 0, compact = true,
                        modifier = Modifier.weight(1f)) {
                        jumpTo(chapterIndex - 1)
                    }
                    ReaderPill("下一章 ›", selected = true, ink = Color.White,
                        enabled = chapterIndex < chapters.lastIndex,
                        compact = true, modifier = Modifier.weight(1f)) {
                        jumpTo(chapterIndex + 1)
                    }
                }
            }
            if (settingsOpen) {
                // 阅读设置浮层：点外关闭，字号/行距/主题
                Box(Modifier.fillMaxSize()
                    .predictiveBackScrim(readerBackState, maxAlpha = 0.28f)
                    .clickable { settingsOpen = false }) {
                    Column(modifier = Modifier.align(Alignment.TopEnd)
                        .predictiveBackSheet(readerBackState)
                        .fillMaxWidth(0.92f)
                        .widthIn(max = 480.dp)
                        .padding(top = statusTop + 64.dp, end = 12.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xF214151C))
                        .border(1.dp, Color.White.copy(alpha = 0.16f),
                            RoundedCornerShape(24.dp))
                        .consumeAllTouches()
                        .padding(horizontal = 16.dp, vertical = 14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("阅读设置", color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = androidx.compose.ui.text
                                    .font.FontWeight.Bold,
                                modifier = Modifier.weight(1f))
                            ReaderPill("关闭", selected = false,
                                ink = Color.White, compact = true) {
                                settingsOpen = false
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 14.dp)) {
                            Text("字号", color = Color.White, fontSize = 14.sp,
                                modifier = Modifier.weight(1f))
                            ReaderPill("A−", selected = false,
                                ink = Color.White, compact = true,
                                enabled = fontSp > 14f) {
                                fontSp = (fontSp - 1f).coerceAtLeast(14f)
                                prefs.edit().putFloat("font", fontSp).apply()
                            }
                            ReaderPill("A", selected = fontSp == 16f,
                                ink = Color.White, compact = true) {
                                fontSp = 16f
                                prefs.edit().putFloat("font", fontSp).apply()
                            }
                            ReaderPill("A＋", selected = false,
                                ink = Color.White, compact = true,
                                enabled = fontSp < 22f) {
                                fontSp = (fontSp + 1f).coerceAtMost(22f)
                                prefs.edit().putFloat("font", fontSp).apply()
                            }
                            Text("${fontSp.toInt()}",
                                color = Color(0xFF9A9AA5), fontSize = 12.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 12.dp)) {
                            Text("行距", color = Color.White, fontSize = 14.sp,
                                modifier = Modifier.weight(1f))
                            ReaderPill("紧凑", selected = !spacious,
                                ink = Color.White, compact = true) {
                                spacious = false
                                prefs.edit().putBoolean("spacious", false)
                                    .apply()
                            }
                            ReaderPill("舒展", selected = spacious,
                                ink = Color.White, compact = true) {
                                spacious = true
                                prefs.edit().putBoolean("spacious", true)
                                    .apply()
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 12.dp)) {
                            Text("主题", color = Color.White, fontSize = 14.sp,
                                modifier = Modifier.weight(1f))
                            ReaderPill("纸色", selected = !night,
                                ink = Color.White, compact = true) {
                                night = false
                                prefs.edit().putBoolean("night", false)
                                    .apply()
                            }
                            ReaderPill("夜间", selected = night,
                                ink = Color.White, compact = true) {
                                night = true
                                prefs.edit().putBoolean("night", true)
                                    .apply()
                            }
                        }
                    }
                }
            }
            if (tocOpen) {
                // 目录抽屉（设计稿 17 屏）：右侧玻璃面板，已读/阅读中/未读，点章跳转
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize()
                        .predictiveBackScrim(readerBackState, maxAlpha = 0.45f)
                        .clickable { tocOpen = false })
                    Column(Modifier.align(Alignment.CenterEnd)
                        .predictiveBackPage(readerBackState)
                        .fillMaxHeight().fillMaxWidth(0.78f)
                        .widthIn(max = 420.dp)
                        .background(Color(0xD1181921))
                        .border(1.dp, Color.White.copy(alpha = 0.18f))
                        .consumeAllTouches()
                        .safeDrawingPadding()
                        .padding(horizontal = 16.dp, vertical = 20.dp)) {
                        // .grp 目录标题行 + 关闭胶囊
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("目录 · ${chapters.size} 章",
                                color = Color(0xFF9A9AA5), fontSize = 12.sp,
                                modifier = Modifier.weight(1f))
                            ReaderPill("关闭", selected = false, ink = Color.White) {
                                tocOpen = false
                            }
                        }
                        Text("共 ${chapters.size} 章 · 已读至第 ${chapterIndex + 1} 章",
                            color = Color(0xFF9BA1B5), fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp))
                        // 打开抽屉即定位到当前章附近，不从第 1 章翻起
                        LazyColumn(
                            state = rememberLazyListState(
                                initialFirstVisibleItemIndex =
                                    (chapterIndex - 2).coerceAtLeast(0)),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(chapters.size) { i ->
                                val isCurrent = i == chapterIndex
                                val status = when {
                                    isCurrent -> "阅读中 $percent%"
                                    i in readChapters -> "已读"
                                    else -> "未读"
                                }
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(if (isCurrent)
                                            accent.copy(alpha = 0.13f)
                                            else Color.White.copy(alpha = 0.07f))
                                        .border(1.dp, if (isCurrent)
                                            accent.copy(alpha = 0.65f)
                                            else Color.White.copy(alpha = 0.10f),
                                            RoundedCornerShape(16.dp))
                                        .clickable {
                                            jumpTo(i)
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp)) {
                                    Text(chapters[i].title, color = Color.White,
                                        fontSize = 14.sp, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                            .padding(end = 8.dp))
                                    Text(status, fontSize = 12.sp,
                                        color = when {
                                            isCurrent -> accent
                                            i in readChapters -> Color(0xFF9BA1B5)
                                            else -> Color.White.copy(alpha = 0.45f)
                                        })
                                }
                            }
                        }
                        // 书签行（设计稿 17）：点按跳回书签章与位置
                        bookmark?.let { (bmChapter, bmPercent) ->
                            Text("书签", color = Color(0xFF9A9AA5),
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 14.dp,
                                    bottom = 8.dp, start = 2.dp))
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White.copy(alpha = 0.07f))
                                    .border(1.dp,
                                        Color.White.copy(alpha = 0.10f),
                                        RoundedCornerShape(16.dp))
                                    .clickable {
                                        if (bmChapter == chapterIndex) {
                                            // 同章书签：直接按 percent 恢复位置
                                            percent = bmPercent
                                            restorePercent = bmPercent
                                            restorePending = bmPercent > 0
                                            scrollNonce++
                                            tocOpen = false
                                        } else {
                                            percents[bmChapter] = bmPercent
                                            jumpTo(bmChapter)
                                        }
                                    }
                                    .padding(horizontal = 14.dp,
                                        vertical = 12.dp)) {
                                Text("第 ${bmChapter + 1} 章 · " +
                                    chapters[bmChapter].title,
                                    color = Color.White, fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                        .padding(end = 8.dp))
                                Text("跳转 $bmPercent%", fontSize = 12.sp,
                                    color = Color(0xFF9BA1B5),
                                    modifier = Modifier.padding(end = 8.dp))
                                ReaderPill("取消", selected = false,
                                    ink = Color.White, compact = true) {
                                    bookmark = null
                                    prefs.edit().remove(
                                        "bookmark|${item.ref.sourceId}|" +
                                            item.ref.rawId).apply()
                                }
                            }
                        }
                        // 继续阅读金钮恒显：回到续读点（最远章 furthest 的
                        // 独立位置，P1-23）；已在续读章时点按只关抽屉
                        Box(contentAlignment = Alignment.Center,
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 14.dp).height(48.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(accent)
                                .clickable {
                                    if (furthest != chapterIndex)
                                        jumpTo(furthest)
                                    else tocOpen = false
                                }) {
                            Text("继续阅读 · 第${furthest + 1}章 " +
                                "${percents[furthest] ?: percent}%",
                                color = Color(0xFF221A08), fontSize = 14.sp,
                                fontWeight = androidx.compose.ui.text.font
                                    .FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

/** 图集全屏查看：左右滑动切换，保存到相册（加密图先解密再存）。 */
@Composable
internal fun ImageGallery(images: List<String>, startIndex: Int, title: String,
    referer: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(
        initialPage = startIndex.coerceIn(0, images.lastIndex)) { images.size }
    var saving by remember { mutableStateOf(false) }
    var savingAll by remember { mutableStateOf<Int?>(null) }
    // 捏合/双击缩放（P2-28）：缩放中禁用翻页，换页复位
    var zoomScale by remember { mutableStateOf(1f) }
    var zoomOffset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(pagerState.currentPage) {
        zoomScale = 1f; zoomOffset = Offset.Zero
    }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        zoomScale = (zoomScale * zoomChange).coerceIn(1f, 5f)
        zoomOffset = if (zoomScale <= 1.01f) Offset.Zero else zoomOffset + panChange
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onClose,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false,
            // 与小说阅读 Dialog 一致 edge-to-edge：原默认 true 时 Dialog
            // 窗口自行 fit 系统栏、安全区 inset 不下发到 Compose，
            // 底部 safeDrawingPadding 实测为 0，按钮行贴到屏幕底边
            // 被系统导航栏截断只露上半。false 后 inset 正常下发，
            // 黑底延伸到系统栏之下，内容靠 padding 避让（见下方）。
            decorFitsSystemWindows = false)) {
        val dialogWindow =
            (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.let { w ->
                // edge-to-edge 复核（批次B）：decorFitsSystemWindows
                // =false 已使 Dialog 栏透明，弃用的栏色 setter 在
                // targetSdk 35+ 被忽略，删除；只保留图标明暗。
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    // 黑底全屏：状态栏/导航栏图标恒浅色
                    val mask = android.view.WindowInsetsController
                        .APPEARANCE_LIGHT_STATUS_BARS or
                        android.view.WindowInsetsController
                            .APPEARANCE_LIGHT_NAVIGATION_BARS
                    w.insetsController?.setSystemBarsAppearance(0, mask)
                }
            }
        }
        Surface(color = androidx.compose.ui.graphics.Color.Black, modifier = Modifier.fillMaxSize()) {
            // 设计稿 15 屏：全屏图 + 右上玻璃页码胶囊（避状态栏安全区）
            // + 底部居中玻璃胶囊按钮行，无白底/实色工具栏
            fun pill(enabled: Boolean = true): Modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(Color.Black.copy(alpha = if (enabled) 0.45f else 0.25f))
                .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(999.dp))
            Box(Modifier.fillMaxSize()) {
                androidx.compose.foundation.pager.HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = zoomScale <= 1.01f,
                    modifier = Modifier.fillMaxSize()) { page ->
                    val isCurrent = page == pagerState.currentPage
                    Box(Modifier.fillMaxSize()
                        .transformable(transformState, enabled = isCurrent)
                        .pointerInput(page) {
                            detectTapGestures(onDoubleTap = {
                                if (zoomScale > 1.01f) {
                                    zoomScale = 1f; zoomOffset = Offset.Zero
                                } else zoomScale = 2.5f
                            })
                        }) {
                        CoverImage(images[page], title, referer,
                            Modifier.fillMaxSize().graphicsLayer {
                                if (isCurrent) {
                                    scaleX = zoomScale; scaleY = zoomScale
                                    translationX = zoomOffset.x
                                    translationY = zoomOffset.y
                                }
                            }, contentScale = ContentScale.Fit,
                            tier = CoverTier.FULL)
                    }
                }
                Text("${pagerState.currentPage + 1} / ${images.size}",
                    color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.TopEnd)
                        .safeDrawingPadding().padding(top = 14.dp, end = 14.dp)
                        .then(pill())
                        .padding(horizontal = 12.dp, vertical = 5.dp))
                Column(horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.align(Alignment.BottomCenter)
                        // 显式避导航栏（手势条/三键）+ 底部留白 20dp：
                        // 提示文字与按钮行完整显示，不贴底不被截断
                        .navigationBarsPadding()
                        .padding(start = 14.dp, end = 14.dp,
                            top = 14.dp, bottom = 20.dp)) {
                    Text("左右滑动切换 · 双击/捏合缩放",
                        color = Color.White.copy(alpha = 0.6f),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(bottom = 10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp,
                        Alignment.CenterHorizontally)) {
                        Text(if (saving) "保存中…" else "保存到相册",
                            color = Color.White, fontSize = 14.sp,
                            modifier = pill(!saving && savingAll == null)
                                .clickable(enabled = !saving && savingAll == null) {
                                    saving = true
                                    // 点击同步捕获目标图，协程内不再读 currentPage 防存错图（P2-25）
                                    val target = images[pagerState.currentPage]
                                    appScope.launch {
                                        val err = saveGalleryImage(context, target, referer)
                                        saving = false
                                        android.widget.Toast.makeText(context,
                                            if (err == null) "已保存到相册 Pictures/YueYing"
                                            else "保存失败：$err",
                                            android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                                .padding(horizontal = 18.dp, vertical = 11.dp))
                        Text(savingAll?.let { "保存中 ${it + 1}/${images.size}" }
                            ?: "保存全部",
                            color = Color.White, fontSize = 14.sp,
                            modifier = pill(!saving && savingAll == null)
                                .clickable(enabled = !saving && savingAll == null) {
                                    savingAll = 0
                                    val targets = images.toList()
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
                                }
                                .padding(horizontal = 18.dp, vertical = 11.dp))
                        Text("关闭", color = Color.White, fontSize = 14.sp,
                            modifier = pill().clickable { onClose() }
                                .padding(horizontal = 18.dp, vertical = 11.dp))
                    }
                }
            }
        }
    }
}


internal fun imageTypeOf(b: ByteArray): Pair<String,String>? = when {
    b.size>3 && b[0]==0xFF.toByte() && b[1]==0xD8.toByte() -> "jpg" to "image/jpeg"
    b.size>8 && b[0]==0x89.toByte() && b[1]==0x50.toByte() -> "png" to "image/png"
    b.size>12 && String(b,0,4)=="RIFF" && String(b,8,4)=="WEBP" -> "webp" to "image/webp"
    b.size>6 && String(b,0,3)=="GIF" -> "gif" to "image/gif"
    else -> null
}

/**
 * 下载图片（统一 downloadImageBytes：状态码/请求头/限大小/解密）并存入相册。
 * 返回 null=成功，否则失败原因（不再假成功，P1-24）。
 * API>=29 走 MediaStore+IS_PENDING，失败删条目不留空文件；
 * API<29 无写权限时写应用专属 Pictures 目录（免权限，不必失败）。
 */
internal suspend fun saveGalleryImage(
    context: android.content.Context, rawUrl: String, referer: String): String? {
    val bytes = runCatchingCancellable { downloadImageBytes(rawUrl, referer) }
        .getOrElse { return it.message ?: "下载失败" }
    val (ext, mime) = imageTypeOf(bytes)
        ?: return "返回内容不是图片（可能被站点拦截）"
    val name = "yueying_${System.currentTimeMillis()}.$ext"
    return withContext(Dispatchers.IO) {
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                        "Pictures/YueYing")
                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching "相册写入失败"
                try {
                    val out = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("相册写入失败")
                    out.use { it.write(bytes) }
                    val done = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Images.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                    null
                } catch (e: Exception) {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    e.message ?: "保存失败"
                }
            } else {
                val dir = java.io.File(
                    context.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES),
                    "YueYing").apply { mkdirs() }
                val file = java.io.File(dir, name)
                try {
                    file.outputStream().use { it.write(bytes) }
                    null
                } catch (e: Exception) {
                    file.delete()
                    e.message ?: "保存失败"
                }
            }
        }.getOrElse { it.message ?: "保存失败" }
    }
}
