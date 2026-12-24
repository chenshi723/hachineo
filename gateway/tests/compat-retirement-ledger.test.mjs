// R-158：分域兼容退役冻结清单（Q2=A）只读离线校验测试
// 1) 校验 docs/compat-retirement-ledger.json 与 docs/compat-retirement-ledger.md 覆盖全部 9 类必录项且必填列无缺失；
// 2) 校验清单引用的旧配置、旧快照及支持版本回滚样本仍可正常离线回读；
// 3) 校验尚在 Q2=A 保留窗口内的兼容入口未被违规删除。
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { appGuard } from "../gw/appfiles.mjs";
import { routeExtensions } from "../gw/extensions.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();
import { usdCny } from "../gw/providers.mjs";
import { routeUsage, usageMeter } from "../gw/usage.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");
const GW = path.join(REPO, "gateway", "gw");
const LEDGER_JSON_PATH = path.join(REPO, "docs", "compat-retirement-ledger.json");
const LEDGER_MD_PATH = path.join(REPO, "docs", "compat-retirement-ledger.md");
const DOCS_README_PATH = path.join(REPO, "docs", "README.md");

const TMP_ROOT = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-compat-ledger-"));
after(() => {
  try { fs.rmSync(TMP_ROOT, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

const REQUIRED_CATEGORIES = [
  "legacy_exchange_rate",
  "usage_meter",
  "appfiles_list",
  "plugin_install_and_csv",
  "host_d07_d16",
  "theme_font_compat",
  "hidden_filter",
  "tree_api",
  "droidhand_legacy",
];

const ALLOWED_DECISIONS = new Set(["retain", "pending_notice", "no_auto_delete"]);
const ALLOWED_NOTICE_STATUS = new Set(["unannounced", "announced"]);

function validateLedgerObject(ledger, repoRoot) {
  const errors = [];
  if (!ledger || typeof ledger !== "object") return ["ledger must be an object"];
  if (ledger.policy !== "Q2=A") errors.push(`policy must be Q2=A, got ${ledger.policy}`);
  if (ledger.minStableVersionsAfterNotice !== 2) errors.push("minStableVersionsAfterNotice must be 2 under Q2=A");
  if (ledger.unannouncedStartsTimer !== false) errors.push("unannouncedStartsTimer must be false under Q2=A");
  if (ledger.autoDeleteAllowed !== false) errors.push("autoDeleteAllowed must be false in frozen ledger");
  if (!Array.isArray(ledger.entries) || ledger.entries.length === 0) {
    errors.push("entries must be a non-empty array");
    return errors;
  }

  const seenIds = new Set();
  const seenCategories = new Set();
  for (const e of ledger.entries) {
    const id = String(e?.id || "");
    if (!id) { errors.push("entry missing id"); continue; }
    if (seenIds.has(id)) errors.push(`duplicate entry id: ${id}`);
    seenIds.add(id);

    if (!REQUIRED_CATEGORIES.includes(e.category)) {
      errors.push(`${id}: unknown category ${e.category}`);
    } else {
      seenCategories.add(e.category);
    }

    for (const field of ["domain", "owner", "replacementPath", "noticeStatus", "targetStableVersion", "rollbackSample", "decision"]) {
      if (typeof e[field] !== "string" || !e[field].trim()) {
        errors.push(`${id}: missing mandatory field ${field}`);
      }
    }

    if (!ALLOWED_NOTICE_STATUS.has(e.noticeStatus)) {
      errors.push(`${id}: invalid noticeStatus ${e.noticeStatus}`);
    }
    if (!ALLOWED_DECISIONS.has(e.decision)) {
      errors.push(`${id}: invalid decision ${e.decision} (must be retain / pending_notice / no_auto_delete)`);
    }
    if (e.noticeStatus === "unannounced" && /^v?\d+\.\d+\.\d+$/.test(String(e.targetStableVersion || "").trim())) {
      errors.push(`${id}: unannounced item must not lock a fixed countdown retirement version`);
    }

    if (!Array.isArray(e.codeLocations) || e.codeLocations.length === 0) {
      errors.push(`${id}: missing codeLocations`);
    } else {
      for (const loc of e.codeLocations) {
        if (!loc || typeof loc.path !== "string" || !loc.path.trim()) {
          errors.push(`${id}: codeLocation missing path`);
          continue;
        }
        if (!Array.isArray(loc.symbols) || loc.symbols.length === 0) {
          errors.push(`${id}: codeLocation ${loc.path} missing symbols`);
        }
        if (repoRoot && !fs.existsSync(path.join(repoRoot, loc.path))) {
          errors.push(`${id}: referenced code path does not exist: ${loc.path}`);
        }
      }
    }
  }

  for (const cat of REQUIRED_CATEGORIES) {
    if (!seenCategories.has(cat)) errors.push(`missing required category: ${cat}`);
  }
  return errors;
}

async function startRouteServer(...routes) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    for (const r of routes) {
      if ((await r(req, res, u, u.pathname)) !== NEXT) return;
    }
    res.writeHead(404).end(JSON.stringify({ error: "not_found" }));
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  return {
    base: `http://127.0.0.1:${srv.address().port}`,
    close: () => new Promise((ok) => srv.close(ok)),
  };
}

test("R-158 ①：冻结清单覆盖全部 9 类必录项、必填列完整且与 Markdown / docs 导航一致", () => {
  const ledger = JSON.parse(fs.readFileSync(LEDGER_JSON_PATH, "utf8"));
  const md = fs.readFileSync(LEDGER_MD_PATH, "utf8");
  const docsReadme = fs.readFileSync(DOCS_README_PATH, "utf8");

  const errors = validateLedgerObject(ledger, REPO);
  assert.deepEqual(errors, [], `清单校验存在违规项：\n${errors.join("\n")}`);

  assert.deepEqual(ledger.requiredCategories, REQUIRED_CATEGORIES);
  assert.match(md, /Q2=A/, "Markdown 清单必须声明 Q2=A 策略");
  assert.match(docsReadme, /\(compat-retirement-ledger\.md\)/, "docs/README.md 必须挂链 compat-retirement-ledger.md");

  for (const e of ledger.entries) {
    assert.ok(md.includes(`\`${e.id}\``), `Markdown 清单缺少条目 ID: ${e.id}`);
    assert.ok(md.includes(e.owner), `Markdown 清单缺少负责人: ${e.owner}`);
  }
  for (const ref of ledger.priorRetiredReferences || []) {
    assert.ok(md.includes(ref.sourceRef.split(" ")[0]), `Markdown 对照表缺少前序收口记录: ${ref.sourceRef}`);
  }

  // 反例自检：缺类、缺负责人、未公告误删必须被拦截
  const missingCat = structuredClone(ledger);
  missingCat.entries = missingCat.entries.filter((e) => e.category !== "hidden_filter");
  assert.ok(validateLedgerObject(missingCat, REPO).some((m) => m.includes("hidden_filter")));

  const missingOwner = structuredClone(ledger);
  missingOwner.entries[0].owner = "";
  assert.ok(validateLedgerObject(missingOwner, REPO).some((m) => m.includes("owner")));

  const illegalDelete = structuredClone(ledger);
  illegalDelete.entries[0].decision = "delete_now";
  assert.ok(validateLedgerObject(illegalDelete, REPO).some((m) => m.includes("invalid decision")));

  const prematureTimer = structuredClone(ledger);
  prematureTimer.entries[0].noticeStatus = "unannounced";
  prematureTimer.entries[0].targetStableVersion = "v0.3.0";
  assert.ok(validateLedgerObject(prematureTimer, REPO).some((m) => m.includes("countdown")));
});

test("R-158 ②：旧配置、旧快照及支持版本回滚样本仍可离线正常回读", async () => {
  // 1) 旧厂商预设与旧设置回读（隔离临时 home 子进程，零副作用）
  const isoHome = fs.mkdtempSync(path.join(TMP_ROOT, "legacy-cfg-"));
  const isoWs = path.join(isoHome, "ws");
  fs.mkdirSync(isoWs, { recursive: true });
  fs.writeFileSync(
    path.join(isoHome, "ccapp-providers.json"),
    JSON.stringify({
      active: "deepseek",
      providers: {
        deepseek: { apiKey: "legacy-fixture-key" },
        "gemini-custom": { baseUrl: "https://proxy.example.invalid", defaultModel: "gemini-3.8-flash", apiKey: "k-custom" },
      },
    })
  );
  fs.writeFileSync(
    path.join(isoHome, "ccapp-settings.json"),
    JSON.stringify({ autoCompactWindow: 120000, model: "deepseek-chat", effort: "medium", localMode: true })
  );
  const probeSrc = `
    const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
    const S = await import(${JSON.stringify(path.join(GW, "settings-store.mjs"))});
    console.log(JSON.stringify({
      active: P.PROVIDER.id,
      migratedFrom: P.PROVIDER_MIGRATED_FROM,
      customBase: P.providerById("gemini-custom")?.baseUrl || null,
      autoCompactWindow: S.SETTINGS.autoCompactWindow,
      model: S.SETTINGS.model,
      effort: S.SETTINGS.effort,
      hadLegacyKeys: S.SETTINGS_HAD_LEGACY_KEYS,
      hasLocalMode: "localMode" in S.SETTINGS,
    }));
    process.exit(0);
  `;
  const proc = spawnSync(process.execPath, ["--input-type=module", "-e", probeSrc], {
    env: { ...process.env, CCAPP_HOME: isoHome, HOME: isoHome, CCAPP_WORKSPACE: isoWs, CCAPP_PREFIX: "" },
    encoding: "utf8",
    timeout: 20000,
  });
  assert.equal(proc.status, 0, proc.stderr);
  const cfgRead = JSON.parse(proc.stdout.trim().split("\n").pop());
  assert.equal(cfgRead.active, "antigravity", "旧退役预设 deepseek 回读应平滑迁移至 antigravity");
  assert.equal(cfgRead.migratedFrom, "deepseek");
  assert.equal(cfgRead.customBase, "https://proxy.example.invalid", "共存自定义 Gemini 接口不得在旧配置迁移中丢失");
  assert.equal(cfgRead.autoCompactWindow, 120000, "旧自动压缩窗口配置应正常回读");
  assert.equal(cfgRead.model, null, "退役预设迁移回 antigravity 时应清理旧预设绑定的 model");
  assert.equal(cfgRead.effort, null, "退役预设迁移回 antigravity 时应清理旧预设绑定的 effort");
  assert.equal(cfgRead.hadLegacyKeys, true, "旧版设置含已下线字段 localMode 时应标记升级来源");
  assert.equal(cfgRead.hasLocalMode, false, "旧版已下线字段 localMode 应在回读升级时清理");

  // 2) 旧 usageMeter 增量统计回读（feed 边跑边记 + result 对账不翻倍）
  const sum = { t: 0, i: 0, o: 0, c: 0 };
  const meter = usageMeter({
    sid: () => "compat-s1",
    model: () => "gemini-3.8-flash",
    add: (d) => { for (const k in sum) sum[k] += d[k] || 0; },
  });
  const usageSample = { input_tokens: 100, cache_read_input_tokens: 40, cache_creation_input_tokens: 0, output_tokens: 25 };
  meter.feed({
    type: "assistant",
    message: {
      id: "msg-compat-1",
      model: "gemini-3.8-flash",
      usage: usageSample,
      content: [{ type: "text", text: "ok" }],
    },
  });
  meter.result({ type: "result", usage: usageSample }, true);
  assert.deepEqual(sum, { t: 1, i: 140, o: 25, c: 40 }, "usageMeter 历史样本回读与对账不得丢失或翻倍");

  // 3) 旧分段清单 appGuard().list 回读
  const guardDir = fs.mkdtempSync(path.join(TMP_ROOT, "appfiles-"));
  const subDir = path.join(guardDir, "web", "app");
  fs.mkdirSync(subDir, { recursive: true });
  const f1 = "const a = 1;\n";
  const f2 = "const b = 2;\n";
  fs.writeFileSync(path.join(subDir, "01-a.js"), f1);
  fs.writeFileSync(path.join(subDir, "02-b.js"), f2);
  const sha = (s) => crypto.createHash("sha256").update(s).digest("hex");
  const filesTxt = `${sha(f1)} web/app/01-a.js\n${sha(f2)} web/app/02-b.js\n`;
  fs.writeFileSync(path.join(guardDir, "FILES"), filesTxt);
  const g = appGuard(guardDir, { expect: sha(filesTxt) });
  assert.ok(g, "隔离 FILES 清单应能通过 appGuard 校验");
  assert.deepEqual(g.list("web/app/"), ["01-a.js", "02-b.js"], "旧分段清单 appGuard().list 仍可正常回读");

  // 4) 共享契约快照与向量（sched_fx、contract-manifest、12-cross-page-and-unknown）回读
  const vectors = JSON.parse(
    fs.readFileSync(path.join(REPO, "gateway", "tests", "fixtures", "settings-projects-vectors.json"), "utf8")
  );
  const schedFxVec = (vectors.settings || []).find((v) => v.category === "sched_fx");
  assert.ok(schedFxVec, "settings-projects-vectors.json 应保留 sched_fx 兼容向量");
  assert.equal(schedFxVec.expected?.fxIsNull, true, "sched_fx 向量应锁定纯 agy 模式 fx: null");

  const contractManifest = JSON.parse(
    fs.readFileSync(path.join(REPO, "gateway", "tests", "fixtures", "contract-manifest.json"), "utf8")
  );
  assert.equal(contractManifest.schemaVersion, 1);
  assert.ok(contractManifest.entries.some((e) => e.id === "blk-12-cross-page-tool-result-and-unknown"));

  const blk12 = JSON.parse(
    fs.readFileSync(
      path.join(REPO, "gateway", "tests", "fixtures", "native-blocks", "12-cross-page-tool-result-and-unknown.json"),
      "utf8"
    )
  );
  assert.equal(blk12.kind, "cross_page_and_unknown");

  // 5) DroidHand 版本分轨镜像清单与 Protocol v3 离线样本回读（严格只读，不修改子树）
  const mirror = JSON.parse(fs.readFileSync(path.join(REPO, "scripts", "droidhand-mirror.json"), "utf8"));
  assert.equal(mirror.policy, "Q3=A");
  assert.equal(mirror.versions?.protocol, 3);
  assert.ok(mirror.versions?.apkDefault?.versionName && mirror.versions?.bridgeService);

  const protoV3 = JSON.parse(
    fs.readFileSync(path.join(REPO, "tools", "droidhand", "tests", "contracts", "protocol-v3.json"), "utf8")
  );
  assert.equal(protoV3.protocol_version, 3);
  const bridgePairs = new Set(
    (protoV3.services?.bridge?.routes || []).flatMap((r) => (r.methods || []).map((m) => `${m} ${r.path}`))
  );
  assert.ok(bridgePairs.has("GET /screen/tree"), "DroidHand Protocol v3 必须保留 GET /screen/tree");
  assert.ok(bridgePairs.has("POST /screen/blind_input"), "DroidHand Protocol v3 必须保留 POST /screen/blind_input");
  assert.ok(bridgePairs.has("GET /ime/status"), "DroidHand Protocol v3 必须保留 GET /ime/status");
  assert.ok(bridgePairs.has("POST /ime/restore"), "DroidHand Protocol v3 必须保留 POST /ime/restore");
});

test("R-158 ③：尚在 Q2=A 保留窗口的 9 类兼容入口均未被违规删除", async () => {
  // 1) 网关运行态入口存活：usdCny、usageMeter、appGuard().list、POST /api/ext/plugins/install、POST /api/usage/csv
  assert.equal(typeof usdCny, "function", "旧汇率入口 usdCny 仍在 Q2=A 窗口内，不得未公告删除");
  assert.equal(typeof usageMeter, "function", "usageMeter 仍在 Q2=A 窗口内，不得未公告删除");

  const srv = await startRouteServer(routeExtensions, routeUsage);
  const exportedFiles = [];
  try {
    const extRes = await fetch(srv.base + "/api/ext/plugins/install", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ id: "" }),
    });
    assert.equal(extRes.status, 200, "POST /api/ext/plugins/install 应仍由 routeExtensions 处理而非 404");
    const extJson = await extRes.json();
    assert.equal(extJson.ok, false);

    const badCsv = await fetch(srv.base + "/api/usage/csv", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ name: "../escape.csv", text: "a,b\n1,2\n" }),
    });
    assert.equal(badCsv.status, 400, "POST /api/usage/csv 应校验非法文件名并返回 400");

    const csvName = `compat-ledger-${Date.now()}.csv`;
    const okCsv = await fetch(srv.base + "/api/usage/csv", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ name: csvName, text: "day,tokens\n2026-12-15,42\n" }),
    });
    assert.equal(okCsv.status, 200, "POST /api/usage/csv 仍应在保留窗口内可导出");
    const csvJson = await okCsv.json();
    assert.equal(csvJson.ok, true);
    assert.ok(csvJson.file && fs.existsSync(csvJson.file));
    exportedFiles.push(csvJson.file);
    assert.equal(fs.readFileSync(csvJson.file, "utf8"), "\ufeffday,tokens\n2026-12-15,42\n");
  } finally {
    await srv.close();
    for (const f of exportedFiles) {
      try { fs.unlinkSync(f); } catch { /* 清理导出临时文件失败可忽略 */ }
    }
    // 顺带核实测试未污染非测试目录
    assert.ok(CFG.home, "CFG.home 应处于隔离测试环境");
  }

  // 2) Android 与 DroidHand 窗口内符号保留核查（纯只读静态存在性检查，防止误删）
  const retainedSymbols = [
    ["android/java/ha/chi/neo/MainActivity.java", /\bcomputeEdgeInsets\s*\(/, "D08 computeEdgeInsets"],
    ["android/java/ha/chi/neo/NativeHostBridge.java", /\bshareMimeFor\s*\(/, "D10 shareMimeFor"],
    ["android/java/ha/chi/neo/NativeHostBridge.java", /\bguardServiceWorkers\s*\(/, "D11 NativeHostBridge.guardServiceWorkers"],
    ["android/java/ha/chi/neo/MainActivity.java", /\bguardServiceWorkers\s*\(/, "D11 MainActivity.guardServiceWorkers"],
    ["android/java/ha/chi/neo/ui/web/ToolPanel.java", /\binitializeDevProcess\s*\(/, "D11 ToolPanel.initializeDevProcess"],
    ["android/java/ha/chi/neo/Priv.java", /\bdevToolRequiresAsk\s*\(/, "D12 Priv.devToolRequiresAsk"],
    ["android/java/ha/chi/neo/Mark.java", /\bMark\s+once\s*\(/, "D13 Mark.once"],
    ["android/java/ha/chi/neo/Mark.java", /\bvoid\s+finish\s*\(/, "D13 Mark.finish"],
    ["android/java/ha/chi/neo/ImageTranscode.java", /\bisOversizedImage\s*\(/, "D14 ImageTranscode.isOversizedImage"],
    ["android/java/ha/chi/neo/ImageTranscode.java", /\bisOversizedFile\s*\(/, "D14 ImageTranscode.isOversizedFile"],
    ["android/java/ha/chi/neo/NativeHostBridge.java", /\bbridgeOnly\s*\(/, "D16 NativeHostBridge.bridgeOnly"],
    ["android/java/ha/chi/neo/ui/theme/ThemePalettes.java", /\bforLegacyPreset\s*\(/, "S5-29 ThemePalettes.forLegacyPreset"],
    ["android/java/ha/chi/neo/ui/model/SettingsGeneralModels.java", /\bparseFontsList\s*\(/, "S5-29 SettingsGeneralModels.parseFontsList"],
    ["android/java/ha/chi/neo/ui/shell/NativeThemeDialog.java", /\bclass\s+NativeThemeDialog\b/, "S4-03b NativeThemeDialog"],
    ["android/java/ha/chi/neo/ui/drawer/DrawerSearchFilterBar.java", /\bclass\s+DrawerSearchFilterBar\b/, "S4-09a DrawerSearchFilterBar"],
    ["android/java/ha/chi/neo/ui/files/WorkspaceFileTree.java", /\bboolean\s+open\s*\(/, "S4-13a WorkspaceFileTree.open"],
    ["android/java/ha/chi/neo/ui/files/WorkspaceFileTree.java", /\bvoid\s+close\s*\(/, "S4-13a WorkspaceFileTree.close"],
    ["android/java/ha/chi/neo/ui/files/WorkspaceFileTree.java", /\bvoid\s+completed\s*\(/, "S4-13a WorkspaceFileTree.completed"],
    ["tools/droidhand/droidhand.py", /\bdef\s+uia_tree\s*\(/, "S6-16 droidhand.py uia_tree"],
    ["tools/droidhand/app_memory.py", /\bdef\s+save_memory\s*\(/, "S6-16 app_memory.py save_memory"],
    ["tools/droidhand/droidhand_lib/queries.py", /"not_found"/, "S6-16 queries.py legacy not_found fallback"],
    ["tools/droidhand/droidhand_lib/actions.py", /"not_found"/, "S6-16 actions.py legacy blind_input fallback"],
  ];

  for (const [relPath, re, label] of retainedSymbols) {
    const content = fs.readFileSync(path.join(REPO, relPath), "utf8");
    assert.match(content, re, `尚在 Q2=A 保留窗口内的兼容入口被提前删除或改名：${label} (${relPath})`);
  }
});
