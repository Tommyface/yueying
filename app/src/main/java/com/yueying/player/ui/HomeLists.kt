package com.yueying.player.ui

/** 首页列表页（收藏/历史/书架/发现），自 HomeScreen.kt 按页面拆分，正文原样搬移、行为不变。状态由 HomeScreen 以 MutableState 提升传入。 */

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.db.LocalSearchStore
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.Item
import com.yueying.player.ui.CoverTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 收藏列表（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun ColumnScope.HomeFavoritesList(
    context: Context,
    adultModeState: MutableState<Boolean>,
    listKeywordState: MutableState<String>,
    favoritesState: MutableState<List<Favorite>>,
    lastRowActionAtState: MutableState<Long>,
    adapters: List<SourceAdapter>,
    favoritesScroll: ScrollState,
    isAdultFavorite: (Favorite) -> Boolean,
    onOpen: (SourceAdapter, Item) -> Unit,
) {
    var adultMode by adultModeState
    var listKeyword by listKeywordState
    var favorites by favoritesState
    var lastRowActionAt by lastRowActionAtState
    Column(Modifier.weight(1f).padding(top = 8.dp).verticalScroll(favoritesScroll).padding(bottom = 84.dp)) {
        // 追剧只列影视收藏；图文/小说源（ARTICLE 能力）的收藏在书架。
        // 源已删除无法判定能力的收藏仍留追剧（可在此取消，不消失）
        val modeFavorites = favorites.filter { f ->
            isAdultFavorite(f) == adultMode &&
                adapters.firstOrNull { it.manifest.id == f.sourceId }
                    ?.manifest?.has(Capability.ARTICLE) != true
        }
        val shown = modeFavorites.filter { titleMatches(it.title, listKeyword) }
        if (shown.isEmpty()) Text(if (modeFavorites.isEmpty())
            "暂无追剧，详情页点「收藏」添加；小说/图文收藏在「书架」"
            else "无匹配追剧（支持拼音首字母）")
        shown.forEach { f ->
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                    .glassSurface(RoundedCornerShape(YueCard.ROW_RADIUS))
                    .clickable {
                        adapters.firstOrNull { it.manifest.id == f.sourceId }?.let { a ->
                            onOpen(a, Item(com.yueying.player.domain.model.ItemRef(f.sourceId, f.rawId), f.title, f.coverUrl))
                        }
                    }.padding(11.dp)) {
                CoverImage(f.coverUrl, f.title,
                    adapters.firstOrNull { it.manifest.id == f.sourceId }
                        ?.manifest?.baseUrls?.firstOrNull() ?: "",
                    Modifier.width(YueCard.ROW_COVER_W)
                        .height(YueCard.ROW_COVER_H)
                        .clip(RoundedCornerShape(YueCard.ROW_COVER_RADIUS)),
                    tier = CoverTier.ROW)
                Column(Modifier.weight(1f).padding(start = 13.dp, end = 10.dp)) {
                    Text(f.title, fontSize = 15.sp, lineHeight = 20.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(adapters.firstOrNull { it.manifest.id == f.sourceId }?.manifest?.name ?: f.sourceId,
                        fontSize = 12.sp, lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 3.dp))
                    when {
                        f.latest > f.total && f.total > 0 -> Text("更新至第${f.latest}集",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium)
                        f.total > 0 -> Text("已看${f.watched}/${f.total}集",
                            style = MaterialTheme.typography.labelSmall)
                    }
                    if (f.total > 0) {
                        Box(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { (f.watched.toFloat() / f.total).coerceIn(0f, 1f) },
                            color = Color(0xFFE8B34B),
                            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                            modifier = Modifier.fillMaxWidth().height(4.dp)
                                .clip(RoundedCornerShape(999.dp)))
                    }
                }
                if (f.latest > f.total && f.total > 0) Box(
                    Modifier.padding(end = 8.dp).size(9.dp).clip(androidx.compose.foundation.shape.CircleShape)
                        .background(Color(0xFFFF5A5A)))
                OutlinedButton(onClick = {
                    // 取消后下一行上移，400ms 内第二下不连删（P2-15）
                    val now = System.currentTimeMillis()
                    if (now - lastRowActionAt < 400) return@OutlinedButton
                    lastRowActionAt = now
                    favorites = mutateFavorites(context) { list ->
                        list.removeAll {
                            it.sourceId == f.sourceId && it.rawId == f.rawId }
                    }
                }) { Text("取消") }
            }
        }
    }
}

// 历史列表（追剧页右上角入口的全屏页内嵌；embedded 时外层
// minePage 已滚动，本列表不再嵌套 verticalScroll）
@Composable
internal fun HomeHistoryList(
    context: Context,
    adultModeState: MutableState<Boolean>,
    listKeywordState: MutableState<String>,
    lastRowActionAtState: MutableState<Long>,
    adapters: List<SourceAdapter>,
    history: List<HistoryEntity>,
    scope: CoroutineScope,
    historyScroll: ScrollState,
    isAdultId: (String) -> Boolean,
    onOpen: (SourceAdapter, Item) -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    var adultMode by adultModeState
    var listKeyword by listKeywordState
    var lastRowActionAt by lastRowActionAtState
    Column(modifier.padding(top = 8.dp)
        .then(if (embedded) Modifier else Modifier.verticalScroll(historyScroll))
        .padding(bottom = if (embedded) 0.dp else 84.dp)) {
        val modeHistory = history.filter { isAdultId(it.sourceId) == adultMode }
        val shownHistory = modeHistory.filter { titleMatches(it.title, listKeyword) }
        if (shownHistory.isEmpty()) Text(if (modeHistory.isEmpty())
            "暂无播放历史" else "无匹配历史（支持拼音首字母）")
        if (modeHistory.isNotEmpty()) {
            var confirmClear by remember(adultMode) { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                Text(if (modeHistory.size >= 100)
                    "最近 ${modeHistory.size} 条" else "共 ${modeHistory.size} 条",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    if (!confirmClear) confirmClear = true
                    else {
                        confirmClear = false
                        val mode = adultMode
                        scope.launch {
                            // 全表按模式清：modeHistory 只是 observeAll
                            // 的前 100 条，只删它们会让更早历史重现
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    UserDataStore.clearHistoryWhere(
                                        context, isAdultId, mode)
                                }
                            }
                        }
                    }
                }) { Text(if (confirmClear) "确认清空本模式？" else "清空") }
            }
        }
        shownHistory.forEach { h ->
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                    .glassSurface(RoundedCornerShape(YueCard.ROW_RADIUS))
                    .clickable {
                        adapters.firstOrNull { it.manifest.id == h.sourceId }?.let { a ->
                            onOpen(a, Item(com.yueying.player.domain.model.ItemRef(h.sourceId, h.itemId), h.title, h.coverUrl))
                        }
                    }.padding(11.dp)) {
                CoverImage(h.coverUrl, h.title,
                    adapters.firstOrNull { it.manifest.id == h.sourceId }
                        ?.manifest?.baseUrls?.firstOrNull() ?: "",
                    Modifier.width(YueCard.ROW_COVER_W)
                        .height(YueCard.ROW_COVER_H)
                        .clip(RoundedCornerShape(YueCard.ROW_COVER_RADIUS)),
                    tier = CoverTier.ROW)
                Column(Modifier.weight(1f).padding(start = 13.dp, end = 10.dp)) {
                    Text(h.title, fontSize = 15.sp, lineHeight = 20.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${adapters.firstOrNull { it.manifest.id == h.sourceId }?.manifest?.name ?: h.sourceId} · ${h.episodeName}" +
                        if (h.durationMs > 0) " · ${(h.positionMs * 100 / h.durationMs).coerceIn(0, 100)}%" else "",
                        fontSize = 12.sp, lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp))
                    if (h.durationMs > 0) {
                        Box(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { (h.positionMs.toFloat() / h.durationMs).coerceIn(0f, 1f) },
                            color = Color(0xFFE8B34B),
                            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                            modifier = Modifier.fillMaxWidth().height(4.dp)
                                .clip(RoundedCornerShape(999.dp)))
                    }
                }
                // 单条删除全行可用（含源已删除点不动的条目，P2-11）
                OutlinedButton(onClick = {
                    val now = System.currentTimeMillis()
                    if (now - lastRowActionAt < 400) return@OutlinedButton
                    lastRowActionAt = now
                    scope.launch {
                        AppDatabase.get(context).historyDao().delete(h.key)
                        withContext(Dispatchers.IO) {
                            LocalSearchStore.indexHistoryFlags(context)
                        }
                    }
                }) { Text("删除") }
            }
        }
    }
}

// 书架列表（原历史 tab 位）：小说/图文阅读进度（ReaderProgress）
// 与收藏的书合并展示，同书去重（进度在前、收藏未读在后）；
// 模式隔离与追剧/历史同纪律（收藏落盘标记优先、进度按源判定、
// 未知源 fail-closed 按成人）。点行进详情续读。
@Composable
internal fun ColumnScope.HomeBookshelfList(
    context: Context,
    adultModeState: MutableState<Boolean>,
    listKeywordState: MutableState<String>,
    favoritesState: MutableState<List<Favorite>>,
    bookshelfTickState: MutableState<Int>,
    lastRowActionAtState: MutableState<Long>,
    adapters: List<SourceAdapter>,
    scope: CoroutineScope,
    bookshelfScroll: ScrollState,
    isAdultId: (String) -> Boolean,
    isAdultFavorite: (Favorite) -> Boolean,
    onOpen: (SourceAdapter, Item) -> Unit,
) {
    var adultMode by adultModeState
    var listKeyword by listKeywordState
    var favorites by favoritesState
    var bookshelfTick by bookshelfTickState
    var lastRowActionAt by lastRowActionAtState
    // 阅读进度 IO 读（组合期不读 prefs）；进书架/回前台 tick 重读，
    // 切模式重读后仍按模式过滤，另一模式书名不露
    val readerEntries by androidx.compose.runtime.produceState(
        initialValue = null as List<ReaderContinue>?, adultMode, bookshelfTick) {
        value = runCatching {
            withContext(Dispatchers.IO) { listReaderContinue(context) }
        }.getOrDefault(emptyList())
    }
    Column(Modifier.weight(1f).padding(top = 8.dp)
        .verticalScroll(bookshelfScroll).padding(bottom = 84.dp)) {
        val entries = readerEntries
        if (entries == null) {
            Text("加载书架…", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        val progress = entries.filter { isAdultId(it.sourceId) == adultMode }
        // 收藏的书：图文/小说源收藏，或已有阅读进度的收藏（源已删也算书）
        val bookFavorites = favorites.filter { f ->
            isAdultFavorite(f) == adultMode &&
                (adapters.firstOrNull { it.manifest.id == f.sourceId }
                    ?.manifest?.has(Capability.ARTICLE) == true ||
                    progress.any {
                        it.sourceId == f.sourceId && it.rawId == f.rawId })
        }
        // 合并去重：进度行带上同书收藏标记，收藏未读排在进度之后
        val rows = mutableListOf<Pair<ReaderContinue?, Favorite?>>()
        progress.forEach { r ->
            rows += r to bookFavorites.firstOrNull {
                it.sourceId == r.sourceId && it.rawId == r.rawId }
        }
        bookFavorites.filter { f ->
            progress.none { it.sourceId == f.sourceId && it.rawId == f.rawId }
        }.forEach { rows += null to it }
        val shown = rows.filter {
            titleMatches(it.first?.title ?: it.second!!.title, listKeyword) }
        if (shown.isEmpty()) Text(if (rows.isEmpty())
            "书架暂无书，读小说/图文后进度会出现在这里，详情页点「收藏」也可加入"
            else "无匹配书目（支持拼音首字母）")
        shown.forEach { (r, f) ->
            val sourceId = r?.sourceId ?: f!!.sourceId
            val rawId = r?.rawId ?: f!!.rawId
            val title = r?.title ?: f!!.title
            val coverUrl = f?.coverUrl ?: r?.coverUrl
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                    .glassSurface(RoundedCornerShape(YueCard.ROW_RADIUS))
                    .clickable {
                        adapters.firstOrNull { it.manifest.id == sourceId }
                            ?.let { a ->
                                onOpen(a, Item(
                                    com.yueying.player.domain.model.ItemRef(
                                        sourceId, rawId), title, coverUrl))
                            }
                    }.padding(11.dp)) {
                CoverImage(coverUrl, title,
                    adapters.firstOrNull { it.manifest.id == sourceId }
                        ?.manifest?.baseUrls?.firstOrNull() ?: "",
                    Modifier.width(YueCard.ROW_COVER_W)
                        .height(YueCard.ROW_COVER_H)
                        .clip(RoundedCornerShape(YueCard.ROW_COVER_RADIUS)),
                    tier = CoverTier.ROW)
                Column(Modifier.weight(1f).padding(start = 13.dp, end = 10.dp)) {
                    Text(title, fontSize = 15.sp, lineHeight = 20.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(buildString {
                        append(adapters.firstOrNull {
                            it.manifest.id == sourceId }?.manifest?.name
                            ?: sourceId)
                        if (f != null) append(" · 已收藏")
                        if (r != null && r.chapterTitle.isNotBlank())
                            append(" · ${r.chapterTitle}")
                        if (r == null) append(" · 未读")
                    }, fontSize = 12.sp, lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp))
                    if (r != null) {
                        Text("读到 ${r.percent.coerceIn(0, 100)}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary)
                        Box(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = {
                                (r.percent / 100f).coerceIn(0f, 1f) },
                            color = Color(0xFFE8B34B),
                            trackColor = MaterialTheme.colorScheme.onSurface
                                .copy(alpha = 0.18f),
                            modifier = Modifier.fillMaxWidth().height(4.dp)
                                .clip(RoundedCornerShape(999.dp)))
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    if (f != null) OutlinedButton(onClick = {
                        // 与追剧取消同防连删（P2-15）
                        val now = System.currentTimeMillis()
                        if (now - lastRowActionAt < 400) return@OutlinedButton
                        lastRowActionAt = now
                        favorites = mutateFavorites(context) { list ->
                            list.removeAll {
                                it.sourceId == f.sourceId &&
                                    it.rawId == f.rawId }
                        }
                    }, contentPadding = PaddingValues(
                        horizontal = 12.dp, vertical = 4.dp)) {
                        Text("取消", fontSize = 13.sp)
                    }
                    if (r != null) OutlinedButton(onClick = {
                        val now = System.currentTimeMillis()
                        if (now - lastRowActionAt < 400) return@OutlinedButton
                        lastRowActionAt = now
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    context.getSharedPreferences(
                                        "reader", Context.MODE_PRIVATE)
                                        .edit()
                                        .remove("pos|${r.sourceId}|${r.rawId}")
                                        .commit()
                                }
                            }
                            bookshelfTick++
                        }
                    }, contentPadding = PaddingValues(
                        horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.padding(
                            top = if (f != null) 6.dp else 0.dp)) {
                        Text("删进度", fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

// 发现列表（网格 + 加载更多）（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun ColumnScope.HomeDiscoverList(
    adapterState: MutableState<SourceAdapter?>,
    itemsState: MutableState<List<Item>>,
    loadingState: MutableState<Boolean>,
    errorState: MutableState<String?>,
    categoryState: MutableState<Category?>,
    pageState: MutableState<Int>,
    hasMoreState: MutableState<Boolean>,
    drawerClosedAtState: MutableState<Long>,
    loadErrorMoreState: MutableState<Boolean>,
    discoverGridStates: MutableMap<String, LazyGridState>,
    workCountsState: MutableState<Map<String, Int>>,
    onOpen: (SourceAdapter, Item) -> Unit,
    loadFn: (Boolean, Boolean) -> Unit,
) {
    var adapter by adapterState
    var items by itemsState
    var loading by loadingState
    var error by errorState
    var category by categoryState
    var page by pageState
    var hasMore by hasMoreState
    var drawerClosedAt by drawerClosedAtState
    var loadErrorMore by loadErrorMoreState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    Column(Modifier.weight(1f)) {
      if (loading && items.isNotEmpty()) LinearProgressIndicator(
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
      if (error != null && items.isNotEmpty()) Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
          Text(if (loadErrorMore) "加载更多失败：$error" else "刷新失败：$error",
              color = MaterialTheme.colorScheme.error,
              style = MaterialTheme.typography.bodySmall,
              modifier = Modifier.weight(1f))
          OutlinedButton(onClick = { load(more = loadErrorMore) }) { Text("重试") }
      }
      val discoverGridState = discoverGridStates.getOrPut(
            "${adapter?.manifest?.id}|${category?.id ?: ""}") { LazyGridState() }
      // 触底自动分页：距末尾 3 行内触发下一页（去重在 load 内），
      // 不再靠手动点「加载更多」；loading/hasMore 守卫防叠加请求
      val nearDiscoverEnd by remember(discoverGridState, items.size) {
          derivedStateOf {
              val info = discoverGridState.layoutInfo
              val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
              info.totalItemsCount > 0 && last >= info.totalItemsCount - 10
          }
      }
      LaunchedEffect(nearDiscoverEnd, hasMore, loading, items.size,
          adapter?.manifest?.id, category?.id) {
          if (nearDiscoverEnd && hasMore && !loading && error == null && items.isNotEmpty())
              load(more = true)
      }
      LazyVerticalGrid(
        // 滚动按源+分类保存（P3-3）
        state = discoverGridState,
        columns = GridCells.Adaptive(104.dp) /* 大屏增列，手机仍 3 列（批次B） */,
        contentPadding = PaddingValues(top = 8.dp, bottom = 84.dp),
        horizontalArrangement = Arrangement.spacedBy(YueCard.GRID_H_SPACING),
        verticalArrangement = Arrangement.spacedBy(YueCard.GRID_V_SPACING),
        modifier = Modifier.weight(1f),
    ) {
        items(items, key = { it.ref.sourceId + "|" + it.ref.rawId }) { item ->
            PosterCard(item,
                adapter?.manifest?.baseUrls?.firstOrNull() ?: "",
                articleBadge = adapter != null &&
                    Capability.ARTICLE in adapter!!.manifest.capabilities,
                sourceCount = workCountsState.value[
                    item.ref.sourceId + "|" + item.ref.rawId] ?: 1) {
                if (System.currentTimeMillis() - drawerClosedAt > 300)
                    adapter?.let { onOpen(it, item) }
            }
        }
        // 分页页脚：自动加载中转圈；失败可点重试；到底明示
        item(span = { GridItemSpan(maxLineSpan) }) {
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp))
                        Text("  加载中…", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    error != null && loadErrorMore -> OutlinedButton(
                        onClick = { load(more = true) }) { Text("加载失败，点此重试") }
                    hasMore -> Text("上滑加载更多",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    page > 1 -> Text("没有更多了",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
      }
    }
}
