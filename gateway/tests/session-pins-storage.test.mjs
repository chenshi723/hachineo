// session-pins-storage.test.mjs —— 验证 session-pins.mjs 单写所有权、空值区别、300ms 防抖、失败恢复、关机 flush 与 agy-usage 只读末级回退（R-54）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";
import { CFG } from "../gw/config.mjs";
import { SETTINGS } from "../gw/settings-store.mjs";
import {
  clearSessModel,
  effectiveModel,
  flushSessModel,
  forgetSessModel,
  peekSessionPin,
  routeSessModel,
  sessModel,
  setSessModel,
} from "../gw/sessmodel.mjs";

const GW = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const ROOT = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE || CFG.workspace, "session-pins-"));
let seq = 0;

after(() => {
  fs.rmSync(ROOT, { recursive: true, force: true });
});

function runIsolated(setupFn, code) {
  const home = path.join(ROOT, "h" + ++seq);
  const ws = path.join(home, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  setupFn?.(home);
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
    env: {
      ...process.env,
      CCAPP_TEST: "1",
      CCAPP_HOME: home,
      HOME: home,
      CCAPP_WORKSPACE: ws,
      CCAPP_PREFIX: "",
    },
    encoding: "utf8",
    timeout: 30000,
  });
  return {
    status: r.status,
    stdout: r.stdout,
    stderr: r.stderr,
    lastLine: r.stdout.trim().split("\n").filter(Boolean).pop() || "",
    home,
  };
}

async function callRoute(route, method, urlPath, body) {
  const req = Object.assign(Readable.from([Buffer.from(JSON.stringify(body || {}))]), { method });
  const u = new URL(urlPath, "http://127.0.0.1");
  const res = {
    code: 0,
    body: null,
    writeHead(c) { this.code = c; },
    end(b) { this.body = JSON.parse(String(b || "{}")); },
  };
  await route(req, res, u, u.pathname);
  return res;
}

test("1. 保留 model=null（跟随默认）与 model=''（接口默认）语义区别，并持久化到磁盘", () => {
  const sidFollow = "pins-null-" + crypto.randomUUID().slice(0, 8);
  const sidDefault = "pins-empty-" + crypto.randomUUID().slice(0, 8);
  const prevGlobalModel = SETTINGS.model;
  try {
    SETTINGS.model = "gemini-4-carbon";
    setSessModel(sidFollow, { model: null, effort: "high", provider: "antigravity" });
    setSessModel(sidDefault, { model: "", effort: "low", provider: "antigravity" });
    assert.equal(flushSessModel(), true);

    const recFollow = sessModel(sidFollow);
    const recDefault = sessModel(sidDefault);
    assert.strictEqual(recFollow.model, null, "仅钉思考强度时 model 必须保持 null");
    assert.strictEqual(recFollow.effort, "high");
    assert.strictEqual(recDefault.model, "", "显式选接口默认时 model 必须是空字符串");
    assert.strictEqual(recDefault.effort, "low");

    assert.equal(effectiveModel(sidFollow).model, "gemini-4-carbon", "model=null 必须跟随全局默认模型");
    assert.equal(effectiveModel(sidDefault).model, "", "model='' 必须钉在接口默认而不跟随全局模型");

    const disk = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-models.json"), "utf8"));
    assert.strictEqual(disk[sidFollow].model, null);
    assert.strictEqual(disk[sidDefault].model, "");
  } finally {
    SETTINGS.model = prevGlobalModel;
    clearSessModel(sidFollow);
    clearSessModel(sidDefault);
    flushSessModel();
  }
});

test("2. 300ms 防抖写盘与 runShutdown 立即刷盘", () => {
  const r = runIsolated(null, `
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    const { CFG } = await import(${JSON.stringify(path.join(GW, "config.mjs"))});
    const { runShutdown } = await import(${JSON.stringify(path.join(GW, "crashguard.mjs"))});
    const { setSessModel } = await import(${JSON.stringify(path.join(GW, "sessmodel.mjs"))});

    const file = path.join(CFG.home, "ccapp-session-models.json");
    const read = () => (fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, "utf8")) : {});

    // 1) 300ms 防抖写回：写入瞬间不落盘，超过 300ms 自动落盘
    setSessModel("sid-debounce", { provider: "antigravity", model: "gemini-4-neon" });
    assert.equal(read()["sid-debounce"], undefined, "300ms 防抖窗口内不得已落盘");
    await new Promise((ok) => setTimeout(ok, 420));
    assert.equal(read()["sid-debounce"]?.model, "gemini-4-neon", "超过 300ms 后应自动落盘");

    // 2) 关机 flush：防抖未到点时调用 runShutdown() 必须立即落盘
    setSessModel("sid-shutdown", { provider: "antigravity", model: "gemini-4-argon" });
    assert.equal(read()["sid-shutdown"], undefined, "防抖未到点时尚未落盘");
    runShutdown();
    assert.equal(read()["sid-shutdown"]?.model, "gemini-4-argon", "runShutdown 必须立刻刷盘");
    console.log("OK");
    process.exit(0);
  `);
  assert.equal(r.status, 0, `stderr=${r.stderr}\nstdout=${r.stdout}`);
  assert.equal(r.lastLine, "OK");
});

test("3. 写盘失败恢复：forgetSessModel 与 POST /api/session-model（修改/reset）均完整回滚原值", async () => {
  const sid = "pins-fail-" + crypto.randomUUID().slice(0, 8);
  const file = path.join(CFG.home, "ccapp-session-models.json");
  setSessModel(sid, { provider: "antigravity", model: "gemini-4-neon", effort: "high" });
  assert.equal(flushSessModel(), true);

  const backup = fs.readFileSync(file);
  try {
    // 用同名目录阻塞写入，制造确定性的落盘失败
    fs.rmSync(file, { force: true });
    fs.mkdirSync(file);

    // 1) forgetSessModel 失败必须返回 false 且内存保留原值
    assert.equal(forgetSessModel(sid), false);
    assert.equal(sessModel(sid)?.model, "gemini-4-neon");
    assert.equal(sessModel(sid)?.effort, "high");

    // 2) POST /api/session-model 更新失败回 500 且内存恢复原值
    const upd = await callRoute(routeSessModel, "POST", "/api/session-model", { id: sid, model: "gemini-4-carbon" });
    assert.equal(upd.code, 500);
    assert.equal(upd.body.error, "write_failed");
    assert.equal(sessModel(sid)?.model, "gemini-4-neon", "更新写盘失败后必须恢复原模型");

    // 3) POST /api/session-model reset:true 失败回 500 且内存恢复原值（不误删）
    const rst = await callRoute(routeSessModel, "POST", "/api/session-model", { id: sid, reset: true });
    assert.equal(rst.code, 500);
    assert.equal(rst.body.error, "write_failed");
    assert.equal(sessModel(sid)?.model, "gemini-4-neon", "reset 写盘失败后必须恢复原记录");
  } finally {
    fs.rmSync(file, { recursive: true, force: true });
    fs.writeFileSync(file, backup);
    // 恢复可写后正常遗忘并落盘
    assert.equal(forgetSessModel(sid), true);
    assert.equal(sessModel(sid), null);
  }
});

test("4. agy-usage.mjs 只读末级回退：读路径绝不触发隐性迁移写盘，且保留显式映射→RUNS→池→历史→pin→默认优先级", () => {
  const cidLegacy = crypto.randomUUID();
  const cidGem = crypto.randomUUID();
  const cidOverride = crypto.randomUUID();
  const seedPins = {
    [cidLegacy]: { provider: "anthropic", model: "claude-opus-5-5", effort: null, at: 1 },
    [cidGem]: { provider: "gemini-key", model: "gemini-3.1-pro", effort: null, at: 2 },
    [cidOverride]: { provider: "gemini-key", model: "gemini-3.1-pro", effort: null, at: 3 },
  };
  const seedRaw = JSON.stringify(seedPins);

  const r = runIsolated((home) => {
    fs.writeFileSync(path.join(home, "ccapp-session-models.json"), seedRaw);
    for (const cid of [cidLegacy, cidGem, cidOverride]) {
      const logsDir = path.join(home, ".gemini", "antigravity-cli", "brain", cid, ".system_generated", "logs");
      fs.mkdirSync(logsDir, { recursive: true });
      fs.writeFileSync(
        path.join(logsDir, "transcript.jsonl"),
        [
          JSON.stringify({ type: "USER_INPUT", step_index: 0, created_at: "2026-12-10T10:00:00.000Z", content: "hi" }),
          JSON.stringify({
            type: "PLANNER_RESPONSE",
            step_index: 1,
            created_at: "2026-12-10T10:00:01.000Z",
            model: "gemini-4-neon-high",
            input_tokens: 100,
            cache_read_tokens: 0,
            output_tokens: 20,
          }),
        ].join("\n") + "\n"
      );
    }
  }, `
    import assert from "node:assert/strict";
    import fs from "node:fs";
    import path from "node:path";
    const { CFG } = await import(${JSON.stringify(path.join(GW, "config.mjs"))});
    const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
    const A = await import(${JSON.stringify(path.join(GW, "agy-usage.mjs"))});
    const SP = await import(${JSON.stringify(path.join(GW, "session-pins.mjs"))});

    const pinsFile = path.join(CFG.home, "ccapp-session-models.json");
    const beforeRaw = fs.readFileSync(pinsFile, "utf8");

    // 1) peekSessionPin 投影旧接口为 antigravity、保留有效 pin，不触盘
    const pLegacy = SP.peekSessionPin(${JSON.stringify(cidLegacy)});
    assert.equal(pLegacy?.provider, "antigravity");
    assert.equal(pLegacy?.model, "");
    const pGem = SP.peekSessionPin(${JSON.stringify(cidGem)});
    assert.equal(pGem?.provider, "gemini-key");

    // 2) agy-usage 扫描：cidOverride 由 activeProviderMap 覆盖为 antigravity，其余落到 pin 末级回退
    await A.scanAgyBrain({ activeProviderMap: new Map([[${JSON.stringify(cidOverride)}, "antigravity"]]) });
    // 等超过 300ms 防抖窗口，证明读路径既无同步写盘也无隐性防抖写盘
    await new Promise((ok) => setTimeout(ok, 420));

    const afterReadRaw = fs.readFileSync(pinsFile, "utf8");
    assert.equal(afterReadRaw, beforeRaw, "agy-usage 只读末级回退绝不能改写 ccapp-session-models.json");

    // 归属校验：cidGem 应归 gemini-key，cidLegacy 与 cidOverride 应归 antigravity
    const state = A.getAgyUsageState();
    assert.equal(state.convs[${JSON.stringify(cidGem)}]?.providerId, "gemini-key");
    assert.equal(state.convs[${JSON.stringify(cidLegacy)}]?.providerId, "antigravity");
    assert.equal(state.convs[${JSON.stringify(cidOverride)}]?.providerId, "antigravity");
    assert.ok(P.BILL["gemini-key"]?.tok?.length > 0, "pin 回退的 gemini-key 应计入对应账本");
    assert.ok(P.BILL["antigravity"]?.tok?.length > 0, "覆盖/旧接口回退的 antigravity 应计入对应账本");

    // 3) 随后正常经 sessModel 读入口访问时，懒迁移仍正常执行并落盘
    const migrated = SP.sessModel(${JSON.stringify(cidLegacy)});
    assert.equal(migrated?.provider, "antigravity");
    assert.equal(migrated?.model, "");
    const afterMigrate = JSON.parse(fs.readFileSync(pinsFile, "utf8"));
    assert.equal(afterMigrate[${JSON.stringify(cidLegacy)}]?.provider, "antigravity");
    assert.equal(afterMigrate[${JSON.stringify(cidLegacy)}]?.model, "");

    console.log("OK");
    process.exit(0);
  `);
  assert.equal(r.status, 0, `stderr=${r.stderr}\nstdout=${r.stdout}`);
  assert.equal(r.lastLine, "OK");
});

test("5. peekSessionPin 返回只读拷贝，外部改写不会污染内部 DB", () => {
  const sid = "pins-immut-" + crypto.randomUUID().slice(0, 8);
  try {
    setSessModel(sid, { provider: "antigravity", model: "gemini-4-neon", effort: "high" });
    const snap = peekSessionPin(sid);
    assert.equal(snap.model, "gemini-4-neon");
    snap.model = "mutated-outside";
    snap.provider = "evil";
    assert.equal(peekSessionPin(sid).model, "gemini-4-neon");
    assert.equal(peekSessionPin(sid).provider, "antigravity");
  } finally {
    clearSessModel(sid);
    flushSessModel();
  }
});
