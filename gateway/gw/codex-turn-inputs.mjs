// ─────────────────────────────────────────────────────────────────────
//  codex-turn-inputs.mjs —— Codex 回合输入多模态构造与受控环境合并（L2）
//
//  覆盖：
//    · stripSystemReminders（绝不扫描 <system-reminder> 内的 @图片路径）
//    · buildCodexTurnInput（支持 base64/URL/localImage、显式 media 附件、
//      基于项目 cwd 的相对图片路径解析与 forbiddenRoots 拦截）
//    · mergeCodexTurnEnv（合并 env/extraEnv/clientEnv 并保住 CCAPP_RUN/CCAPP_GW_PID/CCAPP_PRIV_SESS）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, LAST_LANG, log, tr, tz } from "./config.mjs";
import { isCodexCustomId } from "./engine-catalog.mjs";
import { defaultCodexHome, loadCodexApiCredentials } from "./codex-auth.mjs";
import { resolveCodexGeneration, verifyCodexGeneration } from "./install-codex-seal.mjs";
import { defaultCodexShardsBase } from "./codex-pool.mjs";
import { stageCatalogSnapshot } from "./codex-pool-dirs.mjs";
import { ensureCodexIngress } from "./codex-proxy.mjs";
import { allowCodexTunnelEndpoint } from "./codex-tunnel.mjs";
import {
  OFFICIAL_CODEX_PROVIDERS,
  ensureCustomModelCatalogWithMeta,
  ensureOfficialAndroidCompatCatalog,
  getCachedCodexModelInfo,
  hasCodeModeHostBinary,
  readModelCatalogHash,
  resolveCodexReasoningEffort,
  shouldReloadModelCatalog,
} from "./codex-models.mjs";
import {
  binaryRequiresOfficialCompatCatalog,
  classifyCodexProviderRoute,
  evaluateCodexArtifactContract,
  providerWindowSigOf,
  resolveCodexConfigWindows,
  resolveCodexContextWindows,
} from "./model-capabilities.mjs";
import { detectIgnoredUserCodexConfigKeys } from "./codex-guard.mjs";
import { buildForbiddenRoots, isUnderRoot, normalizeAddDirs } from "./codex-turn-approval.mjs";
import { imageRefs } from "./inlineimg.mjs";
import { extraModelsOf, okWindow } from "./model-codec.mjs";
import { cachedModels, effectiveAutoCompact, fetchModels, modelsCached, withWindows } from "./models.mjs";
import { zoneOf } from "./pathguard.mjs";
import { providerById } from "./providers.mjs";

const LOOPBACK_URL_RE = /^https?:\/\/(?:127\.0\.0\.1|localhost|\[::1\])(?::\d+)?(?:\/|$)/i;
const WARNED_ARTIFACT_CONTRACTS = new Set();
const WARNED_USER_CONFIG_KEYS = new Set();

const IMG_EXT_RE = /\.(?:png|jpe?g|jfif|gif|webp|bmp|heic|heif|hif|avif)$/i;
const SYS_REMINDER_RE = /<system-reminder\b[^>]*>[\s\S]*?<\/system-reminder>/gi;
const PROTECTED_ENV_KEYS = new Set(["CCAPP_RUN", "CCAPP_ENGINE", "CCAPP_GW_PID", "CCAPP_PRIV_SESS", "CCAPP_PRIV_SOCK", "CCAPP_GW_TOKEN", "CCAPP_RUN_ID", "HACHINEO_PEER_DEPTH", "CCAPP_PEER_OUTBOUND_TICKET", "CCAPP_PEER_OUTBOUND_CAP"]);
const SENSITIVE_IMAGE_BASENAME_RE = /^(?:\.env(?:\..+)?|auth\.json(?:\..+)?|\.credentials\.json(?:\..+)?|\.gateway-token|id_(?:rsa|ed25519|ecdsa|dsa)(?:\.pub)?|.*\.(?:pem|key|p12|pfx|jks|kdbx)|ccapp-(?:providers|peer-bridge|peer-sessions|settings|session-seals|project-trust|userconf)\.json|api-providers\.json)$/i;
const SENSITIVE_IMAGE_SEG_RE = /^(?:\.ssh|\.aws|\.gnupg|\.codex|\.codnexture|\.claude|\.gemini|\.priv|shared_prefs|databases)$/i;

function isSensitiveLocalImagePath(p) {
  const norm = String(p || "").replace(/\\/g, "/");
  if (!norm || norm === "/proc" || norm.startsWith("/proc/")) return true;
  const segs = norm.split("/").filter(Boolean);
  if (!segs.length) return true;
  if (SENSITIVE_IMAGE_BASENAME_RE.test(segs[segs.length - 1])) return true;
  return segs.some((s) => SENSITIVE_IMAGE_SEG_RE.test(s));
}

function filterWorkspaceAncestors(forbiddenRoots) {
  if (!CFG.workspace || !Array.isArray(forbiddenRoots) || !forbiddenRoots.length) return forbiddenRoots;
  return forbiddenRoots.filter((r) => !(r && isUnderRoot(CFG.workspace, [r]) && !isUnderRoot(r, [CFG.workspace])));
}

function isBlockedLocalImage(absPath, forbiddenRoots) {
  if (!absPath || isSensitiveLocalImagePath(absPath)) return true;
  let real = "";
  let isSym = false;
  try {
    const lst = fs.lstatSync(absPath);
    isSym = lst.isSymbolicLink();
    real = fs.realpathSync.native(absPath);
  } catch { /* 文件尚不存在或悬空软链 */
    if (isSym) return true;
  }
  if (real && isSensitiveLocalImagePath(real)) return true;
  const inWs = zoneOf(absPath) === "workspace" && (!real || zoneOf(real) === "workspace");
  if (!inWs && CFG.workspace && isUnderRoot(absPath, [CFG.workspace])) return true;
  const effRoots = inWs ? filterWorkspaceAncestors(forbiddenRoots) : forbiddenRoots;
  if (isUnderRoot(absPath, effRoots)) return true;
  if (real && isUnderRoot(real, effRoots)) return true;
  return false;
}

/** 剥离网关注入的 <system-reminder>...</system-reminder> 块，确保回退扫描仅看用户原文 */
export function stripSystemReminders(text) {
  if (typeof text !== "string" || !text) return "";
  return text.replace(SYS_REMINDER_RE, " ");
}

function resolveCandidatePath(rawPath, baseDir) {
  const s = String(rawPath || "").trim();
  if (!s) return "";
  if (path.isAbsolute(s)) return path.resolve(s);
  return path.resolve(baseDir || CFG.workspace || CFG.home, s);
}

function isReadableFileOutsideForbidden(absPath, forbiddenRoots) {
  if (!absPath || isBlockedLocalImage(absPath, forbiddenRoots)) return "";
  try {
    const real = fs.realpathSync.native(absPath);
    if (isBlockedLocalImage(real, forbiddenRoots)) return "";
    return fs.statSync(real).isFile() ? real : "";
  } catch { /* 文件不存在或不可访问时忽略 */ return ""; }
}

/** 从用户原文提取相对路径图片引用（如 @./shot.png、@assets/a.jpg、@"sub/my img.png"）并按项目 cwd 解析 */
function extractRelativeImageRefs(text, cwd, forbiddenRoots) {
  const s = String(text || "");
  if (!s.includes("@") || !cwd) return [];
  const out = [];
  const seen = new Set();
  const re = /@(?:"([^"\r\n]+)"|([^\s"'<>`),;，。；]+))/g;
  let m;
  while ((m = re.exec(s)) !== null) {
    let tok = String(m[1] ?? m[2] ?? "").trim();
    if (!tok || tok.startsWith("/")) continue;
    tok = tok.replace(/\.+$/, (dots) => {
      try { return fs.existsSync(path.resolve(cwd, tok)) ? dots : ""; }
      catch { /* 探测失败按标点剥离 */ return ""; }
    });
    if (!IMG_EXT_RE.test(tok)) continue;
    const resolved = resolveCandidatePath(tok, cwd);
    const verified = isReadableFileOutsideForbidden(resolved, forbiddenRoots);
    if (verified && !seen.has(verified)) {
      seen.add(verified);
      out.push(verified);
      if (out.length >= 5) break;
    }
  }
  return out;
}

/** 构造 Codex app-server turn/start 与 turn/steer 的多模态 input 数组（支持图片、音频与 @图片去重） */
export function buildCodexTurnInput(promptText, images = [], { forbiddenRoots = [], cwd = "", rawPrompt = null, media = [], inputModalities = null, skipTextImageScan = false } = {}) {
  const baseCwd = cwd ? path.resolve(cwd) : (CFG.workspace || CFG.home);
  const items = [{ type: "text", text: String(promptText ?? "") }];
  const seenPaths = new Set();
  const seenAudioPaths = new Set();
  const seenMedia = new Set();
  const supportsAudio = !Array.isArray(inputModalities) || !inputModalities.length || inputModalities.includes("audio");

  const canonicalPath = (abs) => {
    if (!abs) return "";
    try { return fs.realpathSync.native(abs); } catch { /* 目标尚不存在或不可解时回落逻辑路径 */ return abs; }
  };
  const hasSeenPath = (abs) => {
    if (!abs) return false;
    return seenPaths.has(abs) || seenPaths.has(canonicalPath(abs));
  };
  const markSeenPath = (abs) => {
    if (!abs) return;
    seenPaths.add(abs);
    const canon = canonicalPath(abs);
    if (canon) seenPaths.add(canon);
  };

  const pushLocalImage = (rawPath) => {
    const abs = resolveCandidatePath(rawPath, baseCwd);
    if (!abs || hasSeenPath(abs) || isBlockedLocalImage(abs, forbiddenRoots)) return;
    markSeenPath(abs);
    items.push({ type: "localImage", path: abs });
  };

  for (const img of Array.isArray(images) ? images : []) {
    if (img?.type === "image" && img?.source?.type === "base64" && img.source.data) {
      const origPath = typeof img?.path === "string" ? img.path.trim() : (typeof img?.file === "string" ? img.file.trim() : "");
      const absOrig = origPath ? resolveCandidatePath(origPath, baseCwd) : "";
      if (absOrig && hasSeenPath(absOrig)) continue;
      const mt = String(img.source.media_type || "image/png").trim() || "image/png";
      items.push({ type: "image", url: `data:${mt};base64,${img.source.data}` });
      if (absOrig) markSeenPath(absOrig);
    } else if (img?.type === "localImage" && typeof img?.path === "string" && img.path.trim()) {
      pushLocalImage(img.path.trim());
    } else if (typeof img?.url === "string" && img.url.trim()) {
      items.push({ type: "image", url: img.url.trim() });
    } else if (typeof img?.path === "string" && img.path.trim()) {
      pushLocalImage(img.path.trim());
    } else if (typeof img === "string" && img.trim()) {
      const s = img.trim();
      if (/^(?:data:|https?:)/i.test(s)) items.push({ type: "image", url: s });
      else pushLocalImage(s);
    }
  }

  for (const m of Array.isArray(media) ? media : []) {
    if (!m || typeof m !== "object") continue;
    const mime = String(m.mimeType || m.mediaType || m.media_type || "").trim().toLowerCase();
    const kind = String(m.kind || m.type || "").trim().toLowerCase();
    const rawFile = typeof m.file === "string" ? m.file.trim() : (typeof m.path === "string" ? m.path.trim() : "");
    const absFile = rawFile ? resolveCandidatePath(rawFile, baseCwd) : "";
    const isImgMedia = kind === "image" || mime.startsWith("image/");
    const isAudioMedia = kind === "audio" || mime.startsWith("audio/");
    if (absFile && !isImgMedia && isBlockedLocalImage(absFile, forbiddenRoots)) continue;

    if (isImgMedia) {
      if (absFile && hasSeenPath(absFile)) continue;
      if (m.data && mime) {
        items.push({ type: "image", url: `data:${mime};base64,${m.data}` });
        if (absFile) markSeenPath(absFile);
      } else if (typeof m.url === "string" && m.url.trim()) {
        items.push({ type: "image", url: m.url.trim() });
        if (absFile) markSeenPath(absFile);
      } else if (absFile) {
        pushLocalImage(absFile);
      }
      continue;
    }

    if (isAudioMedia && supportsAudio) {
      if (m.data && mime) {
        const key = `audio-data::${mime}::${m.name || absFile || m.data.slice(0, 32)}`;
        if (!seenMedia.has(key)) {
          seenMedia.add(key);
          items.push({ type: "audio", url: `data:${mime};base64,${m.data}` });
        }
        continue;
      }
      if (typeof m.url === "string" && m.url.trim()) {
        const u = m.url.trim();
        const key = `audio-url::${u}`;
        if (!seenMedia.has(key)) {
          seenMedia.add(key);
          items.push({ type: "audio", url: u });
        }
        continue;
      }
      if (absFile && !seenAudioPaths.has(absFile)) {
        seenAudioPaths.add(absFile);
        items.push({ type: "localAudio", path: absFile });
        continue;
      }
    }

    const label = absFile || String(m.uri || m.url || m.name || "").trim();
    if (!label) continue;
    const dedupeKey = `${mime || kind || "media"}::${label}`;
    if (seenMedia.has(dedupeKey)) continue;
    seenMedia.add(dedupeKey);
    const desc = mime || kind || "media";
    items.push({ type: "text", text: `[Attached ${desc}: ${label}]` });
  }

  const scanSource = rawPrompt !== null && rawPrompt !== undefined
    ? stripSystemReminders(String(rawPrompt))
    : stripSystemReminders(String(promptText || ""));

  if (!skipTextImageScan && scanSource.includes("@")) {
    for (const ref of imageRefs(scanSource)) {
      pushLocalImage(ref);
    }
    for (const relRef of extractRelativeImageRefs(scanSource, baseCwd, forbiddenRoots)) {
      pushLocalImage(relRef);
    }
  }
  return items;
}

/** 合并回合环境变量：透传 env(acpEnv) 与 extraEnv，且禁止 extraEnv 覆盖安全运行标记 */
export function mergeCodexTurnEnv({ env = null, extraEnv = null, clientEnv = null, privTok = "", runId = "" } = {}) {
  const merged = {};
  const copyInto = (src, protect = false) => {
    if (!src || typeof src !== "object") return;
    for (const [k, v] of Object.entries(src)) {
      if (!k || v === undefined || v === null) continue;
      if (protect && PROTECTED_ENV_KEYS.has(k)) continue;
      merged[k] = String(v);
    }
  };
  copyInto(env, false);
  copyInto(extraEnv, true);
  copyInto(clientEnv, false);
  if (!merged.CCAPP_RUN) merged.CCAPP_RUN = "1";
  if (!merged.CCAPP_ENGINE) merged.CCAPP_ENGINE = "codex";
  if (!merged.CCAPP_GW_PID) merged.CCAPP_GW_PID = String(process.pid);
  if (privTok && !merged.CCAPP_PRIV_SESS) merged.CCAPP_PRIV_SESS = String(privTok);
  return merged;
}

export function normalizeMcpServers(mcpServers) {
  if (Array.isArray(mcpServers)) {
    const out = {};
    for (const s of mcpServers) {
      const nm = String(s?.name || "").trim();
      if (nm) out[nm] = s;
    }
    return Object.keys(out).length ? out : null;
  }
  return mcpServers && typeof mcpServers === "object" && Object.keys(mcpServers).length ? mcpServers : null;
}

export function resolveEffectiveEffort(effort, effectiveModel, prov, providerId = "") {
  const pref = String(effort || "").trim();
  if (!pref) return "";
  const pid = String(providerId || prov?.id || "").trim();
  const cached = getCachedCodexModelInfo(effectiveModel, { providerId: pid });
  const provExtra = (Array.isArray(prov?.extraModels) ? prov.extraModels : []).find((m) => m?.id === effectiveModel);
  const supported = cached?.effort?.supported_levels || provExtra?.effort?.supported_levels || [];
  const defLevel = cached?.effort?.default_level || provExtra?.effort?.default_level || "medium";
  return resolveCodexReasoningEffort(pref, supported, defLevel).effective;
}

/**
 * 解析回合所需的 provider 凭据（缺凭据 Fail-Closed）、本地回环代理、环境变量与内容哈希模型目录。
 */
export async function prepareCodexTurnContext({
  bin = "", cwd = CFG.workspace, model = "", effort = "", providerId = "openai", providerLogin = null,
  apiKey = "", authIdentity = "default", effectiveTrusted = undefined, trusted = false, providerConfig = null,
  mcpServers = null, addDirs = [], env = null, extraEnv = null, clientOptions = null,
  run = null, runId = "", pool = null, withSettingsLock = (fn) => fn(),
  forceOfficialCompatCatalog = false,
} = {}) {
  const resolvedTrusted = typeof effectiveTrusted === "boolean" ? effectiveTrusted : Boolean(trusted);
  const baseForbidden = buildForbiddenRoots(cwd, [defaultCodexHome(), path.join(CFG.home, ".codex"), path.join(CFG.home, ".codnexture")]);
  const normalizedAddDirs = normalizeAddDirs(addDirs, baseForbidden);
  let effProviderConfig = providerConfig;
  let effClientOptions = clientOptions ? { ...clientOptions } : {};
  if (bin && !effClientOptions.codexBin && !effClientOptions.spawnSpec) effClientOptions.codexBin = bin;
  effClientOptions.env = mergeCodexTurnEnv({
    env, extraEnv, clientEnv: effClientOptions.env, privTok: run?.privTok ? String(run.privTok) : "", runId,
  });

  let effAuthIdentity = authIdentity || "default";
  const effMcpServers = normalizeMcpServers(mcpServers);
  const prov = providerId ? providerById(providerId) : null;
  const effectiveModel = String(model || prov?.defaultModel || "").trim();
  const resolvedEffort = resolveEffectiveEffort(effort, effectiveModel, prov, providerId);
  const isOAuth = providerLogin === true || providerId === "codex-chatgpt" || prov?.login === true;
  let providerRoute = isOAuth ? "official-oauth" : "official-key";
  let proxyPort = 0;

  if (!effProviderConfig) {
    if (isOAuth) {
      effAuthIdentity = authIdentity && authIdentity !== "default" ? authIdentity : "oauth";
    } else {
      const savedCreds = loadCodexApiCredentials({ providerId });
      const effectiveKey = String(apiKey || prov?.apiKey || savedCreds?.apiKey || "").trim();
      const rawBase = String(prov?.baseUrl || savedCreds?.baseUrl || "").trim();
      const wireApi = String(prov?.wireApi || savedCreds?.wireApi || (isCodexCustomId(providerId) ? "chat_completions" : "responses")).trim().toLowerCase();
      providerRoute = classifyCodexProviderRoute({ providerId, isOAuth: false, rawBase, wireApi });

      if ((isCodexCustomId(providerId) || prov?.custom === true || prov?.protocol === "codex-relay") && (!effectiveKey || !rawBase)) {
        const error = !effectiveKey
          ? "CODEX_MISSING_CREDENTIALS: 自定义接口缺少 API Key，已拒绝回落默认 OpenAI。"
          : "CODEX_MISSING_CREDENTIALS: 自定义接口缺少 Base URL，已拒绝回落默认 OpenAI。";
        return { ok: false, code: "CODEX_MISSING_CREDENTIALS", error };
      }
      if (providerId === "codex-openai" && !effectiveKey) {
        return { ok: false, code: "CODEX_MISSING_CREDENTIALS", error: "CODEX_MISSING_CREDENTIALS: OpenAI API Key 尚未配置，已拒绝发起请求。" };
      }
      if (run?.aborted || run?.ended) return { ok: false, aborted: true };

      if (effectiveKey) {
        if (rawBase && rawBase.startsWith("https://")) allowCodexTunnelEndpoint(rawBase);
        const keyHash = crypto.createHash("sha256").update(effectiveKey).digest("hex").slice(0, 8);
        const mergedEnv = { ...(effClientOptions.env || {}) };
        let ingressPort = "";
        if (providerRoute === "official-key" || !rawBase) {
          mergedEnv.OPENAI_API_KEY = effectiveKey;
        } else {
          const isChat = providerRoute === "custom-chat";
          const ingress = await ensureCodexIngress({
            id: providerId || "codex-custom", baseUrl: rawBase, apiKey: effectiveKey,
            wireApi: isChat ? "chat" : "responses", model: effectiveModel,
            allowLoopback: LOOPBACK_URL_RE.test(rawBase), fallbackToChatOn404: !isChat,
          });
          ingressPort = String(ingress.port || "");
          proxyPort = Number(ingress.port) || 0;
          effProviderConfig = { id: "codex-relay", baseUrl: ingress.baseUrl, wireApi: "responses", envKey: "CODEX_RELAY_KEY" };
          mergedEnv.CODEX_RELAY_KEY = ingress.key;
        }
        const cfgTag = crypto.createHash("sha256").update(`${providerRoute}|${rawBase}|${wireApi}|${keyHash}|${ingressPort}`).digest("hex").slice(0, 10);
        effAuthIdentity = `apikey:${providerId || "codex-custom"}:${cfgTag}`;
        effClientOptions = { ...effClientOptions, env: mergedEnv };
      }
    }
  } else {
    providerRoute = effProviderConfig.wireApi === "chat" ? "custom-chat" : "custom-responses";
    const m = /^https?:\/\/(?:127\.0\.0\.1|localhost|\[::1\]):(\d+)/i.exec(String(effProviderConfig.baseUrl || ""));
    if (m) proxyPort = Number(m[1]) || 0;
  }

  if (run?.aborted || run?.ended) return { ok: false, aborted: true };

  const cwdHash = crypto.createHash("sha256").update(path.resolve(cwd || CFG.workspace)).digest("hex").slice(0, 12);
  const trustDomain = `${resolvedTrusted ? "trusted" : "untrusted"}:${cwdHash}`;
  const providerKey = providerId || "openai";
  const isUnattended = Boolean(run?.unattended);
  const peerDomain = run?.peer ? (run.peer.mode === "chat" ? "peer_chat" : "peer_review") : "";
  const baseKey = peerDomain
    ? `${trustDomain}|${providerKey}|${effAuthIdentity}|${peerDomain}`
    : (isUnattended ? `${trustDomain}|${providerKey}|${effAuthIdentity}|unattended` : `${trustDomain}|${providerKey}|${effAuthIdentity}`);
  // 模型目录先生成于独立中立暂存目录（按代隔离 + 内容哈希快照），绝不在最终借槽前写入实时分片（P0-4 / P1-03）
  const shardsBase = pool?.shardsBaseDir || defaultCodexShardsBase();
  const baseHash = crypto.createHash("sha256").update(baseKey).digest("hex").slice(0, 24);
  const stageDirForEpoch = () => path.join(shardsBase, "_catalog-stage", `e${Number(pool?.getCatalogStageEpoch?.()) || 0}-${baseHash}`);
  let catalogStageDir = stageDirForEpoch();

  const allowCustomCatalog = !isOAuth && !OFFICIAL_CODEX_PROVIDERS.has(String(providerId || "").trim())
    && (isCodexCustomId(providerId) || prov?.protocol === "codex-relay" || prov?.custom === true || Boolean(effProviderConfig));
  const autoCompactRaw = effectiveAutoCompact();
  const rawAutoCompactWindow = Number.isFinite(autoCompactRaw) && autoCompactRaw > 0 ? Math.floor(autoCompactRaw) : 0;
  const collectWindows = () => {
    const map = {}, ex = prov ? extraModelsOf(prov) : [];
    for (const m of prov ? withWindows(cachedModels(prov), prov) : []) if (m?.id && Number(m.context_window) > 0) map[m.id] = Number(m.context_window);
    for (const m of ex) if (m.contextWindow > 0) map[m.id] = m.contextWindow;
    return { map, ex };
  };
  let { map: windowsBySlug, ex: extras } = collectWindows();
  const rawProvWin = prov?.contextWindow;
  const provExplicitWin = (rawProvWin != null && rawProvWin !== "" && typeof rawProvWin !== "boolean" && typeof rawProvWin !== "object" && okWindow(Number(rawProvWin))) ? Number(rawProvWin) : 0;
  if (!provExplicitWin && !(windowsBySlug[effectiveModel] > 0) && prov?.modelsUrl && !modelsCached(prov)) {
    let t;
    await Promise.race([fetchModels(false, prov).catch((err) => { log(`[codex] 冷启拉取模型窗口失败: ${err?.message || err}`); }), new Promise((r) => { t = setTimeout(r, 2500); t.unref?.(); })]).finally(() => clearTimeout(t));
    if (run?.aborted || run?.ended) return { ok: false, aborted: true };
    ({ map: windowsBySlug, ex: extras } = collectWindows());
  }
  const extraSlugs = prov ? [prov.defaultModel, prov.fastModel, ...extras.map((x) => x.id)] : [];
  const explicitExtraWin = extras.find((x) => x.id === effectiveModel)?.contextWindow || 0;
  const { knownContextWindow, catalogContextWindow } = resolveCodexContextWindows({ modelSlug: effectiveModel, windowsBySlug, explicitProviderWindow: provExplicitWin });
  const effCatWin = (!provExplicitWin && !(windowsBySlug[effectiveModel] > 0) && /(?:^|\/)(?:deepseek|ds-)/i.test(effectiveModel)) ? 128_000 : catalogContextWindow;
  const { modelAutoCompactTokenLimit, modelContextWindow } = resolveCodexConfigWindows({
    allowCustomCatalog, knownContextWindow, catalogContextWindow: effCatWin, explicitModelWindow: explicitExtraWin || provExplicitWin, rawAutoCompactWindow,
  });
  const ignoredUserConfigKeys = detectIgnoredUserCodexConfigKeys(defaultCodexHome());
  let ignoredUserConfigNotice = null;
  if (!run?.peer && ignoredUserConfigKeys.length) {
    const warnSig = `${defaultCodexHome()}:${ignoredUserConfigKeys.join(",")}`;
    if (!WARNED_USER_CONFIG_KEYS.has(warnSig)) {
      WARNED_USER_CONFIG_KEYS.add(warnSig);
      log(`[codex] ~/.codex/config.toml 中顶层键 ${ignoredUserConfigKeys.join(", ")} 不会在分片内生效，请在应用设置中配置。`);
      const guardSet = new Set(["approval_policy", "sandbox_mode", "approvals_reviewer"]);
      const guardKeys = ignoredUserConfigKeys.filter((k) => guardSet.has(k));
      const modelKeys = ignoredUserConfigKeys.filter((k) => !guardSet.has(k));
      const rawMsg = modelKeys.length && guardKeys.length
        ? tz("检测到 ~/.codex/config.toml 包含未在分片生效的顶层配置：模型/上下文项（{modelKeys}）请在应用「设置 → 接口与型号 / 上下文压缩线」中调整；安全/审批项（{guardKeys}）由应用权限模式与安全守卫统一接管。", { modelKeys: modelKeys.join(", "), guardKeys: guardKeys.join(", ") })
        : (guardKeys.length
          ? tz("检测到 ~/.codex/config.toml 包含未在分片生效的安全与审批顶层配置（{keys}），此类策略由应用权限模式与安全守卫统一接管。", { keys: guardKeys.join(", ") })
          : tz("检测到 ~/.codex/config.toml 包含未在分片生效的顶层配置（{keys}），请在应用「设置 → 接口与型号 / 上下文压缩线」中调整。", { keys: modelKeys.join(", ") }));
      ignoredUserConfigNotice = { keys: ignoredUserConfigKeys, message: tr(LAST_LANG, rawMsg) };
    }
  }
  if (!provExplicitWin) {
    for (const s of [effectiveModel, ...extraSlugs]) {
      const slug = String(s || "").trim();
      if (slug && !windowsBySlug[slug] && /(?:^|\/)(?:deepseek|ds-)/i.test(slug)) windowsBySlug[slug] = 128_000;
    }
  }
  const suppressReportedContextWindow = Boolean(allowCustomCatalog || prov?.protocol === "codex-relay" || isCodexCustomId(providerId));
  const isOfficialProvider = Boolean(isOAuth || OFFICIAL_CODEX_PROVIDERS.has(String(providerId || "").trim()));
  const explicitBin = String(bin || effClientOptions.codexBin || "").trim();
  const resolvedGen = resolveCodexGeneration({ home: CFG.home, ...(explicitBin ? { binPath: explicitBin } : {}) });
  const envFallbackBin = String(
    effClientOptions.env?.CCAPP_CODEX_BIN
    || effClientOptions.env?.CCAPP_CODEX
    || process.env.CCAPP_CODEX_BIN
    || process.env.CCAPP_CODEX
    || "",
  ).trim();
  const realCodexBin = effClientOptions.spawnSpec
    ? ""
    : String(
      explicitBin
      || (resolvedGen.source === "generation" ? resolvedGen.binaryPath : "")
      || (resolvedGen.corruptPointer ? "" : envFallbackBin)
      || resolvedGen.binaryPath
      || path.join(CFG.home, ".codnexture", "bin", "codex"),
    ).trim();
  if (!effClientOptions.spawnSpec && realCodexBin && !effClientOptions.codexBin && resolvedGen.source === "generation") {
    effClientOptions.codexBin = realCodexBin;
  }
  const installState = resolvedGen.receipt;
  const sealSnapshot = !effClientOptions.spawnSpec && realCodexBin && resolvedGen.source === "generation"
    ? verifyCodexGeneration({ home: CFG.home, binPath: realCodexBin })
    : null;
  const codexGeneration = {
    generationId: resolvedGen.generationId,
    binaryPath: realCodexBin,
    manifestPath: resolvedGen.manifestPath,
    receiptPath: resolvedGen.receiptPath,
    noticesDir: resolvedGen.noticesDir,
    receipt: installState,
    source: resolvedGen.source,
    verifiedState: sealSnapshot?.state || "",
    verifiedOk: sealSnapshot ? sealSnapshot.ok : null,
  };
  const hasCodeModeHost = Boolean(realCodexBin) && hasCodeModeHostBinary(realCodexBin);
  const artifactContract = evaluateCodexArtifactContract(installState, { hasCodeModeHost });
  let artifactUpgradeNotice = null;
  if (isOfficialProvider && Boolean(realCodexBin) && artifactContract?.requiresUpgrade) {
    const warnKey = `${artifactContract.status}:${artifactContract.sha256Bin || installState?.version || "unknown"}`;
    if (!WARNED_ARTIFACT_CONTRACTS.has(warnKey)) {
      WARNED_ARTIFACT_CONTRACTS.add(warnKey);
      log(`[codex] 当前引擎二进制能力合同未确认 P3（status=${artifactContract.status}, sha=${(artifactContract.sha256Bin || "").slice(0, 12) || "none"}），建议升级到最新已验签版本。`);
    }
    artifactUpgradeNotice = {
      status: artifactContract.status,
      sha256Bin: artifactContract.sha256Bin || "",
      requiresUpgrade: true,
      compatCatalogRequired: Boolean(artifactContract.compatCatalogRequired),
    };
  }
  const needsOfficialCompat = isOfficialProvider && Boolean(realCodexBin) && binaryRequiresOfficialCompatCatalog(installState, {
    forceOfficialCompatCatalog,
    hasCodeModeHost,
  });
  const catalogMeta = (allowCustomCatalog || needsOfficialCompat)
    ? await withSettingsLock(() => {
      catalogStageDir = stageDirForEpoch();
      const now = new Date();
      try { fs.utimesSync(catalogStageDir, now, now); } catch { /* 首次创建暂存目录尚不存在忽略 */ }
      const meta = allowCustomCatalog
        ? ensureCustomModelCatalogWithMeta(catalogStageDir, effectiveModel, {
          providerId, contextWindow: catalogContextWindow, extraSlugs, windowsBySlug,
          includeBuiltinSlugs: true, defaultDeepSeekWindow: provExplicitWin > 0 ? 0 : 128_000,
        })
        : ensureOfficialAndroidCompatCatalog(catalogStageDir, {
          sourceCodexHome: defaultCodexHome(), modelSlug: effectiveModel,
          contextWindow: Math.max(272_000, catalogContextWindow),
        });
      if (meta.catalogPath && meta.catalogHash) {
        const snap = stageCatalogSnapshot(catalogStageDir, meta.catalogPath, meta.catalogHash, { withRaw: true });
        return { ...meta, catalogPath: snap.path, catalogHash: snap.path ? meta.catalogHash : "", catalogRaw: snap.raw };
      }
      return { ...meta, catalogRaw: "" };
    })
    : { catalogPath: "", catalogHash: "", catalogRaw: "", changed: false, slugs: [], isOfficialModel: true };
  const modelMeta = getCachedCodexModelInfo(effectiveModel, { providerId });
  const inputModalities = Array.isArray(modelMeta?.input_modalities) ? modelMeta.input_modalities : null;

  let existingWarm = pool?.shards?.get?.(baseKey) || null;
  if (!existingWarm && pool?.shards?.values) {
    for (const s of pool.shards.values()) {
      if (s?.baseKey === baseKey && s.state === "READY") { existingWarm = s; break; }
    }
  }
  // 混用官方 slug（如 gpt-5.4 / o3）且已有热分片目录时沿用其目录与哈希，避免 configFingerprint 漂移触发分片抖动（RED-NEW-08）
  let effectiveCatalogPath = catalogMeta.catalogPath;
  let effectiveCatalogHash = catalogMeta.catalogHash;
  let effectiveCatalogRaw = catalogMeta.catalogRaw || "";
  if (allowCustomCatalog && !effectiveCatalogPath && existingWarm) {
    const warmPath = existingWarm.modelCatalogJson || (fs.existsSync(path.join(catalogStageDir, "model_catalog.json")) ? path.join(catalogStageDir, "model_catalog.json") : "");
    const warmHash = existingWarm.catalogHash || readModelCatalogHash(warmPath);
    if (warmPath && warmHash) {
      effectiveCatalogPath = warmPath;
      effectiveCatalogHash = warmHash;
      try { effectiveCatalogRaw = fs.readFileSync(warmPath, "utf8"); } catch { /* 复用热分片目录读取失败忽略 */ }
    }
  }
  const needCatalogReload = !existingWarm || shouldReloadModelCatalog({
    existingHash: existingWarm.catalogHash || readModelCatalogHash(existingWarm.modelCatalogJson),
    nextHash: effectiveCatalogHash,
    existingSlugs: existingWarm.catalogSlugs,
    model: effectiveModel,
    modelCatalogJson: effectiveCatalogPath,
  });

  return {
    ok: true, normalizedAddDirs, effProviderConfig, effClientOptions, effAuthIdentity, effMcpServers,
    effectiveModel, resolvedEffort, isOAuth, effectiveTrusted: resolvedTrusted, trustDomain, providerKey,
    catalogMeta: { ...catalogMeta, catalogPath: effectiveCatalogPath, catalogHash: effectiveCatalogHash, catalogRaw: effectiveCatalogRaw },
    acquireCatalogPath: effectiveCatalogPath, modelCatalogPath: effectiveCatalogPath, modelCatalogHash: effectiveCatalogHash, modelCatalogRaw: effectiveCatalogRaw,
    needCatalogReload, modelAutoCompactTokenLimit, modelContextWindow,
    rawAutoCompactWindow, providerWindowSig: providerWindowSigOf(prov), ignoredUserConfigKeys, ignoredUserConfigNotice,
    suppressReportedContextWindow, knownContextWindow, providerRoute, proxyPort, inputModalities,
    artifactContract, artifactUpgradeNotice, codexGeneration,
  };
}

/** 清理 Codex 分片目录中过期的临时锁/半写文件（自 codex-turn.mjs 抽离以守住 600 行上限与零环形依赖） */
export function cleanupCodexLegacyGuards({ baseDir = defaultCodexShardsBase(), ageMs = 3600_000 } = {}) {
  let cleaned = 0;
  if (!fs.existsSync(baseDir)) return cleaned;
  const now = Date.now();
  try {
    for (const shardDir of fs.readdirSync(baseDir)) {
      const homeDir = path.join(baseDir, shardDir, "home");
      let files;
      try { files = fs.readdirSync(homeDir); } catch { /* 跳过无 home 子目录的项 */ continue; }
      for (const name of files) {
        if (!name.includes(".tmp-") && !name.endsWith(".stale-lock")) continue;
        const fp = path.join(homeDir, name);
        try {
          const st = fs.lstatSync(fp);
          if (!st.isSymbolicLink() && st.isFile() && now - st.mtimeMs >= ageMs) { fs.rmSync(fp, { force: true }); cleaned++; }
        } catch { /* 竞态已删除忽略 */ }
      }
    }
  } catch { /* 清理扫描异常不阻断启动 */ }
  return cleaned;
}
