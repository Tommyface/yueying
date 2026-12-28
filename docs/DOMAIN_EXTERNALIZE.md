# 主力源域名外置（规则包 domains 段）

阶段三落地：手写主力源的域名池可由规则包热更新，站换域名时发一个
规则包即可，不必发版。实现：`DomainOverrides.kt`（校验/应用纯逻辑）、
`RulePack.kt`（包格式/试解析/回滚）、`SourceRegistry.kt`（构建时应用）。

## 包格式

规则包新增可选 `domains` 段：`{ "<sourceId>": ["https://...", ...] }`，
per-source 镜像池。`rules` 与 `domains` 至少一段非空，可只带
`domains` 纯换域名。示例见 `docs/examples/rulepack-domains.example.json`
（占位域名，发布时替换并重算 sha256、version 须高于当前生效版）。

```json
{
  "version": 4,
  "domains": {
    "huangdou": ["https://mirror1.example", "https://mirror2.example"],
    "chunse": ["https://new-api.example/app-api/v1"]
  },
  "rules": {},
  "sha256": "<见下>"
}
```

sha256 口径（与旧包兼容）：

- 无 `domains`（缺省或空对象）：旧口径，`sha256(rules 规范化 JSON)`，
  存量托管包不受影响。
- 带 `domains`：`sha256({"domains":...,"rules":...} 整体规范化 JSON)`，
  `rules` 缺省按 `{}` 计。域名覆盖同受哈希与可选 ES256 签名保护
  （签名对象仍为 `yueying-rulepack-v1\n<version>\n<sha256hex>`，
  不变），只改域名不改哈希会被拒绝。

发布端计算（规范化 = 键排序、无空白、UTF-8）：

```python
import json, hashlib
body = {"domains": domains, "rules": rules}   # 纯域名包 rules={}
canonical = json.dumps(body, sort_keys=True,
                       separators=(',', ':'), ensure_ascii=False)
sha256 = hashlib.sha256(canonical.encode()).hexdigest()
```

## 生效语义与纪律（沿用规则包既有纪律，不放宽）

- **整体替换**：构建适配器时覆盖池替换该源 `manifest.baseUrls`，
  旧域名不再请求；镜像轮换、首选域名、声明式规则同域白名单都以
  新池为准。无规则包/无该源覆盖时行为与外置前完全一致；
  启动安全模式跳过热更新包（含域名覆盖），只用内置清单。
- **试解析才启用**：更新时逐源在新域名池上用该源真实适配器拉
  列表，非空才通过（同源同时带新规则时由规则试解析在新域名上
  一并验列表+详情）；任一失败/超时整包不启用，旧包继续生效。
  与规则试解析共用 60s 总时限、单源 15s。无适配器/已禁用/未知
  id 的覆盖：未签名包丢弃不入库，签名包整包拒绝（裁剪破坏签名）。
- **版本+快照回滚**：version 须高于当前；启用时旧包降为
  `previous.json`，诊断/规则页可手动回滚（current 与 previous
  互换，无 previous 则删 current 回内置清单域名）。current 损坏
  自动回退 previous。备份导入恢复走同一解析校验（与规则恢复
  相同，不做试解析——恢复的是用户自己的备份）。
- **URL 校验**：只接受 https（覆盖不许降级 http；清单现有 http
  源保持原样，但覆盖池必须是 https）；拒 userinfo/query/fragment/
  非 443 端口/IP 字面量/localhost 与 `.local/.internal/.lan/.home`
  内网后缀；host 须完整域名，非 ASCII 域名写 punycode（`xn--`）；
  路径可带（如春色 `/app-api/v1`）；单源池 ≤32、单包覆盖 ≤128 源。
  任一条目不合规整包拒绝。
- **模式隔离不变**：覆盖只改域名池，不改源 id/名称/能力/分类；
  成人源域名覆盖不影响普通/成人隔离，诊断页域名覆盖计数只数
  当前模式可见源。
- **同域/Cookie 约束不变**：`DeclarativeAdapter` 的同域白名单、
  Cookie 不发跨域代码未改，只是白名单随 manifest 换成新域名
  （同站换域的预期行为）。规则包来源纪律不变：只填可信托管 URL，
  未签名包的 sha256 只防损坏，防投毒靠可选签名 + 试解析。

## 如何发包换域名

1. 确认新域名可用（浏览器/curl 打开列表页或 API 有响应）。
2. 写包 JSON：version = 当前生效版 +1（诊断页「规则包」行可见），
   `domains` 填源 id → 新池（顺序即优先级，首个为首选域名）。
   纯换域名可不带 `rules`；注意新包**整体替换**旧包——旧包里
   生效的规则/覆盖若仍需保留，必须一并带上，否则回退内置。
3. 按上式算 sha256（启用签名时再签，见 RULEPACK_SIGNING.md），
   托管到静态 URL（https）。
4. App 内规则包更新填 URL：试解析全过才启用，失败自动保留旧包；
   启用后适配器自动重建，新域名立即生效。诊断页「规则包」行
   显示当前模式域名覆盖源数。
5. 新域名后续失效：发更高 version 的包改回/换新，或手动回滚
   到 previous（再回滚一次回内置清单）。

## 覆盖范围（逐源核对适配器域名使用方式，2026-12-28）

### 已外置：覆盖即生效

- **manifest 镜像池轮换**：911bl、heiliao、baoliao51、huangdou、
  huangguo、huangguoai、huangguo-video、huangguoac、languo；
  yeguo、duanju91、xiangjiao、lissav、huangguo-legacy 为
  manifest 池在前、代码内备用域在尾（覆盖池优先，备用域仍兜底）。
- **manifest 首选域名**：madou、huakui、chunse（API 域）、
  2048ai（站点域）、hema、huaguo、jinpai、aihuangdou。
  这类只用池首个，覆盖池请把最可用域名放第一。
- **模板源**：MacCMS 11 站（senlin/zy155/naixx/changzhang/ck/
  gdlsp/kxgav/msnii/pgxdy/xiaoji/xrbsp）、lizhi（jsonapi 池）。
- **规则源**：mxdm、heitao、hanxiaoquan。规则内 `base` 旧域名
  会被同域白名单拒绝并回退覆盖池首域；更稳妥是同包更新规则
  `base` 指向新域（规则试解析会在新域验证）。

### 部分外置：覆盖进池但写死域名仍在

- chengguo、huangguo-official（duanju51）：代码内写死域名排
  池首位、manifest 池随后轮换。覆盖域名可达但不是首试；写死域
  失效时轮换到覆盖域。彻底外置需改适配器池序（未做，避免动
  协议/线路逻辑）。
- 辅助域写死未外置（不随覆盖变）：chunse 分片域 `tsBase` 与
  Referer、2048ai API/代理域、huangguo 封面域、huangguo-legacy
  FRONTEND/CDN/封面域、huanggua Referer/Origin。各源响应内返回
  的封面/CDN URL 本就不经域名池，不在外置范围。

### 未外置：覆盖不生效，勿写进包

适配器不读 manifest 域名、API 域全写死在代码内（加密协议源，
改域名须改代码发版，不为外置改协议逻辑）：

- hongdou：API 域写死（manifest 域名未被使用）。
- huanggua：4 个 CloudFront 域写死。
- bilio9：5 个 CloudFront 域写死（manifest 域名未被使用）。
- huangju：SITE/API/CF 常量写死（manifest 与 SITE 同值但代码不读）。

注意：对这些源写覆盖，试解析会用写死域拉列表并可能通过、覆盖
会被存下，但实际请求域名不变——发布时不要包含，免得误判已换域。

### 不可覆盖

- 未接入源（无适配器/规则：mirages 合集、jinguoduanju、wangguo、
  huangjia、ezdmw、sorani、faguo）与已禁用源（jcydm/xingya/
  hongguo）：不可试解析，未签名包丢弃、签名包拒绝。
- TVBox/手动/导入/本地规则源：域名来自订阅/用户配置，不走
  规则包覆盖（换域名改订阅/手动源本身）。

## 附带行为说明

- 黄豆与导入列表合并按 manifest 域名池 host 匹配同库：覆盖换域
  后旧域导入列表可能不再合并、恢复为独立源（不丢数据）；重新
  导入新域列表可恢复合并。
- 诊断页逐源状态：健康分持续低分（冷却中或 <40 分）的源行尾
  提示「持续低分：可换同类插件/订阅源，或等规则包更新」；
  只列当前模式源，未测源不提示。

## 单测

`DomainOverrideTest`（离线）：纯域名包/混合包哈希口径、篡改域名
拒绝、旧包兼容、URL 校验清单、池校验、应用替换/无覆盖回退、
低分提示判定。真机待验：真实域名包更新试解析、回滚、规则源
换域后列表/详情、首选域名类源换域。
