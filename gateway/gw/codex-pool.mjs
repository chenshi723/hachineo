// ─────────────────────────────────────────────────────────────────────
//  codex-pool.mjs —— Codex 分片进程池（并发多槽位 + 稳定 SQLite + 竞态保护）（L1）
//
//  核心契约：
//    · 同工作区 & 同厂商支持多会话并发独立槽位（#slot:N），绝不报 CODEX_SHARD_BUSY、
//      绝不跨回合共享/践踏 STARTING 分片
//    · 运行时 CODEX_HOME 按槽位独占；CODEX_SQLITE_HOME 固定指向稳定共享路径（#47002）
//    · 每分片独占记录 activeSessionId / activeUnattended，sessionForPid 严格隔离不串用
//    · 热分片复用自动校验配置指纹（MCP / skills / env / provider / catalog），漂移即重建
//    · 驱逐（auth_switch / logout / evictAll）默认对忙碌分片优雅排空（evictOnRelease）
//    · 零顶层副作用：后台空闲扫描经幂等 startCodexPoolMaintenance / stopCodexPoolMaintenance
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, LIVE, log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { createCodexClient, isPidAlive } from "./codex-client.mjs";
import { attachShardGenerationLease, listActiveLeases, releaseGenerationLease, resolveCodexGeneration } from "./install-codex-seal.mjs";
import {
  computeShardConfigFingerprint, defaultCodexShardsBase, isOAuthShardInfo, prepareShardDirs,
  purgePeerShardLegacyState, readCatalogInfo, rescueOrphanShardMcpServersIfNeeded, shardDirsOf, shardKeyOf,
  stableCodexSqliteHome, syncGlobalMcpCredsToShard, syncShardAuthBack, syncWarmShardLinks, userCodexHomeDir,
} from "./codex-pool-dirs.mjs";
import {
  CODEX_SHARD_STATES, DEFAULT_IDLE_TTL_MS, DEFAULT_LOGIN_PIN_TTL_MS, DEFAULT_MAINTENANCE_MS,
  DEFAULT_MAX_BURST_POOL_SIZE, DEFAULT_MAX_POOL_SIZE, buildShardLaunchEnv, collectActiveOriginRuns,
  collectLiveAgentIds, collectPoolBg, collectSessionCloseTargets, createDirLeaseTracker,
  createShardEntry, findSessionForPid, isClientProcessAlive as isCodexClientAlive, isLogoutEvict,
  isLogoutReason, isPermDowngrade, isSameDirOrAlias, isShardPinned, killRunChildren,
  matchesAuthSelector, normSid, permRank, purgeShardAuthFile, resolveTrimMemoryLevel,
} from "./codex-pool-helpers.mjs";

export {
  CODEX_SHARD_STATES, DEFAULT_IDLE_TTL_MS, DEFAULT_LOGIN_PIN_TTL_MS, DEFAULT_MAINTENANCE_MS,
  DEFAULT_MAX_BURST_POOL_SIZE, DEFAULT_MAX_POOL_SIZE, defaultCodexShardsBase, isOAuthShardInfo,
  killRunChildren, rescueOrphanShardMcpServersIfNeeded, shardDirsOf, shardKeyOf,
  stableCodexSqliteHome, syncShardAuthBack,
};

/** 创建可独立实例化的 Codex 分片进程池（便于生产单例与单测/PBT 隔离验证） */
export function createCodexPool({
  maxPoolSize = DEFAULT_MAX_POOL_SIZE, maxBurstPoolSize = null, idleTtlMs = DEFAULT_IDLE_TTL_MS,
  shardsBaseDir = null, clientFactory = createCodexClient, nowFn = () => Date.now(),
} = {}) {
  const warmLimit = Math.max(1, Number(maxPoolSize) || DEFAULT_MAX_POOL_SIZE);
  const burstLimit = Math.max(warmLimit, Number(maxBurstPoolSize) > 0 ? Number(maxBurstPoolSize) : Math.max(DEFAULT_MAX_BURST_POOL_SIZE, warmLimit * 2));
  const shards = new Map(); // shardKey -> ShardEntry
  const sessions = new Map(); // sessionId -> SessionEntry
  const closingClients = new Set();
  const quarantinedDirs = new Set(); // 凭据撤权/同步失败的分片目录隔离集合
  const idleSettledListeners = new Set();
  const epochInvalidatedListeners = new Set();
  let epochSeq = 1, catalogStageEpoch = 0, maintTimer = null, defaultOAuthNotificationHandler = null, externalSqliteClients = 0;
  const isPinned = (s) => isShardPinned(s, nowFn());
  const isClientProcessAlive = (c) => isCodexClientAlive(c, isPidAlive);
  const { leases: liveDirLeases, acquire: acquireDirLease, release: releaseDirLease, finishStartup: finishDirStartup, isLeased: isDirLeased } = createDirLeaseTracker(isClientProcessAlive);

  const trackExternalSqliteClient = () => {
    externalSqliteClients += 1;
    let released = false;
    return () => { if (!released) { released = true; externalSqliteClients = Math.max(0, externalSqliteClients - 1); } };
  };

  const countOtherAliveShards = (excludeEntry) => {
    let n = externalSqliteClients;
    for (const c of [...closingClients]) {
      if (isClientProcessAlive(c)) n++;
      else closingClients.delete(c);
    }
    for (const s of shards.values()) {
      if (s === excludeEntry) continue;
      if (isClientProcessAlive(s.client)) n++;
    }
    return n;
  };

  const notifyEpochInvalidated = (shard, reason) => {
    for (const fn of epochInvalidatedListeners) {
      try { fn({ shardKey: shard.key, epoch: shard.epoch, reason }); } catch { /* 失效监听异常不阻断状态机收敛 */ }
    }
  };

  const invalidateEpoch = (reason = "invalidate") => {
    epochSeq += 1;
    notifyEpochInvalidated({ key: "", epoch: epochSeq }, reason);
    return epochSeq;
  };

  const getDaemonPids = () => {
    const out = new Set();
    for (const s of shards.values()) if (Number.isInteger(s.client?.pid) && s.client.pid > 1) out.add(s.client.pid);
    return out;
  };

  const closeShardEntry = (shard, { immediate = false, reason = "close" } = {}) => {
    if (!shard) return false;
    if (shard.state === CODEX_SHARD_STATES.CLOSING && !immediate) {
      if (shards.get(shard.key) === shard) shards.delete(shard.key);
      return true;
    }
    const wasStartingFailure = shard.state === CODEX_SHARD_STATES.STARTING && reason === "startup_failed";
    const logoutEvict = isLogoutEvict(shard, reason);
    shard.state = CODEX_SHARD_STATES.CLOSING;
    shard.forceCloseOnRelease = true; shard.evictOnRelease = true;
    shard.activeSessionId = ""; shard.activeUnattended = false;
    shard.pendingApprovalCount = 0; shard.activeLoginCount = 0; shard.loginPinnedUntil = 0;
    if (shards.get(shard.key) === shard) shards.delete(shard.key);
    if (!wasStartingFailure) { shard.epoch = ++epochSeq; notifyEpochInvalidated(shard, reason); }
    const closingClient = shard.client, shardCodexHome = shard.dirs?.codexHome || "", isOAuth = shard.isOAuthShard, lease = shard.dirLease, genLease = shard.genLease;
    if (closingClient) {
      closingClients.add(closingClient);
      try {
        closingClient.onExit?.(() => {
          closingClients.delete(closingClient);
          if (isLogoutEvict(shard)) purgeShardAuthFile(shard);
          else syncShardAuthBack(userCodexHomeDir(), shardCodexHome, isOAuth);
          releaseDirLease(lease); releaseGenerationLease(genLease);
        });
      } catch { /* 退出清理钩子失败可忽略 */ }
    }
    try { closingClient?.close({ immediate, graceMs: immediate ? 0 : 1500 }); } catch { /* 关闭底层客户端异常可忽略 */ }
    if (logoutEvict) purgeShardAuthFile(shard);
    if (!closingClient || !isClientProcessAlive(closingClient)) {
      closingClients.delete(closingClient);
      if (!logoutEvict) syncShardAuthBack(userCodexHomeDir(), shardCodexHome, isOAuth);
      releaseDirLease(lease); releaseGenerationLease(genLease);
    }
    shard.client = null;
    shard.loadedThreads?.clear();
    for (const [sid, sess] of [...sessions.entries()]) {
      if (sess.shardKey === shard.key && sess.shard === shard) sessions.delete(sid);
    }
    return true;
  };

  /** 温和驱逐：忙碌分片标记 evictOnRelease 排空，空闲分片立即关闭（immediate=true 才强杀） */
  const evictOrDrainShard = (shard, { immediate = false, reason = "evict" } = {}) => {
    if (!shard) return false;
    if (isLogoutReason(reason)) {
      shard.logoutEvicted = true; shard.evictReason = reason;
      shard.activeLoginCount = 0; shard.loginPinnedUntil = 0;
      purgeShardAuthFile(shard);
    }
    if (!immediate && isPinned(shard)) {
      shard.evictOnRelease = true; shard.evictReason = reason; shard.forceCloseOnRelease = true;
      return true;
    }
    return closeShardEntry(shard, { immediate, reason });
  };

  const pinRpc = (shard) => {
    if (!shard) return false;
    shard.inFlightRpcCount = Math.max(0, Number(shard.inFlightRpcCount) || 0) + 1;
    return true;
  };

  const unpinRpc = (shard) => {
    if (!shard) return false;
    shard.inFlightRpcCount = Math.max(0, (Number(shard.inFlightRpcCount) || 0) - 1);
    if (shard.inFlightRpcCount === 0 && !isPinned(shard) && shards.get(shard.key) === shard) {
      if (shard.forceCloseOnRelease || shard.evictOnRelease) {
        closeShardEntry(shard, { immediate: false, reason: shard.evictReason || "deferred_evict" });
      }
    }
    return true;
  };

  const pinLogin = (shard, ttlMs = DEFAULT_LOGIN_PIN_TTL_MS) => {
    if (!shard) return false;
    const ttl = Math.max(1000, Number(ttlMs) || DEFAULT_LOGIN_PIN_TTL_MS);
    shard.activeLoginCount = Math.max(0, Number(shard.activeLoginCount) || 0) + 1;
    shard.loginPinnedUntil = Math.max(Number(shard.loginPinnedUntil) || 0, nowFn() + ttl);
    return true;
  };

  const unpinLogin = (shard, { forceAll = false } = {}) => {
    if (!shard) return false;
    shard.activeLoginCount = forceAll ? 0 : Math.max(0, (Number(shard.activeLoginCount) || 0) - 1);
    if (shard.activeLoginCount === 0) shard.loginPinnedUntil = 0;
    if (shard.activeLoginCount === 0 && !isPinned(shard) && shards.get(shard.key) === shard) {
      if (shard.forceCloseOnRelease || shard.evictOnRelease) {
        closeShardEntry(shard, { immediate: false, reason: shard.evictReason || "deferred_evict" });
      }
    }
    return true;
  };

  const evictIdleLru = ({ keepWarm = warmLimit - 1, excludeKey = null, reason = "lru" } = {}) => {
    const evicted = [];
    const candidates = [...shards.values()]
      .filter((s) => s.key !== excludeKey && s.state === CODEX_SHARD_STATES.READY && !isPinned(s))
      .sort((a, b) => a.lastUsedAt - b.lastUsedAt);
    while (candidates.length > Math.max(0, keepWarm)) {
      const oldest = candidates.shift();
      if (!oldest) break;
      closeShardEntry(oldest, { immediate: false, reason });
      evicted.push(oldest.key);
    }
    return evicted;
  };

  const allocateFreeSlotInfo = (opts, baseDir, userHome = userCodexHomeDir()) => {
    for (let slotId = 0; slotId < burstLimit + 64; slotId++) {
      const candidate = shardKeyOf({ ...opts, slotId });
      const cur = shards.get(candidate.key);
      if (cur) {
        if (cur.state !== CODEX_SHARD_STATES.CLOSING) continue;
        shards.delete(candidate.key);
      }
      const candHome = path.resolve(shardDirsOf(candidate, baseDir).codexHome);
      if (!opts.codexHomeOverride && isDirLeased(candHome)) continue;
      if (!opts.codexHomeOverride && !opts.isPeer && !opts.isPeerChat && !opts.peerDomain && quarantinedDirs.has(candHome)) {
        const retry = syncGlobalMcpCredsToShard(userHome, candHome);
        if (retry.ok) quarantinedDirs.delete(candHome);
        else continue;
      }
      return candidate;
    }
    return null;
  };

  /** 获取或并发分配分片槽位（支持同工作区多会话并行 + 热分片配置漂移自动重建） */
  const acquireShard = async (opts = {}) => {
    const isPeerChat = Boolean(opts.isPeerChat), isPeer = Boolean(opts.isPeer || isPeerChat || opts.peerDomain);
    const baseInfo = shardKeyOf({ trustDomain: opts.trustDomain, providerKey: opts.providerKey, authIdentity: opts.authIdentity, unattended: opts.unattended, peerDomain: opts.peerDomain });
    const baseDir = shardsBaseDir || defaultCodexShardsBase();
    const userHome = userCodexHomeDir();
    if (!isPeer) rescueOrphanShardMcpServersIfNeeded(baseDir, userHome);
    const catalogInfo = readCatalogInfo(opts.modelCatalogJson, opts.modelCatalogRaw);
    const effectiveCatalogHash = String(opts.modelCatalogHash || catalogInfo.hash || "");
    const { fingerprint: desiredFp, disabledSkills, disabledSkillPaths } = computeShardConfigFingerprint({ ...opts, isPeer, isPeerChat }, { userHome, catalogHash: effectiveCatalogHash });
    const reqSessionId = normSid(opts.sessionId);
    const reqUnattended = Boolean(opts.unattended);
    const genSnap = opts.generationId ? { generationId: String(opts.generationId) } : (opts.clientOptions?.spawnSpec ? null : resolveCodexGeneration({ home: opts.leaseHome || CFG.home }));
    const reqGenId = genSnap && genSnap.generationId && genSnap.generationId !== "legacy" ? String(genSnap.generationId) : "";

    // 1. 清理该分组下已 CLOSING 的过期条目，并在空闲 READY 分片中择优复用（或淘汰配置漂移的空闲旧分片）
    const matching = [...shards.values()].filter((s) => s.baseKey === baseInfo.baseKey);
    for (const s of matching) {
      if (s.state === CODEX_SHARD_STATES.CLOSING) {
        if (shards.get(s.key) === s) shards.delete(s.key);
      }
    }
    const idleMatching = matching
      .filter((s) => shards.get(s.key) === s && s.state === CODEX_SHARD_STATES.READY && !isPinned(s) && !s.evictOnRelease && !s.forceCloseOnRelease)
      .sort((a, b) => b.lastUsedAt - a.lastUsedAt);

    for (const s of idleMatching) {
      const alive = Boolean(s.client && s.client.isAlive());
      const reqPerm = opts.permMode ? String(opts.permMode) : "";
      const permDowngraded = Boolean(reqPerm && isPermDowngrade(s.permMode || "default", reqPerm));
      const genChanged = Boolean(reqGenId && s.generationId && s.generationId !== reqGenId);
      if (alive && !genChanged && s.configFingerprint === desiredFp && !permDowngraded) {
        const warmSync = isPeer ? purgePeerShardLegacyState(s.dirs.codexHome, userHome) : syncWarmShardLinks(userHome, s.dirs.codexHome, disabledSkills, disabledSkillPaths);
        if (warmSync && warmSync.ok === false) {
          if (!opts.codexHomeOverride) quarantinedDirs.add(path.resolve(s.dirs.codexHome));
          closeShardEntry(s, { immediate: true, reason: "mcp_creds_revoke_failed" });
          if (warmSync.reason === "src_unreadable") {
            throw Object.assign(
              new Error(`CODEX_MCP_CREDS_SYNC_FAILED: ${warmSync.reason}`),
              { code: "CODEX_MCP_CREDS_SYNC_FAILED", status: warmSync.status || "unreadable", reason: warmSync.reason },
            );
          }
          continue;
        }
        if (reqPerm) s.permMode = reqPerm;
        s.state = CODEX_SHARD_STATES.BUSY;
        s.activeTurnCount = 1;
        s.activeSessionId = reqUnattended ? "" : reqSessionId;
        s.activeUnattended = reqUnattended;
        s.lastUsedAt = nowFn();
        return s;
      }
      const reason = !alive ? "dead_on_acquire" : (genChanged ? "generation_changed" : (permDowngraded ? "perm_downgrade" : (s.catalogHash !== effectiveCatalogHash ? "catalog_reload" : "config_changed")));
      closeShardEntry(s, { immediate: !alive, reason });
    }

    // 2. 所有同组匹配分片均为 BUSY / STARTING（或无空闲分片）：绝不共享 STARTING、绝不抛 CODEX_SHARD_BUSY，分配独立槽位
    if (shards.size >= warmLimit) evictIdleLru({ keepWarm: Math.max(0, warmLimit - 1), reason: "capacity" });
    if (shards.size >= burstLimit) {
      throw Object.assign(new Error(`Codex shard pool limit reached (${shards.size}/${burstLimit})`), { code: "CODEX_POOL_LIMIT", maxPoolSize: warmLimit, maxBurstPoolSize: burstLimit, activeShards: shards.size });
    }
    const slotInfo = allocateFreeSlotInfo(opts, baseDir, userHome);
    if (!slotInfo) {
      throw Object.assign(new Error(`Unable to allocate codex shard slot for ${baseInfo.baseKey}`), { code: "CODEX_POOL_LIMIT", maxPoolSize: warmLimit, maxBurstPoolSize: burstLimit, activeShards: shards.size });
    }

    const dirs = shardDirsOf(slotInfo, baseDir);
    if (opts.codexHomeOverride) dirs.codexHome = path.resolve(opts.codexHomeOverride);
    const isOAuth = opts.isOAuthShard === true || (opts.isOAuthShard !== false && isOAuthShardInfo(slotInfo));
    const entry = createShardEntry({
      slotInfo, dirs, isOAuth, epoch: epochSeq, desiredFp, effectiveCatalogHash,
      catalogSlugs: catalogInfo.slugs, reqSessionId, reqUnattended, opts, now: nowFn(),
    });
    entry.modelAutoCompactTokenLimit = Number(opts.modelAutoCompactTokenLimit) > 0 ? Math.floor(Number(opts.modelAutoCompactTokenLimit)) : 0;
    entry.modelContextWindow = Number(opts.modelContextWindow) > 0 ? Math.floor(Number(opts.modelContextWindow)) : 0;
    if (opts.rawAutoCompactWindow !== undefined) entry.rawAutoCompactWindow = Math.max(0, Math.floor(Number(opts.rawAutoCompactWindow) || 0));
    if (opts.providerWindowSig !== undefined) entry.providerWindowSig = String(opts.providerWindowSig || "");
    if (!opts.codexHomeOverride) entry.dirLease = acquireDirLease(dirs.codexHome, entry, { startupActive: true });
    // 同步占位：同 tick 并发到达的第二路立即看到此 slot 已被占并拿到独立 #slot:1
    shards.set(slotInfo.key, entry);

    const isStillOwned = () => shards.get(slotInfo.key) === entry && entry.state === CODEX_SHARD_STATES.STARTING && !entry.forceCloseOnRelease && !entry.evictOnRelease;
    const makeEvictedError = () => Object.assign(new Error("Codex shard evicted during startup"), { code: "CODEX_SHARD_EVICTED" });

    entry.startingPromise = (async () => {
      try {
        if (!isStillOwned()) throw makeEvictedError();
        const useNetTunnel = clientFactory === createCodexClient && !opts.clientOptions?.spawnSpec && opts.skipNetTunnel !== true;
        const { mergedEnv, shellEnv } = await buildShardLaunchEnv({ useNetTunnel, opts });
        if (!isStillOwned()) throw makeEvictedError();
        try {
          const prep = prepareShardDirs(dirs, slotInfo, baseDir, { ...opts, modelCatalogRaw: catalogInfo.raw || "", shellEnv, isOAuthShard: isOAuth, isPeer, isPeerChat });
          entry.mcpServers = isPeer ? null : (prep?.mergedMcp || opts.mcpServers || null);
        } catch (prepErr) {
          if (prepErr?.code === "CODEX_MCP_CREDS_SYNC_FAILED" && prepErr?.reason !== "src_unreadable" && !opts.codexHomeOverride) {
            quarantinedDirs.add(path.resolve(dirs.codexHome));
          }
          throw prepErr;
        }
        if (!isStillOwned()) throw makeEvictedError();
        const poolOnClose = () => {
          if (shards.get(slotInfo.key) === entry) closeShardEntry(entry, { immediate: true, reason: "process_exit" });
        };
        entry.poolOnClose = poolOnClose;
        const initNotif = opts.onNotification || opts.clientOptions?.onNotification || (isOAuth ? defaultOAuthNotificationHandler : null);
        if (isOAuth && initNotif) entry.authListenerAttached = true;
        const client = clientFactory({
          ...opts.clientOptions, env: mergedEnv, cwd: opts.cwd || CFG.workspace,
          codexHome: dirs.codexHome, codexSqliteHome: dirs.codexSqliteHome,
          trusted: Boolean(opts.trusted), runId: opts.runId || "",
          canMutateSqliteHome: () => countOtherAliveShards(entry) === 0,
          onNotification: initNotif, onExit: poolOnClose, onClose: poolOnClose,
        });
        entry.client = client;
        entry.generationId = reqGenId;
        if (reqGenId && !opts.clientOptions?.spawnSpec) entry.genLease = attachShardGenerationLease({ home: opts.leaseHome || CFG.home, generationId: reqGenId, client });
        if (entry.dirLease) entry.dirLease.client = client;
        if (opts.skipInitialize !== true) await client.initialize(opts.capabilitiesOverride || {});
        if (!isStillOwned()) {
          if (shards.get(slotInfo.key) === entry) {
            closeShardEntry(entry, { immediate: true, reason: entry.evictReason || "evicted_during_startup" });
          } else {
            closingClients.add(client);
            try { client.onExit?.(() => { closingClients.delete(client); releaseDirLease(entry.dirLease); releaseGenerationLease(entry.genLease); }); } catch { /* 忽略退出监听异常 */ }
            try { client.close({ immediate: true }); } catch { /* 竞态驱逐后关闭客户端失败忽略 */ }
            if (!isClientProcessAlive(client)) { closingClients.delete(client); releaseDirLease(entry.dirLease); releaseGenerationLease(entry.genLease); }
          }
          throw makeEvictedError();
        }
        entry.state = CODEX_SHARD_STATES.BUSY; entry.activeTurnCount = 1; entry.lastUsedAt = nowFn(); entry.startingPromise = null;
        return entry;
      } catch (err) {
        entry.startingPromise = null;
        if (shards.get(slotInfo.key) === entry) closeShardEntry(entry, { immediate: true, reason: "startup_failed" });
        else if (entry.client && isClientProcessAlive(entry.client)) {
          const c = entry.client;
          closingClients.add(c);
          try { c.onExit?.(() => { closingClients.delete(c); releaseDirLease(entry.dirLease); releaseGenerationLease(entry.genLease); }); } catch { /* 忽略退出监听异常 */ }
          try { c.close({ immediate: true }); } catch { /* 忽略关闭异常 */ }
        }
        throw err;
      } finally {
        finishDirStartup(entry.dirLease, { shouldRelease: shards.get(slotInfo.key) !== entry || entry.state === CODEX_SHARD_STATES.CLOSING });
      }
    })();

    return entry.startingPromise;
  };

  const releaseShard = (entry, { forceClose = false } = {}) => {
    if (!entry) return false;
    // 先校验当前池槽位归属，禁止旧代已驱逐 entry 反向清理新代分片目录或状态
    if (shards.get(entry.key) !== entry || entry.state === CODEX_SHARD_STATES.CLOSING) {
      entry.activeTurnCount = Math.max(0, entry.activeTurnCount - 1);
      return false;
    }
    if (!forceClose && entry.activeTurnCount <= 0 && entry.state !== CODEX_SHARD_STATES.BUSY) return true;
    const logoutEvict = isLogoutEvict(entry);
    entry.activeTurnCount = Math.max(0, entry.activeTurnCount - 1);
    if (entry.activeTurnCount === 0) {
      entry.activeSessionId = ""; entry.activeUnattended = false;
      if (entry.state === CODEX_SHARD_STATES.BUSY) entry.state = CODEX_SHARD_STATES.READY;
      try {
        const oauthNotif = entry.isOAuthShard ? (entry.defaultOnNotification || defaultOAuthNotificationHandler || null) : null;
        if (oauthNotif) entry.authListenerAttached = true;
        entry.client?.setHandlers?.({
          onRequest: null,
          ...(oauthNotif ? { onNotification: oauthNotif } : (!entry.authListenerAttached ? { onNotification: null } : {})),
          ...(entry.poolOnClose ? { onClose: entry.poolOnClose } : {}),
        });
      } catch { /* 恢复分片池默认监听失败忽略 */ }
    }
    entry.lastUsedAt = nowFn();
    if (logoutEvict) purgeShardAuthFile(entry);
    else if (entry.activeTurnCount === 0) syncShardAuthBack(userCodexHomeDir(), entry.dirs?.codexHome || "", entry.isOAuthShard);
    const pinned = isPinned(entry), alive = Boolean(entry.client && entry.client.isAlive());
    const overWarm = entry.activeTurnCount === 0 && !pinned && shards.size > warmLimit;
    if (forceClose || !alive || (!pinned && (entry.forceCloseOnRelease || entry.evictOnRelease || overWarm))) {
      const reason = forceClose ? "force_release" : (!alive ? "dead_on_release" : (entry.evictOnRelease ? (entry.evictReason || "deferred_evict") : "burst_release"));
      closeShardEntry(entry, { immediate: false, reason });
      return false;
    }
    return true;
  };

  const pruneStaleCatalogStage = ({ maxAgeMs = 60_000 } = {}) => {
    const stageRoot = path.join(shardsBaseDir || defaultCodexShardsBase(), "_catalog-stage");
    const keepPrefix = `e${catalogStageEpoch}-`;
    const now = nowFn();
    let ents = [];
    try { ents = fs.readdirSync(stageRoot, { withFileTypes: true }); } catch { /* 暂存目录尚不存在 */ return; }
    for (const e of ents) {
      if (e.name.startsWith(keepPrefix)) continue;
      const full = path.join(stageRoot, e.name);
      try {
        if (maxAgeMs > 0 && now - fs.lstatSync(full).mtimeMs < maxAgeMs) continue;
        fs.rmSync(full, { recursive: true, force: true });
      } catch { /* 清理过期暂存项失败忽略 */ }
    }
  };
  const invalidateCatalogStage = () => { catalogStageEpoch += 1; pruneStaleCatalogStage({ maxAgeMs: 60_000 }); };

  const evictByAuthIdentity = (selector, { immediate = false, reason = "auth_switch" } = {}) => {
    const evicted = [];
    for (const s of [...shards.values()]) if (matchesAuthSelector(s, selector)) { evictOrDrainShard(s, { immediate, reason }); evicted.push(s.key); }
    if (/(?:config|compact|provider_save|provider_clear|provider_update|model)/.test(String(reason || ""))) invalidateCatalogStage();
    return evicted;
  };

  /** 温和驱逐全部分片（忙碌分片排空后自动退出；仅 immediate=true 时强杀） */
  const evictAll = ({ immediate = false, reason = "evict_all" } = {}) => {
    const evicted = [];
    for (const s of [...shards.values()]) { evictOrDrainShard(s, { immediate, reason }); evicted.push(s.key); }
    if (/(?:config|compact|provider|model)/.test(String(reason || ""))) invalidateCatalogStage();
    return evicted;
  };

  /** Android onTrimMemory(level) 分级驱逐（区分 UI_HIDDEN=20 与真内存告急，保护 BUSY / pendingApproval / 登录钉住分片） */
  const onTrimMemory = (level) => {
    const lv = resolveTrimMemoryLevel(level);
    if (lv >= 80) {
      for (const s of shards.values()) {
        if (s.state === CODEX_SHARD_STATES.READY && s.activeTurnCount === 0) {
          s.activeLoginCount = 0;
          s.loginPinnedUntil = 0;
        }
      }
    }
    if (lv === 20) return evictIdleLru({ keepWarm: 1, reason: "trim_memory_ui_hidden" });
    if (lv >= 40 || lv === 15) return evictIdleLru({ keepWarm: 0, reason: `trim_memory_${lv}` });
    if (lv >= 5) return evictIdleLru({ keepWarm: 1, reason: `trim_memory_${lv}` });
    return [];
  };

  /** 空闲超时回收（绝不误驱逐 BUSY/受保护分片，并顺带清理已死进程遗留代租约） */
  const sweepIdleShards = (ttlMs = idleTtlMs) => {
    try { listActiveLeases({ home: CFG.home }); } catch { /* 清理过期租约异常忽略 */ }
    const now = nowFn();
    const evicted = [];
    for (const s of [...shards.values()]) {
      if (s.state === CODEX_SHARD_STATES.READY && !isPinned(s) && now - s.lastUsedAt >= ttlMs) {
        closeShardEntry(s, { immediate: false, reason: "idle_ttl" });
        evicted.push(s.key);
      } else if (s.client && !s.client.isAlive() && s.state !== CODEX_SHARD_STATES.CLOSING) {
        closeShardEntry(s, { immediate: true, reason: "liveness_sweep" });
        evicted.push(s.key);
      }
    }
    return evicted;
  };

  const closeAll = ({ immediate = true } = {}) => {
    for (const s of [...shards.values()]) closeShardEntry(s, { immediate, reason: "shutdown" });
    sessions.clear();
  };

  const startMaintenance = ({ intervalMs = DEFAULT_MAINTENANCE_MS, ttlMs = idleTtlMs, force = false } = {}) => {
    if (maintTimer || (!force && !LIVE)) return false;
    try { rescueOrphanShardMcpServersIfNeeded(shardsBaseDir || defaultCodexShardsBase(), userCodexHomeDir()); }
    catch (err) { log(`[codex-pool] 旧分片 MCP 找回异常: ${err?.message || err}`); }
    maintTimer = setInterval(() => {
      try { sweepIdleShards(ttlMs); } catch (err) { log(`[codex-pool] 空闲巡检异常: ${err?.message || err}`); }
    }, Math.max(1000, Number(intervalMs) || DEFAULT_MAINTENANCE_MS));
    maintTimer.unref?.();
    return true;
  };

  const stopMaintenance = () => {
    if (!maintTimer) return false;
    clearInterval(maintTimer);
    maintTimer = null;
    return true;
  };

  const bindSession = (sessionId, meta) => {
    const sid = normSid(sessionId);
    if (!sid) return;
    const rec = { sessionId: sid, bgTasks: new Map(), agents: new Map(), idleBurstActive: false, idleRun: null, permMode: "default", ...meta };
    sessions.set(sid, rec);
    const shard = rec.shard;
    if (shard && shard.activeTurnCount > 0) {
      if (rec.unattended === true || shard.activeUnattended || shard.unattended) { shard.activeUnattended = true; shard.activeSessionId = ""; }
      else shard.activeSessionId = sid;
    }
  };

  const closeSession = (sessionId, { immediate = false } = {}) => {
    const { found, targets } = collectSessionCloseTargets(sessions, shards, normSid(sessionId));
    if (!found) return false;
    for (const shard of targets) evictOrDrainShard(shard, { immediate, reason: "close_session" });
    return true;
  };

  const evictSessionForLogout = (sessionId, { immediate = false } = {}) => {
    const sid = normSid(sessionId), sess = sessions.get(sid);
    if (!sess) return null;
    sessions.delete(sid);
    const shard = sess.shard || null;
    if (shard) evictOrDrainShard(shard, { immediate, reason: "logout" });
    return { entry: sess, finalize: (forceImm = false) => { if (shard) evictOrDrainShard(shard, { immediate: forceImm, reason: "logout_finalize" }); } };
  };

  const setPermMode = (mode, { clampOnly = false } = {}) => {
    if (!mode) return 0;
    const permissive = (m) => permRank(m) >= 2;
    let count = 0;
    for (const s of [...shards.values()]) {
      if (clampOnly && !permissive(s.permMode)) continue;
      const prev = s.permMode, next = clampOnly ? "default" : mode;
      s.permMode = next;
      s.loadedThreads?.clear();
      if (clampOnly || isPermDowngrade(prev, next)) evictOrDrainShard(s, { immediate: false, reason: "perm_downgrade" });
      count++;
    }
    for (const sess of sessions.values()) { if (!clampOnly || permissive(sess.permMode)) sess.permMode = clampOnly ? "default" : mode; }
    return count;
  };

  const applySafeMode = (enabled = true) => (enabled ? setPermMode("default", { clampOnly: true }) : 0);

  /** 严格按活跃独占分片解析特权见证 sessionId（严禁扫描 sessions 串会话，无人值守恒返 null） */
  const sessionForPid = (anc, top) => findSessionForPid(shards, anc, top, isPidAlive);

  return {
    shards, sessions, acquireShard, releaseShard, closeShardEntry, evictByAuthIdentity, evictAll,
    getEpoch: () => epochSeq, getCatalogStageEpoch: () => catalogStageEpoch, invalidateEpoch, isPinned, pinRpc, unpinRpc, pinLogin, unpinLogin,
    countOtherAliveShards, trackExternalSqliteClient, isDirLeased, liveDirLeases, quarantinedDirs,
    shardsBaseDir: shardsBaseDir || defaultCodexShardsBase(),
    setDefaultAuthNotificationHandler: (fn) => { defaultOAuthNotificationHandler = typeof fn === "function" ? fn : null; },
    shardDirsFor: (o = {}) => shardDirsOf(shardKeyOf(o), shardsBaseDir || defaultCodexShardsBase()),
    onTrimMemory, sweepIdleShards, closeAll, startMaintenance, stopMaintenance, bindSession,
    closeSession, evictSessionForLogout, setPermMode, applySafeMode, getDaemonPids,
    killRunChildren: (runId, opts = {}) => killRunChildren(runId, { ...opts, daemonPids: getDaemonPids() }),
    onIdleSettled(fn) { if (typeof fn === "function") idleSettledListeners.add(fn); },
    notifyIdleSettled(sid) { for (const fn of idleSettledListeners) { try { fn(sid); } catch { /* 回调异常忽略 */ } } },
    onEpochInvalidated(fn) { if (typeof fn === "function") epochInvalidatedListeners.add(fn); },
    hasIdleBurst: (sid) => Boolean(sid && sessions.get(String(sid))?.idleBurstActive),
    getIdleRuns: () => [...sessions.values()].map((s) => s.idleRun).filter(Boolean),
    getPoolBg: (sid) => collectPoolBg(sessions, sid),
    getLiveAgentIds: (sid) => collectLiveAgentIds(sessions, sid),
    getLiveAgentRecords: (sid) => [...(sessions.get(String(sid || ""))?.agents?.values() || [])],
    sessionForPid,
    activeOriginRuns: () => collectActiveOriginRuns(sessions),
  };
}

// ── 全局默认单例导出（与 engine-port.mjs pool 组契约对齐） ───────────
export const DEFAULT_CODEX_POOL = createCodexPool();
export const CODEX_POOL = DEFAULT_CODEX_POOL.sessions;

export const acquireCodexShard = (...a) => DEFAULT_CODEX_POOL.acquireShard(...a);
export const releaseCodexShard = (...a) => DEFAULT_CODEX_POOL.releaseShard(...a);
export const evictCodexShardsByAuth = (...a) => DEFAULT_CODEX_POOL.evictByAuthIdentity(...a);
export const evictAllCodexShards = (...a) => DEFAULT_CODEX_POOL.evictAll(...a);
export const onCodexTrimMemory = (...a) => DEFAULT_CODEX_POOL.onTrimMemory(...a);
export const sweepCodexIdleShards = (...a) => DEFAULT_CODEX_POOL.sweepIdleShards(...a);
export const closeAllCodexShards = (...a) => DEFAULT_CODEX_POOL.closeAll(...a);
export const startCodexPoolMaintenance = (...a) => DEFAULT_CODEX_POOL.startMaintenance(...a);
export const stopCodexPoolMaintenance = (...a) => DEFAULT_CODEX_POOL.stopMaintenance(...a);
export const closeCodexSession = (...a) => DEFAULT_CODEX_POOL.closeSession(...a);
export const hasCodexIdleBurst = (...a) => DEFAULT_CODEX_POOL.hasIdleBurst(...a);
export const getCodexIdleRuns = (...a) => DEFAULT_CODEX_POOL.getIdleRuns(...a);
export const getCodexPoolBg = (...a) => DEFAULT_CODEX_POOL.getPoolBg(...a);
export const onCodexIdleSettled = (...a) => DEFAULT_CODEX_POOL.onIdleSettled(...a);
export const setCodexPoolPermMode = (...a) => DEFAULT_CODEX_POOL.setPermMode(...a);
export const applyCodexPoolSafeMode = (...a) => DEFAULT_CODEX_POOL.applySafeMode(...a);
export const getLiveCodexAgentIds = (...a) => DEFAULT_CODEX_POOL.getLiveAgentIds(...a);
export const getLiveCodexAgentRecords = (...a) => DEFAULT_CODEX_POOL.getLiveAgentRecords(...a);
export const evictCodexSessionForLogout = (...a) => DEFAULT_CODEX_POOL.evictSessionForLogout(...a);
export const codexPoolSessionForPid = (...a) => DEFAULT_CODEX_POOL.sessionForPid(...a);
export const codexActiveOriginRuns = (...a) => DEFAULT_CODEX_POOL.activeOriginRuns(...a);
export const setCodexDefaultAuthNotificationHandler = (fn) => DEFAULT_CODEX_POOL.setDefaultAuthNotificationHandler(fn);

onShutdown("Codex 分片进程池", () => { stopCodexPoolMaintenance(); closeAllCodexShards({ immediate: true }); });
