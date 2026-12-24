#!/usr/bin/env bash
# run.sh — Master runner for Track 5 Z3 SMT formal policy verification
# and historical (pre-fix v0.2.16) real-code PoC verification.
#
# Usage:
#   bash verify/z3/run.sh [--strict]
# Exit codes:
#   0 : All 4 SMT models match expected sat/unsat counts (and in --strict, all 4 historical PoCs remain blocked)
#   1 : SMT model count drift, or historical PoC unexpectedly passed in --strict mode (regression)
#   2 : Z3/Node tool error or non-assertion runtime crash
set -uo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
SCRATCH="${VERIFY_SCRATCH:-${XDG_CACHE_HOME:-$HOME/.cache}/hachineo-verify/z3}"
export VERIFY_SCRATCH="$SCRATCH"
LOG_DIR="$SCRATCH/logs"

STRICT=0
for arg in "$@"; do
  case "$arg" in
    --strict) STRICT=1 ;;
    -h|--help)
      sed -n '2,10p' "$0"
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

for tool in z3 node; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "ERROR: required tool not found in PATH: $tool" >&2
    exit 2
  fi
done

mkdir -p "$LOG_DIR" || exit 2

echo "=================================================================="
echo "HachiNeo Track 5 — Z3 Formal Policy Verification Suite"
echo "  Mode: $([ "$STRICT" -eq 1 ] && echo strict || echo report)"
echo "  Z3:   $(z3 --version)"
echo "  Node: $(node --version)"
echo "  Java: $(java -version 2>&1 | head -n 1 || echo n/a)"
echo "=================================================================="

# ── Phase 1: SMT-LIB2 Formal Policy Models (exact sat/unsat regression check) ──
# ModelFile|Label|ExpSat|ExpUnsat
SMT_MODELS=(
  "01_cc_guard.smt2|01_cc_guard|12|1"
  "02_cc_seal.smt2|02_cc_seal|4|1"
  "03_access_devside.smt2|03_access_devside|5|5"
  "05_pathguard.smt2|05_pathguard|5|1"
)

echo ""
echo "── Phase 1/2: Z3 SMT2 Policy Models (4 models) ──"
printf "  %-20s %-18s %8s %8s %8s  %s\n" "MODEL" "STATUS" "SAT" "UNSAT" "UNKNOWN" "EXPECTED"
printf "  %-20s %-18s %8s %8s %8s  %s\n" "--------------------" "------------------" "--------" "--------" "--------" "-------------"

SMT_PASS_CNT=0
SMT_DRIFT_CNT=0
TOOL_ERR_CNT=0

for entry in "${SMT_MODELS[@]}"; do
  IFS='|' read -r file label exp_sat exp_unsat <<< "$entry"
  smt_log="$LOG_DIR/${label}.smt.log"
  : > "$smt_log"

  z3 "$DIR/$file" >"$smt_log" 2>&1
  rc=$?

  if [ "$rc" -ne 0 ] || grep -qE '^\(error ' "$smt_log"; then
    TOOL_ERR_CNT=$((TOOL_ERR_CNT + 1))
    printf "  %-20s %-18s %8s %8s %8s  sat=%s unsat=%s\n" "$label" "TOOL_ERROR(rc=$rc)" "-" "-" "-" "$exp_sat" "$exp_unsat"
    tail -n 15 "$smt_log" >&2
    continue
  fi

  got_sat="$(grep -cx 'sat' "$smt_log" || true)"
  got_unsat="$(grep -cx 'unsat' "$smt_log" || true)"
  got_unk="$(grep -cx 'unknown' "$smt_log" || true)"
  got_sat="${got_sat:-0}"
  got_unsat="${got_unsat:-0}"
  got_unk="${got_unk:-0}"

  if [ "$got_sat" -eq "$exp_sat" ] && [ "$got_unsat" -eq "$exp_unsat" ] && [ "$got_unk" -eq 0 ]; then
    SMT_PASS_CNT=$((SMT_PASS_CNT + 1))
    printf "  %-20s %-18s %8d %8d %8d  sat=%s unsat=%s\n" "$label" "MATCH_PASS" "$got_sat" "$got_unsat" "$got_unk" "$exp_sat" "$exp_unsat"
  else
    SMT_DRIFT_CNT=$((SMT_DRIFT_CNT + 1))
    printf "  %-20s %-18s %8d %8d %8d  sat=%s unsat=%s\n" "$label" "MODEL_COUNT_DRIFT" "$got_sat" "$got_unsat" "$got_unk" "$exp_sat" "$exp_unsat"
  fi
done

# ── Phase 2: Pre-fix v0.2.16 Real-Code PoC Scripts (must stay blocked on patched prod) ──
# Script|TargetDesc
POC_SCRIPTS=(
  "verify_cc_guard.mjs|cc-guard.mjs"
  "verify_cc_seal.mjs|cc-seal.mjs + claudeseal.mjs"
  "verify_access_devside.mjs|access.mjs + devside.mjs + server.mjs"
  "verify_pathguard.mjs|pathguard.mjs + files.mjs"
)

echo ""
echo "── Phase 2/2: Pre-fix v0.2.16 PoC Scripts on Patched Production (4 scripts) ──"
printf "  %-28s %-24s %s\n" "SCRIPT" "STATUS" "DETAIL"
printf "  %-28s %-24s %s\n" "----------------------------" "------------------------" "----------------------------------"

POC_BLOCKED_CNT=0
UNEXPECTED_POC_CNT=0

for entry in "${POC_SCRIPTS[@]}"; do
  IFS='|' read -r script desc <<< "$entry"
  poc_log="$LOG_DIR/${script%.mjs}.poc.log"
  : > "$poc_log"

  node "$DIR/$script" >"$poc_log" 2>&1
  rc=$?

  if [ "$rc" -eq 0 ]; then
    UNEXPECTED_POC_CNT=$((UNEXPECTED_POC_CNT + 1))
    printf "  %-28s %-24s %s\n" "$script" "UNEXPECTED_POC_PASS" "REGRESSION: historical PoC succeeded on $desc!"
    tail -n 15 "$poc_log" >&2
  elif grep -qE 'z3 failed:|SyntaxError|ReferenceError|TypeError|ERR_MODULE_NOT_FOUND|Cannot find module' "$poc_log"; then
    TOOL_ERR_CNT=$((TOOL_ERR_CNT + 1))
    printf "  %-28s %-24s %s\n" "$script" "TOOL_ERROR(rc=$rc)" "runtime/tool crash on $desc (see $poc_log)"
    tail -n 15 "$poc_log" >&2
  elif grep -q 'AssertionError' "$poc_log"; then
    POC_BLOCKED_CNT=$((POC_BLOCKED_CNT + 1))
    first_assert="$(grep -m 1 'AssertionError' "$poc_log" | cut -c1-80)"
    printf "  %-28s %-24s %s\n" "$script" "HISTORICAL_POC_BLOCKED" "rc=$rc ($desc): $first_assert"
  else
    TOOL_ERR_CNT=$((TOOL_ERR_CNT + 1))
    printf "  %-28s %-24s %s\n" "$script" "TOOL_ERROR(rc=$rc)" "non-assertion crash on $desc (see $poc_log)"
    tail -n 15 "$poc_log" >&2
  fi
done

UNEXPECTED_REGRESSION=$((SMT_DRIFT_CNT + UNEXPECTED_POC_CNT))

echo ""
echo "=================================================================="
echo "Z3 Verification Summary (mode=$([ "$STRICT" -eq 1 ] && echo strict || echo report))"
echo "  SMT_MODELS             : $SMT_PASS_CNT/${#SMT_MODELS[@]} MATCH_PASS (drift=$SMT_DRIFT_CNT)"
echo "  HISTORICAL_POC_BLOCKED : $POC_BLOCKED_CNT/${#POC_SCRIPTS[@]} (expected on patched prod)"
echo "  UNEXPECTED_REGRESSION  : $UNEXPECTED_REGRESSION (smt_drift=$SMT_DRIFT_CNT, poc_pass=$UNEXPECTED_POC_CNT)"
echo "  TOOL_ERROR             : $TOOL_ERR_CNT"
echo "  Logs                   : $LOG_DIR"
echo "=================================================================="

if [ "$TOOL_ERR_CNT" -gt 0 ]; then
  exit 2
fi
if [ "$SMT_DRIFT_CNT" -gt 0 ]; then
  exit 1
fi
if [ "$STRICT" -eq 1 ] && [ "$UNEXPECTED_POC_CNT" -gt 0 ]; then
  exit 1
fi
exit 0
