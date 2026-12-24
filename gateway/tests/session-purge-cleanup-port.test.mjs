// R-60 回归：sessionops.mjs 书签与模型清理改由组装端（server.mjs）同步注入回调，
// 验证彻底切断动态回边、注入缺失显式报错、事务内钩子重试与重试绝不误删同 ID 重建新记录
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { Readable } from "node:stream";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import { MISC, saveMisc, setSessionMisc } from "../gw/session-meta.mjs";
import { routeSessions } from "../gw/sessions.mjs";
import * as ops from "../gw/sessionops.mjs";
import * as bookmarks from "../gw/bookmarks.mjs";
import * as sessmodel from "../gw/sessmodel.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const GW_URL = new URL("../gw/", import.meta.url).href;
const SERVER_PATH = path.resolve(HERE, "..", "server.mjs");
const TEST_PROJ = path.join(PATHS.projects, "-purge-cleanup-port");
const TRASH_DIR = path.join(CFG.home, ".ccapp-trash");
const BM_FILE = path.join(CFG.home, "ccapp-bookmarks.json");
const SM_FILE = path.join(CFG.home, "ccapp-session-models.json");
const MISC_FILE = path.join(CFG.home, "ccapp-session-misc.json");

after(() => {
  ops.bindPurgeCleanupPort({ forgetBookmarks: bookmarks.forgetBookmarks, forgetSessModel: sessmodel.forgetSessModel });
  fs.rmSync(TEST_PROJ, { recursive: true, force: true });
});

function makeSession(q = "清理端口测试", sid = crypto.randomUUID()) {
  fs.mkdirSync(TEST_PROJ, { recursive: true });
  const uUuid = crypto.randomUUID();
  const aUuid = crypto.randomUUID();
  const lines = [
    { type: "user", sessionId: sid, uuid: uUuid, parentUuid: null, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "user", content: q } },
    { type: "assistant", sessionId: sid, uuid: aUuid, parentUuid: uUuid, cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "assistant", content: [{ type: "text", text: "回复正文" }] } },
  ];
  const file = path.join(TEST_PROJ, sid + ".jsonl");
  fs.writeFileSync(file, lines.map((x) => JSON.stringify(x)).join("\n") + "\n");
  return { sid, file, uUuid, aUuid };
}

async function callJson(router, method, url, body) {
  const req = Object.assign(Readable.from(body === undefined ? [] : [Buffer.from(JSON.stringify(body))]), { method, headers: {} });
  const u = new URL(url, "http://127.0.0.1");
  let status = 0;
  let raw = "";
  await router(req, { writeHead(c) { status = c; }, end(b) { raw = String(b || ""); } }, u, u.pathname);
  return { status, body: raw ? JSON.parse(raw) : null };
}

function runIsolated(script) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r60-isolated-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
    CCAPP_PREFIX: path.join(home, "prefix"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 15_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("1. 静态与动态图：sessionops.mjs 不再导入 bookmarks.mjs 或 sessmodel.mjs，且 server.mjs 同步注入清理回调", () => {
  for (const name of ["sessionops.mjs", "session-meta.mjs"]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, name), "utf8"));
    const specs = [...lex.staticImportLines.keys(), ...lex.dynamicImports.map((d) => d.specifier || d.expr)];
    assert.equal(specs.some((s) => String(s).includes("bookmarks.mjs")), false, `${name} 不应依赖 bookmarks.mjs`);
    assert.equal(specs.some((s) => String(s).includes("sessmodel.mjs")), false, `${name} 不应依赖 sessmodel.mjs`);
  }
  const serverSrc = fs.readFileSync(SERVER_PATH, "utf8");
  assert.match(serverSrc, /bindPurgeCleanupPort\(\{\s*forgetBookmarks,\s*forgetSessModel\s*\}\)/);
  assert.match(serverSrc, /isPurgeCleanupPortBound\(\)/);
});

test("2. 注入缺失可见与同步契约：独立加载 sessionops.mjs 未绑定时，purgeTrash 与 HTTP 路由均显式拒收 503 且不动槽位", async () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    import crypto from "node:crypto";
    import { Readable } from "node:stream";
    const { CFG, PATHS } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const ops = await import(${JSON.stringify(GW_URL + "sessionops.mjs")});
    const { routeSessions } = await import(${JSON.stringify(GW_URL + "sessions.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    assert.equal(ops.isPurgeCleanupPortBound(), false, "独立加载 sessionops.mjs 时清理端口必须未装配");
    assert.throws(() => ops.bindPurgeCleanupPort({}), TypeError);
    assert.throws(() => ops.bindPurgeCleanupPort({ forgetBookmarks: () => true }), TypeError);
    assert.throws(() => ops.bindPurgeCleanupPort({ forgetSessModel: () => true }), TypeError);

    const sid = crypto.randomUUID();
    const dir = path.join(PATHS.projects, "-r60-unbound");
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(path.join(dir, sid + ".jsonl"), JSON.stringify({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), parentUuid: null, cwd: CFG.workspace, message: { role: "user", content: "hi" } }) + "\\n");
    assert.equal(ops.trashSession(sid).ok, true);
    const metaPath = path.join(CFG.home, ".ccapp-trash", sid, "meta.json");
    assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "ready");

    // 1) 直接调 purgeTrash 必须显式报错 503 SESSION_PURGE_CLEANUP_UNBOUND，且槽位保持 ready 不动
    await assert.rejects(
      () => ops.purgeTrash([sid]),
      (e) => e.code === "SESSION_PURGE_CLEANUP_UNBOUND" && e.status === 503 && e.purged === 0,
    );
    assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "ready");
    assert.equal(fs.existsSync(path.join(CFG.home, ".ccapp-trash", sid, sid + ".jsonl")), true);

    // 2) HTTP POST /api/trash/purge 同样回 503 与明确错误码
    const req = Object.assign(Readable.from([Buffer.from(JSON.stringify({ ids: [sid] }))]), { method: "POST", headers: {} });
    let status = 0, raw = "";
    await routeSessions(req, { writeHead(c) { status = c; }, end(b) { raw = String(b || ""); } }, new URL("http://127.0.0.1/api/trash/purge"), "/api/trash/purge");
    const body = JSON.parse(raw);
    assert.equal(status, 503);
    assert.equal(body.ok, false);
    assert.match(body.error, /purge cleanup port not bound/);
    assert.equal(body.purged, 0);
    assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "ready");

    // 3) 误注入异步回调返回 Promise 也必须显式拒收，绝不把 Promise 当 truthy 放行
    ops.bindPurgeCleanupPort({ forgetBookmarks: async () => true, forgetSessModel: () => true });
    await assert.rejects(() => ops.purgeTrash([sid]), /must be synchronous/);
    assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "purging");
    assert.equal(fs.existsSync(path.join(CFG.home, ".ccapp-trash", sid, sid + ".jsonl")), true);

    // 4) 绑定合法同步回调后完成重试收口
    let bmHit = 0, smHit = 0;
    ops.bindPurgeCleanupPort({
      forgetBookmarks: (id) => { assert.equal(id, sid); bmHit++; return true; },
      forgetSessModel: (id) => { assert.equal(id, sid); smHit++; return true; },
    });
    assert.equal(await ops.purgeTrash([sid]), 1);
    assert.equal(bmHit, 1);
    assert.equal(smHit, 1);
    assert.equal(fs.existsSync(path.join(CFG.home, ".ccapp-trash", sid)), false);
    console.log("OK");
  `);
  assert.equal(out.split("\n").pop(), "OK");
});

test("3. 钩子失败留在事务内重试：书签或模型回调失败保留 purging 槽位，解除故障后重试清完", async () => {
  const s = makeSession("事务内重试");
  assert.equal(ops.trashSession(s.sid).ok, true);
  let failBm = true;
  let failSm = true;
  let bmCalls = 0;
  let smCalls = 0;
  ops.bindPurgeCleanupPort({
    forgetBookmarks: (id) => { if (id === s.sid) bmCalls++; return !failBm; },
    forgetSessModel: (id) => { if (id === s.sid) smCalls++; return !failSm; },
  });
  const slot = path.join(TRASH_DIR, s.sid);
  const metaPath = path.join(slot, "meta.json");

  await assert.rejects(() => ops.purgeTrash([s.sid]), /bookmarks/);
  assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "purging");
  assert.equal(ops.restoreSession(s.sid).error, "purge_pending");
  assert.equal(bmCalls, 1);
  assert.equal(smCalls, 0);

  failBm = false;
  await assert.rejects(() => ops.purgeTrash([s.sid]), /session model/);
  assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "purging");
  assert.equal(bmCalls, 2);
  assert.equal(smCalls, 1);

  failSm = false;
  assert.equal(await ops.purgeTrash([s.sid]), 1);
  assert.equal(fs.existsSync(slot), false);
  assert.equal(bmCalls, 3);
  assert.equal(smCalls, 2);
});

test("4. 重试绝不误删重建的新记录：purging 失败后同 ID 重建会话，purgeTrash 与 expireTrash 重试均只清旧槽、不碰新书签/新模型/新文件", async () => {
  for (const mode of ["purgeTrash", "expireTrash"]) {
    const sOld = makeSession(`旧会话-${mode}`);
    const bmAddOld = await callJson(bookmarks.routeBookmarks, "POST", "/api/bookmarks", {
      session: sOld.sid, uuid: sOld.aUuid, para: 0, role: "assistant", excerpt: "旧书签",
    });
    assert.equal(bmAddOld.status, 200);
    sessmodel.setSessModel(sOld.sid, { model: "old-model" });
    assert.equal(sessmodel.flushSessModel(), true);
    assert.equal(setSessionMisc(sOld.sid, true), true);
    const oldBrain = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", sOld.sid);
    fs.mkdirSync(oldBrain, { recursive: true });
    fs.writeFileSync(path.join(oldBrain, "old.txt"), "old-brain");
    const oldHist = path.join(CFG.home, ".claude", "file-history", sOld.sid);
    fs.mkdirSync(oldHist, { recursive: true });
    fs.writeFileSync(path.join(oldHist, "old-h"), "old-hist");

    assert.equal(ops.trashSession(sOld.sid).ok, true);

    // 首次 purge 进入 purging 并在 bookmarks 阶段失败，槽位留待重试
    let failBm = true;
    let bmHookCalls = 0;
    let smHookCalls = 0;
    ops.bindPurgeCleanupPort({
      forgetBookmarks: (id) => {
        if (id === sOld.sid) bmHookCalls++;
        return failBm ? false : bookmarks.forgetBookmarks(id);
      },
      forgetSessModel: (id) => {
        if (id === sOld.sid) smHookCalls++;
        return sessmodel.forgetSessModel(id);
      },
    });
    await assert.rejects(() => ops.purgeTrash([sOld.sid]), /bookmarks/);
    const slot = path.join(TRASH_DIR, sOld.sid);
    const metaPath = path.join(slot, "meta.json");
    assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.phase, "purging");
    assert.equal(JSON.parse(fs.readFileSync(metaPath, "utf8")).tx.detached, false);

    // 故障解除前，用同一个 SID 重建全新的活会话 + 新书签 + 新模型钉选 + 新杂项 + 新 brain + 新 file-history
    failBm = false;
    bmHookCalls = 0;
    smHookCalls = 0;
    const sNew = makeSession(`重建的新会话-${mode}`, sOld.sid);
    const bmAddNew = await callJson(bookmarks.routeBookmarks, "POST", "/api/bookmarks", {
      session: sNew.sid, uuid: sNew.aUuid, para: 0, role: "assistant", excerpt: "新书签",
    });
    assert.equal(bmAddNew.status, 200);
    sessmodel.setSessModel(sNew.sid, { model: "rebuilt-new-model" });
    assert.equal(sessmodel.flushSessModel(), true);
    assert.equal(setSessionMisc(sNew.sid, true), true);
    fs.mkdirSync(oldBrain, { recursive: true });
    fs.writeFileSync(path.join(oldBrain, "new.txt"), "new-brain");
    fs.mkdirSync(oldHist, { recursive: true });
    fs.writeFileSync(path.join(oldHist, "new-h"), "new-hist");

    // 触发重试：必须转入 detached=true，只清旧回收站槽位，绝对不能调用清理钩子误删新记录
    if (mode === "purgeTrash") {
      assert.equal(await ops.purgeTrash([sOld.sid]), 1);
    } else {
      await ops.expireTrash();
    }

    assert.equal(fs.existsSync(slot), false, `${mode}: 旧回收站槽位必须清理完毕`);
    assert.equal(bmHookCalls, 0, `${mode}: 重试发现同 ID 重建活副本时绝不能调用 forgetBookmarks`);
    assert.equal(smHookCalls, 0, `${mode}: 重试发现同 ID 重建活副本时绝不能调用 forgetSessModel`);
    assert.match(fs.readFileSync(sNew.file, "utf8"), new RegExp(`重建的新会话-${mode}`), `${mode}: 新会话正文必须完好`);
    const bmList = JSON.parse(fs.readFileSync(BM_FILE, "utf8")).filter((b) => b.sid === sNew.sid);
    assert.ok(bmList.some((b) => b.uuid === sNew.aUuid), `${mode}: 重建的新书签必须保留`);
    assert.equal(JSON.parse(fs.readFileSync(SM_FILE, "utf8"))[sNew.sid]?.model, "rebuilt-new-model", `${mode}: 重建的新模型钉选必须保留`);
    assert.equal(JSON.parse(fs.readFileSync(MISC_FILE, "utf8"))[sNew.sid], true, `${mode}: 重建的新杂项标记必须保留`);
    assert.equal(fs.readFileSync(path.join(oldBrain, "new.txt"), "utf8"), "new-brain", `${mode}: 重建的新 brain 文件必须保留`);
    assert.equal(fs.readFileSync(path.join(oldHist, "new-h"), "utf8"), "new-hist", `${mode}: 重建的新 file-history 必须保留`);

    // 清理本轮夹具
    fs.rmSync(sNew.file, { force: true });
    fs.rmSync(oldBrain, { recursive: true, force: true });
    fs.rmSync(oldHist, { recursive: true, force: true });
    bookmarks.forgetBookmarks(sNew.sid);
    sessmodel.forgetSessModel(sNew.sid);
    delete MISC[sNew.sid];
    saveMisc();
  }
});
