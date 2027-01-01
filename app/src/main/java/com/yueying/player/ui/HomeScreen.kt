package com.yueying.player.ui

/** 首页（发现/追剧/书架/我的四 tab 与源抽屉、搜索、订阅、规则、备份、诊断入口；历史为追剧页右上角打开的全屏页）。HomeScreen 只留状态与逻辑，UI 拆为同包文件（HomeShell/HomeLists/HomeSearchPage/HomeMinePages），状态以 MutableState 提升传递。 */

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yueying.player.data.AliasStore
import com.yueying.player.data.AppCache
import com.yueying.player.data.PrivacySettings
import com.yueying.player.data.BackupManager
import com.yueying.player.data.SkipIntroOutro
import com.yueying.player.data.UpdateInfo
import com.yueying.player.data.SnapshotStore
import com.yueying.player.data.catalog.CatalogStore
import com.yueying.player.data.catalog.CatalogSync
import com.yueying.player.data.sortedBySourceHealth
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.db.LocalSearchStore
import com.yueying.player.data.source.BilioAdapter
import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.PlaylistImport
import com.yueying.player.data.source.HuangdouMergedAdapter
import com.yueying.player.data.source.MacCmsAdapter
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.TvBoxImport
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.data.source.SourceRegistry
import com.yueying.player.data.source.dedupedCategories
import com.yueying.player.data.source.dedupedItems
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.data.source.unwrap
import com.yueying.player.data.source.unwrapAs
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.ui.Diagnostics
import com.yueying.player.ui.OneClickDiag
import com.yueying.player.ui.sourceCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import com.yueying.player.ThemeMode
import com.yueying.player.autoDetectAdult
import com.yueying.player.data.safeString

internal enum class HomeTab { DISCOVER, FAVORITES, BOOKSHELF, MINE }

@Composable
internal fun HomeScreen(
    adapters: List<SourceAdapter>,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    onTvBoxChanged: (List<SourceAdapter>) -> Unit,
    onAdaptersChanged: (List<SourceAdapter>) -> Unit,
    active: Boolean = true, // false=被详情/播放覆盖，暂停历史订阅（P1-26）
    onOpenDetail: (SourceAdapter, Item, List<String>, Boolean) -> Unit,
) {
    val context = LocalContext.current
    // 状态提升：传给子组件的状态写成 val xState = remember { ... }（父级逻辑也用的再加 var x by xState），
    // 子组件以 MutableState 参数接收并同名委托，正文原样搬移、零行为变更
    // 成人模式不持久化：冷启动恒普通模式，进成人须重新过口令（清掉旧版残留标记）
    val adultModeState = remember {
        context.getSharedPreferences("ui", 0).edit().remove("adult_mode").apply()
        mutableStateOf(false)
    }
    var adultMode by adultModeState
    // 首页预载（M 批 #14）：分组/收藏/标记等 IO 线程读齐再注入，
    // 组合期不同步读 DB；预载完成前 fail-closed 不渲染源名/收藏/历史，
    // 防分组未知时成人源闪现（与 P2-1 首帧纪律一致）
    val bootstrapState = remember { mutableStateOf<HomeBootstrap?>(null) }
    var bootstrap by bootstrapState
    // 站源分组：手动修正（id=1 成人 / id=0 普通）> 已知名单 > 分类名自动识别 > 站名/域名关键词
    // 分组修正/自动识别在 Room sources 表（P1-7，旧 prefs 已迁移）
    val groupOverridesState = remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var groupOverrides by groupOverridesState
    val autoAdultIdsState = remember { mutableStateOf<Set<String>>(emptySet()) }
    var autoAdultIds by autoAdultIdsState
    fun isAdultSource(a: SourceAdapter): Boolean =
        // Park 插件恒成人：分组修正也不能放进普通模式（fail-closed）
        if (com.yueying.player.data.source.park.isParkSourceId(a.manifest.id)) true
        else groupOverrides[a.manifest.id]
            ?: (a.manifest.id in AdultSourceIds || a.manifest.id in autoAdultIds ||
                autoDetectAdult(a))
    // 预载完成前不选源（M 批 #14 fail-closed）：分组未知不发任何源请求
    val adapterState = remember { mutableStateOf<SourceAdapter?>(null) }
    var adapter by adapterState
    val itemsState = remember { mutableStateOf<List<Item>>(emptyList()) }
    var items by itemsState
    val loadingState = remember { mutableStateOf(false) }
    var loading by loadingState
    val errorState = remember { mutableStateOf<String?>(null) }
    var error by errorState
    val keywordState = rememberSaveable { mutableStateOf("") } // 搜索页专用（本源/全源共用），配置变更不丢（P2-48）
    var keyword by keywordState
    val listKeywordState = remember { mutableStateOf("") } // 收藏/历史本地过滤，与搜索 keyword 分开互不串扰
    var listKeyword by listKeywordState
    val categoriesState = remember { mutableStateOf<List<Category>>(emptyList()) }
    var categories by categoriesState
    val categoryState = remember { mutableStateOf<Category?>(null) }
    var category by categoryState
    val pageState = remember { mutableStateOf(1) }
    var page by pageState
    val hasMoreState = remember { mutableStateOf(false) }
    var hasMore by hasMoreState
    val showHistoryState = remember { mutableStateOf(false) } // 历史全屏页（追剧页右上角入口）
    var showHistory by showHistoryState
    val showSubsState = remember { mutableStateOf(false) }
    val subsInitialSectionState = remember { mutableStateOf<String?>(null) } // 订阅管理初始展开类（抽屉点 TVBox 时为 tvbox）
    var subsInitialSection by subsInitialSectionState
    var showSubs by showSubsState
    val subMsgState = remember { mutableStateOf<String?>(null) }
    var subMsg by subMsgState
    val subBusyState = remember { mutableStateOf(false) }
    val subGenState = remember { mutableStateOf(0) } // 切订阅世代，旧刷新结果作废（P1-8）
    val customSubUrlState = remember { mutableStateOf("") }
    var customSubUrl by customSubUrlState
    var showFavorites by remember { mutableStateOf(false) }
    val bilioUserState = remember { mutableStateOf("") }
    var bilioUser by bilioUserState
    val bilioPassState = remember { mutableStateOf("") }
    var bilioPass by bilioPassState
    val bilioMsgState = remember { mutableStateOf<String?>(null) }
    var bilioMsg by bilioMsgState
    val bilioBusyState = remember { mutableStateOf(false) } // 登录/注册在途禁用（P3-3）
    val bilioPendingState = remember { mutableStateOf<String?>(null) } // 未验证端点二次确认（P3-2）：login/register
    var bilioPending by bilioPendingState
    // 滚动位置按 tab 保存（P3-3）：切 tab 不丢，收藏/历史各自独立
    val favoritesScroll = rememberScrollState()
    val historyScroll = rememberScrollState()
    val bookshelfScroll = rememberScrollState()
    val bookshelfTickState = remember { mutableStateOf(0) } // 进书架/回前台重读阅读进度
    val globalSearchScroll = rememberLazyListState()
    val localSearchGridState = remember { LazyGridState() }
    // 发现网格滚动按源+分类保存：切源不保留上一源位置，回原源恢复（P3-3）
    val discoverGridStates = remember { mutableMapOf<String, LazyGridState>() }
    // 被覆盖时暂停 collect：播放每 5 秒存进度不再触发首页重组（P1-26）
    val history by androidx.compose.runtime.produceState(
        initialValue = emptyList<HistoryEntity>(), active) {
        // observeAll 只作变更信号，数据直查（上限 1000，P2-11）
        // DB 打开/迁移异常降级为空历史，绝不闪退启动（v4.5 索引校验教训）
        if (active) try {
            AppDatabase.get(context).historyDao().observeAll()
                .collect { value = runCatching {
                    withContext(Dispatchers.IO) { queryHistory(context) }
                }.getOrDefault(emptyList()) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Throwable) { value = emptyList() }
    }
    val scope = rememberCoroutineScope()
    val favoritesState = remember { mutableStateOf<List<Favorite>>(emptyList()) }
    var favorites by favoritesState
    val showAddSourceState = remember { mutableStateOf(false) }
    var showAddSource by showAddSourceState
    val showParkState = remember { mutableStateOf(false) }
    var showPark by showParkState
    val customNameState = remember { mutableStateOf("") }
    var customName by customNameState
    val customAddrState = remember { mutableStateOf("") }
    var customAddr by customAddrState
    val customMsgState = remember { mutableStateOf<String?>(null) }
    var customMsg by customMsgState
    val addingSourceState = remember { mutableStateOf(false) }
    val showRulesState = remember { mutableStateOf(false) }
    var showRules by showRulesState
    val ruleUrlState = remember { mutableStateOf("") }
    var ruleUrl by ruleUrlState
    val ruleMsgState = remember { mutableStateOf<String?>(null) }
    var ruleMsg by ruleMsgState
    val ruleBusyState = remember { mutableStateOf(false) }
    val ruleVersionState = remember { mutableStateOf(0) }
    var ruleVersion by ruleVersionState
    // 规则包本地导入（批次I）：zip 容器或单 JSON，与 URL 更新走同一
    // RulePack 通道（sha256/签名/逐源试解析），失败保留原包
    val rulePackImportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || ruleBusyState.value) return@rememberLauncherForActivityResult
        ruleBusyState.value = true
        ruleMsg = "读取并试解析规则包…"
        scope.launch {
            runCatchingCancellable {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val b = input.readBytes()
                        if (b.size > 8 * 1024 * 1024) {
                            throw IllegalArgumentException("文件过大（上限 8MB）")
                        }
                        b
                    } ?: throw IllegalStateException("无法打开文件")
                }
                SourceRegistry.importRulesFromBytes(context, bytes) { ruleMsg = it }
            }
                .onSuccess { v ->
                    ruleVersion = v
                    // 与 URL 更新同一套缓存失效：防旧解析/旧快照顶替新包
                    AppCache.clearAll()
                    SnapshotStore.delete(context, adapters.filter {
                        it.unwrap() is com.yueying.player.data.source.DeclarativeAdapter
                    }.map { it.manifest.id })
                    onAdaptersChanged(SourceRegistry.adapters(context))
                    ruleMsg = "已从文件导入规则包 v$v 并启用"
                }
                .onFailure { ruleMsg = it.message ?: "导入失败，已保留原包" }
            ruleBusyState.value = false
        }
    }
    val showDiagState = remember { mutableStateOf(false) }
    var showDiag by showDiagState
    val showRuleEditorState = remember { mutableStateOf(false) } // 规则编辑器（M 批 #16）
    var showRuleEditor by showRuleEditorState
    val showPrivacyState = remember { mutableStateOf(false) } // 隐私三件套（M 批 #10）
    var showPrivacy by showPrivacyState
    val showChallengeState = remember { mutableStateOf(false) } // 手动验证（M 批 #17）
    var showChallenge by showChallengeState
    val showThemeState = remember { mutableStateOf(false) }
    var showTheme by showThemeState
    // 播放设置（P2-20 跳过片头片尾）：进「我的」时读存档，改动即存
    val showPlaybackState = remember { mutableStateOf(false) }
    var showPlayback by showPlaybackState
    val skipCfgState = remember { mutableStateOf(SkipIntroOutro()) }
    var skipCfg by skipCfgState
    val showBackupState = remember { mutableStateOf(false) }
    var showBackup by showBackupState
    val backupMsgState = remember { mutableStateOf<String?>(null) }
    var backupMsg by backupMsgState
    val backupBusyState = remember { mutableStateOf(false) }
    var backupBusy by backupBusyState
    val backupSummaryState = remember { mutableStateOf<BackupManager.Summary?>(null) }
    val pendingExportAllState = remember { mutableStateOf<Boolean?>(null) }
    var pendingExportAll by pendingExportAllState
    val exportAllAtLaunchState = remember { mutableStateOf(true) }
    var exportAllAtLaunch by exportAllAtLaunchState
    val pendingImportTextState = remember { mutableStateOf<String?>(null) }
    var pendingImportText by pendingImportTextState
    val pendingImportPreviewState = remember {
        mutableStateOf<BackupManager.Preview?>(null) }
    var pendingImportPreview by pendingImportPreviewState
    val showUpdateState = remember { mutableStateOf(false) }
    var showUpdate by showUpdateState
    val updateUrlState = remember { mutableStateOf("") }
    var updateUrl by updateUrlState
    val updateMsgState = remember { mutableStateOf<String?>(null) }
    var updateMsg by updateMsgState
    val updateBusyState = remember { mutableStateOf(false) }
    val updateFoundState = remember { mutableStateOf<UpdateInfo?>(null) }
    var updateFound by updateFoundState
    // 配置变更不丢 tab（P2-48；枚举 Serializable，rememberSaveable 自动保存）
    val tabState = rememberSaveable { mutableStateOf(HomeTab.DISCOVER) }
    var tab by tabState
    val showSourceDrawerState = remember { mutableStateOf(false) }
    var showSourceDrawer by showSourceDrawerState
    // 发现页订阅源统一入口：抽屉聚合全部订阅，点开进各自浏览页
    val showSubDrawerState = remember { mutableStateOf(false) }
    var showSubDrawer by showSubDrawerState
    val legadoBrowseSubIdState = remember { mutableStateOf<String?>(null) }
    var legadoBrowseSubId by legadoBrowseSubIdState
    val rssBrowseState = remember {
        mutableStateOf<com.yueying.player.data.source.YckRss
            .RssSubscription?>(null)
    }
    var rssBrowse by rssBrowseState
    val parkInitialRepoIdState = remember { mutableStateOf<String?>(null) }
    var parkInitialRepoId by parkInitialRepoIdState
    val showCategoryPickerState = remember { mutableStateOf(false) }
    var showCategoryPicker by showCategoryPickerState
    val sourceQueryState = remember { mutableStateOf("") }
    var sourceQuery by sourceQueryState
    val recentSourceIdsState = remember { mutableStateOf<List<String>>(emptyList()) }
    var recentSourceIds by recentSourceIdsState
    fun selectSource(a: SourceAdapter) {
        adapter = a
        recentSourceIds = (listOf(a.manifest.id) + recentSourceIds).distinct().take(8)
        context.getSharedPreferences("ui", 0).edit()
            .putString("recent_sources", recentSourceIds.joinToString(",")).apply()
    }
    val diagTickState = remember { mutableStateOf(0) }
    var diagTick by diagTickState
    // 一键诊断：逐源 列表->详情->取流（图文源验正文），结果按源 id 存
    val diagRunningState = remember { mutableStateOf(false) }
    var diagRunning by diagRunningState
    val diagDoneState = remember { mutableStateOf(0) }
    var diagDone by diagDoneState
    val diagTotalState = remember { mutableStateOf(0) }
    var diagTotal by diagTotalState
    val diagResultsState = remember {
        mutableStateOf<Map<String, OneClickDiag>>(emptyMap()) }
    var diagResults by diagResultsState
    val diagJobState = remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var diagJob by diagJobState
    val diagMsgState = remember { mutableStateOf<String?>(null) } // 刷新/清空/复制反馈
    var diagMsg by diagMsgState
    // 本地目录库（阶段1+2）：手动更新只同步当前模式可见源，
    // 任务由首页持有，切模式统一取消并清进度/报告（隔离）
    val showCatalogState = remember { mutableStateOf(false) }
    var showCatalog by showCatalogState
    val catalogRunningState = remember { mutableStateOf(false) }
    var catalogRunning by catalogRunningState
    val catalogProgressState = remember { mutableStateOf<String?>(null) }
    var catalogProgress by catalogProgressState
    val catalogReportState = remember {
        mutableStateOf<CatalogSync.Report?>(null) }
    var catalogReport by catalogReportState
    val catalogMsgState = remember { mutableStateOf<String?>(null) }
    var catalogMsg by catalogMsgState
    val catalogTickState = remember { mutableStateOf(0) }
    var catalogTick by catalogTickState
    var catalogJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // 本地目录分页游标：发现页先翻本地切片，翻完才走网络分页
    var catalogOffset by remember { mutableStateOf(0) }
    var catalogTotal by remember { mutableStateOf(0) }
    val expandedCacheState = remember { mutableStateOf<String?>(null) }
    val showScopeState = remember { mutableStateOf(false) }
    var showScope by showScopeState
    val versionTapsState = remember { mutableStateOf(0) }
    val versionTapAtState = remember { mutableStateOf(0L) }
    val scopePassInputState = remember { mutableStateOf("") }
    var scopePassInput by scopePassInputState
    val scopePassConfirmState = remember { mutableStateOf("") } // 设/改口令二次确认（P3-2）
    var scopePassConfirm by scopePassConfirmState
    val pendingSubUrlState = remember { mutableStateOf<String?>(null) } // 订阅切换待确认（P3-7）
    var pendingSubUrl by pendingSubUrlState
    val pendingSubNameState = remember { mutableStateOf<String?>(null) }
    var pendingSubName by pendingSubNameState
    val pendingSubCustomState = remember { mutableStateOf(false) }
    var pendingSubCustom by pendingSubCustomState
    val scopeMsgState = remember { mutableStateOf<String?>(null) }
    var scopeMsg by scopeMsgState
    val lastModeSwitchAtState = remember { mutableStateOf(0L) } // 模式切换防抖（P2-14）
    val drawerClosedAtState = remember { mutableStateOf(0L) } // 抽屉关闭后防点击穿透（P2-15）
    var drawerClosedAt by drawerClosedAtState
    val lastRowActionAtState = remember { mutableStateOf(0L) } // 收藏取消/历史删除防连删（P2-15）
    // 源模式标记随 adapters/tab 变化 IO 重读（详情页写标记、删源后回首页即生效）
    var adultMarks by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    LaunchedEffect(adapters, tab) {
        if (bootstrap != null) {
            adultMarks = runCatching {
                withContext(Dispatchers.IO) { loadAdultMarks(context) }
            }.getOrDefault(emptyMap())
        }
    }
    fun isAdultId(id: String): Boolean {
        val a = adapters.firstOrNull { it.manifest.id == id }
        if (a != null) {
            // 分组读失败（groupingKnown=false）时，外部源（tvbox/custom/
            // playlist/localrule）可能被手动归成人而修正读不到：
            // 未被名单/关键词确定为成人的外部源也按成人处理，fail-closed
            if (bootstrap?.groupingKnown == false &&
                a.manifest.type !in setOf("api", "html")) return true
            return isAdultSource(a)
        }
        return groupOverrides[id] ?: adultMarks[id]
            // 已知成人名单命中自不必说；其余未知/已删除源同样 fail-closed 按成人处理，
            // 不在普通模式露标题封面（成人模式下可取消收藏/删历史）
            ?: true
    }
    /** 收藏归属：条目落盘标记优先，旧数据回退源判定。 */
    fun isAdultFavorite(f: Favorite): Boolean = f.adult ?: isAdultId(f.sourceId)
    fun setGroupOverride(a: SourceAdapter, adult: Boolean) {
        groupOverrides = groupOverrides + (a.manifest.id to adult)
        scope.launch(Dispatchers.IO) {
            runCatching { UserDataStore.setGroupOverride(context, a.manifest.id, adult) }
        }
    }
    /** 书源订阅/导入落盘后：分组修正已逐源落 DB，先重载内存修正表
     * 再重建源列表；绝不把全部本地源归当前模式（成人源串模式）。 */
    fun onLocalRuleSavedGrouped() {
        scope.launch {
            val overrides = runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    UserDataStore.loadGroupOverrides(context)
                }
            }.getOrNull()
            if (overrides != null) groupOverridesState.value = overrides
            val rebuilt = runCatchingCancellable {
                SourceRegistry.adaptersAsync(context)
            }.getOrNull() ?: return@launch
            onAdaptersChanged(rebuilt)
        }
    }
    /** 手建/单条导入本地规则保存后：重建注册表，尚无分组修正的
     * 本地源归当前模式（已有修正不覆盖，防订阅成人源被带串模式）。 */
    fun onLocalRuleSaved() {
        val mode = adultMode
        scope.launch {
            val rebuilt = runCatchingCancellable {
                SourceRegistry.adaptersAsync(context)
            }.getOrNull() ?: return@launch
            onAdaptersChanged(rebuilt)
            val localIds = runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    com.yueying.player.data.source.LocalRules.load(context)
                        .map { it.manifest.id } }
            }.getOrDefault(emptyList())
            rebuilt.filter { it.manifest.id in localIds &&
                    it.manifest.id !in groupOverridesState.value }
                .forEach { setGroupOverride(it, mode) }
        }
    }
    // 诊断包导出（M 批 #5）：SAF CreateDocument 写脱敏文本
    val diagBundleTextState = remember { mutableStateOf("") }
    var diagBundleText by diagBundleTextState
    val diagExportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = diagBundleText
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("无法打开目标文件")
                }
            }.onSuccess { diagMsg = "诊断包已导出（已脱敏）" }
                .onFailure { diagMsg = "诊断包导出失败：${it.message ?: "未知错误"}" }
        }
    }
    val importingPlaylistState = remember { mutableStateOf(false) }
    var importingPlaylist by importingPlaylistState
    // m3u/txt 播放列表导入：系统文件选择器，流式解析建索引，默认归成人模式
    val playlistPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || importingPlaylist) return@rememberLauncherForActivityResult
        importingPlaylist = true; customMsg = "导入解析中…（大文件需几秒）"
        scope.launch {
            runCatchingCancellable { PlaylistImport.import(context, uri) }
                .onSuccess { imported ->
                    val added = PlaylistImport.load(context)
                        .firstOrNull { it.manifest.id == imported.manifest.id }
                    if (added != null) {
                        setGroupOverride(added, true) // 导入列表默认成人模式显示
                        AppCache.invalidateSources(listOf(added.manifest.id, "huangdou"))
                        SnapshotStore.delete(context, listOf(added.manifest.id, "huangdou"))
                        // 重建注册表：同库导入列表立即与黄豆合并为一个入口，
                        // 不等重启才合并、也不与黄豆并列两个源
                        val rebuilt = SourceRegistry.adaptersAsync(context)
                        onAdaptersChanged(rebuilt)
                        val target = rebuilt.firstOrNull {
                            it.manifest.id == "huangdou" && it.unwrap() is HuangdouMergedAdapter
                        } ?: rebuilt.firstOrNull { it.manifest.id == added.manifest.id }
                        if (adultMode && target != null) {
                            selectSource(target); tab = HomeTab.DISCOVER
                        }
                        showAddSource = false
                        android.widget.Toast.makeText(context,
                            "已导入「${imported.manifest.name}」${imported.dramas}部/" +
                                "${imported.episodes}集（成人模式）",
                            android.widget.Toast.LENGTH_LONG).show()
                    } else {
                        customMsg = "导入完成但源加载失败，请到诊断页查看"
                    }
                }
                .onFailure { customMsg = it.message ?: "导入失败" }
            importingPlaylist = false
        }
    }
    // 备份导出：系统文件选择器（SAF CreateDocument，无需存储权限/FileProvider）
    val backupExportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) { backupMsg = "已取消导出"; return@rememberLauncherForActivityResult }
        val exportAll = exportAllAtLaunch
        val mode = adultMode
        backupBusy = true; backupMsg = "正在生成备份…"
        scope.launch {
            runCatching {
                val json = BackupManager.exportJson(context,
                    if (exportAll) BackupManager.Scope.ALL
                    else BackupManager.Scope.CURRENT_MODE,
                    mode) { id -> isAdultId(id) }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("无法打开目标文件")
                }
            }.onSuccess {
                backupMsg = if (exportAll) "全部数据已导出（含成人模式数据，请妥善保管）"
                    else "当前模式数据已导出"
            }.onFailure { backupMsg = "导出失败：${it.message ?: "未知错误"}" }
            backupBusy = false; pendingExportAll = null
        }
    }
    // 备份导入：选文件后先预览计数/成人数据提示，确认才合并恢复
    val backupImportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupBusy = true; backupMsg = "正在读取备份文件…"
        scope.launch {
            runCatching {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size > BackupManager.MAX_IMPORT_BYTES) {
                            throw IllegalArgumentException("备份文件过大（上限 20MB）")
                        }
                        String(bytes, Charsets.UTF_8)
                    } ?: throw IllegalStateException("无法打开备份文件")
                }
                text to BackupManager.preview(text) { id -> isAdultId(id) }
            }.onSuccess { (text, preview) ->
                pendingImportText = text; pendingImportPreview = preview
                backupMsg = null
            }.onFailure { backupMsg = "导入失败：${it.message ?: "未知错误"}" }
            backupBusy = false
        }
    }
    // 预载完成前可见源为空（fail-closed，M 批 #14）。
    // 分组读失败（groupingKnown=false）只放行可确定定性的源：
    // 成人模式=名单/关键词命中；普通模式=内置型（api/html）且未命中。
    // 未定性外部源两模式都隐藏，绝不把手动归成人源放进普通模式。
    fun visibleFor(mode: Boolean): List<SourceAdapter> {
        val b = bootstrap ?: return emptyList()
        return adapters.distinctBy { it.manifest.id }.filter { a ->
            if (isAdultSource(a) != mode) false
            else if (b.groupingKnown) true
            else if (mode) a.manifest.id in AdultSourceIds ||
                com.yueying.player.data.source.park.isParkSourceId(a.manifest.id) ||
                autoDetectAdult(a)
            else a.manifest.type in setOf("api", "html") &&
                a.manifest.id !in AdultSourceIds && !autoDetectAdult(a)
        }
    }
    val visibleAdapters = visibleFor(adultMode)
    /**
     * 无适配器时的模式判定（已删除内置源恢复列表用，任务C）：与
     * [visibleFor] 同纪律——分组读失败只放行可确定定性的内置源，
     * 未定性返回 null 两模式都不显示，成人源名不泄漏到普通模式。
     */
    fun isAdultManifest(m: SourceManifest): Boolean? {
        val b = bootstrap ?: return null
        val detected = m.id in AdultSourceIds || autoDetectAdult(
            m.id + " " + m.name + " " + m.type + " " +
                m.baseUrls.joinToString(" ") + " " + (m.note ?: ""))
        if (!b.groupingKnown) {
            return when {
                detected -> true
                m.type in setOf("api", "html") -> false
                else -> null
            }
        }
        return groupOverrides[m.id]
            ?: (detected || m.id in autoAdultIds)
    }
    /** 打开详情统一入口：按 item.ref.sourceId 在同模式可见源中反查适配器并校验模式，
     * 防切源/切模式后旧列表条目被新源打开、跨模式串入详情。 */
    fun onOpen(@Suppress("UNUSED_PARAMETER") a: SourceAdapter, item: Item) {
        val real = visibleAdapters.firstOrNull { it.manifest.id == item.ref.sourceId } ?: return
        if (isAdultSource(real) != adultMode) return
        onOpenDetail(real, item, visibleAdapters.map { it.manifest.id }, adultMode)
    }
    // setAdultMode 定义在下方（需引用全源搜索/load 状态清场）
    // 全源搜索：并发搜当前模式全部可见源（内置/TVBox/手动/导入列表/本地规则，见 searchAll），结果按源分组增量显示
    val globalModeState = remember { mutableStateOf(false) }
    var globalMode by globalModeState
    val globalSearchingState = remember { mutableStateOf(false) }
    var globalSearching by globalSearchingState
    val globalGroupsState = remember { mutableStateOf<List<Pair<SourceAdapter, List<Item>>>>(emptyList()) }
    var globalGroups by globalGroupsState
    val globalDoneState = remember { mutableStateOf(0) }
    var globalDone by globalDoneState
    val globalTotalState = remember { mutableStateOf(0) }
    var globalTotal by globalTotalState
    val globalJobState = remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var globalJob by globalJobState
    val globalKeywordState = remember { mutableStateOf<String?>(null) } // 全源已执行搜索的词（P2-4 标注）
    var globalKeyword by globalKeywordState
    val globalGenState = remember { mutableStateOf(0) }
    var globalGen by globalGenState
    // 本地全库搜索（P2-26 FTS5）：快照/详情/收藏/历史索引，离线秒搜，
    // 与本源/全源搜索三档互斥；结果按源当前分组过滤（模式隔离）
    val localLibModeState = remember { mutableStateOf(false) }
    var localLibMode by localLibModeState
    val localLibKeywordState = remember { mutableStateOf<String?>(null) }
    var localLibKeyword by localLibKeywordState
    val localLibHitsState = remember {
        mutableStateOf<List<LocalSearchStore.Hit>>(emptyList()) }
    var localLibHits by localLibHitsState
    val localLibSearchingState = remember { mutableStateOf(false) }
    var localLibSearching by localLibSearchingState
    var localLibGen by remember { mutableStateOf(0) }
    // works 聚合（阶段3）：本地搜索命中 -> 同作品成员（选源/徽标）；
    // 发现列表 ref -> 多源数（徽标）。无 works 数据恒空，行为不变
    val localLibWorksState = remember {
        mutableStateOf<Map<String, List<Item>>>(emptyMap()) }
    var localLibWorks by localLibWorksState
    val workCountsState = remember {
        mutableStateOf<Map<String, Int>>(emptyMap()) }
    var workCounts by workCountsState
    fun runLocalLibSearch() {
        val kw = keyword.trim()
        if (kw.isBlank()) return
        val gen = ++localLibGen
        localLibKeyword = kw
        localLibSearching = true
        val mode = adultMode
        scope.launch {
            // 索引/FTS/DB 异常降级为空结果，绝不打崩（旧逻辑未捕获）
            val visibleIds = visibleFor(mode).map { it.manifest.id }.toSet()
            val hitsAndWorks = runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    LocalSearchStore.ensureIndexed(context)
                    // F4 语义搜索：AI 增强开启时同义词扩展扇出本地
                    // 索引+目录库（仍只查当前模式可见集，隔离不变），
                    // 合并后按语义分重排；关时与原行为完全一致
                    val aiOn = com.yueying.player.data.ai.AiSettings.enabled
                    val queries = if (aiOn) com.yueying.player.data.ai
                        .AiEnhance.expandQuery(kw) else listOf(kw)
                    val indexHits = queries.flatMap {
                        LocalSearchStore.search(context, it) }
                        .distinctBy {
                            it.item.ref.sourceId + "|" + it.item.ref.rawId }
                    // 目录库搜索：可见集+模式过滤在 SQL 内完成
                    // （LIMIT 后置），与索引结果按条目去重合并，
                    // 目录命中优先（更新、含深挖全量）
                    val catalogHits = runCatching {
                        queries.flatMap { q ->
                            CatalogStore.open(context)
                                .search(q, visibleIds, mode) }
                            .distinctBy { it.sourceId + "|" + it.rawId }
                            .map { ci ->
                                LocalSearchStore.Hit(
                                    ci.toItem(), ci.adultHint,
                                    false, false, "catalog", ci.lastSeen)
                            }
                    }.getOrDefault(emptyList())
                    val seen = catalogHits.map {
                        it.item.ref.sourceId + "|" + it.item.ref.rawId
                    }.toSet()
                    val mergedRaw = catalogHits + indexHits.filter {
                        (it.item.ref.sourceId + "|" + it.item.ref.rawId) !in seen
                    }
                    val merged = if (aiOn) com.yueying.player.data.ai
                        .AiEnhance.rerank(kw, mergedRaw,
                            titleOf = { it.item.title },
                            subtitleOf = { it.item.subtitle })
                        else mergedRaw
                    // works 成员（阶段3）：成员过可见集 SQL 过滤，
                    // 按健康分+集数完整度排序，首个为默认最优源
                    val health = Diagnostics.healthSnapshot()
                    val nowMs = System.currentTimeMillis()
                    val works = runCatching {
                        CatalogStore.open(context).workGroupsFor(
                            merged.map {
                                it.item.ref.sourceId to it.item.ref.rawId },
                            mode, visibleIds)
                            .mapValues { (_, members) ->
                                members.sortedWith(
                                    compareByDescending<
                                        com.yueying.player.data.catalog
                                            .CatalogItem> {
                                        health[it.sourceId]?.score(nowMs)
                                            ?: 70 }
                                        .thenByDescending {
                                            com.yueying.player.data.catalog
                                                .Works.effectiveEpCount(it)
                                                ?: 0 })
                                    .map { it.toItem() }
                            }
                    }.getOrDefault(emptyMap())
                    merged to works
                }
            }.getOrDefault(emptyList<LocalSearchStore.Hit>() to
                emptyMap<String, List<Item>>())
            val (hits, works) = hitsAndWorks
            if (gen != localLibGen || mode != adultMode) {
                if (gen == localLibGen) localLibSearching = false
                return@launch
            }
            // 模式隔离 fail-closed：只留当前模式可见源的条目，
            // 已删/未知源不展示（isAdultId 未知按成人处理）
            localLibWorks = works
            localLibHits = hits.filter { hit ->
                val sid = hit.item.ref.sourceId
                visibleAdapters.any { it.manifest.id == sid } &&
                    (hit.adult ?: isAdultId(sid)) == adultMode
            }
            localLibSearching = false
        }
    }
    // 专门搜索页面（设计稿 14 屏）：顶栏图标进入，全屏覆盖；关闭即结束本次搜索会话
    val showSearchState = remember { mutableStateOf(false) }
    var showSearch by showSearchState
    // 竖滑刷剧流（批次C）：发现页顶栏入口，全屏覆盖；切模式统一关闭
    val showFeedState = remember { mutableStateOf(false) }
    var showFeed by showFeedState
    val localSearchKeywordState = remember { mutableStateOf<String?>(null) } // 本源已执行搜索的词，null=未搜（items 仍是发现列表，不可当结果展示）
    var localSearchKeyword by localSearchKeywordState
    // 搜索历史按模式隔离存储（普通/成人互不可见），Room search_history 表（P1-7）
    fun searchHistoryMode() = if (adultMode) 1 else 0
    fun loadSearchHistory(): List<String> =
        UserDataStore.loadSearchHistory(context, searchHistoryMode())
    val searchHistoryState = remember { mutableStateOf<List<String>>(emptyList()) }
    var searchHistory by searchHistoryState
    fun recordSearchHistory(kw: String) {
        if (PrivacySettings.incognito) return // 无痕不记搜索历史（M 批 #10）
        searchHistory = (listOf(kw) + searchHistory).distinct().take(12)
        val mode = searchHistoryMode(); val list = searchHistory
        scope.launch(Dispatchers.IO) {
            runCatching { UserDataStore.saveSearchHistory(context, mode, list) }
        }
    }
    fun clearSearchHistory() {
        searchHistory = emptyList()
        val mode = searchHistoryMode()
        scope.launch(Dispatchers.IO) {
            runCatching { UserDataStore.clearSearchHistory(context, mode) }
        }
    }
    // 首页预载注入（M 批 #14）：IO 读齐后一次性赋值，组合期零 DB 读
    LaunchedEffect(Unit) {
        val b = runCatching { loadHomeBootstrap(context) }.getOrNull()
            ?: HomeBootstrap(emptyMap(), emptySet(), emptyMap(), emptyList(),
                emptyList(), emptyList(), emptyList(), SkipIntroOutro(), 0,
                groupingKnown = false) // 预载整体失败：分组未知，fail-closed
        groupOverrides = b.groupOverrides
        autoAdultIds = b.autoAdultIds
        adultMarks = b.adultMarks
        favorites = b.favorites.map {
            Favorite(it.sourceId, it.rawId, it.title, it.coverUrl,
                it.watched, it.total, it.latest, it.adult) }
        recentSourceIds = b.recentSourceIds
        skipCfg = b.skipCfg
        ruleVersion = b.ruleVersion
        searchHistory = if (adultMode) b.searchHistoryAdult
            else b.searchHistoryNormal
        bootstrap = b
    }
    // 切模式后搜索历史 IO 重读（预载后才读，防成人搜索词闪现普通模式）
    LaunchedEffect(adultMode) {
        if (bootstrap != null) {
            searchHistory = runCatching {
                withContext(Dispatchers.IO) { loadSearchHistory() }
            }.getOrDefault(emptyList())
        }
    }
    /** 返回是否真正发起（无源时不记搜索历史、不误报无结果，P2-3）。 */
    fun searchAll(): Boolean {
        val kw = keyword.trim()
        if (kw.isBlank()) return false
        val mode = adultMode // 入口捕获：回填时再核模式，防切模式后迟到结果串显
        // 全源 = 当前模式可见源全集：内置 + TVBox 订阅 + 手动源 +
        // 导入列表 + 本地规则源，不再按 id 前缀排除外部源。模式隔离
        // 与未定性 fail-closed 全由 visibleFor 决定（普通只搜普通、
        // 成人只搜成人；分组读失败时未定性外部源两模式都不进
        // targets），此处只按 SEARCH 能力过滤：无搜索能力源不计数、
        // 不占并发名额（「已搜 x/y」分母 = 实际发起的源数）。
        val targets = visibleFor(mode).filter {
            it.manifest.has(Capability.SEARCH) && // P1-15 能力驱动
                // 声明式/本地规则源 manifest 恒声明 SEARCH，但规则
                // 未配 search.path 时实际不支持，剔除不虚增分母
                it.unwrapAs<DeclarativeAdapter>()?.supportsSearch != false
        }.sortedBySourceHealth(Diagnostics.healthSnapshot()) { it.manifest.id }
        // 健康降权（P2-25）：好源先占并发名额，冷却源最后搜但不剔除；
        // Semaphore 等待队列按 targets 顺序放行，外部源多时冷却源仍沉底
        if (targets.isEmpty()) {
            // 先作废代次再取消在途旧搜索，防其迟到回填污染 0/0 计数
            globalGen++; globalJob?.cancel()
            globalKeyword = kw; globalGroups = emptyList()
            globalDone = 0; globalTotal = 0; globalSearching = false
            return false
        }
        val gen = ++globalGen // 先作废代次再取消（同 closeSearch 纪律）
        globalJob?.cancel()
        globalKeyword = kw
        globalGroups = emptyList(); globalDone = 0; globalTotal = targets.size
        globalSearching = true
        globalJob = scope.launch {
          try {
            val sem = Semaphore(6) // 限流：同时最多 6 源，源再多也只排队不并发打爆
            coroutineScope {
                targets.map { a ->
                    async {
                        sem.withPermit {
                            // 单源异常只丢本源：去重/截断等非网络异常也
                            // 不外抛，coroutineScope 子协程抛错会连带
                            // 取消其余在途源（源多时一源坏拖垮整轮）
                            val found = try {
                                runCatchingCancellable {
                                    // 单源超时沿用 sourceCall（12s 名义预算，
                                    // 适配器 callBudgetMs 为下限，见 Diagnostics）
                                    sourceCall(12_000, a) { a.search(SearchQuery(kw, 1)) }
                                }.getOrNull()?.items?.dedupedItems()?.take(12).orEmpty()
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Throwable) { emptyList() }
                            // 主线程回填分组（scope 为 Main），完成一源显示一源；
                            // 每源恰计一次。代次/模式已变（新一轮搜索或切
                            // 模式）则整源丢弃，不污染新一轮 x/y 计数
                            if (gen == globalGen && mode == adultMode) {
                                if (found.isNotEmpty())
                                    globalGroups = globalGroups + (a to found)
                                globalDone++
                            }
                        }
                    }
                }.forEach { it.await() }
            }
          } catch (e: kotlinx.coroutines.CancellationException) { throw e
          } catch (_: Throwable) { /* 单源子协程异常不打崩全源搜索 */ }
            if (gen == globalGen) globalSearching = false
        }
        return true
    }

    var loadGen by remember { mutableStateOf(0) }
    val loadErrorMoreState = remember { mutableStateOf(false) } // 失败的是加载更多还是第一页（P2-5 重试定位）
    var loadErrorMore by loadErrorMoreState
    var loadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun load(search: Boolean = false, more: Boolean = false) {
        val a = adapter ?: return
        if (more && loading) return // 加载中不叠加加载更多（P1-7）
        // 入口同步捕获全部参数：协程内不再读 category/keyword/items，
        // 分类切换中点加载更多不会以新分类页码追加到旧列表（P1-7）
        val catId = category?.id?.takeIf { it.isNotBlank() }
        val kw = keyword.trim()
        val baseItems = items
        val mode = adultMode
        // 阶段0+1：分类列表也走快照；本地目录库优先渲染，
        // 网络只做头部增量刷新（搜索不走本地列表）
        val isFirstPage = !search && !more
        val isDefaultList = isFirstPage && catId == null
        loadJob?.cancel() // 新请求取消在途旧请求，不只靠 gen 丢弃迟到结果（P1-6）
        val gen = ++loadGen
        error = null; loadErrorMore = more
        val targetPage = if (more) page + 1 else 1
        loading = true
        loadJob = scope.launch {
            // 加载更多先翻本地目录切片，本地翻完才走网络分页
            if (more && !search && catalogOffset < catalogTotal) {
                val slice = runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        CatalogStore.open(context).queryItems(
                            a.manifest.id, catId, catalogOffset, 60, mode)
                            .map { it.toItem() }
                    }
                }.getOrDefault(emptyList())
                if (gen != loadGen) return@launch
                if (slice.isNotEmpty()) {
                    val merged = (baseItems + slice).dedupedItems()
                    items = merged
                    catalogOffset += slice.size
                    hasMore = catalogOffset < catalogTotal ||
                        merged.size > baseItems.size
                    loading = false
                    return@launch
                }
                catalogOffset = catalogTotal // 本地已翻完，落到网络
            }
            // 存量快照+本地目录 IO 读：先渲染本地再增量刷新，
            // 不在主线程读文件/查库；gen 已变则不回填。
            // 本地读失败降级为无本地走网络，绝不打崩首帧 load
            val snapshot = if (isFirstPage) runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    SnapshotStore.load(context, a.manifest.id, catId) }
            }.getOrNull() else null
            val catalogPage = if (isFirstPage) runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    val store = CatalogStore.open(context)
                    val total = store.countItems(a.manifest.id, catId, mode)
                    val first = if (total > 0) store.queryItems(
                        a.manifest.id, catId, 0, 60, mode)
                        .map { it.toItem() } else emptyList()
                    first to total
                }
            }.getOrNull() else null
            // 本地优先：目录库条目多于快照时以目录为准（深挖全量），
            // 否则快照头部更新（刚浏览过）；两者取一不拼接防乱序
            val localItems = when {
                catalogPage != null && catalogPage.second >
                    (snapshot?.items?.size ?: 0) -> catalogPage.first
                snapshot != null -> snapshot.items
                else -> catalogPage?.first.orEmpty()
            }.dedupedItems()
            if (localItems.isNotEmpty() && gen == loadGen) {
                items = localItems; page = 1
                catalogTotal = catalogPage?.second ?: 0
                catalogOffset = if (catalogPage != null &&
                    catalogPage.second > (snapshot?.items?.size ?: 0))
                    localItems.size else catalogTotal
                hasMore = catalogOffset < catalogTotal ||
                    (snapshot?.hasMore ?: true)
                loading = false
            } else if (isFirstPage && gen == loadGen) {
                catalogTotal = 0; catalogOffset = 0
            }
            runCatchingCancellable {
                sourceCall(adapter = a) { if (search && kw.isNotBlank()) a.search(SearchQuery(kw, targetPage))
                else a.list(ListQuery(categoryId = catId, page = targetPage)) }
            }.onSuccess { fresh ->
                if (gen != loadGen) return@onSuccess // 已切源/新请求，丢弃迟到结果
                val freshItems = fresh.items.dedupedItems() // 出口去重防重复键（P1-15）
                if (snapshot != null) {
                    // 头部停止合并（P1-14）：新增/变更收进头部，锚点后旧尾部
                    // 原样保留；锚点前消失条目软删除标记。无变化不刷新 UI，
                    // 但游标照常落库（sync_cursors 记录本次同步）。
                    val merge = SnapshotStore.mergeHead(snapshot.items, freshItems)
                    // onSuccess 内异常不被 runCatchingCancellable 捕获：
                    // 快照/游标落盘失败只丢缓存，绝不打崩已渲染列表
                    // 游标源级口径：只默认列表落游标，分类不互相覆盖
                    if (isDefaultList) runCatching {
                        SnapshotStore.recordSync(context, a.manifest.id, freshItems, merge)
                    }
                    if (merge.changed ||
                        SnapshotStore.headHash(freshItems) != snapshot.headHash) {
                        // 目录库更全时不以头部合并结果截断本地全量列表，
                        // 只更新快照；目录条目由手动更新维护
                        if (catalogTotal <= merge.items.size) {
                            items = merge.items; page = 1
                        }
                        runCatching {
                            SnapshotStore.save(context, a.manifest.id, catId,
                                merge.items, fresh.hasMore)
                        }
                    } else {
                        // 阶段0：无变化也续期，稳定源不再 24h 周期重载
                        runCatching {
                            SnapshotStore.touch(context, a.manifest.id, catId)
                        }
                    }
                    hasMore = catalogOffset < catalogTotal || fresh.hasMore
                } else if (isFirstPage && catalogTotal > freshItems.size &&
                    localItems.isNotEmpty()) {
                    // 无快照但目录库更全：保留本地全量列表，
                    // 网络头部只落快照供下次秒加载
                    page = 1
                    hasMore = catalogOffset < catalogTotal || fresh.hasMore
                    runCatching {
                        SnapshotStore.save(context, a.manifest.id, catId,
                            freshItems, fresh.hasMore)
                    }
                } else {
                    val merged = if (more) (baseItems + freshItems).dedupedItems() else freshItems
                    items = merged
                    page = targetPage
                    // 空页或整页与已有重复（个别源忽略 page 参数）即停，
                    // 防触底自动加载无限请求同一页
                    hasMore = fresh.hasMore && freshItems.isNotEmpty() &&
                        (!more || merged.size > baseItems.size)
                    if (isFirstPage) runCatching {
                        SnapshotStore.save(context, a.manifest.id, catId,
                            freshItems, fresh.hasMore)
                        if (isDefaultList) {
                            // 首次同步也落游标（P1-14），后续头部合并有据可比
                            SnapshotStore.recordSync(context, a.manifest.id,
                                freshItems,
                                SnapshotStore.mergeHead(emptyList(), freshItems))
                        }
                    }
                }
            }.onFailure {
                // 有本地存量时后台刷新失败静默保留，不白屏
                if (gen == loadGen && snapshot == null &&
                    localItems.isEmpty()) error = it.message ?: "加载失败"
            }
            if (gen == loadGen) loading = false
        }
    }

    // 搜索页执行搜索：复用 searchAll（全源，只搜当前模式）/ load(search=true)（本源）
    fun runSearch() {
        val kw = keyword.trim()
        if (kw.isBlank()) return
        if (localLibMode) {
            recordSearchHistory(kw); runLocalLibSearch(); return
        }
        // 无可用源时不记历史、不误报「本源无结果」（P2-3）
        // P1-15：本源无 SEARCH 能力时自动走全库搜索，不发注定失败的本源搜索
        if (globalMode || adapter?.manifest?.has(Capability.SEARCH) != true) {
            if (searchAll()) recordSearchHistory(kw)
        } else if (adapter != null) {
            recordSearchHistory(kw); localSearchKeyword = kw; load(search = true)
        }
    }
    // 关闭搜索页：取消全源任务、清本次结果（防切源/切模式后串显旧结果），恢复发现页单源列表
    fun closeSearch() {
        showSearch = false
        keyword = "" // 关闭即清词，重开不残留上一轮（P3-3）；进详情返回不走此路，结果保留
        globalGen++ // 先作废代次再取消，迟到结果不复活（P1-6）
        globalJob?.cancel(); globalSearching = false
        globalGroups = emptyList(); globalDone = 0; globalTotal = 0; globalKeyword = null
        localSearchKeyword = null
        localLibGen++; localLibHits = emptyList(); localLibWorks = emptyMap()
        localLibKeyword = null; localLibSearching = false
        load()
    }

    /** 手动更新本地目录库：只同步当前模式可见源（隔离纪律），
     * 前台任务可暂停，深挖中断后下次按检查点续跑。 */
    fun startCatalogSync(deep: Boolean) {
        if (catalogRunning) return
        val mode = adultMode
        val targets = visibleFor(mode)
        if (targets.isEmpty()) {
            catalogMsg = "当前模式暂无可更新的源"
            return
        }
        catalogRunning = true; catalogMsg = null; catalogReport = null
        catalogProgress = "准备更新 ${targets.size} 个源…"
        val nameById = targets.associate { it.manifest.id to it.manifest.name }
        catalogJob = scope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    val store = CatalogStore.open(context)
                    CatalogSync(
                        store,
                        CatalogSync.Options(deep = deep),
                        sourceAdultHint = { mode },
                    ).sync(targets, mode,
                        isStillVisible = { id ->
                            adultMode == mode &&
                                visibleFor(mode).any { it.manifest.id == id }
                        },
                        onProgress = { prog ->
                            if (adultMode == mode) {
                                val name = nameById[prog.sourceId] ?: prog.sourceId
                                val text = when (prog.phase) {
                                    CatalogSync.Phase.SOURCE_STARTED ->
                                        "$name：开始"
                                    CatalogSync.Phase.CATEGORIES ->
                                        "$name：${prog.total} 个分类"
                                    CatalogSync.Phase.PAGE ->
                                        "$name：第 ${prog.page} 页 · " +
                                            "扫到 ${prog.itemsSeen} 条 · " +
                                            "新增 ${prog.inserted}"
                                    CatalogSync.Phase.CATEGORY_DONE ->
                                        "$name：分类完成"
                                    CatalogSync.Phase.SOURCE_DONE ->
                                        "$name：完成"
                                    CatalogSync.Phase.SOURCE_SKIPPED ->
                                        "$name：已跳过"
                                }
                                scope.launch {
                                    if (adultMode == mode)
                                        catalogProgress = text
                                }
                            }
                        })
                }
                if (adultMode != mode) return@launch
                catalogReport = report
                catalogMsg = "更新完成：完成 ${report.completeSources} 源，" +
                    "失败/被拦 ${report.failedSources} 源，新增 " +
                    "${report.inserted} 条，变更 ${report.changed} 条"
                catalogTick++
                // 阶段3：同步后增量重建 works（分批扫描、切模式即停，
                // 不阻塞 UI；失败只丢合并展示，源行不受影响）
                scope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        CatalogStore.open(context).rebuildWorks(
                            mode,
                            targets.map { it.manifest.id }.toSet(),
                            evidenceGate = com.yueying.player.data.ai
                                .AiSettings.enabled,
                            shouldContinue = { adultMode == mode },
                        )
                    }.getOrNull()
                    if (result?.completed == true && adultMode == mode) {
                        scope.launch {
                            if (adultMode == mode) {
                                catalogMsg = (catalogMsg ?: "") +
                                    "；同剧合并 ${result.multiSourceWorks} 组多源"
                                catalogTick++
                            }
                        }
                    }
                }
                // 阶段2 详情预同步：当前模式收藏/最近详情落快照
                // （有界 20 条、逐个串行，锁定/失败跳过不绕）
                val presync = (favorites.filter {
                    isAdultFavorite(it) == mode
                }.map { it.sourceId to it.rawId } +
                    history.filter { isAdultId(it.sourceId) == mode }
                        .map { it.sourceId to it.itemId })
                    .distinct().take(20)
                var presynced = 0
                for ((sourceId, rawId) in presync) {
                    if (adultMode != mode) break
                    val a = targets.firstOrNull {
                        it.manifest.id == sourceId } ?: continue
                    val detail = runCatchingCancellable {
                        sourceCall(15_000, a) {
                            a.detail(com.yueying.player.domain.model
                                .ItemRef(sourceId, rawId))
                        }
                    }.getOrNull() ?: continue
                    SnapshotStore.saveDetail(context, detail)
                    presynced++
                }
                if (adultMode == mode && presynced > 0) {
                    catalogMsg = (catalogMsg ?: "") +
                        "；收藏/最近详情预同步 $presynced 条"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (adultMode == mode) {
                    catalogMsg = "更新已暂停，已同步部分保留；" +
                        "再次深挖将从检查点续跑"
                    catalogTick++
                }
                throw e
            } catch (e: Throwable) {
                if (adultMode == mode)
                    catalogMsg = "更新失败：${e.message ?: "未知错误"}"
            } finally {
                if (adultMode == mode) {
                    catalogRunning = false; catalogProgress = null
                }
            }
        }
    }

    /** 切模式统一清场：关全部子页（含诊断/模式切换，防切回普通后成人名单仍展示），
     * 清搜索词/结果与旧列表，取消在途全源搜索并作废在途 load。模式不持久化。 */
    fun setAdultMode(on: Boolean) {
        adultMode = on
        showDiag = false; showScope = false; showAddSource = false; showPark = false
        showCatalog = false; catalogJob?.cancel(); catalogRunning = false
        catalogProgress = null; catalogReport = null; catalogMsg = null
        catalogTotal = 0; catalogOffset = 0
        diagJob?.cancel(); diagRunning = false; diagResults = emptyMap()
        showSubs = false; showRules = false; showTheme = false; showUpdate = false
        showRuleEditor = false; showPrivacy = false; showChallenge = false
        showBackup = false; showHistory = false
        pendingExportAll = null; pendingImportText = null; pendingImportPreview = null
        showSourceDrawer = false; showSearch = false; showCategoryPicker = false
        showFeed = false // 刷剧流队列按模式隔离，切模式整页关闭清场
        showSubDrawer = false; legadoBrowseSubId = null; rssBrowse = null
        parkInitialRepoId = null
        keyword = ""; sourceQuery = ""; listKeyword = ""; customMsg = null
        // 各 Msg/表单跨模式清场（P3-3），不把上一模式提示/口令/bilio 密码带过来
        subMsg = null; ruleMsg = null; bilioMsg = null; scopeMsg = null; backupMsg = null
        updateMsg = null; updateFound = null
        scopePassInput = ""; scopePassConfirm = ""; bilioPass = ""; bilioPending = null
        customName = ""; customAddr = ""; customSubUrl = ""; ruleUrl = ""; updateUrl = ""
        pendingSubUrl = null; pendingSubName = null; globalMode = false
        globalJob?.cancel(); globalGen++
        globalGroups = emptyList(); globalDone = 0; globalTotal = 0; globalSearching = false
        globalKeyword = null; localSearchKeyword = null
        localLibMode = false; localLibGen++; localLibHits = emptyList()
        localLibWorks = emptyMap(); workCounts = emptyMap()
        localLibKeyword = null; localLibSearching = false
        loadGen++; loadJob?.cancel() // 作废并取消在途 load，迟到结果不回填
        items = emptyList(); error = null; page = 1; hasMore = false
        category = null; categories = emptyList()
        val vis = visibleFor(on)
        if (adapter == null || vis.none { it.manifest.id == adapter!!.manifest.id }) {
            // 默认源跳过冷却中源（P2-25），全冷却时退回原序首个
            val health = Diagnostics.healthSnapshot()
            val now = System.currentTimeMillis()
            adapter = vis.firstOrNull { health[it.manifest.id]?.isCooling(now) != true }
                ?: vis.firstOrNull()
        }
        loading = adapter != null
        tab = HomeTab.DISCOVER
    }

    LaunchedEffect(adapter) {
        showCategoryPicker = false
        // 切源/切模式立即清旧条目，防上一源（上一模式）封面标题顶着新源名闪现、点错源
        items = emptyList(); error = null; page = 1; hasMore = false
        loading = adapter != null
        category = null; categories = emptyList()
        adapter?.unwrapAs<BilioAdapter>()?.let { b ->
            val prefs = context.getSharedPreferences("bilio9", android.content.Context.MODE_PRIVATE)
            bilioUser = prefs.safeString("account", "") ?: ""
            // 密码 Keystore 加密存（P3-2）；旧版明文读到即迁移加密并删明文
            val enc = prefs.safeString("password_enc", null)
            val legacy = prefs.safeString("password", null)
            bilioPass = when {
                // 密文解不开（Keystore 密钥随换机/恢复丢失）时回退读
                // 尚存的旧明文，不让它被坏密文永久遮蔽
                enc != null -> decryptSecret(enc)
                    ?: legacy?.takeIf { it.isNotEmpty() } ?: ""
                !legacy.isNullOrEmpty() -> {
                    // 加密成功且能解回才删明文：Keystore 临时失败时
                    // 删掉唯一一份凭据等于把密码弄丢，下次启动无从恢复
                    encryptSecret(legacy)
                        ?.takeIf { decryptSecret(it) == legacy }
                        ?.let { rec ->
                            prefs.edit().putString("password_enc", rec)
                                .remove("password").apply()
                        }
                    legacy
                }
                else -> ""
            }
            b.account = bilioUser; b.password = bilioPass
        }
        // P0-10：列表/快照先行，分类并行拉取不堵列表；分类失败/超时不阻塞
        load()
        adapter?.let { a ->
            val modeAtStart = adultMode
            launch {
                // 分类本地优先：目录库已有分类先展示，网络刷新后替换
                val localCats = runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        CatalogStore.open(context)
                            .queryCategories(a.manifest.id, modeAtStart)
                            .map { Category(it.categoryId, it.name) }
                    }
                }.getOrDefault(emptyList())
                if (localCats.isNotEmpty() &&
                    adapter?.manifest?.id == a.manifest.id &&
                    adultMode == modeAtStart) {
                    categories = localCats.dedupedCategories()
                }
                runCatchingCancellable { sourceCall(10_000, a) { a.categories() } }
                    .onSuccess { cats ->
                        if (adapter?.manifest?.id != a.manifest.id) return@onSuccess
                        categories = cats.dedupedCategories()
                        // 分类落本地目录（缩水不替换，防失败回退子集清掉动态分类）
                        if (cats.isNotEmpty()) {
                            launch(Dispatchers.IO) {
                                runCatching {
                                    val store = CatalogStore.open(context)
                                    val existingTotal = store.queryCategories(
                                        a.manifest.id, adultMode = null,
                                        includeDirty = true).size
                                    if (cats.dedupedCategories().size >=
                                        existingTotal) store.saveCategories(
                                        a.manifest.id,
                                        cats.dedupedCategories().mapIndexed { i, c ->
                                            com.yueying.player.data.catalog
                                                .CatalogCategory(
                                                    a.manifest.id, c.id, c.name, i,
                                                    autoDetectAdult(
                                                        c.name + " " + c.id))
                                        })
                                }
                            }
                        }
                        // 分类名自动识别：分类含成人关键词且未手动修正，记为成人站（持久化，下次启动即生效）
                        if (a.manifest.id !in groupOverrides && a.manifest.id !in autoAdultIds &&
                            cats.any { c -> autoDetectAdult(c.name) }) {
                            autoAdultIds = autoAdultIds + a.manifest.id
                            launch(Dispatchers.IO) {
                                runCatching {
                                    UserDataStore.addAutoAdultId(context, a.manifest.id) }
                            }
                        }
                    }
            }
        }
    }
    LaunchedEffect(category) { if (category != null) load() }
    // 发现多源徽标（阶段3）：列表变化后 IO 查 works 成员数，
    // 只查当前页条目；无 works 数据恒空不显示徽标
    LaunchedEffect(items, adultMode) {
        val mode = adultMode
        val refs = items.map { it.ref.sourceId to it.ref.rawId }
        if (refs.isEmpty()) { workCounts = emptyMap(); return@LaunchedEffect }
        val counts = runCatchingCancellable {
            withContext(Dispatchers.IO) {
                CatalogStore.open(context).workGroupsFor(
                    refs, mode,
                    visibleFor(mode).map { it.manifest.id }.toSet())
                    .mapValues { (_, members) ->
                        members.map { it.sourceId }.distinct().size }
            }
        }.getOrDefault(emptyMap())
        if (adultMode == mode) workCounts = counts
    }
    // 规则包更新/回滚重建适配器后，选中源切到同 id 新实例（触发重新加载）
    LaunchedEffect(adapters) {
        // 注册表 manifest 快照同步入 Room sources 表（P1-7，IO 不堵首帧；
        // 只更新 manifest 列，分组修正/标记/健康计数保留）
        if (adapters.isNotEmpty()) {
            val manifests = adapters.map { it.manifest }
            launch(Dispatchers.IO) {
                runCatching { UserDataStore.syncSources(context, manifests) }
            }
        }
        val cur = adapter ?: return@LaunchedEffect
        adapters.firstOrNull { it.manifest.id == cur.manifest.id }
            ?.let { if (it !== cur) adapter = it }
    }
    LaunchedEffect(adapters, adultMode, groupOverrides, autoAdultIds, bootstrap) {
        if (bootstrap == null) return@LaunchedEffect // 预载前不选源/不发请求
        // MacCMS 源按分组限制成人分类/条目：普通源站内成人分类不可见、搜索不带全站
        adapters.forEach {
            it.unwrapAs<MacCmsAdapter>()?.adultContentAllowed = isAdultSource(it) }
        val vis = visibleFor(adultMode)
        if (adapter == null || vis.none { it.manifest.id == adapter!!.manifest.id }) {
            // 默认源跳过冷却中源（P2-25），全冷却时退回原序首个
            val health = Diagnostics.healthSnapshot()
            val now = System.currentTimeMillis()
            adapter = vis.firstOrNull { health[it.manifest.id]?.isCooling(now) != true }
                ?: vis.firstOrNull()
        }
    }

    // 追更检查：打开 App / 进收藏时后台逐个查当前模式收藏剧总集数变化（按模式节流 5 分钟，不发通知）
    fun checkFavorites() {
        // 无痕不跑追更/自动找回（M 批 #10）；预载前不查（分组未知）
        if (PrivacySettings.incognito || bootstrap == null) return
        val mode = adultMode
        val now = System.currentTimeMillis()
        if (now - (lastFavoriteCheckMs[mode] ?: 0L) < 5 * 60_000 || adapters.isEmpty()) return
        lastFavoriteCheckMs[mode] = now
        scope.launch {
          // 启动即触发的后台任务：DB/别名/跨源/回写任一抛错只停本轮，
          // 绝不打崩启动（旧逻辑 loadFavorites/mutateFavorites 未捕获）
          try {
            // 只收集查到的总集数，回写时重读最新收藏再合并（P1-5）：
            // 检查期间取消的收藏不复活、新增的不丢失
            val totals = mutableMapOf<Pair<String, String>, Int>()
            var recoveries = 0 // 单轮自动找回上限，防源大面积失效时请求爆炸
            val favs = withContext(Dispatchers.IO) { loadFavorites(context) }
            for (f in favs) {
                if (adultMode != mode) break // 已切模式，停查上一模式收藏
                if (isAdultFavorite(f) != mode) continue // 只查当前模式，不后台请求另一模式源
                val a = visibleAdapters.firstOrNull { it.manifest.id == f.sourceId }
                val total = if (a == null) null else runCatchingCancellable {
                    // 走详情缓存+in-flight 合并（P2-34），与详情页并发不重复请求
                    AppCache.detail.getOrLoad(AppCache.detailKey(f.sourceId, f.rawId)) {
                        sourceCall(15_000, a) {
                            a.detail(com.yueying.player.domain.model.ItemRef(f.sourceId, f.rawId)) }
                    }
                }.getOrNull()?.lines?.maxOfOrNull { it.episodes.size }
                if (total != null && total > 0) {
                    totals[f.sourceId to f.rawId] = total
                    continue
                }
                // 收藏失效自动找回（M 批 #15）：源消失/详情失败且开关开时，
                // 同模式跨源搜索，高置信（>=90）才迁移收藏+进度，低置信不动
                if (recoveries >= 3 ||
                    !withContext(Dispatchers.IO) { AliasStore.autoRecover(context) }) {
                    continue
                }
                val found = searchCrossSource(context, mode, f.title,
                    visibleAdapters.filter { it.manifest.id != f.sourceId })
                val (newAdapter, candidate) = found.firstOrNull() ?: continue
                if (candidate.score < 90) continue
                recoveries++
                val oldItem = Item(
                    com.yueying.player.domain.model.ItemRef(f.sourceId, f.rawId),
                    f.title, f.coverUrl)
                confirmCrossSourceSwitch(context, mode, oldItem,
                    newAdapter, candidate.item)
                favorites = withContext(Dispatchers.IO) {
                    mutateFavorites(context) { list ->
                        val i = list.indexOfFirst {
                            it.sourceId == f.sourceId && it.rawId == f.rawId }
                        if (i >= 0) list[i] = list[i].copy(
                            sourceId = candidate.item.ref.sourceId,
                            rawId = candidate.item.ref.rawId,
                            title = candidate.item.title,
                            coverUrl = candidate.item.coverUrl ?: f.coverUrl)
                    }
                }
            }
            if (totals.isNotEmpty()) {
                favorites = withContext(Dispatchers.IO) {
                    mutateFavorites(context) { list ->
                        for (i in list.indices) {
                            val f = list[i]
                            val total = totals[f.sourceId to f.rawId] ?: continue
                            // 以回写时的最新条目为基线合并
                            list[i] = if (f.total == 0) f.copy(total = total, latest = total)
                                else f.copy(latest = maxOf(f.latest, total))
                        }
                    }
                }
            }
          } catch (e: kotlinx.coroutines.CancellationException) { throw e
          } catch (_: Throwable) { /* 本轮追更放弃，下轮节流后重试 */ }
        }
    }
    /** 一键诊断：当前模式逐源测 列表->首条详情->首集取流（无剧集的图文源
     *  验 article 正文）；并发限流 4 源、单源总时限 45s，锁定集记可达。
     *  只测当前模式可见源，不请求另一模式源。 */
    fun runOneClickDiag() {
        if (diagRunning) return
        val targets = visibleAdapters
        diagResults = emptyMap(); diagDone = 0; diagTotal = targets.size
        diagRunning = true
        val mode = adultMode
        diagJob = scope.launch {
          try {
            val sem = Semaphore(4)
            coroutineScope {
                targets.map { a ->
                    async {
                        sem.withPermit {
                            val start = System.currentTimeMillis()
                            val result = runCatchingCancellable {
                                withTimeoutOrNull(45_000) {
                                    val page = sourceCall(15_000, a) {
                                        a.list(ListQuery(page = 1)) }
                                    if (page.items.isEmpty())
                                        throw IllegalStateException("列表为空")
                                    // 批次H：首条首集常是会员/付费锁定集（黑桃短剧实测：
                                    // play 页 player_aaaa 在但 url 为空），旧实现直接
                                    // 判整源失败。改成换条目/换集再试，上限 3 条×2 集，
                                    // 仍受单源 45s 总预算约束；锁定不算故障，继续换。
                                    var locked = false
                                    var lastErr: Throwable? = null
                                    var tail: String? = null
                                    for (item in page.items.take(3)) {
                                        if (tail != null) break
                                        // 不用 runCatching+continue：非局部 continue 在
                                        // inline lambda 里依赖编译器实验特性，不赌
                                        val detail = try {
                                            sourceCall(15_000, a) { a.detail(item.ref) }
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (e: Exception) { lastErr = e; continue }
                                        val eps = detail.lines
                                            .flatMap { it.episodes }.take(2)
                                        if (eps.isEmpty()) {
                                            val blocks = try {
                                                sourceCall(15_000, a) {
                                                    a.article(item.ref) }
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (e: Exception) { lastErr = e; continue }
                                            if (blocks.isEmpty()) continue
                                            tail = "正文✓${blocks.size}块"; break
                                        }
                                        for (ep in eps) {
                                            try {
                                                val streams = sourceCall(15_000, a) {
                                                    a.resolve(ep.ref) }
                                                if (streams.isNotEmpty()) {
                                                    tail = "取流✓"; break }
                                            } catch (e: SourceException) {
                                                if (e.kind == SourceError.LOGIN_REQUIRED)
                                                    locked = true else lastErr = e
                                            }
                                        }
                                    }
                                    if (tail == null && locked) tail = "取流锁定(需登录)"
                                    if (tail == null) throw (lastErr
                                        ?: IllegalStateException("取流为空"))
                                    OneClickDiag(true,
                                        "列表✓${page.items.size} 详情✓ $tail " +
                                        "${System.currentTimeMillis() - start}ms")
                                } ?: OneClickDiag(false, "超时(45s)", "单源诊断超时（45s）")
                            }.getOrElse { e ->
                                val full = "${e.javaClass.simpleName}：" +
                                    (e.message ?: "无错误信息")
                                OneClickDiag(false, full, full)
                            }
                            // 诊断明细落 logcat（批次H）：17 源失败靠截图逐个抄
                            // 容易漏项/截断，`logcat -s YYDiag` 直接拿全表
                            android.util.Log.i("YYDiag",
                                "${a.manifest.id}|${a.manifest.name}|" +
                                    "ok=${result.ok}|${result.text.take(200)}")
                            if (adultMode == mode) {
                                diagResults = diagResults +
                                    (a.manifest.id to result)
                                diagDone++
                            }
                        }
                    }
                }.forEach { it.await() }
            }
          } catch (e: kotlinx.coroutines.CancellationException) {
              diagRunning = false; throw e
          } catch (_: Throwable) { /* 诊断子协程异常不打崩恢复路径 */ }
            diagRunning = false; diagTick++
        }
    }
    LaunchedEffect(adapters.size) { checkFavorites() }

    // 收藏回流（P2-6）：从详情/播放返回首页（active 恢复）即重读，
    // 详情里取消收藏后列表与更新红点同步，不必切 tab
    LaunchedEffect(tab, active) {
        if (active && bootstrap != null) {
            favorites = runCatching {
                withContext(Dispatchers.IO) { loadFavorites(context) }
            }.getOrDefault(favorites)
            if (tab == HomeTab.FAVORITES) checkFavorites()
            if (tab == HomeTab.BOOKSHELF) bookshelfTickState.value++ // 回书架重读阅读进度
        }
    }
    // 源抽屉返回先关抽屉；非发现 tab 返回先回发现（P2-12）。
    // 子页/搜索页打开时不启用，交给它们自己的 BackHandler
    // 返回优先级显式分层（P3-4），不依赖注册顺序：搜索/子页 > 抽屉 > tab
    // 抽屉/sheet predictive back（批次B）：enabled 条件与旧
    // BackHandler 逐字一致、注册顺序不变，progress 状态传给
    // 各 sheet 做跟手下滑+遮罩变淡，取消回弹不关。
    val categoryBackState = rememberPredictiveBack(
        enabled = showCategoryPicker && !showSearch) {
        showCategoryPicker = false
    }
    val sourceDrawerBackState = rememberPredictiveBack(
        enabled = showSourceDrawer && !showCategoryPicker && !showSearch && !showSubs &&
        !showRules && !showAddSource && !showDiag && !showTheme && !showScope && !showBackup && !showUpdate &&
        !showRuleEditor && !showPrivacy && !showCatalog) {
        showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis()
    }
    val subDrawerBackState = rememberPredictiveBack(
        enabled = showSubDrawer && !showSearch && !showSubs &&
        !showRules && !showRuleEditor && !showPark &&
        legadoBrowseSubId == null && rssBrowse == null) {
        showSubDrawer = false; drawerClosedAt = System.currentTimeMillis()
    }
    BackHandler(enabled = active && tab != HomeTab.DISCOVER && !showSourceDrawer && !showCategoryPicker &&
        !showFeed && !showSearch && !showSubs && !showRules && !showAddSource && !showDiag && !showHistory &&
        !showTheme && !showScope && !showUpdate && !showPlayback && !showPrivacy &&
        !showSubDrawer && !showCatalog && legadoBrowseSubId == null && rssBrowse == null) { tab = HomeTab.DISCOVER }
    Box(modifier = Modifier.fillMaxSize()) {
    Column(modifier = Modifier.fillMaxSize().statusBarsPadding().displayCutoutPadding()
        // 大屏兜底（批次B）：内容列最大宽 960 居中，背景全屏
        .padding(horizontal = yueContentSidePadding()).padding(top = 6.dp)) {
        HomeTopBar(
            adapterState = adapterState,
            tabState = tabState,
            showSourceDrawerState = showSourceDrawerState,
            showSearchState = showSearchState,
            showSubDrawerState = showSubDrawerState,
            showHistoryState = showHistoryState,
            showFeedState = showFeedState,
        )
        HomeMineTab(
            context = context,
            adultModeState = adultModeState,
            showParkState = showParkState,
            showSubsState = showSubsState,
            customSubUrlState = customSubUrlState,
            showAddSourceState = showAddSourceState,
            customMsgState = customMsgState,
            showRulesState = showRulesState,
            ruleUrlState = ruleUrlState,
            ruleVersionState = ruleVersionState,
            showDiagState = showDiagState,
            showRuleEditorState = showRuleEditorState,
            showPrivacyState = showPrivacyState,
            showThemeState = showThemeState,
            showPlaybackState = showPlaybackState,
            skipCfgState = skipCfgState,
            showBackupState = showBackupState,
            backupMsgState = backupMsgState,
            pendingExportAllState = pendingExportAllState,
            pendingImportTextState = pendingImportTextState,
            pendingImportPreviewState = pendingImportPreviewState,
            showUpdateState = showUpdateState,
            updateUrlState = updateUrlState,
            updateMsgState = updateMsgState,
            updateFoundState = updateFoundState,
            tabState = tabState,
            diagTickState = diagTickState,
            showCatalogState = showCatalogState,
            themeMode = themeMode,
        )
        HomeCategoryChips(
            adultModeState = adultModeState,
            adapterState = adapterState,
            loadingState = loadingState,
            categoriesState = categoriesState,
            categoryState = categoryState,
            tabState = tabState,
            showCategoryPickerState = showCategoryPickerState,
            loadFn = { search, more -> load(search, more) },
        )
        HomeListFilterRow(
            listKeywordState = listKeywordState,
            tabState = tabState,
        )
        HomeBilioLoginForm(
            context = context,
            adapterState = adapterState,
            bilioUserState = bilioUserState,
            bilioPassState = bilioPassState,
            bilioMsgState = bilioMsgState,
            bilioBusyState = bilioBusyState,
            bilioPendingState = bilioPendingState,
            tabState = tabState,
            scope = scope,
            loadFn = { search, more -> load(search, more) },
        )
        HomeMainContent(
            context = context,
            adultModeState = adultModeState,
            bootstrapState = bootstrapState,
            adapterState = adapterState,
            itemsState = itemsState,
            loadingState = loadingState,
            errorState = errorState,
            listKeywordState = listKeywordState,
            categoryState = categoryState,
            pageState = pageState,
            hasMoreState = hasMoreState,
            favoritesState = favoritesState,
            showAddSourceState = showAddSourceState,
            showChallengeState = showChallengeState,
            tabState = tabState,
            drawerClosedAtState = drawerClosedAtState,
            lastRowActionAtState = lastRowActionAtState,
            loadErrorMoreState = loadErrorMoreState,
            adapters = adapters,
            visibleAdapters = visibleAdapters,
            history = history,
            scope = scope,
            favoritesScroll = favoritesScroll,
            bookshelfScroll = bookshelfScroll,
            bookshelfTickState = bookshelfTickState,
            discoverGridStates = discoverGridStates,
            workCountsState = workCountsState,
            isAdultId = { isAdultId(it) },
            isAdultFavorite = { isAdultFavorite(it) },
            onOpen = { a, item -> onOpen(a, item) },
            loadFn = { search, more -> load(search, more) },
        )
    }
    HomeBottomNav(
        adultModeState = adultModeState,
        favoritesState = favoritesState,
        tabState = tabState,
        isAdultFavorite = { isAdultFavorite(it) },
    )
    if (showCategoryPicker) {
        HomeCategoryPicker(
            backState = categoryBackState,
            adultModeState = adultModeState,
            adapterState = adapterState,
            categoriesState = categoriesState,
            categoryState = categoryState,
            showCategoryPickerState = showCategoryPickerState,
            loadFn = { search, more -> load(search, more) },
        )
    }
    if (showSourceDrawer) {
        HomeSourceDrawer(
            backState = sourceDrawerBackState,
            context = context,
            adapterState = adapterState,
            showSubsState = showSubsState,
            customSubUrlState = customSubUrlState,
            showAddSourceState = showAddSourceState,
            tabState = tabState,
            showSourceDrawerState = showSourceDrawerState,
            sourceQueryState = sourceQueryState,
            recentSourceIdsState = recentSourceIdsState,
            drawerClosedAtState = drawerClosedAtState,
            visibleAdapters = visibleAdapters,
            isAdultSource = { isAdultSource(it) },
            selectSource = { selectSource(it) },
        )
    }
    if (showSubDrawer) {
        SubscriptionDrawer(
            backState = subDrawerBackState,
            adultMode = adultMode,
            onClose = {
                showSubDrawer = false
                drawerClosedAt = System.currentTimeMillis()
            },
            onOpen = { entry ->
                showSubDrawer = false
                drawerClosedAt = System.currentTimeMillis()
                when (val target = entry.target) {
                    is SubTarget.Legado ->
                        legadoBrowseSubId = target.sub.id
                    is SubTarget.Rss -> rssBrowse = target.sub
                    is SubTarget.Park -> if (adultMode) {
                        parkInitialRepoId = target.repo.id
                        showPark = true
                    }
                    is SubTarget.TvBox -> {
                        // 打开 TVBox 订阅页浏览站点；非当前订阅走
                        // 既有确认切换流程，不点开即替换全部源
                        customSubUrl = TvBoxImport.customUrl(context)
                        if (!target.isCurrent) {
                            pendingSubUrl = target.sub.url
                            pendingSubName = target.sub.name
                            pendingSubCustom = target.sub.url !in
                                TvBoxImport.BUILTIN.map { it.url }
                        }
                        subsInitialSection = "tvbox"
                        showSubs = true
                    }
                    SubTarget.RulePack -> {
                        ruleUrl = context.getSharedPreferences(
                            "rules", Context.MODE_PRIVATE)
                            .safeString("url", "") ?: ""
                        showRules = true
                    }
                }
            },
            onAddSubscription = {
                // 导入源/书源订阅已从规则编辑器拆到「添加源」
                showSubDrawer = false
                drawerClosedAt = System.currentTimeMillis()
                showAddSource = true
            },
            onManageTvBox = {
                showSubDrawer = false
                drawerClosedAt = System.currentTimeMillis()
                customSubUrl = TvBoxImport.customUrl(context)
                subsInitialSection = "tvbox"
                showSubs = true
            },
        )
    }
    }
    // 专门搜索页面（设计稿 14 屏）：全屏新页面覆盖底部导航；点结果进详情，返回仍回本页
    if (showSearch) searchPage(
        adapterState = adapterState,
        itemsState = itemsState,
        loadingState = loadingState,
        errorState = errorState,
        keywordState = keywordState,
        pageState = pageState,
        hasMoreState = hasMoreState,
        globalModeState = globalModeState,
        globalSearchingState = globalSearchingState,
        globalGroupsState = globalGroupsState,
        globalDoneState = globalDoneState,
        globalTotalState = globalTotalState,
        globalJobState = globalJobState,
        globalKeywordState = globalKeywordState,
        globalGenState = globalGenState,
        localLibModeState = localLibModeState,
        localLibKeywordState = localLibKeywordState,
        localLibHitsState = localLibHitsState,
        localLibWorksState = localLibWorksState,
        localLibSearchingState = localLibSearchingState,
        localSearchKeywordState = localSearchKeywordState,
        searchHistoryState = searchHistoryState,
        visibleAdapters = visibleAdapters,
        globalSearchScroll = globalSearchScroll,
        localSearchGridState = localSearchGridState,
        onOpen = { a, item -> onOpen(a, item) },
        clearSearchHistory = { clearSearchHistory() },
        loadFn = { search, more -> load(search, more) },
        runSearch = { runSearch() },
        closeSearch = { closeSearch() },
    )
    // 历史页：追剧页右上角入口打开的全屏页（不再占底部导航位），
    // 列表与模式隔离复用原历史列表，本地过滤词与追剧/书架互不串扰
    if (showHistory) {
        val historyKeywordState = remember { mutableStateOf("") }
        minePage("历史", { showHistory = false }) {
            GlassTextField(historyKeywordState.value,
                { historyKeywordState.value = it },
                placeholder = { Text("搜索历史，支持拼音首字母") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                imeAction = ImeAction.Search)
            HomeHistoryList(
                context = context,
                adultModeState = adultModeState,
                listKeywordState = historyKeywordState,
                lastRowActionAtState = lastRowActionAtState,
                adapters = adapters,
                history = history,
                scope = scope,
                historyScroll = historyScroll,
                isAdultId = { isAdultId(it) },
                onOpen = { a, item -> onOpen(a, item) },
                modifier = Modifier.fillMaxWidth(),
                embedded = true,
            )
        }
    }
    // 我的页各功能：点击弹出全屏新页面，不在下方展开
    if (showSubs) HomeSubsPage(
        context = context,
        adultModeState = adultModeState,
        showSubsState = showSubsState,
        subMsgState = subMsgState,
        subBusyState = subBusyState,
        subGenState = subGenState,
        customSubUrlState = customSubUrlState,
        pendingSubUrlState = pendingSubUrlState,
        pendingSubNameState = pendingSubNameState,
        pendingSubCustomState = pendingSubCustomState,
        adapters = adapters,
        onTvBoxChanged = onTvBoxChanged,
        visibleAdapters = visibleAdapters,
        scope = scope,
        initialSection = subsInitialSection,
        // 书源/源仓库浏览页叠在订阅管理之上，返回先关浏览页
        isTop = legadoBrowseSubId == null && rssBrowse == null,
        onCloseReset = { subsInitialSection = null },
        onOpenLegado = { legadoBrowseSubId = it },
        onOpenRss = { rssBrowse = it },
    )
    // 订阅抽屉点开的书源订阅：专页自动检查加载内容预览，
    // 勾选安装纪律与添加源内嵌书源订阅区完全一致
    legadoBrowseSubId?.let { subId ->
        minePage("书源订阅", { legadoBrowseSubId = null }) {
            LegadoSubscriptionSection(
                adultMode = adultMode,
                onApplied = {
                    scope.launch {
                        val overrides = runCatchingCancellable {
                            withContext(Dispatchers.IO) {
                                UserDataStore.loadGroupOverrides(context)
                            }
                        }.getOrNull()
                        if (overrides != null) {
                            groupOverridesState.value = overrides
                        }
                        val rebuilt = runCatchingCancellable {
                            SourceRegistry.adaptersAsync(context)
                        }.getOrNull() ?: return@launch
                        onAdaptersChanged(rebuilt)
                    }
                },
                initialSubId = subId,
                autoCheckInitial = true,
            )
        }
    }
    // 订阅抽屉点开的阅读 RSS：仓库型专页浏览分类/条目导入；
    // 普通 RSS 源只展示元信息（YckBrowsePage 内按 kind 分流）
    rssBrowse?.let { sub ->
        minePage(if (sub.kind ==
            com.yueying.player.data.source.YckRss.Kind.RSS_SOURCE) {
            "RSS 订阅源"
        } else "源仓库", { rssBrowse = null }) {
            YckBrowsePage(
                sub = sub,
                adultMode = adultMode,
                onApplied = {
                    scope.launch {
                        val overrides = runCatchingCancellable {
                            withContext(Dispatchers.IO) {
                                UserDataStore.loadGroupOverrides(context)
                            }
                        }.getOrNull()
                        if (overrides != null) {
                            groupOverridesState.value = overrides
                        }
                        val rebuilt = runCatchingCancellable {
                            SourceRegistry.adaptersAsync(context)
                        }.getOrNull() ?: return@launch
                        onAdaptersChanged(rebuilt)
                    }
                },
                onClose = { rssBrowse = null },
                onOpenRss = { added -> rssBrowse = added },
            )
        }
    }
    // 规则包与规则编辑器合并为一个入口/页面（两区上下排布，
    // 入口决定哪区在前；导入源/书源订阅已拆到添加源）
    if (showRules || showRuleEditor) HomeRulesMergedPage(
        context = context,
        adultModeState = adultModeState,
        showRulesState = showRulesState,
        showRuleEditorState = showRuleEditorState,
        ruleUrlState = ruleUrlState,
        ruleMsgState = ruleMsgState,
        ruleBusyState = ruleBusyState,
        ruleVersionState = ruleVersionState,
        adapters = adapters,
        onAdaptersChanged = onAdaptersChanged,
        scope = scope,
        onLocalRuleSaved = { onLocalRuleSaved() },
        onLocalRuleSavedGrouped = { onLocalRuleSavedGrouped() },
        visibleLocalIds = visibleAdapters
            .filter { it.manifest.type == "localrule" }
            .map { it.manifest.id }.toSet(),
        onImportRulePack = { rulePackImportPicker.launch(arrayOf("application/zip", "application/json", "*/*")) },
    )
    // 播放设置与隐私合并为一个入口/页面
    if (showPlayback || showPrivacy) HomePlaybackPrivacyPage(
        context = context,
        showPlaybackState = showPlaybackState,
        showPrivacyState = showPrivacyState,
        skipCfgState = skipCfgState,
        scope = scope,
    )
    if (showChallenge) {
        HomeChallengePage(
            adapterState = adapterState,
            showChallengeState = showChallengeState,
            loadFn = { search, more -> load(search, more) },
        )
    }
    if (showAddSource) HomeAddSourcePage(
        context = context,
        adultModeState = adultModeState,
        showAddSourceState = showAddSourceState,
        customNameState = customNameState,
        customAddrState = customAddrState,
        customMsgState = customMsgState,
        addingSourceState = addingSourceState,
        tabState = tabState,
        importingPlaylistState = importingPlaylistState,
        adapters = adapters,
        onAdaptersChanged = onAdaptersChanged,
        visibleAdapters = visibleAdapters,
        scope = scope,
        playlistPicker = playlistPicker,
        selectSource = { selectSource(it) },
        setGroupOverride = { a, adult -> setGroupOverride(a, adult) },
        isAdultManifest = { isAdultManifest(it) },
        onLocalRuleSaved = { onLocalRuleSaved() },
        onLocalRuleSavedGrouped = { onLocalRuleSavedGrouped() },
        isTop = !showPark,
        // 添加源内 Park 入口（仅成人模式渲染）：确保官方仓在册
        // （被删过则恢复书签），直达官方 index 插件列表选装；
        // 只恢复书签，不拉取/不自动安装任何插件
        onOpenPark = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    val repos = com.yueying.player.data.source.park
                        .ParkRepos.load(context)
                    if (repos.none {
                            com.yueying.player.data.source.park
                                .ParkRepos.isOfficial(it)
                        }) {
                        runCatching {
                            com.yueying.player.data.source.park
                                .ParkRepos.restoreOfficial(context)
                        }
                    }
                }
                parkInitialRepoId = com.yueying.player.data.source.park
                    .ParkRepos.official().id
                showPark = true
            }
        },
    )
    if (showPark && adultMode) ParkPluginPage(
        context = context,
        onClose = { showPark = false },
        adapters = adapters,
        onAdaptersChanged = onAdaptersChanged,
        scope = scope,
        initialBrowseRepoId = parkInitialRepoId,
        onInitialBrowseConsumed = { parkInitialRepoId = null },
    )
    if (showUpdate) HomeUpdatePage(
        context = context,
        showUpdateState = showUpdateState,
        updateUrlState = updateUrlState,
        updateMsgState = updateMsgState,
        updateBusyState = updateBusyState,
        updateFoundState = updateFoundState,
        scope = scope,
    )
    if (showBackup) {
        HomeBackupPage(
            context = context,
            adultModeState = adultModeState,
            groupOverridesState = groupOverridesState,
            autoAdultIdsState = autoAdultIdsState,
            favoritesState = favoritesState,
            ruleVersionState = ruleVersionState,
            showBackupState = showBackupState,
            backupMsgState = backupMsgState,
            backupBusyState = backupBusyState,
            backupSummaryState = backupSummaryState,
            pendingExportAllState = pendingExportAllState,
            exportAllAtLaunchState = exportAllAtLaunchState,
            pendingImportTextState = pendingImportTextState,
            pendingImportPreviewState = pendingImportPreviewState,
            searchHistoryState = searchHistoryState,
            adapters = adapters,
            onAdaptersChanged = onAdaptersChanged,
            scope = scope,
            backupExportPicker = backupExportPicker,
            backupImportPicker = backupImportPicker,
            isAdultId = { isAdultId(it) },
            loadSearchHistory = { loadSearchHistory() },
        )
    }
    if (showCatalog) HomeCatalogPage(
        context = context,
        adultMode = adultMode,
        visibleAdapters = visibleAdapters,
        running = catalogRunning,
        progressText = catalogProgress,
        report = catalogReport,
        msg = catalogMsg,
        tick = catalogTick,
        onStart = { deep -> startCatalogSync(deep) },
        onCancel = { catalogJob?.cancel() },
        onClose = { showCatalog = false },
    )
    if (showDiag) HomeDiagPage(
        context = context,
        adultModeState = adultModeState,
        showDiagState = showDiagState,
        diagTickState = diagTickState,
        diagRunningState = diagRunningState,
        diagDoneState = diagDoneState,
        diagTotalState = diagTotalState,
        diagResultsState = diagResultsState,
        diagJobState = diagJobState,
        diagMsgState = diagMsgState,
        expandedCacheState = expandedCacheState,
        showScopeState = showScopeState,
        versionTapsState = versionTapsState,
        versionTapAtState = versionTapAtState,
        diagBundleTextState = diagBundleTextState,
        adapters = adapters,
        visibleAdapters = visibleAdapters,
        scope = scope,
        diagExportPicker = diagExportPicker,
        isAdultId = { isAdultId(it) },
        runOneClickDiag = { runOneClickDiag() },
    )
    if (showTheme) HomeThemePage(
        showThemeState = showThemeState,
        themeMode = themeMode,
        onThemeMode = onThemeMode,
    )
    // 竖滑刷剧流（批次C）：全屏覆盖发现页；visibleAdapters 即
    // visibleFor(adultMode) 名单，隔离判定复用不另写；进详情
    // 走 onOpen 同一校验，返回后刷剧流保留位置续播
    if (showFeed) FeedScreen(
        visibleAdapters = visibleAdapters,
        adultMode = adultMode,
        seedItems = items,
        active = active,
        onClose = { showFeed = false },
        onOpenDetail = { a, item -> onOpen(a, item) },
    )
    if (showScope) {
        HomeScopeSheet(
            context = context,
            adultModeState = adultModeState,
            showScopeState = showScopeState,
            scopePassInputState = scopePassInputState,
            scopePassConfirmState = scopePassConfirmState,
            scopeMsgState = scopeMsgState,
            lastModeSwitchAtState = lastModeSwitchAtState,
            adapters = adapters,
            isAdultSource = { isAdultSource(it) },
            setGroupOverride = { a, adult -> setGroupOverride(a, adult) },
            setAdultMode = { setAdultMode(it) },
        )
    }
}
