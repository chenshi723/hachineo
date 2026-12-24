// ─────────────────────────────────────────────────────────────────────
//  codex-pool-dirs.mjs —— Codex 分片键、稳定 SQLite 目录与隔离 HOME 准备（L1）
//
//  核心不变量：
//    · codexSqliteHome 固定映射到稳定目录 <baseDir>/_sqlite/main，
//      绝不将 trustDomain / providerKey / authIdentity / cfgTag / port / slotId
//      等易变参数拼入 SQLite 路径哈希，根治 #47002 全会话失忆。
//    · 运行时 codexHome 仍按 slot 独占隔离，支持同工作区并发多会话零互相践踏。
//    · syncShardAuthBack 严格防凭据复活：全局 auth.json 不存在时绝不反向拷回。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { buildAndroidSafetyRules, buildSafeConfigToml, isDeviceMcpServerConfig } from "./codex-guard.mjs";
import { isCodexCustomId, parseCodexMcpFromToml, readCodexSkillOverrideDetails } from "./engine-catalog.mjs";
import { batchAddCodexMcpToml, readMcpTombstonesStrict } from "./extension-store.mjs";
import { validateTomlSyntax } from "./toml-codec.mjs";
import {
  extractAuthIdentity, isShardAuthStrictlyNewer, linkSharedDir, migrateLegacySqliteIfNeeded,
} from "./codex-dir-migrate.mjs";
import {
  computeCanonicalCatalogHash, computeInstructionFilesDigest, computeMcpCredentialsDigest,
  computeSkillsDiscoveryDigest, isSameDirOrAlias, killRunChildren, linkSharedUserAgents,
  linkSharedUserPrompts, matchesAuthSelector,
} from "./codex-pool-helpers.mjs";

const MAX_AUTH_FILE_BYTES = 2 << 20;
const MAX_SHARD_CONFIG_BYTES = 1 << 20;
const MCP_RESCUE_MARKER = ".mcp-shard-rescue-v1";
const VOLATILE_ENV_KEYS = new Set(["CCAPP_RUN_ID"]);

/** 构造逻辑分组键与运行时槽位分片键（slotId=0 保持历史 key 兼容；unattended 与 Peer 域强制隔离） */
export function shardKeyOf({
  trustDomain = "untrusted:default",
  providerKey = "openai",
  authIdentity = "anonymous",
  unattended = false,
  peerDomain = "",
  slotId = 0,
} = {}) {
  const td = String(trustDomain || "untrusted:default").trim();
  const pk = String(providerKey || "openai").trim();
  const ai = String(authIdentity || "anonymous").trim();
  const unatt = Boolean(unattended);
  const pd = String(peerDomain || "").trim();
  const slot = Number.isInteger(slotId) && slotId > 0 ? slotId : 0;
  const baseKey = pd ? `${td}|${pk}|${ai}|${pd}` : (unatt ? `${td}|${pk}|${ai}|unattended` : `${td}|${pk}|${ai}`);
  const key = slot > 0 ? `${baseKey}#slot:${slot}` : baseKey;
  const hash = crypto.createHash("sha256").update(key).digest("hex").slice(0, 24);
  return { key, baseKey, hash, slotId: slot, unattended: unatt, peerDomain: pd, trustDomain: td, providerKey: pk, authIdentity: ai };
}

/** 默认 Codex 分片持久化根目录（位于 ~/.codnexture/shards，避开 ~/.cache 清理误删） */
export const defaultCodexShardsBase = () => path.join(CFG.home, ".codnexture", "shards");

/** 稳定 SQLite 状态库目录（与信任域、中转配置、端口、认证身份、并发槽位完全解耦） */
export function stableCodexSqliteHome(baseDir = defaultCodexShardsBase()) {
  return path.join(path.resolve(baseDir), "_sqlite", "main");
}

/** 计算分片独占的运行时 CODEX_HOME 与跨分片稳定的 CODEX_SQLITE_HOME */
export function shardDirsOf(shardInfo, baseDir = defaultCodexShardsBase()) {
  const resolvedBase = path.resolve(baseDir);
  const hash = typeof shardInfo === "string"
    ? crypto.createHash("sha256").update(shardInfo).digest("hex").slice(0, 24)
    : shardInfo.hash;
  const root = path.join(resolvedBase, hash);
  return { root, codexHome: path.join(root, "home"), codexSqliteHome: stableCodexSqliteHome(resolvedBase) };
}

export function isOAuthShardInfo(info) {
  const ai = String(info?.authIdentity || "");
  const pk = String(info?.providerKey || "");
  if (ai.startsWith("apikey:") || isCodexCustomId(pk) || pk === "codex-openai") return false;
  return pk === "codex-chatgpt" || pk === "chatgpt" || ai === "oauth" || ai === "default" || ai === "device-login" || ai === "anonymous";
}

export const userCodexHomeDir = () => path.resolve(String(process.env.CODEX_HOME || "").trim() || path.join(CFG.home, ".codex"));

function isSkillPathDisabled(realDir, mdPath, disabledPathSet) {
  if (!disabledPathSet || disabledPathSet.size === 0) return false;
  for (const dp of disabledPathSet) {
    if (!dp) continue;
    if (isSameDirOrAlias(realDir, dp) || isSameDirOrAlias(mdPath, dp)) return true;
  }
  return false;
}

function readSkillFrontmatterName(mdPath) {
  try {
    const raw = fs.readFileSync(mdPath, "utf8").slice(0, 4096);
    const fm = /^---\r?\n([\s\S]{1,4096}?)\r?\n---/.exec(raw);
    const nm = fm ? /^\s*name\s*:\s*(.+?)\s*$/m.exec(fm[1]) : null;
    return nm ? nm[1].replace(/^["']|["']$/g, "").trim() : "";
  } catch { return ""; }
}

export function linkSharedSkills(userHome, targetCodexHome, disabledSet = new Set(), disabledPathSet = new Set()) {
  if (isSameDirOrAlias(targetCodexHome, userHome)) return;
  const dstRoot = path.join(targetCodexHome, "skills");
  try {
    fs.mkdirSync(dstRoot, { recursive: true, mode: 0o700 });
    for (const ent of fs.readdirSync(dstRoot, { withFileTypes: true })) {
      if (ent.isSymbolicLink()) try { fs.unlinkSync(path.join(dstRoot, ent.name)); } catch { /* 清理过期技能软链忽略 */ }
    }
    const linked = new Set();
    for (const srcRoot of [path.join(CFG.home, ".agents", "skills"), path.join(userHome, "skills")]) {
      let ents = [];
      try { ents = fs.readdirSync(srcRoot, { withFileTypes: true }); } catch { /* 源技能目录不存在 */ continue; }
      for (const ent of ents) {
        if (ent.name.startsWith(".") || disabledSet.has(ent.name) || linked.has(ent.name)) continue;
        try {
          const real = fs.realpathSync(path.join(srcRoot, ent.name));
          if (!fs.statSync(real).isDirectory()) continue;
          const md = path.join(real, "SKILL.md");
          if (fs.existsSync(md) && fs.lstatSync(md).isSymbolicLink()) continue;
          if (isSkillPathDisabled(real, md, disabledPathSet)) continue;
          const fmName = fs.existsSync(md) ? readSkillFrontmatterName(md) : "";
          if (fmName && disabledSet.has(fmName)) continue;
          const dst = path.join(dstRoot, ent.name);
          if (!fs.existsSync(dst)) { fs.symlinkSync(real, dst, "dir"); linked.add(ent.name); }
        } catch { /* 无效技能跳过 */ }
      }
    }
  } catch { /* 同步技能目录失败不阻断冷启 */ }
}

const PEER_SHARD_LEGACY_NAMES = [".credentials.json", "mcp-credentials.json", "skills", "AGENTS.md", "AGENTS.override.md", "prompts", "commands"];
/** 清理旧版 Peer 分片升级可能遗留的 MCP 凭据与用户技能/指令软链（严格仅作用于独立分片，验证全部消失）。 */
export function purgePeerShardLegacyState(targetCodexHome, userHome = userCodexHomeDir()) {
  if (!targetCodexHome || isSameDirOrAlias(targetCodexHome, userHome)) return { ok: true, purged: false };
  let purged = false;
  for (const name of PEER_SHARD_LEGACY_NAMES) {
    const p = path.join(targetCodexHome, name);
    try { fs.lstatSync(p); } catch (e) { if (e?.code === "ENOENT") continue; return { ok: false, reason: "peer_shard_purge_unreadable" }; }
    try { fs.rmSync(p, { recursive: true, force: true }); purged = true; } catch { /* 下面复核是否仍残留 */ }
    try { fs.lstatSync(p); return { ok: false, reason: "peer_shard_purge_failed" }; }
    catch (e) { if (e?.code !== "ENOENT") return { ok: false, reason: "peer_shard_purge_verify_failed" }; }
  }
  return { ok: true, purged };
}

/** 热分片复用时统一刷新 AGENTS / prompts / skills 共享链接与全局 MCP 凭据（含撤权同步，返回凭据同步结果供池层隔离） */
export function syncWarmShardLinks(userHome, targetCodexHome, disabledSkills = [], disabledSkillPaths = []) {
  if (isSameDirOrAlias(targetCodexHome, userHome)) return { ok: true, status: "same_path", synced: false, purged: false, reason: "same_path" };
  linkSharedUserAgents(userHome, targetCodexHome);
  linkSharedUserPrompts(userHome, targetCodexHome);
  linkSharedSkills(userHome, targetCodexHome, new Set(disabledSkills), new Set(disabledSkillPaths));
  return syncGlobalMcpCredsToShard(userHome, targetCodexHome);
}

/** 将全局 MCP OAuth .credentials.json 同步至分片（显式区分 absent/revoked/unreadable/failed，撤权失败绝不伪装成已清空） */
export function syncGlobalMcpCredsToShard(userHome, targetCodexHome) {
  if (isSameDirOrAlias(userHome, targetCodexHome)) return { ok: true, status: "same_path", synced: false, purged: false, reason: "same_path" };
  const src = path.join(userHome, ".credentials.json");
  const dst = path.join(targetCodexHome, ".credentials.json");
  const purgeDst = () => {
    try { fs.lstatSync(dst); }
    catch (err) {
      if (err?.code === "ENOENT") return { ok: true, status: "absent", synced: false, purged: false, reason: "no_global_creds" };
      return { ok: false, status: "unreadable", synced: false, purged: false, reason: "dst_unreadable" };
    }
    try { fs.rmSync(dst, { force: true }); } catch { /* 下面复核文件是否真消失 */ }
    try {
      fs.lstatSync(dst);
      return { ok: false, status: "failed", synced: false, purged: false, reason: "purge_failed" };
    } catch (err) {
      if (err?.code === "ENOENT") return { ok: true, status: "revoked", synced: true, purged: true, reason: "global_creds_revoked" };
      return { ok: false, status: "failed", synced: false, purged: false, reason: "purge_verify_failed" };
    }
  };
  let srcRaw = null;
  try {
    const st = fs.lstatSync(src);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_AUTH_FILE_BYTES) return purgeDst();
    srcRaw = fs.readFileSync(src);
  } catch (err) {
    if (err?.code === "ENOENT") return purgeDst();
    return { ok: false, status: "unreadable", synced: false, purged: false, reason: "src_unreadable" };
  }
  try {
    const dstSt = fs.lstatSync(dst);
    if (dstSt.isSymbolicLink()) {
      fs.unlinkSync(dst);
    } else if (dstSt.isFile() && dstSt.size <= MAX_AUTH_FILE_BYTES) {
      const dstRaw = fs.readFileSync(dst);
      if (dstRaw.equals(srcRaw)) return { ok: true, status: "identical", synced: false, purged: false, reason: "identical" };
    }
  } catch (err) {
    if (err?.code !== "ENOENT") return { ok: false, status: "unreadable", synced: false, purged: false, reason: "dst_unreadable" };
  }
  const tmp = `${dst}.tmp-${process.pid}-${crypto.randomBytes(6).toString("hex")}`;
  try {
    fs.writeFileSync(tmp, srcRaw, { mode: 0o600 });
    fs.renameSync(tmp, dst);
    return { ok: true, status: "copied", synced: true, purged: false, reason: "copied" };
  } catch {
    try { fs.rmSync(tmp, { force: true }); } catch { /* gw-lint-allow-empty-catch: 清理失败临时文件不影响返回 copy_failed */ }
    return { ok: false, status: "failed", synced: false, purged: false, reason: "copy_failed" };
  }
}

export function readUserCodexMcpMap(userHome) {
  const out = {};
  try {
    for (const s of parseCodexMcpFromToml(fs.readFileSync(path.join(userHome, "config.toml"), "utf8"))) {
      if (s.enabled === false) continue;
      const url = String(s.url || "").trim(), cmd = String(s.command || "").trim();
      if (!url && !cmd) continue;
      out[s.name] = {
        ...(url
          ? { url, bearerTokenEnvVar: s.bearerTokenEnvVar || "", headers: s.headers || {}, envHttpHeaders: s.envHttpHeaders || {}, oauth: s.oauth || {} }
          : { command: cmd, args: s.args || [], cwd: s.cwd || "", env: s.env || {}, envVars: s.envVars || [] }),
        enabled: !s.hasUnsupportedToolsSubtable,
        required: Boolean(s.required),
        ...(s.defaultToolsApprovalMode ? { defaultToolsApprovalMode: s.defaultToolsApprovalMode } : {}),
        ...(s.startupTimeoutSec ? { startupTimeoutSec: s.startupTimeoutSec } : {}),
        ...(s.toolTimeoutSec ? { toolTimeoutSec: s.toolTimeoutSec } : {}),
        ...(Array.isArray(s.enabledTools) ? { enabledTools: s.enabledTools } : {}),
        ...(Array.isArray(s.disabledTools) ? { disabledTools: s.disabledTools } : {}),
        ...(s.tools && typeof s.tools === "object" && Object.keys(s.tools).length ? { tools: s.tools } : {}),
      };
    }
  } catch { /* 未配置全局 MCP 跳过 */ }
  return out;
}

/** 一次性无损找回旧分片 config.toml 中孤立的 MCP 配置至全局 ~/.codex/config.toml（全量预检通过后一次原子提交，任一候选不确定即整批暂停） */
export function rescueOrphanShardMcpServersIfNeeded(baseDir = defaultCodexShardsBase(), userHome = userCodexHomeDir()) {
  const resolvedBase = path.resolve(baseDir || defaultCodexShardsBase());
  const resolvedUserHome = path.resolve(userHome || userCodexHomeDir());
  const markerPath = path.join(resolvedBase, MCP_RESCUE_MARKER);
  try { fs.lstatSync(markerPath); return { rescued: [], skipped: true }; }
  catch (err) { if (err?.code !== "ENOENT") return { rescued: [], skipped: true }; }

  let dirs = [];
  try { dirs = fs.readdirSync(resolvedBase, { withFileTypes: true }); }
  catch { /* 分片根目录尚未创建或不可读时暂不落盘标记 */ return { rescued: [], skipped: false }; }

  // 先校验全局目录、墓碑表与全局 config.toml，任一异常即 fail-closed 暂停且不落盘标记
  let userHomeExists = false;
  try {
    const uhst = fs.lstatSync(resolvedUserHome);
    if (uhst.isSymbolicLink() || !uhst.isDirectory()) return { rescued: [], skipped: false, paused: true, reason: "invalid_user_home" };
    userHomeExists = true;
  } catch (err) {
    if (err?.code !== "ENOENT") return { rescued: [], skipped: false, paused: true, reason: "user_home_unreadable" };
  }
  const tombRes = readMcpTombstonesStrict(resolvedUserHome);
  if (!tombRes.ok) return { rescued: [], skipped: false, paused: true, reason: tombRes.reason };
  const knownNames = new Set(tombRes.names);
  if (userHomeExists) {
    const userCfg = path.join(resolvedUserHome, "config.toml");
    let userRaw = null;
    try {
      const ust = fs.lstatSync(userCfg);
      if (ust.isSymbolicLink() || !ust.isFile() || ust.size > MAX_SHARD_CONFIG_BYTES) return { rescued: [], skipped: false, paused: true, reason: "invalid_user_toml" };
      userRaw = fs.readFileSync(userCfg, "utf8");
    } catch (err) {
      if (err?.code !== "ENOENT") return { rescued: [], skipped: false, paused: true, reason: "user_toml_unreadable" };
    }
    if (userRaw !== null) {
      if (!validateTomlSyntax(userRaw).ok) return { rescued: [], skipped: false, paused: true, reason: "invalid_user_toml" };
      for (const s of parseCodexMcpFromToml(userRaw)) {
        const nm = String(s?.name || "").trim();
        if (nm) knownNames.add(nm);
      }
    }
  }

  // 全量预检所有旧分片候选：任一候选不可读、超限、软链或 TOML 语法错误时整批暂停，绝不跳过新槽去复活更旧宽松配置
  const candidates = [];
  for (const ent of dirs) {
    if (ent.name.startsWith("_") || ent.name.startsWith(".") || ent.isSymbolicLink() || !ent.isDirectory()) continue;
    const homeDir = path.join(resolvedBase, ent.name, "home");
    if (isSameDirOrAlias(homeDir, resolvedUserHome)) continue;
    try {
      const hst = fs.lstatSync(homeDir);
      if (hst.isSymbolicLink() || !hst.isDirectory()) {
        log(`[codex-pool] 旧分片目录状态异常，暂停 MCP 找回: ${homeDir}`);
        return { rescued: [], skipped: false, paused: true, reason: "legacy_shard_invalid", path: homeDir };
      }
    } catch (err) {
      if (err?.code === "ENOENT" || err?.code === "ENOTDIR") continue;
      log(`[codex-pool] 旧分片目录不可读，暂停 MCP 找回: ${homeDir} (${err?.code || err?.message})`);
      return { rescued: [], skipped: false, paused: true, reason: "legacy_shard_unreadable", path: homeDir };
    }
    const fp = path.join(homeDir, "config.toml");
    let st;
    try { st = fs.lstatSync(fp); }
    catch (err) {
      if (err?.code === "ENOENT") continue;
      log(`[codex-pool] 旧分片 config.toml 不可读，暂停 MCP 找回: ${fp} (${err?.code || err?.message})`);
      return { rescued: [], skipped: false, paused: true, reason: "legacy_candidate_unreadable", path: fp };
    }
    if (st.isSymbolicLink() || !st.isFile() || st.size > MAX_SHARD_CONFIG_BYTES) {
      const reason = st.size > MAX_SHARD_CONFIG_BYTES ? "legacy_candidate_oversized" : "legacy_candidate_invalid";
      log(`[codex-pool] 旧分片 config.toml 无法确认归属 (${reason})，暂停 MCP 找回: ${fp}`);
      return { rescued: [], skipped: false, paused: true, reason, path: fp };
    }
    if (st.size === 0) continue;
    let raw = "";
    try { raw = fs.readFileSync(fp, "utf8"); }
    catch (err) {
      log(`[codex-pool] 读取旧分片 config.toml 失败，暂停 MCP 找回: ${fp} (${err?.code || err?.message})`);
      return { rescued: [], skipped: false, paused: true, reason: "legacy_candidate_unreadable", path: fp };
    }
    const syn = validateTomlSyntax(raw);
    if (!syn.ok) {
      log(`[codex-pool] 旧分片 config.toml 语法损坏 (${syn.error})，暂停 MCP 找回: ${fp}`);
      return { rescued: [], skipped: false, paused: true, reason: "legacy_candidate_invalid_toml", error: syn.error, path: fp };
    }
    candidates.push({ fp, mtimeMs: st.mtimeMs, raw });
  }
  candidates.sort((a, b) => (b.mtimeMs - a.mtimeMs) || a.fp.localeCompare(b.fp));

  const toRescue = [];
  let hadUnsupported = false;
  for (const { raw } of candidates) {
    for (const s of parseCodexMcpFromToml(raw)) {
      const name = String(s?.name || "").trim(), url = String(s?.url || "").trim(), cmd = String(s?.command || "").trim();
      if (!name || knownNames.has(name)) continue;
      if (isDeviceMcpServerConfig(name, s)) continue;
      knownNames.add(name);
      if (s.hasUnsupportedToolsSubtable) {
        log(`[codex-pool] 跳过含复杂逐工具策略的旧分片 MCP，避免有损找回丢失审批约束: ${name}`);
        hadUnsupported = true;
        continue;
      }
      if (!url && !cmd) continue;
      toRescue.push({ ...s, name, url, command: cmd });
    }
  }

  let rescued = [];
  if (toRescue.length > 0) {
    const wr = batchAddCodexMcpToml(resolvedUserHome, toRescue);
    if (!wr.ok) {
      log(`[codex-pool] 原子写回找回 MCP 配置失败 (${wr.reason || wr.message})，本次不落盘完成标记`);
      return { rescued: [], skipped: false, paused: true, reason: wr.reason || "write_failed" };
    }
    rescued = wr.added;
  }

  if (!hadUnsupported) {
    const tmp = `${markerPath}.tmp-${crypto.randomBytes(6).toString("hex")}`;
    try {
      fs.writeFileSync(tmp, `${JSON.stringify({ version: 1, at: new Date().toISOString(), rescued })}\n`, { mode: 0o600 });
      fs.renameSync(tmp, markerPath);
    } catch { try { fs.rmSync(tmp, { force: true }); } catch { /* 清理找回标记临时文件忽略 */ } }
  }
  if (rescued.length) log(`[codex-pool] 已从旧分片无损找回 MCP 配置至全局 ~/.codex/config.toml: ${rescued.join(", ")}`);
  return { rescued, skipped: false, ...(hadUnsupported ? { skippedUnsupported: true } : {}) };
}

const sha256Hex = (s) => crypto.createHash("sha256").update(s).digest("hex");

/** OAuth 刷新令牌安全回写（防登出复活 + 账号一致性 + 新旧单调校验 + 随机临时名 + SHA-256 比对） */
export function syncShardAuthBack(userHome, targetCodexHome, isOAuth) {
  if (!isOAuth) return { synced: false, purgedStale: false, reason: "not_oauth" };
  if (isSameDirOrAlias(userHome, targetCodexHome)) return { synced: false, purgedStale: false, reason: "same_path" };
  const globalAuth = path.join(userHome, "auth.json");
  const destAuth = path.join(targetCodexHome, "auth.json");
  if (path.resolve(globalAuth) === path.resolve(destAuth)) return { synced: false, purgedStale: false, reason: "same_path" };
  try {
    const st = fs.lstatSync(destAuth);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_AUTH_FILE_BYTES) {
      return { synced: false, purgedStale: false, reason: "no_shard_copy" };
    }
    // 防凭据复活红线：全局 auth.json 已被登出删除时，严禁将分片副本拷回，改为立即清除过期副本
    let globalRaw = "";
    let globalParsed = null;
    try {
      const gst = fs.lstatSync(globalAuth);
      if (gst.isSymbolicLink() || !gst.isFile() || gst.size <= 0 || gst.size > MAX_AUTH_FILE_BYTES) {
        try { fs.rmSync(destAuth, { force: true }); } catch { /* 清理非法状态下的分片副本忽略 */ }
        return { synced: false, purgedStale: true, reason: "global_invalid" };
      }
      globalRaw = fs.readFileSync(globalAuth, "utf8");
      globalParsed = JSON.parse(globalRaw);
      const gtok = globalParsed?.tokens;
      if (!gtok || typeof gtok !== "object" || (!gtok.access_token && !gtok.refresh_token && !gtok.id_token)) {
        try { fs.rmSync(destAuth, { force: true }); } catch { /* 清理全局无效凭据时的分片副本忽略 */ }
        return { synced: false, purgedStale: true, reason: "global_invalid" };
      }
    } catch {
      /* 全局 auth.json 不存在或不可解析（已登出）：拒绝复活并销毁分片残留副本 */
      try { fs.rmSync(destAuth, { force: true }); } catch { /* 清理过期分片副本忽略 */ }
      return { synced: false, purgedStale: true, reason: "global_missing" };
    }

    const raw = fs.readFileSync(destAuth, "utf8");
    const shardParsed = JSON.parse(raw);
    const tok = shardParsed?.tokens;
    if (!tok || typeof tok !== "object" || (!tok.access_token && !tok.refresh_token && !tok.id_token)) {
      return { synced: false, purgedStale: false, reason: "invalid_tokens" };
    }
    // 账号一致性防串号红线：全局已切换为其他 ChatGPT 账号时，拒绝用旧分片令牌覆盖新账号
    const globalId = extractAuthIdentity(globalParsed);
    const shardId = extractAuthIdentity(shardParsed);
    const accountMismatch = Boolean(
      (globalId.accountId && shardId.accountId && globalId.accountId !== shardId.accountId)
      || (globalId.sub && shardId.sub && globalId.sub !== shardId.sub)
      || (globalId.email && shardId.email && globalId.email !== shardId.email)
      || ((globalId.accountId || globalId.sub) && !shardId.accountId && !shardId.sub),
    );
    if (accountMismatch) {
      try { fs.rmSync(destAuth, { force: true }); } catch { /* 清理跨账号过期分片副本忽略 */ }
      return { synced: false, purgedStale: true, reason: "account_mismatch" };
    }
    if (sha256Hex(raw) === sha256Hex(globalRaw)) {
      try { fs.unlinkSync(destAuth); fs.symlinkSync(globalAuth, destAuth, "file"); } catch { /* 重建软链忽略 */ }
      return { synced: false, purgedStale: false, reason: "identical" };
    }
    // 阶段 1.1 安全收口：正常路径使用软链直写全局 auth.json（共享上游锁），禁止遗留普通分片副本自动覆盖全局凭据以防并发刷新被回退
    const shardWasNewer = isShardAuthStrictlyNewer(shardParsed, globalParsed);
    try { fs.unlinkSync(destAuth); fs.symlinkSync(globalAuth, destAuth, "file"); } catch { /* 清理遗留普通副本并回链忽略 */ }
    log(`[codex-pool] 已拦截遗留分片普通 auth.json 自动覆盖全局凭据并恢复软链 (shardNewer=${shardWasNewer}): ${destAuth}`);
    return { synced: false, purgedStale: true, reason: "plain_copy_writeback_disabled" };
  } catch { /* OAuth 回写跳过 */ return { synced: false, purgedStale: false, reason: "error" }; }
}

/** 将全局 OAuth auth.json 安全软链入 OAuth 分片（非 OAuth 分片强制清理残留） */
export function syncGlobalAuthToShard(userHome, targetCodexHome, isOAuth) {
  if (isSameDirOrAlias(userHome, targetCodexHome)) return;
  const globalAuth = path.join(userHome, "auth.json"), destAuth = path.join(targetCodexHome, "auth.json");
  if (path.resolve(globalAuth) === path.resolve(destAuth)) return;
  if (!isOAuth) { try { fs.rmSync(destAuth, { force: true }); } catch { /* 清理 API-Key 分片残留 OAuth 文件忽略 */ } return; }
  syncShardAuthBack(userHome, targetCodexHome, true);
  let validGlobal = false;
  try {
    const st = fs.lstatSync(globalAuth);
    validGlobal = !st.isSymbolicLink() && st.isFile() && st.size > 0 && st.size <= MAX_AUTH_FILE_BYTES;
  } catch { /* 全局凭据缺失（已登出）：同步清理分片残留软链或副本 */ }
  if (!validGlobal) { try { fs.rmSync(destAuth, { force: true }); } catch { /* 清理缺失或无效全局凭据对应的分片链接忽略 */ } return; }
  try {
    const dst = fs.lstatSync(destAuth);
    if (dst.isSymbolicLink()) {
      const target = path.resolve(path.dirname(destAuth), fs.readlinkSync(destAuth));
      if (target === path.resolve(globalAuth) || isSameDirOrAlias(target, globalAuth)) return;
    }
    fs.unlinkSync(destAuth);
  } catch (err) { if (err?.code !== "ENOENT") throw err; }
  fs.symlinkSync(globalAuth, destAuth, "file");
}

export function readCatalogInfo(p, rawFallback = "") {
  const parse = (raw) => {
    try { const j = JSON.parse(raw); return { slugs: new Set((j?.models || []).map((m) => String(m?.slug || "").trim()).filter(Boolean)), hash: computeCanonicalCatalogHash(Array.isArray(j?.models) ? j : raw), raw }; }
    catch { /* 模型目录损坏按无效处理 */ return null; }
  };
  if (typeof rawFallback === "string" && rawFallback) { const r = parse(rawFallback); if (r) return r; }
  if (p) { try { const r = parse(fs.readFileSync(p, "utf8")); if (r) return r; } catch { /* 模型目录缺失或损坏按空目录处理 */ } }
  return { slugs: null, hash: "", raw: "" };
}

/** 将暂存目录中的 model_catalog.json 固化为按内容哈希命名的不可变快照（校验哈希并刷新目录时间戳防误剪） */
export function stageCatalogSnapshot(stageDir, srcPath, catalogHash, { withRaw = false } = {}) {
  const ret = (p, raw = "") => (withRaw ? { path: p, raw } : p);
  if (!stageDir || !srcPath || !catalogHash) return ret(srcPath || "", "");
  const resolvedDir = path.resolve(stageDir), snapPath = path.join(resolvedDir, `catalog-${String(catalogHash).slice(0, 16)}.json`);
  const touchDir = () => { const now = new Date(); try { fs.utimesSync(resolvedDir, now, now); } catch { /* 刷新暂存目录时间戳失败忽略 */ } };
  let verifiedRaw = "";
  try {
    try { const s = fs.readFileSync(snapPath, "utf8"); if (computeCanonicalCatalogHash(s) === catalogHash) { touchDir(); return ret(snapPath, s); } } catch { /* 快照尚不存在或失效，改由源目录重建 */ }
    const raw = fs.readFileSync(srcPath, "utf8");
    if (computeCanonicalCatalogHash(raw) !== catalogHash) return ret("", "");
    verifiedRaw = raw;
    const tmp = `${snapPath}.tmp-${process.pid}-${crypto.randomBytes(4).toString("hex")}`;
    try { fs.writeFileSync(tmp, raw, { mode: 0o600 }); fs.renameSync(tmp, snapPath); touchDir(); return ret(snapPath, raw); }
    catch (err) { try { fs.rmSync(tmp, { force: true }); } catch { /* 清理临时快照失败忽略 */ } throw err; }
  } catch { /* 快照固化失败回落原暂存路径 */ return ret(srcPath, verifiedRaw); }
}

function stableEntries(obj, excludeKeys = null) {
  if (!obj || typeof obj !== "object") return [];
  return Object.keys(obj).filter((k) => !excludeKeys || !excludeKeys.has(k)).sort().map((k) => [k, obj[k]]);
}

/** 纯只读计算热分片配置指纹（绝不触盘写迁移标记；自动避开每轮易变 CCAPP_RUN_ID，覆盖模型/Skills/祖先 AGENTS/MCP 凭据） */
export function computeShardConfigFingerprint(opts = {}, { userHome = userCodexHomeDir(), catalogHash = "" } = {}) {
  const details = readCodexSkillOverrideDetails(CFG.home, userHome);
  const disabledSkills = Object.entries(details.byName).filter(([, en]) => en === false).map(([nm]) => nm).sort();
  const disabledSkillPaths = Object.entries(details.byPath).filter(([, en]) => en === false).map(([p]) => p).sort();
  const disabledSkillEntries = details.entries.filter((e) => e.enabled === false);
  const isPeerChat = Boolean(opts.isPeerChat), isPeer = Boolean(opts.isPeer || isPeerChat || opts.peerDomain);
  const mergedMcp = isPeer ? {} : { ...readUserCodexMcpMap(userHome), ...(opts.mcpServers && typeof opts.mcpServers === "object" ? opts.mcpServers : {}) };
  const mcpPairs = stableEntries(mergedMcp);
  const envPairs = stableEntries(opts.clientOptions?.env || null, VOLATILE_ENV_KEYS)
    .map(([k, v]) => [k, sha256Hex(String(v ?? ""))]);
  const fpObj = {
    cwd: opts.cwd ? path.resolve(opts.cwd) : "", trusted: Boolean(opts.trusted), isPeer, isPeerChat,
    projectDocMaxBytes: isPeerChat ? 0 : (opts.projectDocMaxBytes ?? null),
    extraProjects: Array.isArray(opts.extraProjects) ? opts.extraProjects : [],
    modelProvider: String(opts.modelProvider || ""), providerConfig: opts.providerConfig || null,
    modelCatalogJson: opts.modelCatalogJson ? path.resolve(opts.modelCatalogJson) : "",
    catalogHash: String(catalogHash || ""),
    modelContextWindow: Number(opts.modelContextWindow) > 0 ? Math.floor(Number(opts.modelContextWindow)) : 0,
    modelAutoCompactTokenLimit: Number(opts.modelAutoCompactTokenLimit) > 0 ? Math.floor(Number(opts.modelAutoCompactTokenLimit)) : 0,
    developerInstructions: String(opts.developerInstructions || ""),
    instructionsDigest: isPeerChat ? "" : computeInstructionFilesDigest(userHome, opts.cwd || ""),
    skillsDigest: isPeer ? "" : computeSkillsDiscoveryDigest(userHome, opts.cwd || ""),
    mcpCredsDigest: isPeer ? "" : computeMcpCredentialsDigest(userHome),
    extraSafetyRules: Array.isArray(opts.extraSafetyRules) ? opts.extraSafetyRules : [],
    disabledSkills, disabledSkillPaths, mcp: mcpPairs, env: envPairs,
    userHome: userHome ? path.resolve(userHome) : "",
    codexHomeOverride: opts.codexHomeOverride ? path.resolve(opts.codexHomeOverride) : "",
  };
  return { fingerprint: sha256Hex(JSON.stringify(fpObj)), disabledSkills, disabledSkillPaths, disabledSkillEntries, mergedMcp };
}

/** 准备分片隔离目录（含旧版 SQLite/MCP 迁移、共享目录/技能/全局 AGENTS 软链、子 shell CODEX_HOME 与凭据同步） */
export function prepareShardDirs(
  dirs,
  info,
  baseDir,
  {
    cwd = "", trusted = false, projectDocMaxBytes = null, extraProjects = [], model = "", modelProvider = "",
    providerConfig = null, modelCatalogJson = "", modelCatalogRaw = "", developerInstructions = "", mcpServers = null,
    extraSafetyRules = [], shellEnv = null, isOAuthShard = null, modelAutoCompactTokenLimit = null, modelContextWindow = null, isPeer = false, isPeerChat = false,
  } = {},
) {
  const effectivePeer = Boolean(isPeer || isPeerChat);
  const userHome = userCodexHomeDir();
  const isSeparate = !isSameDirOrAlias(dirs.codexHome, userHome);
  fs.mkdirSync(path.join(dirs.codexHome, "rules"), { recursive: true, mode: 0o700 });
  fs.mkdirSync(dirs.codexSqliteHome, { recursive: true, mode: 0o700 });
  const mig = migrateLegacySqliteIfNeeded(baseDir, dirs.codexSqliteHome);
  if (mig?.blocked) {
    const detail = mig.message ? ` · ${mig.message}` : "";
    throw Object.assign(
      new Error(`CODEX_SQLITE_MIGRATION_BLOCKED: ${mig.reason || "unsafe_legacy_sqlite"} (${mig.source || dirs.codexSqliteHome})${detail}`),
      { code: "CODEX_SQLITE_MIGRATION_BLOCKED", reason: mig.reason || "", source: mig.source || "", detail: mig.message || "" },
    );
  }
  if (!effectivePeer) rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
  const effectiveOAuth = isOAuthShard === true || (isOAuthShard !== false && isOAuthShardInfo(info));
  const mergedMcp = effectivePeer ? {} : { ...readUserCodexMcpMap(userHome), ...(mcpServers && typeof mcpServers === "object" ? mcpServers : {}) };
  if (isSeparate) {
    linkSharedDir(path.join(userHome, "sessions"), path.join(dirs.codexHome, "sessions"));
    linkSharedDir(path.join(userHome, "archived_sessions"), path.join(dirs.codexHome, "archived_sessions"));
    const details = readCodexSkillOverrideDetails(CFG.home, userHome);
    const disabledSkills = Object.entries(details.byName).filter(([, en]) => en === false).map(([nm]) => nm);
    const disabledSkillPaths = Object.entries(details.byPath).filter(([, en]) => en === false).map(([p]) => p);
    const disabledSkillEntries = details.entries.filter((e) => e.enabled === false);
    if (effectivePeer) {
      const purgeRes = purgePeerShardLegacyState(dirs.codexHome, userHome);
      if (!purgeRes.ok) throw Object.assign(new Error(`CODEX_PEER_SHARD_PURGE_FAILED: ${purgeRes.reason}`), { code: "CODEX_PEER_SHARD_PURGE_FAILED", reason: purgeRes.reason });
    } else {
      linkSharedSkills(userHome, dirs.codexHome, new Set(disabledSkills), new Set(disabledSkillPaths));
      linkSharedUserAgents(userHome, dirs.codexHome);
      linkSharedUserPrompts(userHome, dirs.codexHome);
    }
    // 子 shell 的 CODEX_HOME 固定指向全局 ~/.codex（与分片进程自身隔离 CODEX_HOME 分离）
    const effectiveShellEnv = { ...(shellEnv || {}), CODEX_HOME: userHome };
    let effectiveCatalogJson = "";
    const localCatalog = path.join(dirs.codexHome, "model_catalog.json");
    const writeLocalCatalog = (buf) => {
      const tmp = `${localCatalog}.tmp-${process.pid}-${crypto.randomBytes(4).toString("hex")}`;
      try { fs.writeFileSync(tmp, buf, { mode: 0o600 }); fs.renameSync(tmp, localCatalog); }
      catch (err) { try { fs.rmSync(tmp, { force: true }); } catch { /* 清理失败忽略 */ } throw err; }
    };
    if (modelCatalogRaw) {
      writeLocalCatalog(modelCatalogRaw);
      effectiveCatalogJson = localCatalog;
    } else if (modelCatalogJson) {
      try {
        if (path.resolve(modelCatalogJson) !== path.resolve(localCatalog)) writeLocalCatalog(fs.readFileSync(modelCatalogJson));
        if (fs.existsSync(localCatalog)) effectiveCatalogJson = localCatalog;
      } catch (err) {
        if (err?.code !== "ENOENT") throw err;
        effectiveCatalogJson = "";
      }
    }
    const toml = buildSafeConfigToml({
      cwd, trusted: effectivePeer ? false : trusted, projectDocMaxBytes: isPeerChat ? 0 : projectDocMaxBytes,
      extraProjects: effectivePeer ? [] : extraProjects, model, modelProvider, providerConfig, modelCatalogJson: effectiveCatalogJson,
      developerInstructions: isPeerChat ? "" : developerInstructions, modelAutoCompactTokenLimit, modelContextWindow,
      mcpServers: !effectivePeer && Object.keys(mergedMcp).length ? mergedMcp : null,
      disabledSkills: effectivePeer ? [] : disabledSkillEntries, shellEnv: effectiveShellEnv,
    });
    fs.writeFileSync(path.join(dirs.codexHome, "config.toml"), toml, { mode: 0o600 });
    fs.writeFileSync(path.join(dirs.codexHome, "rules", "android-safety.rules"), buildAndroidSafetyRules(extraSafetyRules), { mode: 0o600 });
    syncGlobalAuthToShard(userHome, dirs.codexHome, effectiveOAuth);
    if (!effectivePeer) {
      const credRes = syncGlobalMcpCredsToShard(userHome, dirs.codexHome);
      if (!credRes.ok) throw Object.assign(new Error(`CODEX_MCP_CREDS_SYNC_FAILED: ${credRes.reason || "sync_failed"}`), { code: "CODEX_MCP_CREDS_SYNC_FAILED", status: credRes.status || "failed", reason: credRes.reason || "sync_failed" });
    }
  } else if (!fs.existsSync(path.join(dirs.codexHome, "rules", "android-safety.rules"))) {
    fs.writeFileSync(path.join(dirs.codexHome, "rules", "android-safety.rules"), buildAndroidSafetyRules(extraSafetyRules), { mode: 0o600 });
  }
  return { mergedMcp: Object.keys(mergedMcp).length ? mergedMcp : null };
}

export {
  computeInstructionFilesDigest, isSameDirOrAlias, killRunChildren, linkSharedDir,
  linkSharedUserAgents, linkSharedUserPrompts, matchesAuthSelector, migrateLegacySqliteIfNeeded,
};
