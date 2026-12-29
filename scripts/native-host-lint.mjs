#!/usr/bin/env node
// native-host-lint.mjs —— Android 根包收缩上限、UI 压缩行、诊断隔离、ui/shell 同包互引与全局 UI 词法红线（R-21 / R-22，零外部依赖）
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const DEFAULT_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const DEFAULT_BASELINE_NAME = "scripts/native-host-lint-baseline.json";

export const ROOT_DEFAULT_MAX_LINES = 600;
export const MAIN_ACTIVITY_HARD_MAX_LINES = 2200;
export const PACKED_LINE_MAX_CHARS = 180;
export const PACKED_LINE_MIN_SEMICOLONS = 2;
export const LEGACY_JAVA_WAVE_TEST_RE = /^(?:P[0-4](?=[A-Z])|.*Wave\d+|Batch\d+|(?:Fix|Audit)\d+)/;

export const DIAGNOSTIC_CLASSES = new Set([
  "NativePerfBench",
  "NativePerfBenchFixtures",
  "ChaosFixtures",
  "ChaosStressStages",
  "ChaosDestructionStages",
  "ChaosBlackbox",
  "ChaosMetrics",
  "ChaosConsoleUi",
  "NativeParityIo",
  "IdleFrameProbe",
]);

// 精确匹配当前生产代码实际引用诊断内部类的入口文件（由 rg 核验，严禁放宽）
export const DIAGNOSTIC_ENTRY_ALLOWLIST = new Set([
  "ui/shell/NativeWorkspaceShell.java",
  "ui/shell/NativeThemeDialog.java",
]);

const DIAGNOSTIC_RE = new RegExp(`\\b(${[...DIAGNOSTIC_CLASSES].join("|")})\\b`, "g");
const SCROLLABLE_RE = /\b(?:new\s+(?:[\w]+\.)*(?:ScrollView|HorizontalScrollView|NestedScrollView|RecyclerView|ListView|GridView)\s*\(|extends\s+(?:[\w]+\.)*(?:ScrollView|HorizontalScrollView|NestedScrollView|RecyclerView|ListView|GridView)\b(?!\s*\.))/g;
const OVER_SCROLL_NEVER_RE = /\bOVER_SCROLL_NEVER\b/g;
const OVER_SCROLL_BAD_RE = /\b(?:OVER_SCROLL_IF_CONTENT_SCROLLS|OVER_SCROLL_ALWAYS)\b/g;
const BODY_TYPEFACE_RE = /\.body(?:Bold)?Typeface\b/g;
const RAW_SKIN_LITERAL_RE = /(?<!\\)"(?:goucheng|shise|zhuyue|qiusuo|sujian|native)"/g;
const SKIN_CONST_RE = /\bThemePrefs\.SKIN_[A-Z0-9_]+\b/g;
const INFINITE_ANIM_RE = /\b(?:ValueAnimator|ObjectAnimator)\.INFINITE\b/g;
const REMOVED_UIMOTION_RE = /\b(?:popIn|sheetSlideIn|dialogFadeScaleIn|rotateTo|fadeScaleVisible|bounceTick|staggerRevealRow)\s*\(/g;
const SET_LAYER_TYPE_RE = /\bsetLayerType\s*\(/g;
const RENDER_EFFECT_RE = /\bRenderEffect\b/g;
const ZERO_WINDOW_ANIM_RE = /\b(?:setWindowAnimations|setAnimationStyle)\s*\(\s*0\s*\)/g;

const toPosix = (p) => p.replace(/\\/g, "/");

function defaultWalk(dir, pred, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) defaultWalk(full, pred, out);
    else if (pred(full, e.name)) out.push(full);
  }
  return out;
}

function defaultLineCount(src) {
  if (!src) return 0;
  const lines = src.split("\n");
  return lines[lines.length - 1] === "" ? lines.length - 1 : lines.length;
}

function lineAt(text, idx) {
  return text.slice(0, idx).split("\n").length;
}

/**
 * 统一 Java 词法剥离器：
 * - mode="code": 注释与字符串/字符字面量均替换为空格（保留换行与偏移），与 native-lint.mjs stripJava 等价
 * - mode="compact": 移除注释，清空字符串/字符字面量内容但保留引号 "" / '' 与换行（用于防压缩行误报）
 * - mode="commentsOnly": 仅剥离注释（保留字符串字面量与换行，用于扫描皮肤硬编码字符串）
 */
export function scanJava(src, mode = "code") {
  let out = "", i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i], d = src[i + 1];
    if (c === "/" && d === "/") {
      while (i < n && src[i] !== "\n") {
        if (mode !== "compact") out += " ";
        i++;
      }
      continue;
    }
    if (c === "/" && d === "*") {
      if (mode !== "compact") out += "  ";
      i += 2;
      let hadNl = false;
      while (i < n && !(src[i] === "*" && src[i + 1] === "/")) {
        if (src[i] === "\n") { out += "\n"; hadNl = true; }
        else if (mode !== "compact") out += " ";
        i++;
      }
      if (mode === "compact" && !hadNl) out += " ";
      if (i < n) {
        if (mode !== "compact") out += "  ";
        i += 2;
      }
      continue;
    }
    if (c === '"' && d === '"' && src[i + 2] === '"') {
      if (mode === "commentsOnly") out += '"""';
      else if (mode === "compact") out += '""';
      else out += "   ";
      i += 3;
      while (i < n && !(src[i] === '"' && src[i + 1] === '"' && src[i + 2] === '"')) {
        if (src[i] === "\\") {
          const nxt = src[i + 1] ?? "";
          if (mode === "commentsOnly") out += "\\" + nxt;
          else if (mode === "code") out += nxt === "\n" ? " \n" : "  ";
          else if (nxt === "\n") out += "\n";
          i += 2;
          continue;
        }
        if (mode === "commentsOnly") out += src[i];
        else if (mode === "code") out += src[i] === "\n" ? "\n" : " ";
        else if (src[i] === "\n") out += "\n";
        i++;
      }
      if (i < n) {
        if (mode === "commentsOnly") out += '"""';
        else if (mode === "code") out += "   ";
        i += 3;
      }
      continue;
    }
    if (c === '"' || c === "'") {
      const q = c;
      if (mode === "commentsOnly" || mode === "compact") out += q;
      else out += " ";
      i++;
      while (i < n && src[i] !== q) {
        if (src[i] === "\\") {
          const nxt = src[i + 1] ?? "";
          if (mode === "commentsOnly") out += "\\" + nxt;
          else if (mode === "code") out += nxt === "\n" ? " \n" : "  ";
          else if (nxt === "\n") out += "\n";
          i += 2;
          continue;
        }
        if (mode === "commentsOnly") out += src[i];
        else if (mode === "code") out += src[i] === "\n" ? "\n" : " ";
        else if (src[i] === "\n") out += "\n";
        i++;
      }
      if (i < n) {
        if (mode === "commentsOnly" || mode === "compact") out += q;
        else out += " ";
        i++;
      }
      continue;
    }
    out += c;
    i++;
  }
  return out;
}

function stripForHeaders(line) {
  let out = "", i = 0;
  while (i < line.length) {
    const m = /^for\s*\(/.exec(line.slice(i));
    if (m && (i === 0 || !/[A-Za-z0-9_$]/.test(line[i - 1]))) {
      out += "for()";
      let j = i + m[0].length, depth = 1;
      while (j < line.length && depth > 0) {
        if (line[j] === "(") depth++;
        else if (line[j] === ")") depth--;
        j++;
      }
      i = j;
      continue;
    }
    out += line[i++];
  }
  return out;
}

export function findPackedLines(raw, maxChars = PACKED_LINE_MAX_CHARS, minSemicolons = PACKED_LINE_MIN_SEMICOLONS) {
  const compact = scanJava(raw, "compact");
  const lines = compact.split("\n");
  const hits = [];
  for (let idx = 0; idx < lines.length; idx++) {
    const trimmed = lines[idx].trim();
    if (trimmed.length <= maxChars) continue;
    const noFor = stripForHeaders(trimmed);
    const semis = (noFor.match(/;/g) || []).length;
    if (semis >= minSemicolons) hits.push(idx + 1);
  }
  return hits;
}

/** Tarjan 强连通分量计算（仅返回 size > 1 的非平凡 SCC，成员与分量均稳定排序）。 */
export function computeShellSccs(nodes, adj) {
  let index = 0;
  const stack = [];
  const onStack = new Set();
  const idxMap = new Map();
  const lowMap = new Map();
  const sccs = [];

  function strongconnect(v) {
    idxMap.set(v, index);
    lowMap.set(v, index);
    index++;
    stack.push(v);
    onStack.add(v);

    for (const w of [...(adj.get(v) || [])].sort()) {
      if (!adj.has(w)) continue;
      if (!idxMap.has(w)) {
        strongconnect(w);
        lowMap.set(v, Math.min(lowMap.get(v), lowMap.get(w)));
      } else if (onStack.has(w)) {
        lowMap.set(v, Math.min(lowMap.get(v), idxMap.get(w)));
      }
    }

    if (lowMap.get(v) === idxMap.get(v)) {
      const comp = [];
      let w;
      do {
        w = stack.pop();
        onStack.delete(w);
        comp.push(w);
      } while (w !== v);
      if (comp.length > 1) sccs.push(comp.sort());
    }
  }

  for (const node of nodes) {
    if (!idxMap.has(node)) strongconnect(node);
  }
  return sccs.sort((a, b) => b.length - a.length || a[0].localeCompare(b[0]));
}

/** 计算从 to 回到 from 的 BFS 最短有向环路径 [from, to, ..., from]。 */
export function findShortestShellCycle(from, to, adj) {
  if (from === to) return [from, to];
  const visited = new Set([to]);
  const parent = new Map();
  const queue = [to];
  let head = 0;
  while (head < queue.length) {
    const cur = queue[head++];
    for (const next of [...(adj.get(cur) || [])].sort()) {
      if (next === from) {
        const rev = [];
        let node = cur;
        while (node !== undefined) {
          rev.push(node);
          node = parent.get(node);
        }
        rev.reverse();
        return [from, ...rev, from];
      }
      if (!visited.has(next) && adj.has(next)) {
        visited.add(next);
        parent.set(next, cur);
        queue.push(next);
      }
    }
  }
  return null;
}

function loadBaseline(root, opts, recordFail) {
  if (opts.baseline && typeof opts.baseline === "object") return opts.baseline;
  const candidate = opts.baselinePath
    ? path.resolve(opts.baselinePath)
    : path.join(root, DEFAULT_BASELINE_NAME);
  if (fs.existsSync(candidate)) {
    try {
      const parsed = JSON.parse(fs.readFileSync(candidate, "utf8"));
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) return parsed;
      recordFail(toPosix(path.relative(root, candidate)), "基线文件根节点必须是 JSON 对象");
      return {};
    } catch (e) {
      recordFail(toPosix(path.relative(root, candidate)), `基线 JSON 解析失败：${e.message}`);
      return {};
    }
  }
  if (opts.baselinePath || path.resolve(root) === DEFAULT_ROOT) {
    recordFail(DEFAULT_BASELINE_NAME, "缺少基线文件 scripts/native-host-lint-baseline.json");
  }
  return {};
}

export function runNativeHostLint(opts = {}) {
  const root = path.resolve(opts.root || DEFAULT_ROOT);
  const javaRoot = opts.javaRoot || path.join(root, "android", "java", "ha", "chi", "neo");
  const uiRoot = opts.uiRoot || path.join(javaRoot, "ui");
  const testsRoot = opts.testsRoot || path.join(root, "android", "tests");
  const stripCode = opts.stripJava || ((s) => scanJava(s, "code"));
  const lineCount = opts.lineCount || defaultLineCount;
  const walk = opts.walk || defaultWalk;
  const rel = opts.rel || ((p) => toPosix(path.relative(root, p)));

  const errors = [];
  const recordFail = (where, msg) => {
    errors.push(`${where}: ${msg}`);
    if (typeof opts.fail === "function") opts.fail(where, msg);
  };

  const baseline = loadBaseline(root, opts, recordFail);
  const rootMaxLines = baseline.rootMaxLines || {};
  const packedLinesBaseline = baseline.packedLinesBaseline || {};
  const allowedMutualPairs = new Set(Array.isArray(baseline.shellMutualPairs) ? baseline.shellMutualPairs : []);
  const diagAllow = opts.diagnosticAllowlist ? new Set(opts.diagnosticAllowlist) : DIAGNOSTIC_ENTRY_ALLOWLIST;

  // ── R-21.1 Android 根包（android/java/ha/chi/neo/*.java）收缩上限 ────────
  const rootJavaFiles = fs.existsSync(javaRoot)
    ? fs.readdirSync(javaRoot, { withFileTypes: true })
        .filter((e) => e.isFile() && e.name.endsWith(".java"))
        .map((e) => path.join(javaRoot, e.name))
        .sort()
    : [];

  for (const file of rootJavaFiles) {
    const raw = fs.readFileSync(file, "utf8");
    const lc = lineCount(raw);
    const name = path.basename(file);
    const w = rel(file);
    if (name === "MainActivity.java" && lc > MAIN_ACTIVITY_HARD_MAX_LINES) {
      recordFail(w, `总行数 ${lc} 超过硬天花板 ${MAIN_ACTIVITY_HARD_MAX_LINES}（请将新功能拆入 ui/*）`);
      continue;
    }
    const hasBase = Object.prototype.hasOwnProperty.call(rootMaxLines, name);
    const cap = hasBase ? Number(rootMaxLines[name]) : ROOT_DEFAULT_MAX_LINES;
    if (lc > cap) {
      recordFail(
        w,
        hasBase
          ? `Android 根包文件行数 ${lc} 超过收缩基线 ${cap}（只允许缩减，禁止继续膨胀）`
          : `Android 根包文件行数 ${lc} 超过上限 ${ROOT_DEFAULT_MAX_LINES}（新增根包文件须 ≤ ${ROOT_DEFAULT_MAX_LINES} 行）`,
      );
    }
  }

  // ── 扫描 ui/**/*.java（R-21.2 / R-21.3 / R-22 全量词法门禁）──────────────
  const uiJavaFiles = walk(uiRoot, (_, name) => name.endsWith(".java")).sort();
  const shellTokens = new Map();
  let packedFilesCount = 0;
  let packedLinesTotal = 0;

  for (const file of uiJavaFiles) {
    const raw = fs.readFileSync(file, "utf8");
    const code = stripCode(raw);
    const w = rel(file);
    const uiRel = toPosix(path.relative(javaRoot, file));
    const clsName = path.basename(file, ".java");

    // 采集 ui/shell/*.java 同包标识符表供 R-21.4 使用
    if (path.dirname(file) === path.join(uiRoot, "shell")) {
      shellTokens.set(clsName, new Set(code.match(/[A-Za-z_][A-Za-z0-9_]*/g) || []));
    }

    // R-21.2 UI 压缩多语句长行防绕过（S5-25）
    const packedLineNums = findPackedLines(raw);
    if (packedLineNums.length > 0) {
      packedFilesCount++;
      packedLinesTotal += packedLineNums.length;
    }
    const allowedPacked = Object.prototype.hasOwnProperty.call(packedLinesBaseline, uiRel)
      ? Number(packedLinesBaseline[uiRel])
      : 0;
    if (packedLineNums.length > allowedPacked) {
      const sample = packedLineNums.slice(0, 5).map((n) => `L${n}`).join(", ");
      recordFail(
        w,
        `UI 压缩多语句行（>${PACKED_LINE_MAX_CHARS} 字符且 ≥${PACKED_LINE_MIN_SEMICOLONS} 分号）共 ${packedLineNums.length} 行，超过收缩基线 ${allowedPacked}（命中：${sample}）`,
      );
    }

    // R-21.3 诊断隔离红线（S4-11）
    if (!DIAGNOSTIC_CLASSES.has(clsName) && !diagAllow.has(uiRel)) {
      const seen = new Set();
      for (const m of code.matchAll(DIAGNOSTIC_RE)) {
        const ln = lineAt(code, m.index);
        const key = `${ln}:${m[1]}`;
        if (seen.has(key)) continue;
        seen.add(key);
        recordFail(
          `${w}:${ln}`,
          `诊断隔离红线：业务类禁止引用诊断内部类 ${m[1]}（仅允许诊断类内部或白名单入口引用）`,
        );
      }
    }

    // R-22.1 滚动容器 overscroll 禁用守卫（自 P2UiIntegrationR2Test 上提）
    for (const m of code.matchAll(OVER_SCROLL_BAD_RE)) {
      recordFail(`${w}:${lineAt(code, m.index)}`, `禁止使用 ${m[0]}（UI 滚动容器必须使用 OVER_SCROLL_NEVER）`);
    }
    const scrollables = [...code.matchAll(SCROLLABLE_RE)].length;
    if (scrollables > 0) {
      const neverCount = [...code.matchAll(OVER_SCROLL_NEVER_RE)].length;
      if (neverCount < scrollables) {
        recordFail(
          w,
          `检测到 ${scrollables} 处滚动容器构造/继承，但仅包含 ${neverCount} 处 OVER_SCROLL_NEVER（全部 UI 滚动容器必须禁用 overscroll）`,
        );
      }
    }

    // R-22.2 .bodyTypeface / .bodyBoldTypeface 仅限 NativeTheme.java（自 SkinRulesRegressionTest 上提）
    if (uiRel !== "ui/theme/NativeTheme.java") {
      for (const m of code.matchAll(BODY_TYPEFACE_RE)) {
        recordFail(
          `${w}:${lineAt(code, m.index)}`,
          `禁止在 NativeTheme.java 之外直接访问 ${m[0]}（请用 theme.uiTypeface / theme.readTypeface）`,
        );
      }
    }

    // R-22.3 皮肤硬编码字面量与 ThemePrefs.SKIN_* 隔离（自 SkinRulesRegressionTest 上提）
    const inThemeOrPicker =
      (uiRel.startsWith("ui/theme/") && uiRel !== "ui/theme/UiToast.java") ||
      uiRel === "ui/shell/NativeThemeDialog.java";
    if (!inThemeOrPicker) {
      const noComments = scanJava(raw, "commentsOnly");
      for (const m of noComments.matchAll(RAW_SKIN_LITERAL_RE)) {
        recordFail(
          `${w}:${lineAt(noComments, m.index)}`,
          `皮肤去中心化红线：禁止在 ui/theme 与 NativeThemeDialog 之外硬编码皮肤名 ${m[0]}（请用 theme.tokens.rules）`,
        );
      }
      for (const m of code.matchAll(SKIN_CONST_RE)) {
        recordFail(
          `${w}:${lineAt(code, m.index)}`,
          `皮肤去中心化红线：禁止在 ui/theme 与 NativeThemeDialog 之外引用 ${m[0]}（请用 theme.tokens.rules）`,
        );
      }
    }

    // R-22.4 ~ R-22.8 流畅度与零动画全局 UI 词法禁令（自 SmoothnessPerfRegressionTest & QiusuoFontTokensTest 上提）
    const globalUiBans = [
      [INFINITE_ANIM_RE, "禁止使用 ValueAnimator.INFINITE / ObjectAnimator.INFINITE 空转动画"],
      [REMOVED_UIMOTION_RE, "禁止调用已下线的 Tier-1 UiMotion 动效方法"],
      [SET_LAYER_TYPE_RE, "禁止在 ui/ 调用 setLayerType()（防软件层回退破坏 144Hz 渲染）"],
      [RENDER_EFFECT_RE, "禁止在 ui/ 使用 RenderEffect 实时模糊（破坏 144Hz 流畅度）"],
      [ZERO_WINDOW_ANIM_RE, "禁止调用 setWindowAnimations(0) / setAnimationStyle(0)（请用 ThemeDialogHelper + NoWindowAnim）"],
    ];
    for (const [re, msg] of globalUiBans) {
      for (const m of code.matchAll(re)) {
        recordFail(`${w}:${lineAt(code, m.index)}`, `${msg}（命中 ${m[0]}）`);
      }
    }
  }

  // ── R-21.4 ui/shell/ 同包词法双向互引与多跳 SCC 强连通分量收缩守卫 ──────
  const baselineWhere = opts.baselinePath ? rel(path.resolve(opts.baselinePath)) : DEFAULT_BASELINE_NAME;
  const shellNames = [...shellTokens.keys()].sort();
  const shellNameSet = new Set(shellNames);
  const shellAdj = new Map();
  for (const name of shellNames) {
    const deps = new Set();
    for (const tok of shellTokens.get(name)) {
      if (tok !== name && shellNameSet.has(tok)) deps.add(tok);
    }
    shellAdj.set(name, deps);
  }

  const observedMutualPairs = [];
  const reportedNewMutualPairs = new Set();
  const shellDirRel = rel(path.join(uiRoot, "shell"));
  for (let i = 0; i < shellNames.length; i++) {
    for (let j = i + 1; j < shellNames.length; j++) {
      const a = shellNames[i], b = shellNames[j];
      if (shellAdj.get(a).has(b) && shellAdj.get(b).has(a)) {
        const pair = `${a} <-> ${b}`;
        observedMutualPairs.push(pair);
        if (!allowedMutualPairs.has(pair)) {
          reportedNewMutualPairs.add(pair);
          recordFail(
            shellDirRel,
            `ui/shell/ 禁止新增同包双向互引：${pair}（请拆分为单向依赖或回调接口）`,
          );
        }
      }
    }
  }

  const hasShellSccsProp = Object.prototype.hasOwnProperty.call(baseline, "shellSccs");
  const hasShellSccEdgesProp = Object.prototype.hasOwnProperty.call(baseline, "shellSccEdges");
  const baseSccSets = [];
  if (hasShellSccsProp) {
    if (!Array.isArray(baseline.shellSccs)) {
      recordFail(baselineWhere, "shellSccs 必须是字符串数组的数组");
    } else {
      for (const comp of baseline.shellSccs) {
        if (!Array.isArray(comp) || comp.length < 2 || comp.some((x) => typeof x !== "string" || !x.trim())) {
          recordFail(baselineWhere, `shellSccs 包含非法强连通分量条目：${JSON.stringify(comp)}`);
          continue;
        }
        baseSccSets.push(new Set(comp.map((x) => x.trim())));
      }
    }
  }
  const allowedSccEdges = new Set();
  if (hasShellSccEdgesProp) {
    if (!Array.isArray(baseline.shellSccEdges)) {
      recordFail(baselineWhere, "shellSccEdges 必须是字符串数组");
    } else {
      for (const edge of baseline.shellSccEdges) {
        if (typeof edge !== "string" || !edge.includes(" -> ")) {
          recordFail(baselineWhere, `shellSccEdges 包含非法有向边条目：${JSON.stringify(edge)}`);
          continue;
        }
        allowedSccEdges.add(edge.trim());
      }
    }
  }

  const observedSccs = computeShellSccs(shellNames, shellAdj);
  const observedSccEdges = [];
  for (const scc of observedSccs) {
    const memberSet = new Set(scc);
    for (const u of scc) {
      for (const v of [...shellAdj.get(u)].sort()) {
        if (memberSet.has(v)) observedSccEdges.push(`${u} -> ${v}`);
      }
    }
    // 2 节点 SCC 等价于 2 跳双向互引：若已由 shellMutualPairs 报错或未声明 shellSccs 且在 allowedMutualPairs 内，避免重复报错
    if (scc.length === 2) {
      const pair = `${scc[0]} <-> ${scc[1]}`;
      if (reportedNewMutualPairs.has(pair)) continue;
      if (!hasShellSccsProp && allowedMutualPairs.has(pair)) continue;
    }
    const isSubsetOfSingleBase = baseSccSets.some((bSet) => scc.every((node) => bSet.has(node)));
    if (!isSubsetOfSingleBase) {
      const overlapped = baseSccSets.filter((bSet) => scc.some((node) => bSet.has(node)));
      if (overlapped.length > 1) {
        recordFail(
          shellDirRel,
          `ui/shell/ 禁止合并多个历史 SCC 循环依赖（${scc.length} 类合并了 ${overlapped.length} 个独立基线 SCC）：${scc.join(", ")}`,
        );
      } else {
        const base = overlapped[0];
        const added = base ? scc.filter((node) => !base.has(node)) : scc;
        recordFail(
          shellDirRel,
          `ui/shell/ 禁止新增或扩张多跳循环依赖 SCC（${scc.length} 类，超出基线成员：${added.join(", ")}）`,
        );
      }
    }
  }
  observedSccEdges.sort();

  if (hasShellSccEdgesProp) {
    for (const edgeKey of observedSccEdges) {
      if (allowedSccEdges.has(edgeKey)) continue;
      const [from, to] = edgeKey.split(" -> ");
      const pair = from < to ? `${from} <-> ${to}` : `${to} <-> ${from}`;
      if (reportedNewMutualPairs.has(pair)) continue;
      const cycle = findShortestShellCycle(from, to, shellAdj);
      const cycleText = cycle ? cycle.join(" -> ") : `${from} -> ${to} -> ... -> ${from}`;
      recordFail(
        shellDirRel,
        `ui/shell/ 禁止新增 SCC 环内有向边：${edgeKey}（最短环：${cycleText}）`,
      );
    }
  }

  // ── R-21.5 android/tests/**/*.java 波次测试命名冻结守卫 ────────────────
  const hasLegacyWaveProp = Object.prototype.hasOwnProperty.call(baseline, "legacyJavaWaveTests");
  const testsRootExists = fs.existsSync(testsRoot);
  const allowedWaveTests = new Set();

  if (hasLegacyWaveProp) {
    const rawList = baseline.legacyJavaWaveTests;
    if (!Array.isArray(rawList)) {
      recordFail(baselineWhere, "legacyJavaWaveTests 必须是字符串数组");
    } else {
      for (const entry of rawList) {
        if (typeof entry !== "string" || !entry.trim()) {
          recordFail(baselineWhere, `legacyJavaWaveTests 包含非法非空字符串条目：${JSON.stringify(entry)}`);
          continue;
        }
        const norm = toPosix(entry.trim());
        if (allowedWaveTests.has(norm)) {
          recordFail(baselineWhere, `legacyJavaWaveTests 存在重复条目：${norm}`);
          continue;
        }
        allowedWaveTests.add(norm);
        const full = path.resolve(testsRoot, norm);
        const relCheck = toPosix(path.relative(testsRoot, full));
        if (
          path.isAbsolute(entry) ||
          relCheck === "" ||
          relCheck === ".." ||
          relCheck.startsWith("../") ||
          !fs.existsSync(full) ||
          !fs.statSync(full).isFile()
        ) {
          recordFail(
            baselineWhere,
            `legacyJavaWaveTests 中的冻结文件已不存在（缩减后须同步从基线移除）：${norm}`,
          );
        }
      }
    }
  }

  const testJavaFiles = testsRootExists
    ? walk(testsRoot, (_, name) => name.endsWith(".java")).sort()
    : [];
  for (const file of testJavaFiles) {
    const testRel = toPosix(path.relative(testsRoot, file));
    const base = path.basename(file);
    if (LEGACY_JAVA_WAVE_TEST_RE.test(base) && !allowedWaveTests.has(testRel)) {
      recordFail(
        rel(file),
        `禁止新增波次/批次命名测试（${base} 不在 legacyJavaWaveTests 冻结清单内，请按能力域命名）`,
      );
    }
  }

  return {
    errors,
    rootFiles: rootJavaFiles.length,
    uiFiles: uiJavaFiles.length,
    testFiles: testJavaFiles.length,
    packedFiles: packedFilesCount,
    packedLines: packedLinesTotal,
    shellMutualPairs: observedMutualPairs,
    shellSccs: observedSccs,
    shellSccEdges: observedSccEdges,
  };
}

function parseCliArgs(argv) {
  const out = { root: DEFAULT_ROOT, baselinePath: undefined };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--root" && argv[i + 1]) out.root = path.resolve(argv[++i]);
    else if (argv[i] === "--baseline" && argv[i + 1]) out.baselinePath = path.resolve(argv[++i]);
  }
  return out;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = parseCliArgs(process.argv.slice(2));
  const res = runNativeHostLint(args);
  if (res.errors.length) {
    console.error(`✗ native-host-lint 检出 ${res.errors.length} 处违规：`);
    for (const e of res.errors) console.error("  - " + e);
    process.exit(1);
  }
  const sccDesc = res.shellSccs.length ? `${res.shellSccs.length} 个（${res.shellSccs.map((c) => c.length).join("+")} 类/${res.shellSccEdges.length} 边）` : "0 个";
  console.log(
    `✓ native-host-lint 通过（root ${res.rootFiles} 文件 · ui ${res.uiFiles} 文件 · packed ${res.packedLines} 行/${res.packedFiles} 文件 · shell 互引 ${res.shellMutualPairs.length} 对 · SCC ${sccDesc}）`,
  );
}
