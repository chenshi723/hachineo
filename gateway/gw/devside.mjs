import fs from "node:fs";
import path from "node:path";
import { execFile } from "node:child_process";
import { CFG, HERE, LIVE, PATHS, PREFIX, log, tz } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { verifiedInfo } from "./ccverified.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { ghProxyEnabled, setGhProxyPreference } from "./settings-store.mjs";
import { writeAtomic } from "./statefile.mjs";
import { ccMem, devPrivStatus, privCall } from "./device-ops.mjs";
import { getEngineName, housekeepPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import {
  buildUpdateFreshness,
  claudeVersions,
  clearVersionCache,
  cmpVer,
  codexManifestUrls,
  codexSealReport,
  compareUpdateVersionAndDigest,
  isCodexLocalUsable,
  normCodexVer,
  recheckCodexIntegrity,
  resolveAgyManifestBase,
  setCodexOptsOverride,
  shouldSkipCodexRecheck,
} from "./devside-versions.mjs";
export { devPrivStatus, resolveAgyManifestBase };

// ── 开发端（非 HachiNeo 布局）：没有 Java 那一层，更新和 Shizuku 状态由网关自己做 ──────────
// HachiNeo 里这些在 App 进程（Updater / ShizukuSetup）；开发端只有一个 agy 二进制，priv 走 rish。
// 更新项就是设置页里标的 Antigravity CLI (agy)：查官方 agy 版本清单、装官方 install.sh，
// 绝不能从旧的 Claude Code 下载站拉程序（D-03：以前这里装的和标的不是同一种程序）。

const DEV_UPD_FILE = path.join(CFG.home, "ccapp-update.json");
const devUpd = {
  auto: true, channel: "stable", lastCheck: 0, lastAutoCheck: 0, checking: false, checkedOnce: false, error: "",
  agy: { id: "agy", name: "Antigravity CLI (agy)", current: "", latest: "", state: "unknown", message: "", done: 0, total: 0 },
};
try {
  const disk = JSON.parse(fs.readFileSync(DEV_UPD_FILE, "utf8"));
  if (disk && typeof disk === "object" && !Array.isArray(disk)) {
    const defAgy = { ...devUpd.agy };
    if (typeof disk.auto === "boolean") devUpd.auto = disk.auto;
    if (disk.channel === "stable" || disk.channel === "latest") devUpd.channel = disk.channel;
    if (Number.isFinite(Number(disk.lastCheck))) devUpd.lastCheck = Number(disk.lastCheck);
    if (Number.isFinite(Number(disk.lastAutoCheck))) devUpd.lastAutoCheck = Number(disk.lastAutoCheck);
    const rawAgy = (disk.agy && typeof disk.agy === "object" && !Array.isArray(disk.agy))
      ? disk.agy
      : (disk.claude && typeof disk.claude === "object" && !Array.isArray(disk.claude) ? disk.claude : null);
    if (rawAgy) {
      devUpd.agy = {
        ...defAgy,
        current: typeof rawAgy.current === "string" ? rawAgy.current : "",
        latest: typeof rawAgy.latest === "string" ? rawAgy.latest : "",
        latestCh: rawAgy.latestCh === "stable" || rawAgy.latestCh === "latest" ? rawAgy.latestCh : undefined,
        state: typeof rawAgy.state === "string" && rawAgy.state !== "installing" ? rawAgy.state : "unknown",
        message: typeof rawAgy.message === "string" ? rawAgy.message : "",
      };
    }
  }
} catch { /* 首次启动尚无持久化状态文件 */ }
const devUpdSave = () => {
  try {
    const { checkedOnce: _co, ...disk } = devUpd;
    return writeAtomic(DEV_UPD_FILE, JSON.stringify(disk), { mode: 0o600 });
  } catch { /* 保存状态失败返回 false */ return false; }
};

// 检查途中换了渠道：这次的结果是旧渠道的，不能记到新渠道名下；结束后按新渠道再查一次（#136）
let devUpdAgain = false;
let devUpdAgainAuto = false;
async function devUpdCheck(manual = true) {
  if (devUpd.checking) { devUpdAgain = true; if (!manual) devUpdAgainAuto = true; return; }
  devUpd.checking = true; devUpd.error = "";
  const c = devUpd.agy, ch = devUpd.channel;
  try {
    if (!c.current || c.state !== "installing") {
      c.current = (await housekeepPort().getInstalledCliInfo({ home: CFG.home }))?.version || "";
    }
    const vs = await housekeepPort().fetchCliVersions();
    if (devUpd.channel !== ch) { devUpdAgain = true; return; }
    if (vs.installed) c.current = vs.installed;
    if (!vs.ok || !vs.latest) throw new Error(vs.message || tz("取不到 Antigravity CLI 版本列表"));
    const v = vs.latest;
    c.latest = v; c.latestCh = ch;
    if (c.state !== "installing") {
      const d = cmpVer(v, c.current);
      const hasUpd = vs.remoteStatus === "update_available" || Boolean(vs.sameVersionRebuild) || d > 0 || !vs.localUsable;
      c.state = hasUpd ? "available" : "uptodate";
      c.message = vs.sameVersionRebuild ? tz("发现同版本修复构建") : (devUpd.channel === "latest" ? "latest 渠道" : "");
    }
    devUpd.lastCheck = Date.now();
    if (!manual) devUpd.lastAutoCheck = devUpd.lastCheck;
  } catch (e) { devUpd.error = e.message; }
  finally {
    devUpd.checking = false;
    if (!devUpdAgain) devUpd.checkedOnce = true;
    devUpdSave();
    if (devUpdAgain) {
      const nextManual = !devUpdAgainAuto;
      devUpdAgain = false; devUpdAgainAuto = false;
      setImmediate(() => devUpdCheck(nextManual));
    }
  }
}

async function devUpdInstall(version, item = "") {
  const c = devUpd.agy;
  if (c.state === "installing" || (!version && !c.latest)) return;
  if (!version && c.latestCh && c.latestCh !== devUpd.channel) return;
  const want = version || c.latest;
  if (!/^(stable|latest|\d+\.\d+\.\d+(-[0-9A-Za-z.+-]{1,40})?)$/.test(want)) {
    c.state = "error"; c.message = tz("版本号不对：{v}", { v: String(want).slice(0, 40) }); devUpdSave(); return;
  }
  const prof = engineProfile(getEngineName());
  const isCodex = prof.isCodex;
  const targetItem = item || (isCodex ? "codex" : "agy");
  if (isCodex ? targetItem !== "codex" : (targetItem !== "agy" && targetItem !== "claude")) {
    c.state = "error";
    c.message = isCodex
      ? tz("开发端不支持：{op}", { op: String(targetItem) })
      : tz("开发端只管 Antigravity CLI (agy)（应用本体由你在本机构建安装）");
    devUpdSave();
    return;
  }
  c.state = "installing"; c.message = ""; c.done = 0; c.total = 0;
  devUpdSave();
  try {
    const r = await housekeepPort().installCliUpdate({ want, item: targetItem, home: CFG.home });
    if (r && r.ok === false) throw new Error(r.error || r.message || "install failed");
    const v = r?.version || "";
    log(`${prof.cliShortLabel} 已更新 ${c.current} → ${v || want}`);
    if (r?.out) log(`[${isCodex ? "codex" : "agy"} 安装] ` + String(r.out).trim().split("\n").slice(-3).join("；"));
    c.current = v || want; c.state = "uptodate"; c.message = `已更新到 ${c.current}（下一轮对话起生效）`;
    clearVersionCache(false);
  } catch (e) {
    c.state = "error"; c.message = e.message;
  } finally { devUpdSave(); }
}

function devUpdStatus() {
  const { agy, ...rest } = devUpd;
  return { ok: true, ...rest, ghProxy: ghProxyEnabled(), items: [agy] };
}

let devsideStarted = false, devUpdTimeout = null, devUpdInterval = null, recheckTimeout = null, recheckInterval = null, rechecking = false;

function runCliIntegrityRecheck() {
  if (rechecking) return Promise.resolve(false);
  rechecking = true;
  return Promise.resolve()
    .then(() => housekeepPort().recheckCliIntegrity({ home: CFG.home, prefix: PREFIX }))
    .catch((e) => { log("[devside] CLI 完整性补核失败: " + (e?.message || e)); return null; })
    .finally(() => { rechecking = false; });
}

/** 启动开发端自动更新 / HachiNeo agy 补核定时任务（幂等，仅实际创建定时器时返回 true） */
export function startDevside({ force = false } = {}) {
  if (devsideStarted || (!force && !LIVE)) return false;
  if (!PREFIX) {
    const tick = async () => {
      if (devUpd.auto && Date.now() - (devUpd.lastAutoCheck || 0) >= 6 * 3600_000) {
        await devUpdCheck(false);
        if (devUpd.auto && devUpd.agy.state === "available") devUpdInstall();
      } else if (!devUpd.checkedOnce) await devUpdCheck(true);
    };
    const runTick = () => { tick().catch((e) => log("[devside] 自动更新检查失败: " + (e?.message || e))); };
    devUpdTimeout = setTimeout(() => { devUpdTimeout = null; runTick(); }, 60_000);
    devUpdTimeout.unref?.();
    devUpdInterval = setInterval(runTick, 30 * 60_000);
    devUpdInterval.unref?.();
    devsideStarted = true;
    return true;
  }
  const codexMode = engineProfile(getEngineName()).isCodex;
  if (PREFIX && (codexMode || process.env.CCAPP_BIN)) {
    const recheck = () => { runCliIntegrityRecheck(); };
    recheckTimeout = setTimeout(() => { recheckTimeout = null; recheck(); }, 120_000);
    recheckTimeout.unref?.();
    recheckInterval = setInterval(recheck, 6 * 3600_000);
    recheckInterval.unref?.();
    devsideStarted = true;
    return true;
  }
  return false;
}

/** 幂等清理开发端全部定时器并复位启动状态 */
export function stopDevside() {
  for (const t of [devUpdTimeout, recheckTimeout]) if (t) clearTimeout(t);
  for (const t of [devUpdInterval, recheckInterval]) if (t) clearInterval(t);
  devUpdTimeout = devUpdInterval = recheckTimeout = recheckInterval = null;
  devsideStarted = false;
}

onShutdown("开发端定时任务", stopDevside);

async function devApp(op, b) {
  if (op === "upd_status") {
    if (!devUpd.agy.current) devUpd.agy.current = (await housekeepPort().getInstalledCliInfo({ home: CFG.home }))?.version || "";
    return devUpdStatus();
  }
  if (op === "upd_check") { devUpdCheck(); await new Promise((r) => setTimeout(r, 200)); return devUpdStatus(); }
  if (op === "upd_set") {
    if (b.channel === "pinned") return { ok: false, message: tz("开发端不支持固定版本（只跟随 stable / latest）") };
    let autoTouched = false;
    const prevAuto = devUpd.auto;
    if (typeof b.auto === "boolean") {
      if (CFG.runtime) {
        try {
          fs.mkdirSync(CFG.runtime, { recursive: true });
          const uf = path.join(CFG.runtime, ".upd-auto-off");
          if (!b.auto) {
            if (!writeAtomic(uf, "1\n", { mode: 0o600 })) throw new Error("write .upd-auto-off failed");
          } else {
            fs.rmSync(uf, { force: true });
          }
        } catch (e) {
          devUpd.auto = prevAuto;
          return { ok: false, message: e.message };
        }
      }
      devUpd.auto = b.auto;
      autoTouched = true;
    }
    if (typeof b.ghProxy === "boolean") {
      const r = setGhProxyPreference(b.ghProxy, { syncMarker: true });
      if (!r.ok) {
        if (autoTouched) {
          devUpd.auto = prevAuto;
          if (CFG.runtime) {
            try {
              const uf = path.join(CFG.runtime, ".upd-auto-off");
              if (!prevAuto) writeAtomic(uf, "1\n", { mode: 0o600 });
              else fs.rmSync(uf, { force: true });
            } catch { /* 回滚 .upd-auto-off 尽力恢复，不覆盖原始错误 */ }
          }
        }
        return { ok: false, message: r.error };
      }
    }
    if ((b.channel === "stable" || b.channel === "latest") && b.channel !== devUpd.channel) {
      const want = devUpd.channel = b.channel, c = devUpd.agy;
      (async () => {
        for (let i = 0; i < 30 && c.latestCh !== want && devUpd.channel === want; i++) {
          await devUpdCheck();
          if (c.latestCh !== want) await new Promise((r) => setTimeout(r, 1000));
        }
        if (devUpd.channel === want && c.latestCh === want && c.state === "available") devUpdInstall();
      })().catch(() => { /* 后台切换渠道补查忽略未捕获拒绝 */ });
    }
    devUpdSave();
    return devUpdStatus();
  }
  if (op === "upd_apply") {
    const isCodex = engineProfile(getEngineName()).isCodex;
    const allowed = isCodex ? b.item === "codex" : (b.item === "agy" || b.item === "claude");
    if (!allowed) {
      const crossEngine = isCodex ? (b.item === "agy" || b.item === "claude") : b.item === "codex";
      const message = isCodex
        ? tz("开发端不支持：{op}", { op: String(b.item || "upd_apply") })
        : tz("开发端只管 Antigravity CLI (agy)（应用本体由你在本机构建安装）");
      return { status: 400, ok: false, error: crossEngine ? "engine_mismatch" : "unsupported_item", message };
    }
    if (devUpd.agy.state !== "available" && devUpd.agy.state !== "error") return { ok: false, message: tz("没有可装的新版，先检查更新") };
    devUpdInstall(b.version, b.item);
    return { ok: true, message: isCodex ? tz("开始更新 Codex CLI") : tz("开始更新 Antigravity CLI (agy)") };
  }
  if (op === "island_status") return { ok: true, builtin: false, state: "unsupported", message: tz("仅 Android 应用支持内置工作岛") };
  return { ok: false, message: tz("开发端不支持：{op}", { op }) };
}

// /api/app/* 各操作收哪些字段（对照 Priv.java、Updater.set、Notify.set、DeviceTools.set）
const APP_FIELDS = {
  upd_apply: { item: "string", version: "string" },
  upd_set: { auto: "boolean", ghProxy: "boolean", channel: "string", version: "string", flavor: "string" },
  upd_verify: { full: "boolean" }, upd_repair: { full: "boolean" },
  share_file: { path: "string", mime: "string" },
  apk_install: { path: "string" },
  private_backup: { mode: "string" },
  shz_pair: { code: "string" },
  shz_autostart: { enable: "boolean", pageTicket: "string" },
  shz_adb_keepalive: { enable: "boolean", pageTicket: "string" },
  notify_set: { done: "boolean", ask: "boolean" },
  island_set: { systemIsland: "boolean", iconMode: "string", overlay: "boolean", overlayY: "number", overlayOpacity: "number" },
  dev_set: { on: "boolean", tool: "string", enabled: "boolean", a11y: "string", idle: "number", pageTicket: "string" },
};

const consentTicket = (value) => (typeof value === "string" && /^[a-f0-9-]{36}$/.test(value) ? value : undefined);

// ── 路由：/api/mem/status /api/mem/clear /api/priv/status /api/priv/request /api/priv/open /api/priv/audit /api/priv/keepalive /api/app/ ──
export async function routeDevside(req, res, u, p) {
  if (req.method === "GET" && p === "/api/claude/versions") {
    const force = u.searchParams.get("refresh") === "1";
    const vs = await housekeepPort().fetchCliVersions(force);
    if (!engineProfile(getEngineName()).hasCcVerified) return sendJson(res, 200, vs);
    const vi = await verifiedInfo((u.searchParams.get("lang") || "zh").startsWith("zh") ? "zh" : "en");
    return sendJson(res, 200, { ...vs, ...vi });
  }
  if (req.method === "GET" && p === "/api/mem/status") return sendJson(res, 200, await ccMem(["status", "--json"]));
  if (req.method === "POST" && p === "/api/mem/clear") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await ccMem(["clear", "--json", ...(b.hard ? ["--hard"] : []), ...(b.dryRun ? ["--dry-run"] : [])]));
  }
  if (req.method === "GET" && p === "/api/priv/status") return sendJson(res, 200, await privCall({ op: "status" }));
  if (req.method === "POST" && p === "/api/priv/request") return sendJson(res, 200, await privCall({ op: "request" }));
  if (req.method === "POST" && p === "/api/priv/open") return sendJson(res, 200, await privCall({ op: "open_manager" }));
  if (req.method === "GET" && p === "/api/priv/audit") {
    const f = path.join(CFG.home, "priv-audit.jsonl"), items = [];
    for (const ff of [f, f + ".1"]) {
      let txt = ""; try { txt = fs.readFileSync(ff, "utf8"); } catch { /* 审计文件尚未创建 */ }
      for (const l of txt.split("\n").reverse()) { if (items.length >= 300) break; try { if (l) items.push(JSON.parse(l)); } catch { /* 跳过损坏审计行 */ } }
      if (items.length >= 300) break;
    }
    return sendJson(res, 200, { ok: true, supported: !!PREFIX, items });
  }
  if (req.method === "POST" && p === "/api/priv/noask") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const minutes = Number.isSafeInteger(b.minutes) ? b.minutes : undefined;
    const hours = Number.isSafeInteger(b.hours) ? b.hours : undefined;
    return sendJson(res, 200, await privCall({ op: "noask", enable: b.enable === true, minutes, hours, pageTicket: consentTicket(b.pageTicket) }, 90000));
  }
  if (req.method === "POST" && p === "/api/priv/keepalive") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await privCall({ op: "keepalive", enable: b.enable !== false, pageTicket: consentTicket(b.pageTicket) }, 60000));
  }
  if (p.startsWith("/api/app/")) {
    const op = p.slice(9);
    const APP_GET_OPS = new Set(["upd_status", "notify_status", "island_status", "dev_status"]);
    const APP_POST_OPS = new Set([
      "upd_check", "upd_apply", "upd_set", "upd_verify", "upd_repair",
      "share_logs", "factory_reset", "private_backup", "share_file", "apk_install",
      "shz_install", "shz_activate", "shz_pair", "shz_autostart", "shz_adb_keepalive", "shz_repair", "shz_split_settings",
      "open_app_settings", "freeze_ack", "notify_set", "notify_settings",
      "island_set", "island_preview", "island_promo_settings", "island_overlay_settings",
      "dev_set", "a11y_settings",
    ]);
    const isGetOp = APP_GET_OPS.has(op);
    const isPostOp = APP_POST_OPS.has(op);
    if (!isGetOp && !isPostOp) return sendJson(res, 404, { ok: false, message: tz("未知操作") });
    if (isGetOp && req.method !== "GET") {
      res.setHeader("allow", "GET");
      return sendJson(res, 405, { ok: false, error: "method" });
    }
    if (isPostOp && req.method !== "POST") {
      res.setHeader("allow", "POST");
      return sendJson(res, 405, { ok: false, error: "method" });
    }
    let raw = {};
    if (isPostOp) {
      raw = await readJsonObj(req, res);
      if (!raw) return;
    }
    const b = {};
    for (const [k, ty] of Object.entries(APP_FIELDS[op] || {})) {
      const v = raw && raw[k];
      if (v === undefined) continue;
      if (typeof v !== ty || (ty === "string" && v.length > 4096) || (ty === "number" && !Number.isFinite(v))) return sendJson(res, 400, { ok: false, message: tz("请求参数不对") });
      b[k] = k === "pageTicket" ? consentTicket(v) : v;
    }
    if (op === "shz_adb_keepalive" && typeof b.enable !== "boolean") return sendJson(res, 400, { ok: false, message: tz("请求参数不对") });
    if (op === "private_backup" && !["export", "import"].includes(b.mode)) return sendJson(res, 400, { ok: false, message: tz("请求参数不对") });
    if (!PREFIX) {
      const out = await devApp(op, b);
      if (out && typeof out === "object" && Number.isInteger(out.status)) {
        const { status, ...body } = out;
        return sendJson(res, status, body);
      }
      return sendJson(res, 200, out);
    }
    const out = await privCall(
      { ...b, op },
      op === "shz_activate" || op === "shz_autostart" || op === "shz_adb_keepalive" ? 65000 : op === "apk_install" ? 120000 : op === "share_logs" ? 30000 : undefined
    );
    if (op === "upd_set" && typeof b.ghProxy === "boolean" && (!out || out.ok !== false)) setGhProxyPreference(b.ghProxy, { syncMarker: false });
    return sendJson(res, 200, out);
  }
  return NEXT;
}

/** 把应用界面叫回前台。HachiNeo 由 App 进程做（Shizuku 或通知）；开发端直接 priv am start */
export function toFront(text) {
  if (PREFIX) return privCall({ op: "to_front", text }, 8000);
  const rawPkg = String(process.env.CCAPP_PKG || "ha.chi.neo").trim();
  const pkg = /^[A-Za-z][A-Za-z0-9_.]*$/.test(rawPkg) ? rawPkg : "ha.chi.neo";
  const bundledPriv = path.join(HERE, "bin", "priv");
  const privBin = fs.existsSync(bundledPriv) ? bundledPriv : "priv";
  return new Promise((ok) => execFile(privBin, [`am start --activity-reorder-to-front -n ${pkg}/ha.chi.neo.MainActivity`],
    { timeout: 8000, env: process.env }, (e) => ok(e ? { message: e.message.slice(0, 120) } : { via: "priv" })));
}

export const _devsideForTest = {
  buildUpdateFreshness,
  codexManifestUrls,
  claudeVersions,
  codexSealReport,
  compareUpdateVersionAndDigest,
  isCodexLocalUsable,
  recheckCodexIntegrity,
  runCliIntegrityRecheck,
  shouldSkipCodexRecheck,
  setCodexOptsOverride,
  clearVersionCache: () => clearVersionCache(true),
};
