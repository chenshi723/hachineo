#!/usr/bin/env node
// cc-tools.mjs —— 只读本机工具用途与命令来源查询器（零网关依赖、零 shell 执行、零写配置）
// 用法：
//   cc-tools intents
//   cc-tools lookup <intent>
//   cc-tools which <command>
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const CMD_RE = /^[A-Za-z0-9._+-]{1,64}$/;
const INTENT_RE = /^[a-z0-9][a-z0-9._-]{0,63}$/;
const MAX_JSON_BYTES = 2 * 1024 * 1024;
const VALID_PROVIDER_STATES = new Set(["missing", "disabled", "installed", "incompatible", "unknown"]);
const VALID_CAP_STATES = new Set(["verified", "failed", "unknown"]);

const HERE = path.dirname(fileURLToPath(import.meta.url));

function readJsonBounded(filePath) {
  if (!filePath) return null;
  try {
    const st = fs.lstatSync(filePath);
    if (!st.isFile() || st.size > MAX_JSON_BYTES) return null;
    const raw = fs.readFileSync(filePath, "utf8");
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

function loadStaticDict() {
  const candidates = [
    process.env.CCAPP_TOOL_INTENTS,
    path.resolve(HERE, "../runtime/tool-intents.json"),
    path.resolve(HERE, "../app/runtime/tool-intents.json"),
  ].filter(Boolean);
  for (const fp of candidates) {
    const j = readJsonBounded(fp);
    if (j && j.intents && typeof j.intents === "object") return { data: j, file: fp };
  }
  return { data: { schema: 1, intents: {}, commands: {} }, file: null };
}

function loadPublishedSnapshot() {
  const explicit = String(process.env.CCAPP_TOOL_SNAPSHOT || "").trim();
  if (explicit) {
    const j = readJsonBounded(explicit);
    return j && j.schema === 1 ? { data: j, file: explicit } : { data: null, file: null };
  }
  const home = process.env.HOME || process.env.CCAPP_HOME || "";
  const isCodex = String(process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "").trim().toLowerCase() === "codex";
  const orderedDirs = isCodex ? [".codnexture", ".hachineo"] : [".hachineo", ".codnexture"];
  const candidates = orderedDirs.map((d) => (home ? path.join(home, d, "tool-snapshot.json") : "")).filter(Boolean);
  for (const fp of candidates) {
    const j = readJsonBounded(fp);
    if (j && j.schema === 1) return { data: j, file: fp };
  }
  return { data: null, file: null };
}

function resolveOnPath(cmd, envPath = process.env.PATH || "") {
  if (!CMD_RE.test(cmd) || cmd === "." || cmd === "..") return { resolution: "unavailable", resolvedPath: null };
  const dirs = String(envPath || "").split(path.delimiter).filter(Boolean);
  for (const d of dirs) {
    const full = path.join(d, cmd);
    try {
      const st = fs.statSync(full);
      if (!st.isFile()) continue;
      fs.accessSync(full, fs.constants.X_OK);
      return { resolution: "resolved", resolvedPath: full };
    } catch {
      /* 不存在或不可执行则继续查下一个 PATH 项 */
    }
  }
  return { resolution: "unavailable", resolvedPath: null };
}

function normalizeProviders(list) {
  if (!Array.isArray(list)) return [];
  const out = [];
  const seen = new Set();
  for (const item of list) {
    if (!item || typeof item !== "object") continue;
    const kind = String(item.kind || "unknown").slice(0, 32);
    const id = String(item.id || "").slice(0, 64);
    const state = VALID_PROVIDER_STATES.has(item.state) ? item.state : "unknown";
    const key = `${kind}:${id}`;
    if (!id || seen.has(key)) continue;
    seen.add(key);
    out.push({
      kind,
      id,
      state,
      ...(typeof item.path === "string" && item.path ? { path: item.path.slice(0, 256) } : {}),
    });
  }
  return out;
}

function mergeCommandInfo(cmd, staticDict, snap) {
  const staticMeta = (staticDict?.commands && typeof staticDict.commands[cmd] === "object") ? staticDict.commands[cmd] : null;
  const snapMeta = (snap?.commands && typeof snap.commands[cmd] === "object") ? snap.commands[cmd] : null;
  const pathCheck = resolveOnPath(cmd);

  // 合并来源列表：快照中的真实状态优先覆盖静态字典里的 unknown 占位
  const snapProvs = normalizeProviders(snapMeta?.providers);
  const staticProvs = normalizeProviders(staticMeta?.providers);
  const byKey = new Map();
  for (const p of staticProvs) byKey.set(`${p.kind}:${p.id}`, p);
  for (const p of snapProvs) byKey.set(`${p.kind}:${p.id}`, p);
  const providers = [...byKey.values()];

  // 归属核验：若命中的具体 PATH 文件属于已停用来源，或所有已知来源仅剩 disabled/missing（如 targetSdk 36 loader-bin 包装入口），不得按可用上报；
  // 若工具快照输入不完整（例如存在无法读取的组件记录），不得把无归属的 PATH 命中当作已确认可用。
  let resolvedOwnerDisabled = false;
  let resolvedOwnerInstalled = false;
  if (pathCheck.resolvedPath && providers.length) {
    const matched = providers.find((p) => p.path && p.path === pathCheck.resolvedPath);
    if (matched && matched.state === "disabled") resolvedOwnerDisabled = true;
    else if (matched && matched.state === "installed") resolvedOwnerInstalled = true;
    else if (!matched && providers.some((p) => p.state === "disabled") && providers.every((p) => p.state === "disabled" || p.state === "missing")) {
      resolvedOwnerDisabled = true;
    } else if (!matched && providers.some((p) => p.state === "installed")) {
      resolvedOwnerInstalled = true;
    }
  }
  const incompleteList = Array.isArray(snap?.incompleteComponents) ? snap.incompleteComponents : [];
  const snapshotIncomplete = Boolean(snap?.incomplete === true || incompleteList.length > 0);
  const unownedUnderIncomplete = Boolean(snapshotIncomplete && !resolvedOwnerDisabled && pathCheck.resolution === "resolved" && !resolvedOwnerInstalled);

  const resolution = resolvedOwnerDisabled ? "unavailable" : (unownedUnderIncomplete ? "unknown" : pathCheck.resolution);
  const capability = (!resolvedOwnerDisabled && !unownedUnderIncomplete && resolution === "resolved" && VALID_CAP_STATES.has(snapMeta?.capability))
    ? snapMeta.capability
    : "unknown";
  const verifiedAt = (capability === "verified" && snapMeta?.verifiedAt != null) ? snapMeta.verifiedAt : null;

  return {
    command: cmd,
    providers,
    resolution,
    resolvedPath: (resolvedOwnerDisabled || unownedUnderIncomplete) ? null : pathCheck.resolvedPath,
    ...(resolvedOwnerDisabled ? { blockedByDisabledProvider: true } : {}),
    ...(unownedUnderIncomplete ? { unverifiedByIncompleteSnapshot: true, incompleteComponents: incompleteList } : {}),
    ...(snapshotIncomplete ? { snapshotIncomplete: true } : {}),
    capability,
    verifiedAt,
    installHint: typeof snapMeta?.installHint === "string"
      ? snapMeta.installHint.slice(0, 120)
      : (typeof staticMeta?.installHint === "string" ? staticMeta.installHint.slice(0, 120) : ""),
  };
}

function main() {
  const [sub, arg] = process.argv.slice(2);
  const { data: dict } = loadStaticDict();
  const { data: snap } = loadPublishedSnapshot();
  const mergedIntents = { ...(dict.intents || {}), ...(snap?.intents && typeof snap.intents === "object" ? snap.intents : {}) };

  if (!sub || sub === "-h" || sub === "--help") {
    process.stdout.write(JSON.stringify({
      ok: true,
      schema: 1,
      usage: ["cc-tools intents", "cc-tools lookup <intent>", "cc-tools which <command>"],
    }) + "\n");
    return;
  }

  if (sub === "intents") {
    process.stdout.write(JSON.stringify({
      ok: true,
      schema: 1,
      snapshotFound: Boolean(snap),
      snapshotRevision: snap?.snapshotRevision || null,
      intents: Object.keys(mergedIntents).sort(),
    }) + "\n");
    return;
  }

  if (sub === "lookup") {
    const intent = String(arg || "").trim();
    if (!INTENT_RE.test(intent)) {
      process.stdout.write(JSON.stringify({ ok: false, schema: 1, error: "invalid_intent", intent }) + "\n");
      process.exitCode = 2;
      return;
    }
    const rawList = Array.isArray(mergedIntents[intent]) ? mergedIntents[intent] : null;
    if (!rawList) {
      process.stdout.write(JSON.stringify({
        ok: false,
        schema: 1,
        error: "unknown_intent",
        intent,
        knownIntents: Object.keys(mergedIntents).sort(),
      }) + "\n");
      process.exitCode = 1;
      return;
    }
    const candidates = rawList
      .filter((c) => typeof c === "string" && CMD_RE.test(c))
      .map((cmd) => mergeCommandInfo(cmd, dict, snap));
    process.stdout.write(JSON.stringify({
      ok: true,
      schema: 1,
      intent,
      snapshotFound: Boolean(snap),
      snapshotRevision: snap?.snapshotRevision || null,
      candidates,
    }) + "\n");
    return;
  }

  if (sub === "which") {
    const cmd = String(arg || "").trim();
    if (!CMD_RE.test(cmd) || cmd === "." || cmd === "..") {
      process.stdout.write(JSON.stringify({ ok: false, schema: 1, error: "invalid_command", command: cmd }) + "\n");
      process.exitCode = 2;
      return;
    }
    const info = mergeCommandInfo(cmd, dict, snap);
    process.stdout.write(JSON.stringify({
      ok: true,
      schema: 1,
      snapshotFound: Boolean(snap),
      snapshotRevision: snap?.snapshotRevision || null,
      ...info,
    }) + "\n");
    return;
  }

  process.stdout.write(JSON.stringify({ ok: false, schema: 1, error: "unknown_subcommand", subcommand: sub }) + "\n");
  process.exitCode = 2;
}

main();
