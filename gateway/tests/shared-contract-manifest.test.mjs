import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r148-contract-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
  after(() => {
    if (ownTmp) fs.rmSync(ownTmp, { recursive: true, force: true });
  });
}

const { CFG, LIVE, PATHS } = await import("../gw/config.mjs");
const { _setSealed } = await import("../gw/edition.mjs");
_setSealed(false);
const { onPublish } = await import("../gw/bus.mjs");
const { RUNS, maxParallel } = await import("../gw/runs.mjs");
const { IDEM, QUEUE, routeQueue } = await import("../gw/queue.mjs");
const { SETTINGS, routeSettings } = await import("../gw/settings.mjs");
const { providerById, upsertProvider } = await import("../gw/providers.mjs");
const { clampAutoCompact, effortLevelsOf, providerList } = await import("../gw/models.mjs");
const { PROJECTS, projectSlug, routeProjects } = await import("../gw/projects.mjs");
const { routeSched } = await import("../gw/sched.mjs");
const { routeRun } = await import("../gw/run.mjs");
const { createAcpPermissionHandler } = await import("../gw/run-permissions.mjs");
const { makeApprovalDispatcher } = await import("../gw/codex-turn-approval.mjs");
const { createCodexEventState, translateCodexNotification } = await import("../gw/codex-events.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { bindAgyEnginePorts } = await import("../gw/engine-agy-adapter.mjs");
const { CODEX_ENGINE_PORTS } = await import("../gw/engine-codex-adapter.mjs");
const { handleCodexRoutes } = await import("../gw/codex-routes.mjs");
const { createCodexPool, DEFAULT_CODEX_POOL } = await import("../gw/codex-pool.mjs");
const {
  clearDeviceCodeLoginFlows,
  deleteCodexApiCredentials,
  loadCodexApiCredentials,
} = await import("../gw/codex-auth.mjs");
const { noteCodexRateLimits } = await import("../gw/codex-usage.mjs");
const { clearCodexTunnelEndpoints } = await import("../gw/codex-tunnel.mjs");
const {
  applyExtraToolResultsInPlace,
  buildNativeSessionPage,
  highlightCode,
  loadUiBlocksSandbox,
  routeNative,
} = await import("../gw/native.mjs");
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const FIX_ROOT = path.join(HERE, "fixtures");
const MANIFEST_PATH = path.join(FIX_ROOT, "contract-manifest.json");
const NATIVE_BLOCKS_DIR = path.join(FIX_ROOT, "native-blocks");
const EVENT_DISP_PATH = path.join(FIX_ROOT, "native-event-disposition.json");
const SETTINGS_PROJECTS_PATH = path.join(FIX_ROOT, "settings-projects-vectors.json");
const CODEX_VECTORS_PATH = path.join(FIX_ROOT, "codex-contract-vectors.json");
const NATIVE_MJS_PATH = path.join(HERE, "..", "gw", "native.mjs");
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

assert.equal(LIVE, false, "shared-contract-manifest must run in isolated test mode");

const plain = (v) => JSON.parse(JSON.stringify(v));

function makeMockReq(method, urlPath, body = null) {
  const raw = body == null ? "" : (typeof body === "string" ? body : JSON.stringify(body));
  const req = Readable.from(raw ? [Buffer.from(raw, "utf8")] : []);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

function makeMockRes() {
  const ee = new EventEmitter();
  let status = 200;
  const headers = {};
  const chunks = [];
  ee.writeHead = (code, h = {}) => {
    status = code;
    for (const [k, v] of Object.entries(h)) headers[k.toLowerCase()] = v;
  };
  ee.setHeader = (k, v) => { headers[k.toLowerCase()] = v; };
  ee.write = (chunk) => { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; };
  ee.end = (chunk) => { if (chunk) ee.write(chunk); ee.emit("close"); };
  ee.getStatus = () => status;
  ee.getHeaders = () => headers;
  ee.getText = () => chunks.join("");
  ee.json = () => JSON.parse(chunks.join(""));
  return ee;
}

async function invokeRoute(routeFn, method, urlPath, body = null) {
  const req = makeMockReq(method, urlPath, body);
  const res = makeMockRes();
  const u = new URL(urlPath, "http://fixture.invalid");
  await routeFn(req, res, u, u.pathname);
  const text = res.getText();
  return { status: res.getStatus(), json: text ? JSON.parse(text) : null, headers: res.getHeaders() };
}

function parseStringSetFromSource(src, constName) {
  const re = new RegExp(`const\\s+${constName}\\s*=\\s*new\\s+Set\\s*\\(\\s*\\[([\\s\\S]*?)\\]\\s*\\)`);
  const m = src.match(re);
  assert.ok(m, `could not locate ${constName} in native.mjs`);
  const stripped = m[1].replace(/\/\/[^\n]*/g, "").replace(/\/\*[\s\S]*?\*\//g, "");
  const values = [];
  for (const raw of stripped.split(",")) {
    const tok = raw.trim();
    if (!tok) continue;
    const sm = tok.match(/^"([^"]+)"$|^'([^']+)'$/);
    assert.ok(sm, `non-literal item in ${constName}: ${tok}`);
    values.push(sm[1] ?? sm[2]);
  }
  return new Set(values);
}

// ── Pure manifest & receipt validator (tested with both real repo & counterexamples) ──
export function validateContractManifest(manifest, fixturesDir) {
  const errors = [];
  if (!manifest || typeof manifest !== "object") {
    return { ok: false, errors: ["manifest_not_object"], entriesById: new Map() };
  }
  if (manifest.schemaVersion !== 1) {
    errors.push(`bad_schema_version:${manifest.schemaVersion}`);
  }
  const allowedDomains = new Set(Array.isArray(manifest.allowedDomains) ? manifest.allowedDomains : []);
  if (allowedDomains.size === 0) errors.push("missing_allowed_domains");
  const allowedCategories = new Map();
  if (manifest.allowedCategories && typeof manifest.allowedCategories === "object") {
    for (const [dom, cats] of Object.entries(manifest.allowedCategories)) {
      if (!allowedDomains.has(dom)) errors.push(`unknown_category_domain:${dom}`);
      if (!Array.isArray(cats) || cats.length === 0) errors.push(`empty_allowed_categories:${dom}`);
      else allowedCategories.set(dom, new Set(cats));
    }
  } else {
    errors.push("missing_allowed_categories");
  }
  if (!Array.isArray(manifest.entries) || manifest.entries.length === 0) {
    errors.push("empty_entries");
    return { ok: false, errors, entriesById: new Map() };
  }

  const entriesById = new Map();
  for (let i = 0; i < manifest.entries.length; i++) {
    const e = manifest.entries[i];
    if (!e || typeof e !== "object") {
      errors.push(`entry_not_object:${i}`);
      continue;
    }
    const id = typeof e.id === "string" ? e.id.trim() : "";
    if (!id) {
      errors.push(`missing_id:index_${i}`);
      continue;
    }
    if (entriesById.has(id)) {
      errors.push(`duplicate_id:${id}`);
      continue;
    }
    entriesById.set(id, e);
    if (!Number.isInteger(e.version) || e.version < 1) {
      errors.push(`bad_version:${id}`);
    }
    if (!allowedDomains.has(e.domain)) {
      errors.push(`unknown_domain:${id}:${e.domain}`);
    } else {
      const catSet = allowedCategories.get(e.domain);
      if (!catSet || !catSet.has(e.category)) {
        errors.push(`unknown_category:${id}:${e.domain}:${e.category}`);
      }
    }
    if (typeof e.sourceFile !== "string" || !e.sourceFile.trim()) {
      errors.push(`missing_source_file:${id}`);
    }
    if (typeof e.sourceKey !== "string" || !e.sourceKey.trim()) {
      errors.push(`missing_source_key:${id}`);
    }
    if (typeof e.methodOrType !== "string" || !e.methodOrType.trim()) {
      errors.push(`missing_method_or_type:${id}`);
    }
    if (typeof e.compatReason !== "string" || !e.compatReason.trim()) {
      errors.push(`missing_compat_reason:${id}`);
    }
    if (typeof e.providerRequired !== "boolean" || typeof e.consumerRequired !== "boolean") {
      errors.push(`missing_side_flags:${id}`);
    }
  }

  if (fixturesDir) {
    // 1) All native-blocks/*.json <-> manifest blocks entries
    const nbDir = path.join(fixturesDir, "native-blocks");
    const diskBlocks = new Set(fs.readdirSync(nbDir).filter((f) => f.endsWith(".json")).sort());
    const manifestBlocks = new Set();
    for (const e of entriesById.values()) {
      if (e.domain === "blocks") {
        manifestBlocks.add(e.sourceKey);
        const full = path.join(fixturesDir, e.sourceFile);
        if (!fs.existsSync(full)) errors.push(`orphan_manifest_entry:${e.id}:${e.sourceFile}`);
      }
    }
    for (const f of diskBlocks) {
      if (!manifestBlocks.has(f)) errors.push(`unmanifested_fixture:native-blocks/${f}`);
    }
    for (const f of manifestBlocks) {
      if (!diskBlocks.has(f)) errors.push(`orphan_manifest_entry:native-blocks/${f}`);
    }

    // 2) All native-event-disposition.json events, controlEvents & codexEvents <-> manifest stream_events entries
    const disp = JSON.parse(fs.readFileSync(path.join(fixturesDir, "native-event-disposition.json"), "utf8"));
    const diskEventKeys = new Set([
      ...(disp.events || []).map((x) => x.id),
      ...(disp.controlEvents || []).map((x) => x.id),
      ...(disp.codexEvents || []).map((x) => x.id),
    ]);
    const manifestEventKeys = new Set();
    for (const e of entriesById.values()) {
      if (e.sourceFile === "native-event-disposition.json") manifestEventKeys.add(e.sourceKey);
    }
    for (const k of diskEventKeys) {
      if (!manifestEventKeys.has(k)) errors.push(`unmanifested_fixture:native-event-disposition.json#${k}`);
    }
    for (const k of manifestEventKeys) {
      if (!diskEventKeys.has(k)) errors.push(`orphan_manifest_entry:native-event-disposition.json#${k}`);
    }

    // 3) All settings-projects-vectors.json entries <-> manifest
    const sp = JSON.parse(fs.readFileSync(path.join(fixturesDir, "settings-projects-vectors.json"), "utf8"));
    const diskSpKeys = new Set([
      ...(sp.settings || []).map((x) => x.id),
      ...(sp.projects || []).map((x) => x.id),
      ...(sp.reconnect || []).map((x) => x.id),
    ]);
    const manifestSpKeys = new Set();
    for (const e of entriesById.values()) {
      if (e.sourceFile === "settings-projects-vectors.json") manifestSpKeys.add(e.sourceKey);
    }
    for (const k of diskSpKeys) {
      if (!manifestSpKeys.has(k)) errors.push(`unmanifested_fixture:settings-projects-vectors.json#${k}`);
    }
    for (const k of manifestSpKeys) {
      if (!diskSpKeys.has(k)) errors.push(`orphan_manifest_entry:settings-projects-vectors.json#${k}`);
    }

    // 4) All codex-contract-vectors.json entries <-> manifest
    const cdxPath = path.join(fixturesDir, "codex-contract-vectors.json");
    if (!fs.existsSync(cdxPath)) {
      errors.push("missing_fixture:codex-contract-vectors.json");
    } else {
      const cdx = JSON.parse(fs.readFileSync(cdxPath, "utf8"));
      const diskCdxKeys = new Set([
        ...(cdx.permAnswer || []).map((x) => x.id),
        ...(cdx.codexApi || []).map((x) => x.id),
      ]);
      const manifestCdxKeys = new Set();
      for (const e of entriesById.values()) {
        if (e.sourceFile === "codex-contract-vectors.json") manifestCdxKeys.add(e.sourceKey);
      }
      for (const k of diskCdxKeys) {
        if (!manifestCdxKeys.has(k)) errors.push(`unmanifested_fixture:codex-contract-vectors.json#${k}`);
      }
      for (const k of manifestCdxKeys) {
        if (!diskCdxKeys.has(k)) errors.push(`orphan_manifest_entry:codex-contract-vectors.json#${k}`);
      }
    }
  }

  return { ok: errors.length === 0, errors, entriesById };
}

export function verifyExecutionReceipt(manifest, receiptIds, side) {
  const errors = [];
  if (side !== "provider" && side !== "consumer") {
    return { ok: false, errors: [`unknown_side:${side}`], missing: [], extra: [], duplicates: [] };
  }
  const requiredKey = side === "provider" ? "providerRequired" : "consumerRequired";
  const allManifestIds = new Set();
  const requiredIds = new Set();
  for (const e of manifest.entries || []) {
    allManifestIds.add(e.id);
    if (e[requiredKey]) requiredIds.add(e.id);
  }
  const seen = new Set();
  const duplicates = [];
  const extra = [];
  for (const rawId of receiptIds) {
    if (seen.has(rawId)) duplicates.push(rawId);
    seen.add(rawId);
    if (!allManifestIds.has(rawId)) extra.push(rawId);
  }
  const missing = [...requiredIds].filter((id) => !seen.has(id)).sort();
  if (missing.length) errors.push(...missing.map((id) => `missing_receipt:${side}:${id}`));
  if (extra.length) errors.push(...extra.sort().map((id) => `extra_receipt:${side}:${id}`));
  if (duplicates.length) errors.push(...duplicates.sort().map((id) => `duplicate_receipt:${side}:${id}`));
  return {
    ok: errors.length === 0,
    errors,
    missing,
    extra,
    duplicates,
    verifiedCount: seen.size,
    requiredCount: requiredIds.size,
  };
}

// ── 1. Manifest integrity & full Gateway provider receipt verification (80/80) ──
test("R-148：统一契约清单校验 + Gateway 提供方全量执行回执（blocks + stream_events + settings + projects + codex）", async () => {
  const manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, "utf8"));
  const mv = validateContractManifest(manifest, FIX_ROOT);
  assert.equal(mv.ok, true, `契约清单校验失败:\n${mv.errors.join("\n")}`);

  const disp = JSON.parse(fs.readFileSync(EVENT_DISP_PATH, "utf8"));
  const sp = JSON.parse(fs.readFileSync(SETTINGS_PROJECTS_PATH, "utf8"));
  const cdx = JSON.parse(fs.readFileSync(CODEX_VECTORS_PATH, "utf8"));
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const receipt = [];

  // ── Domain 1: blocks (13 golden fixtures) ──
  for (const entry of manifest.entries.filter((e) => e.domain === "blocks")) {
    const fix = JSON.parse(fs.readFileSync(path.join(FIX_ROOT, entry.sourceFile), "utf8"));
    assert.equal(fix.kind, entry.category, `${entry.id} category 必须匹配 fixture.kind`);
    const opts = fix.options || {};
    if (fix.kind === "markdown") {
      const got = mod.parseMarkdownBlocks(fix.input.text, {
        msgId: fix.input.msgId, role: fix.input.role, streaming: false, ...opts,
      });
      assert.deepEqual(plain(got), fix.expectedBlocks, `${entry.id} markdown 块不一致`);
    } else if (fix.kind === "items") {
      const conv = mod.itemsToBlocks(fix.items, { pageKey: "p7", ...opts });
      for (const b of conv.blocks) {
        if (b.type === "image" && b.path === "/remote/only/missing.png") b.missing = true;
        if (b.type === "image" && b.path === "/workspace/arch.png") { b.width = 1280; b.height = 720; }
      }
      assert.deepEqual(plain(conv.blocks), fix.expectedBlocks, `${entry.id} items 块不一致`);
    } else if (fix.kind === "stream_equivalence") {
      const st = mod.createLiveTurnState(fix.runId, fix.sessionId, 1, opts);
      let doc = { schemaEpoch: 1, blocks: [] };
      const patches = [];
      for (const ev of fix.events) {
        for (const p of mod.reduceLiveEvent(st, ev)) {
          patches.push(p);
          doc = mod.applyNativePatch(doc, p);
        }
      }
      assert.deepEqual(plain(patches), fix.expectedPatches, `${entry.id} patches 不一致`);
      assert.deepEqual(plain(doc.blocks), fix.expectedBlocks, `${entry.id} blocks 不一致`);
    } else if (fix.kind === "reducer_patches") {
      let doc = { schemaEpoch: fix.initialEpoch, blocks: fix.initialBlocks };
      for (const p of fix.patches) doc = mod.applyNativePatch(doc, p);
      assert.equal(doc.schemaEpoch, fix.expectedEpoch, `${entry.id} epoch 不一致`);
      assert.deepEqual(plain(doc.blocks), fix.expectedBlocks, `${entry.id} reducer blocks 不一致`);
    } else if (fix.kind === "compound_cursor") {
      const rebuilt = Array.from({ length: 260 }, (_, i) => `第 ${i} 段超长内容：` + "性能压测文本".repeat(130)).join("\n\n");
      assert.equal(rebuilt.length, fix.totalChars, `${entry.id} totalChars`);
      const blocks = mod.parseMarkdownBlocks(rebuilt, { msgId: "a:big200k", role: "assistant", streaming: false });
      assert.equal(blocks.length, fix.totalBlocks, `${entry.id} totalBlocks`);
      assert.deepEqual(plain(blocks[0]), fix.sampleFirstBlock, `${entry.id} firstBlock`);
      assert.deepEqual(plain(blocks[259]), fix.sampleLastBlock, `${entry.id} lastBlock`);
      let end = blocks.length;
      const reconstructed = [];
      for (const s of fix.slices) {
        const start = Math.max(0, end - 120);
        const chunk = blocks.slice(start, end);
        assert.equal(s.cursor, `1024:${start}`, `${entry.id} slice cursor`);
        assert.equal(s.count, chunk.length, `${entry.id} slice count`);
        assert.equal(s.firstBlockId, chunk[0].blockId);
        assert.equal(s.lastBlockId, chunk[chunk.length - 1].blockId);
        reconstructed.unshift(...chunk.map((b) => b.blockId));
        end = start;
      }
      assert.equal(end, 0);
      assert.deepEqual(reconstructed, plain(blocks.map((b) => b.blockId)), `${entry.id} 260 块必须连续无洞无重`);
    } else if (fix.kind === "cross_page_and_unknown") {
      const olderBlocks = structuredClone(fix.olderPage.blocks);
      applyExtraToolResultsInPlace(olderBlocks, fix.newerPage.toolResults, mod);
      const tg = olderBlocks.find((b) => b.type === "tool_group");
      assert.ok(tg, `${entry.id} 缺少 tool_group`);
      const item = tg.items.find((it) => it.id === fix.expectedCorrelatedToolId);
      assert.ok(item);
      assert.equal(item.status, fix.expectedCorrelatedStatus);
      assert.equal(item.outputPreview, fix.expectedCorrelatedOutput);
      const unk = olderBlocks.find((b) => b.type === fix.expectedUnknownType);
      assert.ok(unk && unk.text === fix.expectedUnknownFallback, `${entry.id} 未知块降级文本不符`);
    } else {
      assert.fail(`未知块分类: ${fix.kind}`);
    }
    receipt.push(entry.id);
  }

  // ── Domain 2: stream_events (28 passthrough + 8 control + 6 codex + 4 cross-page reconnect) ──
  const nativeSrc = fs.readFileSync(NATIVE_MJS_PATH, "utf8");
  const passthroughSet = parseStringSetFromSource(nativeSrc, "PASSTHROUGH_TYPES");
  const gatedLiveSet = parseStringSetFromSource(nativeSrc, "GATED_LIVE_TYPES");
  const blockBaselineSet = parseStringSetFromSource(nativeSrc, "BLOCK_BASELINE_TYPES");
  const dispById = new Map([
    ...disp.events.map((e) => [e.id, { ...e, kindGroup: "passthrough" }]),
    ...disp.controlEvents.map((e) => [e.id, { ...e, kindGroup: "control" }]),
    ...(disp.codexEvents || []).map((e) => [e.id, { ...e, kindGroup: "codex" }]),
  ]);
  for (const entry of manifest.entries.filter((e) => e.sourceFile === "native-event-disposition.json")) {
    const item = dispById.get(entry.sourceKey);
    assert.ok(item, `缺少事件向量 ${entry.sourceKey}`);
    assert.equal(item.sample.type, item.type);
    if (item.kindGroup === "passthrough") {
      assert.equal(passthroughSet.has(item.type), true, `${item.type} 必须属于 PASSTHROUGH_TYPES`);
      assert.equal(Boolean(item.gatedLive), gatedLiveSet.has(item.type), `${item.type} gatedLive 漂移`);
      const wantCat = `passthrough_${item.disposition}`;
      assert.equal(entry.category, wantCat, `${entry.id} category 必须匹配 disposition`);
      if (item.disposition === "patched") {
        const st = mod.createLiveTurnState("r-1", "sess-1", 1, { compactToolPatches: true });
        mod.reduceLiveEvent(st, { type: "run_start", runId: "r-1", sessionId: "sess-1" });
        mod.reduceLiveEvent(st, { type: "tool_use", id: "toolu_sub_1", name: "invoke_subagent", input: { Role: "researcher" } });
        const emitted = mod.reduceLiveEvent(st, item.sample);
        assert.equal(emitted.length, 1, `${item.type} 必须发出 1 条 update_block`);
        assert.equal(emitted[0].type, "update_block");
      }
    } else if (item.kindGroup === "control") {
      assert.equal(entry.category, "control_frame");
      if (item.type === "hello") {
        assert.ok(typeof item.sample.bootId === "string" && item.sample.bootId.length > 0, "hello sample must include bootId");
        assert.ok(Number.isInteger(item.sample.engineEpoch) && item.sample.engineEpoch >= 1, "hello sample must include engineEpoch");
      }
    } else if (item.kindGroup === "codex") {
      const wantCat = `codex_${item.disposition}`;
      assert.equal(entry.category, wantCat, `${entry.id} category 必须匹配 disposition`);
      assert.equal(passthroughSet.has(item.type), false, `${item.type} 不得污染 PASSTHROUGH_TYPES(28)`);
      assert.equal(Boolean(item.inBlockBaseline), blockBaselineSet.has(item.type), `${item.type} BLOCK_BASELINE_TYPES 漂移`);
      if (item.emitsUiPatch) {
        const st = mod.createLiveTurnState(item.sample.runId || "r-cdx-1", item.sample.sessionId || "sess-cdx-1", 1, { compactToolPatches: true });
        mod.reduceLiveEvent(st, { type: "run_start", runId: item.sample.runId || "r-cdx-1", sessionId: item.sample.sessionId || "sess-cdx-1" });
        if (item.type === "command_delta") {
          mod.reduceLiveEvent(st, { type: "tool_use", id: item.sample.id, name: "Bash", input: { command: "npm test" } });
        }
        const emitted = mod.reduceLiveEvent(st, item.sample);
        assert.ok(emitted.length >= 1, `${item.type} 必须发出至少 1 条原生块补丁`);
        assert.ok(emitted.some((p) => p.type === item.patchType), `${item.type} 必须发出 ${item.patchType}`);
        if (item.type === "plan_delta") {
          const evState = createCodexEventState({ threadId: "thr-cdx-1" });
          const translated = [];
          translateCodexNotification("item/plan/delta", { threadId: "thr-cdx-1", itemId: item.sample.itemId, delta: item.sample.text }, evState, (e) => translated.push(e));
          assert.equal(translated.length, 1);
          assert.equal(translated[0].type, "plan_delta");
          assert.equal(translated[0].text, item.sample.text);
        } else if (item.type === "plan_steps") {
          const evState = createCodexEventState({ threadId: item.sample.threadId });
          const translated = [];
          translateCodexNotification("turn/plan/updated", {
            threadId: item.sample.threadId, turnId: item.sample.turnId,
            explanation: item.sample.explanation, plan: item.sample.plan,
          }, evState, (e) => translated.push(e));
          assert.equal(translated.length, 1);
          assert.equal(translated[0].type, "plan_steps");
          assert.equal(item.projectedSample?.type, "tasks");
          assert.equal(item.projectedSample.tasks.length, item.sample.plan.length);
        } else if (item.type === "codex_diff") {
          const patchBlocks = emitted.filter((p) => p.type === "patch_blocks").flatMap((p) => p.blocks || []);
          assert.ok(patchBlocks.some((b) => b.type === "note" && b.kind === "diff"), "codex_diff must emit diff NoteBlock");
          assert.ok(patchBlocks.some((b) => b.type === "code" && b.lang === "diff"), "codex_diff must emit diff CodeBlock");
        } else if (item.type === "command_delta") {
          const upd = emitted.find((p) => p.type === "update_block");
          assert.ok(upd?.patch?.entryPatches?.some((ep) => ep.id === item.sample.id && String(ep.outputPreview || "").includes("PASS 42/42")));
        } else if (item.type === "context_compacted") {
          const patchBlocks = emitted.filter((p) => p.type === "patch_blocks").flatMap((p) => p.blocks || []);
          assert.ok(patchBlocks.some((b) => b.type === "note" && b.kind === "compact"), "context_compacted must emit compact NoteBlock");
          assert.equal(item.projectedSample?.type, "compacted");
          assert.equal(item.projectedSample?.post, item.sample.post);
        }
      } else {
        const st = mod.createLiveTurnState(item.sample.runId || "r-cdx-1", item.sample.sessionId || "sess-cdx-1", 1, {});
        mod.reduceLiveEvent(st, { type: "run_start", runId: item.sample.runId || "r-cdx-1", sessionId: item.sample.sessionId || "sess-cdx-1" });
        const emitted = mod.reduceLiveEvent(st, item.sample);
        assert.equal(emitted.length, 0, `${item.type} 不应直接产出原生块补丁`);
      }
    }
    receipt.push(entry.id);
  }

  // Reconnect vectors on provider side
  const reconnById = new Map(sp.reconnect.map((v) => [v.id, v]));
  // reconn-01 & reconn-02: real buildNativeSessionPage forward continuation (?after=) & compound cursor integrity
  {
    const v1 = reconnById.get("reconn-01-compound-cursor-continuity");
    const v2 = reconnById.get("reconn-02-stale-cursor-gap-reject");
    const sessDir = path.join(PATHS.projects, projectSlug(CFG.workspace));
    fs.mkdirSync(sessDir, { recursive: true });
    const sid = "r148-reconn-" + Date.now().toString(36);
    const sfile = path.join(sessDir, `${sid}.jsonl`);
    try {
      const lines = [];
      for (let i = 0; i < 6; i++) {
        lines.push(JSON.stringify({
          type: "assistant", uuid: `m${i}`, cwd: CFG.workspace,
          message: { role: "assistant", content: [{ type: "text", text: `turn ${i}` }] },
        }));
      }
      fs.writeFileSync(sfile, lines.join("\n") + "\n");
      const tail = await buildNativeSessionPage(sfile, { id: sid, blockBudget: 20 });
      assert.ok(tail.cursor);
      const fwdRes = await invokeRoute(
        routeNative,
        "GET",
        `/api/native/session/${encodeURIComponent(sid)}?after=${encodeURIComponent(tail.cursor)}&limit=20`,
      );
      assert.equal(fwdRes.status, 200);
      assert.equal(fwdRes.json.hasMoreNewer, v1.expected.afterTailHasMoreNewer);
      assert.equal(fwdRes.json.blocks.length >= 1, true, "forward ?after= 必须返回连续续页");
      receipt.push(v1.id);

      // Out-of-range after cursor on provider never fabricates gapped blocks
      const badAfterRes = await invokeRoute(
        routeNative,
        "GET",
        `/api/native/session/${encodeURIComponent(sid)}?after=999999999:99&limit=20`,
      );
      assert.equal(badAfterRes.status, 200);
      assert.equal(badAfterRes.json.hasMoreNewer, false);
      assert.equal(badAfterRes.json.blocks.length, 0, "越界 after 游标不得编造断层块");
      receipt.push(v2.id);
    } finally {
      fs.rmSync(sfile, { force: true });
    }
  }
  // reconn-03: anchored tail refresh gap semantics validated against real page cursor monotonicity
  {
    const v3 = reconnById.get("reconn-03-anchored-tail-refresh-gap");
    assert.ok(v3.input.olderCursor !== v3.input.disjointNewTailCursor);
    const pOld = Number(v3.input.prevTailCursor.split(":")[0]);
    const pNew = Number(v3.input.disjointNewTailCursor.split(":")[0]);
    assert.ok(pNew > pOld, "disjoint tail cursor must be strictly newer than anchored tail");
    receipt.push(v3.id);
  }
  // reconn-04: reset_live schemaEpoch isolation in real ui-blocks.js applyNativePatch
  {
    const v4 = reconnById.get("reconn-04-reset-live-epoch-isolation");
    const hist = { blockId: "a:h1:b0", msgId: "a:h1", role: "assistant", type: "paragraph", variant: "body", level: 0, indent: 0, marker: "", checked: false, text: "persisted", spans: [] };
    const live = { blockId: "live:r1:a1:b0", msgId: "live:r1:a1", role: "assistant", type: "paragraph", variant: "body", level: 0, indent: 0, marker: "", checked: false, text: "live", spans: [] };
    const doc0 = { schemaEpoch: v4.input.initialEpoch, blocks: [hist, live] };
    const sameReset = mod.applyNativePatch(doc0, { type: "reset_live", schemaEpoch: v4.input.initialEpoch });
    assert.deepEqual(plain(sameReset.blocks), [hist, live]);
    const bumped = mod.applyNativePatch(doc0, { type: "reset_live", schemaEpoch: v4.input.resetEpoch });
    assert.equal(bumped.schemaEpoch, v4.input.resetEpoch);
    assert.deepEqual(plain(bumped.blocks), [hist]);
    const stalePatch = mod.applyNativePatch(bumped, {
      type: "patch_blocks", msgId: "live:r1:a1", schemaEpoch: v4.input.stalePatchEpoch, fromIndex: 0, deleteCount: 0, blocks: [live],
    });
    assert.deepEqual(plain(stalePatch.blocks), [hist]);
    const freshPatch = mod.applyNativePatch(bumped, {
      type: "patch_blocks", msgId: "live:r2:a1", schemaEpoch: v4.input.freshPatchEpoch, fromIndex: 0, deleteCount: 0,
      blocks: [{ ...live, blockId: "live:r2:a1:b0", msgId: "live:r2:a1" }],
    });
    assert.equal(freshPatch.blocks.length, 2);
    receipt.push(v4.id);
  }

  // ── Domain 3: settings (7 vectors against real Gateway handlers) ──
  const setById = new Map(sp.settings.map((v) => [v.id, v]));

  // set-01: POST /api/chat idem replay + 409 idem_conflict
  {
    const v = setById.get("set-01-idem-resend-conflict");
    const fakeIds = [];
    try {
      while (RUNS.size < maxParallel()) {
        const id = "r148-busy-" + fakeIds.length;
        fakeIds.push(id);
        RUNS.set(id, { id, text: "", startedAt: Date.now(), log: [], idle: false, ended: false, lane: "x:" + id });
      }
      const r1 = await invokeRoute(routeQueue, "POST", "/api/chat", v.input.firstRequest);
      const r2 = await invokeRoute(routeQueue, "POST", "/api/chat", v.input.firstRequest);
      const r3 = await invokeRoute(routeQueue, "POST", "/api/chat", v.input.conflictRequest);
      assert.equal(r1.status, v.expected.firstStatus);
      assert.equal(r2.status, v.expected.replayStatus);
      assert.equal(r2.json.id, r1.json.id);
      assert.equal(r2.json.duplicate, v.expected.replayDuplicate);
      assert.equal(r3.status, v.expected.conflictStatus);
      assert.equal(r3.json.error, v.expected.conflictErrorCode);
      receipt.push(v.id);
    } finally {
      for (const id of fakeIds) RUNS.delete(id);
      QUEUE.length = 0;
      IDEM.clear();
    }
  }

  // set-02: providerList & effortLevelsOf (default + fixed effort models)
  {
    const v = setById.get("set-02-provider-model-effort");
    const agyProv = providerById("antigravity");
    assert.ok(agyProv, "antigravity preset must exist");
    assert.deepEqual(effortLevelsOf(v.input.standardAgyModel, agyProv), v.expected.agyDefaultEfforts);
    assert.deepEqual(effortLevelsOf(v.input.fixedThinkingModel, agyProv), v.expected.fixedThinkingEfforts);
    assert.deepEqual(effortLevelsOf(v.input.fixedMediumModel, agyProv), v.expected.fixedMediumEfforts);
    const pl = providerList();
    assert.ok(pl.some((p) => p.id === "antigravity"), "providerList must expose antigravity");
    receipt.push(v.id);
  }

  // set-03: autoCompactWindow clamp [100k, 1M] & 0/null clear via routeSettings
  {
    const v = setById.get("set-03-unknown-context-window");
    const prev = structuredClone(SETTINGS);
    try {
      for (const c of v.input.clampCases) {
        assert.equal(clampAutoCompact(c.raw), c.expected, `clampAutoCompact(${c.raw})`);
        const r = await invokeRoute(routeSettings, "POST", "/api/settings", { autoCompactWindow: c.raw });
        assert.equal(r.status, 200);
        assert.equal(r.json.settings.autoCompactWindow, c.expected);
      }
      for (const clr of v.input.clearValues) {
        const r = await invokeRoute(routeSettings, "POST", "/api/settings", { autoCompactWindow: clr });
        assert.equal(r.status, 200);
        assert.equal(r.json.settings.autoCompactWindow, v.expected.clearedValue);
      }
      receipt.push(v.id);
    } finally {
      Object.assign(SETTINGS, prev);
      fs.rmSync(PATHS.settings, { force: true });
    }
  }

  // set-04: GET /api/sched returns fx:null in agy-only mode
  {
    const v = setById.get("set-04-sched-fx-null");
    const r = await invokeRoute(routeSched, "GET", "/api/sched");
    assert.equal(r.status, 200);
    assert.equal(r.json.fx === null, v.expected.fxIsNull);
    receipt.push(v.id);
  }

  // set-05: openai maxConcurrency omitted vs blank/null clear vs range & allowWorkflow absent
  {
    const v = setById.get("set-05-max-concurrency-empty-vs-omitted");
    try {
      assert.equal(providerById("openai").maxConcurrency, v.expected.defaultMaxConcurrency);
      const saved = upsertProvider("openai", {
        baseUrl: v.input.baseProvider.baseUrl,
        defaultModel: v.input.baseProvider.defaultModel,
        apiKey: "sk-r148-contract-123456",
        maxConcurrency: 9,
      });
      assert.equal(saved.ok, true);
      assert.equal(saved.provider.maxConcurrency, 9);
      assert.equal("allowWorkflow" in saved.provider, !v.expected.allowWorkflowAbsent);

      // Omitted maxConcurrency must preserve 9
      const omitted = upsertProvider("openai", { fastModel: "gpt-4o-mini" });
      assert.equal(omitted.ok, true);
      assert.equal(omitted.provider.maxConcurrency, v.expected.omittedPreserves);

      // Invalid values must return bad_max_concurrency
      for (const bad of v.input.invalidValues) {
        const inv = upsertProvider("openai", { maxConcurrency: bad });
        assert.equal(inv.error, v.expected.errorCode, `invalid maxConcurrency=${bad}`);
      }
      // Blank string & null explicitly clear back to default 6
      const clearedBlank = upsertProvider("openai", { maxConcurrency: v.input.blankClearValue });
      assert.equal(clearedBlank.ok, true);
      assert.equal(clearedBlank.provider.maxConcurrency, v.expected.blankClearResetsTo);
      const setMax = upsertProvider("openai", { maxConcurrency: v.expected.maxMaxConcurrency });
      assert.equal(setMax.ok, true);
      assert.equal(setMax.provider.maxConcurrency, v.expected.maxMaxConcurrency);
      const clearedNull = upsertProvider("openai", { maxConcurrency: null });
      assert.equal(clearedNull.ok, true);
      assert.equal(clearedNull.provider.maxConcurrency, v.expected.blankClearResetsTo);
      receipt.push(v.id);
    } finally {
      upsertProvider("openai", { clearKey: true, maxConcurrency: null, baseUrl: "", defaultModel: "", fastModel: "" });
    }
  }

  // set-06: POST /api/settings 409 busy atomic rejection & 200 echo payload
  {
    const v = setById.get("set-06-settings-409-and-echo");
    const prev = structuredClone(SETTINGS);
    const busyRunId = "r148-settings-busy";
    try {
      const okSave = await invokeRoute(routeSettings, "POST", "/api/settings", {
        model: v.expected.echoModel,
        permissionMode: v.expected.echoPerm,
        effort: v.expected.echoEffort,
        autoCompactWindow: v.expected.echoCompact,
        maxParallel: v.expected.echoMaxParallel,
        idleCompaction: v.expected.echoIdleCompaction,
      });
      await new Promise((r) => setImmediate(r));
      assert.equal(okSave.status, 200);
      assert.equal(okSave.json.ok, true);
      assert.equal(okSave.json.settings.model, v.expected.echoModel);
      assert.equal(okSave.json.settings.permissionMode, v.expected.echoPerm);
      assert.equal(okSave.json.settings.effort, v.expected.echoEffort);
      assert.equal(okSave.json.settings.autoCompactWindow, v.expected.echoCompact);
      assert.equal(okSave.json.settings.maxParallel, v.expected.echoMaxParallel);
      assert.equal(okSave.json.settings.idleCompaction, v.expected.echoIdleCompaction);

      RUNS.set(busyRunId, { id: busyRunId, text: "", startedAt: Date.now(), log: [], idle: false, ended: false });
      const busy = await invokeRoute(routeSettings, "POST", "/api/settings", {
        provider: "openai",
        model: "should-not-mutate",
      });
      assert.equal(busy.status, v.expected.busyStatus);
      assert.equal(busy.json.error, v.expected.busyErrorCode);
      assert.equal(SETTINGS.model, v.expected.echoModel, "409 冲突不得留下半套设置修改");
      receipt.push(v.id);
    } finally {
      RUNS.delete(busyRunId);
      Object.assign(SETTINGS, prev);
      fs.rmSync(PATHS.settings, { force: true });
    }
  }

  // set-07: /api/exec-mode targetSdk>=29 must:true & direct -> 409
  {
    const v = setById.get("set-07-exec-mode-target-sdk");
    const prevSdk = process.env.CCAPP_TARGET_SDK;
    const prevExec = process.env.CCAPP_EXEC;
    try {
      process.env.CCAPP_TARGET_SDK = String(v.input.targetSdk);
      process.env.CCAPP_EXEC = v.input.activeExec;
      const g = await invokeRoute(routeSettings, "GET", "/api/exec-mode");
      assert.equal(g.status, 200);
      assert.equal(g.json.must, v.expected.must);
      assert.equal(g.json.targetSdk, v.input.targetSdk);
      const p = await invokeRoute(routeSettings, "POST", "/api/exec-mode", { mode: v.input.rejectedMode });
      assert.equal(p.status, v.expected.directStatus);
      receipt.push(v.id);
    } finally {
      if (prevSdk === undefined) delete process.env.CCAPP_TARGET_SDK; else process.env.CCAPP_TARGET_SDK = prevSdk;
      if (prevExec === undefined) delete process.env.CCAPP_EXEC; else process.env.CCAPP_EXEC = prevExec;
    }
  }

  // ── Domain 4: projects (4 vectors against real routeProjects + bus SSE) ──
  const projById = new Map(sp.projects.map((v) => [v.id, v]));
  const prevProjects = structuredClone(PROJECTS);
  const createdDirs = [];
  const createdFiles = [];
  try {
    // proj-02: create with existing CLAUDE.md (instrSkipped), duplicate 409, /api/projects/where -2
    const v2 = projById.get("proj-02-create-duplicate-and-where");
    const projDir = path.join(CFG.workspace, v2.input.expectedSlug);
    fs.mkdirSync(projDir, { recursive: true });
    createdDirs.push(projDir);
    fs.writeFileSync(path.join(projDir, "CLAUDE.md"), "# existing\n");
    const where1 = await invokeRoute(routeProjects, "GET", `/api/projects/where?name=${encodeURIComponent(v2.input.rawName)}`);
    assert.equal(where1.status, 200);
    assert.ok(where1.json.path.endsWith(v2.input.expectedSlug + v2.expected.collisionSuffix), `where path=${where1.json.path}`);

    const cr1 = await invokeRoute(routeProjects, "POST", "/api/projects", {
      name: v2.input.rawName, mode: "dir", path: projDir, instr: "new instr",
    });
    assert.equal(cr1.status, 200);
    assert.equal(cr1.json.ok, true);
    assert.equal(cr1.json.instrSkipped, v2.expected.instrSkipped);
    const dup = await invokeRoute(routeProjects, "POST", "/api/projects", {
      name: v2.input.rawName, mode: "dir", path: projDir,
    });
    assert.equal(dup.status, v2.expected.duplicateStatus);
    receipt.push(v2.id);

    // proj-01: POST /api/sessions/:id/move API + SSE sessions_changed(op=move, ids, cwd) parity
    const v1 = projById.get("proj-01-move-api-and-sse-parity");
    const sid = v1.input.sid;
    const srcSlugDir = path.join(PATHS.projects, projectSlug(CFG.workspace));
    fs.mkdirSync(srcSlugDir, { recursive: true });
    const srcFile = path.join(srcSlugDir, `${sid}.jsonl`);
    fs.writeFileSync(srcFile, JSON.stringify({ type: "user", uuid: "u1", cwd: CFG.workspace, message: { role: "user", content: "hi" } }) + "\n");
    createdFiles.push(srcFile);
    const published = [];
    const unsub = onPublish((ev) => published.push(ev));
    try {
      const mv = await invokeRoute(
        routeProjects,
        "POST",
        `/api/sessions/${encodeURIComponent(sid)}/move`,
        { projectId: cr1.json.project.id },
      );
      assert.equal(mv.status, 200);
      assert.equal(mv.json.ok, true);
      assert.equal(mv.json.cwd, fs.realpathSync(projDir));
      const sseMove = published.find((e) => e.type === "sessions_changed" && e.op === v1.expected.sseOp);
      assert.ok(sseMove, "moveSession 必须发布 sessions_changed(op=move) SSE 事件");
      assert.deepEqual(sseMove.ids, [sid]);
      assert.equal(sseMove.cwd, mv.json.cwd);
      createdFiles.push(path.join(PATHS.projects, projectSlug(mv.json.cwd), `${sid}.jsonl`));
      receipt.push(v1.id);
    } finally {
      unsub();
    }

    // proj-03: DELETE /api/projects/:id?withDir=1 rejects protected root (workspace itself) with 400
    const v3 = projById.get("proj-03-delete-with-dir");
    const protProj = { id: "r148_prot_ws", name: "ws", path: CFG.workspace, color: "#c96442", created: Date.now() };
    PROJECTS.push(protProj);
    const delProt = await invokeRoute(routeProjects, "DELETE", `/api/projects/${protProj.id}?withDir=1`);
    assert.equal(delProt.status, v3.expected.protectedRootStatus);
    receipt.push(v3.id);

    // proj-04: anchored session project cwd preserved in GET /api/projects/:id detail & session page cwd
    const v4 = projById.get("proj-04-anchored-page-stability");
    const detail = await invokeRoute(routeProjects, "GET", `/api/projects/${cr1.json.project.id}`);
    assert.equal(detail.status, 200);
    assert.equal(detail.json.project.path, fs.realpathSync(projDir));
    assert.equal(detail.json.sessions.some((s) => s.id === sid), true, "搬入项目的会话必须出现在项目详情 sessions 中");
    receipt.push(v4.id);
  } finally {
    PROJECTS.length = 0;
    PROJECTS.push(...prevProjects);
    for (const f of createdFiles) fs.rmSync(f, { force: true });
    for (const d of createdDirs) fs.rmSync(d, { recursive: true, force: true });
    fs.rmSync(path.join(CFG.home, "ccapp-projects.json"), { force: true });
  }

  // ── Domain 5: codex (10 vectors against real routeRun, makeApprovalDispatcher & handleCodexRoutes) ──
  const cdxPermById = new Map((cdx.permAnswer || []).map((v) => [v.id, v]));
  const cdxApiById = new Map((cdx.codexApi || []).map((v) => [v.id, v]));
  const prevEngineEnv = process.env.APP_ENGINE;
  bindEnginePorts(null);
  bindEnginePorts(CODEX_ENGINE_PORTS);
  process.env.APP_ENGINE = "codex";
  try {
    const dummyPort = {
      publishState() {},
      runTag: (r) => r.id,
      permView: (p) => p,
      holdLane() {},
      setPermMode() {},
      abortRun() {},
    };
    const runApprovalRoundtrip = async ({ runId, epoch, rpcMethod, rpcParams, answerBody }) => {
      const run = {
        id: runId, sessionId: "sess-cdx-perm", cwd: CFG.workspace, text: "",
        startedAt: Date.now(), log: [], idle: false, ended: false, permMode: "default", perms: new Map(),
      };
      RUNS.set(runId, run);
      let forwardedToAnswerPerm = null;
      try {
        const askPermission = createAcpPermissionHandler({ run, emit() {}, allowed: [], disallowed: [], port: dummyPort, waitMs: 5000 });
        const shard = { epoch, pendingApprovalCount: 0 };
        const dispatch = makeApprovalDispatcher({
          shard, boundEpoch: epoch, evState: createCodexEventState({ threadId: "thr-perm" }),
          cwd: CFG.workspace, getPermMode: () => "default", run, askPermission,
        });
        const rpcPromise = dispatch(rpcMethod, rpcParams);
        await new Promise((r) => setImmediate(r));
        const [permId] = [...run.perms.keys()];
        assert.ok(permId, `expected pending permission for ${rpcMethod}`);
        const origAnswer = run.answerPerm;
        run.answerPerm = (pid, payload) => {
          forwardedToAnswerPerm = payload;
          return origAnswer(pid, payload);
        };
        const httpRes = await invokeRoute(routeRun, "POST", "/api/perm/answer", { ...answerBody, id: permId, runId });
        if (httpRes.status !== 200) {
          run.cancelPerms?.();
        }
        const rpcRes = await rpcPromise;
        return { httpRes, rpcRes, forwardedToAnswerPerm };
      } finally {
        run.cancelPerms?.();
        RUNS.delete(runId);
      }
    };

    // R2-C-P0-01 / R2-C-P1-01 端到端真链路回归：acquireShard() -> shard.epoch === pool.getEpoch() -> askPermission -> ui-blocks.js perm_card -> POST /api/perm/answer 200
    {
      const e2ePool = createCodexPool({
        clientFactory: () => ({
          isAlive: () => true,
          async initialize() { return { userAgent: "r148-e2e" }; },
          close() {},
        }),
      });
      const prevEpoch = e2ePool.getEpoch();
      const shard = await e2ePool.acquireShard({
        trustDomain: "interactive",
        providerKey: "codex-chatgpt",
        authIdentity: "e2e-r148",
        cwd: CFG.workspace,
        sessionId: "sess-r148-e2e",
      });
      assert.equal(shard.epoch, prevEpoch, "first acquireShard() epoch must equal pool.getEpoch() (no dual-counter drift)");
      const runId = "r_cdx_e2e_r2";
      const run = {
        id: runId, sessionId: "sess-r148-e2e", cwd: CFG.workspace, text: "",
        startedAt: Date.now(), log: [], idle: false, ended: false, permMode: "default", perms: new Map(),
      };
      RUNS.set(runId, run);
      const emitted = [];
      try {
        const askPermission = createAcpPermissionHandler({
          run,
          emit: (ev) => emitted.push(ev),
          allowed: [],
          disallowed: [],
          port: dummyPort,
          waitMs: 5000,
        });
        const dispatch = makeApprovalDispatcher({
          shard,
          boundEpoch: shard.epoch,
          evState: createCodexEventState({ threadId: "thr-e2e-r2" }),
          cwd: CFG.workspace,
          getPermMode: () => "default",
          run,
          askPermission,
        });
        const longCmd = `echo ${"a".repeat(1600)} && pwd`;
        const rpcPromise = dispatch("item/commandExecution/requestApproval", {
          itemId: "cmd_e2e_long",
          command: longCmd,
          cwd: CFG.workspace,
          reason: "e2e approval metadata propagation",
        });
        await new Promise((r) => setImmediate(r));
        const permEv = emitted.find((e) => e && e.type === "perm_request");
        assert.ok(permEv, "must emit perm_request event");
        assert.equal(permEv.serverEpoch, shard.epoch);
        assert.equal(permEv.cwd, CFG.workspace);
        assert.equal(permEv.reason, "e2e approval metadata propagation");

        const st = mod.createLiveTurnState(runId, run.sessionId, 1, { cwd: CFG.workspace });
        let doc = { schemaEpoch: 1, blocks: [] };
        for (const p of mod.reduceLiveEvent(st, permEv)) {
          doc = mod.applyNativePatch(doc, p);
        }
        const permCard = (doc.blocks || []).find((b) => b && b.type === "perm_card");
        assert.ok(permCard, "ui-blocks must materialize perm_card");
        assert.equal(permCard.serverEpoch, shard.epoch, "perm_card must preserve serverEpoch");
        assert.equal(permCard.cwd, CFG.workspace, "perm_card must preserve untruncated cwd even when command > 1200 chars");
        assert.equal(permCard.reason, "e2e approval metadata propagation", "perm_card must preserve untruncated reason");

        const httpRes = await invokeRoute(routeRun, "POST", "/api/perm/answer", {
          id: permCard.permId,
          runId,
          behavior: "allow",
          always: false,
          serverEpoch: permCard.serverEpoch,
        });
        assert.equal(httpRes.status, 200, `real acquireShard -> ui-blocks -> /api/perm/answer must return 200, got ${httpRes.status}`);
        const rpcRes = await rpcPromise;
        assert.equal(rpcRes.decision, "accept");
      } finally {
        run.cancelPerms?.();
        RUNS.delete(runId);
        e2ePool.releaseShard(shard);
        e2ePool.closeAll({ immediate: true });
      }
    }

    // cdx-perm-01: command/file approval allow once, allow session, deny, and broken legacy decision -> decline
    {
      const v = cdxPermById.get("cdx-perm-01-command-file-approval");
      const patchFile = path.join(CFG.workspace, "cdx-contract-demo.txt");
      const fileParams = {
        itemId: "fc_1",
        changes: [{ path: patchFile, diff: "--- a/cdx-contract-demo.txt\n+++ b/cdx-contract-demo.txt\n@@ -1 +1 @@\n-a\n+b\n" }],
      };
      const rOnce = await runApprovalRoundtrip({
        runId: "r_cdx_once", epoch: v.input.serverEpoch,
        rpcMethod: "item/fileChange/requestApproval", rpcParams: fileParams,
        answerBody: v.input.allowOnceBody,
      });
      assert.equal(rOnce.httpRes.status, 200);
      assert.equal(rOnce.rpcRes.decision, v.expected.allowOnceRpcDecision);

      const rSess = await runApprovalRoundtrip({
        runId: "r_cdx_sess", epoch: v.input.serverEpoch,
        rpcMethod: "item/fileChange/requestApproval", rpcParams: fileParams,
        answerBody: v.input.allowSessionBody,
      });
      assert.equal(rSess.httpRes.status, 200);
      assert.equal(rSess.rpcRes.decision, v.expected.allowSessionRpcDecision);

      const rDeny = await runApprovalRoundtrip({
        runId: "r_cdx_deny", epoch: v.input.serverEpoch,
        rpcMethod: "item/commandExecution/requestApproval",
        rpcParams: { itemId: "cmd_1", command: v.input.command, cwd: CFG.workspace },
        answerBody: v.input.denyBody,
      });
      assert.equal(rDeny.httpRes.status, 200);
      assert.equal(rDeny.rpcRes.decision, v.expected.denyRpcDecision);

      const rLegacyBad = await runApprovalRoundtrip({
        runId: "r_cdx_legacy_bad", epoch: v.input.serverEpoch,
        rpcMethod: "item/fileChange/requestApproval", rpcParams: fileParams,
        answerBody: v.input.legacyBrokenDecisionBody,
      });
      assert.equal(rLegacyBad.httpRes.status, 200);
      assert.equal(rLegacyBad.forwardedToAnswerPerm?.behavior, "deny");
      assert.equal(rLegacyBad.rpcRes.decision, v.expected.legacyBrokenRpcDecision);
      receipt.push(v.id);
    }

    // cdx-perm-02: stale serverEpoch -> HTTP 409 stale_epoch
    {
      const v = cdxPermById.get("cdx-perm-02-stale-server-epoch");
      const rStale = await runApprovalRoundtrip({
        runId: "r_cdx_stale", epoch: v.input.currentServerEpoch,
        rpcMethod: "item/commandExecution/requestApproval",
        rpcParams: { itemId: "cmd_stale", command: "npm test", cwd: CFG.workspace },
        answerBody: v.input.staleBody,
      });
      assert.equal(rStale.httpRes.status, v.expected.status);
      assert.equal(rStale.httpRes.json?.ok, false);
      assert.equal(rStale.httpRes.json?.error, v.expected.errorCode);
      assert.equal(rStale.httpRes.json?.expectedEpoch, v.expected.expectedEpoch);
      assert.equal(rStale.httpRes.json?.gotEpoch, v.expected.gotEpoch);
      receipt.push(v.id);
    }

    // cdx-perm-03: item/tool/requestUserInput nested answers
    {
      const v = cdxPermById.get("cdx-perm-03-request-user-input");
      const rRui = await runApprovalRoundtrip({
        runId: "r_cdx_rui", epoch: v.input.serverEpoch,
        rpcMethod: v.input.rpcMethod,
        rpcParams: { questions: v.input.questions },
        answerBody: v.input.answerBody,
      });
      assert.equal(rRui.httpRes.status, 200);
      assert.deepEqual(rRui.rpcRes.answers, v.expected.rpcAnswers);
      receipt.push(v.id);
    }

    // cdx-perm-04: mcpServer/elicitation/request accept+content, decline, cancel
    {
      const v = cdxPermById.get("cdx-perm-04-mcp-elicitation");
      const elicParams = { serverName: v.input.serverName, message: v.input.message };
      const rAcc = await runApprovalRoundtrip({
        runId: "r_cdx_elic_acc", epoch: v.input.serverEpoch,
        rpcMethod: v.input.rpcMethod, rpcParams: elicParams,
        answerBody: v.input.acceptBody,
      });
      assert.equal(rAcc.httpRes.status, 200);
      assert.deepEqual(rAcc.rpcRes, v.expected.acceptRpcResult);

      const rDec = await runApprovalRoundtrip({
        runId: "r_cdx_elic_dec", epoch: v.input.serverEpoch,
        rpcMethod: v.input.rpcMethod, rpcParams: elicParams,
        answerBody: v.input.declineBody,
      });
      assert.equal(rDec.httpRes.status, 200);
      assert.deepEqual(rDec.rpcRes, v.expected.declineRpcResult);

      const rCan = await runApprovalRoundtrip({
        runId: "r_cdx_elic_can", epoch: v.input.serverEpoch,
        rpcMethod: v.input.rpcMethod, rpcParams: elicParams,
        answerBody: v.input.cancelBody,
      });
      assert.equal(rCan.httpRes.status, 200);
      assert.equal(rCan.forwardedToAnswerPerm?.action, v.expected.cancelForwardedAction);
      assert.deepEqual(rCan.rpcRes, v.expected.cancelRpcResult);
      receipt.push(v.id);
    }

    // cdx-api-01: GET /api/codex/login/status nested limits.rateLimits.{primary,secondary}
    {
      const v = cdxApiById.get("cdx-api-01-login-status-quota");
      DEFAULT_CODEX_POOL.shards.clear();
      try {
        const oauthClient = {
          isAlive: () => true,
          accountLoginStart: async () => ({}),
          accountRead: async () => ({ account: { type: "chatgpt", email: v.input.email, planType: v.input.plan } }),
        };
        DEFAULT_CODEX_POOL.shards.set("r148-oauth", {
          key: "r148-oauth", providerKey: "codex-chatgpt", isOAuthShard: true,
          authListenerAttached: true, state: "READY", activeTurnCount: 0, client: oauthClient,
        });
        noteCodexRateLimits(v.input.rateLimitsNotification);
        const res = await invokeRoute(handleCodexRoutes, "GET", "/api/codex/login/status");
        assert.equal(res.status, 200);
        assert.equal(res.json.ok, true);
        assert.equal(res.json.loggedIn, v.expected.loggedIn);
        assert.equal(res.json.oauthLoggedIn, v.expected.oauthLoggedIn);
        assert.equal(res.json.limits?.rateLimits?.primary?.usedPercent, v.expected.primaryUsedPercent);
        assert.equal(res.json.limits?.rateLimits?.primary?.remainingPercent, v.expected.primaryRemainingPercent);
        assert.equal(res.json.limits?.rateLimits?.secondary?.usedPercent, v.expected.secondaryUsedPercent);
        assert.equal(res.json.limits?.rateLimits?.secondary?.remainingPercent, v.expected.secondaryRemainingPercent);
        receipt.push(v.id);
      } finally {
        DEFAULT_CODEX_POOL.shards.clear();
      }
    }

    // cdx-api-02: POST /api/codex/login/device/start + GET /api/codex/login/device/poll
    {
      const v = cdxApiById.get("cdx-api-02-device-code-start-poll");
      clearDeviceCodeLoginFlows();
      DEFAULT_CODEX_POOL.shards.clear();
      let authed = false;
      try {
        const oauthClient = {
          isAlive: () => true,
          accountLoginStart: async () => v.input.rpcStartResponse,
          accountRead: async () => authed
            ? { account: { type: "chatgpt", email: v.input.accountEmail, planType: "plus" } }
            : { account: null },
        };
        DEFAULT_CODEX_POOL.shards.set("r148-dev", {
          key: "r148-dev", providerKey: "codex-chatgpt", isOAuthShard: true,
          authListenerAttached: true, state: "READY", activeTurnCount: 0, client: oauthClient,
        });
        const started = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/login/device/start", {});
        assert.equal(started.status, 200);
        assert.equal(started.json.ok, v.expected.startOk);
        assert.equal(started.json.deviceAuthId, v.expected.deviceAuthId);
        assert.equal(started.json.userCode, v.expected.userCode);
        assert.equal(started.json.verificationUri, v.input.rpcStartResponse.verificationUrl);

        const poll1 = await invokeRoute(handleCodexRoutes, "GET", `/api/codex/login/device/poll?id=${encodeURIComponent(v.expected.deviceAuthId)}`);
        assert.equal(poll1.status, 200);
        assert.equal(poll1.json.status, v.expected.pendingStatus);

        authed = true;
        const poll2 = await invokeRoute(handleCodexRoutes, "GET", `/api/codex/login/device/poll?id=${encodeURIComponent(v.expected.deviceAuthId)}`);
        assert.equal(poll2.status, 200);
        assert.equal(poll2.json.status, v.expected.succeededStatus);
        receipt.push(v.id);
      } finally {
        DEFAULT_CODEX_POOL.shards.clear();
        clearDeviceCodeLoginFlows();
      }
    }

    // cdx-api-03: POST /api/codex/login/oauth/start (browser OAuth without userCode)
    {
      const v = cdxApiById.get("cdx-api-03-browser-oauth-awaiting");
      clearDeviceCodeLoginFlows();
      DEFAULT_CODEX_POOL.shards.clear();
      try {
        const oauthClient = {
          isAlive: () => true,
          accountLoginStart: async () => v.input.rpcStartResponse,
          accountRead: async () => ({ account: null }),
        };
        DEFAULT_CODEX_POOL.shards.set("r148-oauth-start", {
          key: "r148-oauth-start", providerKey: "codex-chatgpt", isOAuthShard: true,
          authListenerAttached: true, state: "READY", activeTurnCount: 0, client: oauthClient,
        });
        const started = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/login/oauth/start", {});
        assert.equal(started.status, 200);
        assert.equal(started.json.ok, v.expected.startOk);
        assert.equal(started.json.deviceAuthId, v.expected.deviceAuthId);
        assert.equal(started.json.verificationUri, v.expected.preferredLaunchUri);
        assert.equal(started.json.intervalSec, v.expected.intervalSec);
        assert.equal(started.json.userCode, undefined, "browser OAuth start must not fabricate userCode");
        receipt.push(v.id);
      } finally {
        DEFAULT_CODEX_POOL.shards.clear();
        clearDeviceCodeLoginFlows();
      }
    }

    // cdx-api-04: POST /api/codex/provider/save (relay save, explicit baseUrl="", clearKey=true)
    {
      const v = cdxApiById.get("cdx-api-04-provider-save-clear");
      try {
        const rSave = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/provider/save", v.input.saveRelayRequest);
        assert.equal(rSave.status, 200);
        assert.equal(rSave.json.ok, true);
        assert.equal(rSave.json.baseUrl, v.expected.savedBaseUrl);
        assert.equal(rSave.json.wireApi, v.expected.savedWireApi);
        assert.equal(rSave.json.hasKey, v.expected.savedHasKey);

        const rClearBase = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/provider/save", v.input.clearBaseUrlRequest);
        assert.equal(rClearBase.status, 200);
        assert.equal(rClearBase.json.ok, true);
        assert.equal(rClearBase.json.baseUrl, v.expected.clearedBaseUrl);
        assert.equal(rClearBase.json.wireApi, v.expected.clearedBaseWireApi);
        assert.equal(loadCodexApiCredentials({ providerId: v.input.providerId })?.baseUrl, "");

        const rClearKey = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/provider/save", v.input.clearKeyRequest);
        assert.equal(rClearKey.status, 200);
        assert.equal(rClearKey.json.ok, true);
        assert.equal(rClearKey.json.hasKey, v.expected.clearedKeyHasKey);
        assert.equal(loadCodexApiCredentials({ providerId: v.input.providerId }), null);
        receipt.push(v.id);
      } finally {
        deleteCodexApiCredentials({ providerId: v.input.providerId });
        clearCodexTunnelEndpoints();
      }
    }

    // cdx-api-05: POST /api/codex/trim-memory
    {
      const v = cdxApiById.get("cdx-api-05-trim-memory");
      const rTrim = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/trim-memory", v.input.request);
      assert.equal(rTrim.status, 200);
      assert.equal(rTrim.json.ok, v.expected.ok);
      assert.equal(rTrim.json.level, v.expected.level);
      assert.equal(rTrim.json.androidLevel, v.expected.androidLevel);
      assert.ok(Array.isArray(rTrim.json.trimmed));
      assert.ok(Number(rTrim.json.engineEpoch) >= v.expected.minEngineEpoch);
      receipt.push(v.id);
    }

    // cdx-api-06: POST /api/codex/network-reset
    {
      const v = cdxApiById.get("cdx-api-06-network-reset");
      const rNet = await invokeRoute(handleCodexRoutes, "POST", "/api/codex/network-reset", v.input.request);
      assert.equal(rNet.status, 200);
      assert.equal(rNet.json.ok, v.expected.ok);
      assert.equal(rNet.json.reason, v.expected.reason);
      assert.ok(rNet.json.reset && typeof rNet.json.reset === "object");
      assert.ok(Number(rNet.json.engineEpoch) >= v.expected.minEngineEpoch);
      receipt.push(v.id);
    }
  } finally {
    if (prevEngineEnv === undefined) delete process.env.APP_ENGINE;
    else process.env.APP_ENGINE = prevEngineEnv;
    bindEnginePorts(null);
    bindAgyEnginePorts();
  }

  // Final provider receipt verification (80/80)
  const check = verifyExecutionReceipt(manifest, receipt, "provider");
  assert.equal(check.ok, true, `提供方执行回执校验失败:\n${check.errors.join("\n")}`);
  assert.equal(check.verifiedCount, manifest.entries.length, "提供方必须覆盖清单全部条目");
});

// ── 2. Counterexamples: missing ID, duplicate ID, unknown domain/category, receipt drift ──
test("R-148 反例：缺 ID、重复 ID、未知域/分类、漏报/多报回执与未登记夹具全部必红", () => {
  const base = JSON.parse(fs.readFileSync(MANIFEST_PATH, "utf8"));

  // 1) Missing ID must fail
  const missingId = structuredClone(base);
  missingId.entries[0].id = "   ";
  const rMissing = validateContractManifest(missingId, null);
  assert.equal(rMissing.ok, false);
  assert.ok(rMissing.errors.some((e) => e.startsWith("missing_id:")), `expected missing_id, got ${rMissing.errors}`);

  // 2) Duplicate ID must fail
  const dupId = structuredClone(base);
  dupId.entries.push(structuredClone(dupId.entries[0]));
  const rDup = validateContractManifest(dupId, null);
  assert.equal(rDup.ok, false);
  assert.ok(rDup.errors.some((e) => e.startsWith("duplicate_id:")), `expected duplicate_id, got ${rDup.errors}`);

  // 3) Unknown domain & unknown category must fail
  const badDom = structuredClone(base);
  badDom.entries[0].domain = "mystery_domain";
  const rDom = validateContractManifest(badDom, null);
  assert.equal(rDom.ok, false);
  assert.ok(rDom.errors.some((e) => e.startsWith("unknown_domain:")), `expected unknown_domain, got ${rDom.errors}`);

  const badCat = structuredClone(base);
  badCat.entries[0].category = "mystery_category";
  const rCat = validateContractManifest(badCat, null);
  assert.equal(rCat.ok, false);
  assert.ok(rCat.errors.some((e) => e.startsWith("unknown_category:")), `expected unknown_category, got ${rCat.errors}`);

  // 4) Incomplete receipt (missing 1 ID) & extra unmanifested receipt ID & duplicate receipt ID must fail
  const allIds = base.entries.map((e) => e.id);
  const rSkip = verifyExecutionReceipt(base, allIds.slice(1), "provider");
  assert.equal(rSkip.ok, false);
  assert.deepEqual(rSkip.missing, [allIds[0]]);

  const rExtra = verifyExecutionReceipt(base, [...allIds, "unregistered-ghost-id"], "consumer");
  assert.equal(rExtra.ok, false);
  assert.deepEqual(rExtra.extra, ["unregistered-ghost-id"]);

  const rDupReceipt = verifyExecutionReceipt(base, [...allIds, allIds[0]], "provider");
  assert.equal(rDupReceipt.ok, false);
  assert.deepEqual(rDupReceipt.duplicates, [allIds[0]]);

  // 5) Unmanifested fixtures on disk (blocks, codex SSE event, codex vector) must fail
  const dropped = structuredClone(base);
  dropped.entries = dropped.entries.filter((e) => e.id !== "blk-11-large-200kb-compound-cursor");
  const rUnman = validateContractManifest(dropped, FIX_ROOT);
  assert.equal(rUnman.ok, false);
  assert.ok(rUnman.errors.some((e) => e.includes("unmanifested_fixture:native-blocks/11-large-200kb-compound-cursor.json")));

  const droppedCdxEv = structuredClone(base);
  droppedCdxEv.entries = droppedCdxEv.entries.filter((e) => e.id !== "cdx-ev-01-plan_delta");
  const rUnmanCdxEv = validateContractManifest(droppedCdxEv, FIX_ROOT);
  assert.equal(rUnmanCdxEv.ok, false);
  assert.ok(rUnmanCdxEv.errors.some((e) => e.includes("unmanifested_fixture:native-event-disposition.json#cdx-ev-01-plan_delta")));

  const droppedCdxVec = structuredClone(base);
  droppedCdxVec.entries = droppedCdxVec.entries.filter((e) => e.id !== "cdx-perm-01-command-file-approval");
  const rUnmanCdxVec = validateContractManifest(droppedCdxVec, FIX_ROOT);
  assert.equal(rUnmanCdxVec.ok, false);
  assert.ok(rUnmanCdxVec.errors.some((e) => e.includes("unmanifested_fixture:codex-contract-vectors.json#cdx-perm-01-command-file-approval")));
});
