package com.yueying.player.ui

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
import androidx.compose.material3.Switch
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
import com.yueying.player.data.source.LegadoSubscription
import com.yueying.player.data.source.YckRss
import com.yueying.player.data.source.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 阅读书源订阅区（规则编辑器内，形态复用 TVBox 订阅管理：
 * chips 选订阅 + 玻璃输入框 + 金/玻璃胶囊按钮）。
 * 内置不预置第三方仓库，用户自填 https 订阅 URL，可多个；
 * 检查更新只出差异预览（新增/更新/未变/阻断/已手改/已失效），
 * 勾选才落盘，更新源先试解析才替换，整批可回滚；自动检查
 * 开关默认关，开启后进本页低频检查、只提示不落盘。
 * 模式隔离 fail-closed：非成人模式下成人条目不列名称、不计数
 * 明细（只提示有隐藏条目），也不可勾选落盘。
 */
@Composable
internal fun LegadoSubscriptionSection(
    adultMode: Boolean?,
    onApplied: () -> Unit,
    // 发现页订阅抽屉点开某订阅时预选并自动检查加载其内容预览；
    // 规则编辑器内嵌调用不传，行为不变
    initialSubId: String? = null,
    autoCheckInitial: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var store by remember {
        mutableStateOf<LegadoSubscription.Store?>(null)
    }
    var selectedSubId by remember { mutableStateOf<String?>(null) }
    // RSS 型订阅单独台账：仓库型点开进源仓库浏览页，普通
    // RSS 源只展示元信息（不按仓库浏览）；两者都不走书源
    // 数组的检查更新/自动检查（见 YckRss/YckBrowsePage）
    var rssSubs by remember {
        mutableStateOf<List<YckRss.RssSubscription>>(emptyList())
    }
    var selectedRssId by remember { mutableStateOf<String?>(null) }
    var browsingRss by remember {
        mutableStateOf<YckRss.RssSubscription?>(null)
    }
    var nameInput by remember { mutableStateOf("") }
    var urlInput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var preview by remember {
        mutableStateOf<LegadoSubscription.Preview?>(null)
    }
    var checked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var filter by remember { mutableStateOf("") }
    var hasPrevious by remember { mutableStateOf(false) }

    suspend fun reloadStore() {
        val loaded = withContext(Dispatchers.IO) {
            LegadoSubscription.loadStore(context)
        }
        store = loaded
        rssSubs = withContext(Dispatchers.IO) {
            YckRss.loadSubscriptions(context)
        }
        if (selectedRssId != null &&
            rssSubs.none { it.id == selectedRssId }) {
            selectedRssId = null
            browsingRss = null
        }
        // 普通 RSS 源永不进仓库浏览（重加同链接改判 kind 时收起）
        if (browsingRss?.kind == YckRss.Kind.RSS_SOURCE) {
            browsingRss = null
        }
        if (selectedRssId == null &&
            (selectedSubId == null ||
                loaded.subscriptions.none { it.id == selectedSubId })) {
            selectedSubId = loaded.subscriptions
                .firstOrNull { it.id == initialSubId }?.id
                ?: loaded.subscriptions.firstOrNull()?.id
            if (selectedSubId == null) {
                selectedRssId = rssSubs.firstOrNull()?.id
            }
        }
        hasPrevious = withContext(Dispatchers.IO) {
            LegadoSubscription.hasPrevious(context)
        }
    }


    /** 检查/缓存预览一个订阅（按钮与抽屉点开自动加载共用）。 */
    fun runCheck(sub: LegadoSubscription.Subscription,
        useCacheOnly: Boolean = false) {
        if (busy) return
        busy = true; msg = null
        scope.launch {
            runCatchingCancellable {
                LegadoSubscription.check(context, sub,
                    useCacheOnly = useCacheOnly)
            }.onSuccess { p ->
                preview = p
                // 只预勾已安装源的更新（覆盖本地源/新增
                // 都须用户手动勾选）
                checked = LegadoSubscription
                    .autoUpdateItems(p.visibleItems(adultMode))
                    .map { it.identityKey }.toSet()
                if (!useCacheOnly) reloadStore()
                msg = when {
                    useCacheOnly -> "以下为上次缓存的仓库预览（未联网）"
                    p.hashChanged -> "仓库内容有变化，预览如下"
                    else -> "仓库内容与上次相同，预览如下"
                }
            }.onFailure {
                msg = if (useCacheOnly) {
                    it.message ?: "暂无缓存"
                } else {
                    "检查失败：${it.message ?: "未知错误"}" +
                        "（可点「用缓存预览」看上次仓库）"
                }
            }
            busy = false
        }
    }

    // 进页加载订阅台账；自动检查开启且到期则低频检查全部订阅，
    // 只汇总提示（可见模式口径），绝不自动落盘/自动新增
    LaunchedEffect(Unit) {
        reloadStore()
        // 抽屉点开：预选订阅并自动拉取内容预览（只预览不落盘，
        // 与手动「检查更新」同一纪律）；找不到该订阅则不动作
        if (autoCheckInitial && initialSubId != null) {
            store?.subscriptions?.firstOrNull { it.id == initialSubId }
                ?.let { runCheck(it) }
        }
        val should = withContext(Dispatchers.IO) {
            LegadoSubscription.shouldAutoCheck(
                context, System.currentTimeMillis())
        }
        if (should && !busy) {
            busy = true
            val subs = store?.subscriptions.orEmpty()
            var updates = 0; var news = 0; var failed = 0
            for (sub in subs) {
                runCatchingCancellable { LegadoSubscription.check(context, sub) }
                    .onSuccess { pv ->
                        val visible = pv.visibleItems(adultMode)
                        updates += visible.count { it.kind == LegadoSubscription.Kind.UPDATE }
                        news += visible.count { it.kind == LegadoSubscription.Kind.NEW }
                    }.onFailure { failed++ }
            }
            withContext(Dispatchers.IO) {
                LegadoSubscription.markAutoChecked(context, System.currentTimeMillis())
            }
            reloadStore()
            msg = "自动检查完成：已安装源有更新 $updates 个，新增待预览 $news 个" +
                (if (failed > 0) "，$failed 个订阅拉取失败" else "") +
                "（未自动落盘，点「检查更新」预览勾选）"
            busy = false
        }
    }

    val subs = store?.subscriptions.orEmpty()
        if (subs.isNotEmpty() || rssSubs.isNotEmpty()) {
            LazyRow(
                horizontalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(7.dp),
                modifier = Modifier.padding(top = 12.dp)) {
                items(subs, key = { it.id }) { sub ->
                    YueChip(selected = sub.id == selectedSubId,
                        enabled = !busy,
                        onClick = {
                            selectedSubId = sub.id
                            selectedRssId = null; browsingRss = null
                            preview = null; checked = emptySet()
                        },
                        label = { Text(sub.name) })
                }
                items(rssSubs, key = { it.id }) { sub ->
                    YueChip(selected = sub.id == selectedRssId,
                        enabled = !busy,
                        onClick = {
                            selectedRssId = sub.id
                            selectedSubId = null
                            // 仓库型点开进浏览；普通 RSS 源只选中
                            // 展示元信息，不按仓库浏览
                            browsingRss = sub.takeIf {
                                it.kind == YckRss.Kind.RSS_WAREHOUSE
                            }
                            preview = null; checked = emptySet()
                        },
                        label = {
                            Text(sub.name + when (sub.kind) {
                                YckRss.Kind.RSS_SOURCE -> " ·RSS源"
                                else -> " ·源仓库"
                            })
                        })
                }
            }
        }
        val currentSub = subs.firstOrNull { it.id == selectedSubId }
        currentSub?.let { sub ->
            val checkedText = if (sub.lastCheckedAt > 0) {
                "上次检查 " + SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                    .format(Date(sub.lastCheckedAt)) +
                    " · 仓库 ${sub.lastSourceCount} 源"
            } else "尚未检查"
            Text("${sub.url}\n$checkedText",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp))
            Row(
                horizontalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                MineGoldPill(if (busy) "处理中…" else "检查更新",
                    enabled = !busy) { runCheck(sub) }
                MineGlassPill("用缓存预览", enabled = !busy) {
                    runCheck(sub, useCacheOnly = true)
                }
                MineGlassPill("删除订阅", enabled = !busy) {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            LegadoSubscription.removeSubscription(
                                context, sub.id)
                        }
                        preview = null; checked = emptySet()
                        selectedSubId = null
                        reloadStore()
                        msg = "已删除订阅「${sub.name}」，已安装源保留"
                        busy = false
                    }
                }
            }
        }

        val currentRss = rssSubs.firstOrNull { it.id == selectedRssId }
        currentRss?.let { sub ->
            if (sub.kind == YckRss.Kind.RSS_SOURCE) {
                // 普通 RSS 源：只展示元信息，不打开仓库、不检查更新
                Text("${sub.url}\n普通 RSS 订阅源（非源仓库）",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
                RssSourceMeta(sub.sources, sub.note, adultMode)
            } else {
                Text("${sub.url}\nRSS 源仓库订阅 · 基址 ${sub.baseOrigin}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
            }
            Row(
                horizontalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                if (sub.kind == YckRss.Kind.RSS_WAREHOUSE) {
                    MineGoldPill(
                        if (browsingRss?.id == sub.id) "源仓库已打开"
                        else "打开源仓库",
                        enabled = !busy && browsingRss?.id != sub.id) {
                        browsingRss = sub; msg = null
                    }
                }
                MineGlassPill("删除订阅", enabled = !busy) {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            YckRss.removeSubscription(context, sub.id)
                        }
                        if (browsingRss?.id == sub.id) browsingRss = null
                        selectedRssId = null
                        reloadStore()
                        msg = if (sub.kind == YckRss.Kind.RSS_SOURCE) {
                            "已删除 RSS 订阅源「${sub.name}」"
                        } else {
                            "已删除源仓库订阅「${sub.name}」，已安装源保留"
                        }
                        busy = false
                    }
                }
            }
        }
        browsingRss?.let { sub ->
            YckBrowsePage(
                sub = sub,
                adultMode = adultMode,
                onApplied = onApplied,
                onClose = { browsingRss = null },
                onOpenRss = { added ->
                    scope.launch {
                        reloadStore()
                        selectedRssId = added.id
                        selectedSubId = null
                        // 仓库型切换浏览基址；普通 RSS 源收起浏览、
                        // 选中展示其元信息（不按仓库打开）
                        browsingRss = added.takeIf {
                            it.kind == YckRss.Kind.RSS_WAREHOUSE
                        }
                        msg = if (added.kind ==
                            YckRss.Kind.RSS_SOURCE) {
                            "已添加 RSS 订阅源「${added.name}」：" +
                                "不按仓库浏览，其 JS 规则不执行、" +
                                "不硬转视频源"
                        } else {
                            "已添加源仓库订阅「${added.name}」"
                        }
                    }
                })
        }

        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement =
                androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 14.dp)) {
            GlassTextField(nameInput, { nameInput = it },
                placeholder = { Text("订阅名（可空）") }, singleLine = true,
                modifier = Modifier.weight(0.35f))
            GlassTextField(urlInput, { urlInput = it },
                placeholder = { Text("https://…/bookSources.json 或 RSS 订阅链接") },
                singleLine = true,
                modifier = Modifier.weight(0.65f))
        }
        Row(
            horizontalArrangement =
                androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 10.dp)) {
            MineGoldPill("添加订阅",
                enabled = !busy && urlInput.isNotBlank()) {
                busy = true; msg = null
                scope.launch {
                    // 先判型三分支：仓库型进台账并打开浏览；普通
                    // RSS 源进台账只展示元信息（不按仓库浏览、不走
                    // 书源数组检查报错、JS 不执行不硬转）；书源数组
                    // 走原流程。判型只拉前 128KB，不整仓下载。
                    runCatchingCancellable {
                        val cls = YckRss.classify(urlInput)
                        when (cls.kind) {
                            YckRss.Kind.RSS_WAREHOUSE,
                            YckRss.Kind.RSS_SOURCE -> {
                                val sub = withContext(Dispatchers.IO) {
                                    YckRss.addSubscription(context,
                                        nameInput, urlInput,
                                        cls.sourceName, cls.kind,
                                        cls.rssSources, cls.note)
                                }
                                reloadStore()
                                selectedRssId = sub.id
                                selectedSubId = null
                                browsingRss = sub.takeIf {
                                    it.kind ==
                                        YckRss.Kind.RSS_WAREHOUSE
                                }
                                nameInput = ""; urlInput = ""
                                preview = null; checked = emptySet()
                                msg = cls.note + if (sub.kind ==
                                    YckRss.Kind.RSS_SOURCE) {
                                    "，已添加 RSS 订阅源" +
                                        "「${sub.name}」，元信息见上方" +
                                        if (sub.detectedAdult &&
                                            adultMode != true) {
                                            "；含成人分组条目，普通" +
                                                "模式下已隐藏，可在发现" +
                                                "页订阅抽屉手动备注分组"
                                        } else ""
                                } else {
                                    "，已添加「${sub.name}」并打开源仓库"
                                }
                            }
                            YckRss.Kind.BOOK_ARRAY -> {
                                val sub = withContext(Dispatchers.IO) {
                                    LegadoSubscription.addSubscription(
                                        context, nameInput, urlInput)
                                }
                                selectedSubId = sub.id
                                selectedRssId = null; browsingRss = null
                                nameInput = ""; urlInput = ""
                                preview = null; checked = emptySet()
                                reloadStore()
                                msg = cls.note +
                                    "，已添加订阅「${sub.name}」，" +
                                    "点「检查更新」预览"
                            }
                        }
                    }.onFailure { msg = it.message ?: "添加失败" }
                    busy = false
                }
            }
            if (hasPrevious) {
                MineGlassPill("回滚上次订阅更新", enabled = !busy) {
                    busy = true; msg = null
                    scope.launch {
                        runCatchingCancellable {
                            LegadoSubscription.rollback(context)
                        }.onSuccess { count ->
                            preview = null; checked = emptySet()
                            reloadStore()
                            msg = "已回滚到订阅更新前（本地规则源 $count 个）"
                            onApplied()
                        }.onFailure {
                            msg = "回滚失败：${it.message ?: "未知错误"}"
                        }
                        busy = false
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("自动检查更新", fontSize = 14.sp)
                Text("进本页时低频检查，只提示不自动落盘",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = store?.autoCheck == true,
                enabled = !busy && store != null,
                onCheckedChange = { enabled ->
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            LegadoSubscription.setAutoCheck(
                                context, enabled)
                        }
                        reloadStore()
                    }
                })
        }

        msg?.let {
            Text(it, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 10.dp, start = 2.dp))
        }

        preview?.let { p ->
            val visible = p.visibleItems(adultMode)
            val hiddenAdult = p.hiddenAdultCount(adultMode)
            fun count(kind: LegadoSubscription.Kind) =
                visible.count { it.kind == kind }
            MineGroupLabel(
                "预览：新增 ${count(LegadoSubscription.Kind.NEW)} · " +
                    "更新 ${count(LegadoSubscription.Kind.UPDATE)} · " +
                    "未变 ${count(LegadoSubscription.Kind.UNCHANGED)} · " +
                    "阻断 ${count(LegadoSubscription.Kind.BLOCKED)} · " +
                    "已手改 ${count(LegadoSubscription.Kind.MODIFIED)} · " +
                    "已失效 ${count(LegadoSubscription.Kind.REMOVED)}" +
                    (if (p.duplicates > 0) " · 重复 ${p.duplicates}" else ""))
            if (hiddenAdult > 0) {
                Text("另有成人分组条目已隐藏，切换到成人模式后可预览勾选。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 2.dp, bottom = 6.dp))
            }
            GlassTextField(filter, { filter = it },
                placeholder = { Text("按名称筛选预览") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            val shown = if (filter.isBlank()) visible else visible.filter {
                it.name.contains(filter.trim(), ignoreCase = true)
            }
            // 虚拟化列表（大仓库数千源不全量组合），限高内滚动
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
                            Text(
                                "「${item.name}」" +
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
                        Text(kindLabel(item.kind), fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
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
            Row(
                horizontalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                MineGlassPill("全选新增/更新", enabled = !busy) {
                    checked = visible.filter { it.selectable }
                        .map { it.identityKey }.toSet()
                }
                MineGlassPill("只选更新", enabled = !busy) {
                    checked = LegadoSubscription.autoUpdateItems(visible)
                        .map { it.identityKey }.toSet()
                }
                MineGlassPill("清空", enabled = !busy) {
                    checked = emptySet()
                }
            }
            // 模式切换后旧勾选可能含另一模式条目：落盘前按当前
            // 可见集再过滤，成人源不在普通模式落盘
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
                            context, p.subscription, p.items, effectiveChecked)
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
                            if (report.removedKept > 0) {
                                append("；仓库已失效本地保留 " +
                                    "${report.removedKept} 个")
                            }
                        }
                        checked = emptySet()
                        // 落盘后预览已过期，清掉防重复应用覆盖回滚快照
                        if (report.applied.isNotEmpty()) preview = null
                        reloadStore()
                        if (report.applied.isNotEmpty()) onApplied()
                    }.onFailure {
                        msg = "落盘失败：${it.message ?: "未知错误"}"
                    }
                    busy = false
                }
            }
        }

}

private fun kindLabel(kind: LegadoSubscription.Kind): String = when (kind) {
    LegadoSubscription.Kind.NEW -> "新增"
    LegadoSubscription.Kind.UPDATE -> "更新"
    LegadoSubscription.Kind.UNCHANGED -> "未变"
    LegadoSubscription.Kind.BLOCKED -> "阻断"
    LegadoSubscription.Kind.MODIFIED -> "已手改"
    LegadoSubscription.Kind.REMOVED -> "已失效"
}
