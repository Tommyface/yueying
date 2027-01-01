package com.yueying.player.ui

/** 首页外壳子组件（顶栏/「我的」tab 菜单/分类 chips/过滤框/bilio 表单/主内容分发/底栏/分类选择/源抽屉），自 HomeScreen.kt 按页面拆分，正文原样搬移、行为不变。状态由 HomeScreen 以 MutableState 提升传入，子组件内同名委托（var x by xState）；逻辑回调以 lambda 传入，load 因带默认/命名参数经 loadFn + 本地包装函数转发。 */

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import com.yueying.player.ui.icons.YueIcons
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.PrivacySettings
import com.yueying.player.data.BackupManager
import com.yueying.player.data.PlaybackSettings
import com.yueying.player.data.SkipIntroOutro
import com.yueying.player.data.UpdateChecker
import com.yueying.player.data.UpdateInfo
import com.yueying.player.data.sortedBySourceHealth
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.source.BilioAdapter
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.TvBoxImport
import com.yueying.player.data.source.dedupedCategories
import com.yueying.player.data.source.looksLikeChallenge
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.data.source.unwrap
import com.yueying.player.data.source.unwrapAs
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.has
import com.yueying.player.domain.model.isRankingLike
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.Item
import com.yueying.player.ui.Diagnostics
import com.yueying.player.ui.sourceCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.yueying.player.ThemeMode
import com.yueying.player.AppVersion
import com.yueying.player.autoDetectAdult
import com.yueying.player.data.safeString

// 顶栏：标题 / 源选择 / 搜索入口（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeTopBar(
    adapterState: MutableState<SourceAdapter?>,
    tabState: MutableState<HomeTab>,
    showSourceDrawerState: MutableState<Boolean>,
    showSearchState: MutableState<Boolean>,
    showSubDrawerState: MutableState<Boolean>,
    showHistoryState: MutableState<Boolean>,
    showFeedState: MutableState<Boolean>,
) {
    var adapter by adapterState
    var tab by tabState
    var showSourceDrawer by showSourceDrawerState
    var showSearch by showSearchState
    var showSubDrawer by showSubDrawerState
    var showHistory by showHistoryState
    var showFeed by showFeedState
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .shadow(10.dp, RoundedCornerShape(999.dp), clip = false)
            .glassSurface(RoundedCornerShape(999.dp), backdrop = true) // 静态面真模糊（批次E）
            .padding(horizontal = 14.dp, vertical = 7.dp)) {
        Text(when (tab) {
            HomeTab.DISCOVER -> "悦影"
            HomeTab.FAVORITES -> "追剧"
            HomeTab.BOOKSHELF -> "书架"
            HomeTab.MINE -> "我的"
        }, fontSize = 19.sp, lineHeight = 24.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            modifier = Modifier.weight(1f))
        if (tab == HomeTab.DISCOVER) {
            // 刷剧入口（批次C）：竖滑全屏刷剧流，金色玻璃胶囊
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.padding(end = 8.dp).height(38.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.2f))
                    .border(1.dp, MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                    .clickable { showFeed = true }
                    .padding(horizontal = 13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(YueIcons.PlayCircle, contentDescription = "刷剧",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(17.dp))
                    Text("刷剧", fontSize = 13.sp,
                        fontWeight = androidx.compose.ui.text.font
                            .FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp))
                }
            }
            OutlinedButton(onClick = { showSourceDrawer = true },
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.height(38.dp).widthIn(max = 118.dp),
                contentPadding = PaddingValues(horizontal = 13.dp, vertical = 7.dp),
                border = BorderStroke(1.dp,
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.onSurface
                        .copy(alpha = 0.08f),
                    contentColor = MaterialTheme.colorScheme.onSurface)) {
                Text(adapter?.manifest?.name ?: "选择源", fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(YueIcons.ExpandMore, contentDescription = "选择源",
                    modifier = Modifier.size(16.dp))
            }
            // 顶栏右侧金色玻璃搜索图标（设计稿 01 屏）：点击进专门搜索页面，发现页不再放搜索框
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.padding(start = 8.dp).size(38.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                        androidx.compose.foundation.shape.CircleShape)
                    .clickable { showSearch = true }) {
                Icon(YueIcons.Search, contentDescription = "搜索",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(19.dp))
            }
            // 顶栏右上角订阅源按钮：弹出全部订阅源抽屉（书源/RSS/
            // 插件仓/TVBox/规则包统一入口），点订阅浏览其内容
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.padding(start = 8.dp).size(38.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                        androidx.compose.foundation.shape.CircleShape)
                    .clickable { showSubDrawer = true }) {
                Icon(YueIcons.RssFeed, contentDescription = "订阅源",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(19.dp))
            }
        }
        // 追剧页右上角历史入口：点开历史全屏页（与发现页金色玻璃圆钮同式）
        if (tab == HomeTab.FAVORITES) {
            Box(contentAlignment = Alignment.Center,
                modifier = Modifier.size(38.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                    .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                        androidx.compose.foundation.shape.CircleShape)
                    .clickable { showHistory = true }) {
                Icon(YueIcons.History, contentDescription = "历史",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(19.dp))
            }
        }
    }
}

// 「我的」tab 菜单卡（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun ColumnScope.HomeMineTab(
    context: Context,
    adultModeState: MutableState<Boolean>,
    showParkState: MutableState<Boolean>,
    showSubsState: MutableState<Boolean>,
    customSubUrlState: MutableState<String>,
    showAddSourceState: MutableState<Boolean>,
    customMsgState: MutableState<String?>,
    showRulesState: MutableState<Boolean>,
    ruleUrlState: MutableState<String>,
    ruleVersionState: MutableState<Int>,
    showDiagState: MutableState<Boolean>,
    showRuleEditorState: MutableState<Boolean>,
    showPrivacyState: MutableState<Boolean>,
    showThemeState: MutableState<Boolean>,
    showPlaybackState: MutableState<Boolean>,
    skipCfgState: MutableState<SkipIntroOutro>,
    showBackupState: MutableState<Boolean>,
    backupMsgState: MutableState<String?>,
    pendingExportAllState: MutableState<Boolean?>,
    pendingImportTextState: MutableState<String?>,
    pendingImportPreviewState: MutableState<BackupManager.Preview?>,
    showUpdateState: MutableState<Boolean>,
    updateUrlState: MutableState<String>,
    updateMsgState: MutableState<String?>,
    updateFoundState: MutableState<UpdateInfo?>,
    tabState: MutableState<HomeTab>,
    diagTickState: MutableState<Int>,
    showCatalogState: MutableState<Boolean>,
    themeMode: ThemeMode,
) {
    val adultMode by adultModeState
    var showCatalog by showCatalogState
    var showPark by showParkState
    var showSubs by showSubsState
    var customSubUrl by customSubUrlState
    var showAddSource by showAddSourceState
    var customMsg by customMsgState
    var showRules by showRulesState
    var ruleUrl by ruleUrlState
    var ruleVersion by ruleVersionState
    var showDiag by showDiagState
    var showRuleEditor by showRuleEditorState
    var showPrivacy by showPrivacyState
    var showTheme by showThemeState
    var showPlayback by showPlaybackState
    var skipCfg by skipCfgState
    var showBackup by showBackupState
    var backupMsg by backupMsgState
    var pendingExportAll by pendingExportAllState
    var pendingImportText by pendingImportTextState
    var pendingImportPreview by pendingImportPreviewState
    var showUpdate by showUpdateState
    var updateUrl by updateUrlState
    var updateMsg by updateMsgState
    var updateFound by updateFoundState
    var tab by tabState
    var diagTick by diagTickState
    if (tab == HomeTab.MINE) {
        val sub0 = com.yueying.player.data.source.TvBoxImport.current(context)
        @Composable
        fun mineRow(icon: androidx.compose.ui.graphics.vector.ImageVector,
            title: String, sub: String, last: Boolean = false,
            onClick: () -> Unit) {
            // .mrow：padding 15/12、行间细分隔、末行无分隔线
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { onClick() }
                    .padding(horizontal = 12.dp, vertical = 15.dp)) {
                // .mic：38dp 金色半透明底框、圆角 13（玻璃无实底）
                Box(contentAlignment = Alignment.Center,
                    modifier = Modifier.size(38.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(MaterialTheme.colorScheme.primary
                            .copy(alpha = 0.14f))
                        .border(1.dp, MaterialTheme.colorScheme.primary
                            .copy(alpha = 0.3f), RoundedCornerShape(13.dp))) {
                    Icon(icon, contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp))
                }
                Box(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 16.sp)
                    Text(sub, fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 3.dp))
                }
                Icon(YueIcons.ChevronRight, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp))
            }
            if (!last) HorizontalDivider(
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                modifier = Modifier.padding(horizontal = 12.dp))
        }
        // .mcard：圆角 26 玻璃卡、内边距 8；每行点击进新页面（minePage）
        Column(Modifier.weight(1f, fill = false).padding(top = 8.dp)
            .glassSurface(RoundedCornerShape(26.dp))
            .verticalScroll(rememberScrollState()).padding(8.dp)) {
            mineRow(YueIcons.RssFeed, "订阅管理",
                "内置 / TVBox / 书源 / 订阅 / 外部五类 · TVBox 当前：${sub0.name}") {
                showSubs = true
                customSubUrl =
                    com.yueying.player.data.source.TvBoxImport.customUrl(context)
            }
            // 规则包与规则编辑器合并入口（一页两区，规则包在前）
            mineRow(YueIcons.Rule, "规则包与规则编辑器",
                (if (ruleVersion == 0) "内置规则" else "规则包 v$ruleVersion") +
                    " · 五格建规则") {
                showRules = true
                ruleUrl = context.getSharedPreferences("rules", android.content.Context.MODE_PRIVATE)
                    .safeString("url", "") ?: ""
            }
            mineRow(YueIcons.AddCircle, "添加源",
                "添加 / 导入源 / 书源订阅 / 删除全部源（当前模式）") {
                customMsg = null; showAddSource = true
            }
            // Park 插件入口仅成人模式出现（普通模式连名称都不露）
            if (adultMode) {
                mineRow(YueIcons.Rule, "插件源（Park）", "URL / 仓库安装 JS 插件") {
                    showPark = true
                }
            }
            mineRow(YueIcons.Download, "备份与恢复", "导出 / 导入收藏、历史与源配置") {
                showBackup = true; backupMsg = null
                pendingExportAll = null
                pendingImportText = null; pendingImportPreview = null
            }
            mineRow(YueIcons.Download, "本地目录库",
                "手动更新当前模式源 · 本地优先加载 · 深挖续跑") {
                showCatalog = true
            }
            mineRow(YueIcons.MonitorHeart, "诊断", "源状态 / 缓存 / 版本") { showDiag = true; diagTick++ }
            mineRow(YueIcons.Download, "版本更新", "当前 v${AppVersion.NAME}") {
                showUpdate = true
                updateUrl = UpdateChecker.checkUrl(context)
                updateMsg = null; updateFound = null
            }
            // 播放设置与隐私合并入口（一页两区，播放设置在前）
            mineRow(YueIcons.PlayCircle, "播放设置与隐私",
                listOf(
                    if (skipCfg.enabled)
                        "跳过片头 ${skipCfg.introSec} 秒 · 片尾 ${skipCfg.outroSec} 秒"
                    else "跳过片头片尾：关",
                    listOfNotNull(
                        if (PrivacySettings.incognito) "无痕开" else null,
                        if (PrivacySettings.blurCovers) "封面模糊" else null,
                        if (PrivacySettings.secureScreen) "防截屏" else null,
                        if (com.yueying.player.data.net.DohSettings.enabled)
                            "DoH开" else null,
                    ).joinToString(" · ")
                        .ifEmpty { "无痕 / 封面模糊 / 防截屏 / DoH" },
                ).joinToString(" · ")) {
                skipCfg = PlaybackSettings.load(context)
                showPlayback = true
            }
            mineRow(YueIcons.Contrast, "主题", when (themeMode) {
                ThemeMode.DARK -> "深色"; ThemeMode.LIGHT -> "浅色"; ThemeMode.SYSTEM -> "跟随系统"
            }, last = true) { showTheme = true }
        }
        // .ver：卡片下方左对齐小字（margin 14/6），非居中
        Text("悦影 v${AppVersion.NAME}", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.padding(top = 14.dp, start = 6.dp))
    }
}

// 发现页分类 chips（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeCategoryChips(
    adultModeState: MutableState<Boolean>,
    adapterState: MutableState<SourceAdapter?>,
    loadingState: MutableState<Boolean>,
    categoriesState: MutableState<List<Category>>,
    categoryState: MutableState<Category?>,
    tabState: MutableState<HomeTab>,
    showCategoryPickerState: MutableState<Boolean>,
    loadFn: (Boolean, Boolean) -> Unit,
) {
    var adultMode by adultModeState
    var adapter by adapterState
    var loading by loadingState
    var categories by categoriesState
    var category by categoryState
    var tab by tabState
    var showCategoryPicker by showCategoryPickerState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    // 分类 chips：发现页恒为单源视图（全源聚合已移入搜索页），展示当前站分类；
    // 普通模式过滤成人分类名（MacCMS 已在适配器层过滤，此处覆盖其余源）
    // P1-15：未声明 RANKINGS 的源不展示榜单类分类 chip
    val shownCategories = (if (adultMode) categories
        else categories.filter { !autoDetectAdult(it.name) })
        .filter { adapter?.manifest?.has(Capability.RANKINGS) == true ||
            !it.isRankingLike() }
        .dedupedCategories()
    if (tab == HomeTab.DISCOVER && shownCategories.isNotEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 8.dp)) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f)) {
                item {
                    YueChip(selected = category == null,
                        onClick = { if (!loading && category != null) { category = null; load() } },
                        label = { Text("全部") })
                }
                items(shownCategories, key = { it.id }) { c ->
                    YueChip(selected = category == c,
                        onClick = { if (!loading && category != c) category = c },
                        label = { Text(c.name) })
                }
            }
            // 分类多的源：右侧分类选择按钮，弹小号分类界面直接切换，
            // 不必在横滑 chips 里逐个找（用户截图反馈）
            if (shownCategories.size > 5) {
                Box(contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(start = 8.dp).size(38.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                            androidx.compose.foundation.shape.CircleShape)
                        .clickable { showCategoryPicker = true }) {
                    Icon(YueIcons.Category, contentDescription = "选择分类",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp))
                }
            }
        }
    }
}

// 收藏/历史本地过滤框（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeListFilterRow(
    listKeywordState: MutableState<String>,
    tabState: MutableState<HomeTab>,
) {
    var listKeyword by listKeywordState
    var tab by tabState
    // 发现页无大搜索框/本源·全源 chips（已移入专门搜索页面）；追剧/书架保留本地过滤框
    if (tab == HomeTab.FAVORITES || tab == HomeTab.BOOKSHELF) {
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 8.dp)) {
        GlassTextField(listKeyword, { listKeyword = it },
            placeholder = { Text(if (tab == HomeTab.FAVORITES)
                "搜索追剧，支持拼音首字母" else "搜索书架，支持拼音首字母") },
            singleLine = true, modifier = Modifier.weight(1f),
            imeAction = ImeAction.Search)
    }
    }
}

// bilio 登录/注册表单（发现页内嵌）（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeBilioLoginForm(
    context: Context,
    adapterState: MutableState<SourceAdapter?>,
    bilioUserState: MutableState<String>,
    bilioPassState: MutableState<String>,
    bilioMsgState: MutableState<String?>,
    bilioBusyState: MutableState<Boolean>,
    bilioPendingState: MutableState<String?>,
    tabState: MutableState<HomeTab>,
    scope: CoroutineScope,
    loadFn: (Boolean, Boolean) -> Unit,
) {
    var adapter by adapterState
    var bilioUser by bilioUserState
    var bilioPass by bilioPassState
    var bilioMsg by bilioMsgState
    var bilioBusy by bilioBusyState
    var bilioPending by bilioPendingState
    var tab by tabState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    if (tab == HomeTab.DISCOVER && adapter?.unwrap() is BilioAdapter) {
        val b = adapter!!.unwrapAs<BilioAdapter>()!!
        // 表单竖排（P3-7）：窄屏/大字体下账号密码不横向挤压
        Column(Modifier.padding(top = 8.dp)) {
            GlassTextField(bilioUser, { bilioUser = it }, label = { Text("账号") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            GlassTextField(bilioPass, { bilioPass = it }, label = { Text("密码") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                visualTransformation =
                    androidx.compose.ui.text.input.PasswordVisualTransformation())
            // 未验证端点明示（P3-2）：登录/注册地址为猜测，提交即把密码发往源站
            Text("提示：bilio 登录/注册接口为未验证端点（地址为猜测），" +
                "提交会把账号密码发送到该源站；不确定请先在官方 App 注册/确认。" +
                "密码以 Keystore 加密保存在本机，不明文落盘。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 6.dp))
            fun saveCreds(): Boolean {
                val prefs = context.getSharedPreferences(
                    "bilio9", android.content.Context.MODE_PRIVATE)
                val enc = if (bilioPass.isEmpty()) null else encryptSecret(bilioPass)
                if (bilioPass.isNotEmpty() && enc == null) {
                    // 加密失败不回退明文（P3-2），仅本次内存使用；
                    // 旧密文一并删，否则下次启动旧密码复活冒充新密码
                    bilioMsg = "密码加密保存失败，未落盘（仅本次使用）"
                    prefs.edit().putString("account", bilioUser)
                        .remove("password").remove("password_enc").apply()
                } else {
                    prefs.edit().putString("account", bilioUser)
                        .remove("password")
                        .apply {
                            if (enc != null) putString("password_enc", enc)
                            else remove("password_enc")
                        }.apply()
                }
                b.account = bilioUser; b.password = bilioPass; b.logout()
                return enc != null || bilioPass.isEmpty()
            }
            fun runBilio(action: String) {
                if (bilioBusy) return
                bilioPending = null; saveCreds(); bilioBusy = true
                bilioMsg = if (action == "login") "登录中…" else "注册中…"
                scope.launch {
                    bilioMsg = runCatchingCancellable {
                        sourceCall(adapter = b) {
                            if (action == "login") b.loginWithAccount()
                            else b.registerAccount()
                        }
                    }.getOrElse {
                        it.message ?: if (action == "login") "登录失败" else "注册失败"
                    }
                    bilioBusy = false
                    if (bilioMsg == "登录成功" ||
                        bilioMsg?.contains("成功") == true) load()
                }
            }
            if (bilioPending != null) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 6.dp)) {
                    Text("确认把密码发送到未验证端点${if (bilioPending == "login") "登录" else "注册"}？",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f))
                    Button(enabled = !bilioBusy,
                        onClick = { runBilio(bilioPending!!) }) { Text("确认") }
                    OutlinedButton(enabled = !bilioBusy,
                        onClick = { bilioPending = null },
                        modifier = Modifier.padding(start = 8.dp)) { Text("取消") }
                }
            }
            Row(Modifier.padding(top = 6.dp)) {
                // 在途禁用全部按钮（P3-3），防重复提交
                Button(enabled = !bilioBusy,
                    onClick = { bilioPending = "login" }) {
                    Text(if (bilioBusy) "处理中…" else "登录")
                }
                OutlinedButton(enabled = !bilioBusy,
                    onClick = { bilioPending = "register" },
                    modifier = Modifier.padding(start = 8.dp)) { Text("注册") }
                OutlinedButton(enabled = !bilioBusy, onClick = { load() },
                    modifier = Modifier.padding(start = 8.dp)) {
                    Text("游客重试")
                }
            }
            bilioMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp)) }
        }
    }
}

// 主内容区：骨架/空态/错误与三 tab 列表分发（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun ColumnScope.HomeMainContent(
    context: Context,
    adultModeState: MutableState<Boolean>,
    bootstrapState: MutableState<HomeBootstrap?>,
    adapterState: MutableState<SourceAdapter?>,
    itemsState: MutableState<List<Item>>,
    loadingState: MutableState<Boolean>,
    errorState: MutableState<String?>,
    listKeywordState: MutableState<String>,
    categoryState: MutableState<Category?>,
    pageState: MutableState<Int>,
    hasMoreState: MutableState<Boolean>,
    favoritesState: MutableState<List<Favorite>>,
    showAddSourceState: MutableState<Boolean>,
    showChallengeState: MutableState<Boolean>,
    tabState: MutableState<HomeTab>,
    drawerClosedAtState: MutableState<Long>,
    lastRowActionAtState: MutableState<Long>,
    loadErrorMoreState: MutableState<Boolean>,
    adapters: List<SourceAdapter>,
    visibleAdapters: List<SourceAdapter>,
    history: List<HistoryEntity>,
    scope: CoroutineScope,
    favoritesScroll: ScrollState,
    bookshelfScroll: ScrollState,
    bookshelfTickState: MutableState<Int>,
    discoverGridStates: MutableMap<String, LazyGridState>,
    workCountsState: MutableState<Map<String, Int>>,
    isAdultId: (String) -> Boolean,
    isAdultFavorite: (Favorite) -> Boolean,
    onOpen: (SourceAdapter, Item) -> Unit,
    loadFn: (Boolean, Boolean) -> Unit,
) {
    var adultMode by adultModeState
    var bootstrap by bootstrapState
    var adapter by adapterState
    var items by itemsState
    var loading by loadingState
    var error by errorState
    var listKeyword by listKeywordState
    var category by categoryState
    var page by pageState
    var hasMore by hasMoreState
    var favorites by favoritesState
    var showAddSource by showAddSourceState
    var showChallenge by showChallengeState
    var tab by tabState
    var drawerClosedAt by drawerClosedAtState
    var lastRowActionAt by lastRowActionAtState
    var loadErrorMore by loadErrorMoreState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    when {
        tab == HomeTab.MINE -> Unit
        // 预载中只出骨架，不渲染源名（fail-closed，M 批 #14）
        bootstrap == null -> SkeletonGrid()
        tab == HomeTab.DISCOVER && visibleAdapters.isEmpty() ->
            Column(Modifier.padding(top = 24.dp)) {
                Text("当前模式暂无可用源")
                Text("可到「我的」添加源或导入订阅；源被分组到另一模式时，"
                    + "在成人模式的模式切换页修正分组",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp))
                Button(onClick = { tab = HomeTab.MINE; showAddSource = true },
                    modifier = Modifier.padding(top = 12.dp)) { Text("添加源") }
            }
        tab == HomeTab.DISCOVER && loading && items.isEmpty() -> SkeletonGrid()
        tab == HomeTab.DISCOVER && error != null && items.isEmpty() ->
            Column(Modifier.padding(top = 24.dp)) {
                Text("加载失败：$error")
                Row(Modifier.padding(top = 8.dp)) {
                    Button(onClick = { load() }) { Text("重试") }
                    // 验证码/挑战手动验证（M 批 #17）：403/验证类错误给入口
                    if (adapter?.looksLikeChallenge(
                            IllegalStateException(error)) == true) {
                        OutlinedButton(onClick = { showChallenge = true },
                            modifier = Modifier.padding(start = 8.dp)) {
                            Text("手动验证")
                        }
                    }
                }
            }
        tab == HomeTab.DISCOVER && items.isEmpty() ->
            Column(Modifier.padding(top = 24.dp)) {
                Text("「${adapter?.manifest?.name ?: "当前源"}」暂无内容")
                Text("换个分类或切换其他源试试",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp))
                Button(onClick = { load() }, modifier = Modifier.padding(top = 12.dp)) { Text("重新加载") }
            }
        tab == HomeTab.FAVORITES -> HomeFavoritesList(
            context = context,
            adultModeState = adultModeState,
            listKeywordState = listKeywordState,
            favoritesState = favoritesState,
            lastRowActionAtState = lastRowActionAtState,
            adapters = adapters,
            favoritesScroll = favoritesScroll,
            isAdultFavorite = isAdultFavorite,
            onOpen = onOpen,
        )
        tab == HomeTab.BOOKSHELF -> HomeBookshelfList(
            context = context,
            adultModeState = adultModeState,
            listKeywordState = listKeywordState,
            favoritesState = favoritesState,
            bookshelfTickState = bookshelfTickState,
            lastRowActionAtState = lastRowActionAtState,
            adapters = adapters,
            scope = scope,
            bookshelfScroll = bookshelfScroll,
            isAdultId = isAdultId,
            isAdultFavorite = isAdultFavorite,
            onOpen = onOpen,
        )
        else -> HomeDiscoverList(
            adapterState = adapterState,
            itemsState = itemsState,
            loadingState = loadingState,
            errorState = errorState,
            categoryState = categoryState,
            pageState = pageState,
            hasMoreState = hasMoreState,
            drawerClosedAtState = drawerClosedAtState,
            loadErrorMoreState = loadErrorMoreState,
            discoverGridStates = discoverGridStates,
            workCountsState = workCountsState,
            onOpen = onOpen,
            loadFn = loadFn,
        )
    }
}

// 底部胶囊导航（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun BoxScope.HomeBottomNav(
    adultModeState: MutableState<Boolean>,
    favoritesState: MutableState<List<Favorite>>,
    tabState: MutableState<HomeTab>,
    isAdultFavorite: (Favorite) -> Boolean,
) {
    var adultMode by adultModeState
    var favorites by favoritesState
    var tab by tabState
    // 底部胶囊按设计稿 01 屏：浮层覆盖内容（卡片延伸到胶囊下并透出）、
    // 高 54、左右 inset 34、bottom 14、深色 34% 半透明玻璃（两主题一致），
    // 选中只金色图标+文字、无实色底片
    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
        // 大屏兜底（批次B）：胶囊最大宽 520 居中，不横贯平板
        .widthIn(max = 520.dp)
        .navigationBarsPadding().displayCutoutPadding()
        .padding(horizontal = 34.dp).padding(bottom = 14.dp)) {
        val hasUpdate = favorites.any { isAdultFavorite(it) == adultMode &&
            it.latest > it.total && it.total > 0 }
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().height(54.dp)
                .shadow(10.dp, RoundedCornerShape(999.dp), clip = false)
                .glassSurface(RoundedCornerShape(999.dp),
                    container = Color(0xFF0C0C10).copy(alpha = 0.34f),
                    borderColor = Color.White.copy(alpha = 0.14f),
                    backdrop = true) // 静态面真模糊（批次E）
                .padding(horizontal = 5.dp, vertical = 5.dp)) {
            @Composable
            fun androidx.compose.foundation.layout.RowScope.navItem(target: HomeTab, icon: androidx.compose.ui.graphics.vector.ImageVector,
                label: String, badge: Boolean = false) {
                val selected = tab == target
                val fg = if (selected) Color(0xFFE8B34B) else Color(0xFFE8E8EE)
                Column(horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.weight(1f).fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(interactionSource = remember {
                            androidx.compose.foundation.interaction.MutableInteractionSource()
                        }, indication = null) { tab = target }) {
                    Box {
                        Icon(icon, contentDescription = label, tint = fg,
                            modifier = Modifier.size(20.dp))
                        if (badge) Box(Modifier.size(8.dp).align(Alignment.TopEnd)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(Color(0xFFFF5A5A)))
                    }
                    Text(label, fontSize = 10.sp, lineHeight = 13.sp, color = fg,
                        fontWeight = if (selected)
                            androidx.compose.ui.text.font.FontWeight.Bold
                            else androidx.compose.ui.text.font.FontWeight.Normal,
                        style = androidx.compose.ui.text.TextStyle(shadow =
                            androidx.compose.ui.graphics.Shadow(
                                Color.Black.copy(alpha = 0.55f),
                                Offset(0f, 1f), 6f)))
                }
            }
            navItem(HomeTab.DISCOVER, YueIcons.Explore, "发现")
            navItem(HomeTab.FAVORITES, YueIcons.Movie, "追剧", badge = hasUpdate)
            navItem(HomeTab.BOOKSHELF, YueIcons.Bookmark, "书架")
            navItem(HomeTab.MINE, YueIcons.AccountCircle, "我的")
        }
    }
}

// 分类选择 sheet（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeCategoryPicker(
    backState: androidx.compose.runtime.State<PredictiveBackState>,
    adultModeState: MutableState<Boolean>,
    adapterState: MutableState<SourceAdapter?>,
    categoriesState: MutableState<List<Category>>,
    categoryState: MutableState<Category?>,
    showCategoryPickerState: MutableState<Boolean>,
    loadFn: (Boolean, Boolean) -> Unit,
) {
    var adultMode by adultModeState
    var adapter by adapterState
    var categories by categoriesState
    var category by categoryState
    var showCategoryPicker by showCategoryPickerState
    fun load(search: Boolean = false, more: Boolean = false) = loadFn(search, more)
    // 小号分类选择界面：类似源抽屉但更矮（55% 高），三列网格一次看全，
    // 点分类直接切换并关闭；普通模式同样过滤成人分类名
    val pickerCategories = (if (adultMode) categories
        else categories.filter { !autoDetectAdult(it.name) })
        .filter { adapter?.manifest?.has(Capability.RANKINGS) == true ||
            !it.isRankingLike() }
        .dedupedCategories()
    val pickerDark = MaterialTheme.colorScheme.background.luminance() <= 0.5f
    Box(Modifier.fillMaxSize()
        .predictiveBackScrim(backState, maxAlpha = 0.45f)
        .clickable { showCategoryPicker = false }) {
        Surface(modifier = Modifier.align(Alignment.BottomCenter)
            .predictiveBackSheet(backState)
            .navigationBarsPadding()
            .padding(start = 14.dp, end = 14.dp, bottom = 76.dp)
            .fillMaxWidth().yueSheetWidth().fillMaxHeight(0.55f)
            .shadow(24.dp, RoundedCornerShape(26.dp), clip = false)
            .glassSurface(RoundedCornerShape(26.dp),
                container = if (pickerDark) Color(0xFF22232E).copy(alpha = 0.88f)
                    else Color(0xFFFBF8F1).copy(alpha = 0.92f),
                borderColor = if (pickerDark) Color.White.copy(alpha = 0.2f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                backdrop = true) // 静态面真模糊（批次E）
            .clickable(interactionSource = remember {
                androidx.compose.foundation.interaction.MutableInteractionSource()
            }, indication = null) {},
            color = Color.Transparent,
            shape = RoundedCornerShape(26.dp)) {
            Column(Modifier.displayCutoutPadding()
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp)) {
                Box(Modifier.align(Alignment.CenterHorizontally)
                    .size(width = 42.dp, height = 5.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.onSurface
                        .copy(alpha = 0.35f)))
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 12.dp, bottom = 10.dp)) {
                    Text("选择分类（${pickerCategories.size}）",
                        fontSize = 17.sp, lineHeight = 22.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    Text(adapter?.manifest?.name ?: "",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // 大屏增列（批次B）：手机仍 3 列，平板按 96dp 列宽增列
                LazyVerticalGrid(columns = GridCells.Adaptive(96.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 4.dp),
                    modifier = Modifier.weight(1f)) {
                    item {
                        val selected = category == null
                        Box(contentAlignment = Alignment.Center,
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected)
                                    MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface
                                        .copy(alpha = 0.07f))
                                .border(1.dp, if (selected) Color.Transparent
                                    else MaterialTheme.colorScheme.outline
                                        .copy(alpha = 0.35f),
                                    RoundedCornerShape(14.dp))
                                .clickable {
                                    showCategoryPicker = false
                                    if (category != null) { category = null; load() }
                                }
                                .padding(horizontal = 8.dp)) {
                            Text("全部", fontSize = 14.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (selected)
                                    MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (selected)
                                    androidx.compose.ui.text.font.FontWeight.Bold
                                    else androidx.compose.ui.text.font.FontWeight.Normal)
                        }
                    }
                    items(pickerCategories, key = { it.id }) { c ->
                        val selected = category == c
                        Box(contentAlignment = Alignment.Center,
                            modifier = Modifier.fillMaxWidth().height(44.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected)
                                    MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface
                                        .copy(alpha = 0.07f))
                                .border(1.dp, if (selected) Color.Transparent
                                    else MaterialTheme.colorScheme.outline
                                        .copy(alpha = 0.35f),
                                    RoundedCornerShape(14.dp))
                                .clickable {
                                    showCategoryPicker = false
                                    if (category != c) category = c
                                }
                                .padding(horizontal = 8.dp)) {
                            Text(c.name, fontSize = 14.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (selected)
                                    MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (selected)
                                    androidx.compose.ui.text.font.FontWeight.Bold
                                    else androidx.compose.ui.text.font.FontWeight.Normal)
                        }
                    }
                }
            }
        }
    }
}

// 源抽屉 sheet（自 HomeScreen 拆分，正文原样搬移）
@Composable
internal fun HomeSourceDrawer(
    backState: androidx.compose.runtime.State<PredictiveBackState>,
    context: Context,
    adapterState: MutableState<SourceAdapter?>,
    showSubsState: MutableState<Boolean>,
    customSubUrlState: MutableState<String>,
    showAddSourceState: MutableState<Boolean>,
    tabState: MutableState<HomeTab>,
    showSourceDrawerState: MutableState<Boolean>,
    sourceQueryState: MutableState<String>,
    recentSourceIdsState: MutableState<List<String>>,
    drawerClosedAtState: MutableState<Long>,
    visibleAdapters: List<SourceAdapter>,
    isAdultSource: (SourceAdapter) -> Boolean,
    selectSource: (SourceAdapter) -> Unit,
) {
    var adapter by adapterState
    var showSubs by showSubsState
    var customSubUrl by customSubUrlState
    var showAddSource by showAddSourceState
    var tab by tabState
    var showSourceDrawer by showSourceDrawerState
    var sourceQuery by sourceQueryState
    var recentSourceIds by recentSourceIdsState
    var drawerClosedAt by drawerClosedAtState
    fun groupOf(a: SourceAdapter): String = when {
        isAdultSource(a) -> "成人站"
        a.manifest.id.startsWith("tvbox-") -> "TVBox 订阅站"
        a.manifest.id.startsWith("custom-") -> "手动源"
        else -> "内置源"
    }
    val filtered = visibleAdapters.filter { titleMatches(it.manifest.name, sourceQuery) }
    // 组内按健康降权排序（P2-25）：冷却源沉底，手动选择不受限
    val drawerHealth = Diagnostics.healthSnapshot()
    val drawerNow = System.currentTimeMillis()
    val groups = listOf("内置源", "成人站", "TVBox 订阅站", "手动源")
        .map { g -> g to filtered.filter { groupOf(it) == g }
            .sortedBySourceHealth(drawerHealth, drawerNow) { it.manifest.id } }
        .filter { it.second.isNotEmpty() }
    var expanded by remember { mutableStateOf(groups.map { it.first }.toSet()) }
    // 紧凑浮动玻璃 sheet：inset 10、bottom 12、高 88%（原 bottom 76 悬于
    // 胶囊之上 + 高 72%，一屏只露 3~5 个源；抽屉为模态、胶囊本就被遮罩
    // 挡住不可点，回收这段高度给列表）、圆角 30、深色 93%/浅色 96%
    // 近实底（不要太透，用户此前要求）、白 20% 描边 + 投影 + 抓手；
    // 遮罩黑 55%。底部只垫导航栏：键盘避让靠 adjustResize 缩小窗口，
    // 再叠 ime inset 会双算、sheet 被顶到键盘上方留大片空白
    val sheetDark = MaterialTheme.colorScheme.background.luminance() <= 0.5f
    Box(Modifier.fillMaxSize()
        .predictiveBackScrim(backState)
        .clickable { showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis() }) {
        Surface(modifier = Modifier.align(Alignment.BottomCenter)
            .avoidImeOverlap() // 批次G：搜源框键盘避让（Android 9 adjustResize 失效）
            .predictiveBackSheet(backState)
            .windowInsetsPadding(
                WindowInsets.navigationBars)
            .padding(start = 10.dp, end = 10.dp, bottom = 12.dp)
            .fillMaxWidth().yueSheetWidth().fillMaxHeight(0.88f)
            .shadow(24.dp, RoundedCornerShape(30.dp), clip = false)
            .glassSurface(RoundedCornerShape(30.dp),
                container = if (sheetDark) Color(0xFF22232E).copy(alpha = 0.93f)
                    else Color(0xFFFBF8F1).copy(alpha = 0.96f),
                borderColor = if (sheetDark) Color.White.copy(alpha = 0.2f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                backdrop = true) // 静态面真模糊（批次E）
            .clickable(interactionSource = remember {
                androidx.compose.foundation.interaction.MutableInteractionSource()
            }, indication = null) {},
            color = Color.Transparent,
            shape = RoundedCornerShape(30.dp)) {
            Column(Modifier.displayCutoutPadding()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 12.dp)) {
                // 抓手 42x5（设计稿）
                Box(Modifier.align(Alignment.CenterHorizontally)
                    .size(width = 42.dp, height = 5.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.onSurface
                        .copy(alpha = 0.35f)))
                Box(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("选择源（${visibleAdapters.size}）",
                        fontSize = 16.sp, lineHeight = 20.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.size(28.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface
                                .copy(alpha = 0.08f))
                            .border(1.dp, MaterialTheme.colorScheme.onSurface
                                .copy(alpha = 0.14f),
                                androidx.compose.foundation.shape.CircleShape)
                            .clickable { showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis() }) {
                        Icon(YueIcons.Close, contentDescription = "关闭",
                            modifier = Modifier.size(16.dp))
                    }
                }
                GlassTextField(sourceQuery, { sourceQuery = it },
                    placeholder = { Text("搜索站源，支持拼音首字母") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    imeAction = ImeAction.Search)
                val recent = recentSourceIds.mapNotNull { id ->
                    visibleAdapters.firstOrNull { it.manifest.id == id } }
                if (recent.isNotEmpty() && sourceQuery.isBlank()) {
                    // 「最近」标签与 chips 同行（原标签独占一行 ~38dp，
                    // 等于少露一排源）
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 8.dp)) {
                        item(key = "recent-label") {
                            Text("最近", fontSize = 12.sp, lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme
                                    .onSurfaceVariant,
                                modifier = Modifier.padding(start = 2.dp,
                                    end = 2.dp))
                        }
                        items(recent, key = { it.manifest.id }) { a ->
                            YueChip(selected = a == adapter,
                                onClick = { selectSource(a); showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis(); drawerClosedAt = System.currentTimeMillis() },
                                label = { Text(a.manifest.name,
                                    fontSize = 13.sp) })
                        }
                    }
                }
                // 双列密排（原单列行高 44+8 间距）：卡高 34、间距 6，
                // 一屏可见源数数倍于单列，下翻次数大减；组头跨两列
                // 大屏增列（批次B）：手机仍 2 列，sheet 限宽 640 内增列
                LazyVerticalGrid(columns = GridCells.Adaptive(150.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 2.dp),
                    modifier = Modifier.weight(1f)) {
                    groups.forEach { (g, list) ->
                        item(span = { GridItemSpan(maxLineSpan) },
                            key = "h-$g") {
                            Row(verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        expanded = if (g in expanded) expanded - g else expanded + g
                                    }.padding(top = 8.dp, bottom = 2.dp,
                                        start = 2.dp, end = 2.dp)) {
                                Text("$g（${list.size}）", fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f))
                                Icon(if (g in expanded) YueIcons.ExpandLess else YueIcons.ExpandMore,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp))
                            }
                        }
                        if (g in expanded || sourceQuery.isNotBlank()) {
                            items(list, key = { it.manifest.id }) { a ->
                                val rowSelected = a == adapter
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (rowSelected)
                                            Color(0xFFE8B34B).copy(alpha = 0.13f)
                                            else MaterialTheme.colorScheme.onSurface
                                                .copy(alpha = 0.07f))
                                        .border(1.dp, if (rowSelected)
                                            Color(0xFFE8B34B).copy(alpha = 0.65f)
                                            else MaterialTheme.colorScheme.onSurface
                                                .copy(alpha = 0.1f),
                                            RoundedCornerShape(12.dp))
                                        .clickable { selectSource(a); showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis(); drawerClosedAt = System.currentTimeMillis() }
                                        .padding(vertical = 9.dp, horizontal = 10.dp)) {
                                    Box(Modifier.size(7.dp)
                                        .clip(androidx.compose.foundation.shape.CircleShape)
                                        .background(when (g) {
                                            "TVBox 订阅站" -> Color(0xFF4C8DFF)
                                            "手动源" -> Color(0xFF3FB96B)
                                            "成人站" -> Color(0xFFF2C94C)
                                            else -> Color(0xFFF2994A)
                                        }))
                                    Box(Modifier.width(6.dp))
                                    Text(a.manifest.name, fontSize = 13.sp,
                                        lineHeight = 16.sp,
                                        fontWeight = if (rowSelected)
                                            androidx.compose.ui.text.font
                                                .FontWeight.Bold
                                            else androidx.compose.ui.text.font
                                                .FontWeight.Normal,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (Capability.ARTICLE in a.manifest.capabilities)
                                        Icon(YueIcons.Article, contentDescription = "图文", modifier = Modifier.size(15.dp).padding(end = 4.dp))
                                    if (a.unwrap() is BilioAdapter) Icon(YueIcons.Login, contentDescription = "需登录", modifier = Modifier.size(15.dp).padding(end = 4.dp))
                                    // 健康徽标（P2-25）：冷却中显剩余分钟；
                                    // 未测显「未测」（原显组名，组头已有且
                                    // 双列下太占名宽）
                                    val h = drawerHealth[a.manifest.id]
                                    Text(when {
                                        h == null || h.isUnknown -> "未测"
                                        h.isCooling(drawerNow) ->
                                            "冷却 ${(h.cooldownLeftMs(drawerNow) + 59_999) / 60_000}分"
                                        else -> "健康 ${h.score(drawerNow)}"
                                    }, fontSize = 11.sp, lineHeight = 14.sp,
                                        maxLines = 1,
                                        color = if (h?.isCooling(drawerNow) == true)
                                            MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (rowSelected) Icon(YueIcons.Check,
                                        contentDescription = "当前源",
                                        tint = Color(0xFFE8B34B),
                                        modifier = Modifier.size(15.dp)
                                            .padding(start = 4.dp))
                                }
                            }
                        }
                    }
                }
                Row(Modifier.padding(top = 6.dp)) {
                    OutlinedButton(onClick = {
                        showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis(); tab = HomeTab.MINE; showAddSource = true
                    }, contentPadding = PaddingValues(
                        horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(38.dp)) {
                        Icon(YueIcons.AddCircle, contentDescription = null,
                            modifier = Modifier.size(16.dp).padding(end = 4.dp))
                        Text("添加源", fontSize = 14.sp)
                    }
                    OutlinedButton(onClick = {
                        showSourceDrawer = false; drawerClosedAt = System.currentTimeMillis(); tab = HomeTab.MINE; showSubs = true
                        customSubUrl = com.yueying.player.data.source.TvBoxImport.customUrl(context)
                    }, contentPadding = PaddingValues(
                        horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).padding(start = 8.dp)
                            .height(38.dp)) {
                        Icon(YueIcons.RssFeed, contentDescription = null,
                            modifier = Modifier.size(16.dp).padding(end = 4.dp))
                        Text("订阅管理", fontSize = 14.sp)
                    }
                }
            }
        }
    }
}
