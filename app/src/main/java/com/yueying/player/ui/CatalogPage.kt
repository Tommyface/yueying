package com.yueying.player.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.CacheAccounting
import com.yueying.player.data.catalog.CatalogStats
import com.yueying.player.data.catalog.CatalogStore
import com.yueying.player.data.catalog.CatalogSync
import com.yueying.player.data.catalog.SyncState
import com.yueying.player.data.catalog.SyncStatus
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地目录库页（阶段 1+2）：手动更新按钮只同步当前模式可见源；
 * 头部增量（锚点停扫）与有界深挖（全分页+断点续跑）两档。
 * 统计/状态只查当前模式可见源，另一模式源名与计数不出现。
 * 同步任务由 HomeScreen 持有（切模式统一取消清场），本页只展示。
 */
@Composable
internal fun HomeCatalogPage(
    context: Context,
    adultMode: Boolean,
    visibleAdapters: List<SourceAdapter>,
    running: Boolean,
    progressText: String?,
    report: CatalogSync.Report?,
    msg: String?,
    tick: Int,
    onStart: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
) {
    var stats by remember(tick, running) { mutableStateOf<CatalogStats?>(null) }
    var states by remember(tick, running) {
        mutableStateOf<List<SyncState>>(emptyList()) }
    var confirmDeep by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearTick by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val visibleIds = visibleAdapters.map { it.manifest.id }.toSet()
    LaunchedEffect(tick, running, clearTick, adultMode) {
        val loaded = runCatchingCancellable {
            withContext(Dispatchers.IO) {
                val store = CatalogStore.open(context)
                store.stats(visibleIds, adultMode) to
                    store.syncStates(visibleIds)
            }
        }.getOrNull()
        if (loaded != null) { stats = loaded.first; states = loaded.second }
    }
    fun fmtTime(ms: Long): String = if (ms <= 0) "从未"
        else SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ms))
    val resumable = states.count {
        it.status == SyncStatus.PARTIAL || it.status == SyncStatus.RUNNING ||
            it.status == SyncStatus.FAILED
    }
    minePage("本地目录库", onClose) {
        Text(
            "把当前模式 ${visibleAdapters.size} 个源的列表目录存到本地，" +
                "发现页与本地搜索先读本地库；详情打开时懒加载，封面只存地址。" +
                "另一模式的源不在此更新或展示。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 2.dp, bottom = 10.dp),
        )
        val st = stats
        MineInfoRow(
            "目录库",
            subtitle = if (st == null) "统计中…" else
                "条目 ${st.itemCount} · 分类 ${st.categoryCount} · " +
                    "源 ${st.sourceCount} · 作品 ${st.workCount}" +
                    "（多源 ${st.multiSourceWorkCount}）" +
                    " · 上次同步 ${fmtTime(st.lastSyncAt)}" +
                    if (resumable > 0) " · $resumable 个分类可断点续跑" else "",
            detail = if (st == null) "…" else CacheAccounting.formatBytes(st.dbBytes),
            selected = true,
        )
        if (running) {
            MineInfoRow("正在更新", subtitle = progressText ?: "准备中…",
                detail = "前台运行", subtitleMaxLines = 2)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(start = 2.dp, bottom = 10.dp)) {
                MineGlassPill("暂停更新") { onCancel() }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(start = 2.dp, bottom = 8.dp)) {
                MineGoldPill("更新头部（增量）") {
                    confirmDeep = false; onStart(false)
                }
                MineGlassPill(
                    if (confirmDeep) "确认深挖？" else "深挖全部分页") {
                    // 深挖请求量大：二次确认（计量网络尤其），
                    // 有界上限每分类 50 页/每源 5000 条，可暂停续跑
                    if (confirmDeep) { confirmDeep = false; onStart(true) }
                    else confirmDeep = true
                }
            }
            Text(
                "头部增量：每分类扫到连续未变页即停，日常更新用这个。" +
                    "深挖：逐分类全分页（每分类上限 50 页、每源 5000 条），" +
                    "中断后再次深挖从检查点续跑，完整扫完才清理下架条目。" +
                    "更新在前台运行，离开应用会暂停。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp, bottom = 10.dp),
            )
        }
        msg?.let {
            Text(it, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp, bottom = 10.dp))
        }
        report?.let { r ->
            MineGroupLabel("上次更新报告")
            MineInfoRow(
                if (r.deep) "深挖" else "头部增量",
                subtitle = "完成 ${r.completeSources} 源 · 失败/被拦 " +
                    "${r.failedSources} 源 · 新增 ${r.inserted} · " +
                    "变更 ${r.changed} · 扫到 ${r.itemsSeen} 条",
                detail = fmtTime(r.finishedAt),
            )
            val nameById = visibleAdapters.associate {
                it.manifest.id to it.manifest.name }
            r.sources.filter { it.sourceId in nameById }
                .sortedBy { it.outcome.ordinal }.take(30).forEach { s ->
                    MineInfoRow(
                        nameById[s.sourceId] ?: s.sourceId,
                        subtitle = buildString {
                            append(
                                when (s.outcome) {
                                    CatalogSync.SourceOutcome.COMPLETE -> "完整"
                                    CatalogSync.SourceOutcome.PARTIAL -> "部分"
                                    CatalogSync.SourceOutcome.FAILED -> "失败"
                                    CatalogSync.SourceOutcome.BLOCKED -> "被拦/需登录"
                                    CatalogSync.SourceOutcome
                                        .SKIPPED_NOT_VISIBLE -> "已跳过"
                                })
                            append(" · 分类 ${s.categoriesSynced}/" +
                                "${s.categoriesTotal} · ${s.pages} 页 · " +
                                "新增 ${s.inserted} · 变更 ${s.changed}")
                            if (s.resumed) append(" · 已续跑")
                            if (s.sweptItems > 0)
                                append(" · 清理下架 ${s.sweptItems}")
                            s.error?.let { append(" · $it") }
                        },
                        detail = "${s.itemsSeen} 条",
                        subtitleMaxLines = 3,
                    )
                }
        }
        if (states.isNotEmpty()) {
            MineGroupLabel("各源同步状态（当前模式）")
            val nameById = visibleAdapters.associate {
                it.manifest.id to it.manifest.name }
            states.groupBy { it.sourceId }.entries
                .filter { it.key in nameById }
                .sortedByDescending { e -> e.value.maxOf { it.lastSyncAt } }
                .take(30).forEach { (sourceId, list) ->
                    val last = list.maxOf { it.lastSyncAt }
                    val complete = list.count {
                        it.status == SyncStatus.COMPLETE }
                    val partial = list.count {
                        it.status == SyncStatus.PARTIAL ||
                            it.status == SyncStatus.RUNNING }
                    val failed = list.count {
                        it.status == SyncStatus.FAILED ||
                            it.status == SyncStatus.BLOCKED }
                    MineInfoRow(
                        nameById[sourceId] ?: sourceId,
                        subtitle = "分类 ${list.size} · 完整 $complete · " +
                            "部分 $partial · 失败 $failed · " +
                            "上次 ${fmtTime(last)}",
                        detail = "${list.sumOf { it.itemsSeen }} 条",
                    )
                }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 2.dp, top = 6.dp, bottom = 10.dp)) {
            MineGlassPill(
                if (confirmClear) "确认清空当前模式目录？" else "清空当前模式目录",
                enabled = !running,
            ) {
                if (!confirmClear) {
                    confirmClear = true
                } else {
                    confirmClear = false
                    // 只删当前模式可见源目录，另一模式不动；
                    // 收藏/历史/源配置不受影响，可重新更新重建
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                CatalogStore.open(context)
                                    .deleteSources(visibleIds)
                            }
                        }
                        clearTick++
                    }
                }
            }
        }
        Text(
            "清空后发现页回到快照+联网加载，重新点更新即可重建。" +
                "目录库不进备份导出。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(start = 2.dp),
        )
    }
}
