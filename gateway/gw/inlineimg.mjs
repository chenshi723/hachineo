// 图片随消息直接发（第三方兼容兜底，接口设置里勾了才做）
//
// 平常的路：附件只以 @路径 接在消息末尾，claude 用 Read 读回来，图在 tool_result 里。官方接口和多数厂商都认。
// 有的第三方调用方式把 Anthropic 转成 OpenAI 时不映射 tool_result 里的 image：要么整块丢，要么把 base64 当文字塞给模型，
// 模型就照着乱码编一张图出来。勾上之后，消息里提到的图片再各带一份 image 块跟在用户消息里（这个位置各家都认）。
// 两条路并存：@路径 文字一字不动，模型照样能 Read、能拿路径改文件；只是多一份图。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFile } from "node:child_process";
import { log } from "./config.mjs";
import { pathBlocked, safeFilePath } from "./files.mjs";
import { readSmallFile } from "./saferead.mjs";
import { extractAtPaths } from "./inlinemedia.mjs";
import { buildMagickBudget, sniffImage } from "./imgfix.mjs";

const MAX_IMAGES = 5;
const MAX_CANDIDATES = MAX_IMAGES * 4;     // 扫描候选上限：防止前几张失败/不可转码的图饿死后续正常图片配额
const MAX_RAW = 3.75 * 1024 * 1024;        // base64 后 5 MB 是官方单图上限，第三方只会更紧
const MAX_SHRINK = 64 * 1024 * 1024;       // 再大的原图不交给 magick 缩（缩在别的进程里，但也要读、要时间），只走 Read
const IMG_EXT = /\.(?:png|jpe?g|jfif|gif|webp|bmp|heic|heif|hif|avif)$/i;

/** 路径核验：brain/ 产物只读放行，但只限真实路径仍是图片扩展名的普通文件（nlink===1 由 safeFilePath 核过），
 *  和前端缩略图读得到的一致（P2-12） */
function checkImage(p) {
  const r = safeFilePath(p, { allowBrainRead: true });
  if (r.error || !r.file) return null;
  if (r.readonly && !IMG_EXT.test(r.file)) return null;
  if (!r.readonly && pathBlocked(r.file)) return null;
  return r;
}

/** 按文件头认格式：扩展名和内容对不上时，按扩展名报 media_type 会被拒 */
function sniff(buf) {
  if (buf.length < 12) return null;
  if (buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return "image/jpeg";
  if (buf.readUInt32BE(0) === 0x89504e47) return "image/png";
  if (buf.toString("latin1", 0, 4) === "GIF8") return "image/gif";
  if (buf.toString("latin1", 0, 4) === "RIFF" && buf.toString("latin1", 8, 12) === "WEBP") return "image/webp";
  return null;
}

function isBmp(buf) {
  if (!buf || buf.length < 26 || buf[0] !== 0x42 || buf[1] !== 0x4d) return false;
  const dib = buf.readUInt32LE(14);
  return dib === 12 || dib === 40 || dib === 52 || dib === 56 || dib === 64 || dib === 108 || dib === 124;
}

/** 这家要不要兜底：设置里勾了的 */
export const wantsInline = (P) => !!(P && P.inlineImages);

function collectImageRefs(msg, limit) {
  const out = [];
  for (const p of extractAtPaths(msg)) {
    if (!IMG_EXT.test(p)) continue;
    const r = checkImage(p);
    if (!r || out.includes(r.file)) continue;
    out.push(r.file);
    if (out.length >= limit) break;
  }
  return out;
}

/** 消息里提到的图片路径（去重、存在的、最多 5 张；返回真实路径以配合 O_NOFOLLOW 防软链 TOCTOU） */
export function imageRefs(msg) {
  return collectImageRefs(msg, MAX_IMAGES);
}

// 先看大小、只读文件头认格式，合适了才整读；统一 O_NOFOLLOW | O_NONBLOCK 防 FIFO 挂死与软链替换（P1-24）
function safeReadImage(f, max) {
  let fd = -1;
  try {
    const r = checkImage(f);
    if (!r) return null;
    fd = fs.openSync(r.file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | (fs.constants.O_NONBLOCK || 0));
    const st = fs.fstatSync(fd);
    if (!st.isFile() || st.dev !== r.dev || st.ino !== r.ino || st.size > max) return null;
    if (r.readonly && st.nlink !== 1) return null;   // brain/ 只认单链接：硬链可能指向私有文件
    const buf = Buffer.alloc(st.size);
    let off = 0;
    while (off < buf.length) {
      const n = fs.readSync(fd, buf, off, buf.length - off, off);
      if (!n) break;
      off += n;
    }
    return buf.subarray(0, off);
  } catch { return null; }
  finally { if (fd >= 0) try { fs.closeSync(fd); } catch { /* 读取魔数后释放文件句柄 */ } }
}
const sizeOf = (f) => { try { const s = fs.lstatSync(f); return s.isFile() ? s.size : -1; } catch { return -1; } };
function head(f) {
  let fd = -1;
  try {
    const r = checkImage(f);
    if (!r) return Buffer.alloc(0);
    fd = fs.openSync(r.file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | (fs.constants.O_NONBLOCK || 0));
    const st = fs.fstatSync(fd);
    if (!st.isFile() || st.dev !== r.dev || st.ino !== r.ino) return Buffer.alloc(0);
    if (r.readonly && st.nlink !== 1) return Buffer.alloc(0);
    const n = Math.min(st.size, 256);
    if (n <= 0) return Buffer.alloc(0);
    const buf = Buffer.alloc(n);
    let off = 0;
    while (off < n) {
      const k = fs.readSync(fd, buf, off, n - off, off);
      if (!k) break;
      off += k;
    }
    return buf.subarray(0, off);
  } catch { return Buffer.alloc(0); }
  finally { if (fd >= 0) try { fs.closeSync(fd); } catch { /* 读图完成后释放只读文件句柄 */ } }
}

function block(buf, filePath = "") {
  if (!buf) return null;
  const mt = sniff(buf);
  if (!mt || buf.length > MAX_RAW) return null;
  const out = { type: "image", source: { type: "base64", media_type: mt, data: buf.toString("base64") } };
  if (filePath) out.path = filePath;
  return out;
}

function writeBufToWork(buf, dst) {
  let wfd = -1;
  try {
    const c = fs.constants;
    wfd = fs.openSync(dst, c.O_WRONLY | c.O_CREAT | c.O_EXCL | (c.O_NOFOLLOW || 0), 0o600);
    let off = 0;
    while (off < buf.length) off += fs.writeSync(wfd, buf, off, buf.length - off);
    return off > 0;
  } catch { return false; }
  finally { if (wfd >= 0) try { fs.closeSync(wfd); } catch { /* 写出暂存图后释放文件句柄 */ } }
}

function safeCopyToWork(f, dst, max) {
  let rfd = -1, wfd = -1;
  try {
    const r = checkImage(f);
    if (!r || r.readonly) return false;
    const c = fs.constants;
    rfd = fs.openSync(r.file, c.O_RDONLY | c.O_NOFOLLOW | (c.O_NONBLOCK || 0));
    const st = fs.fstatSync(rfd);
    if (!st.isFile() || st.dev !== r.dev || st.ino !== r.ino || st.size <= 0 || st.size > max) return false;
    wfd = fs.openSync(dst, c.O_WRONLY | c.O_CREAT | c.O_EXCL | (c.O_NOFOLLOW || 0), 0o600);
    const chunk = Buffer.allocUnsafe(Math.min(256 * 1024, st.size));
    let total = 0;
    while (total < max) {
      const n = fs.readSync(rfd, chunk, 0, Math.min(chunk.length, max - total), null);
      if (!n) break;
      let written = 0;
      while (written < n) written += fs.writeSync(wfd, chunk, written, n - written);
      total += n;
    }
    if (total === max) {
      const probe = Buffer.allocUnsafe(1);
      if (fs.readSync(rfd, probe, 0, 1, null) > 0) return false;
    }
    return total > 0;
  } catch { return false; }
  finally {
    if (wfd >= 0) try { fs.closeSync(wfd); } catch { /* 复制结束后释放目标写句柄 */ }
    if (rfd >= 0) try { fs.closeSync(rfd); } catch { /* 复制结束后释放源读句柄 */ }
  }
}

/** 太大的图缩到长边 1568（官方建议的尺寸）再发；严格环境变量白名单 + 无特殊字符 work/in 拷贝 + 资源上限 + AbortSignal */
function shrink(input, { tmpDir, env, signal } = {}) {
  if (signal?.aborted) return Promise.resolve(null);
  const work = path.join(tmpDir, `.inline-work-${process.pid}-${Date.now().toString(36)}-${crypto.randomBytes(4).toString("hex")}`);
  const inFile = path.join(work, "in");
  const out = path.join(work, "out.jpg");
  try { fs.mkdirSync(work, { recursive: true, mode: 0o700 }); } catch { return Promise.resolve(null); }
  const okIn = Buffer.isBuffer(input) ? writeBufToWork(input, inFile) : safeCopyToWork(input, inFile, MAX_SHRINK);
  if (!okIn || signal?.aborted) {
    try { fs.rmSync(work, { recursive: true, force: true }); } catch (e) { if (e?.code !== "ENOENT") log(`[图片随消息] 清理取消任务临时目录失败：${e?.message || e}`); }
    return Promise.resolve(null);
  }
  const { env: cleanEnv, limits } = buildMagickBudget(env, work);
  return new Promise((ok) => {
    try {
      execFile(
        "magick",
        [...limits, inFile + "[0]", "-auto-orient", "-resize", "1568x1568>", "-quality", "85", "jpg:" + out],
        { timeout: 30000, env: cleanEnv, cwd: work, killSignal: "SIGKILL", ...(signal ? { signal } : {}) },
        (err) => {
          let buf = null;
          if (!err && !signal?.aborted) buf = readSmallFile(out, MAX_RAW + 1, "");
          try { fs.rmSync(work, { recursive: true, force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[图片随消息] 清理缩图临时目录失败：${rmErr?.message || rmErr}`); }
          ok(buf);
        },
      );
    } catch (e) {
      log(`[图片随消息] 启动缩图进程失败：${e?.message || e}`);
      try { fs.rmSync(work, { recursive: true, force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[图片随消息] 清理异常临时目录失败：${rmErr?.message || rmErr}`); }
      ok(null);
    }
  });
}

/** 起一轮之前用：太大的图与 HEIF/HEIC/AVIF/BMP 会先转缩（env 给 claude 那套，magick 在它的 PATH 里） */
export async function inlineImages(msg, P, { tmpDir, env, signal } = {}) {
  if (!wantsInline(P)) return [];
  const blocks = [];
  for (const f of collectImageRefs(msg, MAX_CANDIDATES)) {
    if (signal?.aborted || blocks.length >= MAX_IMAGES) break;
    const size = sizeOf(f);
    if (size <= 0) continue;
    let b = null;
    try {
      const h = head(f);
      const webMime = sniff(h);
      if (webMime) {
        if (size <= MAX_RAW) {
          b = block(safeReadImage(f, MAX_RAW), f);
        } else if (size <= MAX_SHRINK && tmpDir && !pathBlocked(f)) {
          // brain/ 超大常规 Web 图不交给 magick 缩，只走 Read（P2-12）
          const s = await shrink(f, { tmpDir, env, signal });
          if (s) b = block(s, f);
        }
      } else if (size <= MAX_SHRINK && tmpDir) {
        const imgInfo = sniffImage(h);
        const needConvert = (imgInfo && imgInfo.kind !== "web") || isBmp(h);
        if (needConvert) {
          if (pathBlocked(f)) {
            // brain/ 内 HEIC/HEIF/AVIF/BMP：严守 P2-12 不把 brain/ 路径交给外部进程，先 O_NOFOLLOW+fstat(nlink===1) 安全读入 Buffer 再写 work/in 转码
            const rawBuf = safeReadImage(f, MAX_SHRINK);
            if (rawBuf) {
              const s = await shrink(rawBuf, { tmpDir, env, signal });
              if (s) b = block(s, f);
            }
          } else {
            const s = await shrink(f, { tmpDir, env, signal });
            if (s) b = block(s, f);
          }
        }
      }
    } catch { continue; }
    if (signal?.aborted) break;
    if (b) blocks.push(b); else log(`[图片随消息] ${path.basename(f)} 没带上（格式不认或太大且缩不了），只走 Read`);
  }
  return blocks;
}

/** 插话用（同步写 stdin，不能等）：只带不用缩的 Web 直发图 */
export function inlineImagesSync(msg, P) {
  if (!wantsInline(P)) return [];
  const blocks = [];
  for (const f of collectImageRefs(msg, MAX_CANDIDATES)) {
    if (blocks.length >= MAX_IMAGES) break;
    let b = null;
    const size = sizeOf(f);
    try {
      if (size > 0 && size <= MAX_RAW && sniff(head(f))) {
        b = block(safeReadImage(f, MAX_RAW), f);
      }
    } catch (e) { log(`[图片随消息] 同步读取图片块异常 (${path.basename(f)})：${e?.message || e}`); }
    if (b) blocks.push(b); else log(`[图片随消息] ${path.basename(f)} 没带上（插话里不缩图），只走 Read`);
  }
  return blocks;
}
