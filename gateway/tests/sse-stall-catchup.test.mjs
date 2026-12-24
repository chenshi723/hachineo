// 后端 SSE 半开探活、/api/state busSeq 与 /api/events?since= 续传补发回归测试
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import http from "node:http";
import net from "node:net";

const { BOOT, routeBus, publish, sendHeartbeatOnce, isValidBusWhy } = await import("../gw/bus.mjs");
const { runEmit, flushPend, snapshot } = await import("../gw/queue.mjs");
const { RUNS } = await import("../gw/runs.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

const servers = [];
after(() => {
  RUNS.delete("sse-stall-run");
  RUNS.delete("sse-pend-run");
  for (const s of servers) { s.closeAllConnections?.(); s.close(); }
});

async function startBusServer() {
  const s = http.createServer((req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    return routeBus(req, res, u, u.pathname);
  });
  servers.push(s);
  await new Promise((r) => s.listen(0, "127.0.0.1", r));
  return s.address().port;
}

function connectSse(port, reqPath, pauseMs = 0) {
  const sock = net.connect(port, "127.0.0.1", () => sock.write(`GET ${reqPath} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n`));
  let buf = "", closed = false;
  sock.setEncoding("utf8");
  sock.on("data", (d) => { buf += d; });
  sock.on("close", () => { closed = true; });
  if (pauseMs) { sock.pause(); setTimeout(() => sock.resume(), pauseMs); }
  return {
    sock,
    got: () => buf,
    async wait(pred, ms = 10000) {
      const t0 = Date.now();
      while (!pred(buf)) {
        if (Date.now() - t0 > ms || closed) return false;
        await new Promise((r) => setTimeout(r, 15));
      }
      return true;
    },
  };
}

// ── 后端：/api/state busBoot/busSeq、hello.catchup、run.lastEvAt 与边界分支 ────────

test("后端 /api/state 返回 busBoot/busSeq 且不污染 snapshot()，runEmit 与 flushPend 同步刷新 lastEvAt", async () => {
  const port = await startBusServer();
  const t0 = Date.now() - 5000;
  const run = { id: "sse-stall-run", text: "hi", sessionId: "s-lag", startedAt: t0, lastEvAt: t0, log: [], pend: null, pendTimer: null, ended: false, perms: null };
  RUNS.set(run.id, run);
  try {
    const snapRaw = snapshot();
    assert.equal("busSeq" in snapRaw, false, "snapshot() 本身不应夹带 busSeq，避免 publishState 差 1 偏移");
    assert.equal("busBoot" in snapRaw, false);

    const beforeAt = Date.now();
    runEmit(run, { type: "tool_use", id: "t1", name: "Read", input: { path: "/a" } });
    assert.ok(run.lastEvAt >= beforeAt, "runEmit 应同步刷新 run.lastEvAt");

    const r1 = await fetch(`http://127.0.0.1:${port}/api/state`);
    assert.equal(r1.status, 200);
    const s1 = await r1.json();
    assert.equal(s1.busBoot, BOOT);
    assert.equal(typeof s1.busSeq, "number");
    assert.ok(s1.busSeq >= 1);
    const runView = s1.runs.find((x) => x.id === run.id);
    assert.ok(runView && runView.lastEvAt >= beforeAt, "/api/state 的 runInfo 应带出 lastEvAt");

    // 首帧 delta 前沿立即 publish；16ms 尾沿攒批中的后续 delta 尚未 publish，/api/state 不主动冲刷；显式 flushPend 后 busSeq 递增且 lastEvAt 同步推进
    const seqBeforePend = s1.busSeq;
    runEmit(run, { type: "text_delta", text: "第一句" });
    runEmit(run, { type: "text_delta", text: "第二句" });
    assert.ok(run.pend && run.pend.text === "第二句", "16ms 尾沿窗内的后续 delta 应留在 run.pend 合批");
    const stateRes = {
      status: 0,
      body: "",
      writeHead(code) { this.status = code; },
      end(chunk) { this.body = String(chunk || ""); },
    };
    await routeBus({ method: "GET", headers: {} }, stateRes, new URL("http://127.0.0.1/api/state"), "/api/state");
    const sMid = JSON.parse(stateRes.body);
    assert.equal(sMid.busSeq, seqBeforePend + 1, "/api/state 只报已 publish 的真实 busSeq，不主动冲刷 run.pend");
    run.lastEvAt = Date.now() - 50;
    const beforeFlush = Date.now();
    flushPend(run);
    assert.ok(run.lastEvAt >= beforeFlush, "flushPend 应刷新 lastEvAt");
    const sAfter = await (await fetch(`http://127.0.0.1:${port}/api/state`)).json();
    assert.equal(sAfter.busSeq, seqBeforePend + 2);
  } finally {
    flushPend(run);
    RUNS.delete(run.id);
  }
});

test("后端 /api/events?since= 覆盖 catchup=0/N、since>BUS.seq、boot 失配、异常 why 及环溢出回退", async () => {
  const port = await startBusServer();
  const c0 = connectSse(port, "/api/events");
  assert.ok(await c0.wait((b) => b.includes('"type":"sync"')));
  const syncMatch = /id: ([0-9a-z]+\.\d+)\ndata: \{"type":"sync"\}/.exec(c0.got());
  assert.ok(syncMatch, "首次连接 tail sync 必须保持既有 id+data 格式");
  const cursor0 = syncMatch[1];
  const seq0 = Number(cursor0.split(".")[1]);
  c0.sock.destroy();

  // 1) 无积压续传：catchup === 0
  const cZero = connectSse(port, `/api/events?since=${encodeURIComponent(cursor0)}&why=vis`);
  assert.ok(await cZero.wait((b) => b.includes('"type":"sync"')));
  const hZero = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(cZero.got())[1]);
  cZero.sock.destroy();
  assert.equal(hZero.resume, true);
  assert.equal(hZero.catchup, 0);
  assert.equal(hZero.busSeq, seq0);

  // 2) 制造 3 条积压事件再续传（含异常 why 参数过滤验证）：catchup === 3
  publish({ type: "tool_use", runId: "r-x", id: "u1", name: "Read", input: {} });
  publish({ type: "tool_result", runId: "r-x", id: "u1", ok: true, text: "done" });
  publish({ type: "text_delta", runId: "r-x", text: "ok" });

  const cCatch = connectSse(port, `/api/events?since=${encodeURIComponent(cursor0)}&why=bad%0ainjection`);
  assert.ok(await cCatch.wait((b) => b.includes('"type":"sync"')));
  const rawCatch = cCatch.got();
  cCatch.sock.destroy();
  const hCatch = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(rawCatch)[1]);
  assert.equal(hCatch.resume, true);
  assert.equal(hCatch.catchup, 3);
  assert.equal(hCatch.busSeq, seq0 + 3);
  assert.ok(rawCatch.includes('"type":"tool_use"'));
  assert.ok(rawCatch.includes('"type":"tool_result"'));
  assert.ok(rawCatch.includes('"type":"text_delta"'));

  // 3) 未来游标 since > BUS.seq：不得误判 resume:true
  const cFuture = connectSse(port, `/api/events?since=${encodeURIComponent(`${BOOT}.${seq0 + 999}`)}&why=lag`);
  assert.ok(await cFuture.wait((b) => b.includes('"type":"sync"')));
  const hFuture = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(cFuture.got())[1]);
  cFuture.sock.destroy();
  assert.equal(hFuture.resume, false);
  assert.equal("catchup" in hFuture, false);

  // 4) boot 不匹配：resume === false 且不带 catchup
  const cBoot = connectSse(port, "/api/events?since=oldboot0.1&why=boot");
  assert.ok(await cBoot.wait((b) => b.includes('"type":"sync"')));
  const hBoot = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(cBoot.got())[1]);
  cBoot.sock.destroy();
  assert.equal(hBoot.resume, false);
  assert.equal("catchup" in hBoot, false);

  // 5) 同一 BOOT 下超过 32MB 环被挤出 → 正确回退 resume:false
  const cBeforeOverflow = connectSse(port, "/api/events");
  assert.ok(await cBeforeOverflow.wait((b) => b.includes('"type":"sync"')));
  const curOverflow = /id: ([0-9a-z]+\.\d+)\ndata: \{"type":"sync"\}/.exec(cBeforeOverflow.got())[1];
  cBeforeOverflow.sock.destroy();
  const chunk = "a".repeat(4 << 20);
  for (let i = 0; i < 10; i++) publish({ type: "pad", i, chunk });
  const cEvicted = connectSse(port, `/api/events?since=${encodeURIComponent(curOverflow)}&why=lag`);
  assert.ok(await cEvicted.wait((b) => b.includes('"type":"sync"')));
  const hEvicted = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(cEvicted.got())[1]);
  cEvicted.sock.destroy();
  assert.equal(hEvicted.resume, false, "环挤出后同 boot 旧游标应回退全量重放");
  assert.equal("catchup" in hEvicted, false);
});

test("后端 v0.2.2 探活：hello 带 cid；/api/bus/ping 认得的连接回 attached 并在流上写 pong，断开或未知 cid 回 attached=false", async () => {
  const port = await startBusServer();
  const c = connectSse(port, "/api/events");
  assert.ok(await c.wait((b) => b.includes('"type":"sync"')));
  const hello = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(c.got())[1]);
  assert.match(hello.cid, new RegExp(`^${BOOT}-[0-9a-z]+$`), "hello 应下发本连接的 cid");

  const r1 = await (await fetch(`http://127.0.0.1:${port}/api/bus/ping?cid=${encodeURIComponent(hello.cid)}&n=7`)).json();
  assert.equal(r1.attached, true);
  assert.equal(typeof r1.writable, "number");
  assert.ok(await c.wait((b) => b.includes('data: {"type":"pong","n":7}')), "pong 应写在同一条事件流上");
  assert.ok(!/id: [^\n]*\ndata: \{"type":"pong"/.test(c.got()), "pong 不带 id，不推进续传游标");

  const r2 = await (await fetch(`http://127.0.0.1:${port}/api/bus/ping?cid=nope&n=1`)).json();
  assert.equal(r2.attached, false, "未知 cid → attached=false");
  const r3 = await (await fetch(`http://127.0.0.1:${port}/api/bus/ping?cid=${encodeURIComponent(hello.cid)}&n=abc%0a`)).json();
  assert.equal(r3.attached, true);
  assert.ok(await c.wait((b) => b.includes('data: {"type":"pong","n":0}')), "非法 n 归零，不能注入事件流");

  c.sock.destroy();
  let gone = false;
  for (let i = 0; i < 100 && !gone; i++) {
    await new Promise((r) => setTimeout(r, 20));
    gone = (await (await fetch(`http://127.0.0.1:${port}/api/bus/ping?cid=${encodeURIComponent(hello.cid)}&n=2`)).json()).attached === false;
  }
  assert.ok(gone, "连接断开后同一 cid 应回 attached=false（前端据此立刻 why=gone 重连）");

  const c2 = connectSse(port, "/api/events");
  assert.ok(await c2.wait((b) => b.includes('"type":"sync"')));
  const hello2 = JSON.parse(/data: (\{"type":"hello".*?)\n\n/s.exec(c2.got())[1]);
  assert.notEqual(hello2.cid, hello.cid, "每条连接的 cid 都不同");
  c2.sock.destroy();
});

test("后端 v0.2.2：sendHeartbeatOnce 只发给畅通流、不排入背压队列（排水后也 0 心跳）；isValidBusWhy 放行 gone/nohello 并拦截注入", async () => {
  const makeMockSseRes = () => {
    const res = new EventEmitter();
    res.chunks = [];
    res.backpressured = false;
    res.destroyed = false;
    res.writableEnded = false;
    res.writableLength = 0;
    res.writeHead = () => {};
    res.write = (chunk) => {
      const s = Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
      res.chunks.push(s);
      if (res.backpressured) {
        res.writableLength += Buffer.byteLength(s);
        return false;
      }
      return true;
    };
    res.drain = () => {
      res.backpressured = false;
      res.writableLength = 0;
      res.emit("drain");
    };
    res.destroy = () => {
      if (res.destroyed) return;
      res.destroyed = true;
      res.emit("close");
    };
    res.text = () => res.chunks.join("");
    return res;
  };
  const waitUntil = async (pred, ms = 2000) => {
    const t0 = Date.now();
    while (!pred()) {
      if (Date.now() - t0 > ms) return false;
      await new Promise((r) => setTimeout(r, 10));
    }
    return true;
  };

  const reqClear = Object.assign(new EventEmitter(), { method: "GET", headers: {} });
  const reqBp = Object.assign(new EventEmitter(), { method: "GET", headers: {} });
  const clearRes = makeMockSseRes();
  const bpRes = makeMockSseRes();
  try {
    await routeBus(reqClear, clearRes, new URL("http://127.0.0.1/api/events?why=gone"), "/api/events");
    await routeBus(reqBp, bpRes, new URL("http://127.0.0.1/api/events?why=nohello"), "/api/events");
    assert.ok(await waitUntil(() => clearRes.__q === null && clearRes.text().includes('"type":"sync"')), "畅通流应完成初始补发");
    assert.ok(await waitUntil(() => bpRes.__q === null && bpRes.text().includes('"type":"sync"')), "背压测试流应完成初始补发");

    // 制造背压：写返回 false 后进入 __q 缓冲
    bpRes.backpressured = true;
    publish({ type: "hb_bp_trigger", n: 1 });
    publish({ type: "hb_bp_queued", n: 2 });
    assert.ok(Array.isArray(bpRes.__q) && bpRes.__q.length === 1, "背压流应进入 __q 排队等待排水");

    sendHeartbeatOnce();
    assert.ok(clearRes.text().includes('data: {"type":"hb"}\n\n'), "畅通流应收到心跳帧");
    assert.equal(bpRes.text().includes('"type":"hb"'), false, "背压流当前不得收到心跳");
    assert.equal(bpRes.__q.some((b) => b.toString("utf8").includes('"type":"hb"')), false, "心跳不得排进背压流的 __q");

    // 排水完成后，积压业务事件应送达，但仍为 0 心跳
    bpRes.drain();
    assert.ok(await waitUntil(() => bpRes.__q === null), "排水后 __q 应清空");
    assert.ok(bpRes.text().includes('"type":"hb_bp_queued"'), "积压的业务事件应在排水后送达");
    assert.equal(bpRes.text().includes('"type":"hb"'), false, "背压流即使在排水后也应保持 0 心跳");
  } finally {
    clearRes.destroy();
    bpRes.destroy();
  }

  // isValidBusWhy 白名单校验 + 注入拒绝
  for (const okWhy of ["stall", "lag", "boot", "connecting", "vis", "gone", "nohello"]) {
    assert.equal(isValidBusWhy(okWhy), true, `应放行合法 why=${okWhy}`);
  }
  for (const badWhy of ["", "other", "gone\ninjected", "nohello\r\ndata: evil", "gone ", "gone&x=1"]) {
    assert.equal(isValidBusWhy(badWhy), false, `应拒绝非法 why=${JSON.stringify(badWhy)}`);
  }
});
