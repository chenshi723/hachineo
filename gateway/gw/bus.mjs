import { LIVE, log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { NEXT, sendJson, writePaced } from "./http.mjs";
import { onTamper, tamperAck, tamperPending } from "./tamper.mjs";

// ── 事件总线 ──────────────────────────────────────────────────────────
// Claude Desktop 的做法：一次生成（run）属于网关，不属于哪个 HTTP 请求。
// 前端只是订阅者 —— 断线、切后台、热替换界面、甚至开两个窗口，都不影响生成本身；
// 连回来时按 Last-Event-ID 从环形缓冲续上，续不上就把当前这一轮从头重放。
//
// 旧版的暗病都出在"生成绑在 /api/chat 那条 SSE 上"：
//   - WebView 一 reload（uiTag 变了、切后台被回收）请求一断，req.on('close') 就把 claude 杀了；
//   - 回来看不到正在跑的那一轮，只能等它（已经被杀的）结束；
//   - 排队在前端内存里，一刷新就丢。
export const BOOT = Date.now().toString(36);
const REPLAY_MAX = 64 << 20;      // 补发期间排队的上限
const LIVE_MAX = 8 << 20;        // 直接写时响应缓冲的上限：超过说明对端读得太慢（WebView 被冻住），断掉让它重连续传
const CLIENTS_MAX = 32;
const NATIVE_CLIENTS_MAX = 8;
const BUS = { seq: 0, ring: [], bytes: 0, clients: new Set(), nativeClients: new Set(), byCid: new Map() };
// 每条事件流一个编号（hello 里带给前端）：前端探活时凭它问「这条连接你那头还在不在」，并让网关在这条流上回 pong（v0.2.2）
let cidSeq = 0;
const RING_MAX = 4000;
// 条数之外再按字节封顶：一条 Write / Edit 的入参可能几 MB，4000 条全是这种就是几个 GB（审查 10-29 L1）。
// 挤掉的那段续不上时 hello 会改从各轮的 log 重放，不丢东西
const RING_BYTES = 32 * 1024 * 1024;
// 进程内订阅者：可选集成（如内置工作岛）不用再开一条 HTTP SSE，也不占令牌。
const SUBSCRIBERS = new Set();
// 仅给宿主通知流（/api/events?notify=1）附加的 hello 扩展字段（如当前内置工作岛快照）
const HELLO_NOTIFY_PROVIDERS = new Set();

/** 订阅每个事件；返回取消订阅的函数。订阅者出错不影响主流程。 */
export function onPublish(fn) {
  SUBSCRIBERS.add(fn);
  return () => SUBSCRIBERS.delete(fn);
}

/** 为 /api/events?notify=1 的 hello 快照注册附加字段提供者，不污染聊天流。 */
export function registerNotifyHello(fn) {
  HELLO_NOTIFY_PROVIDERS.add(fn);
  return () => HELLO_NOTIFY_PROVIDERS.delete(fn);
}

/** 仅向宿主通知流（?notify=1）推送事件，不入环形缓冲也不占用主聊天流带宽。 */
export function publishNotify(ev) {
  if (!BUS.clients.size) return;
  const line = Buffer.from(`data: ${JSON.stringify(ev)}\n\n`);
  for (const c of BUS.clients) if (c.__notify) busWrite(c, line);
}

const SUB_ERR_LOG = new WeakMap();
const SUB_ERR_WINDOW_MS = 30000;
function logSubscriberError(fn, e) {
  const now = Date.now();
  const prev = SUB_ERR_LOG.get(fn);
  if (prev && now - prev.at < SUB_ERR_WINDOW_MS) {
    prev.skipped++;
    return;
  }
  const skipped = prev ? prev.skipped : 0;
  SUB_ERR_LOG.set(fn, { at: now, skipped: 0 });
  const tail = skipped > 0 ? `（此前 30s 内已折叠 ${skipped} 次）` : "";
  log(`[bus] 事件订阅回调异常：${e?.message || e}${tail}`);
}

let publishing = false;
const pendingPublish = [];

function emitOne(ev, json) {
  const seq = ++BUS.seq;
  // 环里直接存字节：上限按字节算（以前按 UTF-16 字符数，中文一字三字节，32MB 的线实际放进去近百 MB，0.6.9 审计 200-H-3），推给各连接也不用每次再转
  const line = Buffer.from(`id: ${BOOT}.${seq}\ndata: ${json}\n\n`);
  BUS.ring.push({
    seq,
    type: ev?.type || "",
    globalPermMode: ev?.type === "perm_mode" && !ev?.sessionId && !ev?.runId,
    line,
  }); BUS.bytes += line.length;
  let drop = 0;
  while (drop < BUS.ring.length - 1 && (BUS.ring.length - drop > RING_MAX || BUS.bytes > RING_BYTES)) BUS.bytes -= BUS.ring[drop++].line.length;
  if (drop) BUS.ring.splice(0, drop);
  if (BUS.clients.size) for (const c of BUS.clients) busWrite(c, line);
  for (const fn of SUBSCRIBERS) { try { fn(ev, seq); } catch (e) { logSubscriberError(fn, e); } }
}

export function publish(ev) {
  // 先序列化再递增 BUS.seq：防止 JSON.stringify 抛错留下永久序号空洞；
  // 同步重入（onPublish 订阅者内再调 publish）入队 FIFO 顺序发出，避免客户端收到序号倒置的事件（Lean BusReplay P3）
  const json = JSON.stringify(ev);
  if (publishing) {
    pendingPublish.push({ ev, json });
    return;
  }
  publishing = true;
  try {
    emitOne(ev, json);
    while (pendingPublish.length) {
      const next = pendingPublish.shift();
      emitOne(next.ev, next.json);
    }
  } finally {
    publishing = false;
  }
}
function dropClient(res) {
  if (!res) return;
  BUS.clients.delete(res);
  BUS.nativeClients.delete(res);
  if (res.__cid && BUS.byCid.get(res.__cid) === res) BUS.byCid.delete(res.__cid);
  res.__q = null;
  res.__qb = 0;
  res.__inflightBytes = 0;
  res.__draining = false;
  res.__replaying = false;
}
function waitDrain(res) {
  if (res.destroyed || res.writableEnded || res.writableLength === 0) return null;
  return new Promise((r) => {
    const go = () => { clearInterval(t); res.off("drain", go); res.off("close", go); res.off("error", go); r(); };
    const t = setInterval(() => { if (res.destroyed || res.writableEnded || res.writableLength === 0) go(); }, 200);
    t.unref?.();
    res.once("drain", go); res.once("close", go); res.once("error", go);
  });
}
async function drainClientQueue(res, waitFirst = false) {
  if (res.__draining) return;
  res.__draining = true;
  try {
    if (waitFirst) {
      const w = waitDrain(res);
      if (w) await w;
    }
    while (!res.destroyed && !res.writableEnded && Array.isArray(res.__q) && res.__q.length) {
      const q = res.__q;
      const batchBytes = res.__qb || 0;
      res.__q = [];
      res.__qb = 0;
      res.__inflightBytes = (res.__inflightBytes || 0) + batchBytes;
      for (const l of q) {
        if (res.destroyed || res.writableEnded) return;
        const len = Buffer.isBuffer(l) ? l.length : Buffer.byteLength(l);
        const w = writePaced(res, l);
        if (w) await w;
        res.__inflightBytes = Math.max(0, (res.__inflightBytes || 0) - len);
      }
    }
    res.__q = null;
    res.__qb = 0;
    res.__inflightBytes = 0;
    res.__replaying = false;
  } finally {
    res.__draining = false;
    if (res.destroyed || res.writableEnded) dropClient(res);
  }
}
function busWrite(res, line) {
  try {
    if (res.destroyed || res.writableEnded) { dropClient(res); return; }
    const buf = typeof line === "string" ? Buffer.from(line) : line;
    if (res.__q) {                    // 还在补发或背压排水：先排队；排太多说明对端根本不收，断掉让它重连
      res.__q.push(buf); res.__qb = (res.__qb || 0) + buf.length;
      const cap = res.__replaying ? REPLAY_MAX : LIVE_MAX;
      if ((res.__inflightBytes || 0) + res.__qb > cap) { dropClient(res); res.destroy(); }
      return;
    }
    // 订阅者读得太慢（WebView 在后台被冻住）：别让它把网关内存撑爆，断掉让它重连续传
    if (res.writableLength + buf.length > LIVE_MAX) { dropClient(res); res.destroy(); return; }
    if (!res.write(buf)) {
      res.__q = [];
      res.__qb = 0;
      res.__inflightBytes = 0;
      drainClientQueue(res, true).catch(() => { dropClient(res); try { res.destroy(); } catch { /* 排空失败时 SSE 连接可能已关闭 */ } });
    }
  } catch { dropClient(res); try { res.destroy(); } catch { /* 写入异常时 SSE 连接可能已关闭 */ } }
}
// 心跳只发给直接写的连接：还在补发 / 背压排水（res.__q）的连接本身就在出数据，心跳排到积压后面也没意义（v0.2.2）
export function sendHeartbeatOnce() {
  for (const c of BUS.clients) if (!c.__q) busWrite(c, 'data: {"type":"hb"}\n\n');
  for (const c of BUS.nativeClients) if (!c.__q) busWrite(c, 'data: {"type":"hb"}\n\n');
}
let busHeartbeatTimer = null;
export function stopBusHeartbeat() {
  if (busHeartbeatTimer) { clearInterval(busHeartbeatTimer); busHeartbeatTimer = null; }
}
export function startBusHeartbeat({ force = false } = {}) {
  if (busHeartbeatTimer || (!force && !LIVE)) return false;
  busHeartbeatTimer = setInterval(sendHeartbeatOnce, 10000);
  busHeartbeatTimer.unref?.();
  return true;
}
onShutdown("事件总线心跳", stopBusHeartbeat);

// ── 队列只读/冲刷同步端口（由 queue.mjs 初始化及组装端 server.mjs 同步注入，切掉 bus -> queue 反向边） ──
// 契约：所有端口回调必须同步；未绑定、抛错或返回 Promise/非法结构时一律显式报错，绝不默许空快照或视作空闲。
let busQueuePort = null;

function makeBusPortError(msg, code) {
  const err = new Error(msg);
  err.code = code;
  err.status = 503;
  return err;
}

function isThenable(v) {
  return v !== null && (typeof v === "object" || typeof v === "function") && typeof v.then === "function";
}

/** 同步绑定队列冲刷、可重放轮次与状态快照端口；传 null 解绑（用于隔离测试）。 */
export function bindBusQueuePort(port) {
  if (port === null) {
    busQueuePort = null;
    return;
  }
  if (!port || typeof port !== "object") {
    throw new TypeError("bus queue port must be an object or null");
  }
  const { flushPending, replayableRuns, snapshot } = port;
  if (typeof flushPending !== "function" || typeof replayableRuns !== "function" || typeof snapshot !== "function") {
    throw new TypeError("bus queue port requires synchronous functions: flushPending, replayableRuns, snapshot");
  }
  busQueuePort = Object.freeze({ flushPending, replayableRuns, snapshot });
}

export function isBusQueuePortBound() {
  return busQueuePort !== null;
}

function requireBusQueuePort() {
  if (!busQueuePort) throw makeBusPortError("bus queue port not bound", "BUS_QUEUE_PORT_UNBOUND");
  return busQueuePort;
}

function invokeFlushPending(port) {
  const r = port.flushPending();
  if (isThenable(r)) throw makeBusPortError("bus queue port flushPending must be synchronous", "BUS_QUEUE_PORT_ASYNC");
}

function invokeReplayableRuns(port) {
  const runs = port.replayableRuns();
  if (isThenable(runs) || !Array.isArray(runs)) {
    throw makeBusPortError("bus queue port replayableRuns must synchronously return an Array", "BUS_QUEUE_PORT_INVALID");
  }
  return runs;
}

function invokeSnapshot(port) {
  const snap = port.snapshot();
  if (isThenable(snap) || !snap || typeof snap !== "object" || Array.isArray(snap)) {
    throw makeBusPortError("bus queue port snapshot must synchronously return an object", "BUS_QUEUE_PORT_INVALID");
  }
  return snap;
}

/** 解析游标 `${boot}.${seq}`；失配或非法返回 -1（对齐 BusReplay.lean `parseSince`） */
export function parseBusCursor(lastId, boot = BOOT) {
  const m = String(lastId || "").match(/^([0-9a-z]+)\.(\d+)$/);
  return m && m[1] === boot ? Number(m[2]) : -1;
}

/** 续传补帧过滤：跳过 <= since、历史 state 快照与无作用域全局 perm_mode，保留带 sessionId/runId 作用域的事件（P0-12 / Bus-CE1） */
export function shouldReplayRingFrame(entry, since) {
  return !!entry && entry.seq > since && entry.type !== "state" && !entry.globalPermMode;
}

/** 纯选帧与连续性判定：产出统一连续区间 [fromSeq, toSeq] 与 BUS.ring 原帧引用数组（不复制字节、不解码） */
export function selectReplayFramesFromRing(ring, busSeq, since, boot = BOOT) {
  const first = ring[0];
  const firstSeq = first ? first.seq : null;
  const resume = Number.isInteger(since) && since >= 0 && since <= busSeq
    && (since === busSeq || (!!first && first.seq <= since + 1));
  const frames = [];
  if (resume) {
    for (const r of ring) {
      if (shouldReplayRingFrame(r, since)) frames.push(r);
    }
  }
  const fromSeq = resume && since < busSeq ? since + 1 : null;
  const toSeq = resume && since < busSeq ? busSeq : null;
  return { boot, since, seq: busSeq, firstSeq, fromSeq, toSeq, resume, frames };
}

function selectBusReplayWithPort(lastId, port) {
  const since = parseBusCursor(lastId, BOOT);
  // 先把攒着的增量发出去再判断续不续得上：反过来的话 flush 可能正好把 since 的下一条挤出环，hello 却说续得上（审查 #50 S2-06）
  invokeFlushPending(port);
  return selectReplayFramesFromRing(BUS.ring, BUS.seq, since, BOOT);
}

/** Web / Native 两路共用的同步回放选帧：先同步 flushPending，再基于同一 BUS.ring 判定连续区间并返回原帧引用 */
export function selectBusReplay(lastId) {
  return selectBusReplayWithPort(lastId, requireBusQueuePort());
}

/** 将 BUS.ring 原帧引用按需解码为 { seq, ev }（供 Native 路径使用；Web 路径直接复用 frame.line 原字节缓冲） */
export function decodeBusReplayFrame(frame) {
  if (!frame || !frame.line) return null;
  const raw = frame.line.toString("utf8");
  const di = raw.indexOf("\ndata: ");
  if (di < 0) return null;
  const jsonStr = raw.slice(di + 7).trim();
  try {
    return { seq: frame.seq, ev: JSON.parse(jsonStr) };
  } catch {
    /* 忽略畸形历史帧 */
    return null;
  }
}

/** 原生事件流专用重放快照：与 Web /api/events 共用 selectBusReplay 连续性判定、序号区间与帧引用 */
export function currentSeq() { return BUS.seq; }
export function flushAllPending() { invokeFlushPending(requireBusQueuePort()); }

export function getBusReplay(lastId) {
  const port = requireBusQueuePort();
  const sel = selectBusReplayWithPort(lastId, port);
  const catchupEvents = [];
  for (const frame of sel.frames) {
    const decoded = decodeBusReplayFrame(frame);
    if (decoded) catchupEvents.push(decoded);
  }
  return {
    boot: sel.boot,
    seq: sel.seq,
    since: sel.since,
    firstSeq: sel.firstSeq,
    fromSeq: sel.fromSeq,
    toSeq: sel.toSeq,
    resume: sel.resume,
    frames: sel.frames,
    catchupEvents,
    runs: invokeReplayableRuns(port),
    snapshot: invokeSnapshot(port),
  };
}

/** 原生事件流独立配额登记：不与 WebView CLIENTS_MAX = 32 互挤 */
export function registerNativeClient(res) {
  // 带独立 "-n-" 分隔符，避免与 WebView base36 序号（如 (829).toString(36) === "n1"）碰撞
  const cid = `${BOOT}-n-${(++cidSeq).toString(36)}`;
  if (BUS.nativeClients.size >= NATIVE_CLIENTS_MAX) {
    const old = BUS.nativeClients.values().next().value;
    dropClient(old);
    try { old.destroy(); } catch { /* 替换旧同槽 SSE 连接时旧 socket 可能已断开 */ }
  }
  res.__native = true;
  res.__cid = cid;
  BUS.nativeClients.add(res);
  BUS.byCid.set(cid, res);
  return cid;
}

export function beginNativeReplay(res) {
  if (!res || res.destroyed || res.writableEnded) return;
  res.__replaying = true;
  if (!res.__q) {
    res.__q = [];
    res.__qb = 0;
    res.__inflightBytes = 0;
  }
}

export async function finishNativeReplay(res) {
  if (!res || res.destroyed || res.writableEnded) {
    dropClient(res);
    return;
  }
  await drainClientQueue(res, false);
}

export function unregisterNativeClient(res) {
  dropClient(res);
}

export function writeNativeClient(res, payload) {
  busWrite(res, payload);
}

export function nativeClientCount() {
  return BUS.nativeClients.size;
}
const BUS_WHY_RE = /^(stall|lag|boot|connecting|vis|gone|nohello)$/;
export function isValidBusWhy(why) { return BUS_WHY_RE.test(String(why || "")); }
// 诊断日志按 why 做 10s 限频聚合，避免异常重连循环同步写盘冲刷 gateway.log（同 http.mjs 404 节流口径）
const sseLogGate = new Map();
function logSseRecover(key, msg) {
  if (!LIVE) return;
  const now = Date.now();
  const st = sseLogGate.get(key) || { at: 0, n: 0 };
  if (now - st.at > 10e3) {
    log(`${msg}${st.n ? `（此前 10 秒内另有 ${st.n} 次同类重连）` : ""}`);
    st.at = now; st.n = 0;
  } else {
    st.n++;
  }
  sseLogGate.set(key, st);
}
// 篡改留痕（tamper.mjs）：有新的就推给界面，界面提示一次，点「知道了」回 /api/tamper/ack
onTamper((list) => publish({ type: "tamper", tamper: list }));

// ── 路由：/api/events /api/state ──
export async function routeBus(req, res, u, p) {
  // ── 事件流：所有生成进度都从这里推，前端只订阅 ──
  if (req.method === "GET" && p === "/api/events") {
    const port = requireBusQueuePort();
    const lastId = String(req.headers["last-event-id"] || u.searchParams.get("since") || "");
    const sel = selectBusReplayWithPort(lastId, port);
    const { boot, since, seq: busSeq, resume, frames } = sel;
    const catchup = frames.length;
    const rawWhy = String(u.searchParams.get("why") || "");
    const why = isValidBusWhy(rawWhy) ? rawWhy : "";
    if ((why && why !== "vis") || (resume && catchup >= 5)) {
      const k = why || "resume";
      const idle = Math.max(0, Math.round(Number(u.searchParams.get("idle")) || 0));
      logSseRecover(k, `[sse] 恢复重连 why=${k} resume=${resume} catchup=${catchup} seq=${since}->${busSeq}${idle ? ` idle=${Math.round(idle / 1000)}s` : ""}`);
    }
    const cid = `${boot}-${(++cidSeq).toString(36)}`;
    const notifyClient = u.searchParams.get("notify") === "1";
    const helloExtra = {};
    if (notifyClient) {
      for (const fn of HELLO_NOTIFY_PROVIDERS) {
        try { Object.assign(helloExtra, fn() || {}); } catch { /* 扩展快照提供者异常不阻断通知流 */ }
      }
    }
    // 要补发的先按条取成快照（这一刻的样子；之后的增量走下面的队列），再按对端的接收速度逐条写：
    // 以前拼成一整个字符串一次写出，整轮重放几十 MB 时就是双份内存，对端不收还全堆在缓冲里（审查 v0513b 低-4）
    const snap = invokeSnapshot(port);
    const head = "retry: 1500\n\n" + `data: ${JSON.stringify({ type: "hello", boot, cid, busSeq, resume, ...(resume ? { catchup } : {}), ...snap, ...helloExtra })}\n\n`;
    const tail = `id: ${boot}.${busSeq}\ndata: {"type":"sync"}\n\n`;
    let lines;
    if (resume) {
      lines = [head];
      for (const frame of frames) lines.push(frame.line);
      lines.push(tail);
    } else if (notifyClient) {
      // 宿主通知流（?notify=1）已在 hello 中携带权威 snapshot() 与 workIsland 快照，跳过整轮 run.log 重放避免海量 delta 阻塞实时帧
      lines = [head, tail];
    } else {
      // 续不上（网关重启过 / 断得太久）：把正在跑的每一轮从头重放（前端按会话自己认领）。
      // 边写边序列化，不先整轮 JSON.stringify 成一个数组（那等于把 run.log 再复制一份，0.6.9 审计 195-T.3）。
      // 这一刻的条数先记下，之后新来的走下面的队列；最后一条会被后到的增量就地续写，先按此刻的样子定下来，免得和队列里的重复
      // 正在看的会话（focus=会话号，run=轮次号，前端换视图时带上）的轮次排最前：别的会话的长轮再大，也不挡着目标首屏（#188）。
      // 只调顺序不删：前端按会话自己认领，别的视图要的东西照样都在
      const focus = String(u.searchParams.get("focus") || ""), fRuns = new Set(String(u.searchParams.get("run") || "").split(",").filter(Boolean).slice(0, 64));
      const mine = (r) => (focus && r.sessionId === focus) || fRuns.has(r.id) ? 0 : 1;
      const logs = invokeReplayableRuns(port).slice().sort((a, b) => mine(a) - mine(b) || a.startedAt - b.startedAt).map((r) => {
        const n = r.log.length;
        // 浅拷贝引用切片：防止异步 writePaced 期间 trimRunLogIfNeeded 原地 splice 导致越界 undefined 或丢/重事件
        return { items: n > 1 ? r.log.slice(0, n - 1) : [], last: n ? `data: ${JSON.stringify(r.log[n - 1])}\n\n` : null };
      });
      lines = (function* () {
        yield head;
        for (const { items, last } of logs) {
          for (let i = 0; i < items.length; i++) yield `data: ${JSON.stringify(items[i])}\n\n`;
          if (last) yield last;
        }
        yield tail;
      })();
    }
    res.writeHead(200, {
      "content-type": "text/event-stream; charset=utf-8",
      "cache-control": "no-cache, no-transform",
      connection: "keep-alive",
      "x-accel-buffering": "no",
    });
    res.socket?.setNoDelay?.(true);
    // 同时连着的事件流有上限：优先挤掉非通知流的普通旧连接，避免 Notify 长连接被频繁误踢
    if (BUS.clients.size >= CLIENTS_MAX) {
      let victim = null;
      for (const c of BUS.clients) { if (!c.__notify) { victim = c; break; } }
      if (!victim) victim = BUS.clients.values().next().value;
      dropClient(victim); try { victim.destroy(); } catch { /* 达到连接上限淘汰旧 SSE 时 socket 可能已断开 */ }
    }
    res.__notify = notifyClient;
    res.__replaying = true;
    res.__q = [];                     // 补发期间新来的事件先排在这里，补完接着发，顺序不乱
    res.__qb = 0;
    res.__inflightBytes = 0;
    BUS.clients.add(res);
    res.__cid = cid;
    BUS.byCid.set(cid, res);
    const onGone = () => dropClient(res);
    const onOnce = (t, ev, fn) => (typeof t?.once === "function" ? t.once(ev, fn) : typeof t?.on === "function" ? t.on(ev, fn) : null);
    onOnce(req, "close", onGone);
    onOnce(res, "close", onGone);
    onOnce(res, "error", onGone);
    (async () => {
      try {
        for (const l of lines) {
          if (res.destroyed || res.writableEnded) return;
          const w = writePaced(res, l);
          if (w) await w;
        }
        // 补发期间排着的也按对端速度一批批写，写的时候新来的接着排；排空了才转成直接写。
        // 以前一口气同步写完：排了十几 MB 时响应缓冲一下子超过上面「读得太慢」的 8MB 线，下一条事件就把正常在读的连接断了（#192）
        await drainClientQueue(res, false);
      } catch {
        dropClient(res);
        try { res.destroy(); } catch { /* 异步刷新出错时 SSE 连接可能已断开 */ }
      } finally {
        if (res.destroyed || res.writableEnded) dropClient(res);
      }
    })();
    return;
  }
  // 探活：attached=false 说明网关这头已经没有这条连接（被背压上限断掉 / 让位），前端应立刻续传重连；
  // 还在的话往这条流上写一个 pong，前端几秒内收不到就说明流本身卡了。writable/queued 只作诊断
  if (req.method === "GET" && p === "/api/bus/ping") {
    const c = BUS.byCid.get(String(u.searchParams.get("cid") || ""));
    const attachedPre = !!c && (BUS.clients.has(c) || BUS.nativeClients.has(c)) && !c.destroyed && !c.writableEnded;
    const n = Math.max(0, Math.min(Number.MAX_SAFE_INTEGER, Math.floor(Number(u.searchParams.get("n")) || 0)));
    if (attachedPre) busWrite(c, `data: {"type":"pong","n":${n}}\n\n`);
    const attached = !!c && (BUS.clients.has(c) || BUS.nativeClients.has(c)) && !c.destroyed && !c.writableEnded;
    return sendJson(res, 200, {
      attached,
      writable: attached ? c.writableLength : 0,
      queued: attached ? (c.__qb || 0) + (c.__inflightBytes || 0) : 0,
    });
  }
  if (req.method === "GET" && p === "/api/state") {
    const snap = invokeSnapshot(requireBusQueuePort());
    return sendJson(res, 200, { ...snap, busBoot: BOOT, busSeq: BUS.seq });
  }
  if (req.method === "POST" && p === "/api/tamper/ack") {
    tamperAck(u.searchParams.get("id"));
    return sendJson(res, 200, { ok: true, tamper: tamperPending() });
  }
  return NEXT;
}
