// R-74 回归：acp-idle-burst 门闸暂存、工具/多步防抖节奏、关闭与 flush 重入、一次结束无额外 user 行与 settled 晚于状态广播
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "../gw/config.mjs";
import { acpSessionFile } from "../gw/acp-store.mjs";
import {
  ACP_POOL,
  closeAcpSession,
  closeAllAcpClients,
  registerAcpPoolEntry,
  revokeAcpPoolEntry,
} from "../gw/acp-pool.mjs";
import {
  IDLE_DEFERRED_LIMIT,
  createAcpIdleBurstController,
} from "../gw/acp-idle-burst.mjs";

const tmpDir = fs.mkdtempSync(path.join(CFG.workspace, "acp-idle-burst-"));
after(() => {
  closeAllAcpClients();
  try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function createFakeClock(startMs = 2_000_000) {
  let curMs = startMs;
  let nextId = 1;
  const active = new Map();
  const immediates = [];

  const setTimeoutFn = (fn, ms) => {
    const id = nextId++;
    const delay = Math.max(0, Number(ms) || 0);
    active.set(id, { id, fn, nextAt: curMs + delay });
    return { id, unref() {} };
  };
  const clearTimeoutFn = (h) => {
    if (h) active.delete(h.id);
  };
  const scheduleImmediate = (fn) => {
    immediates.push(fn);
  };
  const flushImmediates = () => {
    let ran = 0;
    while (immediates.length) {
      const fn = immediates.shift();
      ran++;
      fn();
    }
    return ran;
  };
  const advance = (deltaMs) => {
    const target = curMs + Math.max(0, Number(deltaMs) || 0);
    while (true) {
      let soonest = null;
      for (const rec of active.values()) {
        if (rec.nextAt <= target && (!soonest || rec.nextAt < soonest.nextAt || (rec.nextAt === soonest.nextAt && rec.id < soonest.id))) {
          soonest = rec;
        }
      }
      if (!soonest) break;
      curMs = soonest.nextAt;
      active.delete(soonest.id);
      soonest.fn();
    }
    curMs = target;
  };

  return {
    clock: { now: () => curMs, setTimeout: setTimeoutFn, clearTimeout: clearTimeoutFn },
    scheduleImmediate,
    flushImmediates,
    advance,
    now: () => curMs,
    get activeCount() { return active.size; },
    get pendingImmediates() { return immediates.length; },
  };
}

function makeEntry(sid, { cwd = tmpDir } = {}) {
  const client = {
    closed: false,
    child: { pid: 0, exitCode: null, signalCode: null },
    close() { this.closed = true; },
    notify() {},
    request() { return Promise.resolve({}); },
  };
  const entry = {
    sessionId: sid,
    client,
    key: "k-burst",
    cwd,
    model: "gemini-4-neon",
    permMode: "default",
    appliedPermMode: "default",
    knownToolIds: new Set(),
    bgTasks: new Map(),
    acpAgents: new Map(),
    acpAgentsByConv: new Map(),
    acpAgentDirs: new Map(),
    reportedAgentConvs: new Set(),
    retiredTaskIds: new Set(),
    daemonChildKeys: new Set(),
    subagentScanCursor: { offset: 0, discovered: new Map() },
  };
  const reg = registerAcpPoolEntry(sid, entry);
  assert.equal(reg.ok, true);
  return { entry, client, epoch: reg.epoch };
}

function readJsonl(cwd, sid) {
  const f = acpSessionFile(cwd, sid);
  if (!fs.existsSync(f)) return [];
  return fs.readFileSync(f, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l));
}

test("R-74 门未开与状态帧分离：前台 run 未结束时暂存上限 2000，状态帧不开 burst，门开后顺序回放且带非枚举 log", () => {
  const sid = `burst-gate-${crypto.randomUUID()}`;
  const fc = createFakeClock(100_000);
  const { entry, epoch } = makeEntry(sid);
  let fgActive = true;
  const published = [];
  const stateBroadcasts = [];
  const settledSids = [];

  try {
    const ctrl = createAcpIdleBurstController({
      entry,
      sessionId: sid,
      mountEpoch: epoch,
      hasActiveForegroundRun: () => fgActive,
      onBgChange: (list) => stateBroadcasts.push(list),
      clock: fc.clock,
      scheduleImmediate: fc.scheduleImmediate,
      publishEvent: (ev) => published.push(ev),
      notifySettled: (s) => settledSids.push(s),
    });

    // 1. 状态帧（usage_update / current_mode_update）直接更新 entry 且绝不开 burst
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "usage_update", used: 1200, size: 100000 },
    });
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "current_mode_update", currentModeId: "plan" },
    });
    assert.equal(ctrl.isActive(), false, "状态帧不得开启 idleBurst");
    assert.equal(entry.permMode, "plan");
    assert.equal(entry.lastContextTokens, 1200);
    assert.equal(published.some((e) => e.type === "run_start"), false);
    assert.equal(published.some((e) => e.type === "run_tokens"), false, "空闲态不发 run_tokens");

    // 2. 门未开（前台 run 仍活跃）：内容帧进入延迟队列，不开启 burst；超 2000 上限截断
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "agent_message_chunk", messageId: "m-1", content: { type: "text", text: "第一段" } },
    });
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "agent_message_chunk", messageId: "m-1", content: { type: "text", text: "第二段" } },
    });
    assert.equal(ctrl.isActive(), false, "门未开时绝不得开启 idleBurst");
    assert.equal(ctrl.deferredCount(), 2);

    // 门未开时即使提前调用 releaseIdleGate 也不放行，仍保持暂存
    ctrl.releaseIdleGate();
    fc.flushImmediates();
    assert.equal(ctrl.isActive(), false, "前台 run 仍在时 releaseIdleGate 不得提前开 burst");
    assert.equal(ctrl.deferredCount(), 2);

    // 3. 前台 run 结束并显式放行门闸：顺序回放暂存帧，开启 1 次 burst，非枚举 log 不污染 JSON
    fgActive = false;
    ctrl.releaseIdleGate();
    assert.equal(ctrl.isActive(), false, "releaseIdleGate 通过 setImmediate 异步排空");
    fc.flushImmediates();
    assert.equal(ctrl.isActive(), true, "门开后应开启 idleBurst");
    assert.equal(ctrl.deferredCount(), 0);
    assert.ok(entry.idleRun && Array.isArray(entry.idleRun.log), "idleRun 应挂非枚举 log");
    assert.equal("log" in JSON.parse(JSON.stringify(entry.idleRun)), false, "log 必须非枚举不污染 JSON");
    assert.equal(published.filter((e) => e.type === "run_start").length, 1);

    // 4. 推进 1500ms 默认防抖完成封口：检查仅落盘 assistant 行，无额外 user 行
    fc.advance(1500);
    assert.equal(ctrl.isActive(), false);
    assert.equal(settledSids.length, 0, "settled 必须排在 setImmediate，不得早于同步收尾");
    fc.flushImmediates();
    assert.deepEqual(settledSids, [sid]);

    const recs = readJsonl(tmpDir, sid);
    assert.equal(recs.filter((r) => r.type === "user").length, 0, "空闲 burst 落盘绝不得写入额外 user 行");
    const asst = recs.filter((r) => r.type === "assistant");
    assert.equal(asst.length, 1);
    const bodyText = asst[0].message?.content?.find((b) => b.type === "text")?.text || "";
    assert.equal(bodyText, "第一段第二段");

    // 5. 门未开且超 2000 条真实内容帧时严格钳制在 2000；若随后被关闭撤销则清空暂存、绝不开幽灵 burst
    fgActive = true;
    for (let i = 0; i < IDLE_DEFERRED_LIMIT + 15; i++) {
      ctrl.handleNotification("session/update", {
        sessionId: sid,
        update: { sessionUpdate: "agent_message_chunk", messageId: "m-cap", content: { type: "text", text: "x" } },
      });
    }
    assert.equal(ctrl.deferredCount(), IDLE_DEFERRED_LIMIT, "延迟帧队列上限必须严格钳制在 2000");
    revokeAcpPoolEntry(sid, entry);
    assert.equal(ctrl.deferredCount(), 0, "撤销时必须清空延迟暂存队列");
    fgActive = false;
    fc.advance(200);
    fc.flushImmediates();
    assert.equal(published.filter((e) => e.type === "run_start").length, 1, "已撤销对象不得回放暂存帧开启幽灵 burst");
  } finally {
    closeAcpSession(sid, { immediate: true });
    try { fs.rmSync(acpSessionFile(tmpDir, sid), { force: true }); } catch { /* 清理会话文件失败可忽略 */ }
  }
});

test("R-74 前后台防抖节奏差异：未完工具 5s 续等（上限 60s）、多步无正文 6s、普通正文 1.5s", () => {
  const sid = `burst-pace-${crypto.randomUUID()}`;
  const fc = createFakeClock(200_000);
  const { entry, epoch } = makeEntry(sid);
  const published = [];

  try {
    const ctrl = createAcpIdleBurstController({
      entry,
      sessionId: sid,
      mountEpoch: epoch,
      hasActiveForegroundRun: () => false,
      clock: fc.clock,
      scheduleImmediate: fc.scheduleImmediate,
      publishEvent: (ev) => published.push(ev),
      notifySettled: () => {},
    });

    // 1. 收到未完成 tool_call：1.5s / 5s / 10s 均不提前结束（未超 60s）
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "tool_call", toolCallId: "tc-slow", title: "run_command", rawInput: { CommandLine: "echo hi" }, status: "in_progress" },
    });
    fc.advance(1500);
    assert.equal(ctrl.isActive(), true, "未完工具不得在 1.5s 提前刷尾");
    fc.advance(8500); // 累计 10s < 60s
    assert.equal(ctrl.isActive(), true, "未完工具在 60s 上限内应持续按 5s 步进等待");

    // 2. 工具完成后尚无正文（midMultiStep）：应拉长防抖至 6s，5s 时仍不结束
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "tool_call_update", toolCallId: "tc-slow", status: "completed", rawOutput: "ok" },
    });
    fc.advance(5000);
    assert.equal(ctrl.isActive(), true, "工具收尾无正文时 5s 内不得拆碎唤醒（需等满 6s）");

    // 3. 随后吐出正文：切换回 1.5s 正常收尾节奏
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "agent_message_chunk", messageId: "m-after-tool", content: { type: "text", text: "工具已完成" } },
    });
    fc.advance(1400);
    assert.equal(ctrl.isActive(), true);
    fc.advance(100);
    assert.equal(ctrl.isActive(), false, "正文静默满 1.5s 后应完成封口");
    assert.equal(published.filter((e) => e.type === "run_end").length, 1);

    // 4. 另一轮：工具一直未完成直到越过 60s 最长等待 -> 强制收口未完工具并结束
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "tool_call", toolCallId: "tc-stuck", title: "Read", rawInput: { path: "a" }, status: "in_progress" },
    });
    fc.advance(59_000);
    assert.equal(ctrl.isActive(), true, "未满 60s 仍继续等待");
    fc.advance(5000);
    assert.equal(ctrl.isActive(), false, "超过 60s 最长等待后必须强制封口并收尾未完工具");
    assert.equal(published.filter((e) => e.type === "run_end").length, 2);
    assert.ok(published.some((e) => e.type === "tool_result" && e.id === "tc-stuck"), "强制封口时应补发未完工具的 tool_result");
  } finally {
    closeAcpSession(sid, { immediate: true });
    try { fs.rmSync(acpSessionFile(tmpDir, sid), { force: true }); } catch { /* 清理会话文件失败可忽略 */ }
  }
});

test("R-74 关闭重入与精确时序：run_end → state → settled 严格保序，重入只结束一次且不复挂", () => {
  const sid = `burst-reenter-${crypto.randomUUID()}`;
  const fc = createFakeClock(300_000);
  const { entry, epoch } = makeEntry(sid);
  const trace = [];
  let persistCalls = 0;
  let rearmCalls = 0;
  let reenterOnEnd = false;

  try {
    const ctrl = createAcpIdleBurstController({
      entry,
      sessionId: sid,
      mountEpoch: epoch,
      hasActiveForegroundRun: () => false,
      clock: fc.clock,
      scheduleImmediate: fc.scheduleImmediate,
      persistAssistantOnly: (payload) => {
        persistCalls++;
        trace.push("persist");
        assert.equal(payload.sessionId, sid);
      },
      publishEvent: (ev) => {
        if (ev.type === "run_start") trace.push("run_start");
        if (ev.type === "run_end") {
          trace.push("run_end");
          if (reenterOnEnd) {
            // 在 run_end 广播中途同步重入关闭与 flushIdle
            assert.equal(entry.flushIdle(true), false, "重入 flushIdle 必须直接幂等返回 false");
            revokeAcpPoolEntry(sid, entry);
            closeAcpSession(sid, { immediate: true });
          }
        }
      },
      onBgChange: () => {
        trace.push(entry.idleRun ? "state:start" : "state:end");
        if (!entry.idleRun && reenterOnEnd) {
          assert.equal(entry.flushIdle(true), false, "state 广播内重入 flushIdle 也必须幂等返回 false");
        }
      },
      onAfterFlushRearm: () => {
        rearmCalls++;
        trace.push("rearm");
      },
      notifySettled: (settledSid) => {
        trace.push(`settled:${settledSid}`);
      },
    });

    // 场景 A：正常刷尾，验证严格顺序 run_start → state:start → persist → run_end → state:end → rearm → (异步) settled
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "agent_message_chunk", messageId: "m-ord", content: { type: "text", text: "正常回报" } },
    });
    fc.advance(1500);
    assert.deepEqual(
      trace,
      ["run_start", "state:start", "persist", "run_end", "state:end", "rearm"],
      "同步阶段应先完成 persist → run_end → state:end → rearm，settled 尚未触发",
    );
    assert.equal(fc.pendingImmediates, 1);
    fc.flushImmediates();
    assert.deepEqual(
      trace,
      ["run_start", "state:start", "persist", "run_end", "state:end", "rearm", `settled:${sid}`],
      "notifyIdleSettled 必须严格晚于 run_end 与状态广播",
    );
    assert.equal(persistCalls, 1);
    assert.equal(rearmCalls, 1);

    // 场景 B：flush 途中触发关闭重入（run_end 与 onBgChange 内重入 flushIdle + revokeAcpPoolEntry + closeAcpSession）
    trace.length = 0;
    reenterOnEnd = true;
    ctrl.handleNotification("session/update", {
      sessionId: sid,
      update: { sessionUpdate: "agent_message_chunk", messageId: "m-re", content: { type: "text", text: "关闭重入测试" } },
    });
    fc.advance(1500);
    fc.flushImmediates();

    assert.equal(trace.filter((x) => x === "run_end").length, 1, "关闭重入绝不得发射二次 run_end");
    assert.equal(trace.filter((x) => x === "persist").length, 1, "关闭重入绝不得二次落盘");
    assert.equal(trace.filter((x) => x === `settled:${sid}`).length, 1, "关闭重入绝不得二次触发 notifyIdleSettled");
    assert.equal(rearmCalls, 1, "已被关闭撤销的条目绝不得再重挂观察器");
    assert.equal(ACP_POOL.has(sid), false);
    assert.ok(trace.indexOf("run_end") < trace.indexOf("state:end"), "run_end 必须先于 state 广播");
    assert.ok(trace.indexOf("state:end") < trace.indexOf(`settled:${sid}`), "settled 必须严格晚于 state 广播");
  } finally {
    closeAcpSession(sid, { immediate: true });
    try { fs.rmSync(acpSessionFile(tmpDir, sid), { force: true }); } catch { /* 清理会话文件失败可忽略 */ }
  }
});
