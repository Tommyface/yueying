package com.yueying.player.ui

/** 专门搜索页面（本源/全源搜索/本地全库），自 HomeScreen.kt 按页面拆分，正文原样搬移、行为不变。状态由 HomeScreen 以 MutableState 提升传入。 */

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import com.yueying.player.ui.icons.YueIcons
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yueying.player.data.db.LocalSearchStore
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.Item
import kotlinx.coroutines.Job

// 专门搜索页面（本源/全源搜索/本地全库）（自 HomeScreen 拆分，正文原样搬移）
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun searchPage(
    adapterState: MutableState<SourceAdapter?>,
    itemsState: MutableState<List<Item>>,
    loadingState: MutableState<Boolean>,
    errorState: MutableState<String?>,
    keywordState: MutableState<String>,
    pageState: MutableState<Int>,
    hasMoreState: MutableState<Boolean>,
    globalModeState: MutableState<Boolean>,
    globalSearchingState: MutableState<Boolean>,
    globalGroupsState: MutableState<List<Pair<SourceAdapter, List<Item>>>>,
    globalDoneState: MutableState<Int>,
    globalTotalState: MutableState<Int>,
    globalJobState: MutableState<kotlinx.coroutines.Job?>,
    globalKeywordState: MutableState<String?>,
    globalGenState: MutableState<Int>,
    localLibModeState: MutableState<Boolean>,
    localLibKeywordState: MutableState<String?>,
    localLibHitsState: MutableState<List<LocalSearchStore.Hit>>,
    localLibWorksState: MutableState<Map<String, List<Item>>>,
    localLibSearchingState: MutableState<Boolean>,
    localSearchKeywordState: MutableState<String?>,
    searchHistoryState: MutableState<List<String>>,
    visibleAdapters: List<SourceAdapter>,
    globalSearchScroll: LazyListState,
    localSearchGridState: LazyGridState,
    onOpen: (SourceAdapter, Item) -> Unit,
    clearSearchHistory: () -> Unit,
    loadFn: (Boolean, Boolean) -> Unit,
    runSearch: () -> Unit,
    closeSearch: () -> Unit,
) {
    var adapter by adapterState
    var items by itemsState
    var loading by loadingState
    var error by errorState
    var keyword by keywordState
    var page by pageState
    var hasMore by hasMoreState
    var globalMode by globalModeState
    var globalSearching by globalSearchingState
    var globalGroups by globalGroupsState
    var globalDone by globalDoneState
    var globalTotal by globalTotalState
    var globalJob by globalJobState
    var globalKeyword by globalKeywordState
    var globalGen by globalGenState
    var localLibMode by localLibModeState
    var localLibKeyword by localLibKeywordState
    var localLibHits by localLibHitsState
    val localLibWorks by localLibWorksState
    // works 选源弹窗（阶段3）：多源作品点开先选源
    var workPicker by remember { mutableStateOf<List<Item>?>(null) }
    var localLibSearching by localLibSearchingState
    var localSearchKeyword by localSearchKeywordState
    var searchHistory by searchHistoryState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    // predictive back（批次B）：跟手横移预览回首页
    val searchBackState = rememberPredictiveBack(enabled = true) {
        closeSearch() }
    Surface(modifier = Modifier.fillMaxSize()
        .predictiveBackPage(searchBackState).yueBackground(),
        color = Color.Transparent) {
        Column(Modifier.fillMaxSize().yueBackground().yueSafePadding()
            .padding(horizontal = yueContentSidePadding())) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    .glassSurface(RoundedCornerShape(999.dp))
                    .padding(horizontal = 14.dp, vertical = 7.dp)) {
                Box(contentAlignment = Alignment.Center,
                    modifier = Modifier.size(32.dp).clickable { closeSearch() }) {
                    Icon(YueIcons.ArrowBack, contentDescription = "返回",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp))
                }
                Text("搜索", style = MaterialTheme.typography.titleLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    modifier = Modifier.padding(start = 4.dp))
            }
            // 设计稿 14 屏：单条玻璃胶囊，输入无边框、金色「搜」嵌在胶囊内
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp).fillMaxWidth()
                    .glassSurface(RoundedCornerShape(999.dp))
                    .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)) {
                // 无边框输入嵌进胶囊（OutlinedTextField 最小高 56 会把胶囊撑厚）
                Box(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
                    if (keyword.isEmpty()) Text(
                        when {
                            localLibMode ->
                                "本地全库搜索（快照/收藏/历史，支持拼音首字母）"
                            globalMode -> "全源搜索（含 TVBox/手动/导入源，只搜当前模式）"
                            else -> "在「${adapter?.manifest?.name ?: ""}」中搜索"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BasicTextField(keyword, { keyword = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(
                            MaterialTheme.colorScheme.primary),
                        // 键盘搜索键直接执行（P3-1）
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(
                            onSearch = { runSearch() }),
                        modifier = Modifier.fillMaxWidth())
                }
                Button(onClick = { runSearch() },
                    shape = RoundedCornerShape(999.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 9.dp),
                    modifier = Modifier.height(42.dp)) {
                    Icon(YueIcons.Search, contentDescription = "搜索",
                        modifier = Modifier.size(18.dp).padding(end = 4.dp))
                    Text("搜")
                }
            }
            if (searchHistory.isNotEmpty()) {
                // 设计稿 14 屏：grp 小标题 + 历史胶囊流，「清除」同为胶囊排在末尾
                Text("搜索历史", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 14.dp, bottom = 8.dp, start = 2.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 6.dp)) {
                    searchHistory.forEach { h ->
                        YueChip(selected = h == keyword.trim(),
                            onClick = { keyword = h; runSearch() },
                            label = { Text(h) })
                    }
                    YueChip(selected = false,
                        onClick = { clearSearchHistory() },
                        label = { Text("清除",
                            color = MaterialTheme.colorScheme.primary) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp)) {
                // P1-15：本源无 SEARCH 能力时不展示「本源」切换（恒全库）
                if (adapter?.manifest?.has(Capability.SEARCH) == true) {
                    YueChip(selected = !globalMode && !localLibMode, onClick = {
                        if (globalMode || localLibMode) {
                            globalMode = false; localLibMode = false
                            globalGen++; globalJob?.cancel(); globalSearching = false
                            if (keyword.isNotBlank()) runSearch()
                        }
                    }, label = { Text(if (adapter?.searchLocalOnly == true) "本源·本地匹配" else "本源") })
                }
                YueChip(selected = globalMode && !localLibMode, onClick = {
                    if (!globalMode || localLibMode) {
                        globalMode = true; localLibMode = false
                        if (keyword.isNotBlank()) runSearch()
                    }
                }, label = { Text("全源搜索") })
                // 本地全库（P2-26）：FTS5 索引离线搜，不发网络请求
                YueChip(selected = localLibMode, onClick = {
                    if (!localLibMode) {
                        localLibMode = true; globalMode = false
                        globalGen++; globalJob?.cancel(); globalSearching = false
                        if (keyword.isNotBlank()) runSearch()
                    }
                }, label = { Text("本地库") })
            }
            // 设计稿 14 屏：已搜计数为 chips 下方一行小字，不与 chips 挤行
            if (globalMode && globalKeyword != null) {
                Text("已搜「$globalKeyword」$globalDone/$globalTotal 源 · " +
                    "${globalGroups.sumOf { it.second.size }} 条" +
                    if (keyword.trim() != globalKeyword) "（关键词已修改，点「搜」查看新结果）" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
            }
            if ((globalMode && globalSearching && globalGroups.isNotEmpty()) ||
                (!globalMode && loading && items.isNotEmpty() &&
                    localSearchKeyword != null))
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            when {
                localLibMode -> {
                    when {
                        localLibKeyword == null -> Text(
                            "输入关键词，点「搜」在本地索引中搜索" +
                                "（已见过的快照/详情/收藏/历史，支持拼音首字母）",
                            modifier = Modifier.padding(top = 24.dp))
                        localLibSearching && localLibHits.isEmpty() -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 24.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp))
                            Text("  正在搜索本地库…",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        localLibHits.isEmpty() -> Text(
                            "本地库无结果，先浏览/收藏一些内容再搜，或换个关键词",
                            modifier = Modifier.padding(top = 24.dp))
                        else -> Column(Modifier.weight(1f)) {
                            Text("「${localLibKeyword ?: ""}」· 本地库 · " +
                                "${localLibHits.size} 条" +
                                if (keyword.trim() != localLibKeyword)
                                    "（关键词已修改，点「搜」查看新结果）" else "",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme
                                    .onSurfaceVariant,
                                modifier = Modifier.padding(
                                    top = 14.dp, start = 2.dp))
                            // works 聚合（阶段3）：同作品多源命中只出一卡，
                            // 代表条目取最优源成员，点开选源；无 works
                            // 数据时每命中一卡，行为与阶段3 前一致
                            val aggregated = remember(
                                localLibHits, localLibWorks) {
                                val seenWorks = mutableSetOf<String>()
                                localLibHits.mapNotNull { hit ->
                                    val refKey = hit.item.ref.sourceId +
                                        "|" + hit.item.ref.rawId
                                    val members = localLibWorks[refKey]
                                        .orEmpty()
                                    val workKey = if (members.size > 1)
                                        members.map {
                                            it.ref.sourceId + "|" +
                                                it.ref.rawId }
                                            .sorted().joinToString(",")
                                        else refKey
                                    if (!seenWorks.add(workKey)) null
                                    else hit to members
                                }
                            }
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(104.dp) /* 大屏增列，手机仍 3 列（批次B） */,
                                contentPadding = PaddingValues(
                                    vertical = 12.dp, horizontal = 2.dp),
                                horizontalArrangement =
                                    Arrangement.spacedBy(YueCard.GRID_H_SPACING),
                                verticalArrangement =
                                    Arrangement.spacedBy(YueCard.GRID_V_SPACING),
                                modifier = Modifier.weight(1f).alpha(
                                    if (keyword.trim() == localLibKeyword)
                                        1f else 0.45f),
                            ) {
                                items(aggregated, key = {
                                    it.first.item.ref.sourceId + "|" +
                                        it.first.item.ref.rawId }) {
                                        (hit, members) ->
                                    val sourceCount = members
                                        .map { it.ref.sourceId }
                                        .distinct().size
                                    val best = members.firstOrNull {
                                        m -> visibleAdapters.any {
                                            it.manifest.id ==
                                                m.ref.sourceId } }
                                    val display = best ?: hit.item
                                    val a = visibleAdapters.firstOrNull {
                                        it.manifest.id ==
                                            display.ref.sourceId }
                                    val marks = buildString {
                                        append(a?.manifest?.name
                                            ?: display.ref.sourceId)
                                        if (sourceCount > 1)
                                            append(" · ${sourceCount}源可选")
                                        if (hit.fromFavorite) append(" · 收藏")
                                        if (hit.fromHistory) append(" · 历史")
                                    }
                                    PosterCard(
                                        display.copy(subtitle = marks),
                                        a?.manifest?.baseUrls
                                            ?.firstOrNull() ?: "",
                                        articleBadge = a != null &&
                                            Capability.ARTICLE in
                                                a.manifest.capabilities,
                                        sourceCount = sourceCount) {
                                        if (sourceCount > 1)
                                            workPicker = members
                                        else a?.let { onOpen(it, display) }
                                    }
                                }
                            }
                        }
                    }
                }
                globalMode -> {
                    if (globalGroups.isEmpty() && !globalSearching) {
                        Text(when {
                            globalKeyword == null ->
                                "输入关键词，点「搜」并发搜索全部源（含 TVBox/手动/导入源，只搜当前模式）"
                            globalTotal == 0 -> "当前模式暂无可搜索的源"
                            else -> "全源无结果，换个关键词试试"
                        }, modifier = Modifier.padding(top = 24.dp))
                    } else {
                        LazyColumn(state = globalSearchScroll,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            items(globalGroups, key = { it.first.manifest.id }) { (a, found) ->
                                Column {
                                    // grp 分组头（设计稿 14 屏）：小字灰、上14下8
                                    Text("${a.manifest.name} · ${found.size} 条",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            top = 14.dp, bottom = 8.dp, start = 2.dp))
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        items(found, key = { it.ref.sourceId + "|" + it.ref.rawId }) { item ->
                                            PosterCard(item,
                                                a.manifest.baseUrls.firstOrNull() ?: "",
                                                compact = true,
                                                modifier = Modifier.width(86.dp)) {
                                                onOpen(a, item)
                                            }
                                        }
                                    }
                                }
                            }
                            if (globalSearching) item {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(18.dp))
                                    Text("  正在搜索其余源…",
                                        style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                adapter == null -> Text("当前模式暂无可用源，先到「我的」添加源或导入订阅",
                    modifier = Modifier.padding(top = 24.dp))
                localSearchKeyword == null -> Text(
                    "输入关键词，点「搜」在「${adapter?.manifest?.name ?: "本源"}」中搜索",
                    modifier = Modifier.padding(top = 24.dp))
                loading && items.isEmpty() -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 24.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp))
                    Text("  正在搜索…", style = MaterialTheme.typography.bodySmall)
                }
                error != null && items.isEmpty() -> Column(Modifier.padding(top = 24.dp)) {
                    Text("加载失败：$error")
                    Button(onClick = { runSearch() },
                        modifier = Modifier.padding(top = 8.dp)) { Text("重试") }
                }
                items.isEmpty() && !loading -> Text("本源无结果，换个关键词试试",
                    modifier = Modifier.padding(top = 24.dp))
                else -> Column(Modifier.weight(1f)) {
                    // 结果标注已搜词；改词未重搜时置灰提示（P2-4），失败保留旧结果（P2-5）
                    Text("「${localSearchKeyword ?: ""}」· ${adapter?.manifest?.name ?: "本源"} · ${items.size} 条" +
                        if (keyword.trim() != localSearchKeyword)
                            "（关键词已修改，点「搜」查看新结果）" else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 14.dp, start = 2.dp))
                    if (error != null) Row(
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("搜索失败：$error",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { runSearch() }) { Text("重试") }
                    }
                    val nearSearchEnd by remember(localSearchGridState, items.size) {
                        derivedStateOf {
                            val info = localSearchGridState.layoutInfo
                            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
                            info.totalItemsCount > 0 && last >= info.totalItemsCount - 10
                        }
                    }
                    LaunchedEffect(nearSearchEnd, hasMore, loading, items.size,
                        localSearchKeyword) {
                        // 关键词已改未重搜时不自动翻页，防新词第2页拼到旧结果
                        if (nearSearchEnd && hasMore && !loading && error == null && items.isNotEmpty() &&
                            keyword.trim() == localSearchKeyword)
                            load(search = true, more = true)
                    }
                    LazyVerticalGrid(
                        state = localSearchGridState,
                        columns = GridCells.Adaptive(104.dp) /* 大屏增列，手机仍 3 列（批次B） */,
                        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 2.dp),
                        horizontalArrangement =
                            Arrangement.spacedBy(YueCard.GRID_H_SPACING),
                        verticalArrangement =
                            Arrangement.spacedBy(YueCard.GRID_V_SPACING),
                        modifier = Modifier.weight(1f).alpha(
                            if (keyword.trim() == localSearchKeyword) 1f else 0.45f),
                    ) {
                        items(items, key = { it.ref.sourceId + "|" + it.ref.rawId }) { item ->
                            PosterCard(item,
                                adapter?.manifest?.baseUrls?.firstOrNull() ?: "",
                                articleBadge = adapter != null &&
                                    Capability.ARTICLE in
                                        adapter!!.manifest.capabilities) {
                                adapter?.let { onOpen(it, item) }
                            }
                        }
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(contentAlignment = Alignment.Center,
                                modifier = Modifier.fillMaxWidth()
                                    .padding(vertical = 14.dp)) {
                                when {
                                    loading -> Row(
                                        verticalAlignment = Alignment.CenterVertically) {
                                        CircularProgressIndicator(Modifier.size(18.dp))
                                        Text("  加载中…",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme
                                                .onSurfaceVariant)
                                    }
                                    hasMore -> Text("上滑加载更多",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant)
                                    page > 1 -> Text("没有更多了",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    workPicker?.let { members ->
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { workPicker = null },
            properties = yueDialogProperties()) {
            Surface(shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
                    .glassSurface(RoundedCornerShape(20.dp))) {
                Column(Modifier.padding(18.dp)) {
                    Text("选择源（默认最优在前）",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = androidx.compose.ui.text.font
                            .FontWeight.Bold)
                    members.forEach { member ->
                        val a = visibleAdapters.firstOrNull {
                            it.manifest.id == member.ref.sourceId }
                        if (a != null) {
                            Column(Modifier.fillMaxWidth().clickable {
                                workPicker = null
                                onOpen(a, member)
                            }.padding(vertical = 10.dp)) {
                                Text(a.manifest.name,
                                    style = MaterialTheme.typography
                                        .bodyLarge)
                                Text(member.title +
                                    (member.subtitle?.let { " · $it" }
                                        ?: ""),
                                    style = MaterialTheme.typography
                                        .bodySmall,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = { workPicker = null },
                        modifier = Modifier.padding(top = 6.dp)) {
                        Text("取消")
                    }
                }
            }
        }
    }

}
