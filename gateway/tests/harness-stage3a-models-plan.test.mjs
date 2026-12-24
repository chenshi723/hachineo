import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { describe, it } from "node:test";
import {
  binaryRequiresOfficialCompatCatalog,
  classifyCodexProviderRoute,
  normalizeCodexModelList,
  parseAgyModelsOutput,
  resolveCodexContextWindows,
  resolveReasoningEffort,
} from "../gw/model-capabilities.mjs";
import {
  clearCodexOfficialModelCache,
  ensureOfficialAndroidCompatCatalog,
  fetchCodexOfficialModels,
  getCachedCodexModelInfo,
} from "../gw/codex-models.mjs";
import { CFG } from "../gw/config.mjs";
import { buildCodexTurnInput } from "../gw/codex-turn-inputs.mjs";
import { buildCollaborationModeParams } from "../gw/codex-ext.mjs";
import { runCodexTurn } from "../gw/codex-turn.mjs";
import { createCodexPool } from "../gw/codex-pool.mjs";

function mkTmp(prefix = "stage3a-") {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

describe("Stage 3A: Model Capabilities, Official Routing, Audio/Media & Plan Mode", () => {
  it("resolveReasoningEffort matches exact valid effort before ranking custom/new tokens", () => {
    const levels = ["low", "medium", "high", "ultra", "xhigh"];
    assert.equal(resolveReasoningEffort("ultra", levels, "medium").effective, "ultra");
    assert.equal(resolveReasoningEffort("ultra", levels, "medium").downgraded, false);
    assert.equal(resolveReasoningEffort("persistent", [...levels, "persistent"], "medium").effective, "persistent");
    assert.equal(resolveReasoningEffort("max", ["low", "medium", "high", "max"], "medium").effective, "max");
    assert.equal(resolveReasoningEffort("ultra", ["low", "medium", "high"], "medium").effective, "high");
    assert.equal(resolveReasoningEffort("ultra", ["low", "medium", "high"], "medium").downgraded, true);
  });

  it("normalizeCodexModelList preserves input_modalities, service_tier, upgrade and multi_agent_version", () => {
    const out = normalizeCodexModelList([{
      id: "gpt-6.3-astra",
      displayName: "GPT-6.3 Astra",
      supportedReasoningEfforts: [{ reasoningEffort: "low" }, { reasoningEffort: "ultra" }, { reasoningEffort: "max" }],
      defaultReasoningEffort: "medium",
      inputModalities: ["text", "image", "audio"],
      serviceTier: "priority",
      multiAgentVersion: "v2",
      upgrade: "gpt-6.4-nova",
      supportsReasoningSummaries: true,
      contextWindow: 500_000,
    }]);
    assert.equal(out.length, 1);
    assert.deepEqual(out[0].input_modalities, ["text", "image", "audio"]);
    assert.deepEqual(out[0].effort.supported_levels, ["low", "ultra", "max"]);
    assert.equal(out[0].service_tier, "priority");
    assert.equal(out[0].multi_agent_version, "v2");
    assert.equal(out[0].upgrade, "gpt-6.4-nova");
    assert.equal(out[0].supports_reasoning_summaries, true);
    assert.equal(out[0].context_window, 500_000);
  });

  it("classifyCodexProviderRoute routes official OpenAI directly without local relay", () => {
    assert.equal(classifyCodexProviderRoute({ providerId: "codex-openai", rawBase: "" }), "official-key");
    assert.equal(classifyCodexProviderRoute({ providerId: "codex-openai", rawBase: "https://api.openai.com/v1" }), "official-key");
    assert.equal(classifyCodexProviderRoute({ providerId: "codex-openai", rawBase: "https://api.openai.com/v1", wireApi: "chat" }), "custom-chat");
    assert.equal(classifyCodexProviderRoute({ providerId: "codex-openai", rawBase: "https://mirror.example.com/v1" }), "custom-responses");
    assert.equal(classifyCodexProviderRoute({ providerId: "codex-chatgpt", isOAuth: true }), "official-oauth");
  });

  it("binaryRequiresOfficialCompatCatalog defaults OFF for modern P3 builds and ON only for legacy/forced builds without host", () => {
    assert.equal(binaryRequiresOfficialCompatCatalog(null, { hasCodeModeHost: false }), false);
    assert.equal(binaryRequiresOfficialCompatCatalog({ version: "0.179.0", compatCatalogRequired: false }, { hasCodeModeHost: false }), false);
    assert.equal(binaryRequiresOfficialCompatCatalog({ version: "0.178.0", patches: ["P1", "P2"] }, { hasCodeModeHost: false }), true);
    assert.equal(binaryRequiresOfficialCompatCatalog({ version: "0.178.0", patches: ["P1", "P2"] }, { hasCodeModeHost: true }), false);
    assert.equal(binaryRequiresOfficialCompatCatalog(null, { forceOfficialCompatCatalog: true, hasCodeModeHost: false }), true);
    assert.equal(binaryRequiresOfficialCompatCatalog(null, { forceOfficialCompatCatalog: true, hasCodeModeHost: true }), false);
  });

  it("resolveCodexContextWindows separates knownContextWindow from catalogContextWindow without compact inflation", () => {
    const unknown = resolveCodexContextWindows({ modelSlug: "custom-x", windowsBySlug: {}, explicitProviderWindow: 0 });
    assert.equal(unknown.knownContextWindow, 0);
    assert.equal(unknown.catalogContextWindow, 200_000);
    const explicit = resolveCodexContextWindows({ modelSlug: "custom-x", windowsBySlug: { "custom-x": 500_000 }, explicitProviderWindow: 0 });
    assert.equal(explicit.knownContextWindow, 500_000);
    assert.equal(explicit.catalogContextWindow, 500_000);
  });

  it("parseAgyModelsOutput handles plain and ranked model rows identically in either order", () => {
    const a = "gemini-3.5-pro  Gemini 3.5 Pro\ngemini-3.5-pro-high  Gemini 3.5 Pro (High)\ngemini-3.5-pro-low  Gemini 3.5 Pro (Low)\n";
    const b = "gemini-3.5-pro-high  Gemini 3.5 Pro (High)\ngemini-3.5-pro-low  Gemini 3.5 Pro (Low)\ngemini-3.5-pro  Gemini 3.5 Pro\n";
    const ma = parseAgyModelsOutput(a);
    const mb = parseAgyModelsOutput(b);
    assert.equal(ma.length, 1);
    assert.equal(mb.length, 1);
    assert.equal(ma[0].id, mb[0].id);
    assert.deepEqual(ma[0].effort.supported_levels, mb[0].effort.supported_levels);
  });

  it("getCachedCodexModelInfo isolates providerId/accountId and rejects non-official providers", async () => {
    clearCodexOfficialModelCache({ clearKnown: true });
    const tmp = mkTmp("s3a-cache-");
    try {
      const mockPool = {
        shards: new Map([
          ["auth-a", {
            isOAuthShard: true,
            client: {
              isAlive: () => true,
              modelList: async () => ({
                data: [{
                  id: "gpt-6.3-astra",
                  inputModalities: ["text", "image", "audio"],
                  supportedReasoningEfforts: [{ reasoningEffort: "low" }, { reasoningEffort: "ultra" }],
                }],
              }),
            },
          }],
        ]),
      };
      await fetchCodexOfficialModels({
        providerId: "codex-chatgpt",
        accountId: "acct-1",
        force: true,
        pool: mockPool,
        codexHome: tmp,
        allowColdStart: false,
      });
      assert.ok(getCachedCodexModelInfo("gpt-6.3-astra", { providerId: "codex-chatgpt", accountId: "acct-1" }));
      assert.equal(getCachedCodexModelInfo("gpt-6.3-astra", { providerId: "codex-custom" }), null);
      assert.equal(getCachedCodexModelInfo("gpt-6.3-astra", { providerId: "codex-chatgpt", accountId: "acct-other" }), null);
      assert.equal(ensureOfficialAndroidCompatCatalog(path.join(tmp, "out"), { sourceCodexHome: tmp, modelSlug: "gpt-6.3-astra" }).catalogPath, "");
    } finally {
      clearCodexOfficialModelCache({ clearKnown: true });
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("buildCodexTurnInput supports audio attachments when model supports audio and scans @ images even alongside base64 images", () => {
    fs.mkdirSync(CFG.workspace, { recursive: true });
    const tmp = fs.mkdtempSync(path.join(CFG.workspace, "s3a-media-"));
    try {
      const imgFile = path.join(tmp, "shot.png");
      const audioFile = path.join(tmp, "voice.wav");
      fs.writeFileSync(imgFile, Buffer.from([137, 80, 78, 71]));
      fs.writeFileSync(audioFile, Buffer.from("RIFF"));

      const withAudio = buildCodexTurnInput(
        `look at @./shot.png`,
        [{ type: "image", source: { type: "base64", media_type: "image/png", data: "AAAA" } }],
        {
          rawPrompt: `look at @./shot.png`,
          cwd: tmp,
          media: [{ kind: "audio", mimeType: "audio/wav", file: audioFile }],
          inputModalities: ["text", "image", "audio"],
        },
      );
      assert.ok(withAudio.some((i) => i.type === "image" && i.url.startsWith("data:image/png;base64,")));
      assert.ok(withAudio.some((i) => i.type === "localImage" && i.path === fs.realpathSync(imgFile)), "@ image must still be scanned when base64 image is present");
      assert.ok(withAudio.some((i) => i.type === "localAudio" && i.path === audioFile), "audio file must map to localAudio when model supports audio");

      const withoutAudio = buildCodexTurnInput("listen", [], {
        cwd: tmp,
        media: [{ kind: "audio", mimeType: "audio/wav", file: audioFile }],
        inputModalities: ["text", "image"],
      });
      assert.equal(withoutAudio.some((i) => i.type === "localAudio"), false);
      assert.ok(withoutAudio.some((i) => i.type === "text" && i.text.includes("voice.wav")));
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("buildCollaborationModeParams refuses missing model and Plan Mode fails closed without persisting plan state", async () => {
    assert.equal(buildCollaborationModeParams({ planMode: true, model: "" }), null);
    const valid = buildCollaborationModeParams({ planMode: true, model: "gpt-6.3-astra", developerInstructions: null });
    assert.deepEqual(valid, {
      mode: "plan",
      settings: { model: "gpt-6.3-astra", developer_instructions: null },
    });

    const tmp = mkTmp("s3a-plan-");
    const pool = createCodexPool({ shardsBaseDir: path.join(tmp, "shards") });
    const mockScript = `
      const rl = require("node:readline").createInterface({ input: process.stdin });
      const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
      rl.on("line", (line) => {
        if (!line.trim()) return;
        const m = JSON.parse(line);
        if (m.method === "initialize") return send({ id: m.id, result: {} });
        if (m.method === "thread/start") return send({ id: m.id, result: { thread: { id: "thr_nomodel" }, approvalPolicy: m.params?.approvalPolicy, approvalsReviewer: m.params?.approvalsReviewer, sandbox: m.params?.sandbox, cwd: m.params?.cwd } });
        send({ id: m.id, result: {} });
      });
    `;
    try {
      const res = await runCodexTurn({
        cwd: tmp,
        prompt: "enter plan without model",
        model: "",
        planMode: true,
        permMode: "plan",
        trusted: true,
        skipPreFlight: true,
        pool,
        clientOptions: { spawnSpec: { command: process.execPath, args: ["-e", mockScript] } },
      });
      assert.equal(res.ok, false);
      assert.match(String(res.error || ""), /CODEX_PLAN_MODEL_REQUIRED/);
    } finally {
      pool.closeAll({ immediate: true });
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });
});
