// 自动起名（讨论 #60）：新会话第一轮答完，网关在后台单独问一次模型，给会话起题名。
// 素材：用户的提问 + 第一轮回答的头尾。
// 型号：设置里的「自动起名」（titleModel）：空 = 跟这个对话同一家同一型号；"off" = 不自动起；
//      指定的型号是全局那家清单里的，只对用全局那家的会话生效（不在这家现在的清单里也不用），钉在别家的会话仍用它自己的型号。
// 记入重命名表 NAMES：用户改名都能盖过它；问回来时已经有人起了名就不写。失败了这次网关运行内不再试。
import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import { CFG, LAST_LANG, PATHS, log, tz } from "./config.mjs";
import { ucPending } from "./userconf.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { agyCmd, agyEnv, claudeBlocked, isGeminiApiKey, killTree, stripAgyGlog } from "./claude.mjs";
import { PROVIDER, flushBill, hasAcpKeyChannel, isOpenAiConfiguredModel, keyOf, noteTokenDelta, resolveOpenAiModel } from "./providers.mjs";
import { getEngineName, proxyPort, titlePort, usagePort } from "./engine-port.mjs";
import { defaultProviderId, engineProfile } from "./engine-catalog.mjs";
import { cachedModels } from "./models.mjs";
import { MISC, NAMES, findSessionFile } from "./sessions.mjs";
import { setSessionName } from "./session-meta.mjs";
import { isInjected } from "./integrity.mjs";
import { publish } from "./bus.mjs";
import { flushUsage } from "./usage.mjs";

const CJK = /[㐀-鿿豈-﫿]/;
const EMOJI = /\p{Extended_Pictographic}/u;
const TRAIL = /[。．.!！?？,，;；:：、…~～]$/;
const QUOTES = [["「", "」"], ["『", "』"], ["“", "”"], ['"', '"'], ["'", "'"], ["《", "》"], ["【", "】"]];
const GREET = /^(你好|您好|嗨|哈喽|hi\b|hello\b|hey\b)/i;
const DATE = /(?<![\w-])\d{4}[-/.年]\d{1,2}|\d{1,2}月\d{1,2}日|(?<![\d.v])(1[0-2]|0?[1-9])[-/](3[01]|[12]\d|0?[1-9])(?![\d/])/;
const VAGUE = /^(对话|会话|聊天|讨论|问题|无标题|新会话|新对话|测试|chat|session|conversation|discussion|untitled|new chat|test)$/i;
const TITLE_MSG = {
  zh: {
    empty: "题名是空的",
    newline: "题名不能换行",
    long: (n, max) => `太长了：${n} 个字，最多 ${max} 个`,
    short: "太短了，说清这个会话干了什么事",
    emoji: "不要用 emoji",
    trail: "结尾不要加标点",
    greet: "不要用问候语开头，写这个会话干了什么事",
    date: "不要写日期",
    vague: "太空泛了，写具体干了什么事",
    lang: "界面是中文：题名用中文写（专有名词、版本号可以照原样）",
  },
  en: {
    empty: "The title is empty",
    newline: "The title must be on one line",
    long: (n, max) => `Too long: ${n} characters, at most ${max}`,
    short: "Too short: say what was done",
    emoji: "No emoji",
    trail: "No trailing punctuation",
    greet: "Don't start with a greeting; say what was done",
    date: "Don't include a date",
    vague: "Too vague: say what was actually done",
    lang: "The interface is English: write the title in English",
  },
};

/** 校验自动起的题名：{ ok, title（去掉外层引号、首尾空白后）, errors[] }；lang 是界面语言 */
export function validateTitle(raw, lang) {
  const zhLang = /^zh/i.test(String(lang || ""));
  const m = zhLang ? TITLE_MSG.zh : TITLE_MSG.en;
  let t = String(raw ?? "").trim();
  for (const [a, b] of QUOTES) if (t.length > 2 && t.startsWith(a) && t.endsWith(b)) t = t.slice(a.length, -b.length).trim();
  const errors = [];
  if (!t) return { ok: false, title: t, errors: [m.empty] };
  if (/[\r\n]/.test(t)) errors.push(m.newline);
  const zhTitle = CJK.test(t);
  const n = zhLang ? Math.ceil([...t].reduce((w, c) => w + (c.charCodeAt(0) < 0x2e80 ? 0.5 : 1), 0)) : [...t].length;
  const max = zhLang ? 20 : 60;
  if (n > max) errors.push(m.long(n, max));
  if (n < (zhTitle ? 2 : 3)) errors.push(m.short);
  if (EMOJI.test(t)) errors.push(m.emoji);
  if (TRAIL.test(t)) errors.push(m.trail);
  if (GREET.test(t)) errors.push(m.greet);
  if (DATE.test(t)) errors.push(m.date);
  if (VAGUE.test(t)) errors.push(m.vague);
  if (zhLang && !zhTitle) errors.push(m.lang);
  if (/^en/i.test(String(lang || "")) && zhTitle) errors.push(m.lang);
  return { ok: !errors.length, title: t, errors };
}

const REPLY_HEAD = 700, REPLY_TAIL = 500, SCAN = 4 << 20, LINE_CAP = 1 << 20, CHUNK = 256 << 10, OPEN_MAX = 1600;
const AGY_ARG_HARD_CAP = 120 * 1024;
const WORK = path.join(CFG.home, ".cache", "ccapp-autotitle");
const TRIED = new Set();   // 每个会话只试一次（网关重启后清空无妨：有题名的会被下面的判断挡住）
const titled = (sid) => !!NAMES[sid];
const textOf = (c) => (typeof c === "string" ? c : Array.isArray(c) ? c.filter((x) => x && x.type === "text").map((x) => x.text).join("\n") : "");
const zh = () => /^zh/i.test(LAST_LANG);
const LANG_NAME = { en: "English", es: "Spanish", fr: "French", ru: "Russian", ar: "Arabic", ja: "Japanese", ko: "Korean", id: "Indonesian" };
const langName = (l) => (/^zh-(Hant|TW|HK)/i.test(l) ? "Traditional Chinese" : LANG_NAME[String(l).slice(0, 2)] || "English");

export function trimUtf8Bytes(s, maxBytes) {
  const str = String(s || "");
  const buf = Buffer.from(str, "utf8");
  if (buf.length <= maxBytes) return str;
  let end = Math.max(0, maxBytes);
  while (end > 0 && (buf[end] & 0xc0) === 0x80) end--;
  return buf.subarray(0, end).toString("utf8");
}

async function readLines(file, a, b) {
  const fh = await fs.promises.open(file, "r");
  try {
    const buf = Buffer.alloc(Math.max(0, b - a));
    const { bytesRead } = await fh.read(buf, 0, buf.length, a);
    const lines = buf.subarray(0, bytesRead).toString("utf8").split("\n");
    if (a > 0) lines.shift();
    lines.pop();
    return lines;
  } finally { await fh.close(); }
}

/** 从 off 往后这一会话里用户的提问：开头几句 + 末尾几句（大会话只读头尾各 3 MB） */
async function promptsFrom(file, off) {
  const size = fs.statSync(file).size, W = 3 << 20;
  const parts = size - off > 2 * W ? [[off, off + W], [size - W, size]] : [[off, size]];
  const qs = [];
  for (const [a, b] of parts) {
    for (const s of await readLines(file, a, b)) {
      if (!s.includes('"type":"user"') || s.includes('"tool_result"') || s.includes('"isCompactSummary":true') || s.includes('"isMeta":true')) continue;
      let e; try { e = JSON.parse(s); } catch { continue; }
      if (e.type !== "user" || e.isSidechain) continue;
      const t = textOf(e.message && e.message.content).trim();
      if (!t || isInjected(t) || t.startsWith("Caveat:")) continue;
      qs.push(t.replace(/\s+/g, " ").slice(0, 160));
    }
  }
  const pick = qs.length > 10 ? [...qs.slice(0, 5), "…", ...qs.slice(-5)] : qs;
  let out = pick.map((q) => "- " + q).join("\n");
  if (out.length > OPEN_MAX) out = out.slice(0, OPEN_MAX) + "…";
  return out;
}

export function systemPrompt() {
  return zh()
    ? `你给编程助手 App 里的会话起题名。给你这一会话里用户的提问和助手第一轮回答的节选。
题名规则：说清这个会话干了什么事，用动宾结构（如「补齐 9 家厂商官方接口」「排查终端密钥 401」）；不超过 20 个字；用中文，专有名词、版本号、命令名照原样；不写问候语、日期、「对话」「会话」「讨论」这类空泛词、emoji，结尾不加标点。
只输出一个 JSON 对象，键是编号，值是题名，例如 {"1":"补齐接口权限校验"}。不要别的文字。`
    : `You title sessions in a coding-assistant app from the user's prompts and an excerpt of the assistant's reply.
Title rules: say what was done in this session as a verb phrase ("Add official endpoints for 9 vendors", "Debug terminal key 401"); at most 60 characters; write in ${langName(LAST_LANG)}; keep product names, versions and commands as-is; no greetings, dates, vague words like "chat"/"session"/"discussion", emoji, or trailing punctuation.
Output only one JSON object mapping number to title, e.g. {"1":"Add API permission checks"}. No other text.`;
}

export function userPrompt(sessTitle, items, fix) {
  const head = zh() ? `会话：${sessTitle || "（无题）"}\n下面是要起题名的会话内容。` : `Session: ${sessTitle || "(untitled)"}\nConversation to title:`;
  const body = items.map((it) => {
    const label = zh() ? `【编号 ${it.n}】` : `[Item ${it.n}]`;
    const prev = it.prev ? (zh() ? `上一个题名：${it.prev}\n` : `Previous title: ${it.prev}\n`) : "";
    const kind = zh() ? "这一会话里用户的提问：" : "User prompts in this conversation:";
    const bad = fix && fix[it.n] ? (zh() ? `\n上次起的「${fix[it.n].title}」不合格：${fix[it.n].errors.join("；")}` : `\nLast attempt "${fix[it.n].title}" was rejected: ${fix[it.n].errors.join("; ")}`) : "";
    const reply = it.reply ? (zh() ? "\n助手的回答（节选）：\n" : "\nAssistant's reply (excerpt):\n") + it.reply : "";
    return `${label}\n${prev}${kind}\n${it.src}${reply}${bad}`;
  }).join("\n\n");
  return head + "\n\n" + body;
}

/** 模型回的文字 → { 编号: 题名 } */
export function parseTitles(text) {
  const s = String(text || ""), a = s.indexOf("{"), b = s.lastIndexOf("}");
  if (a < 0 || b <= a) return {};
  try {
    const o = JSON.parse(s.slice(a, b + 1)), out = {};
    for (const [k, v] of Object.entries(o)) if (/^\d+$/.test(k) && typeof v === "string") out[Number(k)] = v;
    return out;
  } catch { return {}; }
}

let AGY_PRINT_INELIGIBLE = false;
const isEligibilityErr = (msg) => /Eligibility check failed|not currently available in your location|Account ineligible/i.test(String(msg || ""));

/** 轻量一次性 agy acp 问答（无工具权限、不入常驻池）：当 agy -p 受 OAuth 地区资格检查拦住时自动回退 */
async function askViaAcpOneShot(agyPrompt, { provider: P, model, systemAppend = "" }) {
  const bin = PATHS.agy;
  if (!bin || !fs.existsSync(bin)) return { error: tz("Antigravity CLI (agy) 未安装。到 设置 → 更新 里点「安装」即可。") };
  const openAiModel = P?.protocol === "openai" ? resolveOpenAiModel(P, model) : "";
  if (P?.protocol === "openai") {
    try {
      const ing = await proxyPort().ensureIngress(P, "", { model: openAiModel });
      if (!ing) throw new Error("bridge closed");
    }
    catch (e) { return { error: tz("OpenAI 兼容接口还没准备好：{msg}", { msg: String(e?.message || e) }) }; }
  }
  const askModel = P?.protocol === "openai" ? "" : (model || "");
  let chunks = "", fullMsg = "", tin = 0, tout = 0, tcache = 0, brainConvId = null, client = null;
  let timer = null, timedOut = false;
  const OUT_CAP = 1 << 20;
  try {
    const timeoutPromise = new Promise((_, reject) => {
      timer = setTimeout(() => {
        timedOut = true;
        if (client) {
          try { killTree(client.child); } catch { /* 标题生成子进程已提前退出 */ }
          try { client.close(); } catch { /* ACP 客户端句柄已关闭 */ }
        }
        reject(new Error("timeout"));
      }, 180000);
      timer.unref?.();
    });
    const run = async () => {
      // 在 settings 串行锁内完成 agyEnv + 冷启 + initialize，避免与常驻 ACP 池并发改写 ~/.gemini/settings.json（P1-12）
      const initRes = await titlePort().withSettingsLock(async () => {
        if (timedOut) throw new Error("timeout");
        const env = agyEnv({ model: P?.protocol === "openai" ? openAiModel : askModel, provider: P });
        client = titlePort().createClient({
          bin,
          args: ["acp"],
          cwd: WORK,
          env,
          onNotification: (method, params) => {
            if (method !== "session/update") return;
            const u = params?.update;
            if (!u || typeof u !== "object") return;
            if (u.sessionUpdate === "agent_message_chunk") {
              const t = typeof u.content === "string" ? u.content : (u.content?.type === "text" ? String(u.content.text || "") : "");
              if (t && chunks.length < OUT_CAP) chunks += t.slice(0, OUT_CAP - chunks.length);
            } else if (u.sessionUpdate === "agent_message") {
              const t = typeof u.content === "string" ? u.content : (u.content?.type === "text" ? String(u.content.text || "") : "");
              if (t) fullMsg = t.slice(0, OUT_CAP);
            } else if (u.sessionUpdate === "usage_update") {
              const raw = u.usage || u;
              const inp = Number(raw.inputTokens ?? raw.input_tokens ?? 0) || 0;
              const cached = Number(raw.cachedReadTokens ?? raw.cacheReadTokens ?? raw.cache_read_input_tokens ?? 0) || 0;
              const outT = Number(raw.outputTokens ?? raw.output_tokens ?? 0) || 0;
              if (inp + cached > tin) tin = inp + cached;
              if (cached > tcache) tcache = cached;
              if (outT > tout) tout = outT;
            }
          },
          onRequest: async (method, params) => {
            if (method === "session/request_permission") {
              const opts = Array.isArray(params?.options) ? params.options : [];
              const rej = opts.find((x) => /reject|deny|cancel/i.test(String(x?.kind || x?.optionId || "")));
              return rej ? { outcome: { outcome: "selected", optionId: rej.optionId } } : { outcome: { outcome: "cancelled" } };
            }
            return {};
          },
        });
        return await client.request("initialize", {
          protocolVersion: titlePort().protocolVersion,
          clientCapabilities: { fs: { readTextFile: false, writeTextFile: false }, terminal: false },
          clientInfo: { name: "HachiNeo", version: process.env.CCAPP_APP_VERSION || "0.1.0" },
        }, 30000);
      });
      if (timedOut) throw new Error("timeout");
      // OpenAI 兼容接口只把本机转发层的一次性密钥交给 agy
      const key = P?.protocol === "openai" ? (proxyPort().ingressFor(P, "", openAiModel)?.key || "") : keyOf(P);
      const authType = P?.authType || (isGeminiApiKey(P, key) ? "gemini-api-key" : (P?.login ? "oauth-personal" : ""));
      const authMethods = Array.isArray(initRes?.authMethods) ? initRes.authMethods : [];
      if (authType && authMethods.some((m) => m.id === authType)) {
        const authParams = { methodId: authType };
        if (authType === "gemini-api-key" && key) authParams._meta = { "api-key": key };
        try { await client.request("authenticate", authParams, 20000); }
        catch (e) {
          if (!/already (authenticated|authorized|logged in|signed in)|authentication (not required|not needed)/i.test(e.message || "")) throw e;
        }
      }
      const supportsAppend = !!initRes?.agentCapabilities?._meta?.antigravity?.systemPrompt?.append;
      const newParams = { cwd: WORK, mcpServers: [] };
      if (supportsAppend && systemAppend) {
        newParams._meta = { antigravity: { systemPrompt: { append: systemAppend } } };
      }
      const sessRes = await client.request("session/new", newParams, 30000);
      const sid = sessRes?.sessionId;
      if (!sid) throw new Error("ACP session/new returned no sessionId");
      brainConvId = sid;
      if (askModel) {
        const cfgOpts = Array.isArray(sessRes?.configOptions) ? sessRes.configOptions : [];
        const mOpt = cfgOpts.find((c) => c && (c.id === "model" || c.category === "model"));
        const configId = mOpt?.id || "model";
        try { await client.request("session/set_config_option", { sessionId: sid, configId, value: askModel }, 10000); } catch { /* 起标题模型切换失败时沿用默认模型 */ }
      }
      const promptText = supportsAppend && systemAppend
        ? agyPrompt
        : (systemAppend ? `${systemAppend}\n\n${agyPrompt}` : agyPrompt);
      const pr = await client.request("session/prompt", { sessionId: sid, prompt: [{ type: "text", text: promptText }] }, 150000);
      const pu = pr?.usage || {};
      const pCached = Number(pu.cachedReadTokens ?? pu.cacheReadTokens ?? pu.cache_read_input_tokens ?? 0) || 0;
      const pInp = Number(pu.inputTokens ?? pu.input_tokens ?? 0) || 0;
      const pOut = Number(pu.outputTokens ?? pu.output_tokens ?? 0) || 0;
      if (!tin) tin = pInp + pCached;
      if (!tcache) tcache = pCached;
      if (!tout) tout = pOut;
      const text = (fullMsg || chunks).trim();
      return text
        ? { text, tin, tout, tcache, brainConvId: sid }
        : { error: stripAgyGlog(client.stderr).slice(-300) || "no output", tin, tout, tcache, brainConvId: sid };
    };
    return await Promise.race([run(), timeoutPromise]);
  } catch (e) {
    return { error: String(e?.message || e || "acp error").slice(0, 300), tin, tout, tcache, ...(brainConvId ? { brainConvId } : {}) };
  } finally {
    if (timer) clearTimeout(timer);
    if (client) {
      try { client.close(); } catch { /* 清理阶段 ACP 客户端已关闭 */ }
      try { killTree(client.child); } catch { /* 清理阶段子进程已退出 */ }
    }
  }
}

/** 问一次：走对话那家的接口和型号，不留记录、不给工具 */
export async function ask(prompt, o = {}) {
  if (engineProfile(getEngineName()).isCodex) {
    fs.mkdirSync(WORK, { recursive: true });
    const P = o.provider || PROVIDER;
    const sys = systemPrompt();
    const tp = titlePort();
    if (typeof tp.runOneShot === "function") {
      return await tp.runOneShot({
        prompt: String(prompt || ""),
        systemPrompt: sys,
        cwd: WORK,
        model: o.model || P?.fastModel || P?.defaultModel || "",
        provider: P,
        apiKey: keyOf(P) || "",
        sessionId: o.sessionId || "",
      });
    }
    return { error: "codex title runner unavailable" };
  }
  if (ucPending(null)) return { error: tz("Antigravity CLI 的用户级配置有改动还没确认。先发一条消息，在弹出的卡片里确认后再试。") };
  const blocked = await claudeBlocked();
  if (blocked) return { error: blocked };
  const P = o.provider || PROVIDER;
  if (!hasAcpKeyChannel(P)) {
    return { error: tz("该接口在 Antigravity 下暂不支持：Antigravity CLI 没有通用第三方 API Key 通道。请声明 protocol:\"gemini\"（端点须讲 Gemini 协议），或换用 Gemini / 订阅登录厂商。") };
  }
  const openAiModel = P.protocol === "openai" ? resolveOpenAiModel(P, o.model) : "";
  if (P.protocol === "openai") {
    try {
      const ing = await proxyPort().ensureIngress(P, "", { model: openAiModel });
      if (!ing) throw new Error("bridge closed");
    }
    catch (e) { return { error: tz("OpenAI 兼容接口还没准备好：{msg}", { msg: String(e?.message || e) }) }; }
  }
  // OpenAI 兼容接口不把上游模型名交给 agy（它只认自带模型 ID），由本机转发层按密钥路由替换
  const askModel = P.protocol === "openai" ? "" : (o.model || "");
  fs.mkdirSync(WORK, { recursive: true });
  const sys = systemPrompt();
  const rawCliPrompt = `${sys}\n\n${prompt}`;
  const cliPrompt = Buffer.byteLength(`-p=${rawCliPrompt}`, "utf8") > AGY_ARG_HARD_CAP
    ? trimUtf8Bytes(rawCliPrompt, AGY_ARG_HARD_CAP - 3)
    : rawCliPrompt;
  const agyPrompt = Buffer.byteLength(String(prompt || ""), "utf8") > AGY_ARG_HARD_CAP
    ? trimUtf8Bytes(String(prompt || ""), AGY_ARG_HARD_CAP)
    : String(prompt || "");
  if (AGY_PRINT_INELIGIBLE && P?.login) {
    return askViaAcpOneShot(agyPrompt, { provider: P, model: o.model || "", systemAppend: sys });
  }
  const OUT_CAP = 1 << 20;
  const printRes = await new Promise((resolve) => {
    const [cmd, args] = agyCmd(["--output-format", "json", "--disable-slash-commands", ...(askModel ? ["--model", askModel] : []), `-p=${cliPrompt}`]);
    let done = false, timer = null, exitTimer = null;
    const fin = (r) => {
      if (done) return;
      done = true;
      if (timer) clearTimeout(timer);
      if (exitTimer) clearTimeout(exitTimer);
      resolve(r);
    };
    titlePort().withSettingsLock(async () => {
      const envModel = P.protocol === "openai" ? openAiModel : askModel;
      const env = (o.provider || envModel) ? agyEnv({ model: envModel, provider: P }) : agyEnv();
      const child = spawn(cmd, args, { cwd: WORK, env, stdio: ["ignore", "pipe", "pipe"], detached: true });
      let out = "", err = "";
      let lockRel;
      const lockHold = new Promise((r) => { lockRel = r; });
      const bootTimer = setTimeout(() => lockRel(), 3000);
      bootTimer.unref?.();
      const releaseLock = () => { clearTimeout(bootTimer); lockRel(); };
      const finishOutput = (code) => {
        releaseLock();
        const cleanOut = stripAgyGlog(out), cleanErr = stripAgyGlog(err);
        let j = null;
        try { j = JSON.parse(cleanOut); } catch { /* 整段输出含非 JSON 前后缀，回退逐行解析 */ }
        if (!j) {
          for (const l of cleanOut.split("\n").reverse()) {
            if (!l.trim()) continue;
            try { j = JSON.parse(l); break; } catch { /* 跳过非 JSON 日志行，继续向前查找结果行 */ }
          }
        }
        const has = (k) => Object.prototype.hasOwnProperty.call(j, k);
        if (j && typeof j === "object" && !Array.isArray(j) && (j.is_error || j.error || j.status === "ERROR" || has("result") || has("response") || has("text") || has("content"))) {
          if (j.is_error || j.error || j.status === "ERROR") {
            return fin({ error: String(j.result || j.error?.message || j.error || j.subtype || "error").slice(0, 300) });
          }
          const txt = typeof j.result === "string" ? j.result
            : (typeof j.response === "string" ? j.response : (typeof j.text === "string" ? j.text : (typeof j.content === "string" ? j.content : "")));
          const u = j.usage || j.stats || {};
          const tcache = Number(u.cache_read_tokens ?? u.cache_read_input_tokens ?? u.cachedReadTokens ?? u.cacheReadTokens ?? u.cachedContentTokenCount ?? 0) || 0;
          const rawConvId = j.session_id || j.sessionId || j.conversation_id || j.conversationId || "";
          const rawConvStr = rawConvId ? String(rawConvId) : null;
          const brainConvId = rawConvStr && usagePort().hasBrainTranscript(rawConvStr) ? rawConvStr : null;
          return fin({
            text: txt,
            tin: (Number(u.input_tokens ?? u.inputTokens ?? 0) || 0) + tcache + (Number(u.cache_creation_input_tokens ?? 0) || 0),
            tout: Number(u.output_tokens ?? u.outputTokens ?? 0) || 0,
            tcache,
            ...(brainConvId ? { brainConvId } : {}),
            ...(rawConvStr ? { rawConvId: rawConvStr } : {}),
          });
        }
        if (code === 0 && cleanOut) return fin({ text: cleanOut, tin: 0, tout: 0, tcache: 0 });
        return fin({ error: (cleanErr || cleanOut).trim().slice(-300) || "no output" });
      };
      timer = setTimeout(() => { releaseLock(); killTree(child); fin({ error: "timeout" }); }, 240000);
      timer.unref?.();
      child.stdout.setEncoding("utf8"); child.stderr.setEncoding("utf8");
      child.stdout.on("data", (d) => {
        releaseLock();
        if (out.length < OUT_CAP) out += d.slice(0, OUT_CAP - out.length);
      });
      child.stderr.on("data", (d) => {
        releaseLock();
        if (err.length < OUT_CAP) err += d.slice(0, OUT_CAP - err.length);
      });
      child.on("error", (e) => { releaseLock(); fin({ error: e.message }); });
      child.on("exit", (code) => {
        releaseLock();
        if (done || exitTimer) return;
        // 子孙进程未关 stdio 时 close 永不触发：退出 2 秒后兜底收尾并销毁管道（P1-12）
        exitTimer = setTimeout(() => {
          try { child.stdout?.destroy(); child.stderr?.destroy(); } catch { /* 超时收尾时输出流已销毁 */ }
          try { killTree(child); } catch { /* 超时收尾时子进程已退出 */ }
          finishOutput(code);
        }, 2000);
        exitTimer.unref?.();
      });
      child.on("close", (code) => finishOutput(code));
      await lockHold;
    }).catch((e) => fin({ error: String(e?.message || e || "spawn failed").slice(0, 300) }));
  });
  if (printRes?.error && isEligibilityErr(printRes.error)) {
    if (P?.login) AGY_PRINT_INELIGIBLE = true;
    log("[autotitle] agy -p 触发地区资格限制，自动改走一次性 agy acp 通道");
    return askViaAcpOneShot(agyPrompt, { provider: P, model: P.protocol === "openai" ? openAiModel : askModel, systemAppend: sys });
  }
  return printRes;
}

/** 文件开头 SCAN 字节逐行回调（异步按块读、块间让出事件循环；超过 LINE_CAP 的行不拼出来，直接跳过——
 *  第一轮里几 MB 的工具输出很常见，起名用不着它）。fn 返回 false 停 */
async function scanLines(file, fn) {
  const fh = await fs.promises.open(file, "r");
  try {
    const buf = Buffer.alloc(CHUNK);
    let pos = 0, rest = [], restLen = 0, skip = false;
    while (pos < SCAN) {
      const { bytesRead: n } = await fh.read(buf, 0, CHUNK, pos);
      if (!n) break;
      pos += n;
      let s = 0;
      for (let k = buf.indexOf(10, 0); k >= 0 && k < n; k = buf.indexOf(10, k + 1)) {
        if (!skip) {
          const line = Buffer.concat([...rest, buf.subarray(s, k)]).toString("utf8");
          if (fn(line) === false) return;
        }
        rest = []; restLen = 0; skip = false; s = k + 1;
      }
      if (!skip && s < n) { rest.push(Buffer.from(buf.subarray(s, n))); restLen += n - s; if (restLen > LINE_CAP) { rest = []; restLen = 0; skip = true; } }
      await new Promise((r) => setImmediate(r));
    }
  } finally { await fh.close(); }
}

/** 第一轮回答的正文（只要文字，工具调用不要）：从第一条用户提问起，到下一条用户提问为止 */
async function firstReply(file) {
  const parts = [];
  let seenQ = false;
  await scanLines(file, (s) => {
    let e; try { e = JSON.parse(s); } catch { return; }
    if (e.isSidechain || e.isMeta || e.isCompactSummary) return;
    if (e.type === "user") {
      const c = e.message && e.message.content;
      if (Array.isArray(c) && c.some((x) => x && x.type === "tool_result")) return;
      const t = textOf(c).trim();
      if (!t || isInjected(t) || t.startsWith("Caveat:")) return;
      if (seenQ) return false;
      seenQ = true;
      return;
    }
    if (seenQ && e.type === "assistant") { const t = textOf(e.message && e.message.content).trim(); if (t) parts.push(t); }
  });
  const s = parts.join("\n").replace(/\n{3,}/g, "\n\n");
  return s.length <= REPLY_HEAD + REPLY_TAIL ? s : s.slice(0, REPLY_HEAD) + "\n…\n" + s.slice(-REPLY_TAIL);
}

/** 开头状态：只给前 2 轮、还没发生过压缩的会话自动起名 */
async function openingState(file) {
  let turns = 0, compacted = false;
  await scanLines(file, (s) => {
    let e; try { e = JSON.parse(s); } catch { return; }
    if (e.isCompactSummary || (e.type === "system" && e.subtype === "compact_boundary")) {
      compacted = true;
      return false;
    }
    if (e.isSidechain || e.isMeta || e.type !== "user") return;
    const c = e.message && e.message.content;
    if (Array.isArray(c) && c.some((x) => x && x.type === "tool_result")) return;
    const t = textOf(c).trim();
    if (!t || isInjected(t) || t.startsWith("Caveat:")) return;
    turns++;
    if (turns > 2) return false;
  });
  return { turns, compacted };
}

/** 一轮正常答完时调（run.mjs）。P / model：这一轮用的那家和型号。不等结果 */
export function autoTitle(sid, P, model) {
  if (!sid || !P || TRIED.has(sid) || SETTINGS.titleModel === "off" || titled(sid) || MISC[sid]) return;
  TRIED.add(sid);
  if (TRIED.size > 5000) TRIED.delete(TRIED.values().next().value);   // 只增不减；丢最早试过的，重启后还会再判一次（200-6-05）
  run(sid, P, model).catch((e) => log("自动起名出错：" + e.message));
}

async function settleAutoTitleUsage(r, targetSid, P, modelUsed) {
  if (!r) return;
  const provId = P?.id || defaultProviderId(getEngineName());
  const openAiModel = (P?.protocol === "openai" || P?.protocol === "codex-relay") ? String(modelUsed || P.defaultModel || "").trim() : "";
  let touched = false;
  if (r.brainConvId && usagePort().hasBrainTranscript(r.brainConvId)) {
    if (targetSid) usagePort().registerBrainParent(r.brainConvId, targetSid);
    await usagePort().scanBrainConv(r.brainConvId, { rootSid: targetSid, providerId: provId, billAdd: noteTokenDelta, ...(openAiModel ? { model: openAiModel } : {}) });
    touched = true;
  } else {
    const tin = Number(r.tin) || 0;
    const tout = Number(r.tout) || 0;
    const tcache = Number(r.tcache) || 0;
    if (tin + tout + tcache > 0) {
      const normM = usagePort().resolveUsageModel(modelUsed || P?.defaultModel || engineProfile(getEngineName()).defaultFallbackModel, provId, openAiModel);
      const receiptConvId = r.brainConvId || r.rawConvId || targetSid;
      if (r.rawConvId && targetSid && r.rawConvId !== targetSid) usagePort().registerBrainParent(r.rawConvId, targetSid);
      usagePort().recordRpcFallbackUsage({
        convId: receiptConvId,
        rootSid: targetSid,
        turnId: `autotitle:${targetSid || "none"}:${r.rawConvId || Date.now()}`,
        providerId: provId,
        model: normM,
        iTok: tin,
        oTok: tout,
        cTok: tcache,
        billAdd: noteTokenDelta,
      });
      touched = true;
    }
  }
  if (touched) {
    flushUsage(true);
    flushBill(true);
    usagePort().flushUsageState(true);
  }
}

function resolveAutoTitleModel(P, model, tm = SETTINGS.titleModel) {
  if (P.protocol === "openai") {
    return tm && tm !== "off" && P.id === PROVIDER.id && isOpenAiConfiguredModel(P, tm) ? tm : resolveOpenAiModel(P, model);
  }
  if (P.protocol === "codex-relay") {
    const list = [];
    for (const raw of [P.defaultModel, P.fastModel, ...(Array.isArray(P.extraModels) ? P.extraModels : [])]) {
      const id = typeof raw === "string" ? raw.trim() : (typeof raw?.id === "string" ? raw.id.trim() : "");
      if (id && !list.includes(id)) list.push(id);
    }
    const want = typeof model === "string" ? model.trim() : "";
    if (tm && tm !== "off" && P.id === PROVIDER.id && list.includes(tm)) return tm;
    return want && list.includes(want) ? want : String(P.defaultModel || "").trim();
  }
  return tm && P.id === PROVIDER.id && cachedModels(P).some((x) => x.id === tm) ? tm : model || "";
}

async function run(sid, P, model) {
  const found = findSessionFile(sid);
  if (!found) return;
  const open = await openingState(found.file);
  if (open.compacted || open.turns === 0 || open.turns > 2) return;   // 只管刚开头的会话
  const q = await promptsFrom(found.file, 0);
  if (!q) return;
  const reply = await firstReply(found.file).catch(() => "");
  // 指定的型号得在这家现在的清单里：换了全局接口后，旧值别带给新那家（撞名就会用一个没给它选过的型号计费 —— v0515 复核低-3）
  const m = resolveAutoTitleModel(P, model, SETTINGS.titleModel);
  const item = { n: 1, open: true, src: q, reply, prev: null };
  let fix = null;
  for (let round = 0; round < 2; round++) {
    const r = await ask(userPrompt("", [item], fix), { provider: P, model: m, sessionId: sid });
    await settleAutoTitleUsage(r, sid, P, m);
    if (r.error) { log("自动起名调用失败：" + r.error); return; }
    if (titled(sid) || MISC[sid]) return;   // 问的时候用户改了名或归了杂项
    const got = parseTitles(r.text)[1];
    const v = validateTitle(got, LAST_LANG);
    if (v.ok) {
      if (!findSessionFile(sid) || titled(sid) || MISC[sid]) return;
      const ok = setSessionName(sid, v.title);
      if (ok) publish({ type: "session_meta", sessionId: sid, op: "autotitle", title: v.title });
      log(`自动起名${ok ? "" : "没存上（已回滚）"}「${v.title}」（${m || "默认型号"}，${r.tin}/${r.tout} token）`);
      return;
    }
    fix = { 1: { title: got || "", errors: v.errors } };
  }
}
export { firstReply as _firstReply, openingState as _openingState, resolveAutoTitleModel as _resolveAutoTitleModelForTest, run as _runForTest, settleAutoTitleUsage as _settleAutoTitleUsageForTest };   // 测试用
