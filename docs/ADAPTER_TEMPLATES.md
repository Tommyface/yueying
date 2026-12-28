# 适配器模板与规则配置（P2-21 / P2-22）

新源接入三档，优先靠前：**模板源只加配置 → 声明式规则 → 代码适配器**。
本文是前两档的配置参考；工厂键在 `app/src/main/assets/sources.json`
每条源的 `adapter` 字段声明，注册表（SourceRegistry）按表分发。

| 工厂键 | 形态 | 配置位置 |
|---|---|---|
| `template:maccms` | MacCMS 采集 API | options: `apiPath` / `defaultType` |
| `template:jsonapi` | 明文 JSON API | options（见 §2） |
| `template:rss` | RSS 2.0 / Atom feed | options（见 §1） |
| `rule` | 声明式规则（HTML/JSON 页） | `assets/rules/<id>.json`，可热更新 |
| `code:<key>` | 专用代码适配器 | SourceRegistry.codeFactories 登记 |

通用约定：`baseUrls` 是域名池（镜像），模板/规则只写路径，域名只在
清单出现一次；`capabilities` 声明能力驱动 UI 显隐（LIST/SEARCH/
DETAIL/PLAY/ARTICLE/RANKINGS）；`options` 的值全是字符串。

---

## 1. RSS/Atom 模板（template:rss）

feed 条目即列表。带视频/音频 `enclosure`（或 `media:content`）的
条目是 VIDEO：详情出一集，播放直链即 enclosure 地址。其余条目是
ARTICLE：正文走阅读器（`content:encoded` / Atom `content` /
`description` 的 HTML 转标题/段落/图片/视频块）。封面取
`media:thumbnail` / `itunes:image` / 图片 enclosure / 正文首图。
搜索是 feed 内本地过滤（UI 标注「本地匹配」），分类来自条目
`category` 或 options 配置的多 feed。

options：

| 键 | 默认 | 说明 |
|---|---|---|
| `feedPath` | `/feed` | feed 路径，与 baseUrls 逐个拼镜像 |
| `feedUrl` | — | feed 绝对地址，优先于 feedPath（只用一条） |
| `pagePath` | — | 分页模板含 `{page}`（如 `/feed?paged={page}`），只对默认 feed 生效；不配则单页 |
| `categories` | — | 多 feed 分类：`名称:路径;名称2:路径2` |
| `itemType` | `auto` | `auto` 按 enclosure 判定；`video`/`article` 强制 |
| `headers` | — | `K:V;K2:V2` 附加请求头 |

示例（图文 feed + 视频播客各一）：

```json
{
  "id": "example-blog",
  "name": "示例博客",
  "type": "rss",
  "enabled": true,
  "baseUrls": ["https://example.invalid"],
  "capabilities": ["LIST", "SEARCH", "DETAIL", "ARTICLE"],
  "adapter": "template:rss",
  "options": {
    "feedPath": "/feed",
    "pagePath": "/feed?paged={page}",
    "categories": "最新:/feed;专栏:/category/column/feed"
  }
}
```

```json
{
  "id": "example-podcast",
  "name": "示例视频播客",
  "type": "rss",
  "enabled": true,
  "baseUrls": ["https://example.invalid"],
  "capabilities": ["LIST", "SEARCH", "DETAIL", "PLAY", "ARTICLE"],
  "adapter": "template:rss",
  "options": { "feedUrl": "https://example.invalid/podcast.xml" }
}
```

注意：条目 id 取 `guid`/`id`，缺失用 `link`，再缺失用标题——
feed 若无 guid 且标题会变，收藏/历史引用会漂移，优先选有 guid 的源。

## 2. JsonApi 模板（template:jsonapi）

明文 JSON API 配置驱动，新源只加清单条目，不写代码。必填
`listPath` / `detailPath` / `playPath`，其余有默认值。options
缺失时回退代码内旧 CONFIGS（仅荔枝，作旧清单兜底；荔枝现行配置
已在 sources.json options，改接口改那里）。

options：

| 键 | 默认 | 说明 |
|---|---|---|
| `apiPath` | 空 | API 路径后缀（如 `/api/v1`），与 baseUrls 拼镜像池，网络错误自动换镜像 |
| `apiBase` | — | API 绝对地址（优先于 apiPath，只用一条） |
| `listPath` | 必填 | `{page}` `{cat}` 占位 |
| `searchPath` | — | `{kw}` `{page}`；不配则不支持搜索（capabilities 勿声明 SEARCH） |
| `detailPath` | 必填 | `{id}` |
| `episodesPath` | — | `{id}`；不配表示详情响应内含剧集数组 |
| `playPath` | 必填 | `{id}` `{ep}` |
| `itemsPath` | `$.data` | 列表数组定位：JSONPath 或点路径（见 §3），逗号分隔可给多个候选 |
| `searchItemsPath` | 同 itemsPath | 搜索数组定位 |
| `episodesJsonPath` | `$.data` | 剧集数组定位 |
| `playUrlPath` | `$.data.url` | 播放地址字段，可带管道 |
| `idField` / `titleField` / `coverField` | `id`/`title`/`coverUrl` | 条目字段：字段名或 JSONPath，可带管道 |
| `subtitleField` | — | 副标题字段 |
| `descFields` | `description,desc,intro` | 简介字段链，逗号分隔 |
| `episodeIdField` / `episodeTitleField` | `episodeId` / `title,name` | 剧集 id / 名称字段（名称可逗号链） |
| `detailDataPath` | `$.data` | 详情数据节点，缺失回退根节点 |
| `pageSize` | `24` | 满页判定 hasMore 的页大小 |
| `totalPath` | — | 总条数 JSONPath（如 `$.data.total`），配了按总数算 hasMore |
| `categories` | `1:全部` | `id:名称,id2:名称2` |
| `headers` | — | `K:V;K2:V2` |

示例（虚构站，结构取常见形态）：

```json
{
  "id": "example-json",
  "name": "示例JSON源",
  "type": "api",
  "enabled": true,
  "baseUrls": ["https://example.invalid", "https://mirror.example.invalid"],
  "capabilities": ["LIST", "SEARCH", "DETAIL", "PLAY"],
  "adapter": "template:jsonapi",
  "options": {
    "apiPath": "/api/v1",
    "listPath": "/drama/list?page={page}&size=24&cat={cat}",
    "searchPath": "/search?keyword={kw}&page={page}&size=24",
    "detailPath": "/drama/{id}",
    "episodesPath": "/drama/{id}/episodes",
    "playPath": "/drama/{id}/ep/{ep}",
    "itemsPath": "$.data.page.items[*]",
    "searchItemsPath": "$.data.result.page.items[*]",
    "episodesJsonPath": "$.data[*]",
    "playUrlPath": "$.data.playbackUrl",
    "coverField": "$.cover.url|>absUrl",
    "episodeIdField": "epNo",
    "totalPath": "$.data.page.total",
    "categories": "1:全部,2:都市,3:古装",
    "headers": "X-Client-Type:app"
  }
}
```

加密/签名/登录类 JSON 接口不属于本模板（走代码适配器），
不绕过登录与付费锁定。

## 3. JSONPath 子集

轻量实现（RuleSelectors.JsonPath，不引第三方库），JsonApi 与
声明式规则共用：

- `$` 根；`.name` 子字段（作用于数组时映射每个元素）；
  `['name']` 同义，字段名含特殊字符时用；
- `[n]` 下标，负数从尾（`[-1]` 末个）；`[*]` 全部元素/值；
- `..name` 递归下降（任意深度找该字段）；
- `[?(@.field=='v')]` 等值过滤（字符串或数字）。

数组定位（itemsPath/card/selector）写 `$.data.items[*]` 或
`$.data.items` 均可（结果为数组自动展开）；旧式点路径
`data.page.items`（段可为数字下标）同样可用。字段取值取首个
标量结果。表达式限长 256，结果上限 1000。

## 4. XPath 子集（声明式规则）

规则字段链与 card/episodes selector 可写 `xpath:` 前缀，
作用于页面 DOM（RuleSelectors.XPathLite）：

- `//tag` 任意深度、`/tag` 子级、`.//tag` 以当前卡片为根、
  `*` 任意标签；
- 谓词：`[@class='item']`、`[@href]`、
  `[contains(@class,'card')]`、`[contains(text(),'第')]`、
  `[2]` / `[position()=2]`（同父第 n 个）；
- 末步 `/@href` 取属性、`/text()` 或无尾缀取文本。

不支持轴（following-sibling 等）、函数嵌套、并集 `|`。
`//` 以当前元素为根（含自身匹配），卡片内取字段优先 `.//`。

## 5. 字段变换管道

字段规格 = 选择器 + 可选管道，` |>` 分隔（不影响 CSS 的 `|=`
运算符），从左到右依次应用，结果空白视为未命中、继续试链中
下一条。声明式规则、JsonApi 字段均可用：

| 变换 | 说明 |
|---|---|
| `trim` / `lower` / `upper` | 去空白 / 大小写 |
| `absUrl` | 相对地址按源域名补全 |
| `regexExtract(正则)` / `regexExtract(正则=>组号)` | 正则截取，默认第 1 组 |
| `regexReplace(正则=>替换)` | 正则替换，`$1` 可用 |
| `replace(旧=>新)` | 字面替换 |
| `stripPrefix(x)` / `stripSuffix(x)` / `prefix(x)` / `suffix(x)` | 前后缀增删 |
| `splitFirst(分隔)` / `splitLast(分隔)` | 取分隔前/后段 |
| `stripHtml` / `htmlUnescape` | 去标签 / HTML 实体解码 |
| `urlDecode` / `base64Decode` | 解码 |
| `encryptDecode(1\|2)` | MacCMS encrypt 语义：1=URLDecode，2=Base64+URLDecode |
| `firstUrl` | 提取文本中首个 http(s) URL |
| `default(x)` | 前面为空时给默认值 |

例：`img@data-src|>absUrl`、`a@href|>regexExtract(/detail/(\d+)/)`、
`$.data.url|>encryptDecode(2)`、`h1|>trim|>stripSuffix(- 示例站)`。

安全：管道正则与规则正则同闸（限长 256、拒嵌套量词/回溯引用/
环视），未知变换在规则包校验时整包拦截、运行时跳过。

## 6. 声明式规则扩展（rule）

在原有 CSS 规则（list/search/detail/play 四段，见
`assets/rules/*.json`）之上新增：

- **XPath**：`list.card`、`detail.episodes.selector` 与各字段链
  可用 `xpath:`（§4）；
- **JSON 响应**：接口返回 JSON 时自动走 JSON 模式——
  `list.card` 写数组定位（`jsonpath:$.data.items[*]` 或直接
  `$.data.items[*]`），字段链写 `$.title` / `$.cover.url`；
  `detail.dataPath` 指定详情数据节点，`episodes.selector` 写
  数组定位，剧集 `id`/`label`/`href` 字段链同理；
- **字段补全**：`list.id` 字段链直接给 id（缺省走链接 href +
  `idRegex`）；`list.subtitle` 副标题；剧集 `label` 名称链、
  `href` 链接链（缺省 `a` 的 href）；
- **播放取流**：`play.jsonPath` 字段链，响应为 JSON 时按
  JSONPath 取播放地址（可带管道），优先于 player_aaaa/直链正则。

JSON 规则示例（虚构站）：

```json
{
  "id": "example-rule-json",
  "name": "示例JSON规则源",
  "base": "https://example.invalid",
  "list": {
    "path": "/api/list?page=1",
    "pagedPath": "/api/list?page={page}",
    "card": "jsonpath:$.data.items[*]",
    "id": ["$.id"],
    "title": ["$.title|>trim"],
    "cover": ["$.cover.url|>absUrl"],
    "subtitle": ["$.episodeCount|>prefix(共)|>suffix(集)"]
  },
  "search": { "path": "/api/search?kw={kw}" },
  "detail": {
    "path": "/api/detail/{id}",
    "dataPath": "$.data",
    "title": ["$.title"],
    "cover": ["$.cover.url|>absUrl"],
    "desc": ["$.intro"],
    "episodes": {
      "selector": "jsonpath:$.episodes[*]",
      "id": ["$.epNo"],
      "label": ["$.name"]
    }
  },
  "play": {
    "path": "/api/play/{id}/{p3}",
    "jsonPath": ["$.data.url|>encryptDecode(2)"]
  }
}
```

XPath 规则片段示例（节选，非完整规则）：

```jsonc
"list": {
  "path": "/vod/type/1.html",
  "card": "xpath://div[contains(@class,'vod-item')]",
  "idRegex": "/detail/(\\d+)\\.html",
  "title": ["xpath:.//a/@title", ".title a"],
  "cover": ["xpath:.//img/@data-original|>absUrl", "img@src"]
}
```

规则包热更新校验同步覆盖新形态：XPath/JSONPath 不合规、未知
变换、管道正则不合规均整包不启用（RulePack.validateRule）；
试解析（列表非空 + 详情抽样）不变。

## 7. 接入检查清单

1. sources.json 加条目（id 唯一、baseUrls、capabilities、adapter、
   options），或规则源加 `assets/rules/<id>.json` + 清单条目
   `adapter: "rule"`；
2. 列表/搜索/详情/播放（或正文）逐项真机验证：封面真显示、
   点剧集真进播放、流真能打开（不只看解析非空）；
3. 规则源补脱敏样本入 `samples/` 并跑 `./ci.sh` golden 回归；
4. 登录/付费锁定内容不绕过，免费部分照常接入并在 note 注明。
