# 规则包：改源不发版（插件化）

**结论**：换域名、调参数、改声明式规则，都不需要重新出包。
`RulePack` + `DomainOverrides` + `ProfileOverrides` 三件套在构建每个适配器
**之前**生效，`code:` 适配器同样覆盖。

支持两种包形态，校验口径完全一致：
- **单 JSON 包** —— 托管到静态 URL，手机填 URL 更新
- **zip 容器** —— 分文件（`rules/<id>.json`、`profiles/<id>.json`），
  手机「从文件导入」侧载

## 1. 能用包改的 / 不能用包改的

| 改动类型 | 免发版 | 依据 |
|---|---|---|
| 站点换域名（含 code: 适配器） | ✅ | `DomainOverrides.applyTo` 在 `buildAdapter` 前替换 `baseUrls` |
| 改适配器参数（分片 CDN、协议标识、密钥） | ✅ | `ProfileOverrides.applyTo` 并入 `manifest.options` |
| 加/改声明式源（rule、template） | ✅ | 包内 `rules` 段 |
| 调选择器、路径、分类 | ✅ | 同上 |
| 改协议逻辑（JSON 容错、Cookie 合并、加解密流程） | ❌ | 这是代码，必须发版 |

**复盘**：5.8.5 春色换域、5.8.6 野果换域、5.8.7 黄果换域 —— 这三次本来
都可以用规则包完成，零发版。只有 5.8.6 的玉兔 JSON 容错、黑桃 Cookie 合并
是真正的代码修复。

## 2. 包格式

### 2.1 单 JSON

```json
{
  "version": 2,
  "domains":  { "<sourceId>": ["https://...", "..."] },
  "profiles": { "<sourceId>": { "seg_base": "https://..." } },
  "rules":    { "<sourceId>": { ...声明式规则... } },
  "sha256": "<规范化 JSON 的 SHA-256>"
}
```

三段至少一段非空；只带 `domains` 就是纯换域名，只带 `profiles` 就是纯换参数。

### 2.2 zip 容器

```
yueying-sources-v2.zip
├── manifest.json       { "version": 2, "sha256": "<hex>", 可选签名 }
├── domains.json        { "<id>": ["https://..."] }        可选
├── profiles.json       { "<id>": { "seg_base": "..." } }  可选
├── rules/<id>.json     单源声明式规则                      可选
└── profiles/<id>.json  单源参数覆盖                        可选
```

`profiles.json` 与 `profiles/<id>.json` 两种写法都支持（后者优先）。
未知条目名一律拒绝，不静默忽略。

### 2.3 sha256 口径（三段式，向后兼容）

```
有 profiles → sha256(canonical({domains, profiles, rules}))
仅 domains  → sha256(canonical({domains, rules}))
仅 rules    → sha256(canonical(rules))          ← 旧包，不必重签
```

`canonical` = 键排序、无空白、UTF-8，等价 Python
`json.dumps(obj, sort_keys=True, separators=(',',':'), ensure_ascii=False)`。
zip 形态由 `manifest.json` 的 `sha256` 携带，解包后走同一口径。

### 2.4 可选签名

`manifest.json`（或单 JSON）里加 `sigAlg`/`keyId`/`signature`，
ECDSA P-256 + SHA-256，签名对象 `yueying-rulepack-v1\n<version>\n<sha256hex>`。
细节见 `RulePack` 注释与 `RULEPACK_SIGNING.md`。

## 3. 域名的约束

`domains` 池每条都要合规（不合规**整包**拒绝）：

- 必须 `https`
- 不许 userinfo / query / fragment / 非 443 端口 / IP 字面量 /
  `localhost` 与 `.local/.lan/.internal/.home` 后缀
- 单源 ≤ 32 条，整包 ≤ 128 源，包体 ≤ 5MB

## 4. 参数的约束（profiles）

键必须在白名单内（`ProfileOverrides.ALLOWED_KEYS`）：

```
api_base  seg_base  cdn_base  img_base
protocol  canon  ua  referer  body_key  body_iv
```

- 键名 `^[a-z][a-z0-9_]{0,31}$`，单源 ≤ 32 个键
- 值必须是字符串，≤ 512 字符，不含控制字符
- 保留键 `adapter` 不许覆盖（否则等于让包改适配器选型）

**合并方向**：清单自带的 `options` 优先，包只补充清单没有的键 ——
清单随包编译、是可信基线，规则包不该把它改掉。

当前已接 `profiles` 的适配器：

| 源 | 键 | 适配器读法 |
|---|---|---|
| `chunse` | `seg_base` | `ChunseAdapter.tsBase` |
| `huangguo` | `protocol` | `HuangguoAdapter.edgeProtocol` |
| `yeguo` | `body_key` / `body_iv` | `YeguoAdapter.bodyKey()/bodyIv()`，长度须 16 字节否则回退内置 |

新增可热更参数：在白名单里加一行，适配器改成
`manifest.options["键"] ?: 默认值` 即可。

## 5. 生成与发布

```bash
cd yueying
node tools/gen_rulepack.mjs --version 2 --zip
# 产物：yueying-rulepack.json + yueying-rulepack.zip

# 自检（等价 Kotlin 端 parsePack + ProfileOverrides + DomainOverrides）
node tools/verify_rulepack.mjs yueying-rulepack.json
node tools/verify_rulepack.mjs yueying-rulepack.zip

# 发布到 URL 通道
cp yueying-rulepack.json rulepack/current.json
git add rulepack/current.json && git commit -m "rulepack v2" && git push
```

托管地址（2027-01 实测，按可用性排序）：

```
# 主用：gcore/fastly 镜像，国内较快且跟随 main 更新
https://gcore.jsdelivr.net/gh/Tommyface/yueying@main/rulepack/current.json
https://fastly.jsdelivr.net/gh/Tommyface/yueying@main/rulepack/current.json

# 备用：raw（跟随 commit，最准但国内可能慢）
https://raw.githubusercontent.com/Tommyface/yueying/main/rulepack/current.json
```

**注意 `cdn.jsdelivr.net` 有缓存滞后**：实测主域仍返回旧版 v1，
而 gcore/fastly 已是 v2。发布新包后先用
`node tools/check_rulepack_urls.mjs` 确认各镜像的 version，
再挑已同步的那个填进手机。
如果手机报 HTTP 404/版本不升，先换镜像域名再试，别急着怀疑包坏了。

## 6. 手机上启用

- URL 通道：我的 → 规则包与规则编辑器 → 规则包 URL → 更新
- 文件通道：同一页面 → 「从文件导入（zip / JSON）」→ 系统文件选择器

启用纪律（`RulePack.install`，两条通道共用）：

1. 解包（zip 按 `RulePackBundle.unpack` 校验条目名/大小）
2. `sha256` 校验
3. 版本必须**大于**当前版本（同版本不更新）
4. 结构校验 + 未知源 id 丢弃（签名包则拒绝）
5. **逐源真实试解析**（拉一次列表且非空），总时限 60s
6. 全部通过才原子切换；任一步失败 → 旧包继续生效（等于自动回滚）

回滚：「我的 → 规则包 → 回滚上一版」，或删 `files/rules/current.json`。

## 7. 安全边界补充（zip）

- 单条目 ≤ 1MB、解压总量 ≤ 5MB（防解压炸弹）
- 条目名不许绝对路径、`..`、反斜杠；只允许上表形状，未知条目直接拒
- 不支持加密条目
- 签名/哈希对象仍是解包后拼回的 JSON 文本，与单 JSON 包同一口径

## 8. 当前状态

- `rulepack/current.json`：v1（域名覆盖 4 源）
- 生成器 `tools/gen_rulepack.mjs` 支持 profiles 与 `--zip`
- 校验器 `tools/verify_rulepack.mjs` 可离线复现 Kotlin 端校验链
- 已接 profiles 的源：chunse、huangguo（yeguo 的 body_key/body_iv 已支持但包内未用）
