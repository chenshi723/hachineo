// 回归验证：/clear 与 /new 能力描述语义明确区分，且 gateway/gw/run.mjs 对独立 /clear /new 做兜底本地拦截不发给模型
import "../gw/config.mjs";
import { test, afterEach } from "node:test";
import assert from "node:assert/strict";
import path from "node:path";

import { CFG, PATHS } from "../gw/config.mjs";
import { CODEX_COMMAND_META } from "../gw/engine-catalog.mjs";
import { buildCapabilities, setLastInit } from "../gw/caps.mjs";
import { bindEnginePorts } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { onPublish } from "../gw/bus.mjs";
import { RUNS } from "../gw/runs.mjs";
import { QUEUE, endRun, setInterrupted } from "../gw/queue.mjs";
import { startRun } from "../gw/run.mjs";

const EXPECTED_CLEAR_DESC = "清空当前对话记录并重置上下文";
const EXPECTED_NEW_DESC = "保留当前对话，另开一个新对话";

afterEach(() => {
  QUEUE.length = 0;
  for (const r of [...RUNS.values()]) endRun(r, { durationMs: 0 });
  RUNS.clear();
  setInterrupted([]);
  bindEnginePorts(null);
});

test("CODEX_COMMAND_META 与双引擎 buildCapabilities 清晰区分 /clear 与 /new 描述", () => {
  assert.equal(CODEX_COMMAND_META.clear.desc, EXPECTED_CLEAR_DESC);
  assert.equal(CODEX_COMMAND_META.new.desc, EXPECTED_NEW_DESC);
  assert.equal(CODEX_COMMAND_META.clear.local, true);
  assert.equal(CODEX_COMMAND_META.new.local, true);
  assert.notEqual(CODEX_COMMAND_META.clear.desc, CODEX_COMMAND_META.new.desc);

  setLastInit(null);
  bindEnginePorts(AGY_ENGINE_PORTS);
  const agyCaps = buildCapabilities();
  const agyClear = agyCaps.slashCommands.find((c) => c.name === "clear");
  const agyNew = agyCaps.slashCommands.find((c) => c.name === "new");
  assert.ok(agyClear && agyNew, "AGY caps 应包含 clear 与 new");
  assert.equal(agyClear.desc, EXPECTED_CLEAR_DESC);
  assert.equal(agyNew.desc, EXPECTED_NEW_DESC);
  assert.equal(agyClear.local, true);
  assert.equal(agyNew.local, true);

  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  const codexCaps = buildCapabilities();
  const codexClear = codexCaps.slashCommands.find((c) => c.name === "clear");
  const codexNew = codexCaps.slashCommands.find((c) => c.name === "new");
  assert.ok(codexClear && codexNew, "Codex caps 应包含 clear 与 new");
  assert.equal(codexClear.desc, EXPECTED_CLEAR_DESC);
  assert.equal(codexNew.desc, EXPECTED_NEW_DESC);
  assert.equal(codexClear.local, true);
  assert.equal(codexNew.local, true);
});

test("startRun 在 AGY 与 Codex 双引擎下兜底拦截独立 /clear 与 /new（大小写不敏感），绝不发给模型", async () => {
  const prevAgy = PATHS.agy;
  PATHS.agy = path.join(CFG.home, "non-existent-bin-beta04-clear");
  try {
    for (const [label, basePorts] of [["agy", AGY_ENGINE_PORTS], ["codex", CODEX_ENGINE_PORTS]]) {
      let turnCalls = 0;
      const wrappedPorts = {
        ...basePorts,
        turn: {
          ...basePorts.turn,
          runTurn: async (...args) => {
            turnCalls++;
            return basePorts.turn.runTurn(...args);
          },
        },
      };
      bindEnginePorts(null);
      bindEnginePorts(wrappedPorts);

      const events = [];
      const off = onPublish((e) => events.push(e));
      try {
        const cases = [
          ["/clear", "clear"],
          ["  /CLEAR \n", "clear"],
          ["/new", "new"],
          ["\t/New  ", "new"],
        ];
        for (let i = 0; i < cases.length; i++) {
          const [msg, expectedCmd] = cases[i];
          const runId = `beta04-${label}-${expectedCmd}-${i}`;
          await startRun({ id: runId, message: msg, cwd: CFG.workspace, sessionId: `sid-${label}` });
          const endEv = events.find((e) => e.type === "run_end" && e.runId === runId);
          assert.ok(endEv, `${label} ${msg} 应立即本地收口`);
          assert.equal(endEv.localCommand, expectedCmd);
          assert.equal(endEv.failed, undefined);
          assert.match(String(endEv.resultText || ""), expectedCmd === "clear" ? /\/clear/ : /\/new/);
          assert.equal(RUNS.has(runId), false, "收口后不得残留 RUNS 槽位");
        }
        assert.equal(turnCalls, 0, `${label} 独立 /clear 与 /new 绝不得触发 turnPort.runTurn`);
      } finally {
        off();
      }
    }
  } finally {
    PATHS.agy = prevAgy;
  }
});

test("startRun 不误拦截含 /clear 或 /new 的普通正文消息", async () => {
  const prevAgy = PATHS.agy;
  PATHS.agy = path.join(CFG.home, "non-existent-bin-beta04-nonstandalone");
  bindEnginePorts(AGY_ENGINE_PORTS);
  const events = [];
  const off = onPublish((e) => events.push(e));
  try {
    for (const [idx, msg] of ["please /clear this", "/clear the cache", "/new feature"].entries()) {
      const runId = `beta04-normal-${idx}`;
      await startRun({ id: runId, message: msg, cwd: CFG.workspace });
      const endEv = events.find((e) => e.type === "run_end" && e.runId === runId);
      assert.ok(endEv, `${msg} 应结束（因缺 CLI 失败而非本地命令短路）`);
      assert.equal(endEv.localCommand, undefined, `普通消息 "${msg}" 不得被当成 /clear 或 /new 本地命令拦截`);
    }
  } finally {
    off();
    PATHS.agy = prevAgy;
  }
});
