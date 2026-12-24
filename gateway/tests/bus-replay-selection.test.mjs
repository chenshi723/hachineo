// R-76：bus.mjs Web/Native 共用同步回放选帧（序号区间、帧引用、单一连续性判定）及 flush 后挤帧、背压、断线重连回归
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const BUS_URL = pathToFileURL(path.join(GW_DIR, "bus.mjs")).href;
const NATIVE_URL = pathToFileURL(path.join(GW_DIR, "native.mjs")).href;

function runNodeSub(script) {
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
    encoding: "utf8",
    env: { ...process.env, CCAPP_TEST: "1" },
  });
  assert.equal(r.status, 0, `subprocess failed (status=${r.status}):\nSTDOUT:\n${r.stdout}\nSTDERR:\n${r.stderr}`);
}

const bus = await import("../gw/bus.mjs");
const {
  BOOT,
  bindBusQueuePort,
  publish,
  onPublish,
  currentSeq,
  parseBusCursor,
  shouldReplayRingFrame,
  selectReplayFramesFromRing,
  selectBusReplay,
  decodeBusReplayFrame,
  getBusReplay,
  registerNativeClient,
  unregisterNativeClient,
  beginNativeReplay,
  finishNativeReplay,
  writeNativeClient,
  routeBus,
} = bus;

const { routeNative, _resetNativeForTest } = await import("../gw/native.mjs");

function makeMockReq(method, urlPath, headers = {}) {
  return Object.assign(new EventEmitter(), { method, url: urlPath, headers });
}

function makeMockRes({ backpressureAfter = Infinity } = {}) {
  const ee = new EventEmitter();
  const rawBuffers = [];
  const chunks = [];
  let writes = 0;
  let paused = false;
  const res = Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    headersSent: false,
    statusCode: 0,
    writeHead(code) {
      this.statusCode = code;
      this.headersSent = true;
    },
    setHeader() {},
    write(chunk) {
      if (this.destroyed || this.writableEnded) return false;
      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk));
      rawBuffers.push(chunk);
      chunks.push(buf.toString("utf8"));
      writes++;
      if (writes >= backpressureAfter) {
        this.writableLength += buf.length;
        paused = true;
        return false;
      }
      return true;
    },
    end(chunk) {
      if (chunk !== undefined) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() {
      if (!this.destroyed) {
        this.destroyed = true;
        ee.emit("close");
      }
    },
    triggerDrain() {
      this.writableLength = 0;
      if (paused) {
        paused = false;
        ee.emit("drain");
      }
    },
    rawBuffers() {
      return rawBuffers;
    },
    raw() {
      return chunks.join("");
    },
    sseFrames() {
      const out = [];
      for (const part of chunks.join("").split("\n\n")) {
        if (!part.trim()) continue;
        let id = null;
        const dataLines = [];
        for (const line of part.split("\n")) {
          if (line.startsWith("id: ")) id = line.slice(4).trim();
          else if (line.startsWith("data: ")) dataLines.push(line.slice(6));
        }
        if (!dataLines.length) continue;
        const raw = dataLines.join("\n");
        let ev = null;
        try { ev = JSON.parse(raw); } catch { /* 忽略非 JSON 帧 */ }
        out.push({ id, raw, ev });
      }
      return out;
    },
  });
  return res;
}

const tick = (ms = 25) => new Promise((r) => setTimeout(r, ms));

async function pingCid(cid, n = 1) {
  const u = new URL(`http://127.0.0.1/api/bus/ping?cid=${encodeURIComponent(cid)}&n=${n}`);
  const res = makeMockRes();
  await routeBus(makeMockReq("GET", u.pathname + u.search), res, u, "/api/bus/ping");
  return JSON.parse(res.raw());
}

test("纯选帧原语：游标解析、连续性边界、区间 [fromSeq, toSeq] 与 state/globalPermMode 过滤完全对齐 BusReplay.lean", () => {
  assert.equal(parseBusCursor(`${BOOT}.0`, BOOT), 0);
  assert.equal(parseBusCursor(`${BOOT}.007`, BOOT), 7);
  assert.equal(parseBusCursor(`otherboot.5`, BOOT), -1);
  assert.equal(parseBusCursor("", BOOT), -1);
  assert.equal(parseBusCursor(`${BOOT}.-1`, BOOT), -1);
  assert.equal(parseBusCursor(`${BOOT}.abc`, BOOT), -1);

  // 空环（seq=0）
  const emptyZero = selectReplayFramesFromRing([], 0, 0, "b1");
  assert.deepEqual(emptyZero, {
    boot: "b1", since: 0, seq: 0, firstSeq: null, fromSeq: null, toSeq: null, resume: true, frames: [],
  });
  assert.equal(selectReplayFramesFromRing([], 0, 1, "b1").resume, false);
  assert.equal(selectReplayFramesFromRing([], 0, -1, "b1").resume, false);
  assert.equal(selectReplayFramesFromRing([], 0, 0.5, "b1").resume, false);

  const mkEntry = (seq, type, globalPermMode = false, payload = {}) => ({
    seq,
    type,
    globalPermMode,
    line: Buffer.from(`id: b1.${seq}\ndata: ${JSON.stringify({ type, ...payload })}\n\n`),
  });
  const e10 = mkEntry(10, "delta", false, { text: "a" });
  const e11 = mkEntry(11, "state", false, { runs: [] });
  const e12 = mkEntry(12, "perm_mode", true, { mode: "bypassPermissions" });
  const e13 = mkEntry(13, "perm_mode", false, { mode: "plan", sessionId: "s1" });
  const e14 = mkEntry(14, "perm_mode", false, { mode: "acceptEdits", runId: "r1" });
  const ring = [e10, e11, e12, e13, e14];

  // 恰好卡在淘汰边界：since = 9 -> first.seq = 10 <= since + 1 -> resume=true，保留原对象引用
  const exactEdge = selectReplayFramesFromRing(ring, 14, 9, "b1");
  assert.equal(exactEdge.resume, true);
  assert.equal(exactEdge.firstSeq, 10);
  assert.equal(exactEdge.fromSeq, 10);
  assert.equal(exactEdge.toSeq, 14);
  assert.equal(exactEdge.frames.length, 3);
  assert.equal(exactEdge.frames[0], e10, "必须共享 ring 原帧引用");
  assert.equal(exactEdge.frames[1], e13, "带 sessionId 的 perm_mode 必须保留");
  assert.equal(exactEdge.frames[2], e14, "带 runId 的 perm_mode 必须保留");

  // 落后 1 帧（since = 8 < first.seq - 1）-> resume=false
  const evicted = selectReplayFramesFromRing(ring, 14, 8, "b1");
  assert.equal(evicted.resume, false);
  assert.equal(evicted.fromSeq, null);
  assert.equal(evicted.toSeq, null);
  assert.deepEqual(evicted.frames, []);

  // 已追平（since === busSeq）-> resume=true，空补帧、空区间
  const caughtUp = selectReplayFramesFromRing(ring, 14, 14, "b1");
  assert.equal(caughtUp.resume, true);
  assert.equal(caughtUp.fromSeq, null);
  assert.equal(caughtUp.toSeq, null);
  assert.deepEqual(caughtUp.frames, []);

  // 未来游标（since > busSeq）-> resume=false
  assert.equal(selectReplayFramesFromRing(ring, 14, 15, "b1").resume, false);

  // 区间内全是 state / globalPermMode：仍可续传，连续区间 [11, 12]，补帧为空
  const filteredOnly = selectReplayFramesFromRing([e10, e11, e12], 12, 10, "b1");
  assert.equal(filteredOnly.resume, true);
  assert.equal(filteredOnly.fromSeq, 11);
  assert.equal(filteredOnly.toSeq, 12);
  assert.deepEqual(filteredOnly.frames, []);

  // 解码原帧引用与畸形帧容错
  assert.deepEqual(decodeBusReplayFrame(e13), { seq: 13, ev: { type: "perm_mode", mode: "plan", sessionId: "s1" } });
  assert.equal(decodeBusReplayFrame({ seq: 99, line: Buffer.from("id: b1.99\ndata: {bad json\n\n") }), null);
  assert.equal(shouldReplayRingFrame(e11, 9), false);
  assert.equal(shouldReplayRingFrame(e12, 9), false);
  assert.equal(shouldReplayRingFrame(e13, 9), true);
});

test("Web 与 Native 共用同一同步选帧：共享序号区间与原帧 Buffer 引用，Native 保留独立编码与发送器", async () => {
  bindBusQueuePort({
    flushPending: () => {},
    replayableRuns: () => [],
    snapshot: () => ({ runs: [], queue: [], permissionMode: "default" }),
  });

  publish({ type: "note", text: "anchor-parity" });
  const baseSeq = currentSeq();
  const cursor = `${BOOT}.${baseSeq}`;

  publish({ type: "session_meta", op: "rename", sessionId: "s-par", title: "Alpha" });
  publish({ type: "state", runs: [{ id: "stale-run" }], queue: [], permissionMode: "default" });
  publish({ type: "perm_mode", mode: "bypassPermissions" });
  publish({ type: "perm_mode", sessionId: "s-par", mode: "plan" });
  publish({ type: "perm_mode", runId: "r-par", mode: "acceptEdits" });
  publish({ type: "session_meta", op: "pin", sessionId: "s-par", pin: true });
  const endSeq = currentSeq();

  // 1) selectBusReplay 与 getBusReplay 共享完全一致的序号区间与 BUS.ring 原帧对象引用
  const sel = selectBusReplay(cursor);
  const nat = getBusReplay(cursor);

  assert.equal(sel.resume, true);
  assert.equal(nat.resume, true);
  assert.equal(sel.fromSeq, baseSeq + 1);
  assert.equal(sel.toSeq, endSeq);
  assert.equal(nat.fromSeq, sel.fromSeq);
  assert.equal(nat.toSeq, sel.toSeq);
  assert.equal(nat.firstSeq, sel.firstSeq);
  assert.equal(sel.frames.length, 4);
  assert.equal(nat.frames.length, sel.frames.length);
  for (let i = 0; i < sel.frames.length; i++) {
    assert.equal(nat.frames[i], sel.frames[i], `第 ${i} 帧必须共享同一 BUS.ring 条目引用`);
    assert.equal(nat.frames[i].line, sel.frames[i].line, `第 ${i} 帧必须共享同一 Buffer 引用`);
  }
  assert.deepEqual(
    nat.catchupEvents.map((x) => x.seq),
    sel.frames.map((f) => f.seq),
  );

  // 2) Web /api/events 直接写出原帧 Buffer 引用（零重编码）
  const webRes = makeMockRes();
  const webUrl = new URL(`http://127.0.0.1/api/events?since=${encodeURIComponent(cursor)}`);
  await routeBus(makeMockReq("GET", webUrl.pathname + webUrl.search), webRes, webUrl, "/api/events");
  await tick(30);
  webRes.destroy();

  const webBufs = webRes.rawBuffers();
  for (const frame of sel.frames) {
    assert.ok(webBufs.includes(frame.line), `Web SSE 应直接复用 BUS.ring 原帧 Buffer（seq=${frame.seq}）`);
  }
  const webFrames = webRes.sseFrames();
  const webHello = webFrames.find((f) => f.ev?.type === "hello");
  assert.equal(webHello.ev.resume, true);
  assert.equal(webHello.ev.catchup, 4);
  assert.equal(webHello.ev.busSeq, endSeq);
  assert.equal(webFrames.some((f) => f.ev?.type === "state"), false, "Web 续传不重放历史 state");
  assert.equal(webFrames.some((f) => f.ev?.type === "perm_mode" && !f.ev.sessionId && !f.ev.runId), false, "Web 续传不重放全局 perm_mode");

  // 3) Native /api/native/events 走同一选帧结果但保留独立编码（schemaEpoch + 透传/块编码）与独立发送器
  _resetNativeForTest();
  const natRes = makeMockRes();
  const natUrl = new URL(`http://127.0.0.1/api/native/events`);
  await routeNative(
    makeMockReq("GET", "/api/native/events", { "last-event-id": cursor }),
    natRes,
    natUrl,
    "/api/native/events",
  );
  await tick(30);
  natRes.destroy();

  const natFrames = natRes.sseFrames();
  const natHello = natFrames.find((f) => f.ev?.type === "hello");
  assert.equal(natHello.ev.resume, true);
  assert.equal(natHello.ev.busSeq, endSeq);
  assert.equal(typeof natHello.ev.schemaEpoch, "number", "Native 保留独立 schemaEpoch 编码字段");
  assert.equal(natFrames.some((f) => f.ev?.type === "state"), false, "Native 续传不重放历史 state");
  assert.equal(natFrames.some((f) => f.ev?.type === "perm_mode" && !f.ev.sessionId && !f.ev.runId), false, "Native 续传不重放全局 perm_mode");

  const webCatchupIds = webFrames
    .filter((f) => f.ev && f.ev.type !== "hello" && f.ev.type !== "sync")
    .map((f) => f.id);
  const natCatchupIds = natFrames
    .filter((f) => f.ev && f.ev.type !== "hello" && f.ev.type !== "sync")
    .map((f) => f.id);
  assert.deepEqual(natCatchupIds, webCatchupIds, "Web 与 Native 续传补帧的序号集合必须完全一致");
});

test("flush 后挤帧回归：同步 flush 追加帧可续传；flush 触发字节上限（32MiB）或条数上限（4000）挤出 since+1 时 Web/Native 一致降级为 !resume", () => {
  runNodeSub(`
    import assert from "node:assert/strict";
    import { EventEmitter } from "node:events";
    const bus = await import(${JSON.stringify(BUS_URL)});
    const { routeNative } = await import(${JSON.stringify(NATIVE_URL)});

    // 未绑定端口时 selectBusReplay 必须显式 fail-closed
    assert.throws(() => bus.selectBusReplay(""), (e) => e.code === "BUS_QUEUE_PORT_UNBOUND" && e.status === 503);

    function mkRes() {
      const ee = new EventEmitter();
      const chunks = [];
      return Object.assign(ee, {
        destroyed: false, writableEnded: false, writableLength: 0,
        socket: { setNoDelay() {} }, writeHead() {}, setHeader() {},
        write(c) { chunks.push(Buffer.isBuffer(c) ? c.toString("utf8") : String(c)); return true; },
        end(c) { if (c) this.write(c); this.writableEnded = true; ee.emit("close"); },
        destroy() { if (!this.destroyed) { this.destroyed = true; ee.emit("close"); } },
        sse() {
          return chunks.join("").split("\\n\\n").filter(Boolean).map((p) => {
            let id = null, data = null;
            for (const l of p.split("\\n")) {
              if (l.startsWith("id: ")) id = l.slice(4).trim();
              if (l.startsWith("data: ")) data = JSON.parse(l.slice(6));
            }
            return data ? { id, ev: data } : null;
          }).filter(Boolean);
        },
      });
    }
    const mkReq = (p, headers = {}) => Object.assign(new EventEmitter(), { method: "GET", url: p, headers });
    const tick = (ms = 25) => new Promise((r) => setTimeout(r, ms));

    const activeRun = {
      id: "r-flush-evict",
      sessionId: "s-flush-evict",
      startedAt: 1000,
      ended: false,
      log: [
        { type: "run_start", runId: "r-flush-evict", sessionId: "s-flush-evict", text: "hi" },
        { type: "delta", runId: "r-flush-evict", sessionId: "s-flush-evict", text: "from-run-log" },
      ],
    };

    // 场景 A：flush 推入 2 条小帧（仍在容量内）-> Web 与 Native 均 resume=true 并包含新刷出的帧
    let pending = [
      { type: "session_meta", op: "rename", sessionId: "s1", title: "flushed-1" },
      { type: "session_meta", op: "pin", sessionId: "s1", pin: true },
    ];
    bus.bindBusQueuePort({
      flushPending: () => {
        const todo = pending;
        pending = [];
        for (const ev of todo) bus.publish(ev);
      },
      replayableRuns: () => [activeRun],
      snapshot: () => ({ runs: [{ id: activeRun.id }], queue: [] }),
    });

    bus.publish({ type: "note", text: "before-flush-ok" });
    const seqBeforeOk = bus.currentSeq();
    const curOk = bus.BOOT + "." + seqBeforeOk;

    const webOk = mkRes();
    await bus.routeBus(mkReq("/api/events", { "last-event-id": curOk }), webOk, new URL("http://127.0.0.1/api/events"), "/api/events");
    await tick();
    webOk.destroy();
    const webOkFrames = webOk.sse();
    assert.equal(webOkFrames[0].ev.resume, true);
    assert.equal(webOkFrames[0].ev.catchup, 2, "Web 必须包含 flushPending 刷出的 2 帧");
    assert.equal(webOkFrames[0].ev.busSeq, seqBeforeOk + 2);

    const natOk = bus.getBusReplay(curOk);
    assert.equal(natOk.resume, true);
    assert.equal(natOk.fromSeq, seqBeforeOk + 1);
    assert.equal(natOk.toSeq, seqBeforeOk + 2);
    assert.equal(natOk.catchupEvents.length, 2);

    // 场景 B：flush 触发 RING_BYTES(32MiB) 挤帧：先发锚点 seq0，flush 时推入 1 条小帧(seq0+1) + 1 条 33MiB 大帧(seq0+2)
    // 挤掉 seq0+1 -> 若先判连续性再 flush 会误报 resume=true 并永久丢 seq0+1；现两路必须一致降级为 resume=false！
    bus.publish({ type: "note", text: "anchor-bytes-evict" });
    const seqBytesAnchor = bus.currentSeq();
    const curBytes = bus.BOOT + "." + seqBytesAnchor;
    const giantPayload = "G".repeat(33 * 1024 * 1024);

    let armedBytesFlush = true;
    bus.bindBusQueuePort({
      flushPending: () => {
        if (!armedBytesFlush) return;
        armedBytesFlush = false;
        bus.publish({ type: "note", text: "evicted-by-flush" });
        bus.publish({ type: "note", text: giantPayload });
      },
      replayableRuns: () => [activeRun],
      snapshot: () => ({ runs: [{ id: activeRun.id }], queue: [] }),
    });

    // 先由 Web /api/events 触发这次 flush 后挤帧
    const webEvicted = mkRes();
    await bus.routeBus(mkReq("/api/events", { "last-event-id": curBytes }), webEvicted, new URL("http://127.0.0.1/api/events"), "/api/events");
    await tick();
    webEvicted.destroy();
    const webEvictedFrames = webEvicted.sse();
    assert.equal(webEvictedFrames[0].ev.resume, false, "flush 触发 32MiB 挤帧后 Web 绝不可误报 resume=true");
    assert.equal(webEvictedFrames.some((f) => f.ev.text === "from-run-log"), true, "Web 降级后必须从 replayableRuns 全量重放");

    // 再在同一状态核对 Native /api/native/events 与 getBusReplay：一致判定 resume=false
    const natEvictedSnap = bus.getBusReplay(curBytes);
    assert.equal(natEvictedSnap.resume, false, "flush 挤帧后 Native getBusReplay 必须同样判定 resume=false");
    assert.equal(natEvictedSnap.fromSeq, null);
    assert.equal(natEvictedSnap.toSeq, null);
    assert.equal(natEvictedSnap.frames.length, 0);

    const natEvictedRes = mkRes();
    await routeNative(
      mkReq("/api/native/events", { "last-event-id": curBytes }),
      natEvictedRes,
      new URL("http://127.0.0.1/api/native/events"),
      "/api/native/events",
    );
    await tick();
    natEvictedRes.destroy();
    const natEvictedFrames = natEvictedRes.sse();
    assert.equal(natEvictedFrames[0].ev.resume, false, "flush 挤帧后 /api/native/events 必须降级为 resume=false");

    // 场景 C：flush 触发 RING_MAX(4000) 条数挤帧（先发 1 锚点 + 3999 条让 first.seq 刚好卡在 seq0+1，再由 flush 推 2 条挤出）
    bus.publish({ type: "note", text: "anchor-count-evict" });
    const seqCountAnchor = bus.currentSeq();
    const curCount = bus.BOOT + "." + seqCountAnchor;
    for (let i = 0; i < 3999; i++) bus.publish({ type: "delta", i });

    // flush 之前刚好卡在可续传边界
    let armedCountFlush = false;
    bus.bindBusQueuePort({
      flushPending: () => {
        if (!armedCountFlush) return;
        armedCountFlush = false;
        bus.publish({ type: "delta", tag: "flush-push-1" });
        bus.publish({ type: "delta", tag: "flush-push-2" });
      },
      replayableRuns: () => [],
      snapshot: () => ({ runs: [], queue: [] }),
    });
    assert.equal(bus.selectBusReplay(curCount).resume, true, "flush 前 3999 条仍在 RING_MAX=4000 连续边界内");

    // 激活 flush 推入 2 条，由 Native 先触发，验证 Native 与 Web 均一致判 resume=false
    armedCountFlush = true;
    const natCountEvicted = bus.getBusReplay(curCount);
    assert.equal(natCountEvicted.resume, false, "flush 推满 RING_MAX 挤出 since+1 后 Native 必须判 resume=false");
    assert.equal(natCountEvicted.frames.length, 0);

    const webCountEvicted = mkRes();
    await bus.routeBus(mkReq("/api/events", { "last-event-id": curCount }), webCountEvicted, new URL("http://127.0.0.1/api/events"), "/api/events");
    await tick();
    webCountEvicted.destroy();
    assert.equal(webCountEvicted.sse()[0].ev.resume, false, "Web 在同一环状态必须一致判 resume=false");
  `);
});

test("背压与重入回归：Web LIVE_MAX(8MiB) 与 Native REPLAY_MAX(64MiB) 各自按预算断开且 ping 诚实；重入 publish 严格 FIFO 升序", async () => {
  bindBusQueuePort({
    flushPending: () => {},
    replayableRuns: () => [],
    snapshot: () => ({ runs: [], queue: [] }),
  });

  // 1) Web 背压：写返回 false 后转入排队，累计超过 LIVE_MAX(8MiB) 必须断连，ping 当次返回 attached:false
  const webSlow = makeMockRes({ backpressureAfter: 1 });
  await routeBus(makeMockReq("GET", "/api/events"), webSlow, new URL("http://127.0.0.1/api/events"), "/api/events");
  // 先放行 hello+sync 完成重放，再在直写态触发背压
  for (let i = 0; i < 6; i++) { webSlow.triggerDrain(); await tick(5); }
  const webCid = webSlow.sseFrames().find((f) => f.ev?.type === "hello").ev.cid;
  assert.equal((await pingCid(webCid, 1)).attached, true);

  const mb2 = "b".repeat(2 << 20);
  // 第 1 条触发直写返回 false -> 进入 __q；再发 5 条共 10MiB > LIVE_MAX(8MiB)
  publish({ type: "bp_start", x: 1 });
  for (let i = 0; i < 5; i++) publish({ type: "bp_fill", i, pad: mb2 });
  assert.equal(webSlow.destroyed, true, "Web 慢连接超过 LIVE_MAX(8MiB) 必须断开");
  assert.equal((await pingCid(webCid, 2)).attached, false, "Web 断开后 ping 必须汇报 attached:false");

  // 2) Native 重放态独立预算 REPLAY_MAX(64MiB)：9MiB 存活，再塞 56MiB（总 65MiB）才断开
  const natRes = makeMockRes({ backpressureAfter: 1 });
  const natCid = registerNativeClient(natRes);
  beginNativeReplay(natRes);
  writeNativeClient(natRes, Buffer.alloc(9 << 20, 0x78));
  assert.equal(natRes.destroyed, false, "Native 重放态 9MiB 超过 LIVE_MAX 但小于 REPLAY_MAX 必须存活");
  const pAlive = await pingCid(natCid, 3);
  assert.equal(pAlive.attached, true);
  assert.ok(pAlive.queued >= (9 << 20), "ping 必须计入 Native 重放排队字节");

  writeNativeClient(natRes, Buffer.alloc(56 << 20, 0x79));
  assert.equal(natRes.destroyed, true, "Native 重放态超过 REPLAY_MAX(64MiB) 必须断开");
  assert.equal((await pingCid(natCid, 4)).attached, false);
  unregisterNativeClient(natRes);

  // 3) 同步重入 publish 保持严格递增 FIFO，Web 实时流与 selectBusReplay 序号完全一致
  const watchRes = makeMockRes();
  await routeBus(makeMockReq("GET", "/api/events"), watchRes, new URL("http://127.0.0.1/api/events"), "/api/events");
  await tick(20);
  const beforeSeq = currentSeq();
  let fired = false;
  const off = onPublish((ev) => {
    if (!fired && ev.tag === "r76-outer") {
      fired = true;
      publish({ type: "note", tag: "r76-inner" });
    }
  });
  publish({ type: "note", tag: "r76-outer" });
  off();
  await tick(20);
  watchRes.destroy();

  const sel = selectBusReplay(`${BOOT}.${beforeSeq}`);
  assert.equal(sel.resume, true);
  assert.deepEqual(sel.frames.map((f) => f.seq), [beforeSeq + 1, beforeSeq + 2]);
  const liveTags = watchRes.sseFrames()
    .filter((f) => f.ev?.tag === "r76-outer" || f.ev?.tag === "r76-inner")
    .map((f) => ({ id: f.id, tag: f.ev.tag }));
  assert.deepEqual(liveTags, [
    { id: `${BOOT}.${beforeSeq + 1}`, tag: "r76-outer" },
    { id: `${BOOT}.${beforeSeq + 2}`, tag: "r76-inner" },
  ]);
});

test("断线重连回归：Web 与 Native 同步断线、错过混合事件后凭 Last-Event-ID 续传零状态倒流，错 boot 一致降级重放", async () => {
  const liveRun = {
    id: "r-recon-1",
    sessionId: "s-recon-1",
    startedAt: Date.now(),
    ended: false,
    log: [
      { type: "run_start", runId: "r-recon-1", sessionId: "s-recon-1", text: "prompt" },
      { type: "delta", runId: "r-recon-1", sessionId: "s-recon-1", text: "snap-body" },
    ],
  };
  bindBusQueuePort({
    flushPending: () => {},
    replayableRuns: () => [liveRun],
    snapshot: () => ({ runs: [{ id: liveRun.id, permMode: "default" }], queue: [], permissionMode: "default" }),
  });

  // 1) 首连获取各自 cursor 后模拟双端断线
  const w1 = makeMockRes();
  await routeBus(makeMockReq("GET", "/api/events"), w1, new URL("http://127.0.0.1/api/events"), "/api/events");
  const n1 = makeMockRes();
  await routeNative(makeMockReq("GET", "/api/native/events"), n1, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");
  await tick(25);
  const wCursor = w1.sseFrames().findLast((f) => f.ev?.type === "sync").id;
  const nCursor = n1.sseFrames().findLast((f) => f.ev?.type === "sync").id;
  assert.equal(wCursor, nCursor, "Web 与 Native 初始 sync 游标应一致");
  w1.destroy();
  n1.destroy();

  // 2) 断线窗口内发布混合事件（含历史 state、全局 perm_mode、局部 perm_mode、会话元数据）
  publish({ type: "session_meta", op: "rename", sessionId: "s-recon-1", title: "AfterDisconnect" });
  publish({ type: "state", runs: [{ id: liveRun.id, permMode: "bypassPermissions" }], queue: [] });
  publish({ type: "perm_mode", mode: "bypassPermissions" });
  publish({ type: "perm_mode", sessionId: "s-recon-1", mode: "plan" });

  // 3) 仅保留非活跃 run 以验证两路直接走 ring 续传（不触发 Native 无基线降级）
  bindBusQueuePort({
    flushPending: () => {},
    replayableRuns: () => [],
    snapshot: () => ({ runs: [], queue: [], permissionMode: "default" }),
  });

  const w2 = makeMockRes();
  await routeBus(makeMockReq("GET", "/api/events", { "last-event-id": wCursor }), w2, new URL("http://127.0.0.1/api/events"), "/api/events");
  const n2 = makeMockRes();
  await routeNative(makeMockReq("GET", "/api/native/events", { "last-event-id": nCursor }), n2, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");
  await tick(25);
  w2.destroy();
  n2.destroy();

  const w2Frames = w2.sseFrames();
  const n2Frames = n2.sseFrames();
  assert.equal(w2Frames[0].ev.resume, true);
  assert.equal(n2Frames[0].ev.resume, true);
  assert.equal(w2Frames[0].ev.busSeq, n2Frames[0].ev.busSeq);
  assert.equal(w2Frames.some((f) => f.ev?.type === "session_meta" && f.ev.title === "AfterDisconnect"), true);
  assert.equal(n2Frames.some((f) => f.ev?.type === "session_meta" && f.ev.title === "AfterDisconnect"), true);
  assert.equal(w2Frames.some((f) => f.ev?.type === "perm_mode" && f.ev.sessionId === "s-recon-1"), true);
  assert.equal(n2Frames.some((f) => f.ev?.type === "perm_mode" && f.ev.sessionId === "s-recon-1"), true);
  assert.equal(w2Frames.some((f) => f.ev?.type === "perm_mode" && !f.ev.sessionId && !f.ev.runId), false);
  assert.equal(n2Frames.some((f) => f.ev?.type === "perm_mode" && !f.ev.sessionId && !f.ev.runId), false);
  assert.equal(w2Frames.some((f) => f.ev?.type === "state"), false);
  assert.equal(n2Frames.some((f) => f.ev?.type === "state"), false);

  // 4) 重启换 boot 后重连：两路一致降级为 resume=false 并从 replayableRuns 重放
  bindBusQueuePort({
    flushPending: () => {},
    replayableRuns: () => [liveRun],
    snapshot: () => ({ runs: [{ id: liveRun.id }], queue: [], permissionMode: "default" }),
  });
  const staleBootCursor = "oldboot123.1";
  const w3 = makeMockRes();
  await routeBus(makeMockReq("GET", "/api/events", { "last-event-id": staleBootCursor }), w3, new URL("http://127.0.0.1/api/events"), "/api/events");
  const n3 = makeMockRes();
  await routeNative(makeMockReq("GET", "/api/native/events", { "last-event-id": staleBootCursor }), n3, new URL("http://127.0.0.1/api/native/events"), "/api/native/events");
  await tick(25);
  w3.destroy();
  n3.destroy();

  assert.equal(w3.sseFrames()[0].ev.resume, false);
  assert.equal(n3.sseFrames()[0].ev.resume, false);
  assert.equal(w3.sseFrames().some((f) => f.ev?.text === "snap-body"), true);
  assert.equal(n3.raw().includes("snap-body"), true);
});

test("边界约束：bus.mjs 零反向依赖且不吸收 Native 编码器，gateway/gw 无 .md 文档", () => {
  const busSrc = fs.readFileSync(path.join(GW_DIR, "bus.mjs"), "utf8");
  const lex = scanJsModule(busSrc);
  const staticSpecs = [...lex.staticImportLines.keys()];
  const dynSpecs = lex.dynamicImports.map((d) => String(d.specifier || d.expr || ""));
  const allSpecs = [...staticSpecs, ...dynSpecs];
  assert.equal(allSpecs.some((s) => s.includes("native.mjs")), false, "bus.mjs 不得导入 native.mjs");
  assert.equal(allSpecs.some((s) => s.includes("queue.mjs")), false, "bus.mjs 不得反向导入 queue.mjs");
  assert.equal(allSpecs.some((s) => s.includes("ui-blocks")), false, "bus.mjs 不得吸收 ui-blocks 编码器");
  assert.equal(lex.dynamicImports.length, 0, "bus.mjs 不得引入动态导入");

  const mdFiles = fs.readdirSync(GW_DIR).filter((f) => f.endsWith(".md"));
  assert.deepEqual(mdFiles, [], "gateway/gw/ 内禁止存在任何 .md 文件");
});
