package com.yueying.player.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.source.LegadoImport
import com.yueying.player.data.source.LegadoSubscription
import com.yueying.player.data.source.LocalRules
import com.yueying.player.data.source.YckRss
import com.yueying.player.data.source.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 点到的 RSS 型 .json 待确认添加（判型结果+链接+兜底名）。 */
private data class PendingRss(
    val cls: YckRss.Classification,
    val url: String,
    val fallbackName: String,
)

/**
 * 源仓库浏览页（RSS 订阅点开后进入，内嵌在书源订阅区）：
 * 以订阅域名为基址原生抓分类页/详情页（不执行站点脚本，
 * 不用 WebView），链接列表点按分流：
 * - 详情/站内页 → 继续浏览该页链接（带返回栈）；
 * - .json 导入链接 → 拉取后走既有 LegadoImport 转换 +
 *   LegadoSubscription 差异预览/勾选安装（试解析才替换、
 *   整批可回滚、成人 fail-closed：非成人模式成人条目
 *   不列名称不可勾选，浏览列表里成人提示条目整条隐藏）；
 * - 点到的 .json 若本身是 RSS 订阅源 → 按全文判型分流：
 *   仓库型提示添加为新的源仓库订阅并切换浏览基址；普通
 *   RSS 源（Kind.RSS_SOURCE）展示元信息后添加为 RSS 订阅
 *   源，不按仓库打开、不当书源硬转、其 JS 不执行。
 * 浏览/导入限订阅同域名 https，限大小与超时见 YckRss。
 */
@Composable
internal fun YckBrowsePage(
    sub: YckRss.RssSubscription,
    adultMode: Boolean?,
    onApplied: () -> Unit,
    onClose: () -> Unit,
    onOpenRss: (YckRss.RssSubscription) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var stack by remember(sub.id) {
        mutableStateOf<List<YckRss.BrowsePage>>(emptyList())
    }
    var category by remember(sub.id) {
        mutableStateOf(YckRss.CATEGORIES.first().path)
    }
    // 分类 tab 按源内容动态列：页面导航有几个列几个，
    // 抓到前/抓不到用默认两项兜底
    var categories by remember(sub.id) {
        mutableStateOf(YckRss.CATEGORIES)
    }
    var busy by remember(sub.id) { mutableStateOf(false) }
    var msg by remember(sub.id) { mutableStateOf<String?>(null) }
    var filter by remember(sub.id) { mutableStateOf("") }

    // .json 导入预览（与书源订阅同一差异/落盘纪律）
    var importTitle by remember(sub.id) { mutableStateOf<String?>(null) }
    var importSub by remember(sub.id) {
        mutableStateOf<LegadoSubscription.Subscription?>(null)
    }
    var importItems by remember(sub.id) {
        mutableStateOf<List<LegadoSubscription.DiffItem>>(emptyList())
    }
    var importDuplicates by remember(sub.id) { mutableStateOf(0) }
    var checked by remember(sub.id) { mutableStateOf<Set<String>>(emptySet()) }
    // 点到的 RSS 型 .json：待确认添加（仓库型/普通源分流）
    var pendingRss by remember(sub.id) {
        mutableStateOf<PendingRss?>(null)
    }

    fun load(url: String, replaceStack: Boolean,
             replaceTop: Boolean = false) {
        if (busy) return
        busy = true; msg = null
        scope.launch {
            runCatchingCancellable {
                YckRss.fetchPage(url, sub.host)
            }.onSuccess { page ->
                if (page.categories.isNotEmpty()) {
                    categories = page.categories
                }
                stack = when {
                    replaceStack -> listOf(page)
                    replaceTop && stack.isNotEmpty() ->
                        stack.dropLast(1) + page
                    else -> stack + page
                }
                filter = ""
            }.onFailure {
                msg = "打开失败：${it.message ?: "未知错误"}"
            }
            busy = false
        }
    }

    fun openImport(link: YckRss.BrowseLink) {
        if (busy) return
        busy = true; msg = null; pendingRss = null
        scope.launch {
            runCatchingCancellable {
                val text = YckRss.fetchJson(link.url, sub.host)
                // 全文判型（非前缀）：普通 RSS 源与仓库型在此分流，
                // 两者都不硬转书源、不执行其 JS
                val cls = YckRss.classifyText(text, link.url)
                if (cls.kind != YckRss.Kind.BOOK_ARRAY) {
                    pendingRss = PendingRss(cls, link.url, link.title)
                } else {
                val results = withContext(Dispatchers.Default) {
                    LegadoImport.convertRepository(text)
                }
                val synthetic = LegadoSubscription.Subscription(
                    id = YckRss.subscriptionId(link.url)
                        .replaceFirst("rss:", "yck:"),
                    name = link.title, url = link.url)
                val diff = withContext(Dispatchers.IO) {
                    val store = LegadoSubscription.loadStore(context)
                    val localHashes = LocalRules.load(context)
                        .associate {
                            it.manifest.id to
                                LegadoSubscription.draftHash(it.draft)
                        }
                    LegadoSubscription.diff(results, store.installed,
                        localHashes, synthetic.id)
                }
                importTitle = link.title
                importSub = synthetic
                importItems = diff.items
                importDuplicates = diff.duplicates
                // 只预勾已安装源的更新，新增须手动勾选（同订阅纪律）
                val visible = if (adultMode == true) diff.items
                    else diff.items.filter { !it.adult }
                checked = LegadoSubscription.autoUpdateItems(visible)
                    .map { it.identityKey }.toSet()
                }
            }.onFailure {
                msg = "导入链接拉取/转换失败：${it.message ?: "未知错误"}"
            }
            busy = false
        }
    }

    LaunchedEffect(sub.id) {
        // 普通 RSS 源不按仓库抓分类页（下方只展示元信息）
        if (sub.kind == YckRss.Kind.RSS_WAREHOUSE) {
            load(YckRss.categoryUrl(sub.baseOrigin, category), true)
        }
    }

    if (sub.kind == YckRss.Kind.RSS_SOURCE) {
        Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            MineGroupLabel("普通 RSS 订阅源「${sub.name}」（非源仓库）")
            Text(sub.url, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp))
            RssSourceMeta(sub.sources, sub.note, adultMode)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                MineGlassPill("关闭", enabled = !busy) { onClose() }
            }
        }
        return
    }

    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        // 分类 tab 与返回/关闭同一行：分类横滑占满剩余宽，
        // 不再单独一行关闭按钮留大段空白
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()) {
            val visibleCategories = if (adultMode == true) categories
                else categories.filter {
                    !YckRss.adultHint(it.name, "")
                }
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f)) {
                items(visibleCategories, key = { it.path }) { cat ->
                    YueChip(
                        selected = cat.path == category &&
                            importSub == null,
                        enabled = !busy,
                        onClick = {
                            category = cat.path
                            importSub = null; importItems = emptyList()
                            pendingRss = null
                            load(YckRss.categoryUrl(
                                sub.baseOrigin, cat.path), true)
                        },
                        label = { Text(cat.name) })
                }
            }
            if (stack.size > 1 && importSub == null) {
                MineGlassPill("返回", enabled = !busy) {
                    stack = stack.dropLast(1); filter = ""
                }
            }
            MineGlassPill("关闭", enabled = !busy) { onClose() }
        }

        msg?.let {
            Text(it, fontSize = 12.sp,
                color = if (it.startsWith("已落盘")) {
                    MaterialTheme.colorScheme.primary
                } else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp))
        }
        if (busy) {
            Text("加载中…", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 10.dp, start = 2.dp))
        }

        pendingRss?.let { pending ->
            val name = pending.cls.sourceName ?: pending.fallbackName
            val isSource = pending.cls.kind == YckRss.Kind.RSS_SOURCE
            MineGroupLabel(if (isSource) {
                "这是普通 RSS 订阅源「$name」，不是书源数组，也不是源仓库"
            } else {
                "这是 RSS 订阅源「$name」，不是书源数组"
            })
            if (isSource) {
                RssSourceMeta(pending.cls.rssSources,
                    pending.cls.note, adultMode)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                MineGoldPill(if (isSource) "添加为 RSS 订阅源"
                    else "添加为源仓库订阅并打开", enabled = !busy) {
                    busy = true
                    scope.launch {
                        runCatchingCancellable {
                            withContext(Dispatchers.IO) {
                                YckRss.addSubscription(
                                    context, "", pending.url, name,
                                    pending.cls.kind,
                                    pending.cls.rssSources,
                                    pending.cls.note)
                            }
                        }.onSuccess { added ->
                            pendingRss = null
                            // 仓库型由父层切换浏览；普通源父层选中
                            // 展示元信息，不按仓库打开
                            onOpenRss(added)
                        }.onFailure {
                            msg = it.message ?: "添加失败"
                        }
                        busy = false
                    }
                }
                MineGlassPill("取消", enabled = !busy) {
                    pendingRss = null
                }
            }
        }

        val synthetic = importSub
        if (synthetic != null) {
            // ---- .json 导入预览/勾选安装（复用订阅差异纪律） ----
            val visible = if (adultMode == true) importItems
                else importItems.filter { !it.adult }
            fun count(kind: LegadoSubscription.Kind) =
                visible.count { it.kind == kind }
            MineGroupLabel(
                "导入预览「${importTitle ?: ""}」：新增 " +
                    "${count(LegadoSubscription.Kind.NEW)} · 更新 " +
                    "${count(LegadoSubscription.Kind.UPDATE)} · 未变 " +
                    "${count(LegadoSubscription.Kind.UNCHANGED)} · 阻断 " +
                    "${count(LegadoSubscription.Kind.BLOCKED)} · 已手改 " +
                    "${count(LegadoSubscription.Kind.MODIFIED)}" +
                    (if (importDuplicates > 0) {
                        " · 重复 $importDuplicates"
                    } else ""))
            GlassTextField(filter, { filter = it },
                placeholder = { Text("按名称筛选预览") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            val shown = if (filter.isBlank()) visible else visible.filter {
                it.name.contains(filter.trim(), ignoreCase = true)
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .padding(top = 8.dp)) {
                items(shown, key = { it.identityKey }) { item ->
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .padding(vertical = 4.dp)) {
                        Checkbox(
                            checked = item.identityKey in checked,
                            enabled = !busy && item.selectable,
                            onCheckedChange = { on ->
                                checked = if (on) {
                                    checked + item.identityKey
                                } else checked - item.identityKey
                            })
                        Column(Modifier.weight(1f)) {
                            Text("「${item.name}」" +
                                if (adultMode == true && item.adult) {
                                    "（成人分组）"
                                } else "",
                                fontSize = 14.sp, maxLines = 1)
                            val detail = listOfNotNull(
                                item.note.takeIf { it.isNotBlank() },
                                item.result?.blockers?.firstOrNull()
                                    ?.let { "阻断：$it" },
                                item.result?.warnings?.firstOrNull()
                                    ?.let { "警告：$it" },
                            ).joinToString("；")
                            if (detail.isNotBlank()) {
                                Text(detail, fontSize = 12.sp, maxLines = 2,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant)
                            }
                        }
                        Text(when (item.kind) {
                            LegadoSubscription.Kind.NEW -> "新增"
                            LegadoSubscription.Kind.UPDATE -> "更新"
                            LegadoSubscription.Kind.UNCHANGED -> "未变"
                            LegadoSubscription.Kind.BLOCKED -> "阻断"
                            LegadoSubscription.Kind.MODIFIED -> "已手改"
                            LegadoSubscription.Kind.REMOVED -> "已失效"
                        }, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            color = when (item.kind) {
                                LegadoSubscription.Kind.NEW,
                                LegadoSubscription.Kind.UPDATE ->
                                    MaterialTheme.colorScheme.primary
                                LegadoSubscription.Kind.BLOCKED,
                                LegadoSubscription.Kind.MODIFIED ->
                                    MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme
                                    .onSurfaceVariant
                            },
                            modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                MineGlassPill("全选新增/更新", enabled = !busy) {
                    checked = visible.filter { it.selectable }
                        .map { it.identityKey }.toSet()
                }
                MineGlassPill("清空", enabled = !busy) {
                    checked = emptySet()
                }
                MineGlassPill("返回列表", enabled = !busy) {
                    importSub = null; importItems = emptyList()
                    checked = emptySet(); filter = ""
                }
            }
            val effectiveChecked = checked intersect
                visible.filter { it.selectable }
                    .map { it.identityKey }.toSet()
            MineGoldPill(
                if (busy) "处理中…" else
                    "安装/更新勾选源（${effectiveChecked.size}）",
                enabled = !busy && effectiveChecked.isNotEmpty(),
                modifier = Modifier.padding(top = 10.dp)) {
                busy = true; msg = null
                scope.launch {
                    runCatchingCancellable {
                        LegadoSubscription.apply(
                            context, synthetic, importItems,
                            effectiveChecked)
                    }.onSuccess { report ->
                        val failedNames = report.trialFailed
                            .filter { adultMode == true || !it.adult }
                            .joinToString("、") { it.name }
                        msg = buildString {
                            append("已落盘 ${report.applied.size} 个源")
                            if (report.trialFailed.isNotEmpty()) {
                                append("；试解析失败未落盘 " +
                                    "${report.trialFailed.size} 个")
                                if (failedNames.isNotBlank()) {
                                    append("（$failedNames）")
                                }
                                append("，更新失败的保留旧版")
                            }
                            if (report.modifiedSkipped > 0) {
                                append("；本地已手改跳过 " +
                                    "${report.modifiedSkipped} 个")
                            }
                        }
                        checked = emptySet()
                        if (report.applied.isNotEmpty()) {
                            importSub = null; importItems = emptyList()
                            onApplied()
                        }
                    }.onFailure {
                        msg = "落盘失败：${it.message ?: "未知错误"}"
                    }
                    busy = false
                }
            }
        } else {
            // ---- 仓库链接列表 ----
            val page = stack.lastOrNull()
            if (page != null) {
                val visibleLinks = if (adultMode == true) page.links
                    else page.links.filter { !it.adultHint }
                GlassTextField(filter, { filter = it },
                    placeholder = { Text("筛选本页条目（服务端分页，逐页找）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                        .padding(top = 8.dp))
                val shown = if (filter.isBlank()) visibleLinks
                    else visibleLinks.filter {
                        it.title.contains(filter.trim(), ignoreCase = true) ||
                            it.meta.contains(filter.trim(), ignoreCase = true)
                    }
                if (shown.isEmpty() && !busy) {
                    Text("本页没有可浏览/导入的链接" +
                        if (filter.isNotBlank()) "（筛选无结果）" else
                            "（站点结构可能已变更）",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp, start = 2.dp))
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .padding(top = 6.dp)) {
                    items(shown, key = { it.kind.name + "|" + it.url }) { link ->
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .clickable(enabled = !busy) {
                                    when (link.kind) {
                                        YckRss.LinkKind.IMPORT_JSON ->
                                            openImport(link)
                                        YckRss.LinkKind.BROWSE,
                                        YckRss.LinkKind.PAGINATION ->
                                            load(link.url, false)
                                    }
                                }
                                .padding(vertical = 7.dp, horizontal = 2.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(link.title, fontSize = 14.sp,
                                    maxLines = 2)
                                if (link.meta.isNotBlank()) {
                                    Text(link.meta, fontSize = 12.sp,
                                        maxLines = 1,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant)
                                }
                            }
                            Text(when (link.kind) {
                                YckRss.LinkKind.IMPORT_JSON -> "导入 ›"
                                YckRss.LinkKind.PAGINATION -> "翻页 ›"
                                YckRss.LinkKind.BROWSE -> "打开 ›"
                            }, fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (link.kind ==
                                    YckRss.LinkKind.IMPORT_JSON) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme
                                        .onSurfaceVariant
                                },
                                modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 8.dp)) {
                    MineGlassPill("刷新本页", enabled = !busy) {
                        load(page.url, false, replaceTop = true)
                    }
                }
            } else if (!busy && msg == null) {
                Text("尚未加载，点击分类打开源仓库。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp, start = 2.dp))
            }
        }
    }
}
