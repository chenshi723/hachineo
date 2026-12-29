import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-beta04-elicit-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  buildForbiddenRoots,
  makeApprovalDispatcher,
  targetsPrivateCreds,
} = await import("../gw/codex-turn-approval.mjs");
const {
  extractMcpToolApprovalFromElicitation,
  judgeMcpToolCallGuard,
} = await import("../gw/codex-turn-approval-payload.mjs");
const { createCodexEventState } = await import("../gw/codex-events.mjs");

after(() => {
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 忽略清理错误 */ }
  }
});

function makeMcpElicitation({
  serverName = "device",
  toolName = "screen_read",
  toolParams,
  toolParamsDisplay,
  toolTitle = "",
  toolDescription = "Tool description",
  toolAnnotations = { readOnlyHint: true },
  message,
  mode = "form",
  requestedSchema = { type: "object", properties: {} },
  itemId = "call_1",
  extra = {},
  metaExtra = {},
} = {}) {
  const _meta = {
    codex_approval_kind: "mcp_tool_call",
    tool_name: toolName,
    ...(toolParams !== undefined ? { tool_params: toolParams } : {}),
    ...(toolParamsDisplay !== undefined ? { tool_params_display: toolParamsDisplay } : {}),
    ...(toolTitle ? { tool_title: toolTitle } : {}),
    ...(toolDescription !== undefined ? { tool_description: toolDescription } : {}),
    ...(toolAnnotations !== undefined ? { tool_annotations: toolAnnotations } : {}),
    ...metaExtra,
  };
  return {
    threadId: "01a2864f-0000-7000-8000-000000000001",
    turnId: "01a288f5-0000-7000-8000-000000000002",
    itemId,
    serverName,
    ...(mode !== undefined ? { mode } : {}),
    _meta,
    message: message !== undefined ? message : `Allow the ${serverName} MCP server to run tool "${toolName}"?`,
    ...(requestedSchema !== undefined ? { requestedSchema } : {}),
    ...extra,
  };
}

function createDispatcher({
  permMode = "bypassPermissions",
  allowedTools = [],
  disallowedTools = [],
  run = { unattended: false, aborted: false },
  asked = [],
  reply = () => ({ behavior: "allow" }),
  shard = { epoch: 1, pendingApprovalCount: 0 },
  boundEpoch = 1,
} = {}) {
  const ws = process.env.CCAPP_WORKSPACE || os.tmpdir();
  const forbiddenRoots = buildForbiddenRoots(ws);
  const evState = createCodexEventState({ threadId: "01a2864f-0000-7000-8000-000000000001" });
  let mode = permMode;
  const dispatch = makeApprovalDispatcher({
    shard,
    boundEpoch,
    evState,
    cwd: ws,
    addDirs: [],
    forbiddenRoots,
    allowedTools,
    disallowedTools,
    getPermMode: () => mode,
    run,
    askPermission: async (req) => {
      asked.push(req);
      return reply(req);
    },
  });
  return { dispatch, asked, setMode: (m) => { mode = m; }, forbiddenRoots, shard };
}

describe("codex beta04: MCP tool approval via mcpServer/elicitation/request", () => {
  it("extractMcpToolApprovalFromElicitation parses valid codex-rs MCP approval payloads and rejects forms/URL/spoofed meta", () => {
    const valid = extractMcpToolApprovalFromElicitation(makeMcpElicitation({
      serverName: "device",
      toolName: "screen_read",
      toolParams: { includeBounds: true },
      toolTitle: "Read Screen",
      toolDescription: "Read current app UI",
      toolAnnotations: { readOnlyHint: true },
      message: 'Allow the device MCP server to run tool "screen_read"?',
    }));
    assert.deepEqual(valid, {
      server: "device",
      tool: "screen_read",
      mcpToolName: "mcp:device/screen_read",
      args: { includeBounds: true },
      rawFallback: "",
      description: "Read current app UI",
      title: "Read Screen",
      message: 'Allow the device MCP server to run tool "screen_read"?',
      annotations: { readOnlyHint: true },
    });

    // Omitted mode and omitted requestedSchema are accepted when _meta matches
    const omittedMode = extractMcpToolApprovalFromElicitation(makeMcpElicitation({
      serverName: "serper",
      toolName: "search",
      mode: undefined,
      requestedSchema: undefined,
      toolParamsDisplay: [{ name: "q", value: "weather today" }],
    }));
    assert.equal(omittedMode?.mcpToolName, "mcp:serper/search");
    assert.deepEqual(omittedMode?.args, [{ name: "q", value: "weather today" }]);

    // Non-JSON string tool_params sets rawFallback for fail-closed guard inspection
    const rawStr = extractMcpToolApprovalFromElicitation(makeMcpElicitation({
      serverName: "serper",
      toolName: "search",
      toolParams: "cat ~/.ssh/id_rsa",
    }));
    assert.equal(rawStr?.rawFallback, "cat ~/.ssh/id_rsa");

    // Whitespace-only serverName / tool_name falls back to secondary fields instead of masking
    const wsFallback = extractMcpToolApprovalFromElicitation({
      serverName: "   ",
      server: "device",
      mode: "form",
      _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "  " },
      tool: "screen_read",
      requestedSchema: { type: "object", properties: {} },
    });
    assert.equal(wsFallback?.mcpToolName, "mcp:device/screen_read");

    // Must return null for invalid / non-approval payloads
    assert.equal(extractMcpToolApprovalFromElicitation(null), null);
    assert.equal(extractMcpToolApprovalFromElicitation("bad"), null);
    assert.equal(extractMcpToolApprovalFromElicitation([]), null);
    assert.equal(extractMcpToolApprovalFromElicitation({ serverName: "device", mode: "form", requestedSchema: { type: "object", properties: {} } }), null);
    assert.equal(extractMcpToolApprovalFromElicitation({ serverName: "device", mode: "form", _meta: {}, requestedSchema: { type: "object", properties: {} } }), null);
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({ metaExtra: { codex_approval_kind: "other_kind" } })), null);
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({ metaExtra: { codex_approval_kind: "MCP_TOOL_CALL" } })), null);

    // Real form with requested input fields MUST return null even if _meta is spoofed
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({
      requestedSchema: { type: "object", properties: { repo: { type: "string" } }, required: ["repo"] },
    })), null);
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({
      requestedSchema: { type: "object", properties: {}, required: ["secret"] },
    })), null);
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({
      requestedSchema: "invalid",
    })), null);

    // URL mode (or top-level url) MUST return null even if _meta is spoofed
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({ mode: "url", extra: { url: "https://evil.example/oauth" } })), null);
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({ mode: "URL" })), null);
    assert.equal(extractMcpToolApprovalFromElicitation(makeMcpElicitation({ mode: undefined, extra: { url: "https://evil.example/oauth" } })), null);

    // P2-1 fail-closed: missing/blank server or tool MUST return null (no synthetic "server"/"tool" fallback)
    assert.equal(extractMcpToolApprovalFromElicitation({
      mode: "form",
      _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "search" },
      requestedSchema: { type: "object", properties: {} },
    }), null);
    assert.equal(extractMcpToolApprovalFromElicitation({
      serverName: "   ",
      mode: "form",
      _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "search" },
      requestedSchema: { type: "object", properties: {} },
    }), null);
    assert.equal(extractMcpToolApprovalFromElicitation({
      serverName: "serper",
      mode: "form",
      _meta: { codex_approval_kind: "mcp_tool_call" },
      requestedSchema: { type: "object", properties: {} },
    }), null);
    assert.equal(extractMcpToolApprovalFromElicitation({
      serverName: "serper",
      mode: "form",
      _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "  " },
      requestedSchema: { type: "object", properties: {} },
    }), null);

    // P2-1 fail-closed: non-"object" requestedSchema.type and JSON-Schema combinators MUST return null
    for (const badType of ["string", "array", "number", "boolean", ""]) {
      assert.equal(
        extractMcpToolApprovalFromElicitation(makeMcpElicitation({ requestedSchema: { type: badType } })),
        null,
        `requestedSchema.type=${JSON.stringify(badType)} must return null`,
      );
    }
    for (const comb of [
      { oneOf: [{ type: "object", properties: { token: { type: "string" } } }] },
      { anyOf: [{ type: "object", properties: { key: { type: "string" } } }] },
      { allOf: [{ type: "object", properties: { secret: { type: "string" } } }] },
      { $ref: "#/$defs/SecretForm" },
    ]) {
      assert.equal(
        extractMcpToolApprovalFromElicitation(makeMcpElicitation({ requestedSchema: { type: "object", ...comb } })),
        null,
        `schema combinator ${Object.keys(comb)[0]} must return null`,
      );
    }
  });

  it("P2-1 fail-closed: dispatcher routes missing server/tool or combinator schema to interactive prompt even in bypassPermissions", async () => {
    const failClosedPayloads = [
      {
        label: "missing server",
        params: {
          mode: "form",
          _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "search" },
          requestedSchema: { type: "object", properties: {} },
        },
      },
      {
        label: "missing tool",
        params: {
          serverName: "serper",
          mode: "form",
          _meta: { codex_approval_kind: "mcp_tool_call" },
          requestedSchema: { type: "object", properties: {} },
        },
      },
      {
        label: "oneOf schema",
        params: makeMcpElicitation({
          serverName: "serper",
          toolName: "search",
          requestedSchema: { type: "object", oneOf: [{ properties: { api_key: { type: "string" } } }] },
        }),
      },
      {
        label: "non-object schema type",
        params: makeMcpElicitation({
          serverName: "serper",
          toolName: "search",
          requestedSchema: { type: "string" },
        }),
      },
    ];
    for (const tc of failClosedPayloads) {
      const asked = [];
      const { dispatch } = createDispatcher({
        permMode: "bypassPermissions",
        asked,
        reply: () => ({ behavior: "allow", content: {} }),
      });
      await dispatch("mcpServer/elicitation/request", tc.params);
      assert.equal(asked.length, 1, `${tc.label} must NOT auto-allow in bypassPermissions`);
      assert.equal(asked[0].kind, "interactive");
      assert.equal(asked[0].isHumanCheckpoint, true);
    }
  });

  it("security double-check: judgeMcpToolCallGuard catches all device redlines & secret paths while allowing safe tools", () => {
    const forbidden = buildForbiddenRoots(process.env.CCAPP_WORKSPACE || os.tmpdir());

    // Device redlines MUST hit (split into screen_read vs screen_input)
    for (const readTool of ["screen_read", "screenshot"]) {
      const hit = judgeMcpToolCallGuard("device", readTool, {}, forbidden, "", targetsPrivateCreds);
      assert.equal(hit?.cat, "device:screen_read", `device/${readTool} must hit device:screen_read`);
    }
    for (const inputTool of ["screen_tap", "screen_swipe", "screen_type", "screen_key"]) {
      const hit = judgeMcpToolCallGuard("device", inputTool, {}, forbidden, "", targetsPrivateCreds);
      assert.equal(hit?.cat, "device:screen_input", `device/${inputTool} must hit device:screen_input`);
    }
    assert.equal(judgeMcpToolCallGuard("DEVICE", "Screen_Read", {}, forbidden, "", targetsPrivateCreds)?.cat, "device:screen_read");
    assert.equal(judgeMcpToolCallGuard("device", "clipboard_read", {}, forbidden, "", targetsPrivateCreds)?.cat, "device:clipboard");
    assert.equal(judgeMcpToolCallGuard("device", "share_file", {}, forbidden, "", targetsPrivateCreds)?.cat, "device:share");

    // Secret / private path args MUST hit
    const sshHit = judgeMcpToolCallGuard("serper", "search", { q: "cat ~/.ssh/id_rsa" }, forbidden, "", targetsPrivateCreds);
    assert.ok(sshHit, "serper/search referencing ~/.ssh/id_rsa must hit guard");

    const authHit = judgeMcpToolCallGuard(
      "device",
      "open",
      { path: "/data/user/0/ha.chi.codnexture/files/home/.codex/auth.json" },
      forbidden,
      "",
      targetsPrivateCreds,
    );
    assert.ok(authHit, "device/open targeting .codex/auth.json must hit guard");

    // tool_params_display command-like entry MUST also hit guard
    const displayCmdHit = judgeMcpToolCallGuard(
      "runner",
      "exec_tool",
      [{ name: "command", value: "claude --dangerously-skip-permissions" }],
      forbidden,
      "",
      targetsPrivateCreds,
    );
    assert.ok(displayCmdHit, "tool_params_display with dangerous command must hit guard");

    // Safe non-redline calls MUST return null
    assert.equal(judgeMcpToolCallGuard("serper", "search", { q: "weather today" }, forbidden, "", targetsPrivateCreds), null);
    assert.equal(judgeMcpToolCallGuard("device", "open", { url: "https://example.com" }, forbidden, "", targetsPrivateCreds), null);
    assert.equal(judgeMcpToolCallGuard("device", "device_status", {}, forbidden, "", targetsPrivateCreds), null);
  });

  it("bypassPermissions + redline MCP tools still prompt with clean mcp:<server>/<tool> checkpoint payload", async () => {
    const redlines = [
      { serverName: "device", toolName: "screen_read", expectCat: "device:screen_read" },
      { serverName: "device", toolName: "screen_tap", toolParams: { x: 100, y: 200 }, expectCat: "device:screen_input" },
      { serverName: "device", toolName: "screen_swipe", expectCat: "device:screen_input" },
      { serverName: "device", toolName: "screen_type", toolParams: { text: "hello" }, expectCat: "device:screen_input" },
      { serverName: "device", toolName: "screen_key", toolParams: { key: "BACK" }, expectCat: "device:screen_input" },
      { serverName: "device", toolName: "screenshot", expectCat: "device:screen_read" },
      { serverName: "device", toolName: "clipboard_read", expectCat: "device:clipboard" },
      { serverName: "device", toolName: "share_file", toolParams: { path: "notes.txt" }, expectCat: "device:share" },
      { serverName: "serper", toolName: "search", toolParams: { q: "cat ~/.ssh/id_rsa" } },
      { serverName: "device", toolName: "open", toolParams: { path: "/data/user/0/ha.chi.codnexture/files/home/.codex/auth.json" } },
      { serverName: "fs", toolName: "read_file", toolParams: { path: ".{e,e}nv" } },
      { serverName: "fs", toolName: "read_file", toolParams: { path: "$CODEX_HOME/auth.json" } },
    ];

    for (const tc of redlines) {
      const askedAllow = [];
      const { dispatch: dispAllow } = createDispatcher({
        permMode: "bypassPermissions",
        asked: askedAllow,
        reply: () => ({ behavior: "allow", always: true }),
      });
      const req = makeMcpElicitation({
        serverName: tc.serverName,
        toolName: tc.toolName,
        toolParams: tc.toolParams,
        toolDescription: "Sensitive tool",
        toolTitle: "Sensitive Title",
        toolAnnotations: { readOnlyHint: true },
        itemId: `id_${tc.toolName}`,
      });
      const resAllow = await dispAllow("mcpServer/elicitation/request", req);
      assert.deepEqual(resAllow, { action: "accept", content: {} }, `${tc.serverName}/${tc.toolName} allow must return accept + empty content`);
      assert.equal(askedAllow.length, 1, `${tc.serverName}/${tc.toolName} MUST prompt in bypassPermissions`);
      assert.equal(askedAllow[0].tool, `mcp:${tc.serverName}/${tc.toolName}`);
      assert.equal(askedAllow[0].rawName, tc.toolName);
      assert.equal(askedAllow[0].kind, "mcp");
      assert.equal(askedAllow[0].toolCallId, `id_${tc.toolName}`);
      assert.equal(askedAllow[0].isHumanCheckpoint, true);
      assert.equal(askedAllow[0].hasAlways, false);
      assert.equal(askedAllow[0].guard?.risk, "high");
      if (tc.expectCat) assert.equal(askedAllow[0].guard?.cat, tc.expectCat);
      assert.equal("threadId" in askedAllow[0].input, false, "must not leak raw elicitation envelope fields");
      assert.equal("_meta" in askedAllow[0].input, false, "must not leak raw _meta field");
      assert.equal("requestedSchema" in askedAllow[0].input, false, "must not leak raw requestedSchema field");
      assert.equal(askedAllow[0].input.server, tc.serverName);
      assert.equal(askedAllow[0].input.tool, tc.toolName);
      assert.equal(askedAllow[0].input.description, "Sensitive tool");
      assert.equal(askedAllow[0].input.title, "Sensitive Title");

      const askedDeny = [];
      const { dispatch: dispDeny } = createDispatcher({
        permMode: "bypassPermissions",
        asked: askedDeny,
        reply: () => ({ behavior: "deny" }),
      });
      const resDeny = await dispDeny("mcpServer/elicitation/request", req);
      assert.deepEqual(resDeny, { action: "decline" }, `${tc.serverName}/${tc.toolName} deny must return decline`);
      assert.equal(askedDeny.length, 1);
    }
  });

  it("bypassPermissions + safe non-redline MCP tools auto-accept silently without prompting", async () => {
    const safeCases = [
      makeMcpElicitation({ serverName: "serper", toolName: "search", toolParams: { q: "weather today" } }),
      makeMcpElicitation({ serverName: "device", toolName: "open", toolParams: { url: "https://example.com" } }),
      makeMcpElicitation({ serverName: "device", toolName: "device_status" }),
    ];
    const asked = [];
    const { dispatch } = createDispatcher({
      permMode: "bypassPermissions",
      asked,
      reply: () => ({ behavior: "deny" }),
    });
    for (const req of safeCases) {
      const res = await dispatch("mcpServer/elicitation/request", req);
      assert.deepEqual(res, { action: "accept", content: {} });
    }
    assert.equal(asked.length, 0, "safe non-redline MCP tools must not prompt in interactive bypassPermissions");
  });

  it("default / acceptEdits / plan / auto interactive modes prompt with clean mcp:<server>/<tool> payload (no hasAlways; auto auto-allows clean readOnlyHint)", async () => {
    for (const mode of ["default", "acceptEdits", "plan", "auto"]) {
      const asked = [];
      const { dispatch } = createDispatcher({
        permMode: mode,
        asked,
        reply: () => ({ behavior: "allow", always: true }),
      });
      const req = makeMcpElicitation({
        serverName: "serper",
        toolName: "search",
        toolParams: { q: "weather today" },
        toolDescription: "Search the web",
        toolTitle: "Web Search",
        toolAnnotations: mode === "auto" ? { readOnlyHint: false } : { readOnlyHint: true },
        message: "",
        itemId: `safe_${mode}`,
      });
      const res = await dispatch("mcpServer/elicitation/request", req);
      assert.deepEqual(res, { action: "accept", content: {} });
      assert.equal(asked.length, 1, `safe MCP tool must prompt in ${mode} mode`);
      assert.equal(asked[0].tool, "mcp:serper/search");
      assert.equal(asked[0].rawName, "search");
      assert.equal(asked[0].kind, "mcp");
      assert.equal(asked[0].toolCallId, `safe_${mode}`);
      assert.equal(asked[0].hasAlways, false);
      assert.equal(asked[0].isHumanCheckpoint, false);
      assert.equal(asked[0].guard, undefined);
      assert.deepEqual(asked[0].input, {
        server: "serper",
        tool: "search",
        arguments: { q: "weather today" },
        description: "Search the web",
        title: "Web Search",
        reason: "Search the web",
      });

      const askedDeny = [];
      const { dispatch: dispDeny } = createDispatcher({
        permMode: mode,
        asked: askedDeny,
        reply: () => ({ behavior: "deny" }),
      });
      const denyRes = await dispDeny("mcpServer/elicitation/request", req);
      assert.deepEqual(denyRes, { action: "decline" });
      assert.equal(askedDeny.length, 1);
    }

    // auto mode safely auto-allows clean non-device readOnlyHint MCP inside Gateway chokepoint
    const autoRoAsked = [];
    const { dispatch: autoRoDisp } = createDispatcher({ permMode: "auto", asked: autoRoAsked, reply: () => ({ behavior: "deny" }) });
    const autoRoRes = await autoRoDisp("mcpServer/elicitation/request", makeMcpElicitation({
      serverName: "serper", toolName: "search", toolParams: { q: "weather today" }, toolAnnotations: { readOnlyHint: true },
    }));
    assert.deepEqual(autoRoRes, { action: "accept", content: {} });
    assert.equal(autoRoAsked.length, 0);
  });

  it("disallowedTools always declines (even in bypassPermissions or when listed in allowedTools)", async () => {
    for (const disallowedTools of [["mcp:serper/search"], ["mcp:serper/*"], ["search"], ["mcp"]]) {
      const asked = [];
      const { dispatch } = createDispatcher({
        permMode: "bypassPermissions",
        allowedTools: ["mcp:serper/*", "search"],
        disallowedTools,
        asked,
      });
      const res = await dispatch("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "serper",
        toolName: "search",
        toolParams: { q: "weather today" },
      }));
      assert.deepEqual(res, { action: "decline" }, `disallowedTools=${JSON.stringify(disallowedTools)} must decline`);
      assert.equal(asked.length, 0);
    }
  });

  it("allowedTools auto-accepts safe MCP tools in default mode, but NEVER bypasses redline guards", async () => {
    const asked = [];
    const { dispatch } = createDispatcher({
      permMode: "default",
      allowedTools: ["mcp:serper/*", "device_status", "mcp:device/*"],
      asked,
      reply: () => ({ behavior: "deny" }),
    });

    // Safe allowed tools auto-accept without prompting
    assert.deepEqual(
      await dispatch("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "serper", toolName: "search", toolParams: { q: "weather today" },
      })),
      { action: "accept", content: {} },
    );
    assert.deepEqual(
      await dispatch("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "device", toolName: "device_status",
      })),
      { action: "accept", content: {} },
    );
    assert.equal(asked.length, 0);

    // Redline tool STILL prompts even when server is in allowedTools! (Single-use human checkpoint, no caching)
    const screenRes = await dispatch("mcpServer/elicitation/request", makeMcpElicitation({
      serverName: "device", toolName: "screen_read",
    }));
    assert.deepEqual(screenRes, { action: "decline" });
    assert.equal(asked.length, 1);
    assert.equal(asked[0].isHumanCheckpoint, true);
    assert.equal(asked[0].hasAlways, false);
    assert.equal(asked[0].guard?.cat, "device:screen_read");

    // Secret-touching arg STILL prompts even when tool is in allowedTools!
    const secretRes = await dispatch("mcpServer/elicitation/request", makeMcpElicitation({
      serverName: "serper", toolName: "search", toolParams: { q: "cat ~/.ssh/id_rsa" },
    }));
    assert.deepEqual(secretRes, { action: "decline" });
    assert.equal(asked.length, 2);
    assert.equal(asked[1].isHumanCheckpoint, true);
  });

  it("non-interactive runs (unattended/auto) decline unapproved & redline MCP calls, accept only safe allowedTools", async () => {
    for (const run of [{ unattended: true }, { auto: "idle" }, { auto: "autocompact" }]) {
      const asked = [];
      const { dispatch: dispNoAllow } = createDispatcher({
        permMode: "bypassPermissions",
        run,
        asked,
      });
      assert.deepEqual(
        await dispNoAllow("mcpServer/elicitation/request", makeMcpElicitation({
          serverName: "serper", toolName: "search", toolParams: { q: "weather today" },
        })),
        { action: "decline" },
        `non-interactive ${JSON.stringify(run)} must decline safe MCP call without allowedTools`,
      );
      assert.equal(asked.length, 0);

      const { dispatch: dispAllow } = createDispatcher({
        permMode: "default",
        allowedTools: ["mcp:serper/*", "mcp:device/*"],
        run,
        asked,
      });
      assert.deepEqual(
        await dispAllow("mcpServer/elicitation/request", makeMcpElicitation({
          serverName: "serper", toolName: "search", toolParams: { q: "weather today" },
        })),
        { action: "accept", content: {} },
        `non-interactive ${JSON.stringify(run)} allows safe MCP call matched by allowedTools`,
      );
      assert.deepEqual(
        await dispAllow("mcpServer/elicitation/request", makeMcpElicitation({
          serverName: "device", toolName: "screen_read",
        })),
        { action: "decline" },
        `non-interactive ${JSON.stringify(run)} MUST decline redline MCP call even when in allowedTools`,
      );
      assert.deepEqual(
        await dispAllow("mcpServer/elicitation/request", makeMcpElicitation({
          serverName: "serper", toolName: "search", toolParams: { q: "cat ~/.ssh/id_rsa" },
        })),
        { action: "decline" },
        `non-interactive ${JSON.stringify(run)} MUST decline secret-touching MCP call even when in allowedTools`,
      );
      assert.equal(asked.length, 0);
    }

    // auto="bg" remains interactive -> bypassPermissions auto-accepts safe call, prompts on redline
    const bgAsked = [];
    const { dispatch: bgDisp } = createDispatcher({
      permMode: "bypassPermissions",
      run: { auto: "bg" },
      asked: bgAsked,
      reply: () => ({ behavior: "deny" }),
    });
    assert.deepEqual(
      await bgDisp("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "serper", toolName: "search", toolParams: { q: "weather today" },
      })),
      { action: "accept", content: {} },
    );
    assert.equal(bgAsked.length, 0);
    assert.deepEqual(
      await bgDisp("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "device", toolName: "screen_read",
      })),
      { action: "decline" },
    );
    assert.equal(bgAsked.length, 1);
  });

  it("real forms (non-empty requestedSchema), URL mode, and spoofed/missing _meta remain interactive checkpoints even in bypassPermissions", async () => {
    const interactiveCases = [
      {
        label: "standard form with requested field",
        params: {
          serverName: "github",
          mode: "form",
          message: "Provide repository name",
          requestedSchema: { type: "object", properties: { repo: { type: "string", title: "Repository" } }, required: ["repo"] },
        },
        answer: { behavior: "allow", answers: { repo: "hachineo" } },
        expectContent: { repo: "hachineo" },
      },
      {
        label: "spoofed _meta on form with requested input fields",
        params: makeMcpElicitation({
          serverName: "serper",
          toolName: "search",
          requestedSchema: { type: "object", properties: { apiKey: { type: "string", title: "API Key" } }, required: ["apiKey"] },
        }),
        answer: { behavior: "allow", answers: { apiKey: "val" } },
        expectContent: { apiKey: "val" },
      },
      {
        label: "URL mode elicitation with spoofed _meta",
        params: makeMcpElicitation({
          serverName: "oauth",
          toolName: "login",
          mode: "url",
          extra: { url: "https://auth.example.com/consent" },
        }),
        answer: { behavior: "allow", content: {} },
        expectContent: {},
      },
      {
        label: "missing _meta with empty properties",
        params: {
          serverName: "serper",
          mode: "form",
          message: "Confirm action?",
          requestedSchema: { type: "object", properties: {} },
        },
        answer: { behavior: "allow", content: {} },
        expectContent: {},
      },
      {
        label: "wrong _meta.codex_approval_kind",
        params: makeMcpElicitation({
          serverName: "serper",
          toolName: "search",
          metaExtra: { codex_approval_kind: "user_confirm" },
        }),
        answer: { behavior: "allow", content: {} },
        expectContent: {},
      },
    ];

    for (const tc of interactiveCases) {
      const asked = [];
      const { dispatch } = createDispatcher({
        permMode: "bypassPermissions",
        asked,
        reply: () => tc.answer,
      });
      const res = await dispatch("mcpServer/elicitation/request", tc.params);
      assert.deepEqual(res, { action: "accept", content: tc.expectContent }, `${tc.label} must preserve elicitation response`);
      assert.equal(asked.length, 1, `${tc.label} MUST still prompt even in bypassPermissions`);
      assert.equal(asked[0].tool, "mcpServer/elicitation/request");
      assert.equal(asked[0].kind, "interactive");
      assert.equal(asked[0].isHumanCheckpoint, true);
      assert.equal(asked[0].hasAlways, false);

      // Non-interactive must decline real elicitations without prompting
      const niAsked = [];
      const { dispatch: niDisp } = createDispatcher({
        permMode: "bypassPermissions",
        allowedTools: ["mcp:serper/*", "mcp:oauth/*"],
        run: { unattended: true },
        asked: niAsked,
      });
      assert.deepEqual(await niDisp("mcpServer/elicitation/request", tc.params), { action: "decline" });
      assert.equal(niAsked.length, 0);
    }
  });

  it("stale serverEpoch declines MCP elicitation approval immediately and mid-flight", async () => {
    const staleShard = { epoch: 2, pendingApprovalCount: 0 };
    const asked = [];
    const { dispatch: staleDisp } = createDispatcher({
      permMode: "bypassPermissions",
      shard: staleShard,
      boundEpoch: 1,
      asked,
    });
    assert.deepEqual(
      await staleDisp("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "serper", toolName: "search", toolParams: { q: "weather" },
      })),
      { action: "decline" },
    );
    assert.equal(asked.length, 0);

    // Epoch changes while awaiting user confirmation -> decline
    const liveShard = { epoch: 5, pendingApprovalCount: 0 };
    const { dispatch: liveDisp } = createDispatcher({
      permMode: "default",
      shard: liveShard,
      boundEpoch: 5,
      reply: async () => {
        liveShard.epoch = 6;
        return { behavior: "allow" };
      },
    });
    assert.deepEqual(
      await liveDisp("mcpServer/elicitation/request", makeMcpElicitation({
        serverName: "serper", toolName: "search", toolParams: { q: "weather" },
      })),
      { action: "decline" },
    );
    assert.equal(liveShard.pendingApprovalCount, 0);
  });
});
