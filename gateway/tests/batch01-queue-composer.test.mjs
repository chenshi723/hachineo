// Batch 01（#11, #12, #15）网关契约行为测试：
// - #11：/api/models?sid=...&browse=B 返回 provider=A 与 listProvider=B；POST /api/session-model 落盘 B/modelB 且含 busy/default/draft 边界
// - #12：新会话首条返回 r1 后，第二条以 sessionId=null, follow=r1 入队进入同一车道并绑定同一真实会话
// - #15：POST /api/queue/clear 按 ids 精确删除，不误伤 follow=runB 等他轮排队项
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const { routeModels, routeSessModel, effectiveModel, setSessModel, clearSessModel, flushSessModel } = await import("../gw/sessmodel.mjs");
const { routeQueue, setPermMode, publishState, RECOVER_WARNS, QUEUE, IDEM, RUN_LANE, RUN_SESSIONS, laneOfItem, sidForItem } = await import("../gw/queue.mjs");
const { RUNS, maxParallel } = await import("../gw/runs.mjs");
const { onPublish } = await import("../gw/bus.mjs");
const { SETTINGS } = await import("../gw/settings-store.mjs");

const srv = http.createServer(async (req, res) => {
  const u = new URL(req.url, "http://127.0.0.1");
  for (const r of [routeModels, routeSessModel, routeQueue]) {
    if ((await r(req, res, u, u.pathname)) !== NEXT) return;
  }
  res.writeHead(404).end();
});
await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
const base = () => `http://127.0.0.1:${srv.address().port}`;
const getJson = async (p) => { const r = await fetch(base() + p); return { status: r.status, j: await r.json() }; };
const postJson = async (p, b) => {
  const r = await fetch(base() + p, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(b) });
  return { status: r.status, j: await r.json() };
};

const fakeRuns = [];
const touchedSids = new Set();
function fillSlots() {
  let i = 0;
  while (RUNS.size < maxParallel()) {
    const id = `b01-slot-${++i}-${Date.now()}`;
    fakeRuns.push(id);
    RUNS.set(id, { id, text: "", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "x:" + id });
  }
}
after(() => {
  for (const id of fakeRuns) RUNS.delete(id);
  for (const sid of touchedSids) clearSessModel(sid);
  flushSessModel();
  QUEUE.length = 0;
  IDEM.clear();
  srv.close();
});

test("#11：跨接口浏览 /api/models?sid=...&browse=gemini-key 区分 provider 与 listProvider，保存后落盘 B/modelB", async () => {
  const sid = "b01-s11-" + crypto.randomUUID().slice(0, 8);
  touchedSids.add(sid);
  setSessModel(sid, { provider: "antigravity", model: "gemini-4-neon" });
  flushSessModel();

  const cat = await getJson(`/api/models?sid=${encodeURIComponent(sid)}&browse=gemini-key`);
  assert.equal(cat.status, 200);
  assert.equal(cat.j.provider, "antigravity", "会话当前使用接口仍为 A (antigravity)");
  assert.equal(cat.j.listProvider, "gemini-key", "当前浏览列表接口必须标出 B (gemini-key)");
  assert.ok(cat.j.models.some((m) => m.id === "gemini-3.1-pro"), "列表返回 B 的型号");

  // 模拟会话正在 busy 时跨接口选 B/gemini-3.1-pro
  const busyRunId = "b01-busy-" + Date.now();
  fakeRuns.push(busyRunId);
  RUNS.set(busyRunId, { id: busyRunId, sessionId: sid, text: "busy", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "s:" + sid });

  const saved = await postJson("/api/session-model", { id: sid, provider: "gemini-key", model: "gemini-3.1-pro" });
  assert.equal(saved.status, 200);
  assert.equal(saved.j.ok, true);
  assert.equal(saved.j.provider, "gemini-key");
  assert.equal(saved.j.model, "gemini-3.1-pro");

  // 落盘回读验证
  const onDisk = JSON.parse(fs.readFileSync(path.join(CFG.home, "ccapp-session-models.json"), "utf8"));
  assert.equal(onDisk[sid]?.provider, "gemini-key");
  assert.equal(onDisk[sid]?.model, "gemini-3.1-pro");
  assert.equal(effectiveModel(sid).provider, "gemini-key");
  assert.equal(effectiveModel(sid).model, "gemini-3.1-pro");

  // 新会话草稿参数（?provider=gemini-key&model=gemini-3.1-pro）回读一致
  const draftCat = await getJson("/api/models?provider=gemini-key&model=gemini-3.1-pro");
  assert.equal(draftCat.status, 200);
  assert.equal(draftCat.j.provider, "gemini-key");
  assert.equal(draftCat.j.listProvider, "gemini-key");
  assert.equal(draftCat.j.current, "gemini-3.1-pro");

  // defaultModel（model: ""）边界：切回 B 默认不回退 A
  const savedDefault = await postJson("/api/session-model", { id: sid, provider: "gemini-key", model: "" });
  assert.equal(savedDefault.status, 200);
  assert.equal(savedDefault.j.provider, "gemini-key");
  assert.equal(savedDefault.j.model, "");
});

test("#12：新会话首条返回 r1 后，第二条以 follow=r1 入队进入同一车道并绑定同一会话", async () => {
  fillSlots();
  const r1 = await postJson("/api/chat", { message: "/model", sessionId: null, follow: null, idem: "b01m1-" + crypto.randomUUID().slice(0, 8) });
  assert.equal(r1.status, 200);
  assert.ok(r1.j.id);

  const r2 = await postJson("/api/chat", { message: "/models", sessionId: null, follow: r1.j.id, idem: "b01m2-" + crypto.randomUUID().slice(0, 8) });
  assert.equal(r2.status, 200);
  assert.ok(r2.j.id);

  const q1 = QUEUE.find((q) => q.id === r1.j.id);
  const q2 = QUEUE.find((q) => q.id === r2.j.id);
  assert.ok(q1 && q2);
  assert.equal(laneOfItem(q2), laneOfItem(q1), "第二条必须进入与首条相同的车道");

  // 模拟首条 init 拿到真实会话号后，第二条自动归属同一会话
  const realSid = "b01-adopted-" + crypto.randomUUID().slice(0, 8);
  RUN_LANE.set(r1.j.id, laneOfItem(q1));
  RUN_SESSIONS.set(r1.j.id, realSid);
  assert.equal(sidForItem(q2), realSid, "follow=r1 的第二条必须解析出同一真实 sessionId");
});

test("#15：/api/queue/clear 按 ids 精确清除孤立项，不误删 follow=runB 等他轮待发项", async () => {
  fillSlots();
  const runB = "b01-runB-" + Date.now();
  fakeRuns.push(runB);
  RUNS.set(runB, { id: runB, sessionId: "", text: "B", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "n:" + runB });

  const qOrphan = await postJson("/api/chat", { message: "/model", sessionId: null, follow: null, idem: "b01orp-" + crypto.randomUUID().slice(0, 8) });
  const qFollowB = await postJson("/api/chat", { message: "/models", sessionId: null, follow: runB, idem: "b01flb-" + crypto.randomUUID().slice(0, 8) });
  assert.equal(qOrphan.status, 200);
  assert.equal(qFollowB.status, 200);

  const cleared = await postJson("/api/queue/clear", { ids: [qOrphan.j.id] });
  assert.equal(cleared.status, 200);
  assert.equal(QUEUE.some((q) => q.id === qOrphan.j.id), false, "孤立项应被清除");
  assert.equal(QUEUE.some((q) => q.id === qFollowB.j.id), true, "follow=runB 的待发项绝不可被误清");
});

test("RT-A03：setPermMode 同时广播 perm_mode 与 state 事件同步运行快照", () => {
  const prevMode = SETTINGS.permissionMode;
  const evTypes = [];
  const off = onPublish((ev) => evTypes.push(ev.type));
  try {
    const res = setPermMode("acceptEdits", { persist: false });
    assert.equal(res.mode, "acceptEdits");
    assert.ok(evTypes.includes("perm_mode"), "应广播 perm_mode 事件");
    assert.ok(evTypes.includes("state"), "应同步广播 state 事件刷新 snapshot().runs()");
  } finally {
    off();
    SETTINGS.permissionMode = prevMode;
  }
});

test("RT-A03 回归：RUNS 项缺少 .text 时 setPermMode + publishState 不抛出且不污染恢复告警", () => {
  const prevMode = SETTINGS.permissionMode;
  const warnBefore = RECOVER_WARNS.length;
  const runId = "b01-notext-" + Date.now();
  const stateEvents = [];
  const off = onPublish((ev) => { if (ev.type === "state") stateEvents.push(ev); });
  RUNS.set(runId, { id: runId, permMode: "default", log: [{ type: "init", permissionMode: "default" }], setMode() {} });
  try {
    const res = setPermMode("bypassPermissions", { persist: false });
    assert.equal(res.mode, "bypassPermissions");
    publishState();
    assert.ok(stateEvents.length >= 2);
    const snapRun = stateEvents[stateEvents.length - 1].runs.find((r) => r.id === runId);
    assert.equal(snapRun?.text, "");
    assert.equal(RECOVER_WARNS.length, warnBefore, "缺少 .text 的 RUNS 项不得触发运行状态写盘告警");
  } finally {
    off();
    RUNS.delete(runId);
    SETTINGS.permissionMode = prevMode;
  }
});
