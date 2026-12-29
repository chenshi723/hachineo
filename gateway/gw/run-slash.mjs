// ─────────────────────────────────────────────────────────────────────
//  run-slash.mjs —— Codex 本地斜杠命令分发与 Git 差异辅助（L3）
//
//  仅通过 engine-port.mjs / engine-catalog.mjs 与端口协同，严禁静态导入 codex-*（规则 #5）。
// ─────────────────────────────────────────────────────────────────────
import { CFG, LAST_LANG, tz } from "./config.mjs";
import { git, gitPrivate } from "./git-exec.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { authPort, poolPort, turnPort, usagePort } from "./engine-port.mjs";
import { scanCodexLocal } from "./engine-catalog.mjs";
import { latestContextTokens } from "./transcript.mjs";
import { findSessionFile } from "./sessions.mjs";
import { rewindLastNTurns } from "./session-fork.mjs";
import { cwdForItem } from "./sessmodel.mjs";

export const CODEX_SLASH_RE = /^\/(compact|undo|plan|diff|review|mcp|skills|status|init)(?:\s+([\s\S]*))?$/i;
export const UI_SESSION_CMD_RE = /^\/(clear|new)$/i;

async function execGitDiff(cwd) {
  const en = typeof LAST_LANG === "string" && LAST_LANG.startsWith("en");
  if (!cwd || gitPrivate(cwd)) {
    return en ? "Cannot inspect git diff in a protected directory." : "受保护目录不允许直接执行 `/diff`。";
  }
  const top = await git(cwd, ["rev-parse", "--show-toplevel"], { safeEnv: true, timeout: 5000, max: 64 << 10 });
  if (top.code !== 0) {
    const raw = (top.err || "").trim();
    return /not a git repository/i.test(raw)
      ? (en ? "Current workspace is not a Git repository, so `/diff` cannot compare changes here." : "当前目录不是 Git 仓库，没法直接对比改动。想看文件变化对比，需要先在这个项目里初始化 Git 仓库。")
      : `${en ? "git diff failed: " : "查看改动失败："}${raw.split("\n")[0].slice(0, 200)}`;
  }
  const root = top.out.trim();
  if (!root || gitPrivate(root)) {
    return en ? "Cannot inspect git diff in a protected directory." : "受保护目录不允许直接执行 `/diff`。";
  }
  const [st, df] = await Promise.all([
    git(cwd, ["diff", "--stat"], { safeEnv: true, timeout: 8000, max: 512 << 10 }),
    git(cwd, ["diff"], { safeEnv: true, timeout: 8000, max: 512 << 10 }),
  ]);
  if (st.code !== 0 && df.code !== 0) {
    const raw = (st.err || df.err).trim();
    return /not a git repository/i.test(raw)
      ? (en ? "Current workspace is not a Git repository, so `/diff` cannot compare changes here." : "当前目录不是 Git 仓库，没法直接对比改动。想看文件变化对比，需要先在这个项目里初始化 Git 仓库。")
      : `${en ? "git diff failed: " : "查看改动失败："}${raw.split("\n")[0].slice(0, 200)}`;
  }
  if (!df.out.trim() && !st.out.trim()) return en ? "No unstaged workspace changes." : "当前工作区没有未暂存的改动。";
  const body = df.out.length > 20000 ? `${df.out.slice(0, 20000)}\n... (truncated)` : df.out;
  return [st.out.trim(), body ? `\`\`\`diff\n${body.trimEnd()}\n\`\`\`` : ""].filter(Boolean).join("\n\n");
}

export async function handleCodexSlashCommand({ cmd, arg, run, item, sid0, pdef0, P, KEY, emit, execIntent, finishLocalRun, runPort }) {
  const doneLocal = (text, extra = {}) => ({
    handled: true,
    result: finishLocalRun(run, { localCommand: cmd, resultText: text, durationMs: Date.now() - run.startedAt, costUsd: 0, ...extra }),
  });
  const failLocal = (msg) => { emit({ type: "error", message: msg }); return doneLocal("", { failed: true }); };
  if (cmd === "compact") {
    if (!run.sessionId) return doneLocal("No active Codex session to compact.");
    const cwd = cwdForItem(item, run.sessionId);
    if (typeof cwd !== "string") return failLocal(String(cwd?.lost || "workspace unavailable"));
    const trigger = run.auto || "manual";
    let preCtx = Number(run.preCompactCtx) || 0;
    if (preCtx <= 0) {
      const sf = findSessionFile(run.sessionId, cwd);
      if (sf) try { preCtx = Number(await latestContextTokens(sf.file)) || 0; } catch { /* 读取上下文失败按 0 跳过 */ }
    }
    if (run.ended || run.aborted) return run.ended ? { handled: true } : doneLocal("", { aborted: true });
    emit({ type: "compacting", trigger });
    const abortCtrl = new AbortController();
    run.preSpawn = false;
    run.cancelCodex = run.cancelAcp = () => abortCtrl.abort();
    let cr;
    try {
      cr = await poolPort().compactThread?.({
        sessionId: run.sessionId, cwd, provider: P, providerId: P.id,
        model: execIntent(item, { sid0, pdef0, P }).model, apiKey: KEY || "", arg, preCompactCtx: preCtx,
        signal: abortCtrl.signal, isAborted: () => Boolean(run.aborted),
      });
    } finally { run.cancelCodex = run.cancelAcp = null; }
    if (run.ended || run.aborted) return run.ended ? { handled: true } : doneLocal("", { aborted: true });
    if (!cr?.ok) return failLocal(String(cr?.error || "Codex compact failed"));
    const postCtx = cr.post != null && Number.isFinite(Number(cr.post)) && Number(cr.post) > 0 ? Math.round(Number(cr.post)) : null;
    const isEst = postCtx !== null && Boolean(cr.estimated === true || cr.usageSource === "estimated");
    emit({ type: "compacted", trigger, ...(preCtx > 0 ? { pre: preCtx } : {}), ...(postCtx !== null ? { post: postCtx, ...(isEst ? { estimated: true } : {}) } : {}) });
    turnPort().releaseIdleGate?.(run.sessionId);
    return doneLocal(cr.summary || "");
  }
  if (cmd === "undo") {
    if (!run.sessionId) return doneLocal("No active Codex session to undo.");
    const trimmed = String(arg || "").trim();
    if (trimmed && !/^\d+$/.test(trimmed)) return failLocal(tz("撤回轮数必须为正整数。"));
    const n = trimmed ? Number.parseInt(trimmed, 10) : 1;
    if (!Number.isInteger(n) || n < 1) return failLocal(tz("撤回轮数必须为正整数。"));
    const res = await rewindLastNTurns(run.sessionId, n, { exemptRunId: run.id });
    if (!res?.ok) return failLocal(String(res?.message || res?.error || "Codex undo failed"));
    return doneLocal(`Rewound last ${res.turnsRemoved || n} turn(s).`);
  }
  if (cmd === "plan") {
    if (arg) return { handled: false, overrideText: arg, forcePlanMode: true };
    const next = (run.permMode || SETTINGS.permissionMode || "default") === "plan" ? "default" : "plan";
    const r = runPort.setPermMode(next);
    return doneLocal(`Plan Mode: ${(r?.mode || next) === "plan" ? "ON" : "OFF"} (mode=${r?.mode || next}).`);
  }
  if (cmd === "diff") {
    const cwd = cwdForItem(item, run.sessionId);
    return typeof cwd === "string" ? doneLocal(await execGitDiff(cwd)) : failLocal(String(cwd?.lost || "workspace unavailable"));
  }
  if (cmd === "mcp") {
    if (/^reload$/i.test(arg)) { try { await poolPort().reloadMcpServers?.(); } catch { /* 刷新失败仍输出本地列表 */ } }
    const byName = new Map((scanCodexLocal(CFG.home).mcp || []).map((m) => [m.name, { name: m.name, transport: m.transport || "stdio", status: m.status || "configured" }]));
    for (const s of poolPort().mcpManager?.()?.getCachedStatus?.()?.servers || []) byName.set(s.name, { name: s.name, transport: byName.get(s.name)?.transport || "stdio", status: s.status || "running" });
    const rows = [...byName.values()].map((m) => `- **${m.name}** (${m.transport}) — ${m.status}`);
    return doneLocal(rows.length ? rows.join("\n") : "No MCP servers configured.");
  }
  if (cmd === "skills") {
    const cwd = cwdForItem(item, run.sessionId);
    const rows = (poolPort().discoverSkills?.({ cwd: typeof cwd === "string" ? cwd : CFG.workspace }) || []).map((s) => `- **${s.name}** [${s.scope}]${s.description ? ` — ${s.description}` : ""}`);
    return doneLocal(rows.length ? rows.join("\n") : "No Codex skills discovered.");
  }
  if (cmd === "status") {
    const ei = execIntent(item, { sid0, pdef0, P });
    let acct = null;
    try { acct = await authPort().readAccountStatus?.(); } catch { /* 端口未实现时忽略 */ }
    const rl = usagePort().getLastRateLimits?.() || null;
    const lines = [
      `- Engine: codex (epoch=${poolPort().getEngineEpoch?.() || 1})`,
      `- Provider: ${P.id}`,
      `- Model: ${ei.model || "(default)"}${ei.effort ? ` · effort=${ei.effort}` : ""}`,
      `- Permission Mode: ${run.permMode || SETTINGS.permissionMode || "default"}`,
      `- Auth: ${acct ? `${acct.authMode || (acct.loggedIn ? "chatgpt" : "none")}${acct.email ? ` (${acct.email})` : ""}` : "unknown"}`,
      ...(rl?.rateLimits?.primary ? [`- Rate Limit (5h): ${rl.rateLimits.primary.usedPercent ?? 0}%`] : []),
    ];
    return doneLocal(lines.join("\n"));
  }
  if (cmd === "review") return { handled: false, overrideText: arg ? `Review the requested changes (${arg}). Inspect git diff and report bugs, security risks, regressions, and concrete fixes.` : "Review the current workspace git diff and report bugs, security risks, regressions, and concrete fixes.", forcePlanMode: false };
  if (cmd === "init") return { handled: false, overrideText: "Inspect this project workspace and create or update AGENTS.md with concise build, test, and architecture guidelines.", forcePlanMode: false };
  return { handled: false };
}
