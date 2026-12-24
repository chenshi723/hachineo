import test, { after } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..", "..");
const FIXTURES_DIR = path.join(HERE, "fixtures", "stage5-contracts");
const PROTOCOL_V3_PATH = path.join(ROOT, "tools", "droidhand", "tests", "contracts", "protocol-v3.json");

// Standalone isolation: ensure importing gateway/gw/* never touches host user dirs.
const _tmpBase = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
fs.mkdirSync(_tmpBase, { recursive: true });
const _isolatedRoot = fs.mkdtempSync(path.join(_tmpBase, "stage5-contracts-"));
if (process.env.CCAPP_TEST !== "1") {
  process.env.CCAPP_TEST = "1";
  process.env.HOME = path.join(_isolatedRoot, "home");
  process.env.CCAPP_HOME = process.env.HOME;
  process.env.CCAPP_WORKSPACE = path.join(_isolatedRoot, "ws");
  fs.mkdirSync(process.env.HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const { CFG } = await import("../gw/config.mjs");
const {
  VERIFIER_REV,
  computeGenerationId,
  readCurrentGenerationPointer,
  writeCurrentPointerAtomic,
} = await import("../gw/install-codex-gen.mjs");
const { parseAndVerifyCodexManifest } = await import("../gw/install-codex-dl.mjs");
const { resolveCodexGeneration, verifyCodexGeneration } = await import("../gw/install-codex-seal.mjs");
const { installCodexBinary } = await import("../gw/install-codex.mjs");
const {
  buildUpdateFreshness,
  classifyUpdateErrorKind,
  compareUpdateVersionAndDigest,
  isCodexLocalUsable,
  clearVersionCache,
  claudeVersions,
} = await import("../gw/devside-versions.mjs");
const { bindEnginePorts, isEnginePortsBound } = await import("../gw/engine-port.mjs");
const { bindCodexEnginePorts } = await import("../gw/engine-codex-adapter.mjs");
const {
  DEVICE_CAPABILITY_OWNERS,
  DEVICE_HOST_PACKAGES,
  DEVICE_PROTOCOL_VERSION,
  negotiateDeviceHandshake,
} = await import("../gw/device.mjs");
const {
  OWNED_BRIDGE_FEATURES,
  negotiateBridgeHandshake,
} = await import("../../tools/droidhand/mcp/privacy.mjs");
const {
  computeVerdicts,
  validateGateResult: realValidateGateResult,
} = await import("../../scripts/stage5-gate.mjs");

after(() => {
  try { clearVersionCache(true); } catch { /* 清理版本缓存忽略 */ }
  try { bindEnginePorts(null); } catch { /* 清理引擎端口绑定忽略 */ }
  try { fs.rmSync(_isolatedRoot, { recursive: true, force: true }); } catch { /* 清理隔离测试目录忽略 */ }
});

const HEX64_RE = /^[0-9a-f]{64}$/;
const HEX40_RE = /^[0-9a-f]{40}$/;
const BASE64_RE = /^[A-Za-z0-9+/=]{64,}$/;
const SAFE_TOKEN_RE = /^[A-Za-z0-9._-]+$/;
const SAFE_SINGLE_SEGMENT_RE = /^[A-Za-z0-9._-]+$/;
const ISO_UTC_RE = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/;

const PROTOCOL_V3 = JSON.parse(fs.readFileSync(PROTOCOL_V3_PATH, "utf8"));
const KNOWN_DEVICE_FEATURES = new Set([
  ...Object.keys(DEVICE_CAPABILITY_OWNERS),
  ...Object.keys(OWNED_BRIDGE_FEATURES),
  ...Object.keys(PROTOCOL_V3.handshake?.features || {}),
]);

const VALID_ENGINES = new Set(["codex", "agy"]);
const VALID_GEN_SOURCES = new Set(["generation", "legacy", "override", "none"]);
const VALID_VERIFY_LEVELS = new Set(["full", "quick"]);
const VALID_VERIFY_STATES = new Set(["ok", "damaged", "incompatible", "unverified", "missing"]);
const VALID_GUARD_STATES = new Set(["uptodate", "damaged", "error", "unknown"]);
const VALID_REMOTE_STATUSES = new Set([
  "unknown",
  "verified",
  "update_available",
  "network_error",
  "timeout",
  "rate_limit",
  "invalid_manifest",
  "no_release",
]);
const VALID_ERROR_KINDS = new Set([
  "",
  "network",
  "timeout",
  "rate_limit",
  "invalid_manifest",
  "signature_invalid",
  "no_release",
  "http_error",
]);

const CONTRACT_FILES = [
  "release-manifest.json",
  "install-generation.json",
  "repair-state.json",
  "update-check.json",
  "device-handshake.json",
  "gate-result.json",
];

const REQUIRED_VECTOR_KINDS = ["success", "missing_field", "unknown_version", "corrupted_input"];

function ok() {
  return { valid: true, errorCode: "", detail: "" };
}

function fail(errorCode, detail) {
  return { valid: false, errorCode, detail };
}

function isPlainObject(v) {
  return v !== null && typeof v === "object" && !Array.isArray(v);
}

function hasKey(obj, key) {
  return Object.prototype.hasOwnProperty.call(obj, key) && obj[key] !== undefined && obj[key] !== null;
}

function isExactInt(v) {
  return typeof v === "number" && Number.isSafeInteger(v);
}

function isNonEmptyString(v) {
  return typeof v === "string" && v.length > 0;
}

function isSafeSingleSegment(s) {
  if (!isNonEmptyString(s)) return false;
  if (s === "." || s === ".." || s.includes("/") || s.includes("\\") || s.includes("\0")) return false;
  return SAFE_SINGLE_SEGMENT_RE.test(s);
}

function isSafeRelPath(s) {
  if (!isNonEmptyString(s)) return false;
  if (s.startsWith("/") || s.includes("\\") || s.includes("\0") || /[\r\n]/.test(s)) return false;
  for (const part of s.split("/")) {
    if (!part || part === "." || part === "..") return false;
  }
  return true;
}

function rawEd25519B64ToPem(b64) {
  const raw = Buffer.from(String(b64 || ""), "base64");
  const spkiPrefix = Buffer.from("302a300506032b6570032100", "hex");
  return crypto.createPublicKey({ key: Buffer.concat([spkiPrefix, raw]), format: "der", type: "spki" })
    .export({ type: "spki", format: "pem" })
    .toString();
}

function parseVectorPayload(vector) {
  if (vector.rawJson === true) {
    if (typeof vector.input !== "string") return { ok: false, obj: null };
    try {
      const parsed = JSON.parse(vector.input);
      if (!isPlainObject(parsed)) return { ok: false, obj: null };
      return { ok: true, obj: parsed };
    } catch { /* 非法 JSON 字符串按损坏输入处理 */
      return { ok: false, obj: null };
    }
  }
  if (!isPlainObject(vector.input)) return { ok: false, obj: null };
  return { ok: true, obj: vector.input };
}

function checkVersionAndRequired(obj, expectedSchemaVersion, requiredFields) {
  if (!hasKey(obj, "schemaVersion")) return fail("ERR_MISSING_FIELD", "missing schemaVersion");
  if (!isExactInt(obj.schemaVersion)) return fail("ERR_CORRUPTED_INPUT", "schemaVersion not integer");
  if (obj.schemaVersion !== expectedSchemaVersion) {
    return fail("ERR_UNKNOWN_VERSION", `unsupported schemaVersion=${obj.schemaVersion}`);
  }
  for (const field of requiredFields) {
    if (!hasKey(obj, field)) return fail("ERR_MISSING_FIELD", `missing ${field}`);
  }
  return null;
}

function validateReleaseManifest(obj) {
  const pre = checkVersionAndRequired(obj, 1, [
    "engine", "target", "abi", "page_size_align", "version", "tag", "codex_version",
    "buildRevision", "upstreamCommit", "raw_filename", "asset", "url", "built_at",
    "sizeZst", "sizeBin", "sha256Zst", "sha256Bin", "noticesSha256", "signature",
  ]);
  if (pre) return pre;

  if (!VALID_ENGINES.has(obj.engine)) return fail("ERR_CORRUPTED_INPUT", "invalid engine");
  if (!isNonEmptyString(obj.target) || !SAFE_TOKEN_RE.test(obj.target)) return fail("ERR_CORRUPTED_INPUT", "invalid target");
  if (obj.abi !== "arm64-v8a") return fail("ERR_CORRUPTED_INPUT", "invalid abi");
  if (!isExactInt(obj.page_size_align) || (obj.page_size_align !== 16384 && obj.page_size_align !== 65536)) {
    return fail("ERR_CORRUPTED_INPUT", "invalid page_size_align");
  }
  if (!isNonEmptyString(obj.version) || !SAFE_TOKEN_RE.test(obj.version)) return fail("ERR_CORRUPTED_INPUT", "invalid version");
  if (!isNonEmptyString(obj.tag) || !SAFE_TOKEN_RE.test(obj.tag)) return fail("ERR_CORRUPTED_INPUT", "invalid tag");
  if (!isNonEmptyString(obj.codex_version)) return fail("ERR_CORRUPTED_INPUT", "invalid codex_version");
  if (!isNonEmptyString(obj.buildRevision) || !SAFE_TOKEN_RE.test(obj.buildRevision)) return fail("ERR_CORRUPTED_INPUT", "invalid buildRevision");
  if (typeof obj.upstreamCommit !== "string" || !HEX40_RE.test(obj.upstreamCommit)) return fail("ERR_CORRUPTED_INPUT", "invalid upstreamCommit");
  if (!isSafeSingleSegment(obj.raw_filename)) return fail("ERR_CORRUPTED_INPUT", "invalid raw_filename");
  if (!isSafeSingleSegment(obj.asset) || !obj.asset.endsWith(".zst")) return fail("ERR_CORRUPTED_INPUT", "invalid asset");
  if (typeof obj.url !== "string" || !obj.url.startsWith("https://") || /\s/.test(obj.url)) return fail("ERR_CORRUPTED_INPUT", "url must use https");
  if (typeof obj.built_at !== "string" || !ISO_UTC_RE.test(obj.built_at)) return fail("ERR_CORRUPTED_INPUT", "invalid built_at");
  if (!isExactInt(obj.sizeZst) || obj.sizeZst <= 0 || !isExactInt(obj.sizeBin) || obj.sizeBin < obj.sizeZst) {
    return fail("ERR_CORRUPTED_INPUT", "invalid archive/binary sizes");
  }
  if (typeof obj.sha256Zst !== "string" || !HEX64_RE.test(obj.sha256Zst)) return fail("ERR_CORRUPTED_INPUT", "invalid sha256Zst");
  if (typeof obj.sha256Bin !== "string" || !HEX64_RE.test(obj.sha256Bin)) return fail("ERR_CORRUPTED_INPUT", "invalid sha256Bin");
  if (typeof obj.noticesSha256 !== "string" || !HEX64_RE.test(obj.noticesSha256)) return fail("ERR_CORRUPTED_INPUT", "invalid noticesSha256");
  if (typeof obj.signature !== "string" || !BASE64_RE.test(obj.signature)) return fail("ERR_CORRUPTED_INPUT", "invalid signature");
  return ok();
}

function validateInstallGeneration(obj) {
  const pre = checkVersionAndRequired(obj, 1, [
    "engine", "source", "pointerFile", "generationId", "expectedDigest",
    "binaryRelPath", "manifestRelPath", "receiptRelPath", "noticesRelDir",
    "level", "state", "reason", "verifierRev", "compat",
  ]);
  if (pre) return pre;

  if (!VALID_ENGINES.has(obj.engine)) return fail("ERR_CORRUPTED_INPUT", "invalid engine");
  if (!VALID_GEN_SOURCES.has(obj.source)) return fail("ERR_CORRUPTED_INPUT", "invalid source");
  if (obj.pointerFile !== "current.path") return fail("ERR_CORRUPTED_INPUT", "pointerFile must be current.path");
  if (typeof obj.generationId !== "string" || !HEX64_RE.test(obj.generationId)) return fail("ERR_CORRUPTED_INPUT", "invalid generationId");
  if (typeof obj.expectedDigest !== "string" || !HEX64_RE.test(obj.expectedDigest)) return fail("ERR_CORRUPTED_INPUT", "invalid expectedDigest");
  const expectedBin = `versions/${obj.generationId}/bin/${obj.engine}`;
  const expectedManifest = `versions/${obj.generationId}/manifest.json`;
  const expectedReceipt = `versions/${obj.generationId}/receipt.json`;
  const expectedNotices = `versions/${obj.generationId}/notices`;
  if (!isSafeRelPath(obj.binaryRelPath) || obj.binaryRelPath !== expectedBin) return fail("ERR_CORRUPTED_INPUT", "binaryRelPath generation mismatch");
  if (!isSafeRelPath(obj.manifestRelPath) || obj.manifestRelPath !== expectedManifest) return fail("ERR_CORRUPTED_INPUT", "manifestRelPath generation mismatch");
  if (!isSafeRelPath(obj.receiptRelPath) || obj.receiptRelPath !== expectedReceipt) return fail("ERR_CORRUPTED_INPUT", "receiptRelPath generation mismatch");
  if (!isSafeRelPath(obj.noticesRelDir) || obj.noticesRelDir !== expectedNotices) return fail("ERR_CORRUPTED_INPUT", "noticesRelDir generation mismatch");
  if (!VALID_VERIFY_LEVELS.has(obj.level)) return fail("ERR_CORRUPTED_INPUT", "invalid level");
  if (!VALID_VERIFY_STATES.has(obj.state)) return fail("ERR_CORRUPTED_INPUT", "invalid state");
  if (typeof obj.reason !== "string") return fail("ERR_CORRUPTED_INPUT", "reason must be string");
  if (obj.state === "ok" && obj.reason.length > 0) return fail("ERR_CORRUPTED_INPUT", "ok state must have empty reason");
  if (obj.state !== "ok" && obj.reason.length === 0) return fail("ERR_CORRUPTED_INPUT", "non-ok state requires reason");
  const revOk = isNonEmptyString(obj.verifierRev) || (isExactInt(obj.verifierRev) && obj.verifierRev >= 1);
  if (!revOk) return fail("ERR_CORRUPTED_INPUT", "invalid verifierRev");
  if (!isExactInt(obj.compat) || obj.compat < 1) return fail("ERR_CORRUPTED_INPUT", "invalid compat");
  return ok();
}

function validateRepairState(obj) {
  const pre = checkVersionAndRequired(obj, 1, [
    "generationId", "expectedDigest", "level", "state", "guardState", "reason",
    "checkedAt", "verifierRev", "hasFullFailureEvidence", "repairAttempts24h",
    "maxAutoRepairs24h", "repairLoopBlocked", "lastFullFailureAtMs",
  ]);
  if (pre) return pre;

  if (typeof obj.generationId !== "string" || !HEX64_RE.test(obj.generationId)) return fail("ERR_CORRUPTED_INPUT", "invalid generationId");
  if (typeof obj.expectedDigest !== "string" || !HEX64_RE.test(obj.expectedDigest)) return fail("ERR_CORRUPTED_INPUT", "invalid expectedDigest");
  if (!VALID_VERIFY_LEVELS.has(obj.level)) return fail("ERR_CORRUPTED_INPUT", "invalid level");
  if (!VALID_VERIFY_STATES.has(obj.state)) return fail("ERR_CORRUPTED_INPUT", "invalid state");
  if (!VALID_GUARD_STATES.has(obj.guardState)) return fail("ERR_CORRUPTED_INPUT", "invalid guardState");
  if (typeof obj.reason !== "string") return fail("ERR_CORRUPTED_INPUT", "reason must be string");
  if (obj.state !== "ok" && obj.reason.length === 0) return fail("ERR_CORRUPTED_INPUT", "non-ok state requires reason");
  if (!isExactInt(obj.checkedAt) || obj.checkedAt <= 0) return fail("ERR_CORRUPTED_INPUT", "invalid checkedAt");
  const revOk = isNonEmptyString(obj.verifierRev) || (isExactInt(obj.verifierRev) && obj.verifierRev >= 1);
  if (!revOk) return fail("ERR_CORRUPTED_INPUT", "invalid verifierRev");
  if (typeof obj.hasFullFailureEvidence !== "boolean") return fail("ERR_CORRUPTED_INPUT", "hasFullFailureEvidence must be boolean");
  if (!isExactInt(obj.repairAttempts24h) || obj.repairAttempts24h < 0) return fail("ERR_CORRUPTED_INPUT", "invalid repairAttempts24h");
  if (!isExactInt(obj.maxAutoRepairs24h) || obj.maxAutoRepairs24h < 1) return fail("ERR_CORRUPTED_INPUT", "invalid maxAutoRepairs24h");
  if (typeof obj.repairLoopBlocked !== "boolean") return fail("ERR_CORRUPTED_INPUT", "repairLoopBlocked must be boolean");
  if (!isExactInt(obj.lastFullFailureAtMs) || obj.lastFullFailureAtMs < 0) return fail("ERR_CORRUPTED_INPUT", "invalid lastFullFailureAtMs");

  if (obj.level === "quick" && obj.lastFullFailureAtMs > 0 && (!obj.hasFullFailureEvidence || obj.guardState === "uptodate")) {
    return fail("ERR_CORRUPTED_INPUT", "quick verify cannot clear full-verify failure");
  }
  if (obj.repairLoopBlocked && obj.state === "ok") {
    return fail("ERR_CORRUPTED_INPUT", "repairLoopBlocked cannot coexist with ok");
  }
  if (obj.guardState === "error" && (!obj.repairLoopBlocked || obj.repairAttempts24h < obj.maxAutoRepairs24h)) {
    return fail("ERR_CORRUPTED_INPUT", "error guardState requires repairLoopBlocked and cap reached");
  }
  return ok();
}

function validateUpdateCheck(obj) {
  const pre = checkVersionAndRequired(obj, 1, [
    "engine", "installed", "localUsable", "remoteStatus", "latestVerified",
    "checkedAt", "lastVerifiedAt", "errorKind", "sameVersionRebuild", "checkFailed",
  ]);
  if (pre) return pre;

  if (!VALID_ENGINES.has(obj.engine)) return fail("ERR_CORRUPTED_INPUT", "invalid engine");
  if (typeof obj.installed !== "string") return fail("ERR_CORRUPTED_INPUT", "installed must be string");
  if (typeof obj.localUsable !== "boolean") return fail("ERR_CORRUPTED_INPUT", "localUsable must be boolean");
  if (obj.installed.length === 0 && obj.localUsable) return fail("ERR_CORRUPTED_INPUT", "absent install cannot be localUsable");
  if (!VALID_REMOTE_STATUSES.has(obj.remoteStatus)) return fail("ERR_CORRUPTED_INPUT", "invalid remoteStatus");
  if (typeof obj.latestVerified !== "string") return fail("ERR_CORRUPTED_INPUT", "latestVerified must be string");
  if ((obj.remoteStatus === "verified" || obj.remoteStatus === "update_available") && !isNonEmptyString(obj.latestVerified)) {
    return fail("ERR_CORRUPTED_INPUT", "verified status requires latestVerified");
  }
  if (!isExactInt(obj.checkedAt) || obj.checkedAt <= 0) return fail("ERR_CORRUPTED_INPUT", "invalid checkedAt");
  if (!isExactInt(obj.lastVerifiedAt) || obj.lastVerifiedAt < 0 || obj.lastVerifiedAt > obj.checkedAt) {
    return fail("ERR_CORRUPTED_INPUT", "invalid lastVerifiedAt");
  }
  if (!VALID_ERROR_KINDS.has(obj.errorKind)) return fail("ERR_CORRUPTED_INPUT", "invalid errorKind");
  if (typeof obj.sameVersionRebuild !== "boolean") return fail("ERR_CORRUPTED_INPUT", "sameVersionRebuild must be boolean");
  if (typeof obj.checkFailed !== "boolean") return fail("ERR_CORRUPTED_INPUT", "checkFailed must be boolean");

  const hasErr = obj.errorKind.length > 0;
  if (obj.checkFailed !== hasErr) return fail("ERR_CORRUPTED_INPUT", "checkFailed must match non-empty errorKind");
  if (hasErr && (obj.remoteStatus === "verified" || obj.remoteStatus === "update_available")) {
    return fail("ERR_CORRUPTED_INPUT", "errorKind must not report verified/update_available");
  }
  if (!hasErr && obj.remoteStatus !== "verified" && obj.remoteStatus !== "update_available" && obj.remoteStatus !== "unknown") {
    return fail("ERR_CORRUPTED_INPUT", "error remoteStatus requires non-empty errorKind");
  }
  if (hasErr && obj.lastVerifiedAt >= obj.checkedAt) {
    return fail("ERR_CORRUPTED_INPUT", "failed check must not advance lastVerifiedAt");
  }
  return ok();
}

function validateDeviceHandshake(obj) {
  const pre = checkVersionAndRequired(obj, 1, [
    "protocolVersion", "buildId", "bridgeVersion", "apkVersionCode",
    "features", "protectedHosts", "perActionConfirmRequired", "leaseRevokedOnBackground",
  ]);
  if (pre) return pre;

  if (!isExactInt(obj.protocolVersion)) return fail("ERR_CORRUPTED_INPUT", "protocolVersion not integer");
  if (obj.protocolVersion <= 0 || obj.protocolVersion > DEVICE_PROTOCOL_VERSION) {
    return fail("ERR_UNKNOWN_VERSION", `unsupported protocolVersion=${obj.protocolVersion}`);
  }
  if (!isNonEmptyString(obj.buildId) || !isNonEmptyString(obj.bridgeVersion)) {
    return fail("ERR_CORRUPTED_INPUT", "invalid buildId/bridgeVersion");
  }
  if (!isExactInt(obj.apkVersionCode) || obj.apkVersionCode < 1) return fail("ERR_CORRUPTED_INPUT", "invalid apkVersionCode");
  if (!isPlainObject(obj.features)) return fail("ERR_CORRUPTED_INPUT", "features must be capability map object");
  const featEntries = Object.entries(obj.features);
  if (featEntries.length === 0) return fail("ERR_CORRUPTED_INPUT", "features empty");
  for (const [k, v] of featEntries) {
    if (!KNOWN_DEVICE_FEATURES.has(k) || typeof v !== "boolean") {
      return fail("ERR_CORRUPTED_INPUT", `invalid or unknown feature ${k}`);
    }
  }
  if (!Array.isArray(obj.protectedHosts) || !obj.protectedHosts.every(isNonEmptyString)) {
    return fail("ERR_CORRUPTED_INPUT", "invalid protectedHosts array");
  }
  const hostSet = new Set(obj.protectedHosts);
  for (const reqHost of DEVICE_HOST_PACKAGES) {
    if (!hostSet.has(reqHost)) return fail("ERR_CORRUPTED_INPUT", `protectedHosts missing ${reqHost}`);
  }
  if (obj.perActionConfirmRequired !== true) return fail("ERR_CORRUPTED_INPUT", "perActionConfirmRequired must be true");
  if (obj.leaseRevokedOnBackground !== true) return fail("ERR_CORRUPTED_INPUT", "leaseRevokedOnBackground must be true");
  return ok();
}

const VALIDATORS = {
  "release-manifest": validateReleaseManifest,
  "install-generation": validateInstallGeneration,
  "repair-state": validateRepairState,
  "update-check": validateUpdateCheck,
  "device-handshake": validateDeviceHandshake,
  "gate-result": realValidateGateResult,
};

function validateContractVector(contractId, vector) {
  const fn = VALIDATORS[contractId];
  if (!fn) return fail("ERR_CORRUPTED_INPUT", `unknown contractId=${contractId}`);
  const parsed = parseVectorPayload(vector);
  if (!parsed.ok) return fail("ERR_CORRUPTED_INPUT", "malformed json or non-object payload");
  return fn(parsed.obj);
}

test("stage5-contracts: all 6 contract fixture files exist with required vector kinds", () => {
  const actualFiles = fs.readdirSync(FIXTURES_DIR).filter((f) => f.endsWith(".json")).sort();
  assert.deepEqual(actualFiles, [...CONTRACT_FILES].sort());

  let totalVectors = 0;
  for (const file of CONTRACT_FILES) {
    const doc = JSON.parse(fs.readFileSync(path.join(FIXTURES_DIR, file), "utf8"));
    assert.equal(doc.schemaVersion, 1, `${file}: schemaVersion`);
    assert.ok(VALIDATORS[doc.contractId], `${file}: known contractId`);
    assert.ok(Array.isArray(doc.vectors) && doc.vectors.length >= 4, `${file}: >=4 vectors`);
    const kinds = new Set(doc.vectors.map((v) => v.kind));
    for (const reqKind of REQUIRED_VECTOR_KINDS) {
      assert.ok(kinds.has(reqKind), `${file}: missing required vector kind=${reqKind}`);
    }
    const ids = new Set();
    for (const v of doc.vectors) {
      assert.ok(isNonEmptyString(v.id) && !ids.has(v.id), `${file}: unique vector id`);
      ids.add(v.id);
    }
    totalVectors += doc.vectors.length;
  }
  assert.equal(totalVectors, 40, "expected 40 cross-end contract vectors across 6 files");
});

for (const file of CONTRACT_FILES) {
  test(`stage5-contracts: Node validator matches all vectors in ${file}`, () => {
    const doc = JSON.parse(fs.readFileSync(path.join(FIXTURES_DIR, file), "utf8"));
    for (const v of doc.vectors) {
      const res = validateContractVector(doc.contractId, v);
      assert.equal(
        res.valid,
        v.expectedValid,
        `${file}/${v.id}: expected valid=${v.expectedValid}, got ${JSON.stringify(res)}`
      );
      assert.equal(
        res.errorCode,
        v.expectedErrorCode,
        `${file}/${v.id}: expected errorCode=${v.expectedErrorCode}, got ${JSON.stringify(res)}`
      );
    }
  });
}

test("stage5-contracts: real release-manifest producer/consumer & generationId alignment", async () => {
  const doc = JSON.parse(fs.readFileSync(path.join(FIXTURES_DIR, "release-manifest.json"), "utf8"));
  const pubPem = rawEd25519B64ToPem(doc.testPublicKeyBase64);
  const vOk = doc.vectors.find((v) => v.id === "rm-01-success");
  const parsed = await parseAndVerifyCodexManifest(vOk.input, { publicKeyPem: pubPem, requireSignature: true });
  assert.equal(parsed.version, "rust-v0.179.0");
  assert.equal(parsed.codexVersion, "codex-cli 0.179.0");
  assert.equal(parsed.sha256Bin, vOk.input.sha256Bin);

  const igDoc = JSON.parse(fs.readFileSync(path.join(FIXTURES_DIR, "install-generation.json"), "utf8"));
  const igOk = igDoc.vectors.find((v) => v.id === "ig-01-success");
  assert.equal(computeGenerationId(vOk.input), igOk.input.generationId);

  for (const badId of ["rm-02-missing-sha256bin", "rm-05-corrupted-http-url-and-digest", "rm-06-corrupted-asset-traversal"]) {
    const vBad = doc.vectors.find((v) => v.id === badId);
    await assert.rejects(
      () => parseAndVerifyCodexManifest(vBad.input, { publicKeyPem: pubPem, requireSignature: true }),
      (err) => Boolean(err && String(err.code || "").startsWith("ERR_MANIFEST_")),
      `real parseAndVerifyCodexManifest must reject ${badId}`
    );
  }
});

test("stage5-contracts: real installCodexBinary -> resolveCodexGeneration / verifyCodexGeneration / repair-state", async (t) => {
  const home = fs.mkdtempSync(path.join(_isolatedRoot, "gen-"));
  const kp = crypto.generateKeyPairSync("ed25519");
  const pubPem = kp.publicKey.export({ type: "spki", format: "pem" }).toString();

  const elf = Buffer.alloc(32768, 0x33);
  elf[0] = 0x7f; elf[1] = 0x45; elf[2] = 0x4c; elf[3] = 0x46;
  elf[4] = 2; elf[5] = 1; elf[6] = 1;
  elf.writeUInt16LE(2, 16);
  elf.writeUInt16LE(183, 18);
  elf.writeBigUInt64LE(64n, 32);
  elf.writeUInt16LE(56, 54);
  elf.writeUInt16LE(1, 56);
  elf.writeUInt32LE(1, 64);
  elf.writeBigUInt64LE(16384n, 64 + 48);

  const zst = zlib.zstdCompressSync(elf);
  const shaBin = crypto.createHash("sha256").update(elf).digest("hex");
  const shaZst = crypto.createHash("sha256").update(zst).digest("hex");
  const manifestObj = {
    schemaVersion: 1,
    engine: "codex",
    target: "aarch64-unknown-linux-musl",
    abi: "arm64-v8a",
    page_size_align: 16384,
    version: "rust-v0.179.0",
    tag: "rust-v0.179.0",
    codex_version: "codex-cli 0.179.0",
    raw_filename: "codex-aarch64-unknown-linux-musl",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    built_at: "2026-12-20T00:00:00Z",
    sha256Zst: shaZst,
    sha256Bin: shaBin,
    sizeZst: zst.length,
    sizeBin: elf.length,
  };
  const keys = Object.keys(manifestObj).sort();
  const ordered = {};
  for (const k of keys) ordered[k] = manifestObj[k];
  manifestObj.signature = crypto.sign(null, Buffer.from(JSON.stringify(ordered), "utf8"), kp.privateKey).toString("base64");

  const srv = http.createServer((req, res) => {
    if (req.url === "/manifest.json") {
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify(manifestObj));
      return;
    }
    if (req.url === "/codex-aarch64-unknown-linux-musl.zst") {
      res.writeHead(200, { "content-length": String(zst.length) });
      res.end(zst);
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(async () => {
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
  });

  const baseUrl = `http://127.0.0.1:${srv.address().port}`;
  const instRes = await installCodexBinary({
    home,
    releaseBase: baseUrl,
    allowLoopback: true,
    publicKeyPem: pubPem,
    require16k: true,
  });
  assert.equal(instRes.ok, true);

  const resolved = resolveCodexGeneration({ home });
  const verified = verifyCodexGeneration({ home, level: "full", recheck: true, publicKeyPem: pubPem, require16k: true });
  const igShape = {
    schemaVersion: 1,
    engine: "codex",
    source: resolved.source,
    pointerFile: "current.path",
    generationId: resolved.generationId,
    expectedDigest: verified.expectedDigest,
    binaryRelPath: `versions/${resolved.generationId}/bin/codex`,
    manifestRelPath: `versions/${resolved.generationId}/manifest.json`,
    receiptRelPath: `versions/${resolved.generationId}/receipt.json`,
    noticesRelDir: `versions/${resolved.generationId}/notices`,
    level: verified.level,
    state: verified.state,
    reason: verified.reason,
    verifierRev: verified.verifierRev || VERIFIER_REV,
    compat: 1,
  };
  assert.deepEqual(validateInstallGeneration(igShape), ok(), "real installCodexBinary output matches install-generation contract");
  assert.equal(isCodexLocalUsable(verified), true);

  // Corrupt binary -> real verifyCodexGeneration emits state="damaged", reason="sha256_mismatch", hasFullFailureEvidence=true
  const badElf = Buffer.from(elf);
  badElf[badElf.length - 1] ^= 0xff;
  fs.writeFileSync(resolved.binaryPath, badElf);
  const vFullBad = verifyCodexGeneration({ home, level: "full", recheck: true, require16k: true });
  assert.equal(vFullBad.ok, false);
  assert.equal(vFullBad.state, "damaged");
  assert.equal(vFullBad.reason, "sha256_mismatch");
  assert.equal(vFullBad.hasFullFailureEvidence, true);

  const rsShape = {
    schemaVersion: 1,
    generationId: vFullBad.generationId,
    expectedDigest: vFullBad.expectedDigest,
    level: vFullBad.level,
    state: vFullBad.state,
    guardState: "error",
    reason: vFullBad.reason,
    checkedAt: vFullBad.checkedAt,
    verifierRev: vFullBad.verifierRev,
    hasFullFailureEvidence: vFullBad.hasFullFailureEvidence,
    repairAttempts24h: 2,
    maxAutoRepairs24h: 2,
    repairLoopBlocked: true,
    lastFullFailureAtMs: vFullBad.checkedAt,
  };
  assert.deepEqual(validateRepairState(rsShape), ok(), "real verifyCodexGeneration failure matches repair-state contract");

  const vQuick = verifyCodexGeneration({ home, level: "quick", require16k: true });
  assert.equal(vQuick.hasFullFailureEvidence, true, "quick check preserves full failure evidence");
  assert.equal(isCodexLocalUsable(vQuick), false, "quick check cannot satisfy localUsable");

  // Bad current.path vectors rejected by real readCurrentGenerationPointer
  const ptrFile = path.join(home, ".codnexture", "current.path");
  for (const badGen of ["/data/user/0/ha.chi.codnexture/files/home/.codnexture/bin/codex", "../other\nsecond-line"]) {
    fs.writeFileSync(ptrFile, `${badGen}\n`, "utf8");
    const badPtr = readCurrentGenerationPointer({ home });
    assert.equal(badPtr.ok, false);
    assert.equal(badPtr.reason, "corrupt_current_pointer");
  }
  assert.throws(() => writeCurrentPointerAtomic({ home }, "../escape"), /Invalid generationId/);
});

test("stage5-contracts: real devside-versions update-check producer aligns with update-check contract", async (t) => {
  const kp = crypto.generateKeyPairSync("ed25519");
  const pubPem = kp.publicKey.export({ type: "spki", format: "pem" }).toString();
  const elf = Buffer.alloc(32768, 0x41);
  elf[0] = 0x7f; elf[1] = 0x45; elf[2] = 0x4c; elf[3] = 0x46;
  elf[4] = 2; elf[5] = 1; elf[6] = 1;
  elf.writeUInt16LE(2, 16);
  elf.writeUInt16LE(183, 18);
  elf.writeBigUInt64LE(64n, 32);
  elf.writeUInt16LE(56, 54);
  elf.writeUInt16LE(1, 56);
  elf.writeUInt32LE(1, 64);
  elf.writeBigUInt64LE(16384n, 64 + 48);
  const zst = zlib.zstdCompressSync(elf);
  const shaBin = crypto.createHash("sha256").update(elf).digest("hex");
  const shaZst = crypto.createHash("sha256").update(zst).digest("hex");
  const m178 = {
    version: "rust-v0.178.0",
    tag: "rust-v0.178.0",
    codex_version: "codex-cli 0.178.0",
    asset: "codex-aarch64-unknown-linux-musl.zst",
    sha256Zst: shaZst,
    sha256Bin: shaBin,
    sizeZst: zst.length,
    sizeBin: elf.length,
    built_at: "2026-12-20T00:00:00Z",
  };
  const keys = Object.keys(m178).sort();
  const ord = {};
  for (const k of keys) ord[k] = m178[k];
  m178.signature = crypto.sign(null, Buffer.from(JSON.stringify(ord), "utf8"), kp.privateKey).toString("base64");

  let mode = "ok";
  const srv = http.createServer((req, res) => {
    if (req.url === "/codex-aarch64-unknown-linux-musl.zst") {
      res.writeHead(200, { "content-length": String(zst.length) });
      res.end(zst);
      return;
    }
    if (req.url === "/manifest.json") {
      if (mode === "ok") {
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify(m178));
      } else {
        res.writeHead(404);
        res.end("not found");
      }
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  const baseUrl = `http://127.0.0.1:${srv.address().port}`;
  t.after(async () => {
    clearVersionCache(true);
    bindEnginePorts(null);
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
    fs.rmSync(path.join(CFG.home, ".codnexture"), { recursive: true, force: true });
  });

  await installCodexBinary({ home: CFG.home, releaseBase: baseUrl, allowLoopback: true, publicKeyPem: pubPem, require16k: true });
  if (isEnginePortsBound()) bindEnginePorts(null);
  bindCodexEnginePorts();
  clearVersionCache(true);

  const fetchOpts = { allowLoopback: true, publicKeyPem: pubPem, requireSignature: true, idleTimeoutMs: 500 };
  const verifiedRes = await claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.deepEqual(validateUpdateCheck({ schemaVersion: 1, engine: "codex", ...verifiedRes }), ok());

  mode = "no_release";
  await new Promise((r) => setTimeout(r, 5));
  const noRelRes = await claudeVersions(true, { urls: [`${baseUrl}/manifest.json`], fetchOpts });
  assert.deepEqual(validateUpdateCheck({ schemaVersion: 1, engine: "codex", ...noRelRes }), ok());

  const cmp = compareUpdateVersionAndDigest({
    installed: "0.178.0",
    installedDigest: shaBin,
    installedTag: "rust-v0.178.0",
    remoteLatest: "0.178.0",
    remoteDigest: "f".repeat(64),
    remoteTag: "rust-v0.178.0",
  });
  const rebuildObj = buildUpdateFreshness({
    installed: "0.178.0",
    localUsable: true,
    installedDigest: shaBin,
    latestDigest: "f".repeat(64),
    installedTag: "rust-v0.178.0",
    latestTag: "rust-v0.178.0",
    remoteLatest: "0.178.0",
    hasUpdate: cmp.hasUpdate,
    sameVersionRebuild: cmp.sameVersionRebuild,
    checkedAt: Date.now(),
  });
  assert.deepEqual(validateUpdateCheck({ schemaVersion: 1, engine: "codex", ...rebuildObj }), ok());
  assert.equal(classifyUpdateErrorKind(new Error("HTTP 404")), "no_release");
});

test("stage5-contracts: real negotiateDeviceHandshake & negotiateBridgeHandshake match device-handshake vectors", () => {
  const doc = JSON.parse(fs.readFileSync(path.join(FIXTURES_DIR, "device-handshake.json"), "utf8"));
  const vOk = doc.vectors.find((v) => v.id === "dh-01-success");
  const serverState = {
    protocolVersion: DEVICE_PROTOCOL_VERSION,
    buildId: vOk.input.buildId,
    features: vOk.input.features,
  };
  const gwOk = negotiateDeviceHandshake(vOk.input, serverState);
  assert.equal(gwOk.ok, true);
  assert.equal(gwOk.protocolVersion, 3);
  assert.equal(gwOk.features.screen_read, true);
  assert.equal(gwOk.features.vscreen, true);

  const mcpOk = negotiateBridgeHandshake(vOk.input);
  assert.equal(mcpOk.ok, true);
  assert.equal(mcpOk.protocolVersion, 3);
  assert.equal(mcpOk.features.screen_read, true);

  for (const badId of ["dh-02-missing-build-id", "dh-03-unknown-protocol-version", "dh-07-corrupted-invalid-features-type"]) {
    const vBad = doc.vectors.find((v) => v.id === badId);
    const gwBad = negotiateDeviceHandshake(vBad.input, serverState);
    assert.equal(gwBad.ok, false, `device.mjs must reject ${badId}`);
    assert.equal(gwBad.status, "unsupported");
    const mcpBad = negotiateBridgeHandshake(vBad.input);
    assert.equal(mcpBad.ok, false, `mcp/privacy.mjs must reject ${badId}`);
    assert.equal(mcpBad.status, "unsupported");
  }
});

test("stage5-contracts: real computeVerdicts & validateGateResult match gate-result contract", () => {
  const checks = [
    { caseId: "gw-lint", required: true, status: "PASS", exitCode: 0, logRelPath: "logs/gw-lint.log", reason: "" },
    { caseId: "release-staging-readback", required: false, status: "N_A", exitCode: -1, logRelPath: "logs/release-staging-readback.log", reason: "Not applicable in offline profile" },
  ];
  const v = computeVerdicts("offline", checks);
  const report = {
    schemaVersion: 1,
    profile: "offline",
    sourceSha: "2a0ea0953235bcc62a29d87d200c2f7036ff1750",
    treeSha: "8f34a27cdb918312f6c83a8c007ccdc5b1752de5",
    generatedAt: "2026-12-20T05:00:00Z",
    codeVerdict: v.codeVerdict,
    releaseVerdict: v.releaseVerdict,
    exitCode: v.exitCode,
    counts: v.counts,
    checks,
  };
  assert.deepEqual(realValidateGateResult(report), ok());
});
