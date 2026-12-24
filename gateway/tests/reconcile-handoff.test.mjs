// 状态对账修补交接行为测试：
//   - 交给宿主应用执行的步骤（agy / devkit）结束为 state="handed" 时，fixRun 收尾不得立即再调 reconcileRun（0 次）；
//   - 全在网关内完成的非交接步骤（mod）结束为 state="ok" 时，fixRun 收尾必须恰好再调 1 次 reconcileRun 刷新结果。
import "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { CFG, PATHS, PREFIX } from "../gw/config.mjs";
import { _reconcileForTest, reconcileRun, routeReconcile } from "../gw/reconcile.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const DK = path.join(PREFIX, "libexec/devkit");
const STAGE = path.join(path.dirname(PREFIX), "devkit-stage");
const OK = path.join(PREFIX, ".devkit-ok");
const AGY_UNINST = path.join(path.dirname(PREFIX), ".agy-uninstalled");
const TAR = spawnSync("sh", ["-c", "command -v tar"], { encoding: "utf8" }).stdout.trim();
const TAR_LINK = path.join(PREFIX, "bin", "tar");
const hadTarLink = fs.existsSync(TAR_LINK);
const savedOk = fs.existsSync(OK) ? fs.readFileSync(OK, "utf8") : null;
const prevAgy = PATHS.agy;
const prevPrivSock = process.env.CCAPP_PRIV_SOCK;

const WORK = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "rc-hand-")));
const SOCK_PATH = path.join(WORK, "priv.sock");
const MOD_ID = "rhand01";
const MOD_REL = `libexec/devkit/modules/${MOD_ID}`;
const MOD_BIN = `bin/${MOD_ID}-tool`;
const TOOL_BODY = "#!/bin/sh\necho ok\n";

const privReqs = [];
const privServer = net.createServer((conn) => {
  let buf = "";
  conn.setEncoding("utf8");
  conn.on("data", (d) => {
    buf += d;
    if (!buf.includes("\n")) return;
    const req = JSON.parse(buf.trim());
    privReqs.push(req);
    conn.end(JSON.stringify({ ok: true, message: "started" }) + "\n");
  });
});
await new Promise((ok) => privServer.listen(SOCK_PATH, ok));
process.env.CCAPP_PRIV_SOCK = SOCK_PATH;

let MOD_GZ = null, MOD_SHA = "";
if (TAR) {
  if (!hadTarLink) {
    fs.mkdirSync(path.dirname(TAR_LINK), { recursive: true });
    fs.symlinkSync(TAR, TAR_LINK);
  }
  const srcRoot = path.join(WORK, "modsrc");
  fs.mkdirSync(path.join(srcRoot, "usr", MOD_REL), { recursive: true });
  fs.mkdirSync(path.join(srcRoot, "usr", "bin"), { recursive: true });
  fs.writeFileSync(path.join(srcRoot, "usr", MOD_BIN), TOOL_BODY);
  const h = crypto.createHash("sha256").update(TOOL_BODY).digest("hex");
  fs.writeFileSync(path.join(srcRoot, "usr", MOD_REL, "MANIFEST"), `${h} ${Buffer.byteLength(TOOL_BODY)} ${MOD_BIN}\n`);
  fs.writeFileSync(path.join(srcRoot, "usr", MOD_REL, "FILES"), `${MOD_BIN}\n`);
  const gzFile = path.join(WORK, `${MOD_ID}.tar.gz`);
  const tr = spawnSync(TAR, ["-czf", gzFile, "-C", srcRoot, "usr"], { encoding: "utf8" });
  if (tr.status === 0) {
    MOD_GZ = fs.readFileSync(gzFile);
    MOD_SHA = crypto.createHash("sha256").update(MOD_GZ).digest("hex");
  }
}

after(async () => {
  await new Promise((ok) => privServer.close(ok));
  PATHS.agy = prevAgy;
  if (prevPrivSock === undefined) delete process.env.CCAPP_PRIV_SOCK;
  else process.env.CCAPP_PRIV_SOCK = prevPrivSock;
  fs.rmSync(AGY_UNINST, { force: true });
  fs.rmSync(path.join(DK, "modules.json"), { force: true });
  fs.rmSync(path.join(PREFIX, MOD_REL), { recursive: true, force: true });
  fs.rmSync(path.join(PREFIX, MOD_BIN), { force: true });
  fs.rmSync(path.join(STAGE, MOD_ID), { recursive: true, force: true });
  if (MOD_SHA) fs.rmSync(path.join(STAGE, `${MOD_ID}-${MOD_SHA.slice(0, 12)}.tar.gz`), { force: true });
  if (!hadTarLink) fs.rmSync(TAR_LINK, { force: true });
  if (savedOk == null) fs.rmSync(OK, { force: true });
  else fs.writeFileSync(OK, savedOk);
  fs.rmSync(WORK, { recursive: true, force: true });
});

function call(method, p, body) {
  return new Promise((done) => {
    const req = {
      method, headers: {}, url: p,
      on(ev, fn) {
        if (ev === "data" && body) fn(Buffer.from(JSON.stringify(body)));
        if (ev === "end") fn();
        return req;
      },
    };
    const res = {
      req, statusCode: 0,
      writeHead(c) { this.statusCode = c; },
      end(b) { done({ code: this.statusCode, body: JSON.parse(String(b)) }); },
    };
    routeReconcile(req, res, new URL("http://x" + p), p);
  });
}

async function waitFixDone() {
  for (let i = 0; i < 400; i++) {
    const j = (await call("GET", "/api/reconcile/fix")).body;
    if (!j.running) return j;
    await new Promise((ok) => setTimeout(ok, 20));
  }
  throw new Error("reconcile fix did not finish in time");
}

function seedBrokenModule() {
  fs.mkdirSync(DK, { recursive: true });
  fs.mkdirSync(STAGE, { recursive: true });
  fs.writeFileSync(OK, JSON.stringify({ sha256: "dk-hand", base: "https://example.invalid/download/v1/" }));
  fs.writeFileSync(path.join(DK, "modules.json"), JSON.stringify({
    snapshot: "s-hand",
    modules: [
      { id: "base", kind: "base", dir: "libexec/devkit/modules/base" },
      {
        id: MOD_ID, kind: "module", dir: MOD_REL, deps: ["base"], installed: 4096,
        name: { zh: "交接测试模块" },
        gz: { file: `${MOD_ID}.tar.gz`, bytes: MOD_GZ.length, sha256: MOD_SHA },
      },
    ],
  }));
  fs.mkdirSync(path.join(PREFIX, MOD_REL), { recursive: true });
  fs.writeFileSync(path.join(PREFIX, MOD_REL, "MANIFEST"), "x\n");
  fs.writeFileSync(path.join(PREFIX, MOD_REL, "FILES"), `${MOD_BIN}\n`);
  fs.writeFileSync(path.join(PREFIX, MOD_REL, ".ok"), "{}\n");
  fs.rmSync(path.join(PREFIX, MOD_BIN), { force: true });
  fs.writeFileSync(path.join(STAGE, `${MOD_ID}-${MOD_SHA.slice(0, 12)}.tar.gz`), MOD_GZ);
}

test("Case A1 (handed agy): 宿主接手修补结束后 state=handed 且 fixRun 之后调用 reconcileRun 0 次", async () => {
  privReqs.length = 0;
  fs.rmSync(AGY_UNINST, { force: true });
  fs.writeFileSync(OK, JSON.stringify({ sha256: "dk-hand", base: "https://example.invalid/download/v1/" }));
  PATHS.agy = path.join(CFG.workspace, "missing-agy-for-handoff");

  const snap = await reconcileRun();
  assert.ok(snap.findings.some((f) => f.key === "agy" && f.act?.t === "agy"), JSON.stringify(snap.findings));

  const runsBefore = _reconcileForTest.runCount();
  const start = await call("POST", "/api/reconcile/fix", { keys: ["agy"] });
  assert.equal(start.body.ok, true, JSON.stringify(start.body));

  const done = await waitFixDone();
  assert.equal(done.running, false);
  assert.equal(done.steps.length, 1);
  assert.equal(done.steps[0].act, "agy");
  assert.equal(done.steps[0].state, "handed");
  assert.equal(done.steps[0].note, "started");
  assert.deepEqual(privReqs, [{ op: "upd_apply", item: "agy" }]);
  assert.equal(_reconcileForTest.runCount() - runsBefore, 0, "有 handed 步骤时 fixRun 不得再调 reconcileRun");
});

test("Case A2 (handed devkit): 修复工具包交给应用后 state=handed 且 reconcileRun 调用 0 次", async () => {
  privReqs.length = 0;
  fs.rmSync(OK, { force: true });

  const snap = await reconcileRun();
  assert.ok(snap.findings.some((f) => f.key === "devkit" && f.act?.t === "devkit"), JSON.stringify(snap.findings));

  const runsBefore = _reconcileForTest.runCount();
  const start = await call("POST", "/api/reconcile/fix", { keys: ["devkit"] });
  assert.equal(start.body.ok, true, JSON.stringify(start.body));

  const done = await waitFixDone();
  assert.equal(done.steps.length, 1);
  assert.equal(done.steps[0].act, "devkit");
  assert.equal(done.steps[0].state, "handed");
  assert.deepEqual(privReqs, [{ op: "upd_repair", full: true }]);
  assert.equal(_reconcileForTest.runCount() - runsBefore, 0, "devkit 交接后 fixRun 不得再调 reconcileRun");
});

test("Case B (non-handed mod): 网关内步骤完成 state=ok 后 fixRun 恰好再调 1 次 reconcileRun", { skip: MOD_GZ ? false : "无 tar" }, async () => {
  seedBrokenModule();
  fs.writeFileSync(AGY_UNINST, "1\n");

  const snap = await reconcileRun();
  assert.ok(snap.findings.some((f) => f.key === `mod-files:${MOD_ID}`), JSON.stringify(snap.findings));

  const runsBefore = _reconcileForTest.runCount();
  const start = await call("POST", "/api/reconcile/fix", { keys: [`mod-files:${MOD_ID}`] });
  assert.equal(start.body.ok, true, JSON.stringify(start.body));

  const done = await waitFixDone();
  assert.equal(done.steps.length, 1);
  assert.equal(done.steps[0].act, "mod");
  assert.equal(done.steps[0].state, "ok");
  assert.equal(_reconcileForTest.runCount() - runsBefore, 1, "全部为非交接步骤时 fixRun 必须恰好再核 1 次");
  const latest = (await call("GET", "/api/reconcile")).body;
  assert.equal(latest.findings.some((f) => f.key === `mod-files:${MOD_ID}`), false, "修复后自动复核应清除已修好的问题");
});

test("Case C (mixed mod + agy): 含任一 handed 步骤时即使其他步骤 ok 也不再调 reconcileRun", { skip: MOD_GZ ? false : "无 tar" }, async () => {
  privReqs.length = 0;
  seedBrokenModule();
  fs.rmSync(AGY_UNINST, { force: true });
  PATHS.agy = path.join(CFG.workspace, "missing-agy-for-mixed");

  const snap = await reconcileRun();
  assert.ok(snap.findings.some((f) => f.key === `mod-files:${MOD_ID}`));
  assert.ok(snap.findings.some((f) => f.key === "agy"));

  const runsBefore = _reconcileForTest.runCount();
  const start = await call("POST", "/api/reconcile/fix", { keys: [`mod-files:${MOD_ID}`, "agy"] });
  assert.equal(start.body.ok, true, JSON.stringify(start.body));

  const done = await waitFixDone();
  assert.deepEqual(done.steps.map((s) => [s.act, s.state]), [["mod", "ok"], ["agy", "handed"]]);
  assert.equal(_reconcileForTest.runCount() - runsBefore, 0, "混合步骤只要存在 handed 就不应立即再调 reconcileRun");
});

test("Case D (Codex engine): reconcileNow/缓存归一化/修补交接使用 codex 且修复账本无悬空冒号与 agy 泄露", async () => {
  const subDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "rc-codex-")));
  const subHome = path.join(subDir, "home");
  const subFiles = path.join(subDir, "files");
  const subPfx = path.join(subFiles, "usr");
  const subWs = path.join(subDir, "ws");
  const subSock = path.join(subDir, "priv.sock");
  const subLedger = path.join(subDir, "ledger.jsonl");
  fs.mkdirSync(path.join(subHome, ".cache", "cccodroid"), { recursive: true });
  fs.mkdirSync(subPfx, { recursive: true });
  fs.mkdirSync(subWs, { recursive: true });
  fs.writeFileSync(path.join(subPfx, ".devkit-ok"), JSON.stringify({ sha256: "dk-cx", base: "https://example.invalid/v1/" }));
  // 预埋陈旧缓存（历史遗留的 codex 发现项误写 act:{t:"agy"}），验证加载即归一化为 codex
  fs.writeFileSync(path.join(subHome, ".cache", "cccodroid", "reconcile.json"), JSON.stringify({
    at: Date.now(), ms: 1,
    findings: [{ key: "codex", level: "error", k: "找不到 Codex CLI 程序", v: null, fix: "", act: { t: "agy" } }],
  }));

  const subReqs = [];
  const subSrv = net.createServer((conn) => {
    let buf = "";
    conn.setEncoding("utf8");
    conn.on("data", (d) => {
      buf += d;
      if (!buf.includes("\n")) return;
      subReqs.push(JSON.parse(buf.trim()));
      conn.end(JSON.stringify({ ok: true, message: "started" }) + "\n");
    });
  });
  await new Promise((ok) => subSrv.listen(subSock, ok));
  try {
    const recPath = new URL("../gw/reconcile.mjs", import.meta.url).href;
    const codexAdapterPath = new URL("../gw/engine-codex-adapter.mjs", import.meta.url).href;
    const probe = `
      const { bindCodexEnginePorts } = await import(${JSON.stringify(codexAdapterPath)});
      bindCodexEnginePorts();
      const { fixPlan, reconcileNow, routeReconcile } = await import(${JSON.stringify(recPath)});
      const call = (method, p, body) => new Promise((done) => {
        const req = { method, headers: {}, url: p, on(ev, fn) { if (ev === "data" && body) fn(Buffer.from(JSON.stringify(body))); if (ev === "end") fn(); return req; } };
        const res = { req, statusCode: 0, writeHead(c) { this.statusCode = c; }, end(b) { done({ code: this.statusCode, body: JSON.parse(String(b)) }); } };
        routeReconcile(req, res, new URL("http://x" + p), p);
      });
      // 1) 验证旧缓存未重跑前直接发起修补时，stale agy 已被归一化为 codex
      const cachedFix = await call("POST", "/api/reconcile/fix", { keys: ["codex"] });
      let done = cachedFix.body;
      for (let i = 0; i < 60 && done.running; i++) {
        await new Promise((r) => setTimeout(r, 25));
        done = (await call("GET", "/api/reconcile/fix")).body;
      }
      // 2) 验证 fresh reconcileNow 也发出 act:{t:"codex"} 且 fixPlan 排序正确
      const fresh = await reconcileNow();
      const codexFinding = fresh.findings.find((f) => f.key === "codex");
      const plan = fixPlan([codexFinding, { key: "devkit", level: "error", k: "dk", v: null, fix: "", act: { t: "devkit" } }], "all");
      // 3) 兼容旧版 .agy-uninstalled 标记：Codex 模式下存在 .agy-uninstalled 也应抑制 codex 缺失告警
      const fsMod = await import("node:fs");
      const pathMod = await import("node:path");
      fsMod.writeFileSync(pathMod.join(pathMod.dirname(process.env.CCAPP_PREFIX), ".agy-uninstalled"), "1\\n");
      const afterLegacyOff = await reconcileNow();
      const legacyOffStillFindsCodex = afterLegacyOff.findings.some((f) => f.key === "codex");
      console.log(JSON.stringify({ done, codexAct: codexFinding?.act, planActs: plan.map((s) => s.act.t), legacyOffStillFindsCodex }));
      process.exit(0);
    `;
    const env = {
      ...process.env,
      CCAPP_TEST: "1",
      CCAPP_ENGINE: "codex",
      CCAPP_HOME: subHome,
      HOME: subHome,
      CCAPP_PREFIX: subPfx,
      CCAPP_WORKSPACE: subWs,
      CCAPP_PRIV_SOCK: subSock,
      CCAPP_LEDGER: subLedger,
    };
    const r = await new Promise((resolve, reject) => {
      const ch = spawn(process.execPath, ["--input-type=module", "-e", probe], { env });
      let stdout = "", stderr = "";
      ch.stdout.on("data", (d) => { stdout += d; });
      ch.stderr.on("data", (d) => { stderr += d; });
      ch.on("error", reject);
      ch.on("close", (status) => resolve({ status, stdout, stderr }));
    });
    assert.equal(r.status, 0, r.stderr || r.stdout);
    const out = JSON.parse(r.stdout.trim().split("\n").pop());
    assert.deepEqual(out.codexAct, { t: "codex" });
    assert.deepEqual(out.planActs, ["codex", "devkit"]);
    assert.equal(out.legacyOffStillFindsCodex, false, "Codex 模式下存在旧版 .agy-uninstalled 应抑制 codex 缺失告警");
    assert.equal(out.done.steps[0].act, "codex");
    assert.equal(out.done.steps[0].state, "handed");
    assert.deepEqual(subReqs, [{ op: "upd_apply", item: "codex" }]);
    const ledgerEntries = fs.readFileSync(subLedger, "utf8").trim().split("\n").map((l) => JSON.parse(l));
    const repairRec = ledgerEntries.find((e) => e.kind === "repair");
    assert.ok(repairRec, "应写入 repair 账本条目");
    assert.equal(repairRec.msg, "核对记录修补：codex handed");
    assert.ok(!repairRec.msg.includes("agy"), "Codex 引擎下账本不得泄露 agy");
    assert.ok(!repairRec.msg.includes("codex:"), "空 id 步骤不得输出悬空冒号");
  } finally {
    subSrv.close();
    fs.rmSync(subDir, { recursive: true, force: true });
  }
});
