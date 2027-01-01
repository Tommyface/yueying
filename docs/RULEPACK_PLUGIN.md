# 规则包：改源不发版（插件化路线）

**结论先说**：换域名、调规则、加声明式源 —— 都不需要重新出包。
项目已内置规则包热更新（`RulePack` + `DomainOverrides`），
`SourceRegistry` 在构建每个适配器**之前**套用域名覆盖，
所以 **`code:` 适配器同样生效**。

本仓库 `rulepack/current.json` 是一份可直接用的包。

## 1. 能用包改的 / 不能用包改的

| 改动类型 | 能否免发版 | 依据 |
|---|---|---|
| 站点换域名（含 code: 适配器） | ✅ 能 | `DomainOverrides.applyTo` 在 `buildAdapter` 前替换 `baseUrls` |
| 加/改声明式源（rule、template） | ✅ 能 | 包内 `rules` 段 |
| 调选择器、路径、分类 | ✅ 能 | 同上 |
| 改协议逻辑（如 JSON 容错、Cookie 合并） | ❌ 不能 | 这是代码，必须发版 |
| 改硬编码常量（密钥、CANON、tsBase） | ❌ 不能（当前） | 见第 5 节，可扩展到 `profiles` 段 |

**本轮复盘**：5.8.5 春色换域、5.8.6 野果换域、5.8.7 黄果换域 —— 这三次
本来都可以用规则包完成，零发版。只有 5.8.6 的玉兔 JSON 容错、黑桃
Cookie 合并是真正的代码修复。

## 2. 包格式

```json
{
  "version": 1,
  "domains": { "<sourceId>": ["https://...", "..."] },
  "rules":   { "<sourceId>": { ...声明式规则... } },
  "sha256": "<规范化 JSON 的 SHA-256>"
}
```

- `domains` 与 `rules` 至少一段非空；只带 `domains` 就是纯换域名。
- `sha256` 口径（`RulePack.parsePack` 实际算法）：
  - 带 `domains` → `sha256(canonical({domains, rules}))`
  - 无 `domains` → `sha256(canonical(rules))`
  - `canonical` = 键排序、无空白、UTF-8，等价 Python
    `json.dumps(obj, sort_keys=True, separators=(',',':'), ensure_ascii=False)`
- 可选签名（`sigAlg`/`keyId`/`signature`，ECDSA P-256），见 `RulePack` 注释。

### 域名池约束（不合规整包被拒）

- 必须 `https`
- 不许 userinfo / query / fragment / 非 443 端口 / IP 字面量 /
  `localhost` 与 `.local/.lan/.internal/.home` 后缀
- 单源 ≤ 32 条，整包 ≤ 128 源，包体 ≤ 5MB

## 3. 生成与发布

```bash
cd yueying
node tools/gen_rulepack.mjs --version 2
# 产物：yueying-rulepack.json（已含 sha256）
cp yueying-rulepack.json rulepack/current.json
git add rulepack/current.json && git commit -m "rulepack v2" && git push
```

可直接用的 URL（GitHub raw）：

```
https://raw.githubusercontent.com/Tommyface/yueying/main/rulepack/current.json
```

国内访问不稳时用 jsDelivr 镜像：

```
https://cdn.jsdelivr.net/gh/Tommyface/yueying@main/rulepack/current.json
```

## 4. 手机上启用

「我的 → 规则包与规则编辑器 → 规则包 URL → 更新」。

启用纪律（`RulePack.update`）：

1. 下载 → `sha256` 校验
2. 版本必须**大于**当前版本（同版本不更新）
3. 结构校验 + 未知源 id 丢弃
4. **逐源真实试解析**（拉一次列表且非空），总时限 60s
5. 全部通过才原子切换；任一步失败 → 旧包继续生效（等于自动回滚）

回滚：「我的 → 规则包 → 回滚上一版」，或删 `files/rules/current.json`。

## 5. 扩展到「真正的插件包」（zip）

当前只支持单 JSON + URL。要支持 zip 与本地文件，按下面扩展：

### 5.1 包结构

```
yueying-sources-v3.zip
├── manifest.json      # version / sha256 / 可选签名
├── domains.json       # 现有 domains 段
├── rules/             # 每个声明式源一个文件
│   ├── heitao.json
│   └── mxdm.json
└── profiles/          # 新增：code: 适配器的可变参数
    ├── chunse.json
    └── yeguo.json
```

`profiles/<id>.json` 存放现在硬编码在 Kotlin 里的东西：

```json
{
  "chunse": {
    "apiBase": "https://mobile.yznmje.com/app-api/v1",
    "segBase": "https://segs.vuvtrnw.com"
  },
  "yeguo": {
    "bodyKey": "……",
    "bodyIv": "……"
  },
  "huangguo": {
    "protocol": "dx150-edge-v1",
    "canon": "huangguoai.com"
  }
}
```

### 5.2 需要的代码改动

| 位置 | 改动 | 量级 |
|---|---|---|
| `RulePack.kt` | 解析 zip（`java.util.zip`，无需新依赖），解出 manifest/rules/domains/profiles | 中 |
| `SourceManifest` | 加 `profile: Map<String,String>` 字段 | 小 |
| 各 `*Adapter.kt` | 把硬编码常量改成 `manifest.profile["xxx"] ?: 默认值` | 按源逐个改 |
| `HomeMinePages.kt` | 规则包区块加「从文件导入」按钮 | 小 |
| `HomeScreen.kt` | 复用现有 `OpenDocument` 通道（已有 4 处） | 小 |

关键设计点：`profiles` 只允许覆盖**白名单键**（域名、路径、UA、协议常量），
不允许任意键 —— 否则等于把适配器逻辑交给包控制。密钥类字段（如
`yeguo.bodyKey`）需要单独评估：能改密文本可以免发版，但也意味着包能
改变解密行为，建议这类字段走签名包。

### 5.3 安全边界（沿用现有纪律）

- zip 逐条目大小上限，防解压炸弹
- 路径不许 `..`、不许绝对路径
- 同一个 `sha256` + 签名校验口径，签名覆盖 zip 内**全部**条目
- 试解析纪律不变：全通过才切换

## 6. 当前状态

- `rulepack/current.json` 已含 4 个源的域名覆盖（chunse / yeguo /
  huangguo / huangguoai），version=1
- 生成器：`tools/gen_rulepack.mjs`
- 未实施：zip 容器、profiles 段、本地文件导入（第 5 节）
