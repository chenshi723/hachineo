// ─────────────────────────────────────────────────────────────────────
//  extension-store.mjs —— 统一扩展配置单写者、序列化锁与防复活墓碑（L1）
//
//  设计合同（Stage 4A [21][22][24][50]）：
//    · 唯一序列化锁 withExtLock 下沉至 L1（供 ext-cli / engine-catalog / extensions 共用）
//    · 唯一 TOML 写入口：严格读取 → 无损编辑 → expectedRevision 冲突检测 →
//      0600 + fsync + 原子换名 → 读回 SHA-256 校验 → 可选 userconf 自写登记
//    · 已删除 MCP 写入 tombstones（.ext-tombstones.json），防旧分片救援复活
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import {
  editCodexMcpTomlText,
  editCodexSkillOverrideTomlText,
  parseCodexMcpFromToml,
  parseCodexSkillOverridesFromToml,
  readTomlStrict,
  restoreCodexSkillOverrideTomlText,
  sha256Text,
  validateTomlSyntax,
} from "./toml-codec.mjs";
import { writeAtomic } from "./statefile.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";

const MAX_CONFIG_TOML_BYTES = 1 << 20;
const MAX_TOMBSTONE_BYTES = 4 << 20;
const TOMBSTONE_FILE = ".ext-tombstones.json";

let EXT_LOCK = Promise.resolve();

/** 全局唯一扩展配置写锁（串行化 MCP / Plugin / Skill 配置写操作，前序失败不卡死队列） */
export function withExtLock(fn) {
  const job = EXT_LOCK.then(fn);
  EXT_LOCK = job.catch(() => { /* 前序任务失败不阻塞后续队列 */ });
  return job;
}

/** stdio MCP 参数拼回单行命令行时按需加引号，避免含空格 / 引号的参数在编辑保存时被切碎 */
export function quoteStdioArg(v) {
  const s = String(v);
  if (s === "") return '""';
  if (!/[\s"'\\]/.test(s)) return s;
  return '"' + s.replace(/([\\"])/g, "\\$1") + '"';
}

/** 拆单行 stdio MCP 命令行：支持双引号内转义（\"、\\）与单引号，与 quoteStdioArg 互逆 */
export function parseStdioTarget(target) {
  const out = [];
  const re = /"((?:\\.|[^"\\])*)"|'([^']*)'|(\S+)/g;
  for (let m; (m = re.exec(String(target || ""))); ) {
    if (m[1] != null) out.push(m[1].replace(/\\([\\"])/g, "$1"));
    else if (m[2] != null) out.push(m[2]);
    else out.push(m[3]);
  }
  return out;
}

/** mcp add 的参数拼装（addMcp 与 editMcp 共用；parts 给 stdio 用，还原存量定义时按字段精确传，别再按空白重切） */
export const mcpAddArgs = (transport, name, target, env, headers, parts) => {
  const args = ["mcp", "add", "-s", "user", "--transport", transport, name];
  if (transport !== "stdio") args.push(target);
  for (const kv of [].concat(env || [])) if (/^[A-Za-z_][A-Za-z0-9_]*=/.test(kv)) args.push("-e", kv);
  for (const h of [].concat(headers || [])) if (String(h).includes(":")) args.push("--header", String(h));
  if (transport === "stdio") {
    args.push("--", ...(parts || parseStdioTarget(target)));
  }
  return args;
};

function isUserCodexConfig(file) {
  try {
    const defaultCfg = path.resolve(path.join(CFG.home, ".codex", "config.toml"));
    return path.resolve(file) === defaultCfg;
  } catch { return false; }
}

/** 原子写入 TOML 并做换名前字节数/语法/修订复核与读回校验（失败绝不改动原文件） */
export function atomicWriteVerifiedToml(codexHome, file, content, { expectedRevision = undefined, markUserConf = true } = {}) {
  const text = String(content ?? "");
  const outBytes = Buffer.byteLength(text, "utf8");
  if (outBytes > MAX_CONFIG_TOML_BYTES) {
    return { ok: false, reason: "oversized_output", message: `rendered config.toml exceeds ${MAX_CONFIG_TOML_BYTES} bytes (${outBytes})` };
  }
  const syn = validateTomlSyntax(text);
  if (!syn.ok) {
    return { ok: false, reason: "invalid_toml_output", message: `refused to write invalid config.toml: ${syn.error}` };
  }
  const pre = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!pre.ok) return { ok: false, reason: pre.reason, message: `refused to modify config.toml: ${pre.reason}` };
  if (expectedRevision !== undefined && expectedRevision !== pre.revision) {
    return {
      ok: false,
      code: "REVISION_CONFLICT",
      reason: "revision_conflict",
      currentRevision: pre.revision,
      message: "config.toml changed concurrently",
    };
  }
  const trackUc = Boolean(markUserConf && isUserCodexConfig(file));
  const ucb = trackUc ? ucAppBegin() : null;
  fs.mkdirSync(codexHome, { recursive: true, mode: 0o700 });
  if (!writeAtomic(file, text, { mode: 0o600 })) {
    return { ok: false, reason: "write_failed", ambiguous: false, mainWritten: false, message: "atomic write failed" };
  }
  const wantRev = sha256Text(text);
  const post = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!post.ok || post.revision !== wantRev) {
    return { ok: false, reason: "readback_mismatch", ambiguous: true, mainWritten: true, message: "read-back verification failed" };
  }
  if (trackUc) ucAppWrote([".codex/config.toml"], ucb);
  return { ok: true, revision: wantRev };
}

/** 读取指定 codexHome 的扩展配置只读快照（含 revision、MCP 列表、Skill 覆盖、诊断状态） */
export function readCodexExtensionsSnapshot(codexHome) {
  const dir = String(codexHome || "").trim();
  if (!dir) return { ok: false, reason: "missing_codex_home", revision: "", mcp: [], skills: { byName: {}, byPath: {}, entries: [] } };
  const file = path.join(dir, "config.toml");
  const rd = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!rd.ok) return { ok: false, reason: rd.reason, revision: "", mcp: [], skills: { byName: {}, byPath: {}, entries: [] } };
  const syn = validateTomlSyntax(rd.text);
  return {
    ok: syn.ok,
    ...(syn.ok ? {} : { reason: "invalid_toml", error: syn.error }),
    exists: rd.exists,
    revision: rd.revision,
    mcp: parseCodexMcpFromToml(rd.text),
    skills: parseCodexSkillOverridesFromToml(rd.text),
  };
}

function readTombstoneMapStrict(codexHome) {
  const fp = path.join(codexHome, TOMBSTONE_FILE);
  try {
    const st = fs.lstatSync(fp);
    if (st.isSymbolicLink()) return { ok: false, reason: "tombstone_symlink", map: {} };
    if (!st.isFile()) return { ok: false, reason: "tombstone_not_file", map: {} };
    if (st.size > MAX_TOMBSTONE_BYTES) return { ok: false, reason: "tombstone_oversized", map: {} };
    const j = JSON.parse(fs.readFileSync(fp, "utf8"));
    if (!j || typeof j !== "object" || Array.isArray(j) || !j.mcp || typeof j.mcp !== "object" || Array.isArray(j.mcp)) {
      return { ok: false, reason: "tombstone_corrupt", map: {} };
    }
    return { ok: true, map: { ...j.mcp }, exists: true };
  } catch (err) {
    if (err?.code === "ENOENT") return { ok: true, map: {}, exists: false };
    return { ok: false, reason: err?.code || "tombstone_unreadable", map: {} };
  }
}

function writeTombstoneMapStrict(codexHome, mcpMap) {
  const entries = Object.entries(mcpMap || {})
    .filter(([k, v]) => typeof k === "string" && k.trim() && Number.isFinite(Number(v)))
    .sort((a, b) => Number(b[1]) - Number(a[1]));
  const fp = path.join(codexHome, TOMBSTONE_FILE);
  try {
    const st = fs.lstatSync(fp);
    if (st.isSymbolicLink() || !st.isFile()) return false;
  } catch (err) {
    if (err?.code !== "ENOENT") return false;
  }
  try { fs.mkdirSync(codexHome, { recursive: true, mode: 0o700 }); } catch { return false; }
  const payload = JSON.stringify({ version: 1, mcp: Object.fromEntries(entries) }, null, 2) + "\n";
  if (Buffer.byteLength(payload, "utf8") > MAX_TOMBSTONE_BYTES) return false;
  if (!writeAtomic(fp, payload, { mode: 0o600 })) return false;
  const rd = readTombstoneMapStrict(codexHome);
  return rd.ok;
}

/** 严格读取已显式删除的 MCP 名称墓碑集合（不可读/损坏/非文件时返回 ok:false 供救援 fail-closed） */
export function readMcpTombstonesStrict(codexHome) {
  const dir = String(codexHome || "").trim();
  if (!dir) return { ok: false, reason: "missing_codex_home", names: new Set() };
  const r = readTombstoneMapStrict(dir);
  return r.ok ? { ok: true, names: new Set(Object.keys(r.map)) } : { ok: false, reason: r.reason, names: new Set() };
}

/** 读取已显式删除的 MCP 名称墓碑集合（供只读场景使用） */
export function readMcpTombstones(codexHome) {
  const r = readMcpTombstonesStrict(codexHome);
  return r.ok ? r.names : new Set();
}

export function recordMcpTombstone(codexHome, name) {
  const dir = String(codexHome || "").trim(), nm = String(name || "").trim();
  if (!dir || !nm) return false;
  const cur = readTombstoneMapStrict(dir);
  if (!cur.ok) return false;
  cur.map[nm] = Date.now();
  return writeTombstoneMapStrict(dir, cur.map);
}

export function clearMcpTombstone(codexHome, name) {
  const dir = String(codexHome || "").trim(), nm = String(name || "").trim();
  if (!dir || !nm) return false;
  const cur = readTombstoneMapStrict(dir);
  if (!cur.ok) return false;
  if (!Object.prototype.hasOwnProperty.call(cur.map, nm)) return true;
  delete cur.map[nm];
  return writeTombstoneMapStrict(dir, cur.map);
}

/** 统一无损更新 $CODEX_HOME/config.toml 的 MCP 段落（含墓碑事务、修订号复核与读回校验） */
export function mutateCodexMcpToml(codexHome, op, spec = {}, {
  rejectDuplicate = false,
  expectedRevision = undefined,
  requireExpectedRevision = false,
  markUserConf = true,
  updateTombstone = true,
} = {}) {
  const dir = String(codexHome || "").trim();
  if (!dir) return { ok: false, reason: "missing_codex_home", message: "CODEX_HOME unavailable" };
  const file = path.join(dir, "config.toml");
  const rd = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!rd.ok) return { ok: false, reason: rd.reason, message: `refused to modify config.toml: ${rd.reason}` };
  if (requireExpectedRevision && (typeof expectedRevision !== "string" || !expectedRevision.trim())) {
    return {
      ok: false,
      status: 409,
      code: "REVISION_CONFLICT",
      reason: "revision_required",
      currentRevision: rd.revision,
      message: "expectedRevision required",
    };
  }
  if (expectedRevision !== undefined && expectedRevision !== rd.revision) {
    return {
      ok: false,
      status: 409,
      code: "REVISION_CONFLICT",
      reason: "revision_conflict",
      currentRevision: rd.revision,
      message: "config.toml changed concurrently",
    };
  }
  const edited = editCodexMcpTomlText(rd.text, op, spec, { rejectDuplicate });
  if (!edited.ok) return edited;

  // 删除/改名先提交防复活墓碑，新增/启用先清旧墓碑（墓碑读写失败时绝不改动 config.toml）
  const nameKey = String(spec?.name || "").trim();
  const oldKey = String(spec?.oldName || "").trim();
  const needRecordTomb = Boolean(updateTombstone && nameKey && (op === "remove" || (op === "edit" && oldKey && oldKey !== nameKey)));
  const needClearTomb = Boolean(updateTombstone && nameKey && (op === "add" || op === "enable" || (op === "edit" && oldKey && oldKey !== nameKey)));
  let prevTombMap = null;
  if (needRecordTomb || needClearTomb) {
    const curTomb = readTombstoneMapStrict(dir);
    if (!curTomb.ok) return { ok: false, reason: curTomb.reason || "tombstone_unreadable", message: "cannot read MCP tombstone store" };
    const nextMap = { ...curTomb.map };
    let tombChanged = false;
    if (needRecordTomb) {
      const tombTarget = op === "remove" ? nameKey : oldKey;
      nextMap[tombTarget] = Date.now();
      tombChanged = true;
    }
    if (needClearTomb && Object.prototype.hasOwnProperty.call(nextMap, nameKey)) {
      delete nextMap[nameKey];
      tombChanged = true;
    }
    if (tombChanged) {
      prevTombMap = { ...curTomb.map };
      if (!writeTombstoneMapStrict(dir, nextMap)) {
        return {
          ok: false,
          reason: needRecordTomb ? "tombstone_write_failed" : "tombstone_clear_failed",
          message: needRecordTomb ? "failed to persist MCP delete tombstone" : "failed to clear MCP delete tombstone",
        };
      }
    }
  }

  if (op === "remove" && edited.removed === false) {
    return { ok: true, removed: false, revision: rd.revision };
  }
  const wr = atomicWriteVerifiedToml(dir, file, edited.text, { expectedRevision: rd.revision, markUserConf });
  if (!wr.ok) {
    // 换名后读回失败（ambiguous/mainWritten）：主文件已落地，严禁回滚删除墓碑导致两文件失配
    if (wr.ambiguous === true) {
      return { ...wr, tombstoneKept: Boolean(prevTombMap !== null) };
    }
    if (prevTombMap !== null) writeTombstoneMapStrict(dir, prevTombMap);
    return wr;
  }
  return { ok: true, removed: Boolean(edited.removed), revision: wr.revision };
}

/** 批量原子写入一组找回的 MCP 服务器至全局 config.toml（一次内存渲染 + 一次验证换名，绝不半途落盘） */
export function batchAddCodexMcpToml(codexHome, specs = [], { expectedRevision = undefined, markUserConf = true } = {}) {
  const dir = String(codexHome || "").trim();
  if (!dir) return { ok: false, reason: "missing_codex_home", message: "CODEX_HOME unavailable" };
  if (!Array.isArray(specs) || specs.length === 0) return { ok: true, added: [] };
  const file = path.join(dir, "config.toml");
  const rd = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!rd.ok) return { ok: false, reason: rd.reason, message: `refused to modify config.toml: ${rd.reason}` };
  if (expectedRevision !== undefined && expectedRevision !== rd.revision) {
    return { ok: false, status: 409, code: "REVISION_CONFLICT", reason: "revision_conflict", currentRevision: rd.revision, message: "config.toml changed concurrently" };
  }
  let curText = rd.text;
  const added = [];
  for (const spec of specs) {
    const edited = editCodexMcpTomlText(curText, "add", spec, { rejectDuplicate: true });
    if (!edited.ok) return { ok: false, reason: edited.reason || "edit_failed", failedName: spec?.name || "", message: edited.message || "edit failed" };
    curText = edited.text;
    added.push(String(spec.name));
  }
  const wr = atomicWriteVerifiedToml(dir, file, curText, { expectedRevision: rd.revision, markUserConf });
  if (!wr.ok) return wr;
  return { ok: true, added, revision: wr.revision };
}

/** 统一无损更新 $CODEX_HOME/config.toml 的 [[skills.config]] 段落（支持按 name 或按 path 禁用） */
export function mutateCodexSkillOverrideToml(codexHome, target, enabled, {
  expectedRevision = undefined,
  requireExpectedRevision = false,
  markUserConf = true,
} = {}) {
  const dir = String(codexHome || "").trim();
  if (!dir) return { ok: false, reason: "missing_codex_home", message: "CODEX_HOME unavailable" };
  const file = path.join(dir, "config.toml");
  const rd = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!rd.ok) return { ok: false, reason: rd.reason, message: `refused to modify config.toml: ${rd.reason}` };
  if (requireExpectedRevision && (typeof expectedRevision !== "string" || !expectedRevision.trim())) {
    return {
      ok: false,
      status: 409,
      code: "REVISION_CONFLICT",
      reason: "revision_required",
      currentRevision: rd.revision,
      message: "expectedRevision required",
    };
  }
  if (expectedRevision !== undefined && expectedRevision !== rd.revision) {
    return {
      ok: false,
      status: 409,
      code: "REVISION_CONFLICT",
      reason: "revision_conflict",
      currentRevision: rd.revision,
      message: "config.toml changed concurrently",
    };
  }
  const edited = editCodexSkillOverrideTomlText(rd.text, target, enabled);
  if (!edited.ok) return edited;
  const wr = atomicWriteVerifiedToml(dir, file, edited.text, { expectedRevision: rd.revision, markUserConf });
  if (!wr.ok) return wr;
  return { ...wr, prevBlocks: edited.prevBlocks || [], prevRevision: rd.revision };
}

/** 按快照与期望修订号精确恢复 [[skills.config]] 原状（用于组件联动失败回滚） */
export function restoreCodexSkillOverrideToml(codexHome, target, prevBlocks = [], {
  expectedRevision = undefined,
  markUserConf = true,
} = {}) {
  const dir = String(codexHome || "").trim();
  if (!dir) return { ok: false, reason: "missing_codex_home", message: "CODEX_HOME unavailable" };
  const file = path.join(dir, "config.toml");
  const rd = readTomlStrict(file, MAX_CONFIG_TOML_BYTES);
  if (!rd.ok) return { ok: false, reason: rd.reason, message: `refused to restore config.toml: ${rd.reason}` };
  if (expectedRevision !== undefined && expectedRevision !== rd.revision) {
    return { ok: false, status: 409, code: "REVISION_CONFLICT", reason: "revision_conflict", currentRevision: rd.revision, message: "config.toml changed before rollback" };
  }
  const edited = restoreCodexSkillOverrideTomlText(rd.text, target, prevBlocks);
  if (!edited.ok) return edited;
  return atomicWriteVerifiedToml(dir, file, edited.text, { expectedRevision: rd.revision, markUserConf });
}

/** 计算包含遗留 extOff.mcp 的 Codex MCP 修订号（无遗留停用项时严格等于 config.toml 修订号，兼容存量契约） */
export function computeCodexMcpRevision(codexHome, offMcp = null) {
  const snap = readCodexExtensionsSnapshot(codexHome);
  if (!snap.ok) return { ok: false, reason: snap.reason || "read_failed", revision: "", tomlRevision: "", snap };
  const entries = offMcp && typeof offMcp === "object" && !Array.isArray(offMcp)
    ? Object.entries(offMcp).sort((a, b) => (a[0] < b[0] ? -1 : (a[0] > b[0] ? 1 : 0)))
    : [];
  if (!entries.length) return { ok: true, revision: snap.revision, tomlRevision: snap.revision, snap };
  const offHash = sha256Text(JSON.stringify(entries)).slice(0, 16);
  return { ok: true, revision: `${snap.revision}+off:${offHash}`, tomlRevision: snap.revision, snap };
}

/** 校验包含遗留 extOff.mcp 的 MCP 修订号，并拆出底层 TOML 修订号供 mutateCodexMcpToml 使用 */
export function verifyCodexMcpRevision(codexHome, offMcp, expectedRevision, requireExpectedRevision = false) {
  const cur = computeCodexMcpRevision(codexHome, offMcp);
  if (!cur.ok) return { ok: false, reason: cur.reason, currentRevision: "", tomlRevision: "", snap: cur.snap };
  if (requireExpectedRevision && (typeof expectedRevision !== "string" || !expectedRevision.trim())) {
    return { ok: false, status: 409, code: "REVISION_CONFLICT", reason: "revision_required", currentRevision: cur.revision, tomlRevision: cur.tomlRevision, snap: cur.snap };
  }
  if (expectedRevision !== undefined && expectedRevision !== cur.revision) {
    return { ok: false, status: 409, code: "REVISION_CONFLICT", reason: "revision_conflict", currentRevision: cur.revision, tomlRevision: cur.tomlRevision, snap: cur.snap };
  }
  return { ok: true, currentRevision: cur.revision, tomlRevision: cur.tomlRevision, snap: cur.snap };
}
