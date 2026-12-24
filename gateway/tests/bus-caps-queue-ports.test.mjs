// R-50：bus.mjs / caps.mjs 队列只读与冲刷端口独立加载、同步契约与未绑定防误判空闲回归测试
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { scanJsModule } from "../../scripts/gw-lint.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const SERVER_PATH = path.resolve(HERE, "..", "server.mjs");

function runNodeSub(script) {
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
    encoding: "utf8",
    env: { ...process.env, CCAPP_TEST: "1" },
  });
  assert.equal(r.status, 0, `subprocess failed:\nSTDOUT:\n${r.stdout}\nSTDERR:\n${r.stderr}`);
}

test("独立加载 bus.mjs：未绑定队列端口时发布/探活正常，冲刷/回放/状态全部显式拒绝，装配同步端口后正常工作", () => {
  const busUrl = pathToFileURL(path.join(GW_DIR, "bus.mjs")).href;
  runNodeSub(`
    import assert from "node:assert/strict";
    import { EventEmitter } from "node:events";
    const bus = await import(${JSON.stringify(busUrl)});

    assert.equal(bus.isBusQueuePortBound(), false, "独立加载 bus.mjs 不得隐式加载或绑定 queue.mjs");

    // 1) 纯事件发布与探活不依赖队列端口
    const seen = [];
    const off = bus.onPublish((ev, seq) => seen.push({ ev, seq }));
    bus.publish({ type: "delta", text: "solo" });
    off();
    assert.equal(seen.length, 1);
    assert.equal(bus.currentSeq(), seen[0].seq);

    let pingBody = "";
    const pingRes = { writeHead() {}, end(s) { pingBody = String(s || ""); } };
    await bus.routeBus({ method: "GET", headers: {} }, pingRes, new URL("http://127.0.0.1/api/bus/ping?cid=missing&n=1"), "/api/bus/ping");
    assert.equal(JSON.parse(pingBody).attached, false);

    // 2) 未绑定时 flushAllPending / getBusReplay / GET /api/state / GET /api/events 全部 fail-closed，绝不返回空快照
    assert.throws(() => bus.flushAllPending(), (e) => e.code === "BUS_QUEUE_PORT_UNBOUND" && e.status === 503);
    assert.throws(() => bus.getBusReplay(""), (e) => e.code === "BUS_QUEUE_PORT_UNBOUND" && e.status === 503);

    let stateHeaderSent = false;
    const stateRes = { writeHead() { stateHeaderSent = true; }, end() {} };
    await assert.rejects(
      () => bus.routeBus({ method: "GET", headers: {} }, stateRes, new URL("http://127.0.0.1/api/state"), "/api/state"),
      (e) => e.code === "BUS_QUEUE_PORT_UNBOUND" && e.status === 503,
    );
    assert.equal(stateHeaderSent, false);

    let sseHeaderSent = false;
    const sseRes = Object.assign(new EventEmitter(), {
      destroyed: false, writableEnded: false, writableLength: 0,
      socket: { setNoDelay() {} },
      writeHead() { sseHeaderSent = true; },
      write() { return true; },
      destroy() { this.destroyed = true; },
    });
    const sseReq = Object.assign(new EventEmitter(), { method: "GET", headers: {} });
    await assert.rejects(
      () => bus.routeBus(sseReq, sseRes, new URL("http://127.0.0.1/api/events"), "/api/events"),
      (e) => e.code === "BUS_QUEUE_PORT_UNBOUND" && e.status === 503,
    );
    assert.equal(sseHeaderSent, false, "未绑定端口时绝不可先发 200 SSE 头");

    // 3) 非法或异步端口必须被拒绝
    assert.throws(() => bus.bindBusQueuePort({}), TypeError);
    bus.bindBusQueuePort({
      flushPending: async () => {},
      replayableRuns: () => [],
      snapshot: () => ({ runs: [], queue: [] }),
    });
    assert.throws(() => bus.flushAllPending(), (e) => e.code === "BUS_QUEUE_PORT_ASYNC");

    bus.bindBusQueuePort({
      flushPending: () => {},
      replayableRuns: async () => [],
      snapshot: () => ({ runs: [], queue: [] }),
    });
    assert.throws(() => bus.getBusReplay(""), (e) => e.code === "BUS_QUEUE_PORT_INVALID");

    bus.bindBusQueuePort({
      flushPending: () => {},
      replayableRuns: () => [],
      snapshot: async () => ({ runs: [], queue: [] }),
    });
    assert.throws(() => bus.getBusReplay(""), (e) => e.code === "BUS_QUEUE_PORT_INVALID");

    // 4) 绑定合法同步端口后，flush / replay / /api/state / /api/events 全部按注入数据同步工作
    let flushed = 0;
    const fakeRun = { id: "r-port-1", sessionId: "s-port-1", startedAt: 100, log: [{ type: "run_start", runId: "r-port-1" }] };
    bus.bindBusQueuePort({
      flushPending: () => { flushed++; },
      replayableRuns: () => [fakeRun],
      snapshot: () => ({ runs: [{ id: "r-port-1" }], queue: [{ id: "q-1" }] }),
    });
    assert.equal(bus.isBusQueuePortBound(), true);

    const rep = bus.getBusReplay("");
    assert.equal(flushed, 1);
    assert.equal(rep.runs.length, 1);
    assert.equal(rep.runs[0].id, "r-port-1");
    assert.equal(rep.snapshot.queue.length, 1);

    let okState = "";
    const okStateRes = { writeHead() {}, end(s) { okState = String(s || ""); } };
    await bus.routeBus({ method: "GET", headers: {} }, okStateRes, new URL("http://127.0.0.1/api/state"), "/api/state");
    const parsed = JSON.parse(okState);
    assert.equal(parsed.runs[0].id, "r-port-1");
    assert.equal(parsed.busBoot, bus.BOOT);

    const chunks = [];
    const okSseRes = Object.assign(new EventEmitter(), {
      destroyed: false, writableEnded: false, writableLength: 0,
      socket: { setNoDelay() {} },
      writeHead() {},
      write(c) { chunks.push(Buffer.isBuffer(c) ? c.toString("utf8") : String(c)); return true; },
      destroy() { this.destroyed = true; this.emit("close"); },
    });
    await bus.routeBus(Object.assign(new EventEmitter(), { method: "GET", headers: {} }), okSseRes, new URL("http://127.0.0.1/api/events"), "/api/events");
    await new Promise((r) => setTimeout(r, 20));
    okSseRes.destroy();
    const text = chunks.join("");
    assert.match(text, /"type":"hello"/);
    assert.match(text, /"r-port-1"/);
    assert.match(text, /"type":"sync"/);

    // 5) 解绑后立即恢复 fail-closed
    bus.bindBusQueuePort(null);
    assert.equal(bus.isBusQueuePortBound(), false);
    assert.throws(() => bus.flushAllPending(), (e) => e.code === "BUS_QUEUE_PORT_UNBOUND");
  `);
});

test("独立加载 caps.mjs：未绑定、抛错或异步端口一律保守报 busy=true，绑定真实 queueStatusSnapshot 后精确反映忙闲与挂起数", () => {
  const capsUrl = pathToFileURL(path.join(GW_DIR, "caps.mjs")).href;
  const queueUrl = pathToFileURL(path.join(GW_DIR, "queue.mjs")).href;
  const runsUrl = pathToFileURL(path.join(GW_DIR, "runs.mjs")).href;
  runNodeSub(`
    import assert from "node:assert/strict";
    const caps = await import(${JSON.stringify(capsUrl)});
    const { RUNS } = await import(${JSON.stringify(runsUrl)});

    async function getStatus() {
      let code = 0, body = "";
      const res = { writeHead(c) { code = c; }, end(s) { body = String(s || ""); } };
      await caps.routeCaps({ method: "GET", headers: {} }, res, new URL("http://127.0.0.1/api/status"), "/api/status");
      return { code, json: JSON.parse(body) };
    }

    assert.equal(caps.isCapsQueuePortBound(), false, "独立加载 caps.mjs 不得隐式加载 queue.mjs");
    assert.equal(RUNS.size, 0);

    // 1) 未绑定端口：RUNS 为空时也绝不可视作空闲
    const sUnbound = await getStatus();
    assert.equal(sUnbound.code, 200);
    assert.equal(sUnbound.json.busy, true, "未绑定队列忙闲端口时绝不可返回 busy:false");
    assert.equal(sUnbound.json.running, 0);

    // 2) 非法入参抛 TypeError
    assert.throws(() => caps.bindCapsQueuePort("bad"), TypeError);

    // 3) 端口抛错 / 返回 Promise / 返回非法结构：均保守判 busy=true
    caps.bindCapsQueuePort(() => { throw new Error("boom"); });
    assert.equal((await getStatus()).json.busy, true, "端口抛错时绝不可视作空闲");

    caps.bindCapsQueuePort(async () => ({ busy: false, queued: 0, held: 0 }));
    assert.equal((await getStatus()).json.busy, true, "异步端口返回 Promise 时绝不可视作空闲");

    caps.bindCapsQueuePort(() => ({ busy: "no", queued: 0, held: 0 }));
    assert.equal((await getStatus()).json.busy, true, "非布尔 busy 返回值绝不可视作空闲");

    // 4) 绑定真实 queue.mjs 提供的只读快照函数（不复制队列）
    const queue = await import(${JSON.stringify(queueUrl)});
    (await import(${JSON.stringify(pathToFileURL(path.join(GW_DIR, "engine-agy-adapter.mjs")).href)})).bindAgyEnginePorts();
    caps.bindCapsQueuePort(queue.queueStatusSnapshot);
    assert.equal(caps.isCapsQueuePortBound(), true);

    const sIdle = await getStatus();
    assert.equal(sIdle.json.busy, false);
    assert.equal(sIdle.json.queued, 0);
    assert.equal(sIdle.json.held, 0);

    queue.QUEUE.push({ id: "q-live", held: false }, { id: "q-held", held: true });
    const sQueued = await getStatus();
    assert.equal(sQueued.json.busy, false);
    assert.equal(sQueued.json.queued, 1);
    assert.equal(sQueued.json.held, 1);

    RUNS.set("r-cap-busy", { id: "r-cap-busy", ended: false });
    const sRun = await getStatus();
    assert.equal(sRun.json.busy, true);
    assert.equal(sRun.json.running, 1);

    RUNS.delete("r-cap-busy");
    queue.QUEUE.length = 0;

    // 5) 解绑后立刻恢复 fail-closed
    caps.bindCapsQueuePort(null);
    assert.equal((await getStatus()).json.busy, true);
  `);
});

test("组装端 server.mjs 同步绑定 bus 与 caps 的队列只读端口，禁止静态或动态 import 回边", () => {
  const serverSrc = fs.readFileSync(SERVER_PATH, "utf8");
  assert.match(serverSrc, /bindBusQueuePort\(queueBusPort\)/);
  assert.match(serverSrc, /bindCapsQueuePort\(queueStatusSnapshot\)/);
  for (const name of ["bus.mjs", "caps.mjs"]) {
    const lex = scanJsModule(fs.readFileSync(path.join(GW_DIR, name), "utf8"));
    const staticSpecs = [...lex.staticImportLines.keys()];
    const dynSpecs = lex.dynamicImports.map((d) => d.specifier || d.expr);
    assert.equal(staticSpecs.some((s) => s.includes("queue.mjs")), false, `${name} 不得静态导入 queue.mjs`);
    assert.equal(dynSpecs.some((s) => String(s).includes("queue.mjs")), false, `${name} 不得动态导入 queue.mjs`);
  }
});
