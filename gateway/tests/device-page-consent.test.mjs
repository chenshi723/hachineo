// 第 4 批网关接口契约：pageTicket 校验、noask minutes/hours 透传、shz_adb_keepalive 与 shz_split_settings 路由。
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");

test("devside.mjs 支持 pageTicket、noask minutes、shz_adb_keepalive 与 shz_split_settings", () => {
  const src = fs.readFileSync(path.join(ROOT, "gateway/gw/devside.mjs"), "utf8");
  assert.match(src, /const consentTicket\s*=\s*\(value\)\s*=>.*\[a-f0-9-\]\{36\}/);
  assert.match(src, /shz_autostart:\s*\{[^}]*pageTicket:\s*"string"/);
  assert.match(src, /shz_adb_keepalive:\s*\{[^}]*enable:\s*"boolean"[^}]*pageTicket:\s*"string"/);
  assert.match(src, /dev_set:\s*\{[^}]*pageTicket:\s*"string"/);
  assert.match(src, /"shz_adb_keepalive"/);
  assert.match(src, /"shz_split_settings"/);
  assert.match(src, /op === "shz_adb_keepalive" && typeof b\.enable !== "boolean"/);
  assert.match(src, /op: "noask"[^)]*minutes[^)]*hours[^)]*pageTicket: consentTicket\(b\.pageTicket\)/);
  assert.match(src, /op: "keepalive"[^)]*pageTicket: consentTicket\(b\.pageTicket\)/);
});

test("routeDevside 对 shz_adb_keepalive 缺 enable 返回 400", async () => {
  const { routeDevside } = await import("../gw/devside.mjs");
  const { Readable } = await import("node:stream");
  const req = Readable.from([Buffer.from(JSON.stringify({ pageTicket: "11111111-2222-3333-4444-555555555555" }), "utf8")]);
  req.method = "POST";
  req.headers = { "content-type": "application/json" };
  let status = 0;
  let body = "";
  const res = {
    setHeader() {},
    writeHead(code) { status = code; },
    end(chunk) { body = String(chunk || ""); },
  };
  await routeDevside(req, res, new URL("http://127.0.0.1/api/app/shz_adb_keepalive"), "/api/app/shz_adb_keepalive");
  assert.equal(status, 400, body);
  assert.equal(JSON.parse(body).ok, false);
});
