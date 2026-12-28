#!/usr/bin/env python3
"""样本 golden 门禁的轻量校验（P0-4），纯标准库、离线、秒级。

真正的解析回归在 JVM 单测 GoldenSamplesTest（ci.sh 一并跑）；本脚本先做
不依赖工具链的检查，任何机器/CI 都能跑：
1. 样本文件齐全（MacCMS 模板 + 启用中的规则源 heitao/hanxiaoquan/mxdm）；
2. expected.json 结构合法、条目非空；
3. 样本脱敏：不得出现真实域名/凭据形态（只允许 example.invalid 等占位，
   不得含 cookie/token/password 赋值）；
4. 内置规则 JSON 可解析、list/detail/play 三段齐全、正则过安全闸
   （与 DeclarativeAdapter.isSafeRegex 同口径的近似检查）；
5. 版本号单一来源一致（sync_version --check）。

用法：python3 tools/golden_check.py
"""
import json
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
RULE_IDS = ["heitao", "hanxiaoquan", "mxdm"]  # jcydm 已禁用，不入样本门禁
ALLOWED_HOSTS = ("example.invalid", "cdn.example.invalid",
                 "cdn2.example.invalid")
SECRET_RE = re.compile(
    r"(cookie|token|password|passwd|secret|authorization)\s*[:=]\s*[^\s\"',}]{4,}",
    re.IGNORECASE)
URL_RE = re.compile(r"https?://([A-Za-z0-9.-]+)")


def fail(msg: str) -> None:
    print(f"FAIL: {msg}", file=sys.stderr)
    raise SystemExit(1)


def check_sample_file(path: pathlib.Path) -> str:
    if not path.exists():
        fail(f"样本缺失: {path.relative_to(ROOT)}")
    text = path.read_text(encoding="utf-8")
    if SECRET_RE.search(text):
        fail(f"样本疑似含凭据（脱敏要求）: {path.relative_to(ROOT)}")
    for host in URL_RE.findall(text):
        if host not in ALLOWED_HOSTS:
            fail(f"样本含非占位域名 {host}: {path.relative_to(ROOT)}"
                 "（脱敏样本只允许 example.invalid）")
    return text


def is_safe_regex(pattern: str) -> bool:
    if not pattern or len(pattern) > 256:
        return False
    if re.search(r"\\[1-9]", pattern):
        return False
    if any(x in pattern for x in ("(?=", "(?!", "(?<=", "(?<!")):
        return False
    if re.search(r"\([^()]*[+*][^()]*\)\s*[+*{]", pattern):
        return False
    return True


def main() -> int:
    # 1-3) MacCMS 样本
    maccms = ROOT / "samples/maccms"
    for name in ("categories.json", "page.json", "detail.json"):
        json.loads(check_sample_file(maccms / name))
    expected = json.loads(check_sample_file(maccms / "expected.json"))
    if not expected.get("categories") or not expected["page"].get("items") \
            or not expected["detail"].get("lines"):
        fail("samples/maccms/expected.json 期望为空")

    # 1-4) 规则源样本 + 内置规则
    for rule_id in RULE_IDS:
        rule_path = ROOT / f"app/src/main/assets/rules/{rule_id}.json"
        rule = json.loads(rule_path.read_text(encoding="utf-8"))
        for section in ("list", "detail", "play"):
            if section not in rule:
                fail(f"规则 {rule_id} 缺少 {section} 段")

        def walk(obj, key=None):
            if isinstance(obj, dict):
                for k, v in obj.items():
                    walk(v, k)
            elif isinstance(obj, list):
                for v in obj:
                    walk(v, key)
            elif isinstance(obj, str) and key in ("idRegex", "playRegex"):
                if not is_safe_regex(obj):
                    fail(f"规则 {rule_id} 的 {key} 正则不合规: {obj!r}")
        walk(rule)

        sample_dir = ROOT / f"samples/rules/{rule_id}"
        for name in ("list.html", "detail.html"):
            check_sample_file(sample_dir / name)
        expected = json.loads(check_sample_file(sample_dir / "expected.json"))
        if not expected.get("list") or not expected["detail"].get("episodes") \
                or not expected.get("play"):
            fail(f"samples/rules/{rule_id}/expected.json 期望为空")
        for play_file in expected["play"]:
            check_sample_file(sample_dir / play_file)

    # 5) 版本单一来源
    r = subprocess.run(
        [sys.executable, str(ROOT / "tools/sync_version.py"), "--check"],
        capture_output=True, text=True)
    if r.returncode != 0:
        fail(r.stderr.strip() or "version 同步校验失败")

    print("golden_check ok: MacCMS + "
          + "/".join(RULE_IDS) + " 样本齐全、脱敏、规则结构合法、版本一致")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
