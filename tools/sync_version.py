#!/usr/bin/env python3
"""版本号单一来源同步（P0-3）。

唯一可改处：仓库根 version.properties（versionName/versionCode）。
本脚本把它们生成到 app/src/main/java/com/yueying/player/AppVersion.kt，
供 UI/版本检查使用；Gradle 与 build_manual.py 直接读 version.properties，
不依赖生成文件。改完 version.properties 必须跑一次本脚本并提交生成文件。

用法：
  python3 tools/sync_version.py           # 生成/更新 AppVersion.kt
  python3 tools/sync_version.py --check   # 只校验不写文件（CI/手动流水线门禁）
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
PROPS = ROOT / "version.properties"
GENERATED = ROOT / "app/src/main/java/com/yueying/player/AppVersion.kt"


def read_version(props_path: pathlib.Path = PROPS) -> tuple[str, int]:
    values: dict[str, str] = {}
    for line in props_path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    name = values.get("versionName", "")
    code_raw = values.get("versionCode", "")
    if not re.fullmatch(r"\d+\.\d+\.\d+", name):
        raise SystemExit(f"version.properties: versionName 须为 x.y.z，实际 {name!r}")
    if not code_raw.isdigit() or int(code_raw) <= 0:
        raise SystemExit(f"version.properties: versionCode 须为正整数，实际 {code_raw!r}")
    major, minor, patch = (int(p) for p in name.split("."))
    expected = major * 10000 + minor * 100 + patch
    if int(code_raw) != expected:
        raise SystemExit(
            f"version.properties: versionCode 应为 {expected}"
            f"（major*10000+minor*100+patch），实际 {code_raw}")
    return name, int(code_raw)


def render(name: str, code: int) -> str:
    return f'''package com.yueying.player

/**
 * 由 tools/sync_version.py 从 version.properties 生成，禁止手改（P0-3）。
 * 发版只改 version.properties，再跑 `python3 tools/sync_version.py`。
 */
object AppVersion {{
    const val NAME: String = "{name}"
    const val CODE: Int = {code}
}}
'''


def main() -> int:
    name, code = read_version()
    expected = render(name, code)
    if "--check" in sys.argv[1:]:
        actual = GENERATED.read_text(encoding="utf-8") if GENERATED.exists() else ""
        if actual != expected:
            print("FAIL: AppVersion.kt 与 version.properties 不一致，"
                  "请跑 python3 tools/sync_version.py", file=sys.stderr)
            return 1
        print(f"version ok: {name} ({code})")
        return 0
    GENERATED.parent.mkdir(parents=True, exist_ok=True)
    GENERATED.write_text(expected, encoding="utf-8")
    print(f"AppVersion.kt <- version.properties: {name} ({code})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
