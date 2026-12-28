package com.yueying.player

/**
 * 入口 Activity + PiP 状态 + 应用根组合 YueYingApp（导航/返回栈/主题）。
 * L批拆分（OPTIMIZATION_REVIEW #13）：页面与功能整段搬移到 ui/ 下
 * Navigation/YueTheme/PasscodeSecrets/CoverCard/LibraryStore/HomeScreen/
 * DetailScreen/ReaderScreen/PlayPage，逻辑与签名不变，顶层 private 放宽为 internal。
 * PipState/ThemeMode 保留根包：PlayerScreen 以 com.yueying.player.PipState 全限定引用。
 */

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.yueying.player.data.CrashLog
import com.yueying.player.data.PrivacySettings
import com.yueying.player.data.StartupGuard
import com.yueying.player.data.UpdateChecker
import com.yueying.player.data.UpdateInfo
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceRegistry
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Item
import com.yueying.player.ui.Perf
import com.yueying.player.ui.Diagnostics
import com.yueying.player.ui.SharedPlayer
import com.yueying.player.ui.DetailScreen
import com.yueying.player.ui.HomeScreen
import com.yueying.player.ui.Screen
import com.yueying.player.ui.YueDarkColors
import com.yueying.player.ui.YueLightColors
import com.yueying.player.ui.consumeAllTouches
import com.yueying.player.ui.predictiveBackPage
import com.yueying.player.ui.rememberPredictiveBack
import com.yueying.player.ui.yueBackground
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.yueying.player.data.safeString

object PipState {
    var playing by mutableStateOf(false)
    var inPip by mutableStateOf(false)
    var aspectNum = 16; var aspectDen = 9

    /** PiP 宽高比钳制到系统合法范围（约 0.418~2.39），防非法比例抛异常（P1-22） */
    fun aspectRatio(): android.util.Rational {
        val ratio = if (aspectDen > 0) aspectNum.toFloat() / aspectDen else 16f / 9f
        val clamped = ratio.coerceIn(0.42f, 2.39f)
        return android.util.Rational((clamped * 1000).toInt().coerceAtLeast(1), 1000)
    }
}


class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 前置初始化逐项防护：任一偏好/存储损坏只降级该项，
        // 绝不在 super.onCreate 前抛错把启动打崩（安全模式也救不了）
        runCatching { CrashLog.install(this) } // 崩溃落盘（M 批 #5），最先装
        runCatching { PrivacySettings.load(this) } // 隐私三件套持久项（M 批 #10）
        runCatching { com.yueying.player.data.net.DohSettings.load(this) }
        runCatching { com.yueying.player.data.ai.AiSettings.load(this) } // F4 端侧AI开关/能力门禁
        runCatching { Perf.onActivityCreate() } // 冷启动打点（P0-5）
        runCatching { Diagnostics.init(this) } // 源健康评分载入（P2-25，异步）
        super.onCreate(savedInstanceState)
        // 首帧绘制时刻：decorView 首个 preDraw 后自注销
        window.decorView.viewTreeObserver.addOnPreDrawListener(
            object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    window.decorView.viewTreeObserver
                        .removeOnPreDrawListener(this)
                    Perf.onFirstFrameDrawn()
                    return true
                }
            })
        // 冷启动窗口底色按主题偏好预设（P2-48）：浅色不再先闪深色窗口，
        // 跟随系统时按当前 uiMode；values/values-night 双主题资源作系统级兜底
        val prefMode = runCatching {
            getSharedPreferences("ui", 0).safeString("theme_mode", "DARK")
        }.getOrDefault("DARK")
        val systemDark = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val startDark = when (prefMode) {
            "LIGHT" -> false; "SYSTEM" -> systemDark; else -> true
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(
            if (startDark) 0xFF0B0C10.toInt() else 0xFFF1EFE9.toInt()))
        // 横屏挖孔：背景延伸进挖孔区，内容靠 safeDrawing/displayCutout padding 避让（P3-7）
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        enableEdgeToEdge() // 状态栏/导航栏透明，背景延伸到系统栏之下
        // 启动安全模式守卫（S 批）：加载外部源前同步落盘，上次加载期
        // 中断则本次只加载内置源，保证能进 App 删问题源（StartupGuard）
        StartupGuard.begin(this)
        setContent { YueYingApp() }
    }
    // 后台播放：按 Home 时播放中自动进画中画，不暂停播放器；PiP 失败则暂停防后台出声
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // auto-enter 已进 PiP 时不重复 enter，防返回 false 误暂停（P2-22）
        if (isInPictureInPictureMode) return
        if (PipState.playing && android.os.Build.VERSION.SDK_INT >= 26) {
            val entered = runCatching {
                // 带 RemoteAction/sourceRectHint/auto-enter 的统一参数（P2-22）
                enterPictureInPictureMode(SharedPlayer.pipParams(this))
            }.getOrDefault(false)
            if (!entered) SharedPlayer.pause() // P1-22
        }
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        PipState.inPip = isInPictureInPictureMode
    }
    // 退到后台且不在 PiP（PiP 点 X/被禁用/息屏/Home 未进 PiP）时暂停（P1-22；
    // 用户已否决前台服务/通知栏保活，故不做后台播放）
    override fun onStop() {
        super.onStop()
        // 正常退后台：本地源加载已完成则清启动守卫，之后进程被
        // 系统回收不误判为加载期崩溃（加载未完成时不清，见守卫）
        StartupGuard.clearOnNormalStop(this)
        if (!isInPictureInPictureMode) SharedPlayer.pause()
    }
}

// 主题三档：深色 / 浅色 / 跟随系统（设计稿 1.1 色板）
enum class ThemeMode { DARK, LIGHT, SYSTEM }

@Composable
fun YueYingApp() {
    val appContext = LocalContext.current
    var themeMode by remember {
        mutableStateOf(runCatching {
            ThemeMode.valueOf(appContext.getSharedPreferences("ui", 0)
                .safeString("theme_mode", ThemeMode.DARK.name)!!)
        }.getOrDefault(ThemeMode.DARK))
    }
    val dark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    // 状态栏图标明暗随主题，栏本身透明与背景融合
    val activity = appContext as? android.app.Activity
    // 防截屏（M 批 #10）：FLAG_SECURE 随开关即时生效
    val secureScreen = PrivacySettings.secureScreen
    SideEffect {
        activity?.window?.let { w ->
            if (secureScreen) w.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SECURE)
            else w.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    SideEffect {
        activity?.window?.let { w ->
            // edge-to-edge 复核（批次B）：栏色由 enableEdgeToEdge
            // 统一透明化，statusBarColor/navigationBarColor 在
            // targetSdk 35+ 已弃用且被忽略，不再逐帧设置；只保留
            // 图标明暗随应用主题（enableEdgeToEdge 默认按系统
            // 明暗，与应用内主题偏好可能不一致，故此处覆盖）。
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                w.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
            }
        }
    }
    MaterialTheme(colorScheme = if (dark) YueDarkColors else YueLightColors,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(12.dp), small = RoundedCornerShape(16.dp),
            medium = RoundedCornerShape(22.dp), large = RoundedCornerShape(28.dp),
            extraLarge = RoundedCornerShape(28.dp))) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Transparent) {
            val context = LocalContext.current
            var adapters by remember { mutableStateOf<List<SourceAdapter>>(emptyList()) } // IO 构建后填充（P2-43）
            // 合并 TVBox 时同 id 保留旧实例（判等按 id）：浏览/搜索中刷新不重置
            // 当前源的分类与列表，也不冲掉期间新增的手动源（P1-8）
            val adaptersRef = remember {
                java.util.concurrent.atomic.AtomicReference<List<SourceAdapter>>(emptyList()) }
            SideEffect { adaptersRef.set(adapters) }
            fun mergeTvBox(tvbox: List<SourceAdapter>) {
                val cur = adaptersRef.get().ifEmpty { adapters }
                val oldById = cur.filter { it.manifest.id.startsWith("tvbox-") }
                    .associateBy { it.manifest.id }
                adapters = cur.filter { !it.manifest.id.startsWith("tvbox-") } +
                    tvbox.map { oldById[it.manifest.id] ?: it }
            }
            // App 版本提示（P1-13）：无检查地址时完全静默；有新版本弹窗提示侧载，
            // 点「稍后」后同一版本不再自动弹窗（手动检查仍提示）
            var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
            LaunchedEffect(Unit) {
                // 无痕模式不自动检查更新（M 批 #10）
                if (!PrivacySettings.incognito) {
                    updateInfo = runCatchingCancellable {
                        UpdateChecker.checkAuto(context) }.getOrNull()
                }
            }
            updateInfo?.let { info ->
                AlertDialog(
                    onDismissRequest = { updateInfo = null },
                    title = { Text("发现新版本 v${info.versionName}") },
                    text = { Text(info.notes?.takeIf { it.isNotBlank() }
                        ?: "当前版本 v${AppVersion.NAME}，可下载新版 APK 覆盖安装（侧载）。") },
                    confirmButton = {
                        if (info.downloadUrl != null) {
                            Button(onClick = {
                                runCatching {
                                    context.startActivity(android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(info.downloadUrl)))
                                }
                                updateInfo = null
                            }) { Text("前往下载") }
                        }
                    },
                    dismissButton = {
                        OutlinedButton(onClick = {
                            UpdateChecker.dismiss(context, info.versionName)
                            updateInfo = null
                        }) { Text("稍后") }
                    })
            }
            // 启动安全模式（S 批）：上次加载外部源时中断，本次只加载
            // 内置源并横幅提示；用户删问题源后点「恢复全部源」重载
            var safeMode by remember { mutableStateOf(StartupGuard.safeMode) }
            var safeBannerDismissed by remember { mutableStateOf(false) }
            val appUiScope = rememberCoroutineScope()
            // 返回是否真正加载成功。失败/为空绝不清空已有源、绝不清守卫：
            // 旧逻辑把 adapters 置空后照样清守卫，坏外部源让每次启动都
            // 无源且永不进安全模式；横幅「恢复全部源」失败还把内置源丢掉。
            suspend fun loadAdapters(safe: Boolean): Boolean {
                // 注册表 IO 线程构建（P2-43）：assets/规则/TVBox/手动缓存不在首帧主线程
                val loaded = runCatchingCancellable {
                    SourceRegistry.adaptersAsync(context, safeMode = safe)
                }.getOrNull()
                if (loaded.isNullOrEmpty()) {
                    if (!safe) {
                        // 本进程内立即降级安全模式（不等下次启动）：
                        // 只加载内置源 + 横幅提示，问题源可在「我的」删
                        StartupGuard.enterSafeMode(context, "加载外部源失败")
                        safeMode = true; safeBannerDismissed = false
                        val builtin = runCatchingCancellable {
                            SourceRegistry.adaptersAsync(context, safeMode = true)
                        }.getOrNull()
                        if (!builtin.isNullOrEmpty()) {
                            adapters = builtin
                            // 内置源已成功加载 = 能进 App，守卫使命完成：
                            // 标记完成并延迟清除，下次启动自动重试正常
                            // 加载（真崩溃时守卫由那次启动重新武装）
                            StartupGuard.markLoadCompleted()
                            appUiScope.launch {
                                delay(StartupGuard.CLEAR_DELAY_MS)
                                StartupGuard.clearAfterStableLoad(context)
                            }
                        }
                    }
                    // 内置也加载不出来：保留已有 adapters（可能为空），
                    // 不清守卫，下次启动仍进安全模式重试
                    return false
                }
                adapters = loaded
                // 本地外部源加载成功 = 守卫危险窗口已过，先标记完成并
                // 独立延迟清守卫（正常退后台 onStop 也会立即清）。
                // 旧版清守卫排在 TVBox 网络刷新之后：刷新拉配置+逐站
                // 探测可达数分钟，期间退出/进程被回收必误报安全模式，
                // 且恢复全部源后重演，形成每次打开都提示的循环。
                StartupGuard.markLoadCompleted()
                appUiScope.launch {
                    delay(StartupGuard.CLEAR_DELAY_MS)
                    StartupGuard.clearAfterStableLoad(context)
                }
                if (!safe) {
                    // TVBox 订阅异步刷新：拉配置→探测→缓存，完成后并入
                    // 源 chips（不阻塞首屏、不在守卫窗口内，刷新中退出
                    // 不误报安全模式）
                    appUiScope.launch {
                        // current() 读偏好可能抛错（类型损坏），失败跳过
                        val sub = runCatching {
                            com.yueying.player.data.source.TvBoxImport.current(context)
                        }.getOrNull() ?: return@launch
                        val tvbox = runCatchingCancellable {
                            SourceRegistry.refreshTvBox(context, sub)
                        }.getOrDefault(emptyList())
                        // 刷新期间用户已切订阅：旧订阅结果丢弃，不覆盖新订阅
                        val stillCurrent = runCatching {
                            com.yueying.player.data.source.TvBoxImport
                                .current(context).url == sub.url
                        }.getOrDefault(false)
                        if (tvbox.isNotEmpty() && stillCurrent) mergeTvBox(tvbox)
                    }
                }
                return true
            }
            LaunchedEffect(Unit) { loadAdapters(safeMode) }
            var screen by remember { mutableStateOf<Screen>(Screen.Home) }
            // 显式返回栈 List<Screen>（P2-16/P3-4）：换源找回切到新详情时
            // 压入上一详情，详情返回先弹栈回上一详情，栈空才回首页；
            // Play 返回详情不入栈（同一详情常驻其下），切集/切流只替换栈顶播放页
            var backStack by remember { mutableStateOf<List<Screen>>(emptyList()) }
            fun detailBack() {
                SharedPlayer.pause() // 离开合一页先暂停，防后台出声
                val prev = backStack.lastOrNull()
                backStack = backStack.dropLast(1)
                screen = prev ?: Screen.Home
            }
            // 进程被杀/配置变更后恢复详情（P3-4）：Screen 含适配器实例不可
            // 直接 saveable，存描述符（源/条目/标题/封面/可见源/模式），
            // adapters 就绪后重建；播放页恢复为其详情（流地址已过期不直恢复）
            var savedScreen by rememberSaveable { mutableStateOf("") }
            SideEffect {
                // 恢复窗口期（adapters 未就绪、screen 尚为 Home）不清描述符，
                // 否则 SideEffect 先于恢复 effect 执行会把待恢复详情抹掉
                if (!(screen is Screen.Home && adapters.isEmpty() &&
                        savedScreen.isNotEmpty()))
                savedScreen = when (val sc = screen) {
                    Screen.Home -> ""
                    is Screen.DetailScreen -> listOf(sc.adapter.manifest.id,
                        sc.item.ref.rawId, sc.item.title, sc.item.coverUrl ?: "",
                        sc.visibleIds.joinToString(","), sc.adultMode.toString())
                        .joinToString("\u001F")
                    is Screen.Play -> savedScreen
                }
            }
            LaunchedEffect(adapters) {
                if (screen !is Screen.Home || savedScreen.isEmpty() ||
                    adapters.isEmpty()) return@LaunchedEffect
                val f = savedScreen.split("\u001F")
                if (f.size < 6) { savedScreen = ""; return@LaunchedEffect }
                // 成人模式详情不跨进程恢复（P0-3）：冷启动恒普通模式，
                // 恢复成人详情等于免口令泄漏，直接丢弃描述符
                if (f[5] == "true") { savedScreen = ""; return@LaunchedEffect }
                val a = adapters.firstOrNull { it.manifest.id == f[0] }
                if (a == null) { savedScreen = ""; return@LaunchedEffect }
                screen = Screen.DetailScreen(a,
                    Item(com.yueying.player.domain.model.ItemRef(f[0], f[1]),
                        f[2], f[3].ifEmpty { null }),
                    f[4].split(",").filter { it.isNotBlank() },
                    f[5] == "true")
            }
            // 回首页同步释放（SideEffect 在组合应用后立即执行），不用异步
            // LaunchedEffect，快速导航不漏释放/不后台出声（P2-19）
            SideEffect {
                if (screen is Screen.Home) SharedPlayer.release()
            }
            // 首页常驻组合：进详情只覆盖不销毁，返回保留选中源/列表/滚动位置
            Box(modifier = Modifier.fillMaxSize().yueBackground()) {
            // 右上影院金光晕，延伸到状态栏之下
            Box(Modifier.size(300.dp).offset(x = 90.dp, y = (-110).dp)
                .background(Brush.radialGradient(listOf(
                    MaterialTheme.colorScheme.primary.copy(alpha = if (dark) 0.32f else 0.22f),
                    Color.Transparent)), androidx.compose.foundation.shape.CircleShape))

            // 被覆盖时首页语义清空，TalkBack 不读下层（P1-26）
            Box(modifier = if (screen is Screen.Home) Modifier
                else Modifier.clearAndSetSemantics {}) {
            HomeScreen(adapters, themeMode,
                onThemeMode = { m ->
                    themeMode = m
                    appContext.getSharedPreferences("ui", 0).edit()
                        .putString("theme_mode", m.name).apply()
                },
                onTvBoxChanged = { tvbox -> mergeTvBox(tvbox) },
                onAdaptersChanged = { adapters = it },
                active = screen is Screen.Home) { adapter, item, visibleIds, adultMode ->
                backStack = emptyList() // 从首页新开详情，返回栈重置
                screen = Screen.DetailScreen(adapter, item, visibleIds, adultMode)
            }
            }
            // 安全模式横幅（S 批）：说明跳过了什么 + 一键恢复全部源
            if (safeMode && screen is Screen.Home && !safeBannerDismissed) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter)
                        .fillMaxWidth().padding(horizontal = 14.dp, vertical = 48.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text("安全模式", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "上次启动在「${StartupGuard.interruptedStage ?: "加载外部源"}」时中断，" +
                                "本次已跳过订阅/手动/导入源与热更新规则，只显示内置源。" +
                                "可在「我的」删除问题源后恢复。",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp))
                        Row(Modifier.padding(top = 8.dp)) {
                            Button(onClick = {
                                StartupGuard.exitSafeMode(context)
                                safeMode = false
                                appUiScope.launch { loadAdapters(safe = false) }
                            }) { Text("恢复全部源") }
                            OutlinedButton(
                                onClick = { safeBannerDismissed = true },
                                modifier = Modifier.padding(start = 8.dp),
                            ) { Text("知道了") }
                        }
                    }
                }
            }
            // 详情/播放合一页：播放器内嵌详情顶部，不再有独立播放页
            (screen as? Screen.DetailScreen)?.let { ds ->
                // 详情 predictive back（批次B）：跟手横移+缩小
                // 露出首页，取消回弹、提交才 detailBack。注册
                // 位置同旧 BackHandler：播放器横屏/阅读器浮层
                // 的 handler 注册更晚、enabled 时优先于它。
                val detailBackState =
                    rememberPredictiveBack(
                        enabled = true) { detailBack() }
                Surface(modifier = Modifier.fillMaxSize()
                    .predictiveBackPage(detailBackState)
                    .consumeAllTouches(),
                    color = Color.Transparent) {
                    DetailScreen(adapters.filter { it.manifest.id in ds.visibleIds },
                        ds.adapter, ds.item, ds.adultMode,
                        onBack = { detailBack() },
                        onSwitch = { a, i ->
                            backStack = backStack + ds // 换源：上一详情入栈（P2-16）
                            screen = Screen.DetailScreen(a, i, ds.visibleIds, ds.adultMode)
                        })
                }
            }
            }
        }
    }
}
