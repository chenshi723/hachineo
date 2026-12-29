import fs from "node:fs";
import path from "node:path";
import { LAST_LANG, log, tr, tz } from "./config.mjs";
import { isInjected } from "./integrity.mjs";
export { findLineOffset, lineHas } from "./transcript-locator.mjs";

/** 一次 API 调用的【提示词总量】= 那一刻的上下文占用（未命中缓存 + 命中缓存 + 写入缓存） */
export const promptTokens = (u) => u
  ? (u.input_tokens || 0) + (u.cache_read_input_tokens || 0) + (u.cache_creation_input_tokens || 0)
  : 0;

// ── 读会话记录：分页翻 transcript、子代理 ─────────────────────────────
const MAX_ASSISTANT_TEXT = 200000;   // 单条回复最多交给前端这么多字（195-Q.10）

/** 工具参数里的长字符串截短 —— 历史里一个 Write 工具能带几百 KB 的文件内容，
 *  原样回传只会把界面拖死；摘要（command / file_path …）用不到那么长。 */
function clipInput(v, depth = 0) {
  if (typeof v === "string") return v.length > 2000 ? v.slice(0, 2000) + `…（共 ${v.length} 字）` : v;
  if (!v || typeof v !== "object" || depth > 4) return v;
  if (Array.isArray(v)) return v.slice(0, 50).map((x) => clipInput(x, depth + 1));
  const o = {};
  for (const k of Object.keys(v)) o[k] = clipInput(v[k], depth + 1);
  return o;
}

/** 会话的子代理记录：<会话>/subagents/agent-*.meta.json 里的 toolUseId → 对应 agent-*.jsonl */
export function agentFilesOf(sessionFile) {
  const dir = path.join(sessionFile.replace(/\.jsonl$/, ""), "subagents"), m = new Map();
  let names; try { names = fs.readdirSync(dir); } catch { return m; }
  for (const n of names) {
    if (!n.endsWith(".meta.json")) continue;
    try {
      const j = JSON.parse(fs.readFileSync(path.join(dir, n), "utf8"));
      const f = path.join(dir, n.replace(/\.meta\.json$/, ".jsonl"));
      if (j.toolUseId && fs.existsSync(f)) m.set(String(j.toolUseId), f);
    } catch { /* 子代理 meta 文件尚未写完或损坏，跳过该条目 */ }
  }
  return m;
}

/** 单条记录里的数组元素坏了（null、数字、被改成对象）不能带崩整页：只认对象块 */
const blocksOf = (c) => (Array.isArray(c) ? c.filter((x) => x && typeof x === "object") : []);

/** 线性时间检测文本中是否已含 @图片路径（含带空格引号形态 @"..."），避免 @\/\S+ 在大量 @/ 重复时 O(N²) ReDoS（FZ-P1-2） */
const IMG_EXT_END_RE = /\.(?:png|jpe?g|jfif|gif|webp|bmp|avif|heic|heif|hif)$/i;
const IMG_AT_ANCHORED_RE = /^@\/\S+\.(?:png|jpe?g|jfif|gif|webp|bmp|avif|heic|heif|hif)(?=$|[\s"'`),;，。；：、!?）\]}》」】]|\.(?=$|[\s"'`),;，。；：、!?）\]}》」】]))/i;
export function hasImageAtRef(x) {
  if (typeof x !== "string" || !x.includes("@")) return false;
  // 1) 引号形态 @"..."：线性扫描每对引号（不跨行，识别转义）
  let pos = 0;
  while (pos < x.length) {
    const i = x.indexOf('@"/', pos);
    if (i < 0) break;
    let j = i + 3;
    let closed = false;
    while (j < x.length) {
      const ch = x[j];
      if (ch === "\r" || ch === "\n") break;
      if (ch === "\\" && j + 1 < x.length) { j += 2; continue; }
      if (ch === '"') { closed = true; break; }
      j++;
    }
    if (closed) {
      const inner = x.slice(i + 2, j);
      if (inner.length > 1 && !/[<>`]/.test(inner) && IMG_EXT_END_RE.test(inner)) return true;
    }
    pos = j + 1;
  }
  // 2) 非引号形态 @/path.png：按空白切分不重叠 token，在每个含 @/ 的 token 内做锚定匹配（总复杂度 O(N)）
  const tokRe = /\S+/g;
  let m;
  while ((m = tokRe.exec(x)) !== null) {
    const tok = m[0];
    const at = tok.indexOf("@/");
    if (at >= 0 && IMG_AT_ANCHORED_RE.test(tok.slice(at))) return true;
  }
  return false;
}

const THINK_TAG_HINT_RE = /<(?:think|thinking|thought)>/i;
const THINK_OPEN_TAGS = [["<think>", /<\/think>/i], ["<thinking>", /<\/thinking>/i], ["<thought>", /<\/thought>/i]];

/** 与实时流 createThinkTagSplitter 同口径拆出前导 <think>/<thinking>/<thought>（成对匹配，绝不误拆正文与代码块内标签） */
function splitInlineThinkText(raw) {
  if (typeof raw !== "string" || !raw || !THINK_TAG_HINT_RE.test(raw)) return [{ kind: "text", text: raw }];
  const parts = [];
  let pos = 0, trimLeadingNl = false;
  while (pos < raw.length) {
    let wsEnd = pos;
    while (wsEnd < raw.length && /[\s\ufeff]/.test(raw[wsEnd])) wsEnd++;
    if (wsEnd === raw.length) {
      if (!trimLeadingNl) parts.push({ kind: "text", text: raw.slice(pos) });
      break;
    }
    const low = raw.slice(wsEnd, wsEnd + 10).toLowerCase();
    const matched = raw[wsEnd] === "<" ? THINK_OPEN_TAGS.find(([open]) => low.startsWith(open)) : null;
    if (!matched) {
      const rest = raw.slice(pos);
      const out = trimLeadingNl ? rest.replace(/^[\r\n]+/, "") : rest;
      if (out) parts.push({ kind: "text", text: out });
      break;
    }
    const afterOpen = raw.slice(wsEnd + matched[0].length);
    const cm = matched[1].exec(afterOpen);
    if (!cm) {
      if (afterOpen.trim()) parts.push({ kind: "thinking", text: afterOpen });
      break;
    }
    const body = afterOpen.slice(0, cm.index);
    if (body.trim()) parts.push({ kind: "thinking", text: body });
    pos = wsEnd + matched[0].length + cm.index + cm[0].length;
    trimLeadingNl = true;
  }
  return parts;
}

/** transcript 的一行 → 0..n 条可渲染的消息 */
export function transcriptItems(ev, opts = null) {
  const out = [];
  if (!ev || ev.isSidechain || ev.isMeta) return out;
  const maxAsstText = (opts && typeof opts.maxAssistantText === "number" && opts.maxAssistantText > 0) ? opts.maxAssistantText : MAX_ASSISTANT_TEXT;
  // 钩子往上下文里塞的话（SessionStart / UserPromptSubmit…）：界面折叠显示原文（实时那边见 stream.mjs 的 hookContext）
  if (ev.type === "attachment" && ev.attachment?.type === "hook_additional_context") {
    const c = ev.attachment.content, text = (Array.isArray(c) ? c.join("\n") : String(c ?? "")).slice(0, 20000);
    if (text.trim()) out.push({ role: "hookctx", event: String(ev.attachment.hookEvent || ev.attachment.hookName || "").slice(0, 60), text, ...(ev.uuid ? { eventUuid: ev.uuid } : {}) });
    return out;
  }
  if (ev.type === "user") {
    // 压缩处：带上 uuid，界面画成章节分隔（第几章、题名由路由按脉络索引补上），脉络页跳转也靠它落地
    if (ev.isCompactSummary) { out.push({ role: "note", text: tr(LAST_LANG, tz("（此前的对话已被压缩成摘要）")), compact: true, uuid: ev.uuid || null }); return out; }
    const c = ev.message?.content;
    if (typeof c === "string") {
      if (c && !isInjected(c)) out.push({ role: "user", text: c, uuid: ev.uuid || null });
    } else if (Array.isArray(c)) {
      const blocks = blocksOf(c);
      const texts = blocks.filter((x) => x.type === "text" && typeof x.text === "string" && x.text && !isInjected(x.text)).map((x) => x.text);
      // 「图片随消息发」时原话里已有 @图片路径（含带空格引号形态），不再补一行 [图片]
      if (blocks.some((x) => x.type === "image") && !texts.some(hasImageAtRef)) texts.push("[图片]");
      if (texts.length) out.push({ role: "user", text: texts.join("\n"), uuid: ev.uuid || null });
      for (const r of blocks) {
        if (r.type !== "tool_result") continue;
        let t = "";
        if (typeof r.content === "string") t = r.content;
        else if (Array.isArray(r.content)) t = r.content.map((x) => (x && x.type === "text" ? String(x.text ?? "") : `[${(x && x.type) || "?"}]`)).join("\n");
        out.push({ role: "tool_result", id: r.tool_use_id, ok: !r.is_error, text: String(t).slice(0, 4000), ...(r.cancelled ? { cancelled: true } : {}) });
      }
    }
  } else if (ev.type === "assistant") {
    // 接口报错落成的合成记录（isApiErrorMessage）：不是模型说的话，别混进正常回复里（OBS-005）
    const apiErr = ev.isApiErrorMessage === true;
    const durMs = Number(ev.durationMs ?? ev.message?.durationMs);
    const hasDur = Number.isFinite(durMs) && durMs > 0;
    const isInterrupted = ev.interrupted === true;
    const cBlocks = blocksOf(ev.message?.content);
    if (!apiErr && !isInterrupted && (ev.isCompactNotice === true || (cBlocks.length === 1 && cBlocks[0].type === "text" && typeof cBlocks[0].text === "string" && /^\u4e0a\u4e0b\u6587\u5df2\u538b\u7f29[\uff1a\uff08]/.test(cBlocks[0].text.trim())))) {
      const cmpTxt = String(cBlocks[0]?.text || "").trim();
      if (cmpTxt) out.push({ role: "note", compact: true, text: cmpTxt, uuid: ev.uuid || null });
      return out;
    }
    let emitted = 0;
    for (const c of cBlocks) {
      if (apiErr) {
        if (c.type === "text" && typeof c.text === "string" && c.text) out.push({ role: "note", text: (tr(LAST_LANG, tz("接口报错，不是正常回复：")) + "\n" + c.text).slice(0, 4000) });
        continue;
      }
      if (c.type === "text" && typeof c.text === "string" && c.text) {
        // 单条正文不设上限：重开大会话时整段 renderMd 会把界面卡死（195-Q.10）。留一个很大的顶，超出的标出来
        for (const seg of splitInlineThinkText(c.text)) {
          if (seg.kind === "thinking") {
            out.push({ role: "thinking", text: seg.text.slice(0, 60000), ...(ev.uuid ? { eventUuid: ev.uuid } : {}), ...(hasDur ? { durationMs: durMs } : {}), ...(isInterrupted ? { interrupted: true } : {}) });
            emitted++;
            continue;
          }
          if (!seg.text) continue;
          const over = seg.text.length > maxAsstText;
          const text = over ? seg.text.slice(0, maxAsstText) + "\n\n" + tr(LAST_LANG, tz("（正文太长，只显示前 {n} 字）", { n: maxAsstText })) : seg.text;
          out.push({ role: "assistant", text, uuid: ev.uuid || null, ...(over ? { truncated: true } : {}), ...(hasDur ? { durationMs: durMs } : {}), ...(isInterrupted ? { interrupted: true } : {}) });   // uuid：书签落点
          emitted++;
        }
      }
      else if (c.type === "thinking" && typeof c.thinking === "string" && c.thinking) { out.push({ role: "thinking", text: c.thinking.slice(0, 60000), ...(ev.uuid ? { eventUuid: ev.uuid } : {}), ...(hasDur ? { durationMs: durMs } : {}), ...(isInterrupted ? { interrupted: true } : {}) }); emitted++; }
      else if (c.type === "tool_use" && c.id && c.name) { out.push({ role: "tool_use", id: c.id, name: c.name, input: clipInput(c.input), ...(ev.uuid ? { eventUuid: ev.uuid } : {}), ...(hasDur ? { durationMs: durMs } : {}), ...(isInterrupted ? { interrupted: true } : {}) }); emitted++; }
      else if (c.type === "ag_mark" && (c.name || c.text)) {
        const nm = String(c.name || "agent");
        const st = String(c.status || "done");
        const txt = String(c.text || `← ${nm} ${st === "error" || st === "failed" ? "失败" : st === "stopped" ? "已停止" : "完成"}`);
        out.push({ role: "ag_mark", name: nm, status: st, text: txt, ...(ev.uuid ? { eventUuid: ev.uuid } : {}), ...(hasDur ? { durationMs: durMs } : {}), ...(isInterrupted ? { interrupted: true } : {}) });
        emitted++;
      }
    }
    if (isInterrupted && emitted === 0) {
      out.push({ role: "assistant", text: "", interrupted: true, uuid: ev.uuid || null, ...(hasDur ? { durationMs: durMs } : {}) });
    }
  }
  return out;
}

/** 倒着读时这一行能不能定下「当前上下文用量」：压缩边界（取压缩后的数，没有就是未知，不越过边界拿旧的）
 *  或带用量的主会话回复。定得下返回 { n, estimated, unknown }（n 可能是 null），定不下返回 null */
function contextOf(ev) {
  if (ev.isSidechain || ev.isMeta) return null;
  if (ev.type === "system" && ev.subtype === "compact_boundary") {
    const m = ev.compactMetadata || ev.compact_metadata || {};
    const rawPost = m.postTokens ?? m.post_tokens;
    const post = (typeof rawPost === "number" || (typeof rawPost === "string" && rawPost.trim() !== "")) ? Number(rawPost) : NaN;
    const hasPost = Number.isFinite(post) && post >= 0;
    const estimated = hasPost && Boolean(m.estimated === true || m.usageSource === "estimated");
    return { n: hasPost ? post : null, estimated, unknown: !hasPost };
  }
  if (ev.type === "assistant" && !ev.isApiErrorMessage && ev.message?.model !== "<synthetic>") {
    const u = ev.message?.usage;
    if (u?.context_unknown === true && !(Number(u?.context_tokens) > 0)) return { n: null, estimated: false, unknown: true };
    // ACP 回合把单步真实上下文记在 usage.context_tokens（input_tokens+cache_read 为整轮多步累计统计），优先取它；
    // 旧版未带 message.id 的 ACP 记录曾误把整轮多步累计和写进 context_tokens（动辄 > 1.05M 捅穿进度条），跳过这种脏值
    const explicit = Number(u?.context_tokens);
    const sum = promptTokens(u);
    const legacyDirty = !ev.message?.id && Number.isFinite(explicit) && explicit > 1048576 && explicit === sum;
    if (legacyDirty) return null;
    const n = Number.isFinite(explicit) && explicit > 0 ? explicit : sum;
    if (Number.isFinite(n) && n > 0) return { n, estimated: Boolean(u?.context_estimated === true), unknown: false };
  }
  return null;
}

function turnStatsOf(ev) {
  if (!ev || ev.isSidechain || ev.isMeta) return null;
  if (ev.type === "assistant" && !ev.isApiErrorMessage && !ev.isCompactNotice && ev.message?.model !== "<synthetic>") {
    const d = Number(ev.durationMs ?? ev.message?.durationMs);
    const outTok = Number(ev.message?.usage?.output_tokens ?? ev.usage?.output_tokens);
    return {
      durationMs: Number.isFinite(d) && d > 0 ? Math.round(d) : 0,
      outputTokens: Number.isFinite(outTok) && outTok > 0 ? Math.round(outTok) : 0,
    };
  }
  return null;
}

/** 单遍倒扫尾部，同时提取最新上下文用量与最新一轮统计（durationMs / outputTokens）。
 *  支持按需跳过已由 readSessionPage 命中的字段，消除同一次请求内的重复尾部 I/O 与 JSON.parse。 */
export async function latestTailMeta(file, {
  maxLine = 16 << 20,
  needContext = true,
  needTurnStats = true,
  throwOnOpenError = false,
} = {}) {
  let contextTokens = null, contextEstimated = false, contextUnknown = false, contextDone = !needContext;
  let turnStats = { durationMs: 0, outputTokens: 0 }, turnStatsDone = !needTurnStats;
  if (contextDone && turnStatsDone) return { contextTokens, contextEstimated, contextUnknown, turnStats };
  const CH = 256 * 1024, MAX_SCAN = 12 * 1024 * 1024, MAX_LINE = maxLine;
  let fh;
  if (throwOnOpenError) {
    fh = await fs.promises.open(file, "r");
  } else {
    try { fh = await fs.promises.open(file, "r"); } catch { return { contextTokens, contextEstimated, contextUnknown, turnStats }; }
  }
  try {
    let pos = (await fh.stat()).size, scanned = 0;
    let carry = [], carryLen = 0, carryOver = false;
    const inspect = (line) => {
      if (!line) return false;
      let ev = null; try { ev = JSON.parse(line); } catch { /* 跳过损坏或截断的 jsonl 记录行 */ }
      if (!ev) return false;
      if (!contextDone) {
        const c = contextOf(ev);
        if (c) { contextDone = true; contextTokens = c.n; contextEstimated = !!c.estimated; contextUnknown = !!c.unknown; }
      }
      if (!turnStatsDone) {
        const st = turnStatsOf(ev);
        if (st) { turnStatsDone = true; turnStats = st; }
      }
      return contextDone && turnStatsDone;
    };
    while (pos > 0 && scanned < MAX_SCAN) {
      const start = Math.max(0, pos - CH);
      const chunk = Buffer.alloc(pos - start);
      await fh.read(chunk, 0, chunk.length, start);
      pos = start; scanned += chunk.length;
      let end = chunk.length;
      for (;;) {
        const searchFrom = (carry.length || carryOver) ? end - 1 : end - 2;
        const nl = searchFrom >= 0 ? chunk.lastIndexOf(10, searchFrom) : -1;
        if (nl < 0) {
          if (start > 0) {
            if (!carryOver) {
              carry.push(Buffer.from(chunk.subarray(0, end)));
              carryLen += end;
              if (carryLen > MAX_LINE) { carry = []; carryLen = 0; carryOver = true; }
            }
            break;
          }
          let line = "";
          if (!carryOver && end + carryLen <= MAX_LINE) {
            const parts = carry.length ? [chunk.subarray(0, end), ...carry.slice().reverse()] : [chunk.subarray(0, end)];
            line = Buffer.concat(parts).toString("utf8").trim();
          }
          carry = []; carryLen = 0; carryOver = false;
          if (inspect(line)) return { contextTokens, contextEstimated, contextUnknown, turnStats };
          break;
        }
        const seg = chunk.subarray(nl + 1, end);
        let line = "";
        if (!carryOver && seg.length + carryLen <= MAX_LINE) {
          line = carry.length ? Buffer.concat([seg, ...carry.slice().reverse()]).toString("utf8").trim() : seg.toString("utf8").trim();
        }
        carry = []; carryLen = 0; carryOver = false;
        if (inspect(line)) return { contextTokens, contextEstimated, contextUnknown, turnStats };
        end = nl;
        if (end === 0) break;
      }
    }
    return { contextTokens, contextEstimated, contextUnknown, turnStats };
  } finally {
    await fh.close();
  }
}

/** 会话最新的上下文用量：从尾部倒着找第一行定得下的（正向读一页时页里没有，书签 / 上次读到打开要用，#89）。
 *  最多扫 MAX_SCAN，找不到返回 null；与 readSessionPage 同口径用 carry[] 攒块、超 maxLine 直接丢弃该半行，避免 O(N^2) 拷贝 */
export async function latestContextTokens(file, { maxLine = 16 << 20 } = {}) {
  const r = await latestTailMeta(file, { maxLine, needContext: true, needTurnStats: false, throwOnOpenError: true });
  return r.contextTokens;
}

/** 读取末尾最终一条有效 assistant 记录的 durationMs 与 usage.output_tokens（用于会话切换后恢复底栏统计） */
export async function latestTurnStats(file, { maxLine = 16 << 20 } = {}) {
  const r = await latestTailMeta(file, { maxLine, needContext: false, needTurnStats: true, throwOnOpenError: false });
  return r.turnStats;
}

/** 从 transcript **尾部倒着**读一页消息。
 *
 *  老办法是 readFileSync 整个文件再全量解析 —— 十几 MB 的会话会把网关的事件循环
 *  同步卡住好几秒，期间所有请求（包括正在推流的 SSE）一起排队，这就是"一恢复会话就卡半天"。
 *  现在：异步、按 256KB 块往回读，凑够 limit 条且停在一轮对话的开头（用户消息）就收手。
 *  cursor = 这一页最早那行的字节偏移，下次带 before=cursor 接着往前翻；0 表示到头了。
 *
 *  excludeFrom：正在生成的那一轮由事件总线实时推，这里按时间戳把它剔掉，免得画两遍。
 *  pick(ev)：一行转成哪些条目，默认 transcriptItems（子代理记录全是侧链，要自己转，#71） */
export async function readSessionPage(file, { before = null, limit = 40, excludeFrom = 0, pick = transcriptItems, maxLine = 64 << 20, includeTailMeta = false, orphanHeads = null } = {}) {
  const CH = 256 * 1024, MAX_SCAN = 12 * 1024 * 1024, MAX_LINE = maxLine;
  const wantTailMeta = !!includeTailMeta && before == null;
  const fh = await fs.promises.open(file, "r");
  let pickErrLogged = 0, pickErrSuppressed = 0;
  try {
    const size = (await fh.stat()).size;
    let cursor = before == null ? size : Math.max(0, Math.min(Number(before) || 0, size));
    let pos = cursor, scanned = 0;
    const items = [];
    let trailingOrphanBoundary = false;
    let contextTokens = null, contextEstimated = false, contextUnknown = false, contextDone = false;
    let turnStats = { durationMs: 0, outputTokens: 0 }, turnStatsDone = !wantTailMeta;
    // 跨块的行按片段攒着，凑齐一行再 Buffer.concat：以前每个 256 KB 块都把整条未完成的行拼一遍，
    // 20–64 MB 的单行会退化成平方级拷贝（195-Q.2）。carry 里是新→旧的片段。
    // carryOver：这条行超过单行上限，整条不要（OBS-004：70 MB 单行反向读会吃几百 MB）
    let carry = [], carryLen = 0, carryOver = false;
    const makeResult = (finalCursor, exhausted) => (wantTailMeta
      ? { items, cursor: finalCursor, size, contextTokens, contextEstimated, contextUnknown, contextDone, turnStats, turnStatsDone, tailExhausted: Boolean(exhausted), ...(trailingOrphanBoundary ? { trailingOrphanBoundary: true } : {}) }
      : { items, cursor: finalCursor, size, contextTokens, contextEstimated, contextUnknown, ...(trailingOrphanBoundary ? { trailingOrphanBoundary: true } : {}) });

    const handle = (line, at) => {
      cursor = at;
      let turnStart = false;
      if (line) {
        let ev = null; try { ev = JSON.parse(line); } catch { /* 跳过损坏或截断的 jsonl 记录行 */ }
        // exclude 只防止正文重复渲染，用量与末轮统计仍要从最新的主会话消息取。
        if (ev && !contextDone) {
          const c = contextOf(ev);
          if (c) { contextDone = true; contextTokens = c.n; contextEstimated = !!c.estimated; contextUnknown = !!c.unknown; }
        }
        if (ev && !turnStatsDone) {
          const st = turnStatsOf(ev);
          if (st) { turnStatsDone = true; turnStats = st; }
        }
        if (ev && !(excludeFrom && ev.timestamp && Date.parse(ev.timestamp) >= excludeFrom)) {
          // 一行转不出来（记录坏了、pick 自己出错）只丢这一条，不能让整页历史 500（FIND-023）
          let its = [];
          try { const r = pick(ev); if (Array.isArray(r)) its = r; } catch (e) {
            if (pickErrLogged < 3) { pickErrLogged++; log(`[transcript] 解析单条记录异常：${e?.message || e}`); }
            else pickErrSuppressed++;
          }
          const isOrphanEvent = Boolean(orphanHeads && ev.uuid && orphanHeads.has(ev.uuid));
          const isCarryOnly = (arr) => arr.every((it) => !it || it.role === "tool_result");
          const propagateOrphanIntoTail = () => {
            const visIdx = items.findIndex((it) => it && it.role !== "tool_result");
            if (items.length) items[0] = { ...items[0], orphanHead: true };
            if (visIdx > 0) items[visIdx] = { ...items[visIdx], orphanHead: true };
            if (visIdx >= 0) turnStart = true;
            else trailingOrphanBoundary = true;
          };
          if (its.length) {
            if (isOrphanEvent) {
              its[0] = { ...its[0], orphanHead: true };
              if (isCarryOnly(its)) propagateOrphanIntoTail();
            }
            items.unshift(...its);
            turnStart = turnStart || its[0].role === "user" || isOrphanEvent;
          } else if (isOrphanEvent) {
            // 不可见事件（progress / system / isMeta 等）作为孤立起点时，越过 tool_result 把边界传播给首个真正渲染的可见项（R2-H02 / R3-H02）
            propagateOrphanIntoTail();
          }
        }
      }
      if ((items.length >= limit && turnStart) || items.length >= limit * 4) {
        return makeResult(cursor, cursor === 0 || (size - cursor) >= MAX_SCAN);
      }
      return null;
    };

    outer: while (pos > 0) {
      const start = Math.max(0, pos - CH);
      const chunk = Buffer.alloc(pos - start);
      await fh.read(chunk, 0, chunk.length, start);
      pos = start;
      scanned += chunk.length;
      if (before == null && scanned > MAX_SCAN) {
        contextDone = true;
        turnStatsDone = true;
      }
      let end = chunk.length;   // 这一行在本块里的结尾（不含）

      for (;;) {
        const searchFrom = (carry.length || carryOver) ? end - 1 : end - 2;
        const nl = searchFrom >= 0 ? chunk.lastIndexOf(10, searchFrom) : -1;
        if (nl < 0) {
          if (start > 0) {
            // 整段都是某条跨块行的开头部分：先攒着（它是目前最旧的一段，放在 carry 末尾）
            if (!carryOver) {
              carry.push(Buffer.from(chunk.subarray(0, end)));
              carryLen += end;
              if (carryLen > MAX_LINE) { carry = []; carryLen = 0; carryOver = true; }
            }
            break;
          }
          // 文件头、且这一行没有换行：把攒下的片段拼成完整的一行；超上限的整条跳过
          const over = carryOver || end + carryLen > MAX_LINE;
          const line = over
            ? ""
            : Buffer.concat(carry.length ? [chunk.subarray(0, end), ...carry.slice().reverse()] : [chunk.subarray(0, end)]).toString("utf8").trim();
          carry = []; carryLen = 0; carryOver = false;
          const ret = handle(line, 0);
          if (ret) return ret;
          break outer;
        }
        const seg = chunk.subarray(nl + 1, end);
        let line = "";
        if (!carryOver && seg.length + carryLen <= MAX_LINE)
          line = carry.length ? Buffer.concat([seg, ...carry.slice().reverse()]).toString("utf8").trim() : seg.toString("utf8").trim();
        carry = []; carryLen = 0; carryOver = false;
        const ret = handle(line, start + nl + 1);
        if (ret) return ret;
        if (cursor === 0) break outer;
        end = nl;
        if (end === 0) break;
      }
      if (scanned >= MAX_SCAN && items.length) break;   // 极端大行：先交这一页，别无限往前扫
    }
    const finalCursor = pos === 0 && !carry.length ? 0 : cursor;
    return makeResult(finalCursor, finalCursor === 0 || scanned >= MAX_SCAN);
  } finally {
    if (pickErrSuppressed > 0) log(`[transcript] 解析单条记录其余 ${pickErrSuppressed} 条异常已折叠`);
    await fh.close();
  }
}

/** 从字节位置 after **往后**读一页（脉络跳到某一章用）。
 *  after 不在行首时先跳到下一行开头；凑够 limit 条后停在下一轮对话开头（用户消息）之前 —— 和往前翻一样，
 *  页的边界都落在一轮的开头。一轮里工具调用太多时到 limit*4 就在行边界收页，这时一次调用和它的结果可能分在两页（结果由前端待贴表补上）。
 *  返回 { items, from, next, size }：from 是这一页第一行的偏移（往前翻用 before=from），next 是下一页的起点；next === size 表示到底了。
 *  excludeFrom：时间戳不早于它的行不给（界面里正实时显示的那几轮）。 */
export async function readSessionForward(file, { after = 0, limit = 40, excludeFrom = 0, maxAssistantText, orphanHeads = null, fh: externalFh = null } = {}) {
  const CH = 256 * 1024, MAX_SCAN = 12 * 1024 * 1024;
  const tiOpts = maxAssistantText !== undefined ? { maxAssistantText } : null;
  const fh = externalFh || await fs.promises.open(file, "r");
  let renderErrLogged = 0, renderErrSuppressed = 0;
  try {
    const size = (await fh.stat()).size;
    let pos = Math.max(0, Math.min(Number(after) || 0, size));
    // 对齐到行首：前一个字节不是换行就往后找下一行
    if (pos > 0) {
      const b = Buffer.alloc(1); await fh.read(b, 0, 1, pos - 1);
      if (b[0] !== 10) {
        for (let p = pos; p < size;) {
          const chunk = Buffer.alloc(Math.min(CH, size - p)); await fh.read(chunk, 0, chunk.length, p);
          const i = chunk.indexOf(10);
          if (i >= 0) { pos = p + i + 1; break; }
          p += chunk.length; if (p >= size) pos = size;
        }
      }
    }
    const from = pos, items = [];
    let rest = Buffer.alloc(0), scanned = 0, base = pos;
    let pendingOrphanSplit = false, pendingOrphanAt = -1;
    const consumeRecord = (rawLine, lineAt) => {
      if (!rawLine) return null;
      let ev = null; try { ev = JSON.parse(rawLine); } catch { /* 跳过损坏或未写完的 jsonl 行 */ }
      if (!ev || (excludeFrom && ev.timestamp && Date.parse(ev.timestamp) >= excludeFrom)) return null;
      if (orphanHeads && ev.uuid && orphanHeads.has(ev.uuid) && !pendingOrphanSplit) {
        pendingOrphanSplit = true;
        pendingOrphanAt = lineAt;
      }
      // 单条转换出错只丢这一行（FIND-023）
      let its = [];
      try { its = transcriptItems(ev, tiOpts); } catch (e) {
        if (renderErrLogged < 3) { renderErrLogged++; log(`[transcript] 渲染单条历史记录异常：${e?.message || e}`); }
        else renderErrSuppressed++;
      }
      if (!its.length) return null;
      const boundaryAt = (pendingOrphanSplit && pendingOrphanAt > from) ? pendingOrphanAt : lineAt;
      const isTurnHead = its[0].role === "user" || pendingOrphanSplit;
      // 够数了、又碰到下一轮或孤立回复开头：这一行留给下一页
      if (items.length >= limit && isTurnHead && boundaryAt > from) return { items, from, next: boundaryAt, size };
      // 一轮里工具调用成百上千、中间没有下一条用户正文：和往前翻一样封顶 limit*4，不然一页能吞下整轮（#70）
      if (items.length >= limit * 4 && boundaryAt > from) return { items, from, next: boundaryAt, size };
      if (pendingOrphanSplit) {
        its[0] = { ...its[0], orphanHead: true };
        // tool_result 在 ui-blocks.js 中不独立渲染为气泡，必须继续把 orphanHead 传递到后续首个可见渲染项（R3-H02）
        if (its.some((it) => it && it.role !== "tool_result")) {
          pendingOrphanSplit = false;
          pendingOrphanAt = -1;
        }
      }
      items.push(...its);
      return null;
    };
    while (pos < size) {
      const chunk = Buffer.alloc(Math.min(CH, size - pos)); await fh.read(chunk, 0, chunk.length, pos);
      pos += chunk.length; scanned += chunk.length;
      const data = rest.length ? Buffer.concat([rest, chunk]) : chunk;
      let start = 0;
      for (let nl = data.indexOf(10); nl !== -1; nl = data.indexOf(10, start)) {
        const lineAt = base + start, line = data.toString("utf8", start, nl).trim();
        start = nl + 1;
        const pageOut = consumeRecord(line, lineAt);
        if (pageOut) return pageOut;
      }
      base += start; rest = Buffer.from(data.subarray(start));
      if (rest.length > 64 << 20) { base += rest.length; rest = Buffer.alloc(0); }   // 单行超长：跳过
      if (scanned >= MAX_SCAN && items.length) {
        const nextOff = (pendingOrphanSplit && pendingOrphanAt > from) ? pendingOrphanAt : base;
        return { items, from, next: nextOff, size };
      }
    }
    // 末行无 LF：与普通行走完全一致的分页决策，满页时返回该行起点留给下一次读取，绝不静默丢尾行（R2-M04）
    const tail = rest.toString("utf8").trim();
    if (tail) {
      const pageOut = consumeRecord(tail, base);
      if (pageOut) return pageOut;
    }
    return { items, from, next: size, size };
  } finally {
    if (renderErrSuppressed > 0) log(`[transcript] 渲染单条历史记录其余 ${renderErrSuppressed} 条异常已折叠`);
    if (!externalFh) await fh.close();
  }
}
