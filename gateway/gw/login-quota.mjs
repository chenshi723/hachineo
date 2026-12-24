import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, log } from "./config.mjs";
import { isLoginMode } from "./models.mjs";
import { poolPort } from "./engine-port.mjs";
import { claudeBlocked } from "./claude.mjs";
import { RUNS } from "./runs.mjs";
import { PROVIDER, providerById } from "./providers.mjs";
import { publish } from "./bus.mjs";
import { writeAtomic } from "./statefile.mjs";
import {
  isAccountIneligibleText,
  isVerificationRequiredText,
  parseAgyQuotaJsonWithEmail,
} from "./login-parse.mjs";

export const AGY_QUOTA_TTL_MS = 60e3;
export const AGY_QUOTA_ACTIVE_THROTTLE_MS = 150e3;

function readQuotaDisk(quotaFile) {
  try {
    const j = JSON.parse(fs.readFileSync(quotaFile, "utf8"));
    return j && typeof j === "object" && (j.fiveHour || j.sevenDay || (Array.isArray(j.groups) && j.groups.length)) ? j : null;
  } catch (err) {
    if (err?.code !== "ENOENT") log(`[quota] 读取额度缓存失败（${err?.code || err?.message}）`);
    return null;
  }
}

function hasActiveLoginRun() {
  for (const r of RUNS.values()) {
    if (!r?.ended && isLoginMode(providerById(r.provider) || undefined)) return true;
  }
  for (const e of poolPort().getPool().values()) {
    if (!e) continue;
    const isLoginEntry = e.providerLogin || (e.providerId && isLoginMode(providerById(e.providerId) || undefined));
    if (!isLoginEntry) continue;
    if (e.busy || e.idleBurstActive || e.idleRun || e.bgTasks?.size > 0) return true;
    for (const rec of e.acpAgents?.values() || []) {
      if (rec && rec.status === "running") return true;
    }
  }
  return false;
}

/**
 * Antigravity 订阅额度查询、缓存、防抖与活跃期 150s 节流控制器。
 * 严格单向依赖，不引用 login.mjs 或 agy-usage.mjs（保持 R-61 双图边切口）。
 */
export function createAgyQuotaController({ agyBin, authEnv, getAuthEmail, onVerificationRequired }) {
  const QUOTA_FILE = path.join(CFG.home, ".cache", "hachineo-quota.json");
  let AGY_QUOTA = readQuotaDisk(QUOTA_FILE);
  let AGY_QUOTA_INFLIGHT = null;
  let AGY_QUOTA_DEBOUNCE = null;
  let AGY_QUOTA_BOOT_T = null;
  let AGY_QUOTA_LAST_TRIGGER_AT = 0;
  let AGY_QUOTA_GEN = 0;
  let AGY_QUOTA_INELIGIBLE_LOGGED = false;

  function execAgyJsonCmd(bin, slashCmd, timeoutMs = 15000) {
    return new Promise((resolve) => {
      execFile(bin, ["--output-format", "json", "-p", slashCmd], { cwd: CFG.home, env: authEnv(), encoding: "utf8", timeout: timeoutMs, maxBuffer: 2 << 20 }, (err, stdout, stderr) => {
        resolve({ status: err ? (typeof err.code === "number" ? err.code : 1) : 0, stdout: String(stdout || ""), stderr: String(stderr || "") });
      });
    });
  }

  function execAgyUsageJson(bin, timeoutMs = 15000) {
    return new Promise((resolve) => {
      execFile(bin, ["usage", "--json"], { cwd: CFG.home, env: authEnv(), encoding: "utf8", timeout: timeoutMs, maxBuffer: 2 << 20 }, (err, stdout, stderr) => {
        resolve({ status: err ? (typeof err.code === "number" ? err.code : 1) : 0, stdout: String(stdout || ""), stderr: String(stderr || "") });
      });
    });
  }

  function markAgyQuotaStale(reason = "error") {
    if (!AGY_QUOTA) return null;
    const wasStale = !!AGY_QUOTA.stale;
    const prevReason = AGY_QUOTA.staleReason || "";
    AGY_QUOTA = { ...AGY_QUOTA, stale: true, staleReason: reason };
    if (!wasStale || prevReason !== reason) {
      publish({ type: "quota" });
    }
    return AGY_QUOTA;
  }

  /** 通过官方 `agy usage --json`（旧版回落 `-p "/usage"`）及 `/credits` 零消耗查询订阅 5h / 周额度 */
  async function fetchAgyQuota(force = false) {
    if (!force && AGY_QUOTA && Date.now() - AGY_QUOTA.at < AGY_QUOTA_TTL_MS) return AGY_QUOTA;
    if (AGY_QUOTA_INFLIGHT) return AGY_QUOTA_INFLIGHT;
    const bin = agyBin();
    if (!bin || !fs.existsSync(bin)) return markAgyQuotaStale("error");

    AGY_QUOTA_LAST_TRIGGER_AT = Math.max(AGY_QUOTA_LAST_TRIGGER_AT, Date.now());
    const quotaGen = AGY_QUOTA_GEN;
    const task = (async () => {
      try {
        if (await claudeBlocked()) return quotaGen === AGY_QUOTA_GEN ? markAgyQuotaStale("blocked") : null;
        let [uRes, cRes] = await Promise.all([
          execAgyUsageJson(bin, 20000),
          execAgyJsonCmd(bin, "/credits", 15000),
        ]);
        if (quotaGen !== AGY_QUOTA_GEN) return null;
        const needFallback = (uRes.status === 0 && !uRes.stdout.trim())
          || (uRes.status !== 0 && !parseAgyQuotaJsonWithEmail(uRes.stdout, null, Date.now(), getAuthEmail()) && /unknown\s+(?:command|subcommand|flag)|flag provided but not defined|unrecognized/i.test(`${uRes.stderr}\n${uRes.stdout}`));
        if (needFallback) {
          uRes = await execAgyJsonCmd(bin, "/usage", 20000);
          if (quotaGen !== AGY_QUOTA_GEN) return null;
        }
        const parsed = parseAgyQuotaJsonWithEmail(uRes.stdout, cRes.status === 0 ? cRes.stdout : null, Date.now(), getAuthEmail());
        if (!parsed) {
          const combined = `${uRes.stderr}\n${uRes.stdout}`;
          if (isVerificationRequiredText(combined)) {
            onVerificationRequired(combined);
            return markAgyQuotaStale("verification");
          }
          const isElig = isAccountIneligibleText(combined);
          if (isElig && !AGY_QUOTA_INELIGIBLE_LOGGED) {
            AGY_QUOTA_INELIGIBLE_LOGGED = true;
            log("[quota] agy usage 受当前网络地区资格限制无法查询订阅额度（主 ACP 对话不受影响）");
          }
          return markAgyQuotaStale(isElig ? "eligibility" : "error");
        }
        AGY_QUOTA_INELIGIBLE_LOGGED = false;
        AGY_QUOTA = parsed;
        try {
          fs.mkdirSync(path.dirname(QUOTA_FILE), { recursive: true });
          writeAtomic(QUOTA_FILE, JSON.stringify(AGY_QUOTA), { mode: 0o600 });
        } catch (err) {
          log(`[quota] 额度缓存写入失败（${err?.code || err?.message}）`);
        }
        publish({ type: "quota" });
        return AGY_QUOTA;
      } catch (err) {
        log(`[quota] 查询额度异常（${err?.code || err?.message}）`);
        return quotaGen === AGY_QUOTA_GEN ? markAgyQuotaStale("error") : null;
      }
    })().finally(() => {
      if (AGY_QUOTA_INFLIGHT === task) AGY_QUOTA_INFLIGHT = null;
    });

    AGY_QUOTA_INFLIGHT = task;
    return task;
  }

  /** 每轮 ACP 对话结束后异步防抖刷新官方额度（不阻塞回合收尾） */
  function refreshAgyQuotaSoon() {
    AGY_QUOTA_LAST_TRIGGER_AT = Date.now();
    if (AGY_QUOTA_DEBOUNCE) clearTimeout(AGY_QUOTA_DEBOUNCE);
    AGY_QUOTA_DEBOUNCE = setTimeout(() => {
      AGY_QUOTA_DEBOUNCE = null;
      AGY_QUOTA_LAST_TRIGGER_AT = Date.now();
      fetchAgyQuota(true).catch((err) => log(`[quota] 防抖后台刷新失败（${err?.message || err}）`));
    }, 1500);
    AGY_QUOTA_DEBOUNCE.unref?.();
  }

  /** 活跃任务 / 子代理长跑期间的 150s 节流刷新端口（由组装端 server.mjs 单次同步绑定至 agy-usage.mjs） */
  function refreshAgyQuotaIfDue(now = Date.now()) {
    if (!(PROVIDER?.login || hasActiveLoginRun())) return false;
    if (AGY_QUOTA_INFLIGHT) return false;
    if (now - AGY_QUOTA_LAST_TRIGGER_AT < AGY_QUOTA_ACTIVE_THROTTLE_MS) return false;
    AGY_QUOTA_LAST_TRIGGER_AT = now;
    fetchAgyQuota(true).catch((err) => log(`[quota] 活跃期节流刷新失败（${err?.message || err}）`));
    return true;
  }

  /** 非强刷查询状态时，如缓存过期则在后台（冷启动前 8 秒错峰 4 秒）拉取最新额度 */
  function scheduleBackgroundRefresh() {
    if (AGY_QUOTA && Date.now() - AGY_QUOTA.at < AGY_QUOTA_TTL_MS) return;
    if (process.uptime() < 8) {
      if (!AGY_QUOTA_BOOT_T) {
        AGY_QUOTA_BOOT_T = setTimeout(() => {
          AGY_QUOTA_BOOT_T = null;
          fetchAgyQuota(false).catch((err) => log(`[quota] 启动错峰刷新失败（${err?.message || err}）`));
        }, 4000);
        AGY_QUOTA_BOOT_T.unref?.();
      }
    } else {
      fetchAgyQuota(false).catch((err) => log(`[quota] 后台拉取额度失败（${err?.message || err}）`));
    }
  }

  function reset() {
    AGY_QUOTA = null;
    AGY_QUOTA_GEN++;
    AGY_QUOTA_LAST_TRIGGER_AT = 0;
    if (AGY_QUOTA_DEBOUNCE) { clearTimeout(AGY_QUOTA_DEBOUNCE); AGY_QUOTA_DEBOUNCE = null; }
    if (AGY_QUOTA_BOOT_T) { clearTimeout(AGY_QUOTA_BOOT_T); AGY_QUOTA_BOOT_T = null; }
    try {
      fs.unlinkSync(QUOTA_FILE);
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[quota] 清理额度缓存文件失败（${err?.code || err?.message}）`);
    }
  }

  return {
    getCached: () => AGY_QUOTA,
    fetchAgyQuota,
    refreshAgyQuotaSoon,
    refreshAgyQuotaIfDue,
    scheduleBackgroundRefresh,
    reset,
  };
}
