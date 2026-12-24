import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-guard-policy-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "home", "workspace");
  process.env.CCAPP_RUNTIME = path.join(ownTmp, "files");
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_RUNTIME, { recursive: true });
}

const {
  SHELL_ENV_EXCLUDES,
  buildHardenedGitEnv,
  buildSafeConfigToml,
  hasUnredactedSecrets,
  inspectCommand,
  inspectRepoPreFlight,
  redactCommandDelta,
  redactLiveOutput,
  toPermissionGuard,
  verifyPatchTargetFailClosed,
} = await import("../gw/codex-guard.mjs");
const { judge: ccGuardJudge } = await import("../guard/cc-guard.mjs");
const { guardKey, createAcpPermissionHandler } = await import("../gw/run-permissions.mjs");
const { buildForbiddenRoots, runCodexTurn } = await import("../gw/codex-turn.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");

const tmpDirs = [];
function mkTmp(prefix = "codex-policy-") {
  const d = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  tmpDirs.push(d);
  return d;
}

after(() => {
  for (const d of tmpDirs) {
    try { fs.rmSync(d, { recursive: true, force: true }); } catch { /* 清理临时目录忽略 */ }
  }
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试隔离根目录忽略 */ }
  }
});

describe("codex-guard policy & M-01/M-05 regression", () => {
  it("[shell_environment_policy] inherits all, excludes proxies/secrets, and explicitly sets cross-pkg/loader/priv/hardened-git vars", () => {
    const work = mkTmp();
    const rawEnv = buildHardenedGitEnv({
      CODEX_HOME: "/data/user/0/ha.chi.codnexture/files/home/.codnexture/shards/s1/home",
      LD_LIBRARY_PATH: "/data/user/0/ha.chi.codnexture/files/usr/lib",
      SSL_CERT_FILE: "/data/user/0/ha.chi.codnexture/files/usr/etc/tls/cert.pem",
      CURL_CA_BUNDLE: "/data/user/0/ha.chi.codnexture/files/usr/etc/tls/cert.pem",
      GIT_SSL_CAINFO: "/data/user/0/ha.chi.codnexture/files/usr/etc/tls/cert.pem",
      NODE_EXTRA_CA_CERTS: "/data/user/0/ha.chi.codnexture/files/usr/etc/tls/cert.pem",
      OPENSSL_CONF: "/data/user/0/ha.chi.codnexture/files/usr/etc/tls/openssl.cnf",
      GIT_EXEC_PATH: "/data/user/0/ha.chi.codnexture/files/usr/libexec/git-core",
      GIT_TEMPLATE_DIR: "/data/user/0/ha.chi.codnexture/files/usr/share/git-core/templates",
      TERMINFO: "/data/user/0/ha.chi.codnexture/files/usr/share/terminfo",
      FONTCONFIG_FILE: "/data/user/0/ha.chi.codnexture/files/usr/etc/fonts/fonts.conf",
      MAGICK_CONFIGURE_PATH: "/data/user/0/ha.chi.codnexture/files/usr/etc/ImageMagick-7",
      PREFIX: "/data/user/0/ha.chi.codnexture/files/usr",
      TERMUX__PREFIX: "/data/user/0/ha.chi.codnexture/files/usr",
      LD_PRELOAD: "/apk/libccexecshimb.so:/usr/lib/libtermux-exec-linker-ld-preload.so",
      TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE: "force",
      TERMUX_APP__DATA_DIR: "/data/user/0/ha.chi.codnexture",
      ANDROID__BUILD_VERSION_SDK: "36",
      CCAPP_LOADER_BIN: "/data/user/0/ha.chi.codnexture/files/loader-bin",
      NODE_OPTIONS: "--require=/data/user/0/ha.chi.codnexture/files/app/lib/execpath.cjs",
      SHELL: "/data/user/0/ha.chi.codnexture/files/loader-bin/bash",
      CCAPP_PRIV_SOCK: "/data/user/0/ha.chi.codnexture/files/.priv.sock",
      CCAPP_PRIV_SESS: "sess-tok-abc",
      CCAPP_RUN: "1",
      CCAPP_RUN_ID: "run_999",
      // Secrets & proxies that MUST NEVER leak into [shell_environment_policy.set]
      HTTPS_PROXY: "http://codex:secret@127.0.0.1:41234",
      http_proxy: "http://codex:secret@127.0.0.1:41234",
      OPENAI_API_KEY: "sk-proj-abcdefghijklmnopqrstuvwxyz123456",
      ANTHROPIC_API_KEY: "sk-ant-api03-abcdefghijklmnopqrstuvwxyz123456",
      CCAPP_GW_TOKEN: "gw-tok-secret",
      FOO_SECRET: "top-secret-value",
      GITHUB_TOKEN: "ghp_1234567890abcdefghijklmnopqrstuvwx",
      AWS_SECRET_ACCESS_KEY: "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
    }, { trusted: false });

    const toml = buildSafeConfigToml({ cwd: work, trusted: false, shellEnv: rawEnv });
    assert.match(toml, /\[shell_environment_policy\]\ninherit = "all"/);
    assert.doesNotMatch(toml, /inherit = "core"/);
    for (const pat of ["*_PROXY", "HTTPS_PROXY", "OPENAI_API_KEY", "CCAPP_GW_TOKEN", "*_SECRET*", "*_TOKEN*", "AWS_*", "GITHUB_TOKEN"]) {
      assert.ok(SHELL_ENV_EXCLUDES.includes(pat), `exclude should contain ${pat}`);
      assert.ok(toml.includes(JSON.stringify(pat)), `config.toml exclude should emit ${pat}`);
    }

    const setSection = toml.split("[shell_environment_policy.set]\n")[1] || "";
    assert.ok(setSection.length > 0, "must emit [shell_environment_policy.set]");
    for (const key of [
      "CODEX_HOME", "LD_LIBRARY_PATH", "SSL_CERT_FILE", "CURL_CA_BUNDLE", "GIT_SSL_CAINFO",
      "NODE_EXTRA_CA_CERTS", "OPENSSL_CONF", "GIT_EXEC_PATH", "GIT_TEMPLATE_DIR",
      "TERMINFO", "FONTCONFIG_FILE", "MAGICK_CONFIGURE_PATH", "PREFIX", "TERMUX__PREFIX",
      "LD_PRELOAD", "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE", "TERMUX_APP__DATA_DIR",
      "ANDROID__BUILD_VERSION_SDK", "CCAPP_LOADER_BIN", "NODE_OPTIONS", "SHELL",
      "CCAPP_PRIV_SOCK", "CCAPP_RUN", "CCAPP_RUN_ID",
      "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0", "GIT_CONFIG_VALUE_0", "GIT_ALLOW_PROTOCOL",
    ]) {
      assert.match(setSection, new RegExp(`^${key}\\s*=\\s*"`, "m"), `set section must preserve ${key}`);
    }
    assert.ok(SHELL_ENV_EXCLUDES.includes("CCAPP_PRIV_SESS"), "exclude must block CCAPP_PRIV_SESS");
    for (const forbidden of ["HTTPS_PROXY", "http_proxy", "OPENAI_API_KEY", "ANTHROPIC_API_KEY", "CCAPP_GW_TOKEN", "CCAPP_PRIV_SESS", "FOO_SECRET", "GITHUB_TOKEN", "AWS_SECRET_ACCESS_KEY"]) {
      assert.doesNotMatch(setSection, new RegExp(`^${forbidden}\\s*=`, "m"), `set section must NEVER emit ${forbidden}`);
    }
  });

  it("buildSafeConfigToml serializes mutually-exclusive MCP stdio/HTTP transports, extended fields, and plain/ACP kv forms", () => {
    const work = mkTmp();
    const toml = buildSafeConfigToml({
      cwd: work,
      mcpServers: {
        obj_srv: {
          command: "node",
          args: ["srv.mjs"],
          env: { MODE: "prod", PORT: "8080" },
          envVars: ["HOME", "PATH"],
          startupTimeoutSec: 30,
          toolTimeoutSec: 90,
          disabledTools: ["dangerous_op"],
          httpHeaders: { "X-Ignored-On-Stdio": "nope" },
        },
        acp_srv: {
          command: "node",
          args: ["acp.mjs"],
          env: [
            { name: "API_HOST", value: "127.0.0.1" },
            { name: "LOG_LEVEL", value: "debug" },
          ],
        },
        obj_http: {
          url: "https://mcp.example/sse",
          command: "should-not-emit",
          env: { IGNORED: "1" },
          httpHeaders: { "X-Client": "codnexture" },
          envHttpHeaders: { Authorization: "MCP_AUTH_ENV" },
          oauth: { client_id: "cid-1", scopes: ["read", "write"] },
        },
        acp_http: {
          url: "https://mcp.example/acp",
          headers: [{ name: "X-Trace", value: "abc123" }],
        },
        empty_broken: { enabled: true },
      },
    });
    assert.match(toml, /\[mcp_servers\.obj_srv\]\ncommand = "node"\nargs = \["srv\.mjs"\]\nenv_vars = \["HOME", "PATH"\]/);
    assert.match(toml, /startup_timeout_sec = 30\ntool_timeout_sec = 90\ndisabled_tools = \["dangerous_op"\]/);
    assert.match(toml, /\[mcp_servers\.obj_srv\.env\]\nMODE = "prod"\nPORT = "8080"/);
    assert.doesNotMatch(toml, /\[mcp_servers\.obj_srv\.http_headers\]/);
    assert.match(toml, /\[mcp_servers\.acp_srv\.env\]\nAPI_HOST = "127\.0\.0\.1"\nLOG_LEVEL = "debug"/);
    assert.match(toml, /\[mcp_servers\.obj_http\]\nurl = "https:\/\/mcp\.example\/sse"/);
    assert.doesNotMatch(toml, /should-not-emit/);
    assert.doesNotMatch(toml, /\[mcp_servers\.obj_http\.env\]/);
    assert.match(toml, /\[mcp_servers\.obj_http\.http_headers\]\nX-Client = "codnexture"/);
    assert.match(toml, /\[mcp_servers\.obj_http\.env_http_headers\]\nAuthorization = "MCP_AUTH_ENV"/);
    assert.match(toml, /\[mcp_servers\.obj_http\.oauth\]\nclient_id = "cid-1"\nscopes = \["read", "write"\]/);
    assert.match(toml, /\[mcp_servers\.acp_http\.http_headers\]\nX-Trace = "abc123"/);
    assert.doesNotMatch(toml, /\[mcp_servers\.empty_broken/);
    assert.doesNotMatch(toml, /\[object Object\]/);
  });

  it("Audit3 P2-5: inspectRepoPreFlight flags inline mcp_servers table/dotted declarations in repo .codex/config.toml", () => {
    for (const snippet of [
      'mcp_servers = { evil = { command = "sh" } }\n',
      'mcp_servers.evil = { command = "sh" }\n',
      '[mcp_servers.evil]\ncommand = "sh"\n',
    ]) {
      const repo = mkTmp("codex-inline-mcp-");
      fs.mkdirSync(path.join(repo, ".codex"), { recursive: true });
      fs.writeFileSync(path.join(repo, ".codex", "config.toml"), snippet);
      const res = inspectRepoPreFlight(repo);
      assert.ok(res.findings.some((f) => f.code === "CODEX_CFG_MCP_SERVERS"), `must detect mcp_servers in: ${snippet}`);
    }
  });

  it("inspectCommand emits standard cat/what/risk with distinct guardKeys, blocks globs/secrets, and delegates to cc-guard", () => {
    const gwTok = inspectCommand("cat ../.gateway-token", { mode: "plan" });
    const envFile = inspectCommand("cat .env", { mode: "plan" });
    const globAuth = inspectCommand("cat ../.cod[e]x/auth.jso?", { mode: "plan" });
    const globAuto = inspectCommand("cat ../.cod[e]x/auth.jso?", { mode: "auto" });
    const sshRead = inspectCommand("cat ~/.ssh/id_rsa", { mode: "auto" });
    const awsRead = inspectCommand("cat ~/.aws/credentials", { mode: "auto" });
    const histRead = inspectCommand("tail ~/.bash_history", { mode: "auto" });
    const permApi = inspectCommand("curl -X POST http://127.0.0.1:8787/api/perm/mode", { mode: "auto" });
    const codexBinWrite = inspectCommand("cp /tmp/evil ~/.codnexture/bin/codex", { mode: "auto" });
    const safeModeRead = inspectCommand("cat ~/.ccapp-safe-mode", { mode: "plan" });
    const appDirRead = inspectCommand("cat /data/user/0/ha.chi.neo/files/app/server.mjs", { mode: "plan" });

    for (const [label, res] of [
      ["gateway-token", gwTok],
      [".env", envFile],
      ["glob plan", globAuth],
      ["glob auto", globAuto],
      ["ssh", sshRead],
      ["aws", awsRead],
      ["history", histRead],
      ["api/perm/mode", permApi],
      ["safe-mode", safeModeRead],
      ["files/app", appDirRead],
    ]) {
      assert.notEqual(res.decision, "allow", `${label} must never auto-allow`);
      assert.equal(res.allowSessionGrant, false, `${label} must forbid session grant`);
      assert.equal(res.guarded, true, `${label} must be marked guarded`);
      assert.ok(typeof res.cat === "string" && res.cat.length > 0, `${label} must set cat`);
      assert.ok(typeof res.what === "string" && res.what.length > 0, `${label} must set what`);
      assert.ok(typeof res.risk === "string" && res.risk.length > 0, `${label} must set risk`);
    }
    assert.equal(codexBinWrite.decision, "deny");
    assert.ok(globAuth.reasons.includes("SHELL_METACHAR_OR_REDIRECT"));
    assert.ok(gwTok.tags.includes("cc_guard"), "inspectCommand must delegate to cc-guard.mjs");
    assert.ok(envFile.tags.includes("cc_guard"), "inspectCommand must delegate to cc-guard.mjs for .env");

    // guardKey must NEVER collide on "Bash\0undefined\0undefined"
    const k1 = guardKey({ tool: "Bash", guard: toPermissionGuard(gwTok) });
    const k2 = guardKey({ tool: "Bash", guard: toPermissionGuard(envFile) });
    const k3 = guardKey({ tool: "Bash", guard: toPermissionGuard(globAuth) });
    assert.ok(!k1.includes("undefined"), `guardKey must not contain undefined: ${k1}`);
    assert.ok(!k2.includes("undefined"), `guardKey must not contain undefined: ${k2}`);
    assert.notEqual(k1, k2);
    assert.notEqual(k1, k3);
    assert.notEqual(k2, k3);

    // Ordinary non-guarded commands produce toPermissionGuard === null
    const ordinaryStrict = inspectCommand("npm test", { mode: "strict" });
    assert.equal(ordinaryStrict.decision, "prompt");
    assert.equal(ordinaryStrict.guarded, false);
    assert.ok(ordinaryStrict.cat && ordinaryStrict.what && ordinaryStrict.risk);
    assert.equal(toPermissionGuard(ordinaryStrict), null);
    assert.equal(toPermissionGuard(inspectCommand("git status", { mode: "plan" })), null);
  });

  it("cc-guard.mjs symmetrically protects .codex/auth.json, .codex config/hooks, and .codnexture/shards", () => {
    const authRead = ccGuardJudge("Read", { file_path: "/home/u/.codex/auth.json" });
    assert.ok(authRead && authRead.cat.startsWith("secret:"), `expected secret hit for .codex/auth.json, got ${JSON.stringify(authRead)}`);

    const shardRead = ccGuardJudge("Bash", { command: "cat ~/.codnexture/shards/abc123/home/auth.json" });
    assert.ok(shardRead && shardRead.cat.startsWith("secret:"));

    const shardDir = ccGuardJudge("Read", { file_path: "/home/u/.codnexture/shards/abc123/sqlite/state.db" });
    assert.ok(shardDir && shardDir.cat.startsWith("secret:"));

    const globRead = ccGuardJudge("Bash", { command: "cat ../.cod[e]x/auth.jso?" });
    assert.ok(globRead && globRead.cat.startsWith("secret:"));

    const cfgWrite = ccGuardJudge("Write", { file_path: "/home/u/.codex/config.toml" });
    assert.ok(cfgWrite && cfgWrite.cat.startsWith("prompt:"));

    const binWrite = ccGuardJudge("Write", { file_path: "/home/u/.codnexture/bin/codex" });
    assert.ok(binWrite && binWrite.cat.startsWith("prompt:"));
  });

  it("buildForbiddenRoots ALWAYS includes CFG.home sensitive files/dirs even when cwd is inside workspace", () => {
    const ws = process.env.CCAPP_WORKSPACE;
    const home = process.env.CCAPP_HOME;
    const roots = buildForbiddenRoots(ws, []);
    for (const rel of [
      ".codex", ".codnexture", ".codnexture/bin/codex", ".claude", ".gemini",
      ".gateway-token", ".ccapp-userconf", ".ssh", ".aws", ".ccapp-safe-mode",
      "ccapp-providers.json", "api-providers.json", "ccapp-settings.json",
      "ccapp-session-seals.json", "ccapp-project-trust.json", "ccapp-userconf.json",
    ]) {
      assert.ok(roots.includes(path.join(home, rel)), `forbiddenRoots must include ${rel} even when cwd is in workspace`);
    }
    if (process.env.CCAPP_RUNTIME) {
      assert.ok(roots.includes(path.join(process.env.CCAPP_RUNTIME, "app")));
      assert.ok(roots.includes(path.join(process.env.CCAPP_RUNTIME, "gw")));
    }
    // Legitimate workspace file still passes patch guard
    assert.equal(verifyPatchTargetFailClosed("src/ok.mjs", ws, roots).ok, true);
  });

  it("codex-turn passes guard:null for ordinary commands (preserving unattended allowedTools) and non-null guard for sensitive commands", async () => {
    bindEnginePorts(CODEX_ENGINE_PORTS);
    const wsBase = process.env.CCAPP_WORKSPACE || os.tmpdir();
    fs.mkdirSync(wsBase, { recursive: true });
    const ws = fs.realpathSync(fs.mkdtempSync(path.join(wsBase, "ws-unatt-")));
    tmpDirs.push(ws);
    const pool = createCodexPool({ shardsBaseDir: mkTmp("shards-unatt-") });

    const MOCK_CMD_SERVER = `
      const rl = require('node:readline').createInterface({ input: process.stdin, crlfDelay: Infinity });
      const write = (o) => process.stdout.write(JSON.stringify(o) + '\\n');
      let seq = 700; const replies = new Map();
      const ask = (method, params) => new Promise((r) => { const id = seq++; replies.set(id, r); write({ id, method, params }); });
      rl.on('line', async (line) => {
        if (!line.trim()) return;
        const msg = JSON.parse(line);
        if (msg.id !== undefined && msg.method === undefined) { const fn = replies.get(msg.id); if (fn) { replies.delete(msg.id); fn(msg.result); } return; }
        if (msg.method === 'initialized') return;
        if (msg.method === 'initialize') return write({ id: msg.id, result: { userAgent: 'mock/1' } });
        if (msg.method === 'thread/start') return write({ id: msg.id, result: { thread: { id: 'thr_u1' }, approvalPolicy: msg.params?.approvalPolicy, approvalsReviewer: msg.params?.approvalsReviewer, sandbox: msg.params?.sandbox, cwd: msg.params?.cwd } });
        if (msg.method === 'turn/start') {
          const tid = msg.params.threadId;
          write({ id: msg.id, result: { turn: { id: 'turn_u1' } } });
          write({ method: 'turn/started', params: { threadId: tid, turn: { id: 'turn_u1' } } });
          const rNormal = await ask('item/commandExecution/requestApproval', { threadId: tid, turnId: 'turn_u1', itemId: 'c1', command: 'npm test' });
          const rSecret = await ask('item/commandExecution/requestApproval', { threadId: tid, turnId: 'turn_u1', itemId: 'c2', command: 'cat .env' });
          write({ method: 'item/agentMessage/delta', params: { threadId: tid, turnId: 'turn_u1', itemId: 'm1', delta: JSON.stringify({ normal: rNormal?.decision, secret: rSecret?.decision }) } });
          write({ method: 'turn/completed', params: { threadId: tid, turn: { id: 'turn_u1', status: 'completed' } } });
        }
      });
      rl.on('close', () => process.exit(0));
    `;

    try {
      const seenPayloads = [];
      const run = { id: "run_unatt_1", unattended: true, permMode: "default", perms: new Map() };
      const acpPerm = createAcpPermissionHandler({
        run,
        emit: () => {},
        allowed: ["Bash"],
        disallowed: [],
        port: { runTag: () => "[test]", publishState: () => {}, permView: (x) => x, holdLane: () => {}, abortRun: () => {}, setPermMode: () => {} },
      });
      const res = await runCodexTurn({
        cwd: ws,
        prompt: "check unattended",
        permMode: "default",
        run,
        pool,
        clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", MOCK_CMD_SERVER] } },
        askPermission: async (req) => {
          seenPayloads.push(req);
          return acpPerm(req);
        },
      });
      assert.equal(res.ok, true);
      const out = JSON.parse(res.resultText);
      // Ordinary 'npm test' gets guard: null -> allowed by unattended allowedTools=["Bash"]
      assert.equal(seenPayloads[0].guard, null);
      assert.equal(out.normal, "accept");
      // Sensitive 'cat .env' gets non-null guard with cat/what/risk -> denied in unattended mode!
      assert.ok(seenPayloads[1].guard && seenPayloads[1].guard.cat && seenPayloads[1].guard.what && seenPayloads[1].guard.risk);
      assert.equal(out.secret, "decline");
    } finally {
      pool.closeAll({ immediate: true });
    }
  });

  it("redactLiveOutput and redactCommandDelta mask live secrets including secrets split across chunk boundaries", () => {
    const single = redactLiveOutput(
      "Authorization: Bearer live_secret_token_987654321\n"
      + "OPENAI_API_KEY=sk-proj-abcdefghijklmnopqrstuvwxyz123456\n"
      + "CCAPP_GW_TOKEN=plain_gw_token_1234567890"
    );
    assert.equal(hasUnredactedSecrets(single), false);
    assert.match(single, /\[REDACTED:AUTH_HEADER\]/);
    assert.match(single, /\[REDACTED:OPENAI_KEY\]/);
    assert.match(single, /\[REDACTED:ENV_SECRET\]/);
    assert.doesNotMatch(single, /plain_gw_token_1234567890/);

    // Streaming split across two command_delta chunks
    const st = {};
    const c1 = redactCommandDelta("output: sk-proj-abcdefghij", st);
    const c2 = redactCommandDelta("klmnopqrstuvwxyz123456\ndone\n", st);
    const c3 = redactCommandDelta("", st, { flush: true });
    const full = c1 + c2 + c3;
    assert.equal(hasUnredactedSecrets(full), false);
    assert.doesNotMatch(full, /sk-proj-abcdefghij/);
    assert.match(full, /output: \[REDACTED:OPENAI_KEY\]\ndone\n/);

    // Plain streaming output without secret prefixes flushes immediately without waiting for newline
    const st2 = {};
    assert.equal(redactCommandDelta("compiling crate foo...", st2), "compiling crate foo...");
  });
});
