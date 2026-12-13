#!/usr/bin/env bash
# 防假通过测试护栏：校验 Go / Python / Gradle 测试不仅退出码为 0，且实际执行数 >= 预期数。
set -euo pipefail

mode="${1:-}"
shift || true

case "$mode" in
  go)
    # 用法: TEST_RUNNER_GUARDS.sh go <dir> <regex> <min_executed_tests>
    dir="$1"; regex="$2"; min_count="$3"
    out="$(cd "$dir" && go test -v -count=1 -run "$regex" . 2>&1)" || { echo "$out"; exit 1; }
    echo "$out"
    if echo "$out" | grep -q "testing: warning: no tests to run"; then
      echo "ERROR: go test matched ZERO tests for regex: $regex" >&2
      exit 2
    fi
    passed="$(echo "$out" | grep -cE '^--- PASS: ' || true)"
    if [ "$passed" -lt "$min_count" ]; then
      echo "ERROR: expected >= ${min_count} PASS tests, actually ran ${passed}" >&2
      exit 3
    fi
    echo "GUARD_OK: Go executed and passed ${passed} tests (min=${min_count})."
    ;;
  py)
    # 用法: TEST_RUNNER_GUARDS.sh py <dir> <module_or_test> <min_executed_tests>
    dir="$1"; target="$2"; min_count="$3"
    out="$(cd "$dir" && python3 -m unittest -v "$target" 2>&1)" || { echo "$out"; exit 1; }
    echo "$out"
    ran="$(echo "$out" | sed -nE 's/^Ran ([0-9]+) tests? in.*/\1/p' | tail -n 1)"
    if [ -z "$ran" ] || [ "$ran" -lt "$min_count" ]; then
      echo "ERROR: expected >= ${min_count} Python tests, actually ran ${ran:-0}" >&2
      exit 3
    fi
    echo "GUARD_OK: Python executed and passed ${ran} tests (min=${min_count})."
    ;;
  *)
    echo "Usage: $0 {go <dir> <regex> <min_count> | py <dir> <target> <min_count>}" >&2
    exit 64
    ;;
esac
