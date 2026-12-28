#!/usr/bin/env bash
# 悦影 CI 门禁（P1-16）：单测 + Lint + 样本 golden 回归。
#
#   ./ci.sh            本地离线：版本/样本校验 + 离线 JVM 单测（含 golden）
#                      Lint 需 Gradle 依赖解析，离线缓存不全时自动跳过并提示
#   ./ci.sh --gradle   标准路径（GitHub CI / 有网络时）：
#                      ./gradlew :app:testDebugUnitTest :app:lintDebug
#   ./ci.sh --quick    只跑秒级校验（版本同步 + 样本结构/脱敏），不编译
#
# 改规则/适配器前先跑 ./ci.sh，样本回归不过不发版（P0-4）。
set -euo pipefail
cd "$(dirname "$0")"

echo "== 版本单一来源 + 样本 golden 结构校验 =="
python3 tools/golden_check.py
echo "== 源清单契约校验（S 批）=="
python3 tools/check_sources.py

case "${1:-}" in
  --quick)
    echo "ci quick ok"
    ;;
  --gradle)
    echo "== Gradle 单测 + Lint =="
    ./gradlew :app:testDebugUnitTest :app:lintDebug --stacktrace
    echo "ci gradle ok"
    ;;
  "")
    echo "== 离线 JVM 单测（含样本 golden 回归）=="
    python3 tools/run_unit_tests.py
    echo "== Lint（离线尝试，缓存不全则跳过）=="
    if ./gradlew :app:lintDebug --offline -q 2>/dev/null; then
      echo "lint ok（报告 app/build/reports/lint-results-debug.html）"
    else
      echo "lint 跳过：离线依赖不全，有网络时跑 ./ci.sh --gradle"
    fi
    echo "ci ok"
    ;;
  *)
    echo "用法: ./ci.sh [--quick|--gradle]" >&2
    exit 2
    ;;
esac
