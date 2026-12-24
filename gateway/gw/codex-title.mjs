// ─────────────────────────────────────────────────────────────────────
//  codex-title.mjs —— Codex 厂商上下文解析与单次隔离自动标题生成（L2）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { CFG, PREFIX, log } from "./config.mjs";
import { applyCrossPkgToolEnv, isCodexCustomId } from "./engine-catalog.mjs";
import { applyLoaderBinEnv } from "./loader-bin.mjs";
import { PROVIDER, providerById } from "./providers.mjs";
import { createCodexTitleClient } from "./codex-turn.mjs";
import { prepareCodexTurnContext } from "./codex-turn-inputs.mjs";
import { DEFAULT_CODEX_POOL } from "./codex-pool.mjs";
import { syncGlobalAuthToShard, userCodexHomeDir } from "./codex-pool-dirs.mjs";
import { buildAndroidSafetyRules, buildHardenedGitEnv, buildSafeConfigToml } from "./codex-guard.mjs";
import { loadCodexApiCredentials } from "./codex-auth.mjs";
import { ensureCodexIngress } from "./codex-proxy.mjs";
import { allowCodexTunnelEndpoint, codexNetTunnelEnv, ensureCodexNetTunnel } from "./codex-tunnel.mjs";

const LOOPBACK_URL_RE = /^https?:\/\/(?:127\.0\.0\.1|localhost|\[::1\])(?::\d+)?(?:\/|$)/i;

export async function resolveProviderContextForCodex({
  cwd = CFG.workspace, trusted = false, model = "", provider = null, providerId = "",
  apiKey = "", authIdentity = "default", providerConfig = null, clientOptions = {}, pool = null,
} = {}) {
  const reqId = String(providerId || provider?.id || "").trim();
  const provObj = (provider && typeof provider === "object")
    ? provider
    : (reqId ? providerById(reqId) : (PROVIDER?.group === "codex" ? PROVIDER : null));
  const effProvId = reqId || provObj?.id || "codex-chatgpt";
  const isOAuth = provObj?.login === true || effProvId === "codex-chatgpt";
  const savedCreds = isOAuth ? null : loadCodexApiCredentials({ providerId: effProvId });
  const effKey = String(apiKey || provObj?.apiKey || savedCreds?.apiKey || "").trim();
  if (!isOAuth && !providerConfig && !effKey) {
    return { ok: false, code: "CODEX_MISSING_CREDENTIALS", error: `CODEX_MISSING_CREDENTIALS: ${effProvId} 缺少 API Key，已拒绝回落 OAuth。` };
  }
  let effProviderConfig = providerConfig;
  let effClientOptions = clientOptions && typeof clientOptions === "object" ? { ...clientOptions } : {};

  // 支持单测或调用方传入内联自定义 provider.baseUrl（尚未写入 PROVIDERS_CFG 时仍走本地代理 ingress，绝不回退 OAuth）
  if (!isOAuth && !effProviderConfig && provObj?.baseUrl) {
    const reg = providerById(effProvId);
    const inlineBase = String(provObj.baseUrl || "").trim();
    if (inlineBase && (!reg || reg.baseUrl !== inlineBase) && effKey) {
      if (inlineBase.startsWith("https://")) allowCodexTunnelEndpoint(inlineBase);
      const wire = String(provObj.wireApi || (isCodexCustomId(effProvId) ? "chat_completions" : "responses")).trim().toLowerCase();
      const isChat = wire === "chat" || wire === "chat_completions" || wire === "chat-completions";
      const ingress = await ensureCodexIngress({
        id: effProvId || "codex-custom",
        baseUrl: inlineBase,
        apiKey: effKey,
        wireApi: isChat ? "chat" : "responses",
        model: String(model || provObj.defaultModel || "").trim(),
        allowLoopback: LOOPBACK_URL_RE.test(inlineBase),
        fallbackToChatOn404: !isChat,
      });
      effProviderConfig = { id: "codex-relay", baseUrl: ingress.baseUrl, wireApi: "responses", envKey: "CODEX_RELAY_KEY" };
      effClientOptions = { ...effClientOptions, env: { ...(effClientOptions.env || {}), CODEX_RELAY_KEY: ingress.key } };
    }
  }

  return await prepareCodexTurnContext({
    cwd,
    effectiveTrusted: Boolean(trusted),
    model: model || provObj?.defaultModel || "",
    providerId: effProvId,
    providerLogin: isOAuth,
    apiKey: effKey,
    authIdentity,
    providerConfig: effProviderConfig,
    clientOptions: effClientOptions,
    mcpServers: {},
    pool,
  });
}

export async function runCodexTitleOneShot({
  prompt = "",
  systemPrompt = "",
  cwd = CFG.workspace,
  model = "",
  provider = null,
  providerId = "",
  apiKey = "",
  sessionId = "",
  skipNetTunnel = false,
  timeoutMs = 90_000,
  createClientFn = createCodexTitleClient,
} = {}) {
  let client = null;
  let threadId = "";
  let chunks = "";
  let finalText = "";
  let tin = 0;
  let tout = 0;
  let tcache = 0;
  let timer = null;
  let finishTurn = null;
  let tmpCodexHome = "";
  let releaseExtSqlite = null;
  const donePromise = new Promise((resolve) => { finishTurn = resolve; });
  try {
    const turnCtx = await resolveProviderContextForCodex({
      cwd,
      trusted: false,
      model,
      provider,
      providerId,
      apiKey,
    });
    if (!turnCtx?.ok) {
      return { error: String(turnCtx?.error || "codex title provider context failed").slice(0, 300), tin: 0, tout: 0, tcache: 0 };
    }
    const effectiveModel = turnCtx.effectiveModel || String(model || "").trim();

    // 为单次标题生成准备完全隔离的临时 CODEX_HOME（禁 MCP、project_doc_max_bytes=0、安全 shell 策略）与共享稳定 SQLite 目录
    const tmpBase = process.env.CCAPP_TMP || os.tmpdir();
    fs.mkdirSync(tmpBase, { recursive: true });
    tmpCodexHome = fs.mkdtempSync(path.join(tmpBase, "codex-title-home-"));
    try { fs.chmodSync(tmpCodexHome, 0o700); } catch { /* 平台忽略 chmod 失败 */ }
    if (turnCtx.isOAuth) {
      syncGlobalAuthToShard(userCodexHomeDir(), tmpCodexHome, true);
    }

    let tunnelEnv = {};
    if (!skipNetTunnel) {
      try { tunnelEnv = codexNetTunnelEnv(await ensureCodexNetTunnel()); }
      catch (err) { log(`[codex-title] 本地 CONNECT 隧道启动失败，回退直连: ${err?.message || err}`); }
      const caPath = PREFIX ? path.join(PREFIX, "etc", "tls", "cert.pem") : "";
      if (caPath && !process.env.SSL_CERT_FILE && fs.existsSync(caPath)) {
        tunnelEnv = { ...tunnelEnv, SSL_CERT_FILE: caPath };
      }
    }
    if (PREFIX) applyCrossPkgToolEnv(tunnelEnv, PREFIX);
    const mergedEnv = { ...tunnelEnv, ...(turnCtx.effClientOptions?.env || {}), CCAPP_RUN: "1" };
    const shellEnv = buildHardenedGitEnv({ ...process.env, ...mergedEnv }, { trusted: false });
    const loaderBin = applyLoaderBinEnv(shellEnv);
    if (loaderBin) {
      mergedEnv.CCAPP_LOADER_BIN = shellEnv.CCAPP_LOADER_BIN;
      mergedEnv.CCAPP_SHELL = shellEnv.CCAPP_SHELL;
      mergedEnv.SHELL = shellEnv.SHELL;
      mergedEnv.PATH = shellEnv.PATH;
    }

    const configToml = buildSafeConfigToml({
      cwd,
      trusted: false,
      model: effectiveModel,
      modelProvider: turnCtx.effProviderConfig?.id || "",
      providerConfig: turnCtx.effProviderConfig || null,
      modelCatalogJson: turnCtx.catalogMeta?.catalogPath || "",
      projectDocMaxBytes: 0,
      mcpServers: {},
      shellEnv,
    });
    fs.writeFileSync(path.join(tmpCodexHome, "config.toml"), configToml, { mode: 0o600 });
    const rulesDir = path.join(tmpCodexHome, "rules");
    fs.mkdirSync(rulesDir, { recursive: true, mode: 0o700 });
    fs.writeFileSync(path.join(rulesDir, "android-safety.rules"), buildAndroidSafetyRules(), { mode: 0o600 });
    const sqliteHome = path.join(tmpCodexHome, "_sqlite");
    fs.mkdirSync(sqliteHome, { recursive: true, mode: 0o700 });

    releaseExtSqlite = DEFAULT_CODEX_POOL.trackExternalSqliteClient();
    client = createClientFn({
      cwd,
      codexHome: tmpCodexHome,
      codexSqliteHome: sqliteHome,
      canMutateSqliteHome: () => false,
      env: mergedEnv,
      trusted: false,
      runId: sessionId ? `autotitle:${sessionId}` : "",
      onNotification: (method, params = {}) => {
        if (method === "item/agentMessage/delta") {
          const d = typeof params?.delta === "string" ? params.delta : (typeof params?.text === "string" ? params.text : "");
          if (d && chunks.length < 65536) chunks += d;
        } else if (method === "item/completed" && params?.item?.type === "agentMessage") {
          const t = typeof params.item.text === "string" ? params.item.text : "";
          if (t) finalText = t;
        } else if (method === "thread/tokenUsage/updated") {
          const u = params?.tokenUsage?.last || params?.tokenUsage?.total || params?.usage || {};
          tin = Math.max(tin, Number(u.inputTokens ?? u.input_tokens ?? 0) || 0);
          tout = Math.max(tout, Number(u.outputTokens ?? u.output_tokens ?? 0) || 0);
          tcache = Math.max(tcache, Number(u.cachedInputTokens ?? u.cached_input_tokens ?? 0) || 0);
        } else if (method === "turn/completed") {
          finishTurn?.({ status: String(params?.turn?.status || params?.status || "completed"), error: params?.turn?.error || params?.error || null });
        }
      },
      onRequest: async () => ({ decision: "decline", action: "decline" }),
      onClose: (info) => { finishTurn?.({ status: "closed", error: info?.error || null }); },
    });
    const timeoutPromise = new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error("codex autotitle timeout")), Math.max(1000, Number(timeoutMs) || 90_000));
      timer.unref?.();
    });
    const run = async () => {
      if (typeof client.initialize === "function") await client.initialize();
      const started = await client.threadStart({ cwd, ephemeral: true, approvalPolicy: "untrusted", sandbox: "read-only", ...(effectiveModel ? { model: effectiveModel } : {}) });
      threadId = String(started?.thread?.id || started?.threadId || "");
      if (!threadId) throw new Error("codex threadStart returned no threadId");
      const fullPrompt = systemPrompt ? `${systemPrompt}\n\n${prompt}` : String(prompt || "");
      await client.turnStart({ threadId, input: [{ type: "text", text: fullPrompt }], ...(effectiveModel ? { model: effectiveModel } : {}) });
      const outcome = await donePromise;
      const text = (finalText || chunks).trim();
      if (text) return { text, tin, tout, tcache, rawConvId: threadId };
      return { error: String(outcome?.error?.message || outcome?.error || "no output").slice(0, 300), tin, tout, tcache, rawConvId: threadId };
    };
    return await Promise.race([run(), timeoutPromise]);
  } catch (err) {
    return { error: String(err?.message || err).slice(0, 300), tin, tout, tcache, ...(threadId ? { rawConvId: threadId } : {}) };
  } finally {
    if (timer) clearTimeout(timer);
    if (client && threadId && typeof client.threadArchive === "function") {
      try { await client.threadArchive({ threadId }, 3000); } catch { /* 清理临时起名线程失败忽略 */ }
    }
    try { client?.close?.({ immediate: true }); } catch { /* 关闭一次性标题进程失败忽略 */ }
    try { releaseExtSqlite?.(); } catch { /* 释放外部 SQLite 计数失败忽略 */ }
    if (tmpCodexHome) {
      try { fs.rmSync(tmpCodexHome, { recursive: true, force: true }); } catch { /* 清理临时标题目录失败忽略 */ }
    }
  }
}
