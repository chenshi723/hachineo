// ─────────────────────────────────────────────────────────────────────
//  runtime-assets.mjs —— 运行时技能生产同步与 cc-tools 能力快照发布（L1）
//
//  1. syncHachineoRuntimeSkill：将随包 hachineo-runtime 同步至 AGY 1.6.1 主发现目录
//     ~/.gemini/config/skills/hachineo-runtime/，带 .hachineo-managed.json 哈希清单；
//     拒绝软链、保留用户同名技能、跳过用户已手工修改的文件。
//  2. publishToolSnapshot：汇总组件、工具包模块、pkg 包与 extOff 停用状态，原子发布
//     schema=1 的 tool-snapshot.json 至 ~/.hachineo/ 或 ~/.codnexture/，供 cc-tools.mjs 查询。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, HERE, PREFIX, log } from "./config.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { extOff } from "./extoff.mjs";
import { modInstalled, modulesInfo } from "./module-catalog.mjs";
import { readCompRecordFileStrict } from "./comp-store.mjs";
import { readSmallFile } from "./saferead.mjs";
import { writeAtomic } from "./statefile.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";

const MANAGED_MARKER = ".hachineo-managed.json";
const MAX_ASSET_BYTES = 512 * 1024;
const MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024;
const SNAP_CMD_RE = /^[A-Za-z0-9._+-]{1,64}$/;
const sha256Hex = (buf) => crypto.createHash("sha256").update(buf).digest("hex");

function isSymlinkPath(p) {
  try { return fs.lstatSync(p).isSymbolicLink(); } catch { return false; }
}

function readJsonSmall(fp, maxBytes = MAX_ASSET_BYTES) {
  const raw = readSmallFile(fp, maxBytes);
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
  } catch { return null; }
}

function resolveRuntimeDir(subRel) {
  const candidates = [
    path.join(HERE, "runtime", subRel),
    path.join(HERE, "..", "android", "assets", "runtime", subRel),
  ];
  for (const c of candidates) {
    try { if (fs.existsSync(c)) return c; } catch { /* 继续查下一候选 */ }
  }
  return "";
}

function collectSkillFiles(rootDir) {
  const out = new Map(); // relPosix -> { abs, buf, sha }
  const walk = (relDir) => {
    const absDir = relDir ? path.join(rootDir, relDir) : rootDir;
    let ents;
    try { ents = fs.readdirSync(absDir, { withFileTypes: true }); } catch { return; }
    ents.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
    for (const e of ents) {
      if (e.name.startsWith(".")) continue;
      const rel = relDir ? `${relDir}/${e.name}` : e.name;
      const abs = path.join(absDir, e.name);
      if (e.isSymbolicLink()) continue;
      if (e.isDirectory()) { walk(rel); continue; }
      if (!e.isFile()) continue;
      try {
        const st = fs.lstatSync(abs);
        if (!st.isFile() || st.size > MAX_ASSET_BYTES) continue;
        const buf = fs.readFileSync(abs);
        out.set(rel, { abs, buf, sha: sha256Hex(buf) });
      } catch { /* 跳过不可读条目 */ }
    }
  };
  walk("");
  return out;
}

/** 将随包 hachineo-runtime 技能同步到 ~/.gemini/config/skills/hachineo-runtime（AGY 1.6.1 生产发现目录） */
export function syncHachineoRuntimeSkill({ home = CFG.home, sourceDir = "" } = {}) {
  const srcRoot = sourceDir || resolveRuntimeDir("hachineo-runtime");
  if (!srcRoot || !fs.existsSync(path.join(srcRoot, "SKILL.md"))) {
    return { ok: false, skipped: "missing-source" };
  }
  const srcFiles = collectSkillFiles(srcRoot);
  if (!srcFiles.has("SKILL.md")) return { ok: false, skipped: "missing-source" };

  const gDir = path.join(home, ".gemini");
  const cfgDir = path.join(gDir, "config");
  const skillsDir = path.join(cfgDir, "skills");
  const targetDir = path.join(skillsDir, "hachineo-runtime");
  const markerPath = path.join(targetDir, MANAGED_MARKER);
  const isRealHome = path.resolve(home) === path.resolve(CFG.home);

  for (const p of [gDir, cfgDir, skillsDir, targetDir, markerPath]) {
    if (isSymlinkPath(p)) return { ok: false, skipped: "symlink", dir: targetDir };
  }

  let prevManifest = null;
  if (fs.existsSync(targetDir)) {
    try {
      if (!fs.lstatSync(targetDir).isDirectory()) return { ok: false, skipped: "not-directory", dir: targetDir };
    } catch { return { ok: false, skipped: "stat-failed", dir: targetDir }; }
    const m = readJsonSmall(markerPath, 64 * 1024);
    if (!m || m.managedBy !== "HachiNeo" || !m.files || typeof m.files !== "object") {
      return { ok: true, skipped: "unmanaged", dir: targetDir };
    }
    prevManifest = m;
    // 检查用户是否改过任一受管文件：只要既不等于上次下发哈希也不等于本次源哈希，就整体跳过不覆盖
    for (const [rel, prevSha] of Object.entries(prevManifest.files)) {
      const dst = path.join(targetDir, ...rel.split("/"));
      if (isSymlinkPath(dst)) return { ok: false, skipped: "symlink", dir: targetDir };
      if (!fs.existsSync(dst)) continue;
      try {
        const curSha = sha256Hex(fs.readFileSync(dst));
        const wantSha = srcFiles.get(rel)?.sha || "";
        if (curSha !== prevSha && curSha !== wantSha) {
          return { ok: true, skipped: "user-modified", dir: targetDir, file: dst };
        }
      } catch { return { ok: false, skipped: "read-error", dir: targetDir }; }
    }
  }

  const nextFilesMap = {};
  for (const [rel, info] of srcFiles.entries()) nextFilesMap[rel] = info.sha;

  // 若所有受管文件与清单都已是最新状态，零写盘直接返回
  let upToDate = Boolean(prevManifest);
  if (upToDate) {
    const prevKeys = Object.keys(prevManifest.files || {}).sort();
    const nextKeys = Object.keys(nextFilesMap).sort();
    if (prevKeys.length !== nextKeys.length || prevKeys.some((k, i) => k !== nextKeys[i])) {
      upToDate = false;
    } else {
      for (const [rel, sha] of Object.entries(nextFilesMap)) {
        const dst = path.join(targetDir, ...rel.split("/"));
        try {
          const st = fs.lstatSync(dst);
          if (!st.isFile() || sha256Hex(fs.readFileSync(dst)) !== sha) { upToDate = false; break; }
        } catch { upToDate = false; break; }
      }
    }
  }
  if (upToDate) return { ok: true, changed: false, dir: targetDir, files: Object.keys(nextFilesMap) };

  const touchedRels = [];
  const ucb = isRealHome ? ucAppBegin() : null;
  try {
    fs.mkdirSync(targetDir, { recursive: true });
    for (const [rel, info] of srcFiles.entries()) {
      const dst = path.join(targetDir, ...rel.split("/"));
      if (isSymlinkPath(path.dirname(dst)) || isSymlinkPath(dst)) return { ok: false, skipped: "symlink", dir: targetDir };
      fs.mkdirSync(path.dirname(dst), { recursive: true });
      if (!writeAtomic(dst, info.buf)) return { ok: false, error: "write_failed", file: dst };
      touchedRels.push(`.gemini/config/skills/hachineo-runtime/${rel}`);
    }
    // 仅移除先前受管清单中已下线的旧文件，绝不删除用户额外放入的文件
    if (prevManifest && prevManifest.files) {
      for (const oldRel of Object.keys(prevManifest.files)) {
        if (srcFiles.has(oldRel)) continue;
        const oldDst = path.join(targetDir, ...oldRel.split("/"));
        if (!isSymlinkPath(oldDst)) {
          try { fs.rmSync(oldDst, { force: true }); } catch { /* 忽略清理旧受管文件失败 */ }
        }
      }
    }
    const manifestJson = JSON.stringify({ managedBy: "HachiNeo", schema: 1, files: nextFilesMap }, null, 2) + "\n";
    if (!writeAtomic(markerPath, manifestJson)) return { ok: false, error: "write_manifest_failed" };
    touchedRels.push(`.gemini/config/skills/hachineo-runtime/${MANAGED_MARKER}`);
    if (ucb) ucAppWrote(touchedRels, ucb);
    return { ok: true, changed: true, dir: targetDir, files: Object.keys(nextFilesMap) };
  } catch (e) {
    log(`[runtime] 同步 hachineo-runtime 技能失败: ${e?.message || e}`);
    return { ok: false, error: e?.message || "sync_failed" };
  }
}

function readInstalledComponents(prefix) {
  const out = new Map();
  const incompleteComponents = [];
  let compDirUnreadable = false;
  if (!prefix) return { comps: out, incompleteComponents, compDirUnreadable };
  const compDir = path.join(path.dirname(prefix), "components");
  let ents;
  try { ents = fs.readdirSync(compDir); }
  catch (err) {
    if (err?.code !== "ENOENT") compDirUnreadable = true;
    return { comps: out, incompleteComponents, compDirUnreadable };
  }
  for (const name of ents) {
    if (!name.endsWith(".json") || name.startsWith(".")) continue;
    const id = name.slice(0, -5);
    const rd = readCompRecordFileStrict(path.join(compDir, name));
    if (!rd.ok) {
      if (rd.bad) {
        incompleteComponents.push({ id, reason: rd.reason || "unreadable" });
        log(`[runtime] 组件记录无法纳入工具快照 (${id}): ${rd.reason || "unreadable"}`);
      }
      continue;
    }
    const rec = rd.rec;
    if (rec && rec.state === "ok") {
      const files = Array.isArray(rec.files) ? rec.files : [];
      const cmds = new Set();
      for (const b of Array.isArray(rec.bin) ? rec.bin : []) if (typeof b === "string" && SNAP_CMD_RE.test(b)) cmds.add(b);
      for (const rel of files) {
        const m = typeof rel === "string" && /^(?:glibc\/)?bin\/([A-Za-z0-9._+-]{1,64})$/.exec(rel);
        if (m && !m[1].startsWith(".")) cmds.add(m[1]);
      }
      out.set(id, {
        id, files, version: String(rec.version || ""),
        mcp: typeof rec.mcp === "string" ? rec.mcp : "",
        commands: [...cmds].sort(),
      });
    }
  }
  return { comps: out, incompleteComponents, compDirUnreadable };
}

function readInstalledPkgs(prefix) {
  const out = new Set();
  if (!prefix) return out;
  const j = readJsonSmall(path.join(path.dirname(prefix), "pkg", "installed.json"), 2 << 20);
  if (j && j.pkgs && typeof j.pkgs === "object") {
    for (const name of Object.keys(j.pkgs)) out.add(name);
  }
  return out;
}

function readInstalledModules(prefix) {
  const installed = new Map();
  const list = [];
  if (!prefix) return { installed, list };
  const mj = prefix === PREFIX
    ? modulesInfo()
    : readJsonSmall(path.join(prefix, "libexec", "devkit", "modules.json"), 2 << 20);
  if (!mj || !Array.isArray(mj.modules)) return { installed, list };
  for (const m of mj.modules) {
    if (!m || !m.id || !m.dir) continue;
    let ok = false;
    if (prefix === PREFIX) ok = modInstalled(mj, m.id);
    else if (m.kind === "base") ok = true;
    else {
      const d = path.join(prefix, m.dir);
      ok = fs.existsSync(path.join(d, "MANIFEST")) && fs.existsSync(path.join(d, ".ok"));
    }
    installed.set(m.id, ok);
    if (m.kind === "shared") continue;
    const cmds = new Set();
    for (const c of [...(Array.isArray(m.key) ? m.key : []), ...(Array.isArray(m.commands) ? m.commands : [])]) {
      if (typeof c === "string" && SNAP_CMD_RE.test(c) && !c.startsWith(".")) cmds.add(c);
    }
    list.push({ id: m.id, installed: ok, commands: [...cmds].sort() });
  }
  return { installed, list };
}

function findCommandBinPath(cmd, prefix, compRec) {
  if (compRec && Array.isArray(compRec.files) && prefix) {
    for (const rel of compRec.files) {
      if (typeof rel !== "string") continue;
      if (path.basename(rel) === cmd && /(?:^|\/)bin\//.test(rel)) {
        const full = path.join(prefix, rel);
        try { if (fs.existsSync(full)) return full; } catch { /* gw-lint-allow-empty-catch: 探测候选命令路径不可访问时继续下一候选 */ }
      }
    }
  }
  if (prefix) {
    for (const rel of [path.join("bin", cmd), path.join("glibc", "bin", cmd)]) {
      const full = path.join(prefix, rel);
      try { if (fs.existsSync(full)) return full; } catch { /* gw-lint-allow-empty-catch: 探测 prefix 候选路径不可访问时继续 */ }
    }
  }
  const appBin = path.join(HERE, "bin", cmd);
  try { if (fs.existsSync(appBin)) return appBin; } catch { /* gw-lint-allow-empty-catch: 探测内置 bin 路径不可访问时返回空串 */ }
  return "";
}

/** 生成并原子发布 schema=1 的 tool-snapshot.json，供 cc-tools.mjs 在生产环境直接读取 */
export function publishToolSnapshot({
  home = CFG.home,
  engine = getEngineName(),
  prefix = PREFIX,
  intentsPath = "",
  outPath = "",
  offOverride = null,
  maxBytes = MAX_SNAPSHOT_BYTES,
} = {}) {
  const dictPath = intentsPath || resolveRuntimeDir("tool-intents.json");
  const dict = dictPath ? readJsonSmall(dictPath, MAX_ASSET_BYTES) : null;
  if (!dict || !dict.intents || typeof dict.intents !== "object") {
    return { ok: false, skipped: "missing-intents" };
  }

  const off = offOverride || extOff() || { comp: [], mod: [] };
  const offComp = new Set(Array.isArray(off.comp) ? off.comp : []);
  const offMod = new Set(Array.isArray(off.mod) ? off.mod : []);
  const { comps, incompleteComponents, compDirUnreadable } = readInstalledComponents(prefix);
  const incompleteCompIds = new Set(incompleteComponents.map((x) => x.id));
  const { installed: mods, list: modList } = readInstalledModules(prefix);
  const pkgs = readInstalledPkgs(prefix);

  const commands = {};
  const upsertDynamicProvider = (cmd, prov, hint) => {
    if (!commands[cmd]) commands[cmd] = { providers: [], capability: "unknown", verifiedAt: null, installHint: hint };
    const list = commands[cmd].providers;
    const idx = list.findIndex((x) => x.kind === prov.kind && x.id === prov.id);
    if (idx >= 0) list[idx] = prov; else list.push(prov);
  };
  const rawCommands = dict.commands && typeof dict.commands === "object" ? dict.commands : {};
  for (const cmd of Object.keys(rawCommands).sort()) {
    const meta = rawCommands[cmd];
    if (!meta || typeof meta !== "object") continue;
    const providers = [];
    for (const p of Array.isArray(meta.providers) ? meta.providers : []) {
      if (!p || !p.kind || !p.id) continue;
      let state = "unknown";
      let resolvedBin = "";
      if (p.kind === "component") {
        const rec = comps.get(p.id);
        if (rec) {
          state = offComp.has(p.id) ? "disabled" : "installed";
          resolvedBin = findCommandBinPath(cmd, prefix, rec);
        } else if (incompleteCompIds.has(p.id)) {
          state = offComp.has(p.id) ? "disabled" : "unknown";
          resolvedBin = findCommandBinPath(cmd, prefix, null);
        } else if (prefix) {
          state = "missing";
        }
      } else if (p.kind === "module") {
        if (mods.has(p.id)) {
          const inst = Boolean(mods.get(p.id));
          state = !inst ? "missing" : (offMod.has(p.id) ? "disabled" : "installed");
          if (inst) resolvedBin = findCommandBinPath(cmd, prefix, null);
        } else if (prefix) {
          state = "missing";
        }
      } else if (p.kind === "pkg") {
        if (pkgs.has(p.id)) {
          state = "installed";
          resolvedBin = findCommandBinPath(cmd, prefix, null);
        } else if (prefix) {
          state = "missing";
        }
      } else if (p.kind === "bundled") {
        resolvedBin = findCommandBinPath(cmd, prefix, null);
        state = resolvedBin ? "installed" : "unknown";
      }
      providers.push({
        kind: String(p.kind),
        id: String(p.id),
        state,
        ...(resolvedBin ? { path: resolvedBin } : {}),
      });
    }
    commands[cmd] = {
      providers,
      capability: "unknown",
      verifiedAt: null,
      ...(typeof meta.installHint === "string" ? { installHint: meta.installHint } : {}),
    };
  }

  // 动态并入全部工具包模块与已装组件的命令与启停态，避免只覆盖静态 tool-intents.json 里的少数命令
  const modulesSummary = {};
  for (const m of modList) {
    const state = !m.installed ? "missing" : (offMod.has(m.id) ? "disabled" : "installed");
    modulesSummary[m.id] = { state, commands: m.commands.slice(0, 32) };
    for (const cmd of m.commands) {
      const bin = m.installed ? findCommandBinPath(cmd, prefix, null) : "";
      upsertDynamicProvider(cmd, { kind: "module", id: m.id, state, ...(bin ? { path: bin } : {}) }, `扩展 → 工具包模块（${m.id}）`);
    }
  }
  const componentsSummary = {};
  for (const id of [...comps.keys()].sort()) {
    const rec = comps.get(id);
    const state = offComp.has(id) ? "disabled" : "installed";
    componentsSummary[id] = { state, ...(rec.version ? { version: rec.version } : {}), commands: rec.commands.slice(0, 32), ...(rec.mcp ? { mcp: rec.mcp } : {}) };
    for (const cmd of rec.commands) {
      const bin = findCommandBinPath(cmd, prefix, rec);
      upsertDynamicProvider(cmd, { kind: "component", id, state, ...(bin ? { path: bin } : {}) }, `扩展 → 组件（${id}）`);
    }
  }

  for (const item of incompleteComponents) {
    if (!componentsSummary[item.id]) {
      componentsSummary[item.id] = {
        state: offComp.has(item.id) ? "disabled" : "unknown",
        unreadable: true,
        reason: item.reason,
        commands: [],
      };
    }
  }

  const incomplete = Boolean(compDirUnreadable || incompleteComponents.length > 0);
  const prof = engineProfile(engine);
  const canonical = {
    intents: dict.intents,
    commands,
    modules: modulesSummary,
    components: componentsSummary,
    ...(incomplete ? { incomplete: true, incompleteComponents } : {}),
  };
  const snapshotRevision = sha256Hex(Buffer.from(JSON.stringify(canonical), "utf8")).slice(0, 16);
  const targetFile = outPath || path.join(home, prof.stateDirName, "tool-snapshot.json");
  const targetDir = path.dirname(targetFile);
  if (isSymlinkPath(targetDir) || isSymlinkPath(targetFile)) {
    return { ok: false, skipped: "symlink", path: targetFile };
  }

  const prev = readJsonSmall(targetFile, MAX_SNAPSHOT_BYTES);
  if (prev && prev.schema === 1 && prev.snapshotRevision === snapshotRevision) {
    return { ok: true, changed: false, path: targetFile, snapshotRevision, commandCount: Object.keys(commands).length, ...(incomplete ? { incomplete: true, incompleteComponents } : {}) };
  }

  try {
    fs.mkdirSync(targetDir, { recursive: true });
    const payload = JSON.stringify({
      schema: 1,
      engine: prof.engine,
      snapshotRevision,
      publishedAt: Date.now(),
      ...(incomplete ? { incomplete: true, incompleteComponents } : {}),
      intents: dict.intents,
      modules: modulesSummary,
      components: componentsSummary,
      commands,
    }) + "\n";
    const byteLimit = Number.isFinite(maxBytes) && maxBytes > 0 ? maxBytes : MAX_SNAPSHOT_BYTES;
    const payloadBytes = Buffer.byteLength(payload, "utf8");
    if (payloadBytes > byteLimit) {
      log(`[runtime] tool-snapshot.json 超出体积上限 (${payloadBytes} > ${byteLimit})，跳过写入`);
      return { ok: false, error: "snapshot_too_large", bytes: payloadBytes, maxBytes: byteLimit, path: targetFile };
    }
    if (!writeAtomic(targetFile, payload)) return { ok: false, error: "write_failed", path: targetFile };
    return { ok: true, changed: true, path: targetFile, snapshotRevision, commandCount: Object.keys(commands).length, ...(incomplete ? { incomplete: true, incompleteComponents } : {}) };
  } catch (e) {
    log(`[runtime] 发布 tool-snapshot.json 失败: ${e?.message || e}`);
    return { ok: false, error: e?.message || "publish_failed", path: targetFile };
  }
}

const PEER_SKILL_NAME = "peer-bridge";

function hasAncestorSymlink(rootDir, targetDir) {
  let cur = path.resolve(rootDir);
  if (isSymlinkPath(cur)) return true;
  const rel = path.relative(cur, path.resolve(targetDir));
  if (!rel || rel.startsWith("..") || path.isAbsolute(rel)) return true;
  for (const seg of rel.split(path.sep)) {
    if (!seg || seg === ".") continue;
    cur = path.join(cur, seg);
    if (isSymlinkPath(cur)) return true;
  }
  return false;
}

/**
 * 幂等同步双端直连联动技能（peer-bridge/SKILL.md）到对应引擎的用户技能目录：
 *   - configured=true：绝不自动认领无受管标记的既有用户文件；仅在受管且内容变化或尚未安装时写入，
 *     若受管标记写入失败则回滚技能文件并按实际磁盘改动登记 userconf；
 *   - configured=false：仅清理内容未被用户改动的受管文件；
 *   - 全程检查从 home 到目标目录的每一级祖先软链接，防符号链接穿越。
 */
export function syncPeerBridgeSkillIfConfigured({
  home = CFG.home,
  engine = getEngineName(),
  configured = false,
  sourceDir = "",
} = {}) {
  const isRealHome = path.resolve(home) === path.resolve(CFG.home);
  const relBase = engine === "codex" ? `.agents/skills/${PEER_SKILL_NAME}` : `.gemini/config/skills/${PEER_SKILL_NAME}`;
  const targetDir = path.join(home, ...relBase.split("/"));
  const dstSkill = path.join(targetDir, "SKILL.md");
  const markerPath = path.join(targetDir, MANAGED_MARKER);
  if (hasAncestorSymlink(home, targetDir) || isSymlinkPath(dstSkill) || isSymlinkPath(markerPath)) {
    return { ok: false, skipped: "symlink", dir: targetDir };
  }
  const prevManifest = readJsonSmall(markerPath, MAX_ASSET_BYTES);
  const prevSha = prevManifest && prevManifest.managedBy === "HachiNeo" && typeof prevManifest.files?.["SKILL.md"] === "string"
    ? prevManifest.files["SKILL.md"]
    : "";

  if (!configured) {
    if (!fs.existsSync(dstSkill) && !fs.existsSync(markerPath)) return { ok: true, changed: false, removed: false, dir: targetDir };
    const isManagedMarker = Boolean(prevManifest && prevManifest.managedBy === "HachiNeo");
    if (fs.existsSync(dstSkill)) {
      if (!prevSha) return { ok: true, skipped: "unmanaged", dir: targetDir };
      try {
        if (sha256Hex(fs.readFileSync(dstSkill)) !== prevSha) {
          return { ok: true, skipped: "user-modified", dir: targetDir };
        }
      } catch { /* 读取失败时不擅自删除技能文件 */ return { ok: false, skipped: "read-error", dir: targetDir }; }
    } else if (fs.existsSync(markerPath) && !isManagedMarker) {
      return { ok: true, skipped: "unmanaged", dir: targetDir };
    }
    const ucb = isRealHome ? ucAppBegin() : null;
    const touched = [];
    try {
      if (fs.existsSync(dstSkill)) { fs.rmSync(dstSkill, { force: true }); touched.push(`${relBase}/SKILL.md`); }
      if (fs.existsSync(markerPath)) { fs.rmSync(markerPath, { force: true }); touched.push(`${relBase}/${MANAGED_MARKER}`); }
      try { if (fs.existsSync(targetDir) && fs.readdirSync(targetDir).length === 0) fs.rmdirSync(targetDir); } catch { /* 非空目录保留用户文件 */ }
      if (ucb && touched.length) ucAppWrote(touched, ucb);
      return { ok: true, changed: touched.length > 0, removed: true, dir: targetDir };
    } catch (e) {
      if (ucb && touched.length) ucAppWrote(touched, ucb);
      log(`[runtime] 清理 peer-bridge 技能失败: ${e?.message || e}`);
      return { ok: false, error: e?.message || "remove_failed" };
    }
  }

  const resolvedSourceDir = sourceDir || resolveRuntimeDir(PEER_SKILL_NAME) || path.resolve(HERE, "runtime", PEER_SKILL_NAME);
  const srcSkill = path.join(resolvedSourceDir, "SKILL.md");
  let srcBuf;
  try {
    const st = fs.lstatSync(srcSkill);
    if (!st.isFile() || st.size > MAX_ASSET_BYTES) return { ok: false, skipped: "missing-source", dir: targetDir };
    srcBuf = fs.readFileSync(srcSkill);
  } catch { /* 未打包技能源时跳过 */ return { ok: false, skipped: "missing-source", dir: targetDir }; }
  const srcSha = sha256Hex(srcBuf);

  let hadPrevSkill = false;
  let prevSkillBuf = null;
  if (fs.existsSync(dstSkill)) {
    hadPrevSkill = true;
    try { prevSkillBuf = fs.readFileSync(dstSkill); } catch { /* 无法读取旧技能文件时拒绝覆盖 */ return { ok: false, skipped: "read-error", dir: targetDir }; }
    const curSha = sha256Hex(prevSkillBuf);
    // 未受管文件（无有效 MANAGED_MARKER）即便内容相同也不得自动接管，避免解除配对时误删用户文件
    if (!prevSha) {
      return { ok: true, skipped: "unmanaged", dir: targetDir, file: dstSkill };
    }
    if (curSha === srcSha && prevSha === srcSha) {
      return { ok: true, changed: false, dir: targetDir, file: dstSkill };
    }
    if (curSha !== prevSha) {
      return { ok: true, skipped: "user-modified", dir: targetDir, file: dstSkill };
    }
  }

  const ucb = isRealHome ? ucAppBegin() : null;
  let skillWritten = false;
  try {
    fs.mkdirSync(targetDir, { recursive: true });
    if (hasAncestorSymlink(home, targetDir) || isSymlinkPath(dstSkill) || isSymlinkPath(markerPath)) {
      return { ok: false, skipped: "symlink", dir: targetDir };
    }
    if (!writeAtomic(dstSkill, srcBuf)) return { ok: false, error: "write_failed", file: dstSkill };
    skillWritten = true;
    const manifestJson = JSON.stringify({ managedBy: "HachiNeo", schema: 1, files: { "SKILL.md": srcSha } }, null, 2) + "\n";
    if (!writeAtomic(markerPath, manifestJson)) {
      let rolledBack = false;
      try {
        if (hadPrevSkill && prevSkillBuf) rolledBack = writeAtomic(dstSkill, prevSkillBuf);
        else { fs.rmSync(dstSkill, { force: true }); rolledBack = true; }
      } catch { /* 回滚异常时仍上报写入失败并通知 userconf */ }
      if (ucb && !rolledBack) ucAppWrote([`${relBase}/SKILL.md`], ucb);
      return { ok: false, error: "write_manifest_failed", rolledBack };
    }
    if (ucb) ucAppWrote([`${relBase}/SKILL.md`, `${relBase}/${MANAGED_MARKER}`], ucb);
    return { ok: true, changed: true, dir: targetDir, file: dstSkill };
  } catch (e) {
    if (skillWritten) {
      let rolledBack = false;
      try {
        if (hadPrevSkill && prevSkillBuf) rolledBack = writeAtomic(dstSkill, prevSkillBuf);
        else { fs.rmSync(dstSkill, { force: true }); rolledBack = true; }
      } catch { /* 异常回滚失败后登记实际已改文件 */ }
      if (ucb && !rolledBack) ucAppWrote([`${relBase}/SKILL.md`], ucb);
    }
    log(`[runtime] 同步 peer-bridge 技能失败: ${e?.message || e}`);
    return { ok: false, error: e?.message || "sync_failed" };
  }
}
