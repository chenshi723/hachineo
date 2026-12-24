import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";

import { createCodexNetTunnel } from "../gw/codex-tunnel.mjs";
import {
  CODEX_BUILTIN_AGENTS,
  CODEX_BUILTIN_TOOLS,
  CODEX_COMMAND_META,
  CODEX_FALLBACK_MODELS,
  CODEX_PRESETS,
  applyCrossPkgToolEnv,
  parseCodexMcpFromToml,
  readCodexAuthBrief,
  writeCodexMcpToml,
} from "../gw/engine-catalog.mjs";
import { bindEnginePorts } from "../gw/engine-port.mjs";
import { CODEX_ENGINE_PORTS } from "../gw/engine-codex-adapter.mjs";
import { prepareRun } from "../gw/run-prepare.mjs";
import { RUNS } from "../gw/runs.mjs";
import { loginTermCommand } from "../gw/terminal.mjs";

function sendRawConnect(port, lines) {
  return new Promise((resolve, reject) => {
    const sock = net.connect({ host: "127.0.0.1", port });
    let buf = "";
    sock.setTimeout(5000);
    sock.on("connect", () => sock.write(lines.join("\r\n") + "\r\n\r\n"));
    sock.on("data", (d) => {
      buf += d.toString("utf8");
      if (buf.includes("\r\n\r\n")) {
        sock.destroy();
        resolve(buf.split("\r\n")[0]);
      }
    });
    sock.on("timeout", () => { sock.destroy(); reject(new Error("connect timeout")); });
    sock.on("error", reject);
  });
}

test("codex-tunnel: 未鉴权与错密码返回 407，私网/回环 SSRF 返回 403，合法鉴权隧道可收发数据", async () => {
  const tunnel = await createCodexNetTunnel({ allowLoopback: false });
  try {
    const noAuth = await sendRawConnect(tunnel.port, ["CONNECT auth.openai.com:443 HTTP/1.1", "Host: auth.openai.com:443"]);
    assert.match(noAuth, /^HTTP\/1\.1 407\b/);

    const badCred = Buffer.from("codex:wrong-password-value").toString("base64");
    const badAuth = await sendRawConnect(tunnel.port, [
      "CONNECT auth.openai.com:443 HTTP/1.1",
      "Host: auth.openai.com:443",
      `Proxy-Authorization: Basic ${badCred}`,
    ]);
    assert.match(badAuth, /^HTTP\/1\.1 407\b/);

    const okCred = Buffer.from(`codex:${tunnel.token}`).toString("base64");
    const ssrfLoopback = await sendRawConnect(tunnel.port, [
      "CONNECT 127.0.0.1:443 HTTP/1.1",
      "Host: 127.0.0.1:443",
      `Proxy-Authorization: Basic ${okCred}`,
    ]);
    assert.match(ssrfLoopback, /^HTTP\/1\.1 403\b/);

    const ssrfPriv = await sendRawConnect(tunnel.port, [
      "CONNECT 169.254.169.254:443 HTTP/1.1",
      "Host: 169.254.169.254:443",
      `Proxy-Authorization: Basic ${okCred}`,
    ]);
    assert.match(ssrfPriv, /^HTTP\/1\.1 403\b/);

    const badPort = await sendRawConnect(tunnel.port, [
      "CONNECT example.com:22 HTTP/1.1",
      "Host: example.com:22",
      `Proxy-Authorization: Basic ${okCred}`,
    ]);
    assert.match(badPort, /^HTTP\/1\.1 403\b/);
  } finally {
    await tunnel.close();
  }

  // 验证合法鉴权 + 允许回环测试目标时可透传 TCP 数据
  const echoSrv = net.createServer((s) => s.on("data", (d) => s.write(d)));
  await new Promise((r) => echoSrv.listen(0, "127.0.0.1", r));
  const echoPort = echoSrv.address().port;
  const localTunnel = await createCodexNetTunnel({ allowLoopback: true, allowPlainHttpPorts: true });
  try {
    const okCred = Buffer.from(`codex:${localTunnel.token}`).toString("base64");
    const echoed = await new Promise((resolve, reject) => {
      const sock = net.connect({ host: "127.0.0.1", port: localTunnel.port });
      let headerDone = false;
      let acc = "";
      sock.setTimeout(5000);
      sock.on("connect", () => {
        sock.write(
          `CONNECT 127.0.0.1:${echoPort} HTTP/1.1\r\nHost: 127.0.0.1:${echoPort}\r\nProxy-Authorization: Basic ${okCred}\r\n\r\n`
        );
      });
      sock.on("data", (d) => {
        acc += d.toString("utf8");
        if (!headerDone && acc.includes("\r\n\r\n")) {
          headerDone = true;
          const [hdr, rest] = acc.split("\r\n\r\n");
          assert.match(hdr, /^HTTP\/1\.1 200\b/);
          acc = rest || "";
          sock.write("ping-codex-tunnel");
        } else if (headerDone && acc.includes("ping-codex-tunnel")) {
          sock.destroy();
          resolve(acc);
        }
      });
      sock.on("timeout", () => { sock.destroy(); reject(new Error("echo timeout")); });
      sock.on("error", reject);
    });
    assert.equal(echoed, "ping-codex-tunnel");
  } finally {
    await localTunnel.close();
    await new Promise((r) => echoSrv.close(r));
  }
});

test("engine-catalog: Codex 静态目录零 Gemini/AGY 泄漏 + 跨包环境补齐 + TOML MCP 往返", () => {
  assert.ok(CODEX_FALLBACK_MODELS.length >= 5);
  assert.ok(!CODEX_FALLBACK_MODELS.some((m) => /gemini|claude/i.test(m.id)));
  assert.ok(Object.keys(CODEX_PRESETS).every((k) => k.startsWith("codex-")));
  assert.equal(CODEX_PRESETS["codex-chatgpt"].explicit, true);
  for (const banned of ["goal", "boost", "teamwork", "grill-me"]) {
    assert.equal(Object.hasOwn(CODEX_COMMAND_META, banned), false);
  }
  assert.match(CODEX_COMMAND_META.login.desc, /ChatGPT|Codex/);
  assert.ok(CODEX_BUILTIN_TOOLS.includes("apply_patch"));
  assert.ok(CODEX_BUILTIN_AGENTS.includes("explorer"));

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-catalog-test-"));
  try {
    const fakeUsr = path.join(tmpRoot, "ha.chi.codnexture", "files", "usr");
    fs.mkdirSync(path.join(fakeUsr, "lib"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "etc", "tls"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "libexec", "git-core"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "share", "git-core", "templates"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "share", "terminfo"), { recursive: true });
    fs.writeFileSync(path.join(fakeUsr, "etc", "tls", "cert.pem"), "CA\n");
    fs.writeFileSync(path.join(fakeUsr, "etc", "tls", "openssl.cnf"), "SSL\n");

    const env = {};
    applyCrossPkgToolEnv(env, fakeUsr);
    assert.equal(env.LD_LIBRARY_PATH, undefined, "可等长重定位跨包（ha.chi.codnexture）不注入全局 LD_LIBRARY_PATH");
    assert.equal(env.GIT_CONFIG_NOSYSTEM, "1");
    assert.equal(env.TERMUX__PREFIX, fakeUsr);
    assert.equal(env.TERMUX__ROOTFS, path.dirname(fakeUsr));
    assert.equal(env.SSL_CERT_FILE, path.join(fakeUsr, "etc", "tls", "cert.pem"));
    assert.equal(env.CURL_CA_BUNDLE, path.join(fakeUsr, "etc", "tls", "cert.pem"));
    assert.equal(env.GIT_EXEC_PATH, path.join(fakeUsr, "libexec", "git-core"));
    assert.equal(env.TERMINFO, path.join(fakeUsr, "share", "terminfo"));

    const longUsr = path.join(tmpRoot, "com.example.very.long.pkg", "files", "usr");
    fs.mkdirSync(path.join(longUsr, "lib"), { recursive: true });
    const longEnv = {};
    applyCrossPkgToolEnv(longEnv, longUsr);
    assert.equal(longEnv.LD_LIBRARY_PATH, path.join(longUsr, "lib"), "超长不可等长重定位跨包保留 LD_LIBRARY_PATH 兜底");

    const home = path.join(tmpRoot, "home");
    const codexHome = path.join(home, ".codex");
    fs.mkdirSync(codexHome, { recursive: true });
    const prevCodexHome = process.env.CODEX_HOME;
    process.env.CODEX_HOME = codexHome;
    try {
      assert.equal(readCodexAuthBrief(home).loggedIn, false);
      fs.writeFileSync(path.join(codexHome, "auth.json"), JSON.stringify({ tokens: { access_token: "tok" }, email: "a@b.com" }));
      const brief = readCodexAuthBrief(home);
      assert.equal(brief.loggedIn, true);
      assert.equal(brief.authMethod, "chatgpt");
      assert.equal(brief.email, "a@b.com");

      assert.equal(writeCodexMcpToml(home, "add", { name: "demo", transport: "stdio", parts: ["node", "srv.js"] }).ok, true);
      const parsed = parseCodexMcpFromToml(fs.readFileSync(path.join(codexHome, "config.toml"), "utf8"));
      assert.equal(parsed.length, 1);
      assert.equal(parsed[0].name, "demo");
      assert.equal(parsed[0].command, "node");

      assert.equal(writeCodexMcpToml(home, "remove", { name: "demo" }).ok, true);
      const afterRemove = parseCodexMcpFromToml(fs.readFileSync(path.join(codexHome, "config.toml"), "utf8"));
      assert.equal(afterRemove.length, 0);
    } finally {
      if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
      else process.env.CODEX_HOME = prevCodexHome;
    }
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test("terminal.loginTermCommand: Codex 模式执行 codex login，AGY 模式保持 SSH_CONNECTION=1 agy", () => {
  const cxOk = loginTermCommand("chatgpt", true, true);
  assert.equal(cxOk.cmd, "codex login\r");
  assert.match(cxOk.hint, /codex login/);

  const cxMiss = loginTermCommand("chatgpt", false, true);
  assert.equal(cxMiss.cmd, null);
  assert.match(cxMiss.hint, /Codex CLI/);

  const agyOk = loginTermCommand("personal", true, false);
  assert.equal(agyOk.cmd, "SSH_CONNECTION=1 agy\r");
});

test("run-prepare: Codex 引擎下跳过 AGY claudeSeal 与 sealStillValid，绝不误报签名清单不符", async () => {
  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-prep-test-"));
  const fakeBin = path.join(tmpRoot, "codex");
  fs.writeFileSync(fakeBin, "elf-placeholder");
  let sealCalled = false;
  let stillValidCalled = false;
  let codexSealCalled = false;
  let codexStillValidCalled = false;
  try {
    const run = { id: "r-codex-1", text: "hello codex", sessionId: null, aborted: false, ended: false };
    RUNS.set(run.id, run);
    const emitted = [];
    const res = await prepareRun({
      item: { message: "hello codex" },
      run,
      sid0: null,
      pdef0: {},
      P: { id: "codex-chatgpt", label: "ChatGPT", login: true, nativeModels: true },
      KEY: "",
      emit: (e) => emitted.push(e),
      sfile: () => null,
      cwdOfItem: () => tmpRoot,
      projectDefaultsForCwd: () => ({}),
      issuePrivToken: () => "",
      acpAutoCompactLine: () => 0,
      port: {
        runTag: () => "[r-codex-1]",
        ensureUcHook: () => {},
        publishState: () => {},
        saveRunMark: () => {},
        clearInterrupted: () => {},
      },
      deps: {
        cliBin: fakeBin,
        existsSync: () => true,
        claudeSeal: async () => { sealCalled = true; return { ok: false, why: "should not run" }; },
        sealStillValid: () => { stillValidCalled = true; return false; },
        codexSeal: async () => { codexSealCalled = true; return { ok: true }; },
        codexSealStillValid: () => { codexStillValidCalled = true; return true; },
        ucPending: () => null,
        leftoverProcs: () => [],
        ucBeforeRun: () => [],
        projectPending: () => null,
        checkSession: () => ({ state: "ok" }),
        prepareAcpTurnInput: async (m) => ({
          displayMsg: m, acpPrompt: m, isSlashCmd: false, hasIntegNote: false,
          images: [], media: [], back: null,
        }),
      },
    });
    assert.equal(sealCalled, false, "claudeSeal must NOT run in Codex mode");
    assert.equal(stillValidCalled, false, "sealStillValid must NOT run in Codex mode");
    assert.equal(codexSealCalled, true, "codexSeal MUST run in Codex mode");
    assert.equal(codexStillValidCalled, true, "codexSealStillValid MUST run in Codex mode");
    assert.equal(res.status, "ready");
    assert.equal(res.data.cliBin, fakeBin);
    assert.ok(!emitted.some((e) => e.type === "error"));
  } finally {
    RUNS.delete("r-codex-1");
    bindEnginePorts(null);
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test("engine-catalog: [mcp_servers.serper.env] 正确归属 serper 子表、支持引号带点名与跨包工具 6 变量补齐", () => {
  const sampleToml = [
    "[mcp_servers.serper]",
    'command = "npx"',
    'args = ["-y", "serper-search-scrape-mcp-server"]',
    "",
    "[mcp_servers.serper.env]",
    'SERPER_API_KEY = "sk-test-serper"',
    "",
    '[mcp_servers."foo.bar"]',
    'url = "https://mcp.foo.bar/sse"',
    '[mcp_servers."foo.bar".headers]',
    'X-Token = "abc"',
  ].join("\n");
  const parsed = parseCodexMcpFromToml(sampleToml);
  assert.equal(parsed.length, 2);
  const serper = parsed.find((x) => x.name === "serper");
  assert.ok(serper, "serper must exist");
  assert.equal(parsed.some((x) => x.name === "serper.env"), false, "serper.env ghost entry must NOT exist");
  assert.equal(serper.command, "npx");
  assert.deepEqual(serper.env, { SERPER_API_KEY: "sk-test-serper" });
  const dotted = parsed.find((x) => x.name === "foo.bar");
  assert.ok(dotted, 'quoted "foo.bar" server must still parse');
  assert.equal(dotted.url, "https://mcp.foo.bar/sse");
  assert.deepEqual(dotted.headers, { "X-Token": "abc" });

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-mcp-env-test-"));
  const prevCodexHome = process.env.CODEX_HOME;
  const prevOssl = process.env.CCAPP_CHILD_OPENSSL_MODULES;
  try {
    // 验证 disable / remove 能干净处理带 .env 子表的配置
    const home = path.join(tmpRoot, "home");
    const codexHome = path.join(home, ".codex");
    fs.mkdirSync(codexHome, { recursive: true });
    process.env.CODEX_HOME = codexHome;
    fs.writeFileSync(path.join(codexHome, "config.toml"), sampleToml + "\n");
    assert.equal(writeCodexMcpToml(home, "disable", { name: "serper" }).ok, true);
    const afterDisable = parseCodexMcpFromToml(fs.readFileSync(path.join(codexHome, "config.toml"), "utf8"));
    const disabledSerper = afterDisable.find((x) => x.name === "serper");
    assert.equal(disabledSerper?.enabled, false);
    assert.equal(disabledSerper?.status, "disabled");
    assert.equal(afterDisable.some((x) => x.name === "serper.env"), false);

    assert.equal(writeCodexMcpToml(home, "remove", { name: "serper" }).ok, true);
    const afterRemove = parseCodexMcpFromToml(fs.readFileSync(path.join(codexHome, "config.toml"), "utf8"));
    assert.equal(afterRemove.some((x) => x.name === "serper" || x.name === "serper.env"), false);
    assert.equal(afterRemove.length, 1);

    // Layer 2 跨包环境 6 项变量补齐验证
    const fakeUsr = path.join(tmpRoot, "ha.chi.codnexture", "files", "usr");
    fs.mkdirSync(path.join(fakeUsr, "etc", "tls", "certs"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "share", "misc"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "share", "awk"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "lib", "gawk"), { recursive: true });
    fs.mkdirSync(path.join(fakeUsr, "lib", "ossl-modules"), { recursive: true });
    fs.writeFileSync(path.join(fakeUsr, "share", "misc", "magic.mgc"), "MAGIC");

    delete process.env.CCAPP_CHILD_OPENSSL_MODULES;
    const env1 = {};
    applyCrossPkgToolEnv(env1, fakeUsr);
    assert.equal(env1.MAGIC, path.join(fakeUsr, "share", "misc", "magic.mgc"));
    assert.equal(env1.AWKPATH, path.join(fakeUsr, "share", "awk"));
    assert.equal(env1.AWKLIBPATH, path.join(fakeUsr, "lib", "gawk"));
    assert.equal(env1.OPENSSL_MODULES, path.join(fakeUsr, "lib", "ossl-modules"));
    assert.equal(env1.SSL_CERT_DIR, path.join(fakeUsr, "etc", "tls", "certs"));
    assert.equal(env1.npm_config_nodedir, fakeUsr);

    const customOssl = path.join(tmpRoot, "custom-ossl");
    fs.mkdirSync(customOssl, { recursive: true });
    process.env.CCAPP_CHILD_OPENSSL_MODULES = customOssl;
    const env2 = {};
    applyCrossPkgToolEnv(env2, fakeUsr);
    assert.equal(env2.OPENSSL_MODULES, customOssl);
  } finally {
    if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
    else process.env.CODEX_HOME = prevCodexHome;
    if (prevOssl === undefined) delete process.env.CCAPP_CHILD_OPENSSL_MODULES;
    else process.env.CCAPP_CHILD_OPENSSL_MODULES = prevOssl;
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test("claude.ensureShell: 冒号分隔的 CCAPP_BIONIC_PRELOAD 按段校验存在性并保留 LD_PRELOAD", () => {
  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "claude-preload-test-"));
  const claudeModUrl = new URL("../gw/claude.mjs", import.meta.url).href;
  try {
    const home = path.join(tmpRoot, "home");
    const work = path.join(tmpRoot, "work");
    const prefix = path.join(tmpRoot, "usr");
    fs.mkdirSync(home, { recursive: true });
    fs.mkdirSync(work, { recursive: true });
    fs.mkdirSync(path.join(prefix, "lib"), { recursive: true });
    const so1 = path.join(prefix, "lib", "libccexecshimb.so");
    const so2 = path.join(prefix, "lib", "libtermux-exec-linker-ld-preload.so");
    fs.writeFileSync(so1, "elf1");
    fs.writeFileSync(so2, "elf2");

    const runEnsure = (preloadVal) => execFileSync(
      process.execPath,
      ["--input-type=module", "-e", `import fs from "node:fs"; import { ensureShell } from ${JSON.stringify(claudeModUrl)}; console.log(fs.readFileSync(ensureShell(), "utf8"));`],
      {
        encoding: "utf8",
        env: {
          ...process.env,
          CCAPP_TEST: "1",
          CCAPP_HOME: home,
          CCAPP_WORKSPACE: work,
          PREFIX: prefix,
          CCAPP_BIONIC_PRELOAD: preloadVal,
        },
      },
    );

    const okBody = runEnsure(`${so1}:${so2}`);
    assert.ok(okBody.includes(`export LD_PRELOAD="${so1}:${so2}"`), `expected LD_PRELOAD in shell wrapper:\n${okBody}`);

    const badBody = runEnsure(`${so1}:${path.join(prefix, "lib", "missing.so")}`);
    assert.equal(badBody.includes("LD_PRELOAD"), false, `must omit LD_PRELOAD when any segment is missing:\n${badBody}`);
  } finally {
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});

test("Audit3 P0-4 & P2-6: 统一 TOML 解析/写回支持行尾注释、多行数组、扩展字段、全子表清理与含方括号表头保护", () => {
  const sample = [
    '[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[1]"]',
    'trust_level = "trusted"',
    "",
    "[mcp_servers.rich]",
    'command = "npx" # stdio runner',
    "args = [",
    '  "-y", # auto-yes',
    '  "serper-mcp",',
    "] # trailing comment",
    "enabled = false # disabled by user",
    "startup_timeout_sec = 45 # secs",
    "tool_timeout_sec = 120",
    'env_vars = ["HOME", "PATH"]',
    'disabled_tools = ["drop_db"]',
    "",
    "[mcp_servers.rich.env]",
    'API_KEY = "k1" # secret',
    "",
    "[mcp_servers.rich.env_http_headers]",
    'X-Custom = "ENV_VAL"',
    "",
    "[mcp_servers.rich.oauth]",
    'client_id = "cid"',
    'scopes = ["read"]',
    "",
    "[mcp_servers.rich.tools.search]",
    'approval_mode = "prompt"',
    "",
    '[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[2]"]',
    'trust_level = "untrusted"',
  ].join("\n");

  const parsed = parseCodexMcpFromToml(sample);
  assert.equal(parsed.length, 1);
  const rich = parsed[0];
  assert.equal(rich.name, "rich");
  assert.equal(rich.command, "npx");
  assert.deepEqual(rich.args, ["-y", "serper-mcp"]);
  assert.equal(rich.enabled, false);
  assert.equal(rich.status, "disabled");
  assert.equal(rich.startupTimeoutSec, 45);
  assert.equal(rich.toolTimeoutSec, 120);
  assert.deepEqual(rich.envVars, ["HOME", "PATH"]);
  assert.deepEqual(rich.disabledTools, ["drop_db"]);
  assert.deepEqual(rich.env, { API_KEY: "k1" });
  assert.deepEqual(rich.envHttpHeaders, { "X-Custom": "ENV_VAL" });
  assert.deepEqual(rich.oauth, { client_id: "cid", scopes: ["read"] });

  const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "codex-toml-unified-"));
  const prevCodexHome = process.env.CODEX_HOME;
  try {
    const home = path.join(tmpRoot, "home");
    const codexHome = path.join(home, ".codex");
    fs.mkdirSync(codexHome, { recursive: true });
    process.env.CODEX_HOME = codexHome;
    const cfgFile = path.join(codexHome, "config.toml");
    fs.writeFileSync(cfgFile, sample + "\n");

    // remove MUST delete ALL subtables (env, env_http_headers, oauth, tools.search) AND preserve [projects.".../app[2]"]
    assert.equal(writeCodexMcpToml(home, "remove", { name: "rich" }).ok, true);
    const afterRemove = fs.readFileSync(cfgFile, "utf8");
    assert.doesNotMatch(afterRemove, /mcp_servers\.rich/);
    assert.ok(afterRemove.includes('[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[1]"]'));
    assert.ok(afterRemove.includes('[projects."/data/user/0/ha.chi.neo/files/home/workspace/app[2]"]'));

    // Empty entry (!url && !command) MUST be rejected
    assert.equal(writeCodexMcpToml(home, "add", { name: "empty_one" }).ok, false);

    // Mutually exclusive transport: HTTP entry MUST NOT emit command/env
    assert.equal(writeCodexMcpToml(home, "add", {
      name: "remote_one",
      transport: "http",
      url: "https://mcp.example/sse",
      command: "ignored-cmd",
      env: { NOPE: "1" },
      headers: { "X-Key": "v" },
      envHttpHeaders: { Authorization: "TOK_ENV" },
    }).ok, true);
    const afterAdd = fs.readFileSync(cfgFile, "utf8");
    assert.match(afterAdd, /url = "https:\/\/mcp\.example\/sse"/);
    assert.doesNotMatch(afterAdd, /ignored-cmd/);
    assert.doesNotMatch(afterAdd, /\[mcp_servers\.remote_one\.env\]/);
    assert.match(afterAdd, /\[mcp_servers\.remote_one\.http_headers\]\nX-Key = "v"/);
    assert.match(afterAdd, /\[mcp_servers\.remote_one\.env_http_headers\]\nAuthorization = "TOK_ENV"/);
  } finally {
    if (prevCodexHome === undefined) delete process.env.CODEX_HOME;
    else process.env.CODEX_HOME = prevCodexHome;
    fs.rmSync(tmpRoot, { recursive: true, force: true });
  }
});
