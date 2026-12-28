# 样本 golden 回归（P0-4）

改规则（`app/src/main/assets/rules/*.json`）、MacCMS 模板或声明式引擎前，
**先跑样本回归**，不过不发版：

```bash
./ci.sh            # 离线：结构校验 + JVM 单测（含本目录 golden 回归）
./ci.sh --quick    # 只做秒级结构/脱敏/版本校验
```

## 覆盖范围

| 目录 | 对象 | 样本 |
|---|---|---|
| `maccms/` | MacCMS 模板 `parseCategories/parsePage/parseDetail` | categories/page/detail JSON |
| `rules/heitao/` | 黑桃规则（player_aaaa encrypt=1/2 解码） | list/detail/play HTML |
| `rules/hanxiaoquan/` | 韩小圈规则（playRegex 直取 m3u8） | list/detail/play HTML |
| `rules/mxdm/` | MX动漫规则（卡片即链接） | list/detail/play HTML |

jcydm 规则已禁用，不入样本门禁；重新启用时按同结构补样本。
期望结果在各目录 `expected.json`，断言在
`app/src/test/java/com/yueying/player/GoldenSamplesTest.kt`。

## 脱敏纪律

- 样本为**构造数据**：域名一律 `example.invalid`（含 cdn 子域），
  标题/简介虚构，不抓真实站点页面入库；
- 不得含 cookie/token/password 等凭据形态，`tools/golden_check.py` 会拦截；
- 需要新形态样本时，先按真实结构手工构造等价样本（保留选择器命中的
  DOM 结构与字段名，替换全部文本/链接），再更新 `expected.json`。

## 更新期望

站点结构变化导致解析结果合理变化时：先确认新结果是对的（联网自测
`selftest/` 或真机），再同步改样本与 `expected.json`，并在提交说明里
写清变化原因。禁止为了让测试变绿直接改期望掩盖解析回归。
