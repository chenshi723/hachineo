#!/bin/sh
# 校验 hachineo/formal/ 下的全部 Lean 4 形式化模型（要求工具链版本与 formal/lean-toolchain 一致、零错误、零警告、零 sorry）。
# 注意：本脚本仅检验 Lean 形式化模型本身的内核正确性（规格基线 v0.2.16），不等同于生产 JS/Java 实现回归测试；
# 实现回归请另行运行 `node scripts/test.mjs lean4 verify-5track`、`sh scripts/java-tests.sh` 与 `sh verify/pbt/run.sh --strict`。
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TOOLCHAIN_FILE="$ROOT/formal/lean-toolchain"

if [ ! -f "$TOOLCHAIN_FILE" ]; then
  echo "✗ 缺少工具链锁定文件：$TOOLCHAIN_FILE" >&2
  exit 1
fi
TOOLCHAIN=$(tr -d ' \t\r\n' < "$TOOLCHAIN_FILE")
EXPECTED_VER=$(printf '%s' "$TOOLCHAIN" | sed -n 's/^leanprover\/lean4:v//p')
if [ -z "$EXPECTED_VER" ]; then
  echo "✗ 无法解析 formal/lean-toolchain（期望 leanprover/lean4:vX.Y.Z，实际：$TOOLCHAIN）" >&2
  exit 1
fi

# 工具解析优先级：显式 LEAN_BIN -> PATH (`command -v lean`) -> ~/.hachineo/bin/lean
if [ -n "${LEAN_BIN:-}" ]; then
  RESOLVED_LEAN="$LEAN_BIN"
elif command -v lean >/dev/null 2>&1; then
  RESOLVED_LEAN=$(command -v lean)
else
  RESOLVED_LEAN="$HOME/.hachineo/bin/lean"
fi

if [ ! -x "$RESOLVED_LEAN" ]; then
  echo "✗ 未找到可执行的 lean（解析路径：$RESOLVED_LEAN；请检查 PATH 或 ~/.hachineo/bin/lean，或显式设置 LEAN_BIN）" >&2
  exit 1
fi

ACTUAL_VER_LINE=$("$RESOLVED_LEAN" --version)
echo "▸ Lean toolchain: $TOOLCHAIN"
echo "▸ Lean binary:    $RESOLVED_LEAN"
echo "▸ Lean version:   $ACTUAL_VER_LINE"

case "$ACTUAL_VER_LINE" in
  *"version $EXPECTED_VER,"*|*"version $EXPECTED_VER)"*|*"version $EXPECTED_VER "*)
    ;;
  *)
    echo "✗ Lean 版本不匹配：formal/lean-toolchain 锁定为 v$EXPECTED_VER，实际输出：$ACTUAL_VER_LINE" >&2
    exit 1
    ;;
esac

COUNT=0
for f in "$ROOT/formal/"*.lean; do
  [ -f "$f" ] || continue
  COUNT=$((COUNT + 1))
  echo "▸ Verifying $(basename "$f") ..."
  OUT=$("$RESOLVED_LEAN" "$f" 2>&1)
  printf '%s\n' "$OUT"
  if printf '%s\n' "$OUT" | grep -q 'sorryAx'; then
    echo "✗ 检测到 sorryAx：$f" >&2
    exit 1
  fi
  if printf '%s\n' "$OUT" | grep -Eq '(^|: )warning:'; then
    echo "✗ 检测到 Lean 编译警告：$f" >&2
    exit 1
  fi
done

if [ "$COUNT" -ne 9 ]; then
  echo "✗ 期望校验 9 个 Lean 模型，实际发现 $COUNT 个" >&2
  exit 1
fi
echo "✓ 全部 $COUNT 个 Lean 4 形式化模型已通过内核验证（v$EXPECTED_VER 版本匹配、零警告、零 sorry；实现回归请另跑 node scripts/test.mjs lean4 与 sh scripts/java-tests.sh）"
