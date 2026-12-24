import fs from "node:fs";
import { EventEmitter } from "node:events";
import {
  BOOT, bindBusQueuePort, publish, onPublish, currentSeq, getBusReplay,
  registerNativeClient, unregisterNativeClient, writeNativeClient,
  beginNativeReplay, finishNativeReplay, nativeClientCount, routeBus,
} from "../../gateway/gw/bus.mjs";

// 独立加载 bus.mjs 驱动显式装配同步只读测试视图（R-50：不再由 bus.mjs 反向依赖 queue.mjs）
bindBusQueuePort({
  flushPending: () => {},
  replayableRuns: () => [],
  snapshot: () => ({ runs: [], queue: [] }),
});

// Deterministic PRNG (Mulberry32)
function makeRng(seed) {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6D2B79F5) >>> 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

class MockRes extends EventEmitter {
  constructor(id) {
    super();
    this.id = id;
    this.destroyed = false;
    this.writableEnded = false;
    this.writableLength = 0;
    this.nextWriteOk = true;
    this.chunks = [];
    this.socket = { setNoDelay() {} };
  }
  writeHead() {}
  setHeader() {}
  write(buf) {
    if (this.destroyed || this.writableEnded) return false;
    const b = Buffer.isBuffer(buf) ? buf : Buffer.from(buf);
    this.writableLength += b.length;
    if (this.recordChunks) this.chunks.push(b.toString("utf8"));
    return this.nextWriteOk;
  }
  end(data) {
    if (data) this.chunks.push(Buffer.isBuffer(data) ? data.toString("utf8") : String(data));
    this.writableEnded = true;
  }
  destroy() {
    if (!this.destroyed) {
      this.destroyed = true;
      this.emit("close");
    }
  }
}

async function pingCid(cid, n = 0) {
  const req = { method: "GET", headers: {} };
  let body = "";
  const res = {
    writeHead() {},
    setHeader() {},
    end(s) { body = Buffer.isBuffer(s) ? s.toString("utf8") : String(s || ""); },
  };
  const u = new URL(`http://127.0.0.1/api/bus/ping?cid=${encodeURIComponent(cid)}&n=${n}`);
  await routeBus(req, res, u, "/api/bus/ping");
  return JSON.parse(body);
}

async function openWebClient(id) {
  const req = new EventEmitter();
  req.method = "GET";
  req.headers = { "last-event-id": `${BOOT}.${currentSeq()}` };
  const res = new MockRes(id);
  res.recordChunks = true;
  const u = new URL("http://127.0.0.1/api/events");
  await routeBus(req, res, u, "/api/events");
  // Wait a microtask tick for hello+sync write
  await new Promise((r) => setImmediate(r));
  return { req, res };
}

async function main() {
  const [inPath, prodOutPath, metaPath] = process.argv.slice(2);
  const rng = makeRng(20261215);
  const inLines = [];
  const prodLines = [];
  const labels = [];

  inLines.push(`INIT\t${BOOT}`);

  // =========================================================================
  // PHASE 1: Ring Buffer + Eviction (RING_MAX=4000 & RING_BYTES=32MiB) + Replay + perm_mode
  // =========================================================================
  const evTypes = ["delta", "state", "perm_mode_global", "perm_mode_scoped_sid", "perm_mode_scoped_run", "run_start", "run_end", "tool_use", "tool_result", "session_gone", "other"];

  function pubEv(kind, payloadSize = 0) {
    let ev, leanType, isGlobPm = 0;
    const pad = payloadSize > 0 ? "x".repeat(payloadSize) : "";
    if (kind === "perm_mode_global") {
      ev = { type: "perm_mode", mode: "bypassPermissions" };
      leanType = "perm_mode";
      isGlobPm = 1;
    } else if (kind === "perm_mode_scoped_sid") {
      ev = { type: "perm_mode", mode: "plan", sessionId: "s1" };
      leanType = "perm_mode";
      isGlobPm = 0;
    } else if (kind === "perm_mode_scoped_run") {
      ev = { type: "perm_mode", mode: "acceptEdits", runId: "r1" };
      leanType = "perm_mode";
      isGlobPm = 0;
    } else if (kind === "perm_mode_ws_sid") {
      ev = { type: "perm_mode", mode: "plan", sessionId: "   " };
      leanType = "perm_mode";
      isGlobPm = 0;
    } else {
      ev = { type: kind, text: pad || "hi" };
      leanType = kind;
    }
    const nextSeq = currentSeq() + 1;
    const byteLen = Buffer.byteLength(`id: ${BOOT}.${nextSeq}\ndata: ${JSON.stringify(ev)}\n\n`);
    publish(ev);
    inLines.push(`PUB\t${leanType}\t${byteLen}\t${isGlobPm}`);
  }

  function queryReplay(label, lastId) {
    const r = getBusReplay(lastId);
    const seqs = r.catchupEvents.length ? r.catchupEvents.map((x) => x.seq).join(",") : "EMPTY";
    inLines.push(`REPLAY\t${lastId}`);
    prodLines.push(`${r.seq}|${r.resume ? 1 : 0}|${r.catchupEvents.length}|${seqs}`);
    labels.push(`RING:${label}`);
  }

  // Empty ring queries (seq=0)
  queryReplay("empty_zero", `${BOOT}.0`);
  queryReplay("empty_one", `${BOOT}.1`);
  queryReplay("empty_blank", "");
  queryReplay("empty_wrong_boot", "otherboot.0");

  // Publish 4,250 mixed events (crossing RING_MAX = 4000!) and run 2,000 replay queries
  let queryCount = 0;
  for (let i = 1; i <= 4250; i++) {
    const kind = i === 10 ? "perm_mode_ws_sid" : evTypes[Math.floor(rng() * evTypes.length)];
    pubEv(kind, i % 500 === 0 ? 4096 : 0);
    // Dense boundary checks near start, mid, and RING_MAX=4000 wraparound!
    if (i <= 30 || (i >= 3995 && i <= 4015) || i % 3 === 0) {
      const s = currentSeq();
      const firstEst = Math.max(1, s - 4000 + 1);
      let lid;
      const pick = queryCount % 12;
      if (pick === 0) lid = `${BOOT}.${s}`;
      else if (pick === 1) lid = `${BOOT}.${s + 1}`;
      else if (pick === 2) lid = `${BOOT}.${Math.max(0, firstEst - 2)}`;
      else if (pick === 3) lid = `${BOOT}.${Math.max(0, firstEst - 1)}`;
      else if (pick === 4) lid = `${BOOT}.${firstEst}`;
      else if (pick === 5) lid = `${BOOT}.0`;
      else if (pick === 6) lid = `wrongboot.${s}`;
      else if (pick === 7) lid = `${BOOT}.00${Math.max(0, s - 1)}`; // leading zeros!
      else if (pick === 8) lid = "malformed";
      else if (pick === 9) lid = `${BOOT}.99999999999999999999`; // huge number!
      else {
        const randSince = Math.max(0, s - Math.floor(rng() * 50));
        lid = `${BOOT}.${randSince}`;
      }
      queryReplay(`ring_i${i}_p${pick}`, lid);
      queryCount++;
    }
  }

  // Trigger RING_BYTES = 32 MiB eviction with 12 x 4 MiB events + 1 x 35 MiB oversized event!
  for (let k = 0; k < 12; k++) {
    pubEv(k % 3 === 0 ? "state" : "delta", 4 * 1024 * 1024);
    const s = currentSeq();
    for (let d = 0; d <= 10; d++) {
      queryReplay(`bytes4m_k${k}_d${d}`, `${BOOT}.${Math.max(0, s - d)}`);
    }
  }
  // Single oversized 35 MiB event (> 32 MiB cap, must keep at least 1 entry!)
  pubEv("delta", 35 * 1024 * 1024);
  {
    const s = currentSeq();
    queryReplay("oversize_s_minus_2", `${BOOT}.${s - 2}`);
    queryReplay("oversize_s_minus_1", `${BOOT}.${s - 1}`);
    queryReplay("oversize_s", `${BOOT}.${s}`);
  }
  // One tiny event after 35 MiB -> evicts the 35 MiB entry leaving just the tiny entry
  pubEv("delta", 10);
  {
    const s = currentSeq();
    queryReplay("after_oversize_s_minus_2", `${BOOT}.${s - 2}`);
    queryReplay("after_oversize_s_minus_1", `${BOOT}.${s - 1}`);
    queryReplay("after_oversize_s", `${BOOT}.${s}`);
  }

  // =========================================================================
  // PHASE 2: CID Uniqueness/Disjointness & Client Quota Eviction (1,000 ops crossing cidSeq=829!)
  // =========================================================================
  const liveWeb = new Map();
  const liveNative = new Map();
  const allWebCids = new Set();
  const allNativeCids = new Set();
  let cidCollisions = 0;
  let nextConnId = 1;

  for (let step = 0; step < 1000; step++) {
    const r = rng();
    if (r < 0.55) {
      const id = nextConnId++;
      const { req, res } = await openWebClient(id);
      const cid = res.__cid;
      if (allWebCids.has(cid) || allNativeCids.has(cid)) cidCollisions++;
      allWebCids.add(cid);
      liveWeb.set(id, { req, res });
      // Prune any evicted destroyed entries from our local tracker
      for (const [k, v] of [...liveWeb.entries()]) if (v.res.destroyed) liveWeb.delete(k);
      inLines.push(`REG_WEB\t${id}`);
      prodLines.push(`${liveWeb.size}|${nativeClientCount()}|${cid}`);
      labels.push(`QUOTA:reg_web_${step}`);
    } else if (r < 0.85) {
      const id = nextConnId++;
      const res = new MockRes(id);
      const cid = registerNativeClient(res);
      if (allWebCids.has(cid) || allNativeCids.has(cid)) cidCollisions++;
      allNativeCids.add(cid);
      liveNative.set(id, res);
      for (const [k, v] of [...liveNative.entries()]) if (v.destroyed) liveNative.delete(k);
      inLines.push(`REG_NATIVE\t${id}`);
      prodLines.push(`${liveWeb.size}|${nativeClientCount()}|${cid}`);
      labels.push(`QUOTA:reg_native_${step}`);
    } else {
      // Drop a random live web or native client
      const pool = [...liveWeb.keys(), ...liveNative.keys()];
      if (pool.length > 0) {
        const id = pool[Math.floor(rng() * pool.length)];
        if (liveWeb.has(id)) {
          liveWeb.get(id).res.destroy();
          liveWeb.delete(id);
        } else if (liveNative.has(id)) {
          unregisterNativeClient(liveNative.get(id));
          liveNative.delete(id);
        }
        inLines.push(`DROP_CONN\t${id}`);
        prodLines.push(`${liveWeb.size}|${nativeClientCount()}`);
        labels.push(`QUOTA:drop_${step}`);
      }
    }
  }
  // Clean up all clients before Phase 3
  for (const v of liveWeb.values()) v.res.destroy();
  for (const v of liveNative.values()) unregisterNativeClient(v);
  liveWeb.clear();
  liveNative.clear();

  // =========================================================================
  // PHASE 3: Backpressure Accounting (fixedBusWrite / drain) & /api/bus/ping Honesty (1,000+ ops)
  // =========================================================================
  const LIVE_MAX = 8 << 20;
  const REPLAY_MAX = 64 << 20;

  async function runConnScenario(tag, replaying, queuedStart, ops) {
    const res = new MockRes(9999);
    const cid = registerNativeClient(res);
    if (replaying) beginNativeReplay(res);
    else if (queuedStart) {
      res.__q = [];
      res.__qb = 0;
      res.__inflightBytes = 0;
    }
    inLines.push(`CONN_RESET\t${replaying ? 1 : 0}\t${replaying || queuedStart ? 1 : 0}`);

    let drainPromise = null;
    for (let oi = 0; oi < ops.length; oi++) {
      const op = ops[oi];
      if (op.t === "WRITE") {
        res.nextWriteOk = op.ok;
        const buf = Buffer.alloc(op.len, 0x61);
        writeNativeClient(res, buf);
        const kept = !res.destroyed;
        const queued = (res.__qb || 0) + (res.__inflightBytes || 0);
        inLines.push(`CONN_WRITE\t${op.len}\t${op.ok ? 1 : 0}`);
        prodLines.push(`${kept ? 1 : 0}|${res.destroyed ? 1 : 0}|${res.writableLength}|${queued}`);
        labels.push(`BP:${tag}_w${oi}`);
      } else if (op.t === "PING") {
        res.nextWriteOk = op.ok;
        const r = await pingCid(cid, 0);
        inLines.push(`CONN_PING\t29\t${op.ok ? 1 : 0}`);
        prodLines.push(`${r.attached ? 1 : 0}|${r.writable}|${r.queued}`);
        labels.push(`BP:${tag}_ping${oi}`);
      } else if (op.t === "FLUSH_W") {
        const d = Math.min(res.writableLength, op.n);
        res.writableLength -= d;
        inLines.push(`CONN_FLUSH_W\t${op.n}`);
      }
    }
    unregisterNativeClient(res);
  }

  // Targeted CE-3b: single direct write exceeding LIVE_MAX (8 MiB + 1 byte)
  await runConnScenario("ce3b_direct_oversize", false, false, [
    { t: "WRITE", len: LIVE_MAX + 1, ok: true },
    { t: "PING", ok: true },
  ]);
  // Targeted CE-5: native replay 9 MiB (> LIVE_MAX, <= REPLAY_MAX) must survive!
  await runConnScenario("ce5_native_replay_9m", true, true, [
    { t: "WRITE", len: 9 * 1024 * 1024, ok: true },
    { t: "PING", ok: true },
    { t: "WRITE", len: 56 * 1024 * 1024, ok: true }, // 65 MiB > REPLAY_MAX -> destroys!
    { t: "PING", ok: true },
  ]);
  // Targeted CE-6: ping pushing writableLength over LIVE_MAX must report attached: false!
  await runConnScenario("ce6_ping_triggers_destroy", false, false, [
    { t: "WRITE", len: LIVE_MAX - 10, ok: true },
    { t: "PING", ok: true }, // +29 bytes > LIVE_MAX -> destroys!
  ]);
  // Targeted CE-6b: ping pushing queued over LIVE_MAX must report attached: false!
  await runConnScenario("ce6_queued_ping_destroy", false, true, [
    { t: "WRITE", len: LIVE_MAX - 10, ok: false },
    { t: "PING", ok: false },
  ]);

  // 250 randomized backpressure/ping traces (~1,000+ operations)
  for (let t = 0; t < 250; t++) {
    const rep = rng() < 0.35;
    const qst = rep || rng() < 0.35;
    const ops = [];
    const nOps = 3 + Math.floor(rng() * 5);
    for (let j = 0; j < nOps; j++) {
      const r = rng();
      if (r < 0.65) {
        const lenChoices = [64, 4096, 1 << 20, 4 << 20, (8 << 20) - 20, 8 << 20, (8 << 20) + 100, 20 << 20];
        const len = lenChoices[Math.floor(rng() * lenChoices.length)];
        ops.push({ t: "WRITE", len, ok: rng() < 0.7 });
      } else if (r < 0.85) {
        ops.push({ t: "PING", ok: rng() < 0.7 });
      } else {
        ops.push({ t: "FLUSH_W", n: Math.floor(rng() * (4 << 20)) });
      }
    }
    await runConnScenario(`rand_bp_${t}`, rep, qst, ops);
  }

  // Targeted CE-3a: inflight + queued > cap during live drainClientQueue!
  let ce3aDestroyed = false;
  let ce3aPingQueued = -1;
  {
    const res = new MockRes(8888);
    const cid = registerNativeClient(res);
    beginNativeReplay(res);
    // Queue 2 chunks of 35 MiB each? No, 2 chunks of 30 MiB (total 60 MiB <= 64 MiB)
    writeNativeClient(res, Buffer.alloc(30 << 20, 0x61));
    writeNativeClient(res, Buffer.alloc(30 << 20, 0x62));
    // Start draining, pause writePaced on first chunk so __inflightBytes = 60 MiB!
    res.nextWriteOk = false;
    const drainP = finishNativeReplay(res);
    await new Promise((r) => setImmediate(r));
    const pingMid = await pingCid(cid, 0);
    ce3aPingQueued = pingMid.queued;
    // Now push another 10 MiB while 60 MiB is inflight -> 70 MiB > 64 MiB -> MUST destroy!
    writeNativeClient(res, Buffer.alloc(10 << 20, 0x63));
    ce3aDestroyed = res.destroyed;
    res.destroy();
    await drainP.catch(() => {});
  }

  // =========================================================================
  // PHASE 4: CE-7a (re-entrant subscriber ordering) & CE-7b (JSON.stringify throw)
  // =========================================================================
  // CE-7b: publish throwing on BigInt / circular object
  const seqBeforeThrow = currentSeq();
  const circ = {};
  circ.self = circ;
  let threw = false;
  try { publish(circ); } catch { threw = true; }
  const seqAfterThrow = currentSeq();
  inLines.push(`PUB_THROW\tdelta\t20\t1`);
  prodLines.push(String(seqAfterThrow));
  labels.push("CE7B:stringify_throw_circular");

  // Publish one more valid event after throw and check replay across the gap!
  pubEv("delta", 5);
  queryReplay("CE7B:replay_across_throw_gap", `${BOOT}.${seqBeforeThrow}`);

  // CE-7a: re-entrant subscriber calling publish inside onPublish!
  const { res: webWatch } = await openWebClient(7777);
  webWatch.chunks = [];
  const seqBeforeReent = currentSeq();
  let firedOnce = false;
  const unsub = onPublish((ev, seq) => {
    if (!firedOnce && ev.tag === "outer") {
      firedOnce = true;
      publish({ type: "delta", tag: "inner" });
    }
  });
  publish({ type: "delta", tag: "outer" });
  unsub();
  await new Promise((r) => setImmediate(r));
  const wireSeqs = webWatch.chunks
    .map((c) => {
      const m = c.match(/id: [0-9a-z]+\.(\d+)/);
      return m ? Number(m[1]) : null;
    })
    .filter((x) => x !== null);
  webWatch.destroy();
  inLines.push(`REENTRANT_ORDER\t${seqBeforeReent}`);
  prodLines.push(wireSeqs.join(","));
  labels.push("CE7A:reentrant_subscriber_wire_order");

  fs.writeFileSync(inPath, inLines.join("\n") + "\n", "utf8");
  fs.writeFileSync(prodOutPath, prodLines.join("\n") + "\n", "utf8");
  fs.writeFileSync(metaPath, JSON.stringify({
    boot: BOOT,
    labels,
    cidCollisions,
    webCidCount: allWebCids.size,
    nativeCidCount: allNativeCids.size,
    ce3aPingQueued,
    ce3aDestroyed,
    ce7bThrew: threw,
    ce7bSeqBefore: seqBeforeThrow,
    ce7bSeqAfter: seqAfterThrow,
    ce7aWireSeqs: wireSeqs,
  }, null, 2), "utf8");
  process.exit(0);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
