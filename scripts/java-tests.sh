#!/bin/sh
# Java 侧的纯逻辑回归（零 aapt2 依赖，CI test job 可独立执行）：
#   第一档（纯 JVM，无 android.jar）：Ed25519 / PrivRules / KeyAttest + ui/model/ + ui/store/ + java-*.json 键数校验
#   第二档（含 android.jar + 固定桩 AppConfig，无 aapt2）：双变体（APP_ENGINE="agy" HachiNeo + APP_ENGINE="codex" Codnexture）根包纯逻辑与原生 UI 全量回归单测
# 全量 Android 编译检查随 build.sh 的 aapt2 + javac --release 17 + d8 一并执行。
# 编译产物放临时目录并在退出时自动清理，不进仓库。
# 用法：sh scripts/java-tests.sh [--check-registry-only]
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

CHECK_ONLY=0
for _arg in "$@"; do
  case "$_arg" in
    --check-registry-only) CHECK_ONLY=1 ;;
    *)
      echo "✗ 未知参数：$_arg（用法：sh scripts/java-tests.sh [--check-registry-only]）" >&2
      exit 2
      ;;
  esac
done

# ── 测试注册表单一真相源（预检双向校验与两档循环共享） ───────────────
# 按域迁移规范（R-152）：混合文件按行为拆分到所属子包（如 ui.shell.LeavePageBehaviorTest），
# 后续单域 Wave 测试逐批按功能域改名；每次拆分/改名必须同步登记下表并通过 check_registry() 双向核验，杜绝隐性少跑。
STANDALONE_TIER1="
ha.chi.neo.Ed25519Vectors
ha.chi.neo.PrivRulesTest
ha.chi.neo.KeyAttestTest
ha.chi.neo.PrivateBackupStoreTest
ha.chi.neo.PrivateBackupStoreLockTest
ha.chi.neo.PrivateBackupStoreMemoryTest
ha.chi.neo.MiniJsonAndSessionModelTest
"

TIER1_LOOP="
ha.chi.neo.NativeBlockCodecTest
ha.chi.neo.SharedContractManifestTest
ha.chi.neo.P2NativeChatAndDrawerTest
ha.chi.neo.ComposerQuotaCodecTest
ha.chi.neo.ui.model.PathTargetTest
ha.chi.neo.ui.model.Wave1GitArchiveTest
ha.chi.neo.ui.model.CenterPagesWave2Test
ha.chi.neo.ui.model.CenterPagesWave3Test
ha.chi.neo.ui.model.ExtLifecycleAndPreviewPolicyTest
ha.chi.neo.ui.model.SettingsModelsWave4Test
ha.chi.neo.ui.model.ProviderCardFoldStateTest
ha.chi.neo.ui.model.FirstRunInstallPlanTest
ha.chi.neo.ui.model.TerminalCanvasLifecycleTest
ha.chi.neo.ui.model.ToolEntryInputExtractionTest
ha.chi.neo.ui.model.ViewerModelsWave6Test
ha.chi.neo.ui.model.StreamRevealPlanTest
ha.chi.neo.ui.model.StreamRevealAdversarialTest
ha.chi.neo.ui.model.WorkIslandModelsTest
ha.chi.neo.ui.model.WelcomeSetupPolicyTest
ha.chi.neo.ui.model.CodexModelsTest
ha.chi.neo.ui.model.MermaidDiagramTest
ha.chi.neo.Verify5TrackFixesTest
ha.chi.neo.ContextUsageCompactionTest
ha.chi.neo.Stage5ContractVectorsTest
"

STANDALONE_TIER2="
ha.chi.neo.GatewaySquattedTest
"

TIER2_LOOP="
ha.chi.neo.Stab2LHostTest
ha.chi.neo.WorkIslandHostTest
ha.chi.neo.ShizukuUpgradeTest
ha.chi.neo.InstallerCarryTest
ha.chi.neo.DevkitRelocatorPerfAndWaitTest
ha.chi.neo.A11yProtectedPackageTest
ha.chi.neo.A11yWindowPolicyAndScreenshotTest
ha.chi.neo.UpdaterDevkitStagedTest
ha.chi.neo.UpdaterAppInstallConcurrencyTest
ha.chi.neo.UpdateFeedTest
ha.chi.neo.Wave3SecurityTest
ha.chi.neo.Wave5AndroidTest
ha.chi.neo.P0BridgeEnvTest
ha.chi.neo.P1SafeBinderTest
ha.chi.neo.P1VisualFixesTest
ha.chi.neo.P2UiIntegrationR2Test
ha.chi.neo.OklchMonetTest
ha.chi.neo.ThemeContrastTest
ha.chi.neo.ui.drawer.DrawerAccountPopoverParityGeometryTest
ha.chi.neo.ui.files.WorkspaceFileTreeTest
ha.chi.neo.ui.net.WorkspaceFileClientTest
ha.chi.neo.ui.net.SettingsClientsWave4Test
ha.chi.neo.ui.net.WorkspaceViewerClientWave6Test
ha.chi.neo.ui.net.ParallelNetClientsTest
ha.chi.neo.ui.net.ParallelNetAdversarialTest
ha.chi.neo.ui.web.LazyWebViewHardeningTest
ha.chi.neo.ui.web.LazyWebViewAdversarialTest
ha.chi.neo.ui.composer.ComposerMetaBarAdversarialTest
ha.chi.neo.ui.shell.NativeSettingsTest
ha.chi.neo.ui.shell.LeavePageBehaviorTest
ha.chi.neo.ui.shell.ChatLivenessTrackerTest
ha.chi.neo.ui.shell.NativeKeyboardImeAnimTest
ha.chi.neo.ui.shell.Batch06UiSemanticsTest
ha.chi.neo.ui.shell.IdleFrameProbeTest
ha.chi.neo.ui.widgets.ParagraphGeometryCacheTest
ha.chi.neo.ui.widgets.CodeEdgeMetricsCacheTest
ha.chi.neo.ui.widgets.CodeWidthCacheTest
ha.chi.neo.ui.widgets.MarkdownParserTest
ha.chi.neo.ui.widgets.PageShellKitLayoutTest
ha.chi.neo.QiusuoFontTokensTest
ha.chi.neo.A3LayoutAndContextQuotaTest
ha.chi.neo.QiusuoChatBlocksTest
ha.chi.neo.QiusuoComposerDrawerTest
ha.chi.neo.SkinRulesRegressionTest
ha.chi.neo.SmoothnessPerfRegressionTest
ha.chi.neo.ReviewWave1RegressionTest
ha.chi.neo.ReviewWave2PerfRegressionTest
ha.chi.neo.ReviewWave3RegressionTest
ha.chi.neo.ReviewWave4HardeningTest
ha.chi.neo.ChatExpandAnchorTest
ha.chi.neo.ui.chat.core.ChatStreamRevealerTest
ha.chi.neo.ui.chat.core.ChatStreamRevealerAdversarialTest
ha.chi.neo.ui.chat.core.ToolPageAdversarialTest
ha.chi.neo.ui.chat.core.FiveFeaturesUiContractTest
ha.chi.neo.NativeGlueContractsTest
ha.chi.neo.ShareFlowRegressionTest
ha.chi.neo.ui.model.Wave0FoundationTest
ha.chi.neo.CodexHostCollaboratorsTest
ha.chi.neo.CodexApprovalGuardRegressionTest
ha.chi.neo.CodexHostLifecycleUpdateBackupTest
ha.chi.neo.CodexIsolationSecurityTest
ha.chi.neo.CodexUiAndBrandRegressionTest
ha.chi.neo.CodexAnonStatsTest
ha.chi.neo.GatewayStatusProbeTest
ha.chi.neo.ui.shell.ClearVsNewSlashCommandTest
ha.chi.neo.ui.widgets.PermCardBeta04PolishTest
ha.chi.neo.ContextUsageBarDisplayTest
ha.chi.neo.CodexInstallGenerationTest
ha.chi.neo.CodexLocalImportTest
ha.chi.neo.UpdaterFreshnessRepairTest
ha.chi.neo.DevkitRelocatorTransactionTest
ha.chi.neo.DroidHandProtocolContractTest
ha.chi.neo.Stage5ConsumerContractTest
ha.chi.neo.LargeContextRecoveryUiTest
ha.chi.neo.PrivShizukuAndUiLifecycleTest
ha.chi.neo.UiExperiencePolishTest
ha.chi.neo.ui.theme.UiDialogDimAnimTest
ha.chi.neo.ui.theme.SurfaceToneAdjusterTest
ha.chi.neo.ui.theme.ThemeTokensParityTest
"

# 仅断言 HachiNeo/agy 品牌、包名或默认 agy 编译桩的 Tier-2 用例；
# 其余全部 Tier-2 用例均自动纳入 APP_ENGINE="codex" (ha.chi.codnexture / 9894 / Codnexture) 变体矩阵执行（C5-14 / M-25）。
TIER2_CODEX_AGY_ONLY="
ha.chi.neo.WorkIslandHostTest
ha.chi.neo.ShizukuUpgradeTest
ha.chi.neo.UpdaterDevkitStagedTest
ha.chi.neo.UpdateFeedTest
ha.chi.neo.Wave3SecurityTest
ha.chi.neo.P0BridgeEnvTest
ha.chi.neo.CodexHostCollaboratorsTest
"

check_registry() {
  if ! command -v node >/dev/null 2>&1; then
    echo "✗ 找不到 node，无法执行 Java 测试注册表双向校验" >&2
    exit 1
  fi
  node --input-type=commonjs - "$ROOT" "$STANDALONE_TIER1" "$TIER1_LOOP" "$STANDALONE_TIER2" "$TIER2_LOOP" "$TIER2_CODEX_AGY_ONLY" <<'EOF'
const fs = require("fs");
const path = require("path");

const root = process.argv[2];
const parseList = (s) => (s || "").trim().split(/\s+/).filter(Boolean);
const groups = [
  { name: "STANDALONE_TIER1", items: parseList(process.argv[3]) },
  { name: "TIER1_LOOP", items: parseList(process.argv[4]) },
  { name: "STANDALONE_TIER2", items: parseList(process.argv[5]) },
  { name: "TIER2_LOOP", items: parseList(process.argv[6]) },
];

const testsRoot = path.join(root, "android", "tests");
const errors = [];
const seen = new Map();

// 1. 重复登记检查（同表或跨表）
for (const g of groups) {
  for (const cls of g.items) {
    if (!seen.has(cls)) seen.set(cls, []);
    seen.get(cls).push(g.name);
  }
}
for (const [cls, where] of seen.entries()) {
  if (where.length > 1) {
    errors.push(`[duplicate] 重复登记的测试类：${cls} (${where.join(", ")})`);
  }
}

// 2. 缺失文件检查（所有登记类必须在 android/tests 下存在对应 .java 文件）
for (const [cls, where] of seen.entries()) {
  const filePath = path.join(testsRoot, ...cls.split(".")) + ".java";
  if (!fs.existsSync(filePath) || !fs.statSync(filePath).isFile()) {
    const rel = path.relative(root, filePath).replace(/\\/g, "/");
    errors.push(`[missing] 注册类文件缺失：${cls} (${where[0]}) -> ${rel}`);
  }
}

// 3. 反向磁盘扫描：分类 android/tests 下全部 .java，揪出漏登记的测试入口
function walkJava(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) walkJava(full, out);
    else if (e.isFile() && e.name.endsWith(".java")) out.push(full);
  }
  return out;
}

const stripJava = (src) =>
  src.replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*|"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'/g, " ");
const hasMain = (filePath) =>
  /\b(?:public\s+static|static\s+public)\s+void\s+main\s*\(/.test(stripJava(fs.readFileSync(filePath, "utf8")));

const stubsAndFixtures = [];
if (!fs.existsSync(testsRoot)) {
  errors.push(`[missing] 测试根目录不存在：android/tests`);
} else {
  const diskFiles = walkJava(testsRoot).sort();
  for (const full of diskFiles) {
    const rel = path.relative(testsRoot, full).replace(/\\/g, "/");
    if (rel.startsWith("stub/")) {
      stubsAndFixtures.push(rel);
      continue;
    }
    const cls = rel.slice(0, -5).replace(/\//g, ".");
    if (rel.startsWith("ha/") && seen.has(cls)) continue;
    if (hasMain(full)) {
      errors.push(`[unregistered] 未登记的测试入口：android/tests/${rel} (${cls})`);
    } else {
      stubsAndFixtures.push(rel);
    }
  }
}

if (errors.length > 0) {
  for (const err of errors) console.error("✗ " + err);
  console.error(`FAIL java-test-registry (${errors.length} error(s))`);
  process.exit(1);
}

// 4. Codex Tier-2 变体排除列表（TIER2_CODEX_AGY_ONLY）一致性校验：禁止重复、禁止引用非 Tier-2 或不存在的类
const codexAgyOnly = parseList(process.argv[7]);
const tier2AllSet = new Set([...groups[2].items, ...groups[3].items]);
const codexExclSeen = new Set();
for (const cls of codexAgyOnly) {
  if (codexExclSeen.has(cls)) {
    errors.push(`[duplicate] TIER2_CODEX_AGY_ONLY 重复登记：${cls}`);
  }
  codexExclSeen.add(cls);
  if (!tier2AllSet.has(cls)) {
    errors.push(`[invalid-codex-excl] TIER2_CODEX_AGY_ONLY 包含非 Tier-2 类：${cls}`);
  }
}
const codexTier2Count = tier2AllSet.size - codexExclSeen.size;
if (codexTier2Count <= 0) {
  errors.push(`[invalid-codex-matrix] Codex Tier-2 变体矩阵为空`);
}
if (errors.length > 0) {
  for (const err of errors) console.error("✗ " + err);
  console.error(`FAIL java-test-registry (${errors.length} error(s))`);
  process.exit(1);
}

const s1 = groups[0].items.length;
const l1 = groups[1].items.length;
const s2 = groups[2].items.length;
const l2 = groups[3].items.length;
const total = s1 + l1 + s2 + l2 + stubsAndFixtures.length;
console.log(
  `PASS java-test-registry (tier1=${s1 + l1} [${s1} standalone + ${l1} loop], tier2=${s2 + l2} [${s2} standalone + ${l2} loop], stubs/fixtures=${stubsAndFixtures.length}, total=${total})`,
);
console.log(
  `PASS java-test-registry-codex (tier2-codex=${codexTier2Count}, agy-only=${codexExclSeen.size})`,
);
EOF
}

check_registry
if [ "$CHECK_ONLY" = "1" ]; then
  exit 0
fi

# ── 提前定位 android.jar 并在缺依赖且不允许跳过时立即失败（避免先跑 60s Tier-1 再退出） ──
# 若调用方显式指定了 ANDROID_JAR，则不再回退扫描系统默认 SDK 目录，避免错误路径被静默吞掉
AJAR=${ANDROID_JAR:-$HOME/.bldtools/android.jar}
if [ -z "${ANDROID_JAR:-}" ] && [ ! -f "$AJAR" ]; then
  for SDKD in "${ANDROID_SDK_ROOT:-}" "${ANDROID_HOME:-}" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" /usr/local/lib/android/sdk; do
    [ -n "$SDKD" ] && [ -d "$SDKD/platforms" ] || continue
    CAND=$(node -e 'const fs=require("fs"),p=require("path"),d=process.argv[1];try{const xs=fs.readdirSync(d).filter(x=>/^android-\d+$/.test(x)&&fs.existsSync(p.join(d,x,"android.jar"))).sort((a,b)=>+a.slice(8)-+b.slice(8));if(xs.length)process.stdout.write(p.join(d,xs[xs.length-1],"android.jar"))}catch{}' "$SDKD/platforms" 2>/dev/null || true)
    if [ -n "$CAND" ] && [ -f "$CAND" ]; then AJAR="$CAND"; break; fi
  done
fi
if [ ! -f "$AJAR" ]; then
  if [ "${ALLOW_NO_ANDROID_JAR:-0}" = "1" ] && [ "${CI:-}" != "true" ] && [ "${GITHUB_ACTIONS:-}" != "true" ]; then
    :
  else
    echo "✗ 找不到 android.jar（请设置 ANDROID_JAR 或 ANDROID_SDK_ROOT；本机临时跳过需显式设置 ALLOW_NO_ANDROID_JAR=1）" >&2
    exit 1
  fi
fi

# ── R-99：独立三向对拍 build.sh AppConfig 模板、本脚本编译桩与 P4 固定预期 ──
node "$ROOT/scripts/check-appconfig-parity.mjs" --root "$ROOT"

# ── R-103：离线联检原生六源七库、独立预编译 7zz 与宿主消费者清单 ──────────
node "$ROOT/scripts/check-native-outputs.mjs" --root "$ROOT"

OUT=$(mktemp -d "${TMPDIR:-/tmp}/hachineo-java-tests.XXXXXX")
trap 'rm -rf "$OUT"' EXIT

# ── 第一档：纯 JVM 回归（零 android.jar、零 aapt2） ───────────────────
javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" \
  "$ROOT/android/tests/stub/android/util/Base64.java" \
  "$ROOT/android/java/ha/chi/neo/Ed25519.java" \
  "$ROOT/android/tests/ha/chi/neo/Ed25519Vectors.java"
java -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.Ed25519Vectors

javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" \
  "$ROOT/android/java/ha/chi/neo/PrivRules.java" \
  "$ROOT/android/tests/ha/chi/neo/PrivRulesTest.java"
java -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.PrivRulesTest

javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" \
  "$ROOT/android/java/ha/chi/neo/KeyAttest.java" \
  "$ROOT/android/tests/ha/chi/neo/KeyAttestTest.java"
java -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.KeyAttestTest

javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" \
  "$ROOT/android/java/ha/chi/neo/PrivateBackupCrypto.java" \
  "$ROOT/android/java/ha/chi/neo/PrivateBackupStore.java" \
  "$ROOT/android/tests/ha/chi/neo/PrivateBackupStoreTest.java" \
  "$ROOT/android/tests/ha/chi/neo/PrivateBackupStoreLockTest.java" \
  "$ROOT/android/tests/ha/chi/neo/PrivateBackupStoreMemoryTest.java"
java -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.PrivateBackupStoreTest
java -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.PrivateBackupStoreLockTest
java -Xmx32m -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.PrivateBackupStoreMemoryTest

# 原生 ui/model/ + ui/store/ 纯 JVM 编译与解码契约回归
UI_PURE_SRCS=$(find "$ROOT/android/java/ha/chi/neo/ui/model" "$ROOT/android/java/ha/chi/neo/ui/store" -name '*.java' 2>/dev/null || true)
if [ -n "$UI_PURE_SRCS" ]; then
  javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" $UI_PURE_SRCS \
    "$ROOT/android/tests/ha/chi/neo/MiniJsonAndSessionModelTest.java"
  java -Drepo.root="$ROOT" -cp "$OUT" ha.chi.neo.MiniJsonAndSessionModelTest
  for _pt in $TIER1_LOOP; do
    _pf="$ROOT/android/tests/$(echo "$_pt" | tr '.' '/').java"
    if [ ! -f "$_pf" ]; then
      echo "✗ Tier-1 注册测试文件缺失：$_pt ($_pf)" >&2
      exit 1
    fi
    javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" -cp "$OUT" "$_pf"
    java -Drepo.root="$ROOT" -cp "$OUT" "$_pt"
  done
fi

# 同步校验 android/assets/i18n/java-en.json 及所有现存扩展词典键集一致
if command -v node >/dev/null 2>&1; then
  node -e '
const fs = require("fs"), path = require("path");
const dir = path.join(process.argv[1], "android/assets/i18n");
const files = fs.readdirSync(dir).filter((f) => /^java-.+\.json$/.test(f)).sort();
if (!files.includes("java-en.json")) { console.error("✗ 缺少 java-en.json，实际 " + files.join(",")); process.exit(1); }
let refName = null, refKeys = null;
for (const f of files) {
  const keys = Object.keys(JSON.parse(fs.readFileSync(path.join(dir, f), "utf8"))).sort();
  if (!refKeys) { refName = f; refKeys = keys; continue; }
  if (keys.length !== refKeys.length || keys.some((k, i) => k !== refKeys[i])) {
    console.error("✗ i18n 词典键不一致：" + f + " (" + keys.length + ") vs " + refName + " (" + refKeys.length + ")");
    process.exit(1);
  }
}
console.log("PASS java-i18n (" + files.length + " dicts, " + refKeys.length + " keys)");
' "$ROOT"
fi

# ── 第二档：依赖 android.jar 的纯逻辑回归（零 aapt2，使用固定桩 AppConfig） ──
if [ -f "$AJAR" ]; then
  STUB_DIR="$OUT/stub-src/ha/chi/neo"
  mkdir -p "$STUB_DIR"
  cat > "$STUB_DIR/AppConfig.java" <<'EOF'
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
  } > "$STUB_DIR/R.java"
  LIBS=$(ls "$ROOT"/third_party/shizuku/*.jar "$ROOT"/third_party/androidx/jars/*.jar 2>/dev/null | tr '\n' ':')
  ROOT_JAVA=$(find "$ROOT/android/java/ha/chi/neo" -maxdepth 1 -name '*.java')
  UI_ALL_JAVA=$(find "$ROOT/android/java/ha/chi/neo/ui" -name '*.java' 2>/dev/null || true)
  javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" -cp "$AJAR:$LIBS" \
    "$STUB_DIR/AppConfig.java" \
    "$STUB_DIR/R.java" \
    $ROOT_JAVA $UI_ALL_JAVA

  # MIG-31（fix-G 跟进 #2）：GatewaySquattedTest 接入 CI 入口
  javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" -cp "$OUT:$AJAR" "$ROOT/android/tests/ha/chi/neo/GatewaySquattedTest.java"
  java -Drepo.root="$ROOT" -cp "$OUT:$AJAR" ha.chi.neo.GatewaySquattedTest

  TIER2_AGY_COUNT=1
  for _t in $TIER2_LOOP; do
    _tf="$ROOT/android/tests/$(echo "$_t" | tr '.' '/').java"
    if [ ! -f "$_tf" ]; then
      echo "✗ Tier-2 注册测试文件缺失：$_t ($_tf)" >&2
      exit 1
    fi
    javac --release 17 -encoding UTF-8 -nowarn -d "$OUT" -cp "$OUT:$AJAR:$LIBS" "$_tf"
    java -Drepo.root="$ROOT" -cp "$OUT:$AJAR:$LIBS" "$_t"
    TIER2_AGY_COUNT=$((TIER2_AGY_COUNT + 1))
  done
  echo "PASS java-tests tier2-agy ($TIER2_AGY_COUNT suites)"

  # ── 第二档 Codex 变体（APP_ENGINE="codex", APP_PKG="ha.chi.codnexture", PORT=9894, APP_LABEL="Codnexture"） ──
  CODEX_OUT="$OUT/codex-tier2"
  CODEX_STUB_DIR="$OUT/stub-codex-src/ha/chi/neo"
  mkdir -p "$CODEX_OUT" "$CODEX_STUB_DIR"
  cat > "$CODEX_STUB_DIR/AppConfig.java" <<'EOF'
package ha.chi.neo;
public final class AppConfig {
    private AppConfig() {}
    public static final String APP_PKG = "ha.chi.codnexture";
    public static final String MAIN_PKG = "ha.chi.neo";
    public static final int PORT = 9894;
    public static final boolean BRIDGE_ONLY = false;
    public static final boolean WITH_DEV_BRIDGE = false;
    public static final String APP_LABEL = "Codnexture";
    public static final String APP_ENGINE = "codex";
}
EOF
  _CODEX_EXCL=" $(printf '%s' "$TIER2_CODEX_AGY_ONLY" | tr '\n\r\t' '   ') "
  TIER2_CODEX_LIST=""
  TIER2_CODEX_FILES=""
  TIER2_CODEX_COUNT=0
  for _ct in $STANDALONE_TIER2 $TIER2_LOOP; do
    case "$_CODEX_EXCL" in
      *" $_ct "*) continue ;;
    esac
    _ctf="android/tests/$(echo "$_ct" | tr '.' '/').java"
    if [ ! -f "$_ctf" ]; then
      echo "✗ Tier-2 Codex 注册测试文件缺失：$_ct ($_ctf)" >&2
      exit 1
    fi
    TIER2_CODEX_LIST="$TIER2_CODEX_LIST $_ct"
    TIER2_CODEX_FILES="$TIER2_CODEX_FILES $_ctf"
    TIER2_CODEX_COUNT=$((TIER2_CODEX_COUNT + 1))
  done
  javac --release 17 -encoding UTF-8 -nowarn -d "$CODEX_OUT" -cp "$AJAR:$LIBS" \
    "$CODEX_STUB_DIR/AppConfig.java" \
    "$STUB_DIR/R.java" \
    $ROOT_JAVA $UI_ALL_JAVA \
    $TIER2_CODEX_FILES
  for _ct in $TIER2_CODEX_LIST; do
    java -Drepo.root="$ROOT" -cp "$CODEX_OUT:$AJAR:$LIBS" "$_ct"
  done
  echo "PASS java-tests tier2-codex ($TIER2_CODEX_COUNT suites)"
else
  if [ "${ALLOW_NO_ANDROID_JAR:-0}" = "1" ] && [ "${CI:-}" != "true" ] && [ "${GITHUB_ACTIONS:-}" != "true" ]; then
    echo "⚠ 跳过依赖 android.jar 的 Java 测试（ALLOW_NO_ANDROID_JAR=1，仅限本机）" >&2
  else
    echo "✗ 找不到 android.jar（请设置 ANDROID_JAR 或 ANDROID_SDK_ROOT；本机临时跳过需显式设置 ALLOW_NO_ANDROID_JAR=1）" >&2
    exit 1
  fi
fi
