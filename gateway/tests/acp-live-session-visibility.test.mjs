import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import http from "node:http";
import { CFG, PATHS } from "../gw/config.mjs";
import { RUNS } from "../gw/runs.mjs";
import { listSessions, routeSessions } from "../gw/sessions.mjs";
import { bindBusQueuePort } from "../gw/bus.mjs";
import { routeNative } from "../gw/native.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [...RUNS.values()], snapshot: () => ({ runs: [], queue: [] }) });
import { NEXT } from "../gw/http.mjs";
import { acpSessionFile, persistAcpUserTurn, persistAcpTurn, translateAcpUpdate } from "../gw/acp.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

test("persistAcpUserTurn + persistAcpTurn(existingUserUuid)：首轮提前落盘用户行，回合结束不重复写用户行", () => {
  const sid = "acp-live-turn-" + Date.now();
  const cwd = CFG.workspace;
  const file = acpSessionFile(cwd, sid);
  fs.rmSync(file, { force: true });
  try {
    const startedAt = Date.now() - 500;
    const uId = persistAcpUserTurn({
      cwd,
      sessionId: sid,
      userText: "接管全部工作文件",
      timestamp: new Date(startedAt + 10).toISOString(),
    });
    assert.ok(uId, "应返回 userUuid");
    assert.ok(fs.existsSync(file), "session/prompt 发出前 jsonl 已存在");

    persistAcpTurn({
      cwd,
      sessionId: sid,
      userText: "接管全部工作文件",
      assistantText: "已完成解压与接管。",
      thinking: "先核对 sha256",
      tools: [{ id: "t1", name: "Bash", input: { command: "tar -xf a.tar.zst" }, output: "ok", isError: false }],
      model: "gemini-4-carbon",
      existingUserUuid: uId,
    });

    const lines = fs.readFileSync(file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
    const userMsgLines = lines.filter((l) => l.type === "user" && typeof l.message?.content === "string");
    assert.equal(userMsgLines.length, 1, "只写一条用户提问行，不重复");
    assert.equal(userMsgLines[0].uuid, uId);
    const toolAsst = lines.find((l) => l.type === "assistant" && Array.isArray(l.message?.content) && l.message.content.some((b) => b.type === "tool_use"));
    assert.ok(toolAsst, "应写出工具调用行");
    assert.equal(toolAsst.parentUuid, uId, "工具行应挂在预写入的 userUuid 下");
  } finally {
    fs.rmSync(file, { force: true });
  }
});

test("listSessions 与 GET /api/native/session/:id：首轮 jsonl 尚未落盘的在跑会话也能列出并打开（不 404）", async () => {
  const sid = "live-no-file-" + Date.now();
  const runId = "r-live-no-file-" + Date.now();
  const startedAt = Date.now();
  RUNS.set(runId, {
    id: runId,
    sessionId: sid,
    cwd: CFG.workspace,
    text: "解压 3.17 GB 备份并接管",
    startedAt,
    ended: false,
  });

  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await routeNative(req, res, u, u.pathname)) !== NEXT) return;
    await routeSessions(req, res, u, u.pathname);
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const base = `http://127.0.0.1:${srv.address().port}`;
  try {
    const list = listSessions(50);
    const entry = list.find((s) => s.id === sid);
    assert.ok(entry, "listSessions 应包含尚未落盘的在跑会话");
    assert.match(entry.title, /解压 3\.17 GB/);

    const r1 = await fetch(`${base}/api/native/session/${sid}`);
    assert.equal(r1.status, 200, "打开尚未落盘的在跑会话应返回 200 而非 404");
    const j1 = await r1.json();
    assert.equal(j1.id, sid);
    assert.equal(j1.liveRunId, runId);
    assert.deepEqual(j1.blocks, []);

    const r2 = await fetch(`${base}/api/session/${sid}/agents`);
    assert.equal(r2.status, 200);
    const j2 = await r2.json();
    assert.deepEqual(j2.records, []);
  } finally {
    RUNS.delete(runId);
    await new Promise((r) => srv.close(r));
  }
});

test("上下文条防串台：ACP 丢弃异会话 session/update", () => {
  // ACP 层：不同 sessionId 的 session/update（如子代理或串线通知）直接丢弃
  const emitted = [];
  const st = { sessionId: "sess-B", promptSent: true, usage: { context_tokens: 68000, context_window: 1048576 } };
  translateAcpUpdate({ sessionId: "sess-subagent", update: { sessionUpdate: "usage_update", used: 999999, size: 1048576 } }, st, (e) => emitted.push(e));
  assert.equal(emitted.length, 0);
  assert.equal(st.usage.context_tokens, 68000);
});
