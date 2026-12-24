import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import zlib from "node:zlib";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

import { CFG } from "../gw/config.mjs";
import { BOOT, currentSeq, nativeClientCount, onPublish, publish } from "../gw/bus.mjs";
import { endRun, flushPend, runEmit } from "../gw/queue.mjs";
import { RUNS } from "../gw/runs.mjs";
import { _resetNativeForTest, maybeHotReload, routeNative } from "../gw/native.mjs";
import { _setSealed, sealed } from "../gw/edition.mjs";
import { closeOpenAiIngress, ensureOpenAiIngress, getOpenAiBridgeStats } from "../gw/openaicompat.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

function makeMockRes({ backpressure = false } = {}) {
  const ee = new EventEmitter();
  let status = 200;
  const writes = [];
  const res = Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    noDelayCalls: 0,
    pauseDrain: backpressure,
    writeHead(code) { status = code; },
    setHeader() {},
    write(chunk) {
      if (this.destroyed || this.writableEnded) return false;
      const text = Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
      writes.push({ at: Date.now(), text });
      if (this.pauseDrain) {
        this.writableLength += Buffer.byteLength(text);
        return false;
      }
      return true;
    },
    releaseDrain() {
      this.pauseDrain = false;
      this.writableLength = 0;
      ee.emit("drain");
    },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() {
      if (this.destroyed) return;
      this.destroyed = true;
      ee.emit("close");
    },
    statusCode: () => status,
    sseEvents() {
      const evs = [];
      const joined = writes.map((w) => w.text).join("");
      for (const frame of joined.split("\n\n")) {
        let id = null, data = null;
        for (const l of frame.split("\n")) {
          if (l.startsWith("id: ")) id = l.slice(4);
          else if (l.startsWith("data: ")) data = l.slice(6);
        }
        if (data) {
          try { evs.push({ id, ev: JSON.parse(data) }); } catch {}
        }
      }
      return evs;
    },
  });
  res.socket = { setNoDelay(flag) { if (flag === true) res.noDelayCalls++; } };
  return res;
}

function makeMockReq(urlPath, headers = {}) {
  const req = Readable.from([]);
  req.method = "GET";
  req.url = urlPath;
  req.headers = headers;
  return req;
}

function makeRun(id, sid) {
  return {
    id, sessionId: sid, text: "chaos", startedAt: Date.now(), lastEvAt: 0,
    log: [], pend: null, pendTimer: null, lastDeltaFlushAt: 0, ended: false, perms: null,
  };
}

test("对抗 1：queue.mjs 重入 endRun / 重入 runEmit / undefined text / sessionId 补齐绝不漏事件、不覆写、不污染 run.log", async () => {
  // 1a) 重入 onPublish 内调 endRun(run)：flushPend 之后绝不能在 run_end 后面继续发或挂起定时器！
  const sid1 = "sess_adv_reent_end";
  const run1 = makeRun("r_adv_reent_end", sid1);
  RUNS.set(run1.id, run1);
  const seen1 = [];
  let triggeredEnd = false;
  const off1 = onPublish((ev) => {
    if (ev?.runId !== run1.id) return;
    seen1.push(ev.type + (ev.text != null ? ":" + ev.text : ""));
    if (!triggeredEnd && ev.type === "text_delta" && ev.text === "B") {
      triggeredEnd = true;
      endRun(run1);
    }
  });
  try {
    runEmit(run1, { type: "text_delta", text: "A" }); // leading flush
    runEmit(run1, { type: "text_delta", text: "B" }); // buffered in run1.pend
    // Type switch triggers flushPend -> publishes "B" -> listener calls endRun(run1)!
    // The new "thinking_delta" MUST NOT be buffered or emitted after run_end!
    runEmit(run1, { type: "thinking_delta", text: "GHOST_AFTER_END" });
    await new Promise((r) => setTimeout(r, 35));
    assert.equal(run1.pend, null, "endRun 后 run.pend 必须为空");
    assert.equal(run1.pendTimer, null, "endRun 后不得残留 pendTimer");
    const endIdx = seen1.indexOf("run_end");
    assert.ok(endIdx >= 0, "run_end 已发出");
    assert.equal(endIdx, seen1.length - 1, `run_end 之后绝不能有任何幽灵事件（actual=${seen1.join(",")}）`);
  } finally {
    off1();
    RUNS.delete(run1.id);
    if (run1.pendTimer) clearTimeout(run1.pendTimer);
  }

  // 1b) 非 delta 事件到来触发 flushPend，重入 listener 调 endRun -> 非 delta 事件也不得在 run_end 后发出
  const run1b = makeRun("r_adv_reent_nondelta", "sess_adv_reent_nd");
  RUNS.set(run1b.id, run1b);
  const seen1b = [];
  let trig1b = false;
  const off1b = onPublish((ev) => {
    if (ev?.runId !== run1b.id) return;
    seen1b.push(ev.type);
    if (!trig1b && ev.type === "text_delta" && ev.text === "P2") {
      trig1b = true;
      endRun(run1b);
    }
  });
  try {
    runEmit(run1b, { type: "text_delta", text: "P1" });
    runEmit(run1b, { type: "text_delta", text: "P2" });
    runEmit(run1b, { type: "tool_use", id: "tu_ghost", name: "Bash", input: {} });
    const endIdx = seen1b.indexOf("run_end");
    assert.ok(endIdx >= 0 && endIdx === seen1b.length - 1, `非 delta 事件不得泄漏到 run_end 之后（actual=${seen1b.join(",")}）`);
  } finally {
    off1b();
    RUNS.delete(run1b.id);
    if (run1b.pendTimer) clearTimeout(run1b.pendTimer);
  }

  // 1c) 重入 onPublish 内同步调 runEmit 追加同/异类型 delta：不得被外层 run.pend = { ...ev } 静默覆盖丢字！
  const run2 = makeRun("r_adv_reent_emit", "sess_adv_reent_emit");
  RUNS.set(run2.id, run2);
  let reentDone = false;
  const seen2 = [];
  const off2 = onPublish((ev) => {
    if (ev?.runId !== run2.id) return;
    seen2.push(ev.type + ":" + (ev.text || ""));
    if (!reentDone && ev.type === "text_delta" && ev.text === "B") {
      reentDone = true;
      runEmit(run2, { type: "text_delta", text: "REENTRANT" });
    }
  });
  try {
    runEmit(run2, { type: "text_delta", text: "A" });
    runEmit(run2, { type: "text_delta", text: "B" });
    runEmit(run2, { type: "thinking_delta", text: "T" });
    flushPend(run2);
    assert.ok(seen2.some((x) => x.includes("REENTRANT")), `重入 runEmit 写入的增量绝不能被覆盖丢失（seen=${seen2.join(",")}）`);
    assert.ok(seen2.some((x) => x.includes("T")), `外层 thinking_delta 也必须保留（seen=${seen2.join(",")}）`);
  } finally {
    off2();
    flushPend(run2);
    RUNS.delete(run2.id);
  }

  // 1d) 缺失 text 字段（undefined）后紧跟真实文本：run.log 绝不能拼接出 "undefinedok"！
  const run3 = makeRun("r_adv_undef_text", "sess_adv_undef");
  RUNS.set(run3.id, run3);
  try {
    runEmit(run3, { type: "delta" });
    runEmit(run3, { type: "delta", text: "ok" });
    flushPend(run3);
    const deltaLogs = run3.log.filter((e) => e.type === "delta");
    assert.equal(deltaLogs.length, 1);
    assert.equal(deltaLogs[0].text, "ok", `缺失 text 后拼接绝不能变成 "undefinedok"（actual=${deltaLogs[0].text}）`);
  } finally {
    flushPend(run3);
    RUNS.delete(run3.id);
  }

  // 1e) sessionId 在合批中途赋值：run.pend 冲刷时必须带上最新 sessionId
  const run4 = makeRun("r_adv_sid_mid", null);
  RUNS.set(run4.id, run4);
  const flushed4 = [];
  const off4 = onPublish((ev) => { if (ev?.runId === run4.id) flushed4.push(ev); });
  try {
    runEmit(run4, { type: "text_delta", text: "1" });
    runEmit(run4, { type: "text_delta", text: "2" }); // buffered without sessionId
    run4.sessionId = "sess_late_bound";
    runEmit(run4, { type: "text_delta", text: "3" }); // merged into pend after sessionId assigned
    flushPend(run4);
    assert.equal(flushed4.length, 2);
    assert.equal(flushed4[1].text, "23");
    assert.equal(flushed4[1].sessionId, "sess_late_bound", "合批中途补齐的 sessionId 必须保留在尾沿事件上");
  } finally {
    off4();
    flushPend(run4);
    RUNS.delete(run4.id);
  }

  // 1f) endRun -> flushPend 内重入 endRun 绝不双发 run_end；重入 runEmit 绝不泄漏 pendTimer
  const run5 = makeRun("r_adv_reent_end2", "sess_adv_reent_end2");
  RUNS.set(run5.id, run5);
  let endCount5 = 0;
  let trig5 = false;
  const off5 = onPublish((ev) => {
    if (ev?.runId !== run5.id) return;
    if (ev.type === "run_end") endCount5++;
    if (!trig5 && ev.type === "text_delta" && ev.text === "B") {
      trig5 = true;
      endRun(run5);
      runEmit(run5, { type: "text_delta", text: "LEAKED_AFTER_END" });
    }
  });
  try {
    runEmit(run5, { type: "text_delta", text: "A" });
    runEmit(run5, { type: "text_delta", text: "B" });
    endRun(run5);
    assert.equal(endCount5, 1, "endRun 内重入 endRun 绝不能双发 run_end");
    assert.equal(run5.pend, null, "endRun 内重入 runEmit 后 run.pend 必须为 null");
    assert.equal(run5.pendTimer, null, "endRun 内重入 runEmit 绝不能泄漏 pendTimer");
  } finally {
    off5();
    RUNS.delete(run5.id);
    if (run5.pendTimer) clearTimeout(run5.pendTimer);
  }

  // 1g) 非 delta 事件触发 flushPend 时重入 runEmit 追加 delta：重入 delta 必须先于非 delta 发出，绝不倒序超车
  const run6 = makeRun("r_adv_nondelta_ord", "sess_adv_nd_ord");
  RUNS.set(run6.id, run6);
  const seq6 = [];
  let trig6 = false;
  const off6 = onPublish((ev) => {
    if (ev?.runId !== run6.id) return;
    seq6.push(ev.type + (ev.text ? ":" + ev.text : ""));
    if (!trig6 && ev.type === "text_delta" && ev.text === "B") {
      trig6 = true;
      runEmit(run6, { type: "text_delta", text: "REENT" });
    }
  });
  try {
    runEmit(run6, { type: "text_delta", text: "A" });
    runEmit(run6, { type: "text_delta", text: "B" });
    runEmit(run6, { type: "tool_use", id: "tu_ord", name: "Bash", input: {} });
    flushPend(run6);
    assert.deepEqual(seq6, ["text_delta:A", "text_delta:B", "text_delta:REENT", "tool_use"],
      `非 delta 事件绝不能超车重入 delta（actual=${seq6.join(" -> ")}）`);
  } finally {
    off6();
    flushPend(run6);
    RUNS.delete(run6.id);
  }

  // 1h) 深层（>8 次）交替类型重入 runEmit：绝不静默丢弃任何事件
  const run7 = makeRun("r_adv_deep_reent", "sess_adv_deep");
  RUNS.set(run7.id, run7);
  let depth7 = 0;
  const seen7 = [];
  const off7 = onPublish((ev) => {
    if (ev?.runId !== run7.id) return;
    seen7.push(`${ev.type}:${ev.text || ""}`);
    if (depth7 < 12) {
      depth7++;
      const nextType = depth7 % 2 === 0 ? "text_delta" : "thinking_delta";
      runEmit(run7, { type: nextType, text: `D${depth7}` });
    }
  });
  try {
    runEmit(run7, { type: "text_delta", text: "INIT" });
    runEmit(run7, { type: "text_delta", text: "PEND" });
    runEmit(run7, { type: "thinking_delta", text: "OUTER_LAST" });
    flushPend(run7);
    assert.ok(seen7.some((x) => x.includes("OUTER_LAST")), `超 8 层重入绝不能静默丢弃外层事件（seen=${seen7.join(",")}）`);
  } finally {
    off7();
    flushPend(run7);
    RUNS.delete(run7.id);
  }
});

test("对抗 2：10,000 次高频乱序时钟跳变 + 多类型交错压测（零丢字、零重字、严格保序、BUS.ring 有界）", async () => {
  const sid = "sess_adv_10k";
  const run = makeRun("r_adv_10k", sid);
  RUNS.set(run.id, run);
  const expectedText = [];
  const expectedThink = [];
  const gotText = [];
  const gotThink = [];
  const busCount = { n: 0 };
  const off = onPublish((ev) => {
    if (ev?.runId !== run.id) return;
    busCount.n++;
    if (ev.type === "text_delta") gotText.push(ev.text || "");
    else if (ev.type === "thinking_delta") gotThink.push(ev.text || "");
  });

  const realDateNow = Date.now;
  let fakeClock = realDateNow();
  const seqStart = currentSeq();
  try {
    Date.now = () => fakeClock;
    let seed = 0x1337C0DE;
    const rand = () => { seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0; return seed; };
    for (let i = 0; i < 10_000; i++) {
      // Simulate chaotic NTP jumps (+/- 120s) + normal 0..3ms steps
      const r = rand() % 100;
      if (r === 0) fakeClock -= 120_000;
      else if (r === 1) fakeClock += 120_000;
      else if (r < 40) fakeClock += 1;
      else if (r < 50) fakeClock += 20;

      const kind = rand() % 20;
      if (kind < 14) {
        const ch = String.fromCharCode(97 + (i % 26));
        expectedText.push(ch);
        runEmit(run, { type: "text_delta", text: ch });
      } else if (kind < 18) {
        const ch = String.fromCharCode(65 + (i % 26));
        expectedThink.push(ch);
        runEmit(run, { type: "thinking_delta", text: ch });
      } else if (kind === 18) {
        runEmit(run, { type: "usage", contextTokens: i });
      } else {
        flushPend(run);
      }
    }
    flushPend(run);
  } finally {
    Date.now = realDateNow;
    off();
    flushPend(run);
    RUNS.delete(run.id);
  }

  assert.equal(gotText.join(""), expectedText.join(""), "10,000 次混沌高频输入下 text_delta 零丢字零重字");
  assert.equal(gotThink.join(""), expectedThink.join(""), "10,000 次混沌高频输入下 thinking_delta 零丢字零重字");
  const seqDelta = currentSeq() - seqStart;
  assert.ok(seqDelta < 6500, `合批有效收敛 BUS.seq 增速（10,000 事件仅产生 ${seqDelta} 条 bus 记录）`);
});

test("对抗 3：native.mjs 热重载清 pendDelta 防旧代泄漏 + 重放背压去重防双写 + 慢重放缓存上限 + 超预算即刻回收", async () => {
  _resetNativeForTest();

  // 3a) Hot reload (broadcastResetLive) while pendDelta & pendTimer are armed -> stale pre-reload delta MUST NOT leak!
  const wsUi = path.join(CFG.workspace, "ui-blocks.js");
  const bundledSrc = fs.readFileSync(path.join(process.cwd(), "gateway", "gw", "ui-blocks.js"), "utf8");
  fs.writeFileSync(wsUi, bundledSrc, "utf8");
  const sidHot = "sess_adv_hot";
  const runHot = "r_adv_hot";
  const resHot = makeMockRes();
  await routeNative(makeMockReq(`/api/native/events?focus=${sidHot}`), resHot, new URL(`http://127.0.0.1/api/native/events?focus=${sidHot}`), "/api/native/events");
  try {
    publish({ type: "run_start", runId: runHot, sessionId: sidHot, text: "hi" });
    publish({ type: "delta", runId: runHot, sessionId: sidHot, text: "LEAD" }); // leading flush
    publish({ type: "delta", runId: runHot, sessionId: sidHot, text: "STALE_PRE_RELOAD" }); // armed in ctx.pendDelta!
    // Trigger hot reload by bumping mtime + content comment
    const mtime = new Date(Date.now() + 5000);
    fs.writeFileSync(wsUi, bundledSrc + "\n// hot-reload-adversarial\n", "utf8");
    fs.utimesSync(wsUi, mtime, mtime);
    const reloaded = maybeHotReload({ force: true, withDevBridge: true });
    assert.equal(reloaded.reloaded, true, "工作区 ui-blocks.js 热重载生效");

    await new Promise((r) => setTimeout(r, 40));
    const evs = resHot.sseEvents();
    const resetIdx = evs.findIndex((x) => x.ev.type === "reset_live");
    assert.ok(resetIdx >= 0, "收到 reset_live");
    const afterReset = evs.slice(resetIdx + 1);
    assert.equal(
      afterReset.some((x) => JSON.stringify(x.ev).includes("STALE_PRE_RELOAD")),
      false,
      "reset_live 之后绝不能泄漏重载前残留的 pendDelta！"
    );
  } finally {
    resHot.destroy();
    try { fs.rmSync(wsUi, { force: true }); } catch {}
    _resetNativeForTest();
  }

  // 3b) Slow replay under backpressure + concurrent live delta burst + huge replayLiveBuffer cap
  const sidBp = "sess_adv_bp";
  const runBp = makeRun("r_adv_bp", sidBp);
  runBp.log.push({ type: "run_start", runId: runBp.id, sessionId: sidBp, text: "prompt" });
  runBp.log.push({ type: "text_delta", runId: runBp.id, sessionId: sidBp, text: "REPLAY_PREFIX_" });
  RUNS.set(runBp.id, runBp);

  const resBp = makeMockRes({ backpressure: true });
  const routePromise = routeNative(
    makeMockReq(`/api/native/events?focus=${sidBp}`),
    resBp,
    new URL(`http://127.0.0.1/api/native/events?focus=${sidBp}`),
    "/api/native/events"
  );
  // While replay is blocked on backpressure, publish live deltas!
  await new Promise((r) => setTimeout(r, 15));
  runEmit(runBp, { type: "text_delta", text: "LIVE_1_" });
  runEmit(runBp, { type: "text_delta", text: "LIVE_2" });
  flushPend(runBp);
  resBp.releaseDrain();
  await routePromise;
  await new Promise((r) => setTimeout(r, 35));
  try {
    const evs = resBp.sseEvents();
    const syncIdx = evs.findIndex((x) => x.ev.type === "sync");
    assert.ok(syncIdx >= 0, "背压释放后正常发出 sync");
    const syncSeq = Number(evs[syncIdx].id.split(".")[1]);
    const postSyncIds = evs.slice(syncIdx + 1).map((x) => x.id).filter(Boolean).map((id) => Number(id.split(".")[1]));
    for (let i = 0; i < postSyncIds.length; i++) {
      assert.ok(postSyncIds[i] > syncSeq, `sync 后所有实时事件 seq 必须严格大于 syncSeq（${postSyncIds[i]} vs ${syncSeq}）`);
      if (i > 0) assert.ok(postSyncIds[i] > postSyncIds[i - 1], "sync 后实时事件 seq 严格单调递增");
    }
    const allPatchTexts = evs.filter((x) => x.ev.type === "patch_blocks").flatMap((x) => (x.ev.blocks || []).map((b) => b.text || ""));
    const finalText = allPatchTexts[allPatchTexts.length - 1] || "";
    assert.equal(finalText, "REPLAY_PREFIX_LIVE_1_LIVE_2", `背压重放与实时接力绝不丢字或双写（actual=${finalText}）`);
  } finally {
    resBp.destroy();
    RUNS.delete(runBp.id);
  }

  // 3c) Huge burst (> 8 MiB MAX_SINGLE_RUN_BYTES) in a single 16ms window triggers immediate budget protection & cleanup
  const sidHuge = "sess_adv_huge";
  const runHuge = "r_adv_huge";
  const clientsBefore = nativeClientCount();
  const resHuge = makeMockRes();
  // Simulate real HTTP ServerResponse where end() does NOT synchronously emit "close"
  resHuge.end = function () { this.writableEnded = true; };
  await routeNative(makeMockReq(`/api/native/events?focus=${sidHuge}`), resHuge, new URL(`http://127.0.0.1/api/native/events?focus=${sidHuge}`), "/api/native/events");
  assert.equal(nativeClientCount(), clientsBefore + 1);
  publish({ type: "run_start", runId: runHuge, sessionId: sidHuge, text: "big" });
  publish({ type: "delta", runId: runHuge, sessionId: sidHuge, text: "A" }); // leading edge
  // Flood 9 MiB (> MAX_SINGLE_RUN_BYTES = 8 MiB) within the same 16ms window!
  const chunk256k = "X".repeat(256 * 1024);
  for (let i = 0; i < 20; i++) {
    publish({ type: "delta", runId: runHuge, sessionId: sidHuge, text: chunk256k });
  }
  assert.equal(resHuge.writableEnded, true, "单窗口超 8 MiB 预算必须立即触发 budgetExceeded 断流防 OOM");
  assert.equal(nativeClientCount(), clientsBefore, "超预算断流必须同步注销 nativeClient（不等延迟 TCP close）");
  resHuge.destroy();

  // 3d) Slow replay blocked on backpressure + 18 MiB live flood -> replayLiveBuffer MUST enforce cap and disconnect cleanly (no OOM)
  const sidFlood = "sess_adv_replay_flood";
  const runFlood = makeRun("r_adv_rflood", sidFlood);
  runFlood.log.push({ type: "run_start", runId: runFlood.id, sessionId: sidFlood, text: "flood" });
  RUNS.set(runFlood.id, runFlood);
  const clientsPreFlood = nativeClientCount();
  const resFlood = makeMockRes({ backpressure: true });
  resFlood.end = function () { this.writableEnded = true; };
  const floodRoute = routeNative(
    makeMockReq(`/api/native/events?focus=${sidFlood}`),
    resFlood,
    new URL(`http://127.0.0.1/api/native/events?focus=${sidFlood}`),
    "/api/native/events"
  );
  await new Promise((r) => setTimeout(r, 10));
  const big512k = "F".repeat(512 * 1024);
  for (let i = 0; i < 20; i++) {
    publish({ type: "delta", runId: runFlood.id, sessionId: sidFlood, text: big512k });
  }
  assert.equal(resFlood.writableEnded || resFlood.destroyed, true, "慢重放期间 replayLiveBuffer 超限必须立即断流防 OOM");
  assert.equal(nativeClientCount(), clientsPreFlood, "慢重放超限断流必须立即注销 nativeClient");
  resFlood.releaseDrain();
  resFlood.destroy();
  await floodRoute;
  RUNS.delete(runFlood.id);

  // 3e) Oscillating NTP clock chaos (+/- 300s) + mid-burst sessionId propagation in native.mjs
  const sidClk = "sess_adv_ntp";
  const runClk = "r_adv_ntp";
  const resClk = makeMockRes();
  await routeNative(makeMockReq("/api/native/events"), resClk, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");
  const origNow = Date.now;
  let clockMs = origNow();
  try {
    Date.now = () => clockMs;
    publish({ type: "run_start", runId: runClk, text: "ntp" });
    publish({ type: "delta", runId: runClk, text: "S0_" }); // leading flush
    clockMs += 2;
    publish({ type: "delta", runId: runClk, text: "S1_" }); // buffered without sessionId
    publish({ type: "delta", runId: runClk, sessionId: sidClk, text: "S2_" }); // merged with sessionId
    clockMs -= 300_000; // NTP rollback 300s
    await new Promise((r) => setTimeout(r, 30));
    clockMs += 600_000; // NTP jump forward 600s
    publish({ type: "delta", runId: runClk, sessionId: sidClk, text: "S3" });
    publish({ type: "run_end", runId: runClk, sessionId: sidClk });
    const evsClk = resClk.sseEvents();
    const patchesClk = evsClk.filter((x) => x.ev.type === "patch_blocks");
    const paraTexts = patchesClk.flatMap((x) => (x.ev.blocks || []).filter((b) => b.type === "paragraph" || b.type === "msg_prose").map((b) => b.text || ""));
    const lastText = paraTexts[paraTexts.length - 1] || "";
    assert.equal(lastText, "S0_S1_S2_S3", "时钟剧烈震荡与中途补齐 sessionId 期间零丢字");
    assert.ok(patchesClk.some((x) => x.ev.sessionId === sidClk), "合批中途补齐的 sessionId 必须透传到 patch_blocks");
  } finally {
    Date.now = origNow;
    resClk.destroy();
  }

  // 3f) ACP session switch (init with switchedFrom) + post-switch delta during slow backpressure replay MUST NOT be dropped!
  const sidOld = "sess_adv_sw_old";
  const sidNew = "sess_adv_sw_new";
  const runSw = makeRun("r_adv_sw", sidOld);
  runSw.log.push({ type: "run_start", runId: runSw.id, sessionId: sidOld, text: "switch" });
  RUNS.set(runSw.id, runSw);
  const resSw = makeMockRes({ backpressure: true });
  const swRoute = routeNative(
    makeMockReq(`/api/native/events?focus=${sidOld}`),
    resSw,
    new URL(`http://127.0.0.1/api/native/events?focus=${sidOld}`),
    "/api/native/events"
  );
  await new Promise((r) => setTimeout(r, 10));
  publish({ type: "init", runId: runSw.id, sessionId: sidNew, switchedFrom: sidOld });
  publish({ type: "delta", runId: runSw.id, sessionId: sidNew, text: "POST_SWITCH_OK" });
  resSw.releaseDrain();
  await swRoute;
  await new Promise((r) => setTimeout(r, 25));
  try {
    const evsSw = resSw.sseEvents();
    assert.ok(evsSw.some((x) => x.ev.type === "session_switched" && x.ev.sessionId === sidNew && x.ev.fromSessionId === sidOld),
      "慢重放背压期间到达的 ACP init(switchedFrom) 绝不能被 focus 过滤丢弃");
    assert.ok(evsSw.some((x) => x.ev.type === "patch_blocks" && JSON.stringify(x.ev).includes("POST_SWITCH_OK")),
      "慢重放期间换号后的新会话 delta 必须完整送达");
  } finally {
    resSw.destroy();
    RUNS.delete(runSw.id);
  }

  // 3g) Hot reload DURING active backpressure replay MUST NOT emit stale old-epoch patches after reset_live or leak pre-reload deltas!
  const wsUi2 = path.join(CFG.workspace, "ui-blocks.js");
  fs.writeFileSync(wsUi2, bundledSrc, "utf8");
  const sidHotBp = "sess_adv_hot_bp";
  const runHotBp = makeRun("r_adv_hot_bp", sidHotBp);
  runHotBp.log.push(
    { type: "run_start", runId: runHotBp.id, sessionId: sidHotBp, text: "hotbp" },
    { type: "delta", runId: runHotBp.id, sessionId: sidHotBp, text: "OLD_PART_1" },
    { type: "tool_use", runId: runHotBp.id, sessionId: sidHotBp, id: "th1", name: "Read", input: {} },
    { type: "delta", runId: runHotBp.id, sessionId: sidHotBp, text: "OLD_PART_2" },
  );
  RUNS.set(runHotBp.id, runHotBp);
  const resHotBp = makeMockRes({ backpressure: true });
  const hotBpRoute = routeNative(
    makeMockReq(`/api/native/events?focus=${sidHotBp}`),
    resHotBp,
    new URL(`http://127.0.0.1/api/native/events?focus=${sidHotBp}`),
    "/api/native/events"
  );
  await new Promise((r) => setTimeout(r, 10));
  publish({ type: "delta", runId: runHotBp.id, sessionId: sidHotBp, text: "PRE_RELOAD_BUFFER_LEAK" });
  const mtime2 = new Date(Date.now() + 9000);
  fs.writeFileSync(wsUi2, bundledSrc + "\n// hot-reload-during-replay\n", "utf8");
  fs.utimesSync(wsUi2, mtime2, mtime2);
  const rel2 = maybeHotReload({ force: true, withDevBridge: true });
  assert.equal(rel2.reloaded, true);
  publish({ type: "delta", runId: runHotBp.id, sessionId: sidHotBp, text: "POST_RELOAD_ALIVE" });
  resHotBp.releaseDrain();
  await hotBpRoute;
  await new Promise((r) => setTimeout(r, 30));
  try {
    const evsH = resHotBp.sseEvents();
    const rIdx = evsH.findIndex((x) => x.ev.type === "reset_live");
    assert.ok(rIdx >= 0, "重放期热重载必须补发 reset_live");
    const resetEp = evsH[rIdx].ev.schemaEpoch;
    const afterR = evsH.slice(rIdx + 1);
    assert.equal(afterR.some((x) => JSON.stringify(x.ev).includes("PRE_RELOAD_BUFFER_LEAK")), false,
      "重放期热重载不得把重载前 replayLiveBuffer 活块泄露到 reset_live 之后");
    const postPatches = afterR.filter((x) => x.ev.type === "patch_blocks");
    assert.ok(postPatches.length > 0 && postPatches.every((x) => x.ev.schemaEpoch === resetEp),
      `reset_live 之后的实时 patch 必须全部携带新代 schemaEpoch=${resetEp}（actual=${postPatches.map((x) => x.ev.schemaEpoch)}）`);
    assert.ok(postPatches.some((x) => JSON.stringify(x.ev).includes("POST_RELOAD_ALIVE")),
      "reset_live 之后的新代事件必须正常送达");
  } finally {
    resHotBp.destroy();
    RUNS.delete(runHotBp.id);
    try { fs.rmSync(wsUi2, { force: true }); } catch {}
    _resetNativeForTest();
  }

  // 3h) 12 MiB thinking_delta + 20 MiB non-text tool_use.input floods MUST trip budget protection (no OOM bypass!)
  const sidThink = "sess_adv_think_oom";
  const cPreThink = nativeClientCount();
  const resThink = makeMockRes();
  resThink.end = function () { this.writableEnded = true; };
  await routeNative(makeMockReq(`/api/native/events?focus=${sidThink}`), resThink, new URL(`http://127.0.0.1/api/native/events?focus=${sidThink}`), "/api/native/events");
  publish({ type: "run_start", runId: "r_adv_think", sessionId: sidThink, text: "think" });
  const bigTh = "T".repeat(512 * 1024);
  for (let i = 0; i < 12; i++) publish({ type: "thinking_delta", runId: "r_adv_think", sessionId: sidThink, text: bigTh });
  assert.equal(resThink.writableEnded, true, "超大 thinking_delta 必须计入单轮预算并触发断流防 OOM");
  assert.equal(nativeClientCount(), cPreThink, "thinking_delta 超预算断流立即注销客户端");
  resThink.destroy();

  const sidToolFlood = "sess_adv_tool_oom";
  const runTf = makeRun("r_adv_tool_oom", sidToolFlood);
  runTf.log.push({ type: "run_start", runId: runTf.id, sessionId: sidToolFlood, text: "tools" });
  RUNS.set(runTf.id, runTf);
  const cPreTool = nativeClientCount();
  const resToolFlood = makeMockRes({ backpressure: true });
  resToolFlood.end = function () { this.writableEnded = true; };
  const tfRoute = routeNative(makeMockReq(`/api/native/events?focus=${sidToolFlood}`), resToolFlood, new URL(`http://127.0.0.1/api/native/events?focus=${sidToolFlood}`), "/api/native/events");
  await new Promise((r) => setTimeout(r, 10));
  const bigArg = "K".repeat(512 * 1024);
  for (let i = 0; i < 20; i++) {
    publish({ type: "tool_use", runId: runTf.id, sessionId: sidToolFlood, id: `tu_oom_${i}`, name: "Write", input: { content: bigArg } });
  }
  assert.equal(resToolFlood.writableEnded || resToolFlood.destroyed, true, "慢重放期非 text 的大 tool_use.input 洪泛必须触发预算断流");
  assert.equal(nativeClientCount(), cPreTool, "tool_use.input 超限断流立即注销客户端");
  resToolFlood.releaseDrain();
  resToolFlood.destroy();
  await tfRoute;
  RUNS.delete(runTf.id);

  // 3i) Unfocused ?since=BOOT.seq resume with active run MUST fall back to resume=false (never erase prefix!)
  //     AND effectiveResume=true with valid sessionSnap + backpressure + live events MUST deduplicate seamlessly!
  const sidUnf = "sess_adv_unfocused_resume";
  const runUnf = makeRun("r_adv_unf", sidUnf);
  RUNS.set(runUnf.id, runUnf);
  runEmit(runUnf, { type: "run_start", text: "q" });
  runEmit(runUnf, { type: "delta", text: "PREFIX_" });
  flushPend(runUnf);
  const unfSince = `${BOOT}.${currentSeq()}`;
  const resUnf = makeMockRes();
  await routeNative(makeMockReq(`/api/native/events?since=${encodeURIComponent(unfSince)}`), resUnf, new URL(`http://127.0.0.1/api/native/events?since=${encodeURIComponent(unfSince)}`), "/api/native/events");
  runEmit(runUnf, { type: "delta", text: "SUFFIX" });
  flushPend(runUnf);
  await new Promise((r) => setTimeout(r, 25));
  try {
    const evsUnf = resUnf.sseEvents();
    const helloUnf = evsUnf.find((x) => x.ev.type === "hello");
    assert.equal(helloUnf?.ev.resume, false, "无 focus 且存在无基线活轮次时必须回落 resume=false 全量重放");
    const textsUnf = evsUnf.filter((x) => x.ev.type === "patch_blocks").flatMap((x) => (x.ev.blocks || []).map((b) => b.text || ""));
    assert.equal(textsUnf[textsUnf.length - 1], "PREFIX_SUFFIX", "无 focus 重连绝不擦除已生成的前缀");
  } finally {
    resUnf.destroy();
    RUNS.delete(runUnf.id);
  }

  // effectiveResume=true + sessionSnap + backpressure + live delta race
  const sidResBp = "sess_adv_res_bp";
  const runResBp = makeRun("r_adv_res_bp", sidResBp);
  RUNS.set(runResBp.id, runResBp);
  runEmit(runResBp, { type: "run_start", text: "q" });
  runEmit(runResBp, { type: "delta", text: "SNAP_" });
  flushPend(runResBp);
  const resSess = makeMockRes();
  let sessBody = "";
  resSess.end = function (c) { if (c) sessBody += Buffer.isBuffer(c) ? c.toString("utf8") : String(c); this.writableEnded = true; };
  await routeNative(makeMockReq(`/api/native/session/${sidResBp}`), resSess, new URL(`http://127.0.0.1/api/native/session/${sidResBp}`), `/api/native/session/${sidResBp}`);
  const sessPage = JSON.parse(sessBody);
  runEmit(runResBp, { type: "delta", text: "CATCHUP_" });
  flushPend(runResBp);
  const resEvBp = makeMockRes({ backpressure: true });
  const resUrl = `/api/native/events?focus=${sidResBp}&since=${encodeURIComponent(`${sessPage.busBoot}.${sessPage.busSeq}`)}&skipRunId=${encodeURIComponent(runResBp.id)}`;
  const resRouteP = routeNative(makeMockReq(resUrl), resEvBp, new URL("http://127.0.0.1" + resUrl), "/api/native/events");
  await new Promise((r) => setTimeout(r, 10));
  runEmit(runResBp, { type: "delta", text: "LIVE" });
  flushPend(runResBp);
  resEvBp.releaseDrain();
  await resRouteP;
  await new Promise((r) => setTimeout(r, 25));
  try {
    const evsR = resEvBp.sseEvents();
    assert.equal(evsR.find((x) => x.ev.type === "hello")?.ev.resume, true, "持有合法 sessionSnap 时必须走 effectiveResume=true");
    const textsR = evsR.filter((x) => x.ev.type === "patch_blocks").flatMap((x) => (x.ev.blocks || []).map((b) => b.text || ""));
    assert.equal(textsR[textsR.length - 1], "SNAP_CATCHUP_LIVE", "effectiveResume=true + 背压 + 实时接力零重字零丢字");
  } finally {
    resEvBp.destroy();
    RUNS.delete(runResBp.id);
  }
});

test("对抗 4：10 并发原生 SSE 客户端淘汰/随机断连/多会话交叉流式混沌压测（零泄露、零串话、单调 id）", async () => {
  _resetNativeForTest();
  const baseClients = nativeClientCount();
  const clients = [];
  for (let i = 0; i < 10; i++) {
    const focus = i < 4 ? "sess_A" : (i < 8 ? "sess_B" : "");
    const url = focus ? `/api/native/events?focus=${focus}` : "/api/native/events";
    const res = makeMockRes();
    await routeNative(makeMockReq(url), res, new URL("http://127.0.0.1" + url), "/api/native/events");
    clients.push({ i, focus, res });
  }
  // NATIVE_CLIENTS_MAX = 8, so clients 0 and 1 must have been evicted cleanly!
  assert.equal(clients[0].res.destroyed, true, "超出 NATIVE_CLIENTS_MAX(8) 时最早客户端 #0 被淘汰");
  assert.equal(clients[1].res.destroyed, true, "超出 NATIVE_CLIENTS_MAX(8) 时次早客户端 #1 被淘汰");
  assert.equal(nativeClientCount(), Math.min(8, baseClients + 8), "活跃原生客户端数严格受 NATIVE_CLIENTS_MAX 上限约束");

  try {
    publish({ type: "run_start", runId: "rA", sessionId: "sess_A", text: "QA" });
    publish({ type: "run_start", runId: "rB", sessionId: "sess_B", text: "QB" });
    const expectA = [];
    const expectB = [];
    for (let step = 0; step < 60; step++) {
      const a = `a${step}_`;
      const b = `b${step}_`;
      expectA.push(a);
      expectB.push(b);
      publish({ type: "delta", runId: "rA", sessionId: "sess_A", text: a });
      publish({ type: "delta", runId: "rB", sessionId: "sess_B", text: b });
      if (step === 20) clients[3].res.destroy(); // abrupt disconnect mid-stream
      if (step === 35) clients[5].res.emit("error", new Error("ECONNRESET"));
      if (step % 15 === 0) await new Promise((r) => setTimeout(r, 18));
    }
    publish({ type: "run_end", runId: "rA", sessionId: "sess_A" });
    publish({ type: "run_end", runId: "rB", sessionId: "sess_B" });
    await new Promise((r) => setTimeout(r, 35));

    // Verify survivor focused on sess_A received exact sess_A text and ZERO sess_B patches
    const evsA = clients[2].res.sseEvents();
    const patchesA = evsA.filter((x) => x.ev.type === "patch_blocks");
    assert.ok(patchesA.every((x) => x.ev.sessionId === "sess_A"), "focus=sess_A 绝不收到 sess_B 的 patch_blocks");
    const textsA = patchesA.flatMap((x) => (x.ev.blocks || []).map((b) => b.text || ""));
    assert.ok(textsA.includes(expectA.join("")), "focus=sess_A 收到 100% 完整无丢字正文");
    const seqsA = evsA.map((x) => x.id).filter(Boolean).map((id) => Number(id.split(".")[1]));
    for (let k = 1; k < seqsA.length; k++) {
      assert.ok(seqsA[k] > seqsA[k - 1], `client A id 严格单调递增: ${seqsA[k - 1]} -> ${seqsA[k]}`);
    }

    // Verify survivor focused on sess_B received exact sess_B text and ZERO sess_A patches
    const evsB = clients[4].res.sseEvents();
    const patchesB = evsB.filter((x) => x.ev.type === "patch_blocks");
    assert.ok(patchesB.every((x) => x.ev.sessionId === "sess_B"), "focus=sess_B 绝不收到 sess_A 的 patch_blocks");
    const textsB = patchesB.flatMap((x) => (x.ev.blocks || []).map((b) => b.text || ""));
    assert.ok(textsB.includes(expectB.join("")), "focus=sess_B 收到 100% 完整无丢字正文");
  } finally {
    for (const c of clients) c.res.destroy();
  }
  assert.equal(nativeClientCount(), baseClients, "所有客户端关闭后 0 残留 nativeClients");
});

test("对抗 5：openaicompat.mjs 真实 HTTP 逐字节 UTF-8 拆分 + 工具参数碎片 + 客户端中途强断 + 上游 RST 零泄漏压测", async () => {
  const prevSealed = sealed();
  _setSealed(false);
  let mode = "byte-by-byte";
  const upstream = http.createServer((req, res) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", async () => {
      if (mode === "byte-by-byte") {
        res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
        const payload = [
          ": keep-alive comment\r\n\r\n",
          'data: {"choices":[]}\r\n\r\n',
          'data: {"choices":[{"index":0,"delta":{"reasoning_content":"思考🧠"}}]}\n\n',
          'data: {"choices":[{"index":0,"delta":{"content":"你好👨‍👩‍👧‍👦世界!"}}]}\r\n\r\n',
          'data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"read_","arguments":"{\\"path\\":\\"/tmp"}}]}}]}\n\n',
          'data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"name":"file","arguments":"/a.txt\\"}"}}]}}]}\n\n',
          'data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":20,"total_tokens":30}}\n', // intentionally missing trailing blank line & [DONE]
        ].join("");
        const raw = Buffer.from(payload, "utf8");
        // Trickle in tiny 1..3 byte slices to split multi-byte UTF-8 emojis & CRLF boundaries!
        for (let off = 0; off < raw.length; ) {
          const step = (off % 3) + 1;
          res.write(raw.subarray(off, Math.min(raw.length, off + step)));
          off += step;
          if (off % 40 === 0) await new Promise((r) => setImmediate(r));
        }
        res.end();
      } else if (mode === "hang-for-abort") {
        res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"partial"}}]}\n\n');
        // Never ends — client will abort mid-stream!
        req.on("close", () => { try { res.destroy(); } catch {} });
      } else if (mode === "mid-stream-error") {
        res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8" });
        res.write('data: {"choices":[{"index":0,"delta":{"content":"before-err"}}]}\n\n');
        res.write('data: {"error":{"message":"upstream exploded with sk-secret1234567890"}}\n\n');
        res.end();
      } else if (mode === "gzip-trickle") {
        res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8", "content-encoding": "gzip" });
        const raw = Buffer.from(
          'data: {"choices":[{"index":0,"delta":{"content":"压缩流🚀"}}]}\n\n'
          + 'data: {"choices":[{"index":0,"delta":{"content":"完整送达"}}],"usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}\n\n'
          + "data: [DONE]  \n\n",
          "utf8"
        );
        const gz = zlib.gzipSync(raw);
        for (let off = 0; off < gz.length; off += 3) {
          res.write(gz.subarray(off, Math.min(gz.length, off + 3)));
          await new Promise((r) => setImmediate(r));
        }
        res.end();
      }
    });
  });

  await new Promise((r) => upstream.listen(0, "127.0.0.1", r));
  const upPort = upstream.address().port;
  const provider = {
    protocol: "openai",
    baseUrl: `http://127.0.0.1:${upPort}/v1`,
    apiKey: "sk-testkey-1234567890",
    defaultModel: "gpt-adv",
    maxConcurrency: 4,
  };
  const ingress = await ensureOpenAiIngress(provider);
  assert.ok(ingress && ingress.url && ingress.key);

  const postGemini = (body, signal) => new Promise((resolve, reject) => {
    const data = Buffer.from(JSON.stringify(body), "utf8");
    const req = http.request(`${ingress.url}/v1beta/models/gpt-adv:streamGenerateContent?alt=sse`, {
      method: "POST",
      signal,
      headers: {
        "content-type": "application/json",
        "content-length": data.length,
        "x-goog-api-key": ingress.key,
      },
    }, (res) => {
      const bufs = [];
      res.on("data", (c) => bufs.push(c));
      res.on("end", () => resolve({ status: res.statusCode, text: Buffer.concat(bufs).toString("utf8") }));
      res.on("error", reject);
    });
    req.on("error", reject);
    req.end(data);
  });

  try {
    // 5a) 1-3 byte split UTF-8 + ZWJ emoji + mixed CRLF + split tool args + missing trailing blank line
    mode = "byte-by-byte";
    const r1 = await postGemini({ contents: [{ role: "user", parts: [{ text: "go" }] }] });
    assert.equal(r1.status, 200);
    const frames = r1.text.split("\n\n").filter((f) => f.startsWith("data: ")).map((f) => JSON.parse(f.slice(6)));
    const allParts = frames.flatMap((f) => f.candidates?.[0]?.content?.parts || []);
    assert.equal(allParts.filter((p) => p.thought).map((p) => p.text).join(""), "思考🧠");
    assert.equal(allParts.filter((p) => !p.thought && p.text).map((p) => p.text).join(""), "你好👨‍👩‍👧‍👦世界!");
    const fc = allParts.find((p) => p.functionCall)?.functionCall;
    assert.deepEqual(fc, { id: "call_1", name: "read_file", args: { path: "/tmp/a.txt" } });
    assert.equal(frames[frames.length - 1].candidates[0].finishReason, "STOP");
    assert.equal(frames[frames.length - 1].usageMetadata.totalTokenCount, 30);

    // 5b) Abrupt client abort mid-stream MUST release limiter slot cleanly
    mode = "hang-for-abort";
    const ac = new AbortController();
    await assert.rejects(() => new Promise((resolve, reject) => {
      const data = Buffer.from(JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hang" }] }] }));
      const req = http.request(`${ingress.url}/v1beta/models/gpt-adv:streamGenerateContent?alt=sse`, {
        method: "POST",
        signal: ac.signal,
        headers: { "content-type": "application/json", "content-length": data.length, "x-goog-api-key": ingress.key },
      }, (res) => {
        res.once("data", () => ac.abort());
        res.on("end", resolve);
        res.on("error", reject);
      });
      req.on("error", reject);
      req.end(data);
    }));
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(getOpenAiBridgeStats()?.active, 0, "客户端中途强断后 active 槽位必须立刻归零");

    // 5c) Upstream mid-stream JSON error after headersSent destroys socket cleanly & releases slot
    mode = "mid-stream-error";
    await postGemini({ contents: [{ role: "user", parts: [{ text: "err" }] }] }).catch(() => {});
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(getOpenAiBridgeStats()?.active, 0, "上游流中途报错后 active 槽位必须归零");

    // 5d) Gzipped 3-byte trickled upstream SSE + trailing-whitespace [DONE]
    mode = "gzip-trickle";
    const rGz = await postGemini({ contents: [{ role: "user", parts: [{ text: "gz" }] }] });
    assert.equal(rGz.status, 200);
    const gzFrames = rGz.text.split("\n\n").filter((f) => f.startsWith("data: ")).map((f) => JSON.parse(f.slice(6)));
    const gzText = gzFrames.flatMap((f) => f.candidates?.[0]?.content?.parts || []).map((p) => p.text || "").join("");
    assert.equal(gzText, "压缩流🚀完整送达", "gzip 逐 3 字节拆分流与尾空格 [DONE] 必须无损透传");
    assert.equal(getOpenAiBridgeStats()?.active, 0, "gzip 流结束后 active 槽位归零");
  } finally {
    closeOpenAiIngress();
    _setSealed(prevSealed);
    upstream.close();
    upstream.closeAllConnections?.();
  }
});
