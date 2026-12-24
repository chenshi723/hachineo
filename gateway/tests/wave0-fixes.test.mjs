import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {
  closeAllAcpClients,
  isAcpToolDisallowed,
  resolveAcpToolName,
  runAcpTurn,
  translateAcpUpdate,
} from "../gw/acp.mjs";
import { routeRun } from "../gw/run.mjs";
import { RUNS } from "../gw/runs.mjs";
import { NEXT } from "../gw/http.mjs";
import { registryFlockFixture } from "./fixtures/registry-flock.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

test("2.3: resolveAcpToolName 不允许带参数的 run_command title 绕过 acpToolGroups / disallowedTools", () => {
  assert.equal(resolveAcpToolName({ title: "run_command echo hi", kind: "execute" }, { CommandLine: "echo hi" }), "run_command");
  assert.equal(resolveAcpToolName({ title: "run_command echo hi" }, {}), "run_command");
  assert.equal(resolveAcpToolName({ title: "run_command (build)" }, { CommandLine: "make" }), "run_command (build)");
  assert.equal(resolveAcpToolName({ title: "RUN_COMMAND" }, {}), "RUN_COMMAND");

  assert.equal(isAcpToolDisallowed(resolveAcpToolName({ title: "run_command echo hi" }, {}), "", ["Bash"]), true);
  assert.equal(isAcpToolDisallowed(resolveAcpToolName({ title: "run_command echo hi" }, {}), "", ["run_command"]), true);
  assert.equal(isAcpToolDisallowed(resolveAcpToolName({ title: "run_command (build)" }, {}), "", ["Bash"]), true);
});

test("6.3: 占位 tool_call 经后续 tool_call_update 晋升为 invoke_subagent 时仅发射一次 start", () => {
  const bg = [];
  const st = {
    text: "",
    thinking: "",
    tools: new Map(),
    usage: null,
    sessionId: "s-63",
    onBgAdd: (t) => bg.push(t),
    onBgRemove() {},
  };
  const evs = [];
  const emit = (e) => evs.push(e);

  // 初始占位 tool_call 没有有效工具名和 rawInput
  translateAcpUpdate({
    sessionUpdate: "tool_call",
    toolCallId: "tc-promote",
    title: "Tool",
    rawInput: {},
    status: "pending",
  }, st, emit);
  assert.equal(evs.filter((e) => e.type === "ag" && e.k === "spawn").length, 0);
  assert.equal(bg.length, 0);

  // 后续 tool_call_update 补齐 rawInput 与 title，晋升为 invoke_subagent
  translateAcpUpdate({
    sessionUpdate: "tool_call_update",
    toolCallId: "tc-promote",
    title: "Run invoke_subagent",
    rawInput: { TypeName: "research", Prompt: "audit codebase" },
    status: "in_progress",
  }, st, emit);
  assert.equal(evs.filter((e) => e.type === "ag" && e.k === "spawn").length, 1);
  assert.equal(bg.length, 1);

  // 再次收到 in_progress 更新不得重复发射 start
  translateAcpUpdate({
    sessionUpdate: "tool_call_update",
    toolCallId: "tc-promote",
    rawInput: { Role: "Researcher" },
    status: "in_progress",
  }, st, emit);
  assert.equal(evs.filter((e) => e.type === "ag" && e.k === "spawn").length, 1);
  assert.equal(bg.length, 1);

  // 另一种路径：占位直接跳到终态 completed 并带 rawInput，也应先发 start 再发 done
  translateAcpUpdate({
    sessionUpdate: "tool_call",
    toolCallId: "tc-promote-term",
    title: "Tool",
    rawInput: {},
    status: "pending",
  }, st, emit);
  translateAcpUpdate({
    sessionUpdate: "tool_call_update",
    toolCallId: "tc-promote-term",
    title: "Run send_message",
    rawInput: { Recipient: "sub-1", Message: "hello" },
    status: "completed",
    rawOutput: "sent",
  }, st, emit);
  const msgTypes = evs.filter((e) => e.type === "ag" && e.mid === "tc-promote-term").map((e) => e.k);
  assert.deepEqual(msgTypes, ["msg", "msg_ok"]);
});

test("6.4: /api/task/stop 在存在 run 且 run.stopTask 返回 false 时仍回退 stopAcpBgTask", async () => {
  const tmp = fs.mkdtempSync(path.join(process.env.CCAPP_HOME, "w0-taskstop-"));
  const mockBin = path.join(tmp, "mock-agy-bg");
  const sid = "acp-bg-stop-" + Date.now().toString(36);
  fs.writeFileSync(mockBin, `#!${process.execPath}
const rl = require("node:readline").createInterface({ input: process.stdin, crlfDelay: Infinity });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (l) => {
  const t = l.trim(); if (!t) return;
  const m = JSON.parse(t);
  if (m.method === "initialize") return send({ jsonrpc: "2.0", id: m.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true }, authMethods: [{ id: "oauth-personal" }] } });
  if (m.method === "authenticate") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
  if (m.method === "session/set_mode" || m.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: m.id, result: { ok: true } });
  if (m.method === "session/new") return send({ jsonrpc: "2.0", id: m.id, result: { sessionId: "${sid}" } });
  if (m.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "${sid}", update: { sessionUpdate: "tool_call", toolCallId: "tc-bg-9", title: "sleep 30", kind: "execute", rawInput: { CommandLine: "sleep 30" }, status: "in_progress" } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "${sid}", update: { sessionUpdate: "tool_call_update", toolCallId: "tc-bg-9", status: "completed", rawOutput: "Tool is running in the background\\nTaskId: task-bg-9" } } });
    return send({ jsonrpc: "2.0", id: m.id, result: { stopReason: "end_turn" } });
  }
});
`, { mode: 0o755 });

  const srv = http.createServer(async (req, res) => {
    try {
      const u = new URL(req.url, "http://127.0.0.1");
      if ((await routeRun(req, res, u, u.pathname)) !== NEXT) return;
      res.writeHead(404).end();
    } catch (err) {
      res.writeHead(500, { "content-type": "application/json" }).end(JSON.stringify({ error: err.message }));
    }
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));

  const fakeRunId = "run-dummy-" + Date.now().toString(36);
  let stopTaskCalls = 0;
  try {
    const r = await runAcpTurn({
      bin: process.execPath,
      args: [mockBin],
      cwd: process.env.CCAPP_WORKSPACE,
      env: process.env,
      prompt: "run bg",
      permMode: "bypassPermissions",
      authType: "oauth-personal",
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r.ok, true, r.error);

    RUNS.set(fakeRunId, {
      id: fakeRunId,
      cid: "cid-dummy",
      text: "dummy",
      sessionId: sid,
      startedAt: Date.now(),
      idle: false,
      inputOpen: true,
      ended: false,
      bgList: [],
      stopTask: () => { stopTaskCalls++; return false; },
    });

    const resp = await fetch(`http://127.0.0.1:${srv.address().port}/api/task/stop`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ runId: fakeRunId, sessionId: sid, taskId: "task-bg-9" }),
    });
    const body = await resp.json();
    assert.equal(resp.status, 200);
    assert.equal(body.ok, true);
    assert.equal(stopTaskCalls, 1);
  } finally {
    RUNS.delete(fakeRunId);
    closeAllAcpClients();
    srv.closeAllConnections?.();
    srv.close();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("8.4: registry-flock fixture 兼容父级软链目录（如 Android /data/user/0 -> /data/data）且仍拒绝越界软链", () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "w0-flock-"));
  try {
    const realBase = path.join(root, "real");
    const linkBase = path.join(root, "link");
    fs.mkdirSync(realBase, { recursive: true });
    fs.symlinkSync(realBase, linkBase);

    const tmp = path.join(linkBase, "hachineo-test-abc");
    const usr = path.join(tmp, "usr");
    const home = path.join(tmp, "home");
    fs.mkdirSync(path.join(usr, "bin"), { recursive: true });
    fs.mkdirSync(home, { recursive: true });

    const fx = registryFlockFixture(usr, home, tmp);
    assert.equal(fx.tool, path.join(usr, "bin/flock"));

    // 若 usr 本身是指向外部的软链，必须拒绝
    const badTmp = path.join(linkBase, "hachineo-test-bad");
    const badHome = path.join(badTmp, "home");
    const evil = path.join(root, "evil");
    fs.mkdirSync(badTmp, { recursive: true });
    fs.mkdirSync(badHome, { recursive: true });
    fs.mkdirSync(evil, { recursive: true });
    fs.symlinkSync(evil, path.join(badTmp, "usr"));
    assert.throws(() => registryFlockFixture(path.join(badTmp, "usr"), badHome, badTmp));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
