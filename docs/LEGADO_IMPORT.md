# 阅读（Legado）书源导入转换

入口：「我的 → 规则编辑器 → 导入规则 / 阅读书源」，粘贴书源 JSON
（单个对象、数组或 `{bookSources:[...]}`）→「导入 / 转换预览」→
逐源查看状态/成人分组/警告/需人工适配原因 →「保存转换结果为源」。
转换结果落本地规则源（`local_rules.json`），由声明式引擎运行；
实现见 `data/source/LegadoImport.kt`，草稿扩展字段见 `RuleEditor.kt`。

## 可自动转换

- `exploreUrl` 分类（`名称::URL` 多行 / JSON 数组），`{{page}}` 与
  `<1,2,3>` 页码表转 `{page}` 翻页；`searchUrl` 的 `{{key}}`/`{{page}}`
  转 `{kw}`/`{page}`，搜索可翻页，搜索列表与发现列表不同构时单独转换。
- `ruleExplore`/`ruleSearch`：`bookList/name/coverUrl/kind/author/
  lastChapter/intro/bookUrl`。`bookUrl` 为链接选择器时详情路径 `{id}`，
  为 `{{$.field}}` 模板时转 id 选择器 + 详情路径模板。
- `ruleBookInfo`：`name/coverUrl/intro/kind/author`。
- `ruleToc`：`chapterList/chapterName/chapterUrl`（链接本身即播放页
  `{ep}`，或 `{{$.field}}` 模板）。无 `ruleToc` 按单集处理。
- `ruleContent`：`video/source@src` 转播放页选择器，`$.url` 转
  JSONPath 取流，`##正则##` 转播放正则，`iframe@src` 自动跟进一层；
  无 `ruleContent` 走页面直链/`player_aaaa` 提取。
- 选择器：`@css:`、Legado 默认链（`class./id./tag./text./children/`索引）、
  `@XPath:`（XPathLite 子集）、`$.` JSONPath、`||` 回退、
  `##正则##替换##`（字段变换管道）。
- `header` 里的 Cookie（只发同域）；成人分组按 `bookSourceGroup`/
  名称/域名/分类名关键词自动识别，偏 fail-closed。

## 不硬转（标记需人工适配，整源不保存）

- 核心规则含 JS：`bookList/name/bookUrl/chapterList/chapterUrl/
  ruleContent` 取流逻辑含 `@js:`/`<js>`/`java.`/`@put`/`@get`/未知
  `{{模板}}`。`ruleContent` JS 里能静态提取 m3u8 正则时只转正则并
  警告签名/请求逻辑未转、需人工验证（如 LissAV 仍需手写适配器）。
- `&&`/`%%` 拼接选择器、`:正则`选择器、XPathLite 子集外 XPath、
  跨域名列表/详情/播放 URL。
- POST 搜索：搜索单独丢弃并警告，列表仍可用。
- 登录/付费：不绕，只转游客可看部分并警告；`Authorization` 等
  登录头不转，自定义 UA 不转（App 固定浏览器 UA）。
- 可选字段（封面/副标题/简介等）含 JS 或不支持：丢弃该字段并警告，
  不拖垮整源。

## 网络订阅（仓库）

入口：「我的 → 规则编辑器 → 书源订阅（阅读仓库）」。
内置不预置第三方仓库，用户自填仓库 https 直链（书源对象数组
JSON，如 GitHub raw），可添加多个订阅（上限 20），每订阅独立
缓存（`legado_sub_cache_<id>.json`）与上次内容哈希；实现见
`data/source/LegadoSubscription.kt`，UI 见
`ui/LegadoSubscriptionSection.kt`。

- 拉取纪律：只 https（重定向 ≤5 跳、逐跳校验、禁降级 http）、
  体积 ≤10MB（Content-Length 预检 + 流式封顶）、超时
  connect 8s/read 20s/call 30s、不带 Cookie/Authorization。
  转换走 `LegadoImport.convertRepository`（按源数/体积切块后
  逐块走同一 `convert()`，上限 3000 源/10MB），在 Default
  线程执行；预览列表虚拟化，只对勾选源试解析。
- 差异预览：以规范化 `bookSourceUrl` 为身份键（`#`后缀区分
  同站多源保留）、书源对象内容哈希判变，逐源列
  新增/更新/未变/阻断/本地已手改/仓库已失效计数与明细，
  可按名称筛选。新增不预勾选，用户勾选才落盘；已安装源的
  更新默认勾选。仓库已失效源本地保留、不自动删除。
- 更新合并：勾选源先试解析列表（并发 4、单源 15s），非空
  才落盘；更新试解析失败保留旧版。整批落盘前留 previous
  快照（`legado_previous_local_rules.json` + 台账），订阅区
  「回滚上次订阅更新」整表恢复。本地手改过的源（台账草稿
  哈希与现草稿不一致）更新时跳过并提示。非订阅安装的同 id
  本地源按「覆盖」列更新，同样须勾选+试解析。
- 自动检查：开关默认关；开启后进规则编辑器页低频（≥6h）
  检查全部订阅，只汇总提示更新/新增数，绝不自动落盘；
  自动更新候选只含已安装源的更新，绝不自动新增，新增永远
  预览勾选。非后台任务，App 不打开不检查。
- 拉取失败可用「用缓存预览」看上次仓库的差异（不联网）。

## 模式隔离

成人源逐源按草稿 `adultGroup` 落分组修正，走
`onSavedGrouped`（调用方重载分组修正后只重建源列表），不走
`onSaved` 的「本地源归当前模式」；`onSaved` 也只给尚无分组
修正的本地源定模式，已有修正不覆盖。订阅预览在普通模式
（及模式未知）下隐藏成人条目名称与明细、不可勾选，只提示
有隐藏条目；落盘前再按当前可见集过滤勾选，防模式切换后
旧勾选把成人源带进普通模式。header Cookie 只发同域、
Authorization 不转等转换器纪律在网络入口不放宽。
