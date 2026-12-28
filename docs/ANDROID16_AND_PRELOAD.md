# Android 16 适配 + DefaultPreloadManager 预缓存（批次B第二部分）

代码层改动，未编译、未推送。依赖/compileSdk/targetSdk 升级见批次B第一部分
（Media3 1.11.2、targetSdk 36）。

## 1. Predictive back 全链路

- Manifest 显式 `android:enableOnBackInvokedCallback="true"`：targetSdk 36
  起 predictive back 默认开且 `onBackPressed`/`KEYCODE_BACK` 不再派发
  （全仓本无这两处）；显式开启使 Android 13–15 与 16 行为一致。
- 新增 `ui/PredictiveBack.kt`：`rememberPredictiveBack(enabled, onBack)`
  基于 `PredictiveBackHandler`（activity-compose 1.8+，当前 1.9.3），
  progress 只在 graphicsLayer/drawBehind 读，不触发整页重组；取消时
  动画回弹并重抛 CancellationException，提交才关闭。
- 已接入（注册位置/enabled 条件与旧 BackHandler 一致，优先级不变）：
  详情返回（横移+缩小露首页）、播放器全屏退出、源抽屉、订阅抽屉、
  分类 sheet、模式切换 sheet、订阅备注层（旧行为返回关整个抽屉，
  现先关备注层）、阅读器目录抽屉/设置面板、「我的」子页、搜索页。
- 首页 tab 间返回仍用 BackHandler（无浮层可预览，内容直接切换）；
  首页根层不拦截，系统 back-to-home 预览正常。
- Dialog（更新提示/验证/阅读器）与 DropdownMenu 由系统/Compose
  自行处理返回，未改。

## 2. Edge-to-edge 复核

- 已有：`enableEdgeToEdge()`、无 `windowOptOutEdgeToEdgeEnforcement`
  （targetSdk 36 在 Android 16 上该 opt-out 已失效）、主题栏透明、
  `yueSafePadding`（systemBars+displayCutout，不含 IME，键盘靠
  adjustResize，勿叠 imePadding 双算）。
- 本批修正：删除 MainActivity/阅读器 Dialog 里 targetSdk 35+ 已弃用
  且被忽略的 `statusBarColor`/`navigationBarColor` 设置，只保留图标
  明暗随主题；播放器全屏控制层（标题/右上胶囊/底部控制）补
  systemBars+displayCutout insets（内嵌时不垫，防错位）。

## 3. 大屏方向锁布局兜底

Android 16 起 sw>=600dp 忽略 orientation/resizability/aspect 限制，
未做 opt-out（不声明 `PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY`）。

- 播放器全屏在大屏降级为窗口内沉浸：不请求横屏锁（请求也被忽略，
  且折叠屏合上会残留），只藏系统栏+舞台占满窗口高、letterbox；
  舞台高度改按实测宽计算（正文限宽后屏宽估算会高估）。
- 内容列最大宽 960dp 居中（首页/详情/「我的」子页/搜索/阅读正文），
  背景仍全屏；sheet 最大宽 640dp 居中；底部胶囊最大宽 520dp；
  阅读器目录抽屉限 420dp、设置面板限 480dp。
- 网格改自适应列宽：封面 Adaptive(104dp)、分类 Adaptive(96dp)、
  源/订阅卡 Adaptive(150dp)——手机列数与改动前一致，大屏增列。
- 工具在 `ui/AdaptiveLayout.kt`（`isLargeScreen` 以
  smallestScreenWidthDp>=600 判定，与系统门槛一致）。

## 4. DefaultPreloadManager 预缓存

API 存在性已核 Media3 1.11 官方 API 参考与发布说明：

| API | 结论 |
|---|---|
| `DefaultPreloadManager.Builder(Context, TargetPreloadStatusControl)` | 1.11 存在 |
| `Builder.setCache(Cache?)` / `setDataSourceFactory(DataSource.Factory)` | 1.10 新增，1.11 存在；返回 specifiedRangeCached 时 cache 必须非空 |
| `Builder.setMediaSourceFactorySupplier(...)` | 1.11 存在；旧 `setMediaSourceFactory` 已弃用，未用 |
| `Builder.setLoadControl(...)` / `build()` | 1.11 存在 |
| `PreloadStatus.specifiedRangeCached(durationMs)` | 1.10 新增磁盘预缓存，1.11 存在 |
| `PreloadStatus.PRELOAD_STATUS_SOURCE_PREPARED` | 1.11 存在 |
| `add(MediaItem, ranking)` / `setCurrentPlayingIndex` / `invalidate` / `release` / `addListener` | 1.11 存在 |
| `DefaultLoadControl.Builder.setPlayerTargetBufferBytes("preload", bytes)` | 1.10 新增，1.11 存在 |
| 全部为 `@UnstableApi` | 升级 Media3 时复核签名 |

接入（`ui/NextEpisodePreloader.kt` + `data/PreloadPolicy.kt` 纯策略，
单测 `PreloadPolicyTest`）：

- 第一重地址预解析不变（PrefetchGate 门控 + resolveOutcome，切集
  复用/过期判定不变）；完整档顺带串行预解析 N+2（只用于预缓存，
  切集仍按过期规则复核）。
- N+1：`specifiedRangeCached(3000)` 磁盘预缓存前 3 秒；
  N+2：`specifiedRangeCached(1000)` 清单+首片（HLS 落盘覆盖首个
  分片+key/init）；临近片尾档 N+1 只 `SOURCE_PREPARED` 预备清单。
- 计量网络降级：PrefetchGate 计量时直接放弃预取（既有纪律）；
  预解析后切计量时策略降为 N+1 只预备清单、N+2 不做。
- 与手写预载不冲突：管理器为主路径，建不起来（缓存初始化失败/
  构建异常）才回退 `MediaCache.preload` CacheWriter；同一时刻只
  跑一条。`MediaCache.cancelPreload/isPreloaded/cancelPreloadIfTarget`
  已统一覆盖两条路径，调用方无感。
- 写同一 SimpleCache 单例，播放直接命中；不取回预载 MediaSource、
  不用 buildExoPlayer（SharedPlayer 复用/恢复/每集 headers 语义
  不动，磁盘共享已拿到预缓存收益）。自定义
  MediaSourceFactorySupplier 保住「清单直连不进缓存、分片进缓存」。
- headers 在 build 时定死：管理器按当前集会话重建、取 N+1 的
  headers；N+2 headers 不同则不加入，防串集。
- 预载内存封顶 32MB；失败只记诊断状态、不回退重下、不影响播放；
  DASH 依赖未就绪时跳过（批次B已声明 dash 构件，进包后自动放行）。

## 真机回归清单（编译后）

1. Android 16：各抽屉/sheet/详情边缘滑动跟手、松手取消回弹、
   提交关闭；全屏返回先退全屏；三键导航返回行为不变。
2. 平板/折叠屏展开：首页/详情居中限宽、网格增列、sheet 不横贯、
   全屏不锁方向且控制层不被挖孔/手势条遮挡；折叠合上恢复手机布局。
3. 预缓存：非计量播放中诊断页看「预缓存下一集前 3 秒 + 再下一集
   清单/首片」→完成；切下一集首帧与 Perf 预载命中；计量网络无
   分片下载；临近片尾只预备清单；切集/回首页后无后台下载残留。
