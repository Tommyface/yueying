#!/usr/bin/env python3
"""源清单契约校验（S 批，评审 #3）：纯标准库、离线、秒级。

sources.json 拼写错误此前真机才发现（BuiltinSources 只校验 id 非空，
未知 adapter/模板 options 缺失/重复 id 都静默降级）。本脚本在 CI 与
build_manual 构建前做契约校验，任何一项不过直接失败：

1. id 唯一、格式合法；name 非空；type 合法；enabled 为布尔；
2. baseUrls 非空、均为 https 且 host 合法、无重复；
3. capabilities 均为已知能力且含 LIST/DETAIL/PLAY；
4. adapter 形态合法：template:maccms|jsonapi|rss / rule / code:<key>，
   code key 必须在 SourceRegistry.codeFactories 登记；
   rule 必须有 assets/rules/<id>.json，规则文件不得孤儿；
5. 模板 options 必需项与已知键：jsonapi 必填 listPath/detailPath/
   playPath，maccms 只允许 apiPath/defaultType 且 apiPath 以 / 开头，
   rss 只允许已知键；options 值必须全是字符串；
6. enabled 但无 adapter/旧兼容映射/规则文件的源必须登记在
   UNCONNECTED 登记表并写明原因（未接入不再静默）；
7. codeFactories 每个 key 都被清单使用（防死工厂）；
8. 每个 *Adapter.kt 的类都被其它文件引用（防死适配器进包，
   Xingya/Hongguo 即由此发现并删除）。

用法：python3 tools/check_sources.py
"""
import json
import pathlib
import re
import sys
from urllib.parse import urlparse

ROOT = pathlib.Path(__file__).resolve().parent.parent
SOURCES_JSON = ROOT / "app/src/main/assets/sources.json"
RULES_DIR = ROOT / "app/src/main/assets/rules"
REGISTRY = ROOT / ("app/src/main/java/com/yueying/player/"
                   "data/source/SourceRegistry.kt")
SOURCE_DIR = ROOT / "app/src/main/java/com/yueying/player/data/source"
MAIN_DIR = ROOT / "app/src/main/java"

CAPABILITIES = {"LIST", "SEARCH", "DETAIL", "PLAY", "ARTICLE",
                "RANKINGS", "SUGGESTIONS"}
TYPES = {"api", "html"}
TEMPLATES = {"template:maccms", "template:jsonapi", "template:rss"}
ID_RE = re.compile(r"^[a-z0-9][a-z0-9-]*$")

# 模板 options 契约：必填键 + 允许键（与各适配器实际读取对齐）
JSONAPI_REQUIRED = {"listPath", "detailPath", "playPath"}
JSONAPI_ALLOWED = JSONAPI_REQUIRED | {
    "apiPath", "apiBase", "searchPath", "episodesPath", "itemsPath",
    "searchItemsPath", "episodesJsonPath", "playUrlPath", "coverField",
    "episodeIdField", "episodeTitleField", "categories", "headers",
    "idField", "titleField", "subtitleField", "descFields",
    "detailDataPath", "pageSize", "totalPath",
}
MACCMS_ALLOWED = {"apiPath", "defaultType"}
RSS_ALLOWED = {"headers", "feedPath", "feedUrl", "pagePath", "itemType",
               "categories"}

# enabled 但未接入的源登记表（评审 #3）：id -> 原因。
# 新源未接入必须在此登记，否则校验失败；接入后必须移除登记。
UNCONNECTED = {
    "mirages": "Mirages 合集未接入（911爆料已用 code:mirages 覆盖同模板）",
    "jinguoduanju": "禁果短剧尚未接入适配器",
    "wangguo": "网果/伍果云出口 IP 被封，待真机确认或新域名",
    "huangjia": "黄家短剧尚未接入适配器（内置 LIB 形态待评估）",
    "ezdmw": "E站当前不可达，待恢复或换域名",
    "sorani": "青空次元会员锁定内容不接入（不绕付费）",
    "faguo": "发果云出口 IP 被封，待真机确认或新域名",
}


def fail(errors, msg):
    errors.append(msg)


def parse_registry():
    """从 SourceRegistry.kt 解析 codeFactories key 与旧兼容映射 id。"""
    text = REGISTRY.read_text(encoding="utf-8")
    factories = set(re.findall(r'^\s*"([a-z0-9-]+)"\s+to\s+\{\s*m\s*->',
                               text, re.MULTILINE))
    legacy_block = re.search(r"legacyFactoryKeys\s*=\s*mapOf\((.*?)\)\n",
                             text, re.DOTALL)
    legacy_ids = set()
    if legacy_block:
        legacy_ids = set(re.findall(r'"([a-z0-9-]+)"\s+to\s+"(?:template|code):',
                                    legacy_block.group(1)))
    return factories, legacy_ids


def check_adapter_classes(errors):
    """每个 *Adapter.kt 类必须被其它 .kt 文件引用，防死代码进包。"""
    all_kt = list(MAIN_DIR.rglob("*.kt"))
    texts = {p: p.read_text(encoding="utf-8", errors="ignore")
             for p in all_kt}
    for path in sorted(SOURCE_DIR.glob("*Adapter.kt")):
        m = re.search(r"^class\s+(\w+Adapter)\b",
                      texts[path], re.MULTILINE)
        if not m:
            continue
        cls = m.group(1)
        referenced = any(cls in text for p, text in texts.items()
                         if p != path)
        if not referenced:
            fail(errors, f"死适配器 {path.name}（{cls} 无任何引用），"
                         "删除或在 SourceRegistry 注册")


def main() -> int:
    errors = []
    sources = json.loads(SOURCES_JSON.read_text(encoding="utf-8"))
    if not isinstance(sources, list) or not sources:
        print("FAIL: sources.json 应为非空数组", file=sys.stderr)
        return 1
    factories, legacy_ids = parse_registry()
    if not factories:
        print("FAIL: 未能从 SourceRegistry 解析 codeFactories",
              file=sys.stderr)
        return 1
    rule_files = {p.stem for p in RULES_DIR.glob("*.json")}
    seen_ids = set()
    used_code_keys = set()
    unconnected_found = set()

    for i, s in enumerate(sources):
        where = f"sources[{i}]"
        if not isinstance(s, dict):
            fail(errors, f"{where}: 应为对象")
            continue
        sid = s.get("id")
        if not isinstance(sid, str) or not ID_RE.match(sid or ""):
            fail(errors, f"{where}: id 不合法 {sid!r}")
            continue
        where = f"源 {sid}"
        if sid in seen_ids:
            fail(errors, f"{where}: id 重复")
        seen_ids.add(sid)
        if not isinstance(s.get("name"), str) or not s["name"].strip():
            fail(errors, f"{where}: name 为空")
        if s.get("type") not in TYPES:
            fail(errors, f"{where}: type 不合法 {s.get('type')!r}"
                         f"（允许 {sorted(TYPES)}）")
        if not isinstance(s.get("enabled"), bool):
            fail(errors, f"{where}: enabled 应为布尔")
        enabled = s.get("enabled") is True

        urls = s.get("baseUrls")
        if not isinstance(urls, list) or not urls:
            fail(errors, f"{where}: baseUrls 为空")
            urls = []
        if len(urls) != len(set(urls)):
            fail(errors, f"{where}: baseUrls 有重复")
        for u in urls:
            parsed = urlparse(u) if isinstance(u, str) else None
            if (not parsed or parsed.scheme != "https"
                    or not parsed.hostname or " " in u):
                fail(errors, f"{where}: baseUrl 不合法 {u!r}"
                             "（须为 https 且 host 非空）")

        caps = s.get("capabilities")
        if not isinstance(caps, list) or not caps:
            fail(errors, f"{where}: capabilities 为空")
            caps = []
        unknown = set(caps) - CAPABILITIES
        if unknown:
            fail(errors, f"{where}: 未知能力 {sorted(unknown)}")
        missing = {"LIST", "DETAIL", "PLAY"} - set(caps)
        if missing:
            fail(errors, f"{where}: capabilities 缺 {sorted(missing)}")

        options = s.get("options", {})
        if not isinstance(options, dict) or not all(
                isinstance(k, str) and isinstance(v, str)
                for k, v in options.items()):
            fail(errors, f"{where}: options 须为字符串键值对象")
            options = {}

        adapter = s.get("adapter")
        if adapter is not None and not isinstance(adapter, str):
            fail(errors, f"{where}: adapter 应为字符串")
            adapter = None
        if adapter in TEMPLATES:
            if adapter == "template:jsonapi":
                miss = JSONAPI_REQUIRED - set(options)
                if miss:
                    fail(errors, f"{where}: jsonapi options 缺必填 "
                                 f"{sorted(miss)}")
                extra = set(options) - JSONAPI_ALLOWED
                if extra:
                    fail(errors, f"{where}: jsonapi options 未知键 "
                                 f"{sorted(extra)}")
            elif adapter == "template:maccms":
                extra = set(options) - MACCMS_ALLOWED
                if extra:
                    fail(errors, f"{where}: maccms options 未知键 "
                                 f"{sorted(extra)}")
                api_path = options.get("apiPath")
                if api_path is not None and not api_path.startswith("/"):
                    fail(errors, f"{where}: maccms apiPath 须以 / 开头")
                dtype = options.get("defaultType")
                if dtype is not None and not dtype.isdigit():
                    fail(errors, f"{where}: maccms defaultType 须为数字")
            elif adapter == "template:rss":
                extra = set(options) - RSS_ALLOWED
                if extra:
                    fail(errors, f"{where}: rss options 未知键 "
                                 f"{sorted(extra)}")
        elif adapter == "rule":
            if sid not in rule_files:
                fail(errors, f"{where}: adapter=rule 但缺 "
                             f"assets/rules/{sid}.json")
        elif isinstance(adapter, str) and adapter.startswith("code:"):
            key = adapter[len("code:"):]
            used_code_keys.add(key)
            if key not in factories:
                fail(errors, f"{where}: code:{key} 未在 SourceRegistry "
                             "codeFactories 登记")
        elif adapter is not None:
            fail(errors, f"{where}: adapter 不合法 {adapter!r}")
        elif enabled and sid not in legacy_ids and sid not in rule_files:
            # enabled 未接入：必须登记原因
            unconnected_found.add(sid)
            if sid not in UNCONNECTED:
                fail(errors, f"{where}: enabled 但未接入且未在 "
                             "tools/check_sources.py UNCONNECTED 登记原因")

    # 登记表不得过期：已接入/已禁用/已删除的源要移除登记
    for sid in sorted(set(UNCONNECTED) - unconnected_found):
        fail(errors, f"UNCONNECTED 登记过期：{sid} 已接入/禁用/删除，"
                     "请移除登记")
    # 死工厂：登记了却没源使用
    for key in sorted(factories - used_code_keys):
        fail(errors, f"codeFactories 死工厂 code:{key} 无源使用，"
                     "删除登记或接入源")
    # 孤儿规则文件
    rule_sources = {s["id"] for s in sources
                    if isinstance(s, dict) and s.get("adapter") == "rule"}
    for rid in sorted(rule_files - rule_sources):
        fail(errors, f"孤儿规则文件 assets/rules/{rid}.json "
                     "无对应 adapter=rule 的源")

    check_adapter_classes(errors)

    if errors:
        for e in errors:
            print(f"FAIL: {e}", file=sys.stderr)
        return 1
    enabled_n = sum(1 for s in sources if s.get("enabled"))
    print(f"check_sources ok: {len(sources)} 源（启用 {enabled_n}、"
          f"未接入登记 {len(unconnected_found)}、"
          f"code 工厂 {len(factories)} 全部在用），契约合法")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
