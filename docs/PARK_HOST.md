# Hentai-Park 插件宿主 MVP（成人限定）

2026-12-28。悦影自写兼容宿主：只借插件协议规格（manifest/方法/运行时 API 形态），
不打包、不复制上游 AGPL 运行时与插件；插件由用户自行从 URL/仓库安装，脚本落盘
`filesDir/park_plugins/`。策略背景见 `files/PLUGIN_STRATEGY.md` 阶段二。

## 用法

1. 切到成人模式 →「我的」→「插件源（Park）」（普通模式无此入口，名称都不出现）。
2. 两种安装方式：
   - **插件 URL**：填 `https://…/plugin.js`，点「解析」→ 沙盒读 manifest →
     展示名称/版本/类型/声明域名/sha256 前缀/降级能力 → 确认安装。
   - **仓库浏览**：填仓库 `index.json` 地址（https）→ 点「浏览」列出插件 →
     点选安装（同样走确认页；索引带 sha256 时校验，不一致拒绝）。
3. 已装插件出现在成人模式源列表（名称后带版本信息在管理页可见），
   与手写源同走分类/列表/搜索/详情/播放/图文、GuardedAdapter 出口校验、
   健康评分、快照增量、模式过滤。
4. 「检查已装插件更新」只查已装插件在其仓库中的新版，逐个确认更新；
   **绝不自动新增、绝不自动落盘**。卸载在管理页点已装行（删脚本/meta/store）。

## 宿主设计

- **隔离**：一源一隐形 WebView 实例，按需创建、空闲 60s 回收、全局并发上限 2、
  单源调用串行队列、单调用硬超时 25s（超时销毁实例，下次重建）；
  空白页加载，禁导航、禁文件访问、禁 WebView 直连网络（`blockNetworkLoads`），
  插件网络只能经桥走现有 OkHttp 栈。
- **垫片**（自写，`data/source/park/ParkShim.kt`）：`Park.register/error`、
  `html.parse`（WebView 自带 DOMParser）/text/attr/unescape/strip/paragraphs、
  `url.parse/site/response`、`crypto`（md5/sha256/hmac/aes-ecb/aes-gcm/
  digestBytes/randomBytes/uuid，桥 Kotlin 原生同步实现）、
  `utils`（rateLimiter/mapLimit/lruMap/parseCount/formatDate/toInt/toFloat）、
  `createDomainResolver`（发布页找线路，候选仍过白名单）、
  `this.http`（request/get/post/text/json/ensureOk，经 JavascriptInterface
  桥到 OkHttp，按源 Cookie 罐）、`this.store`（落盘 JSON，1MB 上限）、
  `this.cookies`（按源罐 get/set/clear）、`this.config`（settings 默认值）、
  `this.log`（丢弃）。async 方法 Promise 回调对接 Kotlin 协程。
- **域名白名单**：Kotlin 侧按 manifest `domains` 强制校验（不信任 JS 自律）：
  初始 URL 与每跳重定向逐跳复检，越界拦截报错不发请求；拒绝 userinfo、
  非默认端口、IP 直连、localhost/.local；插件不能伪造 Host/Cookie 等头，
  Cookie 只由按源罐管理。响应体上限沿 Http 8MB，请求体上限 2MB，
  单请求超时封顶 20s（OkHttp callTimeout 12s 再封顶）。
- **安装纪律**：只 https、脚本限 2MB、索引限 4MB；安装前沙盒（桥网络全拒）
  读 manifest 确认；key 形态/domains 有效性校验，domains 缺失且 homepage
  推导不出则拒绝安装（白名单不能没有）；脚本 sha256 落盘记录，启动时校验，
  不符跳过该源不执行；更新只覆盖同 key 已装插件。
- **模式隔离 fail-closed**：插件源 id 恒 `park-<key>` 前缀，
  `isAdultSource`/`inScope` 对前缀恒判成人，分组手动修正也不能放进普通模式；
  搜索/历史/收藏/诊断沿用现有模式过滤，普通模式不出现插件名称；
  切模式关闭插件管理页；启动安全模式跳过插件源加载。

## MVP 子集范围

已实现映射（`SourceAdapter` 契约）：

| 插件 | 悦影 |
|---|---|
| feeds | categories（defaultFeed 置顶） |
| feed(key,{page,cursor,options:{}}) | list（cursor 透传） |
| search({keyword,page,filters:{}}) | search |
| detail(id) | detail（chapters→选集；article 视频块→选集） |
| videos(id,episodeId) | resolve（preferred/清晰度排序） |
| detail.blocks（article） | article 图文块 |
| chapter / textChapter | article（单章直取；多章合并前 20 章 Heading 切分） |
| imageDecrypt aes-cbc / xor / base-envelope | 封面/正文图拦截器魔数判定后试解密 |

降级（manifest 阶段标记，安装确认与源备注明示，不冒充支持）：
account 登录、subscription 订阅、webVideo 网页播放、动态筛选 UI
（filterOptions/searchFilters，分类 chips 只显示 feeds 本身）、
searchSuggestions、comments、interaction、related、resolveImage 延迟图片、
thumbnails、rankings、reverseSearch、游戏/音声目录、multipart 上传、
media 会话授权（取流 URL 直接交播放器，带插件返回 headers）。
未实现方法的插件按能力声明隐藏入口（如无 videos 不声明 PLAY）。

已知限制：

- 多章漫画/小说逐章阅读未做选章 UI，article() 合并前 20 章。
- 插件 settings 只取默认值，无设置 UI；config 类插件（如默认清晰度）用默认。
- Cloudflare/年龄确认页不支持（错误码映射为 BLOCKED 并明示）。
- 封面图不带插件 imageHeaders（Coil 通道无源上下文），需 Referer 的图床可能 403。

## 三插件验收记录（2026-12-28，云端 harness）

方法：Chromium 空白页注入**同一份垫片 JS** + Node 桥镜像 Kotlin 桥语义
（白名单逐跳校验、按源 Cookie、store、crypto），只读执行本地克隆中的插件脚本
（不落盘、不打包）。网络为云出口 IP，结果区分代码问题与网络问题。

| 插件 | 类型 | 结果 |
|---|---|---|
| feed51cg v0.0.14 | article | **全通**：沙盒 manifest（domains=[51cg1.com]，imageDecrypt aes-cbc）；feed 23 条有封面；search 1 条；detail 211 个正文块（text/image/video 顺序）；videos(块 id) 返回 m3u8 直链。延迟 0.4–1.3s/调用 |
| av123 v0.0.16 | video | manifest 正常（domains 含 sadie-shop.site）；search 12 条有封面（0.8–1.5s）；feed/detail 超时——卡在推荐服务 rec2.123av.com 的 POST（主站页面 curl 200/1.3s，请求构造与 md5Hex/uuid 桥均正常，属云 IP 对推荐服务的网络问题，非垫片问题） |
| gelbooru v0.0.13 | comic | manifest 正常；feed 42 条有封面（1.2s）；search/detail 超时——curl 复现：首请求 200，带会话 Cookie 的后续请求站点挂起（云 IP 反爬），非代码问题 |
| danbooru v0.0.10 | comic | manifest 正常；feed/search 网络终止，curl 直连 403 断流（云 IP 被拦），未测到解析层 |

专项验证：

- **白名单拦截**：伪造插件请求 `evil.example.net`（声明 example.com）→
  BLOCKED 拦截、未发请求。✓
- **imageDecrypt aes-cbc 实证**：51cg 封面图（pic.ksfwni.cn）原始字节非图片
  魔数，按插件声明 key/iv 解密后为 PNG/JPEG 魔数。✓（xor/base-envelope
  由单测往返覆盖）
- **沙盒 manifest**：三插件均在无网络桥下成功 register 并抽取
  key/version/type/domains/feeds/methods/imageDecrypt。✓
- 纯逻辑单测 `ParkHostTest`：manifest 解析/降级标记/坏 key 拒绝、
  白名单（子域放行、仿冒域/userinfo/端口/IP 拒绝）、列表/详情/取流/正文块
  映射、错误码映射、index 解析/版本比较、三类图片解密往返。

## 待真机验

- WebView 宿主延迟与内存：一源一实例的创建/回收、并发上限 2 下全源搜索
  含插件源的表现、空闲回收后重建耗时（云 harness 延迟不代表真机 WebView）。
- 白名单拦截真机行为：越界请求报错文案、重定向越界拦截。
- 模式隔离：普通模式源抽屉/搜索/历史/收藏/诊断均无插件名称；
  成人模式安装→列表→详情→播放/图文全链；切模式关闭管理页。
- av123/gelbooru/danbooru 在真机网络（非云 IP）下 feed/detail/videos/chapter。
- 插件更新/卸载后源列表即时刷新、快照/缓存失效、健康评分记录。
- 长时间/多次调用后 WebView 实例回收与内存回落；超时销毁后重建。
