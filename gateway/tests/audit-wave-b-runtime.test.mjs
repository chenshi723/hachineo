import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");

test("P1-08: relocateTree rewrites bare line-end package paths in dpkg .list", async () => {
  const { relocateTree } = await import("../gw/comp-relocate.mjs");
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "waveb-reloc-"));
  try {
    const infoDir = path.join(dir, "var", "lib", "dpkg", "info");
    fs.mkdirSync(infoDir, { recursive: true });
    const listFile = path.join(infoDir, "demo.list");
    fs.writeFileSync(listFile, [
      "/.",
      "/data",
      "/data/data",
      "/data/data/cc.codroid",
      "/data/data/cc.codroid/files",
      "/data/data/cc.codroid/files/usr/bin/demo",
      "",
    ].join("\n"));
    await relocateTree(dir, "cc.codroid", "ha.chi.neo");
    const after = fs.readFileSync(listFile, "utf8").split("\n");
    assert.ok(after.includes("/data/data/ha.chi.neo"), "bare line-end pkg path should be rewritten");
    assert.ok(after.includes("/data/data/ha.chi.neo/files/usr/bin/demo"));
    assert.ok(!after.some((l) => l.includes("cc.codroid")), "no stale upstream pkg left in .list");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("P1-11: queue.record coalesces tool_update by id and trims oversized input/output", async () => {
  const { runEmit } = await import("../gw/queue.mjs");
  (await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();
  const run = { id: "r-waveb-log", sessionId: "s-waveb-log", log: [], ended: false, lastEvAt: 0 };
  const bigStr = "A".repeat(90 * 1024);
  const bigOut = "B".repeat(300 * 1024);
  runEmit(run, { type: "tool_update", id: "t1", status: "running", input: { body: bigStr } });
  runEmit(run, { type: "tool_update", id: "t1", status: "running", output: bigOut });
  runEmit(run, { type: "tool_update", id: "t1", status: "completed", output: "final-tail" });

  const upd = run.log.filter((e) => e.type === "tool_update" && e.id === "t1");
  assert.equal(upd.length, 1, "tool_update for same id should coalesce in place");
  assert.equal(upd[0].status, "completed");
  assert.equal(upd[0].output, "final-tail");
  assert.equal(upd[0].inputCut, true, "oversized tool_update input should be trimmed");
  assert.ok(upd[0].input.body.length < bigStr.length);
});

test("P1-14: endRun deletes run from RUNS before END_HOOKS execute", async () => {
  const { RUNS } = await import("../gw/runs.mjs");
  const { END_HOOKS, endRun } = await import("../gw/queue.mjs");
  (await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();
  let sawInRuns = null;
  let sawEnded = null;
  const hook = (r) => {
    if (r.id === "r-waveb-order") {
      sawInRuns = RUNS.has(r.id);
      sawEnded = r.ended;
    }
  };
  END_HOOKS.push(hook);
  try {
    const run = { id: "r-waveb-order", sessionId: null, text: "hi", log: [], ended: false, startedAt: Date.now() };
    RUNS.set(run.id, run);
    endRun(run, { resultText: "ok" });
    assert.equal(sawInRuns, false, "RUNS must not still contain ended run during END_HOOKS");
    assert.equal(sawEnded, true, "run.ended must be true before END_HOOKS");
  } finally {
    const idx = END_HOOKS.indexOf(hook);
    if (idx >= 0) END_HOOKS.splice(idx, 1);
  }
});

test("P1-19: START_GUARDS throwing exception fails closed and holds item instead of starting or dropping", async () => {
  const { QUEUE, START_GUARDS, pump, runnableQueueCount } = await import("../gw/queue.mjs");
  (await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();
  const guard = (q) => {
    if (q.id === "r-waveb-guard") throw new Error("simulated guard failure");
    return true;
  };
  START_GUARDS.push(guard);
  const item = { id: "r-waveb-guard", message: "hello", sessionId: null, at: Date.now(), held: false };
  QUEUE.push(item);
  try {
    assert.equal(runnableQueueCount(), 0, "throwing guard must not count item as runnable");
    assert.equal(item.held, false, "runnableQueueCount must not mutate held");
    pump();
    assert.ok(QUEUE.includes(item), "item must not be silently dropped on guard exception");
    assert.equal(item.held, true, "item must be held Fail-Closed on guard exception");
  } finally {
    const gi = START_GUARDS.indexOf(guard);
    if (gi >= 0) START_GUARDS.splice(gi, 1);
    const qi = QUEUE.indexOf(item);
    if (qi >= 0) QUEUE.splice(qi, 1);
  }
});

test("P1-15: crashguard does NOT exit on arbitrary non-stdio EPIPE", async () => {
  const guardPath = path.join(GW_DIR, "crashguard.mjs");
  const res = await new Promise((resolve) => {
    const c = spawn(process.execPath, [
      "--input-type=module",
      "-e",
      `import { installCrashGuard } from ${JSON.stringify(guardPath)};
       installCrashGuard();
       setTimeout(() => {
         const err = Object.assign(new Error("socket epipe"), { code: "EPIPE", syscall: "write", fd: 42 });
         throw err;
       }, 10);
       setTimeout(() => { console.log("SURVIVED_NON_STDIO_EPIPE"); process.exit(0); }, 120);`,
    ], { env: process.env, stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    c.stdout.on("data", (d) => { out += d; });
    c.on("close", (code) => resolve({ code, out }));
  });
  assert.equal(res.code, 0);
  assert.match(res.out, /SURVIVED_NON_STDIO_EPIPE/);
});

test("P1-29: integrity single-fd anchor/seal/check detects mid-run prefix edit and external edit", async () => {
  const { sessionAnchor, sealSession, checkSession, forgetSeal } = await import("../gw/integrity.mjs");
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "waveb-integ-"));
  const sid = "waveb-integ-" + Date.now();
  const f = path.join(dir, sid + ".jsonl");
  try {
    fs.writeFileSync(f, '{"type":"user","text":"v1"}\n');
    const base = sessionAnchor(f);
    assert.ok(base && base.size > 0 && base.hash.length === 64);
    fs.appendFileSync(f, '{"type":"assistant","text":"ok"}\n');
    sealSession(sid, f, { base });
    assert.equal(checkSession(sid, f), null, "clean append should verify clean");

    // Mutate prefix before base.size -> must flag edited
    fs.writeFileSync(f, '{"type":"user","text":"XX"}\n{"type":"assistant","text":"ok"}\n');
    sealSession(sid, f, { base });
    assert.equal(checkSession(sid, f), "edited");
  } finally {
    forgetSeal(sid);
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("P2-15: zipReadCore rejects truncated central dir and spoofed stored csize > max", async () => {
  const { zipReadCore } = await import("../gw/zipcore.mjs");
  const fail = (code) => Object.assign(new Error(code), { zipCode: code });

  assert.throws(() => zipReadCore(Buffer.from("tiny"), 1024, fail), { zipCode: "notZip" });

  // Build minimal valid EOCD pointing to out-of-bounds central directory
  const badEocd = Buffer.alloc(22);
  badEocd.writeUInt32LE(0x06054b50, 0);
  badEocd.writeUInt16LE(1, 10);
  badEocd.writeUInt32LE(999, 16);
  assert.throws(() => zipReadCore(badEocd, 1024, fail), { zipCode: "badDir" });

  // Stored entry with usize=0 but csize=5000 exceeding max=100
  const name = Buffer.from("a.txt");
  const payload = Buffer.alloc(5000, 0x41);
  const lfh = Buffer.alloc(30 + name.length);
  lfh.writeUInt32LE(0x04034b50, 0);
  lfh.writeUInt16LE(0, 8); // stored
  lfh.writeUInt32LE(payload.length, 18); // csize
  lfh.writeUInt32LE(0, 22); // spoofed usize=0
  lfh.writeUInt16LE(name.length, 26);
  name.copy(lfh, 30);

  const cdh = Buffer.alloc(46 + name.length);
  cdh.writeUInt32LE(0x02014b50, 0);
  cdh.writeUInt16LE(0, 10); // stored
  cdh.writeUInt32LE(payload.length, 20); // csize
  cdh.writeUInt32LE(0, 24); // spoofed usize=0
  cdh.writeUInt16LE(name.length, 28);
  cdh.writeUInt32LE(0, 42); // local header offset
  name.copy(cdh, 46);

  const cdOff = lfh.length + payload.length;
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(1, 8);
  eocd.writeUInt16LE(1, 10);
  eocd.writeUInt32LE(cdh.length, 12);
  eocd.writeUInt32LE(cdOff, 16);

  const zipBuf = Buffer.concat([lfh, payload, cdh, eocd]);
  assert.throws(() => zipReadCore(zipBuf, 100, fail), { zipCode: "tooBig" });
});
