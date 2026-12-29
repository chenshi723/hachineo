// ─────────────────────────────────────────────────────────────────────
//  queue-idle.mjs —— 空闲压缩定时器调度（1h 热缓存、高上下文 54 分钟无新请求触发，L3 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { PROVIDER, providerById } from "./providers.mjs";
import { effectiveModel } from "./sessmodel.mjs";
import { findSessionFile } from "./sessions.mjs";
import { getEngineName, poolPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";

const IDLE_MS = Number(process.env.CCAPP_IDLE_MS) || 54 * 60 * 1000;
const IDLE_MIN_TOKENS = Number(process.env.CCAPP_IDLE_MIN) || 200000;

const runProvider = (sid) => providerById(effectiveModel(sid).provider) || PROVIDER;

function autoCompactOff() {
  if (/^(1|true)$/i.test(process.env.DISABLE_COMPACT || "") || /^(1|true)$/i.test(process.env.DISABLE_AUTO_COMPACT || "")) return true;
  if (!engineProfile(getEngineName()).hasLegacyClaudeSettingsAutoCompact) return false;
  try { return JSON.parse(fs.readFileSync(path.join(CFG.home, ".claude", "settings.json"), "utf8")).autoCompactEnabled === false; }
  catch { /* 缺失或损坏的旧配置按未关闭处理 */ return false; }
}

export function createIdleCompactor({ hasBusyLane, hasQueuedForSid, enqueueCompact }) {
  const IDLE = new Map();

  function idleDisarm(sid) {
    const x = IDLE.get(sid);
    if (x) { clearTimeout(x.timer); IDLE.delete(sid); }
  }

  function idleDisarmAll() {
    for (const sid of [...IDLE.keys()]) idleDisarm(sid);
  }

  function idleFire(sid) {
    const x = IDLE.get(sid);
    IDLE.delete(sid);
    const P = runProvider(sid);
    if (!x || SETTINGS.idleCompaction === false || !P.nativeModels) return;
    const why = (() => {
      if (hasBusyLane(sid) || poolPort().hasIdleBurst(sid)) return "正在跑";
      if (hasQueuedForSid(sid)) return "有排队的消息";
      try { if (fs.statSync(findSessionFile(sid).file).size !== x.size) return "会话有新内容"; } catch { return "会话文件不见了"; }
      return null;
    })();
    if (why) { log(`⏲ 空闲压缩跳过（${why}）：会话 ${sid.slice(0, 8)}`); return; }
    log(`⏲ 空闲压缩：会话 ${sid.slice(0, 8)} 闲置 ${Math.round((Date.now() - x.at) / 60000)} 分钟，上下文 ${x.ctx}`);
    enqueueCompact({ message: "/compact", sessionId: sid, auto: "idle", internal: true, preCompactCtx: x.ctx });
  }

  function idleArm(sid, flags) {
    idleDisarm(sid);
    const ctx = flags.mainCtx || 0;
    const P = runProvider(sid);
    if (SETTINGS.idleCompaction === false || !P.nativeModels || P.group === "codex" || P.protocol === "codex-relay") return;
    if (!flags.cache1h || flags.cache5m || ctx < IDLE_MIN_TOKENS || autoCompactOff()) return;
    let size = -1;
    try { size = fs.statSync(findSessionFile(sid).file).size; } catch { return; }
    const timer = setTimeout(() => idleFire(sid), IDLE_MS);
    timer.unref?.();
    IDLE.set(sid, { timer, ctx, at: Date.now(), size });
    log(`⏲ 空闲压缩已挂上：会话 ${sid.slice(0, 8)} 上下文 ${ctx}，${IDLE_MS / 60000} 分钟后没动静就压缩`);
  }

  return { idleArm, idleDisarm, idleDisarmAll };
}
