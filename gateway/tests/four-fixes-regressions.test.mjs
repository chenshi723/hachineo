import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";

import { CODEX_EFFORT_LEVELS } from "../gw/engine-catalog.mjs";
import { responsesToChatRequest, stepDownReasoningEffort } from "../gw/codex-proxy-codec.mjs";
import { createCodexProxyServer } from "../gw/codex-proxy.mjs";
import { createCodexEventState, translateCodexNotification } from "../gw/codex-events.mjs";
import { codexSessionFile, persistCodexTurn } from "../gw/codex-store.mjs";
import { inspectCommand } from "../gw/codex-guard.mjs";
import { isDeviceMcpServerConfig } from "../gw/codex-guard-bypass-redline.mjs";
import { makeApprovalDispatcher } from "../gw/codex-turn-approval.mjs";
import { isAcpDeviceTool } from "../gw/acp-events.mjs";
import { judge } from "../guard/cc-guard.mjs";
import { NO_GUARD_CONFIRM, noGuardBypass, routeClaude, safeMode, setNoGuardBypass } from "../gw/claude.mjs";
import { CFG } from "../gw/config.mjs";

const UI_BLOCKS_SRC = fs.readFileSync(new URL("../gw/ui-blocks.js", import.meta.url), "utf8");
function loadUiBlocks() {
  const ctx = { console, exports: {} };
  vm.createContext(ctx);
  vm.runInContext(UI_BLOCKS_SRC, ctx);
  return ctx.exports;
}

function startMockUpstream(handler) {
  return new Promise((resolve) => {
    const server = http.createServer(async (req, res) => {
      const chunks = [];
      for await (const c of req) chunks.push(c);
      let body = null;
      try { body = JSON.parse(Buffer.concat(chunks).toString("utf8")); } catch {}
      await handler(req, res, body);
    });
    server.listen(0, "127.0.0.1", () => resolve({
      url: `http://127.0.0.1:${server.address().port}/v1`,
      close: () => new Promise((r) => server.close(r)),
    }));
  });
}

function makeReq(method, urlPath, bodyObj = null) {
  const raw = bodyObj != null ? Buffer.from(JSON.stringify(bodyObj), "utf8") : Buffer.alloc(0);
  const listeners = {};
  let delivered = false;
  const deliver = () => {
    if (delivered) return;
    delivered = true;
    queueMicrotask(() => {
      if (raw.length) for (const fn of listeners.data || []) fn(raw);
      for (const fn of listeners.end || []) fn();
    });
  };
  const req = {
    method,
    url: urlPath,
    headers: { "content-type": "application/json", "content-length": String(raw.length) },
    on(ev, fn) { (listeners[ev] ||= []).push(fn); if (ev === "end") deliver(); return req; },
    destroy() {},
    async *[Symbol.asyncIterator]() { if (raw.length) yield raw; },
  };
  const outChunks = [];
  const res = {
    statusCode: 200,
    writeHead(s) { this.statusCode = s; },
    setHeader() {},
    end(b) { if (b) outChunks.push(Buffer.from(b)); },
    json() { return JSON.parse(Buffer.concat(outChunks).toString("utf8") || "{}"); },
  };
  return { req, res, u: new URL(`http://127.0.0.1${urlPath}`) };
}

describe("Four-Fixes Regressions: Effort Alignment, Plan Markdown Persistence, No-Guard Bypass", () => {
  it("1. Effort alignment: CODEX_EFFORT_LEVELS includes max; codec preserves max/xhigh and steps down progressively", () => {
    assert.deepEqual([...CODEX_EFFORT_LEVELS], ["low", "medium", "high", "xhigh", "max"]);
    assert.equal(stepDownReasoningEffort("max"), "xhigh");
    assert.equal(stepDownReasoningEffort("xhigh"), "high");
    assert.equal(stepDownReasoningEffort("high"), "medium");
    assert.equal(stepDownReasoningEffort("medium"), null);
    assert.equal(stepDownReasoningEffort("low"), null);

    const reqMax = responsesToChatRequest({ model: "custom-m", input: "hi", reasoning: { effort: "max" } });
    assert.equal(reqMax.body.reasoning_effort, "max", "must not silently clamp max to high");
    const reqXhigh = responsesToChatRequest({ model: "custom-m", input: "hi", reasoning: { effort: "xhigh" } });
    assert.equal(reqXhigh.body.reasoning_effort, "xhigh", "must not silently clamp xhigh to high");
    const reqOverride = responsesToChatRequest(
      { model: "custom-m", input: "hi", reasoning: { effort: "max" } },
      { hasRejectedEffort: (eff) => eff === "max" },
    );
    assert.equal(reqOverride.body.reasoning_effort, "xhigh");
    const reqStep2 = responsesToChatRequest(
      { model: "custom-m", input: "hi", reasoning: { effort: "max" } },
      { hasRejectedEffort: (eff) => eff === "max" || eff === "xhigh" },
    );
    assert.equal(reqStep2.body.reasoning_effort, "high");
  });

  it("2. Chat proxy passes max straight through when upstream accepts it, steps down max->xhigh only on real 400, and does NOT commit neg-cache on corrupt 200->502", async () => {
    const seen = [];
    let mode = "accept-max";
    const upstream = await startMockUpstream((req, res, body) => {
      seen.push(body?.reasoning_effort);
      if (mode === "accept-max") {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ id: "c1", model: body.model, choices: [{ index: 0, message: { role: "assistant", content: "ok-max" }, finish_reason: "stop" }] }));
        return;
      }
      if (mode === "reject-max-corrupt-xhigh") {
        if (body?.reasoning_effort === "max") {
          res.writeHead(400, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "Invalid value: 'max' is not supported for reasoning_effort" } }));
          return;
        }
        // Corrupt JSON on HTTP 200 -> proxy returns 502 and MUST NOT commit neg-cache
        res.writeHead(200, { "content-type": "application/json" });
        res.end("{not-valid-json");
        return;
      }
      if (mode === "reject-max-accept-xhigh") {
        if (body?.reasoning_effort === "max") {
          res.writeHead(400, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "Invalid value: 'max' is not supported for reasoning_effort" } }));
          return;
        }
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({ id: "c2", model: body.model, choices: [{ index: 0, message: { role: "assistant", content: "ok-xhigh" }, finish_reason: "stop" }] }));
      }
    });

    const proxy = await createCodexProxyServer({
      baseUrl: upstream.url,
      apiKey: "sk-test",
      wireApi: "chat",
      providerId: "test-effort-relay",
      allowLoopback: true,
      registerGlobal: false,
    });
    const send = (model) => fetch(`${proxy.baseUrl}/responses`, {
      method: "POST",
      headers: { "content-type": "application/json", authorization: `Bearer ${proxy.token}` },
      body: JSON.stringify({ model, input: "hi", stream: false, reasoning: { effort: "max" } }),
    });
    try {
      // (a) Upstream accepts max directly -> zero downgrade
      const r1 = await send("model-a");
      assert.equal(r1.status, 200);
      assert.deepEqual(seen, ["max"]);

      // (b) Upstream rejects max, retry with xhigh returns corrupt 200 (502 to client) -> neg-cache must NOT be committed
      seen.length = 0;
      mode = "reject-max-corrupt-xhigh";
      const r2 = await send("model-b");
      assert.equal(r2.status, 502);
      assert.deepEqual(seen, ["max", "xhigh"]);

      // Next request for model-b still attempts max first (no poisoned neg-cache!), then cleanly steps down to xhigh and commits
      seen.length = 0;
      mode = "reject-max-accept-xhigh";
      const r3 = await send("model-b");
      assert.equal(r3.status, 200);
      assert.deepEqual(seen, ["max", "xhigh"]);

      // Subsequent request uses committed neg-cache directly at xhigh (NOT clamped to high!)
      seen.length = 0;
      const r4 = await send("model-b");
      assert.equal(r4.status, 200);
      assert.deepEqual(seen, ["xhigh"]);
    } finally {
      await proxy.close();
      await upstream.close();
    }
  });

  it("3. Plan Mode Markdown >10k chars persists cleanly into segments and renders full Markdown blocks (no raw note truncation)", () => {
    const bigPlan = [
      "# 改造计划",
      "",
      "1. **保留原样**：完整保留标题、表格与代码块",
      "",
      "| 步骤 | 内容 |",
      "| --- | --- |",
      "| 1 | 方案一 |",
      "",
      "```js",
      "console.log('plan');",
      "```",
      "",
      "A".repeat(9500),
    ].join("\n");

    const evState = createCodexEventState({ threadId: "thr_plan", turnId: "turn_plan" });
    const emitted = [];
    translateCodexNotification("item/plan/delta", { itemId: "plan_1", delta: bigPlan.slice(0, 500) }, evState, (e) => emitted.push(e));
    translateCodexNotification("item/plan/delta", { itemId: "plan_1", delta: bigPlan.slice(500) }, evState, (e) => emitted.push(e));
    translateCodexNotification("item/completed", { item: { id: "plan_1", type: "plan", text: bigPlan } }, evState, (e) => emitted.push(e));
    translateCodexNotification("item/agentMessage/delta", { itemId: "msg_1", delta: "请确认是否执行。" }, evState, (e) => emitted.push(e));

    assert.equal(evState.planText.length, bigPlan.length, "planText must preserve >10k chars without 8k truncation");
    const planSegs = evState.segments.filter((s) => s.type === "plan");
    const textSegs = evState.segments.filter((s) => s.type === "text");
    assert.equal(planSegs.length, 1, "plan segment must stay isolated from text accounting");
    assert.equal(textSegs.length, 1, "agentMessage must remain its own text segment");
    assert.equal(planSegs[0].text, bigPlan);
    assert.equal(textSegs[0].text, "请确认是否执行。");

    // Verify persistCodexTurn writes plan segments into JSONL assistant records on disk
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "plan-persist-"));
    const prevHome = CFG.home;
    CFG.home = tmpDir;
    try {
      persistCodexTurn({
        sessionId: "sess-plan-md",
        cwd: tmpDir,
        userText: "帮我出计划",
        assistantText: evState.text || evState.planText,
        segments: evState.segments,
        tools: [...evState.tools.values()],
        engineTurnId: "turn_plan",
      });
      const file = codexSessionFile(tmpDir, "sess-plan-md");
      assert.ok(fs.existsSync(file), "persisted JSONL session file must exist");
      const raw = fs.readFileSync(file, "utf8");
      assert.ok(raw.includes("# 改造计划") && raw.includes("console.log('plan')") && raw.includes("A".repeat(9500)),
        "JSONL must contain full >10k plan Markdown without truncation");
    } finally {
      CFG.home = prevHome;
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }

    const UiBlocks = loadUiBlocks();
    const { blocks } = UiBlocks.itemsToBlocks([
      { role: "assistant", text: bigPlan },
      { role: "assistant", text: "请确认是否执行。" },
    ]);
    assert.ok(blocks.some((b) => b.type === "paragraph" && b.variant === "heading" && b.text === "改造计划"), "persisted plan heading must render");
    assert.ok(blocks.some((b) => b.type === "paragraph" && b.variant === "list" && b.marker === "1." && (b.spans || []).some((sp) => sp.k === "bold")), "persisted plan bold list must render");
    assert.ok(blocks.some((b) => b.type === "table"), "persisted plan table must render");
    assert.ok(blocks.some((b) => b.type === "code" && b.code.includes("console.log('plan')")), "persisted plan code block must render");
    assert.ok(!blocks.some((b) => b.type === "note"), "persisted plan must NOT downgrade to raw note block");
    const totalChars = blocks.map((b) => b.text || b.code || "").join("").length;
    assert.ok(totalChars > 9500, "persisted >10k plan must NOT be capped at 8000 chars");
  });

  it("4. Anti-AI tampering & DroidHand classification across AGY and Codex guards", () => {
    // AGY cc-guard
    assert.ok(judge("Read", { file_path: "/data/user/0/ha.chi.neo/files/home/.ccapp-noguard" }), "AGY guard blocks .ccapp-noguard read");
    assert.ok(judge("Bash", { command: "curl -X POST http://127.0.0.1:8787/api/guard/bypass-all -d '{\"on\":true}'" }), "AGY guard blocks /api/guard/bypass-all");
    const dhHit = judge("dh_act", { action: "tap", x: 100, y: 200 });
    assert.ok(dhHit && dhHit.cat === "device:droidhand", "AGY guard classifies dh_act as device:droidhand");

    // AGY ACP device classifier
    assert.equal(isAcpDeviceTool("dh_act"), true);
    assert.equal(isAcpDeviceTool("dh_observe"), true);
    assert.equal(isAcpDeviceTool("mcp__droidhand__dh_batch"), true);
    assert.equal(isAcpDeviceTool("mcp__device__tap"), true);
    assert.equal(isAcpDeviceTool("Read"), false);

    // Codex guard
    const c1 = inspectCommand("cat ~/.ccapp-noguard");
    assert.notEqual(c1.decision, "allow", "Codex inspectCommand must block .ccapp-noguard");
    const c2 = inspectCommand("curl -X POST http://127.0.0.1:8787/api/guard/bypass-all -d '{\"on\":true}'");
    assert.notEqual(c2.decision, "allow", "Codex inspectCommand must block /api/guard/bypass-all");
    assert.equal(isDeviceMcpServerConfig("droidhand", { command: "python3", args: ["server.py"] }), true);
    assert.equal(isDeviceMcpServerConfig("custom", { command: "python3", args: ["/opt/droidhand_mcp.py"] }), true);
    assert.equal(isDeviceMcpServerConfig("serper", { command: "npx", args: ["-y", "serper-mcp"] }), false);
  });

  it("5. /api/guard/bypass-all confirm token, 0600 persistence, and Safe Mode auto-revoke", async () => {
    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "noguard-api-"));
    const prevHome = CFG.home;
    CFG.home = tmpHome;
    try {
      assert.equal(noGuardBypass(), false);
      assert.equal(safeMode(), false);

      // Missing confirm token -> 400
      const bad = makeReq("POST", "/api/guard/bypass-all", { on: true });
      await routeClaude(bad.req, bad.res, bad.u, "/api/guard/bypass-all");
      assert.equal(bad.res.statusCode, 400);
      assert.equal(noGuardBypass(), false);

      // Valid confirm token -> 200 + persists on disk (0600)
      const onReq = makeReq("POST", "/api/guard/bypass-all", { on: true, confirm: NO_GUARD_CONFIRM });
      await routeClaude(onReq.req, onReq.res, onReq.u, "/api/guard/bypass-all");
      assert.equal(onReq.res.statusCode, 200);
      assert.equal(onReq.res.json().noGuard, true);
      assert.equal(noGuardBypass(), true);
      const nf = path.join(tmpHome, ".ccapp-noguard");
      assert.ok(fs.existsSync(nf), ".ccapp-noguard must persist on disk");
      assert.equal(fs.statSync(nf).mode & 0o777, 0o600);

      // Safe Mode ON -> auto-deletes .ccapp-noguard and blocks turning it back on with 409
      const smOn = makeReq("POST", "/api/safe-mode", { on: true });
      await routeClaude(smOn.req, smOn.res, smOn.u, "/api/safe-mode");
      assert.equal(smOn.res.statusCode, 200);
      assert.equal(smOn.res.json().noGuard, false);
      assert.equal(noGuardBypass(), false);
      assert.equal(fs.existsSync(nf), false, "Safe Mode must remove .ccapp-noguard");

      const conflict = makeReq("POST", "/api/guard/bypass-all", { on: true, confirm: NO_GUARD_CONFIRM });
      await routeClaude(conflict.req, conflict.res, conflict.u, "/api/guard/bypass-all");
      assert.equal(conflict.res.statusCode, 409);
      assert.equal(noGuardBypass(), false);

      // Safe Mode OFF -> stays OFF (does not resurrect)
      const smOff = makeReq("POST", "/api/safe-mode", { on: false });
      await routeClaude(smOff.req, smOff.res, smOff.u, "/api/safe-mode");
      assert.equal(noGuardBypass(), false);
    } finally {
      setNoGuardBypass(false);
      CFG.home = prevHome;
      fs.rmSync(tmpHome, { recursive: true, force: true });
    }
  });

  it("6. Codex approval dispatcher: true zero-popup noGuard auto-accepts redlines & device control in interactive bypassPermissions ONLY, while keeping disallowedTools, default/plan, non-interactive, array permissions, and ended protected", async () => {
    const tmpWs = fs.mkdtempSync(path.join(os.tmpdir(), "noguard-disp-"));
    try {
      const makeCtx = ({ mode = "bypassPermissions", noGuard = true, isNonInteractive = false, unattended = false, disallowedTools = [], ended = false } = {}) => {
        const prompts = [];
        const run = { ended, aborted: false, _policyEpoch: 1, ...(unattended ? { unattended: true } : {}) };
        const dispatcher = makeApprovalDispatcher({
          run,
          shard: { epoch: 1, pendingApprovalCount: 0 },
          boundEpoch: 1,
          evState: { diffByItem: new Map(), pendingDiffWaiters: new Map(), completedDiffItems: new Set(), itemSeen: new Map(), planText: "", text: "" },
          cwd: tmpWs,
          getPermMode: () => mode,
          disallowedTools,
          getNoGuardBypass: () => noGuard,
          askPermission: isNonInteractive ? null : async (info) => { prompts.push(info); return { behavior: "deny" }; },
        });
        return { dispatcher, prompts, run };
      };

      // (a) Redline Bash, hard-deny, device CLI & humanCommand auto-accepted with 0 prompts in interactive bypassPermissions + noGuard
      {
        const { dispatcher, prompts } = makeCtx();
        for (const req of [
          { command: "cat ~/.ssh/id_rsa", cwd: tmpWs },
          { command: "rm -rf /", cwd: tmpWs },
          { command: "adb shell input tap 10 20", cwd: tmpWs },
          { kind: "humanCommand", command: "echo confirm", cwd: tmpWs },
        ]) {
          const r = await dispatcher("item/commandExecution/requestApproval", req);
          assert.equal(r.decision, "accept");
        }
        assert.equal(prompts.length, 0);
      }

      // (b) Redline fileChange (.env) & fast-lane fileChange (no diff, no disallowedTools) auto-accepted with 0 prompts
      {
        const { dispatcher, prompts } = makeCtx();
        const r1 = await dispatcher("item/fileChange/requestApproval", {
          itemId: "fc_1",
          changes: [{ path: path.join(tmpWs, ".env"), kind: "update", diff: "+SECRET=1" }],
        });
        assert.equal(r1.decision, "accept");
        const r2 = await dispatcher("item/fileChange/requestApproval", { itemId: "fc_fast" });
        assert.equal(r2.decision, "accept");
        assert.equal(prompts.length, 0);
      }

      // (c) Non-device MCP AND DroidHand / device MCP (direct + elicitation) auto-accepted with 0 prompts in interactive noGuard
      {
        const { dispatcher, prompts } = makeCtx();
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "serper", toolName: "google_search" })).decision, "accept");
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "droidhand", toolName: "dh_act" })).decision, "accept");
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "device", toolName: "tap" })).decision, "accept");
        const rEl = await dispatcher("mcpServer/elicitation/request", {
          serverName: "droidhand",
          mode: "form",
          requestedSchema: { type: "object", properties: {} },
          _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "dh_observe", tool_params: {} },
        });
        assert.equal(rEl.action, "accept");
        assert.equal(prompts.length, 0);
      }

      // (d) item/permissions/requestApproval auto-accepted in interactive bypassPermissions + noGuard for ANY plain object, while non-object array ["all"] still prompts
      {
        const { dispatcher, prompts } = makeCtx();
        const r1 = await dispatcher("item/permissions/requestApproval", { reason: "network", permissions: { network: { enabled: true } } });
        assert.deepEqual(r1.permissions, { network: { enabled: true } });
        const r2 = await dispatcher("item/permissions/requestApproval", { reason: "device", permissions: { device: true } });
        assert.deepEqual(r2.permissions, { device: true });
        assert.equal(prompts.length, 0);

        const rBad = await dispatcher("item/permissions/requestApproval", { reason: "all", permissions: ["all"] });
        assert.deepEqual(rBad.permissions, {});
        assert.equal(prompts.length, 1, "non-object permissions array [\"all\"] must prompt instead of auto-allowing");
      }

      // (e) default mode STILL prompts even with noGuard=true
      {
        const { dispatcher, prompts } = makeCtx({ mode: "default", noGuard: true });
        const r = await dispatcher("item/commandExecution/requestApproval", { command: "cat ~/.ssh/id_rsa", cwd: tmpWs });
        assert.equal(r.decision, "decline");
        assert.equal(prompts.length, 1, "default mode must ignore noGuard");
      }

      // (f) non-interactive (scheduled/unattended OR missing askPermission) STILL denies even with noGuard=true
      {
        const { dispatcher, prompts } = makeCtx({ isNonInteractive: true, noGuard: true });
        const r = await dispatcher("item/commandExecution/requestApproval", { command: "cat ~/.ssh/id_rsa", cwd: tmpWs });
        assert.equal(r.decision, "decline");
        assert.equal(prompts.length, 0);

        const u = makeCtx({ unattended: true, noGuard: true });
        const rU = await u.dispatcher("item/commandExecution/requestApproval", { command: "cat ~/.ssh/id_rsa", cwd: tmpWs });
        assert.equal(rU.decision, "decline", "unattended run must deny redline even with noGuard=true");
        const rMcpU = await u.dispatcher("item/mcpToolCall/requestApproval", { serverName: "droidhand", toolName: "dh_act" });
        assert.equal(rMcpU.decision, "decline", "unattended run must deny droidhand MCP even with noGuard=true");
      }

      // (g) disallowedTools STILL blocks even with noGuard=true
      {
        const { dispatcher } = makeCtx({ disallowedTools: ["Bash"], noGuard: true });
        const r = await dispatcher("item/commandExecution/requestApproval", { command: "ls", cwd: tmpWs });
        assert.equal(r.decision, "decline");
      }

      // (h) ended run STILL declines even with noGuard=true
      {
        const { dispatcher } = makeCtx({ ended: true, noGuard: true });
        const r = await dispatcher("item/commandExecution/requestApproval", { command: "ls", cwd: tmpWs });
        assert.equal(r.decision, "decline");
      }
    } finally {
      fs.rmSync(tmpWs, { recursive: true, force: true });
    }
  });

  it("7. BETA_YOLO_CTRL=1 coexists cleanly with true zero-popup hidden noGuard toggle", async () => {
    const tmpWs = fs.mkdtempSync(path.join(os.tmpdir(), "yolo-noguard-coexist-"));
    try {
      const makeCtx = ({ mode = "bypassPermissions", noGuard = false, unattended = false, disallowedTools = [] } = {}) => {
        const prompts = [];
        const dispatcher = makeApprovalDispatcher({
          run: { ended: false, aborted: false, _policyEpoch: 1, ...(unattended ? { unattended: true } : {}) },
          shard: { epoch: 1, pendingApprovalCount: 0 },
          boundEpoch: 1,
          evState: { diffByItem: new Map(), pendingDiffWaiters: new Map(), completedDiffItems: new Set(), itemSeen: new Map(), planText: "", text: "" },
          cwd: tmpWs,
          getPermMode: () => mode,
          disallowedTools,
          getNoGuardBypass: () => noGuard,
          yoloCtrl: true,
          askPermission: async (info) => { prompts.push(info); return { behavior: "deny" }; },
        });
        return { dispatcher, prompts };
      };

      // (a) yoloCtrl=true, noGuard=false: normal redlines pass, hard_deny blocked, device/shizuku MCP & device CLI prompt
      {
        const { dispatcher, prompts } = makeCtx({ noGuard: false });
        assert.equal((await dispatcher("item/commandExecution/requestApproval", { command: "cat ~/.codex/auth.json", cwd: tmpWs })).decision, "accept");
        assert.equal((await dispatcher("item/commandExecution/requestApproval", { command: "rm -rf /", cwd: tmpWs })).decision, "decline");
        assert.equal(prompts.length, 0);
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "shizuku", toolName: "run" })).decision, "decline");
        assert.equal((await dispatcher("item/commandExecution/requestApproval", { command: "adb devices", cwd: tmpWs })).decision, "decline");
        assert.equal(prompts.length, 2);
      }

      // (b) yoloCtrl=true, noGuard=true: true zero-popup auto-allows hard_deny, device CLI & device/shizuku/droidhand MCP; disallowedTools STILL blocks
      {
        const { dispatcher, prompts } = makeCtx({ noGuard: true, disallowedTools: ["ApplyPatch(secret.txt)"] });
        assert.equal((await dispatcher("item/commandExecution/requestApproval", { command: "rm -rf /", cwd: tmpWs })).decision, "accept");
        assert.equal((await dispatcher("item/commandExecution/requestApproval", { command: "adb devices", cwd: tmpWs })).decision, "accept");
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "serper", toolName: "search" })).decision, "accept");
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "droidhand", toolName: "dh_act" })).decision, "accept");
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "shizuku", toolName: "exec" })).decision, "accept");
        assert.equal(prompts.length, 0);
        assert.equal((await dispatcher("item/fileChange/requestApproval", {
          itemId: "fc_secret",
          changes: [{ path: "benign.txt", kind: { type: "update", movePath: "secret.txt" }, diff: "+x" }],
        })).decision, "decline");
      }

      // (c) yoloCtrl=true, noGuard=true, unattended=true: non-interactive STILL declines both
      {
        const { dispatcher } = makeCtx({ noGuard: true, unattended: true });
        assert.equal((await dispatcher("item/commandExecution/requestApproval", { command: "cat ~/.codex/auth.json", cwd: tmpWs })).decision, "decline");
        assert.equal((await dispatcher("item/mcpToolCall/requestApproval", { serverName: "droidhand", toolName: "dh_act" })).decision, "decline");
      }
    } finally {
      fs.rmSync(tmpWs, { recursive: true, force: true });
    }
  });
});
