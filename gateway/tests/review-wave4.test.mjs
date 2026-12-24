import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG } from "../gw/config.mjs";
import { createRequire } from "node:module";
import { RUNS } from "../gw/runs.mjs";
import { runEmit } from "../gw/queue.mjs";
import { routeNative, _resetNativeForTest } from "../gw/native.mjs";
import { prepareMediaRefs, resolveMediaEntries } from "../gw/inlinemedia.mjs";
import { runAcpTurn } from "../gw/acp.mjs";
import { matchRecordedSteps, readClaudeJsonlSync } from "../gw/agy-usage.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const require = createRequire(import.meta.url);
const uiBlocks = require("../gw/ui-blocks.js");
const GW = path.join(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const ROOT = fs.mkdtempSync(path.join(process.env.CCAPP_WORKSPACE, "review-w4-"));
let seq = 0;

function makeMockReq(method, url, headers = {}) {
  return {
    method,
    url,
    headers,
    on() {},
    once() {},
  };
}

function makeMockRes() {
  const chunks = [];
  const listeners = new Map();
  return {
    statusCode: 0,
    headers: {},
    destroyed: false,
    writableEnded: false,
    socket: { setNoDelay() {} },
    writeHead(code, headers = {}) { this.statusCode = code; this.headers = headers; },
    write(chunk) { chunks.push(String(chunk)); return true; },
    end(chunk) {
      if (chunk) chunks.push(String(chunk));
      this.writableEnded = true;
      for (const fn of listeners.get("close") || []) fn();
    },
    destroy() {
      this.destroyed = true;
      for (const fn of listeners.get("close") || []) fn();
    },
    on(ev, fn) { (listeners.get(ev) || listeners.set(ev, []).get(ev)).push(fn); },
    once(ev, fn) { this.on(ev, fn); },
    raw() { return chunks.join(""); },
    json() { return JSON.parse(chunks.join("")); },
    sseFrames() {
      const frames = [];
      for (const part of chunks.join("").split("\n\n")) {
        let id = null, data = null;
        for (const line of part.split("\n")) {
          if (line.startsWith("id: ")) id = line.slice(4);
          else if (line.startsWith("data: ")) data = JSON.parse(line.slice(6));
        }
        if (data) frames.push({ id, ev: data });
      }
      return frames;
    },
  };
}

function writeBrainTranscript(home, convId, lines) {
  const dir = path.join(home, ".gemini", "antigravity-cli", "brain", convId, ".system_generated", "logs");
  fs.mkdirSync(dir, { recursive: true });
  const fp = path.join(dir, "transcript.jsonl");
  fs.writeFileSync(fp, lines.map((l) => (typeof l === "string" ? l : JSON.stringify(l))).join("\n") + "\n");
  return fp;
}

function runSubprocess(home, code) {
  const ws = path.join(home, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  const src = `
    const fs = (await import("node:fs")).default;
    const path = (await import("node:path")).default;
    const { CFG } = await import(${JSON.stringify(path.join(GW, "config.mjs"))});
    const P = await import(${JSON.stringify(path.join(GW, "providers.mjs"))});
    const U = await import(${JSON.stringify(path.join(GW, "usage.mjs"))});
    const A = await import(${JSON.stringify(path.join(GW, "agy-usage.mjs"))});
    (await import(${JSON.stringify(path.join(GW, "engine-agy-adapter.mjs"))})).bindAgyEnginePorts();
    const readJson = (f) => JSON.parse(fs.readFileSync(path.join(CFG.home, f), "utf8"));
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
  assert.equal(r.status, 0, `subprocess failed:\n${r.stderr}\n${r.stdout}`);
  return JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
}

// ── B5-02 & B5-04: ui-blocks.js 病理输入预算与流式 copyParts 上限 ──
test("B5-02/B5-04: ui-blocks.js 病理未闭合行内标记线性完成、超大表格/TeX 降级且 copyParts 有上限", () => {
  const t0 = Date.now();
  const pathological = "`a *b _c ~d $e ".repeat(2000);
  const blocks = uiBlocks.parseMarkdownBlocks(pathological, "m-path", "assistant", { mergeProse: true });
  assert.ok(Date.now() - t0 < 1500, "未闭合行内标记不得二次退化");
  assert.ok(blocks.length >= 1);

  const bigTex = "\\frac{".repeat(40) + "x" + "}".repeat(40);
  const mathBlocks = uiBlocks.parseMarkdownBlocks(`$$\n${bigTex}\n$$`, "m-tex", "assistant", {});
  assert.ok(mathBlocks.some((b) => b.type === "math"), "深嵌套 TeX 仍生成合法 math 块且不爆栈");

  const cols = Array.from({ length: 80 }, (_, i) => `c${i}`).join("|");
  const sep = Array.from({ length: 80 }, () => "---").join("|");
  const wideTable = `|${cols}|\n|${sep}|\n|${cols}|`;
  const tblBlocks = uiBlocks.parseMarkdownBlocks(wideTable, "m-tbl", "assistant", {});
  assert.equal(tblBlocks.some((b) => b.type === "table"), false, "超 64 列宽表格应降级为纯文本");

  const st = uiBlocks.createLiveTurnState("r-cap", "s-cap", 1, { mergeProse: true });
  for (let i = 0; i < 40; i++) {
    uiBlocks.reduceLiveEvent(st, { type: "delta", text: "a".repeat(2500) });
  }
  const footer = uiBlocks.reduceLiveEvent(st, { type: "run_end" }).flatMap((p) => p.blocks || []).find((b) => b.type === "msg_footer");
  assert.ok(footer && footer.copyText.length <= 60000, "流式 copyParts 应按 60k 字符上限封顶");
});

// ── B5-05/B5-06/B5-07: native.mjs 尾帧提交 id、缺失基线回落全量重放、非焦点事件不建 liveRuns ──
test("B5-05/B5-06/B5-07: native.mjs 多帧仅尾帧带 id，缺失基线自动回落 resume=false，非焦点只透传", async () => {
  _resetNativeForTest();
  const focusSid = "w4-focus-sess";
  const otherSid = "w4-other-sess";
  const runFocus = {
    id: "r_w4_focus", sessionId: focusSid, cwd: CFG.workspace, text: "首段问题",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  const runOther = {
    id: "r_w4_other", sessionId: otherSid, cwd: CFG.workspace, text: "别的会话",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(runFocus.id, runFocus);
  RUNS.set(runOther.id, runOther);
  let sse1 = null;
  let sse2 = null;
  try {
    runEmit(runFocus, { type: "run_start", text: "首段问题" });
    runEmit(runFocus, { type: "delta", text: "前半段正文" });

    // B5-06: 直接带一个没有对应 sessionSnap 的 since=BOOT.seq 续传 → 必须回落 resume=false 并重放前半段
    const rq = makeMockReq("GET", `/api/native/session/${focusSid}`);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${focusSid}`), `/api/native/session/${focusSid}`);
    const page = rs.json();
    // 故意用 seq - 1（不存在对应 sessionSnap）模拟中途断线重连
    const staleSince = `${page.busBoot}.${Math.max(0, page.busSeq - 1)}`;
    sse1 = makeMockRes();
    await routeNative(
      makeMockReq("GET", `/api/native/events?focus=${focusSid}&since=${encodeURIComponent(staleSince)}`),
      sse1,
      new URL(`http://127.0.0.1/api/native/events?focus=${focusSid}&since=${encodeURIComponent(staleSince)}`),
      "/api/native/events",
    );
    const f1 = sse1.sseFrames();
    const hello1 = f1.find((f) => f.ev.type === "hello");
    assert.equal(hello1?.ev.resume, false, "B5-06: 缺少译码基线时必须降级 resume=false 全量重放");

    // B5-05 & B5-07: 带合法 snapshot 建连，验证多帧只尾帧带 id 且非焦点 delta 不触发块翻译
    sse2 = makeMockRes();
    const okSince = `${page.busBoot}.${page.busSeq}`;
    await routeNative(
      makeMockReq("GET", `/api/native/events?focus=${focusSid}&since=${encodeURIComponent(okSince)}&skipRunId=${runFocus.id}`),
      sse2,
      new URL(`http://127.0.0.1/api/native/events?focus=${focusSid}&since=${encodeURIComponent(okSince)}&skipRunId=${runFocus.id}`),
      "/api/native/events",
    );
    const beforeLen = sse2.sseFrames().length;
    runEmit(runOther, { type: "run_start", text: "别的会话" });
    runEmit(runOther, { type: "delta", text: "不应翻译为块" });
    runEmit(runFocus, { type: "run_end" }); // 产生多帧（patch_blocks + run_end 透传）
    const added = sse2.sseFrames().slice(beforeLen);
    assert.equal(added.some((f) => f.ev.type === "patch_blocks" && f.ev.msgId?.includes(runOther.id)), false,
      "B5-07: 非焦点会话 delta 绝不翻译块");
    const focusRunEndIdx = added.findIndex((f) => f.ev.type === "run_end" && f.ev.runId === runFocus.id);
    assert.ok(focusRunEndIdx > 0, "run_end 应伴随前序 patch_blocks 尾块");
    assert.ok(added[focusRunEndIdx].id != null, "B5-05: 批次尾帧必须携带 id");
    assert.equal(added[focusRunEndIdx - 1].id, null, "B5-05: 同一批次的非尾帧不得提前提交 id");
  } finally {
    if (runFocus.pendTimer) clearTimeout(runFocus.pendTimer);
    if (runOther.pendTimer) clearTimeout(runOther.pendTimer);
    RUNS.delete(runFocus.id);
    RUNS.delete(runOther.id);
    sse1?.destroy();
    sse2?.destroy();
  }
});

// ── B6-03: 三文件提交日志在任意写盘间隙崩溃重启两次均零翻倍 ──
test("B6-03: 在 journal / usage / bill / state 任一间隙模拟崩溃后重启两次，账本与正常提交完全一致", () => {
  const cid = crypto.randomUUID();
  const lines = [
    { type: "USER_INPUT", created_at: "2026-12-08T10:00:00.000Z" },
    { type: "PLANNER_RESPONSE", step_index: 0, model: "gemini-4-hydrogen-tiered-high", input_tokens: 400, cache_read_tokens: 100, output_tokens: 80, created_at: "2026-12-08T10:00:02.000Z" },
    { type: "PLANNER_RESPONSE", step_index: 1, model: "gemini-4-hydrogen-tiered-high", input_tokens: 200, cache_read_tokens: 50, output_tokens: 40, created_at: "2026-12-08T10:00:05.000Z" },
  ];

  // 基线：正常一次提交
  const baseHome = path.join(ROOT, `b603-base-${++seq}`);
  writeBrainTranscript(baseHome, cid, lines);
  const baseline = runSubprocess(baseHome, `
    await A.scanAgyBrain();
    console.log(JSON.stringify({ u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json"), s: readJson(".cache/ccapp-agy-usage-state.json") }));
  `);

  for (const phase of ["journal", "usage", "bill", "state"]) {
    const h = path.join(ROOT, `b603-${phase}-${++seq}`);
    writeBrainTranscript(h, cid, lines);
    // 1. 模拟在 phase 写盘后立刻崩溃
    runSubprocess(h, `
      const r = await A.scanAgyBrain({ crashAfter: ${JSON.stringify(phase)} });
      console.log(JSON.stringify(r));
    `);
    // 2. 重启第 1 次（自动恢复 journal + 再次巡检）
    runSubprocess(h, `
      const r = await A.scanAgyBrain();
      console.log(JSON.stringify(r));
    `);
    // 3. 重启第 2 次（再次巡检确认零增量）
    const finalSnap = runSubprocess(h, `
      const r = await A.scanAgyBrain();
      console.log(JSON.stringify({ r, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json"), s: readJson(".cache/ccapp-agy-usage-state.json") }));
    `);
    assert.deepEqual(finalSnap.u.quarters, baseline.u.quarters, `crashAfter=${phase} 重启两次后 USAGE 必须与正常提交一致`);
    assert.deepEqual(finalSnap.b.antigravity.tok, baseline.b.antigravity.tok, `crashAfter=${phase} 重启两次后 BILL 必须与正常提交一致`);
    assert.equal(finalSnap.s.convs[cid].maxStep, baseline.s.convs[cid].maxStep, `crashAfter=${phase} 游标 maxStep 一致`);
    assert.equal(finalSnap.r.addedUsageSteps, 0);
    assert.equal(finalSnap.r.addedBillSteps, 0);
  }
});

// ── R-29: 同进程落盘失败重试 + 两次重启均收敛到精确计数（零双算、零漏算） ──
test("R-29: journal / usage / bill / state 落盘失败后同进程重试并经历两次重启，账本与基线精确一致", () => {
  const cid = crypto.randomUUID();
  const prevImported = Date.parse("2026-12-04T00:00:00.000Z");
  const lines = [
    { type: "USER_INPUT", created_at: "2026-12-08T10:00:00.000Z" },
    { type: "PLANNER_RESPONSE", step_index: 0, model: "gemini-4-hydrogen-tiered-high", input_tokens: 400, cache_read_tokens: 100, output_tokens: 80, created_at: "2026-12-08T10:00:02.000Z" },
    { type: "PLANNER_RESPONSE", step_index: 1, model: "gemini-4-hydrogen-tiered-high", input_tokens: 200, cache_read_tokens: 50, output_tokens: 40, created_at: "2026-12-08T10:00:05.000Z" },
  ];
  const initHome = (h) => {
    fs.mkdirSync(path.join(h, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(h, "ccapp-usage.json"), JSON.stringify({
      v: 2, since: Date.parse("2026-12-03T00:00:00.000Z"), imported: prevImported, off: false, hours: {}, quarters: {},
    }));
    fs.writeFileSync(path.join(h, ".cache", "ccapp-agy-usage-state.json"), JSON.stringify({
      v: 1, bootstrapped: true, clearedAt: 0, convs: {}, claudeTurns: {},
    }));
    writeBrainTranscript(h, cid, lines);
  };
  const apiHelper = `
    const { Readable } = await import("node:stream");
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
  `;

  // 基线：无故障一次 /api/usage/import
  const baseHome = path.join(ROOT, `r29-base-${++seq}`);
  initHome(baseHome);
  const baseline = runSubprocess(baseHome, `
    ${apiHelper}
    const r = await api("/import", {});
    console.log(JSON.stringify({ r, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json"), s: readJson(".cache/ccapp-agy-usage-state.json") }));
  `);
  assert.equal(baseline.r.status, 200);
  assert.equal(baseline.r.data.ok, true);

  const stageFiles = {
    journal: "ccapp-agy-usage-journal.json",
    usage: "ccapp-usage.json",
    bill: "ccapp-billing.json",
    state: "ccapp-agy-usage-state.json",
  };

  for (const [phase, fileName] of Object.entries(stageFiles)) {
    const h = path.join(ROOT, `r29-${phase}-${++seq}`);
    initHome(h);

    // 1. 同一进程：故障 -> 持续故障下二次尝试不绕过未完成日志 -> 恢复写盘 -> 同进程重试收敛
    const sameProc = runSubprocess(h, `
      ${apiHelper}
      const origRename = fs.renameSync;
      fs.renameSync = (src, dst) => {
        if (path.basename(String(dst)) === ${JSON.stringify(fileName)}) {
          const e = new Error("simulated flush fail at " + ${JSON.stringify(phase)});
          e.code = "EIO";
          throw e;
        }
        return origRename(src, dst);
      };
      let fail1, fail2;
      try {
        fail1 = await api("/import", {});
        fail2 = await api("/import", {});
      } finally {
        fs.renameSync = origRename;
      }
      const importedBeforeRetry = U.USAGE.imported;
      const retryOk = await api("/import", {});
      const journalExistsAfterRetry = fs.existsSync(path.join(CFG.home, ".cache", "ccapp-agy-usage-journal.json"));
      console.log(JSON.stringify({
        fail1, fail2, importedBeforeRetry, retryOk, journalExistsAfterRetry,
        u: readJson("ccapp-usage.json"),
        b: readJson("ccapp-billing.json"),
        s: readJson(".cache/ccapp-agy-usage-state.json"),
      }));
    `);

    assert.equal(sameProc.fail1.status, 500, `phase=${phase} 首次失败应返回 500`);
    assert.equal(sameProc.fail1.data.ok, false);
    assert.equal(sameProc.fail1.data.phase, phase);
    assert.equal(sameProc.fail2.status, 500, `phase=${phase} 持续故障二次尝试不得静默绕过`);
    assert.equal(sameProc.fail2.data.ok, false);
    assert.equal(sameProc.fail2.data.phase, phase);
    assert.equal(sameProc.importedBeforeRetry, prevImported, `phase=${phase} 失败期间不得改写 imported`);
    assert.equal(sameProc.retryOk.status, 200, `phase=${phase} 同进程恢复后重试必须成功`);
    assert.equal(sameProc.retryOk.data.ok, true);
    assert.equal(sameProc.journalExistsAfterRetry, false, `phase=${phase} 重试成功后提交日志必须已清理`);
    assert.deepEqual(sameProc.u.quarters, baseline.u.quarters, `phase=${phase} 同进程重试后 USAGE 必须与基线一致（零漏写零双算）`);
    assert.deepEqual(sameProc.b.antigravity.tok, baseline.b.antigravity.tok, `phase=${phase} 同进程重试后 BILL 必须与基线一致（零漏写零双算）`);
    assert.equal(sameProc.s.convs[cid].maxStep, baseline.s.convs[cid].maxStep);
    assert.ok(sameProc.u.imported > prevImported);

    // 2. 重启第 1 次
    const restart1 = runSubprocess(h, `
      ${apiHelper}
      const imp = await api("/import", {});
      const scan = await A.scanAgyBrain();
      console.log(JSON.stringify({ imp, scan, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json"), s: readJson(".cache/ccapp-agy-usage-state.json") }));
    `);
    assert.equal(restart1.imp.status, 200);
    assert.equal(restart1.imp.data.ok, true);
    assert.equal(restart1.imp.data.brain.addedUsageSteps, 0);
    assert.equal(restart1.scan.addedUsageSteps, 0);
    assert.deepEqual(restart1.u.quarters, baseline.u.quarters, `phase=${phase} 重启第 1 次后 USAGE 必须与基线一致`);
    assert.deepEqual(restart1.b.antigravity.tok, baseline.b.antigravity.tok, `phase=${phase} 重启第 1 次后 BILL 必须与基线一致`);

    // 3. 重启第 2 次
    const restart2 = runSubprocess(h, `
      ${apiHelper}
      const imp = await api("/import", {});
      const scan = await A.scanAgyBrain();
      console.log(JSON.stringify({ imp, scan, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json"), s: readJson(".cache/ccapp-agy-usage-state.json") }));
    `);
    assert.equal(restart2.imp.status, 200);
    assert.equal(restart2.imp.data.ok, true);
    assert.equal(restart2.imp.data.brain.addedUsageSteps, 0);
    assert.equal(restart2.scan.addedUsageSteps, 0);
    assert.deepEqual(restart2.u.quarters, baseline.u.quarters, `phase=${phase} 重启第 2 次后 USAGE 必须与基线一致`);
    assert.deepEqual(restart2.b.antigravity.tok, baseline.b.antigravity.tok, `phase=${phase} 重启第 2 次后 BILL 必须与基线一致`);
    assert.equal(restart2.s.convs[cid].maxStep, baseline.s.convs[cid].maxStep);
  }
});

// ── B6-06: 先走 RPC 兜底记账、延迟出现的 brain transcript 对账仅补键不翻倍 ──
test("B6-06: RPC 兜底记账落盘收据后，延迟到达的 brain transcript 经两次巡检均零重复增量", () => {
  const cid = crypto.randomUUID();
  const h = path.join(ROOT, `b606-${++seq}`);
  const ts = Date.parse("2026-12-08T11:00:00.000Z");

  // 1. 无 transcript 时走 RPC 兜底记账
  const before = runSubprocess(h, `
    const rec = A.recordRpcFallbackUsage({
      convId: ${JSON.stringify(cid)},
      rootSid: ${JSON.stringify(cid)},
      turnId: "run:turn-1",
      providerId: "antigravity",
      model: "gemini-4-hydrogen-tiered-high",
      iTok: 500, oTok: 90, cTok: 120,
      extraUsage: { m: 1, t: 1 },
      tsMs: ${ts},
    });
    console.log(JSON.stringify({ rec, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json") }));
  `);
  assert.equal(before.rec.ok, true);

  // 2. 延迟出现对应 brain transcript（380 + 120 cache = 500 iTok, 90 oTok）
  writeBrainTranscript(h, cid, [
    { type: "USER_INPUT", created_at: "2026-12-08T10:59:58.000Z" },
    { type: "PLANNER_RESPONSE", step_index: 0, model: "gemini-4-hydrogen-tiered-high", input_tokens: 380, cache_read_tokens: 120, output_tokens: 90, created_at: "2026-12-08T11:00:02.000Z" },
  ]);

  // 3. 触发两次巡检，两份账本必须精确零增量
  const after = runSubprocess(h, `
    const s1 = await A.scanAgyBrain({ focusConvs: [${JSON.stringify(cid)}] });
    const s2 = await A.scanAgyBrain({ focusConvs: [${JSON.stringify(cid)}] });
    console.log(JSON.stringify({ s1, s2, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json"), st: readJson(".cache/ccapp-agy-usage-state.json") }));
  `);
  assert.equal(after.s1.addedUsageSteps, 0, "延迟到达的已兜底步骤不得再加 USAGE");
  assert.equal(after.s1.addedBillSteps, 0, "延迟到达的已兜底步骤不得再加 BILL");
  assert.equal(after.s2.addedUsageSteps, 0);
  assert.deepEqual(after.u.quarters, before.u.quarters);
  assert.deepEqual(after.b.antigravity.tok, before.b.antigravity.tok);
  assert.equal(after.st.convs[cid].maxStep, 0, "对账后仍必须补上 step_index=0 去重键");
});

// ── B6-08: 超过 512 KiB 单行的大工具记录不阻断后续正常行扫描 ──
test("B6-08: readClaudeJsonlSync 遇到超 512 KiB 单行后跳过该行并继续识别末尾用户与回复记录", () => {
  const f = path.join(ROOT, `b608-${++seq}.jsonl`);
  const giantLine = JSON.stringify({
    type: "assistant",
    uuid: "u-giant",
    timestamp: "2026-12-08T08:00:00.000Z",
    message: { id: "m-giant", content: [{ type: "text", text: "Z".repeat(700 * 1024) }] },
  });
  const tailUser = JSON.stringify({
    type: "user",
    uuid: "u-tail-1",
    timestamp: "2026-12-08T08:01:00.000Z",
    message: { role: "user", content: "hi" },
  });
  const tailAsst = JSON.stringify({
    type: "assistant",
    uuid: "u-tail-2",
    timestamp: "2026-12-08T08:01:05.000Z",
    message: {
      id: "m-tail-2",
      model: "claude-sonnet-4",
      usage: { input_tokens: 111, cache_read_input_tokens: 22, output_tokens: 33 },
    },
  });
  fs.writeFileSync(f, `${giantLine}\n${tailUser}\n${tailAsst}\n`);
  const res = readClaudeJsonlSync(f, { cutoff: Date.parse("2026-12-09T00:00:00.000Z"), collectOldKeys: true });
  assert.ok(res.turns.some((t) => t.id === "m-tail-2" && t.in === 111 && t.out === 33), "B6-08: 超大行之后的回复必须被识别");
  assert.ok(res.oldKeys.includes("u:u-tail-1"), "B6-08: 超大行之后的用户记录必须获得去重键");
  assert.ok(res.oldKeys.includes("a:m-tail-2"), "B6-08: 超大行之后的助手记录必须获得去重键");
});

// ── B6-09: 跨 5,000 extraStepKeys 阈值保存→重载→重补零丢键零双算 ──
test("B6-09: extraStepKeys 超过 5,000 阈值经分片保存、重启重载与重补后零丢键零增量", () => {
  const cid = crypto.randomUUID();
  const h = path.join(ROOT, `b609-${++seq}`);
  const lines = [{ type: "USER_INPUT", created_at: "2026-12-08T09:00:00.000Z" }];
  // 5,020 条无 step_index 的记录，每条生成 off:<offset> 键（越过旧 5,000 静默截断阈值）
  for (let i = 0; i < 5020; i++) {
    lines.push({
      type: "PLANNER_RESPONSE",
      model: "gemini-4-hydrogen",
      input_tokens: 10,
      cache_read_tokens: 0,
      output_tokens: 2,
      created_at: "2026-12-08T09:01:00.000Z",
    });
  }
  writeBrainTranscript(h, cid, lines);

  const first = runSubprocess(h, `
    const r = await A.scanAgyBrain({ focusConvs: [${JSON.stringify(cid)}] });
    console.log(JSON.stringify({ r, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json") }));
  `);
  assert.equal(first.r.addedUsageSteps, 5020);

  // 重启子进程重新加载分片并全量 importBrainHistory，必须 0 增量且保留全部 5020 键
  const second = runSubprocess(h, `
    const imp = await A.importBrainHistory();
    const keyCount = A.getAgyUsageState().convs[${JSON.stringify(cid)}].extraStepKeys.length;
    console.log(JSON.stringify({ imp, keyCount, u: readJson("ccapp-usage.json"), b: readJson("ccapp-billing.json") }));
  `);
  assert.equal(second.keyCount, 5020, "B6-09: 重载后必须无损恢复全部 5,020 个键");
  assert.equal(second.imp.addedUsageSteps, 0, "B6-09: 重补增量必须为零");
  assert.equal(second.imp.addedBillSteps, 0, "B6-09: 重补 BILL 增量必须为零");
  assert.deepEqual(second.u.quarters, first.u.quarters);
  assert.deepEqual(second.b.antigravity.tok, first.b.antigravity.tok);
});

// ── B6-10: matchRecordedSteps 滑窗优化与原语义逐项等价且高速 ──
test("B6-10: matchRecordedSteps 滑窗保持最早区间语义且大输入线性耗时", () => {
  const steps = [
    { stepKey: 0, in: 10, cache: 5, out: 2 },
    { stepKey: 1, in: 20, cache: 0, out: 3 },
    { stepKey: 2, in: 30, cache: 5, out: 5 },
    { stepKey: 3, in: 10, cache: 5, out: 2 },
  ];
  const r = matchRecordedSteps(steps, [
    { id: "t1", in: 30, cache: 5, out: 5 }, // 最早匹配是 [0, 1] 而非 [2, 2]
    { id: "t2", in: 10, cache: 5, out: 2 }, // cursor 推进到 2，匹配 [3, 3]
  ]);
  assert.deepEqual(r.matches.map((m) => m.stepKeys), [[0, 1], [3]]);

  const bigSteps = Array.from({ length: 4000 }, (_, i) => ({ stepKey: i, in: (i % 7) + 1, cache: 0, out: 1 }));
  const unmatchedTurns = Array.from({ length: 120 }, (_, i) => ({ id: "u" + i, in: 999999, cache: 0, out: 1 }));
  const t0 = Date.now();
  const bigRes = matchRecordedSteps(bigSteps, unmatchedTurns);
  assert.equal(bigRes.unmatchedTurns.length, 120);
  assert.ok(Date.now() - t0 < 1000, "B6-10: 4000 steps × 120 unmatched turns 应远低于 1s");
});

// ── B6-11: 不支持媒体的客户端零读取正文；支持时按原顺序真异步加载 ──
test("B6-11: prepareMediaRefs 零读盘，resolveMediaEntries 对不支持媒体客户端读 0 字节，支持时保留顺序", async () => {
  const wav = path.join(ROOT, `b611-${++seq}.wav`);
  const pdf = path.join(ROOT, `b611-${++seq}.pdf`);
  fs.writeFileSync(wav, Buffer.concat([Buffer.from("RIFF\x24\x00\x00\x00WAVEfmt "), Buffer.alloc(128)]));
  fs.writeFileSync(pdf, Buffer.concat([Buffer.from("%PDF-1.7\n"), Buffer.alloc(128)]));

  const refs = prepareMediaRefs(`看 @${wav} 和 @${pdf}`);
  assert.equal(refs.length, 2);
  assert.equal(refs[0].lazy, true);
  assert.equal(refs[0].data, undefined, "prepareMediaRefs 阶段不得读取/编码媒体正文");

  const origOpen = fs.promises.open;
  let openCalls = 0;
  fs.promises.open = async (...args) => { openCalls++; return origOpen(...args); };
  try {
    const none = await resolveMediaEntries(refs, { audio: false, embeddedContext: false });
    assert.equal(none.length, 0);
    assert.equal(openCalls, 0, "B6-11: 客户端不支持 audio/embeddedContext 时必须读 0 字节（不 open 文件）");
  } finally {
    fs.promises.open = origOpen;
  }

  const both = await resolveMediaEntries(refs, { audio: true, embeddedContext: true });
  assert.deepEqual(both.map((x) => [x.kind, x.mimeType]), [["audio", "audio/wav"], ["resource", "application/pdf"]]);
  const audioOnly = await resolveMediaEntries(refs, { audio: true, embeddedContext: false });
  assert.deepEqual(audioOnly.map((x) => [x.kind, x.mimeType]), [["audio", "audio/wav"]]);
  const defaultAll = await resolveMediaEntries(prepareMediaRefs(`@${wav}`), null);
  assert.equal(defaultAll.length, 1);
  assert.equal(defaultAll[0].mimeType, "audio/wav");
  const mod = await import("../gw/inlinemedia.mjs");
  assert.equal("inlineMedia" in mod, false, "旧便捷包装口 inlineMedia 应已移除");
});

// ── B6-12: 首个 prompt 拒绝后立即停收新插话、取消并排空其余在途请求，每个 cid 唯一终态 ──
test("B6-12: ACP 并发 prompt 首个拒绝后停收新插话、发送 cancel 并排空在途请求，cid 终态明确", async () => {
  const mockScript = path.join(ROOT, `mock-acp-b612-${++seq}.mjs`);
  const traceFile = path.join(ROOT, `mock-acp-b612-${seq}.log`);
  fs.writeFileSync(mockScript, `#!${process.execPath}
import fs from "node:fs";
import readline from "node:readline";
const trace = (s) => fs.appendFileSync(${JSON.stringify(traceFile)}, s + "\\n");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const sid = "sess-b612";
let n = 0;
let firstId = null;
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const m = JSON.parse(line);
  if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: { promptCapabilities: { image: true } } } });
  if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: sid } });
  if (m.method === "session/set_mode" || m.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: m.id, result: {} });
  if (m.method === "session/cancel") {
    trace("cancel");
    if (firstId != null) {
      const id = firstId; firstId = null;
      setTimeout(() => { trace("first_settled"); send({ jsonrpc: "2.0", id, result: { stopReason: "cancelled" } }); }, 30);
    }
    return;
  }
  if (m.method === "session/prompt") {
    n++;
    trace("prompt:" + n);
    if (n === 1) {
      firstId = m.id;
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: sid, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ready" } } } });
      return;
    }
    send({ jsonrpc: "2.0", id: m.id, error: { code: -32000, message: "inject rejected" } });
  }
});
`, { mode: 0o755 });

  const runObj = { id: "r-b612-" + Date.now(), perms: new Map() };
  const evs = [];
  const turnP = runAcpTurn({
    bin: process.execPath,
    args: [mockScript],
    cwd: ROOT,
    env: process.env,
    prompt: "p1",
    run: runObj,
    keepAlive: false,
    injectDrainTimeoutMs: 500,
    emit: (e) => evs.push(e),
  });
  const start = Date.now();
  while (!evs.some((e) => e.type === "text_delta" && e.text === "ready") && Date.now() - start < 3000) {
    await new Promise((r) => setTimeout(r, 20));
  }
  assert.equal(runObj.inject({ message: "inj-fail", cid: "cid-fail-1" }), true);
  const res = await turnP;
  assert.equal(res.ok, false);
  assert.equal(res.injectOutcomes?.["cid-fail-1"], "rejected", "B6-12: 被拒绝的插话 cid 终态应为 rejected");
  assert.equal(runObj.inject, null, "B6-12: 失败后不得再接受新插话");
  const lines = fs.readFileSync(traceFile, "utf8").trim().split("\n");
  assert.ok(lines.includes("cancel"), "B6-12: 首个 prompt 拒绝后应发 session/cancel");
  assert.ok(lines.includes("first_settled"), "B6-12: 返回前应排空仍在途的首个 prompt");
});
