#!/bin/sh
# HachiNeo Property-Based Stateful Testing (PBT) Master Runner
# Runs zero-model-gap randomized stateful tests with automatic ddmin shrinking
# directly against real Java and Node.js state machines.
#
# Usage:
#   sh verify/pbt/run.sh [--strict] [--seed <N>] [--steps <N>]
# Environment overrides:
#   PBT_SCRATCH_DIR  Temp build/home directory (NEVER /tmp)
#   PBT_SEED         Optional base seed override for all suites
#   PBT_STEPS        Optional base step budget override
#   ANDROID_JAR      Path to android.jar (defaults to $HOME/.bldtools/android.jar)
set -e

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
DEFAULT_SCRATCH="${XDG_CACHE_HOME:-$HOME/.cache}/hachineo-verify/pbt"
SCRATCH="${PBT_SCRATCH_DIR:-$DEFAULT_SCRATCH}"
CLASSES="$SCRATCH/classes"
STRICT=0
SEED_OVERRIDE="${PBT_SEED:-}"
STEPS_OVERRIDE="${PBT_STEPS:-}"

is_uint() {
  case "$1" in
    ''|*[!0-9]*) return 1 ;;
    *) return 0 ;;
  esac
}

is_int() {
  case "$1" in
    ''|'-') return 1 ;;
    -*) is_uint "${1#-}" ;;
    *) is_uint "$1" ;;
  esac
}

while [ $# -gt 0 ]; do
  case "$1" in
    --strict) STRICT=1; shift ;;
    --seed)
      if [ $# -lt 2 ] || ! is_int "$2"; then
        echo "ERROR: --seed requires an integer argument" >&2
        exit 2
      fi
      SEED_OVERRIDE="$2"
      shift 2
      ;;
    --steps)
      if [ $# -lt 2 ] || ! is_uint "$2" || [ "$2" -le 0 ]; then
        echo "ERROR: --steps requires a positive integer argument" >&2
        exit 2
      fi
      STEPS_OVERRIDE="$2"
      shift 2
      ;;
    -h|--help)
      echo "Usage: sh verify/pbt/run.sh [--strict] [--seed <N>] [--steps <N>]"
      exit 0
      ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

if [ -n "$SEED_OVERRIDE" ] && ! is_int "$SEED_OVERRIDE"; then
  echo "ERROR: PBT_SEED must be an integer (got: $SEED_OVERRIDE)" >&2
  exit 2
fi
if [ -n "$STEPS_OVERRIDE" ]; then
  if ! is_uint "$STEPS_OVERRIDE" || [ "$STEPS_OVERRIDE" -le 0 ]; then
    echo "ERROR: PBT_STEPS must be a positive integer (got: $STEPS_OVERRIDE)" >&2
    exit 2
  fi
  export PBT_STEPS="$STEPS_OVERRIDE"
fi

SEED_BLOCK="${SEED_OVERRIDE:-2026121101}"
SEED_ANCHOR="${SEED_OVERRIDE:-2026121102}"
SEED_PERM="${SEED_OVERRIDE:-2026121103}"
SEED_ACP="${SEED_OVERRIDE:-2026121111}"
SEED_QBS="${SEED_OVERRIDE:-2026121122}"
SEED_CODEX_POOL="${SEED_OVERRIDE:-2026121601}"
SEED_CODEX_EVENTS="${SEED_OVERRIDE:-2026121602}"

echo "############################################################"
echo "# HachiNeo Property-Based Stateful Testing (PBT) Campaign"
echo "# Repo:    $ROOT"
echo "# Scratch: $SCRATCH"
echo "# Mode:    $([ "$STRICT" = "1" ] && echo strict || echo report) | Steps: ${PBT_STEPS:-default}"
echo "# Seeds:   BlockReducer=$SEED_BLOCK Anchor=$SEED_ANCHOR PermMode=$SEED_PERM"
echo "#          AcpEvents=$SEED_ACP QueueBusSched=$SEED_QBS"
echo "#          CodexPool=$SEED_CODEX_POOL CodexEvents=$SEED_CODEX_EVENTS"
echo "############################################################"

# ── 1. Compile Java PBT harnesses (matching scripts/java-tests.sh) ───
# If ANDROID_JAR is explicitly provided, fail hard if missing instead of silently falling back.
AJAR="${ANDROID_JAR:-$HOME/.bldtools/android.jar}"
if [ -z "${ANDROID_JAR:-}" ] && [ ! -f "$AJAR" ]; then
  for SDKD in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" /usr/local/lib/android/sdk; do
    [ -n "$SDKD" ] && [ -d "$SDKD/platforms" ] || continue
    CAND=$(node -e 'const fs=require("fs"),p=require("path"),d=process.argv[1];try{const xs=fs.readdirSync(d).filter(x=>/^android-\d+$/.test(x)&&fs.existsSync(p.join(d,x,"android.jar"))).sort((a,b)=>+a.slice(8)-+b.slice(8));if(xs.length)process.stdout.write(p.join(d,xs[xs.length-1],"android.jar"))}catch{}' "$SDKD/platforms" 2>/dev/null || true)
    if [ -n "$CAND" ] && [ -f "$CAND" ]; then AJAR="$CAND"; break; fi
  done
fi
if [ ! -f "$AJAR" ]; then
  if [ -n "${ANDROID_JAR:-}" ]; then
    echo "ERROR: explicit ANDROID_JAR not found: $ANDROID_JAR" >&2
  else
    echo "ERROR: android.jar not found (set ANDROID_JAR or ANDROID_SDK_ROOT)" >&2
  fi
  exit 1
fi

rm -rf "$CLASSES"
mkdir -p "$CLASSES/stub-src/ha/chi/neo"

cat > "$CLASSES/stub-src/ha/chi/neo/AppConfig.java" <<'EOF'
package ha.chi.neo;
public final class AppConfig {
    private AppConfig() {}
    public static final String APP_PKG = "ha.chi.neo";
    public static final String MAIN_PKG = "ha.chi.neo";
    public static final int PORT = 9893;
    public static final boolean BRIDGE_ONLY = false;
    public static final boolean WITH_DEV_BRIDGE = false;
    public static final String APP_LABEL = "HachiNeo";
    public static final String APP_ENGINE = "agy";
}
EOF
{
  echo 'package ha.chi.neo;'
  echo 'public final class R {'
  echo '    private R() {}'
  echo '    public static final class drawable {'
  echo '        private drawable() {}'
  _rid=2131230721
  for _xml in $(find "$ROOT/android/res/drawable" -maxdepth 1 -name '*.xml' 2>/dev/null | LC_ALL=C sort); do
    _bn=$(basename "$_xml" .xml)
    printf '        public static final int %s = 0x%08x;\n' "$_bn" "$_rid"
    _rid=$((_rid + 1))
  done
  echo '    }'
  echo '}'
} > "$CLASSES/stub-src/ha/chi/neo/R.java"

LIBS=$(ls "$ROOT"/third_party/shizuku/*.jar "$ROOT"/third_party/androidx/jars/*.jar 2>/dev/null | tr '\n' ':')
ROOT_JAVA=$(find "$ROOT/android/java/ha/chi/neo" -maxdepth 1 -name '*.java')
UI_ALL_JAVA=$(find "$ROOT/android/java/ha/chi/neo/ui" -name '*.java')
PBT_JAVA=$(find "$ROOT/verify/pbt/java" -name '*.java')

echo ""
echo "[Compile] Compiling Android Java targets + PBT harnesses..."
javac --release 17 -encoding UTF-8 -nowarn -d "$CLASSES" -cp "$AJAR:$LIBS" \
  "$CLASSES/stub-src/ha/chi/neo/AppConfig.java" \
  "$CLASSES/stub-src/ha/chi/neo/R.java" \
  $ROOT_JAVA $UI_ALL_JAVA $PBT_JAVA

LOG_FILE="$SCRATCH/pbt-run.log"
: > "$LOG_FILE"

EXPECTED_SUITES=7
SUITE_IDX=0
COMPLETED_SUITES=0
FAILED_SUITES=0

# POSIX helper: never pipe suite commands through tee (which swallows exit codes under /bin/sh).
run_suite() {
  _expected_name="$1"
  shift
  SUITE_IDX=$((SUITE_IDX + 1))
  _suite_log="$SCRATCH/pbt-suite-${SUITE_IDX}.log"
  : > "$_suite_log"

  _rc=0
  "$@" >"$_suite_log" 2>&1 || _rc=$?

  cat "$_suite_log"
  cat "$_suite_log" >> "$LOG_FILE"

  _has_suite=0
  _has_status=0
  if grep -qE '^PBT SUITE: ' "$_suite_log"; then
    _has_suite=1
  fi
  if grep -qE '^  STATUS: (PASS|FOUND)' "$_suite_log"; then
    _has_status=1
  fi

  if [ "$_rc" -ne 0 ]; then
    echo "ERROR: PBT suite '$_expected_name' failed with exit code $_rc" >&2
    printf 'ERROR: PBT suite %s failed with exit code %s\n' "$_expected_name" "$_rc" >> "$LOG_FILE"
    FAILED_SUITES=$((FAILED_SUITES + 1))
  elif [ "$_has_suite" -ne 1 ] || [ "$_has_status" -ne 1 ]; then
    echo "ERROR: PBT suite '$_expected_name' missing required summary markers (^PBT SUITE: / ^  STATUS: (PASS|FOUND))" >&2
    printf 'ERROR: PBT suite %s missing required summary markers\n' "$_expected_name" >> "$LOG_FILE"
    FAILED_SUITES=$((FAILED_SUITES + 1))
  else
    COMPLETED_SUITES=$((COMPLETED_SUITES + 1))
  fi

  rm -f "$_suite_log"
}

echo ""
echo "[1/7] Running Java PBT: BlockReducer + ChatState + PageWindowReducer..."
run_suite "BlockReducerPbt" \
  java -cp "$CLASSES:$AJAR:$LIBS" ha.chi.neo.pbt.BlockReducerPbt --seed "$SEED_BLOCK"

echo ""
echo "[2/7] Running Java PBT: ChatExpandAnchorHelper + ChatPaginationController..."
run_suite "ChatExpandAnchorPbt" \
  java -cp "$CLASSES:$AJAR:$LIBS" ha.chi.neo.pbt.ChatExpandAnchorPbt --seed "$SEED_ANCHOR"

echo ""
echo "[3/7] Running Java PBT: PermModeScopeTracker..."
run_suite "PermModeScopeTrackerPbt" \
  java -cp "$CLASSES:$AJAR:$LIBS" ha.chi.neo.pbt.PermModeScopeTrackerPbt --seed "$SEED_PERM"

# ── 2. Run Node.js PBT suites under isolated CCAPP_HOME ──────────────
echo ""
echo "[4/7] Running Node.js PBT: acp-events.pbt.mjs (isolated CCAPP_HOME, CCAPP_TEST=1)..."

HOME_ACP="$SCRATCH/ccapp-home-acp"
rm -rf "$HOME_ACP"
mkdir -p "$HOME_ACP/workspace"
run_suite "acp-events.pbt.mjs" \
  env -u CODEX_HOME -u CODEX_SQLITE_HOME -u CCAPP_TOOL_SNAPSHOT -u APP_ENGINE -u CCAPP_ENGINE -u OPENAI_API_KEY -u GEMINI_API_KEY -u NODE_OPTIONS \
    CCAPP_TEST=1 CCAPP_HOME="$HOME_ACP" HOME="$HOME_ACP" CCAPP_TMP="$HOME_ACP" TMPDIR="$HOME_ACP" \
    XDG_CONFIG_HOME="$HOME_ACP/.config" XDG_DATA_HOME="$HOME_ACP/.local/share" \
    XDG_CACHE_HOME="$HOME_ACP/.cache" XDG_STATE_HOME="$HOME_ACP/.local/state" \
    CCAPP_WORKSPACE="$HOME_ACP/workspace" CCAPP_CLAUDE="$HOME_ACP/no-claude" TZ=UTC \
    node "$ROOT/verify/pbt/node/acp-events.pbt.mjs" --seed "$SEED_ACP"

echo ""
echo "[5/7] Running Node.js PBT: queue-bus-sched.pbt.mjs (isolated CCAPP_HOME, CCAPP_TEST=1)..."

HOME_QBS="$SCRATCH/ccapp-home-qbs"
rm -rf "$HOME_QBS"
mkdir -p "$HOME_QBS/workspace"
run_suite "queue-bus-sched.pbt.mjs" \
  env -u CODEX_HOME -u CODEX_SQLITE_HOME -u CCAPP_TOOL_SNAPSHOT -u APP_ENGINE -u CCAPP_ENGINE -u OPENAI_API_KEY -u GEMINI_API_KEY -u NODE_OPTIONS \
    CCAPP_TEST=1 CCAPP_HOME="$HOME_QBS" HOME="$HOME_QBS" CCAPP_TMP="$HOME_QBS" TMPDIR="$HOME_QBS" \
    XDG_CONFIG_HOME="$HOME_QBS/.config" XDG_DATA_HOME="$HOME_QBS/.local/share" \
    XDG_CACHE_HOME="$HOME_QBS/.cache" XDG_STATE_HOME="$HOME_QBS/.local/state" \
    CCAPP_WORKSPACE="$HOME_QBS/workspace" CCAPP_CLAUDE="$HOME_QBS/no-claude" TZ=UTC \
    node "$ROOT/verify/pbt/node/queue-bus-sched.pbt.mjs" --seed "$SEED_QBS"

echo ""
echo "[6/7] Running Node.js PBT: codex-pool.pbt.mjs (isolated CCAPP_HOME, CCAPP_TEST=1)..."

HOME_CXP="$SCRATCH/ccapp-home-codex-pool"
rm -rf "$HOME_CXP"
mkdir -p "$HOME_CXP/workspace"
run_suite "codex-pool.pbt.mjs" \
  env -u CODEX_HOME -u CODEX_SQLITE_HOME -u CCAPP_TOOL_SNAPSHOT -u APP_ENGINE -u CCAPP_ENGINE -u OPENAI_API_KEY -u GEMINI_API_KEY -u NODE_OPTIONS \
    CCAPP_TEST=1 CCAPP_HOME="$HOME_CXP" HOME="$HOME_CXP" CCAPP_TMP="$HOME_CXP" TMPDIR="$HOME_CXP" \
    XDG_CONFIG_HOME="$HOME_CXP/.config" XDG_DATA_HOME="$HOME_CXP/.local/share" \
    XDG_CACHE_HOME="$HOME_CXP/.cache" XDG_STATE_HOME="$HOME_CXP/.local/state" \
    CCAPP_WORKSPACE="$HOME_CXP/workspace" CCAPP_CLAUDE="$HOME_CXP/no-claude" TZ=UTC \
    node "$ROOT/verify/pbt/node/codex-pool.pbt.mjs" --seed "$SEED_CODEX_POOL"

echo ""
echo "[7/7] Running Node.js PBT: codex-events.pbt.mjs (isolated CCAPP_HOME, CCAPP_TEST=1)..."

HOME_CXE="$SCRATCH/ccapp-home-codex-events"
rm -rf "$HOME_CXE"
mkdir -p "$HOME_CXE/workspace"
run_suite "codex-events.pbt.mjs" \
  env -u CODEX_HOME -u CODEX_SQLITE_HOME -u CCAPP_TOOL_SNAPSHOT -u APP_ENGINE -u CCAPP_ENGINE -u OPENAI_API_KEY -u GEMINI_API_KEY -u NODE_OPTIONS \
    CCAPP_TEST=1 CCAPP_HOME="$HOME_CXE" HOME="$HOME_CXE" CCAPP_TMP="$HOME_CXE" TMPDIR="$HOME_CXE" \
    XDG_CONFIG_HOME="$HOME_CXE/.config" XDG_DATA_HOME="$HOME_CXE/.local/share" \
    XDG_CACHE_HOME="$HOME_CXE/.cache" XDG_STATE_HOME="$HOME_CXE/.local/state" \
    CCAPP_WORKSPACE="$HOME_CXE/workspace" CCAPP_CLAUDE="$HOME_CXE/no-claude" TZ=UTC \
    node "$ROOT/verify/pbt/node/codex-events.pbt.mjs" --seed "$SEED_CODEX_EVENTS"

echo ""
echo "PBT campaign finished. Completed: $COMPLETED_SUITES/$EXPECTED_SUITES | Failed: $FAILED_SUITES | Full log: $LOG_FILE"

if [ "$COMPLETED_SUITES" -ne "$EXPECTED_SUITES" ] || [ "$FAILED_SUITES" -gt 0 ]; then
  echo "ERROR: PBT campaign failed (completed=$COMPLETED_SUITES/$EXPECTED_SUITES, failed=$FAILED_SUITES)" >&2
  exit 1
fi

if [ "$STRICT" = "1" ] && grep -q "STATUS: FOUND" "$LOG_FILE"; then
  echo "STRICT MODE: invariant violations detected!" >&2
  exit 1
fi
