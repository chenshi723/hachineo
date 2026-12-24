#!/usr/bin/env bash
# Lean 4 <-> Real Code Differential Verification Runner (Track 3)
# Executes all 5 mathematically verified Lean 4 models as executable Oracles (`lean --run`)
# against real production Java and Node.js code on thousands of randomized + boundary inputs.
#
# Usage:
#   bash verify/diff/run.sh [--rebuild] [--strict | --strict-all] [pair-filter]
# Exit codes:
#   0 : All selected pairs passed (ALIGNED_PASS or within pinned v0.2.16 BASELINE_DRIFT)
#   1 : New divergence / regression detected (or any drift under --strict-all)
#   2 : Tool, compilation, CLI, or runtime error
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
DIFF_DIR="$ROOT/verify/diff"
FORMAL_DIR="$ROOT/formal"
JAVA_MODEL_DIR="$ROOT/android/java/ha/chi/neo/ui/model"
SCRATCH="${VERIFY_SCRATCH:-${XDG_CACHE_HOME:-$HOME/.cache}/hachineo-verify/diff}"
export VERIFY_SCRATCH="$SCRATCH"

REBUILD=0
STRICT=0
STRICT_ALL=0
FILTER=""

for arg in "$@"; do
  case "$arg" in
    --rebuild) REBUILD=1 ;;
    --strict) STRICT=1 ;;
    --strict-all) STRICT_ALL=1 ;;
    -h|--help)
      sed -n '2,11p' "$0"
      exit 0
      ;;
    --*)
      echo "ERROR: unknown option: $arg" >&2
      exit 2
      ;;
    *)
      if [ -n "$FILTER" ]; then
        echo "ERROR: unexpected extra positional argument: $arg" >&2
        exit 2
      fi
      FILTER="$arg"
      ;;
  esac
done

for tool in lean java javac node python3; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "ERROR: required tool not found in PATH: $tool" >&2
    exit 2
  fi
done

mkdir -p "$SCRATCH/olean" "$SCRATCH/jclasses" "$SCRATCH/data" || exit 2

MODE_LABEL="report"
DRIVER_ARGS=()
if [ "$STRICT_ALL" -eq 1 ]; then
  MODE_LABEL="strict-all"
  DRIVER_ARGS=(--strict-all)
elif [ "$STRICT" -eq 1 ]; then
  MODE_LABEL="strict"
  DRIVER_ARGS=(--strict)
fi

echo "================================================================"
echo " Lean 4 <-> Real Code Differential Testing Campaign (5 Pairs)"
echo " Mode : $MODE_LABEL${FILTER:+ (filter=$FILTER)}"
echo " Lean : $(lean --version)"
echo " Java : $(java -version 2>&1 | head -n 1)"
echo " Node : $(node -v)"
echo "================================================================"

# 1. Compile unmodified formal/*.lean -> scratch/diff/olean/*.olean (cached unless --rebuild or newer)
LEAN_LIBDIR="$(lean --print-libdir)" || { echo "ERROR: lean --print-libdir failed" >&2; exit 2; }
for mod in PermModeScopeTracker PageWindowReducer Sched BusReplay PathGuard; do
  src="$FORMAL_DIR/$mod.lean"
  out="$SCRATCH/olean/$mod.olean"
  if [ "$REBUILD" -eq 1 ] || [ ! -f "$out" ] || [ "$src" -nt "$out" ]; then
    echo "▸ Building $mod.olean from unmodified formal/$mod.lean ..."
    if ! lean -o "$out" "$src" >/dev/null; then
      echo "ERROR: failed to compile formal/$mod.lean" >&2
      exit 2
    fi
  fi
done

# Rebuild cached oracle_sched.olean automatically whenever oracle_sched.lean or Sched.olean is newer
ORACLE_SCHED_SRC="$DIFF_DIR/oracle_sched.lean"
ORACLE_SCHED_OUT="$SCRATCH/olean/oracle_sched.olean"
if [ "$REBUILD" -eq 1 ] || [ ! -f "$ORACLE_SCHED_OUT" ] || [ "$ORACLE_SCHED_SRC" -nt "$ORACLE_SCHED_OUT" ] || [ "$SCRATCH/olean/Sched.olean" -nt "$ORACLE_SCHED_OUT" ]; then
  echo "▸ Building oracle_sched.olean from verify/diff/oracle_sched.lean ..."
  if ! LEAN_PATH="$SCRATCH/olean:$LEAN_LIBDIR" lean -o "$ORACLE_SCHED_OUT" "$ORACLE_SCHED_SRC" >/dev/null; then
    echo "ERROR: failed to compile verify/diff/oracle_sched.lean" >&2
    exit 2
  fi
fi

# 2. Compile real production Java models + differential drivers -> scratch/diff/jclasses
echo "▸ Compiling real Java ui/model classes + diff drivers ..."
if ! javac --release 17 -encoding UTF-8 -d "$SCRATCH/jclasses" "$JAVA_MODEL_DIR"/*.java; then
  echo "ERROR: failed to compile Java ui/model classes" >&2
  exit 2
fi
if ! javac --release 17 -encoding UTF-8 -cp "$SCRATCH/jclasses" -d "$SCRATCH/jclasses" \
  "$DIFF_DIR/PermModeDriver.java" \
  "$DIFF_DIR/PageWindowDriver.java"; then
  echo "ERROR: failed to compile Java diff drivers" >&2
  exit 2
fi

# Name|Script|Description
PAIRS=(
  "PermModeScopeTracker|diff_perm_mode.py|PermModeScopeTracker.lean <-> PermModeScopeTracker.java"
  "PageWindowReducer|diff_page_window.py|PageWindowReducer.lean <-> PageWindowReducer.java"
  "Sched|diff_sched.py|Sched.lean <-> gateway/gw/sched.mjs"
  "BusReplay|diff_bus_replay.py|BusReplay.lean <-> gateway/gw/bus.mjs"
  "PathGuard|diff_pathguard.py|PathGuard.lean <-> gateway/gw/pathguard.mjs"
)

ALIGNED_LIST=()
DRIFT_LIST=()
DIVERGENCE_LIST=()
TOOL_ERR_LIST=()
SUMMARY_ROWS=()
RAN_CNT=0
ANY_RC1=0

FILTER_LC="$(printf '%s' "$FILTER" | tr '[:upper:]' '[:lower:]')"
TOTAL_PAIRS="${#PAIRS[@]}"
IDX=0

for entry in "${PAIRS[@]}"; do
  IDX=$((IDX + 1))
  IFS='|' read -r name script desc <<< "$entry"
  if [ -n "$FILTER_LC" ]; then
    hay_lc="$(printf '%s %s' "$name" "$script" | tr '[:upper:]' '[:lower:]')"
    case "$hay_lc" in
      *"$FILTER_LC"*) ;;
      *) continue ;;
    esac
  fi

  RAN_CNT=$((RAN_CNT + 1))
  echo ""
  echo "▸ [Pair $IDX/$TOTAL_PAIRS] $desc"

  pair_log="$SCRATCH/data/pair_${name}.log"
  : > "$pair_log"
  python3 "$DIFF_DIR/$script" ${DRIVER_ARGS[@]+"${DRIVER_ARGS[@]}"} >"$pair_log" 2>&1
  rc=$?
  cat "$pair_log"

  status_line="$(grep -E '^STATUS: ' "$pair_log" | tail -n 1 || true)"
  if [ "$rc" -eq 2 ] || [ -z "$status_line" ]; then
    cls="TOOL_ERROR"
    TOOL_ERR_LIST+=("$name")
    SUMMARY_ROWS+=("$(printf '  %-22s %-26s rc=%d %s' "$name" "$cls" "$rc" "${status_line:-missing STATUS line}")")
  elif [ "$rc" -eq 1 ] || [[ "$status_line" == STATUS:\ DIVERGENCE_FAIL* ]]; then
    [ "$rc" -eq 1 ] && ANY_RC1=1
    cls="NEW_DIVERGENCE"
    DIVERGENCE_LIST+=("$name")
    SUMMARY_ROWS+=("$(printf '  %-22s %-26s %s' "$name" "$cls" "$status_line")")
  elif [ "$rc" -eq 0 ] && [[ "$status_line" == STATUS:\ ALIGNED_PASS* ]]; then
    cls="ALIGNED_PASS"
    ALIGNED_LIST+=("$name")
    SUMMARY_ROWS+=("$(printf '  %-22s %-26s %s' "$name" "$cls" "$status_line")")
  elif [ "$rc" -eq 0 ] && [[ "$status_line" == STATUS:\ BASELINE_DRIFT* ]]; then
    cls="BASELINE_DRIFT (v0.2.16)"
    DRIFT_LIST+=("$name")
    SUMMARY_ROWS+=("$(printf '  %-22s %-26s %s' "$name" "$cls" "$status_line")")
  else
    cls="TOOL_ERROR"
    TOOL_ERR_LIST+=("$name")
    SUMMARY_ROWS+=("$(printf '  %-22s %-26s rc=%d %s' "$name" "$cls" "$rc" "$status_line")")
  fi
done

if [ "$RAN_CNT" -eq 0 ]; then
  echo "ERROR: no differential pair matched filter: '$FILTER'" >&2
  exit 2
fi

fmt_list() {
  if [ "$#" -gt 0 ]; then
    printf '%d (%s)' "$#" "$*"
  else
    printf '0'
  fi
}

echo ""
echo "================================================================"
echo " Lean 4 <-> Real Code Differential Summary (mode=$MODE_LABEL)"
echo "----------------------------------------------------------------"
for row in "${SUMMARY_ROWS[@]}"; do
  echo "$row"
done
echo "----------------------------------------------------------------"
echo "  ALIGNED_PASS            : $(fmt_list ${ALIGNED_LIST[@]+"${ALIGNED_LIST[@]}"})"
echo "  BASELINE_DRIFT (v0.2.16): $(fmt_list ${DRIFT_LIST[@]+"${DRIFT_LIST[@]}"})"
echo "  NEW_DIVERGENCE          : $(fmt_list ${DIVERGENCE_LIST[@]+"${DIVERGENCE_LIST[@]}"})"
echo "  TOOL_ERROR              : $(fmt_list ${TOOL_ERR_LIST[@]+"${TOOL_ERR_LIST[@]}"})"
echo "================================================================"

if [ "${#TOOL_ERR_LIST[@]}" -gt 0 ]; then
  exit 2
fi
if [ "${#DIVERGENCE_LIST[@]}" -gt 0 ] && { [ "$STRICT" -eq 1 ] || [ "$STRICT_ALL" -eq 1 ] || [ "$ANY_RC1" -eq 1 ]; }; then
  exit 1
fi
exit 0
