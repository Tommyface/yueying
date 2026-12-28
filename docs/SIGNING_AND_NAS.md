# 正式签名 + 源码迁 NAS 准备（P0-2，未执行）

状态：**仅准备文档**。尚未生成正式 keystore、尚未迁移源码。
执行前需用户确认时机（尤其签名切换涉及卸载重装与数据备份）。

## 一、正式签名

### 现状

手动包用 debug keystore（`~/workspace/toolchains/yueying-debug.keystore`，
口令为 Android 惯例值）签名。风险：任何人拿到该 keystore 都能签出可覆盖
安装的包；debug 签名也不适合长期自用分发。正式签名后，覆盖安装只认
同一正式 keystore。

### 步骤（执行时照此做）

1. **先备份 App 数据**：签名变化无法覆盖安装，必须卸载重装，
   收藏/历史/规则/手动源会丢。等备份导出/导入（P0-1）落地并导出一份
   再切签名；或接受数据丢失并提前告知。
2. **生成 keystore**（在用户自己的机器/NAS 上执行，口令当场设定、
   不经聊天传递）：
   ```bash
   keytool -genkeypair -v -keystore yueying-release.jks -alias yueying \
     -keyalg RSA -keysize 4096 -validity 10950 \
     -dname "CN=YueYing,O=Personal,C=CN"
   ```
   validity 建议 ≥30 年（10950 天），避免到期后被迫再换签名。
3. **保管**：keystore 文件 + 口令分开存（文件进 NAS 加密目录/密码管理器
   附件，口令只进密码管理器）；至少两份异地备份。**丢失 = 永远无法
   覆盖升级**，只能卸载重装。keystore 与口令永不进 git 仓库
   （`.gitignore` 已忽略 `*.keystore`/`*.jks`/`keystore.properties`）。
4. **记录指纹**：`keytool -list -v -keystore yueying-release.jks` 的
   SHA-256 指纹记到本文档执行记录里，以后核对包真伪。
5. **接入手册流水线**：`build_manual.py` 顶部 `KEYSTORE` 改为正式
   keystore 路径，口令改从环境变量读（如 `YUEYING_KS_PASS`），
   不再写死 `android`；apksigner 参数同步改。改完先签一个包用
   `apksigner verify --print-certs` 核对指纹与第 4 步一致。
6. **接 Gradle**（已落地，批次A）：`app/build.gradle.kts` 已加
   可选 `signingConfigs.release`，从仓库根 `keystore.properties`
   （不入库，模板 `keystore.properties.example`）读路径/口令；
   文件不存在时 release 产出未签名包不报错，存在但缺项/路径
   不存在则构建报错。执行时只需复制模板填真实值，无需再改
   构建脚本。release 同时已开 R8（规则 `app/proguard-rules.pro`）。
7. **切换验证**：正式包先在备用机/模拟器装一遍确认可启动；主手机
   导出备份 → 卸载旧版 → 装正式包 → 导入备份 → 核对收藏/历史/源齐全。
   之后所有交付都用正式签名，debug keystore 退役（保留文件备查，
   不再签交付包）。

### 注意事项

- 不要把 keystore/口令发到聊天、邮件、网盘公开链接；
- 侧载更新提示的下载链接只放正式签名包，并核对指纹后再发布；
- 若将来上架应用商店，签名策略另议（Play App Signing），与自用
  侧载签名不要混用。

## 二、源码迁 NAS

### 现状

源码在云电脑 `~/workspace/goals/app-2/yueying/`，`local.properties`
指向云端 SDK，手动流水线路径写死云电脑 toolchains 目录。

### 迁移清单（执行时照此做）

1. **拷贝范围**：整个 `yueying/` 目录，排除构建产物与本机文件：
   `app/build/`、`build-manual/`、`.gradle/`、`.kotlin/`、
   `selftest/build/`、`__pycache__/`、`local.properties`。
   `.github/`、`samples/`、`tools/`、`ci.sh`、`version.properties`
   必须带上（门禁与版本号单一来源）。
2. **底包 APK 单独带**：手动流水线依赖
   `app/build/outputs/apk/debug/app-debug.apk` 作资源/manifest 底包，
   它在被排除的 `app/build/` 里——迁移时单独拷贝一份到 NAS 归档，
   或在新机器先跑一次 `./gradlew :app:assembleDebug` 重新生成底包
   （推荐后者，顺带验证 Gradle 路径可用；生成后核对资源 link 的
   stable-ids 中间产物存在）。
3. **新机器工具链**：JDK 17、Android SDK（platform android-35、
   build-tools 35.0.0）；改 `build_manual.py` 顶部
   `JDK/SDK/CACHE/KEYSTORE` 路径与 `local.properties` 的 `sdk.dir`。
   Gradle 依赖缓存不迁移，新机器首次构建联网拉取
   （`gradle/libs.versions.toml` 锁定版本）。
4. **签名材料分开迁**：keystore 不随源码目录走，按上文保管方式
   单独放置；迁完核对 `apksigner verify --print-certs` 指纹不变。
5. **仓库**：NAS 上建 git 仓库（或接已有远程），首次提交前确认
   `.gitignore` 生效（`git status` 不出现 keystore/local.properties/
   build 产物）；`.github/workflows/ci.yml` 若仓库根不是 `yueying/`，
   把 `.github/` 移到仓库根并给步骤加 `working-directory`。
6. **验收**（全过才算迁完）：
   - `python3 tools/golden_check.py` 与 `./ci.sh --quick` 通过；
   - `./ci.sh` 离线单测通过（或新机器 `./ci.sh --gradle`）；
   - `python3 build_manual.py` 出包，`aapt2 dump badging` 版本与
     `version.properties` 一致；
   - 新包覆盖安装到手机（同签名），收藏/历史/源/模式隔离无异常；
   - 云电脑旧目录保留只读一段时间，确认 NAS 版稳定后再清理。

### 注意事项

- 迁移与换正式签名不要同批做：先迁 NAS 用原签名验证，再单独切签名，
  出问题好定位；
- NAS 若做自动同步，注意排除 `build-manual/` 等大体积产物目录，
  避免同步风暴；
- 迁移后更新本文档与 README 的工具链路径表。
