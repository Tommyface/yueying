# DASH 预留与字幕（P2-18 / P2-19，2026-12-27）

## DASH：依赖不在缓存，代码已预留

核查结论（2026-12-27 两次复核）：本机 Gradle 缓存
`~/workspace/toolchains/gradle-home/caches/modules-2/files-2.1/androidx.media3/`
只有 common / container / database / datasource / decoder / exoplayer /
exoplayer-hls / extractor / ui 九个 1.5.1 构件，**没有
media3-exoplayer-dash**；`~/workspace/toolchains/` 全树与项目目录
也无任何 dash aar/jar（downloads 只有 SDK/JDK/Gradle 压缩包）。
日常交付走离线手动流水线，现在声明依赖只会让 Gradle 构建解析
失败、手动包也打不进 dash 类，故不加依赖，做代码预留：

已就绪的部分（依赖一到即可播，无需再改播放代码）：

- `DirectMediaExtractor` 已识别 `.mpd` 直链成流（同页 m3u8 优先）。
- `SharedPlayer.mediaItemFor` 已给 `.mpd` 标注
  `MimeTypes.APPLICATION_MPD`，`DefaultMediaSourceFactory` 在 dash
  模块存在时自动推断 DashMediaSource。
- `SharedPlayer.dashSupported` 反射探测
  `androidx.media3.exoplayer.dash.DashMediaSource$Factory`
  （`initialize=false`，只查存在不触发静态初始化；已核 1.5.1
  核心 aar：`DefaultMediaSourceFactory` 的 DelegateFactoryLoader
  反射加载的正是这个 Factory 类名，探它与实际可用性一致）：
  不存在时不把 mpd 交给工厂（缺 dash 工厂时工厂对 DASH 类型
  抛 IllegalStateException），改为明确报错
  「该集为 DASH（.mpd）流，当前版本未启用 DASH 支持」并走既有
  恢复阶梯（备用流 → 备用线路 → 重新取址）。
- `MediaCache`：mpd 清单与 m3u8 一样直连不进 SimpleCache
  （动态清单过期问题）；下一集预载对 mpd 直接跳过（分片地址需
  解析 AdaptationSet，待依赖就绪后补）。

### 手动实现 / 替代方案评估（2026-12-27，结论：不可行，不做）

- **手写最小 DashMediaSource**：核心 aar 里有 chunk 基础设施
  （`source/chunk/*`，HLS 模块即基于它），理论上可拼。但完整
  DASH 需自研：MPD 解析（Period/AdaptationSet/Representation、
  SegmentTemplate/SegmentList/SegmentBase 三种寻址、BaseURL
  链、SegmentTimeline、sidx 索引）、动态清单刷新与直播窗口、
  多码率自适应与音视频双轨同步、文本轨、DRM（ContentProtection/
  PSSH → Widevine）。上游 exoplayer-dash 是上万行量级；只做
  静态 VOD 子集也要一两千行且覆盖不了直播/DRM/SegmentBase
  单文件流，站点兼容性不可控。本项目离线交付、真机验证靠
  用户回報，为一个尚无内置源实际产出 mpd 的格式投入此成本
  不划算，风险远高于等一次联网拉官方构件。
- **MPD 转 HLS 播放列表**（解析静态 MPD 生成 fMP4 m3u8 交
  HlsMediaSource）：SegmentTemplate 型 VOD 勉强可行，但音视频
  分轨要拼 EXT-X-MEDIA、init 段 EXT-X-MAP、时间戳对齐、
  SegmentBase 字节范围、直播刷新、DRM 全部是坑，且生成列表
  需本地数据源托管。同属脆弱 hack，不做。
- 结论：唯一正道是拉官方 `media3-exoplayer-dash:1.5.1` 构件。
  其传递依赖按同版本 exoplayer-hls 的 POM 形态预期只有
  annotation + media3-exoplayer（后者传递的 common/datasource/
  extractor/decoder/container/database 均已在缓存），即只需
  新增一个 aar；启用时以 allowlist diff 实际结果为准核对。

### 启用步骤（需一次联网拉构件，之后恢复离线）

1. 取消 `gradle/libs.versions.toml` 中 `media3-exoplayer-dash`
   一行与 `app/build.gradle.kts` 中对应 `implementation` 的注释。
2. 联网跑一次 Gradle（如 `./gradlew :app:assembleDebug`，注意
   GRADLE_USER_HOME 指向 `~/workspace/toolchains/gradle-home`）
   把 1.5.1 构件拉进缓存。
3. **重新生成 allowlist**：`python3 tools/gen_deps_allowlist.py`，
   审查 `deps-allowlist.txt` diff——预期仅新增
   `androidx.media3:media3-exoplayer-dash:1.5.1` 一行；若出现
   其他新增/删除构件，先查清再提交。⚠️ S 批后 `build_manual.py`
   只打 allowlist 内构件（坐标+sha256 钉死），**不再自动扫
   缓存**，漏这步 dash 类进不了手动包、反射探测仍为 false，
   表现为「加了依赖还是报未启用」。旧版文档「自动扫到新 aar」
   说法已作废。
4. 离线跑 `build_manual.py` 出包（allowlist 缺构件/哈希不一致
   会直接失败，属预期保护）。
5. 真机验证（公开静态 + 直播各一条 .mpd，或导入 mpd 直链）：
   起播、拖动 seek、切集/切线路、带 headers 的源、字幕轨、
   SimpleCache 占用与上限、下一集预载跳过 mpd 不报错。
   全过后把 TASK_CHECKLIST §1「Media3 DASH」与 P2-18 改为 ✅。
6. 回滚：重新注释两行依赖 + 重新生成 allowlist（diff 应只删
   dash 一行）即可，播放代码的反射探测自动回到未启用报错，
   无需改代码。

## 字幕：字段与渲染已落地

- 模型：`Stream.subtitles: List<SubtitleTrack>`（url/language/
  label/mimeType/isDefault），旧构造点默认空列表不受影响。
- 提取：`SubtitleExtractor` 解析 HTML `<track>`、DPlayer
  `data-config` 的 `subtitle/subtitles`、player_aaaa 的
  `subtitle/subtitles/subtitle_url/sub_url` 字段；相对地址按
  页面 URL 补全，按 URL 去重。
- 渲染：`MediaItem.SubtitleConfiguration` 挂载（WebVTT/SRT/ASS/
  TTML，MIME 按声明或扩展名推断，推断不出的轨跳过），默认轨
  优先级 isDefault > 中文 > 首条；PlayerView 内置 SubtitleView
  白字半透明黑底 16sp；控制栏「字幕开/关」胶囊（仅本集带
  字幕时显示）。字幕文件走同一数据源工厂（带源 headers、
  进 SimpleCache），无需新依赖（extractor 构件已在缓存）。
- 尚未有内置源实际产出字幕轨，真机效果待有字幕的源/导入流验证。
