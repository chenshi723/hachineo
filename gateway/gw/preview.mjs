import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { MIME, NEXT, readJsonObj, sendJson } from "./http.mjs";
import { fileRoots, safeFilePath } from "./files.mjs";
import { CFG, PATHS, log } from "./config.mjs";
import { APP } from "./appfiles.mjs";

// ── HTML 预览 ─────────────────────────────────────────────────────────
// 查看器里渲染 HTML：另起一个只读的小服务（随机端口，地址用 localhost），和界面（127.0.0.1:端口）不同站点——
// 预览页里的脚本拿不到界面的 Cookie，也过不了 /api 的 Origin 校验，Claude 写的网页随便跑也碰不到网关。
// 每次预览发一张随机凭证，只能读那个 HTML 所在目录里的东西；路径照样过 safeFilePath（密钥、私有目录照旧拦）。
// 网址形如 http://localhost:<端口>/<凭证>/index.html，相对路径自然解析；"/assets/x.js" 这种站点绝对路径按 Referer 里的凭证找回来。
// "../assets/x.css"（页面在子目录、资源在上级，生成的网站常这样）会被浏览器规整成 /assets/x.css，同样走 Referer；
// 这两种在页面目录里找不到时往上找，但能往上找到哪一层在发凭证时就定死（最多 UP_LEVELS 层），
// 而且绝不爬进「大目录」：存储根、存储根下一级（Download、DCIM…）、工作区根、文件面板的快捷入口。
// 否则 /sdcard/Download/a.html 里的脚本能借 Referer 爬到 /sdcard，把相册整个读走（10-25 安全审计 H-1）。
// 页面本身就在存储根时，凭证只认这一个文件。
const UP_LEVELS = 3;
// 凭证闲置这么久就作废；预览页一直在用（每次取资源）就顺延（原来固定 12 小时，审查 10-29 高1）
const CAP_IDLE = 3600e3;
// 交给系统浏览器打开的独立只读能力：更短闲置时长（15 分钟）且带绝对上限（60 分钟），到期自动失效、绝不暴露网关主凭据
const EXT_CAP_IDLE = 15 * 60e3;
const EXT_CAP_MAX_TTL = 60 * 60e3;
const capExpired = (g, now) => !g || g.exp < now || (g.maxExp > 0 && g.maxExp < now);
// 预览页的脚本能读到它所在目录树里的文件，所以这些一概不交：以点开头的路径（.env、.git、.npmrc…）、私钥证书一类
// 大小写不敏感：/sdcard 不区分大小写，.SSH/ID_RSA/SERVER.PEM 这类变体也指得到同一个文件（196 网关安全二轮）
const PREVIEW_DENY = /(^|\/)\.(?!well-known(\/|$))|\.(pem|key|p12|pfx|jks|keystore|kdbx|gpg|asc)$|(^|\/)id_[a-z0-9]+(\.pub)?$/i;
const PREVIEW = { server: null, port: 0, starting: null, caps: new Map() };
// 不联网（默认）：预览页能读到它所在目录树里的文件，没有外发通道这些才出不去（审查 v0513b 中-5）。
// 脚本照常跑（内联、eval 都许），资源只许从本机预览服务来；被拦的地址经 report-uri 报回来，查看器提示可以一键允许联网。
// 页面把自己跳到外站这种 CSP 管不了，由壳在原生层拦（MainActivity.pvOffline）
const PV_CSP = (cap) => "default-src 'self' data: blob: 'unsafe-inline' 'unsafe-eval'; connect-src 'self'; form-action 'self'; base-uri 'self'; "
  + `frame-src 'self' data: blob:; worker-src 'self' blob:; prefetch-src 'none'; report-uri /__cc/csp/${cap}`;
const WEBRTC_FREEZE_STUB = '<script>(function(){var f=function(){throw new DOMException("WebRTC blocked in offline preview","SecurityError");};'
  + '["RTCPeerConnection","webkitRTCPeerConnection","mozRTCPeerConnection"].forEach(function(k){'
  + 'try{Object.defineProperty(window,k,{value:f,writable:false,configurable:false});}catch(e){void 0}});})();</script>';
const BLOCKED_MAX = 20;
const MAX_HTML_INJECT_BYTES = 16 * 1024 * 1024;
const UNSUPPORTED_CHARSET_RE = /^(?:utf-?16(?:le|be)?|utf-?32(?:le|be)?|ucs-?[24]|iso-?2022(?:-[a-z0-9-]+)?|ebcdic(?:-[a-z0-9-]+)?|ibm0?37|cp0?37)$/i;

function hasUnsupportedMetaCharset(attrs) {
  if (!attrs) return false;
  const direct = String(attrs.charset || "").trim().replace(/^["']|["']$/g, "");
  if (direct && UNSUPPORTED_CHARSET_RE.test(direct)) return true;
  if (String(attrs["http-equiv"] || "").trim().toLowerCase() === "content-type") {
    const m = /charset\s*=\s*["']?([a-z0-9._+-]+)/i.exec(String(attrs.content || ""));
    if (m && UNSUPPORTED_CHARSET_RE.test(m[1])) return true;
  }
  return false;
}

/** HTML5 属性引号感知标签扫描器：严格区分单/双引号属性中的 '>' 与真实标签结束符 */
function scanHtmlStartTag(src, start) {
  const n = src.length;
  let i = start + 1;
  while (i < n && /[A-Za-z0-9:-]/.test(src[i])) i++;
  const nameLower = src.slice(start + 1, i).toLowerCase();
  if (!nameLower) return { ok: false, reason: "invalid_tag" };
  const attrs = nameLower === "meta" ? {} : null;
  let state = "before_name", attrName = "", valStart = 0;
  const recordAttr = (k, v) => { if (attrs && k) attrs[k.toLowerCase()] = v; };
  while (i < n) {
    const ch = src[i];
    if (state === "before_name") {
      if (ch === ">") return { ok: true, nameLower, tagEnd: i + 1, attrs };
      if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r" || ch === "\f" || ch === "/") { i++; continue; }
      const ns = i;
      while (i < n && !/[\s=/>]/.test(src[i])) i++;
      attrName = src.slice(ns, i);
      state = "after_name";
      continue;
    }
    if (state === "after_name") {
      if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r" || ch === "\f") { i++; continue; }
      if (ch === "=") { i++; state = "before_val"; continue; }
      recordAttr(attrName, "");
      if (ch === ">") return { ok: true, nameLower, tagEnd: i + 1, attrs };
      state = "before_name";
      continue;
    }
    if (state === "before_val") {
      if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r" || ch === "\f") { i++; continue; }
      if (ch === '"') { i++; valStart = i; state = "dquote"; continue; }
      if (ch === "'") { i++; valStart = i; state = "squote"; continue; }
      if (ch === ">") { recordAttr(attrName, ""); return { ok: true, nameLower, tagEnd: i + 1, attrs }; }
      valStart = i; state = "unquoted"; continue;
    }
    if (state === "dquote") {
      if (ch === '"') { recordAttr(attrName, src.slice(valStart, i)); i++; state = "before_name"; continue; }
      i++; continue;
    }
    if (state === "squote") {
      if (ch === "'") { recordAttr(attrName, src.slice(valStart, i)); i++; state = "before_name"; continue; }
      i++; continue;
    }
    if (state === "unquoted") {
      if (ch === ">") { recordAttr(attrName, src.slice(valStart, i)); return { ok: true, nameLower, tagEnd: i + 1, attrs }; }
      if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r" || ch === "\f") {
        recordAttr(attrName, src.slice(valStart, i)); i++; state = "before_name"; continue;
      }
      i++;
    }
  }
  return { ok: false, reason: "unclosed_tag" };
}

function scanQuotedDeclEnd(src, start) {
  const n = src.length;
  let quote = "";
  for (let i = start; i < n; i++) {
    const ch = src[i];
    if (quote) { if (ch === quote) quote = ""; continue; }
    if (ch === '"' || ch === "'") { quote = ch; continue; }
    if (ch === ">") return i + 1;
  }
  return -1;
}

function detectUnsupportedRawEncoding(buf) {
  if (!buf || !buf.length) return { ok: true, bomEnd: 0 };
  if (buf.length >= 4 && ((buf[0] === 0x00 && buf[1] === 0x00 && buf[2] === 0xfe && buf[3] === 0xff)
      || (buf[0] === 0xff && buf[1] === 0xfe && buf[2] === 0x00 && buf[3] === 0x00))) {
    return { ok: false, reason: "unsupported_encoding" };
  }
  if (buf.length >= 2 && ((buf[0] === 0xff && buf[1] === 0xfe) || (buf[0] === 0xfe && buf[1] === 0xff))) {
    return { ok: false, reason: "unsupported_encoding" };
  }
  const bomEnd = (buf.length >= 3 && buf[0] === 0xef && buf[1] === 0xbb && buf[2] === 0xbf) ? 3 : 0;
  const probeLen = Math.min(buf.length, 4096);
  for (let i = bomEnd; i < probeLen; i++) {
    if (buf[i] === 0x00) return { ok: false, reason: "unsupported_encoding" };
    if (buf[i] === 0x1b && i + 1 < probeLen && (buf[i + 1] === 0x24 || buf[i + 1] === 0x28)) {
      return { ok: false, reason: "unsupported_encoding" };
    }
  }
  return { ok: true, bomEnd };
}

/** 扫描开头 4 KiB 元标签确认不存在非 ASCII 兼容编码声明，并返回首个可执行插入字节偏移 */
export function findHeadInsertOffset(rawBufOrStr) {
  const buf = Buffer.isBuffer(rawBufOrStr) ? rawBufOrStr : Buffer.from(String(rawBufOrStr ?? ""), "latin1");
  const enc = detectUnsupportedRawEncoding(buf);
  if (!enc.ok) return enc;
  const src = buf.toString("latin1");
  const n = src.length;
  let pos = enc.bomEnd, doctypeEnd = -1, htmlEnd = -1, insertAt = -1;
  const fallbackPos = (cur) => (htmlEnd >= 0 ? htmlEnd : (doctypeEnd >= 0 ? doctypeEnd : cur));
  while (pos < n) {
    while (pos < n && (src[pos] === " " || src[pos] === "\t" || src[pos] === "\n" || src[pos] === "\r" || src[pos] === "\f")) pos++;
    if (pos >= n) break;
    if (src[pos] !== "<") { insertAt = fallbackPos(enc.bomEnd); break; }
    if (src.startsWith("<!--", pos)) {
      const end = src.indexOf("-->", pos + 4);
      if (end < 0) return { ok: false, reason: "unclosed_comment" };
      pos = end + 3; continue;
    }
    if (/^<!doctype\b/i.test(src.slice(pos, pos + 16))) {
      const end = scanQuotedDeclEnd(src, pos + 9);
      if (end < 0) return { ok: false, reason: "unclosed_doctype" };
      if (doctypeEnd < 0) doctypeEnd = end;
      pos = end; continue;
    }
    if (/^<!\[cdata\[/i.test(src.slice(pos, pos + 9))) {
      const end = src.indexOf("]]>", pos + 9);
      if (end < 0) return { ok: false, reason: "unclosed_cdata" };
      pos = end + 3; continue;
    }
    if (src[pos + 1] === "!" || src[pos + 1] === "?") {
      const end = scanQuotedDeclEnd(src, pos + 2);
      if (end < 0) return { ok: false, reason: "unclosed_decl" };
      pos = end; continue;
    }
    if (src[pos + 1] === "/") { insertAt = fallbackPos(enc.bomEnd); break; }
    if (!/[A-Za-z]/.test(src[pos + 1] || "")) { insertAt = fallbackPos(enc.bomEnd); break; }
    const tag = scanHtmlStartTag(src, pos);
    if (!tag.ok) return tag;
    if (tag.nameLower === "html") {
      if (htmlEnd < 0) htmlEnd = tag.tagEnd;
      pos = tag.tagEnd; continue;
    }
    if (tag.nameLower === "head") { insertAt = tag.tagEnd; break; }
    if (tag.nameLower === "meta" && hasUnsupportedMetaCharset(tag.attrs)) return { ok: false, reason: "unsupported_encoding" };
    insertAt = fallbackPos(pos);
    break;
  }
  if (insertAt < 0) insertAt = fallbackPos(enc.bomEnd);
  // 复核开头 4 KiB 内是否存在声明非 ASCII 兼容编码的 <meta> 标签（含 <head> 之后）
  const metaLimit = Math.min(n, 4096);
  for (let p = enc.bomEnd; p < metaLimit; ) {
    const lt = src.indexOf("<", p);
    if (lt < 0 || lt >= metaLimit) break;
    if (src.startsWith("<!--", lt)) { const ce = src.indexOf("-->", lt + 4); if (ce < 0) break; p = ce + 3; continue; }
    if (/^<meta(?:\s|>|\/)/i.test(src.slice(lt, lt + 6))) {
      const mt = scanHtmlStartTag(src, lt);
      if (!mt.ok) break;
      if (hasUnsupportedMetaCharset(mt.attrs)) return { ok: false, reason: "unsupported_encoding" };
      p = mt.tagEnd; continue;
    }
    if (/^<(?:script|style)(?:\s|>|\/)/i.test(src.slice(lt, lt + 8))) {
      const st = scanHtmlStartTag(src, lt);
      if (!st.ok) break;
      const closeRe = new RegExp(`</${st.nameLower}\\b[^>]*>`, "i");
      const cm = closeRe.exec(src.slice(st.tagEnd));
      p = cm ? st.tagEnd + cm.index + cm[0].length : metaLimit;
      continue;
    }
    p = lt + 1;
  }
  return { ok: true, offset: insertAt };
}

function readVerifiedBuffer(r) {
  let fd0 = null;
  try {
    fd0 = fs.openSync(r.file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | (fs.constants.O_NONBLOCK || 0));
    const fst = fs.fstatSync(fd0);
    if (!fst.isFile() || fst.size !== r.size || fst.dev !== r.dev || fst.ino !== r.ino) return null;
    return fs.readFileSync(fd0);
  } catch { return null; }
  finally { if (fd0 != null) { try { fs.closeSync(fd0); } catch { /* HTML 预览页读取后释放文件句柄 */ } } }
}
function previewStart() {
  if (PREVIEW.port) return Promise.resolve(PREVIEW.port);
  if (PREVIEW.starting) return PREVIEW.starting;
  PREVIEW.starting = new Promise((resolve, reject) => {
    const srv = http.createServer(previewServe);
    srv.maxConnections = 64;   // 同机应用别把预览端口的连接/FD 耗尽（196 网关安全二轮）
    srv.on("error", (e) => { PREVIEW.starting = null; reject(e); });
    srv.unref();   // 网关有主服务撑着；单测里别让它拖住进程
    // 预览只收 GET 和很小的 CSP 报告：请求头 20 秒、整个请求 60 秒内收完，慢连接别一直挂着
    srv.headersTimeout = 20e3; srv.requestTimeout = 60e3;
    srv.listen(0, "127.0.0.1", () => { PREVIEW.server = srv; PREVIEW.port = srv.address().port; resolve(PREVIEW.port); });
  });
  return PREVIEW.starting;
}
const STORAGE_ROOT = /^\/storage\/(emulated\/\d+|[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})$/;
const real = (d) => { try { return fs.realpathSync(d); } catch { return d; } };
function broadDirs() {
  const out = new Set(["/", "/sdcard", "/storage", "/storage/emulated", "/storage/self", "/data", "/mnt"]);
  for (const d of fileRoots()) out.add(real(d));
  if (CFG.workspace) {
    out.add(real(path.join(CFG.workspace, ".cache")));
    out.add(real(path.join(CFG.workspace, ".cache", "archive-preview")));
  }
  return out;
}
/** 不许当预览根、也不许往上爬进去的目录 */
function isBroad(d, set) {
  // /sdcard 不区分大小写：/sdcard/DOWNLOAD 和 /sdcard/Download 是同一个目录，比较也不能分大小写
  const low = String(d).toLowerCase();
  for (const x of set) if (String(x).toLowerCase() === low) return true;
  if (STORAGE_ROOT.test(d) || STORAGE_ROOT.test(path.dirname(d))) return true;
  return d.split("/").filter(Boolean).length <= 1;
}
function lookupInPreviewBases(bases, only, relSegs, allowUp) {
  const lookup = (base) => {
    let full = path.resolve(base, ...relSegs);
    if (full !== base && !full.startsWith(base + path.sep)) return { status: 403, error: "outside preview folder" };
    if (PREVIEW_DENY.test(path.relative(base, full))) return { status: 403, error: "not served in preview" };
    try { if (fs.statSync(full).isDirectory()) full = path.join(full, "index.html"); } catch (e) { if (e?.code !== "ENOENT") log(`[preview] 检查预览目录状态失败：${e?.message || e}`); }
    const r = safeFilePath(full);
    if (r.error) return r;
    if (r.file !== base && !r.file.startsWith(base + path.sep)) return { status: 403, error: "outside preview folder" };
    if (only && r.file !== only) return { status: 403, error: "outside preview folder" };
    if (PREVIEW_DENY.test(path.relative(base, r.file))) return { status: 403, error: "not served in preview" };
    return r;
  };
  let r = lookup(bases[0]);
  for (let i = 1; allowUp && r.error && r.status !== 403 && i < bases.length; i++) {
    const t = lookup(bases[i]);
    if (!t.error || t.status === 403) { r = t; break; }
  }
  return r;
}

function parseExternalCurrentPath(rawPath) {
  if (typeof rawPath !== "string") return null;
  const trimmed = rawPath.trim();
  if (!trimmed || trimmed === "/" || /%(?:2f|5c|00)/i.test(trimmed)) return null;
  let decoded;
  try { decoded = decodeURIComponent(trimmed); } catch { return null; }
  if (!decoded.startsWith("/") || decoded.includes("\\") || /[\x00-\x1f\x7f]/.test(decoded)) return null;
  const segs = decoded.split("/").filter(Boolean);
  if (!segs.length) return null;
  for (const seg of segs) {
    if (seg === "." || seg === ".." || seg.toLowerCase() === "__cc" || /^[0-9a-f]{24}$/i.test(seg)) return null;
  }
  return segs;
}

async function previewGrant(p, net, { external = false, currentPath = "" } = {}) {
  const r = safeFilePath(p);
  if (r.error) return r;
  const port = await previewStart();
  const now = Date.now();
  for (const [k, v] of PREVIEW.caps) if (capExpired(v, now)) PREVIEW.caps.delete(k);
  const root = path.dirname(r.file), broad = broadDirs();
  // 页面在存储根（或 / 这类）：只放这一个文件；其他大目录（Download、工作区根…）：只在本目录里找，不往上爬
  const only = STORAGE_ROOT.test(root) || root.split("/").filter(Boolean).length <= 1 ? r.file : "";
  const bases = [root];
  if (!isBroad(root, broad)) {
    for (let b = root, i = 0; i < UP_LEVELS; i++) {
      const up = path.dirname(b);
      if (up === b || isBroad(up, broad)) break;
      bases.push(up); b = up;
    }
  }
  const key = root + "\0" + only;
  const encodedName = path.basename(r.file).split("/").map(encodeURIComponent).join("/");
  if (external) {
    // M02：外开时若客户端传来当前虚拟页面路径，按原授权范围（bases/only）精确解析并绑定实际页面，
    // 不为解决 404 而对外部普通请求扩大上查权限；跨到兄弟/上级页时强制离线（M-2）。
    let targetFile = r.file;
    let targetMtime = r.mtime;
    let targetRoot = root;
    let targetBases = bases;
    let targetOnly = only;
    let resolvedCurrentPath = false;
    if (typeof currentPath === "string" && currentPath.trim() && currentPath.trim() !== "/") {
      const relSegs = parseExternalCurrentPath(currentPath);
      if (!relSegs) return { status: 400, error: "bad preview path" };
      const curRes = lookupInPreviewBases(bases, only, relSegs, true);
      if (curRes.error) return curRes;
      targetFile = curRes.file;
      targetMtime = curRes.mtime;
      targetRoot = path.dirname(curRes.file);
      // 保留不超出原授权最高边界的上查集合，防止通过上级页再次往上爬越过原 UP_LEVELS 上限
      const highestBase = bases[bases.length - 1];
      const inAuthorizedTree = (d) => d === highestBase || d.startsWith(highestBase + path.sep);
      targetBases = [targetRoot];
      for (let b = targetRoot, i = 0; i < UP_LEVELS; i++) {
        const up = path.dirname(b);
        if (up === b || isBroad(up, broad) || !inAuthorizedTree(up)) break;
        targetBases.push(up); b = up;
      }
      targetOnly = only ? targetFile : "";
      resolvedCurrentPath = true;
    }
    const targetEncoded = path.basename(targetFile).split("/").map(encodeURIComponent).join("/");
    // 系统浏览器专用能力：每次独立随机签发、不与内置预览复用、默认离线且不继承其他凭证状态、禁止注入调试脚本；
    // 地址用 IPv4 127.0.0.1 匹配回环监听套接字，避免部分 Android 浏览器把 localhost 优先解析到 ::1 失败。
    const cap = crypto.randomBytes(12).toString("hex");
    if (PREVIEW.caps.size >= 200) PREVIEW.caps.delete(PREVIEW.caps.keys().next().value);
    const maxExp = now + EXT_CAP_MAX_TTL;
    const allowNet = net === true && targetFile === r.file;
    const g = {
      root: targetRoot, bases: targetBases, only: targetOnly, key: targetRoot + "\0" + targetOnly,
      external: true, idleMs: EXT_CAP_IDLE, maxExp,
      exp: Math.min(now + EXT_CAP_IDLE, maxExp), page: targetFile, net: allowNet, blocked: new Set(), dt: null,
    };
    PREVIEW.caps.set(cap, g);
    return {
      url: `http://127.0.0.1:${port}/${cap}/${targetEncoded}`,
      mtime: targetMtime, net: g.net, external: true, expiresInMs: EXT_CAP_IDLE,
      ...(resolvedCurrentPath ? { resolvedCurrentPath: true } : {}),
    };
  }
  let cap = [...PREVIEW.caps].find(([, v]) => !v.external && v.key === key)?.[0];   // 同一目录复用，刷新不换网址
  if (!cap) { cap = crypto.randomBytes(12).toString("hex"); if (PREVIEW.caps.size >= 200) PREVIEW.caps.delete(PREVIEW.caps.keys().next().value); }
  const old = PREVIEW.caps.get(cap);
  // 联网是用户对「这个网页」点的头：同目录换一个页面（凭证按目录复用）不继承，要重新允许（11-03 审查 M-2）
  const g = { root, bases, only, key, external: false, idleMs: CAP_IDLE, maxExp: 0, exp: now + CAP_IDLE, page: r.file, net: typeof net === "boolean" ? net : !!(old && old.net && old.page === r.file), blocked: (old && old.blocked) || new Set(), dt: old && old.dt };
  if (net === true) g.blocked.clear();
  PREVIEW.caps.set(cap, g);
  return { url: `http://localhost:${port}/${cap}/${encodedName}`, mtime: r.mtime, net: g.net };
}
function previewServe(req, res) {
  // 网址里带着能力令牌：页面里点外链时别把它当 Referer 带出去（审查 v0.5.7 L2）。setHeader 先放，下面各处 writeHead 都会带上。
  // same-origin 而不是 no-referrer：外站照样一个字节都拿不到，预览服务自己要靠 Referer 给 /assets/x.svg 这种站点绝对路径找回凭证（审查 B30）
  res.setHeader("referrer-policy", "same-origin");
  // 离线预览要挡住 resource hint：DNS prefetch / preconnect 不受 connect-src 约束，
  // 网页只要写个 <link rel=dns-prefetch href=//外站> 就能把请求域名带出去（199-3-01）
  res.setHeader("x-dns-prefetch-control", "off");
  const fail = (code, msg) => { res.writeHead(code, { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" }); res.end(msg); };
  const host = String(req.headers.host || "").toLowerCase();
  if (host !== `localhost:${PREVIEW.port}` && host !== `127.0.0.1:${PREVIEW.port}`) return fail(421, "bad host");
  // CSP 违规报告：记下被拦的外网主机（只记主机名，最多 BLOCKED_MAX 个），查看器据此提示
  const rep = req.method === "POST" && /^\/__cc\/csp\/([0-9a-f]{24})$/.exec(String(req.url || "").split("?")[0]);
  if (rep) {
    const g = PREVIEW.caps.get(rep[1]);
    let n = 0, body = "";
    req.setEncoding("utf8");
    req.on("data", (c) => { n += c.length; if (n <= 16384) body += c; else req.destroy(); });
    req.on("end", () => {
      try {
        const j = JSON.parse(body), r0 = j["csp-report"] || (Array.isArray(j) ? (j[0] || {}).body : j.body) || {};
        const h = new URL(String(r0["blocked-uri"] || r0.blockedURL || "")).host;
        if (g && !capExpired(g, Date.now()) && h && h.length <= 253 && g.blocked.size < BLOCKED_MAX) g.blocked.add(h);
      } catch { /* 客户端上报的 CSP 载荷格式非法时直接应答 204 */ }
      res.writeHead(204); res.end();
    });
    return;
  }
  if (req.method !== "GET" && req.method !== "HEAD") return fail(405, "read only");
  // 预览页不许注册 Service Worker：worker 发的请求不经页面的 CSP 和 WebView 的拦截，原生层只能用全进程一个开关管，
  // 那样会连应用内浏览器里正常网站的 worker 一起拦（#131）。浏览器取 worker 脚本时带 Service-Worker: script
  // 依赖一个前提：预览端口每次随机。worker 按源（含端口）登记，旧版本留下的 worker 换了端口就再也碰不到；
  // 改成固定端口的话，以前注册过的 worker 会在同一个源上复活，绕过这里的拦截
  if (req.headers["service-worker"]) return fail(403, "service workers are not available in preview");
  let pathname, query;
  try { const u = new URL(req.url, "http://localhost"); pathname = decodeURIComponent(u.pathname); query = u.searchParams; } catch { return fail(400, "bad path"); }
  // 开发者工具（Eruda，MIT，随包内置）：本体从包里吐，不走网络。
  // 路径里必须带这张预览的能力令牌：同机别的应用也能连 127.0.0.1 上的预览端口，不能让它们凭空取到这些脚本（200-3-06）
  const ccFile = /^\/__cc\/([0-9a-f]{24})\/(eruda\.js|pick\.js)$/.exec(pathname);
  if (ccFile) {
    const g0 = PREVIEW.caps.get(ccFile[1]);
    if (capExpired(g0, Date.now()) || g0.external) return fail(404, "preview expired — reopen the file");
    const full = ccFile[2] === "eruda.js" ? path.join(PATHS.web, "vendor", "eruda", "eruda.js") : path.join(PATHS.web, "vendor", "cc-pick.js");
    let buf; try { buf = fs.readFileSync(full); } catch { return fail(404, "no devtools"); }
    if (APP && !APP.served(path.relative(path.dirname(PATHS.web), full), buf, fs.statSync(full))) return fail(503, "app files modified");
    res.writeHead(200, { "content-type": "text/javascript; charset=utf-8", "cache-control": "max-age=86400", "content-length": buf.length });
    return res.end(req.method === "HEAD" ? undefined : buf);
  }
  const segs = pathname.split("/").filter(Boolean);
  let cap = segs[0], rel = segs.slice(1), viaRef = false;
  if (!PREVIEW.caps.has(cap)) {
    // 站点绝对路径（/assets/x.js）或规整后的 ../：从引用它的页面找回凭证
    let ref = ""; try { ref = new URL(String(req.headers.referer || "")).pathname.split("/")[1] || ""; } catch { /* 缺失或畸形 Referer 视作无凭证，下方统一返回 404 */ }
    if (!PREVIEW.caps.has(ref)) return fail(404, "preview expired — reopen the file");
    cap = ref; rel = segs; viaRef = true;
  }
  const g = PREVIEW.caps.get(cap);
  const now = Date.now();
  if (capExpired(g, now)) { PREVIEW.caps.delete(cap); return fail(404, "preview expired — reopen the file"); }
  g.exp = g.maxExp > 0 ? Math.min(now + (g.idleMs || CAP_IDLE), g.maxExp) : (now + CAP_IDLE);
  if (!g.net) res.setHeader("content-security-policy", PV_CSP(cap));
  // 只在发凭证时定好的那几层里找（见 previewGrant），请求里怎么写路径都爬不出去；命中 403（如 .env）立刻止步不再上爬
  const allowUp = viaRef || req.headers["x-cc-preview-up"] === "1";
  const r = lookupInPreviewBases(g.bases, g.only, rel, allowUp);
  if (r.error) return fail(r.status || 404, r.error);
  const isHtml = /\.html?$/i.test(r.file), nav = !req.headers["sec-fetch-mode"] || req.headers["sec-fetch-mode"] === "navigate";
  const isSiblingDoc = /\.(?:svg|xhtml|xht|xml)$/i.test(r.file);
  const fetchDest = String(req.headers["sec-fetch-dest"] || "").toLowerCase();
  const isDocDest = fetchDest === "iframe" || fetchDest === "frame" || fetchDest === "document";
  const isWorkerDest = fetchDest === "worker" || fetchDest === "sharedworker";
  // 联网只给用户点头的那一页：同目录别的网页（含 iframe/frame/document 子帧）、SVG/XHTML/XML 文档与非本页 Worker 一律照离线处理（M-2 加固）
  if (g.net && r.file !== g.page && ((isHtml && nav) || isDocDest || isSiblingDoc || isWorkerDest)) {
    res.setHeader("content-security-policy", PV_CSP(cap));
  }
  if (g.external && (!g.net || r.file !== g.page) && isHtml && (nav || isDocDest)) {
    // H11 + L01：外部离线预览 GET 与 HEAD 共享尺寸门禁、编码/分词校验与内容长度计算，仅 HEAD 不发正文
    if (r.size > MAX_HTML_INJECT_BYTES) return fail(413, "payload too large");
    const rawBuf = readVerifiedBuffer(r);
    if (rawBuf == null) return fail(404, "read failed");
    const loc = findHeadInsertOffset(rawBuf);
    if (!loc.ok) return fail(415, `unsupported offline preview html (${loc.reason})`);
    const stubBuf = Buffer.from(WEBRTC_FREEZE_STUB, "latin1");
    const outLen = rawBuf.length + stubBuf.length;
    res.writeHead(200, { "content-type": MIME[path.extname(r.file).toLowerCase()] || "text/html", "cache-control": "no-store", "x-content-type-options": "nosniff", "content-length": outLen });
    if (req.method === "HEAD") return res.end();
    const out = Buffer.concat([rawBuf.subarray(0, loc.offset), stubBuf, rawBuf.subarray(loc.offset)], outLen);
    return res.end(out);
  }
  if (!g.external && isHtml && nav && req.method === "GET") {
    if (query.get("cc_devtools") === "1") g.dt = { dark: query.get("cc_dark") === "1" };
    else if (query.has("_r")) g.dt = null;
  }
  if (!g.external && g.dt && isHtml && nav && r.size <= MAX_HTML_INJECT_BYTES) {
    const rawBuf = readVerifiedBuffer(r);
    if (rawBuf == null) return fail(404, "read failed");
    const loc = findHeadInsertOffset(rawBuf);
    if (loc.ok) {
      const theme = g.dt.dark ? "Dark" : "Light";
      const tagBuf = Buffer.from(`<script src="/__cc/${cap}/pick.js"></script><script src="/__cc/${cap}/eruda.js"></script><script>try{eruda.init({defaults:{displaySize:50,transparency:.97,theme:"${theme}"}})}catch(e){}</script>`, "latin1");
      const outLen = rawBuf.length + tagBuf.length;
      res.writeHead(200, { "content-type": MIME[path.extname(r.file).toLowerCase()] || "text/html", "cache-control": "no-store", "x-content-type-options": "nosniff", "content-length": outLen });
      if (req.method === "HEAD") return res.end();
      return res.end(Buffer.concat([rawBuf.subarray(0, loc.offset), tagBuf, rawBuf.subarray(loc.offset)], outLen));
    }
  }
  const head = { "content-type": MIME[path.extname(r.file).toLowerCase()] || "application/octet-stream",
    "cache-control": "no-store", "x-content-type-options": "nosniff", "accept-ranges": "bytes" };
  // 音视频要 Range 才能拖进度
  const m = /^bytes=(\d*)-(\d*)$/.exec(String(req.headers.range || ""));
  let start = 0, end = r.size - 1, code = 200;
  if (m && r.size) {
    start = m[1] ? +m[1] : Math.max(0, r.size - +m[2]); end = m[1] && m[2] ? Math.min(+m[2], r.size - 1) : r.size - 1;
    if (start > end || start >= r.size) { res.writeHead(416, { "content-range": `bytes */${r.size}` }); return res.end(); }
    code = 206; head["content-range"] = `bytes ${start}-${end}/${r.size}`;
  }
  head["content-length"] = r.size ? end - start + 1 : 0;
  res.writeHead(code, head);
  if (req.method === "HEAD" || !r.size) return res.end();
  // 按 fd 出流，不按路径重开：safeFilePath 核完到 createReadStream 之间被换成软链，会读到被 pathBlocked 挡的文件
  let fd;
  try { fd = fs.openSync(r.file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | (fs.constants.O_NONBLOCK || 0)); }
  catch (e) { log(`[preview] 打开预览资源失败：${e?.message || e}`); try { res.destroy(); } catch { /* 响应连接已断开 */ } return; }
  try { const st0 = fs.fstatSync(fd); if (!st0.isFile() || st0.size !== r.size || st0.dev !== r.dev || st0.ino !== r.ino) throw new Error("changed"); }
  catch (e) { log(`[preview] 预览资源校验失败（${r.file}）：${e?.message || e}`); try { fs.closeSync(fd); } catch { /* 校验不一致分支释放文件句柄 */ } try { res.destroy(); } catch { /* 响应连接已断开 */ } return; }
  const st = fs.createReadStream(r.file, { fd, start, end });
  st.on("error", () => { try { res.destroy(); } catch { /* 读流出错时客户端连接可能已提前关闭 */ } });
  res.on("close", () => { if (!res.writableFinished) st.destroy(); });     // 客户端中途断开就关源（#148-1）
  st.pipe(res);
}

// ── 路由：/api/preview ──
export async function routePreview(req, res, u, p) {
  // ── 回复里的路径被点了：先问一下是什么（文件 / 目录 / 不存在），前端再决定开查看器还是文件面板 ──
  if (req.method === "POST" && p === "/api/preview") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const r = await previewGrant(b.path, typeof b.net === "boolean" ? b.net : undefined, {
      external: b.external === true,
      currentPath: typeof b.currentPath === "string" ? b.currentPath : "",
    });
    return sendJson(res, r.error ? r.status || 404 : 200, r);
  }
  // 查看器问：这个预览联网没有、拦下过哪些外网主机
  if (req.method === "GET" && p === "/api/preview/state") {
    const capKey = String(u.searchParams.get("cap") || "");
    const g = PREVIEW.caps.get(capKey);
    if (capExpired(g, Date.now())) {
      if (g) PREVIEW.caps.delete(capKey);
      return sendJson(res, 200, { gone: true });
    }
    return sendJson(res, 200, { net: !!g.net, blocked: [...g.blocked] });
  }
  return NEXT;
}
