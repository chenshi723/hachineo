import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";

import { currentSeq, onPublish, publish } from "../gw/bus.mjs";
import { flushPend, runEmit } from "../gw/queue.mjs";
import { RUNS } from "../gw/runs.mjs";
import { _resetNativeForTest, routeNative } from "../gw/native.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));

function makeMockRes() {
  const ee = new EventEmitter();
  let status = 200;
  const writes = [];
  const res = Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    noDelayCalls: 0,
    writeHead(code) { status = code; },
    setHeader() {},
    write(chunk) {
      writes.push({ at: Date.now(), text: Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk) });
      return true;
    },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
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

function makeMockReq(urlPath) {
  const req = Readable.from([]);
  req.method = "GET";
  req.url = urlPath;
  req.headers = {};
  return req;
}

test("native /api/native/events 前沿直冲（零 60ms 延迟）+ 16ms 尾沿合批与单调 id: BOOT.seq", async () => {
  _resetNativeForTest();
  const sid = "sess_lowlat_1";
  const runId = "r_lowlat_1";
  const url = `/api/native/events?focus=${encodeURIComponent(sid)}`;
  const req = makeMockReq(url);
  const res = makeMockRes();

  await routeNative(req, res, new URL("http://127.0.0.1" + url), "/api/native/events");
  assert.equal(res.noDelayCalls, 1, "native SSE 开启 TCP_NODELAY");

  try {
    publish({ type: "run_start", runId, sessionId: sid, text: "hi" });
    const countBeforeDelta = res.sseEvents().length;

    // 1) 首帧 delta 前沿立即直写（同步落地，无需等待 60ms 尾沿定时器）
    const t0 = Date.now();
    publish({ type: "delta", runId, sessionId: sid, text: "你好" });
    const afterFirst = res.sseEvents().slice(countBeforeDelta);
    const elapsedMs = Date.now() - t0;
    assert.ok(elapsedMs < 25, `前沿首帧应即时直写（耗时 ${elapsedMs}ms）`);
    assert.ok(
      afterFirst.some((x) => x.ev.type === "patch_blocks" && x.ev.blocks?.some((b) => b.text === "你好")),
      "首帧 delta 立即生成 patch_blocks"
    );

    // 2) 16ms 节流窗内连发多段 delta 合并为单帧尾沿，且保留末帧 id
    const countBeforeBurst = res.sseEvents().length;
    publish({ type: "delta", runId, sessionId: sid, text: "，世界" });
    publish({ type: "delta", runId, sessionId: sid, text: "！" });
    publish({ type: "delta", runId, sessionId: sid, text: "丝滑" });
    const immediateAfterBurst = res.sseEvents().slice(countBeforeBurst);
    assert.equal(immediateAfterBurst.length, 0, "16ms 窗内突发 delta 暂存合批不刷屏");

    await new Promise((r) => setTimeout(r, 45));
    const coalesced = res.sseEvents().slice(countBeforeBurst);
    const patches = coalesced.filter((x) => x.ev.type === "patch_blocks");
    assert.equal(patches.length, 1, "突发 3 次 delta 合并为 1 帧 patch_blocks");
    assert.ok(patches[0].id && patches[0].id.includes("."), "尾沿帧携带 id: BOOT.seq");
    assert.ok(
      patches[0].ev.blocks.some((b) => b.text === "你好，世界！丝滑"),
      "合并后完整保留全部文本无丢失"
    );

    // 3) 交错 delta -> thinking_delta -> run_end 严格保序且零丢失
    const countBeforeInterleave = res.sseEvents().length;
    publish({ type: "delta", runId, sessionId: sid, text: "尾声" });
    publish({ type: "thinking_delta", runId, sessionId: sid, text: "校验" });
    publish({ type: "run_end", runId, sessionId: sid });

    const tail = res.sseEvents().slice(countBeforeInterleave);
    const seqs = tail.map((x) => x.id).filter(Boolean).map((id) => Number(id.split(".")[1]));
    for (let i = 1; i < seqs.length; i++) {
      assert.ok(seqs[i] > seqs[i - 1], `SSE id 严格单调递增: ${seqs.join(",")}`);
    }
    assert.ok(tail.some((x) => x.ev.type === "run_end"), "run_end 按序落位");
    assert.ok(
      tail.some((x) => x.ev.type === "patch_blocks" && x.ev.blocks?.some((b) => String(b.text || "").includes("尾声"))),
      "run_end 前排空暂存 delta"
    );
    // 4) 非焦点会话的高频 delta 不得污染焦点会话的 lastDeltaFlushAt 或延迟焦点前沿直冲
    await new Promise((r) => setTimeout(r, 25));
    const sid2 = "sess_lowlat_bg";
    const runId2 = "r_lowlat_bg";
    const runIdFocus2 = "r_lowlat_focus2";
    publish({ type: "run_start", runId: runIdFocus2, sessionId: sid, text: "next" });
    publish({ type: "delta", runId: runId2, sessionId: sid2, text: "background noise 1" });
    publish({ type: "delta", runId: runId2, sessionId: sid2, text: "background noise 2" });
    const countBeforeFocus2 = res.sseEvents().length;
    publish({ type: "delta", runId: runIdFocus2, sessionId: sid, text: "焦点即时首帧" });
    const afterFocus2 = res.sseEvents().slice(countBeforeFocus2);
    assert.ok(
      afterFocus2.some((x) => x.ev.type === "patch_blocks" && x.ev.blocks?.some((b) => b.text === "焦点即时首帧")),
      "后台非焦点会话 delta 不得阻挡焦点会话的前沿同步直写"
    );
  } finally {
    res.destroy();
  }
});

test("openaicompat.mjs 流式 SSE 写入启用 TCP_NODELAY", () => {
  const src = fs.readFileSync(path.join(HERE, "..", "gw", "openaicompat.mjs"), "utf8");
  const idx = src.indexOf("async function writeFrame(");
  assert.ok(idx >= 0, "存在 writeFrame");
  const slice = src.slice(idx, idx + 450);
  assert.ok(slice.includes("setNoDelay?.(true)"), "writeFrame 写首帧 SSE 头时调用 res.socket?.setNoDelay?.(true)");
});

test("端到端 runEmit -> bus -> /api/native/events：零 40ms 首字阻塞、16ms 尾沿合批、flushPend/保序/log 合并与 BUS.ring 上界", async () => {
  _resetNativeForTest();
  const sid = "sess_e2e_lowlat";
  const runId = "r_e2e_lowlat";
  const url = `/api/native/events?focus=${encodeURIComponent(sid)}`;
  const req = makeMockReq(url);
  const res = makeMockRes();
  const run = {
    id: runId, sessionId: sid, text: "hi", startedAt: Date.now(), lastEvAt: 0,
    log: [], pend: null, pendTimer: null, lastDeltaFlushAt: 0, ended: false, perms: null,
  };
  RUNS.set(run.id, run);

  const busDeltaEvents = [];
  const offBus = onPublish((ev) => {
    if (ev?.runId === runId && (ev.type === "delta" || ev.type === "text_delta" || ev.type === "thinking_delta")) {
      busDeltaEvents.push({ at: Date.now(), type: ev.type, text: ev.text });
    }
  });

  await routeNative(req, res, new URL("http://127.0.0.1" + url), "/api/native/events");
  try {
    runEmit(run, { type: "run_start", text: "hi" });
    const countBeforeTok1 = res.sseEvents().length;

    // 1) 首字 token #1 经 runEmit -> bus -> /api/native/events 同步前沿直冲（无 40ms 阻塞）
    const t0 = Date.now();
    runEmit(run, { type: "text_delta", text: "首字" });
    const elapsedTok1 = Date.now() - t0;
    const afterTok1 = res.sseEvents().slice(countBeforeTok1);
    assert.ok(elapsedTok1 < 20, `首字经 runEmit 应同步直达 native SSE（耗时 ${elapsedTok1}ms）`);
    assert.equal(run.pend, null, "首字前沿直冲后 run.pend 应为空");
    assert.equal(busDeltaEvents.length, 1, "首字立刻发布到 bus");
    assert.ok(
      afterTok1.some((x) => x.ev.type === "patch_blocks" && x.ev.blocks?.some((b) => b.text === "首字")),
      "native SSE 同步收到首字 patch_blocks"
    );

    // 2) 16ms 尾沿窗内突发 50 次 delta 合并为 1 条 bus 事件 + 1 帧 patch_blocks（守住 BUS.ring 上界且无 40ms 攒桶）
    const seqBeforeBurst = currentSeq();
    const countBeforeBurst = res.sseEvents().length;
    const burstStart = Date.now();
    for (let i = 0; i < 50; i++) {
      runEmit(run, { type: "text_delta", text: i === 0 ? "合批" : "." });
    }
    assert.ok(run.pend && run.pend.text.startsWith("合批"), "窗内突发 delta 暂存 run.pend 合批");
    assert.equal(currentSeq(), seqBeforeBurst, "窗内 50 次突发不逐条轰炸 BUS.ring");
    assert.equal(res.sseEvents().slice(countBeforeBurst).length, 0, "窗内突发不重复刷帧");

    // 轮询等待尾沿冲刷，验证明显快于旧 40ms 瓶颈
    let coalesced = [];
    let flushElapsed = 0;
    const deadline = burstStart + 200;
    while (Date.now() < deadline) {
      coalesced = res.sseEvents().slice(countBeforeBurst).filter((x) => x.ev.type === "patch_blocks");
      if (coalesced.length > 0) { flushElapsed = Date.now() - burstStart; break; }
      await new Promise((r) => setTimeout(r, 2));
    }
    assert.equal(coalesced.length, 1, "50 次突发合并为 1 帧 native patch_blocks");
    assert.equal(currentSeq(), seqBeforeBurst + 1, "50 次突发仅占 1 条 BUS.ring 槽位");
    assert.ok(flushElapsed < 38, `16ms 尾沿冲刷应显著快于旧 40ms 阻塞（实测 ${flushElapsed}ms）`);
    const expectedTail = "首字合批" + ".".repeat(49);
    assert.ok(
      coalesced[0].ev.blocks.some((b) => b.text === expectedTail),
      "合批后完整保留全部文本无丢失"
    );

    // 3) 校验 run.log 相邻同类型增量仍原地合并为单条，不膨胀
    const logTextDeltas = run.log.filter((e) => e.type === "text_delta");
    assert.equal(logTextDeltas.length, 1, "run.log 中多次刷出的 text_delta 原地合并为 1 条");
    assert.equal(logTextDeltas[0].text, expectedTail);

    // 4) flushPend(run) 语义：立即冲刷 run.pend、清 pendTimer、刷新 lastEvAt 并送达 native SSE
    await new Promise((r) => setTimeout(r, 20));
    runEmit(run, { type: "text_delta", text: "前沿A" });
    runEmit(run, { type: "text_delta", text: "待冲B" });
    assert.ok(run.pend && run.pend.text === "待冲B", "第二段滞留在 run.pend");
    assert.ok(run.pendTimer != null, "已挂起尾沿定时器");
    run.lastEvAt = Date.now() - 100;
    const beforeFlush = Date.now();
    const seqBeforeManual = currentSeq();
    flushPend(run);
    assert.equal(run.pend, null, "flushPend 清空 run.pend");
    assert.equal(run.pendTimer, null, "flushPend 清理 pendTimer");
    assert.ok(run.lastEvAt >= beforeFlush, "flushPend 推进 run.lastEvAt");
    assert.equal(currentSeq(), seqBeforeManual + 1, "flushPend 立即 publish 1 条事件");

    // 5) 严格保序：暂存的 text_delta 在 thinking_delta / tool_use / run_end 到来前先冲刷，SSE id 严格递增
    const countBeforeOrder = res.sseEvents().length;
    const orderTrace = [];
    const offOrder = onPublish((ev) => { if (ev?.runId === runId) orderTrace.push(ev.type + (ev.text ? ":" + ev.text : "")); });
    try {
      runEmit(run, { type: "text_delta", text: "序1" });
      runEmit(run, { type: "thinking_delta", text: "思2" });
      runEmit(run, { type: "tool_use", id: "tu_ord", name: "Read", input: { Path: "/tmp/a" } });
      runEmit(run, { type: "text_delta", text: "序3" });
      runEmit(run, { type: "run_end", aborted: false });
    } finally {
      offOrder();
    }
    assert.deepEqual(
      orderTrace,
      ["text_delta:序1", "thinking_delta:思2", "tool_use", "text_delta:序3", "run_end"],
      "不同类型与非 delta 事件到来前严格先冲刷 run.pend，绝不乱序"
    );
    const tailEvs = res.sseEvents().slice(countBeforeOrder);
    const seqs = tailEvs.map((x) => x.id).filter(Boolean).map((id) => Number(id.split(".")[1]));
    for (let i = 1; i < seqs.length; i++) {
      assert.ok(seqs[i] > seqs[i - 1], `端到端 SSE id 严格单调递增: ${seqs.join(",")}`);
    }
    assert.ok(tailEvs.some((x) => x.ev.type === "run_end"), "run_end 最终送达");

    // 6) 时钟回拨防护 + run.ended 忽略
    const run2 = {
      id: "r_e2e_clock", sessionId: sid, text: "clk", startedAt: Date.now(), lastEvAt: 0,
      log: [], pend: null, pendTimer: null, lastDeltaFlushAt: Date.now() + 60_000, ended: false, perms: null,
    };
    const seqBeforeClk = currentSeq();
    runEmit(run2, { type: "delta", text: "回拨直冲" });
    assert.equal(currentSeq(), seqBeforeClk + 1, "系统时钟回拨时不得阻塞前沿直冲");
    assert.equal(run2.pend, null);
    run2.ended = true;
    runEmit(run2, { type: "delta", text: "已结束忽略" });
    assert.equal(currentSeq(), seqBeforeClk + 1, "run.ended 后忽略所有 delta");
  } finally {
    offBus();
    flushPend(run);
    RUNS.delete(run.id);
    res.destroy();
  }
});

test("端到端持续流式无双层相位漂移 + /api/native/events 系统时钟回拨不卡死", async () => {
  _resetNativeForTest();
  const sid = "sess_cadence_clk";
  const runId = "r_cadence_clk";
  const url = `/api/native/events?focus=${encodeURIComponent(sid)}`;
  const req = makeMockReq(url);
  const res = makeMockRes();
  const run = {
    id: runId, sessionId: sid, text: "hi", startedAt: Date.now(), lastEvAt: 0,
    log: [], pend: null, pendTimer: null, lastDeltaFlushAt: 0, ended: false, perms: null,
  };
  RUNS.set(run.id, run);

  let streamingStarted = false;
  const busTimes = [];
  const natTimes = [];
  const origWrite = res.write.bind(res);
  res.write = (chunk) => {
    const s = Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
    if (streamingStarted && s.includes('"patch_blocks"')) natTimes.push(performance.now());
    return origWrite(chunk);
  };
  const off = onPublish((ev) => {
    if (streamingStarted && ev?.runId === runId && ev.type === "text_delta") {
      busTimes.push(performance.now());
    }
  });

  await routeNative(req, res, new URL("http://127.0.0.1" + url), "/api/native/events");
  try {
    runEmit(run, { type: "run_start", text: "hi" });
    streamingStarted = true;
    // 1) 持续高频流式（~240ms，每 3ms 一字）：每批 bus delta 应被 native 前沿零二次攒批直出
    for (let i = 0; i < 80; i++) {
      runEmit(run, { type: "text_delta", text: "z" });
      await new Promise((r) => setTimeout(r, 3));
    }
    await new Promise((r) => setTimeout(r, 30));
    assert.ok(busTimes.length >= 6, `应产生多帧 16ms 节拍（bus=${busTimes.length}）`);
    assert.equal(natTimes.length, busTimes.length, `native 不得二次合批吞帧（bus=${busTimes.length}, nat=${natTimes.length}）`);
    const lags = busTimes.map((bt, idx) => natTimes[idx] - bt);
    const maxLag = Math.max(...lags);
    assert.ok(maxLag < 5, `持续流式下 bus->native 不得出现相位漂移二次延迟（maxLag=${maxLag.toFixed(1)}ms）`);

    // 2) native.mjs 系统时钟回拨 60 秒防护：不得阻塞前沿直冲或挂 60s 定时器
    streamingStarted = false;
    const realDateNow = Date.now;
    const baseNow = realDateNow();
    try {
      Date.now = () => baseNow + 60_000;
      publish({ type: "delta", runId, sessionId: sid, text: "前进钟" });
      // 模拟 NTP 将系统时钟回拨 60 秒
      Date.now = () => baseNow;
      const beforeBack = res.sseEvents().length;
      publish({ type: "delta", runId, sessionId: sid, text: "回拨瞬出" });
      const afterBack = res.sseEvents().slice(beforeBack);
      assert.ok(
        afterBack.some((x) => x.ev.type === "patch_blocks" && x.ev.blocks?.some((b) => String(b.text || "").includes("回拨瞬出"))),
        "native.mjs 遇到系统时钟回拨时必须立即前沿直出，绝不挂 60s 定时器冻结流"
      );
    } finally {
      Date.now = realDateNow;
    }
  } finally {
    off();
    flushPend(run);
    RUNS.delete(run.id);
    res.destroy();
  }
});
