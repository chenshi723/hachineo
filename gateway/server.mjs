#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  server.mjs —— Antigravity CLI (agy) 的 HTTP + SSE 网关
//
//  把本机的官方 Antigravity CLI 包成完整的图形化入口：
//
//    · 会话管理   读会话记录（~/.claude/projects/*.jsonl），
//                 可以列表 / 恢复 / 删除 / 重命名 —— 多上下文并存
//    · 斜杠命令   /model /effort /autocompact 等由网关本地响应，其余交给 CLI
//    · 能力清单   工具 / 技能 / 代理 / 斜杠命令 / MCP / 插件，全部可见
//    · 设置       模型、权限模式、附加目录、思考强度
//
//  用法: node server.mjs [port]
//
//  代码按功能分在 gw/ 下，本文件只管路由分发与启动：
//
//    config      路径、环境、工具函数、提示语多语言     http        回 JSON、静态文件、读请求体
//    providers   厂商目录、密钥、本机 token 账本        access      令牌、Host/Origin 校验
//    settings    设置                                   bus         事件总线（SSE）
//    models      模型清单                               runs        正在跑的轮次、最近会话
//    claude      shell、DNS 桥、agy 进程环境            queue       排队、车道、被杀接续、空闲压缩
//    sessions    会话列表、重命名、搜索、会话接口       run         跑一轮
//    sessionops  删消息、回收站、导出导入               stream      系统提示补充、流事件翻译、订阅额度
//    transcript  分页读会话记录                         modelcmd    /model /effort /autocompact
//    tasks       会话后台/实时任务清单                  login       账户登录
//    caps        能力清单、状态                         usage       耗电、使用统计、cc-mem
//    files       文件收发、截屏                         devside     开发端（更新、Shizuku、priv）
//    preview     HTML 预览                              envfacts    本机实况
//    terminal    应用内终端                             feedback    反馈（GitHub Issue 草稿）
//    git         git 可视化                             extensions  插件 / 技能 / MCP
//    components  可选组件、gh 登录                      office      Office 文档
//    modules     模块化工具包（加装 / 卸载单个模块）    pdf-tools   PDF 工具箱
//
//  每个模块导出一个 routeXxx(req, res, u, p)：认领的请求自己回完；不归它管就返回 NEXT。
//  模块之间互相导入；ES 模块的导入是只读的，跨模块改状态走对方导出的函数（如 dropModelCache）。
// ─────────────────────────────────────────────────────────────────────

import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { CFG, LAST_LANG, LIVE, PATHS, PREFIX, log, reqLang } from "./gw/config.mjs";
import { SETTINGS, routeSettings } from "./gw/settings.mjs";
import { updateGlobalModelSettings } from "./gw/settings-store.mjs";
import { API_KEY, PROVIDER, flushBill, getBillLastBrainBatchId, noteTokenDelta, routeProviders, setBillLastBrainBatchId } from "./gw/providers.mjs";
import { fetchModels, normEffort } from "./gw/models.mjs";
import { bindRetireIdlePort, isRetireIdlePortBound, listSessions, routeSessions } from "./gw/sessions.mjs";
import { killTree, reapOrphans, routeClaude, syncAgyToolSummary } from "./gw/claude.mjs";
import { assertRuntimePortsBound, authPort, bindEnginePorts, housekeepPort, isEnginePortsBound, poolPort, proxyPort, usagePort } from "./gw/engine-port.mjs";
import { bindPurgeCleanupPort, expireTrash, isPurgeCleanupPortBound, recoverTrash } from "./gw/sessionops.mjs";
import { reconcileAllPendingHistoryTxs } from "./gw/session-fork.mjs";
import { bindCapsQueuePort, builtinCommands, isCapsQueuePortBound, routeCaps } from "./gw/caps.mjs";
import { NEXT, readJsonObj, sendJson, serveStatic } from "./gw/http.mjs";
import { isLiveTerminalCheckBound, setLiveTerminalCheck, startAppFilesGuard } from "./gw/appfiles.mjs";
import { UPLOAD_DIR, routeFiles } from "./gw/files.mjs";
import { routePreview } from "./gw/preview.mjs";
import { TERMS, routeTerminal } from "./gw/terminal.mjs";
import { routeGit } from "./gw/git.mjs";
import { compHealSkills, compPrefetch, compRecover, routeComponents } from "./gw/components.mjs";
import { publishToolSnapshot, syncHachineoRuntimeSkill, syncPeerBridgeSkillIfConfigured } from "./gw/runtime-assets.mjs";
import { getPeerConfigState } from "./gw/peer-auth.mjs";
import { routePeerBridge } from "./gw/peer-bridge.mjs";
import { routePeerAdmin } from "./gw/peer-admin.mjs";
import { applyComponentCompatPatches, syncJavaHomeEnv } from "./gw/comp-compat.mjs";
import { routeModules } from "./gw/modules.mjs";
import { bindBusQueuePort, isBusQueuePortBound, routeBus, startBusHeartbeat } from "./gw/bus.mjs";
import { routeNative } from "./gw/native.mjs";
import { abortRun, bindQueueRunPort, isQueueRunPortBound, publishState, queueBusPort, queueStatusSnapshot, recoverRunMark, routeQueue } from "./gw/queue.mjs";
import { sweepTemps } from "./gw/statefile.mjs";
import { refreshAgyQuotaIfDue, routeLogin } from "./gw/login.mjs";
import { routeRun, runQueuePort } from "./gw/run.mjs";
import { routeOffice } from "./gw/office.mjs";
import { routePdfTools } from "./gw/pdf-tools.mjs";
import { routeUsage, startUsage } from "./gw/usage.mjs";
import { routeDevside, startDevside } from "./gw/devside.mjs";
import { routeFeedback } from "./gw/feedback.mjs";
import { routeExtensions } from "./gw/extensions.mjs";
import { routeNotices, startNotices } from "./gw/notices.mjs";
import { routeReconcile, startReconcile } from "./gw/reconcile.mjs";
import { PROJECTS, routeProjects } from "./gw/projects.mjs";
import { forgetBookmarks, routeBookmarks } from "./gw/bookmarks.mjs";
import { routeFonts } from "./gw/fonts.mjs";
import { commandRoutes } from "./gw/commands.mjs";
import { routeUi } from "./gw/uistore.mjs";
import { forgetSessModel, routeModels, routeSessModel } from "./gw/sessmodel.mjs";
import { guarded, installCrashGuard, runShutdown } from "./gw/crashguard.mjs";
import { RUNS, markGatewayReady } from "./gw/runs.mjs";
import { syncGitSafe } from "./gw/gitsafe.mjs";
import { routeArc } from "./gw/archiver.mjs";
import { routeStorage, startAutoClean } from "./gw/storage.mjs";
import { routeWorkIsland, startWorkIsland, stopWorkIslandSync } from "./gw/work-island.mjs";
import { UI_HOST, applyIngressDecision, decideIngress, tightenTokenFileMode } from "./gw/access.mjs";
import { startTasksWatch } from "./gw/tasks.mjs";
import { startEnvFacts } from "./gw/envfacts.mjs";
import { startCcVerified } from "./gw/ccverified.mjs";
import { startEnergySampling } from "./gw/energy.mjs";

// 同步装配队列、执行器、空闲退休、会话清理、额度刷新与终端端口（R-50 / R-51 / R-57 / R-58 / R-60 / R-61），未绑定直接中止启动
const hasLiveTerminal = () => {
  for (const t of TERMS.values()) if (t.alive) return true;
  return false;
};
const APP_ENGINE = (process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "agy").trim().toLowerCase() === "codex" ? "codex" : "agy";
const { bindCodexEnginePorts, routeCodex, startCodexPoolMaintenance } = APP_ENGINE === "codex"
  ? await import("./gw/engine-codex-adapter.mjs")
  : { bindCodexEnginePorts: () => {}, routeCodex: () => NEXT, startCodexPoolMaintenance: () => {} };
if (APP_ENGINE === "codex") bindCodexEnginePorts();
else {
  const { AGY_ENGINE_PORTS } = await import("./gw/engine-agy-adapter.mjs");
  bindEnginePorts(AGY_ENGINE_PORTS);
}
bindBusQueuePort(queueBusPort);
bindCapsQueuePort(queueStatusSnapshot);
bindQueueRunPort(runQueuePort);
bindRetireIdlePort((live) => abortRun(live, { hold: false }));
bindPurgeCleanupPort({ forgetBookmarks, forgetSessModel });
if (APP_ENGINE === "codex") {
  usagePort().bindQuotaRefreshPort(() => authPort().refreshRateLimits?.() ?? Promise.resolve(null));
  const codexBillSink = { billAdd: noteTokenDelta, getLastBatchId: getBillLastBrainBatchId, setLastBatchId: setBillLastBrainBatchId, flushBill };
  if (typeof usagePort().bindBillSink === "function") usagePort().bindBillSink(codexBillSink);
  else usagePort().startUsageSync({ bindOnly: true, billSink: codexBillSink });
  poolPort().onEpochInvalidated?.(() => publishState());
} else {
  usagePort().bindQuotaRefreshPort(refreshAgyQuotaIfDue);
}
setLiveTerminalCheck(hasLiveTerminal);
assertRuntimePortsBound();
if (!isEnginePortsBound() || !isBusQueuePortBound() || !isCapsQueuePortBound() || !isQueueRunPortBound() || !isRetireIdlePortBound() || !isPurgeCleanupPortBound() || !usagePort().isQuotaRefreshPortBound() || !isLiveTerminalCheckBound()) {
  throw new Error("gateway read/executor ports not bound");
}

// 各模块的路由函数，按原来分支的先后排；返回 NEXT 表示不归它管
const ROUTES = [routePeerBridge, routePeerAdmin, routeNative, routeCodex, routeClaude, routeFeedback, routeUsage, routeCaps, routeProviders, routeSettings, routeWorkIsland, routeProjects, routeBookmarks, routeFonts, commandRoutes(builtinCommands), routeUi, routeSessModel, routeSessions, routeExtensions, routeModels, routeTerminal, routeComponents, routeModules, routeStorage, routeGit, routeOffice, routePdfTools, routeArc, routeFiles, routePreview, routeBus, routeQueue, routeDevside, routeLogin, routeRun, routeNotices, routeReconcile];

// ── 路由 ──────────────────────────────────────────────────────────────
const server = http.createServer(async (req, res) => {
  // 入口访问决定与应用分离（R-82）：decideIngress 产出纯判定与上下文，applyIngressDecision 一次落盘响应/连接/语言副作用；
  // 请求正文读取与签名哈希核验仍归 gw/http.mjs（readBody / readBodyBuf）与 gw/bigfile.mjs。
  const ingress = decideIngress(req);
  if (!applyIngressDecision(req, res, ingress, { sendJson, onAuthedLang: reqLang })) return;
  const u = ingress.url;
  const p = ingress.pathname;

  try {
    if (req.method === "POST" && p === "/api/lifecycle/trim-memory") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      const level = b.androidLevel ?? b.level ?? b.trimLevel ?? "background";
      const trimmed = poolPort().onTrimMemory?.(level) ?? [];
      return sendJson(res, 200, { ok: true, level: b.level ?? level, androidLevel: Number.isFinite(Number(b.androidLevel)) ? Number(b.androidLevel) : undefined, trimmed, engineEpoch: poolPort().getEngineEpoch?.() || 1 });
    }
    if (req.method === "POST" && p === "/api/lifecycle/network-reset") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      const reason = String(b.reason || "network_change").slice(0, 80);
      const reset = proxyPort().resetPools?.(reason, b) ?? null;
      return sendJson(res, 200, { ok: true, reason, reset, engineEpoch: poolPort().getEngineEpoch?.() || 1 });
    }
    for (const r of ROUTES) if ((await r(req, res, u, p)) !== NEXT) return;

    // HEAD 和 GET 同一条静态分发：头一样（含 content-length），Node 对 HEAD 自动不发正文（195-C.19 后半 / 196）
    if (req.method === "GET" || req.method === "HEAD") return serveStatic(req, res, p);

    return sendJson(res, 404, { error: "not found" });
  } catch (e) {
    log(`请求处理异常 ${p}: ${e.stack || e.message}`);
    const status = Number.isInteger(e?.status) && e.status >= 400 && e.status < 600 ? e.status : 500;
    if (!res.headersSent) sendJson(res, status, { error: String(e.message || e) });
    else res.end();
  }
});

// 最后一道兜底：漏了 catch 的异常 / Promise 拒绝记一笔日志，别让整个网关退出；stdout 断了（孤儿网关）照旧退出（gw/crashguard.mjs）
installCrashGuard();

// ── 启动 ──────────────────────────────────────────────────────────────
try { fs.mkdirSync(CFG.workspace, { recursive: true }); } catch (e) { log(`[启动] 创建工作区目录失败：${e?.message || e}`); }
// git 的 safe.directory：只信任登记过的项目目录（共享存储上的仓库属主是系统，不列就被 git 拒绝）；
// 以前一律 * —— 别的应用在共享存储放个恶意仓库就能借 git 执行命令（0.6.9 审计 P1-10，见 gw/gitsafe.mjs）
syncGitSafe(PROJECTS.map((p) => p.path));
try { fs.mkdirSync(CFG.home, { recursive: true }); } catch (e) { log(`[启动] 创建主目录失败：${e?.message || e}`); }
try { fs.mkdirSync(UPLOAD_DIR, { recursive: true }); } catch (e) { log(`[启动] 创建上传目录失败：${e?.message || e}`); }

// 界面专用地址：同一个处理函数再听一份。听不上（被别的应用抢先占了）App 核身份时会发现不是真网关、不交凭据；
// 这里每 2 秒再试，对方一放手就接回来（核身份绑了监听地址，对方转发到 127.0.0.1 也过不了，见 access.mjs 的 proof）
const uiServer = http.createServer((req, res) => server.emit("request", req, res));
let uiRetryLogged = false;
uiServer.on("error", (e) => {
  if (!uiRetryLogged) log(`⚠️ 界面地址 ${UI_HOST}:${CFG.port} 监听失败：${e.code || e.message}，每 2 秒重试`);
  uiRetryLogged = true;
  setTimeout(() => uiServer.listen(CFG.port, UI_HOST), 2000).unref();
});
uiServer.on("listening", () => { if (uiRetryLogged) log(`界面地址 ${UI_HOST}:${CFG.port} 已接回`); });
// 慢速请求占着连接不放（审查 10-30 第九份 中4）：请求头 20 秒、整个请求 10 分钟内收完（上传走本机回环，够用），
// 同时最多 256 个连接。事件总线是长回应，不受 requestTimeout 管
for (const s of [server, uiServer]) { s.headersTimeout = 20e3; s.requestTimeout = 600e3; s.maxConnections = 256; }
// 槽位快满时先挤掉没过鉴权的：本机任何应用都连得上回环地址，开一堆慢连接占着，App 自己的请求就进不来（审查 v0513b 低-8）。
// 过了鉴权的连接（App、终端里的工具）不动；新来的连接挤掉最早那条还没过鉴权的
function guardSlots(srv) {
  const socks = new Set();
  srv.on("connection", (s) => {
    socks.add(s); s.on("close", () => socks.delete(s));
    if (socks.size > 200) for (const o of socks) if (!o.__cc && o !== s) { o.destroy(); break; }
  });
}
guardSlots(server); guardSlots(uiServer);
// 主地址被占（EADDRINUSE 之类）：记一笔再退出，GatewayService 会重拉；以前没挂监听，直接抛成未捕获异常、日志里什么都没有（审查 v0513b 低-9）
server.on("error", (e) => { log(`⚠️ 主地址 127.0.0.1:${CFG.port} 监听失败：${e.code || e.message}，退出等重拉`); setTimeout(() => process.exit(1), 200); });
const bootTimers = new Set();
let trashTimer = null;
const deferBoot = (ms, fn) => {
  const t = setTimeout(() => { bootTimers.delete(t); fn(); }, ms);
  t.unref?.();
  bootTimers.add(t);
  return t;
};
server.listen(CFG.port, "127.0.0.1", () => {
  // 拿到端口后再开启 .run-active / 定时重试 / 退出写盘门控，避免 EADDRINUSE 重复实例在退出前破坏活网关的运行标记（TLA-P0-2）
  markGatewayReady();
  tightenTokenFileMode();
  // 上一任留下的运行标记：等所有模块都求值完再收（放在 queue.mjs 顶层会撞循环引用——sessionops 的 SID_RE 还没初始化，带会话的排队消息一恢复网关就崩，11-02 群友日志）。
  // 端口拿到了才收：以前在 listen 之前，旧网关还在跑时重复拉起的这个先改了它的恢复记录，再因 EADDRINUSE 退出（0.6.9 审计 195-T.2）。
  // 'listening' 先于任何连接派发，界面的第一个请求照样看得到恢复出来的队列
  // 先修好回收站搬到一半的记录，免得队列把它当成已丢失；队列恢复后再重放回收通知。
  try { recoverTrash({ hooks: false }); } catch (e) { log("恢复回收站文件失败：" + e.message); }
  try { recoverRunMark(); } catch (e) { log("恢复上次的运行标记失败：" + (e.stack || e.message)); }
  try { recoverTrash(); } catch (e) { log("恢复回收站状态失败：" + e.message); }
  try { usagePort().startUsageSync(); } catch (e) { log(`启动 ${APP_ENGINE} 用量同步失败：` + (e.stack || e.message)); }
  if (APP_ENGINE === "codex") { try { startCodexPoolMaintenance(); } catch (e) { log("启动 codex 分片池巡检失败：" + (e.stack || e.message)); } }
  try { startAppFilesGuard(); } catch (e) { log("启动应用文件巡检失败：" + (e.stack || e.message)); }
  try { startBusHeartbeat(); } catch (e) { log("启动事件总线心跳失败：" + (e.stack || e.message)); }
  try { startTasksWatch(); } catch (e) { log("启动任务清单巡检失败：" + (e.stack || e.message)); }
  try { startUsage(); } catch (e) { log("启动用量补算调度失败：" + (e.stack || e.message)); }
  if (LIVE) { try { startEnergySampling(); } catch (e) { log("启动耗电采样失败：" + (e.stack || e.message)); } }
  try { startDevside(); } catch (e) { log("启动开发端后台检查失败：" + (e.stack || e.message)); }
  try { startEnvFacts(); } catch (e) { log("启动本机自检调度失败：" + (e.stack || e.message)); }
  try { startNotices(); } catch (e) { log("启动远程公告刷新失败：" + (e.stack || e.message)); }
  if (APP_ENGINE !== "codex") { try { startCcVerified(); } catch (e) { log("启动版本验证刷新失败：" + (e.stack || e.message)); } }
  try { startReconcile(); } catch (e) { log("启动状态对账失败：" + (e.stack || e.message)); }
  if (PREFIX) { try { syncJavaHomeEnv(PREFIX); applyComponentCompatPatches(PREFIX); } catch (e) { log("组件兼容自愈失败：" + (e.stack || e.message)); } }
  try { startWorkIsland(); } catch (e) { log("启动内置工作岛失败：" + (e.stack || e.message)); }
  // 组件安装中途被杀留下的 installing 记录 / .old 备份 / 半搬移文件：启动时回滚或收口（组件安装报告 §2）
  const compRecoverPromise = compRecover().catch((e) => log("组件安装中断恢复失败：" + (e.stack || e.message)));
  // 界面地址也放到恢复之后：别让界面在队列恢复前先连进来。
  // App 探测到这台设备上 127.0.0.2 不通、界面改走 127.0.0.1 时（access.mjs 的 UI_HOST），主地址就是界面地址，不再另听一份
  if (UI_HOST !== "127.0.0.1") uiServer.listen(CFG.port, UI_HOST);
  else log("⚠️ 这台设备上 127.0.0.2 连不通，界面改走 127.0.0.1（应用启动时探测，见 Env.checkHost）");
  // 浏览器直接开这个地址只拿得到静态页，/api 按来源校验一律 403；界面要从应用里开（0.6.9 审计 195-G.6）
  const brand = APP_ENGINE === "codex" ? "Codnexture" : "HachiNeo";
  log(`${brand} 网关 v3 已启动  http://127.0.0.1:${CFG.port}（界面请从 ${brand} 应用里打开）`);
  log(`  引擎   ${APP_ENGINE}`);
  log(`  运行时 ${CFG.runtime}`);
  log(`  工作区 ${CFG.workspace}`);
  log(`  前端   ${PATHS.web}  存在=${fs.existsSync(PATHS.web)}`);
  log(`  凭据   ${API_KEY ? "已配置 API Key" : (PROVIDER.login ? (APP_ENGINE === "codex" ? "ChatGPT OAuth 登录态" : "Google OAuth 登录态") : "缺失")}`);
  log(`  模型   ${SETTINGS.model}   权限 ${SETTINGS.permissionMode}`);
  if (APP_ENGINE === "agy" && !fs.existsSync(PATHS.agy)) log(`  ⚠️ 未找到 agy: ${PATHS.agy}`);
  if (APP_ENGINE === "agy" && !fs.existsSync(PATHS.loader)) log(`  ⚠️ 未找到 glibc loader: ${PATHS.loader}`);
  if (process.env.CCAPP_EXEC === "loader") {
    // 经加载器（targetSdk 36）：APK 里的 ld.so 必须和工具包里的 libc 同版本，不同就是 APK 先升了、工具包还没跟上
    let same = false;
    try { same = fs.readFileSync(PATHS.loader).equals(fs.readFileSync(path.join(PATHS.glibcLib, "ld-linux-aarch64.so.1"))); } catch (e) { if (e?.code !== "ENOENT") log(`[启动] 校验 ld.so 一致性失败：${e?.message || e}`); }
    log(`  执行方式 经加载器 · ld.so ${same ? "与工具包一致" : "⚠️ 与工具包里的不一致，claude 可能起不来：更新工具包"}`);
  }
  // 每天一次的回收站清理登记放在 150ms 延迟块外面：登记本身零 I/O（setInterval 只建句柄，guarded 是纯包装），
  // 不阻塞冷启动第一波请求；耗时的首次 expireTrash() 扫描仍留在延迟块里。
  // 若登记留在块里，listen 后 150ms 内被杀的进程（如测试在“已启动”后立刻 SIGTERM）永远登记不上，
  // 而“已启动”已对外宣告网关就绪——a0610-b3-head-sweep 因此竞态挂掉（CI 44768480875）。
  // 只在启动时清一次的话，长期不重启的应用里过期回收站永远不清（195-A.9）；每天一次，unref 不拦着退出
  trashTimer = setInterval(guarded("回收站清理", expireTrash), 24 * 3600e3);
  trashTimer.unref();
  // 启动后的巡检与清理延后并分片错峰：避开 WebView 首屏加载窗口（前 1.5s），
  // 且把同步扫盘/子进程分散到独立事件循环轮次，避免在 t=150ms 撞上首波请求冻住事件循环。
  deferBoot(1500, () => {
    log(`  历史会话 ${listSessions(500).length} 个`);
    try { reapOrphans(); } catch (e) { log("孤儿进程清理失败: " + e.message); }
    if (APP_ENGINE === "agy") {
      try { syncAgyToolSummary(LAST_LANG); } catch (e) { log("同步工具说明插件失败: " + e.message); }
      try { syncHachineoRuntimeSkill(); } catch (e) { log("同步运行时技能失败: " + e.message); }
    }
    try {
      const peerState = getPeerConfigState();
      if (peerState !== "unknown") {
        const sr = syncPeerBridgeSkillIfConfigured({ home: CFG.home, engine: APP_ENGINE, configured: peerState === "configured" });
        if (sr && sr.ok === false) log(`同步双端联动技能未完成: ${sr.error || sr.skipped || "unknown"}`);
      }
    } catch (e) { log("同步双端联动技能失败: " + e.message); }
    if (PREFIX) {
      compRecoverPromise
        .then(() => compHealSkills())
        .then(() => { try { publishToolSnapshot(); } catch (e) { log("发布工具快照失败: " + e.message); } })
        .catch((e) => log("组件技能自愈迁移失败: " + (e?.message || e)));
    } else {
      try { publishToolSnapshot(); } catch (e) { log("发布工具快照失败: " + e.message); }
    }
    try { housekeepPort().cleanupLegacyGuards(); } catch (e) { log("清理旧版托管插件与钩子失败: " + e.message); }
  });
  deferBoot(1800, () => {
    // 上次被结束时留下的隐藏临时文件（原子写换名前、导入没导完、上传没传完）：清掉一小时前的（FIND-016）
    try { const n = sweepTemps([CFG.home, UPLOAD_DIR]); if (n) log(`清掉 ${n} 个上次留下的临时文件`); } catch (e) { log("临时文件清理失败: " + e.message); }
    try { expireTrash(); } catch (e) { log("回收站清理失败: " + e.message); }
    if (APP_ENGINE === "codex") {
      import("./gw/install-codex.mjs")
        .then((m) => m.reconcileCodexStartup({ home: CFG.home, filesDir: PREFIX ? path.dirname(PREFIX) : "" }))
        .catch((e) => log("Codex 安装事务启动对账失败: " + (e?.message || e)));
      reconcileAllPendingHistoryTxs().then((r) => {
        if (r?.total) log(`启动对账未决历史事务：共 ${r.total} 个，已收敛 ${r.settled} 个，仍锁定 ${r.remaining} 个`);
      }).catch((e) => log("历史事务启动对账失败: " + (e?.message || e)));
    }
  });
  deferBoot(2100, () => {
    try { startAutoClean(); } catch (e) { log("存储自动清理启动失败: " + e.message); }
  });
  // 启动后校验一次模型名：不在清单里就落到默认（放在 listening 回调内，避免 EADDRINUSE 重复实例修改设置，TLA-P0-2）。
  // 只对【第三方厂商】做 —— 它们对未知模型名可能静默回落，留着会让人以为切成功了；
  // 原生厂商（claude 自己认识模型）与没有清单的厂商一律跳过，别替它改配置。
  deferBoot(2500, async () => {
    try {
      if (PROVIDER.nativeModels) return;
      // 清单要拉几秒：这期间用户切了厂商或选了别的型号，结果就作废（不能拿 A 家清单改 B 家的型号，审查 B27）
      const P0 = PROVIDER, m0 = SETTINGS.model;
      const ms = await fetchModels(true, P0);
      if (PROVIDER !== P0 || PROVIDER.id !== P0.id || SETTINGS.model !== m0) return;
      if (!ms.length || !SETTINGS.model) return;
      if (!ms.some((m) => m.id === SETTINGS.model)) {
        const old = SETTINGS.model;
        updateGlobalModelSettings({ model: ms[0].id, effort: normEffort(ms[0], SETTINGS.effort) }, { rollbackOnFail: false });
        log(`⚠️ 模型 "${old}" 不在 [${PROVIDER.id}] 清单里，已改回 ${SETTINGS.model}`);
      }
    } catch (e) { log(`模型校验失败: ${e.message}`); }
  });
  if (PREFIX) deferBoot(8000, () => { try { compPrefetch(); } catch (e) { log("组件预取失败: " + e.message); } });
});

// 正在跑的 claude 一并带走（整个进程组）：以前只收终端，claude 成了孤儿继续写文件、继续计费（0.6.9 审计 P1-3）。
// 中断记录（run mark）是随时落盘的，重启后照常给「继续」卡
const shutdown = (sig) => {
  try { stopWorkIslandSync(); } catch (e) { log(`[关闭] 停止 WorkIsland 同步失败：${e?.message || e}`); }
  if (trashTimer) { clearInterval(trashTimer); trashTimer = null; }
  for (const t of bootTimers) clearTimeout(t);
  bootTimers.clear();
  for (const r of RUNS.values()) if (r.child && !r.ended) { try { killTree(r.child); } catch { /* 关闭阶段运行子进程可能已退出 */ } }
  if (sig === "SIGTERM") for (const t of TERMS.values()) if (t.alive) { try { killTree(t.child); } catch { /* 关闭阶段终端子进程可能已退出 */ } }
  runShutdown();
  process.exit(0);
};
process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
