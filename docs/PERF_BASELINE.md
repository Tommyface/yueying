# 性能基线与采集方法（批次A）

打点实现：`ui/Perf.kt`（内存统计，进程重启清零，不落盘不上报）。
本文是基线表 + 采集口径；**基线值一栏全部待真机采集**，没有实测
不填数。预算中立项 §7 的四项为既有口径，切源/详情两项为批次A
暂定，采集后按实测中位数校准（改 `Perf.BUDGET_*` 并在此注明）。

## 指标清单（现状）

| 指标 | 口径（起→止） | 打点落点 | 诊断页可见 | 预算 |
|---|---|---|---|---|
| 冷启动 | 进程创建→首帧绘制（另记 onCreate→首帧） | `MainActivity` + `Perf.onActivityCreate/onFirstFrameDrawn` | 是（性能组首行） | 1500ms（§7） |
| 点集首帧（点播/自动起播） | 点集/自动起播触发→首帧渲染，含取流 resolve；拆取流段与 acquire→首帧段 | `DetailScreen.playEpisode` `markIntent` + `PlayerScreen` acquire/首帧 | 是（起播命中/未命中聚合 + 最近会话） | 命中 1000 / 未命中 3000ms（§7） |
| 切集首帧（切下一集/自动连播/合一页选集） | 触发→首帧渲染，含预取判定与取流 | `PlayPage.goNext`（手动/自动分标签）、`DetailScreen.playEpisode`（已在播时标「切集」） | 是（切下一集聚合含三标签 + 最近会话） | 预取命中 500ms（§7）；未命中暂按起播未命中 3000 |
| 切线路/切流/恢复首帧 | 触发→首帧渲染 | `PlayPage.switchLine/switchStream`、恢复三分支（备用流/备用线路/重新取址，批次A 补齐重新取址） | 是（最近会话） | 无单独预算，看最近会话 |
| 缓冲/再缓冲 | STATE_BUFFERING 进入→退出计次与时长，READY 后单记再缓冲 | `PlayerScreen` → `Perf.onPlaybackState` | 是（最近会话） | 无预算，趋势观察 |
| 详情加载 | 进详情（首次组合）→detail 首次就绪（快照秒开按快照就绪计） | `DetailScreen` → `Perf.recordEvent("详情加载")` | 事件环已备，展示行待补（见下） | 3000ms（暂定） |
| 换源搜索 | 点「搜索其他源」/自动找回触发→候选返回 | `DetailScreen.CrossSourcePanel` → `recordEvent("换源搜索")` | 同上 | 无预算（跨多源网络耗时，只看趋势） |
| 切源（详情换源找回） | 点候选（或自动切换）→新源详情就绪 | `markSourceSwitch` → 新详情就绪 `onSourceContentReady` | 同上 | 3000ms（暂定） |
| 切源（首页选源） | 点选源→首页首屏内容就绪 | API 已备（`markSourceSwitch/onSourceContentReady`），**首页 hook 待接入** | 否（待接入） | 3000ms（暂定） |
| 逐源请求耗时 | 每次源调用（列表/详情/取流）耗时与成败 | `Diagnostics.sourceCall` | 是（逐源状态） | 源级预算 deadline 20s（分类 10s） |

### 待接入（HomeScreen 归属批次，本批未改该文件）

1. 首页选源处点选新源时加一行，首屏列表就绪（非空或明确空/错误态）
   时加一行：

   ```kotlin
   Perf.markSourceSwitch(adapter.manifest.name)   // 点选源时
   Perf.onSourceContentReady("首页首屏")           // 首屏内容就绪时
   // 加载失败：Perf.onSourceSwitchFailed(reason)
   ```

2. 诊断页性能组加事件行（`Perf.events()` 已按最近在前返回，
   聚合用 `Perf.aggregate/median`），至少：切源、详情加载各一行
   （样本数/中位/最大/预算），加最近 8 条事件明细。接入后把上表
   「诊断页可见」改为是。

## 基线表（待真机采集）

采集环境先填：机型/系统版本、包类型（手动 debug / Gradle debug /
Gradle release R8）、网络（Wi-Fi/移动网）、源与剧集（固定同源同集
对比）。每项至少 5 次取中位数（`Perf.median` 口径），冷启动每次
须杀进程后启动。

| 指标 | 预算 | 基线中位数 | 最大 | 样本 | 环境/备注 |
|---|---|---|---|---|---|
| 冷启动 | 1500ms | 待采集 | | | |
| 点集首帧（未命中） | 3000ms | 待采集 | | | |
| 点集首帧（命中） | 1000ms | 待采集 | | | |
| 切集首帧（预取命中） | 500ms | 待采集 | | | |
| 切集首帧（未命中） | 3000ms（暂定） | 待采集 | | | |
| 详情加载 | 3000ms（暂定） | 待采集 | | | 快照/无快照分开记 |
| 切源（首页） | 3000ms（暂定） | 待采集 | | | 待 hook 接入 |
| 切源（详情换源） | 3000ms（暂定） | 待采集 | | | |

## 采集方法

1. **冷启动**：`adb shell am force-stop com.yueying.player` 后从
   桌面启动（或 `adb shell am start -W -n com.yueying.player/.MainActivity`
   看 TotalTime 作旁证），进「我的→诊断」读冷启动行；重复 5 次。
   注意 Baseline Profile 首启安装后第二次起才生效，对比时分开记
   「首启/已装 profile」。
2. **点集/切集首帧**：固定源+剧集，诊断页清空统计后依次点播、
   切下一集（等预取完成再切记命中、立即切记未命中）、合一页选集
   切集、自动连播各 5 次，读聚合行与最近会话明细（取流段 vs
   首帧段分开看：取流慢是源/网络问题，首帧段慢才是播放器/解码）。
3. **详情/切源/换源**：事件展示行接入前，可先用逐源状态的
   lastMs/平均作旁证；接入后按上表读事件聚合。
4. **回归判定**：同环境同口径中位数劣化 >20% 且超过预算，视为
   回归，先查最近改动（启动路径新增同步 IO、首页组合重组、取流
   串行化）再改预算；预算调整必须在此注明日期与依据。
5. **包类型分开**：手动流水线包（debug 底包、无 R8）与 Gradle
   release（R8+Baseline Profile）基线不可混比；正式基线以
   release 包为准，手动包只作日常趋势。

## Baseline Profile 生成（真机覆盖种子）

现状：`app/src/main/baseline-prof.txt` 为手写种子（启动/首页/
详情/播放关键类），`androidx.profileinstaller` 已显式声明，
AGP 构建时把种子与各库自带 profile 合并编译进包，首启安装。

正式生成（需真机，本批不加 benchmark 模块大改，后续单独做）：

1. 新增 `:benchmark` 模块（`androidx.benchmark:benchmark-macro-junit4`
   + `profileinstaller`），`BaselineProfileRule.collect` 指定
   `packageName = "com.yueying.player"`；
2. 关键路径脚本：冷启动→首页首屏→进详情→点播出首帧→返回，
   以 UiAutomator 按文本/描述定位（注意成人模式隔离，脚本只走
   普通模式固定源）；
3. 真机（Android 13+ 优先，root 不必需）跑
   `./gradlew :benchmark:connectedBenchmarkAndroidTest` 的
   BaselineProfile 生成用例，产物 `baseline-prof.txt` 整文件
   覆盖 `app/src/main/baseline-prof.txt` 种子；
4. 覆盖后重跑上节冷启动采集，与种子版/无 profile 版对比中位数，
   收益与文件大小一并记入基线表备注；无收益不留大 profile。
5. 类改名/移动后种子行会静默失效——每次大重构后检查种子类名
   是否仍存在（或直接重跑第 3 步生成）。
