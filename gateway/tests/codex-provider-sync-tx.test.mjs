// Codex 凭据单一写者、authPort 抛异常回滚与 extraModels 清空回归测试（P2-02）
import { describe, it } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";

const GW_URL = new URL("../gw/", import.meta.url).href;

function makeSandbox(prefix = "codex-prov-tx-") {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  const home = path.join(root, "home");
  const workspace = path.join(root, "workspace");
  const codexHome = path.join(home, ".codex");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(workspace, { recursive: true });
  fs.mkdirSync(codexHome, { recursive: true });
  return { root, home, workspace, codexHome };
}

function runCodexSubprocess(box, code, { live = false } = {}) {
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const logFile = path.join(box.root, "gateway.log");
  const env = {
    ...runtimeEnv,
    HOME: box.home,
    CCAPP_HOME: box.home,
    CCAPP_ENGINE: "codex",
    APP_ENGINE: "codex",
    CODEX_HOME: box.codexHome,
    CCAPP_TMP: box.root,
    TMPDIR: box.root,
    TZ: "UTC",
    CCAPP_LOG: logFile,
    CCAPP_WORKSPACE: box.workspace,
    CCAPP_RUNTIME: path.join(box.root, "runtime"),
    CCAPP_PREFIX: path.join(box.root, "prefix"),
  };
  if (!live) env.CCAPP_TEST = "1";
  const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
    cwd: box.home,
    env,
    encoding: "utf8",
    timeout: 30_000,
  });
  assert.ifError(r.error);
  assert.equal(r.status, 0, `stderr:\n${r.stderr}\nstdout:\n${r.stdout}`);
  const lines = r.stdout.trim().split("\n").filter(Boolean);
  const logText = fs.existsSync(logFile) ? fs.readFileSync(logFile, "utf8") : "";
  return { data: lines.length ? JSON.parse(lines[lines.length - 1]) : null, logText };
}

describe("Codex credentials single-writer, throw rollback & extraModels clearing (P2-02)", () => {
  it("routes legacy save/delete through single writer, honors delete failure on read-only dir, protects corrupt files, and blocks prototype keys", () => {
    const box = makeSandbox("codex-single-writer-");
    try {
      const { data } = runCodexSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const CA = await import(${JSON.stringify(GW_URL + "codex-auth.mjs")});

        const dir = path.join(${JSON.stringify(box.root)}, "cred-ro");
        fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
        const file = path.join(dir, "api-providers.json");

        // 1. Legacy save normalizes wireApi ("chat" -> "chat_completions") via syncCodexApiCredentials
        const saved = CA.saveCodexApiCredentials({
          codexHome: dir,
          providerId: "codex-custom-test",
          apiKey: "sk-legacy-1234567890",
          baseUrl: "https://relay.example.com/v1",
          wireApi: "chat",
        });

        // 2. Prototype-chain lookups must never hit Object.prototype
        const delProto = CA.deleteCodexApiCredentials({ codexHome: dir, providerId: "toString" });
        const loadProto = CA.loadCodexApiCredentials({ codexHome: dir, providerId: "constructor" });
        const loadDunder = CA.loadCodexApiCredentials({ codexHome: dir, providerId: "__proto__" });

        // 3. Make parent dir read-only -> legacy delete MUST return false & file must remain intact
        fs.chmodSync(dir, 0o500);
        let delFailedRo = null;
        let stillExistsAfterRoDel = false;
        try {
          delFailedRo = CA.deleteCodexApiCredentials({ codexHome: dir, providerId: "codex-custom-test" });
          stillExistsAfterRoDel = fs.existsSync(file);
        } finally {
          fs.chmodSync(dir, 0o700);
        }

        // 4. Restore writable -> delete now succeeds and removes empty file
        const delOk = CA.deleteCodexApiCredentials({ codexHome: dir, providerId: "codex-custom-test" });
        const existsAfterDelOk = fs.existsSync(file);

        // 5. Corrupt api-providers.json in read-only dir -> legacy save must refuse (res.bad && !res.kept)
        const badDir = path.join(${JSON.stringify(box.root)}, "cred-bad-ro");
        fs.mkdirSync(badDir, { recursive: true, mode: 0o700 });
        const badFile = path.join(badDir, "api-providers.json");
        fs.writeFileSync(badFile, "{corrupt-json", { mode: 0o600 });
        fs.chmodSync(badDir, 0o500);
        let saveBadRes = null;
        let badContentAfter = "";
        try {
          saveBadRes = CA.saveCodexApiCredentials({
            codexHome: badDir,
            providerId: "codex-openai",
            apiKey: "sk-must-not-clobber",
          });
          badContentAfter = fs.readFileSync(badFile, "utf8");
        } finally {
          fs.chmodSync(badDir, 0o700);
        }

        console.log(JSON.stringify({
          saved, delProto, loadProto, loadDunder,
          delFailedRo, stillExistsAfterRoDel,
          delOk, existsAfterDelOk,
          saveBadRes, badContentAfter,
        }));
      `);

      assert.equal(data.saved.ok, true);
      assert.equal(data.saved.wireApi, "chat_completions", "legacy save must normalize wireApi through normWireApi");
      assert.equal(data.delProto, false);
      assert.equal(data.loadProto, null);
      assert.equal(data.loadDunder, null);
      assert.equal(data.delFailedRo, false, "legacy delete must return false when unlink fails in read-only dir");
      assert.equal(data.stillExistsAfterRoDel, true);
      assert.equal(data.delOk, true);
      assert.equal(data.existsAfterDelOk, false);
      assert.equal(data.saveBadRes.ok, false, "legacy save must refuse clobbering unbackupable corrupt file");
      assert.equal(data.badContentAfter, "{corrupt-json");
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("rolls back ccapp-providers.json cleanly when authPort() throws ENGINE_PORTS_UNBOUND during upsertProvider and deleteProvider", () => {
    const box = makeSandbox("codex-rollback-throw-");
    try {
      const { data, logText } = runCodexSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const { bindEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-port.mjs")});
        const { CODEX_ENGINE_PORTS } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        const P = await import(${JSON.stringify(GW_URL + "providers.mjs")});
        const CA = await import(${JSON.stringify(GW_URL + "codex-auth.mjs")});

        const provFile = path.join(${JSON.stringify(box.home)}, "ccapp-providers.json");

        // 1. Seed initial provider with ports bound
        bindEnginePorts(CODEX_ENGINE_PORTS);
        const seedRes = P.upsertProvider("codex-openai", {
          apiKey: "sk-initial-11111111",
          defaultModel: "gpt-5.4",
        }, { skipCodexCleanup: true });
        const diskBefore = JSON.parse(fs.readFileSync(provFile, "utf8"));

        // 2. Unbind engine ports -> authPort() throws ENGINE_PORTS_UNBOUND (503) under Codex runtime
        bindEnginePorts(null);

        // 2a. Upsert update on existing provider -> must catch, roll back ccapp-providers.json, return error
        const upFail = P.upsertProvider("codex-openai", {
          apiKey: "sk-diverged-22222222",
          defaultModel: "o3",
        }, { skipCodexCleanup: true });
        const diskAfterUpFail = JSON.parse(fs.readFileSync(provFile, "utf8"));
        const memAfterUpFail = P.providerById("codex-openai");

        // 2b. Upsert create new dynamic provider -> must catch, roll back (delete new key)
        const createFail = P.upsertProvider(null, {
          create: true,
          label: "ShouldRollback",
          baseUrl: "https://relay-rollback.example.com/v1",
          apiKey: "sk-new-33333333",
        }, { skipCodexCleanup: true });
        const diskAfterCreateFail = JSON.parse(fs.readFileSync(provFile, "utf8"));

        // 2c. Delete existing provider -> must catch, roll back ccapp-providers.json & active
        const delFail = await P.deleteProvider("codex-openai");
        const diskAfterDelFail = JSON.parse(fs.readFileSync(provFile, "utf8"));
        const memAfterDelFail = P.providerById("codex-openai");
        const credAfter = CA.loadCodexApiCredentials({ codexHome: ${JSON.stringify(box.codexHome)}, providerId: "codex-openai" });

        console.log(JSON.stringify({
          seedOk: seedRes.ok,
          diskBefore,
          upFail, diskAfterUpFail, memUpKey: memAfterUpFail?.apiKey, memUpModel: memAfterUpFail?.defaultModel,
          createFail, diskAfterCreateFail,
          delFail, diskAfterDelFail, memDelKey: memAfterDelFail?.apiKey,
          credKey: credAfter?.apiKey,
        }));
      `, { live: true });

      assert.equal(data.seedOk, true);
      assert.equal(data.upFail.ok, false);
      assert.equal(data.upFail.error, "codex_creds_sync_failed");
      assert.equal(data.upFail.status, 500);
      assert.deepEqual(data.diskAfterUpFail, data.diskBefore, "ccapp-providers.json must roll back identically on upsert throw");
      assert.equal(data.memUpKey, "sk-initial-11111111");
      assert.equal(data.memUpModel, "gpt-5.4");

      assert.equal(data.createFail.ok, false);
      assert.equal(data.createFail.error, "codex_creds_sync_failed");
      assert.deepEqual(data.diskAfterCreateFail, data.diskBefore, "new dynamic provider must be rolled back from ccapp-providers.json");

      assert.equal(data.delFail.ok, false);
      assert.equal(data.delFail.error, "codex_creds_delete_failed");
      assert.equal(data.delFail.status, 500);
      assert.deepEqual(data.diskAfterDelFail, data.diskBefore, "ccapp-providers.json must roll back identically on delete throw");
      assert.equal(data.memDelKey, "sk-initial-11111111");
      assert.equal(data.credKey, "sk-initial-11111111");
      assert.match(logText, /ENGINE_PORTS_UNBOUND/);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });

  it("clears extra_models when extraModels: [] is passed while partial updates omitting extraModels preserve existing extra_models", () => {
    const box = makeSandbox("codex-extramodels-clear-");
    try {
      const { data } = runCodexSubprocess(box, `
        import fs from "node:fs";
        import path from "node:path";
        const { bindEnginePorts } = await import(${JSON.stringify(GW_URL + "engine-port.mjs")});
        const { CODEX_ENGINE_PORTS } = await import(${JSON.stringify(GW_URL + "engine-codex-adapter.mjs")});
        const P = await import(${JSON.stringify(GW_URL + "providers.mjs")});
        const CA = await import(${JSON.stringify(GW_URL + "codex-auth.mjs")});

        bindEnginePorts(CODEX_ENGINE_PORTS);
        const credFile = path.join(${JSON.stringify(box.codexHome)}, "api-providers.json");
        const readCredJson = () => JSON.parse(fs.readFileSync(credFile, "utf8"));

        // 1. Direct syncCodexApiCredentials: write -> partial update (omit extraModels) -> explicit clear ([])
        CA.syncCodexApiCredentials({
          id: "codex-custom-direct",
          apiKey: "sk-direct-1111",
          baseUrl: "https://direct.example.com/v1",
          extraModels: [{ id: "m-alpha" }, { id: "m-beta" }],
          codexHome: ${JSON.stringify(box.codexHome)},
        });
        CA.syncCodexApiCredentials({
          id: "codex-custom-direct",
          wireApi: "responses",
          codexHome: ${JSON.stringify(box.codexHome)},
        });
        const directAfterPartial = readCredJson().providers["codex-custom-direct"].extra_models;

        CA.syncCodexApiCredentials({
          id: "codex-custom-direct",
          extraModels: [],
          codexHome: ${JSON.stringify(box.codexHome)},
        });
        const directEntryAfterClear = readCredJson().providers["codex-custom-direct"];

        // 2. End-to-end via upsertProvider: save with extraModels -> partial update -> clear extraModels: []
        const up1 = P.upsertProvider("codex-openai", {
          apiKey: "sk-openai-2222",
          defaultModel: "gpt-5.4",
          extraModels: [{ id: "gpt-5.4-mini" }, { id: "o3-mini", contextWindow: 200000 }],
        }, { skipCodexCleanup: true });
        const afterSave = readCredJson().providers["codex-openai"].extra_models;

        // Partial update omitting extraModels (only changing wireApi)
        const up2 = P.upsertProvider("codex-openai", {
          wireApi: "chat_completions",
        }, { skipCodexCleanup: true });
        const afterPartial = readCredJson().providers["codex-openai"].extra_models;

        // Explicit clear via extraModels: []
        const up3 = P.upsertProvider("codex-openai", {
          extraModels: [],
        }, { skipCodexCleanup: true });
        const entryAfterClear = readCredJson().providers["codex-openai"];
        const loadedAfterClear = CA.loadCodexApiCredentials({ codexHome: ${JSON.stringify(box.codexHome)}, providerId: "codex-openai" });

        console.log(JSON.stringify({
          directAfterPartial,
          directHasExtraAfterClear: Object.hasOwn(directEntryAfterClear, "extra_models"),
          up1Ok: up1.ok, up2Ok: up2.ok, up3Ok: up3.ok,
          afterSave,
          afterPartial,
          hasExtraAfterClear: Object.hasOwn(entryAfterClear, "extra_models"),
          loadedExtraAfterClear: loadedAfterClear?.extraModels,
          viewExtraAfterClear: up3.provider?.extraModels,
        }));
      `);

      assert.deepEqual(data.directAfterPartial, [{ id: "m-alpha" }, { id: "m-beta" }]);
      assert.equal(data.directHasExtraAfterClear, false, "syncCodexApiCredentials({ extraModels: [] }) must remove extra_models");
      assert.equal(data.up1Ok, true);
      assert.equal(data.up2Ok, true);
      assert.equal(data.up3Ok, true);
      assert.equal(data.afterSave.length, 2);
      assert.deepEqual(data.afterPartial, data.afterSave, "partial upsertProvider omitting extraModels must preserve extra_models");
      assert.equal(data.hasExtraAfterClear, false, "upsertProvider({ extraModels: [] }) must delete extra_models from api-providers.json instead of resurrecting stale entries");
      assert.deepEqual(data.loadedExtraAfterClear, []);
      assert.deepEqual(data.viewExtraAfterClear, []);
    } finally {
      fs.rmSync(box.root, { recursive: true, force: true });
    }
  });
});
