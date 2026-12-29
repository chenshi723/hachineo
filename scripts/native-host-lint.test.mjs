import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { runNativeHostLint, findPackedLines, scanJava, LEGACY_JAVA_WAVE_TEST_RE } from "./native-host-lint.mjs";

const SCRIPT = fileURLToPath(new URL("./native-host-lint.mjs", import.meta.url));
const REAL_ROOT = path.resolve(path.dirname(SCRIPT), "..");

function makeSyntheticRepo(files, baseline) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-host-lint-"));
  for (const [relPath, content] of Object.entries(files)) {
    const full = path.join(dir, relPath);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, content, "utf8");
  }
  if (baseline !== undefined) {
    const baseFull = path.join(dir, "scripts", "native-host-lint-baseline.json");
    fs.mkdirSync(path.dirname(baseFull), { recursive: true });
    fs.writeFileSync(baseFull, JSON.stringify(baseline, null, 2), "utf8");
  }
  return dir;
}

function runCli(rootDir) {
  try {
    const stdout = execFileSync(process.execPath, [SCRIPT, "--root", rootDir], {
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
    return { status: 0, stdout, stderr: "" };
  } catch (err) {
    return {
      status: err.status ?? 1,
      stdout: String(err.stdout || ""),
      stderr: String(err.stderr || ""),
    };
  }
}

function makeLines(n, bodyLine = "int x = 1;") {
  return Array.from({ length: n }, () => bodyLine).join("\n") + "\n";
}

test("1. real repository passes runNativeHostLint cleanly (API + CLI)", () => {
  const res = runNativeHostLint({ root: REAL_ROOT });
  assert.equal(res.errors.length, 0, JSON.stringify(res.errors, null, 2));
  assert.ok(res.rootFiles >= 30, `expected >=30 root files, got ${res.rootFiles}`);
  assert.ok(res.uiFiles >= 300, `expected >=300 ui files, got ${res.uiFiles}`);

  const cli = runCli(REAL_ROOT);
  assert.equal(cli.status, 0, cli.stderr);
  assert.match(cli.stdout, /native-host-lint 通过/);
});

test("2. root package shrink-only size cap (new >600 fails, baseline +1 fails, shrinking passes, MainActivity hard 2200 cap)", (t) => {
  const base = { rootMaxLines: { "LegacyHost.java": 700, "MainActivity.java": 1950 } };

  // Positive: new <=600, baseline exact, baseline shrunk
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/NewHelper.java": makeLines(600),
    "android/java/ha/chi/neo/LegacyHost.java": makeLines(680),
    "android/java/ha/chi/neo/MainActivity.java": makeLines(1950),
  }, base);
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));

  const okRes = runNativeHostLint({ root: okDir });
  assert.equal(okRes.errors.length, 0, JSON.stringify(okRes.errors));

  const cliOk = runCli(okDir);
  assert.equal(cliOk.status, 0, cliOk.stderr);

  // Negative: new 601 fails, LegacyHost 701 fails
  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/NewBig.java": makeLines(601),
    "android/java/ha/chi/neo/LegacyHost.java": makeLines(701),
  }, base);
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));

  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 2, JSON.stringify(badRes.errors));
  assert.match(badRes.errors[0], /LegacyHost\.java.*701.*700/);
  assert.match(badRes.errors[1], /NewBig\.java.*601.*600/);

  const cliBad = runCli(badDir);
  assert.notEqual(cliBad.status, 0);
  assert.match(cliBad.stderr, /LegacyHost\.java/);

  // Negative: MainActivity > 2200 hard cap even if baseline claims 2500
  const hardDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/MainActivity.java": makeLines(2201),
  }, { rootMaxLines: { "MainActivity.java": 2500 } });
  t.after(() => fs.rmSync(hardDir, { recursive: true, force: true }));

  const hardRes = runNativeHostLint({ root: hardDir });
  assert.equal(hardRes.errors.length, 1, JSON.stringify(hardRes.errors));
  assert.match(hardRes.errors[0], /MainActivity\.java.*2201.*2200/);
});

test("3. UI line-packing guard catches >180-char multi-statement lines and ignores long strings, comments, and for-headers", (t) => {
  const packedLine =
    "alphaBetaGammaDelta(1); epsilonZetaEtaTheta(2); iotaKappaLambdaMu(3); " +
    "nuXiOmicronPiRhoSigma(4); tauUpsilonPhiChiPsiOmega(5); extraCallToExceedOneHundredEightyChars(6); finalTrailingStatement(7);";
  assert.ok(packedLine.length > 180);

  const longStringLine = `String msg = "${"x".repeat(200)}; fake; semicolons;"; int ok = 1;`;
  const longLineComment = `int a = 1; int b = 2; // ${"comment; ".repeat(30)}`;
  const longBlockComment = `int c = 1; /* ${"block; ".repeat(30)} */ int d = 2;`;
  const longForSingleStmt =
    "for (int idx = 0; idx < Math.min(200, containerList.size()); idx++) " +
    "veryLongSingleBodyInvocationWithDescriptiveArguments(firstArg, secondArg, thirdArg, fourthArg, fifthArg, sixthArg, seventhArg);";
  assert.ok(longForSingleStmt.length > 180);

  // Positive: long string, long comments, and single-body for(...) do NOT trigger
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/pages/CleanPage.java": [
      "package ha.chi.neo.ui.pages;",
      "class CleanPage {",
      "  void f() {",
      `    ${longStringLine}`,
      `    ${longLineComment}`,
      `    ${longBlockComment}`,
      `    ${longForSingleStmt}`,
      "  }",
      "}",
    ].join("\n"),
    "android/java/ha/chi/neo/ui/pages/LegacyPacked.java": [
      "package ha.chi.neo.ui.pages;",
      "class LegacyPacked { void f() {",
      `  ${packedLine}`,
      "} }",
    ].join("\n"),
  }, { packedLinesBaseline: { "ui/pages/LegacyPacked.java": 1 } });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));

  const okRes = runNativeHostLint({ root: okDir });
  assert.equal(okRes.errors.length, 0, JSON.stringify(okRes.errors));
  assert.deepEqual(findPackedLines(`${longStringLine}\n${longLineComment}\n${longBlockComment}\n${longForSingleStmt}\n`), []);

  // Negative: new ui/ file with 1 packed line fails; baseline file growing to 2 fails
  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/pages/NewPacked.java": `class NewPacked { void f() {\n  ${packedLine}\n} }\n`,
    "android/java/ha/chi/neo/ui/pages/LegacyPacked.java": `class LegacyPacked { void f() {\n  ${packedLine}\n  ${packedLine}\n} }\n`,
  }, { packedLinesBaseline: { "ui/pages/LegacyPacked.java": 1 } });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));

  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 2, JSON.stringify(badRes.errors));
  assert.match(badRes.errors[0], /LegacyPacked\.java.*2.*1/);
  assert.match(badRes.errors[1], /NewPacked\.java.*1.*0/);
});

test("4. diagnostic isolation guard blocks business refs, allows comments/strings, diagnostic internals, and allowlisted entries", (t) => {
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/pages/NormalPage.java": [
      "package ha.chi.neo.ui.pages;",
      "// Documentation mentions ChaosFixtures and NativePerfBench",
      "/* Block comment: ChaosConsoleUi.showConsole() */",
      'class NormalPage { String label = "ChaosFixtures"; }',
    ].join("\n"),
    "android/java/ha/chi/neo/ui/shell/ChaosConsoleUi.java":
      "package ha.chi.neo.ui.shell; class ChaosConsoleUi { Object x = ChaosFixtures.class; }",
    "android/java/ha/chi/neo/ui/shell/NativeWorkspaceShell.java":
      "package ha.chi.neo.ui.shell; class NativeWorkspaceShell { void open() { ChaosConsoleUi.show(); } }",
    "android/java/ha/chi/neo/ui/shell/NativeThemeDialog.java":
      "package ha.chi.neo.ui.shell; class NativeThemeDialog { void open() { ChaosConsoleUi.show(); } }",
  });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));

  const okRes = runNativeHostLint({ root: okDir });
  assert.equal(okRes.errors.length, 0, JSON.stringify(okRes.errors));

  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/pages/LeakyPage.java":
      "package ha.chi.neo.ui.pages;\nclass LeakyPage { void run() { ChaosFixtures.build(); } }\n",
    "android/java/ha/chi/neo/ui/shell/NativeSettingsEntry.java":
      "package ha.chi.neo.ui.shell;\nclass NativeSettingsEntry { void run() { ChaosConsoleUi.show(); } }\n",
  });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));

  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 2, JSON.stringify(badRes.errors));
  assert.match(badRes.errors[0], /LeakyPage\.java:2.*ChaosFixtures/);
  assert.match(badRes.errors[1], /NativeSettingsEntry\.java:2.*ChaosConsoleUi/);
});

test("5. ui/shell/ same-package mutual-reference guard is shrink-only and ignores comments/one-way refs", (t) => {
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/Alpha.java": "package ha.chi.neo.ui.shell; class Alpha { Beta b; }",
    "android/java/ha/chi/neo/ui/shell/Beta.java": "package ha.chi.neo.ui.shell; class Beta { /* Alpha */ }",
    "android/java/ha/chi/neo/ui/shell/LegacyA.java": "package ha.chi.neo.ui.shell; class LegacyA { LegacyB b; }",
    "android/java/ha/chi/neo/ui/shell/LegacyB.java": "package ha.chi.neo.ui.shell; class LegacyB { LegacyA a; }",
  }, { shellMutualPairs: ["LegacyA <-> LegacyB", "RemovedX <-> RemovedY"] });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));

  const okRes = runNativeHostLint({ root: okDir });
  assert.equal(okRes.errors.length, 0, JSON.stringify(okRes.errors));
  assert.deepEqual(okRes.shellMutualPairs, ["LegacyA <-> LegacyB"]);

  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/Alpha.java": "package ha.chi.neo.ui.shell; class Alpha { Beta b; }",
    "android/java/ha/chi/neo/ui/shell/Beta.java": "package ha.chi.neo.ui.shell; class Beta { Alpha a; }",
  }, { shellMutualPairs: [] });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));

  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 1, JSON.stringify(badRes.errors));
  assert.match(badRes.errors[0], /Alpha <-> Beta/);
});

test("6a. R-22 overscroll guard: matching OVER_SCROLL_NEVER passes; mismatch & OVER_SCROLL_ALWAYS fail", (t) => {
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/widgets/GoodScroll.java": [
      "class GoodScroll extends ScrollView {",
      "  void init() {",
      "    setOverScrollMode(OVER_SCROLL_NEVER);",
      "    RecyclerView rv = new RecyclerView(ctx);",
      "    rv.setOverScrollMode(OVER_SCROLL_NEVER);",
      "    // comment: OVER_SCROLL_ALWAYS",
      "  }",
      "}",
    ].join("\n"),
  });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));
  assert.equal(runNativeHostLint({ root: okDir }).errors.length, 0);

  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/widgets/MismatchScroll.java": [
      "class MismatchScroll {",
      "  void init() {",
      "    ScrollView a = new ScrollView(ctx);",
      "    a.setOverScrollMode(OVER_SCROLL_NEVER);",
      "    HorizontalScrollView b = new android.widget.HorizontalScrollView(ctx);",
      "  }",
      "}",
    ].join("\n"),
    "android/java/ha/chi/neo/ui/widgets/AlwaysScroll.java": [
      "class AlwaysScroll {",
      "  void init(ScrollView s) {",
      "    s.setOverScrollMode(View.OVER_SCROLL_ALWAYS);",
      "    s.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);",
      "  }",
      "}",
    ].join("\n"),
  });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));
  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 3, JSON.stringify(badRes.errors));
  assert.ok(badRes.errors.some((e) => /AlwaysScroll\.java:3.*OVER_SCROLL_ALWAYS/.test(e)));
  assert.ok(badRes.errors.some((e) => /AlwaysScroll\.java:4.*OVER_SCROLL_IF_CONTENT_SCROLLS/.test(e)));
  assert.ok(badRes.errors.some((e) => /MismatchScroll\.java.*2.*1.*OVER_SCROLL_NEVER/.test(e)));
});

test("6b. R-22 .bodyTypeface / .bodyBoldTypeface allowed only in ui/theme/NativeTheme.java", (t) => {
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/theme/NativeTheme.java":
      "class NativeTheme { void f(Object o) { o.bodyTypeface(); o.bodyBoldTypeface(); } }\n",
    "android/java/ha/chi/neo/ui/pages/OkFont.java":
      "class OkFont { // .bodyTypeface in comment\n  void f(Theme t) { t.readTypeface(); t.uiTypeface(); }\n}\n",
  });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));
  assert.equal(runNativeHostLint({ root: okDir }).errors.length, 0);

  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/pages/BadFont.java":
      "class BadFont { void f(NativeTheme t) { var a = t.bodyTypeface; var b = t.bodyBoldTypeface; } }\n",
  });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));
  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 2, JSON.stringify(badRes.errors));
  assert.match(badRes.errors[0], /BadFont\.java:1.*\.bodyTypeface/);
  assert.match(badRes.errors[1], /BadFont\.java:1.*\.bodyBoldTypeface/);
});

test("6c. R-22 raw skin literals and ThemePrefs.SKIN_* isolation (allows ui/theme & NativeThemeDialog, blocks UiToast & others)", (t) => {
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/theme/SkinRules.java":
      'class SkinRules { String a = "shise"; String b = ThemePrefs.SKIN_SHISE; }\n',
    "android/java/ha/chi/neo/ui/shell/NativeThemeDialog.java":
      'class NativeThemeDialog { String a = "native"; String b = ThemePrefs.SKIN_QIUSUO; }\n',
    "android/java/ha/chi/neo/ui/pages/CleanSkinPage.java":
      '// comment mentions "shise" and ThemePrefs.SKIN_SHISE\nclass CleanSkinPage { boolean ok(SkinRules r) { return r.isSoftTonal(); } }\n',
  });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));
  assert.equal(runNativeHostLint({ root: okDir }).errors.length, 0);

  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/pages/BadSkinPage.java":
      'class BadSkinPage { String s = "shise"; String w = "sujian"; String c = ThemePrefs.SKIN_SHISE; }\n',
    "android/java/ha/chi/neo/ui/theme/UiToast.java":
      'class UiToast { String s = "qiusuo"; String c = ThemePrefs.SKIN_ZHUYUE; }\n',
  });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));
  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 5, JSON.stringify(badRes.errors));
  assert.ok(badRes.errors.some((e) => /BadSkinPage\.java:1.*"shise"/.test(e)));
  assert.ok(badRes.errors.some((e) => /BadSkinPage\.java:1.*"sujian"/.test(e)));
  assert.ok(badRes.errors.some((e) => /BadSkinPage\.java:1.*ThemePrefs\.SKIN_SHISE/.test(e)));
  assert.ok(badRes.errors.some((e) => /UiToast\.java:1.*"qiusuo"/.test(e)));
  assert.ok(badRes.errors.some((e) => /UiToast\.java:1.*ThemePrefs\.SKIN_ZHUYUE/.test(e)));
});

test("6d. R-22 smoothness & zero-anim global bans (INFINITE, removed UiMotion, setLayerType, RenderEffect, zero window anim)", (t) => {
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/theme/UiMotion.java":
      "class UiMotion { // ValueAnimator.INFINITE popIn( setLayerType( RenderEffect setWindowAnimations(0)\n  void drawerSlideIn() { anim.setRepeatCount(0); }\n}\n",
    "android/java/ha/chi/neo/ui/theme/ThemeDialogHelper.java":
      "class ThemeDialogHelper { void apply(Window w, int animId) { if (animId != 0) w.setWindowAnimations(animId); } }\n",
  });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));
  assert.equal(runNativeHostLint({ root: okDir }).errors.length, 0);

  const badDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/theme/UiMotion.java": [
      "class UiMotion {",
      "  void a() { v.setRepeatCount(ValueAnimator.INFINITE); }",
      "  void b() { o.setRepeatCount(ObjectAnimator.INFINITE); }",
      "  void c() { popIn(view); }",
      "}",
    ].join("\n"),
    "android/java/ha/chi/neo/ui/widgets/CodeBlockView.java":
      "class CodeBlockView { void f() { setLayerType(LAYER_TYPE_SOFTWARE, null); } }\n",
    "android/java/ha/chi/neo/ui/shell/ShellLayoutHelper.java":
      "class ShellLayoutHelper { void f() { v.setRenderEffect(RenderEffect.createBlurEffect(1, 1, null)); } }\n",
    "android/java/ha/chi/neo/ui/theme/ThemeDialogHelper.java": [
      "class ThemeDialogHelper {",
      "  void a(Window w) { w.setWindowAnimations(0); }",
      "  void b(PopupWindow p) { p.setAnimationStyle(0); }",
      "}",
    ].join("\n"),
  });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));

  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 7, JSON.stringify(badRes.errors));
  assert.ok(badRes.errors.some((e) => /UiMotion\.java:2.*ValueAnimator\.INFINITE/.test(e)));
  assert.ok(badRes.errors.some((e) => /UiMotion\.java:3.*ObjectAnimator\.INFINITE/.test(e)));
  assert.ok(badRes.errors.some((e) => /UiMotion\.java:4.*popIn\(/.test(e)));
  assert.ok(badRes.errors.some((e) => /CodeBlockView\.java:1.*setLayerType\(/.test(e)));
  assert.ok(badRes.errors.some((e) => /ShellLayoutHelper\.java:1.*RenderEffect/.test(e)));
  assert.ok(badRes.errors.some((e) => /ThemeDialogHelper\.java:2.*setWindowAnimations\(0\)/.test(e)));
  assert.ok(badRes.errors.some((e) => /ThemeDialogHelper\.java:3.*setAnimationStyle\(0\)/.test(e)));
});

test("scanJava handles escaped quotes and preserves newlines across all modes", () => {
  const src = 'String a = "hi \\"shise\\"";\n/* multi\nline */\nint x = 1; // tail\n';
  assert.equal(scanJava(src, "code").split("\n").length, src.split("\n").length);
  assert.equal(scanJava(src, "compact").split("\n").length, src.split("\n").length);
  assert.equal(scanJava(src, "commentsOnly").split("\n").length, src.split("\n").length);
  assert.ok(!scanJava(src, "code").includes("shise"));
  assert.ok(scanJava(src, "commentsOnly").includes('\\"shise\\"'));
  assert.ok(!scanJava(src, "commentsOnly").includes("tail"));
});

test("7. R-21.5 legacyJavaWaveTests freeze allows frozen items & semantic tests, blocks new wave names & stale baseline entries", (t) => {
  const realBaseline = JSON.parse(
    fs.readFileSync(path.join(REAL_ROOT, "scripts", "native-host-lint-baseline.json"), "utf8"),
  );
  assert.equal(realBaseline.legacyJavaWaveTests.length, 20);
  for (const relPath of realBaseline.legacyJavaWaveTests) {
    assert.match(path.basename(relPath), LEGACY_JAVA_WAVE_TEST_RE, `frozen entry should match wave regex: ${relPath}`);
  }

  // Positive: frozen wave tests on disk + semantic non-wave tests pass
  const okDir = makeSyntheticRepo({
    "android/tests/ha/chi/neo/P0BridgeEnvTest.java": "class P0BridgeEnvTest {}\n",
    "android/tests/ha/chi/neo/Wave3SecurityTest.java": "class Wave3SecurityTest {}\n",
    "android/tests/ha/chi/neo/ui/shell/Batch06UiSemanticsTest.java": "class Batch06UiSemanticsTest {}\n",
    "android/tests/ha/chi/neo/Stab2LHostTest.java": "class Stab2LHostTest {}\n",
    "android/tests/ha/chi/neo/SessionRoutingTest.java": "class SessionRoutingTest {}\n",
    "android/tests/ha/chi/neo/PageShellKitLayoutTest.java": "class PageShellKitLayoutTest {}\n",
    "android/tests/ha/chi/neo/PermCardBeta04PolishTest.java": "class PermCardBeta04PolishTest {}\n",
  }, {
    legacyJavaWaveTests: [
      "ha/chi/neo/P0BridgeEnvTest.java",
      "ha/chi/neo/Wave3SecurityTest.java",
      "ha/chi/neo/ui/shell/Batch06UiSemanticsTest.java",
    ],
  });
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));

  const okRes = runNativeHostLint({ root: okDir });
  assert.equal(okRes.errors.length, 0, JSON.stringify(okRes.errors));
  assert.equal(okRes.testFiles, 7);

  // Negative: new wave-named tests outside freeze list + stale deleted entry in freeze list fail
  const badDir = makeSyntheticRepo({
    "android/tests/ha/chi/neo/P0BridgeEnvTest.java": "class P0BridgeEnvTest {}\n",
    "android/tests/ha/chi/neo/Wave7FooTest.java": "class Wave7FooTest {}\n",
    "android/tests/ha/chi/neo/P3NewWaveTest.java": "class P3NewWaveTest {}\n",
    "android/tests/ha/chi/neo/ui/shell/Batch07BarTest.java": "class Batch07BarTest {}\n",
    "android/tests/ha/chi/neo/SessionRoutingTest.java": "class SessionRoutingTest {}\n",
  }, {
    legacyJavaWaveTests: [
      "ha/chi/neo/P0BridgeEnvTest.java",
      "ha/chi/neo/DeletedWaveTest.java",
    ],
  });
  t.after(() => fs.rmSync(badDir, { recursive: true, force: true }));

  const badRes = runNativeHostLint({ root: badDir });
  assert.equal(badRes.errors.length, 4, JSON.stringify(badRes.errors));
  assert.ok(badRes.errors.some((e) => e.includes("DeletedWaveTest.java") && e.includes("已不存在")));
  assert.ok(badRes.errors.some((e) => e.includes("Wave7FooTest.java") && e.includes("legacyJavaWaveTests")));
  assert.ok(badRes.errors.some((e) => e.includes("P3NewWaveTest.java") && e.includes("legacyJavaWaveTests")));
  assert.ok(badRes.errors.some((e) => e.includes("Batch07BarTest.java") && e.includes("legacyJavaWaveTests")));

  const cliBad = runCli(badDir);
  assert.notEqual(cliBad.status, 0);
  assert.match(cliBad.stderr, /Wave7FooTest\.java/);
});

test("8. R-21.4 ui/shell/ multi-hop SCC guard catches new 3-hop cycles, SCC expansion, SCC merges, and new intra-SCC edges while allowing shrinking", (t) => {
  // 1) Positive: exact baseline 3-hop SCC and shrunk subset (broken cycle) both pass
  const base3 = {
    shellMutualPairs: [],
    shellSccs: [["A", "B", "C"]],
    shellSccEdges: ["A -> B", "B -> C", "C -> A"],
  };
  const okDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/A.java": "package ha.chi.neo.ui.shell; class A { B b; }",
    "android/java/ha/chi/neo/ui/shell/B.java": "package ha.chi.neo.ui.shell; class B { C c; }",
    "android/java/ha/chi/neo/ui/shell/C.java": "package ha.chi.neo.ui.shell; class C { A a; }",
    "android/java/ha/chi/neo/ui/shell/Leaf.java": "package ha.chi.neo.ui.shell; class Leaf { A a; }",
  }, base3);
  t.after(() => fs.rmSync(okDir, { recursive: true, force: true }));
  const okRes = runNativeHostLint({ root: okDir });
  assert.equal(okRes.errors.length, 0, JSON.stringify(okRes.errors));
  assert.deepEqual(okRes.shellSccs, [["A", "B", "C"]]);
  assert.deepEqual(okRes.shellSccEdges, ["A -> B", "B -> C", "C -> A"]);

  // Shrunk: removing C -> A eliminates the SCC cleanly
  const shrunkDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/A.java": "package ha.chi.neo.ui.shell; class A { B b; }",
    "android/java/ha/chi/neo/ui/shell/B.java": "package ha.chi.neo.ui.shell; class B { C c; }",
    "android/java/ha/chi/neo/ui/shell/C.java": "package ha.chi.neo.ui.shell; class C {}",
  }, base3);
  t.after(() => fs.rmSync(shrunkDir, { recursive: true, force: true }));
  const shrunkRes = runNativeHostLint({ root: shrunkDir });
  assert.equal(shrunkRes.errors.length, 0, JSON.stringify(shrunkRes.errors));
  assert.deepEqual(shrunkRes.shellSccs, []);

  // 2) Negative: brand-new 3-hop cycle A -> B -> C -> A (even with 0 2-hop mutual pairs!) fails
  const new3Dir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/A.java": "package ha.chi.neo.ui.shell; class A { B b; }",
    "android/java/ha/chi/neo/ui/shell/B.java": "package ha.chi.neo.ui.shell; class B { C c; }",
    "android/java/ha/chi/neo/ui/shell/C.java": "package ha.chi.neo.ui.shell; class C { A a; }",
  }, { shellMutualPairs: [], shellSccs: [], shellSccEdges: [] });
  t.after(() => fs.rmSync(new3Dir, { recursive: true, force: true }));
  const new3Res = runNativeHostLint({ root: new3Dir });
  assert.equal(new3Res.shellMutualPairs.length, 0);
  assert.ok(new3Res.errors.some((e) => /多跳循环依赖 SCC.*A, B, C/.test(e)), JSON.stringify(new3Res.errors));
  assert.ok(new3Res.errors.some((e) => /SCC 环内有向边.*A -> B.*A -> B -> C -> A/.test(e)), JSON.stringify(new3Res.errors));

  // 3) Negative: expanding baseline SCC [A,B,C] by pulling in D fails
  const expandDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/A.java": "package ha.chi.neo.ui.shell; class A { B b; }",
    "android/java/ha/chi/neo/ui/shell/B.java": "package ha.chi.neo.ui.shell; class B { C c; }",
    "android/java/ha/chi/neo/ui/shell/C.java": "package ha.chi.neo.ui.shell; class C { A a; D d; }",
    "android/java/ha/chi/neo/ui/shell/D.java": "package ha.chi.neo.ui.shell; class D { A a; }",
  }, base3);
  t.after(() => fs.rmSync(expandDir, { recursive: true, force: true }));
  const expandRes = runNativeHostLint({ root: expandDir });
  assert.ok(expandRes.errors.some((e) => /多跳循环依赖 SCC.*超出基线成员：D/.test(e)), JSON.stringify(expandRes.errors));

  // 4) Negative: merging two disjoint baseline SCCs [A,B,C] and [X,Y,Z] fails
  const mergeDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/A.java": "package ha.chi.neo.ui.shell; class A { B b; X x; }",
    "android/java/ha/chi/neo/ui/shell/B.java": "package ha.chi.neo.ui.shell; class B { C c; }",
    "android/java/ha/chi/neo/ui/shell/C.java": "package ha.chi.neo.ui.shell; class C { A a; }",
    "android/java/ha/chi/neo/ui/shell/X.java": "package ha.chi.neo.ui.shell; class X { Y y; }",
    "android/java/ha/chi/neo/ui/shell/Y.java": "package ha.chi.neo.ui.shell; class Y { Z z; }",
    "android/java/ha/chi/neo/ui/shell/Z.java": "package ha.chi.neo.ui.shell; class Z { X x; A a; }",
  }, {
    shellMutualPairs: [],
    shellSccs: [["A", "B", "C"], ["X", "Y", "Z"]],
    shellSccEdges: ["A -> B", "B -> C", "C -> A", "X -> Y", "Y -> Z", "Z -> X"],
  });
  t.after(() => fs.rmSync(mergeDir, { recursive: true, force: true }));
  const mergeRes = runNativeHostLint({ root: mergeDir });
  assert.ok(mergeRes.errors.some((e) => /合并多个历史 SCC/.test(e)), JSON.stringify(mergeRes.errors));

  // 5) Negative: adding a new intra-SCC shortcut edge A -> C inside existing SCC [A,B,C,D] (without creating a 2-hop pair) fails
  const edgeDir = makeSyntheticRepo({
    "android/java/ha/chi/neo/ui/shell/A.java": "package ha.chi.neo.ui.shell; class A { B b; C c; }",
    "android/java/ha/chi/neo/ui/shell/B.java": "package ha.chi.neo.ui.shell; class B { C c; }",
    "android/java/ha/chi/neo/ui/shell/C.java": "package ha.chi.neo.ui.shell; class C { D d; }",
    "android/java/ha/chi/neo/ui/shell/D.java": "package ha.chi.neo.ui.shell; class D { A a; }",
  }, {
    shellMutualPairs: [],
    shellSccs: [["A", "B", "C", "D"]],
    shellSccEdges: ["A -> B", "B -> C", "C -> D", "D -> A"],
  });
  t.after(() => fs.rmSync(edgeDir, { recursive: true, force: true }));
  const edgeRes = runNativeHostLint({ root: edgeDir });
  assert.equal(edgeRes.errors.length, 1, JSON.stringify(edgeRes.errors));
  assert.match(edgeRes.errors[0], /A -> C.*A -> C -> D -> A/);
});
