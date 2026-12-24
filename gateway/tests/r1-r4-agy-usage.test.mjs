import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";

const GW = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const ROOT = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "r1-r4-agy-"));
let seq = 0;

function writeBrainTranscript(home, convId, lines) {
  const dir = path.join(home, ".gemini", "antigravity-cli", "brain", convId, ".system_generated", "logs");
  fs.mkdirSync(dir, { recursive: true });
  const fp = path.join(dir, "transcript.jsonl");
  fs.writeFileSync(fp, lines.map((l) => (typeof l === "string" ? l : JSON.stringify(l))).join("\n") + "\n");
  return fp;
}

function runScenario(setupFn, code) {
  const home = path.join(ROOT, "h" + ++seq);
  const ws = path.join(home, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  setupFn?.(home);
  const src = `
    const fs = (await import("node:fs")).default;
    const path = (await import("node:path")).default;
    const { Readable } = await import("node:stream");
    const { CFG, PATHS } = await import(${JSON.stringify(path.join(GW, "config.mjs"))});
    const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
    const U = await import(${JSON.stringify(path.join(GW, "usage.mjs"))});
    const A = await import(${JSON.stringify(path.join(GW, "agy-usage.mjs"))});
    const { RUNS } = await import(${JSON.stringify(path.join(GW, "runs.mjs"))});
    (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
    const api = async (suffix, body) => {
      const url = new URL("/api/usage" + suffix, "http://localhost");
      const req = Object.assign(Readable.from(body ? [Buffer.from(JSON.stringify(body))] : []), { method: body ? "POST" : "GET" });
      let code = 0, data = null;
      await U.routeUsage(req, {
        writeHead(c) { code = c; },
        end(s) { data = JSON.parse(String(s || "{}")); },
      }, url, url.pathname);
      return { status: code, data };
    };
    const readJson = (f) => JSON.parse(fs.readFileSync(path.join(homeDir(), f), "utf8"));
    function homeDir() { return CFG.home; }
    ${code}
    process.exit(0);
  `;
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", src], {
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
    rc: r.status,
    out: r.stdout.trim().split("\n").filter(Boolean).pop() || "",
    stdout: r.stdout,
    err: r.stderr,
    home,
  };
}

test("normAgyModel 与 hasBrainTranscript（含软链/路径穿越防护）", async () => {
  const { normAgyModel, hasBrainTranscript } = await import("../gw/agy-usage.mjs");
  assert.equal(normAgyModel("gemini-4-hydrogen-tiered-high"), "gemini-4-hydrogen");
  assert.equal(normAgyModel("gemini-4-neon-tiered-xhigh"), "gemini-4-neon");
  assert.equal(normAgyModel("claude-opus-5-5-high"), "claude-opus-5-5");
  assert.equal(normAgyModel("claude-sonnet-5-5-medium"), "claude-sonnet-5-5");
  assert.equal(normAgyModel("gemini-3.8-flash-low"), "gemini-3.8-flash");
  assert.equal(normAgyModel("gemini-3.8-flash"), "gemini-3.8-flash");
  assert.equal(normAgyModel(""), "antigravity");
  assert.equal(normAgyModel(null), "antigravity");

  const bdir = fs.mkdtempSync(path.join(CFG.home, "brain-sym-"));
  try {
    const cid = crypto.randomUUID();
    const logs = path.join(bdir, cid, ".system_generated", "logs");
    fs.mkdirSync(logs, { recursive: true });
    const realFile = path.join(logs, "transcript.jsonl");
    fs.writeFileSync(realFile, "{}\n");
    assert.equal(hasBrainTranscript(cid, bdir), true);
    assert.equal(hasBrainTranscript("../escape", bdir), false);
    assert.equal(hasBrainTranscript("missing-id", bdir), false);

    const symCid = crypto.randomUUID();
    const symLogs = path.join(bdir, symCid, ".system_generated", "logs");
    fs.mkdirSync(symLogs, { recursive: true });
    fs.symlinkSync(realFile, path.join(symLogs, "transcript.jsonl"));
    assert.equal(hasBrainTranscript(symCid, bdir), false, "软链 transcript.jsonl 必须拒绝");
  } finally {
    fs.rmSync(bdir, { recursive: true, force: true });
  }
});

test("providers.mjs: noteTokenDelta 按历史 tsMs 升序并入 tok，超 KEEP_MS 滚入 tokOld，flushBill 维护 billDirty", () => {
  const r = runScenario(null, `
    const now = Date.now();
    const hNow = Math.floor(now / 3600e3) * 3600e3;
    const hOld2 = hNow - 2 * 3600e3;
    const hOld1 = hNow - 1 * 3600e3;
    const hExpired = hNow - 95 * 86400e3;

    // 乱序传入历史时间戳
    P.noteTokenDelta("antigravity", { i: 150, o: 20, c: 50 }, hOld1 + 100);
    P.noteTokenDelta("antigravity", { i: 300, o: 40, c: 100 }, hOld2 + 200);
    P.noteTokenDelta("antigravity", { i: 60, o: 10, c: 10 }, hOld2 + 500);
    P.noteTokenDelta("antigravity", { i: 1000, o: 80, c: 200 }, hExpired);

    assert_ok: if (!P.flushBill(true)) throw new Error("flushBill failed");
    const bill = readJson("ccapp-billing.json");
    const agy = bill.antigravity;
    console.log(JSON.stringify({ tok: agy.tok, tokOld: agy.tokOld }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.tok.length, 2);
  assert.ok(j.tok[0][0] < j.tok[1][0], "tok 必须按小时升序排列");
  assert.deepEqual(j.tok[0].slice(1), [250, 50, 110]); // (300-100)+(60-10)=250, 40+10=50, 100+10=110
  assert.deepEqual(j.tok[1].slice(1), [100, 20, 50]);
  assert.deepEqual(j.tokOld, { in: 800, out: 80, cache: 200 });
});

test("R1+R2: 增量扫描 PLANNER_RESPONSE/CHECKPOINT、半行等待、截断重置、无 step_index 绝对偏移防重且不涨 m/t/tl", () => {
  const cid = crypto.randomUUID();
  const r = runScenario((home) => {
    const logsDir = path.join(home, ".gemini", "antigravity-cli", "brain", cid, ".system_generated", "logs");
    fs.mkdirSync(logsDir, { recursive: true });
    const t0 = "2026-12-08T10:00:00.000Z";
    const t1 = "2026-12-08T10:01:00.000Z";
    const lines = [
      JSON.stringify({ type: "USER_INPUT", step_index: 0, created_at: t0, content: "hello" }),
      JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: t0, model: "gemini-4-hydrogen-tiered-high", input_tokens: 100, cache_read_tokens: 400, output_tokens: 50 }),
      // 缺失 step_index 的 CHECKPOINT，且紧跟半行
      JSON.stringify({ type: "CHECKPOINT", created_at: t1, model: "claude-opus-5-5-xhigh", input_tokens: 20, cache_read_tokens: 80, output_tokens: 10 }),
    ].join("\n") + "\n" + '{"type":"PLANNER_RESPONSE","step_index":2,"created_at":"2026-12-08T10:02:00.000Z",';
    fs.writeFileSync(path.join(logsDir, "transcript.jsonl"), lines);
  }, `
    const r1 = await A.scanAgyBrain();
    const u1 = readJson("ccapp-usage.json");
    const b1 = readJson("ccapp-billing.json");
    const s1 = readJson(".cache/ccapp-agy-usage-state.json");

    // 补全半行并追加换行
    const tp = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(cid)}, ".system_generated", "logs", "transcript.jsonl");
    fs.appendFileSync(tp, '"model":"gemini-4-neon-low","input_tokens":30,"cache_read_tokens":70,"output_tokens":15}\\n');
    const r2 = await A.scanAgyBrain();

    // 模拟截断重写：只保留 step 1 + 新 step 3，不得双算 step 1
    fs.writeFileSync(tp, [
      JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 1, created_at: "2026-12-08T10:00:00.000Z", model: "gemini-4-hydrogen-tiered-high", input_tokens: 100, cache_read_tokens: 400, output_tokens: 50 }),
      JSON.stringify({ type: "PLANNER_RESPONSE", step_index: 3, created_at: "2026-12-08T10:03:00.000Z", model: "gemini-4-neon-low", input_tokens: 10, cache_read_tokens: 0, output_tokens: 5 }),
    ].join("\\n") + "\\n");
    const r3 = await A.scanAgyBrain();

    const uFinal = readJson("ccapp-usage.json");
    const bFinal = readJson("ccapp-billing.json");
    console.log(JSON.stringify({ r1, r2, r3, u1, b1, s1, uFinal, bFinal }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.r1.addedUsageSteps, 2);
  assert.equal(j.r2.addedUsageSteps, 1);
  assert.equal(j.r3.addedUsageSteps, 1);

  const qKey = String(Math.floor(Date.parse("2026-12-08T10:00:00.000Z") / 900e3));
  const qFinal = j.uFinal.quarters[qKey];
  assert.equal(qFinal.m, 0, "brain 扫描器绝不增加 m");
  assert.equal(qFinal.t, 0, "brain 扫描器绝不增加 t");
  assert.equal(qFinal.tl, 0, "brain 扫描器绝不增加 tl");
  // i = (100+400) + (20+80) + (30+70) + (10+0) = 710; o = 50+10+15+5 = 80; c = 400+80+70+0 = 550
  assert.equal(qFinal.i, 710);
  assert.equal(qFinal.o, 80);
  assert.equal(qFinal.c, 550);
  assert.equal(qFinal.mt["gemini-4-hydrogen"], 550);
  assert.equal(qFinal.mt["claude-opus-5-5"], 110);
  assert.equal(qFinal.mt["gemini-4-neon"], 130);
  assert.ok(j.s1.convs[cid].extraStepKeys.some((k) => k.startsWith("off:")), "缺失 step_index 应使用绝对字节偏移 off: 键");
  assert.deepEqual(j.bFinal.antigravity.tok[0].slice(1), [160, 80, 550]); // uncached=100+20+30+10=160
});

test("R1: 子代理多跳归因到根主会话 + 时序单调门禁防反向误认 + registerBrainParent", () => {
  const mainSid = crypto.randomUUID();
  const orchCid = crypto.randomUUID();
  const workerCid = crypto.randomUUID();
  const fakeLaterCid = crypto.randomUUID();
  const regChildCid = crypto.randomUUID();

  const r = runScenario((home) => {
    const tMain = "2026-12-08T08:00:00.000Z";
    const tOrch = "2026-12-08T08:00:10.000Z";
    const tWork = "2026-12-08T08:00:20.000Z";
    const tLater = "2026-12-08T08:05:00.000Z";

    // 主会话存在于 ~/.claude/projects（或 RUNS）
    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, `${mainSid}.jsonl`), JSON.stringify({
      type: "user", sessionId: mainSid, timestamp: tMain, uuid: crypto.randomUUID(),
      message: { role: "user", content: "run teamwork" },
    }) + "\n");

    writeBrainTranscript(home, mainSid, [
      { type: "USER_INPUT", step_index: 0, created_at: tMain, content: "run teamwork" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tMain, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 0, output_tokens: 20, content: `spawned ${orchCid}` },
    ]);
    writeBrainTranscript(home, orchCid, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tOrch, content: `[Message] timestamp=${tOrch} sender=${mainSid} content=plan` },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tOrch, model: "gemini-4-carbon-medium", input_tokens: 200, cache_read_tokens: 50, output_tokens: 30, content: `delegating to ${workerCid}` },
    ]);
    writeBrainTranscript(home, workerCid, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tWork, content: `[Message] timestamp=${tWork} sender=${orchCid} content=work` },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tWork, model: "gemini-3.8-flash-low", input_tokens: 300, cache_read_tokens: 100, output_tokens: 40 },
    ]);
    // 较晚才创建的会话即使正文提到 mainSid / workerCid 的 UUID，也绝不能反客为主成为 worker 的父节点
    writeBrainTranscript(home, fakeLaterCid, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tLater, content: `unrelated mention ${workerCid} and ${mainSid}` },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tLater, model: "gemini-3.8-flash", input_tokens: 50, cache_read_tokens: 0, output_tokens: 5 },
    ]);
  }, `
    A.registerBrainParent(${JSON.stringify(regChildCid)}, ${JSON.stringify(mainSid)});
    // registerBrainParent 后再落盘 child transcript
    const dir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(regChildCid)}, ".system_generated", "logs");
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(path.join(dir, "transcript.jsonl"), JSON.stringify({
      type: "PLANNER_RESPONSE", step_index: 1, created_at: "2026-12-08T08:01:00.000Z",
      model: "gemini-4-argon-high", input_tokens: 40, cache_read_tokens: 10, output_tokens: 5,
    }) + "\\n");

    await A.scanAgyBrain();
    const u = readJson("ccapp-usage.json");
    const q = u.quarters[String(Math.floor(Date.parse("2026-12-08T08:00:00.000Z") / 900e3))];
    console.log(JSON.stringify({ st: q.st, m: q.m, t: q.t, tl: q.tl }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  // main: 100+20=120; orch: 250+30=280; worker: 400+40=440; regChild: 50+5=55 -> total 895
  assert.equal(j.st[mainSid], 895);
  assert.equal(j.st[orchCid], undefined);
  assert.equal(j.st[workerCid], undefined);
  assert.equal(j.st[regChildCid], undefined);
  assert.equal(j.st[fakeLaterCid], 55);
  assert.equal(j.m, 0);
  assert.equal(j.t, 0);
  assert.equal(j.tl, 0);
});

test("冷启引导（已有账本）：matched_idxs + backfill + 11-28~12-02 已删旧主会话零重复，仅补真实漏步", () => {
  const mainSid = crypto.randomUUID();
  const subSid = crypto.randomUUID();
  const deletedOldSid = crypto.randomUUID();

  const r = runScenario((home) => {
    const tOld = "2026-11-30T08:00:00.000Z";
    const tMain = "2026-12-06T12:00:00.000Z";
    const qOld = String(Math.floor(Date.parse(tOld) / 900e3));
    const qMain = String(Math.floor(Date.parse(tMain) / 900e3));

    // 已有账本（无 ccapp-agy-usage-state.json）
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2,
      since: Date.parse("2026-12-03T00:00:00.000Z"),
      imported: Date.parse("2026-12-04T00:00:00.000Z"),
      off: false,
      hours: {},
      quarters: {
        [qOld]: { m: 2, t: 2, tl: 0, i: 500, o: 50, c: 100, s: [deletedOldSid], md: { "gemini-4-neon": 2 }, mt: { "gemini-4-neon": 550 }, st: { [deletedOldSid]: 550 }, x: 1 },
        [qMain]: { m: 1, t: 1, tl: 0, i: 1000, o: 100, c: 200, s: [mainSid], md: { "gemini-4-hydrogen": 1 }, mt: { "gemini-4-hydrogen": 1100 }, st: { [mainSid]: 1100 } },
      },
    }));
    const hMain = Math.floor(Date.parse(tMain) / 3600e3) * 3600e3;
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: { since: Date.parse("2026-12-03T00:00:00.000Z"), spends: [], spentOld: 0, tok: [[hMain, 800, 100, 200]], tokOld: { in: 0, out: 0, cache: 0 } },
    }));

    // 模拟 backfill-agy-usage.py 已补过 subSid step 1
    fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(home, ".cache", "ccapp-backfill-applied.json"), JSON.stringify({
      usage: { [subSid]: [1] },
      billing: { [subSid]: [1] },
    }));

    // 主会话 ~/.claude/projects/<proj>/<mainSid>.jsonl 已记 step 1+2 合计 (800, 200, 100)
    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, `${mainSid}.jsonl`), [
      { type: "user", uuid: "u1", sessionId: mainSid, timestamp: tMain, message: { role: "user", content: "hi" } },
      { type: "assistant", uuid: "a1", sessionId: mainSid, timestamp: tMain, message: { id: "m1", role: "assistant", model: "gemini-4-hydrogen", usage: { input_tokens: 800, cache_read_input_tokens: 200, output_tokens: 100 }, content: [{ type: "text", text: "ok" }] } },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");

    // brain/<mainSid>: step 1+2 对应已记账，step 3 是中断漏步 (300, 50, 30)
    writeBrainTranscript(home, mainSid, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tMain, model: "gemini-4-hydrogen-high", input_tokens: 300, cache_read_tokens: 100, output_tokens: 40 },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: tMain, model: "gemini-4-hydrogen-high", input_tokens: 500, cache_read_tokens: 100, output_tokens: 60 },
      { type: "PLANNER_RESPONSE", step_index: 3, created_at: tMain, model: "gemini-4-hydrogen-high", input_tokens: 300, cache_read_tokens: 50, output_tokens: 30 },
    ]);
    // brain/<deletedOldSid>: 无 .jsonl，但在 usageSids 中 -> 绝不重复加
    writeBrainTranscript(home, deletedOldSid, [
      { type: "USER_INPUT", step_index: 0, created_at: tOld, content: "old" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tOld, model: "gemini-4-neon", input_tokens: 400, cache_read_tokens: 100, output_tokens: 50 },
    ]);
    // brain/<subSid>: step 1 已在 backfill-applied 中（不重复），step 2 是新漏步 (90, 10, 20)
    writeBrainTranscript(home, subSid, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tMain, content: `[Message] timestamp=${tMain} sender=${mainSid} content=sub` },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tMain, model: "gemini-3.8-flash", input_tokens: 100, cache_read_tokens: 0, output_tokens: 10 },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: tMain, model: "gemini-3.8-flash", input_tokens: 90, cache_read_tokens: 10, output_tokens: 20 },
    ]);
  }, `
    await A.scanAgyBrain();
    // 二次扫描应当 0 增量
    const r2 = await A.scanAgyBrain();
    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    console.log(JSON.stringify({ r2, u, b }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.r2.addedUsageSteps, 0);
  const qOld = String(Math.floor(Date.parse("2026-11-30T08:00:00.000Z") / 900e3));
  const qMain = String(Math.floor(Date.parse("2026-12-06T12:00:00.000Z") / 900e3));
  // 11-30 旧主会话完全保持原值，零翻倍
  assert.equal(j.u.quarters[qOld].i, 500);
  assert.equal(j.u.quarters[qOld].o, 50);
  // 12-06 主会话原 1100 + 中断 step 3 (350+30=380) + subSid step 2 (100+20=120) = 1600
  assert.equal(j.u.quarters[qMain].st[mainSid], 1100 + 380 + 120);
  assert.equal(j.u.quarters[qMain].i, 1000 + 350 + 100);
  assert.equal(j.u.quarters[qMain].o, 100 + 30 + 20);
  assert.equal(j.u.quarters[qMain].c, 200 + 50 + 10);
  assert.deepEqual(j.b.antigravity.tok[0].slice(1), [800 + 300 + 90, 100 + 30 + 20, 200 + 50 + 10]);
});

test("POST /api/usage/import: 保留 < until 历史桶 + 不重复加 >= cutoff 活轮 + main_debounce_lost 严格守卫 + clear(all)->import 不翻倍 BILL", () => {
  const oldDelSid = crypto.randomUUID();
  const liveSid = crypto.randomUUID();
  const debSid = crypto.randomUUID();
  const subOwnerSid = crypto.randomUUID();
  const subChildSid = crypto.randomUUID();

  const r = runScenario((home) => {
    const tOld = "2026-11-29T05:00:00.000Z";
    const tSince = Date.parse("2026-12-03T00:00:00.000Z");
    const tLive = "2026-12-05T10:00:00.000Z";
    const tDeb = "2026-12-05T11:00:00.000Z";
    const tSub = "2026-12-05T12:00:00.000Z";

    const qOld = String(Math.floor(Date.parse(tOld) / 900e3));
    const qLive = String(Math.floor(Date.parse(tLive) / 900e3));
    const qDeb = String(Math.floor(Date.parse(tDeb) / 900e3));
    const qSub = String(Math.floor(Date.parse(tSub) / 900e3));

    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2,
      since: tSince,
      imported: null,
      off: false,
      hours: {},
      quarters: {
        // 11-29 已删旧主会话（< until）：import 后必须完好保留
        [qOld]: { m: 3, t: 3, tl: 2, i: 777, o: 88, c: 111, s: [oldDelSid], md: { "gemini-4-neon": 3 }, mt: { "gemini-4-neon": 865 }, st: { [oldDelSid]: 865 }, x: 1 },
        // >= cutoff 的 live 轮已入账 500
        [qLive]: { m: 1, t: 1, tl: 0, i: 450, o: 50, c: 50, s: [liveSid], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 500 }, st: { [liveSid]: 500 } },
        // debSid: 第 1 轮已入账 200，第 2 轮 300 因防抖丢盘未入 USAGE（但已入 BILL）
        [qDeb]: { m: 2, t: 2, tl: 0, i: 180, o: 20, c: 0, s: [debSid], md: { "gemini-4-neon": 2 }, mt: { "gemini-4-neon": 200 }, st: { [debSid]: 200 } },
        // subOwnerSid: 主轮已记 100（且有子代理），不得误触发 main_debounce_lost
        [qSub]: { m: 1, t: 1, tl: 0, i: 90, o: 10, c: 0, s: [subOwnerSid], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 100 }, st: { [subOwnerSid]: 100 } },
      },
    }));

    const hLive = Math.floor(Date.parse(tLive) / 3600e3) * 3600e3;
    const hDeb = Math.floor(Date.parse(tDeb) / 3600e3) * 3600e3;
    const hSub = Math.floor(Date.parse(tSub) / 3600e3) * 3600e3;
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: {
        since: tSince,
        spends: [],
        spentOld: 0,
        tok: [
          [hLive, 400, 50, 50],
          [hDeb, 180 + 250, 20 + 50, 0], // debSid 两轮都已落盘到 billing
          [hSub, 90, 10, 0],
        ],
        tokOld: { in: 0, out: 0, cache: 0 },
      },
    }));

    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    // liveSid >= cutoff：有 1 条 acp- assistant
    fs.writeFileSync(path.join(pdir, `${liveSid}.jsonl`), [
      { type: "user", uuid: "lu1", sessionId: liveSid, timestamp: tLive, message: { role: "user", content: "live q" } },
      { type: "assistant", uuid: "la1", sessionId: liveSid, timestamp: tLive, message: { id: "acp-1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 400, cache_read_input_tokens: 50, output_tokens: 50 }, content: [{ type: "text", text: "live a" }] } },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    writeBrainTranscript(home, liveSid, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tLive, model: "gemini-4-neon-high", input_tokens: 400, cache_read_tokens: 50, output_tokens: 50 },
    ]);

    // debSid >= cutoff：第 1 轮 180+20=200，第 2 轮 250+50=300（>30s 前）
    fs.writeFileSync(path.join(pdir, `${debSid}.jsonl`), [
      { type: "assistant", uuid: "da1", sessionId: debSid, timestamp: tDeb, message: { id: "acp-d1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 180, cache_read_input_tokens: 0, output_tokens: 20 }, content: [{ type: "text", text: "1" }] } },
      { type: "assistant", uuid: "da2", sessionId: debSid, timestamp: tDeb, message: { id: "acp-d2", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 250, cache_read_input_tokens: 0, output_tokens: 50 }, content: [{ type: "text", text: "2" }] } },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    writeBrainTranscript(home, debSid, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tDeb, model: "gemini-4-neon", input_tokens: 180, cache_read_tokens: 0, output_tokens: 20 },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: tDeb, model: "gemini-4-neon", input_tokens: 250, cache_read_tokens: 0, output_tokens: 50 },
    ]);

    // subOwnerSid + subChildSid
    fs.writeFileSync(path.join(pdir, `${subOwnerSid}.jsonl`), [
      { type: "assistant", uuid: "sa1", sessionId: subOwnerSid, timestamp: tSub, message: { id: "acp-s1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 90, cache_read_input_tokens: 0, output_tokens: 10 }, content: [{ type: "text", text: "1" }] } },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    writeBrainTranscript(home, subOwnerSid, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tSub, model: "gemini-4-neon", input_tokens: 90, cache_read_tokens: 0, output_tokens: 10 },
    ]);
    writeBrainTranscript(home, subChildSid, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: tSub, content: `[Message] timestamp=${tSub} sender=${subOwnerSid} content=sub` },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tSub, model: "gemini-3.8-flash", input_tokens: 600, cache_read_tokens: 100, output_tokens: 50 },
    ]);
  }, `
    const imp1 = await api("/import", {});
    const imp2 = await api("/import", {});
    const afterImp = readJson("ccapp-usage.json");
    const billAfterImp = readJson("ccapp-billing.json");

    // 清空统计（all: true），再调 scanAgyBrain 不得倒灌旧记录，随后点 import 恢复 usage 且不翻倍 billing
    await api("/clear", { all: true });
    await A.scanAgyBrain();
    const duringClear = readJson("ccapp-usage.json");
    const impAfterClear = await api("/import", {});
    const afterReimport = readJson("ccapp-usage.json");
    const billAfterReimport = readJson("ccapp-billing.json");

    console.log(JSON.stringify({
      imp1, imp2, afterImp, billAfterImp, duringClear, impAfterClear, afterReimport, billAfterReimport,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);

  const qOld = String(Math.floor(Date.parse("2026-11-29T05:00:00.000Z") / 900e3));
  const qLive = String(Math.floor(Date.parse("2026-12-05T10:00:00.000Z") / 900e3));
  const qDeb = String(Math.floor(Date.parse("2026-12-05T11:00:00.000Z") / 900e3));
  const qSub = String(Math.floor(Date.parse("2026-12-05T12:00:00.000Z") / 900e3));

  assert.equal(j.afterImp.quarters[qOld].i, 777, "11-29 已删旧主会话必须完好保留");
  assert.equal(j.afterImp.quarters[qLive].m, 1, ">= cutoff 活轮不得重复加 m");
  assert.equal(j.afterImp.quarters[qLive].i, 450, ">= cutoff 活轮不得重复加 i");
  // debSid 应补回 250+50=300 到 usage（total st=500），但 BILL 不得重复加！
  assert.equal(j.afterImp.quarters[qDeb].st[debSid], 500);
  // subOwnerSid 应补入 subChildSid 的 750 到 st[subOwnerSid] (100+750=850)
  assert.equal(j.afterImp.quarters[qSub].st[subOwnerSid], 850);
  // 二次 import 零增量
  assert.equal(j.imp2.data.brain.addedUsageSteps, 0);
  assert.equal(j.imp2.data.brain.addedBillSteps, 0);

  // clear(all) 后扫描不倒灌
  assert.deepEqual(j.duringClear.quarters, {});

  // clear(all) -> import 恢复 USAGE（liveSid + debSid + subOwnerSid + subChildSid），但 BILL 保持完全不变（不翻倍）
  assert.equal(j.afterReimport.quarters[qLive].st[liveSid], 500);
  assert.equal(j.afterReimport.quarters[qDeb].st[debSid], 500);
  assert.equal(j.afterReimport.quarters[qSub].st[subOwnerSid], 850);
  assert.deepEqual(j.billAfterReimport.antigravity.tok, j.billAfterImp.antigravity.tok, "clear(all)->import 绝不重复累加 BILL");
});

test("R4: usageSave 500ms 防抖（非同步写，1 秒内自动落盘）", () => {
  const r = runScenario(null, `
    const ts = Date.now(), q = Math.floor(ts / 900e3);
    const before = fs.existsSync(path.join(CFG.home, "ccapp-usage.json")) ? readJson("ccapp-usage.json") : null;
    const m0 = before?.quarters?.[q]?.m || 0;
    U.usageAdd({ m: 1 }, "r4-sid", "gemini-4-neon", ts);
    const syncRead = readJson("ccapp-usage.json");
    const syncM = syncRead?.quarters?.[q]?.m || 0;
    await new Promise((ok) => setTimeout(ok, 750));
    const after = readJson("ccapp-usage.json");
    console.log(JSON.stringify({ m0, syncM, afterM: after?.quarters?.[q]?.m || 0 }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.syncM, j.m0, "必须保持异步防抖语义（非同步写）");
  assert.equal(j.afterM, j.m0 + 1, "500ms 防抖后应已自动落盘");
});

test("scanAgyBrainConv + scheduleAgyBrainFollowup + 子代理屏蔽 main_debounce_lost + 崩溃安全顺序守卫", () => {
  const cid = crypto.randomUUID();
  const rootSid = crypto.randomUUID();
  const otherCid = crypto.randomUUID();
  const subOwner = crypto.randomUUID();
  const subChild = crypto.randomUUID();

  const r = runScenario((home) => {
    const t = "2026-12-08T15:00:00.000Z";
    const t2 = "2026-12-08T16:00:00.000Z";
    const q2 = String(Math.floor(Date.parse(t2) / 900e3));
    const h2 = Math.floor(Date.parse(t2) / 3600e3) * 3600e3;

    // 预置已引导状态，测试 importBrainHistory 路径下 subOwner 有子代理时绝不误触发 main_debounce_lost
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2, since: Date.parse("2026-12-03T00:00:00.000Z"), imported: null, off: false, hours: {},
      quarters: {
        [q2]: { m: 1, t: 1, tl: 0, i: 90, o: 10, c: 0, s: [subOwner], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 100 }, st: { [subOwner]: 100 } },
      },
    }));
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: { since: Date.parse("2026-12-03T00:00:00.000Z"), spends: [], spentOld: 0, tok: [[h2, 90, 10, 0]], tokOld: { in: 0, out: 0, cache: 0 } },
    }));
    fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(home, ".cache", "ccapp-agy-usage-state.json"), JSON.stringify({
      v: 1, bootstrapped: true, clearedAt: 0, convs: {}, claudeTurns: {},
    }));

    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    // subOwner jsonl 合计 400 (100+300)，usage 仅 100，若无子代理守卫会误触发 main_debounce_lost
    fs.writeFileSync(path.join(pdir, `${subOwner}.jsonl`), [
      { type: "assistant", uuid: "u1", sessionId: subOwner, timestamp: t2, message: { id: "m1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 90, cache_read_input_tokens: 0, output_tokens: 10 }, content: [] } },
      { type: "assistant", uuid: "u2", sessionId: subOwner, timestamp: t2, message: { id: "m2", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 250, cache_read_input_tokens: 0, output_tokens: 50 }, content: [] } },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    writeBrainTranscript(home, subOwner, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t2, model: "gemini-4-neon", input_tokens: 90, cache_read_tokens: 0, output_tokens: 10 },
      { type: "PLANNER_RESPONSE", step_index: 2, created_at: t2, model: "gemini-4-neon", input_tokens: 250, cache_read_tokens: 0, output_tokens: 50 },
    ]);
    writeBrainTranscript(home, subChild, [
      { type: "SYSTEM_MESSAGE", step_index: 0, created_at: t2, content: `[Message] timestamp=${t2} sender=${subOwner} content=sub` },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t2, model: "gemini-3.8-flash", input_tokens: 50, cache_read_tokens: 0, output_tokens: 10 },
    ]);
  }, `
    await api("/import", {});
    const uAfterImp = readJson("ccapp-usage.json");
    const q2 = String(Math.floor(Date.parse("2026-12-08T16:00:00.000Z") / 900e3));

    const writeConv = (id, lines) => {
      const d = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", id, ".system_generated", "logs");
      fs.mkdirSync(d, { recursive: true });
      fs.writeFileSync(path.join(d, "transcript.jsonl"), lines.map((x) => JSON.stringify(x)).join("\\n") + "\\n");
    };
    const t = "2026-12-08T15:00:00.000Z";
    writeConv(${JSON.stringify(cid)}, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 120, cache_read_tokens: 30, output_tokens: 25 },
    ]);
    writeConv(${JSON.stringify(otherCid)}, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon", input_tokens: 999, cache_read_tokens: 0, output_tokens: 1 },
    ]);

    // focus scan single conv with custom providerId + rootSid
    await A.scanAgyBrainConv(${JSON.stringify(cid)}, { rootSid: ${JSON.stringify(rootSid)}, providerId: "antigravity-enterprise" });
    const sMid = readJson(".cache/ccapp-agy-usage-state.json");
    const otherWasScanned = !!sMid.convs[${JSON.stringify(otherCid)}];

    // scheduleAgyBrainFollowup 350ms 复扫
    const tp = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", ${JSON.stringify(cid)}, ".system_generated", "logs", "transcript.jsonl");
    fs.appendFileSync(tp, JSON.stringify({
      type: "PLANNER_RESPONSE", step_index: 2, created_at: "2026-12-08T15:01:00.000Z",
      model: "gemini-4-neon-high", input_tokens: 80, cache_read_tokens: 20, output_tokens: 15,
    }) + "\\n");
    A.scheduleAgyBrainFollowup([${JSON.stringify(cid)}], { activeProviderMap: { [${JSON.stringify(cid)}]: "antigravity-enterprise", [${JSON.stringify(rootSid)}]: "antigravity-enterprise" } });
    await new Promise((ok) => setTimeout(ok, 550));

    const uFinal = readJson("ccapp-usage.json");
    const bFinal = readJson("ccapp-billing.json");
    console.log(JSON.stringify({
      subOwnerStAfterImp: uAfterImp.quarters[q2].st[${JSON.stringify(subOwner)}],
      otherWasScanned,
      q1: uFinal.quarters[String(Math.floor(Date.parse("2026-12-08T15:00:00.000Z") / 900e3))],
      entBill: bFinal["antigravity-enterprise"]?.tok,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  // subOwner 不得触发 main_debounce_lost（原本 100 + subChild 60 = 160，不含未对齐的 300）
  assert.equal(j.subOwnerStAfterImp, 160);
  assert.equal(j.otherWasScanned, false, "scanAgyBrainConv 只应扫描目标会话");
  assert.equal(j.q1.st[rootSid], 175 + 115, "focus 扫描 + 350ms followup 复扫应全部归因到 rootSid");
  assert.deepEqual(j.entBill[0].slice(1), [200, 40, 50]); // uncached=120+80=200, out=25+15=40, cache=30+20=50
});

test("R1+R7 跨模块: usageImport() + noteTokenDelta -> GET /api/billing 返回完整 tok/tokOld 契约", () => {
  const cid = crypto.randomUUID();
  const r = runScenario((home) => {
    const now = Date.now();
    const tToday = new Date(now - 30 * 60e3).toISOString();
    const tOld = new Date(now - 95 * 86400e3).toISOString();
    writeBrainTranscript(home, cid, [
      { type: "PLANNER_RESPONSE", step_index: 0, created_at: tOld, model: "gemini-4-neon-high", input_tokens: 1000, cache_read_tokens: 200, output_tokens: 80 },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tToday, model: "gemini-4-hydrogen-tiered-high", input_tokens: 600, cache_read_tokens: 150, output_tokens: 50 },
    ]);
  }, `
    await api("/import", {});
    const req = Object.assign(Readable.from([]), { method: "GET" });
    const url = new URL("/api/billing?id=antigravity", "http://localhost");
    let code = 0, body = null;
    await P.routeProviders(req, {
      writeHead(c) { code = c; },
      end(s) { body = JSON.parse(String(s || "{}")); },
    }, url, url.pathname);
    console.log(JSON.stringify({ code, body }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.code, 200);
  assert.equal(j.body.id, "antigravity");
  assert.equal(j.body.kind, "none");
  assert.equal(typeof j.body.since, "number");
  assert.ok(Array.isArray(j.body.tok) && j.body.tok.length === 1);
  assert.deepEqual(j.body.tok[0].slice(1), [600, 50, 150]);
  assert.deepEqual(j.body.tokOld, { in: 1000, out: 80, cache: 200 });
});

test("BUG1 回归: ensureBootstrapped 之前执行 clear(all) 再 import，BILL 绝不翻倍", () => {
  const m1Sid = crypto.randomUUID();
  const delSid = crypto.randomUUID();
  const r = runScenario((home) => {
    const t = "2026-12-07T10:00:00.000Z";
    const tDel = "2026-11-30T10:00:00.000Z";
    const q = String(Math.floor(Date.parse(t) / 900e3));
    const qDel = String(Math.floor(Date.parse(tDel) / 900e3));
    const h = Math.floor(Date.parse(t) / 3600e3) * 3600e3;

    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2, since: Date.parse("2026-12-03T00:00:00.000Z"), imported: Date.parse("2026-12-04T00:00:00.000Z"), off: false, hours: {},
      quarters: {
        [qDel]: { m: 1, t: 1, tl: 0, i: 300, o: 50, c: 0, s: [delSid], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 350 }, st: { [delSid]: 350 }, x: 1 },
        [q]: { m: 1, t: 1, tl: 0, i: 1000, o: 200, c: 300, s: [m1Sid], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 1200 }, st: { [m1Sid]: 1200 } },
      },
    }));
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: {
        since: Date.parse("2026-12-03T00:00:00.000Z"),
        spends: [],
        spentOld: 0,
        tok: [[h, 700, 200, 300]],
        tokOld: { in: 300, out: 50, cache: 0 },
      },
    }));

    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, `${m1Sid}.jsonl`), JSON.stringify({
      type: "assistant", uuid: "a1", sessionId: m1Sid, timestamp: t,
      message: { id: "m1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 700, cache_read_input_tokens: 300, output_tokens: 200 }, content: [] },
    }) + "\n");
    writeBrainTranscript(home, m1Sid, [
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 700, cache_read_tokens: 300, output_tokens: 200 },
    ]);
    writeBrainTranscript(home, delSid, [
      { type: "USER_INPUT", step_index: 0, created_at: tDel, content: "old" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tDel, model: "gemini-4-neon", input_tokens: 300, cache_read_tokens: 0, output_tokens: 50 },
    ]);
  }, `
    await api("/clear", { all: true });
    await api("/import", {});
    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    console.log(JSON.stringify({ u, b }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  const q = String(Math.floor(Date.parse("2026-12-07T10:00:00.000Z") / 900e3));
  const qDel = String(Math.floor(Date.parse("2026-11-30T10:00:00.000Z") / 900e3));
  assert.equal(j.u.quarters[q].st[m1Sid], 1200, "USAGE 应恢复 m1Sid 1200 tokens");
  assert.equal(j.u.quarters[qDel].st[delSid], 350, "USAGE 应恢复 delSid 350 tokens");
  assert.deepEqual(j.b.antigravity.tok, [[Math.floor(Date.parse("2026-12-07T10:00:00.000Z") / 3600e3) * 3600e3, 700, 200, 300]], "BILL tok 绝不能翻倍");
  assert.deepEqual(j.b.antigravity.tokOld, { in: 300, out: 50, cache: 0 }, "BILL tokOld 绝不能翻倍");
});

test("BUG2 回归: ensureBootstrapped 后对未导入的 since 前多轮 hasClaude 会话执行 import，m/t/tl 与 token 完整入账", () => {
  const liveSid = crypto.randomUUID();
  const oldSid = crypto.randomUUID();
  const r = runScenario((home) => {
    const tSince = Date.parse("2026-12-05T00:00:00.000Z");
    const tOld = "2026-12-03T10:00:00.000Z";
    const tLive = "2026-12-06T10:00:00.000Z";
    const qLive = String(Math.floor(Date.parse(tLive) / 900e3));
    const hLive = Math.floor(Date.parse(tLive) / 3600e3) * 3600e3;

    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2, since: tSince, imported: null, off: false, hours: {},
      quarters: {
        [qLive]: { m: 1, t: 1, tl: 0, i: 100, o: 50, c: 0, s: [liveSid], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 150 }, st: { [liveSid]: 150 } },
      },
    }));
    fs.writeFileSync(path.join(home, "ccapp-billing.json"), JSON.stringify({
      antigravity: { since: tSince, spends: [], spentOld: 0, tok: [[hLive, 100, 50, 0]], tokOld: { in: 0, out: 0, cache: 0 } },
    }));

    const pdir = path.join(home, ".claude", "projects", "-ws");
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, `${oldSid}.jsonl`), [
      { type: "user", uuid: "ou1", sessionId: oldSid, timestamp: tOld, message: { role: "user", content: "q1" } },
      { type: "assistant", uuid: "oa1", sessionId: oldSid, timestamp: tOld, message: { id: "om1", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 100, cache_read_input_tokens: 0, output_tokens: 20 }, content: [] } },
      { type: "user", uuid: "ou2", sessionId: oldSid, timestamp: tOld, message: { role: "user", content: "q2" } },
      { type: "assistant", uuid: "oa2", sessionId: oldSid, timestamp: tOld, message: { id: "om2", role: "assistant", model: "gemini-4-neon", usage: { input_tokens: 200, cache_read_input_tokens: 0, output_tokens: 40 }, content: [] } },
    ].map((x) => JSON.stringify(x)).join("\n") + "\n");
    writeBrainTranscript(home, oldSid, [
      { type: "USER_INPUT", step_index: 0, created_at: tOld, content: "q1" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: tOld, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 0, output_tokens: 20 },
      { type: "USER_INPUT", step_index: 2, created_at: tOld, content: "q2" },
      { type: "PLANNER_RESPONSE", step_index: 3, created_at: tOld, model: "gemini-4-neon-high", input_tokens: 200, cache_read_tokens: 0, output_tokens: 40 },
    ]);
  }, `
    await A.ensureBootstrapped();
    await api("/import", {});
    await api("/import", {});
    const u = readJson("ccapp-usage.json");
    const b = readJson("ccapp-billing.json");
    console.log(JSON.stringify({ u, b }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  const qOld = String(Math.floor(Date.parse("2026-12-03T10:00:00.000Z") / 900e3));
  const hOld = Math.floor(Date.parse("2026-12-03T10:00:00.000Z") / 3600e3) * 3600e3;
  assert.equal(j.u.quarters[qOld].m, 2);
  assert.equal(j.u.quarters[qOld].t, 2);
  assert.equal(j.u.quarters[qOld].st[oldSid], 360, "oldSid 两轮 360 tokens 必须完整入账（不得丢成 0）");
  assert.equal(j.u.quarters[qOld].i, 300);
  assert.equal(j.u.quarters[qOld].o, 60);
  const rowOld = j.b.antigravity.tok.find((x) => x[0] === hOld);
  assert.deepEqual(rowOld, [hOld, 300, 60, 0], "BILL 也必须补齐 oldSid 的 360 tokens");
});

test("R-29: capacityBlocked 触发时 POST /api/usage/import 返回 ok=false 并保留先前 imported 时间戳", () => {
  const cid = crypto.randomUUID();
  const prevImported = Date.parse("2026-12-04T00:00:00.000Z");
  const r = runScenario((home) => {
    const t = "2026-12-08T10:00:00.000Z";
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2,
      since: Date.parse("2026-12-03T00:00:00.000Z"),
      imported: prevImported,
      off: false,
      hours: {},
      quarters: {},
    }));
    fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(home, ".cache", "ccapp-agy-usage-state.json"), JSON.stringify({
      v: 1, bootstrapped: true, clearedAt: 0, convs: {}, claudeTurns: {},
    }));
    writeBrainTranscript(home, cid, [
      { type: "USER_INPUT", step_index: 0, created_at: t, content: "hi" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 0, output_tokens: 20 },
    ]);
  }, `
    // 通过超过 16MiB 上限的 state 触发真实 stateCapacityBlocked（禁止静默回 ok: true）
    const st = A.getAgyUsageState();
    st.convs["cap-overflow"] = {
      offset: 0, clearedOffset: 0, size: 0, mtimeMs: 0, firstTs: 0, firstType: null,
      hasUser: false, parentConv: null, envelopeParent: null, refs: [],
      lastModel: "X".repeat(17 << 20), providerId: "", upstreamModel: "",
      maxStep: -1, extraSteps: [], extraStepKeys: [],
      maxBillStep: -1, extraBillSteps: [], extraBillKeys: [],
    };
    const imp1 = await api("/import", {});
    const memImported1 = U.USAGE.imported;
    const diskImported1 = readJson("ccapp-usage.json").imported;
    // 再次调用应持续被 stateCapacityBlocked 拦下，不更新 imported
    const imp2 = await api("/import", {});
    const memImported2 = U.USAGE.imported;
    const diskImported2 = readJson("ccapp-usage.json").imported;
    console.log(JSON.stringify({ imp1, imp2, memImported1, diskImported1, memImported2, diskImported2 }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.imp1.status, 500, "capacityBlocked 必须返回 500");
  assert.equal(j.imp1.data.ok, false, "capacityBlocked 必须返回 ok: false");
  assert.equal(j.imp1.data.error, "capacity_blocked");
  assert.equal(j.imp1.data.capacityBlocked, true);
  assert.ok(j.imp1.data.message, "失败响应应包含可读 message");
  assert.equal(j.memImported1, prevImported, "失败时内存 USAGE.imported 必须保留原值");
  assert.equal(j.diskImported1, prevImported, "失败时磁盘 USAGE.imported 必须保留原值");
  assert.equal(j.imp2.status, 500);
  assert.equal(j.imp2.data.ok, false);
  assert.equal(j.imp2.data.error, "capacity_blocked");
  assert.equal(j.memImported2, prevImported);
  assert.equal(j.diskImported2, prevImported);
});

test("R-29: commitFailed 在 journal / usage / bill / state 任一阶段与 bootstrap 失败时返回 ok=false、phase 且保留先前 imported", () => {
  const prevImported = Date.parse("2026-12-04T00:00:00.000Z");
  const targets = {
    journal: "ccapp-agy-usage-journal.json",
    usage: "ccapp-usage.json",
    bill: "ccapp-billing.json",
    state: "ccapp-agy-usage-state.json",
  };
  for (const [phase, fileName] of Object.entries(targets)) {
    const cid = crypto.randomUUID();
    const r = runScenario((home) => {
      const t = "2026-12-08T10:00:00.000Z";
      fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
        v: 2,
        since: Date.parse("2026-12-03T00:00:00.000Z"),
        imported: prevImported,
        off: false,
        hours: {},
        quarters: {},
      }));
      fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
      fs.writeFileSync(path.join(home, ".cache", "ccapp-agy-usage-state.json"), JSON.stringify({
        v: 1, bootstrapped: true, clearedAt: 0, convs: {}, claudeTurns: {},
      }));
      writeBrainTranscript(home, cid, [
        { type: "USER_INPUT", step_index: 0, created_at: t, content: "hi" },
        { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 200, cache_read_tokens: 50, output_tokens: 40 },
      ]);
    }, `
      const origRename = fs.renameSync;
      fs.renameSync = (src, dst) => {
        if (path.basename(String(dst)) === ${JSON.stringify(fileName)}) {
          const e = new Error("simulated write failure at " + ${JSON.stringify(phase)});
          e.code = "EIO";
          throw e;
        }
        return origRename(src, dst);
      };
      let res;
      try {
        res = await api("/import", {});
      } finally {
        fs.renameSync = origRename;
      }
      const diskU = readJson("ccapp-usage.json");
      console.log(JSON.stringify({ res, memImported: U.USAGE.imported, diskImported: diskU.imported }));
    `);
    assert.equal(r.rc, 0, `phase=${phase}: ${r.err}`);
    const j = JSON.parse(r.out);
    assert.equal(j.res.status, 500, `phase=${phase} 必须返回 500`);
    assert.equal(j.res.data.ok, false, `phase=${phase} 必须返回 ok: false`);
    assert.equal(j.res.data.error, "commit_failed", `phase=${phase} error 应为 commit_failed`);
    assert.equal(j.res.data.phase, phase, `phase=${phase} 必须上报精确 phase`);
    assert.equal(j.memImported, prevImported, `phase=${phase} 失败不得改写内存 USAGE.imported`);
    assert.equal(j.diskImported, prevImported, `phase=${phase} 失败不得改写磁盘 USAGE.imported`);
  }

  // bootstrap 失败（尚未 bootstrapped 且已有账本，状态落盘失败）：绝不能静默继续进入补算
  const cidBoot = crypto.randomUUID();
  const rBoot = runScenario((home) => {
    const t = "2026-12-08T10:00:00.000Z";
    const q = String(Math.floor(Date.parse(t) / 900e3));
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2,
      since: Date.parse("2026-12-03T00:00:00.000Z"),
      imported: prevImported,
      off: false,
      hours: {},
      quarters: {
        [q]: { m: 1, t: 1, tl: 0, i: 100, o: 20, c: 0, s: [cidBoot], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 120 }, st: { [cidBoot]: 120 } },
      },
    }));
    writeBrainTranscript(home, cidBoot, [
      { type: "USER_INPUT", step_index: 0, created_at: t, content: "hi" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 100, cache_read_tokens: 0, output_tokens: 20 },
    ]);
  }, `
    const origRename = fs.renameSync;
    fs.renameSync = (src, dst) => {
      if (path.basename(String(dst)) === "ccapp-agy-usage-state.json") {
        const e = new Error("bootstrap state fail");
        e.code = "EIO";
        throw e;
      }
      return origRename(src, dst);
    };
    let bootOk, impRes;
    try {
      bootOk = await A.ensureBootstrapped();
      impRes = await api("/import", {});
    } finally {
      fs.renameSync = origRename;
    }
    const diskU = readJson("ccapp-usage.json");
    console.log(JSON.stringify({ bootOk, impRes, memImported: U.USAGE.imported, diskImported: diskU.imported, bootstrapped: A.getAgyUsageState().bootstrapped }));
  `);
  assert.equal(rBoot.rc, 0, rBoot.err);
  const jb = JSON.parse(rBoot.out);
  assert.equal(jb.bootOk, false, "bootstrap 写 state 失败时 ensureBootstrapped 必须返回 false");
  assert.equal(jb.bootstrapped, false, "bootstrap 写 state 失败后不得残留 bootstrapped=true");
  assert.equal(jb.impRes.status, 500);
  assert.equal(jb.impRes.data.ok, false);
  assert.equal(jb.impRes.data.phase, "state");
  assert.equal(jb.memImported, prevImported);
  assert.equal(jb.diskImported, prevImported);
});

test("R-29: 最终 imported 标记落盘失败返回 ok=false 且不标完成，同进程重试收敛零双算", () => {
  const cid = crypto.randomUUID();
  const prevImported = Date.parse("2026-12-04T00:00:00.000Z");
  const r = runScenario((home) => {
    const t = "2026-12-08T10:00:00.000Z";
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2,
      since: Date.parse("2026-12-03T00:00:00.000Z"),
      imported: prevImported,
      off: false,
      hours: {},
      quarters: {},
    }));
    fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(home, ".cache", "ccapp-agy-usage-state.json"), JSON.stringify({
      v: 1, bootstrapped: true, clearedAt: 0, convs: {}, claudeTurns: {},
    }));
    writeBrainTranscript(home, cid, [
      { type: "USER_INPUT", step_index: 0, created_at: t, content: "hi" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 300, cache_read_tokens: 100, output_tokens: 50 },
    ]);
  }, `
    const origRename = fs.renameSync;
    let usageWrites = 0;
    fs.renameSync = (src, dst) => {
      if (path.basename(String(dst)) === "ccapp-usage.json") {
        usageWrites++;
        // 第 1 次写盘是 brain commit batch，放行；第 2 次是最终 USAGE.imported 落盘，模拟失败
        if (usageWrites >= 2) {
          const e = new Error("imported marker write failed");
          e.code = "ENOSPC";
          throw e;
        }
      }
      return origRename(src, dst);
    };
    let failRes;
    try {
      failRes = await api("/import", {});
    } finally {
      fs.renameSync = origRename;
    }
    const afterFailMemImported = U.USAGE.imported;
    const afterFailDisk = readJson("ccapp-usage.json");

    // 磁盘恢复后同进程重试：仅补写 imported 标记，不得重复累加任何 token
    const okRes = await api("/import", {});
    const afterOkDisk = readJson("ccapp-usage.json");
    const afterOkBill = readJson("ccapp-billing.json");
    console.log(JSON.stringify({
      usageWrites, failRes, afterFailMemImported, afterFailDisk, okRes, afterOkDisk, afterOkBill,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  const q = String(Math.floor(Date.parse("2026-12-08T10:00:00.000Z") / 900e3));
  assert.equal(j.failRes.status, 500, "imported 标记落盘失败必须返回 500");
  assert.equal(j.failRes.data.ok, false, "imported 标记落盘失败必须返回 ok: false");
  assert.equal(j.failRes.data.error, "write_failed");
  assert.equal(j.failRes.data.phase, "imported");
  assert.equal(j.afterFailMemImported, prevImported, "失败后内存 imported 必须回退到原值");
  assert.equal(j.afterFailDisk.imported, prevImported, "失败后磁盘 imported 必须保留原值");
  assert.equal(j.afterFailDisk.quarters[q].i, 400, "红线#4：已提交的 USAGE 账本增量绝不全局回滚");

  assert.equal(j.okRes.status, 200);
  assert.equal(j.okRes.data.ok, true);
  assert.equal(j.okRes.data.brain.addedUsageSteps, 0, "重试时已入账步骤不得重复计");
  assert.equal(j.okRes.data.brain.addedBillSteps, 0);
  assert.ok(j.afterOkDisk.imported > prevImported, "重试成功后应更新 imported 完成时间戳");
  assert.equal(j.afterOkDisk.quarters[q].i, 400);
  assert.equal(j.afterOkDisk.quarters[q].o, 50);
  assert.equal(j.afterOkDisk.quarters[q].c, 100);
  assert.deepEqual(j.afterOkBill.antigravity.tok[0].slice(1), [300, 50, 100]);
});

test("R-29: clear(all) 竞态中止补算返回 ok=false 与 aborted=true 且绝不覆盖清空后状态", () => {
  const cid = crypto.randomUUID();
  const r = runScenario((home) => {
    const t = "2026-12-08T10:00:00.000Z";
    const q = String(Math.floor(Date.parse(t) / 900e3));
    fs.writeFileSync(path.join(home, "ccapp-usage.json"), JSON.stringify({
      v: 2,
      since: Date.parse("2026-12-03T00:00:00.000Z"),
      imported: null,
      off: false,
      hours: {},
      quarters: {
        [q]: { m: 1, t: 1, tl: 0, i: 100, o: 20, c: 0, s: [cid], md: { "gemini-4-neon": 1 }, mt: { "gemini-4-neon": 120 }, st: { [cid]: 120 } },
      },
    }));
    fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(home, ".cache", "ccapp-agy-usage-state.json"), JSON.stringify({
      v: 1, bootstrapped: true, clearedAt: 0, convs: {}, claudeTurns: {},
    }));
    writeBrainTranscript(home, cid, [
      { type: "USER_INPUT", step_index: 0, created_at: t, content: "hi" },
      { type: "PLANNER_RESPONSE", step_index: 1, created_at: t, model: "gemini-4-neon-high", input_tokens: 500, cache_read_tokens: 100, output_tokens: 80 },
    ]);
  }, `
    const origOpen = fs.promises.open;
    let clearPromise = null;
    fs.promises.open = async (p, ...rest) => {
      const fh = await origOpen(p, ...rest);
      if (!clearPromise && String(p).endsWith("transcript.jsonl")) {
        clearPromise = api("/clear", { all: true });
      }
      return fh;
    };
    let impRes, clearRes;
    try {
      impRes = await api("/import", {});
      clearRes = await clearPromise;
    } finally {
      fs.promises.open = origOpen;
    }
    const diskU = readJson("ccapp-usage.json");
    const diskSt = readJson(".cache/ccapp-agy-usage-state.json");
    console.log(JSON.stringify({
      impRes,
      clearRes,
      memQuarters: U.USAGE.quarters,
      diskQuarters: diskU.quarters,
      clearedAt: diskSt.clearedAt,
    }));
  `);
  assert.equal(r.rc, 0, r.err);
  const j = JSON.parse(r.out);
  assert.equal(j.clearRes.status, 200);
  assert.equal(j.clearRes.data.ok, true);
  assert.equal(j.impRes.data.aborted, true, "清空竞态必须返回 aborted: true");
  assert.equal(j.impRes.data.ok, false, "清空竞态不得伪装成 ok: true 完成");
  assert.deepEqual(j.memQuarters, {}, "中止的补算不得把旧数据写回内存 USAGE");
  assert.deepEqual(j.diskQuarters, {}, "中止的补算不得把旧数据写回磁盘 USAGE");
  assert.ok(j.clearedAt > 0, "清空后的 clearedAt 标记必须保持完好");
});

test.after(() => {
  fs.rmSync(ROOT, { recursive: true, force: true });
});
