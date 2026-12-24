// Beta04 Plan A #3 回归测试：Codex 自定义中转站（codex-relay）模型选单严格遵循用户配置列表，
// 不被上游 /v1/models 全部未勾选模型或静态官方 fallback 模型刷屏；设置页「拉取模型」仍正常探测上游。
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { describe, it } from "node:test";

const REPO_ROOT = path.resolve(import.meta.dirname, "../..");

function runCodexScript(code) {
  const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "ccapp-beta04-relay-picker-"));
  const workspace = path.join(tmpHome, "workspace");
  const codexHome = path.join(tmpHome, ".codex");
  fs.mkdirSync(workspace, { recursive: true });
  fs.mkdirSync(codexHome, { recursive: true });
  try {
    return execFileSync(process.execPath, ["--input-type=module", "-e", code], {
      cwd: REPO_ROOT,
      env: {
        ...process.env,
        HOME: tmpHome,
        CCAPP_HOME: tmpHome,
        CCAPP_WORKSPACE: workspace,
        CCAPP_ENGINE: "codex",
        APP_ENGINE: "codex",
        CCAPP_TEST: "1",
        CODEX_HOME: codexHome,
      },
      encoding: "utf8",
      timeout: 30_000,
    });
  } finally {
    try { fs.rmSync(tmpHome, { recursive: true, force: true }); } catch { /* 清理临时目录可忽略 */ }
  }
}

describe("Beta04 Plan A #3: Codex custom relay curated model picker", () => {
  it("shows ONLY user-configured defaultModel + extraModels in /api/models & cachedModels while keeping /api/codex/provider/models upstream probe intact", () => {
    const script = `
      import assert from "node:assert/strict";
      import http from "node:http";
      import { Readable } from "node:stream";
      import { bindEnginePorts } from "./gateway/gw/engine-port.mjs";
      import { CODEX_ENGINE_PORTS } from "./gateway/gw/engine-codex-adapter.mjs";
      import { providerById } from "./gateway/gw/providers.mjs";
      import { cachedModels, dropModelCache, fetchModels } from "./gateway/gw/models.mjs";
      import { handleCodexRoutes as routeCodex } from "./gateway/gw/codex-routes.mjs";
      import { routeModels } from "./gateway/gw/sessmodel.mjs";
      import { closeCodexIngress } from "./gateway/gw/codex-proxy.mjs";

      bindEnginePorts({
        ...CODEX_ENGINE_PORTS,
        pool: { ...CODEX_ENGINE_PORTS.pool, evictByAuth: async () => 0, closeSession: () => {} },
        proxy: { ...CODEX_ENGINE_PORTS.proxy, closeIngress: async () => {}, clearTunnelEndpoints: () => {}, allowTunnelEndpoint: () => {} },
      });

      const UPSTREAM_15 = [
        "codex-auto-review", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-6-astra", "gpt-6-sol",
        "gpt-6.2-sol", "gpt-6.3-astra", "gpt-image-2.6-sunburst", "gpt-image-2.6-flare",
        "relay-extra-1", "relay-extra-2", "relay-extra-3", "relay-extra-4", "relay-extra-5", "relay-extra-6",
      ];
      let upstreamModelHits = 0;
      const server = http.createServer((req, res) => {
        if (req.url && req.url.endsWith("/models")) {
          upstreamModelHits++;
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({ data: UPSTREAM_15.map((id) => ({ id, object: "model" })) }));
          return;
        }
        res.writeHead(404);
        res.end("{}");
      });
      await new Promise((r) => server.listen(0, "127.0.0.1", r));
      const relayUrl = "http://127.0.0.1:" + server.address().port + "/v1";

      async function callRoute(fn, method, urlPath, bodyObj = null) {
        const payload = bodyObj == null ? "" : JSON.stringify(bodyObj);
        const req = Readable.from(payload ? [Buffer.from(payload)] : []);
        req.method = method; req.url = urlPath; req.headers = { "content-type": "application/json" };
        let status = 0; let raw = "";
        const res = { writeHead(c) { status = c; }, end(ch = "") { raw += String(ch); } };
        const u = new URL(urlPath, "http://127.0.0.1");
        await fn(req, res, u, u.pathname);
        return { status, body: raw ? JSON.parse(raw) : null };
      }

      try {
        // 1) Save curated 4 models via Settings card (/api/codex/provider/save)
        const saved = await callRoute(routeCodex, "POST", "/api/codex/provider/save", {
          id: "codex-custom",
          baseUrl: relayUrl,
          apiKey: "sk-relay-curated-1234",
          wireApi: "responses",
          defaultModel: "gpt-6.2-sol",
          extraModels: [
            { id: "gpt-6.3-astra", contextWindow: 0 },
            { id: "gpt-6.2-sol", contextWindow: 0 },
            { id: "gpt-image-2.6-sunburst", contextWindow: 0 },
            { id: "gpt-image-2.6-flare", contextWindow: 0 },
          ],
        });
        assert.equal(saved.status, 200);
        assert.equal(saved.body?.ok, true);

        // 2) Settings "拉取模型" (/api/codex/provider/models) STILL fetches all 15 upstream models for cherry-picking
        const probed = await callRoute(routeCodex, "POST", "/api/codex/provider/models", { id: "codex-custom" });
        assert.equal(probed.status, 200);
        assert.equal(probed.body?.ok, true);
        assert.equal(probed.body?.models?.length, 15);
        const hitsAfterProbe = upstreamModelHits;
        assert.ok(hitsAfterProbe >= 1);

        // 3) Chat Model Picker (/api/models) & cachedModels return ONLY the 4 curated models, ZERO upstream hits
        dropModelCache();
        const expected = ["gpt-6.2-sol", "gpt-6.3-astra", "gpt-image-2.6-sunburst", "gpt-image-2.6-flare"];
        const cold = cachedModels(providerById("codex-custom"));
        assert.deepEqual(cold.map((m) => m.id), expected);
        assert.ok(cold.every((m) => m.configured === true));

        const fetched = await fetchModels(true, providerById("codex-custom"), { guess: true });
        assert.deepEqual(fetched.map((m) => m.id), expected);

        const apiRes = await callRoute(routeModels, "GET", "/api/models?provider=codex-custom&refresh=1");
        assert.equal(apiRes.status, 200);
        assert.deepEqual((apiRes.body?.models || []).map((m) => m.id), expected);
        assert.equal(upstreamModelHits, hitsAfterProbe, "/api/models must NOT query upstream /v1/models on codex-relay without modelsUrl");

        // Must never leak preset official fallback or uneditable fastModel
        const ids = new Set((apiRes.body?.models || []).map((m) => m.id));
        for (const forbidden of ["codex-auto-review", "gpt-5.6-sol", "gpt-5.4", "gpt-5.1-codex-mini", "o3"]) {
          assert.equal(ids.has(forbidden), false, "must not leak unconfigured model: " + forbidden);
        }

        // 4) Clearing extraModels shrinks picker cleanly to ONLY defaultModel (does NOT explode back to 15 upstream models)
        const cleared = await callRoute(routeCodex, "POST", "/api/codex/provider/save", {
          id: "codex-custom",
          baseUrl: relayUrl,
          wireApi: "responses",
          defaultModel: "gpt-6.2-sol",
          extraModels: [],
        });
        assert.equal(cleared.status, 200);
        const apiSingle = await callRoute(routeModels, "GET", "/api/models?provider=codex-custom&refresh=1");
        assert.equal(apiSingle.status, 200);
        assert.deepEqual((apiSingle.body?.models || []).map((m) => m.id), ["gpt-6.2-sol"]);
        assert.equal(upstreamModelHits, hitsAfterProbe, "clearing extraModels must NOT trigger upstream /v1/models flood");

        console.log("BETA04_RELAY_PICKER_OK");
      } finally {
        await closeCodexIngress("codex-custom");
        server.closeAllConnections?.();
        await new Promise((r) => server.close(r));
        bindEnginePorts(null);
      }
    `;
    const out = runCodexScript(script);
    assert.match(out, /BETA04_RELAY_PICKER_OK/);
  });

  it("/diff in a non-git workspace returns friendly localized guidance instead of raw git usage dump", () => {
    const script = `
      import assert from "node:assert/strict";
      import { bindEnginePorts } from "./gateway/gw/engine-port.mjs";
      import { CODEX_ENGINE_PORTS } from "./gateway/gw/engine-codex-adapter.mjs";
      import { onPublish } from "./gateway/gw/bus.mjs";
      import { startRun } from "./gateway/gw/run.mjs";

      bindEnginePorts({
        ...CODEX_ENGINE_PORTS,
        pool: { ...CODEX_ENGINE_PORTS.pool, evictByAuth: async () => 0, closeSession: () => {} },
        proxy: { ...CODEX_ENGINE_PORTS.proxy, closeIngress: async () => {}, clearTunnelEndpoints: () => {}, allowTunnelEndpoint: () => {} },
      });

      const events = [];
      const off = onPublish((ev) => events.push(ev));
      try {
        const res = await startRun({ id: "diff-test-1", message: "/diff", sessionId: "" });
        const txt = String(res?.resultText || events.find((e) => e.type === "run_end")?.resultText || "");
        assert.match(txt, /不是 Git 仓库/, "expected friendly non-git guidance, got: " + txt);
        assert.doesNotMatch(txt, /usage: git diff|--no-index|Diff output format/i, "must not dump raw git CLI usage");
        console.log("BETA04_DIFF_NONGIT_OK");
      } finally {
        off();
        bindEnginePorts(null);
      }
    `;
    const out = runCodexScript(script);
    assert.match(out, /BETA04_DIFF_NONGIT_OK/);
  });
});
