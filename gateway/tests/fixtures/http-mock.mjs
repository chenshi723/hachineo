// Reusable HTTP test helpers for gateway route suites and fake upstream stubs.
// Keeps `node:http` server lifecycle, `closeAllConnections()`, and `after()` cleanup in one place
// so domain tests (`providers`, `sched`, `queue`, `acp`, ...) do not duplicate boilerplate.
import http from "node:http";
import { Readable } from "node:stream";
import { after } from "node:test";
import { NEXT } from "../../gw/http.mjs";

function closeServer(srv) {
  return new Promise((resolve) => {
    try { srv.closeAllConnections?.(); } catch { /* ignore shutdown race */ }
    try { srv.close(() => resolve()); } catch { resolve(); }
  });
}

/**
 * Mount one or more gateway route functions `(req, res, url, pathname)` on an ephemeral
 * `127.0.0.1:0` HTTP server, falling through on `NEXT` to HTTP 404.
 */
export async function serveRoutes(...routes) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    try {
      for (const route of routes) {
        if ((await route(req, res, u, u.pathname)) !== NEXT) return;
      }
      res.writeHead(404).end();
    } catch (e) {
      if (!res.headersSent) res.writeHead(500, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: e?.message || String(e) }));
    }
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const close = () => closeServer(srv);
  after(close);

  const port = srv.address().port;
  const baseUrl = `http://127.0.0.1:${port}`;
  const request = (p, init) => fetch(`${baseUrl}${p}`, init);
  const getJson = async (p, init) => {
    const res = await request(p, init);
    return { status: res.status, headers: res.headers, json: await res.json() };
  };
  const postJson = async (p, body, method = "POST", init = {}) => {
    const res = await request(p, {
      ...init,
      method,
      headers: { "content-type": "application/json", ...(init.headers || {}) },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    return { status: res.status, headers: res.headers, json: await res.json() };
  };
  return { srv, port, baseUrl, request, getJson, postJson, close };
}

/**
 * Start a fake upstream HTTP stub server on `127.0.0.1:0` and record all received requests.
 * `routesOrHandler` may be either:
 *   - a function `(req, res, seen)` for custom streaming/delayed replies, or
 *   - a route map `{ "/prefix": [status, body, headers?] }` matched by longest prefix first.
 */
export async function startHttpStub(routesOrHandler) {
  const seen = [];
  const entries = typeof routesOrHandler === "function"
    ? null
    : Object.entries(routesOrHandler || {}).sort((a, b) => b[0].length - a[0].length);

  const srv = http.createServer((req, res) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => {
      const rawBody = Buffer.concat(chunks).toString("utf8");
      const rec = {
        method: req.method,
        url: req.url,
        headers: { ...req.headers },
        body: rawBody,
      };
      seen.push(rec);
      if (typeof routesOrHandler === "function") {
        routesOrHandler(req, res, rec, seen);
        return;
      }
      const match = entries.find(([prefix]) => req.url.startsWith(prefix));
      const [status, body, headers] = match ? match[1] : [404, '{"error":"not_found"}'];
      const payload = typeof body === "string" ? body : JSON.stringify(body);
      res.writeHead(status, { "content-type": "application/json", ...(headers || {}) });
      res.end(payload);
    });
  });

  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const close = () => closeServer(srv);
  after(close);

  const port = srv.address().port;
  return { srv, port, baseUrl: `http://127.0.0.1:${port}`, seen, close };
}

/**
 * Create an in-process mock `{ req, res }` pair for direct gateway route handler calls without
 * binding a TCP socket.
 */
export function makeMockReqRes({ method = "GET", url = "/", headers = {}, body = null } = {}) {
  const buf = body == null
    ? []
    : [Buffer.isBuffer(body) ? body : Buffer.from(typeof body === "string" ? body : JSON.stringify(body))];
  const req = Object.assign(Readable.from(buf), {
    method,
    url,
    headers: Object.fromEntries(Object.entries(headers).map(([k, v]) => [k.toLowerCase(), v])),
    socket: { remoteAddress: "127.0.0.1" },
  });

  const outHeaders = {};
  const chunks = [];
  let status = 200;
  let ended = false;
  let headersSent = false;

  const res = {
    get statusCode() { return status; },
    set statusCode(v) { status = v; },
    get headersSent() { return headersSent; },
    get ended() { return ended; },
    get headers() { return outHeaders; },
    setHeader(k, v) { outHeaders[String(k).toLowerCase()] = v; },
    getHeader(k) { return outHeaders[String(k).toLowerCase()]; },
    writeHead(code, hdrs) {
      status = code;
      headersSent = true;
      if (hdrs) {
        for (const [k, v] of Object.entries(hdrs)) outHeaders[String(k).toLowerCase()] = v;
      }
      return res;
    },
    write(chunk) {
      headersSent = true;
      if (chunk != null) chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk)));
      return true;
    },
    end(chunk) {
      headersSent = true;
      if (chunk != null) chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk)));
      ended = true;
      return res;
    },
    text() { return Buffer.concat(chunks).toString("utf8"); },
    json() { return JSON.parse(this.text()); },
  };
  return { req, res, parsedUrl: new URL(url, "http://127.0.0.1") };
}
