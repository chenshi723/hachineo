import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, PERM_MODES, log, tz } from "./config.mjs";
import { API_KEY, BUILTIN_PROVIDER, PROVIDER, PROVIDERS_CFG, applyProvider, isLegacyRetiredProvider } from "./providers.mjs";
import { MAX_PARALLEL_CAP, RUNS, maxParallel } from "./runs.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { clearFollowingModels } from "./projects.mjs";
import { clearFollowingTaskModels } from "./sched.mjs";
import { idleDisarmAll, publishState, pump, setPermMode, strList } from "./queue.mjs";

export { SETTINGS, saveSettings } from "./settings-store.mjs";
import { SETTINGS, ghProxyEnabled, rollbackGhProxyMarker, saveSettings, writeGhProxyMarker } from "./settings-store.mjs";
import { writeAtomic } from "./statefile.mjs";
import { clampAutoCompact, expireModelCache } from "./models.mjs";
import { applyWorkIslandSetting } from "./work-island.mjs";
import { authPort, getEngineName } from "./engine-port.mjs";
import { evictCodexShardsForConfigChange } from "./providers-sync.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { buildPolicyContract, bumpPolicyEpoch } from "./claude.mjs";

// 设置回执只带认识的字段：设置文件能手改、能从旧版 / 分享的预置带过来，里面可能有类凭据字段。
// 以前直接展开 SETTINGS，GET 和保存回执会把它们原样送回界面（FIND-052）。
const VIEW_KEYS = ["model", "permissionMode", "guard", "addDirs", "effort", "allowedTools", "disallowedTools",
  "autoCompactWindow", "provider", "memGuard", "autoClean", "maxParallel", "idleCompaction",
  "titleModel", "hiddenProviders", "remoteNotices", "ghProxy", "builtinWorkIsland", "permNotice", "permMigrated"];
const settingsView = () => ({ ...Object.fromEntries(VIEW_KEYS.filter((k) => k in SETTINGS).map((k) => [k, SETTINGS[k]])), ghProxy: ghProxyEnabled() });

// ── 路由：/api/settings ──
export async function routeSettings(req, res, u, p) {
  // ── 设置 ──
  // 执行方式（targetSdk 28 / 36 双方案）：偏好写在 files/.exec-mode，由 Env.java 读，GatewayService 每次拉起网关都重读 ——
  // 所以改完重启网关就生效。targetSdk ≥ 29 的包只能经加载器，选「直接」会被拒
  if (p === "/api/exec-mode") {
    const f = path.join(CFG.runtime, ".exec-mode");
    const sdk = Number(process.env.CCAPP_TARGET_SDK || 0), must = sdk >= 29;
    const pref = () => { try { return fs.readFileSync(f, "utf8").trim() || "auto"; } catch { return "auto"; } };
    if (req.method === "GET") {
      // 选了经加载器却没切过去，多半是 APK 里的 ld.so 和工具包里现装的不是同一份（Env.ldsoMatches）：把原因交给界面
      let ldso = "";
      if (process.env.CCAPP_NATIVE_LIB) {
        const a = path.join(process.env.CCAPP_NATIVE_LIB, "libldlinux.so"), b = path.join(PATHS.glibcLib, "ld-linux-aarch64.so.1");
        try { ldso = fs.readFileSync(a).equals(fs.readFileSync(b)) ? "same" : "differ"; } catch { ldso = "missing"; }
      }
      return sendJson(res, 200, { pref: pref(), active: process.env.CCAPP_EXEC || "direct", must, targetSdk: sdk, ldso, pid: process.pid });   // pid：界面靠它认出重启后的新网关
    }
    if (req.method === "POST") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      if ("mode" in b) {
        const m = String(b.mode);
        if (!["auto", "direct", "loader"].includes(m)) return sendJson(res, 400, { error: "bad mode" });
        if (must && m === "direct") return sendJson(res, 409, { error: tz("这个版本（targetSdk {n}）只能经加载器运行，不能切到直接执行", { n: sdk }) });
        try {
          if (m === "auto") fs.rmSync(f, { force: true });
          else if (!writeAtomic(f, m + "\n")) throw new Error("write .exec-mode failed");
        } catch (e) {
          log(`写入执行方式偏好失败：${e.message}`);
          return sendJson(res, 500, { ok: false, error: tz("设置没能写入磁盘；本次运行内可能仍按新值生效，重启后恢复旧值（详情见网关日志）") });
        }
        log(`执行方式偏好改为 ${m}`);
      }
      if (b.restart) {
        if (RUNS.size) return sendJson(res, 409, { error: tz("还有任务在跑，等它们结束再重启") });
        log("按设置重启网关（执行方式）");
        setTimeout(() => process.kill(process.pid, "SIGTERM"), 300);   // 走正常收尾；GatewayService 会马上再拉起
      }
      return sendJson(res, 200, { ok: true, pref: pref(), restart: !!b.restart });
    }
  }

  if (p === "/api/settings") {
    if (req.method === "GET") return sendJson(res, 200, { ...settingsView(), maxParallel: maxParallel(), maxParallelCap: MAX_PARALLEL_CAP, workspace: CFG.workspace, policyContract: buildPolicyContract(SETTINGS.permissionMode) });
    if (req.method === "POST") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      // 先校验、再动内存（FIND-051）：未知厂商、正在生成时切厂商都要在改任何设置之前拦下。
      // 否则 model 已经写进 SETTINGS、permissionMode 还会经 setPermMode 当场落盘，最后返回 400/409 却留下半套设置。
      if ("provider" in b) {
        const want = b.provider ? String(b.provider) : null;
        if (want && isLegacyRetiredProvider(want)) {
          return sendJson(res, 400, {
            error: "retired_provider_in_agy_only",
            message: engineProfile(CFG.engine || getEngineName()).isCodex
              ? tz("当前模式不支持旧接口（{id}），请改用 ChatGPT 登录或 OpenAI / 自定义接口。", { id: want })
              : tz("纯 Antigravity 模式已下线旧接口（{id}），请改用 Google 登录或 Gemini 接口。", { id: want }),
          });
        }
        const known = want && (want === BUILTIN_PROVIDER.id || (PROVIDERS_CFG && Object.hasOwn(PROVIDERS_CFG.providers, want)));
        if (want && !known) return sendJson(res, 400, { error: "unknown provider", provider: want });
        if (want !== PROVIDER.id && RUNS.size) {
          return sendJson(res, 409, {
            error: "busy",
            message: tz("这一轮还在生成中，等它跑完再切厂商（切换会换掉正在用的密钥与模型）。"),
          });
        }
      }
      for (const k of ["model", "effort", "titleModel"]) {
        // 只收字符串：塞个对象进来会落盘，之后每一轮都在 .trim() / spawn 那里抛错，重启也好不了（审查 10-29 低7）
        // 长度也限：model 原样进 claude 的命令行，单个参数过 128 KB 就 E2BIG，每一轮都起不来（v0514 审查低-3）
        if (k in b) { if (b[k] != null && (typeof b[k] !== "string" || b[k].length > 200 || /[\x00-\x1f\x7f]/.test(b[k]))) return sendJson(res, 400, { error: `${k} must be a string (max 200)` }); }
      }
      // 先完成可能失败的 .gh-proxy 磁盘写入，避免已改动内存 SETTINGS / permissionMode 后中途 500 留下半套状态（FIND-051）
      let ghProxyTouched = false;
      let prevGhProxy = false;
      if ("ghProxy" in b) {
        const mr = writeGhProxyMarker(!!b.ghProxy);
        if (!mr.ok) {
          log("写入 .gh-proxy 失败: " + mr.error);
          return sendJson(res, 500, { ok: false, error: tz("设置没能写入磁盘；本次运行内可能仍按新值生效，重启后恢复旧值（详情见网关日志）") });
        }
        ghProxyTouched = mr.touched;
        prevGhProxy = mr.prev;
      }
      const prevSettings = structuredClone(SETTINGS);
      for (const k of ["model", "effort", "titleModel"]) if (k in b) SETTINGS[k] = b[k] || null;
      const nextPerm = "permissionMode" in b ? String(b.permissionMode || "default") : null;
      const permChanged = nextPerm !== null && nextPerm !== SETTINGS.permissionMode && PERM_MODES.includes(nextPerm);
      if (permChanged) { SETTINGS.permissionMode = nextPerm; bumpPolicyEpoch(); }
      if (b.permNotice === false) SETTINGS.permNotice = false;
      // 条数、长度都有上限：每一轮都要拼进 claude 的命令行，塞几万条会 E2BIG，claude 再也起不来、重启也好不了（审查 v0513b 低-3）
      if (Array.isArray(b.addDirs)) SETTINGS.addDirs = strList(b.addDirs, 64, 4096, 16384);
      // 正在用的那家不许藏（界面已经锁了，这里再挡一道直发的请求）
      if (Array.isArray(b.hiddenProviders)) SETTINGS.hiddenProviders = strList(b.hiddenProviders, 64, 64).filter((id) => id !== PROVIDER.id);
      if (Array.isArray(b.allowedTools)) SETTINGS.allowedTools = strList(b.allowedTools, 200, 512, 8192);
      if (Array.isArray(b.disallowedTools)) SETTINGS.disallowedTools = strList(b.disallowedTools, 200, 512, 8192);
      if (b.memGuard && typeof b.memGuard === "object") {
        const g = SETTINGS.memGuard || {};
        SETTINGS.memGuard = {
          enabled: "enabled" in b.memGuard ? !!b.memGuard.enabled : !!g.enabled,
          whitelist: Array.isArray(b.memGuard.whitelist)
            ? [...new Set(b.memGuard.whitelist.map((x) => String(x).trim()).filter((x) => /^[A-Za-z][\w]*(\.[\w]+)+$/.test(x)))]
            : (g.whitelist || []),
        };
      }

      // 敏感操作再确认没有关闭口子：设置接口不提供全局关掉这一层的能力，要放行走确认卡片逐次允许
      if ("idleCompaction" in b) SETTINGS.idleCompaction = !!b.idleCompaction;
      if ("remoteNotices" in b) SETTINGS.remoteNotices = !!b.remoteNotices;
      if ("ghProxy" in b) SETTINGS.ghProxy = !!b.ghProxy;
      if ("builtinWorkIsland" in b) SETTINGS.builtinWorkIsland = !!b.builtinWorkIsland;
      // 存储的自动清理（D10）：开关 + 频次（每天 / 每周 / 每月）
      if (b.autoClean && typeof b.autoClean === "object") {
        const a = SETTINGS.autoClean || {};
        SETTINGS.autoClean = {
          enabled: "enabled" in b.autoClean ? !!b.autoClean.enabled : a.enabled !== false,
          every: ["day", "week", "month"].includes(b.autoClean.every) ? b.autoClean.every : (["day", "week", "month"].includes(a.every) ? a.every : "week"),
        };
      }

      let pumpMore = false;
      if ("maxParallel" in b) {
        const n = Math.round(Number(b.maxParallel));
        SETTINGS.maxParallel = Number.isFinite(n) ? Math.max(1, Math.min(MAX_PARALLEL_CAP, n)) : 3;
        pumpMore = true;
      }

      // 自动压缩窗口：数字就设，空/0 就清除（交回给 Antigravity 自己决定）
      if ("autoCompactWindow" in b) {
        const n = Number(b.autoCompactWindow);
        SETTINGS.autoCompactWindow = Number.isFinite(n) && n > 0 ? clampAutoCompact(n) : null;   // 存 claude 实际会用的值（195-O.2）
      }

      const prevProviderId = PROVIDER.id;
      const wantProvider = "provider" in b ? (b.provider ? String(b.provider) : null) : undefined;
      const switchingProvider = wantProvider !== undefined && wantProvider !== PROVIDER.id;
      if (switchingProvider) { SETTINGS.provider = wantProvider; SETTINGS.model = null; SETTINGS.titleModel = null; SETTINGS.effort = null; }
      if (!saveSettings()) {
        for (const k of Object.keys(SETTINGS)) delete SETTINGS[k];
        Object.assign(SETTINGS, prevSettings);
        if (ghProxyTouched) rollbackGhProxyMarker(prevGhProxy);
        return sendJson(res, 500, { error: tz("设置没能写入磁盘；本次运行内可能仍按新值生效，重启后恢复旧值（详情见网关日志）") });
      }
      if (switchingProvider) {
        const np = clearFollowingModels(), nt = clearFollowingTaskModels();
        if (np || nt) log(`换接口：清掉 ${np} 个项目、${nt} 个定时任务里旧接口的模型名`);
        applyProvider();
        expireModelCache();
        await authPort().onProviderSwitched({ prevProviderId, nextProvider: PROVIDER, providersMap: PROVIDERS_CFG?.providers });
        log(`已切换厂商 → ${PROVIDER.id}  上游 ${CFG.upstream}  ${API_KEY ? "有密钥" : (PROVIDER.login ? "走登录态" : "无密钥")}`);
      }
      if ("autoCompactWindow" in b && SETTINGS.autoCompactWindow !== prevSettings.autoCompactWindow) {
        evictCodexShardsForConfigChange("", "auto_compact_changed");
      }
      if ("idleCompaction" in b && !SETTINGS.idleCompaction) idleDisarmAll();
      if ("builtinWorkIsland" in b) applyWorkIslandSetting();
      if (permChanged) { SETTINGS.permissionMode = prevSettings.permissionMode; setPermMode(nextPerm, { persist: false }); }
      if (pumpMore) setImmediate(() => { publishState(); pump(); });
      log(`设置已更新 provider=${PROVIDER.id} model=${SETTINGS.model || "(默认)"} effort=${SETTINGS.effort} autoCompact=${SETTINGS.autoCompactWindow || "(默认)"}`);
      return sendJson(res, 200, { ok: true, settings: settingsView(), provider: PROVIDER.id, upstream: CFG.upstream });
    }
  }
  return NEXT;
}
