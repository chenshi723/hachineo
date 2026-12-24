#!/usr/bin/env node
// device-mcp.mjs —— 设备工具（MCP，stdio）。网关起 CLI 时挂上，名字叫 device。
//
// 自己不碰安卓：每次调用都经应用进程的套接字（私有目录里的 .priv.sock，只认同一个 uid）转给 DeviceTools.java。
// 哪些工具出现在 tools/list 里由应用决定 —— 用户在 设置 → 设备工具 里关掉的，模型根本看不到。
// 零依赖，只用 Node 自带模块。
import net from "node:net";
import path from "node:path";
import readline from "node:readline";
import { fileURLToPath } from "node:url";

// 私有目录里的文件套接字：别的应用抢不走（以前的抽象套接字谁都能先绑 —— 审查 H2）
function resolvePrivSock() {
  if (process.env.CCAPP_PRIV_SOCK) return process.env.CCAPP_PRIV_SOCK;
  const prefix = process.env.PREFIX || process.env.CCAPP_PREFIX;
  if (prefix) return path.join(path.dirname(prefix), ".priv.sock");
  if (process.env.CCAPP_RUNTIME) return path.join(process.env.CCAPP_RUNTIME, ".priv.sock");
  const home = process.env.CCAPP_HOME || process.env.HOME;
  if (home) return path.join(path.dirname(home), ".priv.sock");
  return path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..", ".priv.sock");
}
const SOCKET = resolvePrivSock();
const IS_CODEX = String(process.env.CCAPP_ENGINE || process.env.APP_ENGINE || "").trim().toLowerCase() === "codex";
const APP_NAME = IS_CODEX ? "Codnexture" : "HachiNeo";
const SERVER_NAME = IS_CODEX ? "codnexture-device" : "hachineo-device";
const MAX_RESP = 16 << 20;
const CONNECTION_ID = "dmcp-" + process.pid + "-" + Math.random().toString(16).slice(2, 10);
let reqSeq = 0;
let handshakeDone = false;
let handshakeState = null;

function buildClientFeatures() {
  return Object.fromEntries(Object.keys(TOOLS).map((k) => [k, true]));
}

async function ensureHandshake(prefetchedStatus = null) {
  if (handshakeDone && !prefetchedStatus) return handshakeState;
  const st = prefetchedStatus || await app({ op: "dev_status" }, 2000);
  if (!st || !st.ok) {
    return handshakeState;
  }
  if (Number(st.protocolVersion || st.protocol || 0) < 3) {
    handshakeDone = true;
    return handshakeState;
  }
  if (handshakeState && handshakeState.epoch === Number(st.revocationEpoch || 0) && !handshakeState.failed) {
    handshakeDone = true;
    return handshakeState;
  }
  const hr = await app({
    op: "dev_handshake",
    protocolVersion: 3,
    buildId: st.buildId || "hachineo-dev-v3",
    connection_id: CONNECTION_ID,
    features: buildClientFeatures(),
  }, 5000);
  handshakeDone = true;
  if (hr && hr.ok) {
    handshakeState = {
      connectionId: hr.connection_id || CONNECTION_ID,
      epoch: Number(hr.revocation_epoch || 0),
      features: hr.features && typeof hr.features === "object" ? hr.features : {},
      failed: false,
    };
  } else {
    handshakeState = {
      connectionId: CONNECTION_ID,
      epoch: 0,
      features: {},
      failed: true,
      error: (hr && (hr.error || hr.message)) || "handshake_failed",
    };
  }
  return handshakeState;
}

function app(req, timeoutMs = 20000) {
  return new Promise((resolve) => {
    const s = net.connect({ path: SOCKET }, () => s.write(JSON.stringify(req) + "\n"));
    s.setEncoding("utf8");
    let buf = "", bytes = 0, settled = false;
    const finish = (val) => {
      if (settled) return;
      settled = true;
      clearTimeout(t);
      resolve(val);
    };
    const t = setTimeout(() => { s.destroy(); finish({ ok: false, message: "timeout" }); }, timeoutMs);
    s.on("data", (d) => {
      bytes += Buffer.byteLength(d);
      if (bytes > MAX_RESP) {
        s.destroy();
        finish({ ok: false, message: "response too large" });
        return;
      }
      buf += d;
    });
    s.on("end", () => {
      if (settled) return;
      try { finish(JSON.parse(buf)); } catch { finish({ ok: false, message: buf.slice(0, 300) }); }
    });
    s.on("error", (e) => finish({ ok: false, message: APP_NAME + " app unreachable: " + e.message }));
    s.on("close", () => finish({ ok: false, message: APP_NAME + " app connection closed" }));
  });
}

const node = { type: "integer", description: "Element number from the latest screen (screen_read, or the screen returned by the previous action)" };
// 默认不附带读屏（避免仅授权操控时顺带读屏）；显式传 read=true 时在确认框中一并披露并等界面静下来带回新屏幕（A11y.withScreen）
const read = { type: "boolean", description: "Return the new screen after the action (default false; requires joint confirmation when true)." };
const AFTER = " Pass read=true if you also need it to wait until the UI settles and returns the new screen in the same format as screen_read; its numbers replace the old ones.";
const TOOLS = {
  device_status: {
    description: "Battery, charging, network (wifi/cellular, VPN, metered), screen on, free storage, device model and Android version, whether " + APP_NAME + " is in the foreground.",
    inputSchema: { type: "object", properties: {} },
    annotations: { readOnlyHint: true },
  },
  notify: {
    description: "Post a system notification to the user (e.g. when a long task finishes). Tapping it opens " + APP_NAME + ".",
    inputSchema: { type: "object", properties: { title: { type: "string" }, text: { type: "string" } } },
  },
  clipboard_read: {
    description: "Read the text on the clipboard. The user confirms each read in " + APP_NAME + "; refused when " + APP_NAME + " is not in the foreground.",
    inputSchema: { type: "object", properties: {} },
    annotations: { readOnlyHint: true },
  },
  clipboard_write: {
    description: "Put text on the clipboard so the user can paste it elsewhere. The user confirms each write in " + APP_NAME + "; refused when " + APP_NAME + " is not in the foreground.",
    inputSchema: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
  },
  open: {
    description: "Open another app pre-filled for the user to finish: a web page, a map search, the dialer (does not call), an email or SMS draft (does not send), a new calendar event (user taps save), an alarm or timer, the share sheet for text, or launch an installed app by package name (see app_list). If " + APP_NAME + " is in the background Android blocks this, so a notification is posted for the user to tap instead.",
    inputSchema: {
      type: "object",
      properties: {
        kind: { type: "string", enum: ["url", "map", "dial", "email", "sms", "calendar_event", "alarm", "timer", "share_text", "app"] },
        url: { type: "string", description: "kind=url: http(s) URL" },
        query: { type: "string", description: "kind=map: place or address" },
        number: { type: "string", description: "kind=dial/sms" },
        to: { type: "string", description: "kind=email: recipient(s), comma separated" },
        subject: { type: "string", description: "kind=email" },
        body: { type: "string", description: "kind=email/sms" },
        title: { type: "string", description: "kind=calendar_event" },
        start: { type: "string", description: "kind=calendar_event: ISO local time like 2026-10-22T15:00, or a date for all-day" },
        end: { type: "string", description: "kind=calendar_event" },
        all_day: { type: "boolean" },
        location: { type: "string" },
        description: { type: "string" },
        hour: { type: "integer", description: "kind=alarm (0-23)" },
        minute: { type: "integer", description: "kind=alarm" },
        seconds: { type: "integer", description: "kind=timer" },
        label: { type: "string", description: "kind=alarm/timer" },
        text: { type: "string", description: "kind=share_text" },
        package: { type: "string", description: "kind=app: package name" },
      },
      required: ["kind"],
    },
  },
  share_file: {
    description: "Open the Android share sheet for a local file (send it to another app or a chat). The user picks the target.",
    inputSchema: { type: "object", properties: { path: { type: "string", description: "Absolute path" }, mime: { type: "string" } }, required: ["path"] },
  },
  app_list: {
    description: "List installed apps that have a launcher icon (label and package name). Optional filter.",
    inputSchema: { type: "object", properties: { query: { type: "string" } } },
    annotations: { readOnlyHint: true },
  },
  screen_read: {
    description: "Read the UI of the app currently on screen through the accessibility service: one line per element with [number], type, text, (description), #view-id, @centerX,centerY and flags (click, edit, password, scroll, checked…). Password fields are listed but never show their content or description. Use the numbers with screen_tap / screen_type / screen_swipe. Numbers change after every screen_read; screen_tap / screen_swipe / screen_type / screen_key also return the new screen, so you usually don't need to call this again after an action. Prefer this over screenshot; take a screenshot when the layout or images matter.",
    inputSchema: { type: "object", properties: { all: { type: "boolean", description: "Include layout-only elements too (default false)" } } },
    annotations: { readOnlyHint: true },
  },
  screen_tap: {
    description: "Tap an element by number (falls back to its clickable parent), or tap screen coordinates. long=true for a long press." + AFTER,
    inputSchema: { type: "object", properties: { node, x: { type: "integer" }, y: { type: "integer" }, long: { type: "boolean" }, read } },
  },
  screen_swipe: {
    description: "Scroll a scrollable element (node + direction forward/backward), or swipe between two points (x1,y1 → x2,y2)." + AFTER,
    inputSchema: { type: "object", properties: { node, direction: { type: "string", enum: ["forward", "backward"] }, x1: { type: "integer" }, y1: { type: "integer" }, x2: { type: "integer" }, y2: { type: "integer" }, duration_ms: { type: "integer" }, read } },
  },
  screen_type: {
    description: "Set the text of an input field (node with the edit flag, or the focused field). append=true keeps existing text (not allowed on password fields); submit=true presses enter afterwards." + AFTER,
    inputSchema: { type: "object", properties: { node, text: { type: "string" }, append: { type: "boolean" }, submit: { type: "boolean" }, read }, required: ["text"] },
  },
  screen_key: {
    description: "System navigation: back, home, recents, notifications, quick_settings, lock_screen." + AFTER,
    inputSchema: { type: "object", properties: { key: { type: "string", enum: ["back", "home", "recents", "notifications", "quick_settings", "lock_screen"] }, read }, required: ["key"] },
  },
  screenshot: {
    description: "Take a screenshot of the current screen (JPEG, long side scaled to 1280 px). Returns the image and the saved file path. Coordinates for screen_tap are in full-resolution pixels (see size).",
    inputSchema: { type: "object", properties: {} },
    annotations: { readOnlyHint: true },
  },
};

async function listTools() {
  const st = await app({ op: "dev_status" }, 5000);
  if (!st.ok || !st.on) return [];
  if (Number(st.protocolVersion || st.protocol || 0) >= 3) {
    await ensureHandshake(st);
    if (handshakeState && handshakeState.failed) return [];
  }
  const screenOn = st.a11y && st.a11y.mode !== "off";
  return (st.tools || [])
    .filter((t) => t.enabled && TOOLS[t.name] && (!t.screen || screenOn))
    .filter((t) => !handshakeState || handshakeState.features[t.name] === true)
    .filter((t) => t.name !== "screenshot" || (st.a11y && st.a11y.screenshot))
    .map((t) => ({ name: t.name, ...TOOLS[t.name] }));
}

async function callTool(name, args) {
  if (!handshakeDone) await ensureHandshake();
  if (!TOOLS[name]) {
    if (handshakeState) {
      return { isError: true, content: [{ type: "text", text: JSON.stringify({ status: "unsupported", executed: false, error: "unsupported_scope", message: "unknown tool " + name }) }] };
    }
    return { isError: true, content: [{ type: "text", text: "unknown tool " + name }] };
  }
  if (handshakeState) {
    if (handshakeState.failed) {
      return { isError: true, content: [{ type: "text", text: JSON.stringify({ status: "cancelled", executed: false, error: handshakeState.error || "session_revoked" }) }] };
    }
    if (handshakeState.features[name] !== true) {
      return { isError: true, content: [{ type: "text", text: JSON.stringify({ status: "unsupported", executed: false, error: "capability_disabled", message: "capability disabled: " + name }) }] };
    }
  }
  // 读写剪贴板、打开、每个会话第一次用屏幕工具都要等用户在 HachiNeo 里点头（应用那头最多等 60 秒）：
  // 这边先超时报错、那边随后点了允许，就成了「报错了却做了」。屏幕工具以前只给 30 秒，首次原生确认必然丢（#123-4）
  const ask = name === "clipboard_read" || name === "clipboard_write" || name === "open" || name === "share_file" || name.startsWith("screen") || name === "screenshot";
  const payload = { op: "dev", tool: name, args: args || {} };
  if (handshakeState) {
    payload.connection_id = handshakeState.connectionId;
    payload.request_id = handshakeState.connectionId + "-" + (++reqSeq);
    payload.revocation_epoch = handshakeState.epoch;
  }
  const r = await app(payload, ask ? 70000 : 20000);
  if (handshakeState && (r.error === "session_revoked" || r.error === "revoked_or_mismatched_epoch")) {
    handshakeState = { ...handshakeState, failed: true, error: r.error };
  }
  if (!r.ok && typeof r.tree === "string") {
    // 动作没做成（多半编号过期）也带着新屏幕回来：直接从里面重选，不用再 screen_read
    const tree = r.tree; delete r.tree; delete r.ok;
    const msg = r.message || "failed"; delete r.message;
    return { isError: true, content: [{ type: "text", text: msg + "\nCurrent screen (numbers below are valid now):\n" + JSON.stringify(r) + "\n" + tree }] };
  }
  if (!r.ok) {
    if (r.status || r.error) {
      const errOut = { ...r }; delete errOut.ok;
      return { isError: true, content: [{ type: "text", text: JSON.stringify(errOut) }] };
    }
    return { isError: true, content: [{ type: "text", text: r.message || "failed" }] };
  }
  delete r.ok;
  if (typeof r.tree === "string") {
    const tree = r.tree || ""; delete r.tree;
    return { content: [{ type: "text", text: JSON.stringify(r) + "\n" + tree }] };
  }
  if (name === "screenshot" && r.jpeg) {
    const data = r.jpeg; delete r.jpeg;
    return { content: [{ type: "image", data, mimeType: "image/jpeg" }, { type: "text", text: JSON.stringify(r) }] };
  }
  return { content: [{ type: "text", text: JSON.stringify(r, null, 1) }] };
}

const send = (msg) => process.stdout.write(JSON.stringify({ jsonrpc: "2.0", ...msg }) + "\n");
const rl = readline.createInterface({ input: process.stdin });
rl.on("line", async (line) => {
  let m;
  try { m = JSON.parse(line); } catch { return; }
  if (!m || typeof m !== "object" || Array.isArray(m)) return;
  if (m.id === undefined || m.id === null) return;            // 通知（initialized 等）不用回
  try {
    switch (m.method) {
      case "initialize":
        await ensureHandshake();
        return send({ id: m.id, result: {
          protocolVersion: m.params?.protocolVersion || "2025-06-18",
          capabilities: { tools: {} },
          serverInfo: { name: SERVER_NAME, version: "1.0.0" },
          instructions: "Tools for the Android device " + APP_NAME + " runs on. Things that open other apps only pre-fill; the user confirms in " + APP_NAME + " first, then finishes in that app. Screen tools need the accessibility service, which the app switches on when needed.",
        } });
      case "ping": return send({ id: m.id, result: {} });
      case "tools/list": return send({ id: m.id, result: { tools: await listTools() } });
      case "tools/call": return send({ id: m.id, result: await callTool(m.params?.name, m.params?.arguments) });
      default: return send({ id: m.id, error: { code: -32601, message: "method not found: " + m.method } });
    }
  } catch (e) {
    send({ id: m.id, error: { code: -32603, message: String(e && e.message || e) } });
  }
});
rl.on("close", () => process.exit(0));
