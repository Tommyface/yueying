# 悦影（YueYing）

纯自用、非分发聚合播放 App：Kotlin + Jetpack Compose + Media3 + OkHttp + Room，
单语言单栈，只做 Android 手机（minSdk 26 / targetSdk 35）。
立项报告 `docs/PROJECT_PROPOSAL.md`，任务清单见项目文件 `TASK_CHECKLIST.md`。
新源接入（RSS/JsonApi 模板只加配置、声明式规则 XPath/JSONPath/字段管道）
见 `docs/ADAPTER_TEMPLATES.md`。

## 版本号（单一来源）

只改仓库根 `version.properties`，然后同步生成文件：

```bash
# 改 versionName/versionCode（code = major*10000+minor*100+patch）
python3 tools/sync_version.py
```

Gradle 与手动流水线都读 `version.properties`；UI 显示的 `AppVersion`
由脚本生成，禁止手改。`tools/sync_version.py --check` 是 CI/流水线门禁，
不一致直接停。手动流水线还会把版本注入 APK manifest（底包 manifest
带的是旧版本，不注入会导致覆盖安装与版本检查错误）。

## 构建

### 日常交付：手动离线流水线（不用 Gradle 守护进程）

```bash
python3 build_manual.py
# 产物：build-manual/yueying-manual.apk
```

原理：复用 Gradle 已缓存的依赖 jar/aar 与底包
`app/build/outputs/apk/debug/app-debug.apk` 的资源/manifest，
用缓存的 Kotlin 编译器重编 App 源码 → d8 → 替换 dex/assets → zipalign
→ apksigner 签名。工具链约定（云电脑环境，迁 NAS 后按新机器改
`build_manual.py` 顶部路径）：

| 组件 | 位置/版本 |
|---|---|
| JDK | `~/workspace/toolchains/jdk17`（Temurin 17） |
| Android SDK | `~/workspace/toolchains/android-sdk`（platform android-35，build-tools 35.0.0） |
| Gradle 依赖缓存 | `~/workspace/toolchains/gradle-home/caches` |
| 签名 | `~/workspace/toolchains/yueying-debug.keystore`（debug，见下） |

注意：

- **Room 实体变更**：手动流水线复用 `app/build/generated/ksp/` 里已生成的
  Room 代码，改实体/DAO 后必须先跑一次 Gradle 构建重新生成，否则新字段
  不生效甚至编译失败；
- 新增资源（res）靠 aapt2 重新 link（`--stable-ids` 保旧 ID），中间产物
  缺失时会打印 WARN 并沿用底包资源——看到 WARN 不要交付；
- 底包 APK 不能删：它是资源/manifest 的来源。换底包后先核对
  `aapt2 dump badging` 的 versionCode/versionName 已被注入为当前版本。

### 标准 Gradle 构建（Android Studio / CI）

前置：JDK 17、Android SDK（platform android-35、build-tools
35.0.0）。依赖版本锁定在 `gradle/libs.versions.toml`（AGP 8.7.3 /
Kotlin 2.0.21），Gradle 固定 8.9（`gradle/wrapper/gradle-wrapper.properties`）。
`local.properties` 里的 `sdk.dir` 指向本机 SDK，不入库，换机器
重写（或用 `ANDROID_HOME` 环境变量）；用 Android Studio 打开本
目录亦可。

> **wrapper jar 不入仓**：`gradle-wrapper.jar` 是二进制，快照推送
> 进不了仓库，所以新克隆下来 `./gradlew` 会缺 jar。恢复二选一：
> 本机有 Gradle 时跑一次 `gradle wrapper --gradle-version 8.9`
> 重新生成 jar；或直接用本机 `gradle` 命令（版本须 8.9）代替
> 下面的 `./gradlew`。CI 走后者：`gradle/actions/setup-gradle`
> 固定 8.9 后跑 `gradle` 命令（见 `.github/workflows/ci.yml`）。

```bash
./gradlew :app:assembleDebug        # debug 签名，可直接侧载
./gradlew :app:assembleRelease      # R8 混淆+资源收缩（见下）
./gradlew :app:testDebugUnitTest :app:lintDebug
```

- **Release / R8**：`isMinifyEnabled` + `isShrinkResources` 已开，
  保守 keep 规则在 `app/proguard-rules.pro`（每条注明理由：Room
  生成类、Media3/DASH 反射探测、Park JS 桥、枚举名持久化等）。
  产物在 `app/build/outputs/apk/release/`；R8 mapping 在
  `app/build/outputs/mapping/release/mapping.txt`，崩溃栈还原靠
  它，发版与 APK 一起归档（不入仓）。手动流水线包不走 R8，
  改 keep 规则后必须真机验 release 包（启动/播放/Park 源/详情）。
- **Release 签名（可选）**：仓库根放 `keystore.properties`
  （模板 `keystore.properties.example`，复制后填本机路径/口令；
  该文件不入仓）才签正式名；没有该文件构建不报错，产出
  `app-release-unsigned.apk`（不可安装，只验 R8/体积）。文件
  存在但缺项/路径不存在则构建直接报错。生成 keystore 与切换
  签名注意事项见 `docs/SIGNING_AND_NAS.md`。
- **Baseline Profile**：种子规则 `app/src/main/baseline-prof.txt`
  + `androidx.profileinstaller` 已接入，冷启动/首屏少走 JIT；
  真机 Macrobenchmark 生成覆盖的路径与性能基线表见
  `docs/PERF_BASELINE.md`。
- **CI**：`.github/workflows/ci.yml` 一次跑样本校验 + 单测 +
  Lint + `assembleDebug` + `assembleRelease`，上传 debug APK 与
  release 未签名包+mapping 两个 artifact。构建失败时把
  `FAILURE:` 段发成 annotation（公开仓可无登录读取），
  定位 CI 问题不必下载日志 zip。

## 测试与门禁

```bash
./ci.sh            # 离线：版本/样本校验 + JVM 单测（含样本 golden 回归）
./ci.sh --quick    # 秒级校验（版本同步 + 样本结构/脱敏）
./ci.sh --gradle   # 有网络时：Gradle 单测 + Lint（GitHub CI 同款）
```

- 样本 golden 回归：`samples/`（MacCMS 模板 + 黑桃/韩小圈/MX动漫规则源，
  脱敏构造样本），改规则/解析前先跑，说明见 `samples/README.md`；
- 单测：`app/src/test/`（契约、缓存淘汰/TTL/stale、恢复预算、版本检查、
  规则包 sha、golden）。本机 Gradle 缓存缺 junit 构件，离线单测走
  `tools/run_unit_tests.py`（复用缓存依赖 + Gradle 发行包自带 junit）；
- 联网自测：`selftest/run_selftest.py`（各源列表/详情/取流真打开验证，
  发版前对改动源跑）；
- CI：`.github/workflows/ci.yml`（样本校验 + 单测 + Lint +
  assembleDebug/Release，artifact 见上）；
- 性能：打点在 `ui/Perf.kt`，基线表与采集方法见
  `docs/PERF_BASELINE.md`（基线值待真机采集）。

## 签名注意

当前手动包用 **debug keystore** 签名，只适合自用侧载：

- keystore 与口令不进仓库（`.gitignore` 已忽略 `*.keystore`/`*.jks`/
  `keystore.properties`），不要把签名材料贴进聊天/提交；
- 换签名（debug → 正式）后无法覆盖安装，必须先备份数据再卸载重装，
  步骤与注意事项见 `docs/SIGNING_AND_NAS.md`；
- 正式签名与源码迁 NAS 的准备清单也在该文档（尚未执行）。

## 版本更新提示

「我的 → 版本更新」可配置 https 静态 JSON 检查地址（格式见
`data/UpdateCheck.kt` 注释）；无地址时不检查、不弹窗。配置后启动
24 小时最多自动查一次，有新版本弹窗提示下载侧载。

## 纪律（防过重）

- 不引入 JS 运行时、第二语言内核、双播放器、服务端；WebView 仅隐形嗅探；
- 新增依赖需说明替代了什么；核心代码体量预算 1.5–2.5 万行；
- 解析器改动先过样本 golden 回归；封面/流要真打开验证，不只看解析非空；
- 登录/会员锁定内容不绕过。
