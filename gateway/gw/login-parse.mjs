import fs from "node:fs";
import path from "node:path";

export const SYS_SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";

const VERIFY_REQ_STRICT_RE = /(?:additional\s+)?verification\s+required/i;
const VERIFY_REQ_RE = /verification\s+required|verify\s+your\s+(?:account|identity)|additional\s+verification\s+required/i;
const ELIGIBILITY_ERR_RE = /Eligibility check failed|not currently available in your location|Account ineligible/i;

/** 授权地址：只认 Google 授权端点、oauth 路径、antigravity 的 auth/login 入口。
 *  找不到也不回退到第一个 https 链接——文档/官网链接不是授权地址（A8）；
 *  末尾的标点（) ] . , 等）不是地址的一部分，去掉 */
export function pickAuthUrl(text) {
  const urls = (String(text || "").match(/https:\/\/[^\s"'<>]+/g) || [])
    .map((u) => u.replace(/[)\]}.,;:!?'"]+$/, ""));
  return urls.find((u) => /accounts\.google\.com|oauth|antigravity\.google\/(auth|login|signin|callback)/i.test(u)) || "";
}

/** 识别 Google loadCodeAssist 偶发的地区/账号资格提示（与登录态本身解耦） */
export const isAccountIneligibleText = (text) => ELIGIBILITY_ERR_RE.test(String(text || ""));

/** 从 Verification Required 报错输出中提取可信 Google / Antigravity 验证链接 */
export function pickVerifyUrl(text) {
  const urls = (String(text || "").match(/https:\/\/[^\s"'<>]+/g) || [])
    .map((u) => u.replace(/[)\]}.,;:!?'"]+$/, ""));
  return urls.find((u) => /accounts\.google\.com|myaccount\.google\.com|g\.co\/|antigravity\.google|cloud\.google\.com|google\.com\/(?:account|signin|verify|challenge)/i.test(u)) || "";
}

/** 识别 Google 额外安全验证状态（Issue #3）；排除无 Verification Required 且无验证链接的 Account ineligible 抖动 */
export function isVerificationRequiredText(text) {
  const s = String(text || "");
  return VERIFY_REQ_RE.test(s) && !(ELIGIBILITY_ERR_RE.test(s) && !VERIFY_REQ_STRICT_RE.test(s) && !pickVerifyUrl(s));
}

export function verificationErrorLine(text) {
  const lines = String(text || "").split("\n").map((s) => s.trim()).filter(Boolean);
  return (lines.filter((s) => VERIFY_REQ_RE.test(s)).pop() || lines.pop() || "Verification Required").slice(0, 300);
}

/** 登录子进程环境：剥离 PATH 中的 app/pre（含 xdg-open / termux-open-url / termux-clipboard-set），
 *  并在最前挂载仅写入 urlFile 的 xdg-open / termux-open-url 垫片——避免 agy 无视 $BROWSER 直接调
 *  app/pre/xdg-open 弹出原生「允许打开网址？」确认框阻塞数十秒。 */
export function loginBrowserEnv(base, loginDir, browserScript) {
  const env = { ...base, BROWSER: browserScript };
  const skip = new Set();
  if (env.CCAPP_BIN) skip.add(path.resolve(env.CCAPP_BIN, "..", "pre"));
  if (env.CCAPP_RUNTIME) skip.add(path.resolve(env.CCAPP_RUNTIME, "app", "pre"));
  const loaderBin = env.CCAPP_EXEC === "loader" && env.CCAPP_LOADER_BIN ? path.resolve(env.CCAPP_LOADER_BIN) : "";
  const parts = String(env.PATH || "").split(":").filter((d) => d && !skip.has(path.resolve(d)) && (!loaderBin || path.resolve(d) !== loaderBin));
  if (loginDir && browserScript) {
    const shimDir = path.join(loginDir, "bin");
    try {
      fs.mkdirSync(shimDir, { recursive: true });
      const shim = `#!${SYS_SH}\nexec "${browserScript}" "$@"\n`;
      for (const name of ["xdg-open", "termux-open-url"]) {
        fs.writeFileSync(path.join(shimDir, name), shim, { mode: 0o700 });
      }
      parts.unshift(shimDir);
    } catch (err) {
      // 垫片目录不可写（只读/权限受限）时安全回退原有 PATH，不阻断登录启动
      void err;
    }
  }
  // targetSdk ≥ 29 经加载器模式下保持 loader-bin 位于 PATH 首位：Go (agy) 只能直接 exec
  // 指向 APK 原生库 libccrun.so 的软链，再由跳板剥掉 loader-bin 后找到 shimDir 里的 xdg-open 脚本执行。
  if (loaderBin) parts.unshift(env.CCAPP_LOADER_BIN);
  env.PATH = parts.join(":");
  return env;
}

function tryJsonParse(raw) {
  try { return JSON.parse(raw); } catch { return null; }
}

/** 从 agy `--output-format json -p ...` 输出里提取最后一条 JSON 对象（忽略前导日志行） */
export function extractAgyJson(raw) {
  const s = String(raw || "").trim();
  if (!s) return null;
  const direct = tryJsonParse(s);
  if (direct != null) return direct;
  const lines = s.split("\n").map((x) => x.trim()).filter(Boolean).reverse();
  for (const line of lines) {
    if (line.startsWith("{") && line.endsWith("}")) {
      const parsed = tryJsonParse(line);
      if (parsed != null) return parsed;
    }
  }
  const idx = s.lastIndexOf('{"');
  if (idx >= 0) {
    const tail = tryJsonParse(s.slice(idx));
    if (tail != null) return tail;
  }
  return null;
}

function shortQuotaGroupName(name) {
  const s = String(name || "").trim();
  if (/^gemini\b/i.test(s)) return "Gemini";
  if (/claude/i.test(s) && /gpt/i.test(s)) return "Claude/GPT";
  if (/claude/i.test(s)) return "Claude";
  return s.replace(/\s+models?$/i, "").trim() || s;
}

/**
 * 解析官方 `agy --output-format json -p "/usage"`（及可选 `"/credits"`）输出，
 * 转换为与前端 `limits` 契约完全兼容的结构（含 5h / 周百分比、精确重置时间、多模型组与 AI Credits）。
 */
export function parseAgyQuotaJsonWithEmail(rawUsage, rawCredits = null, now = Date.now(), email = null) {
  const uObj = typeof rawUsage === "string" ? extractAgyJson(rawUsage) : rawUsage;
  const rawGroups = uObj?.command?.data?.groups;
  if (!Array.isArray(rawGroups) || !rawGroups.length) return null;

  const parseBucket = (b) => {
    if (!b || !Number.isFinite(Number(b.remaining_fraction))) return null;
    const rem = Math.max(0, Math.min(1, Number(b.remaining_fraction)));
    const used = Math.round((1 - rem) * 1000) / 10;
    const remaining = Math.round(rem * 1000) / 10;
    const ms = b.reset_time ? Date.parse(b.reset_time) : NaN;
    const resetsAt = Number.isFinite(ms) ? Math.floor(ms / 1000) : null;
    return { used, remaining, resetsAt, ...(b.id ? { id: String(b.id) } : {}) };
  };

  const groups = [];
  for (const g of rawGroups) {
    const buckets = Array.isArray(g?.buckets) ? g.buckets : [];
    let fiveHour = null;
    let sevenDay = null;
    for (const b of buckets) {
      const w = String(b?.window || "").toLowerCase();
      const bid = String(b?.id || b?.name || "").toLowerCase();
      const parsed = parseBucket(b);
      if (!parsed) continue;
      if (w === "5h" || /\b5h\b|five[\s_-]?hour/.test(bid)) fiveHour = parsed;
      else if (w === "weekly" || w === "7d" || /week/.test(bid)) sevenDay = parsed;
    }
    if (!fiveHour && !sevenDay) continue;
    const name = String(g?.name || "").trim() || "Antigravity";
    const key = /claude|gpt|3p/i.test(name) ? "3p" : /gemini/i.test(name) ? "gemini" : name.toLowerCase().replace(/[^a-z0-9]+/g, "-");
    groups.push({ key, name, shortName: shortQuotaGroupName(name), fiveHour, sevenDay });
  }
  if (!groups.length) return null;

  const primary = groups.find((g) => g.key === "gemini") || groups[0];
  let credits = null;
  if (rawCredits != null) {
    const cObj = typeof rawCredits === "string" ? extractAgyJson(rawCredits) : rawCredits;
    const remC = cObj?.command?.data?.remaining_credits;
    if (Number.isFinite(Number(remC))) credits = Number(remC);
  }

  return {
    source: "agy",
    at: now,
    email: email || null,
    fiveHour: primary.fiveHour,
    sevenDay: primary.sevenDay,
    groups,
    ...(credits != null ? { credits } : {}),
  };
}
