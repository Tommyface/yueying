#!/usr/bin/env python3
"""CI 失败摘要：把关键错误行发成 ::error annotation。

公开仓 annotation 可经 GitHub 公开 API 无登录读取，助手据此定位修复，
不必下载日志 zip。逻辑放仓库里（ci.yml 只调用本脚本），后续调整
提取规则可直接推送，不必再改 workflow。

提取优先级（总长 ≤6000 字符，annotation 上限内）：
1. Kotlin 编译错误行（e: file://...）与 Lint/测试失败行
2. FAILURE: 段开头（去掉冗长 stacktrace）
"""
import pathlib
import re

LOG = pathlib.Path("/tmp/ci.log")
text = LOG.read_text(errors="ignore") if LOG.exists() else "no log"
lines = text.splitlines()

picked = []
for ln in lines:
    if re.match(r"e: file://", ln) or "error:" in ln[:80] and ".kt" in ln:
        picked.append(ln.strip())
    elif re.match(r".*(FAILED|tests? failed|Lint found|Execution failed for task)", ln):
        picked.append(ln.strip())

# 去重保序
seen = set()
uniq = []
for ln in picked:
    if ln not in seen:
        seen.add(ln)
        uniq.append(ln)

parts = []
if uniq:
    parts.append("\n".join(uniq[:60]))

# 单测失败详情：解析 JUnit XML 的 failure message（日志里只有
# 测试名，断言详情在报告里）
import glob
import xml.etree.ElementTree as ET

details = []
for path in sorted(glob.glob(
        "app/build/test-results/**/TEST-*.xml", recursive=True)):
    try:
        root = ET.parse(path).getroot()
    except Exception:
        continue
    for tc in root.iter("testcase"):
        for fail in list(tc.iter("failure")) + list(tc.iter("error")):
            msg = (fail.get("message") or "").strip()
            body = (fail.text or "").strip().splitlines()
            details.append(
                f"{tc.get('classname')}.{tc.get('name')}: {msg}\n"
                + "\n".join(body[:4]))
if details:
    parts.append("\n".join(details)[:3500])
i = text.rfind("FAILURE:")
if i >= 0:
    # FAILURE 段只取到 * Exception is: 之前，stacktrace 无定位价值
    seg = text[i:i + 3000]
    j = seg.find("* Exception is:")
    if j > 0:
        seg = seg[:j]
    parts.append(seg.strip())
if not parts:
    parts.append(text[-3000:])

s = "\n---\n".join(parts)[:6000]
s = s.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
print(f"::error title=CI failure::{s}")
