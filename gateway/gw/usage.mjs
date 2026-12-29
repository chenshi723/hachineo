// ─────────────────────────────────────────────────────────────────────
//  usage.mjs —— 现役用量统计门面（兼容再导出设备端口、账本与能耗小时起点）
//  说明：~/.claude/projects 下的 jsonl 为现役跨版本兼容会话记录目录，与 agy-usage.mjs 的 brain 记录共同参与补算；
//        本机耗电采样、报表与 LIVE 计时器已独立至 ./energy.mjs，设备命令留在 ./device-ops.mjs。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, LIVE, PATHS, log, tz } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { readLedger } from "./claude.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { ccMem, deviceMcpAcpServer, privCall } from "./device-ops.mjs";
export { ccMem, deviceMcpAcpServer, privCall };
import { energyHourStart, energyReport, energySystem } from "./energy.mjs";
export { energyHourStart };
import { isInjected } from "./integrity.mjs";
import { writeAtomic } from "./statefile.mjs";
import { flushBill, getBillLastBrainBatchId, noteTokenDelta, setBillLastBrainBatchId } from "./providers.mjs";
import {
  USAGE, applyUsageExtraOnlyBackfill, clearUsageLedger, ensureUsageSinceIfEmpty,
  flushUsage, getUsageMeta, getUsageSnapshot, markUsageImportComplete,
  mergeUsageImportQuarters, needsUsageV2Backfill, setUsageOff, usageAdd,
  usageBucket, usageQuarter,
} from "./usage-ledger.mjs";
export { USAGE, flushUsage, usageAdd };
import { usagePort } from "./engine-port.mjs";
import {
  createClaudeTurnCollector,
  parseClaudeJsonlLine,
  parseClaudeSubagentLine,
  readClaudeFileLinesAsync,
  splitUsageTokens,
} from "./usage-jsonl.mjs";

// ── 使用统计账本状态与写盘已下沉至 ./usage-ledger.mjs（唯一写者）；本文件保留延时补算调度与 HTTP 路由 ──
// 0.3.13 前的数据没有 c / mt / st：启动一会儿后从会话记录补上（不动别的数）
let usageBackfillTimer = null;
const capacityBlockedMessage = () => tz("使用统计状态文件触发容量保护上限，已暂停增量记账与补算以防重复计费；请先清空使用统计后自动恢复");

export function stopUsage() {
  if (usageBackfillTimer) { clearTimeout(usageBackfillTimer); usageBackfillTimer = null; }
}
export function startUsage({ force = false } = {}) {
  if (usageBackfillTimer || (!force && !LIVE) || !needsUsageV2Backfill()) return false;
  usageBackfillTimer = setTimeout(() => {
    usageBackfillTimer = null;
    usageImport(true).catch((e) => log("使用统计补算失败：" + e.message));
  }, 20000);
  usageBackfillTimer.unref?.();
  return true;
}
onShutdown("用量补算", stopUsage);
// 单轮流式 token 计量器（兼容历史流式事件格式与子代理 jsonl，边跑边记进当前刻钟；纯 agy ACP 主路径另结合 agy-usage.mjs brain 账本）：
//   跑几个小时的一轮要到结束才显示、全记在结束那个小时；中断 / 被杀的那一轮没有 result，整轮丢掉；
//   result.usage 只算主会话，子代理花的 token 一个都没记（modelUsage 里有，但 --resume 起的进程会把以前几轮也算进去，没法当本轮的用）。
// 主会话：流式事件按 message.id 记见过的最大值，涨多少记多少（message_start 给输入、message_delta 给累计输出，兼容桥常在 delta 才补输入）；
//   result 时和这一轮的 usage 对一次账，流里没看到的（压缩这类不出流事件的请求）补上差额。
// 子代理：流里不带用量，读它自己的记录（<会话>/subagents/agent-*.jsonl，每条 assistant 带 usage），运行中每 30 秒、每轮 result、进程退出时各扫一次。
export function usageMeter(ctx) {
  const add = ctx.add || usageAdd;   // 测试换成收集器
  const seen = new Map(), cur = {}, tot = { i: 0, o: 0, c: 0 };   // tot：主会话上次对账以来流里记了多少
  const subPos = new Map();          // 子代理记录读到哪个字节了
  const t0 = ctx.start || Date.now();
  const bump = (key, u, model, main) => {
    if (!key || !u) return;
    const sp = splitUsageTokens(u);
    const v = { i: sp.totalIn, o: sp.out, c: sp.cache };
    const p = seen.get(key) || { i: 0, o: 0, c: 0, m: model }, d = {};   // 型号跟着请求记：delta 不带型号
    for (const k of ["i", "o", "c"]) if (v[k] > p[k]) { d[k] = v[k] - p[k]; p[k] = v[k]; if (main) tot[k] += d[k]; }
    seen.delete(key); seen.set(key, p);
    if (seen.size > 5000) seen.delete(seen.keys().next().value);
    if (d.i || d.o || d.c) add(d, ctx.sid(), p.m || ctx.model());
  };
  const SUB_CHUNK = 2 << 20;
  function parseSubText(n, from, text) {
    const end = text.lastIndexOf("\n");
    if (end < 0) return false;                         // 半行：等写完
    subPos.set(n, from + Buffer.byteLength(text.slice(0, end + 1)));
    for (const line of text.slice(0, end).split("\n")) {
      if (!line.includes('"usage"') || !line.includes('"assistant"')) continue;
      let e; try { e = JSON.parse(line); } catch { continue; }
      // 消息按时间归轮：本轮开始之后写的才算（以前放宽 5 秒，上一轮收尾慢的子代理会被下一轮再算一遍）
      if (e.type !== "assistant" || !e.message?.id || !(Date.parse(e.timestamp) >= t0)) continue;
      bump(e.message.id, e.message.usage, e.message.model, false);
    }
    return true;
  }
  function scanSubs() {
    const dir = ctx.subDir && ctx.subDir();
    if (!dir) return;
    let names = [];
    try { names = fs.readdirSync(dir).filter((n) => n.endsWith(".jsonl")); } catch { return; }
    for (const n of names) {
      const file = path.join(dir, n);
      let st; try { st = fs.statSync(file); } catch { continue; }
      if (st.mtimeMs < t0 - 5000) continue;        // 以前几轮的子代理
      const from = subPos.get(n) || 0;
      if (st.size <= from) continue;
      let fd = null;
      try {
        fd = fs.openSync(file, "r");
        let pos = from;
        while (pos < st.size) {
          const len = Math.min(SUB_CHUNK, st.size - pos);
          const b = Buffer.alloc(len);
          const got = fs.readSync(fd, b, 0, len, pos);
          if (!got) break;
          const text = b.subarray(0, got).toString("utf8");
          if (!parseSubText(n, pos, text)) {
            if (len < SUB_CHUNK) break;
            // 单行超过 2 MB：跳到下一行起点继续，避免无限卡在半行
            const nl = text.indexOf("\n");
            if (nl < 0) { pos += got; subPos.set(n, pos); continue; }
            pos += Buffer.byteLength(text.slice(0, nl + 1)); subPos.set(n, pos); continue;
          }
          pos = subPos.get(n) || (pos + got);
        }
      } catch { continue; }
      finally { if (fd != null) try { fs.closeSync(fd); } catch { /* 读取会话文件头后释放句柄 */ } }
    }
  }
  let subScanning = false;
  async function scanSubsAsync() {
    if (subScanning) return;
    subScanning = true;
    try {
      const dir = ctx.subDir && ctx.subDir();
      if (!dir) return;
      let names = [];
      try { names = (await fs.promises.readdir(dir)).filter((n) => n.endsWith(".jsonl")); } catch { return; }
      for (const n of names) {
        const file = path.join(dir, n);
        let st; try { st = await fs.promises.stat(file); } catch { continue; }
        if (st.mtimeMs < t0 - 5000) continue;
        let pos = subPos.get(n) || 0;
        if (st.size <= pos) continue;
        let fh = null;
        try {
          fh = await fs.promises.open(file, "r");
          while (pos < st.size) {
            const len = Math.min(SUB_CHUNK, st.size - pos);
            const b = Buffer.alloc(len);
            const { bytesRead } = await fh.read(b, 0, len, pos);
            if (!bytesRead) break;
            const text = b.subarray(0, bytesRead).toString("utf8");
            if (!parseSubText(n, pos, text)) {
              if (len < SUB_CHUNK) break;
              pos += bytesRead; subPos.set(n, pos);
            } else {
              pos = subPos.get(n) || (pos + bytesRead);
            }
            await new Promise((ok) => setImmediate(ok));
          }
        } catch (e) { if (e?.code !== "ENOENT") log(`[usage] 扫描子代理用量文件失败：${e?.message || e}`); }
        finally { if (fh) await fh.close().catch(() => { /* 子代理用量文件扫描后关闭句柄失败，待下次重扫 */ }); }
      }
    } finally { subScanning = false; }
  }
  const timer = setInterval(() => { scanSubsAsync().catch((e) => log(`[usage] 子代理用量轮询失败：${e?.message || e}`)); }, 30000);
  timer.unref?.();
  return {
    feed(ev) {
      const lane = ev.parent_tool_use_id || "";
      if (ev.type === "stream_event") {
        const e = ev.event;
        if (e?.type === "message_start") { cur[lane] = e.message?.id || lane + ":" + Date.now(); bump(cur[lane], e.message?.usage, lane && e.message?.model, !lane); }
        else if (e?.type === "message_delta" && e.usage) bump(cur[lane], e.usage, undefined, !lane);
      } else if (ev.type === "assistant" && ev.message?.id) bump(ev.message.id, ev.message.usage, lane && ev.message.model, !lane);   // 主会话记在 init 报的型号名下（兼容桥回的名字可能不一样）
    },
    result(r, turn) {
      scanSubs();
      const sp = splitUsageTokens(r.usage);
      const all = { i: sp.totalIn, o: sp.out, c: sp.cache };
      const d = turn ? { t: 1 } : {};
      for (const k of ["i", "o", "c"]) { if (all[k] > tot[k]) d[k] = all[k] - tot[k]; tot[k] = 0; }   // 后台任务回报会在同一进程再出一轮 result，各对各的
      if (Object.keys(d).length) add(d, ctx.sid(), ctx.model());
    },
    close() { clearInterval(timer); scanSubs(); },
  };
}
// 用户自己打的字才算一次对话：斜杠命令、命令回显、系统注入的不算
export const usageIsPrompt = (text) => {
  const s = String(text || "").trimStart();
  return !!s && !s.startsWith("/") && !isInjected(s) && !s.startsWith("Caveat: ");
};
const usageText = (content) => typeof content === "string" ? content
  : Array.isArray(content) && !content.some((c) => c && c.type === "tool_result") ? content.filter((c) => c && c.type === "text").map((c) => c.text).join("\n") : "";

/** 从 ~/.claude/projects 下的会话记录补算 since 之前的部分。分叉出来的会话会重复带上原会话的消息，按 uuid / message.id 去重 */
let usageImporting = null;
let usageGen = 0;   // 清空统计时 +1：还在跑的补算按旧世代号丢弃结果，别把清掉的数据写回来（#119-5）
function usageImport(extraOnly) {
  return usageImporting || (usageImporting = (async () => {
    // 此前未记过任何实时数据时（如刚从旧版升级），把补算截点推进到当前，把历史会话里的 ACP 记录一并补齐
    const gen = usageGen;
    const since0 = extraOnly ? getUsageMeta().since : ensureUsageSinceIfEmpty();
    const prep = extraOnly ? { ok: true, wasCleared: false } : await usagePort().prepareBrainImport({
      billLastBatchId: getBillLastBrainBatchId(),
    });
    if (gen !== usageGen || prep?.aborted) {
      log("使用统计：补算期间统计被清空，丢弃这次结果");
      return { ok: false, error: "aborted", files: 0, prompts: 0, aborted: true, message: tz("补算期间使用统计被清空了，这次补算的结果已丢弃。") };
    }
    if (!prep?.ok) {
      const error = prep?.capacityBlocked ? "capacity_blocked"
        : prep?.commitFailed ? "commit_failed"
        : "bootstrap_failed";
      log(`使用统计：补算前准备失败（error=${error}${prep?.phase ? `，phase=${prep.phase}` : ""}）`);
      return {
        ok: false,
        error,
        ...(prep?.phase ? { phase: prep.phase } : {}),
        ...(prep?.capacityBlocked ? { capacityBlocked: true } : {}),
        ...(prep?.commitFailed ? { commitFailed: true } : {}),
        ...(prep?.bootstrapFailed ? { bootstrapFailed: true } : {}),
        ...(prep?.crashedAt ? { crashedAt: prep.crashedAt } : {}),
        files: 0,
        prompts: 0,
        message: prep?.capacityBlocked ? capacityBlockedMessage() : tz("没保存上：存储满了或没有权限"),
      };
    }
    // extraOnly：老数据（v1）补上 c / mt / st 三项，别的照旧（实时记下的、后来删掉的会话也还在）
    const until = usageQuarter(since0);
    const cutoff = extraOnly ? Math.floor(Date.now() / 3600e3) * 3600e3 : since0;
    const quarters = {}, seenU = new Set(), seenTool = new Set(), msgs = new Map();
    const claudeTurnsBySid = new Map(), claudeFiles = new Set(), newClaudeKeys = new Map();
    const addNewTurnKey = (sid, key) => {
      let arr = newClaudeKeys.get(sid);
      if (!arr) { arr = []; newClaudeKeys.set(sid, arr); }
      arr.push(key);
    };
    let files = 0, prompts = 0;
    let dirs = [];
    try { dirs = fs.readdirSync(PATHS.projects); } catch (e) { if (e?.code !== "ENOENT") log(`[usage] 扫描项目目录汇总用量失败：${e?.message || e}`); }
    for (const d of dirs) {
      let list = [];
      try { list = fs.readdirSync(path.join(PATHS.projects, d)).filter((f) => f.endsWith(".jsonl")); } catch { continue; }
      for (const f of list) {
        files++;
        const sid = f.slice(0, -6);
        if (!extraOnly) claudeFiles.add(sid);
        const hasBrain = !extraOnly && usagePort().hasBrainTranscript(sid);
        const knownKeys = !extraOnly ? usagePort().getClaudeTurns(sid) : null;
        const fileTurns = createClaudeTurnCollector();
        let pending = null;            // 刚收到一条提问、还没见到回复：第一条回复的模型算这一轮的
        let lineIdx = 0;
        await readClaudeFileLinesAsync(path.join(PATHS.projects, d, f), (line, _off, skipped) => {
          lineIdx++;
          if (skipped || !line) return;
          const rec = parseClaudeJsonlLine(line, lineIdx);
          if (!rec) return;
          if (!extraOnly && rec.kind === "assistant" && rec.turn) fileTurns.add(rec.turn);
          if (!(rec.tsMs < cutoff)) return;
          const q = usageQuarter(rec.tsMs);
          if (rec.kind === "user") {
            if (rec.uuid && seenU.has(rec.uuid)) return;
            if (!usageIsPrompt(usageText(rec.content))) return;
            if (rec.uuid) seenU.add(rec.uuid);
            if (knownKeys && knownKeys.has(rec.userKey)) return;
            if (knownKeys) addNewTurnKey(sid, rec.userKey);
            const b = usageBucket(quarters, q);
            b.m++; prompts++;
            if (rec.sessionId && !b.s.includes(rec.sessionId) && b.s.length < 200) b.s.push(rec.sessionId);
            pending = b;
          } else if (rec.kind === "assistant" && rec.rawModel) {
            const modelName = extraOnly ? rec.rawModel : rec.model;
            if (pending) { pending.t++; pending.md[modelName] = (pending.md[modelName] || 0) + 1; pending = null; }
            for (const tid of rec.toolIds) {
              if (!seenTool.has(tid)) {
                seenTool.add(tid);
                const tlKey = "tl:" + tid;
                if (!knownKeys || !knownKeys.has(tlKey)) {
                  if (knownKeys) addNewTurnKey(sid, tlKey);
                  usageBucket(quarters, q).tl++;
                }
              }
            }
            // 同一条回复流式拆成好几行、每行都带 usage：按 message.id 只算一次（取最后一行的）；旧版 ACP 记录没有 m.id 时用行 uuid 去重
            if (rec.turn && !hasBrain) {
              const aKey = "a:" + rec.turn.id;
              if (!knownKeys || !knownKeys.has(aKey)) {
                if (knownKeys) addNewTurnKey(sid, aKey);
                msgs.set(rec.turn.id, [q, rec.turn, modelName, rec.sessionId || sid]);
              }
            }
          }
        }, { isAborted: () => gen !== usageGen });
        if (!extraOnly && fileTurns.size) {
          claudeTurnsBySid.set(sid, fileTurns.toArray());
        }
        // 子代理的 token 记在 <会话>/subagents/*.jsonl：实时统计（usageMeter 的 scanSubs）算它们，补算也要算，不然历史偏低（审查 B29）。
        // 只算 token；提问数、轮数、工具数照旧只看主会话
        const sub = path.join(PATHS.projects, d, sid, "subagents");
        let subs = [];
        try { subs = fs.readdirSync(sub).filter((x) => x.endsWith(".jsonl")); } catch { /* 无子代理目录按空列表跳过 */ }
        for (const sf of subs) {
          await readClaudeFileLinesAsync(path.join(sub, sf), (line, _off, skipped) => {
            if (skipped || !line) return;
            const rec = parseClaudeSubagentLine(line);
            if (!rec || !(rec.tsMs < cutoff)) return;
            const subKey = "sub:" + rec.id;
            if (!knownKeys || !knownKeys.has(subKey)) {
              if (knownKeys) addNewTurnKey(sid, subKey);
              msgs.set(rec.id, [usageQuarter(rec.tsMs), rec.turn, extraOnly ? rec.rawModel : rec.model, rec.sessionId || sid]);
            }
          }, { isAborted: () => gen !== usageGen });
        }
      }
    }
    for (const [q, turn, model, sid] of msgs.values()) {
      const b = usageBucket(quarters, q);
      const i = turn.in + turn.cache, o = turn.out;
      b.i += i; b.o += o; b.c += turn.cache;
      if (model) b.mt[model] = (b.mt[model] || 0) + i + o;
      if (sid) b.st[sid] = (b.st[sid] || 0) + i + o;
    }
    if (gen !== usageGen) {
      log("使用统计：补算期间统计被清空，丢弃这次结果");
      return { ok: false, error: "aborted", files, prompts: 0, aborted: true, message: tz("补算期间使用统计被清空了，这次补算的结果已丢弃。") };
    }
    if (extraOnly) {
      if (!applyUsageExtraOnlyBackfill(quarters)) {
        return { ok: false, error: "write_failed", phase: "usage", files, prompts: 0, message: tz("没保存上：存储满了或没有权限") };
      }
      log("使用统计：给老数据补上了缓存命中、按型号与按会话的 token");
      return { ok: true, files, prompts: 0 };
    }
    // Step 1 增量合并：交由 usage-ledger 唯一写者合并，绝不删旧桶
    mergeUsageImportQuarters(until, quarters);
    usagePort().recordClaudeTurns(newClaudeKeys);

    // Step 2：brain/*/.system_generated/logs/transcript.jsonl 全量对账补回
    const brainRes = await usagePort().importBrainHistory({
      claudeTurnsBySid,
      claudeFiles,
      cutoff,
      wasCleared: prep.wasCleared,
      isAborted: () => gen !== usageGen,
      billAdd: noteTokenDelta,
      billLastBatchId: getBillLastBrainBatchId(),
      setBillLastBatchId: setBillLastBrainBatchId,
    });
    if (gen !== usageGen || brainRes?.aborted) {
      log("使用统计：补算期间统计被清空，丢弃这次结果");
      return { ok: false, error: "aborted", files, prompts: 0, aborted: true, message: tz("补算期间使用统计被清空了，这次补算的结果已丢弃。") };
    }
    if (!brainRes || brainRes.ok === false || brainRes.capacityBlocked || brainRes.commitFailed || brainRes.bootstrapFailed) {
      const error = brainRes?.capacityBlocked ? "capacity_blocked"
        : brainRes?.commitFailed ? "commit_failed"
        : brainRes?.bootstrapFailed ? "bootstrap_failed"
        : "commit_failed";
      const phase = brainRes?.phase || (brainRes?.capacityBlocked ? "state" : undefined);
      log(`使用统计：补算提交失败（error=${error}${phase ? `，phase=${phase}` : ""}）`);
      return {
        ok: false,
        error,
        ...(phase ? { phase } : {}),
        ...(brainRes?.capacityBlocked ? { capacityBlocked: true } : {}),
        ...(brainRes?.commitFailed ? { commitFailed: true } : {}),
        ...(brainRes?.bootstrapFailed ? { bootstrapFailed: true } : {}),
        ...(brainRes?.crashedAt ? { crashedAt: brainRes.crashedAt } : {}),
        files,
        prompts,
        ...(brainRes ? { brain: brainRes } : {}),
        message: brainRes?.capacityBlocked ? capacityBlockedMessage() : tz("没保存上：存储满了或没有权限"),
      };
    }

    // Step 3：严格按序确认账本与状态落盘，最后写入 imported 完成标记（失败时保留先前 imported）
    if (!flushUsage(true)) {
      log("使用统计：补算落盘 USAGE 失败，保留之前的 imported 状态");
      return {
        ok: false,
        error: "write_failed",
        phase: "usage",
        files,
        prompts,
        ...(brainRes ? { brain: brainRes } : {}),
        message: tz("没保存上：存储满了或没有权限"),
      };
    }
    if (!flushBill(false)) {
      log("使用统计：补算落盘 BILL 失败，保留之前的 imported 状态");
      return {
        ok: false,
        error: "write_failed",
        phase: "bill",
        files,
        prompts,
        ...(brainRes ? { brain: brainRes } : {}),
        message: tz("没保存上：存储满了或没有权限"),
      };
    }
    if (!usagePort().flushUsageState(false)) {
      const cap = usagePort().isCapacityBlocked?.() === true;
      log("使用统计：补算落盘 agy 状态失败，保留之前的 imported 状态");
      return {
        ok: false,
        error: cap ? "capacity_blocked" : "write_failed",
        phase: "state",
        ...(cap ? { capacityBlocked: true } : {}),
        files,
        prompts,
        ...(brainRes ? { brain: brainRes } : {}),
        message: cap ? capacityBlockedMessage() : tz("没保存上：存储满了或没有权限"),
      };
    }
    if (gen !== usageGen) {
      log("使用统计：补算期间统计被清空，丢弃这次结果");
      return { ok: false, error: "aborted", files, prompts: 0, aborted: true, message: tz("补算期间使用统计被清空了，这次补算的结果已丢弃。") };
    }
    if (!markUsageImportComplete(Date.now())) {
      log("使用统计：补算写入 imported 完成标记失败，保留之前的 imported 状态");
      return {
        ok: false,
        error: "write_failed",
        phase: "imported",
        files,
        prompts,
        ...(brainRes ? { brain: brainRes } : {}),
        message: tz("没保存上：存储满了或没有权限"),
      };
    }
    log(`使用统计：从 ${files} 个会话记录补算了 ${prompts} 条消息` + (brainRes?.addedUsageSteps ? `，brain 补算 ${brainRes.addedUsageSteps} 步` : ""));
    return { ok: true, files, prompts, ...(brainRes ? { brain: brainRes } : {}) };
  })().finally(() => { usageImporting = null; }));
}

// ── 路由：/api/ledger /api/usage /api/usage/ /api/energy /api/energy/system ──
export async function routeUsage(req, res, u, p) {
  if (req.method === "GET" && p === "/api/ledger") {
    try { return sendJson(res, 200, { items: readLedger(Number(u.searchParams.get("n")) || 100) }); }
    catch (e) { return sendJson(res, 500, { message: e.code || e.message }); }
  }
  // ── 使用统计（登录路由已独立至 login.mjs / agy，Shizuku 提权路由已独立至 priv.mjs）──
  if (req.method === "GET" && p === "/api/usage") {
    try { usagePort().recoverPendingBrainJournal(); } catch (e) { log("[usage] 恢复未完成记账批次失败：" + (e?.message || e)); }
    const capacityBlocked = usagePort().isCapacityBlocked?.() === true;
    return sendJson(res, 200, {
      ...getUsageSnapshot(u.searchParams.get("detail")),
      importing: !!usageImporting,
      now: Date.now(),
      ...(capacityBlocked ? { capacityBlocked: true, capacityBlockedMessage: capacityBlockedMessage() } : {}),
    });
  }
  if (req.method === "POST" && p.startsWith("/api/usage/")) {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const op = p.slice(11);
    if (op === "import") {
      const r = await usageImport();
      return sendJson(res, r.ok || r.aborted ? 200 : 500, r);
    }
    if (op === "set") {
      const r = setUsageOff(b.off);
      if (!r.ok) return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
      return sendJson(res, 200, { ok: true, off: r.off });
    }
    if (op === "clear") {
      usageGen++;                  // 旧补算的结果作废（#119-5）
      const cleared = clearUsageLedger({ all: !!b.all, from: b.from, to: b.to });
      if (!cleared.ok) {
        if (cleared.error === "bad range") return sendJson(res, 400, { error: "bad range" });
        return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
      }
      if (b.all) {
        usagePort().advanceBrainToEof({
          clearedAt: cleared.clearedAt,
          prevUsage: cleared.prevUsage,
          billLastBatchId: getBillLastBrainBatchId(),
        });
        if (!usagePort().flushUsageState(true)) {
          return sendJson(res, 500, { ok: false, error: "write_failed", phase: "state", message: tz("没保存上：存储满了或没有权限") });
        }
      }
      return sendJson(res, 200, { ok: true });
    }
    // 导出目录被换成软链、或里面放了同名软链：不跟着写到别处（11-03 审查 L-1，同 profile.saveExport）
    const writeExport = (name, data) => {
      const base = process.env.CCAPP_SHARED && fs.existsSync(process.env.CCAPP_SHARED) ? process.env.CCAPP_SHARED : CFG.home;
      const dir = path.join(base, "exports");
      fs.mkdirSync(dir, { recursive: true });
      if (fs.lstatSync(dir).isSymbolicLink()) return sendJson(res, 400, { error: "bad dir" });
      const file = path.join(dir, name);
      // 临时文件 + fsync + 换名：直接 O_TRUNC 写失败会把上一次的导出也毁掉（197-9.9）；权限 0600（199-3-02）。
      // 导出目录里有人放了同名软链接：不跟过去写（换名会替换链接本身，先挡下来）
      try { if (fs.lstatSync(file).isSymbolicLink()) return sendJson(res, 400, { error: "bad target" }); }
      catch (e) {
        if (e?.code !== "ENOENT") {
          log(`[usage] 检查导出目标失败（${name}）：${e?.message || e}`);
          return sendJson(res, 500, { error: "write failed" });
        }
      }
      if (!writeAtomic(file, data, { mode: 0o600 })) return sendJson(res, 500, { error: "write failed" });
      return sendJson(res, 200, { ok: true, file });
    };
    // 月报图片：前端画好的 PNG 落到导出目录，再交给「保存到」/ 分享
    if (op === "card") {
      const name = String(b.name || ""), data = Buffer.from(String(b.data || ""), "base64");
      if (!/^[\w.-]+\.png$/.test(name) || data.length < 100 || data.readUInt32BE(0) !== 0x89504e47) return sendJson(res, 400, { error: "bad image" });
      return writeExport(name, data);
    }
    // 导出 CSV：前端按本地时区汇总好的逐日表，落到同一个导出目录
    if (op === "csv") {
      const name = String(b.name || ""), text = String(b.text || "");
      if (!/^[\w.-]+\.csv$/.test(name) || !text || text.length > 4e6) return sendJson(res, 400, { error: "bad csv" });
      return writeExport(name, "\ufeff" + text);   // 带 BOM，表格软件才认得出中文
    }
    return sendJson(res, 404, { error: "unknown op" });
  }
  // ── 内存管家 ──
  if (req.method === "GET" && p === "/api/energy") return sendJson(res, 200, await energyReport(u.searchParams.get("view") || "hour"));
  if (req.method === "POST" && p === "/api/energy/system") return sendJson(res, 200, await energySystem());
  return NEXT;
}
