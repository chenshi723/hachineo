// ─────────────────────────────────────────────────────────────────────
//  codex-imagegen.mjs —— Codex 内置 imageGeneration 落盘、Markdown 展示与错误格式化（L1）
//
//  覆盖：
//    1. 校验图片魔数（PNG / GIF / JPEG / WebP）与 32 MiB 上限，拒绝软链逃逸
//    2. 安全只读复制私有 shard savedPath（绝不删改原文件），缺省时回退解码 base64 result
//    3. 原子落盘至 <workspace>/uploads/generated/，确定性安全文件名供 /api/file 长期访问
//    4. 生成与 ui-blocks.js MD_IMG_LINE_RE 严格一致的独立行 Markdown 图片语法
//    5. 将结构化 failure（如 usageLimitExceeded）格式化为可读且脱敏的提示文案
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { redactLiveOutput } from "./codex-guard.mjs";

export const MAX_GENERATED_IMAGE_BYTES = 32 * 1024 * 1024;
export const MAX_BASE64_CHARS = 46 * 1024 * 1024;
const STREAM_CHUNK_BYTES = 256 * 1024;

const DATA_URI_PREFIX_RE = /^data:image\/[a-z0-9.+-]+;base64,/i;
const USAGE_LIMIT_RE = /usage[\s_-]*limit[\s_-]*exceeded/i;

/** 严格按魔数识别图片扩展名（PNG / GIF / JPEG / WebP），无法识别返回 null */
export function detectImageExt(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 3) return null;
  if (
    buf.length >= 8
    && buf[0] === 0x89 && buf[1] === 0x50 && buf[2] === 0x4e && buf[3] === 0x47
    && buf[4] === 0x0d && buf[5] === 0x0a && buf[6] === 0x1a && buf[7] === 0x0a
  ) return "png";
  if (
    buf.length >= 6
    && buf[0] === 0x47 && buf[1] === 0x49 && buf[2] === 0x46 && buf[3] === 0x38
    && (buf[4] === 0x37 || buf[4] === 0x39) && buf[5] === 0x61
  ) return "gif";
  if (buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return "jpg";
  if (
    buf.length >= 12
    && buf[0] === 0x52 && buf[1] === 0x49 && buf[2] === 0x46 && buf[3] === 0x46
    && buf[8] === 0x57 && buf[9] === 0x45 && buf[10] === 0x42 && buf[11] === 0x50
  ) return "webp";
  return null;
}

function sanitizeToken(raw, maxLen = 24) {
  return String(raw || "")
    .replace(/[^A-Za-z0-9_-]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, maxLen);
}

function isAuthorizedImageSourcePath(srcPath, { workspace = CFG.workspace, allowedSourceRoots = null } = {}) {
  const roots = [
    path.join(CFG.home, ".codnexture"),
    path.join(CFG.home, ".codex"),
    process.env.CODEX_HOME || "",
    workspace || "",
    CFG.workspace || "",
    ...(Array.isArray(allowedSourceRoots) ? allowedSourceRoots : []),
  ].filter((r) => typeof r === "string" && r.trim());
  const absSrc = path.resolve(srcPath);
  const srcDir = path.dirname(absSrc);
  let realSrcDir = srcDir;
  try { realSrcDir = fs.realpathSync(srcDir); } catch { /* 源目录不存在时按 resolved 路径核对 */ }
  const candFile = path.join(realSrcDir, path.basename(absSrc));
  for (const r of roots) {
    const absRoot = path.resolve(r);
    let realRoot = absRoot;
    try { realRoot = fs.realpathSync(absRoot); } catch { /* 根尚不存在按 resolved 路径核对 */ }
    for (const [base, target] of [[absRoot, absSrc], [realRoot, candFile]]) {
      const pfx = base.endsWith(path.sep) ? base : base + path.sep;
      if (target.startsWith(pfx)) return true;
    }
  }
  return false;
}

function resolveGeneratedOutDir(wsRaw) {
  if (!wsRaw) return { ok: false, reason: "no_workspace" };
  const uploadsDir = path.resolve(wsRaw, "uploads");
  const resolvedDir = path.resolve(uploadsDir, "generated");
  try {
    let wsReal = "";
    try { wsReal = fs.realpathSync(wsRaw); } catch { /* 工作区尚未创建时按需新建 */ }
    if (!wsReal) {
      fs.mkdirSync(wsRaw, { recursive: true });
      wsReal = fs.realpathSync(wsRaw);
    }
    for (const dir of [uploadsDir, resolvedDir]) {
      let st = null;
      try { st = fs.lstatSync(dir); } catch (err) {
        if (err?.code !== "ENOENT") return { ok: false, reason: "output_dir_unwritable" };
      }
      if (!st) {
        fs.mkdirSync(dir);
        st = fs.lstatSync(dir);
      }
      if (st.isSymbolicLink() || !st.isDirectory()) {
        return { ok: false, reason: "output_dir_invalid" };
      }
    }
    const realOutDir = fs.realpathSync(resolvedDir);
    const wsPrefix = wsReal.endsWith(path.sep) ? wsReal : wsReal + path.sep;
    if (!realOutDir.startsWith(wsPrefix)) return { ok: false, reason: "output_dir_invalid" };
    return { ok: true, resolvedDir };
  } catch { /* 生成图落盘目录创建或校验失败 */
    return { ok: false, reason: "output_dir_unwritable" };
  }
}

function finalizeAtomicImageTemp(tmpPath, resolvedDir, { safeThread, safeItem, hashHex, ext, bytes }) {
  const fileName = `${safeThread}-${safeItem}-${hashHex.slice(0, 10)}.${ext}`;
  const outPath = path.resolve(resolvedDir, fileName);
  if (path.dirname(outPath) !== resolvedDir || !outPath.startsWith(resolvedDir + path.sep)) {
    try { fs.unlinkSync(tmpPath); } catch { /* 清理失败临时文件忽略 */ }
    return { ok: false, reason: "unsafe_output_path" };
  }
  try {
    const existing = fs.lstatSync(outPath);
    if (existing.isSymbolicLink() || !existing.isFile()) {
      try { fs.unlinkSync(tmpPath); } catch { /* 清理失败临时文件忽略 */ }
      return { ok: false, reason: "output_symlink_rejected" };
    }
  } catch (err) {
    if (err?.code !== "ENOENT") {
      try { fs.unlinkSync(tmpPath); } catch { /* 清理失败临时文件忽略 */ }
      return { ok: false, reason: "output_stat_failed" };
    }
  }
  try {
    fs.renameSync(tmpPath, outPath);
    return { ok: true, path: outPath, ext, bytes };
  } catch {
    try { fs.unlinkSync(tmpPath); } catch { /* 清理失败临时文件忽略 */ }
    return { ok: false, reason: "write_failed" };
  }
}

/** 256 KiB 分块流式只读复制私有 shard 图片（零整文件大 Buffer 峰值，0600 临时文件原子换名） */
function streamSavedImageToDir(savedPath, resolvedDir, { safeThread, safeItem, workspace, allowedSourceRoots }) {
  const srcPath = String(savedPath || "").trim();
  if (!srcPath) return { ok: false, reason: "no_saved_path" };
  if (!isAuthorizedImageSourcePath(srcPath, { workspace, allowedSourceRoots })) {
    return { ok: false, reason: "unauthorized_source_path" };
  }
  let lst;
  try { lst = fs.lstatSync(srcPath); } catch { return { ok: false, reason: "saved_path_unreadable" }; }
  if (lst.isSymbolicLink()) return { ok: false, reason: "symlink_rejected" };
  if (!lst.isFile()) return { ok: false, reason: "not_regular_file" };
  if (lst.size <= 0) return { ok: false, reason: "empty_file" };
  if (lst.size > MAX_GENERATED_IMAGE_BYTES) return { ok: false, reason: "image_too_large" };

  const openFlags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  const writeFlags = fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | (fs.constants.O_NOFOLLOW || 0);
  let rfd = null, wfd = null, tmpPath = "";
  try {
    rfd = fs.openSync(srcPath, openFlags);
    const fst = fs.fstatSync(rfd);
    if (!fst.isFile()) return { ok: false, reason: "not_regular_file" };
    if (fst.size <= 0) return { ok: false, reason: "empty_file" };
    if (fst.size > MAX_GENERATED_IMAGE_BYTES) return { ok: false, reason: "image_too_large" };

    const chunk = Buffer.allocUnsafe(Math.min(STREAM_CHUNK_BYTES, Math.max(4096, fst.size)));
    const firstRead = fs.readSync(rfd, chunk, 0, chunk.length, 0);
    if (firstRead <= 0) return { ok: false, reason: "empty_file" };
    const ext = detectImageExt(chunk.subarray(0, firstRead));
    if (!ext) return { ok: false, reason: "invalid_image_magic" };

    tmpPath = path.resolve(resolvedDir, `.tmp-${process.pid}-${Date.now()}-${crypto.randomBytes(6).toString("hex")}.${ext}`);
    wfd = fs.openSync(tmpPath, writeFlags, 0o600);
    const hasher = crypto.createHash("sha256");
    let total = 0;
    const writeSlice = (buf, len) => {
      total += len;
      if (total > MAX_GENERATED_IMAGE_BYTES) return false;
      hasher.update(buf.subarray(0, len));
      let off = 0;
      while (off < len) off += fs.writeSync(wfd, buf, off, len - off);
      return true;
    };
    if (!writeSlice(chunk, firstRead)) {
      fs.closeSync(wfd); wfd = null;
      try { fs.unlinkSync(tmpPath); } catch { /* 清理超限临时文件忽略 */ }
      return { ok: false, reason: "image_too_large" };
    }
    while (true) {
      const n = fs.readSync(rfd, chunk, 0, chunk.length, total);
      if (n <= 0) break;
      if (!writeSlice(chunk, n)) {
        fs.closeSync(wfd); wfd = null;
        try { fs.unlinkSync(tmpPath); } catch { /* 清理超限临时文件忽略 */ }
        return { ok: false, reason: "image_too_large" };
      }
    }
    try { fs.fsyncSync(wfd); } catch { /* 部分文件系统不支持 fsync 忽略 */ }
    fs.closeSync(wfd); wfd = null;
    return finalizeAtomicImageTemp(tmpPath, resolvedDir, { safeThread, safeItem, hashHex: hasher.digest("hex"), ext, bytes: total });
  } catch (err) {
    if (wfd !== null) { try { fs.closeSync(wfd); } catch { /* 关闭失败句柄忽略 */ } }
    if (tmpPath) { try { fs.unlinkSync(tmpPath); } catch { /* 清理残留临时文件忽略 */ } }
    return { ok: false, reason: err?.code === "ELOOP" ? "symlink_rejected" : (tmpPath ? "write_failed" : "saved_path_unreadable") };
  } finally {
    if (rfd !== null) { try { fs.closeSync(rfd); } catch { /* 关闭只读句柄忽略 */ } }
  }
}

function decodeResultBase64(result) {
  if (typeof result !== "string" || !result) {
    return { ok: false, reason: "no_result_payload" };
  }
  const stripped = result.trim().replace(DATA_URI_PREFIX_RE, "");
  if (!stripped) return { ok: false, reason: "empty_base64" };
  if (stripped.length > Math.ceil(MAX_BASE64_CHARS * 1.15)) {
    return { ok: false, reason: "base64_too_large" };
  }
  const b64 = /\s/.test(stripped) ? stripped.replace(/\s+/g, "") : stripped;
  if (!b64) return { ok: false, reason: "empty_base64" };
  if (b64.length > MAX_BASE64_CHARS) return { ok: false, reason: "base64_too_large" };

  const pad = b64.endsWith("==") ? 2 : (b64.endsWith("=") ? 1 : 0);
  const estBytes = Math.floor((b64.length * 3) / 4) - pad;
  if (estBytes > MAX_GENERATED_IMAGE_BYTES) {
    return { ok: false, reason: "image_too_large" };
  }

  const buf = Buffer.from(b64, "base64");
  if (!buf.length) return { ok: false, reason: "empty_base64" };
  if (buf.length > MAX_GENERATED_IMAGE_BYTES) {
    return { ok: false, reason: "image_too_large" };
  }
  return { ok: true, buf };
}

/** 将 Codex imageGeneration 产物安全流式复制到 <workspace>/uploads/generated/，绝不改写原文件 */
export function materializeCodexGeneratedImage(item, {
  workspace = CFG.workspace, threadId = "", itemId = "", allowedSourceRoots = null,
} = {}) {
  if (!item || typeof item !== "object") {
    return { ok: false, reason: "invalid_item" };
  }
  const hasSavedPath = typeof item.savedPath === "string" && item.savedPath.trim().length > 0;
  const hasResult = typeof item.result === "string" && item.result.trim().length > 0;
  if (!hasSavedPath && !hasResult) return { ok: false, reason: "no_image_source" };

  const wsRaw = String(workspace || CFG.workspace || "").trim();
  const dirRes = resolveGeneratedOutDir(wsRaw);
  if (!dirRes.ok) return dirRes;
  const { resolvedDir } = dirRes;
  const safeThread = sanitizeToken(threadId, 24) || "thr";
  const safeItem = sanitizeToken(itemId || item.id, 24) || "img";

  let lastReason = "no_image_source";
  if (hasSavedPath) {
    const streamRes = streamSavedImageToDir(item.savedPath, resolvedDir, { safeThread, safeItem, workspace: wsRaw, allowedSourceRoots });
    if (streamRes.ok) return streamRes;
    lastReason = streamRes.reason;
  }
  if (!hasResult) return { ok: false, reason: lastReason };

  const b64Res = decodeResultBase64(item.result);
  if (!b64Res.ok) return { ok: false, reason: b64Res.reason };
  const buf = b64Res.buf;
  const ext = detectImageExt(buf);
  if (!ext) return { ok: false, reason: "invalid_image_magic" };

  const tmpPath = path.resolve(resolvedDir, `.tmp-${process.pid}-${Date.now()}-${crypto.randomBytes(6).toString("hex")}.${ext}`);
  const writeFlags = fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | (fs.constants.O_NOFOLLOW || 0);
  let wfd = null;
  try {
    wfd = fs.openSync(tmpPath, writeFlags, 0o600);
    for (let off = 0; off < buf.length; off += STREAM_CHUNK_BYTES) {
      let wrote = 0;
      const len = Math.min(STREAM_CHUNK_BYTES, buf.length - off);
      while (wrote < len) wrote += fs.writeSync(wfd, buf, off + wrote, len - wrote);
    }
    try { fs.fsyncSync(wfd); } catch { /* 部分文件系统不支持 fsync 忽略 */ }
    fs.closeSync(wfd); wfd = null;
    const hashHex = crypto.createHash("sha256").update(buf).digest("hex");
    return finalizeAtomicImageTemp(tmpPath, resolvedDir, { safeThread, safeItem, hashHex, ext, bytes: buf.length });
  } catch {
    if (wfd !== null) { try { fs.closeSync(wfd); } catch { /* 关闭失败句柄忽略 */ } }
    try { fs.unlinkSync(tmpPath); } catch { /* 清理残留临时文件忽略 */ }
    return { ok: false, reason: "write_failed" };
  }
}

/** 构造与 ui-blocks.js MD_IMG_LINE_RE 严格匹配的独立行 Markdown 图片块 */
export function formatImageGenMarkdown(safePath, revisedPrompt = "", existingText = "") {
  const alt = String(revisedPrompt || "")
    .replace(/[\r\n\[\]<>]+/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 120) || "AI 生成图片";
  const cleanPath = String(safePath || "").replace(/[\r\n<>]+/g, "");
  const prev = typeof existingText === "string" ? existingText : "";
  const lead = !prev ? ""
    : /(?:\r?\n){2}$/.test(prev) ? ""
    : /(?:\r?\n)$/.test(prev) ? "\n"
    : "\n\n";
  return `${lead}![${alt}](<${cleanPath}>)\n\n`;
}

function formatResetTimestamp(raw) {
  if (raw == null || raw === "") return "";
  let d = null;
  if (typeof raw === "number" || (typeof raw === "string" && /^\d+(?:\.\d+)?$/.test(raw.trim()))) {
    const n = Number(raw);
    if (Number.isFinite(n) && n > 0) {
      d = new Date(n < 1e12 ? n * 1000 : n);
    }
  } else if (typeof raw === "string") {
    const ms = Date.parse(raw);
    if (Number.isFinite(ms)) d = new Date(ms);
  }
  if (!d || !Number.isFinite(d.getTime())) return "";
  const pad = (x) => String(x).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function formatFailureInner(failure, depth = 0) {
  if (failure == null || failure === "") return "图片生成失败";
  if (typeof failure === "string") {
    const s = failure.trim();
    if (!s) return "图片生成失败";
    if (USAGE_LIMIT_RE.test(s)) return "生图额度已用完，请稍后再试";
    return s.slice(0, 500);
  }
  if (typeof failure === "object") {
    const kind = String(failure.type || failure.code || failure.kind || failure.reason || "").trim();
    const normKind = kind.replace(/[\s_-]+/g, "").toLowerCase();
    if (normKind === "usagelimitexceeded") {
      const resetStr = formatResetTimestamp(
        failure.resetsAt ?? failure.resets_at ?? failure.resetAt ?? failure.reset_at
      );
      return resetStr
        ? `生图额度已用完（重置时间：${resetStr}）`
        : "生图额度已用完，请稍后再试";
    }
    if (typeof failure.message === "string" && failure.message.trim()) {
      const msg = failure.message.trim();
      if (USAGE_LIMIT_RE.test(msg)) {
        const resetStr = formatResetTimestamp(
          failure.resetsAt ?? failure.resets_at ?? failure.resetAt ?? failure.reset_at
        );
        return resetStr
          ? `生图额度已用完（重置时间：${resetStr}）`
          : "生图额度已用完，请稍后再试";
      }
      return msg.slice(0, 500);
    }
    if (failure.error != null && depth < 3) {
      return formatFailureInner(failure.error, depth + 1);
    }
    try {
      return JSON.stringify(failure).slice(0, 500);
    } catch { /* 循环引用失败对象回退文案 */
      return "图片生成失败";
    }
  }
  return String(failure).slice(0, 500);
}

/** 将 imageGeneration 失败负载格式化为可读文案并统一脱敏 */
export function formatImageGenFailure(failure) {
  return redactLiveOutput(formatFailureInner(failure, 0));
}

const MAT_ERR_LABELS = {
  symlink_rejected: "源路径为符号链接，已拒绝读取",
  unauthorized_source_path: "源路径不在受权目录内，已拒绝读取",
  output_symlink_rejected: "目标路径为符号链接，已拒绝写入",
  output_dir_invalid: "输出目录无效或包含符号链接",
  output_dir_unwritable: "输出目录不可写",
  invalid_image_magic: "图片格式无效",
  image_too_large: "图片体积超出上限",
  base64_too_large: "图片数据超出上限",
  saved_path_unreadable: "无法读取生成的图片文件",
  no_image_source: "缺少可用图片内容",
  empty_file: "图片文件为空",
  empty_base64: "图片数据为空",
  write_failed: "写入工作区失败",
};

function formatMaterializeError(reason) {
  const code = String(reason || "unknown").replace(/[^A-Za-z0-9_-]+/g, "_").slice(0, 64) || "unknown";
  const label = MAT_ERR_LABELS[code];
  return redactLiveOutput(label ? `图片保存失败（${label}：${code}）` : `图片保存失败（${code}）`);
}

/** 翻译 Codex imageGeneration ThreadItem（started / completed） */
export function handleImageGenerationItem(item, {
  done, id, state, emit, ensureToolStart, finishTool, flushThinkSplit, emitPlainText,
}) {
  const promptInput = { revisedPrompt: item.revisedPrompt || "" };
  const normStatus = String(item.status || "").toLowerCase();
  if (!done) {
    flushThinkSplit?.(state, emit);
    ensureToolStart(state, emit, id, "ImageGeneration", promptInput, "image");
    return true;
  }
  if (!state.emittedImageIds) state.emittedImageIds = new Set();
  if (state.emittedImageIds.has(id) && state.tools?.get(id)?.done) {
    return true;
  }

  if (normStatus === "cancelled" || normStatus === "canceled" || normStatus === "declined") {
    flushThinkSplit?.(state, emit);
    finishTool(state, emit, id, {
      name: "ImageGeneration", kind: "image", input: promptInput, output: "", status: normStatus,
    });
    return true;
  }

  if ((normStatus === "generating" || normStatus === "inprogress" || normStatus === "in_progress")
    && !item.result && !item.savedPath) {
    flushThinkSplit?.(state, emit);
    ensureToolStart(state, emit, id, "ImageGeneration", promptInput, "image");
    return true;
  }

  const isFailed = Boolean(item.failure) || normStatus === "failed" || normStatus === "error";
  if (isFailed) {
    const errMsg = formatImageGenFailure(item.failure || item.error || "image generation failed");
    flushThinkSplit?.(state, emit);
    finishTool(state, emit, id, {
      name: "ImageGeneration", kind: "image", input: promptInput, output: errMsg, status: "failed",
    });
    return true;
  }

  const mat = materializeCodexGeneratedImage(item, {
    workspace: state.workspace || CFG.workspace,
    threadId: state.threadId || "",
    itemId: id,
  });
  if (!mat.ok) {
    flushThinkSplit?.(state, emit);
    finishTool(state, emit, id, {
      name: "ImageGeneration",
      kind: "image",
      input: promptInput,
      output: formatMaterializeError(mat.reason),
      status: "failed",
    });
    return true;
  }

  const nextInput = { ...promptInput, savedPath: mat.path };
  flushThinkSplit?.(state, emit);
  const rec = finishTool(state, emit, id, {
    name: "ImageGeneration",
    kind: "image",
    input: nextInput,
    output: mat.path,
    status: String(item.status || "completed"),
  });
  if (rec) rec.input = nextInput;
  const seg = Array.isArray(state.segments)
    ? state.segments.find((s) => s.type === "tool_use" && s.id === id)
    : null;
  if (seg) seg.input = nextInput;
  if (!state.emittedImageIds.has(id)) {
    state.emittedImageIds.add(id);
    emitPlainText(state, emit, formatImageGenMarkdown(mat.path, item.revisedPrompt, state.text), id);
  }
  return true;
}
