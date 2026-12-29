// ── Claude Code 真机验证记录：哪些版本在 HachiNeo 上验过、哪些有已知问题 ─────────────────────────
//
// 来源：仓库 claude-code/verified.json，维护者用 scripts/verify-claude.mjs 在真机上跑、scripts/claude-verified.mjs 签名发布
// （与应用内通知同一把钥匙、同一条路：直接从 GitHub raw 取）。这里只取 GitHub raw，只认签名对得上的。
// 用处：版本选单标「已验证」/ 有问题的原因（/api/claude/versions 带上）；验过签的那份存到
// home/.cache/cccodroid/claude-verified.json，Java 的自动更新读它——渠道走到有问题的版本时先不自动装。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, LIVE, log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { fetchBufCapped } from "./http.mjs";
import { PUBKEY, loadSigned, saveSigned } from "./notices.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";

const hasCcVerified = () => engineProfile(getEngineName()).hasCcVerified;

// CCAPP_CLAUDE_VERIFIED_URL：只用这一个地址（测试用）
const SOURCES = process.env.CCAPP_CLAUDE_VERIFIED_URL ? [process.env.CCAPP_CLAUDE_VERIFIED_URL]
  : ["https://raw.githubusercontent.com/chenshi723/hachineo/main/claude-code/verified.json"];
const EVERY = 3 * 3600e3;
export const VERIFIED_CACHE = path.join(CFG.home, ".cache", "cccodroid", "claude-verified.json");

let data = null, fetchedAt = 0, lastError = "", busy = null;
// 磁盘上那份连同签名一起存（VERIFIED_CACHE.sig），读回来再验一遍：同 uid 的程序能写这个文件，没签名的不认（审查 11-05 安全 1）
data = loadSigned(VERIFIED_CACHE);

async function fetchOne(url) {
  const get = async (u, max) => { const r = await fetch(u, { signal: AbortSignal.timeout(15000), headers: { "cache-control": "no-cache" } }); if (!r.ok) throw new Error(`HTTP ${r.status}`); return fetchBufCapped(r, max); };
  const body = await get(url, 2 << 20), sig = (await get(url + ".sig", 16 << 10)).toString("utf8").trim();
  if (!crypto.verify(null, body, PUBKEY, Buffer.from(sig, "base64"))) throw new Error("签名对不上");
  const j = JSON.parse(body.toString("utf8"));
  if (!j || typeof j.versions !== "object" || typeof j.bad !== "object") throw new Error("格式不对");
  return { j, body, sig };
}

export function autoUpdateOff() {
  if (SETTINGS.autoUpdate === false) return true;
  if (CFG.runtime) {
    try { return fs.statSync(path.join(CFG.runtime, ".upd-auto-off")).isFile(); } catch { /* 自动更新关闭标记文件不存在时按未关闭处理 */ }
  }
  return false;
}

export function refreshVerified(force = false) {
  if (!hasCcVerified() || autoUpdateOff()) return Promise.resolve();
  if (busy) return busy;
  if (!force && Date.now() - fetchedAt < EVERY) return Promise.resolve();
  busy = (async () => {
    const errs = [];
    for (const u of SOURCES) {
      try {
        const { j, body, sig } = await fetchOne(u);
        // GitHub raw 有几分钟缓存，两个来源可能一新一旧：只往新的换
        if (!data || !(String(j.updated || "") < String(data.updated || ""))) {
          data = j;
          saveSigned(VERIFIED_CACHE, body, sig);
        }
        fetchedAt = Date.now(); lastError = "";
        return;
      } catch (e) { errs.push(`${new URL(u).host}：${e.cause?.code || e.message}`); }
    }
    fetchedAt = Date.now() - EVERY + 600e3;     // 都失败：10 分钟后再试
    lastError = errs.join("；");
    log(`[claude-verified] 取不到：${lastError}`);
  })().finally(() => { busy = null; });
  return busy;
}

/** 给版本选单：{ verified: {版本: [{device, android, at, app}]}, bad: {版本: {text, fixed}} } —— 最多等 5 秒，取不到就用手上的 */
export async function verifiedInfo(lang = "zh") {
  if (!hasCcVerified()) return { verified: {}, bad: {}, verifiedError: "" };
  await Promise.race([refreshVerified().catch((e) => log(`[claude-verified] 刷新异常：${e?.message || e}`)), new Promise((r) => setTimeout(r, 5000))]);
  const verified = {}, bad = {};
  for (const [v, recs] of Object.entries(data?.versions || {})) if (Array.isArray(recs) && recs.length)
    verified[v] = recs.map((r) => ({ device: String(r.device || ""), android: String(r.android || ""), at: String(r.at || ""), app: String(r.app || ""), targetSdk: +r.targetSdk || 0 }));
  for (const [v, b] of Object.entries(data?.bad || {})) if (b) bad[v] = { text: String((lang === "zh" ? b.zh : b.en) || b.zh || b.en || ""), fixed: String(b.fixed || "") };
  return { verified, bad, verifiedError: lastError };
}

// 服务起来 15 秒后取一次（Java 的自动更新要用磁盘上那份），之后每 3 小时
let ccVerifiedBootTimer = null, ccVerifiedPollTimer = null, ccVerifiedStarted = false;
export function stopCcVerified() {
  if (ccVerifiedBootTimer) { clearTimeout(ccVerifiedBootTimer); ccVerifiedBootTimer = null; }
  if (ccVerifiedPollTimer) { clearInterval(ccVerifiedPollTimer); ccVerifiedPollTimer = null; }
  ccVerifiedStarted = false;
}
export function startCcVerified({ force = false } = {}) {
  if (!hasCcVerified() || ccVerifiedStarted || (!force && !LIVE)) return false;
  ccVerifiedStarted = true;
  ccVerifiedBootTimer = setTimeout(() => { ccVerifiedBootTimer = null; refreshVerified().catch((e) => log(`[claude-verified] 启动刷新异常：${e?.message || e}`)); }, 15000);
  ccVerifiedBootTimer.unref?.();
  ccVerifiedPollTimer = setInterval(() => refreshVerified().catch((e) => log(`[claude-verified] 定时刷新异常：${e?.message || e}`)), EVERY);
  ccVerifiedPollTimer.unref?.();
  return true;
}
onShutdown("版本验证刷新", stopCcVerified);
