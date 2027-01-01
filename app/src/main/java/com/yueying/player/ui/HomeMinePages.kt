package com.yueying.player.ui

/** 「我的」子页（订阅/规则/播放与隐私/手动验证/添加源/更新/备份/诊断/主题/模式切换）与 minePage 全屏容器，自 HomeScreen.kt 按页面拆分，正文原样搬移、行为不变。仅本文件内使用的 SubsSectionHeader/RulePackSection/PrivacySettingsSection/PlaybackSettingsSection/SourceDeleteKind/PendingSourceDelete 保持 private。 */

import android.content.Context
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import com.yueying.player.ui.icons.YueIcons
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.AliasStore
import com.yueying.player.data.AppCache
import com.yueying.player.data.CrashLog
import com.yueying.player.data.PrivacySettings
import com.yueying.player.data.BackupManager
import com.yueying.player.data.PlaybackSettings
import com.yueying.player.data.SkipIntroOutro
import com.yueying.player.data.UpdateChecker
import com.yueying.player.data.UpdateInfo
import com.yueying.player.data.SnapshotStore
import com.yueying.player.data.catalog.CatalogStore
import com.yueying.player.data.CacheAccounting
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.db.CacheMetaEntity
import com.yueying.player.data.source.CustomSources
import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.PlaylistImport
import com.yueying.player.data.source.HuangdouMergedAdapter
import com.yueying.player.data.source.MacCmsAdapter
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceDeletion
import com.yueying.player.data.source.TvBoxImport
import com.yueying.player.data.source.SourceRegistry
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.data.source.unwrap
import com.yueying.player.data.source.unwrapAs
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.ui.MediaCache
import com.yueying.player.ui.Perf
import com.yueying.player.ui.Diagnostics
import com.yueying.player.ui.OneClickDiag
import com.yueying.player.ui.sourceCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import com.yueying.player.ThemeMode
import com.yueying.player.AppVersion
import com.yueying.player.data.safeInt
import com.yueying.player.data.safeLong
import com.yueying.player.data.safeString

// 「我的」子页全屏容器（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun minePage(title: String, onClose: () -> Unit, isTop: Boolean = true,
    content: @Composable () -> Unit) {
    // 只有最上层子页响应返回（P3-4）：如诊断上叠模式切换时先关模式切换
    // predictive back（批次B）：跟手横移预览，注册位置不变
    val backState = rememberPredictiveBack(enabled = isTop) { onClose() }
    // 新页面全屏覆盖（不在「我的」下方展开），空白触摸不穿透回主页
    Surface(modifier = Modifier.fillMaxSize()
        .predictiveBackPage(backState).yueBackground()
        .consumeAllTouches(), color = Color.Transparent) {
        Column(Modifier.fillMaxSize().yueSafePadding()
            .padding(horizontal = yueContentSidePadding())) {
            // .topbar 玻璃胶囊：padding 7/14、.back 金色、标题 19
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                    .shadow(10.dp, RoundedCornerShape(999.dp), clip = false)
                    .glassSurface(RoundedCornerShape(999.dp))
                    .padding(horizontal = 14.dp, vertical = 7.dp)) {
                Box(contentAlignment = Alignment.Center,
                    modifier = Modifier.size(32.dp).clickable { onClose() }) {
                    Icon(YueIcons.ArrowBack, contentDescription = "返回",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp))
                }
                Text(title, fontSize = 19.sp, lineHeight = 24.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    modifier = Modifier.weight(1f).padding(start = 4.dp))
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp)) { content() }
        }
    }
}

// 订阅管理页：内置源 / TVBox源 / 阅读书源 / 阅读订阅源 / 外部源
// 五类标题折叠展示（手风琴，点开一类才展示其内容，同一时间只
// 展开一类）；只列当前模式可见源/订阅，另一模式不泄漏名称。
// TVBox 类展开区为原订阅管理正文（切换/导入/站点/安全模式清除）。
@Composable
internal fun HomeSubsPage(
    context: Context,
    adultModeState: MutableState<Boolean>,
    showSubsState: MutableState<Boolean>,
    subMsgState: MutableState<String?>,
    subBusyState: MutableState<Boolean>,
    subGenState: MutableState<Int>,
    customSubUrlState: MutableState<String>,
    pendingSubUrlState: MutableState<String?>,
    pendingSubNameState: MutableState<String?>,
    pendingSubCustomState: MutableState<Boolean>,
    adapters: List<SourceAdapter>,
    onTvBoxChanged: (List<SourceAdapter>) -> Unit,
    visibleAdapters: List<SourceAdapter>,
    scope: CoroutineScope,
    initialSection: String? = null,
    isTop: Boolean = true,
    onCloseReset: () -> Unit = {},
    onOpenLegado: (String) -> Unit = {},
    onOpenRss: (com.yueying.player.data.source.YckRss.RssSubscription) -> Unit = {},
) {
    var adultMode by adultModeState
    var showSubs by showSubsState
    var subMsg by subMsgState
    var subBusy by subBusyState
    var subGen by subGenState
    var customSubUrl by customSubUrlState
    var pendingSubUrl by pendingSubUrlState
    var pendingSubName by pendingSubNameState
    var pendingSubCustom by pendingSubCustomState
    // 手风琴展开类：默认全折叠只露五类标题；抽屉点 TVBox 订阅
    // 进来预展开 tvbox，待确认切换出现时也强制展开（确认条可见）
    var expanded by remember { mutableStateOf(initialSection) }
    LaunchedEffect(pendingSubUrl) {
        if (pendingSubUrl != null) expanded = "tvbox"
    }
    // 五类划分（当前模式可见源内互斥穷尽）：TVBox 前缀 / 本地规则
    // （导入书源与手建规则）/ 内置清单 / 其余外部（手动/导入列表/插件等）
    val builtinIds = remember {
        SourceRegistry.allManifests(context).map { it.id }.toSet() }
    val tvBoxSites = visibleAdapters
        .filter { it.manifest.id.startsWith("tvbox-") }
    val readingSources = visibleAdapters.filter {
        it.manifest.type == "localrule" ||
            it.manifest.id.startsWith("localrule-") }
    val builtinSources = visibleAdapters.filter {
        it.manifest.id in builtinIds &&
            !it.manifest.id.startsWith("tvbox-") &&
            it.manifest.type != "localrule" }
    val externalSources = visibleAdapters.filter { a ->
        a.manifest.id !in builtinIds &&
            !a.manifest.id.startsWith("tvbox-") &&
            a.manifest.type != "localrule" &&
            !a.manifest.id.startsWith("localrule-") }
    // 阅读订阅源（书源订阅 + 源仓库 RSS）：台账 IO 读，模式过滤
    // 与订阅抽屉同纪律（手动备注 > 自动识别）；折叠时只露计数
    val readingSubs by androidx.compose.runtime.produceState(
        initialValue = null as List<SubEntry>?, adultMode) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                val marks = com.yueying.player.data.source
                    .SubscriptionMarks.load(context)
                loadSubscriptionEntries(context, adultMode).filter { e ->
                    (e.target is SubTarget.Legado ||
                        e.target is SubTarget.Rss) &&
                        com.yueying.player.data.source.SubscriptionMarks
                            .resolveAdult(marks[e.key], e.detectedAdult,
                                e.lockedAdult) == adultMode
                }
            }
        }.getOrDefault(emptyList())
    }
    minePage("订阅管理", {
        showSubs = false; subMsg = null; pendingSubUrl = null
        onCloseReset()
    }, isTop = isTop) {
            val tvbox = com.yueying.player.data.source.TvBoxImport
            val currentSub = tvbox.current(context)
            fun switchSub(sub: com.yueying.player.data.source.TvBoxImport.Subscription,
                isCustom: Boolean = false) {
                if (subBusy) return
                // 先验证后落盘（P1-9）：刷新成功才 setCurrent，失败保留旧订阅与旧源，
                // 不先切缓存（坏订阅当场丢源、重启仍读坏订阅）
                val gen = ++subGen
                val oldTvBoxIds = adapters.filter { it.manifest.id.startsWith("tvbox-") }
                    .map { it.manifest.id }
                subBusy = true; subMsg = "正在刷新「${sub.name}」订阅…"
                scope.launch {
                    val fresh = runCatchingCancellable {
                        withTimeoutOrNull(60_000) {
                            SourceRegistry.refreshTvBoxFresh(context, sub) }
                    }.getOrNull()
                    if (gen != subGen) return@launch // 已有更新的切换，丢弃迟到结果
                    if (!fresh.isNullOrEmpty()) {
                        tvbox.setCurrent(context, sub)
                        if (isCustom) tvbox.setCustomUrl(context, sub.url)
                        // 订阅变更失效旧/新 TVBox 源缓存与快照（P1-10）
                        val affected = oldTvBoxIds + fresh.map { it.manifest.id }
                        AppCache.invalidateSources(affected)
                        SnapshotStore.delete(context, affected)
                        onTvBoxChanged(fresh)
                        subMsg = "「${sub.name}」已导入 ${fresh.size} 个 MacCMS 站"
                    } else {
                        subMsg = "「${sub.name}」刷新失败或无可用 type1 站，已保留原订阅「${currentSub.name}」"
                    }
                    subBusy = false
                }
            }
            Text("当前${if (adultMode) "成人" else "普通"}模式 · 点开一类查看其源",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 10.dp, start = 2.dp))
            // ① 内置源
            SubsSectionHeader("内置源", "${builtinSources.size} 个",
                expanded == "builtin") {
                expanded = if (expanded == "builtin") null else "builtin"
            }
            if (expanded == "builtin") {
                if (builtinSources.isEmpty()) {
                    MineInfoRow("当前模式暂无内置源", detail = "已删除的可在添加源恢复")
                } else builtinSources.forEach { a ->
                    MineInfoRow(a.manifest.name,
                        detail = if (a.manifest.has(Capability.ARTICLE))
                            "图文" else "影视")
                }
            }
            // ② TVBox源（原订阅管理正文）
            SubsSectionHeader("TVBox源",
                "当前：${currentSub.name} · ${tvBoxSites.size} 站",
                expanded == "tvbox") {
                expanded = if (expanded == "tvbox") null else "tvbox"
            }
            if (expanded == "tvbox") {
            Column {
                // 订阅 chips（选中金填充，设计稿 08 首行）
                LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    items(tvbox.BUILTIN, key = { it.url }) { sub ->
                        YueChip(selected = sub.url == currentSub.url, enabled = !subBusy,
                            // 切换先确认（P3-7），不点选即替换全部 TVBox 源
                            onClick = {
                                if (sub.url != currentSub.url) {
                                    pendingSubUrl = sub.url
                                    pendingSubName = sub.name
                                    pendingSubCustom = false
                                }
                            }, label = { Text(sub.name) })
                    }
                }
                // .search 胶囊行：输入框 + 行内金色「导入」，不再上下裸排
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 12.dp)) {
                    GlassTextField(customSubUrl, { customSubUrl = it },
                        placeholder = { Text("自定义订阅 URL") }, singleLine = true,
                        imeAction = ImeAction.Go,
                        onImeAction = {
                            if (!subBusy && customSubUrl.isNotBlank()) {
                                pendingSubUrl = customSubUrl.trim()
                                pendingSubName = "自定义"; pendingSubCustom = true
                            }
                        },
                        modifier = Modifier.weight(1f))
                    MineGoldPill("导入",
                        enabled = !subBusy && customSubUrl.isNotBlank()) {
                        pendingSubUrl = customSubUrl.trim()
                        pendingSubName = "自定义"; pendingSubCustom = true
                    }
                }
                Text("当前：${currentSub.name} · 仅导入 type1 MacCMS 站，订阅源自动分普通/成人",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
                if (pendingSubUrl != null) {
                    // 确认条做成金边玻璃行卡，不裸排文字+按钮
                    Column(Modifier.padding(top = 12.dp).fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.primary
                            .copy(alpha = 0.13f))
                        .border(1.dp, MaterialTheme.colorScheme.primary
                            .copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text("切换到「${pendingSubName ?: ""}」？将刷新订阅并替换现有 TVBox 源。",
                            fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 10.dp)) {
                            MineGoldPill("确认切换", enabled = !subBusy) {
                                val url = pendingSubUrl!!
                                val name = pendingSubName ?: "自定义"
                                val custom = pendingSubCustom
                                pendingSubUrl = null; pendingSubName = null
                                // 自定义 URL 也等刷新成功才落盘（switchSub 内处理）
                                switchSub(com.yueying.player.data.source.TvBoxImport
                                    .Subscription(name, url), isCustom = custom)
                            }
                            MineGlassPill("取消", enabled = !subBusy) {
                                pendingSubUrl = null; pendingSubName = null
                            }
                        }
                    }
                }
                subMsg?.let { Text(it, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 10.dp, start = 2.dp)) }
                // .srow 站点列表：只列当前模式可见的 TVBox 站，另一模式不泄漏
                MineGroupLabel("当前订阅站点")
                val subSites = visibleAdapters
                    .filter { it.manifest.id.startsWith("tvbox-") }
                if (subSites.isEmpty()) {
                    MineInfoRow("暂无订阅站点", detail = "导入后显示")
                } else subSites.forEach { a ->
                    MineInfoRow(a.manifest.name,
                        detail = if (adultMode) "成人 · 影视" else "影视")
                }
                // 安全模式：订阅缓存未加载，站点列表为空也给清除入口，
                // 坏订阅/坏缓存清掉后恢复全部源走默认订阅
                if (com.yueying.player.data.StartupGuard.safeMode) {
                    MineGlassPill("清除订阅缓存并恢复默认订阅",
                        modifier = Modifier.padding(top = 8.dp)) {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                tvbox.clearCacheAndReset(context)
                            }
                            subMsg = "已清除订阅缓存，点横幅「恢复全部源」重试"
                        }
                    }
                }
            }
            }
            // ③ 阅读书源（本地规则：导入书源转换 + 手建规则）
            SubsSectionHeader("阅读书源", "${readingSources.size} 个",
                expanded == "reading") {
                expanded = if (expanded == "reading") null else "reading"
            }
            if (expanded == "reading") {
                if (readingSources.isEmpty()) {
                    MineInfoRow("暂无阅读书源",
                        detail = "在添加源导入书源/订阅")
                } else readingSources.forEach { a ->
                    MineInfoRow(a.manifest.name,
                        subtitle = a.manifest.baseUrls.firstOrNull(),
                        detail = "本地规则")
                }
                Text("导入书源与书源订阅在「我的 → 添加源」",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp, start = 2.dp))
            }
            // ④ 阅读订阅源（书源订阅 / 源仓库，点条目进浏览页）
            SubsSectionHeader("阅读订阅源",
                readingSubs?.let { "${it.size} 个订阅" } ?: "加载中…",
                expanded == "readingsub") {
                expanded = if (expanded == "readingsub") null else "readingsub"
            }
            if (expanded == "readingsub") {
                val subs = readingSubs
                when {
                    subs == null -> MineInfoRow("加载订阅源…", detail = "稍候")
                    subs.isEmpty() -> MineInfoRow("当前模式暂无阅读订阅源",
                        detail = "在添加源添加订阅")
                    else -> subs.forEach { e ->
                        MineInfoRow(e.name, subtitle = e.detail,
                            detail = e.group) {
                            when (val target = e.target) {
                                is SubTarget.Legado -> onOpenLegado(target.sub.id)
                                is SubTarget.Rss -> onOpenRss(target.sub)
                                else -> Unit
                            }
                        }
                    }
                }
            }
            // ⑤ 外部源（手动 / 导入列表 / 插件等其余当前模式源）
            SubsSectionHeader("外部源", "${externalSources.size} 个",
                expanded == "external") {
                expanded = if (expanded == "external") null else "external"
            }
            if (expanded == "external") {
                if (externalSources.isEmpty()) {
                    MineInfoRow("当前模式暂无外部源", detail = "在添加源添加")
                } else externalSources.forEach { a ->
                    MineInfoRow(a.manifest.name,
                        subtitle = a.manifest.baseUrls.firstOrNull()
                            ?: a.manifest.note,
                        detail = when {
                            a.manifest.id.startsWith("custom-") -> "手动源"
                            a.manifest.id.startsWith("playlist-") -> "导入列表"
                            a.manifest.id.startsWith("park-") -> "插件源"
                            else -> a.manifest.type
                        })
                }
            }
    }
}

// 订阅管理五类折叠标题（液态玻璃行卡，展开态金边，与 MineInfoRow 同式）
@Composable
private fun SubsSectionHeader(title: String, detail: String,
    expanded: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
            .then(if (expanded) Modifier.clip(RoundedCornerShape(16.dp))
                .background(scheme.primary.copy(alpha = 0.13f))
                .border(1.dp, scheme.primary.copy(alpha = 0.65f),
                    RoundedCornerShape(16.dp))
            else Modifier.glassSurface(RoundedCornerShape(16.dp)))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 13.dp)) {
        Text(title, fontSize = 15.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            modifier = Modifier.weight(1f))
        Text(detail, fontSize = 12.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (expanded) scheme.primary
                else scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f, fill = false).padding(end = 6.dp))
        Icon(if (expanded) YueIcons.ExpandLess else YueIcons.ExpandMore,
            contentDescription = if (expanded) "收起$title" else "展开$title",
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp))
    }
}

// 规则包与规则编辑器合并页：一个入口一页两区（规则包区为原
// 规则包正文，编辑器区为五格建规则）；入口决定哪区在前——
// 「我的」合并行与订阅抽屉规则包进来规则包在前。导入源/书源
// 订阅已拆到添加源，编辑器内不再内嵌。
@Composable
internal fun HomeRulesMergedPage(
    context: Context,
    adultModeState: MutableState<Boolean>,
    showRulesState: MutableState<Boolean>,
    showRuleEditorState: MutableState<Boolean>,
    ruleUrlState: MutableState<String>,
    ruleMsgState: MutableState<String?>,
    ruleBusyState: MutableState<Boolean>,
    ruleVersionState: MutableState<Int>,
    adapters: List<SourceAdapter>,
    onAdaptersChanged: (List<SourceAdapter>) -> Unit,
    scope: CoroutineScope,
    onLocalRuleSaved: () -> Unit,
    onLocalRuleSavedGrouped: () -> Unit,
    visibleLocalIds: Set<String>,
    /** 从本地文件导入规则包（zip/JSON）：拉起系统文件选择器（批次I）。 */
    onImportRulePack: () -> Unit = {},
) {
    var adultMode by adultModeState
    var showRules by showRulesState
    var showRuleEditor by showRuleEditorState
    var ruleMsg by ruleMsgState
    // 打开时定序，页内不重排（编辑器草稿状态不因重组丢失）
    val editorFirst = remember { showRuleEditor && !showRules }
    minePage("规则包与规则编辑器", {
        showRules = false; showRuleEditor = false; ruleMsg = null
    }) {
        if (editorFirst) {
            MineGroupLabel("规则编辑器")
            RuleEditorScreen(visibleLocalIds = visibleLocalIds,
                adultMode = adultMode,
                onSaved = onLocalRuleSaved,
                onSavedGrouped = onLocalRuleSavedGrouped)
            MineGroupLabel("规则包")
            RulePackSection(context, ruleUrlState, ruleMsgState,
                ruleBusyState, ruleVersionState, adapters,
                onAdaptersChanged, scope, onImportRulePack)
        } else {
            MineGroupLabel("规则包")
            RulePackSection(context, ruleUrlState, ruleMsgState,
                ruleBusyState, ruleVersionState, adapters,
                onAdaptersChanged, scope, onImportRulePack)
            MineGroupLabel("规则编辑器")
            RuleEditorScreen(visibleLocalIds = visibleLocalIds,
                adultMode = adultMode,
                onSaved = onLocalRuleSaved,
                onSavedGrouped = onLocalRuleSavedGrouped)
        }
    }
}

// 规则包区（原规则包页正文原样搬移）
@Composable
private fun RulePackSection(
    context: Context,
    ruleUrlState: MutableState<String>,
    ruleMsgState: MutableState<String?>,
    ruleBusyState: MutableState<Boolean>,
    ruleVersionState: MutableState<Int>,
    adapters: List<SourceAdapter>,
    onAdaptersChanged: (List<SourceAdapter>) -> Unit,
    scope: CoroutineScope,
    onImportRulePack: () -> Unit = {},
) {
    var ruleUrl by ruleUrlState
    var ruleMsg by ruleMsgState
    var ruleBusy by ruleBusyState
    var ruleVersion by ruleVersionState
            Column {
                // .search 胶囊行：规则包 URL + 行内金色「更新」
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassTextField(ruleUrl, { ruleUrl = it },
                        placeholder = { Text("规则包 URL") }, singleLine = true,
                        modifier = Modifier.weight(1f))
                    MineGoldPill("更新",
                        enabled = !ruleBusy && ruleUrl.isNotBlank()) {
                        val url = ruleUrl.trim()
                        context.getSharedPreferences("rules", android.content.Context.MODE_PRIVATE)
                            .edit().putString("url", url).apply()
                        ruleBusy = true; ruleMsg = "下载并试解析规则包…"
                        scope.launch {
                            runCatchingCancellable { SourceRegistry.updateRules(context, url) { ruleMsg = it } }
                                .onSuccess { v ->
                                    ruleVersion = v
                                    // 规则变更失效缓存与声明式源快照（P1-10），防旧解析顶替
                                    AppCache.clearAll()
                                    SnapshotStore.delete(context, adapters.filter {
                                        it.unwrap() is com.yueying.player.data.source.DeclarativeAdapter
                                    }.map { it.manifest.id })
                                    onAdaptersChanged(SourceRegistry.adapters(context))
                                    ruleMsg = "规则包已更新到 v$v 并启用"
                                }
                                .onFailure { ruleMsg = it.message ?: "规则包更新失败，已回滚" }
                            ruleBusy = false
                        }
                    }
                }
                Text("更新须 sha256 校验 + 试解析通过才启用，失败自动回滚",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 12.dp,
                        start = 2.dp))
                // 本地导入（批次I）：zip 容器或单 JSON，走同一套 sha256/签名/
                // 试解析纪律；适合自己生成包后直接侧载，不必先传静态托管
                MineGlassPill("从文件导入（zip / JSON）",
                    enabled = !ruleBusy,
                    modifier = Modifier.padding(bottom = 10.dp)) {
                    onImportRulePack()
                }
                // 版本 .srow 行卡（设计稿 09）
                MineInfoRow("当前版本",
                    detail = if (ruleVersion == 0) "内置" else "v$ruleVersion",
                    selected = true)
                MineInfoRow("上一版本",
                    detail = if (com.yueying.player.data.source.RulePack
                        .hasPrevious(context)) "可回滚" else "无")
                MineGlassPill("回滚上一版",
                    enabled = !ruleBusy && com.yueying.player.data.source
                        .RulePack.hasPrevious(context),
                    modifier = Modifier.padding(top = 4.dp)) {
                        val v = SourceRegistry.rollbackRules(context)
                        ruleVersion = v
                        AppCache.clearAll()
                        SnapshotStore.delete(context, adapters.filter {
                            it.unwrap() is com.yueying.player.data.source.DeclarativeAdapter
                        }.map { it.manifest.id })
                        onAdaptersChanged(SourceRegistry.adapters(context))
                        ruleMsg = if (v == 0) "已回滚到内置规则" else "已回滚到规则包 v$v"
                }
                ruleMsg?.let { Text(it, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 10.dp, start = 2.dp)) }
            }
}

// 播放设置与隐私合并页：一个入口一页两区（播放设置区为原
// 播放设置正文，隐私区为原隐私正文）；入口决定哪区在前，
// 「我的」合并行进来播放设置在前。
@Composable
internal fun HomePlaybackPrivacyPage(
    context: Context,
    showPlaybackState: MutableState<Boolean>,
    showPrivacyState: MutableState<Boolean>,
    skipCfgState: MutableState<SkipIntroOutro>,
    scope: CoroutineScope,
) {
    var showPlayback by showPlaybackState
    var showPrivacy by showPrivacyState
    val playbackFirst = remember { showPlayback || !showPrivacy }
    fun close() { showPlayback = false; showPrivacy = false }
    minePage("播放设置与隐私", { close() }) {
        if (playbackFirst) {
            MineGroupLabel("播放设置")
            PlaybackSettingsSection(context, skipCfgState) { close() }
            MineGroupLabel("隐私")
            PrivacySettingsSection(context, scope)
        } else {
            MineGroupLabel("隐私")
            PrivacySettingsSection(context, scope)
            MineGroupLabel("播放设置")
            PlaybackSettingsSection(context, skipCfgState) { close() }
        }
    }
}

// 隐私区（原隐私页正文原样搬移）
@Composable
private fun PrivacySettingsSection(
    context: Context,
    scope: CoroutineScope,
) {
        // 隐私三件套（M 批 #10）
        @Composable
        fun privacyRow(title: String, sub: String, checked: Boolean,
                       onChange: (Boolean) -> Unit) {
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(title, fontSize = 16.sp)
                    Text(sub, fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 3.dp))
                }
                Switch(checked = checked, onCheckedChange = onChange)
            }
            HorizontalDivider(
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
        }
        privacyRow("无痕模式",
            "不记播放/搜索历史与阅读进度，不跑追更与自动更新检查；" +
                "仅本次运行有效，重启自动关闭",
            PrivacySettings.incognito) { PrivacySettings.updateIncognito(it) }
        privacyRow("封面模糊",
            "全部封面图模糊显示（低版本系统为暗色遮罩）",
            PrivacySettings.blurCovers) {
            PrivacySettings.setBlurCovers(context, it) }
        privacyRow("防截屏",
            "禁止截屏/录屏，最近任务缩略图不显示内容",
            PrivacySettings.secureScreen) {
            PrivacySettings.setSecureScreen(context, it) }
        // DoH 防 DNS 污染（默认关）：只对本地运营商 DNS 劫持有效，
        // 403/PoW/IP 风控类失败开它也救不了；查询域名会发给阿里/360
        privacyRow("DoH 防 DNS 污染",
            "经阿里/360 加密 DNS 解析源站/封面/播放域名，绕开本地" +
                "运营商 DNS 劫持；失败自动回退系统 DNS。默认关，" +
                "源站打不开但换网络正常时再开（播放下次起播生效）",
            com.yueying.player.data.net.DohSettings.enabled) {
            com.yueying.player.data.net.DohSettings.setEnabled(context, it) }
        // 端侧 AI 增强（批次F4）：纯本地语义搜索/合并佐证/分类兜底，
        // 默认关；无端侧模型时规则降级完整可用，不上传数据
        privacyRow("端侧 AI 增强",
            "本地语义搜索（同义词/拼音/模糊）、同剧合并佐证、分类兜底；" +
                "纯本地不上传。当前：" +
                com.yueying.player.data.ai.AiSettings.statusText(),
            com.yueying.player.data.ai.AiSettings.enabled) {
            com.yueying.player.data.ai.AiSettings.setEnabled(context, it) }
        // 跨源找回自动兜底（M 批 #15）与隐私同页管理
        var autoRecover by remember {
            mutableStateOf(AliasStore.autoRecover(context)) }
        privacyRow("收藏失效自动找回",
            "收藏源失效时自动跨源搜索同名剧，高置信才迁移收藏与进度",
            autoRecover) { on ->
            autoRecover = on
            scope.launch(Dispatchers.IO) { AliasStore.setAutoRecover(context, on) }
        }
}

// 播放设置区（原播放设置页正文原样搬移，完成按钮关合并页）
@Composable
private fun PlaybackSettingsSection(
    context: Context,
    skipCfgState: MutableState<SkipIntroOutro>,
    onDone: () -> Unit,
) {
    var skipCfg by skipCfgState
            // 跳过片头片尾（P2-20）：开关 + 秒数步进，改动即存；
            // 短视频（≤3 分钟）与无下一集时不自动跳（SkipLogic 护栏）
            fun updateSkip(cfg: SkipIntroOutro) {
                skipCfg = cfg.sanitized()
                PlaybackSettings.save(context, skipCfg)
            }
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    .glassSurface(RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("自动跳过片头片尾", fontSize = 14.sp)
                    Text("开播跳过片头、片尾自动切下一集；短视频不跳",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp))
                }
                Switch(checked = skipCfg.enabled, onCheckedChange = { on ->
                    updateSkip(skipCfg.copy(enabled = on))
                })
            }
            @Composable
            fun skipSecondsRow(title: String, seconds: Int,
                               onChange: (Int) -> Unit) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                        .glassSurface(RoundedCornerShape(16.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Text(title, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    MineGlassPill("−5 秒", enabled = seconds > 0) {
                        onChange((seconds - 5).coerceAtLeast(0))
                    }
                    Text("$seconds 秒", fontSize = 14.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp))
                    MineGlassPill("+5 秒",
                        enabled = seconds < SkipIntroOutro.MAX_SEC) {
                        onChange((seconds + 5)
                            .coerceAtMost(SkipIntroOutro.MAX_SEC))
                    }
                }
            }
            skipSecondsRow("片头时长", skipCfg.introSec) { sec ->
                updateSkip(skipCfg.copy(introSec = sec))
            }
            skipSecondsRow("片尾时长", skipCfg.outroSec) { sec ->
                updateSkip(skipCfg.copy(outroSec = sec))
            }
            Text("秒数设为 0 表示该侧不跳。设置对下一集/重新进入播放生效。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp))
            MineGoldPill("完成", modifier = Modifier.fillMaxWidth()
                .padding(top = 16.dp)) { onDone() }
}

// 手动验证弹窗（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeChallengePage(
    adapterState: MutableState<SourceAdapter?>,
    showChallengeState: MutableState<Boolean>,
    loadFn: (Boolean, Boolean) -> Unit,
) {
    var adapter by adapterState
    var showChallenge by showChallengeState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    adapter?.let { a ->
        ChallengeVerifyDialog(a,
            onDone = { ok ->
                showChallenge = false
                if (ok) load() // Cookie 已回填，重试原请求
            },
            onDismiss = { showChallenge = false })
    }
}

/** 统一源管理删除分类（任务C）：决定走哪条删除路径。 */
private enum class SourceDeleteKind {
    BUILTIN, TVBOX_SITE, TVBOX_SUB, CUSTOM, PLAYLIST,
    MERGED_PLAYLIST, LOCALRULE, PARK,
}

/** 待二次确认的删除（确认条就地展开在该行下方）。 */
private data class PendingSourceDelete(
    val kind: SourceDeleteKind,
    val id: String,
    val name: String,
    val consequence: String,
    val successMsg: String,
    val extraIds: List<String> = emptyList(),
    /** TVBox 删除锁定的订阅 URL（点击时捕获，防期间切订阅删错）。 */
    val subUrl: String? = null,
)

// 添加源页（自 HomeScreen 拆分，正文原样搬移；源管理区为任务C
// 统一全部源删除：内置/TVBox/手动/导入/本地规则订阅/Park 插件）
@Composable
internal fun HomeAddSourcePage(
    context: Context,
    adultModeState: MutableState<Boolean>,
    showAddSourceState: MutableState<Boolean>,
    customNameState: MutableState<String>,
    customAddrState: MutableState<String>,
    customMsgState: MutableState<String?>,
    addingSourceState: MutableState<Boolean>,
    tabState: MutableState<HomeTab>,
    importingPlaylistState: MutableState<Boolean>,
    adapters: List<SourceAdapter>,
    onAdaptersChanged: (List<SourceAdapter>) -> Unit,
    visibleAdapters: List<SourceAdapter>,
    scope: CoroutineScope,
    playlistPicker: ActivityResultLauncher<Array<String>>,
    selectSource: (SourceAdapter) -> Unit,
    setGroupOverride: (SourceAdapter, Boolean) -> Unit,
    isAdultManifest: (SourceManifest) -> Boolean?,
    // 导入源/书源订阅（原规则编辑器内嵌区迁入）落盘后重建回调
    onLocalRuleSaved: () -> Unit = {},
    onLocalRuleSavedGrouped: () -> Unit = {},
    isTop: Boolean = true,
    onOpenPark: () -> Unit = {},
) {
    var adultMode by adultModeState
    var showAddSource by showAddSourceState
    var customName by customNameState
    var customAddr by customAddrState
    var customMsg by customMsgState
    var addingSource by addingSourceState
    var tab by tabState
    var importingPlaylist by importingPlaylistState
    // ---- 统一源管理（任务C）状态与逻辑 ----
    var pendingDelete by remember { mutableStateOf<PendingSourceDelete?>(null) }
    var deletingSource by remember { mutableStateOf(false) }
    var manageTick by remember { mutableStateOf(0) }
    var safeTick by remember { mutableStateOf(0) }
    // 内置源 id 集（清单进程内缓存，组合期读不重复解析 assets）
    val builtinIds = remember {
        SourceRegistry.allManifests(context).map { it.id }.toSet() }
    var deletedBuiltin by remember {
        mutableStateOf<List<SourceManifest>>(emptyList()) }
    var tvBoxSub by remember { mutableStateOf<TvBoxImport.Subscription?>(null) }
    var tvBoxSubDeleted by remember { mutableStateOf(false) }
    LaunchedEffect(manageTick) {
        val loaded = runCatchingCancellable {
            withContext(Dispatchers.IO) {
                val sub = TvBoxImport.current(context)
                Triple(SourceRegistry.deletedBuiltinManifests(context), sub,
                    TvBoxImport.isSubscriptionDeleted(context, sub))
            }
        }.getOrNull() ?: return@LaunchedEffect
        deletedBuiltin = loaded.first
        tvBoxSub = loaded.second
        tvBoxSubDeleted = loaded.third
    }
    // 已删内置源只列当前模式（成人隔离 fail-closed，判定见父级）
    val shownDeletedBuiltin = deletedBuiltin
        .filter { isAdultManifest(it) == adultMode }
    fun deleteKindOf(a: SourceAdapter): SourceDeleteKind? = when {
        a.unwrap() is HuangdouMergedAdapter -> SourceDeleteKind.MERGED_PLAYLIST
        a.manifest.id.startsWith("park-") -> SourceDeleteKind.PARK
        a.manifest.id.startsWith("tvbox-") -> SourceDeleteKind.TVBOX_SITE
        a.manifest.id.startsWith("custom-") -> SourceDeleteKind.CUSTOM
        a.manifest.id.startsWith("playlist-") -> SourceDeleteKind.PLAYLIST
        a.manifest.id.startsWith("localrule-") ||
            a.manifest.type == "localrule" -> SourceDeleteKind.LOCALRULE
        a.manifest.id in builtinIds -> SourceDeleteKind.BUILTIN
        else -> null // 未知类型源不给删除入口，避免误删/假删
    }
    fun consequenceOf(kind: SourceDeleteKind): String = when (kind) {
        SourceDeleteKind.BUILTIN ->
            "内置源将隐藏，可在下方「已删除内置源」恢复；收藏/历史保留。"
        SourceDeleteKind.TVBOX_SITE ->
            "将从当前 TVBox 订阅删除该站，刷新订阅也不会回来。"
        SourceDeleteKind.TVBOX_SUB ->
            "将清缓存并停用该订阅全部站点（普通/成人两模式），" +
                "启动刷新不再导入；之后在订阅管理重新导入/切换可恢复。" +
                "单站删除记录保留。"
        SourceDeleteKind.CUSTOM -> "手动源将被删除，地址记录一并移除。"
        SourceDeleteKind.PLAYLIST -> "导入列表将被删除，本地索引一并移除。"
        SourceDeleteKind.MERGED_PLAYLIST ->
            "将删除合并的导入列表，黄豆恢复独立内置源（之后可再删黄豆）。"
        SourceDeleteKind.LOCALRULE ->
            "本地规则/订阅源将被删除；书源订阅本身保留，" +
                "重新同步订阅可能再次装入。"
        SourceDeleteKind.PARK ->
            "插件将被卸载，脚本与本地数据一并删除，需重新安装才能恢复。"
    }
    fun pendingTvBoxSub(p: PendingSourceDelete): TvBoxImport.Subscription =
        p.subUrl?.let { TvBoxImport.Subscription(tvBoxSub?.name ?: "订阅", it) }
            ?: TvBoxImport.current(context)
    fun performDelete(p: PendingSourceDelete) {
        if (deletingSource) return
        deletingSource = true
        val affected = if (p.kind == SourceDeleteKind.TVBOX_SUB) {
            adapters.filter { it.manifest.id.startsWith("tvbox-") }
                .map { it.manifest.id }
        } else listOf(p.id) + p.extraIds
        scope.launch {
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    when (p.kind) {
                        SourceDeleteKind.BUILTIN ->
                            SourceDeletion.disableBuiltin(context, p.id)
                        SourceDeleteKind.TVBOX_SITE -> TvBoxImport.deleteSite(
                            context, pendingTvBoxSub(p), p.id)
                        SourceDeleteKind.TVBOX_SUB ->
                            TvBoxImport.deleteSubscription(
                                context, pendingTvBoxSub(p))
                        SourceDeleteKind.CUSTOM ->
                            CustomSources.remove(context, p.id)
                        SourceDeleteKind.PLAYLIST ->
                            PlaylistImport.remove(context, p.id)
                        SourceDeleteKind.MERGED_PLAYLIST ->
                            p.extraIds.forEach { PlaylistImport.remove(context, it) }
                        SourceDeleteKind.LOCALRULE ->
                            com.yueying.player.data.source.LocalRules
                                .remove(context, p.id)
                        SourceDeleteKind.PARK ->
                            com.yueying.player.data.source.park.ParkPlugins
                                .remove(context, p.id.removePrefix("park-"))
                    }
                }
            }.onSuccess {
                // 清该源缓存/快照并重建注册表刷新 adapters（任务C）；
                // 安全模式下 adaptersAsync 仍只建内置源，不提前恢复
                AppCache.invalidateSources(affected)
                SnapshotStore.delete(context, affected)
                val rebuilt = runCatchingCancellable {
                    SourceRegistry.adaptersAsync(context) }.getOrNull()
                if (rebuilt != null) onAdaptersChanged(rebuilt)
                else onAdaptersChanged(adapters.filterNot {
                    it.manifest.id in affected })
                customMsg = p.successMsg
                pendingDelete = null
                manageTick++; safeTick++
            }.onFailure { customMsg = it.message ?: "删除失败" }
            deletingSource = false
        }
    }
    fun restoreBuiltin(list: List<SourceManifest>) {
        if (deletingSource || list.isEmpty()) return
        deletingSource = true
        scope.launch {
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    list.forEach { SourceDeletion.restoreBuiltin(context, it.id) }
                }
            }.onSuccess {
                val rebuilt = runCatchingCancellable {
                    SourceRegistry.adaptersAsync(context) }.getOrNull()
                if (rebuilt != null) onAdaptersChanged(rebuilt)
                customMsg = if (list.size == 1) "已恢复「${list.first().name}」"
                    else "已恢复 ${list.size} 个内置源"
                manageTick++
            }.onFailure { customMsg = it.message ?: "恢复失败" }
            deletingSource = false
        }
    }
    // 删除二次确认条（金边玻璃行卡，与订阅切换确认同式），就地展开
    @Composable
    fun deleteConfirmCard(p: PendingSourceDelete) {
        Column(Modifier.padding(bottom = 8.dp).fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.13f))
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text("删除「${p.name}」？", fontSize = 14.sp)
            Text(p.consequence, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 3.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                MineGoldPill(if (deletingSource) "删除中…" else "确认删除",
                    enabled = !deletingSource) { performDelete(p) }
                MineGlassPill("取消", enabled = !deletingSource) {
                    pendingDelete = null }
            }
        }
    }
    minePage("添加源", { showAddSource = false; customMsg = null },
        isTop = isTop) {
            Column {
                GlassTextField(customName, { customName = it },
                    placeholder = { Text("名称（可空）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                // .search 胶囊行：MacCMS 采集地址 + 行内金色「添加」
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 10.dp)) {
                    GlassTextField(customAddr, { customAddr = it },
                        placeholder = { Text("MacCMS 采集地址") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    MineGoldPill(if (addingSource) "探测中…" else "添加",
                        enabled = !addingSource && customAddr.isNotBlank()) {
                        val mode = adultMode // 以添加时模式归组，不被站名关键词切走
                        val nameAtClick = customName; val addrAtClick = customAddr
                        addingSource = true; customMsg = "探测中…"
                        scope.launch {
                            runCatchingCancellable { sourceCall(30_000) {
                                CustomSources.add(context, nameAtClick, addrAtClick) } }
                                .onSuccess { manifest ->
                                    val added = MacCmsAdapter(manifest)
                                    setGroupOverride(added, mode)
                                    // 新源 id 可能与旧删源同键，清其缓存/快照（P1-10）
                                    AppCache.invalidateSources(listOf(manifest.id))
                                    SnapshotStore.delete(context, listOf(manifest.id))
                                    if (adapters.none { it.manifest.id == manifest.id })
                                        onAdaptersChanged(adapters + added)
                                    customName = ""; customAddr = ""; customMsg = null
                                    // 成功必关页（P3-7）：探测期间切了模式也关，
                                    // 只是不切到该源；Toast 明示归组模式
                                    if (adultMode == mode) {
                                        selectSource(added); tab = HomeTab.DISCOVER
                                    }
                                    showAddSource = false
                                    android.widget.Toast.makeText(context,
                                        "已添加「${manifest.name}」到${if (mode) "成人" else "普通"}模式",
                                        android.widget.Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { customMsg = it.message ?: "添加失败" }
                            addingSource = false
                        }
                    }
                }
                Text("填域名或采集接口地址，自动识别探测；添加后按当前模式归组",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
                // m3u/txt 播放列表导入（大文件流式解析建索引，默认成人模式）
                MineGroupLabel("导入播放列表")
                MineGoldPill(if (importingPlaylist) "导入解析中…" else "选择 m3u / txt 文件导入",
                    enabled = !importingPlaylist) {
                    playlistPicker.launch(arrayOf("*/*"))
                }
                Text("按剧名聚合集数，列表/搜索/选集/直链播放；导入后在成人模式显示",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
                // 导入源 / 书源订阅（原规则编辑器内嵌区拆出合并到此）：
                // 粘贴规则/阅读书源 JSON 转换导入 + 书源网络订阅，
                // 落盘分组纪律与原内嵌区完全一致
                MineGroupLabel("导入源 / 书源订阅")
                RuleImportSection(adultMode = adultMode,
                    onSaved = onLocalRuleSaved,
                    onSavedGrouped = onLocalRuleSavedGrouped)
                // Park 插件源入口（恒成人，普通模式连名称都不露）：
                // 直达官方 index 浏览选装，自定义仓/URL 直装在插件页内
                if (adultMode) {
                    MineGroupLabel("插件源（Park）")
                    MineInfoRow(
                        title = "Hentai-Park 官方插件仓",
                        subtitle = "浏览官方 index 全部插件，逐个手动" +
                            "安装/更新（不自动安装）\n" +
                            com.yueying.player.data.source.park
                                .ParkRepos.OFFICIAL_INDEX,
                        detail = "浏览 ›",
                        subtitleMaxLines = 3,
                        onClick = { onOpenPark() },
                    )
                }
                customMsg?.let { Text(it, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp)) }
                // 安全模式：外部源未加载进 adapters，正常删除列表够不着
                // 问题源（横幅说「可在我的删除」此前不成立）。此处直读
                // 磁盘列出外部源的脱敏条目（只显类型+id 哈希，不显源名/
                // 地址，成人源不泄漏到普通模式），可逐个删除后恢复全部源。
                if (com.yueying.player.data.StartupGuard.safeMode) {
                    var safeEntries by remember {
                        mutableStateOf<List<Pair<SourceDeleteKind, String>>>(
                            emptyList()) }
                    LaunchedEffect(safeTick) {
                        safeEntries = runCatchingCancellable {
                            withContext(Dispatchers.IO) {
                                val out = mutableListOf<
                                    Pair<SourceDeleteKind, String>>()
                                runCatching { CustomSources.load(context) }
                                    .getOrDefault(emptyList())
                                    .forEach {
                                        out += SourceDeleteKind.CUSTOM to it.id }
                                runCatching { PlaylistImport.load(context) }
                                    .getOrDefault(emptyList())
                                    .forEach {
                                        out += SourceDeleteKind.PLAYLIST to
                                            it.manifest.id }
                                runCatching {
                                    com.yueying.player.data.source.LocalRules
                                        .load(context)
                                }.getOrDefault(emptyList())
                                    .forEach {
                                        out += SourceDeleteKind.LOCALRULE to
                                            it.manifest.id }
                                runCatching {
                                    com.yueying.player.data.source.park
                                        .ParkPlugins.load(context)
                                }.getOrDefault(emptyList())
                                    .forEach {
                                        out += SourceDeleteKind.PARK to
                                            it.manifest.sourceId }
                                out
                            }
                        }.getOrDefault(emptyList())
                    }
                    MineGroupLabel("安全模式：未加载的外部源（脱敏）")
                    if (safeEntries.isEmpty()) {
                        MineInfoRow("无外部源文件", detail = "可直接恢复全部源")
                    }
                    safeEntries.forEach { (kind, id) ->
                        val kindName = when (kind) {
                            SourceDeleteKind.CUSTOM -> "手动源"
                            SourceDeleteKind.PLAYLIST -> "导入列表"
                            SourceDeleteKind.LOCALRULE -> "本地规则源"
                            SourceDeleteKind.PARK -> "插件源"
                            else -> "外部源"
                        }
                        val displayName = "$kindName #${CrashLog.hash8(id)}"
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .glassSurface(RoundedCornerShape(16.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(displayName, fontSize = 14.sp, maxLines = 1)
                                Text("安全模式未加载 · 删除后点横幅恢复全部源",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp))
                            }
                            MineGlassPill("删除", enabled = !deletingSource) {
                                pendingDelete = PendingSourceDelete(
                                    kind, id, displayName,
                                    consequenceOf(kind),
                                    "已删除该外部源，可恢复全部源")
                            }
                        }
                        pendingDelete?.takeIf {
                            it.kind == kind && it.id == id
                        }?.let { deleteConfirmCard(it) }
                    }
                }
                // ---- 全部源管理（任务C）：只显当前模式源（visibleAdapters
                // 已按模式 fail-closed 过滤，成人源名不进普通模式），
                // 内置/TVBox/手动/导入/本地规则订阅/Park 插件统一可删，
                // 删除二次确认，删后清缓存快照并重建 adapters。
                MineGroupLabel(
                    "全部源管理 · ${if (adultMode) "成人" else "普通"}模式")
                Text("只显示当前模式的源，另一模式请切换后管理；" +
                    "删除需二次确认。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp, start = 2.dp))
                val managed = visibleAdapters.mapNotNull { a ->
                    deleteKindOf(a)?.let { a to it } }
                if (managed.isEmpty()) {
                    MineInfoRow("当前模式暂无可用源",
                        detail = "添加/导入后显示")
                }
                val groupOrder = listOf(
                    SourceDeleteKind.BUILTIN to "内置源",
                    SourceDeleteKind.TVBOX_SITE to "TVBox 站点",
                    SourceDeleteKind.CUSTOM to "手动源",
                    SourceDeleteKind.PLAYLIST to "导入列表",
                    SourceDeleteKind.MERGED_PLAYLIST to "导入列表（已合并）",
                    SourceDeleteKind.LOCALRULE to "本地规则 / 订阅源",
                    SourceDeleteKind.PARK to "插件源",
                )
                groupOrder.forEach { (kind, label) ->
                    val rows = managed.filter { it.second == kind }
                    if (rows.isEmpty()) return@forEach
                    MineGroupLabel("${label}（${rows.size}）")
                    rows.forEach { (a, rowKind) ->
                        val mergedIds = a.unwrapAs<HuangdouMergedAdapter>()
                            ?.playlistIds
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .glassSurface(RoundedCornerShape(16.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(a.manifest.name, fontSize = 14.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text(when (rowKind) {
                                    SourceDeleteKind.BUILTIN ->
                                        "内置源 · 可删除可恢复 · " +
                                            (a.manifest.baseUrls.firstOrNull()
                                                ?: a.manifest.type)
                                    SourceDeleteKind.TVBOX_SITE ->
                                        "${a.manifest.note ?: "TVBox 订阅"} · " +
                                            (a.manifest.baseUrls.firstOrNull()
                                                ?: "")
                                    SourceDeleteKind.CUSTOM ->
                                        "手动源 · " +
                                            (a.manifest.baseUrls.firstOrNull()
                                                ?: "")
                                    SourceDeleteKind.PLAYLIST ->
                                        "导入列表 · ${a.manifest.note ?: ""}"
                                    SourceDeleteKind.MERGED_PLAYLIST ->
                                        "黄豆已合并导入列表 · " +
                                            "删除导入库后恢复独立黄豆源"
                                    SourceDeleteKind.LOCALRULE ->
                                        "本地规则/订阅源 · " +
                                            (a.manifest.baseUrls.firstOrNull()
                                                ?: "")
                                    SourceDeleteKind.PARK ->
                                        "插件源 · ${a.manifest.note ?: ""}"
                                    SourceDeleteKind.TVBOX_SUB -> ""
                                }, fontSize = 12.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp))
                            }
                            MineGlassPill("删除", enabled = !deletingSource) {
                                pendingDelete = PendingSourceDelete(
                                    kind = rowKind,
                                    id = a.manifest.id,
                                    name = a.manifest.name,
                                    consequence = consequenceOf(rowKind),
                                    successMsg = when (rowKind) {
                                        SourceDeleteKind.BUILTIN ->
                                            "已删除「${a.manifest.name}」，" +
                                                "可在下方恢复"
                                        SourceDeleteKind.MERGED_PLAYLIST ->
                                            "已删除导入列表，黄豆恢复独立源"
                                        else -> "已删除「${a.manifest.name}」"
                                    },
                                    extraIds = mergedIds ?: emptyList(),
                                    subUrl = if (rowKind ==
                                        SourceDeleteKind.TVBOX_SITE)
                                        tvBoxSub?.url else null)
                            }
                        }
                        pendingDelete?.takeIf {
                            it.kind == rowKind && it.id == a.manifest.id
                        }?.let { deleteConfirmCard(it) }
                    }
                }
                // TVBox 整订阅删除：订阅本身不分模式（站点已按模式
                // 分列上方），删整个订阅影响两模式，确认条明示。
                MineGroupLabel("TVBox 订阅")
                val sub = tvBoxSub
                if (sub == null) {
                    MineInfoRow("TVBox 订阅", detail = "读取中…")
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                            .glassSurface(RoundedCornerShape(16.dp))
                            .padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text("当前订阅「${sub.name}」", fontSize = 14.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (tvBoxSubDeleted)
                                "已删除停用 · 在订阅管理重新导入/切换可恢复"
                                else "删除整个订阅将清缓存并停用（两模式站点）",
                                fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme
                                    .onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp))
                        }
                        if (!tvBoxSubDeleted) {
                            MineGlassPill("删除订阅",
                                enabled = !deletingSource) {
                                pendingDelete = PendingSourceDelete(
                                    kind = SourceDeleteKind.TVBOX_SUB,
                                    id = "tvbox-subscription",
                                    name = "TVBox 订阅「${sub.name}」",
                                    consequence = consequenceOf(
                                        SourceDeleteKind.TVBOX_SUB),
                                    successMsg = "已删除 TVBox 订阅" +
                                        "「${sub.name}」，可在订阅管理重新导入",
                                    subUrl = sub.url)
                            }
                        }
                    }
                    pendingDelete?.takeIf {
                        it.kind == SourceDeleteKind.TVBOX_SUB
                    }?.let { deleteConfirmCard(it) }
                }
                // 已删除内置源恢复入口（只列当前模式，撤销删除）
                MineGroupLabel("已删除内置源（可恢复）")
                if (shownDeletedBuiltin.isEmpty()) {
                    MineInfoRow("无已删除内置源",
                        detail = "删除后在此恢复")
                } else {
                    if (shownDeletedBuiltin.size > 1) {
                        MineGlassPill(
                            "全部恢复（${shownDeletedBuiltin.size}）",
                            enabled = !deletingSource,
                            modifier = Modifier.padding(bottom = 8.dp)) {
                            restoreBuiltin(shownDeletedBuiltin)
                        }
                    }
                    shownDeletedBuiltin.forEach { m ->
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .padding(bottom = 8.dp)
                                .glassSurface(RoundedCornerShape(16.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(m.name, fontSize = 14.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                                Text("已删除内置源 · " +
                                    (m.baseUrls.firstOrNull() ?: m.type),
                                    fontSize = 12.sp, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp))
                            }
                            MineGlassPill("恢复", enabled = !deletingSource) {
                                restoreBuiltin(listOf(m))
                            }
                        }
                    }
                }
            }
    }
}

// 版本更新页（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeUpdatePage(
    context: Context,
    showUpdateState: MutableState<Boolean>,
    updateUrlState: MutableState<String>,
    updateMsgState: MutableState<String?>,
    updateBusyState: MutableState<Boolean>,
    updateFoundState: MutableState<UpdateInfo?>,
    scope: CoroutineScope,
) {
    var showUpdate by showUpdateState
    var updateUrl by updateUrlState
    var updateMsg by updateMsgState
    var updateBusy by updateBusyState
    var updateFound by updateFoundState
    minePage("版本更新", { showUpdate = false; updateMsg = null }) {
            Column {
                // 检查地址（P1-13）：https 静态 JSON，无地址时启动不检查、不弹窗
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassTextField(updateUrl, { updateUrl = it },
                        placeholder = { Text("版本检查地址（https JSON）") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    MineGoldPill(if (updateBusy) "检查中…" else "保存并检查",
                        enabled = !updateBusy) {
                        UpdateChecker.setCheckUrl(context, updateUrl)
                        updateBusy = true; updateMsg = "检查中…"; updateFound = null
                        scope.launch {
                            val result = runCatchingCancellable {
                                UpdateChecker.checkManual(context) }
                                .getOrElse { com.yueying.player.data.UpdateCheckResult(
                                    null, "检查失败：${it.message ?: "未知错误"}") }
                            updateFound = result.info
                            updateMsg = result.message
                            updateBusy = false
                        }
                    }
                }
                Text("地址指向静态 JSON：{\"versionName\":\"4.3.0\",\"versionCode\":40300," +
                    "\"downloadUrl\":\"https://…/yueying.apk\",\"notes\":\"说明\"}。" +
                    "留空保存即关闭自动检查；自动检查 24 小时最多一次。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 12.dp,
                        start = 2.dp))
                MineInfoRow("当前版本", detail = "v${AppVersion.NAME}",
                    selected = true)
                updateFound?.let { info ->
                    MineInfoRow("新版本", subtitle = info.notes,
                        detail = "v${info.versionName}", selected = true)
                    if (info.downloadUrl != null) {
                        MineGoldPill("前往下载新版 APK",
                            modifier = Modifier.padding(top = 4.dp)) {
                            runCatching {
                                context.startActivity(android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(info.downloadUrl)))
                            }.onFailure { updateMsg = "无法打开下载链接" }
                        }
                    }
                }
                updateMsg?.let { Text(it, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 10.dp, start = 2.dp)) }
            }
    }
}

// 备份与恢复页（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeBackupPage(
    context: Context,
    adultModeState: MutableState<Boolean>,
    groupOverridesState: MutableState<Map<String, Boolean>>,
    autoAdultIdsState: MutableState<Set<String>>,
    favoritesState: MutableState<List<Favorite>>,
    ruleVersionState: MutableState<Int>,
    showBackupState: MutableState<Boolean>,
    backupMsgState: MutableState<String?>,
    backupBusyState: MutableState<Boolean>,
    backupSummaryState: MutableState<BackupManager.Summary?>,
    pendingExportAllState: MutableState<Boolean?>,
    exportAllAtLaunchState: MutableState<Boolean>,
    pendingImportTextState: MutableState<String?>,
    pendingImportPreviewState: MutableState<BackupManager.Preview?>,
    searchHistoryState: MutableState<List<String>>,
    adapters: List<SourceAdapter>,
    onAdaptersChanged: (List<SourceAdapter>) -> Unit,
    scope: CoroutineScope,
    backupExportPicker: ActivityResultLauncher<String>,
    backupImportPicker: ActivityResultLauncher<Array<String>>,
    isAdultId: (String) -> Boolean,
    loadSearchHistory: () -> List<String>,
) {
    var adultMode by adultModeState
    var groupOverrides by groupOverridesState
    var autoAdultIds by autoAdultIdsState
    var favorites by favoritesState
    var ruleVersion by ruleVersionState
    var showBackup by showBackupState
    var backupMsg by backupMsgState
    var backupBusy by backupBusyState
    var backupSummary by backupSummaryState
    var pendingExportAll by pendingExportAllState
    var exportAllAtLaunch by exportAllAtLaunchState
    var pendingImportText by pendingImportTextState
    var pendingImportPreview by pendingImportPreviewState
    var searchHistory by searchHistoryState
    // 打开备份页即刷新分模式计数（成人计数只在成人模式展示，
    // 普通模式只提示「含成人数据」不泄漏条数）
    LaunchedEffect(showBackup, adultMode) {
        backupSummary = runCatching {
            BackupManager.summary(context) { id -> isAdultId(id) }
        }.getOrNull()
    }
    minePage("备份与恢复", { showBackup = false; backupMsg = null
        pendingExportAll = null
        pendingImportText = null; pendingImportPreview = null }) {
        Column {
            val sum = backupSummary
            if (sum == null) {
                MineInfoRow("正在统计本机数据…", detail = "稍候")
            } else if (adultMode) {
                MineInfoRow("收藏", detail = "普通 ${sum.favoritesNormal} · 成人 ${sum.favoritesAdult}")
                MineInfoRow("历史", detail = "普通 ${sum.historyNormal} · 成人 ${sum.historyAdult}")
                MineInfoRow("搜索历史", detail = "普通 ${sum.searchNormal} · 成人 ${sum.searchAdult}")
                MineInfoRow("阅读进度", detail = "普通 ${sum.readerNormal} · 成人 ${sum.readerAdult}")
                MineInfoRow("手动源 / 分组修正",
                    detail = "手动 ${sum.customNormal + sum.customAdult} · 修正 ${sum.groupOverrides}")
            } else {
                MineInfoRow("收藏（普通模式）", detail = "${sum.favoritesNormal} 条")
                MineInfoRow("历史（普通模式）", detail = "${sum.historyNormal} 条")
                MineInfoRow("搜索历史（普通模式）", detail = "${sum.searchNormal} 条")
                MineInfoRow("阅读进度（普通模式）", detail = "${sum.readerNormal} 条")
                MineInfoRow("手动源（普通模式）", detail = "${sum.customNormal} 个")
            }
            MineInfoRow("订阅 / 规则包",
                detail = "${sum?.subscriptionName ?: "-"} · " +
                    if (sum?.hasRulePack == true) "含本地规则包" else "内置规则")
            Text("备份含收藏、历史、规则包、手动源、订阅、分组修正、" +
                "搜索历史与阅读进度；不含模式口令与 bilio 账号密码。" +
                "订阅地址与规则包为配置类，两种导出都包含。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp))
            MineGroupLabel("导出（系统文件选择器保存 JSON）")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MineGoldPill("导出全部数据", enabled = !backupBusy) {
                    pendingExportAll = true; backupMsg = null
                }
                MineGlassPill("仅导出当前模式", enabled = !backupBusy) {
                    pendingExportAll = false; backupMsg = null
                }
            }
            pendingExportAll?.let { exportAll ->
                Column(Modifier.padding(top = 12.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.13f))
                    .border(1.dp, MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Text(when {
                        exportAll && sum?.hasAdultData == true ->
                            "注意：全部导出将包含成人模式的收藏、历史、" +
                                "搜索历史等数据，备份文件请妥善保管，不要分享给他人。"
                        exportAll -> "导出全部数据（当前无成人模式数据）。"
                        adultMode ->
                            "仅导出成人模式数据，备份文件将包含成人模式内容，请妥善保管。"
                        else -> "仅导出普通模式数据，不含成人模式内容。"
                    }, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 10.dp)) {
                        MineGoldPill("确认导出", enabled = !backupBusy) {
                            exportAllAtLaunch = exportAll
                            val stamp = java.text.SimpleDateFormat(
                                "yyyyMMdd-HHmm", java.util.Locale.CHINA)
                                .format(java.util.Date())
                            backupExportPicker.launch("yueying-backup-$stamp.json")
                        }
                        MineGlassPill("取消", enabled = !backupBusy) {
                            pendingExportAll = null
                        }
                    }
                }
            }
            MineGroupLabel("导入恢复（合并，不清空现有数据）")
            MineGoldPill(if (backupBusy) "处理中…" else "从备份文件导入",
                enabled = !backupBusy) {
                backupImportPicker.launch(arrayOf("*/*"))
            }
            pendingImportPreview?.let { preview ->
                Column(Modifier.padding(top = 12.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.13f))
                    .border(1.dp, MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)) {
                    val whenText = if (preview.exportedAt > 0)
                        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                            java.util.Locale.CHINA)
                            .format(java.util.Date(preview.exportedAt)) else "未知时间"
                    Text("备份文件（$whenText，范围 ${preview.scope}）：收藏 " +
                        "${preview.favorites} · 历史 ${preview.history} · " +
                        "搜索 ${preview.searchNormal + preview.searchAdult} · " +
                        "阅读 ${preview.reader} · 手动源 ${preview.customSources} · " +
                        "分组修正 ${preview.groupOverrides}" +
                        (preview.subscriptionName?.let { " · 订阅「$it」" } ?: "") +
                        if (preview.hasRulePack) " · 含规则包" else "",
                        fontSize = 14.sp)
                    if (preview.containsAdult) {
                        Text(if (adultMode)
                                "该备份含成人模式数据，导入后在成人模式可见。"
                            else
                                "注意：该备份含成人模式数据，导入后仅在成人模式可见，" +
                                    "普通模式不会显示。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 10.dp)) {
                        MineGoldPill("确认导入", enabled = !backupBusy) {
                            val text = pendingImportText ?: return@MineGoldPill
                            backupBusy = true; backupMsg = "正在合并恢复…"
                            scope.launch {
                                runCatching {
                                    BackupManager.importJson(context, text)
                                }.onSuccess { r ->
                                    // 恢复后刷新内存状态与注册表，旧缓存/快照失效
                                    favorites = loadFavorites(context)
                                    groupOverrides =
                                        UserDataStore.loadGroupOverrides(context)
                                    autoAdultIds =
                                        UserDataStore.loadAutoAdultIds(context)
                                    searchHistory = loadSearchHistory()
                                    ruleVersion = SourceRegistry.ruleVersion(context)
                                    AppCache.clearAll()
                                    SnapshotStore.delete(context,
                                        adapters.map { it.manifest.id })
                                    onAdaptersChanged(
                                        SourceRegistry.adaptersAsync(context))
                                    backupSummary = runCatching {
                                        BackupManager.summary(context) {
                                            id -> isAdultId(id) }
                                    }.getOrNull()
                                    backupMsg = "导入完成：收藏 ${r.favorites} · " +
                                        "历史 ${r.history} · 阅读 ${r.reader} · " +
                                        "新增手动源 ${r.customAdded} · " +
                                        "分组修正 ${r.groupOverrides}" +
                                        (r.ruleVersion?.let { " · 规则包 v$it" } ?: "") +
                                        (r.subscriptionName?.let {
                                            " · 订阅「$it」" } ?: "") +
                                        if (r.warnings.isEmpty()) ""
                                        else "；" + r.warnings.joinToString("；")
                                }.onFailure {
                                    backupMsg = "导入失败：${it.message ?: "未知错误"}"
                                }
                                backupBusy = false
                                pendingImportText = null
                                pendingImportPreview = null
                            }
                        }
                        MineGlassPill("取消", enabled = !backupBusy) {
                            pendingImportText = null
                            pendingImportPreview = null
                        }
                    }
                }
            }
            backupMsg?.let { Text(it, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 10.dp, start = 2.dp)) }
        }
    }
}

// 诊断页（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeDiagPage(
    context: Context,
    adultModeState: MutableState<Boolean>,
    showDiagState: MutableState<Boolean>,
    diagTickState: MutableState<Int>,
    diagRunningState: MutableState<Boolean>,
    diagDoneState: MutableState<Int>,
    diagTotalState: MutableState<Int>,
    diagResultsState: MutableState<Map<String, OneClickDiag>>,
    diagJobState: MutableState<kotlinx.coroutines.Job?>,
    diagMsgState: MutableState<String?>,
    expandedCacheState: MutableState<String?>,
    showScopeState: MutableState<Boolean>,
    versionTapsState: MutableState<Int>,
    versionTapAtState: MutableState<Long>,
    diagBundleTextState: MutableState<String>,
    adapters: List<SourceAdapter>,
    visibleAdapters: List<SourceAdapter>,
    scope: CoroutineScope,
    diagExportPicker: ActivityResultLauncher<String>,
    isAdultId: (String) -> Boolean,
    runOneClickDiag: () -> Unit,
) {
    var adultMode by adultModeState
    var showDiag by showDiagState
    var diagTick by diagTickState
    var diagRunning by diagRunningState
    var diagDone by diagDoneState
    var diagTotal by diagTotalState
    var diagResults by diagResultsState
    var diagJob by diagJobState
    var diagMsg by diagMsgState
    var expandedCache by expandedCacheState
    var showScope by showScopeState
    var versionTaps by versionTapsState
    var versionTapAt by versionTapAtState
    var diagBundleText by diagBundleTextState
    minePage("诊断", { showDiag = false; diagJob?.cancel(); diagRunning = false }, isTop = !showScope) {
            key(diagTick) {
                val stats = Diagnostics.snapshot()
                val healthMap = Diagnostics.healthSnapshot() // P2-25 健康分/冷却
                val diagNow = System.currentTimeMillis()
                val sub = com.yueying.player.data.source.TvBoxImport.current(context)
                val rv = SourceRegistry.ruleVersion(context)
                // 诊断只统计/列出当前模式源，另一模式源名与数量不泄漏
                val tvboxCount = visibleAdapters.count { it.manifest.id.startsWith("tvbox-") }
                val customCount = visibleAdapters.count { it.manifest.id.startsWith("custom-") }
                // 缓存行卡的右侧命中率 + 副行明细（设计稿 11「缓存命中」行）
                fun cacheRow(c: com.yueying.player.data.TtlCache<*, *>)
                    : Pair<String, String> {
                    val total = c.freshHits + c.staleHits + c.misses
                    val rate = if (total == 0) "-"
                        else "${(c.freshHits + c.staleHits) * 100 / total}%"
                    return "命中率 $rate" to
                        "条目 ${c.size} · 新鲜命中 ${c.freshHits} · " +
                        "stale 兜底 ${c.staleHits} · 未命中 ${c.misses}"
                }
                fun copyText(label: String, text: String) {
                    val cm = context.getSystemService(
                        android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData
                        .newPlainText(label, text))
                    diagMsg = "已复制：${label}"
                    android.widget.Toast.makeText(context, "错误信息已复制",
                        android.widget.Toast.LENGTH_SHORT).show()
                }
                Column {
                    // .verline 金边行卡：版本号行保留隐藏入口，界面不写明
                    MineInfoRow("版本号：v${AppVersion.NAME}", detail = "当前版本",
                        selected = true) {
                        val now = System.currentTimeMillis()
                        versionTaps = if (now - versionTapAt > 2000) 1
                            else versionTaps + 1
                        versionTapAt = now
                        if (versionTaps >= 3) {
                            versionTaps = 0; showScope = !showScope
                        }
                    }
                    MineInfoRow("站源总数",
                        subtitle = "内置 ${visibleAdapters.size - tvboxCount - customCount} · TVBox $tvboxCount · 手动 $customCount",
                        detail = "当前模式 ${visibleAdapters.size}")
                    MineInfoRow("当前订阅", subtitle = sub.url,
                        detail = sub.name)
                    // 域名覆盖计数只数当前模式可见源，另一模式覆盖源不泄漏
                    val domainOverrideIds =
                        SourceRegistry.domainOverrideIds(context)
                    val domainOverrideCount = visibleAdapters.count {
                        it.manifest.id in domainOverrideIds
                    }
                    MineInfoRow("规则包",
                        subtitle = if (domainOverrideCount > 0)
                            "域名覆盖 $domainOverrideCount 源（当前模式）" else null,
                        detail = if (rv == 0) "内置" else "v$rv")
                    // 崩溃落盘 + 诊断包（M 批 #5）：记录脱敏，导出只含当前模式源
                    val crashFiles = remember(diagTick) { CrashLog.list(context) }
                    MineInfoRow("崩溃记录",
                        subtitle = if (crashFiles.isEmpty()) "无崩溃记录"
                            else "最近 ${crashFiles.size} 次（点击复制最新，脱敏）",
                        detail = if (crashFiles.isEmpty()) "无"
                            else "${crashFiles.size} 次") {
                        crashFiles.firstOrNull()?.let { f ->
                            copyText("崩溃记录",
                                runCatching { f.readText() }.getOrDefault(""))
                        }
                    }
                    MineInfoRow("导出诊断包",
                        subtitle = "版本/设备/当前模式源状态/崩溃记录，URL 与源名脱敏",
                        detail = "导出") {
                        scope.launch {
                            val section = visibleAdapters.joinToString("\n") { a ->
                                val st = stats[a.manifest.id]
                                val h = healthMap[a.manifest.id]
                                "src#${CrashLog.hash8(a.manifest.id)} " +
                                    "健康=${h?.score(diagNow) ?: "-"} " +
                                    "ok=${st?.okCount ?: 0} fail=${st?.failCount ?: 0} " +
                                    "last=${st?.lastError ?: "-"}"
                            }
                            diagBundleText = withContext(Dispatchers.IO) {
                                CrashLog.diagnosticBundle(context, section) }
                            diagExportPicker.launch("yueying-diagnostics.txt")
                        }
                    }
                    if (crashFiles.isNotEmpty()) {
                        MineInfoRow("清空崩溃记录", detail = "清空") {
                            CrashLog.clear(context); diagTick++
                        }
                    }
                    // DB 关键读失败（M 批 #20）：区分真空与读失败
                    UserDataStore.lastReadError?.let { err ->
                        MineInfoRow("数据库读错误", subtitle = err,
                            detail = "异常", subtitleMaxLines = 3)
                    }
                    // 启动安全模式记录（S 批 StartupGuard）：上次中断阶段/时间
                    com.yueying.player.data.StartupGuard.lastSafeInfo(context)?.let { info ->
                        MineInfoRow("启动安全模式", subtitle = info,
                            detail = if (com.yueying.player.data.StartupGuard.safeMode)
                                "本次安全模式" else "已恢复", subtitleMaxLines = 3)
                    }
                    SourceRegistry.lastBuildErrors.forEach { err ->
                        MineInfoRow("源构建降级",
                            subtitle = "$err（点击复制）",
                            detail = "降级", subtitleMaxLines = 4) {
                            copyText("源构建降级", err)
                        }
                    }
                    // 缓存行卡（详情/图文/播放地址）：点击展开条目，可清空
                    listOf("详情缓存" to AppCache.detail,
                        "图文缓存" to AppCache.article,
                        "播放地址缓存" to AppCache.stream).forEach { (name, c) ->
                        val (rate, line) = cacheRow(c)
                        val expanded = expandedCache == name
                        MineInfoRow(name,
                            subtitle = line + if (expanded) " · 点击收起"
                                else " · 点击查看条目",
                            detail = rate, selected = expanded) {
                            expandedCache = if (expanded) null else name
                        }
                        if (expanded) {
                            // 条目只列当前模式源（结构化键首段=sourceId），
                            // 另一模式条目不展示、不计数
                            fun keySourceId(k: String): String? {
                                val n = k.substringBefore(':')
                                    .toIntOrNull() ?: return null
                                return k.drop(n.toString().length + 1)
                                    .take(n).takeIf { it.length == n }
                            }
                            val entries = c.entriesSnapshot()
                                .filter { (k, _) ->
                                    val sid = keySourceId(k as String)
                                    sid != null && isAdultId(sid) == adultMode
                                }
                            if (entries.isEmpty()) {
                                Text("当前模式暂无条目",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    modifier = Modifier.padding(
                                        start = 14.dp, bottom = 8.dp))
                            } else {
                                val nowMs = System.currentTimeMillis()
                                entries.take(20).forEach { (k, exp) ->
                                    val left = (exp - nowMs) / 1000
                                    MineInfoRow(keySourceId(k as String)
                                            ?: "未知源",
                                        subtitle = (k as String).take(80),
                                        detail = if (left > 0)
                                            "剩 ${left}s" else "已过期(stale)",
                                        subtitleMaxLines = 2)
                                }
                                if (entries.size > 20) Text(
                                    "仅显示最近 20 条，共 ${entries.size} 条",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    modifier = Modifier.padding(
                                        start = 14.dp, bottom = 6.dp))
                            }
                            Row(horizontalArrangement =
                                Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(
                                    start = 2.dp, bottom = 10.dp)) {
                                MineGlassPill("清空$name") {
                                    c.clear(); diagMsg = "$name 已清空"
                                    diagTick++
                                }
                                MineGlassPill("收起") {
                                    expandedCache = null
                                }
                            }
                        }
                    }
                    // 本地目录库状态（阶段2）：只统计当前模式可见源
                    run {
                        var catalogLine by remember(diagTick) {
                            mutableStateOf<String?>(null) }
                        LaunchedEffect(diagTick) {
                            catalogLine = runCatchingCancellable {
                                withContext(Dispatchers.IO) {
                                    val store = CatalogStore.open(context)
                                    val ids = visibleAdapters
                                        .map { it.manifest.id }.toSet()
                                    val st = store.stats(ids, adultMode)
                                    val resumable = store.syncStates(ids)
                                        .count {
                                            it.status.name == "PARTIAL" ||
                                                it.status.name == "RUNNING"
                                        }
                                    "条目 ${st.itemCount} · 源 " +
                                        "${st.sourceCount} · 可续跑分类 " +
                                        "$resumable"
                                }
                            }.getOrNull()
                        }
                        MineInfoRow("本地目录库",
                            subtitle = catalogLine ?: "统计中…",
                            detail = "当前模式")
                    }
                    // 性能打点（P0-5）：对照立项 §7 预算，内存统计重启清零
                    MineGroupLabel("性能（立项 §7 预算）")
                    run {
                        val cold = Perf.coldStartMs
                        MineInfoRow("冷启动",
                            subtitle = "进程创建→首帧绘制" +
                                if (Perf.createToFrameMs >= 0)
                                    "（onCreate→首帧 ${Perf.createToFrameMs}ms）"
                                else "",
                            detail = if (cold < 0) "未完成"
                                else "${cold}ms / 预算 ${Perf.BUDGET_COLD_START_MS}ms" +
                                    if (cold < Perf.BUDGET_COLD_START_MS)
                                        " · 达标" else " · 超标",
                            selected = cold in 0 until Perf.BUDGET_COLD_START_MS)
                        val sessions = Perf.sessions()
                        @Composable fun aggRow(title: String, budget: String,
                                   list: List<Perf.Session>) {
                            val agg = Perf.aggregate(list.map { it.startMs })
                            MineInfoRow(title,
                                subtitle = if (agg == null) "暂无样本（播放后统计）"
                                    else "样本 ${agg.first} · 平均 ${agg.second}ms" +
                                        " · 最大 ${agg.third}ms",
                                detail = budget)
                        }
                        val starts = sessions.filter { !it.reused && !it.isSwitch }
                        aggRow("起播（预取/缓存命中）",
                            "预算 ${Perf.BUDGET_START_HIT_MS}ms",
                            starts.filter { it.prefetchHit || it.preloadHit })
                        aggRow("起播（未命中）",
                            "预算 ${Perf.BUDGET_START_MISS_MS}ms",
                            starts.filter { !it.prefetchHit && !it.preloadHit })
                        val switches = sessions.filter { it.isSwitch }
                        aggRow("切下一集（预取命中）",
                            "预算 ${Perf.BUDGET_SWITCH_HIT_MS}ms",
                            switches.filter { it.prefetchHit || it.preloadHit })
                        aggRow("切下一集（未命中）", "无预算",
                            switches.filter { !it.prefetchHit && !it.preloadHit })
                        // 最近会话明细：起播=取流+首帧，缓冲含 seek 触发
                        sessions.take(8).forEach { s ->
                            val hit = when {
                                s.reused -> "复用实例"
                                s.preloadHit -> "分片预载命中"
                                s.prefetchHit -> "地址预解析命中"
                                else -> "未命中"
                            }
                            MineInfoRow("${s.label} · $hit",
                                subtitle = buildString {
                                    if (s.startMs >= 0) append(
                                        "起播 ${s.startMs}ms（取流 ${s.resolveMs}ms" +
                                        " + 首帧 ${s.firstFrameMs}ms）")
                                    else append("未出首帧")
                                    append(" · 缓冲 ${s.bufferCount} 次" +
                                        "/${s.bufferMs}ms")
                                    append(" · 再缓冲 ${s.rebufferCount} 次" +
                                        "/${s.rebufferMs}ms")
                                    s.error?.let { append(" · 错误：$it") }
                                },
                                detail = when {
                                    s.error != null -> "失败"
                                    s.budgetMs < 0 -> "-"
                                    s.startMs < 0 -> "进行中"
                                    s.startMs < s.budgetMs ->
                                        "达标 ${s.budgetMs}ms"
                                    else -> "超标 ${s.budgetMs}ms"
                                },
                                selected = s.budgetMs >= 0 &&
                                    s.startMs in 0 until s.budgetMs,
                                subtitleMaxLines = 3)
                        }
                    }
                    // 分片缓存（P0-6）：占用/上限/预载状态/清理
                    run {
                        var diskBytes by remember(diagTick) {
                            mutableStateOf<Long?>(null) }
                        LaunchedEffect(diagTick) {
                            diskBytes = runCatchingCancellable {
                                withContext(Dispatchers.IO) {
                                    MediaCache.diskBytes(context) }
                            }.getOrDefault(0L)
                        }
                        val info = MediaCache.cacheInfo()
                        val used = info?.first ?: diskBytes
                        val preload = MediaCache.lastPreload
                        MineInfoRow("分片缓存（SimpleCache）",
                            subtitle = buildString {
                                append("上限 ${MediaCache.MAX_BYTES / 1024 / 1024}MB" +
                                    " · LRU 自动淘汰 · m3u8 列表不缓存")
                                preload?.let {
                                    append("\n下一集预载：${it.detail}") }
                            },
                            detail = when {
                                used == null -> "统计中"
                                used == 0L -> "空"
                                else -> "${used / 1024 / 1024}MB" +
                                    (info?.let { " · ${it.second} 条" } ?: "")
                            },
                            subtitleMaxLines = 3)
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(
                                start = 2.dp, bottom = 10.dp)) {
                            MineGlassPill("清空分片缓存") {
                                scope.launch {
                                    val freed = withContext(Dispatchers.IO) {
                                        MediaCache.clear(context) }
                                    diagMsg = "分片缓存已清空" +
                                        "（释放 ${freed / 1024 / 1024}MB）"
                                    diagTick++
                                }
                            }
                        }
                    }
                    // 缓存容量记账与一键清理（P2-27 cache_meta）：
                    // 打开诊断/刷新时扫描回填记账表；一键清理只清派生
                    // 缓存（跨两模式），收藏/历史/配置永不触碰
                    MineGroupLabel("缓存容量（cache_meta 记账）")
                    run {
                        var cacheRows by remember(diagTick) {
                            mutableStateOf<List<CacheMetaEntity>?>(null) }
                        var cacheBusy by remember(diagTick) {
                            mutableStateOf(false) }
                        var confirmClearCache by remember(diagTick) {
                            mutableStateOf(false) }
                        LaunchedEffect(diagTick) {
                            cacheRows = runCatchingCancellable {
                                withContext(Dispatchers.IO) {
                                    CacheAccounting.refresh(context) }
                            }.getOrDefault(emptyList())
                        }
                        val rows = cacheRows
                        if (rows == null) {
                            MineInfoRow("正在统计缓存占用…", detail = "记账中")
                        } else {
                            val clearableBytes = rows.filter { it.clearable }
                                .sumOf { it.bytes }
                            MineInfoRow("可清理缓存合计",
                                subtitle = "一键清理含两模式派生缓存，" +
                                    "不删收藏/历史/搜索/源配置",
                                detail = CacheAccounting
                                    .formatBytes(clearableBytes),
                                selected = true)
                            rows.forEach { r ->
                                MineInfoRow(r.category,
                                    subtitle = buildString {
                                        if (r.itemCount > 0)
                                            append("${r.itemCount} 条")
                                        r.note?.let {
                                            if (isNotEmpty()) append(" · ")
                                            append(it)
                                        }
                                        if (!r.clearable)
                                            append(" · 不清理")
                                    },
                                    detail = CacheAccounting
                                        .formatBytes(r.bytes) +
                                        if (r.limitBytes > 0) " / " +
                                            CacheAccounting
                                                .formatBytes(r.limitBytes)
                                        else "")
                            }
                        }
                        Row(horizontalArrangement =
                            Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(
                                start = 2.dp, bottom = 10.dp)) {
                            MineGlassPill("刷新记账", enabled = !cacheBusy) {
                                cacheBusy = true
                                scope.launch {
                                    cacheRows = withContext(Dispatchers.IO) {
                                        CacheAccounting.refresh(context) }
                                    cacheBusy = false
                                    diagMsg = "缓存记账已刷新"
                                }
                            }
                            MineGoldPill(
                                if (confirmClearCache) "确认一键清理？"
                                else "一键清理缓存",
                                enabled = !cacheBusy && cacheRows != null) {
                                if (!confirmClearCache) {
                                    confirmClearCache = true
                                } else {
                                    confirmClearCache = false
                                    cacheBusy = true
                                    scope.launch {
                                        val result = withContext(
                                            Dispatchers.IO) {
                                            CacheAccounting.clearAll(context)
                                        }
                                        cacheRows = result.rows
                                        cacheBusy = false
                                        diagMsg = "缓存已清理（释放 " +
                                            CacheAccounting.formatBytes(
                                                result.freedBytes) +
                                            "，收藏/历史保留）"
                                        diagTick++
                                    }
                                }
                            }
                        }
                    }
                    Text("会话统计重启清零；健康分落库持久（衰减计数），冷却源排序沉底但不禁用；只记实际请求，缓存命中不计",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, start = 2.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 12.dp)) {
                        MineGoldPill(
                            if (diagRunning) "诊断中 $diagDone/$diagTotal"
                            else "一键诊断",
                            enabled = !diagRunning &&
                                visibleAdapters.isNotEmpty()) {
                            runOneClickDiag()
                        }
                        MineGlassPill("刷新") {
                            diagMsg = "已刷新 " + java.text.SimpleDateFormat(
                                "HH:mm:ss", java.util.Locale.CHINA)
                                .format(java.util.Date())
                            diagTick++
                        }
                        MineGlassPill("清空统计", enabled = !diagRunning) {
                            Diagnostics.clear()
                            Perf.clear() // 性能会话一并清（冷启动保留）
                            diagResults = emptyMap()
                            diagDone = 0; diagTotal = 0
                            AppCache.detail.resetCounters()
                            AppCache.article.resetCounters()
                            AppCache.stream.resetCounters()
                            diagMsg = "统计已清空（缓存条目保留）"
                            diagTick++
                        }
                    }
                    diagMsg?.let { msg ->
                        Text(msg, fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(
                                top = 8.dp, start = 2.dp))
                    }
                    if (diagRunning || diagResults.isNotEmpty()) {
                        val okCount = diagResults.values.count { it.ok }
                        val failCount = diagResults.values.count { !it.ok }
                        Text(if (diagRunning)
                                "正在逐源测列表/详情/取流… $diagDone/$diagTotal" +
                                if (failCount > 0)
                                    "，已发现 $failCount 源失败（优先显示）"
                                else ""
                            else if (failCount > 0)
                                "$failCount 源失败（优先显示，点击错误可复制）" +
                                " · $okCount/${diagResults.size} 源全通"
                            else "一键诊断完成：$okCount/${diagResults.size} 源全通" +
                                "（只测当前模式）",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 10.dp, start = 2.dp))
                        if (diagRunning) LinearProgressIndicator(
                            progress = { if (diagTotal == 0) 0f
                                else diagDone.toFloat() / diagTotal },
                            modifier = Modifier.fillMaxWidth()
                                .padding(top = 8.dp).height(4.dp)
                                .clip(RoundedCornerShape(999.dp)))
                        MineGroupLabel("一键诊断结果（失败优先）")
                        // 失败在前、等待中次之、通过最后
                        visibleAdapters.sortedBy { a ->
                            when (diagResults[a.manifest.id]?.ok) {
                                false -> 0; null -> 1; true -> 2
                            }
                        }.forEach { a ->
                            val r = diagResults[a.manifest.id]
                            val failed = r != null && !r.ok
                            MineInfoRow(a.manifest.name,
                                subtitle = if (failed)
                                    "${r!!.text}（点击复制）"
                                    else r?.text ?: "等待中…",
                                detail = when {
                                    r == null -> "…"
                                    r.ok -> "通过"
                                    else -> "失败 · 复制"
                                },
                                selected = r?.ok == true,
                                subtitleMaxLines = if (failed) 4 else 2,
                                onClick = if (failed) {
                                    { copyText("${a.manifest.name} 诊断错误",
                                        "${a.manifest.name}（${a.manifest.id}）：" +
                                        (r!!.error ?: r.text)) }
                                } else null)
                        }
                    }
                    // 逐源状态 .srow：冷却/低分优先（P2-25），源名 + 健康分/耗时
                    MineGroupLabel("逐源状态（冷却/低分优先，点击错误可复制）")
                    visibleAdapters
                        .sortedWith(compareByDescending<SourceAdapter> {
                            healthMap[it.manifest.id]?.isCooling(diagNow) == true }
                            .thenBy {
                                healthMap[it.manifest.id]?.score(diagNow)
                                    ?: com.yueying.player.data.SourceHealth.UNKNOWN_SCORE }
                            .thenByDescending {
                                stats[it.manifest.id]?.lastAtMs ?: 0L })
                        .forEach { a ->
                            val st = stats[a.manifest.id]
                            val h = healthMap[a.manifest.id]
                            val healthLine = when {
                                h == null || h.isUnknown -> ""
                                h.isCooling(diagNow) ->
                                    "冷却中（剩 ${(h.cooldownLeftMs(diagNow) + 59_999) / 60_000} 分钟，连败 ${h.consecutiveFails}） · "
                                else -> "健康 ${h.score(diagNow)} · "
                            }
                            // 低分提示（阶段三）：只在本行（当前模式源）内
                            // 出现，文案克制，不提另一模式源
                            val hintLine = if (h?.needsReplacementHint(diagNow) == true)
                                "持续低分：可换同类插件/订阅源，或等规则包更新"
                            else null
                            if (st == null) {
                                MineInfoRow(a.manifest.name,
                                    subtitle = listOfNotNull(
                                        healthLine.trimEnd(' ', '·')
                                            .ifEmpty { null }, hintLine)
                                        .joinToString(" · ").ifEmpty { null },
                                    subtitleMaxLines = if (hintLine != null) 3 else 2,
                                    detail = if (h?.isCooling(diagNow) == true)
                                        "冷却" else "未请求")
                            } else {
                                val errLine = st.lastError?.let {
                                    val at = java.text.SimpleDateFormat(
                                        "HH:mm:ss", java.util.Locale.CHINA)
                                        .format(java.util.Date(st.lastAtMs))
                                    " · 最近错误 $at：$it"
                                } ?: ""
                                MineInfoRow(a.manifest.name,
                                    subtitle = healthLine + "成功 ${st.okCount} / " +
                                        "失败 ${st.failCount}$errLine" +
                                        (if (st.lastError != null)
                                            "（点击复制）" else "") +
                                        (hintLine?.let { " · $it" } ?: ""),
                                    detail = "${if (st.lastOk == true) "成功"
                                        else "失败 · 复制"} ${st.lastMs}ms",
                                    subtitleMaxLines =
                                        if (st.lastError != null) 4
                                        else if (hintLine != null) 3 else 2,
                                    onClick = st.lastError?.let { err ->
                                        { copyText("${a.manifest.name} 最近错误",
                                            "${a.manifest.name}" +
                                            "（${a.manifest.id}）：$err") }
                                    })
                            }
                        }
                    // enabled 但无适配器的源列「未接入」，不静默消失（P1-12）；
                    // 只列当前模式的，防另一模式源名泄漏
                    val unconnected = SourceRegistry.unconnected(context, adapters)
                        .filter { isAdultId(it.id) == adultMode }
                    if (unconnected.isNotEmpty()) {
                        MineGroupLabel("未接入（已启用但无适配器/规则）")
                        unconnected.forEach { m ->
                            MineInfoRow(m.name, subtitle = m.id,
                                detail = "未接入")
                        }
                    }
                }
            }
    }
}

// 主题页（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeThemePage(
    showThemeState: MutableState<Boolean>,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
) {
    var showTheme by showThemeState
    minePage("主题", { showTheme = false }) {
            // 点选即预览不关页（P3-7）：整页主题实时切换，下方预览卡同步，
            // 点「完成」才关闭，避免选错还要重进
            listOf(Triple(ThemeMode.DARK, "深色", "影院黑 + 金"),
                Triple(ThemeMode.LIGHT, "浅色", "暖白 + 金"),
                Triple(ThemeMode.SYSTEM, "跟随系统", "随系统外观"))
                .forEach { (mode, label, desc) ->
                    // .srow：选中金边金底 + 右侧「当前」，未选玻璃行卡
                    MineInfoRow(label,
                        detail = if (themeMode == mode) "$desc · 当前"
                            else desc,
                        selected = themeMode == mode) {
                        onThemeMode(mode)
                    }
                }
            val previewDark = when (themeMode) {
                ThemeMode.DARK -> true; ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            val pv = if (previewDark) YueDarkColors else YueLightColors
            // 预览卡玻璃材质：半透明渐变透出页背景，不再 pv.background 实底
            // （浅色预览原为近实白卡，违反玻璃无白底）
            Column(Modifier.padding(top = 8.dp).fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.verticalGradient(listOf(
                    pv.background.copy(alpha = 0.55f),
                    pv.surfaceVariant.copy(alpha = 0.35f))))
                .border(1.dp, pv.outline.copy(alpha = 0.6f),
                    RoundedCornerShape(22.dp))
                .padding(16.dp)) {
                Text("预览", fontSize = 12.sp, color = pv.onSurfaceVariant)
                Text("悦影 · 发现", fontSize = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    color = pv.onBackground,
                    modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.padding(top = 10.dp)) {
                    Box(Modifier.clip(RoundedCornerShape(999.dp))
                        .background(pv.primary)
                        .padding(horizontal = 14.dp, vertical = 7.dp)) {
                        Text("选中胶囊", fontSize = 12.sp, color = pv.onPrimary)
                    }
                    Box(Modifier.padding(start = 8.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(pv.onSurface.copy(alpha = 0.07f))
                        .border(1.dp, pv.outline.copy(alpha = 0.5f),
                            RoundedCornerShape(999.dp))
                        .padding(horizontal = 14.dp, vertical = 7.dp)) {
                        Text("未选中", fontSize = 12.sp,
                            color = pv.onSurfaceVariant)
                    }
                }
            }
            MineGoldPill("完成", modifier = Modifier.fillMaxWidth()
                .padding(top = 16.dp)) { showTheme = false }
    }
}

// 模式切换 sheet（口令/分组修正）（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeScopeSheet(
    context: Context,
    adultModeState: MutableState<Boolean>,
    showScopeState: MutableState<Boolean>,
    scopePassInputState: MutableState<String>,
    scopePassConfirmState: MutableState<String>,
    scopeMsgState: MutableState<String?>,
    lastModeSwitchAtState: MutableState<Long>,
    adapters: List<SourceAdapter>,
    isAdultSource: (SourceAdapter) -> Boolean,
    setGroupOverride: (SourceAdapter, Boolean) -> Unit,
    setAdultMode: (Boolean) -> Unit,
) {
    var adultMode by adultModeState
    var showScope by showScopeState
    var scopePassInput by scopePassInputState
    var scopePassConfirm by scopePassConfirmState
    var scopeMsg by scopeMsgState
    var lastModeSwitchAt by lastModeSwitchAtState
    // 模式切换 sheet（设计稿 13 屏）：诊断页版本号连点 3 下唤出，
    // 底部玻璃 sheet 浮于 dim 之上，不再是整页 minePage
    fun closeScope() {
        showScope = false; scopePassInput = ""
        scopePassConfirm = ""; scopeMsg = null
    }
    // predictive back（批次B）：sheet 跟手下滑，取消回弹
    val scopeBackState = rememberPredictiveBack(enabled = true) {
        closeScope() }
    // 口令只存盐+迭代哈希（P3-2）；旧版明文 scope_pass 校验通过后
    // 立即迁移为哈希并删明文。失败计数/锁定持久化，重启不绕过
    val uiPrefs = context.getSharedPreferences("ui", 0)
    val passRecord = uiPrefs.safeString("scope_pass_hash", "") ?: ""
    val legacyPass = uiPrefs.safeString("scope_pass", "") ?: ""
    val hasPass = passRecord.isNotEmpty() || legacyPass.isNotEmpty()
    fun doSwitchMode() {
        // 连点防抖：切换后页面即关，第二下不切回（P2-14）
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastModeSwitchAt < 1000) return
        when {
            adultMode -> { lastModeSwitchAt = nowMs; setAdultMode(false)
                android.widget.Toast.makeText(context, "已切回普通模式",
                    android.widget.Toast.LENGTH_SHORT).show() }
            !hasPass -> {
                // 首次设口令须二次确认一致（P3-2），输错不锁死
                if (scopePassInput.isNotEmpty() &&
                    scopePassInput != scopePassConfirm) {
                    scopeMsg = "两次输入的口令不一致，未设置"
                    return
                }
                if (scopePassInput.isNotEmpty())
                    uiPrefs.edit()
                        .putString("scope_pass_hash",
                            newPasscodeRecord(scopePassInput))
                        .remove("scope_pass").apply()
                lastModeSwitchAt = nowMs; setAdultMode(true)
                scopePassInput = ""; scopePassConfirm = ""
                android.widget.Toast.makeText(context, "已进入成人模式",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            else -> {
                val lockUntil = uiPrefs.safeLong(
                    "scope_lock_until", 0L)
                if (nowMs < lockUntil) {
                    scopeMsg = "尝试次数过多，请 " +
                        "${(lockUntil - nowMs + 999) / 1000} 秒后再试"
                    return
                }
                val ok = if (passRecord.isNotEmpty())
                    verifyPasscodeRecord(passRecord, scopePassInput)
                else scopePassInput == legacyPass
                if (ok) {
                    // 成功清失败计数；旧明文迁移哈希
                    uiPrefs.edit()
                        .remove("scope_fail_count")
                        .remove("scope_lock_until")
                        .apply {
                            if (passRecord.isEmpty()) {
                                putString("scope_pass_hash",
                                    newPasscodeRecord(scopePassInput))
                                remove("scope_pass")
                            }
                        }.apply()
                    lastModeSwitchAt = nowMs; setAdultMode(true)
                    scopePassInput = ""; scopePassConfirm = ""
                    android.widget.Toast.makeText(context,
                    "口令正确，已进入成人模式",
                    android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    val fails = uiPrefs.safeInt(
                        "scope_fail_count", 0) + 1
                    if (fails >= 5) {
                        uiPrefs.edit()
                            .putInt("scope_fail_count", 0)
                            .putLong("scope_lock_until",
                                nowMs + 60_000).apply()
                        scopeMsg = "口令不正确，已锁定 60 秒"
                    } else {
                        uiPrefs.edit()
                            .putInt("scope_fail_count", fails)
                            .apply()
                        scopeMsg = "口令不正确（还可尝试 ${5 - fails} 次）"
                    }
                }
            }
        }
    }
    fun savePasscode() {
        // 修改口令二次确认 + 哈希落盘（P3-2/P3-7），逻辑原样保留
        if (scopePassInput.isNotEmpty() &&
            scopePassInput != scopePassConfirm) {
            scopeMsg = "两次输入的口令不一致，未修改"
            return
        }
        uiPrefs.edit().remove("scope_pass").apply {
            if (scopePassInput.isEmpty())
                remove("scope_pass_hash")
            else putString("scope_pass_hash",
                newPasscodeRecord(scopePassInput))
        }.apply()
        scopeMsg = if (scopePassInput.isEmpty())
            "已清除口令" else "口令已修改"
        scopePassInput = ""; scopePassConfirm = ""
    }
    val sheetLight = MaterialTheme.colorScheme.background.luminance() > 0.5f
    Box(Modifier.fillMaxSize()
        .predictiveBackScrim(scopeBackState)
        .clickable { closeScope() }) {
        // .sheet：左右 10、圆角 30、.grab 拖拽条。底色必须不透明：
        // 原深色 0.78/浅色 0.88 半透明会透出下层诊断页文字（规则包/
        // 崩溃记录等），口令弹窗不走 glassSurface 的透光材质，改实色。
        // 底部只垫导航栏：键盘避让靠 adjustResize 缩小窗口，窗口底边
        // 即键盘顶边；再叠 ime inset 双算会把 sheet 顶高一个键盘高度
        // （真机：模式切换弹窗浮在屏幕上部、与键盘间大片空白）。其上再留的
        // 外边距按键盘状态取：键盘弹起（ime 高于导航栏）只留 8dp，
        // sheet 底边贴键盘上方小间距（原固定 16dp + 内边距 14dp，
        // 按钮到键盘 30dp，用户反馈空隙过大）；无键盘留 16dp 悬浮
        // 留白并避开导航栏。顶部 statusBarsPadding 防成人模式长列表
        // + 键盘时 sheet 顶进状态栏。
        val density = LocalDensity.current
        val keyboardVisible = WindowInsets.ime.getBottom(density) >
            WindowInsets.navigationBars.getBottom(density)
        Column(Modifier.align(Alignment.BottomCenter)
            .avoidImeOverlap() // 批次G：Android 9 上 adjustResize 失效，实测重叠上移
            .predictiveBackSheet(scopeBackState)
            .fillMaxWidth().yueSheetWidth().padding(horizontal = 10.dp)
            .windowInsetsPadding(
                WindowInsets.navigationBars)
            .statusBarsPadding()
            .padding(bottom = if (keyboardVisible) 8.dp else 16.dp)
            .heightIn(max = 640.dp)
            .clip(RoundedCornerShape(30.dp))
            .background(if (sheetLight) Color(0xFFF6F1E7)
                else Color(0xFF22232E))
            .border(1.dp, MaterialTheme.colorScheme.onSurface
                .copy(alpha = 0.2f), RoundedCornerShape(30.dp))
            .consumeAllTouches()
            .verticalScroll(rememberScrollState())
            // 内底边距 14->12，与键盘时外边距 8 合计按钮距键盘 20dp
            .padding(start = 16.dp, end = 16.dp, top = 14.dp,
                bottom = 12.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally)
                .width(42.dp).height(5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.onSurface
                    .copy(alpha = 0.35f)))
            Text("模式切换", fontSize = 20.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                modifier = Modifier.padding(top = 14.dp, start = 2.dp))
            Text("当前：${if (adultMode) "成人模式" else "普通模式"}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp))
            if (!adultMode) {
                // .search 胶囊口令框（设计稿 13：首次可设、留空不设）
                GlassTextField(scopePassInput, { scopePassInput = it },
                    placeholder = { Text(if (!hasPass)
                        "口令（首次可设置，留空不设）" else "输入口令") },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input
                        .PasswordVisualTransformation(),
                    imeAction = ImeAction.Go,
                    onImeAction = { doSwitchMode() },
                    modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
                if (!hasPass && scopePassInput.isNotEmpty()) {
                    GlassTextField(scopePassConfirm,
                        { scopePassConfirm = it },
                        placeholder = { Text("再次输入口令确认") },
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text
                            .input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                            .padding(top = 10.dp))
                }
            }
            // .btn.gold.wide 整宽金按钮
            MineGoldPill(if (adultMode) "切回普通模式" else "进入成人模式",
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
                doSwitchMode()
            }
            scopeMsg?.let { Text(it, fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 10.dp, start = 2.dp)) }
            if (adultMode) {
                // 站源分组修正（成人模式内）：.srow 行卡 + 移至按钮，
                // 含 TVBox/手动源，持久化且优先于自动识别
                MineGroupLabel("站源分组修正（成人模式内）")
                adapters.forEach { a ->
                    val adult = isAdultSource(a)
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .padding(bottom = 8.dp)
                            .glassSurface(RoundedCornerShape(16.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Text(a.manifest.name, fontSize = 14.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                                .padding(end = 10.dp))
                        Text(if (adult) "成人" else "普通", fontSize = 12.sp,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant)
                        MineGlassPill(if (adult) "移至普通" else "移至成人",
                            modifier = Modifier.padding(start = 10.dp)) {
                            setGroupOverride(a, !adult)
                        }
                    }
                }
                MineGroupLabel("修改口令")
                GlassTextField(scopePassInput, { scopePassInput = it },
                    placeholder = { Text("修改口令（留空清除）") },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input
                        .PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth())
                if (scopePassInput.isNotEmpty()) {
                    GlassTextField(scopePassConfirm,
                        { scopePassConfirm = it },
                        placeholder = { Text("再次输入新口令确认") },
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text
                            .input.PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                            .padding(top = 10.dp))
                }
                MineGlassPill("保存",
                    modifier = Modifier.padding(top = 12.dp)) {
                    savePasscode()
                }
            }
        }
    }
}
