// Audit 2 P2-1..P2-6 跨引擎残留回归：autotitle/sessmodel/sessionops/tamper/integrity Codex 语义
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";

const GW_URL = new URL("../gw/", import.meta.url).href;

function runIsolatedCodex(script) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-residue-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const codexHome = path.join(home, "custom-codex-home");
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_ENGINE: "codex",
    CODEX_HOME: codexHome,
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  fs.mkdirSync(codexHome, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 20_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("Audit 2 P2-1/P2-2/P2-3/P2-4/P2-6: Codex 引擎下 autotitle 计费回退、sessmodel effortDefault、sessionops 清理路径与 tamper 日志标签", () => {
  const out = runIsolatedCodex(`
    import assert from "node:assert/strict";
    import crypto from "node:crypto";
    import fs from "node:fs";
    import path from "node:path";
    import { Readable } from "node:stream";

    const { CFG, PATHS } = await import(${JSON.stringify(GW_URL + "config.mjs")});
    const { bindEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-port.mjs")});
    const { makeMockEnginePorts } = await import(${JSON.stringify(new URL("./fixtures/engine-port-stub.mjs", import.meta.url).href)});

    // 1) autotitle settleAutoTitleUsage：codex-relay 传递 openAiModel，缺型号时回退 "codex" 而非 "antigravity"
    const recorded = [];
    const resolvedArgs = [];
    bindEnginePorts(makeMockEnginePorts({
      name: "codex",
      usage: {
        recordRpcFallbackUsage: (rec) => recorded.push(rec),
        resolveUsageModel: (m, pid, oai) => { resolvedArgs.push([m, pid, oai]); return oai || m; },
      },
      housekeep: {
        engineExtraSessionCleanupPaths: ({ id, home = CFG.home } = {}) => {
          const safeId = String(id || "").replace(/[^A-Za-z0-9._-]/g, "_").slice(0, 120);
          return [
            path.join(process.env.CODEX_HOME || path.join(home, ".codex"), "tasks", id),
            ...(safeId ? [path.join(home, ".cache", "codex-artifacts", safeId)] : []),
          ];
        },
      },
    }));
    const { _settleAutoTitleUsageForTest } = await import(${JSON.stringify(GW_URL + "autotitle.mjs")});
    await _settleAutoTitleUsageForTest({ tin: 10, tout: 5, tcache: 0 }, "sid-1", { id: "relay-1", protocol: "codex-relay", defaultModel: "glm-5" }, "glm-5");
    await _settleAutoTitleUsageForTest({ tin: 10, tout: 5, tcache: 0 }, "sid-2", { id: "codex" }, "");
    assert.deepEqual(resolvedArgs[0], ["glm-5", "relay-1", "glm-5"]);
    assert.deepEqual(resolvedArgs[1], ["codex", "codex", ""]);

    // 2) sessmodel /api/models：codex-relay 协议 effortDefault 为 null（不回落 Anthropic "high"）
    const providersMod = await import(${JSON.stringify(GW_URL + "providers.mjs")});
    const saved = providersMod.upsertProvider("codex-custom", {
      baseUrl: "https://relay.example.test/v1",
      apiKey: "sk-test-1234",
      defaultModel: "glm-5",
      wireApi: "chat_completions",
    });
    assert.equal(saved.ok, true, JSON.stringify(saved));
    const { routeModels } = await import(${JSON.stringify(GW_URL + "sessmodel.mjs")});
    const req = Object.assign(Readable.from([]), { method: "GET", headers: {} });
    const u = new URL("/api/models?provider=codex-custom", "http://127.0.0.1");
    let status = 0, raw = "";
    await routeModels(req, { writeHead(c) { status = c; }, end(b) { raw = String(b || ""); } }, u, u.pathname);
    assert.equal(status, 200);
    const modelsJson = JSON.parse(raw);
    assert.equal(modelsJson.effortDefault, null, "codex-relay effortDefault 必须为 null");

    // 3) sessionops purgeTrash：清理 $CODEX_HOME/tasks/<id> 与 ~/.cache/codex-artifacts/<safeId>，且 8 位前缀撞车不误跳过 Codex 路径
    const ops = await import(${JSON.stringify(GW_URL + "sessionops.mjs")});
    ops.bindPurgeCleanupPort({ forgetBookmarks: () => true, forgetSessModel: () => true });
    const prefix = "a1b2c3d4";
    const sid1 = prefix + "-1111-4111-8111-111111111111";
    const sid2 = prefix + "-2222-4222-8222-222222222222";
    const projDir = path.join(PATHS.projects, "-codex-clean");
    fs.mkdirSync(projDir, { recursive: true });
    const mkLine = (sid) => JSON.stringify({ type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd: CFG.workspace, timestamp: new Date().toISOString(), message: { role: "user", content: "hi" } }) + "\\n";
    fs.writeFileSync(path.join(projDir, sid1 + ".jsonl"), mkLine(sid1));
    fs.writeFileSync(path.join(projDir, sid2 + ".jsonl"), mkLine(sid2));

    const codexTaskDir = path.join(process.env.CODEX_HOME, "tasks", sid1);
    const codexArtDir = path.join(CFG.home, ".cache", "codex-artifacts", sid1);
    const sharedAgentDir = path.join(CFG.workspace, ".cccodroid", "agents", prefix);
    fs.mkdirSync(codexTaskDir, { recursive: true });
    fs.mkdirSync(codexArtDir, { recursive: true });
    fs.mkdirSync(sharedAgentDir, { recursive: true });
    fs.writeFileSync(path.join(codexTaskDir, "t.json"), "{}");
    fs.writeFileSync(path.join(codexArtDir, "a.txt"), "artifact");
    fs.writeFileSync(path.join(sharedAgentDir, "keep.txt"), "shared");

    assert.equal(ops.trashSession(sid1).ok, true);
    assert.equal(await ops.purgeTrash([sid1]), 1);
    assert.equal(fs.existsSync(codexTaskDir), false, "$CODEX_HOME/tasks/<id> 必须被彻底清理");
    assert.equal(fs.existsSync(codexArtDir), false, "~/.cache/codex-artifacts/<safeId> 必须被彻底清理");
    assert.equal(fs.existsSync(sharedAgentDir), true, "同 8 位前缀撞车时仍须保留共享 agent 目录");

    // 4) tamperRecord("codex") 日志标签精确输出 "Codex CLI 程序" & integrityNote 输出 "Codnexture"
    const tamperSrc = fs.readFileSync(new URL(${JSON.stringify(GW_URL + "tamper.mjs")}), "utf8");
    assert.match(tamperSrc, /src === "codex" \\? "Codex CLI 程序"/);
    const { integrityNote } = await import(${JSON.stringify(GW_URL + "integrity.mjs")});
    const note = integrityNote("edited", "codex");
    assert.match(note, /Codnexture/);
    assert.doesNotMatch(note, /HachiNeo/);
    console.log("ALL_CODEX_RESIDUE_OK");
  `);
  assert.equal(out, "ALL_CODEX_RESIDUE_OK");
});
