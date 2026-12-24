// D-03 / P2-01：开发端更新项标 Antigravity CLI (agy)，不得从 downloads.claude.ai 下 Claude Code；
// POST /api/app/upd_apply 必须严格按当前活跃引擎校验 item（禁止跨引擎误调安装器），
// 适配器内部也做纵深 item 校验，且定期补核异常不得卡死 rechecking 或泄漏未捕获拒绝。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");

function makeDevsideEnv(home, ws, extra = {}) {
  const env = Object.fromEntries(
    Object.entries(process.env).filter(([k]) => !/^(CCAPP_|CLAUDE_CODE_|ANTHROPIC_|CODEX_|APP_ENGINE$)/.test(k)),
  );
  return Object.assign(env, { CCAPP_TEST: "1", CCAPP_HOME: home, HOME: home, CCAPP_WORKSPACE: ws }, extra);
}

function runSubprocessProbe(probe, env) {
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ["--input-type=module", "-e", probe], { env, timeout: 60000 });
    let stdout = "", stderr = "";
    child.stdout.on("data", (d) => { stdout += d; });
    child.stderr.on("data", (d) => { stderr += d; });
    child.on("error", reject);
    child.on("close", (code) => resolve({ code, stdout, stderr }));
  });
}

test("D-03 devside / agy-ext-ops / devside-versions 零 downloads.claude.ai 残留且清单基址指向官方 Antigravity 源", async () => {
  const devsideSrc = fs.readFileSync(path.join(ROOT, "gateway", "gw", "devside.mjs"), "utf8");
  const agyOpsSrc = fs.readFileSync(path.join(ROOT, "gateway", "gw", "agy-ext-ops.mjs"), "utf8");
  const versionsSrc = fs.readFileSync(path.join(ROOT, "gateway", "gw", "devside-versions.mjs"), "utf8");
  for (const [name, src] of [
    ["devside.mjs", devsideSrc],
    ["agy-ext-ops.mjs", agyOpsSrc],
    ["devside-versions.mjs", versionsSrc],
  ]) {
    assert.doesNotMatch(src, /downloads\.claude\.ai/, `${name} 不得包含 downloads.claude.ai`);
  }
  assert.doesNotMatch(devsideSrc, /CC_BASE/);
  assert.doesNotMatch(devsideSrc, /name:\s*"Claude Code"/);
  assert.match(devsideSrc, /id:\s*"agy"/);

  const { resolveAgyManifestBase } = await import("../gw/devside.mjs");
  const defaultBase = resolveAgyManifestBase("");
  assert.match(defaultBase, /^https:\/\/antigravity-cli-auto-updater-[a-z0-9-]+\.us-central1\.run\.app\/manifests$/);
  assert.equal(resolveAgyManifestBase("https://antigravity.google/cli/manifests/"), "https://antigravity.google/cli/manifests");
  assert.equal(resolveAgyManifestBase("https://downloads.claude.ai/manifests"), defaultBase);
  assert.equal(resolveAgyManifestBase("https://evil.example.invalid/manifests"), defaultBase);
});

test("D-03 开发端 /api/app/upd_status 返回 agy 更新项", async (t) => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "fix-d-devside-home-"));
  const ws = fs.mkdtempSync(path.join(os.tmpdir(), "fix-d-devside-ws-"));
  t.after(() => { fs.rmSync(home, { recursive: true, force: true }); fs.rmSync(ws, { recursive: true, force: true }); });
  const probe = `
    const http = await import("node:http");
    const { bindAgyEnginePorts } = await import(${JSON.stringify(path.join(ROOT, "gateway", "gw", "engine-agy-adapter.mjs"))});
    bindAgyEnginePorts();
    const { routeDevside } = await import(${JSON.stringify(path.join(ROOT, "gateway", "gw", "devside.mjs"))});
    const { NEXT } = await import(${JSON.stringify(path.join(ROOT, "gateway", "gw", "http.mjs"))});
    const srv = http.createServer(async (req, res) => {
      const u = new URL(req.url, "http://x");
      if ((await routeDevside(req, res, u, u.pathname)) !== NEXT) return;
      res.writeHead(404).end();
    });
    await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
    const r = await fetch("http://127.0.0.1:" + srv.address().port + "/api/app/upd_status");
    console.log("STATUS:" + r.status);
    console.log("BODY:" + JSON.stringify(await r.json()));
    process.exit(0);
  `;
  const r = await runSubprocessProbe(probe, makeDevsideEnv(home, ws));
  const out = r.stdout + "\n" + r.stderr;
  const bodyLine = r.stdout.split("\n").find((l) => l.startsWith("BODY:"));
  assert.ok(bodyLine, "子进程没返回 upd_status：\n" + out);
  const body = JSON.parse(bodyLine.slice(5));
  assert.equal(body.ok, true, JSON.stringify(body));
  assert.ok(Array.isArray(body.items) && body.items.length, JSON.stringify(body));
  const item = body.items[0];
  assert.equal(item.id, "agy", "更新项 id 应为 agy，实际: " + JSON.stringify(item));
  assert.match(item.name || "", /Antigravity/, "更新项名字应含 Antigravity，实际: " + JSON.stringify(item));
});

test("P2-01 真实 POST /api/app/upd_apply：AGY 与 Codex 双引擎严格拦截跨引擎 item 且仅分发给当前引擎安装器", async (t) => {
  const runApplyScenario = async (engine) => {
    const home = fs.mkdtempSync(path.join(os.tmpdir(), `fix-d-apply-${engine}-home-`));
    const ws = fs.mkdtempSync(path.join(os.tmpdir(), `fix-d-apply-${engine}-ws-`));
    t.after(() => { fs.rmSync(home, { recursive: true, force: true }); fs.rmSync(ws, { recursive: true, force: true }); });
    fs.writeFileSync(path.join(home, "ccapp-update.json"), JSON.stringify({
      auto: true,
      channel: "stable",
      agy: {
        id: "agy",
        name: "Antigravity CLI (agy)",
        current: engine === "codex" ? "0.177.0" : "1.0.0",
        latest: engine === "codex" ? "0.178.0" : "1.2.3",
        latestCh: "stable",
        state: "available",
        message: "",
      },
    }));
    const adapterPath = path.join(ROOT, "gateway", "gw", engine === "codex" ? "engine-codex-adapter.mjs" : "engine-agy-adapter.mjs");
    const portsExport = engine === "codex" ? "CODEX_ENGINE_PORTS" : "AGY_ENGINE_PORTS";
    const probe = `
      const http = await import("node:http");
      const { bindEnginePorts } = await import(${JSON.stringify(path.join(ROOT, "gateway", "gw", "engine-port.mjs"))});
      const adapterMod = await import(${JSON.stringify(adapterPath)});
      const basePorts = adapterMod[${JSON.stringify(portsExport)}];
      const installCalls = [];
      let resolveInstall;
      const installPromise = new Promise((r) => { resolveInstall = r; });
      const wrappedPorts = {
        ...basePorts,
        housekeep: {
          ...basePorts.housekeep,
          installCliUpdate: async (args) => {
            installCalls.push(args);
            const res = { ok: true, version: args.want, out: "mock installed " + args.item };
            resolveInstall(args);
            return res;
          },
        },
      };
      bindEnginePorts(wrappedPorts);
      const { routeDevside } = await import(${JSON.stringify(path.join(ROOT, "gateway", "gw", "devside.mjs"))});
      const { NEXT } = await import(${JSON.stringify(path.join(ROOT, "gateway", "gw", "http.mjs"))});
      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://x");
        if ((await routeDevside(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + srv.address().port;
      const post = async (payload) => {
        const res = await fetch(base + "/api/app/upd_apply", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(payload),
        });
        return { status: res.status, body: await res.json() };
      };
      const engine = ${JSON.stringify(engine)};
      const rejected = {};
      if (engine === "agy") {
        rejected.codex = await post({ item: "codex", version: "0.178.0" });
        rejected.other = await post({ item: "other", version: "1.2.3" });
      } else {
        rejected.agy = await post({ item: "agy", version: "1.2.3" });
        rejected.claude = await post({ item: "claude", version: "1.2.3" });
        rejected.other = await post({ item: "other", version: "0.178.0" });
      }
      const callsBeforeAccept = installCalls.length;
      const accepted = engine === "agy"
        ? await post({ item: "agy", version: "1.2.3" })
        : await post({ item: "codex", version: "0.178.0" });
      await installPromise;
      let statusBody = null;
      for (let i = 0; i < 40; i++) {
        statusBody = await (await fetch(base + "/api/app/upd_status")).json();
        if (statusBody?.items?.[0]?.state !== "installing") break;
        await new Promise((r) => setTimeout(r, 20));
      }
      console.log("RESULT:" + JSON.stringify({ rejected, callsBeforeAccept, accepted, installCalls, statusBody }));
      process.exit(0);
    `;
    const r = await runSubprocessProbe(probe, makeDevsideEnv(home, ws, { APP_ENGINE: engine }));
    assert.equal(r.code, 0, `subprocess ${engine} exited ${r.code}:\n${r.stdout}\n${r.stderr}`);
    const line = r.stdout.split("\n").find((l) => l.startsWith("RESULT:"));
    assert.ok(line, `missing RESULT line:\n${r.stdout}\n${r.stderr}`);
    return JSON.parse(line.slice(7));
  };

  // 1) AGY 引擎：codex 被拒 400 + ok:false 且永不调安装器；agy 正常派发到 AGY 安装器
  const agyRes = await runApplyScenario("agy");
  assert.equal(agyRes.rejected.codex.status, 400, JSON.stringify(agyRes.rejected.codex));
  assert.equal(agyRes.rejected.codex.body.ok, false);
  assert.equal(agyRes.rejected.codex.body.error, "engine_mismatch");
  assert.equal(agyRes.rejected.other.status, 400);
  assert.equal(agyRes.rejected.other.body.ok, false);
  assert.equal(agyRes.callsBeforeAccept, 0, "AGY 引擎拦截跨引擎 item 时绝不能调用安装器");
  assert.equal(agyRes.accepted.status, 200, JSON.stringify(agyRes.accepted));
  assert.equal(agyRes.accepted.body.ok, true);
  assert.match(agyRes.accepted.body.message || "", /Antigravity/);
  assert.equal(agyRes.installCalls.length, 1);
  assert.equal(agyRes.installCalls[0].item, "agy");
  assert.equal(agyRes.installCalls[0].want, "1.2.3");
  assert.equal(agyRes.statusBody.items[0].state, "uptodate");
  assert.equal(agyRes.statusBody.items[0].current, "1.2.3");

  // 2) Codex 引擎：agy / claude 均被拒 400 + ok:false 且永不调安装器；codex 正常派发到 Codex 安装器
  const codexRes = await runApplyScenario("codex");
  assert.equal(codexRes.rejected.agy.status, 400, JSON.stringify(codexRes.rejected.agy));
  assert.equal(codexRes.rejected.agy.body.ok, false);
  assert.equal(codexRes.rejected.agy.body.error, "engine_mismatch");
  assert.equal(codexRes.rejected.claude.status, 400, JSON.stringify(codexRes.rejected.claude));
  assert.equal(codexRes.rejected.claude.body.ok, false);
  assert.equal(codexRes.rejected.claude.body.error, "engine_mismatch");
  assert.equal(codexRes.rejected.other.status, 400);
  assert.equal(codexRes.rejected.other.body.ok, false);
  assert.equal(codexRes.callsBeforeAccept, 0, "Codex 引擎拦截跨引擎 item 时绝不能调用安装器");
  assert.equal(codexRes.accepted.status, 200, JSON.stringify(codexRes.accepted));
  assert.equal(codexRes.accepted.body.ok, true);
  assert.match(codexRes.accepted.body.message || "", /Codex/);
  assert.equal(codexRes.installCalls.length, 1);
  assert.equal(codexRes.installCalls[0].item, "codex");
  assert.equal(codexRes.installCalls[0].want, "0.178.0");
  assert.equal(codexRes.statusBody.items[0].state, "uptodate");
  assert.equal(codexRes.statusBody.items[0].current, "0.178.0");
});

test("P2-01 纵深防线：agyInstallCliUpdate / codexInstallCliUpdate 直接拒绝跨引擎 item，且 recheck 异常不卡死", async (t) => {
  const { agyInstallCliUpdate } = await import("../gw/agy-ext-ops.mjs");
  const { codexInstallCliUpdate } = await import("../gw/codex-ext-ops.mjs");
  const { _devsideForTest } = await import("../gw/devside.mjs");
  const { bindEnginePorts, isEnginePortsBound } = await import("../gw/engine-port.mjs");
  const { AGY_ENGINE_PORTS } = await import("../gw/engine-agy-adapter.mjs");

  await assert.rejects(
    () => agyInstallCliUpdate({ want: "0.178.0", item: "codex" }),
    (e) => e?.code === "ENGINE_MISMATCH" && /codex/i.test(e?.message || ""),
  );
  await assert.rejects(
    () => codexInstallCliUpdate({ want: "1.2.3", item: "agy" }),
    (e) => e?.code === "ENGINE_MISMATCH" && /agy/i.test(e?.message || ""),
  );
  await assert.rejects(
    () => codexInstallCliUpdate({ want: "1.2.3", item: "claude" }),
    (e) => e?.code === "ENGINE_MISMATCH" && /claude/i.test(e?.message || ""),
  );

  // recheckCliIntegrity 同步抛错与异步拒绝都必须被兜住且复位 rechecking，避免永久卡死
  const wasBound = isEnginePortsBound();
  if (wasBound) bindEnginePorts(null);
  let calls = 0;
  bindEnginePorts({
    ...AGY_ENGINE_PORTS,
    housekeep: {
      ...AGY_ENGINE_PORTS.housekeep,
      recheckCliIntegrity: () => {
        calls++;
        if (calls === 1) throw new Error("sync recheck boom");
        if (calls === 2) return Promise.reject(new Error("async recheck boom"));
        return Promise.resolve({ ok: true });
      },
    },
  });
  t.after(() => {
    bindEnginePorts(null);
    if (wasBound) bindEnginePorts(AGY_ENGINE_PORTS);
  });

  await assert.doesNotReject(() => _devsideForTest.runCliIntegrityRecheck());
  await assert.doesNotReject(() => _devsideForTest.runCliIntegrityRecheck());
  const third = await _devsideForTest.runCliIntegrityRecheck();
  assert.deepEqual(third, { ok: true });
  assert.equal(calls, 3, "同步异常与异步拒绝后 rechecking 必须复位，后续补核可继续执行");
});

test("Coherence P2-5: devside codexSealReport 规范化 rust-v/v 前缀且 claudeVersions 经 fetchCodexManifest Ed25519 验签与兜底", async (t) => {
  const crypto = await import("node:crypto");
  const http = await import("node:http");
  const { _devsideForTest } = await import("../gw/devside.mjs");
  const { canonicalManifestPayload } = await import("../gw/install-codex.mjs");
  const { bindEnginePorts, isEnginePortsBound } = await import("../gw/engine-port.mjs");
  const { bindCodexEnginePorts } = await import("../gw/engine-codex-adapter.mjs");

  // 1) codexSealReport 不得输出 "vrust-v..."
  assert.equal(_devsideForTest.codexSealReport({ ok: true, version: "rust-v0.178.0" }).detail, "v0.178.0");
  assert.equal(_devsideForTest.codexSealReport({ ok: true, version: "v0.178.0" }).detail, "v0.178.0");
  assert.equal(_devsideForTest.codexSealReport({ ok: true, version: "codex-cli 0.179.0" }).detail, "v0.179.0");
  assert.equal(_devsideForTest.codexSealReport({ ok: true, version: "" }).detail, "");

  // 2) claudeVersions 在 Codex 模式下强制走 fetchCodexManifest（Ed25519 验签），篡改源被拒后自动回退到有效签名源
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const pubPem = publicKey.export({ type: "spki", format: "pem" });
  const baseManifest = {
    version: "rust-v0.181.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    sha256Zst: "a".repeat(64),
    sha256Bin: "b".repeat(64),
    sizeZst: 1024,
  };
  const validSig = crypto.sign(null, canonicalManifestPayload(baseManifest), privateKey).toString("base64");
  const hits = [];
  const srv = http.createServer((req, res) => {
    hits.push(req.url);
    res.writeHead(200, { "content-type": "application/json", connection: "close" });
    if (req.url === "/bad/manifest.json") {
      res.end(JSON.stringify({ ...baseManifest, signature: Buffer.alloc(64, 7).toString("base64") }));
    } else {
      res.end(JSON.stringify({ ...baseManifest, signature: validSig }));
    }
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(async () => {
    _devsideForTest.clearVersionCache();
    bindEnginePorts(null);
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
  });
  const base = `http://127.0.0.1:${srv.address().port}`;
  if (isEnginePortsBound()) bindEnginePorts(null);
  bindCodexEnginePorts();
  _devsideForTest.clearVersionCache();

  const res = await _devsideForTest.claudeVersions(true, {
    urls: [`${base}/bad/manifest.json`, `${base}/good/manifest.json`],
    fetchOpts: { allowLoopback: true, publicKeyPem: pubPem, requireSignature: true },
  });
  assert.equal(res.ok, true);
  assert.equal(res.latest, "0.181.0");
  assert.deepEqual(hits, ["/bad/manifest.json", "/good/manifest.json"]);
});
