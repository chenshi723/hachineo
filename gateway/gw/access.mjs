import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PREFIX, log } from "./config.mjs";
import { writeAtomic } from "./statefile.mjs";
import { peerTicketProofFor, readPeerConfigForAuth, verifyOutboundTicket, verifyPeerRequest } from "./peer-auth.mjs";

// ── 访问控制 ──────────────────────────────────────────────────────────
// 只监听 127.0.0.1 在安卓上不是安全边界：同机任何有联网权限的应用都能连 127.0.0.1，
// 手机浏览器里的网页也能向它发"简单请求"（text/plain 的 POST 不触发 CORS 预检）。
// 而 /api/chat 等于本机任意命令执行，经 priv 还能拿到 Shizuku 的 shell 身份。所以：
//   1. Host 必须是 127.0.0.1:端口 / localhost:端口 —— 挡 DNS 重绑定；
//   2. 带 Origin 的请求必须来自本页 —— 挡网页跨站发请求；
//   3. /api/* 必须带令牌：X-CC-Token 头，或 cc_t_<端口> Cookie（宿主 WebView 首次加载首页时带 ?t=令牌 换来）。
//      令牌在应用私有目录里（0600），别的应用读不到；首页带对 ?t= 时种一个 HttpOnly + SameSite=Strict 的 Cookie，
//      之后界面的 fetch / EventSource / <img src> 都自动带上，前端不用改。
//   令牌跨网关重启保持不变；删掉文件即轮换。Cookie 的值见下面 SESSION。
const TOKEN_FILE = process.env.CCAPP_TOKEN_FILE || path.join(CFG.home, ".gateway-token");
export const TOKEN = (() => {
  try {
    const t = fs.readFileSync(TOKEN_FILE, "utf8").trim();
    if (/^[0-9a-f]{64}$/.test(t)) return t;
  } catch (e) { if (e?.code !== "ENOENT") log(`[访问] 读取既有令牌失败，将重新生成：${e?.message || e}`); }
  const t = crypto.randomBytes(32).toString("hex");
  if (!writeAtomic(TOKEN_FILE, t + "\n", { mode: 0o600 })) {
    throw new Error(`failed to persist gateway token: ${TOKEN_FILE}`);
  }
  return t;
})();
/** 收紧既有令牌文件权限为 0600（延后至 server.listen 启动时调用，避免模块顶层写副作用） */
export function tightenTokenFileMode() {
  try { fs.chmodSync(TOKEN_FILE, 0o600); return true; }
  catch (e) { if (e?.code !== "ENOENT") log(`[访问] 收紧令牌文件权限失败：${e?.message || e}`); return false; }
}
// Cookie 不按端口隔离：同一个浏览器里开着两个网关（HachiNeo 9893 与 cccodroid 8791）时，同名 Cookie 会互相覆盖，
// 所以名字里带上端口
export const COOKIE = `cc_t_${CFG.port}`;
// ── 界面专用地址（GHSA-hwmm 第 1 项）──
// Cookie 不按端口隔离：种在 127.0.0.1 上，内置浏览器打开同机别的应用起的 127.0.0.1:任意端口、或者回复里一张
// <img src="http://127.0.0.1:端口/…">，Cookie 都会跟着送过去，对方拿到就能用原生客户端重放 /api/*。
// HachiNeo 的界面因此改走 127.0.0.2（同样是回环，网关两个地址都听），会话 Cookie 只认这个地址上来的请求；
// App 那边把内置浏览器里这个地址的所有端口、界面里这个地址的其他端口全拦掉，Cookie 就送不到别人手里。
// 开发端的外壳还是 127.0.0.1，照旧。
// 个别设备上 127.0.0.2 根本连不通（11-14 一加 PGP110 / Android 17：发往它的 SYN 被静默丢掉，127.0.0.1 正常）：
// App 核不了身份，每 40 秒杀一次网关重起，界面永远停在「等待网关」。App 拉起网关前先自连探测，不通就经
// CCAPP_UI_HOST=127.0.0.1 让界面改走主地址（见 Env.checkHost）。只认这两个值，别的一律按 127.0.0.2
export const UI_HOST = process.env.CCAPP_UI_HOST === "127.0.0.1" ? "127.0.0.1" : "127.0.0.2";
const UI_HOSTPORT = `${UI_HOST}:${CFG.port}`;
const ALLOWED_HOSTS = new Set([`127.0.0.1:${CFG.port}`, `localhost:${CFG.port}`, UI_HOSTPORT]);
/** 这个请求能不能凭 Cookie 认、能不能种 Cookie：HachiNeo 里只有界面专用地址可以 */
// Host 头谁都能写：再核一下连接实际进的是哪个监听地址。冒牌的占住 127.0.0.2、把界面请求转发到 127.0.0.1 上来时，这里就不认
export const localAddr = (req) => String(req.socket?.localAddress || "").replace(/^::ffff:/, "");
export const cookieHostOk = (req) => !PREFIX || (String(req.headers.host || "").toLowerCase() === UI_HOSTPORT && localAddr(req) === UI_HOST);
const ALLOWED_ORIGINS = new Set([...ALLOWED_HOSTS].map((h) => `http://${h}`));

function same(t, want) {
  if (typeof t !== "string") return false;
  // 按字节比长度：非 ASCII 的字符串字符数相同、字节数不同，timingSafeEqual 会直接抛错把网关带走
  const a = Buffer.from(t), b = Buffer.from(want);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}
export const tokenOk = (t) => same(t, TOKEN);

// ── App 自己的请求按次签名（GHSA-hwmm 附录 B）──
// 以前 App 核完身份（有 3 秒缓存）再另开一个连接带上令牌原文：中间这段时间网关要是换了人，令牌就交出去了。
// 现在 App 不发令牌，发 X-CC-Sig: 时间戳.随机数.HMAC(令牌, sig:时间戳:随机数:路径)。冒牌的收到也只能原样转发这一个请求，
// 随机数用过一次就作废，时间戳差一分钟以上也不认。
// 一并签进去的还有：这次启动的编号 BOOT（随机数表在内存里，重启就清空；崩溃空档里被冒牌的截走的签名到了重启后的网关不认）、
// 连接进的监听地址（App 只连 127.0.0.2，冒牌的占住它再转发到 127.0.0.1 就对不上）、方法、请求体的 sha256（X-CC-Body，读体时核，见 http.mjs）
const SIG_SEEN = new Map();
const SIG_SEEN_MAX = 8000;
export const EMPTY_SHA = crypto.createHash("sha256").update("").digest("hex");
export function sigOk(v, pathAndQuery, { method = "GET", local = UI_HOST, body = EMPTY_SHA } = {}) {
  const m = /^(\d{10,16})\.([0-9a-f]{32})\.([0-9a-f]{64})$/.exec(String(v || ""));
  if (!m || !/^[0-9a-f]{64}$/.test(body)) return false;
  const now = Date.now(), ts = Number(m[1]);
  if (Math.abs(now - ts) > 60e3) return false;
  if (!same(m[3], crypto.createHmac("sha256", TOKEN).update(`sig2:${BOOT}:${local}:${method}:${m[1]}:${m[2]}:${body}:${pathAndQuery}`).digest("hex"))) return false;
  const seenExp = SIG_SEEN.get(m[2]);
  if (seenExp !== undefined && seenExp >= now) return false;
  // 表满时先清理已过期随机数；若仍在上限之上，绝不提前淘汰未过期的活跃随机数（AccessAuth P3，防 60s 内洪泛挤出重放）
  if (SIG_SEEN.size >= SIG_SEEN_MAX) {
    for (const [k, exp] of SIG_SEEN) if (exp < now) SIG_SEEN.delete(k);
    if (SIG_SEEN.size >= SIG_SEEN_MAX) return false;
  }
  SIG_SEEN.set(m[2], ts + 60e3);
  return true;
}

// ── 证明「我是真网关」（审查 S1）──
// 安卓上 127.0.0.1 的端口全机共享：网关没起来（开机、崩溃后重拉的空档）时别的应用能先占住 9893。
// 以前 App 只看端口上有没有人答话，就把令牌头、带 ?t=&k= 的首页地址交过去。现在 App 先发一个随机数 n，
// 真网关用令牌算 HMAC 回过来（令牌只在双方私有目录里，冒牌的算不出），过了才交凭据。
// BOOT 是这次启动的编号，一并算进去，App 据此知道网关换过了没有。
export const BOOT = crypto.randomBytes(16).toString("hex");
// 防冒名（反破甲 11-03）：令牌在 home 里，同 uid 的程序读得到，自己另起一个网关也能算对上面这些 HMAC。
// 所以应用（GatewayService）每次拉起网关都现造一个随机数，经 stdin 管道交过来（不落盘、不进环境变量），
// 证明身份、静态资源签名、Cookie 都改用「令牌 + 这个随机数」派生的钥匙：不是应用亲手拉起的网关算不出来，界面一律不认。
// 开发端、测试没有这一步（CCAPP_SPAWN_KEY 不是 stdin），照旧用令牌
const SPAWN = (() => {
  if (process.env.CCAPP_SPAWN_KEY !== "stdin") return "";
  delete process.env.CCAPP_SPAWN_KEY;
  const buf = Buffer.alloc(128), sab = new Int32Array(new SharedArrayBuffer(4)), t0 = Date.now();
  let got = "";
  // 管道默认是阻塞的：应用不写、或者晚写时 fs.readSync(0) 会一直等下去，下面的 5 秒期限根本轮不到，
  // 网关在 listen 之前就挂住（0.6.9 审计 195-G.5）。经 /proc/self/fd/0 重开一份带 O_NONBLOCK 的描述符，
  // 没数据时拿到 EAGAIN，才能 20ms 一轮地看期限。重开不了就不读——宁可认不出这个网关，也不能挂死在启动阶段。
  const pump = (fd, nonblock) => {
    while (!got.includes("\n") && got.length < 100 && Date.now() - t0 < 5000) {
      let n = 0;
      try { n = fs.readSync(fd, buf, 0, buf.length, null); } catch (e) { if (!nonblock || e.code !== "EAGAIN") break; Atomics.wait(sab, 0, 0, 20); continue; }
      if (!n) break;
      got += buf.subarray(0, n).toString("latin1");
    }
  };
  let rfd = -1;
  try { rfd = fs.openSync("/proc/self/fd/0", fs.constants.O_RDONLY | fs.constants.O_NONBLOCK); } catch { /* 非 Linux/受限环境无 /proc/self/fd/0 时改用下方 fstat 探测 */ }
  if (rfd >= 0) {
    try { pump(rfd, true); } finally { try { fs.closeSync(rfd); } catch { /* 启动令牌读取句柄释放兜底 */ } }
  } else {
    // 应用给的是真管道，重开得了；重开不了的是 Node 自己起的子进程（stdio: "pipe" / spawnSync 的 input），
    // stdin 是 socketpair。它要么数据已经到了、要么父进程写完就关，退回阻塞读不会像应用那样一直挂着；
    // 别的类型（重开失败的真管道）照旧不读，宁可认不出也不挂死。
    let sock = false;
    try { sock = (fs.fstatSync(0).mode & fs.constants.S_IFMT) === fs.constants.S_IFSOCK; } catch { /* fd 0 已关闭或不可 fstat，跳过控制通道读取 */ }
    if (sock) pump(0, false);
  }
  const k = got.split("\n")[0].trim();
  if (!/^[0-9a-f]{64}$/.test(k)) { log("⚠️ 没收到应用给的启动随机数，界面会认不出这个网关"); return "x"; }
  return k;
})();
const KEY = SPAWN ? crypto.createHmac("sha256", TOKEN).update("spawn:" + SPAWN).digest("hex") : TOKEN;
const mac = (s) => crypto.createHmac("sha256", KEY).update(s).digest("hex");
// local 是连接实际进的监听地址：冒牌的占住 127.0.0.2、把 /__proof 转发给 127.0.0.1 上的真网关，算出来的是 127.0.0.1 的，App 不认
export function proof(n, local = UI_HOST) {
  return /^[0-9a-f]{32,128}$/.test(String(n || "")) ? `${BOOT} ${mac(`proof:${n}:${BOOT}:${local}`)}` : null;
}
// 终端里的工具（如 cccodroid-selftest）用的证明：它们手里只有令牌，算不出上面那个按应用随机数派生的钥匙 ——
// 0.6.3 起 proof 换了钥匙，它们就永远核不过、不交凭据，建档 / 补档和自检对账全失败（11-04 真机自检发现）。
// 这里直接用令牌、换个前缀：别的应用（不同 uid）读不到令牌，照样冒充不了；同 uid 的本来就读得到令牌，没多给什么。
// 前缀不同，算出来的东西当不了界面那条证明，也当不了 sig2 签名
/** /__proof 的应答：for=tool 答终端令牌域，for=peer 答活跃出站票据域，其余（App）答派生钥匙域 */
export function proofFor(u, local) {
  const kind = u.searchParams.get("for");
  if (kind === "tool") return toolProof(u.searchParams.get("n"), local);
  if (kind === "peer") return peerTicketProofFor(u.searchParams.get("n"), u.searchParams.get("tid"), local);
  return proof(u.searchParams.get("n"), local);
}
/** 给应用（Priv.java）作证的应答签名：哪一轮 claude 的特权会话口令（见 run.mjs privWitness） */
export function witnessMac(n, anc, top, tok, local = UI_HOST) { return mac(`witness:${n}:${BOOT}:${local}:${anc}:${top}:${tok}`); }
export function toolProof(n, local = UI_HOST) {
  return /^[0-9a-f]{32,128}$/.test(String(n || "")) ? `${BOOT} ${crypto.createHmac("sha256", TOKEN).update(`tproof:${n}:${BOOT}:${local}`).digest("hex")}` : null;
}
// 界面的页面与静态资源由 App 在原生层代取（MainActivity.shouldInterceptRequest，审查 10-29 第六份 中3）：
// App 带一个随机数 X-CC-Nonce，这里用令牌对「随机数 + 请求行 + 内容哈希」算 HMAC 放在 X-CC-Mac 里回去。
// 网关没起来的空档里抢占端口的应用算不出来，它给的页面和脚本 App 一律不交给 WebView
export function staticMac(nonce, url, body, local = UI_HOST) {
  if (!/^[0-9a-f]{32}$/.test(String(nonce || ""))) return null;
  return mac(`static:${nonce}:${local}:${url}:${crypto.createHash("sha256").update(body).digest("hex")}`);
}
// HachiNeo 里 Cookie 不用令牌本身，用按这次启动派生的会话值：会话中途网关挂了、端口被抢，
// 界面重连时送出去的 Cookie 到了下一个真网关就作废。网关重启后 App 按新的 BOOT 种上新 Cookie（Env.proveGateway），
// 界面的事件总线 2 秒一重连，自己就接上了。开发端照旧用令牌：gw-swap 热换网关时界面不能掉线
export const SESSION = PREFIX ? mac("cookie:" + BOOT) : TOKEN;
const sessionOk = (t) => same(t, SESSION);
/** 同名 Cookie 可能不止一个：Cookie 不分端口，本机别的端口上的页面能种一个同名的排在前面，只认第一个就被它顶掉（200 3-03）。
 *  逐个比，有一个对得上就算 */
function cookieOk(req) {
  const re = new RegExp(`(?:^|;\\s*)${COOKIE}=([0-9a-f]{64})(?=;|$)`, "g");
  const c = String(req.headers.cookie || "");
  let m;
  // 不设 8 项截断上限，防止同名诱饵 Cookie 挤掉排在后面的真实会话 Cookie（AccessAuth P3 / Z3 Q7）
  while ((m = re.exec(c))) if (sessionOk(m[1])) return true;
  return false;
}
export const denyLog = { at: 0, n: 0 };

const APPLIED_INGRESS = new WeakSet();
const EMPTY_CTX = Object.freeze({
  authed: false,
  authMethod: null,
  bodySha: null,
  markSocket: false,
  updateLang: false,
  setCookie: null,
  peerPrincipal: null,
  peerBodySha: null,
  peerTicket: null,
});

function denyAccess(status, reason) {
  return Object.freeze({
    allow: false,
    status,
    error: status === 421 ? "bad host" : "forbidden",
    reason,
    authed: false,
    authMethod: null,
    bodySha: null,
    peerPrincipal: null,
    peerBodySha: null,
    peerTicket: null,
  });
}

function allowAccess(reason, authed, authMethod = null, bodySha = null, peer = null) {
  return Object.freeze({
    allow: true,
    status: null,
    error: null,
    reason,
    authed,
    authMethod,
    bodySha,
    peerPrincipal: peer?.principal || null,
    peerBodySha: peer?.bodySha || null,
    peerTicket: peer?.ticket || null,
  });
}

const isPeerPath = (p) => p === "/api/peer" || p.startsWith("/api/peer/");
const isPeerTicketPath = (p) => p === "/api/peer-admin/call" || p === "/api/peer-admin/task" || p === "/api/peer-admin/abort";
const PEER_HEADERS = ["x-cc-peer-id", "x-cc-peer-sig", "x-cc-peer-body", "x-cc-peer-token", "x-cc-peer-resp-nonce", "x-cc-peer-ticket"];

function hasDuplicateHeader(req, names) {
  const headers = (req && req.headers) || {};
  for (const n of names) {
    if (Array.isArray(headers[n.toLowerCase()])) return true;
  }
  const raw = req && Array.isArray(req.rawHeaders) ? req.rawHeaders : null;
  if (!raw) return false;
  const set = new Set(names.map((n) => n.toLowerCase()));
  const seen = new Set();
  for (let i = 0; i < raw.length; i += 2) {
    const k = String(raw[i] || "").toLowerCase();
    if (!set.has(k)) continue;
    if (seen.has(k)) return true;
    seen.add(k);
  }
  return false;
}

function hasAnyHostCred(headers) {
  return headers["x-cc-token"] !== undefined || headers["x-cc-sig"] !== undefined || headers.cookie !== undefined;
}

/**
 * 纯访问判定：严格保持原判定顺序，不修改 req / req.socket / res / denyLog / LAST_LANG。
 * Peer 鉴权域与宿主鉴权域严格互斥：
 *   - 非 /api/peer/* 禁止携带任何 Peer 入站凭据头（x-cc-peer-ticket 仅允许在 /api/peer-admin/{call,task,abort} 单独使用）；
 *   - /api/peer/* 禁止 Origin、Cookie、宿主 Token/Sig 与旧明文 x-cc-peer-token；
 *   - Peer 成功时始终保持 authed=false / markSocket=false / updateLang=false，不污染宿主状态。
 */
export function evaluateAccess(req, u) {
  const headers = (req && req.headers) || {};
  const host = String(headers.host || "").toLowerCase();
  if (!ALLOWED_HOSTS.has(host)) return denyAccess(421, "bad_host");
  const origin = headers.origin;
  // Origin 必须与当前请求 Host 同源绑定，防止 127.0.0.1 与 127.0.0.2 / localhost 跨回环源访问（P2-11）
  if (origin !== undefined) {
    const o = String(origin).toLowerCase();
    if (!ALLOWED_ORIGINS.has(o) || o !== `http://${host}`) return denyAccess(403, "bad_origin");
  }
  const p = u.pathname;
  // ── 互斥 Peer 入站鉴权域（/api/peer/*） ──
  if (isPeerPath(p)) {
    if (origin !== undefined) return denyAccess(403, "peer_origin_forbidden");
    if (hasAnyHostCred(headers) || headers["x-cc-body"] !== undefined || headers["x-cc-peer-token"] !== undefined || headers["x-cc-peer-ticket"] !== undefined) {
      return denyAccess(403, "peer_mixed_or_legacy_creds");
    }
    if (hasDuplicateHeader(req, PEER_HEADERS)) return denyAccess(403, "peer_duplicate_header");
    const cfgRes = readPeerConfigForAuth();
    if (!cfgRes.ok || !cfgRes.cfg.enabled || !cfgRes.cfg.inbound?.secret) return denyAccess(403, "peer_disabled");
    // /api/peer/proof 挑战探活仅允许无签名头的 GET（已启用时放行），其余 /api/peer/* 必须完整按次 HMAC + 显式 body SHA-256 + 响应随机数
    if (p === "/api/peer/proof") {
      if (String(req.method || "GET").toUpperCase() !== "GET") return denyAccess(405, "peer_method_not_allowed");
      if (headers["x-cc-peer-id"] !== undefined || headers["x-cc-peer-sig"] !== undefined
        || headers["x-cc-peer-body"] !== undefined || headers["x-cc-peer-resp-nonce"] !== undefined) {
        return denyAccess(403, "peer_proof_unexpected_headers");
      }
      return allowAccess("peer_proof", false, "peer_proof", null, {
        principal: Object.freeze({ id: "proof_probe", epoch: cfgRes.cfg.epoch, authDomainId: cfgRes.cfg.authDomainId, key: "", proofOnly: true }),
      });
    }
    if (headers["x-cc-peer-id"] === undefined || headers["x-cc-peer-sig"] === undefined) {
      return denyAccess(403, "peer_unauthenticated");
    }
    if (!/^[0-9a-f]{32,128}$/.test(String(headers["x-cc-peer-resp-nonce"] || ""))) {
      return denyAccess(403, "peer_bad_resp_nonce");
    }
    const bodySha = String(headers["x-cc-peer-body"] || "");
    if (!/^[0-9a-f]{64}$/.test(bodySha)) {
      return denyAccess(403, "peer_bad_body_sha");
    }
    const vr = verifyPeerRequest({
      peerId: headers["x-cc-peer-id"],
      sig: headers["x-cc-peer-sig"],
      bodySha,
      rawUrl: String(req.url || ""),
      method: req.method,
      localAddrStr: localAddr(req),
    });
    if (!vr.ok) return denyAccess(403, vr.reason || "peer_unauthenticated");
    return allowAccess("peer_sig", false, "peer_sig", null, { principal: vr.principal, bodySha: vr.bodySha });
  }
  // ── 非 /api/peer/* 拒绝携带 Peer 入站凭据头 ──
  if (headers["x-cc-peer-id"] !== undefined || headers["x-cc-peer-sig"] !== undefined || headers["x-cc-peer-body"] !== undefined
    || headers["x-cc-peer-token"] !== undefined || headers["x-cc-peer-resp-nonce"] !== undefined) {
    return denyAccess(403, "peer_header_on_host_route");
  }
  // ── 一次性出站票据域（仅 /api/peer-admin/{call,task,abort}，不得与宿主凭据或 x-cc-body 混用） ──
  if (headers["x-cc-peer-ticket"] !== undefined) {
    if (!isPeerTicketPath(p)) return denyAccess(403, "peer_ticket_wrong_route");
    if (origin !== undefined) return denyAccess(403, "peer_ticket_origin_forbidden");
    if (hasAnyHostCred(headers) || headers["x-cc-body"] !== undefined || hasDuplicateHeader(req, ["x-cc-peer-ticket", "x-cc-body"])) {
      return denyAccess(403, "peer_ticket_mixed_creds");
    }
    const ticket = verifyOutboundTicket(headers["x-cc-peer-ticket"]);
    if (!ticket) return denyAccess(403, "peer_ticket_invalid");
    return allowAccess("peer_ticket", false, "peer_ticket", null, { ticket });
  }
  // 静态页面与资源不含秘密，照旧放行；但只有带着凭据来的才记成「自己人」（连接槽快满时不挤它，见 server.mjs guardSlots）
  if (!p.startsWith("/api/")) {
    const site = headers["sec-fetch-site"];
    if (tokenOk(String(headers["x-cc-token"] || ""))) return allowAccess("static_allow", true, "token");
    if ((!site || site === "same-origin" || site === "none") && cookieHostOk(req) && cookieOk(req)) {
      return allowAccess("static_allow", true, "cookie");
    }
    return allowAccess("static_allow", false, null);
  }
  if (tokenOk(String(headers["x-cc-token"] || ""))) return allowAccess("api_token", true, "token");
  if (headers["x-cc-sig"]) {
    const body = String(headers["x-cc-body"] || EMPTY_SHA);
    // 按请求行原样比，不经 URL 规范化
    if (sigOk(headers["x-cc-sig"], String(req.url || ""), { method: req.method, local: localAddr(req), body })) {
      return allowAccess("api_sig", true, "sig", body);
    }
  }
  // 凭 Cookie 的：浏览器标明是别的源发起的就不认。SameSite 不看端口，内置浏览器里开的本机页面（127.0.0.1:3000 之类）
  // 发的 <img> / no-cors 请求不带 Origin、却会带上 Cookie（审查 H7）。界面自己的请求是 same-origin；
  // 地址栏直接打开是 none；claude、curl 这类不发这个头
  const site = headers["sec-fetch-site"];
  if (site && site !== "same-origin" && site !== "none") return denyAccess(403, "bad_fetch_site");
  // 状态变更的 Cookie 写请求（POST/PUT/DELETE/PATCH）要求带同源 Origin 或 Sec-Fetch-Site: same-origin，
  // 消除两者皆缺时的 Fail-Open（AccessAuth P3；WebView 写请求均带 Origin/Sec-Fetch-Site，终端/原生层走 Token/Sig）
  const mUp = String(req.method || "GET").toUpperCase();
  if (mUp !== "GET" && mUp !== "HEAD" && mUp !== "OPTIONS" && origin === undefined && site !== "same-origin") {
    return denyAccess(403, "cookie_csrf");
  }
  if (cookieHostOk(req) && cookieOk(req)) return allowAccess("api_cookie", true, "cookie");
  return denyAccess(403, "unauthenticated");
}

/** 兼容入口：返回 null 表示放行（并同步写入 req.ccAuthed / req.ccBodySha）；否则返回拒绝的状态码 */
export function denyReason(req, u) {
  const decision = evaluateAccess(req, u);
  if (!decision.allow) return decision.status;
  if (decision.bodySha) req.ccBodySha = decision.bodySha;
  if (decision.authed) req.ccAuthed = 1;
  return null;
}

/**
 * 入口总判定（目标解析 → 访问判定 → /__proof 应答 → 开发端首屏种 Cookie → 语言更新标记）。
 * 仅返回显式决定与请求上下文，不执行任何响应写入、连接标记、日志或语言副作用。
 */
export function decideIngress(req) {
  let u;
  try {
    const rawUrl = String((req && req.url) || "");
    if (!rawUrl.startsWith("/") || rawUrl.startsWith("//")) throw new Error("bad target");
    u = new URL(rawUrl, `http://127.0.0.1:${CFG.port}`);
  } catch {
    // 畸形请求目标（含协议相对路径 //host/path，AccessAuth P3 / Z3 Q10）直接返回 400 决定
    return Object.freeze({
      action: "respond",
      status: 400,
      bodyKind: "json",
      body: Object.freeze({ error: "bad request" }),
      headers: null,
      drainReq: true,
      logDeny: false,
      reason: "bad_target",
      url: null,
      pathname: null,
      context: EMPTY_CTX,
    });
  }

  const p = u.pathname;
  const access = evaluateAccess(req, u);
  if (!access.allow) {
    return Object.freeze({
      action: "respond",
      status: access.status,
      bodyKind: "json",
      body: Object.freeze({ error: access.error }),
      headers: null,
      drainReq: true,
      logDeny: true,
      reason: access.reason,
      url: u,
      pathname: p,
      context: EMPTY_CTX,
    });
  }

  // App 核身份用（见 proof / proofFor）：不要令牌，回的东西没有令牌算不出来
  if (req.method === "GET" && p === "/__proof") {
    const proofContext = Object.freeze({
      authed: access.authed,
      authMethod: access.authMethod,
      bodySha: access.bodySha,
      markSocket: access.authed,
      updateLang: false,
      setCookie: null,
    });
    const r = proofFor(u, localAddr(req));
    if (!r) {
      return Object.freeze({
        action: "respond",
        status: 400,
        bodyKind: "json",
        body: Object.freeze({ error: "bad nonce" }),
        headers: null,
        drainReq: false,
        logDeny: false,
        reason: "proof_bad_nonce",
        url: u,
        pathname: p,
        context: proofContext,
      });
    }
    return Object.freeze({
      action: "respond",
      status: 200,
      bodyKind: "text",
      body: r,
      headers: Object.freeze({ "content-type": "text/plain", "cache-control": "no-store" }),
      drainReq: false,
      logDeny: false,
      reason: "proof_ok",
      url: u,
      pathname: p,
      context: proofContext,
    });
  }

  // 宿主 WebView 首次加载首页时带 ?t=令牌：种 Cookie，之后同源请求自动带上
  // Android 生产布局（PREFIX 存在）由原生层 CookieManager 直接种 Cookie，关闭 GET /?t=TOKEN 入口（AccessAuth P3）
  const setCookie =
    !PREFIX && req.method === "GET" && (p === "/" || p === "/index.html") &&
    cookieHostOk(req) && tokenOk(u.searchParams.get("t") || "")
      ? `${COOKIE}=${SESSION}; Path=/; HttpOnly; SameSite=Strict`
      : null;

  const isPeer = Boolean(access.peerPrincipal || access.peerTicket);
  const ctxAuthed = isPeer ? false : access.authed;
  return Object.freeze({
    action: "proceed",
    status: null,
    bodyKind: null,
    body: null,
    headers: null,
    drainReq: false,
    logDeny: false,
    reason: access.reason,
    url: u,
    pathname: p,
    context: Object.freeze({
      authed: ctxAuthed,
      authMethod: access.authMethod,
      bodySha: isPeer ? null : access.bodySha,
      markSocket: ctxAuthed,
      updateLang: ctxAuthed,
      setCookie: isPeer ? null : setCookie,
      peerPrincipal: access.peerPrincipal || null,
      peerBodySha: access.peerBodySha || null,
      peerTicket: access.peerTicket || null,
    }),
  });
}

/** 限流记录拒绝日志：10 秒内只打首条，其余折叠计数，防止同机应用狂刷撑爆 gateway.log */
export function recordDenyLog(req, pathname, status, { now = Date.now(), writeLog = log, state = denyLog } = {}) {
  const headers = (req && req.headers) || {};
  if (now - state.at > 10000) {
    writeLog(
      `拒绝请求 ${req?.method} ${pathname} → ${status}（host=${headers.host || "-"} origin=${headers.origin || "-"}）` +
      (state.n ? `；此前 10 秒内另有 ${state.n} 次被拒` : "")
    );
    state.at = now;
    state.n = 0;
  } else {
    state.n++;
  }
}

/**
 * 入口决定的一次应用：将 decideIngress 产出的决定与请求上下文一次性落到 req / socket / res / 日志 / 语言。
 * 同一 res 至多应用一次；返回 true 表示放行进入业务路由 / 静态分发，返回 false 表示已在入口终结响应。
 */
export function applyIngressDecision(req, res, decision, { sendJson, onAuthedLang, onDenyLog, now } = {}) {
  if (res && typeof res === "object") {
    if (APPLIED_INGRESS.has(res)) return false;
    APPLIED_INGRESS.add(res);
  }

  const ctx = (decision && decision.context) || EMPTY_CTX;
  if (ctx.bodySha) req.ccBodySha = ctx.bodySha;
  if (ctx.peerPrincipal) req.peerPrincipal = ctx.peerPrincipal;
  if (ctx.peerBodySha) req.peerBodySha = ctx.peerBodySha;
  if (ctx.peerTicket) req.peerTicket = ctx.peerTicket;
  if (ctx.authed) req.ccAuthed = 1;
  // 带凭据过了鉴权：连接槽快满时不挤它（见 server.mjs guardSlots）；/ 这类不要凭据的页面不算；Peer 不得享受宿主连接保护
  if (ctx.markSocket && !ctx.peerPrincipal && !ctx.peerTicket && req.socket) req.socket.__cc = 1;

  if (decision.action === "respond") {
    if (decision.logDeny) {
      if (typeof onDenyLog === "function") onDenyLog(req, decision.pathname, decision.status);
      else recordDenyLog(req, decision.pathname, decision.status, { now });
    }
    if (decision.drainReq && typeof req.resume === "function") req.resume();
    if (!res.headersSent && !res.writableEnded) {
      if (decision.bodyKind === "json") {
        if (typeof sendJson === "function") {
          sendJson(res, decision.status, decision.body);
        } else {
          const b = Buffer.from(JSON.stringify(decision.body));
          res.writeHead(decision.status, { "content-type": "application/json; charset=utf-8", "content-length": b.length });
          res.end(b);
        }
      } else {
        res.writeHead(decision.status, decision.headers || {});
        res.end(decision.body ?? "");
      }
    }
    return false;
  }

  if (ctx.setCookie && !res.headersSent && !res.writableEnded) {
    res.setHeader("Set-Cookie", ctx.setCookie);
  }
  // 仅允许已通过凭据鉴权的请求更新全局 LAST_LANG，防止未鉴权请求借非 /api/ 路径篡改网关语言（Lean Access-CE3）
  if (ctx.updateLang && typeof onAuthedLang === "function") {
    onAuthedLang(req);
  }
  return true;
}
