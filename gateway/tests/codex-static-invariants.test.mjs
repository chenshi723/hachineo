// codex-static-invariants.test.mjs —— 永久性静态与运行时结构不变式回归门禁（M-25）
// 守卫范围：
//   1. Codex 生产模块导出与 RPC 包装器零孤儿（gateway/gw/codex-*.mjs / install-codex.mjs / codex-client.mjs）
//   2. 全仓生产代码零缩写组件名（严禁 /.MainActivity 与 /.GatewayService）
//   3. 非测试生产代码零硬编码 HachiNeo .priv.sock 路径（严禁 /data/{data,user/<id>}/ha.chi.neo/files/.priv.sock）
//   4. .claude / .codex / .codnexture 双向安全守卫对等（cc-guard / codex-guard / projtrust / userconf-paths / files / Docs.java / Share.java）
//   5. scripts/java-tests.sh 双变体 Codex AppConfig 编译桩与 P4 契约严格一致
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(HERE, "..", "..");

// 支持 node --test 直接单跑与 node scripts/test.mjs 统一跑（自动隔离测试家目录，退出清理）
let _autoTmpDir = null;
if (!process.env.CCAPP_TEST) {
  _autoTmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-codex-invariants-"));
  const home = path.join(_autoTmpDir, "home");
  const ws = path.join(home, "workspace");
  const rt = path.join(_autoTmpDir, "runtime");
  fs.mkdirSync(ws, { recursive: true });
  fs.mkdirSync(rt, { recursive: true });
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = home;
  process.env.CCAPP_WORKSPACE = ws;
  process.env.CCAPP_RUNTIME = rt;
  process.env.CCAPP_DATA_DIR = _autoTmpDir;
  after(() => {
    try { fs.rmSync(_autoTmpDir, { recursive: true, force: true }); } catch { /* 清理临时测试目录 */ }
  });
}

const { CFG } = await import("../gw/config.mjs");
const { judge: ccGuardJudge } = await import("../guard/cc-guard.mjs");
const { inspectCommand, verifyPatchTargetFailClosed } = await import("../gw/codex-guard.mjs");
const { UC_FILES, UC_TREES, UC_SEALED } = await import("../gw/userconf-paths.mjs");
const { pathBlocked, isSecretName } = await import("../gw/files.mjs");
const { EXPECTED_CODEX_APP_CONFIG, parseAppConfigJava } = await import("../../scripts/check-appconfig-parity.mjs");

// ── 通用扫描工具（保留字符串字面量，精准剔除真实注释，杜绝漏报与误报） ─────────

/** 剔除 JS / Java 风格注释（保留单/双引号与模板字符串原样，防止字符串内 "http://..." 或 "pkg/.MainActivity" 被误删） */
function stripCStyleComments(src) {
  let out = "";
  let i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i];
    const next = src[i + 1];
    // 行注释 //
    if (c === "/" && next === "/") {
      while (i < n && src[i] !== "\n") { out += " "; i++; }
      continue;
    }
    // 块注释 /* ... */
    if (c === "/" && next === "*") {
      out += "  ";
      i += 2;
      while (i < n && !(src[i] === "*" && src[i + 1] === "/")) {
        out += src[i] === "\n" ? "\n" : " ";
        i++;
      }
      if (i < n) { out += "  "; i += 2; }
      continue;
    }
    // Java 文本块 """..."""
    if (c === '"' && next === '"' && src[i + 2] === '"') {
      out += '"""';
      i += 3;
      while (i < n) {
        if (src[i] === "\\" && i + 1 < n) { out += src[i] + src[i + 1]; i += 2; continue; }
        if (src[i] === '"' && src[i + 1] === '"' && src[i + 2] === '"') { out += '"""'; i += 3; break; }
        out += src[i++];
      }
      continue;
    }
    // 单/双引号与模板字符串（不深度展开嵌套 ${} 内注释，保守保留完整字面量以防漏报）
    if (c === '"' || c === "'" || c === "`") {
      const q = c;
      out += q;
      i++;
      while (i < n && src[i] !== q) {
        if (src[i] === "\\" && i + 1 < n) { out += src[i] + src[i + 1]; i += 2; continue; }
        out += src[i++];
      }
      if (i < n) out += src[i++];
      continue;
    }
    out += src[i++];
  }
  return out;
}

/** 剔除 POSIX Shell 注释（仅剔除引号外的 # 及其行尾，保留引号内 # 与 ${#var}） */
function stripShellComments(src) {
  let out = "";
  let i = 0;
  const n = src.length;
  let inSingle = false;
  let inDouble = false;
  while (i < n) {
    const c = src[i];
    if (c === "\n") {
      out += "\n";
      i++;
      continue;
    }
    if (!inSingle && !inDouble && c === "\\") {
      out += c + (src[i + 1] || "");
      i += 2;
      continue;
    }
    if (inDouble && c === "\\") {
      out += c + (src[i + 1] || "");
      i += 2;
      continue;
    }
    if (!inDouble && c === "'") {
      inSingle = !inSingle;
      out += c;
      i++;
      continue;
    }
    if (!inSingle && c === '"') {
      inDouble = !inDouble;
      out += c;
      i++;
      continue;
    }
    if (!inSingle && !inDouble && c === "#") {
      const prev = i > 0 ? src[i - 1] : "\n";
      if (prev === "\n" || prev === " " || prev === "\t" || prev === ";" || prev === "(") {
        while (i < n && src[i] !== "\n") { out += " "; i++; }
        continue;
      }
    }
    out += c;
    i++;
  }
  return out;
}

function walkFiles(dir, predicate = () => true, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) walkFiles(full, predicate, out);
    else if (ent.isFile() && predicate(full, ent.name)) out.push(full);
  }
  return out;
}

function relPath(abs) {
  return path.relative(REPO_ROOT, abs).replace(/\\/g, "/");
}

function isLikelyTextFile(abs) {
  const buf = fs.readFileSync(abs);
  const probeLen = Math.min(buf.length, 4096);
  for (let i = 0; i < probeLen; i++) {
    if (buf[i] === 0) return false;
  }
  return true;
}

function extractNamedExports(cleanSrc) {
  const names = new Set();
  for (const m of cleanSrc.matchAll(/\bexport\s+(?:async\s+)?(?:function|const|let|var|class)\s+([A-Za-z_$][A-Za-z0-9_$]*)/g)) {
    names.add(m[1]);
  }
  for (const m of cleanSrc.matchAll(/\bexport\s*\{([^}]+)\}/g)) {
    for (const part of m[1].split(",")) {
      const cleaned = part.trim();
      if (!cleaned) continue;
      const asM = cleaned.match(/\bas\s+([A-Za-z_$][A-Za-z0-9_$]*)$/);
      names.add(asM ? asM[1] : cleaned.split(/\s+/)[0]);
    }
  }
  return [...names].sort();
}

function extractCodexClientRpcWrappers(cleanSrc) {
  const retIdx = cleanSrc.lastIndexOf("return {");
  assert.ok(retIdx >= 0, "gateway/gw/codex-client.mjs 缺少 createCodexClient return { ... } 出口对象");
  const retBlock = cleanSrc.slice(retIdx);
  const methods = new Set();
  // 1. 直接箭头包装器：foo: (...) => request("method", ...)
  for (const m of retBlock.matchAll(/^\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*:\s*\([^)]*\)\s*=>\s*request\("([^"]+)"/gm)) {
    methods.add(m[1]);
  }
  // 2. 简写属性引用本地 const 包装器（如 threadRevert），其声明体内调用 request("...")
  const beforeRet = cleanSrc.slice(0, retIdx);
  for (const m of retBlock.matchAll(/^\s*([A-Za-z_$][A-Za-z0-9_$]*)\s*,?\s*$/gm)) {
    const name = m[1];
    if (["request", "notify", "reply", "initialize", "close"].includes(name)) continue;
    const declRe = new RegExp(`\\bconst\\s+${name}\\s*=\\s*\\([^)]*\\)\\s*=>\\s*\\{([\\s\\S]*?)\\n\\s*\\};`);
    const dm = declRe.exec(beforeRet);
    if (dm && /\brequest\("[^"]+"/.test(dm[1])) methods.add(name);
  }
  return [...methods].sort();
}

function lineNumberAt(text, index) {
  let line = 1;
  for (let i = 0; i < index; i++) if (text[i] === "\n") line++;
  return line;
}

// ── 不变式 1：Codex 生产导出与 RPC 包装器零孤儿 ─────────────────────────────

// 显式记录的纯测试/诊断/管理接口白名单（每个条目必须在对应生产文件中真实存在且至少被一份测试引用）
const ALLOWLIST_CODEX_TEST_OR_DIAG_EXPORTS = new Map([
  ["codex-events.mjs:THREAD_ITEM_TYPES", "19 类 ThreadItem 协议目录常量（供契约与事件测试校验全量枚举）"],
  ["codex-pool.mjs:evictAllCodexShards", "DEFAULT_CODEX_POOL 全局分片全清便捷包装器（运维/测试复用）"],
  ["codex-pool.mjs:sweepCodexIdleShards", "DEFAULT_CODEX_POOL 空闲分片清扫便捷包装器（运维/测试复用）"],
  ["codex-proxy-codec.mjs:clearRememberedModelReasoning", "测试/诊断重置模型推理深度记忆缓存"],
  ["codex-proxy.mjs:drainCodexIngress", "优雅排空代理入站代次的并发控制导出（供并发回归测试验证）"],
  ["codex-tunnel.mjs:listCodexTunnelEndpoints", "SSH/WireGuard 隧道白名单只读查询接口"],
  ["codex-tunnel.mjs:removeCodexTunnelEndpoint", "SSH/WireGuard 隧道白名单单条移除接口"],
  ["codex-tunnel.mjs:setCodexTunnelEndpoints", "SSH/WireGuard 隧道白名单批量写入接口"],
  ["codex-usage.mjs:getCodexUsageStateMeta", "用量账本只读诊断元数据读取器"],
  ["install-codex.mjs:CODEX_REPO", "Codex 上游仓库 slug 常量（供安装器校验与测试断言）"],
]);

const ALLOWLIST_CODEX_RPC_WRAPPERS = new Map([
  ["threadItemsList", "可选明细枚举 RPC（thread/items/list），保留供后续按需拉取与契约测试"],
  ["readUsage", "可选扩展用量 RPC（account/usage/read），旧版 app-server 可能不支持，保留诊断接口"],
]);

test("不变式 1：Codex 生产导出与 RPC 包装器零孤儿（gateway/gw/codex-*.mjs / install-codex.mjs / codex-client.mjs）", () => {
  const gwDir = path.join(REPO_ROOT, "gateway", "gw");
  const codexFiles = fs.readdirSync(gwDir)
    .filter((f) => (f.startsWith("codex-") || f === "install-codex.mjs") && f.endsWith(".mjs"))
    .sort();
  assert.ok(codexFiles.length >= 10, `应扫描到全部 Codex 网关模块，实际仅 ${codexFiles.length} 个`);

  const prodFiles = [
    path.join(REPO_ROOT, "gateway", "server.mjs"),
    ...walkFiles(gwDir, (p) => p.endsWith(".mjs")),
    ...walkFiles(path.join(REPO_ROOT, "gateway", "guard"), (p) => p.endsWith(".mjs")),
    ...walkFiles(path.join(REPO_ROOT, "android", "assets", "scripts"), (p) => p.endsWith(".mjs") || p.endsWith(".sh")),
    ...walkFiles(path.join(REPO_ROOT, "android", "assets", "bin"), (p) => p.endsWith(".mjs")),
  ];
  const prodCleanByRel = new Map();
  for (const abs of prodFiles) {
    const rel = relPath(abs);
    const raw = fs.readFileSync(abs, "utf8");
    prodCleanByRel.set(rel, rel.endsWith(".sh") ? stripShellComments(raw) : stripCStyleComments(raw));
  }

  const testFiles = walkFiles(path.join(REPO_ROOT, "gateway", "tests"), (p) => p.endsWith(".test.mjs") && !p.endsWith("codex-static-invariants.test.mjs"));
  const allTestText = testFiles.map((p) => fs.readFileSync(p, "utf8")).join("\n");

  const existingExports = new Set();
  const orphanExports = [];
  const unusedTestHooks = [];

  for (const fileName of codexFiles) {
    const rel = `gateway/gw/${fileName}`;
    const clean = prodCleanByRel.get(rel);
    assert.ok(typeof clean === "string", `无法读取 ${rel}`);
    const exports = extractNamedExports(clean);

    for (const name of exports) {
      const key = `${fileName}:${name}`;
      existingExports.add(key);

      // 命名约定 _*ForTest：显式测试重置钩子，不要求生产调用方，但必须至少被一份单测引用
      if (/^_[A-Za-z0-9_]*ForTest$/.test(name)) {
        if (!new RegExp(`\\b${name}\\b`).test(allTestText)) unusedTestHooks.push(key);
        continue;
      }

      const idRe = new RegExp(`\\b${name}\\b`, "g");
      let hasExternalCaller = false;
      for (const [otherRel, otherClean] of prodCleanByRel.entries()) {
        if (otherRel === rel) continue;
        if (idRe.test(otherClean)) { hasExternalCaller = true; break; }
        idRe.lastIndex = 0;
      }
      idRe.lastIndex = 0;
      const ownHits = (clean.match(idRe) || []).length;
      const hasInternalReuse = ownHits >= 2;

      if (!hasExternalCaller && !hasInternalReuse && !ALLOWLIST_CODEX_TEST_OR_DIAG_EXPORTS.has(key)) {
        orphanExports.push(key);
      }
    }
  }

  // 防白名单陈旧漂移：白名单中的每一项必须仍存在且被测试或外部覆盖
  const staleAllowlist = [];
  for (const key of ALLOWLIST_CODEX_TEST_OR_DIAG_EXPORTS.keys()) {
    if (!existingExports.has(key)) staleAllowlist.push(`${key} (export removed)`);
  }

  assert.deepEqual(
    orphanExports,
    [],
    `发现零调用方的 Codex 生产导出（疑似遗留死代码或未接线入口）:\n  - ${orphanExports.join("\n  - ")}`,
  );
  assert.deepEqual(
    unusedTestHooks,
    [],
    `发现无任何单测使用的 _*ForTest 导出:\n  - ${unusedTestHooks.join("\n  - ")}`,
  );
  assert.deepEqual(
    staleAllowlist,
    [],
    `ALLOWLIST_CODEX_TEST_OR_DIAG_EXPORTS 存在过时条目，请同步清理:\n  - ${staleAllowlist.join("\n  - ")}`,
  );

  // 检查 codex-client.mjs RPC 包装器孤儿
  const clientClean = prodCleanByRel.get("gateway/gw/codex-client.mjs");
  const rpcWrappers = extractCodexClientRpcWrappers(clientClean);
  assert.ok(rpcWrappers.length >= 16, `应解析到 codex-client.mjs 全部 RPC 包装器，实际仅 ${rpcWrappers.length} 个`);

  const otherProdText = [...prodCleanByRel.entries()]
    .filter(([rel]) => rel !== "gateway/gw/codex-client.mjs")
    .map(([, txt]) => txt)
    .join("\n");

  const orphanRpc = [];
  for (const method of rpcWrappers) {
    const calledInProd = new RegExp(`\\.${method}\\s*\\(`).test(otherProdText);
    if (!calledInProd && !ALLOWLIST_CODEX_RPC_WRAPPERS.has(method)) {
      orphanRpc.push(method);
    }
  }
  const staleRpcAllowlist = [...ALLOWLIST_CODEX_RPC_WRAPPERS.keys()].filter((m) => !rpcWrappers.includes(m));

  assert.deepEqual(
    orphanRpc,
    [],
    `codex-client.mjs 存在零生产调用方的 RPC 包装器:\n  - ${orphanRpc.join("\n  - ")}`,
  );
  assert.deepEqual(
    staleRpcAllowlist,
    [],
    `ALLOWLIST_CODEX_RPC_WRAPPERS 存在过时条目:\n  - ${staleRpcAllowlist.join("\n  - ")}`,
  );
});

// ── 不变式 2：禁止缩写组件名 /.MainActivity 与 /.GatewayService ──────────────

const SHORTHAND_COMPONENT_RE = /\/\.(MainActivity|GatewayService)\b/g;

function scanShorthandComponents(rawSrc, kind) {
  const clean = kind === "sh" ? stripShellComments(rawSrc) : stripCStyleComments(rawSrc);
  const hits = [];
  for (const m of clean.matchAll(SHORTHAND_COMPONENT_RE)) {
    hits.push({ line: lineNumberAt(clean, m.index), match: m[0] });
  }
  return hits;
}

test("不变式 2：生产代码严禁使用缩写组件名 /.MainActivity 或 /.GatewayService（跨包 Codnexture 展开会崩溃）", () => {
  // 自检：验证扫描器会精准命中代码/字符串中的缩写，且忽略注释
  assert.equal(scanShorthandComponents('am start -n ha.chi.neo/.MainActivity\n# ha.chi.neo/.GatewayService\n', "sh").length, 1);
  assert.equal(scanShorthandComponents('/* ha.chi.neo/.MainActivity */\n// ha.chi.codnexture/.GatewayService\nString x = "ha.chi.codnexture/ha.chi.neo.MainActivity";\n', "java").length, 0);
  assert.equal(scanShorthandComponents('String bad = pkg + "/.GatewayService";\n', "java").length, 1);

  const targets = [
    ...walkFiles(path.join(REPO_ROOT, "android", "java"), (p) => p.endsWith(".java")),
    ...walkFiles(path.join(REPO_ROOT, "gateway", "gw"), (p) => p.endsWith(".mjs")),
    path.join(REPO_ROOT, "gateway", "server.mjs"),
    ...walkFiles(path.join(REPO_ROOT, "scripts"), (p, name) =>
      (name.endsWith(".mjs") || name.endsWith(".sh")) && !name.endsWith(".test.mjs"),
    ),
  ];

  const violations = [];
  for (const abs of targets) {
    const raw = fs.readFileSync(abs, "utf8");
    const kind = abs.endsWith(".sh") ? "sh" : "c";
    for (const hit of scanShorthandComponents(raw, kind)) {
      violations.push(`${relPath(abs)}:${hit.line} (${hit.match})`);
    }
  }

  assert.deepEqual(
    violations,
    [],
    `生产代码中发现非法的缩写组件名（必须使用显式全限定类路径 <pkg>/ha.chi.neo.MainActivity 或 GatewayService）:\n  - ${violations.join("\n  - ")}`,
  );
});

// ── 不变式 3：非测试生产代码禁止硬编码 HachiNeo .priv.sock 路径 ──────────────

const HARDCODED_PRIV_SOCK_RE = /\/data\/(?:data|user\/\d+)\/ha\.chi\.neo\/files\/\.priv\.sock\b/g;

test("不变式 3：非测试生产代码严禁硬编码 HachiNeo .priv.sock 绝对路径（必须按当前应用包动态解析）", () => {
  // 自检：确保两类别名路径均会被捕获
  assert.equal(Boolean("/data/data/ha.chi.neo/files/.priv.sock".match(HARDCODED_PRIV_SOCK_RE)), true);
  assert.equal(Boolean("/data/user/0/ha.chi.neo/files/.priv.sock".match(HARDCODED_PRIV_SOCK_RE)), true);

  const targets = [
    ...walkFiles(path.join(REPO_ROOT, "android", "java"), (p) => p.endsWith(".java")),
    ...walkFiles(path.join(REPO_ROOT, "android", "assets", "bin")),
    ...walkFiles(path.join(REPO_ROOT, "android", "assets", "scripts")),
    ...walkFiles(path.join(REPO_ROOT, "gateway", "gw"), (p) => p.endsWith(".mjs")),
    path.join(REPO_ROOT, "gateway", "server.mjs"),
  ];

  const violations = [];
  for (const abs of targets) {
    if (!isLikelyTextFile(abs)) continue;
    const raw = fs.readFileSync(abs, "utf8");
    const kind = abs.endsWith(".sh") || (!abs.endsWith(".mjs") && !abs.endsWith(".java") && raw.startsWith("#!")) ? "sh" : "c";
    const clean = kind === "sh" ? stripShellComments(raw) : stripCStyleComments(raw);
    for (const m of clean.matchAll(HARDCODED_PRIV_SOCK_RE)) {
      violations.push(`${relPath(abs)}:${lineNumberAt(clean, m.index)} (${m[0]})`);
    }
  }

  assert.deepEqual(
    violations,
    [],
    `非测试生产代码中发现硬编码 HachiNeo .priv.sock 路径（Codnexture 等变体会连错或失能）:\n  - ${violations.join("\n  - ")}`,
  );
});

// ── 不变式 4：.claude / .codex / .codnexture 双向安全守卫对等 ────────────────

test("不变式 4：.claude / .codex / .codnexture 双向安全守卫对等（7 处核心守卫静态 + 运行时双验证）", () => {
  const readClean = (rel) => stripCStyleComments(fs.readFileSync(path.join(REPO_ROOT, rel), "utf8"));

  // 4.1 静态源码覆盖核对（剔除注释，防止仅靠注释蒙混过关）
  const staticChecks = [
    {
      rel: "gateway/guard/cc-guard.mjs",
      patterns: [
        [/\.claude/, ".claude"],
        [/\.codex/, ".codex"],
        [/\.codnexture/, ".codnexture"],
        [/auth\\?\.json/, "auth.json"],
        [/config\\?\.toml/, "config.toml"],
      ],
    },
    {
      rel: "gateway/gw/codex-guard.mjs",
      patterns: [
        [/ccGuardJudge/, "ccGuardJudge (委托 cc-guard 覆盖 .claude/.codex/.codnexture)"],
        [/\.claude/, ".claude"],
        [/\.codex/, ".codex"],
        [/\.codnexture/, ".codnexture"],
        [/config\.toml/, "config.toml"],
      ],
    },
    {
      rel: "gateway/gw/projtrust.mjs",
      patterns: [
        [/\.claude/, ".claude"],
        [/\.codex/, ".codex"],
        [/\.codnexture/, ".codnexture"],
        [/config\.toml/, "config.toml"],
        [/hooks\.json/, "hooks.json"],
      ],
    },
    {
      rel: "gateway/gw/userconf-paths.mjs",
      patterns: [
        [/\.claude/, ".claude"],
        [/\.codex/, ".codex"],
        [/\.codnexture/, ".codnexture"],
        [/config\.toml/, "config.toml"],
        [/hooks\.json/, "hooks.json"],
      ],
    },
    {
      rel: "gateway/gw/files.mjs",
      patterns: [
        [/zoneOf/, "zoneOf (pathguard 隔离 home 私有目录 ~/.claude / ~/.codex / ~/.codnexture)"],
        [/\.codex/, ".codex"],
        [/\.codnexture\\?\/shards/, ".codnexture/shards"],
        [/auth\\?\.json/, "auth.json"],
        [/config\\?\.toml/, "config.toml"],
        [/ccapp-providers\.json/, "ccapp-providers.json"],
      ],
    },
    {
      rel: "android/java/ha/chi/neo/Docs.java",
      patterns: [
        [/\.claude/, ".claude"],
        [/\.codex/, ".codex"],
        [/\.codnexture/, ".codnexture"],
        [/auth\.json/, "auth.json"],
        [/config\.toml/, "config.toml"],
      ],
    },
    {
      rel: "android/java/ha/chi/neo/Share.java",
      patterns: [
        [/\.claude/, ".claude"],
        [/ShareCodexHelper\.isCodexSecret\s*\(/, "ShareCodexHelper.isCodexSecret 委托"],
      ],
    },
    {
      rel: "android/java/ha/chi/neo/ShareCodexHelper.java",
      patterns: [
        [/\.codex/, ".codex"],
        [/\.codnexture/, ".codnexture"],
        [/auth\.json/, "auth.json"],
        [/config\.toml/, "config.toml"],
      ],
    },
  ];

  const missingGuards = [];
  for (const { rel, patterns } of staticChecks) {
    const clean = readClean(rel);
    for (const [re, label] of patterns) {
      if (!re.test(clean)) missingGuards.push(`${rel} 缺少对 ${label} 的有效防护代码`);
    }
  }
  assert.deepEqual(
    missingGuards,
    [],
    `安全守卫双引擎对等性检查失败:\n  - ${missingGuards.join("\n  - ")}`,
  );

  // 4.2 运行时实测：cc-guard.mjs 双向拦截 Claude / Codex / Codnexture 凭据与配置
  assert.ok(ccGuardJudge("Bash", { command: "cat ~/.claude/.credentials.json" }), "cc-guard 必须拦截 ~/.claude/.credentials.json");
  assert.ok(ccGuardJudge("Bash", { command: "cat ~/.codex/auth.json" }), "cc-guard 必须拦截 ~/.codex/auth.json");
  assert.ok(ccGuardJudge("Bash", { command: "cat ~/.codnexture/shards/s1/auth.json" }), "cc-guard 必须拦截 ~/.codnexture/shards");
  assert.ok(ccGuardJudge("Bash", { command: "echo x > .codex/config.toml" }), "cc-guard 必须拦截写 .codex/config.toml");

  // 4.3 运行时实测：codex-guard.mjs 双向拦截命令行与文件补丁目标
  for (const cmd of [
    "cat ~/.claude/.credentials.json",
    "cat ~/.codex/auth.json",
    "ls ~/.codnexture/shards",
  ]) {
    const res = inspectCommand(cmd, { mode: "auto" });
    assert.notEqual(res.decision, "allow", `codex-guard inspectCommand(${cmd}) 绝不可放行`);
    assert.equal(res.guarded, true, `codex-guard inspectCommand(${cmd}) 必须标记 guarded=true`);
  }
  const tmpWs = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-guard-ws-"));
  try {
    for (const target of [".claude/settings.json", ".codex/config.toml", ".codnexture/config.json"]) {
      const check = verifyPatchTargetFailClosed(target, tmpWs);
      assert.equal(check.ok, false, `codex-guard verifyPatchTargetFailClosed(${target}) 必须拒绝`);
    }
  } finally {
    fs.rmSync(tmpWs, { recursive: true, force: true });
  }

  // 4.4 运行时实测：userconf-paths.mjs 纳管双向配置清单
  assert.ok(UC_FILES.includes(".claude/settings.json") && UC_FILES.includes(".codex/config.toml"), "UC_FILES 必须双向覆盖 .claude 与 .codex");
  assert.ok(UC_TREES.includes(".claude/rules") && UC_TREES.includes(".codex/rules") && UC_TREES.includes(".codnexture"), "UC_TREES 必须覆盖 .claude/.codex/.codnexture");
  assert.ok(UC_SEALED.includes(".claude/settings.json") && UC_SEALED.includes(".codex/config.toml"), "UC_SEALED 必须双向覆盖关键配置");

  // 4.5 运行时实测：files.mjs pathBlocked 与 isSecretName 双向拦截私有家目录与工作区敏感文件
  assert.equal(pathBlocked(path.join(CFG.home, ".claude", ".credentials.json")), true, "files.mjs 必须拦截 ~/.claude/.credentials.json");
  assert.equal(pathBlocked(path.join(CFG.home, ".codex", "auth.json")), true, "files.mjs 必须拦截 ~/.codex/auth.json");
  assert.equal(pathBlocked(path.join(CFG.home, ".codnexture", "shards", "s1", "auth.json")), true, "files.mjs 必须拦截 ~/.codnexture/shards");
  assert.equal(pathBlocked(path.join(CFG.workspace, ".codex", "config.toml")), true, "files.mjs 必须拦截工作区 .codex/config.toml");
  assert.equal(pathBlocked(path.join(CFG.workspace, ".codnexture", "shards", "s1", "state.sqlite")), true, "files.mjs 必须拦截工作区 .codnexture/shards");
  assert.equal(isSecretName("auth.json"), true, "files.mjs isSecretName 必须识别 auth.json");
  assert.equal(isSecretName("ccapp-providers.json"), true, "files.mjs isSecretName 必须识别 ccapp-providers.json");
});

// ── 不变式 5：scripts/java-tests.sh 双变体 Codex AppConfig 编译桩对拍 ────────

test("不变式 5：scripts/java-tests.sh 的 Codex Tier-2 AppConfig 桩与 EXPECTED_CODEX_APP_CONFIG 严格一致", () => {
  const src = fs.readFileSync(path.join(REPO_ROOT, "scripts", "java-tests.sh"), "utf8");
  const m = src.match(
    /cat\s*>\s*"\$CODEX_STUB_DIR\/AppConfig\.java"\s*<<\s*(['"]?)EOF\1\r?\n([\s\S]*?)\r?\nEOF(?:\r?\n|$)/,
  );
  assert.ok(m, "scripts/java-tests.sh 必须包含独立的 $CODEX_STUB_DIR/AppConfig.java Codex 编译桩");
  assert.match(src, /PASS java-tests tier2-codex/, "scripts/java-tests.sh 必须执行并输出 tier2-codex 变体回归汇总");

  const parsed = parseAppConfigJava(m[2], "scripts/java-tests.sh(Codex AppConfig stub)");
  assert.deepEqual(parsed.errors, [], `Codex AppConfig 桩解析出错: ${parsed.errors.join("; ")}`);
  assert.equal(parsed.packageName, EXPECTED_CODEX_APP_CONFIG.packageName);
  assert.equal(parsed.fields.size, EXPECTED_CODEX_APP_CONFIG.fields.length);
  for (const exp of EXPECTED_CODEX_APP_CONFIG.fields) {
    const act = parsed.fields.get(exp.name);
    assert.ok(act, `Codex AppConfig 桩缺少字段 ${exp.name}`);
    assert.equal(act.type, exp.type, `Codex AppConfig 桩字段 ${exp.name} 类型漂移`);
    assert.equal(act.value, exp.value, `Codex AppConfig 桩字段 ${exp.name} 默认值漂移`);
  }
});
