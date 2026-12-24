// The whole terminal asset receives the same port messages as the Android WebView.
import "../gw/config.mjs";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import { once } from "node:events";
import { test } from "node:test";
import vm from "node:vm";
import { BOOT, TOKEN, denyReason } from "../gw/access.mjs";
import { routeTerminal, TERMS } from "../gw/terminal.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const script = fs.readFileSync(new URL("../../android/assets/native-terminal/terminal.js", import.meta.url), "utf8");
const RESET = "\x18\x1bc";

function renderer() {
  const messages = [], outputs = [], terminals = [], timers = new Map(), paints = [];
  let nextTimer = 0, serial = 0;
  class Element extends EventTarget {
    style = { setProperty() {} }; nodes = []; hidden = false; clientWidth = 800; clientHeight = 450;
    scrollTop = 0; scrollHeight = 0; _className = "";
    _classes = new Set();
    classList = {
      add: (...cs) => cs.forEach(c => this._classes.add(c)),
      remove: (...cs) => cs.forEach(c => this._classes.delete(c)),
      contains: c => this._classes.has(c),
      toggle: (c, force) => {
        const on = force === undefined ? !this._classes.has(c) : !!force;
        if (on) this._classes.add(c); else this._classes.delete(c);
        return on;
      },
    };
    get className() { return [...this._classes].join(" "); }
    set className(v) { this._classes = new Set(String(v || "").split(/\s+/).filter(Boolean)); }
    get firstChild() { return this.nodes[0] || null; }
    set innerHTML(v) { this.nodes = v ? [Object.assign(new Element(), { parent: this })] : []; }
    append(node) { this.nodes.push(node); node.parent = this; }
    remove() { if (this.parent) this.parent.nodes = this.parent.nodes.filter(node => node !== this); }
    setAttribute() {}
    setPointerCapture() {}
    getBoundingClientRect() { return { top: 0, left: 0, width: 800, height: 450 }; }
  }
  class Term {
    writes = []; keys = []; modes = {}; options = {}; cols = 80; rows = 24;
    buffer = { active: { length: 24, viewportY: 0, getLine: () => null } };
    constructor() { terminals.push(this); }
    loadAddon() {}
    open() {}
    blur() {}
    focus() {}
    dispose() { this.disposed = true; }
    onData(fn) { this.send = fn; }
    onScroll(fn) { this._onScroll = fn; }
    onWriteParsed(fn) { this._onWriteParsed = fn; }
    scrollToLine(n) { this.buffer.active.viewportY = n; }
    paste(text) { this.keys.push(text); this.send("\x1b[200~" + text + "\x1b[201~"); }
    write(text, done) { this.writes.push(text); outputs.push(text); if (done) paints.push(done); }
    resize(cols, rows) { this.cols = cols; this.rows = rows; }
  }
  const screen = new Element(), keys = new Element(), extras = new Map(), window = new EventTarget();
  const doc = Object.assign(new EventTarget(), {
    hidden: false,
    getElementById: id => id === "screen" ? screen : id === "keys" ? keys : (extras.get(id) || extras.set(id, new Element()).get(id)),
    documentElement: new Element(), createElement: () => new Element(),
  });
  vm.runInNewContext(script, {
    document: doc, window, TextEncoder, Terminal: Term,
    FitAddon: { FitAddon: class { proposeDimensions() { return { cols: 100, rows: 28 }; } } },
    ResizeObserver: class { observe() {} },
    getSelection: () => "",
    requestAnimationFrame(fn) { const id = ++nextTimer; timers.set(id, { fn, ms: 16 }); return id; },
    setTimeout(fn, ms) { const id = ++nextTimer; timers.set(id, { fn, ms }); return id; },
    clearTimeout(id) { timers.delete(id); },
    setInterval(fn, ms) { const id = ++nextTimer; timers.set(id, { fn, ms }); return id; },
    clearInterval(id) { timers.delete(id); },
  }, { filename: "native-terminal renderer" });
  const port = { postMessage: data => messages.push(JSON.parse(data)) };
  window.dispatchEvent(Object.assign(new Event("message"), { data: "hachineo-tool", ports: [port] }));
  const send = (type, data = {}) => port.onmessage({ data: JSON.stringify({ type, ...data }) });
  assert.deepEqual(messages.shift(), { type: "ready" });
  send("theme", { bg: "#202124", fg: "#e4e1e6", accent: "#9ac7f7", muted: "#888888", dark: true,
    copy: "Copy", paste: "Paste", cut: "(truncated)", exited: "Exited" });
  const chunk = (generation, event, json, more = false) => {
    const packet = { generation, serial: ++serial, event, json, more };
    send("frame", packet);
    return packet.serial;
  };
  const flush = () => paints.splice(0).forEach(done => done());
  const frame = (generation, event, data) => { const seq = chunk(generation, event, JSON.stringify(data)); flush(); return seq; };
  return {
    messages, outputs, terminals, send, chunk, flush, frame,
    show: (id, generation, alive = true, writable = true) => send("show", { id, generation, alive, writable }),
    replay: (generation, data, total = data.length) => frame(generation, "replay", { data, total }),
    run(ms) { for (const [id, timer] of [...timers]) if (timer.ms === ms && timers.delete(id)) timer.fn(); },
    visibility(hidden) { doc.hidden = hidden; doc.dispatchEvent(new Event("visibilitychange")); },
  };
}

test("native terminal: hide ignores retired frames; reopening adds only the missed UTF-16 suffix", () => {
  const h = renderer();
  h.show("term1", 1);
  assert.deepEqual(h.messages.at(-1), { type: "subscribe", generation: 1 });
  h.replay(1, "提示🧪\r\n");
  h.frame(1, "o", "旧\r\n");
  h.send("hidden");
  h.frame(1, "o", "迟到");
  assert.equal(h.terminals[0].disposed, undefined);
  h.show("term1", 2);
  h.frame(1, "o", "迟到的旧标签");
  h.replay(2, "旧\r\n新增", "提示🧪\r\n旧\r\n新增".length);
  assert.deepEqual(h.outputs, [RESET + "提示🧪\r\n", "旧\r\n", "新增"]);
  h.run(100);
  assert.deepEqual(h.messages.at(-1), { type: "resize", generation: 2, cols: 100, rows: 28 });
  h.send("drop", { id: "term1" });
  h.frame(2, "o", "discard");
  assert.equal(h.outputs.at(-1), "新增");
  assert.equal(h.terminals[0].disposed, true);
});

test("native terminal: reconnect preserves scrollback and marks a gap; a closed tab does not subscribe again", () => {
  const h = renderer();
  h.show("term2", 9);
  h.replay(9, "first");
  h.send("waiting", { generation: 9 });
  h.replay(9, "tail", 500000);
  assert.match(h.outputs[1], /truncated.*\r\ntail/s);
  assert.ok(!h.outputs[1].includes(RESET), "an existing terminal can keep its scrollback across a replay gap");
  h.frame(9, "exit", { code: 7 });
  assert.equal(h.messages.at(-1).type, "exit");
  h.frame(9, "o", "late");
  assert.match(h.outputs.at(-1), /Exited \(7\)/);
  h.show("term2", 10, false);
  assert.deepEqual(h.messages.at(-1), { type: "exit", generation: 10 });
  assert.equal(h.messages.filter(m => m.type === "subscribe").length, 1);
});

test("native terminal: input is batched for the current tab only and is never replayed on return", () => {
  const h = renderer();
  h.show("term1", 1);
  h.replay(1, "");
  h.terminals[0].send("中文");
  h.terminals[0].send("\r");
  h.run(12);
  assert.deepEqual(h.messages.at(-1), { type: "input", generation: 1, text: "中文\r" });
  h.terminals[0].send("discard on hide");
  h.visibility(true);
  h.send("hidden");
  h.run(12);
  assert.deepEqual(h.messages.at(-1), { type: "inputLost", generation: 1 });
  h.show("term1", 2);
  // A foreground native binding can be ready before WebView delivers visibilitychange.
  h.replay(2, "visible after resume");
  assert.match(h.outputs.at(-1), /visible after resume/);
  h.visibility(false);
  h.run(12);
  assert.equal(h.messages.filter(m => m.type === "input").length, 1);
  h.show("term2", 3);
  h.replay(3, "");
  h.terminals[0].send("wrong tab");
  h.terminals[1].send("right tab");
  h.run(12);
  assert.deepEqual(h.messages.at(-1), { type: "input", generation: 3, text: "right tab" });
});

test("native terminal: native paste discards stale generations and strips all bracketed delimiters", () => {
  const h = renderer();
  h.show("term1", 2);
  h.replay(2, "");
  h.send("paste", { generation: 1, text: "wrong tab" });
  h.send("paste", { generation: 2, text: "中文\x1b[2\x1b[201~01~\x9b200~ok" });
  h.run(12);
  assert.deepEqual(h.terminals[0].keys, ["中文ok"]);
  assert.deepEqual(h.messages.at(-1), { type: "input", generation: 2, text: "\x1b[200~中文ok\x1b[201~" });
  h.send("paste", { generation: 2, text: "中".repeat(22000) });
  assert.equal(h.messages.at(-1).type, "pasteTooLong");
});

test("native terminal: missing session stops reconnecting and preserves the visible canvas", () => {
  const h = renderer();
  h.show("term1", 3);
  h.replay(3, "before restart");
  h.send("waiting", { generation: 3 });
  h.send("unavailable", { generation: 2 });
  assert.equal(h.messages.at(-1).type, "frameAck");
  h.send("unavailable", { generation: 3 });
  assert.equal(h.messages.filter(m => m.type === "subscribe").length, 1);
  assert.equal(h.messages.at(-1).type, "exit");
  assert.match(h.outputs.join(""), /before restart.*Exited/s);
});

test("native terminal: a definitive native exit while hidden never reconnects the closed binding", () => {
  const h = renderer();
  h.show("termfixture", 8);
  h.replay(8, "before background");
  h.terminals[0].send("queued");
  h.visibility(true);
  h.send("unavailable", { generation: 8 });
  h.visibility(false);
  h.show("termfixture", 9, false);
  assert.equal(h.messages.filter(m => m.type === "subscribe").length, 1);
  assert.deepEqual(h.messages.slice(-3).map(m => m.type), ["inputLost", "exit", "exit"]);
  assert.match(h.outputs.at(-1), /Exited/);
});

test("native terminal: viewing a shared PTY does not send input or resize until native attachment", () => {
  const h = renderer();
  h.show("existing", 1, true, false);
  h.replay(1, "existing prompt");
  h.terminals[0].send("renderer's reply");
  h.run(12);
  h.run(100);
  assert.equal(h.terminals[0].options.disableStdin, true);
  assert.match(h.outputs[0], /existing prompt/);
  assert.deepEqual(h.messages.map(m => m.type), ["subscribe", "frameAck"]);
  h.show("existing", 2, true, true);
  h.replay(2, "existing prompt");
  h.run(100);
  assert.equal(h.terminals[0].options.disableStdin, false);
  assert.deepEqual(h.messages.at(-1), { type: "resize", generation: 2, cols: 100, rows: 28 });
});

test("native terminal: read-only legacy replay waits for xterm to consume the final piece", () => {
  const h = renderer();
  h.show("existing", 4, true, false);
  const replay = JSON.stringify("旧网关提示🧪\r\n");
  const i = h.chunk(4, "replay", replay.slice(0, 4), true);
  assert.equal(h.outputs.length, 0);
  assert.deepEqual(h.messages.at(-1), { type: "frameAck", generation: 4, serial: i, accepted: true });
  const j = h.chunk(4, "replay", replay.slice(4));
  assert.equal(h.messages.at(-1).serial, i, "the final chunk is not acknowledged before consumption");
  h.flush();
  assert.deepEqual(h.messages.at(-1), { type: "frameAck", generation: 4, serial: j, accepted: true });
  assert.deepEqual(h.outputs, [RESET + "旧网关提示🧪\r\n"]);
  h.send("waiting", { generation: 4 });
  h.frame(4, "replay", { data: "旧网关提示🧪\r\nnew" });
  assert.equal(h.outputs.at(-1), RESET + "旧网关提示🧪\r\nnew", "without an offset the view does not guess a suffix");
});

test("native terminal: replay timeout or a bad frame cannot send speculative input", () => {
  const h = renderer();
  h.show("term1", 1);
  const malformed = h.frame(1, "replay", { data: "too long", total: 1 });
  assert.deepEqual(h.messages.at(-1), { type: "frameAck", generation: 1, serial: malformed, accepted: false });
  h.terminals[0].send("do not send before replay");
  h.run(12);
  assert.equal(h.outputs.length, 0);
  assert.deepEqual(h.messages.map(m => m.type), ["subscribe", "frameAck", "inputLost"]);
  const pending = h.chunk(1, "replay", JSON.stringify("old prompt"));
  h.show("term2", 2);
  h.flush();
  assert.deepEqual(h.messages.at(-1), { type: "frameAck", generation: 1, serial: pending, accepted: false });
  h.replay(2, "new prompt");
  assert.equal(h.outputs.at(-1), RESET + "new prompt");
});

function sign(method, path, body) {
  const ts = Date.now(), nonce = crypto.randomBytes(16).toString("hex");
  const digest = crypto.createHash("sha256").update(body).digest("hex");
  const mac = crypto.createHmac("sha256", TOKEN).update(`sig2:${BOOT}:127.0.0.1:${method}:${ts}:${nonce}:${digest}:${path}`).digest("hex");
  return { "X-CC-Sig": `${ts}.${nonce}.${mac}`, "X-CC-Body": digest };
}

test("native terminal: existing gateway signs terminal SSE and UTF-8 input without any Cookie", { timeout: 5000 }, async t => {
  const id = "termfixture", input = [];
  const session = { id, title: "fixture", cols: 80, rows: 24, alive: true, code: null, created: 1,
    buf: "ready中文\r\n", total: "ready中文\r\n".length, subs: new Set(), child: { stdin: { write: value => input.push(value) } } };
  TERMS.set(id, session);
  const server = http.createServer(async (req, res) => {
    try {
      const u = new URL(req.url, "http://127.0.0.1");
      if (req.headers.cookie) { res.writeHead(500).end(); return; }
      const deny = denyReason(req, u);
      if (deny) { res.writeHead(deny).end(); return; }
      await routeTerminal(req, res, u, u.pathname);
    } catch (e) { res.writeHead(500).end(); }
  });
  server.listen(0, "127.0.0.1");
  t.after(async () => {
    TERMS.delete(id);
    await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
  });
  await once(server, "listening");
  const host = `127.0.0.1:${process.env.CCAPP_PORT}`; // Accepted Host; socket itself is on a fixture-only ephemeral port.
  const request = (method, path, body = "", signed = true) => new Promise((resolve, reject) => {
    const headers = { Host: host, ...(signed ? sign(method, path, body) : {}) };
    if (method === "POST") {
      headers["Content-Type"] = "application/octet-stream";
      headers["Content-Length"] = Buffer.byteLength(body);
    }
    const req = http.request({ host: "127.0.0.1", port: server.address().port, method, path, headers, agent: false, signal: AbortSignal.timeout(2000) });
    req.once("response", resolve); req.once("error", reject); req.end(body);
  });
  const streamPath = `/api/term/${id}/stream`;
  const denied = await request("GET", streamPath, "", false);
  assert.equal(denied.statusCode, 403);
  denied.resume();
  const stream = await request("GET", streamPath);
  assert.equal(stream.statusCode, 200);
  assert.match(stream.headers["content-type"], /^text\/event-stream/);
  assert.equal(stream.headers["set-cookie"], undefined);
  assert.match((await once(stream, "data"))[0].toString(), /event: replay\ndata: .*ready中文/);
  assert.equal(session.subs.size, 1);
  stream.destroy();
  const reply = await request("POST", `/api/term/${id}/in`, "printf '中文'\r");
  assert.equal(reply.statusCode, 200);
  reply.resume();
  assert.deepEqual(input, ["printf '中文'\r"]);
  assert.equal(session.alive, true, "disconnecting the view does not stop the PTY");
  assert.equal(session.subs.size, 0);
});
