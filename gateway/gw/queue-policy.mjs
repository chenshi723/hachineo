// ─────────────────────────────────────────────────────────────────────
//  queue-policy.mjs —— 队列权限模式切换、安全模式/无守卫联动与状态快照构造（L2 层）
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import { SETTINGS, setPermissionModeSetting } from "./settings-store.mjs";
import { PERM_MODES, PROVIDER } from "./providers.mjs";
import { noGuardBypass, onNoGuardChange, onSafeModeChange, safeModePerm } from "./claude.mjs";
import { LAST_SESSION, RUNS, latestRun, maxParallel, runList } from "./runs.mjs";
import { BOOT, publish } from "./bus.mjs";
import { isPermDowngrade, permView, revokeRunApprovals } from "./run-permissions.mjs";
import { tamperPending } from "./tamper.mjs";
import { poolPort } from "./engine-port.mjs";

export const runInfo = (r) => r && {
  id: r.id, cid: r.cid, text: typeof r.text === "string" ? r.text.slice(0, 2000) : "", sessionId: r.sessionId, cwd: r.cwd || "", follow: r.follow, startedAt: r.startedAt,
  perms: r.perms ? [...r.perms.values()].map(permView) : [],
  idle: !!r.idle, sealed: !!r.idle && !r.inputOpen && !r.ended, bg: r.bgTasks || 0, bgList: r.bgList || [], auto: r.auto || null, permMode: r.permMode || null,
  ...(r.lastEvAt ? { lastEvAt: r.lastEvAt } : {}),
};

export function hasActiveAcpWork() {
  if (poolPort().getIdleRuns().length > 0) return true;
  for (const list of Object.values(poolPort().getPoolBg() || {})) {
    if (Array.isArray(list) && list.some((x) => x && x.type !== "daemon" && !(x.type === "monitor" && !x.oneShot))) return true;
  }
  return false;
}

export function buildQueueStatusSnapshot(queue) {
  let queued = 0, held = 0;
  for (const q of queue) if (q.held) held++; else queued++;
  return { busy: RUNS.size > 0 || hasActiveAcpWork(), queued, held };
}

export function buildQueueSnapshot({ queue, interrupted, recoverWarns }) {
  const runs = [...runList().map(runInfo), ...poolPort().getIdleRuns()];
  return {
    bootId: BOOT,
    engineEpoch: poolPort().getEngineEpoch?.() || 1,
    run: runInfo(latestRun()),
    runs,
    maxParallel: maxParallel(),
    tamper: tamperPending(),
    queue: queue.map((q) => ({
      id: q.id, cid: q.cid, text: q.message.slice(0, 500), sessionId: q.sessionId, follow: q.follow, at: q.at, held: !!q.held, intr: !!q.intr,
      ...(q.held && q.storageHold ? { storageHold: true } : {}),
    })),
    provider: PROVIDER.id,
    model: SETTINGS.model || PROVIDER.defaultModel || null,
    permMode: safeModePerm(SETTINGS.permissionMode),
    noGuard: noGuardBypass(),
    lastSessionId: LAST_SESSION ? LAST_SESSION.id : null,
    interrupted,
    recoverWarns,
    acpBg: poolPort().getPoolBg(),
  };
}

export function wireQueuePolicyHooks(publishState) {
  onSafeModeChange((on) => {
    const eff = safeModePerm(SETTINGS.permissionMode);
    if (on) {
      for (const r of RUNS.values()) {
        revokeRunApprovals(r);
        const cur = r.permMode || SETTINGS.permissionMode || "default", clamped = safeModePerm(cur);
        if (r.setMode && (clamped !== cur || cur === "bypassPermissions" || cur === "auto" || cur === "acceptEdits")) {
          r.setMode(clamped);
          for (const e of r.log || []) if (e.type === "init") e.permissionMode = clamped;
        }
      }
      poolPort().setPoolPermMode("default", { clampOnly: true });
    }
    publish({ type: "perm_mode", mode: eff });
    publishState();
  });
  onNoGuardChange((on) => {
    if (!on) for (const r of RUNS.values()) { r._policyEpoch = (r._policyEpoch || 0) + 1; revokeRunApprovals(r); }
    publishState();
  });
}

export function applyPermMode(mode, { persist = true, publishState } = {}) {
  if (!PERM_MODES.includes(mode)) return false;
  const wr = setPermissionModeSetting(mode, { persist });
  if (!wr.ok) return false;
  if (wr.changed) log(`权限模式 ${wr.prev} → ${mode}`);
  const saved = wr.saved;
  const eff = safeModePerm(mode);
  const isPermissive = (m) => m === "bypassPermissions" || m === "acceptEdits" || m === "auto";
  for (const r of RUNS.values()) {
    const prevMode = r.permMode || "default";
    if (isPermDowngrade(prevMode, eff)) revokeRunApprovals(r);
    if (!r.setMode) continue;
    const isRestricted = !!(r.peer || r.unattended || (r.auto && r.auto !== "bg"));
    if (isRestricted) {
      if (!isPermissive(eff) && isPermissive(prevMode)) {
        r.setMode(eff);
        for (const e of r.log || []) if (e.type === "init") e.permissionMode = eff;
      }
      continue;
    }
    r.setMode(eff);
    for (const e of r.log || []) if (e.type === "init") e.permissionMode = eff;
  }
  poolPort().setPoolPermMode(eff);
  publish({ type: "perm_mode", mode: eff });
  publishState();
  return { mode: eff, saved };
}
