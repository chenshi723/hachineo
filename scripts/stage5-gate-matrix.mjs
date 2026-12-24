/**
 * scripts/stage5-gate-matrix.mjs —— Stage 5 设备矩阵（RFC4180 CSV）解析与严苛覆盖校验
 *
 * 职责：
 *   - RFC4180 CSV 解析器（parseRfc4180Csv）
 *   - 防串位变体匹配（rowMatchesVariant：禁止同引擎多变体间靠 engine token 串位）
 *   - 设备矩阵唯一键、SHA 绑定、纯 status 裁决与覆盖槽核验（evaluateDeviceMatrixCsv）
 */
import fs from "node:fs";
import {
  HEX40_RE,
  HEX64_RE,
  isNonEmptyString,
  isPlainObject,
} from "./stage5-gate-schema.mjs";

export const DEVICE_MATRIX_HEADER = [
  "caseId",
  "sourceSha",
  "artifactSha",
  "engine_variant",
  "android_sdk",
  "page_size_bytes",
  "device_type",
  "install_source",
  "status",
  "verified_items",
  "missing_or_blocker",
  "owner",
];

const VALID_MATRIX_STATUSES = new Set(["PASS", "FAIL", "BLOCKED", "NOT_RUN", "N_A"]);
const VALID_MATRIX_PAGE_SIZES = new Set(["4096", "16384"]);

/**
 * 严格 RFC4180 CSV 解析器：支持引号字段内逗号、换行与双引号转义 ""，拒绝未闭合引号、引号外非法字符与列数不一致。
 */
export function parseRfc4180Csv(rawText) {
  if (typeof rawText !== "string") {
    return { ok: false, error: "CSV input must be a string", rows: [] };
  }
  const text = rawText.charCodeAt(0) === 0xfeff ? rawText.slice(1) : rawText;
  if (text.length === 0) {
    return { ok: false, error: "CSV is empty", rows: [] };
  }

  const rows = [];
  let row = [];
  let field = "";
  let inQuotes = false;
  let atFieldStart = true;
  let justClosedQuote = false;

  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          field += '"';
          i++;
        } else {
          inQuotes = false;
          justClosedQuote = true;
        }
      } else {
        field += ch;
      }
      continue;
    }

    if (justClosedQuote) {
      if (ch === ",") {
        row.push(field);
        field = "";
        atFieldStart = true;
        justClosedQuote = false;
      } else if (ch === "\r") {
        if (text[i + 1] === "\n") i++;
        row.push(field);
        rows.push(row);
        row = [];
        field = "";
        atFieldStart = true;
        justClosedQuote = false;
      } else if (ch === "\n") {
        row.push(field);
        rows.push(row);
        row = [];
        field = "";
        atFieldStart = true;
        justClosedQuote = false;
      } else {
        return { ok: false, error: `Unexpected character '${ch}' after closing quote at offset ${i}`, rows: [] };
      }
      continue;
    }

    if (atFieldStart && ch === '"') {
      inQuotes = true;
      atFieldStart = false;
    } else if (ch === '"') {
      return { ok: false, error: `Unescaped quote in unquoted field at offset ${i}`, rows: [] };
    } else if (ch === ",") {
      row.push(field);
      field = "";
      atFieldStart = true;
    } else if (ch === "\r") {
      if (text[i + 1] === "\n") i++;
      row.push(field);
      rows.push(row);
      row = [];
      field = "";
      atFieldStart = true;
    } else if (ch === "\n") {
      row.push(field);
      rows.push(row);
      row = [];
      field = "";
      atFieldStart = true;
    } else {
      field += ch;
      atFieldStart = false;
    }
  }

  if (inQuotes) {
    return { ok: false, error: "Unclosed quoted field at EOF", rows: [] };
  }
  if (!atFieldStart || row.length > 0 || justClosedQuote) {
    row.push(field);
    rows.push(row);
  }
  return { ok: true, error: "", rows };
}

function parseSdkTokens(rawSdk) {
  if (!isNonEmptyString(rawSdk)) return null;
  const parts = String(rawSdk).split("/").map((p) => p.trim()).filter(Boolean);
  if (parts.length === 0) return null;
  const out = [];
  for (let i = 0; i < parts.length; i++) {
    const token = parts[i].replace(/^android\s+/i, "").trim();
    if (!/^\d{1,2}$/.test(token)) return null;
    out.push(token);
  }
  return out;
}

function parsePageSizeTokens(rawPs) {
  if (!isNonEmptyString(rawPs)) return null;
  const parts = String(rawPs).split("/").map((p) => p.trim()).filter(Boolean);
  if (parts.length === 0) return null;
  for (const p of parts) {
    if (!VALID_MATRIX_PAGE_SIZES.has(p)) return null;
  }
  return parts;
}

export function tokenizeVariantExpr(rawVariant) {
  return String(rawVariant || "")
    .toLowerCase()
    .split(/[/,\s()]+/)
    .map((t) => t.trim())
    .filter(Boolean);
}

/**
 * 判断设备矩阵行是否匹配目标变体：
 *   1. 优先精确匹配 variantId 或显式变体 token（如 "A1/A2 (HachiNeo agy)" -> ["a1","a2",...]）；
 *   2. 仅当未禁用 engine 回退、该 engine 在当前输入清单中未绑定多个变体（multiVariantEngines）、
 *      且该行未显式点名其他已知 variantId（knownVariantIds）时，才允许按 engine token 回退匹配。
 *   防止同一引擎存在 C1/C2 两个变体时，"C1 (codex)" 或泛化的 "codex" 行悄悄顶替 C2 证据。
 */
export function rowMatchesVariant(row, variantId, variantEngine = "", opts = {}) {
  const target = String(variantId || "").trim().toLowerCase();
  if (!target) return false;
  const raw = String(row?.engine_variant || "").trim().toLowerCase();
  if (raw === target) return true;
  const tokens = tokenizeVariantExpr(raw);
  if (tokens.includes(target)) return true;

  const engineLower = String(variantEngine || "").trim().toLowerCase();
  if (!engineLower || opts.allowEngineFallback === false) return false;
  if (!tokens.includes(engineLower)) return false;

  if (opts.multiVariantEngines instanceof Set && opts.multiVariantEngines.has(engineLower)) {
    return false;
  }
  if (opts.knownVariantIds instanceof Set) {
    for (const tok of tokens) {
      if (tok !== target && tok !== engineLower && opts.knownVariantIds.has(tok)) {
        return false;
      }
    }
  }
  return true;
}

function collectKnownArtifactDigests(inputs) {
  const allShas = new Set();
  const variantShas = new Map();
  const artifacts = inputs?.artifacts;
  if (!isPlainObject(artifacts)) return { allShas, variantShas };

  if (isPlainObject(artifacts.apks)) {
    for (const [variantId, entry] of Object.entries(artifacts.apks)) {
      if (!isPlainObject(entry)) continue;
      const s = String(entry.sha256 || "").trim().toLowerCase();
      if (HEX64_RE.test(s)) {
        allShas.add(s);
        variantShas.set(variantId.toLowerCase(), s);
      }
    }
  }
  for (const key of ["codex", "codexBinary", "droidhand"]) {
    const entry = artifacts[key];
    if (!isPlainObject(entry)) continue;
    for (const f of ["sha256", "sha256Bin", "sha256Zst"]) {
      const s = String(entry[f] || "").trim().toLowerCase();
      if (HEX64_RE.test(s)) allShas.add(s);
    }
  }
  const manPath = artifacts.releaseManifestPath;
  if (isNonEmptyString(manPath) && fs.existsSync(String(manPath))) {
    try {
      const doc = JSON.parse(fs.readFileSync(String(manPath), "utf8"));
      for (const f of ["sha256Bin", "sha256Zst"]) {
        const s = String(doc?.[f] || "").trim().toLowerCase();
        if (HEX64_RE.test(s)) allShas.add(s);
      }
    } catch {
      // Handled by release-signed-manifest.
    }
  }
  return { allShas, variantShas };
}

/**
 * 严格校验 candidate-device-matrix CSV：仅依据 status 列裁决，说明列文本绝不参与 PASS/FAIL 判定。
 */
export function evaluateDeviceMatrixCsv(csvText, ctx = {}) {
  const parsed = parseRfc4180Csv(csvText);
  if (!parsed.ok) {
    return {
      status: "FAIL",
      exitCode: 1,
      reason: `Device matrix CSV syntax error: ${parsed.error}`,
      log: `FAIL: ${parsed.error}\n`,
    };
  }

  const rows = parsed.rows;
  if (rows.length === 0) {
    return {
      status: "FAIL",
      exitCode: 1,
      reason: "Device matrix CSV is empty",
      log: "FAIL: CSV is empty\n",
    };
  }

  const header = rows[0];
  if (header.length !== DEVICE_MATRIX_HEADER.length || !DEVICE_MATRIX_HEADER.every((h, idx) => header[idx] === h)) {
    return {
      status: "FAIL",
      exitCode: 1,
      reason: `Invalid device matrix header: expected [${DEVICE_MATRIX_HEADER.join(",")}]`,
      log: `FAIL: expected header=${JSON.stringify(DEVICE_MATRIX_HEADER)}\nactual header=${JSON.stringify(header)}\n`,
    };
  }

  if (rows.length < 2) {
    return {
      status: "BLOCKED",
      exitCode: -1,
      reason: "Device matrix contains header only (no verified device rows)",
      log: "BLOCKED: device matrix has header only.\n",
    };
  }

  const expectedSourceSha = String(ctx.repoMeta?.sourceSha || "").trim();
  const { allShas: knownArtifactShas, variantShas } = collectKnownArtifactDigests(ctx.inputs);
  const apks = isPlainObject(ctx.inputs?.artifacts?.apks) ? ctx.inputs.artifacts.apks : {};

  const reqVariants = Array.isArray(ctx.inputs?.evidence?.requiredVariants) && ctx.inputs.evidence.requiredVariants.length > 0
    ? [...new Set([...ctx.inputs.evidence.requiredVariants.map(String), ...Object.keys(apks)])]
    : (Object.keys(apks).length > 0 ? Object.keys(apks) : ["agy", "codex"]);

  // 统一归一化 variantId -> engine 映射，并检测同引擎多变体以防止 engine token 串位。
  const variantEngines = new Map();
  const engineCounts = new Map();
  const knownVariantIds = new Set();
  for (const v of reqVariants) {
    const k = String(v || "").trim().toLowerCase();
    if (k) knownVariantIds.add(k);
  }
  for (const [variantId, entry] of Object.entries(apks)) {
    const k = String(variantId || "").trim().toLowerCase();
    if (k) knownVariantIds.add(k);
    if (!isPlainObject(entry)) continue;
    const eng = String(entry.engine || "").trim().toLowerCase();
    if (eng) {
      variantEngines.set(k, eng);
      engineCounts.set(eng, (engineCounts.get(eng) || 0) + 1);
    }
  }
  const multiVariantEngines = new Set(
    [...engineCounts.entries()].filter(([, count]) => count > 1).map(([eng]) => eng)
  );
  const matchOpts = { knownVariantIds, multiVariantEngines };

  const seenCompositeKeys = new Set();
  const parsedRows = [];
  const validationErrors = [];
  const failRows = [];
  const pendingRows = [];

  for (let i = 1; i < rows.length; i++) {
    const cols = rows[i];
    const rowNum = i + 1;
    if (cols.length !== DEVICE_MATRIX_HEADER.length) {
      validationErrors.push(`row ${rowNum}: column count mismatch (expected ${DEVICE_MATRIX_HEADER.length}, got ${cols.length})`);
      continue;
    }
    const rec = {};
    for (let c = 0; c < DEVICE_MATRIX_HEADER.length; c++) {
      rec[DEVICE_MATRIX_HEADER[c]] = cols[c];
    }

    for (const reqCol of ["caseId", "engine_variant", "android_sdk", "page_size_bytes", "device_type", "owner"]) {
      if (!isNonEmptyString(rec[reqCol])) {
        validationErrors.push(`row ${rowNum}: empty required field ${reqCol}`);
      }
    }

    if (!VALID_MATRIX_STATUSES.has(rec.status)) {
      validationErrors.push(`row ${rowNum} (${rec.caseId || "?"}): invalid status '${rec.status}' (allowed: PASS, FAIL, BLOCKED, NOT_RUN, N_A)`);
    }

    const compKey = [
      rec.caseId,
      rec.engine_variant,
      rec.android_sdk,
      rec.page_size_bytes,
      rec.device_type,
    ].join("\0");
    if (seenCompositeKeys.has(compKey)) {
      validationErrors.push(`row ${rowNum}: duplicate composite key (${rec.caseId}, ${rec.engine_variant}, ${rec.android_sdk}, ${rec.page_size_bytes}, ${rec.device_type})`);
    }
    seenCompositeKeys.add(compKey);

    const sdks = parseSdkTokens(rec.android_sdk);
    if (!sdks) {
      validationErrors.push(`row ${rowNum} (${rec.caseId}): invalid android_sdk '${rec.android_sdk}'`);
    }
    const pageSizes = parsePageSizeTokens(rec.page_size_bytes);
    if (!pageSizes) {
      validationErrors.push(`row ${rowNum} (${rec.caseId}): invalid page_size_bytes '${rec.page_size_bytes}'`);
    }

    if (!HEX40_RE.test(rec.sourceSha)) {
      validationErrors.push(`row ${rowNum} (${rec.caseId}): invalid sourceSha '${rec.sourceSha}'`);
    } else if (expectedSourceSha && rec.sourceSha !== expectedSourceSha) {
      validationErrors.push(`row ${rowNum} (${rec.caseId}): sourceSha mismatch (${rec.sourceSha} != ${expectedSourceSha})`);
    }

    let digestConflict = false;
    if (rec.status === "PASS") {
      if (!HEX64_RE.test(rec.artifactSha)) {
        digestConflict = true;
        validationErrors.push(`row ${rowNum} (${rec.caseId}): PASS row requires 64-hex lowercase artifactSha, got '${rec.artifactSha}'`);
      } else if (knownArtifactShas.size > 0 && !knownArtifactShas.has(rec.artifactSha)) {
        digestConflict = true;
        validationErrors.push(`row ${rowNum} (${rec.caseId}): artifactSha '${rec.artifactSha}' does not match any declared artifact in inputs`);
      } else if (variantShas.size > 0) {
        const matched = [];
        for (const [vKey, expectedSha] of variantShas.entries()) {
          const vEngine = variantEngines.get(vKey) || "";
          if (rowMatchesVariant(rec, vKey, vEngine, matchOpts)) {
            matched.push([vKey, expectedSha]);
          }
        }
        if (matched.length > 0) {
          const distinctShas = new Set(matched.map(([, s]) => s));
          if (distinctShas.size > 1) {
            digestConflict = true;
            validationErrors.push(
              `row ${rowNum} (${rec.caseId}): cross-variant digest conflict (${matched.map(([k]) => k).join(", ")} declare distinct APK SHA-256 digests; split into separate per-variant rows)`
            );
          } else if (!matched.every(([, s]) => s === rec.artifactSha)) {
            digestConflict = true;
            validationErrors.push(`row ${rowNum} (${rec.caseId}): artifactSha '${rec.artifactSha}' does not match declared variant digest`);
          }
        }
      }
    }

    rec._digestConflict = digestConflict;
    rec._sdks = sdks || [];
    rec._pageSizes = pageSizes || [];
    parsedRows.push(rec);

    if (rec.status === "FAIL") failRows.push(rec);
    else if (rec.status === "BLOCKED" || rec.status === "NOT_RUN") pendingRows.push(rec);
  }

  if (validationErrors.length > 0) {
    return {
      status: "FAIL",
      exitCode: 1,
      reason: `Device matrix validation failed: ${validationErrors[0]}`,
      log: `FAIL validation errors (${validationErrors.length}):\n${validationErrors.map((e) => `  - ${e}`).join("\n")}\n`,
    };
  }

  if (failRows.length > 0) {
    return {
      status: "FAIL",
      exitCode: 1,
      reason: `Device matrix contains ${failRows.length} FAIL row(s): ${failRows.map((r) => r.caseId).join(", ")}`,
      log: `FAIL rows:\n${failRows.map((r) => `  - ${r.caseId} [${r.status}]`).join("\n")}\n`,
    };
  }

  const reqSdks = Array.isArray(ctx.inputs?.evidence?.requiredSdks) && ctx.inputs.evidence.requiredSdks.length > 0
    ? ctx.inputs.evidence.requiredSdks.map((s) => String(s).replace(/^android\s+/i, "").trim())
    : ["15", "16", "17"];
  const reqPageSizes = Array.isArray(ctx.inputs?.evidence?.requiredPageSizes) && ctx.inputs.evidence.requiredPageSizes.length > 0
    ? ctx.inputs.evidence.requiredPageSizes.map(String)
    : ["4096", "16384"];
  const reqDeviceTypes = Array.isArray(ctx.inputs?.evidence?.requiredDeviceTypes) && ctx.inputs.evidence.requiredDeviceTypes.length > 0
    ? ctx.inputs.evidence.requiredDeviceTypes.map(String)
    : ["physical_device"];

  const missingCoverage = [];
  const nonPassCoverage = [];

  for (const variantId of reqVariants) {
    const variantKey = String(variantId || "").trim().toLowerCase();
    const variantEngine = variantEngines.get(variantKey) || "";
    const expectedSha = variantShas.get(variantKey) || "";
    for (const sdk of reqSdks) {
      for (const ps of reqPageSizes) {
        for (const dt of reqDeviceTypes) {
          const matching = parsedRows.filter((r) =>
            rowMatchesVariant(r, variantId, variantEngine, matchOpts) &&
            r._sdks.includes(sdk) &&
            r._pageSizes.includes(ps) &&
            r.device_type === dt
          );
          if (matching.length === 0) {
            missingCoverage.push(`${variantId}/Android-${sdk}/${ps}/${dt}`);
          } else if (
            !matching.some(
              (r) =>
                r.status === "PASS" &&
                !r._digestConflict &&
                (!expectedSha || r.artifactSha === expectedSha)
            )
          ) {
            nonPassCoverage.push(`${variantId}/Android-${sdk}/${ps}/${dt} (${matching.map((m) => m.status).join(",")})`);
          }
        }
      }
    }
  }

  if (pendingRows.length > 0 || missingCoverage.length > 0 || nonPassCoverage.length > 0) {
    const parts = [];
    if (pendingRows.length > 0) parts.push(`${pendingRows.length} pending row(s)`);
    if (missingCoverage.length > 0) parts.push(`${missingCoverage.length} missing coverage slot(s)`);
    if (nonPassCoverage.length > 0) parts.push(`${nonPassCoverage.length} non-PASS required slot(s)`);
    return {
      status: "BLOCKED",
      exitCode: -1,
      reason: `Device matrix incomplete: ${parts.join(", ")}`,
      log: [
        pendingRows.length ? `Pending rows:\n${pendingRows.map((r) => `  - ${r.caseId} [${r.status}]`).join("\n")}` : "",
        missingCoverage.length ? `Missing coverage:\n${missingCoverage.map((m) => `  - ${m}`).join("\n")}` : "",
        nonPassCoverage.length ? `Non-PASS coverage:\n${nonPassCoverage.map((m) => `  - ${m}`).join("\n")}` : "",
      ].filter(Boolean).join("\n") + "\n",
    };
  }

  const passCount = parsedRows.filter((r) => r.status === "PASS").length;
  return {
    status: "PASS",
    exitCode: 0,
    reason: "",
    log: `PASS: device matrix verified (${parsedRows.length} rows, ${passCount} PASS, 0 FAIL, full required coverage)\n`,
  };
}
