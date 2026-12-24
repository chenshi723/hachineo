#!/usr/bin/env bash
# Run TLC 2.19 exhaustive model checking across HachiNeo's TLA+ protocol specs
# (pre-fix v0.2.16 baseline models: 3 expected PASS + 12 expected VIOLATED).
#
# Usage:
#   ./verify/tla/run.sh                     # Run all 15 checks; 14 with --quick (incl. 1.6M-state liveness)
#   ./verify/tla/run.sh --quick             # Skip the ~2min AcpPoolRace_NoBusyDeadlock liveness check (14 checks)
#   ./verify/tla/run.sh --strict            # Exit 0 iff every check matches expected outcome (1=unexpected, 2=tool error)
#   ./verify/tla/run.sh --strict-pass       # Exit non-zero if any invariant/property is violated
#   ./verify/tla/run.sh GatewayHandoff      # Filter checks by substring
set -uo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
TLA_JAR="${TLA_JAR:-$HOME/.local/share/tla/tla2tools.jar}"
WORKERS="${TLA_WORKERS:-auto}"

QUICK=0
STRICT=0
STRICT_PASS=0
FILTER=""
for arg in "$@"; do
  case "$arg" in
    --quick) QUICK=1 ;;
    --strict) STRICT=1 ;;
    --strict-pass) STRICT_PASS=1 ;;
    -h|--help)
      sed -n '2,10p' "$0"
      exit 0
      ;;
    --*)
      echo "ERROR: unknown option: $arg" >&2
      exit 2
      ;;
    *) FILTER="$arg" ;;
  esac
done

if [[ ! -f "$TLA_JAR" ]]; then
  echo "ERROR: tla2tools.jar not found at $TLA_JAR (set TLA_JAR to override)" >&2
  exit 2
fi

META_ROOT="${TLA_METADIR:-${XDG_CACHE_HOME:-$HOME/.cache}/hachineo-verify/tla}"
LOG_DIR="$META_ROOT/logs"
mkdir -p "$LOG_DIR"

# Spec|Cfg|ExtraTLCFlags|ExpectedOutcome(v0.2.16)
CHECKS=(
  "AcpPoolRace|AcpPoolRace_NoDualPrompt.cfg||EXPECTED_VIOLATED"
  "AcpPoolRace|AcpPoolRace_NoPermEscalation.cfg||EXPECTED_VIOLATED"
  "AcpPoolRace|AcpPoolRace_NoUseAfterClose.cfg||EXPECTED_VIOLATED"
  "AcpPoolRace|AcpPoolRace_NoBusyDeadlock.cfg|-lncheck final|PASS"
  "CrashRecovery|CrashRecovery_NoMessageLoss.cfg||EXPECTED_VIOLATED"
  "CrashRecovery|CrashRecovery_NoMessageLossDurable.cfg||EXPECTED_VIOLATED"
  "CrashRecovery|CrashRecovery_NoResurrectedDismissal.cfg||PASS"
  "CrashRecovery|CrashRecovery_NoAutoDoubleSched.cfg||PASS"
  "CrashRecovery|CrashRecovery_NoReplayAfterDone.cfg||EXPECTED_VIOLATED"
  "CrashRecovery|CrashRecovery_NoDoubleSched.cfg||EXPECTED_VIOLATED"
  "GatewayHandoff|GatewayHandoff_NoRunMarkCorruption.cfg||EXPECTED_VIOLATED"
  "GatewayHandoff|GatewayHandoff_NoPrematureServiceStop.cfg||EXPECTED_VIOLATED"
  "GatewayHandoff|GatewayHandoff_NoLiveOrphanMisreap.cfg||EXPECTED_VIOLATED"
  "GatewayHandoff|GatewayHandoff_NoOwnChildOrphanMisreap.cfg||EXPECTED_VIOLATED"
  "GatewayHandoff|GatewayHandoff_NoSquattedPidReuse.cfg||EXPECTED_VIOLATED"
)

printf "%-38s %-10s %-17s %-16s %11s %11s %8s %10s\n" \
  "CHECK" "RESULT" "EXPECTED" "STATUS" "DISTINCT" "GENERATED" "DEPTH" "TIME"
printf "%-38s %-10s %-17s %-16s %11s %11s %8s %10s\n" \
  "--------------------------------------" "----------" "-----------------" "----------------" "-----------" "-----------" "--------" "----------"

RAN_CNT=0
PASS_CNT=0
VIOL_CNT=0
MATCH_PASS_CNT=0
HIST_VIOL_CNT=0
UNEXPECTED_CNT=0
ERR_CNT=0

for entry in "${CHECKS[@]}"; do
  IFS='|' read -r spec cfg extra expected <<< "$entry"
  name="${cfg%.cfg}"

  if [[ "$QUICK" -eq 1 && "$name" == "AcpPoolRace_NoBusyDeadlock" ]]; then
    continue
  fi
  if [[ -n "$FILTER" && "$name" != *"$FILTER"* && "$spec" != *"$FILTER"* ]]; then
    continue
  fi

  RAN_CNT=$((RAN_CNT + 1))
  meta="$META_ROOT/meta_$name"
  log="$LOG_DIR/$name.log"
  rm -rf "$meta"
  mkdir -p "$meta"

  # shellcheck disable=SC2086
  java -XX:+UseParallelGC -cp "$TLA_JAR" tlc2.TLC \
    -workers "$WORKERS" -deadlock $extra \
    -metadir "$meta" \
    -config "$DIR/$cfg" \
    "$DIR/$spec.tla" >"$log" 2>&1
  rc=$?

  rm -rf "$meta"

  result="ERROR($rc)"
  status="TOOL_ERROR"
  if grep -q "Model checking completed. No error has been found." "$log"; then
    result="PASS"
    PASS_CNT=$((PASS_CNT + 1))
    if [[ "$expected" == "PASS" ]]; then
      status="MATCH_PASS"
      MATCH_PASS_CNT=$((MATCH_PASS_CNT + 1))
    else
      status="UNEXPECTED_PASS"
      UNEXPECTED_CNT=$((UNEXPECTED_CNT + 1))
    fi
  elif grep -qE "Error: (Invariant .* is violated|Temporal properties were violated)" "$log"; then
    result="VIOLATED"
    VIOL_CNT=$((VIOL_CNT + 1))
    if [[ "$expected" == "EXPECTED_VIOLATED" ]]; then
      status="HIST_VIOLATED"
      HIST_VIOL_CNT=$((HIST_VIOL_CNT + 1))
    else
      status="UNEXPECTED_FAIL"
      UNEXPECTED_CNT=$((UNEXPECTED_CNT + 1))
    fi
  else
    status="TOOL_ERROR"
    ERR_CNT=$((ERR_CNT + 1))
  fi

  stats_line="$(grep -E "states generated, .* distinct states found" "$log" | tail -n 1 || true)"
  generated="$(printf "%s" "$stats_line" | sed -n 's/^\([0-9,]*\) states generated.*/\1/p')"
  distinct="$(printf "%s" "$stats_line" | sed -n 's/.*generated, \([0-9,]*\) distinct states found.*/\1/p')"
  depth="$(grep -E "The depth of the complete state graph search is" "$log" | tail -n 1 | sed -n 's/.*search is \([0-9]*\)\..*/\1/p')"
  if [[ -z "$depth" ]]; then
    # On invariant violation, extract counterexample trace length (last State N:)
    trace_depth="$(grep -E '^State [0-9]+:' "$log" | tail -n 1 | sed -n 's/^State \([0-9]*\):.*/\1/p')"
    [[ -n "$trace_depth" ]] && depth="trace:$trace_depth"
  fi
  elapsed="$(grep -E "^Finished in " "$log" | tail -n 1 | sed -n 's/^Finished in \(.*\) at.*/\1/p')"

  printf "%-38s %-10s %-17s %-16s %11s %11s %8s %10s\n" \
    "$name" "$result" "$expected" "$status" "${distinct:--}" "${generated:--}" "${depth:--}" "${elapsed:--}"
done

if [[ "$RAN_CNT" -eq 0 ]]; then
  echo "ERROR: no TLA+ check matched filter '$FILTER'" >&2
  exit 2
fi

echo ""
echo "Summary: RAN=$RAN_CNT  MATCH_PASS=$MATCH_PASS_CNT  HIST_VIOLATED=$HIST_VIOL_CNT  UNEXPECTED=$UNEXPECTED_CNT  ERRORS=$ERR_CNT  (raw PASS=$PASS_CNT VIOLATED=$VIOL_CNT)"
echo "Logs:    $LOG_DIR"

if [[ "$ERR_CNT" -gt 0 ]]; then
  exit 2
fi
if [[ "$STRICT_PASS" -eq 1 && "$VIOL_CNT" -gt 0 ]]; then
  exit 1
fi
if [[ "$STRICT" -eq 1 && "$UNEXPECTED_CNT" -gt 0 ]]; then
  exit 1
fi
exit 0
