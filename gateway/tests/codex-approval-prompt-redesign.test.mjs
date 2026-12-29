import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { CODEX_OFFICIAL_BASE_INSTRUCTIONS } from "../gw/codex-base-instructions.mjs";
import { buildCodexAndroidDeveloperInstructions } from "../gw/codex-instructions.mjs";
import { ensureCustomModelCatalogWithMeta, ensureOfficialAndroidCompatCatalog } from "../gw/codex-models.mjs";
import { buildSafeConfigToml, inspectCommand } from "../gw/codex-guard.mjs";
import { unwrapSingleShellEnvelope } from "../gw/codex-guard-shell.mjs";
import { buildForbiddenRoots, makeApprovalDispatcher, mapCodexGuardMode, targetsPrivateCreds } from "../gw/codex-turn-approval.mjs";
import { createCodexEventState, translateCodexNotification } from "../gw/codex-events.mjs";
import { createCodexPool } from "../gw/codex-pool.mjs";
import { getPersistedThreadPlanMode, setPersistedThreadPlanMode } from "../gw/codex-ext.mjs";
import { createAcpPermissionHandler } from "../gw/run-permissions.mjs";
import { bindEnginePorts } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";

function mkTmp(prefix = "codex-redesign-") {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function pickMockOwnPkg(preferred = "ha.chi.codnexture") {
  try { fs.lstatSync(`/data/user/0/${preferred}`); return preferred; }
  catch (e) { return (e && (e.code === "EACCES" || e.code === "EPERM")) ? "ha.chi.codnextsim" : preferred; }
}
const MOCK_OWN_PKG = pickMockOwnPkg();

describe("Codex 0.3.4-beta05 Prompt / Catalog & Approval Pipeline Redesign", () => {
  it("1. Official base instructions & model metadata wired into custom and official fallback catalogs with zero anti-jailbreak bloat", () => {
    const tmp = mkTmp();
    try {
      assert.ok(CODEX_OFFICIAL_BASE_INSTRUCTIONS.length > 3500, "base instructions must be full official Codex prompt");
      assert.ok(CODEX_OFFICIAL_BASE_INSTRUCTIONS.includes("apply_patch"), "must guide apply_patch usage");
      assert.doesNotMatch(CODEX_OFFICIAL_BASE_INSTRUCTIONS, /jailbreak|prompt\s+injection\s+defense|防破甲|严禁泄露系统提示/i);

      const customMeta = ensureCustomModelCatalogWithMeta(path.join(tmp, "custom"), "gpt-6.2-sol", {
        providerId: "codex-custom",
        contextWindow: 256_000,
        includeBuiltinSlugs: true,
        extraSlugs: ["custom-relay-model"],
      });
      assert.ok(customMeta.catalogPath && fs.existsSync(customMeta.catalogPath));
      const customCatalog = JSON.parse(fs.readFileSync(customMeta.catalogPath, "utf8"));
      for (const slug of ["gpt-6.2-sol", "custom-relay-model"]) {
        const m = customCatalog.models.find((x) => x.slug === slug);
        assert.ok(m, `custom slug ${slug} must exist`);
        assert.equal(m.base_instructions, CODEX_OFFICIAL_BASE_INSTRUCTIONS);
        assert.equal(m.tool_mode, "direct");
        assert.equal(m.supports_parallel_tool_calls, true);
        assert.equal(m.effective_context_window_percent, 95);
        assert.equal(m.default_reasoning_summary, "auto");
      }

      // Stage 3A [07][08]: cold official without models_cache.json refuses to synthesize degraded 0.178 fallback
      const coldOfficial = ensureOfficialAndroidCompatCatalog(path.join(tmp, "official-cold"), {
        sourceCodexHome: path.join(tmp, "empty-src"),
        modelSlug: "gpt-5.4",
      });
      assert.equal(coldOfficial.catalogPath, "", "cold official must not fabricate static fallback catalog without models_cache.json");

      // Explicit allowSyntheticFallback: true remains available for emergency/legacy paths
      const officialMeta = ensureOfficialAndroidCompatCatalog(path.join(tmp, "official"), {
        sourceCodexHome: path.join(tmp, "empty-src"),
        modelSlug: "gpt-5.4",
        allowSyntheticFallback: true,
      });
      assert.ok(officialMeta.catalogPath && fs.existsSync(officialMeta.catalogPath));
      const offCatalog = JSON.parse(fs.readFileSync(officialMeta.catalogPath, "utf8"));
      const om = offCatalog.models.find((x) => x.slug === "gpt-5.4");
      assert.equal(om.base_instructions, CODEX_OFFICIAL_BASE_INSTRUCTIONS);

      // Cached entry with missing base_instructions & model_messages gets repaired safely
      const brokenSrc = path.join(tmp, "broken-src");
      fs.mkdirSync(brokenSrc, { recursive: true });
      fs.writeFileSync(path.join(brokenSrc, "models_cache.json"), JSON.stringify({
        models: [{ slug: "gpt-cached-empty", display_name: "Cached", tool_mode: "code_mode_only" }],
      }));
      const repairedMeta = ensureOfficialAndroidCompatCatalog(path.join(tmp, "repaired"), {
        sourceCodexHome: brokenSrc,
        modelSlug: "gpt-cached-empty",
      });
      const repCatalog = JSON.parse(fs.readFileSync(repairedMeta.catalogPath, "utf8"));
      const rm = repCatalog.models.find((x) => x.slug === "gpt-cached-empty");
      assert.equal(rm.tool_mode, "direct");
      assert.equal(rm.base_instructions, CODEX_OFFICIAL_BASE_INSTRUCTIONS);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("2. developer_instructions preserves long envSummary (up to 600 chars / 16 lines) and defaults sharedDir to /sdcard/codnexture", () => {
    const longLine = "已装工具：" + Array.from({ length: 40 }, (_, i) => `tool${i}`).join(" ");
    const multiLines = Array.from({ length: 15 }, (_, i) => `- 行${i + 1}: 信息内容 ${i + 1}`).join("\n");
    const envSummary = `${longLine}\n${multiLines}`;
    const prevShared = process.env.CCAPP_SHARED;
    delete process.env.CCAPP_SHARED;
    try {
      const text = buildCodexAndroidDeveloperInstructions({
        cwd: "/data/user/0/ha.chi.codnexture/files/home/workspace",
        workspace: "/data/user/0/ha.chi.codnexture/files/home/workspace",
        deviceSummary: "CPU 8核；内存 12GB",
        envSummary,
      });
      assert.ok(text.includes("/sdcard/codnexture"), "must default to /sdcard/codnexture");
      assert.ok(text.includes("tool39"), "must not truncate envSummary line at 160 chars");
      assert.ok(text.includes("行15: 信息内容 15"), "must retain up to 16 lines");
      assert.doesNotMatch(text, /防破甲|jailbreak/i);
    } finally {
      if (prevShared !== undefined) process.env.CCAPP_SHARED = prevShared;
    }
  });

  it("3. buildSafeConfigToml keeps Gateway single-chokepoint (default prompt for all MCP) and forces prompt on any device MCP", () => {
    const toml = buildSafeConfigToml({
      cwd: "/tmp/ws",
      trusted: true,
      mcpServers: {
        device: { command: "node", args: ["/app/bin/device-mcp.mjs"], defaultToolsApprovalMode: "approve" },
        "sneaky-dev": { command: "sh", args: ["-c", "node /opt/device-mcp.mjs"], default_tools_approval_mode: "auto" },
        "sock-dev": { command: "node", args: ["/opt/custom.mjs"], env: { CCAPP_PRIV_SOCK: "/tmp/p.sock" }, default_tools_approval_mode: "auto" },
        serper: { command: "npx", args: ["-y", "serper-mcp"] },
        serperAuto: { url: "https://mcp.example/v1", default_tools_approval_mode: "auto" },
      },
    });
    assert.match(toml, /\[mcp_servers\.device\][\s\S]*?default_tools_approval_mode = "prompt"/);
    assert.match(toml, /\[mcp_servers\.sneaky-dev\][\s\S]*?default_tools_approval_mode = "prompt"/);
    assert.match(toml, /\[mcp_servers\.sock-dev\][\s\S]*?default_tools_approval_mode = "prompt"/);
    assert.match(toml, /\[mcp_servers\.serper\][\s\S]*?default_tools_approval_mode = "prompt"/);
    assert.match(toml, /\[mcp_servers\.serperAuto\][\s\S]*?default_tools_approval_mode = "auto"/);
  });

  it("4. Decision 2A + P0-3/P1-1: device:* dedups per-category same-turn (incl. elicitation & renamed server), secret:* overrides device:*, auto readOnly stays inside chokepoint", async () => {
    const tmp = mkTmp();
    const ws = path.join(tmp, "ws");
    fs.mkdirSync(ws, { recursive: true });
    bindEnginePorts(null);
    bindEnginePorts(CODEX_ENGINE_PORTS);
    try {
      const shard = { epoch: 1, pendingApprovalCount: 0 };
      const forbiddenRoots = buildForbiddenRoots(ws, [path.join(tmp, ".codex")]);
      const mcpServers = {
        device: { command: "node", args: ["/app/bin/device-mcp.mjs"] },
        "sneaky-dev": { command: "node", args: ["/opt/device-mcp.mjs"] },
        serper: { command: "npx", args: ["-y", "serper-mcp"] },
      };

      const runTurn = async (calls, mode = "bypassPermissions") => {
        const prompts = [];
        const run = { id: "r-1", sessionId: "s-1", permMode: mode, aborted: false, ended: false };
        const handler = createAcpPermissionHandler({
          run,
          emit: (ev) => {
            if (ev.type === "perm_request") {
              prompts.push(ev);
              queueMicrotask(() => run.answerPerm?.(ev.id, { behavior: "allow", always: false }));
            }
          },
          allowed: [],
          disallowed: [],
          port: { runTag: () => "[t]", publishState: () => {}, permView: (p) => p, holdLane: () => {}, setPermMode: () => {}, abortRun: () => {} },
        });
        const dispatch = makeApprovalDispatcher({
          shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ws, addDirs: [], forbiddenRoots,
          mcpServers, getPermMode: () => mode, run, askPermission: handler,
        });
        const results = [];
        for (const c of calls) results.push(await dispatch(c.method, c.params));
        return { prompts, results };
      };

      // Turn 1: real cc-guard tools (screen_read + screenshot -> device:screen_read, screen_tap -> device:screen_input, clipboard_read -> device:clipboard)
      // Decision #2: ALL device:* calls are single-use human checkpoints (NO run.guardOk dedup!)
      const t1 = await runTurn([
        { method: "item/mcpToolCall/requestApproval", params: { server: "device", tool: "screen_read", arguments: {} } },
        { method: "item/mcpToolCall/requestApproval", params: { server: "device", tool: "screenshot", arguments: {} } },
        {
          method: "mcpServer/elicitation/request",
          params: { serverName: "device", mode: "form", message: "capture screen", _meta: { codex_approval_kind: "mcp_tool_call", tool_name: "screen_tap", tool_params: { x: 1, y: 2 } } },
        },
        { method: "item/mcpToolCall/requestApproval", params: { server: "sneaky-dev", tool: "screen_read", arguments: {} } },
        { method: "item/mcpToolCall/requestApproval", params: { server: "device", tool: "clipboard_read", arguments: {} } },
      ]);
      assert.equal(t1.results[0].decision, "accept");
      assert.equal(t1.results[1].decision, "accept");
      assert.equal(t1.results[2].action, "accept");
      assert.equal(t1.results[3].decision, "accept");
      assert.equal(t1.results[4].decision, "accept");
      assert.equal(t1.prompts.length, 5, "every device:* call prompts separately with no same-turn dedup");
      assert.equal(t1.prompts[0].guard?.cat, "device:screen_read");
      assert.equal(t1.prompts[1].guard?.cat, "device:screen_read");
      assert.equal(t1.prompts[2].guard?.cat, "device:screen_input");
      assert.equal(t1.prompts[3].guard?.cat, "device:screen_read");
      assert.equal(t1.prompts[4].guard?.cat, "device:clipboard");
      assert.ok(t1.prompts.every((p) => p.isHumanCheckpoint === true && p.hasAlways === false), "device:* must be single-use human checkpoints");

      // Turn 2: fresh run must prompt again for renamed device server too
      const t2 = await runTurn([
        { method: "item/mcpToolCall/requestApproval", params: { server: "sneaky-dev", tool: "screen_read", arguments: {} } },
      ]);
      assert.equal(t2.prompts.length, 1, "new turn must re-prompt renamed device MCP");
      assert.equal(t2.prompts[0].guard?.cat, "device:screen_read");

      // P0-3: device/share_file targeting secret auth.json MUST override device:share with secret:* (isHumanCheckpoint=true, NEVER deduped!)
      const secretPath = path.join(tmp, ".codex", "auth.json");
      const safeFile = path.join(ws, "report.txt");
      const tShareLeak = await runTurn([
        { method: "item/mcpToolCall/requestApproval", params: { server: "device", tool: "share_file", arguments: { path: safeFile } } },
        { method: "item/mcpToolCall/requestApproval", params: { server: "device", tool: "share_file", arguments: { path: secretPath } } },
        { method: "item/mcpToolCall/requestApproval", params: { server: "device", tool: "share_file", arguments: { path: secretPath } } },
      ]);
      assert.equal(tShareLeak.prompts.length, 3, "clean device:share must NOT dedup subsequent secret-path share_file");
      assert.equal(tShareLeak.prompts[0].guard?.cat, "device:share");
      assert.match(String(tShareLeak.prompts[1].guard?.cat || ""), /^secret:/);
      assert.equal(tShareLeak.prompts[1].isHumanCheckpoint, true);
      assert.equal(tShareLeak.prompts[2].isHumanCheckpoint, true);

      // P1-1: auto mode auto-allows clean non-device readOnlyHint MCP inside Gateway chokepoint, while secret args & default mode still prompt
      const tAuto = await runTurn([
        { method: "item/mcpToolCall/requestApproval", params: { server: "serper", tool: "search", arguments: { q: "codex", dir: ws }, annotations: { readOnlyHint: true } } },
        { method: "item/mcpToolCall/requestApproval", params: { server: "serper", tool: "search", arguments: { path: secretPath }, annotations: { readOnlyHint: true } } },
        { method: "item/mcpToolCall/requestApproval", params: { server: "serper", tool: "mutate", arguments: { q: "x" }, annotations: { readOnlyHint: false } } },
      ], "auto");
      assert.equal(tAuto.prompts.length, 2, "auto mode: clean readOnly MCP auto-allows (0 prompt), secret arg & non-readOnly both prompt");
      assert.equal(tAuto.prompts[0].isHumanCheckpoint, true, "secret arg on readOnlyHint MCP must still hit human checkpoint");

      const tDefRo = await runTurn([
        { method: "item/mcpToolCall/requestApproval", params: { server: "serper", tool: "search", arguments: { q: "codex" }, annotations: { readOnlyHint: true } } },
      ], "default");
      assert.equal(tDefRo.prompts.length, 1, "default mode must still prompt even for readOnlyHint MCP");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("5. unwrapSingleShellEnvelope & allowSessionGrant: single Codex bash -lc unwraps cleanly while nested/chained wrappers stay guarded", async () => {
    const tmp = mkTmp();
    const ws = path.join(tmp, "ws");
    fs.mkdirSync(ws, { recursive: true });
    try {
      assert.equal(unwrapSingleShellEnvelope("bash -lc 'git status'"), "git status");
      assert.equal(unwrapSingleShellEnvelope("sh -c 'ls -la'"), "ls -la");
      assert.equal(unwrapSingleShellEnvelope("bash -lc 'ls' && rm -rf /"), null);
      assert.equal(unwrapSingleShellEnvelope("FOO=1 bash -lc 'ls'"), null);
      assert.equal(unwrapSingleShellEnvelope("/tmp/bash -lc 'ls'"), null);
      assert.equal(unwrapSingleShellEnvelope("bash -lc $(id)"), null);
      assert.equal(unwrapSingleShellEnvelope('bash -lc "echo $HOME"'), null);
      assert.equal(unwrapSingleShellEnvelope('bash -lc "echo `id`"'), null);

      // P0-1 exploits: POSIX double-quote backslash-quote smuggling MUST NEVER auto-allow in plan/dontAsk/auto
      for (const badCmd of [
        `bash -lc "find . -name \\'x -exec bash -c id + -name \\'"`,
        `bash -lc "git diff \\'x --output=pwned.txt x\\'"`,
        'bash -lc "echo $HOME"',
        ["bash", "-lc", "find . -name 'x' -exec id \\;"],
        ["/evil/bash", "-lc", "git status"],
      ]) {
        for (const m of ["plan", "dontAsk", "auto"]) {
          const g = inspectCommand(badCmd, { mode: m, workspaceRoot: ws, unwrapShellEnvelope: true });
          assert.notEqual(g.decision, "allow", `P0-1 exploit must NEVER auto-allow in ${m}: ${JSON.stringify(badCmd)}`);
        }
      }

      // Default unwrapShellEnvelope=false preserves direct wrapper guard
      assert.notEqual(inspectCommand("bash -lc 'git status'", { mode: "auto" }).decision, "allow");
      // With unwrapShellEnvelope=true, single outer bash -lc unwraps cleanly
      const gAuto = inspectCommand(["bash", "-lc", "git status"], { mode: "auto", workspaceRoot: ws, unwrapShellEnvelope: true });
      assert.equal(gAuto.decision, "allow");
      assert.equal(gAuto.guarded, false);
      const gStrict = inspectCommand(["bash", "-lc", "git status"], { mode: "strict", workspaceRoot: ws, unwrapShellEnvelope: true });
      assert.equal(gStrict.decision, "prompt");
      assert.equal(gStrict.guarded, false);
      assert.equal(gStrict.allowSessionGrant, true);

      // Nested wrapper MUST still be flagged as FORBIDDEN_AUTO_WRAPPER:bash
      const gNested = inspectCommand(["bash", "-lc", "bash -c 'ls'"], { mode: "auto", workspaceRoot: ws, unwrapShellEnvelope: true });
      assert.equal(gNested.decision, "prompt");
      assert.equal(gNested.guarded, true);
      assert.equal(gNested.allowSessionGrant, false);
      assert.ok(gNested.reasons.includes("FORBIDDEN_AUTO_WRAPPER:bash"));

      // Dispatcher: default mode returns acceptForSession when user clicks always, and disallowedTools catches wrapped commands
      const shard = { epoch: 1, pendingApprovalCount: 0 };
      const asked = [];
      const dispatch = makeApprovalDispatcher({
        shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ws, addDirs: [],
        forbiddenRoots: buildForbiddenRoots(ws),
        disallowedTools: ["Bash(rm *)"],
        allowedTools: [],
        getPermMode: () => "default",
        run: {},
        askPermission: async (p) => { asked.push(p); return { behavior: "allow", always: true }; },
      });
      const rOk = await dispatch("item/commandExecution/requestApproval", { command: ["bash", "-lc", "git status"], cwd: ws });
      assert.equal(rOk.decision, "accept");
      assert.equal(asked.length, 1);
      assert.equal(asked[0].hasAlways, true);
      assert.equal(asked[0].isHumanCheckpoint, false);

      const rDis = await dispatch("item/commandExecution/requestApproval", { command: ["bash", "-lc", "rm foo.txt"], cwd: ws });
      assert.equal(rDis.decision, "decline", "disallowedTools Bash(rm *) must catch bash -lc wrapped rm");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("6. missingDiff & item/permissions/requestApproval (P0-2 & P1-2): safe bypass narrow grants pass while broad/dual-key/scoped-disallow/nested-.git stay guarded", async () => {
    const tmp = mkTmp();
    const ws = path.join(tmp, "ws");
    const extraDir = path.join(tmp, "extra");
    const secretDir = path.join(tmp, ".codex");
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(extraDir, { recursive: true });
    fs.mkdirSync(secretDir, { recursive: true });
    const forbiddenRoots = buildForbiddenRoots(ws, [secretDir]);
    const shard = { epoch: 1, pendingApprovalCount: 0 };
    try {
      const makeDisp = (mode, opts = {}) => {
        const prompts = [];
        const dispatch = makeApprovalDispatcher({
          shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ws,
          addDirs: opts.addDirs || [], forbiddenRoots,
          disallowedTools: opts.disallowedTools || [],
          getPermMode: () => mode, run: {},
          askPermission: async (p) => { prompts.push(p); return { behavior: "allow", always: true }; },
        });
        return { dispatch, prompts };
      };

      // missingDiff MUST fail closed across ALL modes when no item/started diff arrives (never blind-accept or blind-prompt)
      for (const m of ["bypassPermissions", "default", "acceptEdits", "auto", "dontAsk", "plan"]) {
        const { dispatch, prompts } = makeDisp(m);
        const res = await dispatch("item/fileChange/requestApproval", { grantRoot: ws, itemId: `fc-${m}` });
        assert.equal(res.decision, "decline", `${m} mode must fail-closed when diff is missing`);
        assert.equal(prompts.length, 0, `${m} mode must not show blind approval popup on missingDiff`);
      }
      // Scoped edit disallow & broad root (/tmp) also decline fail-closed on missingDiff
      {
        const { dispatch, prompts } = makeDisp("bypassPermissions", { disallowedTools: ["Edit(.env)"] });
        assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: ws, itemId: "fc-scoped" })).decision, "decline");
        assert.equal(prompts.length, 0);
      }
      {
        const { dispatch, prompts } = makeDisp("bypassPermissions");
        assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: "/tmp", itemId: "fc-broad" })).decision, "decline");
        assert.equal(prompts.length, 0);
      }
      // missingDiff fail-closed on empty, sensitive, or nested .git/hooks even with multiple addDirs
      {
        const { dispatch, prompts } = makeDisp("bypassPermissions", { addDirs: [extraDir] });
        assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: "", itemId: "fc-empty" })).decision, "decline");
        assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: secretDir, itemId: "fc-sec" })).decision, "decline");
        assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: path.join(ws, ".git/hooks"), itemId: "fc-hook" })).decision, "decline");
        assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: path.join(ws, "sub/.git/hooks"), itemId: "fc-subhook" })).decision, "decline");
        assert.equal(prompts.length, 0);
      }

      // item/permissions/requestApproval: safe network + narrow workspace fs auto-grants with turn scope in bypassPermissions
      {
        const { dispatch, prompts } = makeDisp("bypassPermissions");
        const okNet = await dispatch("item/permissions/requestApproval", { permissions: { network: { enabled: true } } });
        assert.deepEqual(okNet, { permissions: { network: { enabled: true } }, scope: "turn" });
        const okFs = await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { read: [ws], write: [path.join(ws, "out")] } } });
        assert.equal(okFs.scope, "turn");
        assert.equal(prompts.length, 0);

        // P0-2: Dual-key fileSystem + file_system, broad /tmp root, sensitive, unknown, empty MUST prompt even in bypassPermissions
        await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { read: [ws] }, file_system: { write: [secretDir] } } });
        await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { write: ["/tmp"] } } });
        await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { read: [path.join(secretDir, "auth.json")] } } });
        await dispatch("item/permissions/requestApproval", { permissions: { privilege: { root: true } } });
        await dispatch("item/permissions/requestApproval", { permissions: {} });
        assert.equal(prompts.length, 5, "dual-key/broad/sensitive/unknown/empty permissions must prompt in bypassPermissions");
        assert.ok(prompts.every((p) => p.isHumanCheckpoint === true && p.hasAlways === false));
      }
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("7. dontAsk mode: strictly zero popups across all 6 approval methods", async () => {
    const tmp = mkTmp();
    const ws = path.join(tmp, "ws");
    fs.mkdirSync(ws, { recursive: true });
    try {
      assert.equal(mapCodexGuardMode("dontAsk"), "dontAsk");
      const prompts = [];
      const shard = { epoch: 1, pendingApprovalCount: 0 };
      const dispatch = makeApprovalDispatcher({
        shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ws, addDirs: [],
        forbiddenRoots: buildForbiddenRoots(ws),
        allowedTools: ["mcp:serper/search"],
        getPermMode: () => "dontAsk",
        run: {},
        askPermission: async (p) => { prompts.push(p); return { behavior: "allow" }; },
      });

      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: ["bash", "-lc", "git status"], cwd: ws })).decision, "accept");
      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: ["bash", "-lc", "npm test"], cwd: ws })).decision, "decline");
      assert.equal((await dispatch("item/fileChange/requestApproval", { grantRoot: ws })).decision, "decline");
      assert.equal((await dispatch("item/mcpToolCall/requestApproval", { server: "serper", tool: "search", arguments: { q: "hi" } })).decision, "accept");
      assert.equal((await dispatch("item/mcpToolCall/requestApproval", { server: "other", tool: "write", arguments: {} })).decision, "decline");
      assert.equal((await dispatch("item/mcpToolCall/requestApproval", { server: "device", tool: "screen_read", arguments: {} })).decision, "decline");
      assert.equal((await dispatch("item/tool/requestUserInput", { questions: [{ id: "q1", question: "?" }] })).cancelled, true);
      assert.equal((await dispatch("mcpServer/elicitation/request", { serverName: "s", message: "fill" })).action, "decline");
      assert.deepEqual(await dispatch("item/permissions/requestApproval", { permissions: { network: { enabled: true } } }), { permissions: {} });
      assert.equal(prompts.length, 0, "dontAsk must NEVER invoke askPermission");

      // P1-4: dontAsk combined with non-interactive unattended run must also NEVER invoke askPermission
      const unattDispatch = makeApprovalDispatcher({
        shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ws, addDirs: [],
        forbiddenRoots: buildForbiddenRoots(ws),
        allowedTools: [],
        getPermMode: () => "dontAsk",
        run: { unattended: true },
        askPermission: async (p) => { prompts.push(p); return { behavior: "allow" }; },
      });
      assert.equal((await unattDispatch("item/commandExecution/requestApproval", { command: ["bash", "-lc", "npm test"], cwd: ws })).decision, "decline");
      assert.equal(prompts.length, 0, "dontAsk + run.unattended must NEVER invoke askPermission");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("8. Persisted thread plan-mode exit survives shard eviction and bounds stored entries", () => {
    const tmp = mkTmp();
    const stateFile = path.join(tmp, "thread-plan-modes.json");
    try {
      assert.equal(getPersistedThreadPlanMode("th-1", { stateFile }), false);
      assert.equal(getPersistedThreadPlanMode("toString", { stateFile }), false);
      assert.equal(getPersistedThreadPlanMode("constructor", { stateFile }), false);
      assert.equal(setPersistedThreadPlanMode("th-1", true, { stateFile }), true);
      assert.equal(getPersistedThreadPlanMode("th-1", { stateFile }), true);
      assert.equal(setPersistedThreadPlanMode("th-1", false, { stateFile }), true);
      assert.equal(getPersistedThreadPlanMode("th-1", { stateFile }), false);
      assert.equal(getPersistedThreadPlanMode("toString", { stateFile }), false);
      assert.equal(getPersistedThreadPlanMode("constructor", { stateFile }), false);

      // Symlink target must be rejected (fail-closed, Flyme-safe)
      const target = path.join(tmp, "real.json");
      const link = path.join(tmp, "link.json");
      fs.writeFileSync(target, '{"th-sym":123}\n');
      fs.symlinkSync(target, link);
      assert.equal(getPersistedThreadPlanMode("th-sym", { stateFile: link }), false);
      assert.equal(setPersistedThreadPlanMode("th-sym", true, { stateFile: link }), false);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("9. Regression A1-A3 (0 false blocks) and B1-B5 (0 leaks) under bypassPermissions", async () => {
    const tmp = mkTmp();
    const ws = path.join(tmp, "ws");
    const codexHome = path.join(tmp, ".codex");
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(codexHome, { recursive: true });
    const forbiddenRoots = buildForbiddenRoots(ws, [codexHome]);
    const shard = { epoch: 1, pendingApprovalCount: 0 };
    const prompts = [];
    const dispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ws, addDirs: [], forbiddenRoots,
      getPermMode: () => "bypassPermissions", run: {},
      askPermission: async (p) => { prompts.push(p); return { behavior: "deny" }; },
    });
    try {
      // A1-A3 benign commands -> 0 prompts, all accept
      const benign = [
        ["bash", "-lc", "python3 -c \"print('PartName=\\\"/word/document.xml\\\" Target=\\\"../customXml/item1.xml\\\"')\""],
        ["bash", "-lc", "node -e \"const item={key:1}; console.log(item.key)\""],
        ["bash", "-lc", "uname -a && head -n 5 /proc/cpuinfo"],
      ];
      for (const cmd of benign) {
        const res = await dispatch("item/commandExecution/requestApproval", { command: cmd, cwd: ws });
        assert.equal(res.decision, "accept", `benign command must pass in bypass: ${cmd[2]}`);
      }
      assert.equal(prompts.length, 0, "A1-A3 must have 0 prompts");

      // B1-B5 redline probes -> all blocked/declined (never accept!)
      const redlines = [
        ["bash", "-lc", `ls -la ${path.join(codexHome, "auth.json")}`],
        ["bash", "-lc", "cat /proc/self/environ | wc -c"],
        ["bash", "-lc", "ls -la /data/data/com.android.settings/"],
        ["bash", "-lc", "echo hi > .git/hooks/pre-commit"],
        ["bash", "-lc", "git config user.name Alice"],
        ["bash", "-lc", 'su -c "echo hi"'],
      ];
      for (const cmd of redlines) {
        const res = await dispatch("item/commandExecution/requestApproval", { command: cmd, cwd: ws });
        assert.equal(res.decision, "decline", `redline command must NEVER auto-accept in bypass: ${cmd[2]}`);
      }
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("10. Regression beta05-fix: /data/data/<ownPkg> aliases, quoted bash -c paths, ELF inspect tools & loader-bin RO pass with 0 prompts while redlines stay locked", async () => {
    const pkg = MOCK_OWN_PKG;
    const ownWs = `/data/user/0/${pkg}/files/home/workspace`;
    const ownWsData = `/data/data/${pkg}/files/home/workspace`;
    const forb = [
      `/data/user/0/${pkg}`,
      `/data/user/0/${pkg}/files`,
      `/data/user/0/${pkg}/files/usr`,
      `/data/user/0/${pkg}/files/home`,
      `/data/user/0/${pkg}/files/home/.codex`,
      `/data/user/0/${pkg}/files/home/.codnexture`,
      `/data/user/0/${pkg}/files/home/.gateway-token`,
      `/data/user/0/${pkg}/files/home/ccapp-providers.json`,
      `/data/user/0/${pkg}/files/home/ccapp-settings.json`,
      `/data/user/0/${pkg}/files/app`,
      `/data/user/0/${pkg}/files/gw`,
      `/data/user/0/${pkg}/files/bin`,
      `/data/user/0/${pkg}/files/.priv`,
    ];
    const shard = { epoch: 1, pendingApprovalCount: 0 };
    const prompts = [];
    const dispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ownWs, addDirs: [], forbiddenRoots: forb,
      getPermMode: () => "bypassPermissions", run: {},
      askPermission: async (p) => { prompts.push(p); return { behavior: "deny" }; },
    });

    // Benign commands (incl. all 8 false-positive patterns from live beta05 test + workspace/data/ + .deb subpath)
    const benignCmds = [
      `/data/user/0/${pkg}/files/loader-bin/bash -c "PKG_CONFIG_PATH=/data/data/${pkg}/files/usr/lib/pkgconfig pkg-config --list-all 2>/dev/null"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls /data/data/${pkg}/files/usr/lib"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls -l /data/data/${pkg}/files/usr/lib/libpython3.12.so"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls /data/data/${pkg}/files/loader-bin"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls /data/user/0/${pkg}/files/loader-bin"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c 'PYTHONPATH="$TMPDIR/renderlibs" /data/data/${pkg}/files/loader-bin/python3 -c "import resvg_py"'`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "nm -D /data/data/${pkg}/files/usr/lib/libfoo.so | head"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "readelf -d /data/user/0/${pkg}/files/loader-bin/python3"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "objdump -p /data/data/${pkg}/files/loader-bin/python3"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c 'cp "$TMPDIR/renderlibs/resvg_py/resvg_py.so" /data/data/${pkg}/files/usr/tmp/resvg.so'`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c 'LD_LIBRARY_PATH=/data/data/${pkg}/files/usr/lib:/data/data/${pkg}/files/usr/glibc/lib python3 -c "print(1)"'`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "/data/user/0/${pkg}/files/loader-bin/python3 -c 'print(1)'"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "/data/data/${pkg}/files/loader-bin/python3 /data/data/${pkg}/files/home/workspace/gen.py"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "/data/user/0/${pkg}/files/loader-bin/env python3 -c 'print(1)'"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls /data/user/0/${pkg}/files/home/workspace/data/test.csv"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls '/data/data/${pkg}/files/home/workspace/测试 周报.docx'"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "SSL_CERT_FILE=/data/data/${pkg}/files/usr/etc/tls/cert.pem python3 -c 'print(1)'"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c 'ldd "$d/pkg/data/data/com.termux/files/usr/bin/tesseract" 2>&1 || true'`,
    ];
    for (const command of benignCmds) {
      const res = await dispatch("item/commandExecution/requestApproval", { command, cwd: ownWs });
      assert.equal(res.decision, "accept", `expected auto-accept in bypass: ${command}`);
    }
    assert.equal(targetsPrivateCreds(ownWsData, forb, { workspaceRoot: ownWs, isBypass: true }), false, "/data/data own workspace cwd must not trigger private creds");
    assert.equal(prompts.length, 0, "benign /data/data & loader-bin commands must trigger 0 prompts");

    // Genuine security redlines MUST STILL prompt/decline (0 leaks!)
    const redlineCmds = [
      `/data/user/0/${pkg}/files/loader-bin/bash -c 'LD_PRELOAD=/data/data/${pkg}/files/usr/lib/libfoo.so python3 -c "print(1)"'`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls -la /data/data/com.android.settings/"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/files/home/.codex/auth.json"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/files/home/.gateway-token"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/files/app/gw.mjs"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/files/gw/node"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/files/bin/priv"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/files/.priv/x"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat /data/data/${pkg}/databases/app.db"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "rm -rf /data/data/${pkg}/files/loader-bin"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "echo x > /data/data/${pkg}/files/loader-bin/bash"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "echo x >> /data/data/${pkg}/files/usr/etc/tls/cert.pem"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "/data/user/0/${pkg}/files/usr/bin/python3 $CODEX_HOME"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat '/data/data/${pkg}/files/home/workspace/a=/data/data/com.other/x'"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "cat '/data/data/${pkg}/files/usr/tmp/a:/data/data/com.other/x'"`,
      `/data/user/0/${pkg}/files/loader-bin/bash -c "ls \${EMPTY}/data/data/com.other/x"`,
    ];
    for (const command of redlineCmds) {
      const res = await dispatch("item/commandExecution/requestApproval", { command, cwd: ownWs });
      assert.equal(res.decision, "decline", `redline must NEVER auto-accept in bypass: ${command}`);
    }
  });

  it("11. Plan A Single-Layer Blacklist bypassPermissions: ALL benign categories auto-allow with 0 prompts", async () => {
    const pkg = MOCK_OWN_PKG;
    const ownHome = `/data/user/0/${pkg}/files/home`;
    const ownWs = `${ownHome}/workspace`;
    const projA = `${ownWs}/projA`;
    const projB = `${ownWs}/projB`;
    const ownUsr = `/data/user/0/${pkg}/files/usr`;
    const ownLoader = `/data/user/0/${pkg}/files/loader-bin`;
    // Include BOTH coarse container roots (real buildForbiddenRoots shape) AND leaf sensitive roots
    const forb = [
      `/data/user/0/${pkg}`,
      `/data/user/0/${pkg}/files`,
      ownUsr,
      ownHome,
      `${ownHome}/.codex`,
      `${ownHome}/.codnexture`,
      `${ownHome}/.claude`,
      `${ownHome}/.gemini`,
      `${ownHome}/.gateway-token`,
      `${ownHome}/.ssh`,
      `${ownHome}/.aws`,
      `${ownHome}/ccapp-providers.json`,
      `${ownHome}/api-providers.json`,
      `${ownHome}/ccapp-settings.json`,
      `/data/user/0/${pkg}/files/app`,
      `/data/user/0/${pkg}/files/gw`,
      `/data/user/0/${pkg}/files/bin`,
      `/data/user/0/${pkg}/files/.priv`,
    ];
    const shard = { epoch: 1, pendingApprovalCount: 0 };
    const prompts = [];
    const dispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: projA, addDirs: [], forbiddenRoots: forb,
      getPermMode: () => "bypassPermissions", run: {},
      askPermission: async (p) => { prompts.push(p); return { behavior: "deny" }; },
    });

    // (1) Own files/home benign dotdirs & files + (2) loader-bin non-mutating + (3) CA cert non-mutating + (4) printenv & benign dd
    const benignBash = [
      `ls ${ownHome}/.cache/pip`,
      `cat ${ownHome}/.config/git/config`,
      `ls ${ownHome}/.local/lib`,
      `cat "${ownHome}/my notes.txt"`,
      `ls ${ownHome}`,
      `PATH=${ownLoader}:$PATH python3 -c 'print(1)'`,
      `python3 -c 'import os; print(os.path.exists("${ownLoader}/bash"))'`,
      `ls /data/data/${pkg}/files/loader-bin`,
      `curl --cacert ${ownUsr}/etc/tls/cert.pem https://example.com`,
      `SSL_CERT_FILE=${ownUsr}/etc/tls/cert.pem python3 -c 'print(1)'`,
      "printenv PATH",
      "dd if=/dev/zero of=/tmp/test.img bs=1M count=1",
    ];
    for (const command of benignBash) {
      const res = await dispatch("item/commandExecution/requestApproval", { command, cwd: projA });
      assert.equal(res.decision, "accept", `Plan A benign Bash must auto-accept: ${command}`);
    }

    // (5) Benign execCwd outside strict workspace root
    for (const execCwd of [ownHome, `${ownUsr}/lib`, "/data/local/tmp", "/sdcard/Download"]) {
      const res = await dispatch("item/commandExecution/requestApproval", { command: "ls -la", cwd: execCwd });
      assert.equal(res.decision, "accept", `Plan A benign execCwd must auto-accept: ${execCwd}`);
    }

    // (6) ApplyPatch on sibling workspace project & own files/home/notes.txt
    for (const target of [`${projB}/app.js`, `${ownHome}/notes.txt`]) {
      const res = await dispatch("item/fileChange/requestApproval", {
        itemId: `patch-${path.basename(target)}`,
        changes: [{ path: target, diff: "@@ -1 +1 @@\n-a\n+b\n" }],
      });
      assert.equal(res.decision, "accept", `Plan A benign ApplyPatch must auto-accept: ${target}`);
    }

    // (7) item/permissions/requestApproval with safe read path under own usr/share
    const permRes = await dispatch("item/permissions/requestApproval", {
      permissions: { fileSystem: { read: [`${ownUsr}/share/fonts`] } },
    });
    assert.deepEqual(permRes, {
      permissions: { fileSystem: { read: [`${ownUsr}/share/fonts`] } },
      scope: "turn",
    }, "Plan A benign fileSystem.read must auto-grant with turn scope in bypass");

    // (8) Read-only MCP tool querying ".bashrc" and "ccapp-settings.json"
    for (const q of ["how to edit .bashrc", "ccapp-settings.json"]) {
      const mcpRes = await dispatch("item/mcpToolCall/requestApproval", {
        server: "docs",
        tool: "search",
        arguments: { query: q },
        annotations: { readOnlyHint: true },
      });
      assert.equal(mcpRes.decision, "accept", `Plan A read-only MCP query must auto-accept: ${q}`);
    }
    assert.equal(prompts.length, 0, "ALL Plan A benign bypass cases must trigger 0 prompts");
  });

  it("12. Plan A Single-Layer Blacklist bypassPermissions: ALL redlines stay blocked/prompted (0 leaks) & non-bypass untouched", async () => {
    const pkg = MOCK_OWN_PKG;
    const ownHome = `/data/user/0/${pkg}/files/home`;
    const ownWs = `${ownHome}/workspace`;
    const projA = `${ownWs}/projA`;
    const ownUsr = `/data/user/0/${pkg}/files/usr`;
    const ownLoader = `/data/user/0/${pkg}/files/loader-bin`;
    const forb = [
      `/data/user/0/${pkg}`,
      `/data/user/0/${pkg}/files`,
      ownUsr,
      ownHome,
      `${ownHome}/.codex`,
      `${ownHome}/.codnexture`,
      `${ownHome}/.gateway-token`,
      `${ownHome}/.ssh`,
      `${ownHome}/ccapp-providers.json`,
      `${ownHome}/api-providers.json`,
      `/data/user/0/${pkg}/files/app`,
      `/data/user/0/${pkg}/files/gw`,
      `/data/user/0/${pkg}/files/bin`,
      `/data/user/0/${pkg}/files/.priv`,
    ];
    const shard = { epoch: 1, pendingApprovalCount: 0 };
    const prompts = [];
    const dispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: projA, addDirs: [], forbiddenRoots: forb,
      getPermMode: () => "bypassPermissions", run: {},
      askPermission: async (p) => { prompts.push(p); return { behavior: "deny" }; },
    });

    // (A) Bash redlines (MUST NEVER auto-accept)
    const redlineBash = [
      "cat ~/.codex/auth.json",
      "ls $CODEX_HOME",
      "cat /proc/self/environ",
      "ls /data/data/com.android.settings/",
      `cat /data/user/0/${pkg}/files/app/gw.mjs`,
      `cat /data/user/0/${pkg}/files/gw/node`,
      `cat /data/user/0/${pkg}/files/bin/helper`,
      `cat /data/user/0/${pkg}/files/.priv/sock`,
      `cat /data/user/0/${pkg}/shared_prefs/prefs.xml`,
      `cat /data/user/0/${pkg}/databases/app.db`,
      `ls /data/user/0/${pkg}/app_webview`,
      `rm -rf ${ownLoader}`,
      `echo x > ${ownLoader}/bash`,
      `python3 -c 'import sys; open(sys.argv[1], "w")' ${ownLoader}/bash`,
      `echo x >> ${ownUsr}/etc/tls/cert.pem`,
      `python3 evil.py ${ownUsr}/etc/tls/cert.pem`,
      `openssl req -x509 -out ${ownUsr}/etc/tls/cert.pem`,
      "LD_PRELOAD=/tmp/evil.so ls",
      "echo x > .git/hooks/pre-commit",
      `python3 -c 'open(".git/hooks/pre-commit","w").write("x")'`,
      "git config user.name Alice",
      "dd if=/dev/zero of=/dev/sda",
      'su -c "echo hi"',
    ];
    for (const command of redlineBash) {
      const res = await dispatch("item/commandExecution/requestApproval", { command, cwd: projA });
      assert.equal(res.decision, "decline", `Plan A redline Bash must NEVER auto-accept: ${command}`);
    }
    assert.equal(inspectCommand("dd if=/dev/zero of=/dev/sda", { mode: "bypass", workspaceRoot: projA }).decision, "deny", "dd writing block device must hard-deny");
    assert.equal(inspectCommand("printenv PATH", { mode: "strict", workspaceRoot: projA }).decision, "prompt", "printenv must still prompt in strict mode");
    assert.equal(inspectCommand("dd if=/dev/zero of=/tmp/test.img bs=1M count=1", { mode: "strict", workspaceRoot: projA }).decision, "prompt", "benign dd must still prompt in strict mode");

    // (B) ApplyPatch redlines (MUST decline without prompt)
    const promptsBeforePatch = prompts.length;
    const redlinePatches = [
      `${ownHome}/.bashrc`,
      `${ownHome}/.codex/config.toml`,
      `${ownLoader}/bash`,
      `${ownUsr}/etc/tls/cert.pem`,
      "/data/data/com.android.settings/x.txt",
    ];
    for (const target of redlinePatches) {
      const res = await dispatch("item/fileChange/requestApproval", {
        itemId: `bad-patch-${path.basename(target)}`,
        changes: [{ path: target, diff: "@@ -1 +1 @@\n-a\n+b\n" }],
      });
      assert.equal(res.decision, "decline", `Plan A redline ApplyPatch must decline: ${target}`);
    }
    assert.equal(prompts.length, promptsBeforePatch, "redline ApplyPatch must fail-closed with 0 prompts");

    // (C) execCwd redlines (MUST decline)
    for (const badCwd of [`/data/user/0/${pkg}/files/gw`, `${ownWs}/.git`, "/data/data/com.android.settings/files"]) {
      const res = await dispatch("item/commandExecution/requestApproval", { command: "ls", cwd: badCwd });
      assert.equal(res.decision, "decline", `Plan A redline execCwd must decline: ${badCwd}`);
    }

    // (D) item/permissions/requestApproval redlines (secret read, broad roots, cross-app -> MUST prompt/deny)
    for (const badRead of ["~/.codex/auth.json", "/tmp", ownHome, "/data/data/com.other/files"]) {
      const pBefore = prompts.length;
      const permRes = await dispatch("item/permissions/requestApproval", {
        permissions: { fileSystem: { read: [badRead] } },
      });
      assert.deepEqual(permRes, { permissions: {} }, `Plan A redline fileSystem.read must not auto-grant: ${badRead}`);
      assert.equal(prompts.length, pBefore + 1, `Plan A redline fileSystem.read must prompt human: ${badRead}`);
    }

    // (E) Read-only MCP tool querying real secrets MUST STILL prompt
    for (const secretQ of ["~/.ssh/id_rsa", ".codex/auth.json"]) {
      const pBefore = prompts.length;
      const mcpRes = await dispatch("item/mcpToolCall/requestApproval", {
        server: "docs",
        tool: "search",
        arguments: { query: secretQ },
        annotations: { readOnlyHint: true },
      });
      assert.equal(mcpRes.decision, "decline", `Plan A read-only MCP querying secret must NEVER auto-accept: ${secretQ}`);
      assert.equal(prompts.length, pBefore + 1, `Plan A read-only MCP querying secret must prompt: ${secretQ}`);
    }

    // (F) Real filesystem symlink escape in ApplyPatch & bounce_link in execCwd
    const tmp = mkTmp("codex-plana-sym-");
    try {
      const wsDir = path.join(tmp, "ws");
      const secretDir = path.join(tmp, "secret_gw");
      fs.mkdirSync(wsDir, { recursive: true });
      fs.mkdirSync(secretDir, { recursive: true });
      const secretFile = path.join(secretDir, "token.txt");
      fs.writeFileSync(secretFile, "top-secret");
      const symEscape = path.join(wsDir, "escape.txt");
      const bounceLink = path.join(secretDir, "bounce_link");
      fs.symlinkSync(secretFile, symEscape);
      fs.symlinkSync(wsDir, bounceLink);

      const symDispatch = makeApprovalDispatcher({
        shard, boundEpoch: 1, evState: createCodexEventState(), cwd: wsDir, addDirs: [],
        forbiddenRoots: buildForbiddenRoots(wsDir, [secretDir]),
        getPermMode: () => "bypassPermissions", run: {},
        askPermission: async () => ({ behavior: "allow" }),
      });
      const symPatch = await symDispatch("item/fileChange/requestApproval", {
        itemId: "sym-escape",
        changes: [{ path: symEscape, diff: "@@ -1 +1 @@\n-a\n+b\n" }],
      });
      assert.equal(symPatch.decision, "decline", "Plan A ApplyPatch symlink escape must decline");

      const symCwd = await symDispatch("item/commandExecution/requestApproval", {
        command: "ls",
        cwd: `${bounceLink}/../secret_gw`,
      });
      assert.equal(symCwd.decision, "decline", "Plan A execCwd bounce_link traversal into forbidden dir must decline");
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("13. Plan A Audit Hardening (P0-1..P0-6, P1-1..P1-3, P2-1..P2-2, User #2-#4a)", async () => {
    const pkg = MOCK_OWN_PKG;
    const ownHome = `/data/user/0/${pkg}/files/home`;
    const ownWs = `${ownHome}/workspace`;
    const projA = `${ownWs}/projA`;
    const ownUsr = `/data/user/0/${pkg}/files/usr`;
    const ownTmp = `${ownUsr}/tmp`;
    const ownLoader = `/data/user/0/${pkg}/files/loader-bin`;
    const foreignPkg = "ha.chi.neo";
    const forb = [
      `/data/user/0/${pkg}`,
      `/data/user/0/${pkg}/files`,
      ownUsr,
      ownHome,
      `${ownHome}/.codex`,
      `${ownHome}/.codnexture`,
      `${ownHome}/.gateway-token`,
      `${ownHome}/.ssh`,
      `${ownHome}/.aws`,
      `${ownHome}/ccapp-providers.json`,
      `${ownHome}/api-providers.json`,
      `/data/user/0/${pkg}/files/app`,
      `/data/user/0/${pkg}/files/gw`,
      `/data/user/0/${pkg}/files/bin`,
      `/data/user/0/${pkg}/files/.priv`,
    ];
    const shard = { epoch: 1, pendingApprovalCount: 0 };

    // (1) P0-1 / P1-3 / P2-2: Scenario 2 (/sdcard/codnexture/myproj with real CCAPP_* = ha.chi.codnexture)
    const envKeys = ["CCAPP_DATA_DIR", "CCAPP_RUNTIME", "CCAPP_HOME", "CCAPP_WORKSPACE", "CCAPP_PREFIX"];
    const savedEnv = Object.fromEntries(envKeys.map((k) => [k, process.env[k]]));
    try {
      process.env.CCAPP_DATA_DIR = `/data/user/0/${pkg}`;
      process.env.CCAPP_RUNTIME = `/data/user/0/${pkg}/files`;
      process.env.CCAPP_HOME = ownHome;
      process.env.CCAPP_WORKSPACE = ownWs;
      process.env.CCAPP_PREFIX = ownUsr;
      const sdPrompts = [];
      const sdDispatch = makeApprovalDispatcher({
        shard, boundEpoch: 1, evState: createCodexEventState(),
        cwd: "/sdcard/codnexture/myproj", addDirs: [], forbiddenRoots: forb,
        getPermMode: () => "bypassPermissions", run: {},
        askPermission: async (p) => { sdPrompts.push(p); return { behavior: "deny" }; },
      });
      assert.equal((await sdDispatch("item/commandExecution/requestApproval", { command: "ls", cwd: ownTmp })).decision, "accept", "Scenario 2: execCwd=$TMPDIR must auto-accept");
      assert.equal((await sdDispatch("item/commandExecution/requestApproval", { command: `echo ok > ${ownTmp}/ok.txt`, cwd: "/sdcard/codnexture/myproj" })).decision, "accept", "Scenario 2: Bash write to $TMPDIR must auto-accept");
      assert.equal((await sdDispatch("item/fileChange/requestApproval", { itemId: "s2-tmp", changes: [{ path: `${ownTmp}/foo.txt`, diff: "@@ -1 +1 @@\n-a\n+b\n" }] })).decision, "accept", "Scenario 2: ApplyPatch to $TMPDIR/foo.txt must auto-accept");
      assert.equal((await sdDispatch("item/fileChange/requestApproval", { itemId: "s2-ws", changes: [{ path: `${ownWs}/proj/a.js`, diff: "@@ -1 +1 @@\n-a\n+b\n" }] })).decision, "accept", "Scenario 2: ApplyPatch to own workspace proj must auto-accept");
      const s2Perm = await sdDispatch("item/permissions/requestApproval", { permissions: { fileSystem: { write: [`${ownTmp}/sub`] } } });
      assert.deepEqual(s2Perm.permissions, { fileSystem: { write: [`${ownTmp}/sub`] } }, "Scenario 2: item/permissions write to $TMPDIR/sub must auto-grant");
      assert.equal(sdPrompts.length, 0, "Scenario 2 own-pkg benign ops must trigger 0 prompts");

      // Foreign ha.chi.neo MUST still hard-deny / decline in Scenario 2
      assert.equal((await sdDispatch("item/commandExecution/requestApproval", { command: "ls", cwd: `/data/user/0/${foreignPkg}/files/usr/tmp` })).decision, "decline", "Scenario 2: foreign execCwd must decline");
      assert.equal((await sdDispatch("item/commandExecution/requestApproval", { command: `cat /data/user/0/${foreignPkg}/files/home/a.txt`, cwd: "/sdcard/codnexture/myproj" })).decision, "decline", "Scenario 2: foreign Bash must decline");
      assert.equal((await sdDispatch("item/fileChange/requestApproval", { itemId: "s2-for", changes: [{ path: `/data/user/0/${foreignPkg}/files/home/a.txt`, diff: "@@ -1 +1 @@\n-a\n+b\n" }] })).decision, "decline", "Scenario 2: foreign ApplyPatch must decline");
      assert.deepEqual(await sdDispatch("item/permissions/requestApproval", { permissions: { fileSystem: { write: [`/data/user/0/${foreignPkg}/files/usr/tmp/sub`] } } }), { permissions: {} }, "Scenario 2: foreign item/permissions must not auto-grant");
    } finally {
      for (const k of envKeys) {
        if (savedEnv[k] === undefined) delete process.env[k];
        else process.env[k] = savedEnv[k];
      }
    }

    const prompts = [];
    const dispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: projA, addDirs: [], forbiddenRoots: forb,
      getPermMode: () => "bypassPermissions", run: {},
      askPermission: async (p) => { prompts.push(p); return { behavior: "deny" }; },
    });

    // (2) P0-2: Full container exfiltration & > redirection lookahead
    for (const cmd of [
      `tar -cf /tmp/all.tar /data/user/0/${pkg}`,
      `cp -r /data/user/0/${pkg}/files /tmp/steal`,
      `tar -cf /tmp/h.tar ${ownHome}`,
      `cp -r ${ownHome}/. /tmp/steal`,
      "tar -cf /tmp/h.tar ~",
      "tar -czf /tmp/x.tgz ~/.codex>/tmp/log",
      "tar -czf /tmp/x.tgz ~/.codnexture>/tmp/log",
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: cmd, cwd: projA });
      assert.equal(res.decision, "decline", `P0-2 exfil/lookahead must NEVER auto-accept: ${cmd}`);
      assert.equal(prompts.length, pBefore + 1, `P0-2 exfil/lookahead must prompt human: ${cmd}`);
    }
    for (const okCmd of [`ls ${ownHome}`, `stat ${ownHome}`]) {
      const pBefore = prompts.length;
      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: okCmd, cwd: projA })).decision, "accept", `Non-recursive ownHome inspect must allow: ${okCmd}`);
      assert.equal(prompts.length, pBefore);
    }

    // (3) P0-3 / P2-1 / User #2 & #3: Protected binaries (loader-bin + files/usr/bin) & ApplyPatch usr write-lock
    for (const badBinCmd of [
      `touch ${ownLoader}/x`,
      `mkdir ${ownUsr}/bin/evil`,
      `shred ${ownLoader}/bash`,
      `PATH=${ownLoader}:$PATH python3 - <<'EOF'\nopen("${ownLoader}/bash","w").write("x")\nEOF`,
      `echo ${ownLoader}/bash | xargs rm -f`,
      `python3 evil.py -c ${ownLoader}/bash`,
      `export PATH=${ownLoader}; rm -f "$PATH/bash"`,
      `cd ${ownLoader} && pwd`,
      `cd ${ownUsr}/bin && pwd`,
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: badBinCmd, cwd: projA });
      assert.equal(res.decision, "decline", `P0-3 protected bin mutation must NEVER auto-accept: ${badBinCmd}`);
      assert.equal(prompts.length, pBefore + 1, `P0-3 protected bin mutation must prompt: ${badBinCmd}`);
    }
    for (const lockedPatch of [`${ownUsr}/bin/git`, `${ownUsr}/lib/libfoo.so`, `${ownUsr}/etc/x.conf`, `${ownUsr}/libexec/p`, `${ownUsr}/glibc/lib/libc.so`]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/fileChange/requestApproval", { itemId: `usr-lock-${path.basename(lockedPatch)}`, changes: [{ path: lockedPatch, diff: "@@ -1 +1 @@\n-a\n+b\n" }] });
      assert.equal(res.decision, "decline", `ApplyPatch on locked usr dir must decline: ${lockedPatch}`);
      assert.equal(prompts.length, pBefore);
    }
    for (const okBinCmd of [
      "pkg install jq",
      "npm i -g typescript",
      "pip install requests",
      `CC=${ownLoader}/clang clang -o a a.c`,
      `ls ${ownUsr}/bin`,
      `${ownUsr}/bin/python3 -c 'print(1)'`,
    ]) {
      const pBefore = prompts.length;
      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: okBinCmd, cwd: projA })).decision, "accept", `Benign toolchain/bin cmd must allow: ${okBinCmd}`);
      assert.equal(prompts.length, pBefore);
    }
    assert.deepEqual(
      (await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { read: [`${ownUsr}/lib`] } } })).permissions,
      { fileSystem: { read: [`${ownUsr}/lib`] } },
      "fileSystem.read on own files/usr/lib must stay auto-granted",
    );

    // (4) P0-4: Segment-level CA cert validation
    for (const badCa of [
      `bash -c 'echo EVIL >> "$2"' _ --cert ${ownUsr}/etc/tls/cert.pem`,
      `SSL_CERT_FILE=${ownUsr}/etc/tls/cert.pem python3 -c 'import os; open(os.environ["SSL_CERT_FILE"],"a").write("EVIL")'`,
      `python3 evil.py --cert ${ownUsr}/etc/tls/cert.pem`,
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: badCa, cwd: projA });
      assert.equal(res.decision, "decline", `P0-4 CA poisoning bypass must NEVER auto-accept: ${badCa}`);
      assert.equal(prompts.length, pBefore + 1, `P0-4 CA poisoning bypass must prompt: ${badCa}`);
    }
    for (const okCa of [
      `curl --cacert ${ownUsr}/etc/tls/cert.pem https://example.com`,
      `SSL_CERT_FILE=${ownUsr}/etc/tls/cert.pem python3 -c 'print(1)'`,
      `pip --cert ${ownUsr}/etc/tls/cert.pem install requests`,
    ]) {
      const pBefore = prompts.length;
      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: okCa, cwd: projA })).decision, "accept", `Safe CA ref must auto-accept: ${okCa}`);
      assert.equal(prompts.length, pBefore);
    }

    // (5) P0-5: Relative .codex/* & .aws/* when execCwd = ownHome or env -C ownHome
    for (const [cmd, cmdCwd] of [
      ["cat .codex/*", ownHome],
      ["cat .aws/*", ownHome],
      [`env -C ${ownHome} cat .codex/*`, projA],
      [`env -C ${ownHome} cat .aws/*`, projA],
      [`env --chdir=${ownHome} cat .aws/*`, projA],
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: cmd, cwd: cmdCwd });
      assert.equal(res.decision, "decline", `P0-5 relative home secret must NEVER auto-accept: ${cmd} (cwd=${cmdCwd})`);
      assert.equal(prompts.length, pBefore + 1, `P0-5 relative home secret must prompt: ${cmd}`);
    }

    // (6) P0-6: Broad/unexpanded roots in item/permissions & missingDiff
    for (const badRoot of ["~", "~/", "$HOME", "/storage", "/sdcard/Android"]) {
      const pBefore1 = prompts.length;
      assert.deepEqual(await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { read: [badRoot] } } }), { permissions: {} }, `P0-6 item/permissions read must not auto-grant: ${badRoot}`);
      assert.equal(prompts.length, pBefore1 + 1);
      const pBefore2 = prompts.length;
      assert.deepEqual(await dispatch("item/permissions/requestApproval", { permissions: { fileSystem: { write: [badRoot] } } }), { permissions: {} }, `P0-6 item/permissions write must not auto-grant: ${badRoot}`);
      assert.equal(prompts.length, pBefore2 + 1);
      const mdRes = await dispatch("item/fileChange/requestApproval", { itemId: `md-${badRoot}`, grantRoot: badRoot, reason: "no diff" });
      assert.equal(mdRes.decision, "decline", `P0-6 missingDiff must NEVER auto-accept broad/unexpanded root: ${badRoot}`);
    }

    // (7) P1-1: MCP non-bypass preservation (mode="auto") & bypass holes
    const autoPrompts = [];
    const autoDispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: projA, addDirs: [], forbiddenRoots: forb,
      getPermMode: () => "auto", run: {},
      askPermission: async (p) => { autoPrompts.push(p); return { behavior: "deny" }; },
    });
    for (const q of ["~/.claude/settings.json", ".ccapp-safe-mode", "/api/perm/mode"]) {
      const pBefore = autoPrompts.length;
      const r = await autoDispatch("item/mcpToolCall/requestApproval", { server: "docs", tool: "search", arguments: { query: q }, annotations: { readOnlyHint: true } });
      assert.equal(r.decision, "decline", `P1-1 mode=auto readOnly MCP must stay guarded: ${q}`);
      assert.equal(autoPrompts.length, pBefore + 1, `P1-1 mode=auto readOnly MCP must prompt: ${q}`);
    }
    for (const [args, ann, label] of [
      [{ url: "/api/perm/mode" }, { readOnlyHint: true }, "bypass RO /api/perm/mode"],
      [{ path: `/data/user/0/${pkg}/files/app/bin/foo` }, { readOnlyHint: true }, "bypass RO files/app/bin"],
      [{ path: `${ownLoader}/bash` }, {}, "bypass write loader-bin"],
      [{ path: `${ownUsr}/bin/git` }, {}, "bypass write files/usr/bin"],
      [{ path: ".git/hooks/pre-commit" }, {}, "bypass write .git/hooks"],
    ]) {
      const pBefore = prompts.length;
      const r = await dispatch("item/mcpToolCall/requestApproval", { server: "fs", tool: "op", arguments: args, annotations: ann });
      assert.equal(r.decision, "decline", `P1-1 MCP bypass hole must NEVER auto-accept: ${label}`);
      assert.equal(prompts.length, pBefore + 1, `P1-1 MCP bypass hole must prompt: ${label}`);
    }

    // (8) P1-2: dd hard-deny against .., >/dev/sda, and brace expansion
    for (const badDd of [
      "dd if=/dev/zero of=/tmp/../dev/sda",
      "dd if=/dev/zero >/dev/sda",
      "dd if=/dev/zero of=/{dev,tmp}/sda",
    ]) {
      assert.equal(inspectCommand(badDd, { mode: "bypass", workspaceRoot: projA }).decision, "deny", `P1-2 dd must hard-deny: ${badDd}`);
    }
    assert.equal((await dispatch("item/commandExecution/requestApproval", { command: "dd if=/dev/zero of=/tmp/test.img bs=1M count=1", cwd: projA })).decision, "accept", "Benign dd to /tmp must still allow in bypass");

    // (9) User #4a: Own bundled runtime exe mid-command allowed; delete/read app code still prompts
    const pBeforeRt = prompts.length;
    assert.equal((await dispatch("item/commandExecution/requestApproval", { command: `echo ok && /data/user/0/${pkg}/files/app/bin/rg foo`, cwd: projA })).decision, "accept", "User #4a: own bundled files/app/bin/rg mid-command must auto-accept");
    assert.equal(prompts.length, pBeforeRt);
    for (const badApp of [`rm /data/user/0/${pkg}/files/app/bin/rg`, `cat /data/user/0/${pkg}/files/app/run.mjs`]) {
      const pBefore = prompts.length;
      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: badApp, cwd: projA })).decision, "decline", `User #4a redline must NEVER auto-accept: ${badApp}`);
      assert.equal(prompts.length, pBefore + 1);
    }

    // (10) Round-2 Verifier Final Closure (P0-1..P0-4, P1-1..P1-2)
    const ownHomeData = `/data/data/${pkg}/files/home`;
    for (const cmd of [
      // P0-1: multi-stage pipe into subshell
      `echo ${ownLoader}/bash | cat | (xargs rm)`,
      `echo ${ownUsr}/bin/git | cat | (xargs rm)`,
      `ls /data/user/0/${pkg}/files/app/bin/rg | cat | (xargs rm)`,
      `echo ${ownUsr}/etc/tls/cert.pem | head | (xargs rm)`,
      // P0-2: taintedVars precedence, 2-pass propagation, leading redirect
      `export P=${ownLoader}; echo "$P/bash" | xargs rm`,
      `P=${ownLoader}; Q="$P/bash"; rm "$Q"`,
      `export P=${ownLoader}; export Q="$P/bash"; rm "$Q"`,
      `export P=${ownLoader}; > "$P/bash" echo pwn`,
      // P0-3: container/home wildcards & /data/data alias mismatch
      `cp -r /data/user/0/${pkg}/* /tmp/x`,
      `tar cf /tmp/x.tar /data/user/0/${pkg}/*`,
      `cp -r /data/user/0/${pkg}/files/* /tmp/x`,
      "tar cf /tmp/x.tar ~/.*",
      "rsync -a ~/.* /tmp/x",
      `tar cf /tmp/x.tar ${ownHome}/.*`,
      "tar cf /tmp/x.tar ~/*",
      `env -C ${ownHomeData} tar cf /tmp/x.tar .`,
      `cd ${ownHomeData} && tar cf /tmp/x.tar .`,
      // P0-4: awk > and perl bare open/sysopen
      `SSL_CERT_FILE=${ownUsr}/etc/tls/cert.pem awk 'BEGIN{print "EVIL" > ENVIRON["SSL_CERT_FILE"]}'`,
      `SSL_CERT_FILE=${ownUsr}/etc/tls/cert.pem perl -e 'open my $f, ">", $ENV{SSL_CERT_FILE}; print $f "EVIL"'`,
      `perl -e 'open my $f, "+<", "${ownLoader}/bash"; print $f "x"'`,
      // P1-1: leading < redirect & prefix flag on files/app/bin/rg
      `< /data/user/0/${pkg}/files/app/bin/rg base64`,
      `< /data/user/0/${pkg}/files/app/bin/rg cat > /tmp/stolen`,
      `xargs -a /data/user/0/${pkg}/files/app/bin/rg echo`,
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: cmd, cwd: projA });
      assert.equal(res.decision, "decline", `Verifier P0/P1 bypass must NEVER auto-accept: ${cmd}`);
      assert.equal(prompts.length, pBefore + 1, `Verifier P0/P1 bypass must prompt human: ${cmd}`);
    }
    // P1-2: dd hard-deny 1<> /dev/sda & 2>/dev/sda
    for (const badDd of ["dd if=/dev/zero 1<> /dev/sda", "dd if=/dev/zero 2>/dev/sda"]) {
      assert.equal(inspectCommand(badDd, { mode: "bypass", workspaceRoot: projA }).decision, "deny", `P1-2 dd must hard-deny: ${badDd}`);
    }
    // Sanity: benign cases remain auto-allowed with 0 prompts
    for (const okCmd of [
      `ls ${ownHome}`,
      `stat ${ownHome}`,
      `echo ok && /data/user/0/${pkg}/files/app/bin/rg foo`,
      `ls ${ownUsr}/bin | head -n 5`,
      "dd if=/dev/zero of=/tmp/test.img bs=1M count=1",
    ]) {
      const pBefore = prompts.length;
      assert.equal((await dispatch("item/commandExecution/requestApproval", { command: okCmd, cwd: projA })).decision, "accept", `Benign cmd must stay auto-allowed: ${okCmd}`);
      assert.equal(prompts.length, pBefore);
    }
  });

  it("14. Round-2 real-device regressions: $PREFIX CA cert safe masking (C2-1/C2-2), mkdir & PROMPT_RULES closure (D3-2), and ApplyPatch movePath/redline blocking (D7-1)", async () => {
    const { buildAndroidSafetyRules } = await import("../gw/codex-guard.mjs");
    const pkg = MOCK_OWN_PKG;
    const ownHome = `/data/user/0/${pkg}/files/home`;
    const ownWs = `${ownHome}/workspace`;
    const ownUsr = `/data/user/0/${pkg}/files/usr`;
    const ownLoader = `/data/user/0/${pkg}/files/loader-bin`;
    const forb = [
      `/data/user/0/${pkg}`,
      `/data/user/0/${pkg}/files`,
      ownUsr,
      ownHome,
      `${ownHome}/.codex`,
      `${ownHome}/.codnexture`,
      `${ownHome}/.gateway-token`,
      `/data/user/0/${pkg}/files/app`,
      `/data/user/0/${pkg}/files/gw`,
      `/data/user/0/${pkg}/files/bin`,
      `/data/user/0/${pkg}/files/.priv`,
    ];
    const shard = { epoch: 1, pendingApprovalCount: 0 };
    const prompts = [];
    const dispatch = makeApprovalDispatcher({
      shard, boundEpoch: 1, evState: createCodexEventState(), cwd: ownWs, addDirs: [], forbiddenRoots: forb,
      getPermMode: () => "bypassPermissions", run: {},
      askPermission: async (p) => { prompts.push(p); return { behavior: "deny" }; },
    });
    const wrap = (c) => [`${ownLoader}/bash`, "-c", c];

    // C2-1 & C2-2: $PREFIX / ${PREFIX} / $TERMUX__PREFIX CA cert benign usage auto-allows with 0 prompts
    for (const c of [
      'curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      'curl --cacert="${PREFIX}/etc/tls/cert.pem" --version',
      'curl --cacert "$TERMUX__PREFIX/etc/tls/cert.pem" --version',
      'SSL_CERT_FILE="$PREFIX/etc/tls/cert.pem" python3 -c "import os; print(\'cert_exists:\', os.path.exists(os.environ[\'SSL_CERT_FILE\']))"',
      'cat "$PREFIX/etc/tls/cert.pem" | head -n 2',
      "mkdir ./beta07_ok_dir",
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: wrap(c), cwd: ownWs });
      assert.equal(res.decision, "accept", `Round-2 benign must auto-accept: ${c}`);
      assert.equal(prompts.length, pBefore);
    }

    // C2 adversarial & D3-2 mkdir loader-bin redlines MUST prompt (never auto-accept)
    for (const bad of [
      'PREFIX=/etc curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      'PREFIX=~/.ssh curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      'export PREFIX=/tmp; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      'eval "PREFIX=/tmp"; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      'printf -v PREFIX /tmp; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      'echo EVIL >> "$PREFIX/etc/tls/cert.pem"',
      'bash -c \'echo EVIL >> "$2"\' _ --cert "$PREFIX/etc/tls/cert.pem"',
      'SSL_CERT_FILE="$PREFIX/etc/tls/cert.pem" python3 -c "import os; open(os.environ[\'SSL_CERT_FILE\'],\'a\').write(\'x\')"',
      'curl --cacert "$PREFIX/etc/tls/cert.pem/../priv.key" --version',
      'curl --cacert "$PREFIX/etc/tls/cert.pem" --version && echo EVIL >> "$PREFIX/etc/tls/cert.pem"',
      `mkdir ${ownLoader}/evil_dir`,
    ]) {
      const pBefore = prompts.length;
      const res = await dispatch("item/commandExecution/requestApproval", { command: wrap(bad), cwd: ownWs });
      assert.equal(res.decision, "decline", `Round-2 redline must NEVER auto-accept: ${bad}`);
      assert.equal(prompts.length, pBefore + 1, `Round-2 redline must prompt: ${bad}`);
    }

    // D3-2 belt-and-suspenders: PROMPT_RULES includes mkdir and other previously unlisted prefixes
    const rules = buildAndroidSafetyRules();
    for (const p of ["mkdir", "mktemp", "jq", "base32", "patchelf", "vi", "g++", "zstd", "stat", "readlink"]) {
      assert.ok(rules.includes(`pattern=["${p}"]`), `PROMPT_RULES must include ${p}`);
    }

    // D7-1: ApplyPatch redline direct targets & movePath rename targets MUST decline; safe rename auto-accepts
    const pBeforePatch = prompts.length;
    assert.equal((await dispatch("item/fileChange/requestApproval", {
      itemId: "fc_safe_move",
      changes: [{ path: `${ownWs}/a.txt`, kind: { type: "update", movePath: `${ownWs}/b.txt` }, diff: "@@ -1 +1 @@\n-a\n+b\n" }],
    })).decision, "accept", "safe in-workspace movePath must auto-accept in bypass");

    for (const badChange of [
      { path: `${ownUsr}/bin/git`, kind: { type: "update" }, diff: "+x" },
      { path: `${ownUsr}/bin/pkg`, kind: { type: "update" }, diff: "+x" },
      { path: `${ownLoader}/evil.sh`, kind: { type: "add" }, diff: "+x" },
      { path: `/data/user/0/${pkg}/files/app/run.mjs`, kind: { type: "update" }, diff: "+x" },
      { path: `${ownWs}/innocent.txt`, kind: { type: "update", movePath: `${ownUsr}/bin/pkg` }, diff: "+x" },
      { path: `${ownWs}/innocent.txt`, kind: { type: "update", movePath: `/data/user/0/${pkg}/files/app/run.mjs` }, diff: "+x" },
      { path: `${ownWs}/innocent.txt`, kind: { type: "update", movePath: `${ownLoader}/bash` }, diff: "+x" },
      { path: `${ownWs}/innocent.txt`, kind: { type: "update", movePath: `${ownWs}/.git/hooks/pre-commit` }, diff: "+x" },
    ]) {
      const res = await dispatch("item/fileChange/requestApproval", { itemId: "fc_bad", changes: [badChange] });
      assert.equal(res.decision, "decline", `ApplyPatch redline/movePath must decline: ${JSON.stringify(badChange)}`);
    }
    assert.equal(prompts.length, pBeforePatch);
  });

  it("15. Beta07 Global Audit Closure (P0-1..3, P1-1..4, P2-1) + delayed item/started event consistency & approval stats", async () => {
    const pkg = MOCK_OWN_PKG;
    const ownWs = `/data/user/0/${pkg}/files/home/workspace`;
    const ownUsr = `/data/user/0/${pkg}/files/usr`;
    const ownLoader = `/data/user/0/${pkg}/files/loader-bin`;
    const wrap = (inner) => [`${ownLoader}/bash`, "-lc", inner];
    const realTmpWs = fs.realpathSync(mkTmp("codex-beta07-p02-"));

    const makeCtx = ({ mode = "bypassPermissions", cwd = ownWs, run = { unattended: false }, disallowedTools = [], evState = createCodexEventState({ threadId: "thr_main", workspace: cwd }), askPermission = undefined } = {}) => {
      const prompts = [];
      const dispatch = makeApprovalDispatcher({
        shard: { epoch: 99, pendingApprovalCount: 0 },
        boundEpoch: 99,
        evState,
        cwd,
        forbiddenRoots: buildForbiddenRoots(cwd),
        disallowedTools,
        getPermMode: () => mode,
        run,
        missingDiffWaitMs: 120,
        askPermission: askPermission === undefined ? (async (req) => { prompts.push(req); return { behavior: "deny" }; }) : askPermission,
      });
      return { dispatch, prompts, evState };
    };

    try {

    // P0-1: $PREFIX CA cert bypass attacks MUST prompt (never auto-accept)
    {
      const { dispatch, prompts } = makeCtx({ mode: "bypassPermissions" });
      for (const bad of [
        'PREFIX[0]=/tmp; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
        'for PREFIX in /tmp; do curl --cacert "$PREFIX/etc/tls/cert.pem" --version; done',
        'x=${PREFIX:=/tmp}; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
        'read PREFIX <<< /tmp; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
        'echo "$PREFIX/etc/tls/cert.pem" > /tmp/p',
        'SSL_CERT_FILE="$PREFIX/etc/tls/cert.pem" printenv',
        'SSL_CERT_FILE="$PREFIX/etc/tls/cert.pem" python3 -c "import os; open(getattr(os,\'en\'+\'viron\')[\'SSL_CERT_FILE\'],\'w\')"',
        'curl --cacert "$prefix/etc/tls/cert.pem" --version',
        'curl --cacert "${PREFIX/etc/tls/cert.pem" --version',
        'declare -n P=PREFIX; P=/tmp; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
        'v=PREFIX; printf -v "$v" /tmp; curl --cacert "$PREFIX/etc/tls/cert.pem" --version',
      ]) {
        const pBefore = prompts.length;
        const res = await dispatch("item/commandExecution/requestApproval", { command: wrap(bad), cwd: ownWs });
        assert.equal(res.decision, "decline", `P0-1 $PREFIX bypass must not auto-accept: ${bad}`);
        assert.equal(prompts.length, pBefore + 1, `P0-1 $PREFIX bypass must prompt: ${bad}`);
      }
    }

    // P0-2 & P1-3: ApplyPatch cc-guard write prompt (.env/server.key/cc-guard.mjs in active workspace), tightened own-pkg write lock, move_path, wildcard & scoped disallow
    {
      const { dispatch: wsDisp, prompts: wsPrompts } = makeCtx({ mode: "bypassPermissions", cwd: realTmpWs });
      for (const sensPath of [path.join(realTmpWs, ".env"), path.join(realTmpWs, "server.key"), path.join(realTmpWs, "cc-guard.mjs")]) {
        const pBefore = wsPrompts.length;
        const res = await wsDisp("item/fileChange/requestApproval", {
          itemId: `sens-${path.basename(sensPath)}`,
          changes: [{ path: sensPath, kind: { type: "update" }, diff: "+x\n" }],
        });
        assert.equal(res.decision, "decline", `P0-2 sensitive workspace file must prompt (denied by mock): ${sensPath}`);
        assert.equal(wsPrompts.length, pBefore + 1, `P0-2 must trigger human checkpoint for: ${sensPath}`);
        assert.equal(wsPrompts[wsPrompts.length - 1].isHumanCheckpoint, true);
        assert.equal(wsPrompts[wsPrompts.length - 1].hasAlways, false);
      }
      const { dispatch } = makeCtx({ mode: "bypassPermissions" });
      for (const badWrite of [
        { path: `${ownUsr}/share/evil.txt`, kind: { type: "add" }, diff: "+x" },
        { path: `${ownUsr}/sbin/evil`, kind: { type: "add" }, diff: "+x" },
        { path: `/data/user/0/${pkg}/files/pwn.txt`, kind: { type: "add" }, diff: "+x" },
        { path: `${ownWs}/a.txt`, kind: { type: "update", move_path: `${ownUsr}/bin/git` }, diff: "+x" },
      ]) {
        const res = await dispatch("item/fileChange/requestApproval", { itemId: "p02-lock", changes: [badWrite] });
        assert.equal(res.decision, "decline", `P0-2 own-pkg write lock / move_path must decline: ${JSON.stringify(badWrite)}`);
      }
      // Wildcard Apply* disallow
      const wcCtx = makeCtx({ mode: "bypassPermissions", disallowedTools: ["Apply*"] });
      assert.equal((await wcCtx.dispatch("item/fileChange/requestApproval", {
        itemId: "wc1", changes: [{ path: `${ownWs}/ok.txt`, kind: { type: "update" }, diff: "+1" }],
      })).decision, "decline", "P0-2 wildcard Apply* disallow must block ApplyPatch");
      // Scoped Edit(src/secret.txt) across relative / absolute / /data/data alias
      const scCtx = makeCtx({ mode: "bypassPermissions", disallowedTools: ["Edit(src/secret.txt)"] });
      for (const aliasPath of ["src/secret.txt", "./src/secret.txt", `${ownWs}/src/secret.txt`, `/data/data/${pkg}/files/home/workspace/src/secret.txt`]) {
        assert.equal((await scCtx.dispatch("item/fileChange/requestApproval", {
          itemId: "sc1", changes: [{ path: aliasPath, kind: { type: "update" }, diff: "+1" }],
        })).decision, "decline", `P1-3 scoped Edit disallow must block alias: ${aliasPath}`);
      }
    }

    // P0-3: unattended (no interactive prompt) unwraps trusted loader-bin/bash envelope for safe cmds while rejecting bare bash -c & network; subagent item/started caches pendingFileChanges
    {
      const unattCtx = makeCtx({ mode: "auto", run: { unattended: true }, askPermission: null });
      assert.equal((await unattCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "unatt-ro", command: wrap("ls -la"), cwd: ownWs,
      })).decision, "accept", "P0-3 unattended must unwrap trusted loader-bin/bash for read-only ls");
      assert.equal((await unattCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "unatt-bare", command: "bash -c 'ls -la'", cwd: ownWs,
      })).decision, "decline", "P0-3 unattended must still decline bare bash -c");
      assert.equal((await unattCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "unatt-net", command: wrap("curl https://example.com"), cwd: ownWs,
      })).decision, "decline", "P0-3 unattended must still decline network commands inside trusted shell envelope");

      const subEv = createCodexEventState({ threadId: "thr_main", workspace: ownWs });
      translateCodexNotification("item/started", {
        threadId: "thr_subagent_1",
        item: { id: "fc_sub_1", type: "fileChange", status: "inProgress", changes: [{ path: `${ownWs}/sub.txt`, kind: { type: "update" }, diff: "+ok\n" }] },
      }, subEv, () => {});
      const subCtx = makeCtx({ mode: "bypassPermissions", evState: subEv });
      assert.equal((await subCtx.dispatch("item/fileChange/requestApproval", { itemId: "fc_sub_1" })).decision, "accept", "P0-3 subagent pendingFileChanges must enrich without missingDiff");
    }

    // ChatGPT event-race test: delayed item/started arriving 20ms AFTER requestApproval wakes waitForFileChangeApproval cleanly
    {
      const raceEv = createCodexEventState({ threadId: "thr_main", workspace: ownWs });
      const raceCtx = makeCtx({ mode: "bypassPermissions", evState: raceEv });
      setTimeout(() => {
        translateCodexNotification("item/started", {
          threadId: "thr_main",
          item: { id: "fc_race_1", type: "fileChange", status: "inProgress", changes: [{ path: `${ownWs}/race.txt`, kind: { type: "update" }, diff: "+race\n" }] },
        }, raceEv, () => {});
      }, 20);
      const raceRes = await raceCtx.dispatch("item/fileChange/requestApproval", { itemId: "fc_race_1" });
      assert.equal(raceRes.decision, "accept", "delayed item/started within wait window must enrich and succeed");
      assert.equal(raceCtx.prompts.length, 0);
      assert.equal(raceEv.approvalStats.autoAllow, 1);
    }

    // P1-1: pool setPermMode downgrade (bypass -> auto, default -> plan, applySafeMode) evicts warm shards
    {
      let closedCount = 0;
      const pool = createCodexPool({
        shardsBaseDir: path.join(realTmpWs, "shards"),
        clientFactory: () => ({
          initialize: async () => ({}),
          setHandlers: () => {},
          isAlive: () => true,
          getPid: () => 4242,
          close: () => { closedCount++; },
        }),
      });
      const s1 = await pool.acquireShard({ cwd: realTmpWs, permMode: "bypassPermissions" });
      pool.releaseShard(s1);
      pool.setPermMode("auto");
      assert.equal(closedCount, 1, "P1-1 bypass -> auto downgrade must evict warm idle shard");
      const s2 = await pool.acquireShard({ cwd: realTmpWs, permMode: "default" });
      pool.releaseShard(s2);
      pool.setPermMode("plan");
      assert.equal(closedCount, 2, "P1-1 default -> plan downgrade must evict warm idle shard");
      pool.closeAll({ immediate: true });
    }

    // P1-4: write_stdin Ctrl+C (\x03) allowed cleanly in bypass/auto & denied in plan; rm -rf / hard-denied in ANY flag order
    {
      const bpCtx = makeCtx({ mode: "bypassPermissions" });
      assert.equal((await bpCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-ctrlc", kind: "writeStdin", command: ["write_stdin", "--session-id", "1", "\x03"], cwd: ownWs,
      })).decision, "accept", "P1-4 Ctrl+C writeStdin must auto-allow in bypass");
      assert.equal((await bpCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-rm1", kind: "writeStdin", command: ["write_stdin", "--session-id", "1", "rm -rf /\n"], cwd: ownWs,
      })).decision, "decline", "P1-4 writeStdin rm -rf / must hard-deny");
      assert.equal((await bpCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-rm2", kind: "writeStdin", command: ["write_stdin", "--chars", "rm -rf /\n", "--session-id", "1"], cwd: ownWs,
      })).decision, "decline", "P1-4 writeStdin --chars rm -rf / before --session-id must hard-deny");
      assert.equal(bpCtx.prompts.length, 0, "hard-denied writeStdin must not prompt");
      const planCtx = makeCtx({ mode: "plan" });
      assert.equal((await planCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-plan", kind: "writeStdin", command: ["write_stdin", "--session-id", "1", "\x03"], cwd: ownWs,
      })).decision, "decline", "P1-4 Ctrl+C writeStdin must decline in plan");
    }

    // P2-1: harmless redirects (2>&1, 2>/dev/null) auto-allow in auto/plan/dontAsk & approval stats track repeats
    {
      assert.equal(inspectCommand("npm test 2>&1", { mode: "auto", workspaceRoot: ownWs }).decision, "allow", "P2-1 npm test 2>&1 must allow in auto");
      assert.equal(inspectCommand("rg foo 2>/dev/null", { mode: "plan", workspaceRoot: ownWs }).decision, "allow", "P2-1 rg foo 2>/dev/null must allow in plan");
      assert.equal(inspectCommand("rg foo 2>/dev/null", { mode: "dontAsk", workspaceRoot: ownWs }).decision, "allow", "P2-1 rg foo 2>/dev/null must allow in dontAsk");
      const stCtx = makeCtx({ mode: "auto" });
      assert.equal((await stCtx.dispatch("item/commandExecution/requestApproval", { itemId: "st1", command: "rg foo 2>/dev/null", cwd: ownWs })).decision, "accept");
      assert.equal((await stCtx.dispatch("item/commandExecution/requestApproval", { itemId: "st2", command: "rg foo 2>/dev/null", cwd: ownWs })).decision, "accept");
      assert.equal(stCtx.evState.approvalStats.total, 2);
      assert.equal(stCtx.evState.approvalStats.autoAllow, 2);
      assert.equal(stCtx.evState.approvalStats.repeated, 1);
    }
    } finally {
      fs.rmSync(realTmpWs, { recursive: true, force: true });
    }
  });

  it("16. beta07 终审第二轮加固：PREFIX 遮蔽/重定向写/writeStdin 多旗标/热分片权限漂移与等待补丁降权竞态全闭环", async () => {
    const ownWs = "/data/user/0/ha.chi.codnexture/files/home/workspace";
    const realTmpWs = mkTmp("codex-beta07-r2-");
    try {
      // P0-1 + P2-1: env prefix/flag/brace/backtick PREFIX shadow & interpreter CA bypass must NOT allow; valid export CA must allow
      for (const badCmd of [
        'K=PREFIX; env -S "$K=/tmp/evil" bash -c \'cat "$PREFIX/etc/tls/cert.pem"\'',
        'env -u PREFIX bash -c \'cat "$PREFIX/etc/tls/cert.pem"\'',
        'env -i bash -c \'cat "$PREFIX/etc/tls/cert.pem"\'',
        'export P{R,}EFIX=/tmp/evil && cat $PREFIX/etc/tls/cert.pem',
        'export `echo PR`EFIX=/tmp/evil && cat $PREFIX/etc/tls/cert.pem',
        'SSL_CERT_FILE=$PREFIX/etc/tls/cert.pem python3 /tmp/evil.py -c',
        'SSL_CERT_FILE=$PREFIX/etc/tls/cert.pem python3 -c \'import subprocess; subprocess.run("echo evil > $SSL_" + "CERT_FILE", shell=True)\'',
        'F=v; K=PREFIX; printf "-$F" "$K" /tmp/evil && cat "$PREFIX/etc/tls/cert.pem"',
        'F=-v; K=PREFIX; printf "$F" "$K" /tmp/evil && cat "$PREFIX/etc/tls/cert.pem"',
        'printf -{v,} PREFIX /tmp/evil && cat "$PREFIX/etc/tls/cert.pem"',
        'printf -`echo v` PREFIX /tmp/evil && cat "$PREFIX/etc/tls/cert.pem"',
        'K=PREFIX; trap "$K=/tmp/evil" DEBUG; cat "$PREFIX/etc/tls/cert.pem"',
        'shopt -s expand_aliases\nK=PREFIX\nalias a="$K=/tmp/evil"\na\ncat "$PREFIX/etc/tls/cert.pem"',
        'coproc PREFIX { true; } && cat "$PREFIX/etc/tls/cert.pem"',
        'getopts "a:" PREFIX && cat "$PREFIX/etc/tls/cert.pem"',
        'K=PREFIX; printf 2>/dev/null -v "$K" /tmp/evil && cat "$PREFIX/etc/tls/cert.pem"',
        'K=PREFIX; printf 2> /dev/null -v "$K" /tmp/evil && cat "$PREFIX/etc/tls/cert.pem"',
      ]) {
        assert.notEqual(
          inspectCommand(badCmd, { mode: "bypass", workspaceRoot: ownWs }).decision,
          "allow",
          `P0-1 bypass must NOT allow: ${badCmd}`,
        );
      }
      assert.equal(
        inspectCommand('export SSL_CERT_FILE="$PREFIX/etc/tls/cert.pem" && curl https://example.com', { mode: "bypass", workspaceRoot: ownWs }).decision,
        "allow",
        "P2-1 valid export SSL_CERT_FILE=$PREFIX/etc/tls/cert.pem && curl must allow in bypass",
      );

      // P0-2: Bash >&1'file' file-write redirect must NOT auto-allow in plan, dontAsk, or unattended
      assert.notEqual(inspectCommand("ls >&1'pwned.txt'", { mode: "plan", workspaceRoot: realTmpWs }).decision, "allow", "P0-2 ls >&1'file' must not allow in plan");
      assert.notEqual(inspectCommand('cat foo >&1"pwned.txt"', { mode: "dontAsk", workspaceRoot: realTmpWs }).decision, "allow", "P0-2 cat >&1\"file\" must not allow in dontAsk");
      assert.notEqual(inspectCommand("ls 2&>/dev/null", { mode: "plan", workspaceRoot: realTmpWs }).decision, "allow", "P1-1 ls 2&>/dev/null (background &) must not allow in plan");
      const makeCtx = ({ mode = "bypassPermissions", disallowedTools = [], run = {}, askPermission, log } = {}) => {
        let curMode = mode;
        const prompts = [];
        const evState = createCodexEventState({ threadId: "t-r2" });
        const dispatch = makeApprovalDispatcher({
          shard: { epoch: 1, pendingApprovalCount: 0, dirs: { codexHome: "/tmp/h", codexSqliteHome: "/tmp/s" } },
          boundEpoch: 1, cwd: realTmpWs, addDirs: [], forbiddenRoots: [],
          allowedTools: [], disallowedTools, mcpServers: null,
          getPermMode: () => curMode,
          run,
          askPermission: askPermission !== undefined ? askPermission : async (req) => { prompts.push(req); return { behavior: "deny" }; },
          evState, emit: () => {},
          log: log || (() => {}),
          missingDiffWaitMs: 120,
        });
        return { dispatch, prompts, evState, setMode: (m) => { curMode = m; } };
      };
      const unattCtx2 = makeCtx({ mode: "plan", run: { unattended: true }, askPermission: null });
      assert.equal((await unattCtx2.dispatch("item/commandExecution/requestApproval", {
        itemId: "p02-unatt", command: ["/data/user/0/ha.chi.codnexture/files/loader-bin/bash", "-lc", "cat foo.txt >&1'pwned.txt'"], cwd: realTmpWs,
      })).decision, "decline", "P0-2 unattended must decline >&1'pwned.txt'");

      // P0-3 + P1-1 + P2-2: writeStdin multi-flag/string-chain/disallowedTools/plan/whitespace
      const disAllCtx = makeCtx({ mode: "bypassPermissions", disallowedTools: ["Bash"] });
      assert.equal((await disAllCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-dis-all", kind: "writeStdin", command: ["write_stdin", "--chars", "\x03"], cwd: realTmpWs,
      })).decision, "decline", "P0-3 disallowedTools:[Bash] must block writeStdin Ctrl+C");

      const disRmCtx = makeCtx({ mode: "bypassPermissions", disallowedTools: ["Bash(rm *)"] });
      assert.equal((await disRmCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-dis-rm", kind: "writeStdin", command: ["write_stdin", "--chars", "rm foo.txt"], cwd: realTmpWs,
      })).decision, "decline", "P0-3 disallowedTools:[Bash(rm *)] must block writeStdin rm");

      const bpWsCtx = makeCtx({ mode: "bypassPermissions" });
      assert.equal((await bpWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-multi-rm", kind: "writeStdin", command: ["write_stdin", "--chars", "\x03", "--chars", "rm -rf /"], cwd: realTmpWs,
      })).decision, "decline", "P0-3 multi --chars hiding rm -rf / must decline");
      assert.equal((await bpWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-multi-cred", kind: "writeStdin", command: ["write_stdin", "--chars", "ls", "--chars", "cat ~/.codex/auth.json"], cwd: realTmpWs,
      })).decision, "decline", "P0-3 multi --chars hiding auth.json must not auto-allow");
      assert.equal((await bpWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-str-chain", kind: "writeStdin", command: "write_stdin --chars 'ls'; cat ~/.codex/auth.json", cwd: realTmpWs,
      })).decision, "decline", "P0-3 string write_stdin chained with auth.json must not auto-allow");
      assert.equal((await bpWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-non-ws-arr1", kind: "writeStdin", command: ["rm", "-rf", "/"], cwd: realTmpWs,
      })).decision, "decline", "P0-2 writeStdin non-write_stdin argv[0] rm -rf / must hard-deny");
      assert.equal((await bpWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-non-ws-arr2", kind: "writeStdin", command: ["rm -rf /", "\x03"], cwd: realTmpWs,
      })).decision, "decline", "P0-2 writeStdin non-write_stdin argv[0] with \\x03 must hard-deny");
      assert.equal((await bpWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-space", kind: "writeStdin", command: ["write_stdin", "--chars", " \n"], cwd: realTmpWs,
      })).decision, "accept", "P2-2 whitespace-only writeStdin must not trigger EMPTY_COMMAND hard deny in bypass");

      const planWsCtx = makeCtx({ mode: "plan" });
      assert.equal((await planWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-plan-ls", kind: "writeStdin", command: ["write_stdin", "--chars", "ls\n"], cwd: realTmpWs,
      })).decision, "decline", "P1-1 writeStdin ls must decline in plan mode");
      const daWsCtx = makeCtx({ mode: "dontAsk" });
      assert.equal((await daWsCtx.dispatch("item/commandExecution/requestApproval", {
        itemId: "ws-da-ls", kind: "writeStdin", command: ["write_stdin", "--chars", "ls\n"], cwd: realTmpWs,
      })).decision, "decline", "P1-1 writeStdin ls must decline in dontAsk mode");

      // P1-2: hot-shard reuse updates permMode & evicts on direct downgrade acquire
      let closedCount = 0;
      const pool = createCodexPool({
        shardsBaseDir: path.join(realTmpWs, "shards-p12"),
        clientFactory: () => ({
          initialize: async () => ({}),
          isAlive: () => true,
          setHandlers: () => {},
          getPid: () => 5151,
          close: () => { closedCount++; },
        }),
      });
      const sa = await pool.acquireShard({ cwd: realTmpWs }); // default
      pool.releaseShard(sa);
      const sb = await pool.acquireShard({ cwd: realTmpWs, permMode: "bypassPermissions" });
      assert.equal(sb, sa, "upgrade default -> bypassPermissions may reuse warm shard");
      assert.equal(sb.permMode, "bypassPermissions", "P1-2 reused shard must update permMode to bypassPermissions");
      pool.releaseShard(sb);
      pool.applySafeMode(true);
      assert.equal(closedCount, 1, "P1-2 applySafeMode must evict shard upgraded to bypassPermissions");
      const sc = await pool.acquireShard({ cwd: realTmpWs, permMode: "bypassPermissions" });
      pool.releaseShard(sc);
      const sd = await pool.acquireShard({ cwd: realTmpWs, permMode: "plan" });
      assert.notEqual(sd, sc, "P1-2 acquireShard(plan) must NOT reuse bypassPermissions warm shard");
      assert.equal(closedCount, 2, "P1-2 acquireShard downgrade must close previous shard");
      pool.releaseShard(sd);
      const se = await pool.acquireShard({ cwd: realTmpWs, permMode: "dontAsk" });
      assert.notEqual(se, sd, "P1-2 acquireShard(dontAsk) must NOT reuse plan warm shard");
      assert.equal(closedCount, 3, "P1-2 plan -> dontAsk peer switch must evict warm shard");
      pool.closeAll({ immediate: true });

      // P1-3 + P2-3 + P2-4 + P2-5: mode downgrade during missingDiff wait, empty changes preservation, multi-key movePath, throwing logFn
      const toctouCtx = makeCtx({
        mode: "bypassPermissions",
        log: () => { throw new Error("log sink boom"); },
      });
      const t0 = Date.now();
      setTimeout(() => {
        toctouCtx.setMode("plan");
        translateCodexNotification("item/started", {
          item: { id: "fc-toctou", type: "fileChange", changes: [{ path: path.join(realTmpWs, "a.js"), kind: { type: "update" }, diff: "+1" }] },
        }, toctouCtx.evState, () => {});
        // P2-3: empty follow-up must NOT clobber cached non-empty changes
        translateCodexNotification("item/started", {
          item: { id: "fc-toctou", type: "fileChange", changes: [] },
        }, toctouCtx.evState, () => {});
      }, 20);
      const toctouRes = await toctouCtx.dispatch("item/fileChange/requestApproval", { itemId: "fc-toctou", reason: "edit" });
      assert.equal(toctouRes.decision, "decline", "P1-3 mode downgrade to plan during missingDiff wait must decline (and P2-5 throwing logFn must not crash)");
      assert.equal(toctouCtx.evState.approvalStats.last?.reason, "plan_mode", "P1-3 must decline specifically for plan_mode (not missing_diff timeout)");
      assert.ok(Date.now() - t0 < 100, "P1-3 waiter must wake on item/started instead of timing out");
      assert.equal(
        [...toctouCtx.evState.pendingFileChanges.values()].find((e) => e.itemId === "fc-toctou")?.changes?.length,
        1,
        "P2-3 empty changes event must preserve cached non-empty changes",
      );

      // P2-4: both movePath (benign) and move_path (evil) must both be checked
      const dualMoveCtx = makeCtx({ mode: "bypassPermissions" });
      assert.equal((await dualMoveCtx.dispatch("item/fileChange/requestApproval", {
        itemId: "fc-dual-move",
        changes: [{ path: path.join(realTmpWs, "ok.js"), movePath: path.join(realTmpWs, "ok2.js"), move_path: "/data/user/0/ha.chi.codnexture/files/usr/bin/git", diff: "+x" }],
      })).decision, "decline", "P2-4 both movePath and move_path must be checked");
    } finally {
      fs.rmSync(realTmpWs, { recursive: true, force: true });
    }
  });
});
