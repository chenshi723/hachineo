import { CFG, PATHS } from "../gw/config.mjs";
import "./fixtures/uc-baseline.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "batch03-"));
const projDir = path.join(CFG.home, ".claude", "projects", "batch03-proj");
const tasksRoot = path.join(CFG.home, ".claude", "tasks");
fs.mkdirSync(projDir, { recursive: true });
fs.mkdirSync(tasksRoot, { recursive: true });

const providerFile = path.join(CFG.home, "ccapp-providers.json");
const hadProviders = fs.existsSync(providerFile) ? fs.readFileSync(providerFile, "utf8") : null;
const PID = "gemini-custom";
fs.writeFileSync(providerFile, JSON.stringify({
  active: PID,
  providers: {
    [PID]: {
      label: "GeminiFixture",
      protocol: "gemini",
      authStyle: "gemini-api-key",
      baseUrl: "https://fixture.example.invalid",
      apiKey: "fixture-only",
      defaultModel: "gemini-2.5-flash",
      fallbackModels: [{ id: "gemini-2.5-flash" }, { id: "gemini-2.5-pro" }],
    },
  },
}));

const { closeAllAcpClients, runAcpTurn } = await import("../gw/acp.mjs");
const { routeNative, _resetNativeForTest } = await import("../gw/native.mjs");
const { routeBookmarks } = await import("../gw/bookmarks.mjs");
const { bindBusQueuePort, publish } = await import("../gw/bus.mjs");
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });
const { findLineOffset } = await import("../gw/transcript.mjs");
const { RUNS } = await import("../gw/runs.mjs");

const origFetch = globalThis.fetch;
globalThis.fetch = async (url, opts) => {
  const u = String(url || "");
  if (u.startsWith("http://127.0.0.1:")) return origFetch(url, opts);
  throw new Error("fixture must not send external request: " + u);
};
const prevAgy = PATHS.agy;

after(() => {
  globalThis.fetch = origFetch;
  closeAllAcpClients();
  _resetNativeForTest();
  PATHS.agy = prevAgy;
  if (hadProviders !== null) fs.writeFileSync(providerFile, hadProviders);
  else fs.rmSync(providerFile, { force: true });
  fs.rmSync(tmpRoot, { recursive: true, force: true });
});

function makeMockRes() {
  const ee = new EventEmitter();
  const chunks = [];
  return Object.assign(ee, {
    statusCode: 200,
    headers: {},
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead(code, h = {}) { ee.statusCode = code; ee.headers = h; },
    setHeader(k, v) { ee.headers[k.toLowerCase()] = v; },
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() { this.destroyed = true; ee.emit("close"); },
    getText() { return chunks.join(""); },
    json() { return JSON.parse(chunks.join("")); },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        let data = null;
        for (const l of frame.split("\n")) {
          if (l.startsWith("data: ")) data = l.slice(6);
        }
        if (data) {
          try { evs.push(JSON.parse(data)); } catch {}
        }
      }
      return evs;
    },
  });
}

function makeMockReq(method, urlPath, body = null) {
  const raw = body == null ? "" : (typeof body === "string" ? body : JSON.stringify(body));
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = { "content-type": "application/json" };
  return req;
}

function writeSessionJsonl(sid, turns) {
  const file = path.join(projDir, `${sid}.jsonl`);
  const lines = [];
  for (const t of turns) {
    lines.push(JSON.stringify({
      type: "user",
      uuid: t.uUuid || crypto.randomUUID(),
      timestamp: new Date(t.ts || Date.now()).toISOString(),
      cwd: tmpRoot,
      message: { role: "user", content: t.user },
    }));
    if (t.assistant != null) {
      lines.push(JSON.stringify({
        type: "assistant",
        uuid: t.aUuid || crypto.randomUUID(),
        timestamp: new Date((t.ts || Date.now()) + 100).toISOString(),
        cwd: tmpRoot,
        message: { role: "assistant", content: [{ type: "text", text: t.assistant }] },
      }));
    }
  }
  fs.writeFileSync(file, lines.join("\n") + "\n");
  return file;
}

async function callNative(method, urlPath) {
  const req = makeMockReq(method, urlPath);
  const res = makeMockRes();
  await routeNative(req, res, new URL("http://127.0.0.1" + urlPath), urlPath.split("?")[0]);
  return { req, res };
}

test("#16: 旧游标失效(resume=false)且运行列表为空时，磁盘已落盘正文可经原生会话接口完整补齐", async () => {
  const sid = "sess-b03-16-" + crypto.randomUUID();
  writeSessionJsonl(sid, [
    { user: "后台断线前的问题", assistant: "这是断线期间已落盘的完整回复内容" },
  ]);

  const { req: sseReq, res: sseRes } = await callNative("GET", `/api/native/events?focus=${sid}&since=expiredboot.999`);
  const evs = sseRes.sseEvents();
  sseReq.emit("close");
  sseRes.destroy();

  const hello = evs.find((e) => e.type === "hello");
  assert.ok(hello, "应返回 hello 帧");
  assert.equal(hello.resume, false, "过期游标应返回 resume=false");
  assert.equal(hello.runs.length, 0, "已结束轮次不在运行列表");

  const { res: pageRes } = await callNative("GET", `/api/native/session/${sid}`);
  assert.equal(pageRes.statusCode, 200);
  const page = pageRes.json();
  assert.equal(page.liveRunId, null);
  assert.ok(page.busBoot && Number.isInteger(page.busSeq), "返回最新水位 busBoot/busSeq");
  const allText = page.blocks.map((b) => b.text || b.copyText || "").join("\n");
  assert.ok(allText.includes("这是断线期间已落盘的完整回复内容"), "补齐磁盘完整回复");
});

test("#17: ACP 换号(A->B)更新原生 SSE 焦点并发出 session_switched，并发 run 换号不劫持他路视图", async () => {
  const sA = "sess-b03-17a-" + crypto.randomUUID();
  const sB = "sess-b03-17b-" + crypto.randomUUID();
  const sC = "sess-b03-17c-" + crypto.randomUUID();
  const sX = "sess-b03-17x-" + crypto.randomUUID();
  const sY = "sess-b03-17y-" + crypto.randomUUID();

  const sAStream = await callNative("GET", `/api/native/events?focus=${sA}`);
  const sCStream = await callNative("GET", `/api/native/events?focus=${sC}`);

  // r1 在 sA 上换号到 sB
  publish({ type: "run_start", runId: "r-b03-1", sessionId: sA, text: "续聊消息" });
  publish({ type: "note", runId: "r-b03-1", sessionId: sA, key: "acp-session-switched", text: "已新建会话继续" });
  publish({ type: "init", runId: "r-b03-1", sessionId: sB, switchedFrom: sA, model: "gemini-2.5-pro" });
  publish({ type: "text_delta", runId: "r-b03-1", sessionId: sB, text: "切到新会话 B 的正文" });
  publish({ type: "run_end", runId: "r-b03-1", sessionId: sB });

  // 并发另一条 r2 在 sX 上换号到 sY，不得干扰 sA/sB 与 sC
  publish({ type: "run_start", runId: "r-b03-2", sessionId: sX, text: "别路会话" });
  publish({ type: "init", runId: "r-b03-2", sessionId: sY, switchedFrom: sX, model: "gemini-2.5-pro" });
  publish({ type: "text_delta", runId: "r-b03-2", sessionId: sY, text: "绝不串台的 Y 正文" });
  publish({ type: "run_end", runId: "r-b03-2", sessionId: sY });

  await new Promise((r) => setTimeout(r, 140));
  const evsA = sAStream.res.sseEvents();
  const evsC = sCStream.res.sseEvents();
  sAStream.req.emit("close"); sAStream.res.destroy();
  sCStream.req.emit("close"); sCStream.res.destroy();

  const swA = evsA.find((e) => e.type === "session_switched");
  assert.ok(swA, "焦点 A 流应收到 session_switched");
  assert.equal(swA.runId, "r-b03-1");
  assert.equal(swA.fromSessionId, sA);
  assert.equal(swA.sessionId, sB);

  const bText = JSON.stringify(evsA.filter((e) => e.type === "patch_blocks" && e.sessionId === sB));
  assert.ok(bText.includes("切到新会话 B 的正文"), "焦点切换到 B 后应收到 B 的 patch_blocks");
  const leakedToA = JSON.stringify(evsA);
  assert.ok(!leakedToA.includes("绝不串台的 Y 正文"), "并发 r2 换号正文不得串到 A->B 流");

  assert.equal(evsC.some((e) => e.type === "session_switched"), false, "无关焦点 C 不得收到 session_switched");
  const leakedToC = JSON.stringify(evsC);
  assert.ok(!leakedToC.includes("切到新会话 B 的正文") && !leakedToC.includes("绝不串台的 Y 正文"), "无关焦点 C 不得收到 B/Y 正文");
});

test("#17: runAcpTurn 不支持 resume/load 时在 init 携带 switchedFrom", async () => {
  const mockAgy = path.join(tmpRoot, "mock-agy-switch.mjs");
  fs.writeFileSync(mockAgy, `#!${process.execPath}
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: false } } }) + "\\n");
  } else if (msg.method === "session/new") {
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "acp-new-B" } }) + "\\n");
  } else if (msg.method === "session/prompt") {
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "acp-new-B", update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok" } } } }) + "\\n");
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } }) + "\\n");
  }
});
`, { mode: 0o755 });

  const emitted = [];
  const res = await runAcpTurn({
    bin: mockAgy,
    cwd: tmpRoot,
    env: { ...process.env },
    providerId: PID,
    providerLogin: false,
    prompt: "hello",
    sessionId: "acp-old-A",
    model: "gemini-2.5-flash",
    permMode: "default",
    emit: (ev) => emitted.push(ev),
  });
  closeAllAcpClients();

  assert.equal(res.sessionId, "acp-new-B");
  assert.equal(res.sessionSwitched, true);
  const initEv = emitted.find((e) => e.type === "init");
  assert.ok(initEv, "应发出 init 事件");
  assert.equal(initEv.sessionId, "acp-new-B");
  assert.equal(initEv.switchedFrom, "acp-old-A");
});

test("#18: 早期书签锚点页返回 nextCursor/hasMoreNewer，向下续读两页以上无缺口且能到达真实末尾", async () => {
  const sid = "sess-b03-18-" + crypto.randomUUID();
  const turns = [];
  for (let i = 0; i < 45; i++) {
    turns.push({
      uUuid: `10000000-0000-4000-8000-${String(i).padStart(12, "0")}`,
      aUuid: `20000000-0000-4000-8000-${String(i).padStart(12, "0")}`,
      user: `提问标记-${i}`,
      assistant: `回复标记-${i}`,
      ts: 1700000000000 + i * 1000,
    });
  }
  const file = writeSessionJsonl(sid, turns);
  const anchorUuid = turns[2].uUuid;
  const off = await findLineOffset(file, anchorUuid);

  const { res: r0 } = await callNative("GET", `/api/native/session/${sid}?anchor=${anchorUuid}&off=${off}&limit=30`);
  assert.equal(r0.statusCode, 200);
  const p0 = r0.json();
  assert.equal(p0.anchored, true, "锚点页应标记 anchored=true");
  assert.equal(p0.hasMoreNewer, true, "书签后有新消息时 hasMoreNewer=true");
  assert.ok(p0.nextCursor && p0.nextCursor.length > 0, "应返回 nextCursor");

  const seenTurns = [];
  const collectMarkers = (blocks) => {
    for (const b of blocks) {
      const m = /^提问标记-(\d+)$/.exec(String(b.text || "").trim());
      if (m) seenTurns.push(Number(m[1]));
    }
  };
  collectMarkers(p0.blocks);

  let cur = p0;
  let newerFetches = 0;
  while (cur.hasMoreNewer) {
    newerFetches++;
    assert.ok(newerFetches < 20, "分页不应死循环");
    const { res: rn } = await callNative(
      "GET",
      `/api/native/session/${sid}?after=${encodeURIComponent(cur.nextCursor)}&limit=30`,
    );
    assert.equal(rn.statusCode, 200);
    cur = rn.json();
    collectMarkers(cur.blocks);
  }

  assert.ok(newerFetches >= 2, `书签后应至少向后翻 2 页，实际 ${newerFetches} 页`);
  const expectedTurns = Array.from({ length: 43 }, (_, idx) => idx + 2);
  assert.deepEqual(seenTurns, expectedTurns, "向下续读应严格连续 2..44 无缺口、无重复");

  const lastBlocksText = cur.blocks.map((b) => b.text || "").join("\n");
  assert.ok(lastBlocksText.includes("回复标记-44"), "最终页应到达真实最后一条消息");

  // 向下翻到最后一页且当前会话有活轮次时，应重放 liveLogSnap（不漏实时块）
  const liveRunId = "run-tail-" + crypto.randomUUID();
  const fakeRun = {
    id: liveRunId,
    sessionId: sid,
    cwd: CFG.workspace,
    startedAt: 1700009999000,
    ended: false,
    log: [
      { type: "run_start", runId: liveRunId, sessionId: sid },
      { type: "assistant_text", runId: liveRunId, sessionId: sid, text: "活轮次尾块-liveLogSnap" },
    ],
  };
  RUNS.set(liveRunId, fakeRun);
  try {
    const prevCursor = `${cur.cursor}`;
    const { res: rLive } = await callNative(
      "GET",
      `/api/native/session/${sid}?after=${encodeURIComponent(prevCursor)}&limit=30`,
    );
    assert.equal(rLive.statusCode, 200);
    const tailWithLive = rLive.json();
    assert.equal(tailWithLive.hasMoreNewer, false, "到达末页时 hasMoreNewer=false");
    const tailText = (tailWithLive.blocks || []).map((b) => b.text || "").join("\n");
    assert.ok(tailText.includes("活轮次尾块-liveLogSnap"), "#18 向下翻到末页时应包含 liveLogSnap 活轮次块");
  } finally {
    RUNS.delete(liveRunId);
  }
});

test("#20: 原生会话首屏返回磁盘任务清单，无任务会话为空且切回原会话恢复", async () => {
  const sA = "sess-b03-20a-" + crypto.randomUUID();
  const sB = "sess-b03-20b-" + crypto.randomUUID();
  writeSessionJsonl(sA, [{ user: "做任务", assistant: "好的" }]);
  writeSessionJsonl(sB, [{ user: "闲聊", assistant: "你好" }]);

  const dirA = path.join(tasksRoot, sA);
  fs.mkdirSync(dirA, { recursive: true });
  fs.writeFileSync(path.join(dirA, "1.json"), JSON.stringify({
    id: "1",
    subject: "修复会话任务恢复",
    status: "in_progress",
    activeForm: "正在修复任务恢复",
  }));

  const pA1 = (await callNative("GET", `/api/native/session/${sA}`)).res.json();
  assert.equal(pA1.tasks?.length, 1);
  assert.equal(pA1.tasks[0].subject, "修复会话任务恢复");

  const pB = (await callNative("GET", `/api/native/session/${sB}`)).res.json();
  assert.equal((pB.tasks || []).length, 0, "无任务会话 B 的 tasks 为空");

  const pA2 = (await callNative("GET", `/api/native/session/${sA}`)).res.json();
  assert.equal(pA2.tasks?.length, 1, "切回 A 后仍从原生会话页恢复未变化任务清单");
  assert.equal(pA2.tasks[0].id, "1");
});

test("#8: 同正文两条用户消息按 nth 认领互不串号且可独立取消", async () => {
  const sid = "sess-b03-8-" + crypto.randomUUID();
  const u1 = crypto.randomUUID();
  const u2 = crypto.randomUUID();
  writeSessionJsonl(sid, [
    { uUuid: u1, user: "请继续检查", assistant: "第一次回复" },
    { uUuid: u2, user: "请继续检查", assistant: "第二次回复" },
  ]);

  const addRes1 = makeMockRes();
  await routeBookmarks(
    makeMockReq("POST", "/api/bookmarks", { session: sid, role: "user", head: "请继续检查", nth: 1, excerpt: "请继续检查" }),
    addRes1,
    new URL("http://127.0.0.1/api/bookmarks"),
    "/api/bookmarks",
  );
  assert.equal(addRes1.statusCode, 200);
  const bm1 = addRes1.json().item;
  assert.equal(bm1.uuid, u1, "nth=1 应认领第一条同名消息");

  const addRes2 = makeMockRes();
  await routeBookmarks(
    makeMockReq("POST", "/api/bookmarks", { session: sid, role: "user", head: "请继续检查", nth: 0, excerpt: "请继续检查" }),
    addRes2,
    new URL("http://127.0.0.1/api/bookmarks"),
    "/api/bookmarks",
  );
  assert.equal(addRes2.statusCode, 200);
  const bm2 = addRes2.json().item;
  assert.equal(bm2.uuid, u2, "nth=0 应认领第二条同名消息");
  assert.notEqual(bm1.id, bm2.id);

  // 仅取消第一条，第二条保留
  const delRes = makeMockRes();
  await routeBookmarks(
    makeMockReq("POST", "/api/bookmarks/del", { ids: [bm1.id] }),
    delRes,
    new URL("http://127.0.0.1/api/bookmarks/del"),
    "/api/bookmarks/del",
  );
  assert.equal(delRes.statusCode, 200);

  const listRes = makeMockRes();
  await routeBookmarks(
    makeMockReq("GET", `/api/bookmarks?session=${sid}`),
    listRes,
    new URL(`http://127.0.0.1/api/bookmarks?session=${sid}`),
    "/api/bookmarks",
  );
  const items = listRes.json().items;
  assert.equal(items.length, 1);
  assert.equal(items[0].id, bm2.id);
  assert.equal(items[0].uuid, u2);
});

test("R2-A12：会话移至新项目目录后，常规 /api/native/session 静默刷新返回新 cwd", async () => {
  const sid = "sess-r2-a12-" + crypto.randomUUID();
  const movedDir = path.join(tmpRoot, "moved-proj");
  fs.mkdirSync(movedDir, { recursive: true });
  const file = writeSessionJsonl(sid, [{ user: "初始消息", assistant: "初始回复" }]);

  const p1 = (await callNative("GET", `/api/native/session/${sid}`)).res.json();
  assert.equal(p1.cwd, tmpRoot);

  // 模拟后台搬迁目录后，会话 jsonl 记录的新 cwd 被常规首屏静默刷新读出
  const updated = fs.readFileSync(file, "utf8")
    .split("\n")
    .filter(Boolean)
    .map((line) => {
      const obj = JSON.parse(line);
      obj.cwd = movedDir;
      return JSON.stringify(obj);
    })
    .join("\n") + "\n";
  fs.writeFileSync(file, updated);

  const p2 = (await callNative("GET", `/api/native/session/${sid}?limit=120`)).res.json();
  assert.equal(p2.cwd, movedDir, "常规首屏刷新应返回更新后的 cwd 供原生层触发 onCwdOnUi");
});
