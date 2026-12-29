// 上传的图片按内容认格式（群友 11-08：抖音存下来的图名叫 .png / .jpg，内容其实是 HEIF / AVIF）。
// 扩展名和内容对不上时：
//   - 内容是 JPEG / PNG / GIF / WebP：只把扩展名改对。claude 的 Read 按扩展名报 media_type，对不上会被接口拒，模型就看不到图；
//   - 内容是 HEIF / AVIF：界面预览不了、多数接口也不收，用 magick 转成 JPEG 交出去；转不了就把扩展名改成真实的，至少不再冒充 PNG。
// 只看图片扩展名（和没有扩展名）的文件，别的照旧。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFile } from "node:child_process";
import { log } from "./config.mjs";

const MAX_FIX_BYTES = 64 * 1024 * 1024;
const IMG_EXT = new Set(["", ".png", ".jpg", ".jpeg", ".jfif", ".gif", ".webp", ".heic", ".heif", ".hif", ".avif", ".bmp"]);
const VIDEO_MAJORS = new Set([
  "mp41", "mp42", "qt  ", "m4v ", "m4a ", "m4b ", "3gp4", "3gp5", "3gp6", "3gp7", "3g2a", "3g2b", "f4v ",
  "isom", "iso2", "iso5", "iso6", "dash", "avc1", "mp4v",
]);
const VIDEO_COMPAT = new Set(["mp41", "mp42", "qt  ", "m4v "]);
const EXPLICIT_HEIF_BRANDS = new Set(["heic", "heix", "heim", "heis", "hevm", "hevs"]);
const AVIF_BRANDS = new Set(["avif", "avis"]);
const MAGICK_ENV_ALLOW = ["PATH", "LD_LIBRARY_PATH", "LANG", "LC_ALL", "CCAPP_LOADER_BIN", "CCAPP_EXEC", "MAGICK_CONFIGURE_PATH", "FONTCONFIG_FILE", "PREFIX"];
// Android targetSdk >= 29 (W^X) 下 libccrun / exec-shim / termux-exec 所需的只读加载器变量（仅从网关自身 process.env 继承，同 pdf-tools.mjs）
const MAGICK_WX_SHIM = [
  "CCAPP_LD", "CCAPP_BIONIC_PRELOAD", "CCAPP_GLIBC_LIB", "CCAPP_GLIBC_PRELOAD",
  "TERMUX_APP__DATA_DIR", "TERMUX_APP__LEGACY_DATA_DIR", "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE", "ANDROID__BUILD_VERSION_SDK",
];
export const MAGICK_LIMITS = Object.freeze([
  "-limit", "memory", "256MiB",
  "-limit", "map", "512MiB",
  "-limit", "width", "32768",
  "-limit", "height", "32768",
  "-limit", "area", "120MP",
]);

/** 构造受控 ImageMagick 子进程环境白名单与解码资源预算（质量、缩放、超时与取消策略由调用方各自独立管理） */
export function buildMagickBudget(srcEnv, work) {
  const base = srcEnv || process.env;
  const env = { HOME: work, TMPDIR: work };
  for (const k of MAGICK_ENV_ALLOW) {
    if (base[k] != null) env[k] = String(base[k]);
  }
  for (const k of MAGICK_WX_SHIM) {
    if (process.env[k] != null) env[k] = String(process.env[k]);
  }
  if (process.env.CCAPP_BIONIC_PRELOAD) env.LD_PRELOAD = process.env.CCAPP_BIONIC_PRELOAD;
  return { env, limits: [...MAGICK_LIMITS] };
}

/** 按文件头认：{ ext, kind: "web"（WebView 和接口都认）| "heif" | "avif" } 或 null */
export function sniffImage(buf) {
  if (!buf || buf.length < 12) return null;
  if (buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return { ext: ".jpg", kind: "web" };
  if (buf.readUInt32BE(0) === 0x89504e47) return { ext: ".png", kind: "web" };
  if (buf.toString("latin1", 0, 4) === "GIF8") return { ext: ".gif", kind: "web" };
  if (buf.toString("latin1", 0, 4) === "RIFF" && buf.toString("latin1", 8, 12) === "WEBP") return { ext: ".webp", kind: "web" };
  if (buf.toString("latin1", 4, 8) === "ftyp") {
    const boxSize = buf.readUInt32BE(0);
    let end, majorOff, compatOff;
    if (boxSize === 1) {
      if (buf.length < 24) return null;
      const largeSize = buf.readBigUInt64BE(8);
      if (largeSize < 24n) return null;
      end = largeSize < BigInt(buf.length) ? Number(largeSize) : buf.length;
      majorOff = 16;
      compatOff = 24;
    } else {
      if (boxSize === 0 || boxSize < 16 || buf.length < 16) return null;
      end = boxSize < buf.length ? boxSize : buf.length;
      majorOff = 8;
      compatOff = 16;
    }
    const brand = buf.toString("latin1", majorOff, majorOff + 4).toLowerCase();
    if (VIDEO_MAJORS.has(brand)) return null;
    if (AVIF_BRANDS.has(brand)) return { ext: ".avif", kind: "avif" };
    if (EXPLICIT_HEIF_BRANDS.has(brand)) return { ext: ".heic", kind: "heif" };
    // 不对 mif1 / msf1 提前短路：先扫描全部 compatible_brands，区分 AVIF（mif1+avif / msf1+avis）与视频容器
    let hasAvif = false, hasAvis = false, hasExplicitHeif = false, hasMif1Compat = false, hasVideoCompat = false;
    for (let off = compatOff; off + 4 <= end; off += 4) {
      const cb = buf.toString("latin1", off, off + 4).toLowerCase();
      if (cb === "avif") hasAvif = true;
      else if (cb === "avis") hasAvis = true;
      else if (EXPLICIT_HEIF_BRANDS.has(cb)) hasExplicitHeif = true;
      else if (cb === "mif1") hasMif1Compat = true;
      else if (VIDEO_COMPAT.has(cb)) hasVideoCompat = true;
    }
    if (hasAvif) return { ext: ".avif", kind: "avif" };
    if (hasAvis && !hasVideoCompat) return { ext: ".avif", kind: "avif" };
    if (hasVideoCompat && !hasExplicitHeif) return null;
    if (hasExplicitHeif) return { ext: ".heic", kind: "heif" };
    if (brand === "mif1" || brand === "msf1" || hasMif1Compat) return { ext: ".heic", kind: "heif" };
  }
  return null;
}
const sameExt = (a, b) => a === b || (a === ".jpeg" && b === ".jpg") || (a === ".heif" && b === ".heic");

function head(file) {
  const fd = fs.openSync(file, "r");
  try { const b = Buffer.alloc(256); return b.subarray(0, fs.readSync(fd, b, 0, 256, 0)); } finally { fs.closeSync(fd); }
}

/** HEIF / AVIF → JPEG（magick 在工具包里；严格环境变量白名单 + 一次性隔离目录 + 解码资源上限） */
async function toJpeg(src, dst) {
  let srcEnv;
  // 和 inlineimg 缩图同一套工具环境（PATH 里有工具包的 magick）；别用 termEnv，它会顺手写终端的钥匙文件
  try { srcEnv = { ...(await import("./claude.mjs")).toolEnv() }; } catch { srcEnv = { ...process.env }; }
  // 工具包的 bin 在前，网关自己的 PATH 兜底（找不到 magick 就按真实格式命名，见下）
  srcEnv.PATH = [srcEnv.PATH, process.env.PATH].filter(Boolean).join(":");
  const work = path.join(path.dirname(dst), `.imgfix-${crypto.randomBytes(6).toString("hex")}`);
  fs.mkdirSync(work, { recursive: true, mode: 0o700 });
  const { env, limits } = buildMagickBudget(srcEnv, work);
  return new Promise((ok) => {
    execFile("magick", [...limits, src + "[0]", "-auto-orient", "-quality", "90", "jpg:" + dst], { timeout: 60000, env, cwd: work, killSignal: "SIGKILL" }, (err) => {
      fs.rmSync(work, { recursive: true, force: true });
      let good = false;
      try { good = !err && sniffImage(head(dst))?.ext === ".jpg"; } catch { /* 转码产物不存在或头字节不可读，按转码失败处理 */ }
      if (!good) { try { fs.rmSync(dst, { force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[upload] 清理失败 JPEG 暂存文件异常：${rmErr?.message || rmErr}`); } if (err) log(`[upload] 转 JPEG 失败：${String(err.message).slice(0, 200)}`); }
      ok(good);
    });
  });
}

/** 上传收完、挂名之前用：返回该用的扩展名（可能换了），file 的内容可能被就地换成 JPEG。不是图片 / 认不出：原样返回 ext */
export async function fixUploadedImage(file, ext) {
  const e = String(ext || "").toLowerCase();
  if (!IMG_EXT.has(e)) return ext;
  let s = null;
  try { s = sniffImage(head(file)); } catch (e) { log(`[upload] 嗅探上传图片魔数失败：${e?.message || e}`); }
  if (!s) return ext;
  if (s.kind === "web") return sameExt(e, s.ext) ? ext : s.ext;
  // 超过 64 MB 的 HEIF / AVIF 跳过转码仅修正扩展名，防止解码 OOM
  let sz = 0;
  try { sz = fs.statSync(file).size; } catch { return sameExt(e, s.ext) ? ext : s.ext; }
  if (sz > MAX_FIX_BYTES) {
    log(`[upload] ${path.basename(file)} 体积 ${sz}B 超出 ${MAX_FIX_BYTES}B 上限，跳过转 JPEG 仅修正扩展名`);
    return sameExt(e, s.ext) ? ext : s.ext;
  }
  // HEIF / AVIF：转 JPEG；转不了就按真实格式命名
  const out = file + ".jpg";
  if (await toJpeg(file, out)) {
    try { fs.renameSync(out, file); return ".jpg"; } catch (e) { log(`[upload] 替换转码后 JPEG 失败：${e?.message || e}`); try { fs.rmSync(out, { force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[upload] 清理未替换 JPEG 失败：${rmErr?.message || rmErr}`); } }
  }
  return sameExt(e, s.ext) ? ext : s.ext;
}
