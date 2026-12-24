// R-55 回归：统一同步预测（run-intent.mjs）与首次 await 前唯一同步占槽（registerRunSlot / bindRunSession）
import "../gw/config.mjs";
import { test, afterEach } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import {
  buildQueuedItem,
  buildRunRecord,
  detectLostProvider,
  pickProviderIntent,
  resolveExecIntent,
  resolveRunCwd,
  sameExecIntent,
} from "../gw/run-intent.mjs";
import {
  END_HOOKS,
  QUEUE,
  RUN_LANE,
  RUN_SESSIONS,
  bindRunSession,
  endRun,
  enqueue,
  laneOfItem,
  pump,
  registerRunSlot,
  sidForItem,
} from "../gw/queue.mjs";
import { RUNS, SESSIONS, maxParallel } from "../gw/runs.mjs";
import { onPublish } from "../gw/bus.mjs";
import { noteAcpInit, startRun } from "../gw/run.mjs";
import { clearSessModel, setSessModel } from "../gw/sessmodel.mjs";
import { PROVIDER, PROVIDERS_CFG, providerById } from "../gw/providers.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const PROVS = {
  antigravity: { id: "antigravity", label: "Antigravity", login: true, nativeModels: true, defaultModel: "gemini-3.8-flash" },
  "gemini-key": { id: "gemini-key", label: "Gemini Key", login: false, nativeModels: true, defaultModel: "gemini-3.8-pro" },
  "gemini-custom": { id: "gemini-custom", label: "Gemini Custom", login: false, nativeModels: true, defaultModel: "gemini-3.8-flash" },
  "proj-prov": { id: "proj-prov", label: "Project Provider", login: false, nativeModels: false, defaultModel: "proj-default-m" },
  "sess-prov": { id: "sess-prov", label: "Session Provider", login: false, nativeModels: false, defaultModel: "sess-default-m" },
  "pin-prov": { id: "pin-prov", label: "Pin Provider", login: false, nativeModels: false, defaultModel: "pin-default-m" },
  "task-prov": { id: "task-prov", label: "Task Provider", login: false, nativeModels: false, defaultModel: "task-default-m" },
};
const resolveP = (id) => (id && PROVS[id]) || null;
const isRetired = (id) => id === "anthropic" || id === "deepseek" || id === "local";

afterEach(() => {
  QUEUE.length = 0;
  for (const r of [...RUNS.values()]) endRun(r, { durationMs: 0 });
  RUNS.clear();
  RUN_LANE.clear();
  RUN_SESSIONS.clear();
});

test("R-55.1: 纯预测严格遵守 显式任务 → 首 pin → 会话钉选 → 项目默认 → 全局回落 顺序", () => {
  const baseOpts = {
    sid0: "s-order",
    pdef0: { provider: "proj-prov", model: "proj-m", effort: "low" },
    sessRec: { provider: "sess-prov", model: "sess-m", effort: "medium" },
    resolveProvider: resolveP,
    isRetired,
    globalProvider: PROVS.antigravity,
  };

  // 1) 显式任务最高优先级
  assert.equal(
    pickProviderIntent({ provider: "task-prov", pin: { provider: "pin-prov" } }, baseOpts).P.id,
    "task-prov",
  );
  // 2) 首条 pin 压过会话与项目
  assert.equal(
    pickProviderIntent({ pin: { provider: "pin-prov" } }, baseOpts).P.id,
    "pin-prov",
  );
  // 3) 会话钉选（model != null）压过项目默认
  assert.equal(
    pickProviderIntent({}, baseOpts).P.id,
    "sess-prov",
  );
  // 4) 仅调 effort（model == null）不锁接口，落到项目默认
  assert.equal(
    pickProviderIntent({}, { ...baseOpts, sessRec: { provider: "sess-prov", model: null, effort: "high" } }).P.id,
    "proj-prov",
  );
  // 5) 项目无默认接口时落到全局
  assert.equal(
    pickProviderIntent({}, { ...baseOpts, sessRec: null, pdef0: {} }).P.id,
    "antigravity",
  );
});

test("R-55.2: 合法退役预设折回 antigravity 且不误报 lost；未知/已删接口精确拦截", () => {
  const opts = { resolveProvider: resolveP, isRetired, globalProvider: PROVS.antigravity };

  // 合法退役预设（anthropic）折回 antigravity 且清空退役模型名
  const retiredTask = resolveExecIntent(
    { provider: "anthropic", model: "claude-opus-4", effort: "high" },
    { sid0: null, pdef0: {}, sessRec: null },
    { ...opts, settings: { model: "", effort: "" }, cfgModel: "gemini-3.8-flash", modelInfo: () => ({}), effortLevels: () => ["low", "medium", "high"], normalizeEffort: (_, e) => e },
  );
  assert.equal(retiredTask.P.id, "antigravity");
  assert.equal(retiredTask.model, "gemini-3.8-flash");
  assert.equal(detectLostProvider({ provider: "anthropic" }, null, {}, opts), "");

  // 未知接口 ID 必须被 detectLostProvider 拦截
  assert.match(detectLostProvider({ provider: "missing-id" }, null, {}, opts), /missing-id/);
  assert.match(detectLostProvider({ pin: { provider: "missing-pin" } }, null, {}, opts), /missing-pin/);
  assert.match(detectLostProvider({}, "s-gone", {}, { ...opts, sessLost: "deleted-custom", sessRec: null }), /deleted-custom/);
  // 会话仅调 effort（model: null）时不得掩盖已删项目默认接口
  assert.match(
    detectLostProvider({}, "s-eff", { provider: "missing-proj" }, { ...opts, sessLost: "", sessRec: { model: null, effort: "high" } }),
    /missing-proj/,
  );
  // 会话钉选了有效模型时屏蔽坏的项目默认接口
  assert.equal(
    detectLostProvider({}, "s-pinned", { provider: "missing-proj" }, { ...opts, sessLost: "", sessRec: { model: "sess-m", provider: "sess-prov" } }),
    "",
  );
});

test("R-55.3: resolveRunCwd 缺失目录返回 { lost }，不悄悄回落工作区", () => {
  const missingDir = path.join(CFG.home, "does-not-exist-r55");
  assert.deepEqual(resolveRunCwd({ cwd: missingDir }, null), { lost: missingDir });
  assert.deepEqual(
    resolveRunCwd({}, "sid-1", { findSessionCwd: () => missingDir }),
    { lost: missingDir },
  );
  assert.equal(resolveRunCwd({}, null, { exists: () => true, workspace: "/ws", home: "/hm" }), "/ws");
});

test("R-55.4: startRun 首次 await 前唯一同步占槽（含并发上限与首发无 sid 跟随映射）", async () => {
  const events = [];
  const off = onPublish((e) => events.push(e));
  try {
    // 首发无 sid：同步调用 startRun 后在首次 await 前立刻占槽并记录 RUN_LANE 与 run_start
    const p1 = startRun({ id: "r55-root", message: "/model", cwd: CFG.workspace });
    assert.equal(RUNS.has("r55-root"), true, "startRun 返回 Promise 前必须已完成同步占槽");
    assert.equal(RUN_LANE.get("r55-root"), "n:r55-root");
    assert.equal(RUNS.get("r55-root").sessionId, null);
    assert.ok(events.some((e) => e.type === "run_start" && e.runId === "r55-root" && e.sessionId === null));

    // 重复登记同一 run.id 必须同步抛错且不覆盖已有槽位
    const origRun = RUNS.get("r55-root");
    assert.throws(
      () => registerRunSlot(buildRunRecord({ id: "r55-root", message: "dup" }, { providerId: PROVIDER.id }), { id: "r55-root" }),
      /already registered/,
    );
    assert.equal(RUNS.get("r55-root"), origRun);

    // 跟随首轮与被撤销的中间跟随：noteAcpInit 经队列 bindRunSession 写 RUN_SESSIONS 根映射
    const mid = buildQueuedItem({ message: "mid", follow: "r55-root" }, { id: "r55-mid" });
    assert.equal(laneOfItem(mid), "n:r55-root");
    const tail = buildQueuedItem({ message: "tail", follow: "r55-mid" }, { id: "r55-tail" });
    QUEUE.push(mid);
    assert.equal(laneOfItem(tail), "n:r55-root");
    QUEUE.length = 0; // 模拟中间条目被取消，从未启动

    const newSid = "r55-sess-0001";
    noteAcpInit(origRun, newSid, { id: "r55-root" });
    assert.equal(RUN_SESSIONS.get("r55-root"), newSid);
    assert.equal(sidForItem(tail), newSid, "中间跟随被撤后仍须按车道根映射解析到首轮会话号");

    await p1;
    assert.equal(RUNS.has("r55-root"), false, "本地命令结束后应由队列释放槽位");
    SESSIONS.delete(newSid);
  } finally {
    off();
  }
});

test("R-55.5: 登记前抛错仍触发定时任务 END_HOOKS、发布状态并唤醒 pump 启动下一条", async () => {
  const hookCalls = [];
  const hook = (run, fields) => {
    if (run?.id === "r55-bad") hookCalls.push({ run, fields });
  };
  END_HOOKS.push(hook);
  const events = [];
  const off = onPublish((e) => events.push(e));
  try {
    // 构造在 startRun 首次占槽（registerRunSlot）之前就抛错的条目（读取 provider 时抛异常）
    const badItem = {
      id: "r55-bad",
      message: "boom before registerRunSlot",
      sessionId: null,
      follow: null,
      at: Date.now(),
      sched: { taskId: "t-r55", key: "k-r55" },
    };
    Object.defineProperty(badItem, "provider", {
      enumerable: true,
      get() {
        throw new Error("synthetic pre-registration failure");
      },
    });
    const nextItem = {
      id: "r55-next",
      message: "/model",
      sessionId: null,
      follow: null,
      at: Date.now() + 1,
    };
    // 先占满除 1 个外的所有槽位，验证 badItem 登记失败后 setImmediate(pump) 唤醒 nextItem
    const cap = maxParallel();
    const blockers = [];
    for (let i = 0; i < cap - 1; i++) {
      const id = `r55-blk-${i}`;
      blockers.push(id);
      RUNS.set(id, { id, text: "", startedAt: 1, lane: `x:${id}`, log: [], ended: false });
    }
    QUEUE.push(badItem, nextItem);
    pump();

    // 等待 microtask + setImmediate(pump) + /model 本地命令完成
    for (let i = 0; i < 20; i++) {
      await new Promise((r) => setImmediate(r));
      if (hookCalls.length > 0 && events.some((e) => e.type === "run_end" && e.runId === "r55-next")) break;
    }

    assert.equal(hookCalls.length, 1, "登记前失败必须通知定时任务 END_HOOKS");
    assert.equal(hookCalls[0].fields.failed, true);
    assert.match(hookCalls[0].fields.finalText, /synthetic pre-registration failure/);
    assert.equal(RUNS.has("r55-bad"), false);
    assert.ok(
      events.some((e) => e.type === "run_start" && e.runId === "r55-next"),
      "登记前失败后必须唤醒 pump 启动后续排队项",
    );
    assert.ok(
      events.some((e) => e.type === "run_end" && e.runId === "r55-next"),
      "被唤醒的后续排队项应正常跑完",
    );

    for (const id of blockers) RUNS.delete(id);
  } finally {
    off();
    const idx = END_HOOKS.indexOf(hook);
    if (idx >= 0) END_HOOKS.splice(idx, 1);
  }
});

test("R-55.6: 切换会话厂商后 sameExec 判定失配，enqueue 不得把新消息注入旧配置轮次", () => {
  const sid = "r55-switch-sess";
  const fakeDir = path.join(CFG.home, ".claude", "projects", "r55-switch");
  fs.mkdirSync(fakeDir, { recursive: true });
  fs.writeFileSync(path.join(fakeDir, `${sid}.jsonl`), "{}\n");
  const prevProv = PROVIDERS_CFG.providers["gemini-key"];
  const injected = [];
  try {
    setSessModel(sid, { provider: "antigravity", model: "gemini-3.8-flash" });
    const oldRun = {
      id: "r55-old-idle",
      sessionId: sid,
      lane: `s:${sid}`,
      text: "old",
      startedAt: Date.now(),
      log: [],
      idle: true,
      ended: false,
      exec: { provider: "antigravity", model: "gemini-3.8-flash", effort: "" },
      inject(it) { injected.push(it); return true; },
    };
    RUNS.set(oldRun.id, oldRun);
    assert.equal(
      sameExecIntent(oldRun.exec, { P: { id: "gemini-key" }, model: "gemini-3.8-pro", effort: "" }),
      false,
    );

    // 把会话改钉到 gemini-key 后再发普通消息：不得注入到 antigravity 旧进程
    PROVIDERS_CFG.providers["gemini-key"] = { ...(prevProv || providerById("gemini-key")), apiKey: "sk-r55" };
    setSessModel(sid, { provider: "gemini-key", model: "gemini-3.8-pro" });
    const queued = enqueue({ message: "after provider switch", sessionId: sid });
    assert.equal(queued.injected, undefined, "切换厂商后不得复用到旧配置进程");
    assert.equal(injected.length, 0);
    assert.ok(QUEUE.some((q) => q.id === queued.id), "切换厂商后的消息应照常排队");
  } finally {
    clearSessModel(sid);
    if (prevProv) PROVIDERS_CFG.providers["gemini-key"] = prevProv;
    fs.rmSync(fakeDir, { recursive: true, force: true });
  }
});

test("R-55.7: bindRunSession 同步更新 RUN_SESSIONS 并保持 500 条上限裁剪", () => {
  const r = { id: "r55-cap-root", lane: "n:r55-cap-root" };
  bindRunSession(r, "sid-cap-root");
  assert.equal(RUN_SESSIONS.get("r55-cap-root"), "sid-cap-root");
  for (let i = 0; i < 510; i++) {
    bindRunSession({ id: `r55-cap-${i}`, lane: `s:sid-${i}` }, `sid-${i}`);
  }
  assert.equal(RUN_SESSIONS.size, 500);
});
