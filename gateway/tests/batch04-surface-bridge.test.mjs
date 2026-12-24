// Batch 04 网关契约行为测试：#5 尾空格路径区分、#9 13 MiB 文本 stat/流式读/保存、#32 POST /api/settings 切接口即刻更新 keyMode
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { routeFiles } from "../gw/files.mjs";
import { routeSettings } from "../gw/settings.mjs";
import { PROVIDER, PROVIDERS_CFG } from "../gw/providers.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

async function serve(...routes) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    for (const r of routes) {
      if ((await r(req, res, u, u.pathname)) !== NEXT) return;
    }
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  after(() => srv.close());
  return `http://127.0.0.1:${srv.address().port}`;
}

const base = await serve(routeFiles, routeSettings);
const W = CFG.workspace;
fs.mkdirSync(W, { recursive: true });
const q = (s) => encodeURIComponent(s);

test("#5 仅差尾空格的一对文件在 files -> stat -> file -> save 四步保持隔离", async () => {
  const dir = path.join(W, "trailing-space-pair");
  fs.mkdirSync(dir, { recursive: true });
  const plain = path.join(dir, "report.txt");
  const spaced = path.join(dir, "report.txt ");
  fs.writeFileSync(plain, "plain-content", "utf8");
  fs.writeFileSync(spaced, "spaced-content", "utf8");

  const listRes = await fetch(`${base}/api/files?path=${q(dir)}`);
  assert.equal(listRes.status, 200);
  const listJson = await listRes.json();
  assert.deepEqual(
    listJson.entries.map((e) => e.name).sort(),
    ["report.txt", "report.txt "],
  );

  const statRes = await fetch(`${base}/api/file/stat?path=${q(spaced)}`);
  assert.equal(statRes.status, 200);
  const statJson = await statRes.json();
  assert.equal(statJson.path, fs.realpathSync(spaced));
  assert.equal(statJson.size, Buffer.byteLength("spaced-content"));
  assert.equal(statJson.dir, false);

  const readRes = await fetch(`${base}/api/file?path=${q(statJson.path)}`);
  assert.equal(readRes.status, 200);
  assert.equal(await readRes.text(), "spaced-content");
  const mtime = readRes.headers.get("x-mtime");
  assert.ok(Number(mtime) > 0, "GET /api/file must return x-mtime");

  const saveRes = await fetch(`${base}/api/file/save?path=${q(statJson.path)}&mtime=${q(mtime)}`, {
    method: "POST",
    body: "updated-spaced-content",
  });
  assert.equal(saveRes.status, 200);
  assert.equal(fs.readFileSync(spaced, "utf8"), "updated-spaced-content");
  assert.equal(fs.readFileSync(plain, "utf8"), "plain-content");
});

test("#9 13 MiB 文本文档可通过 /api/file/stat、流式 GET /api/file (含 x-mtime) 与 POST /api/file/save", async () => {
  const bigPath = path.join(W, "thirteen-mb.txt");
  const size = 13 * 1024 * 1024;
  const line = "0123456789abcdef".repeat(4); // 64 bytes
  const buf = Buffer.alloc(size);
  for (let off = 0; off < size; off += line.length) {
    buf.write(line, off, Math.min(line.length, size - off), "utf8");
  }
  fs.writeFileSync(bigPath, buf);

  const stRes = await fetch(`${base}/api/file/stat?path=${q(bigPath)}`);
  assert.equal(stRes.status, 200);
  const st = await stRes.json();
  assert.equal(st.size, size);
  assert.equal(st.kind, "text");

  const getRes = await fetch(`${base}/api/file?path=${q(st.path)}`);
  assert.equal(getRes.status, 200);
  const mtime = getRes.headers.get("x-mtime");
  assert.ok(Number(mtime) > 0, "13 MiB /api/file stream must expose x-mtime");
  const got = Buffer.from(await getRes.arrayBuffer());
  assert.equal(got.length, size);
  assert.equal(got.subarray(0, 64).toString("utf8"), line);

  const updated = Buffer.concat([Buffer.from("// edited header\n", "utf8"), buf.subarray(17)]);
  const saveRes = await fetch(`${base}/api/file/save?path=${q(st.path)}&mtime=${q(mtime)}`, {
    method: "POST",
    body: updated,
  });
  assert.equal(saveRes.status, 200);
  const savedJson = await saveRes.json();
  assert.equal(savedJson.ok, true);
  assert.equal(savedJson.size, size);
});

test("#32 POST /api/settings 切换官方登录与 API Key 接口后立即更新 PROVIDER 与 keyMode", async () => {
  const settingsFile = path.join(CFG.home, "ccapp-settings.json");
  const providersFile = path.join(CFG.home, "ccapp-providers.json");
  const prevSettingsRaw = fs.existsSync(settingsFile) ? fs.readFileSync(settingsFile, "utf8") : null;
  const prevProvidersRaw = fs.existsSync(providersFile) ? fs.readFileSync(providersFile, "utf8") : null;
  const prevId = PROVIDER.id;
  const prevCustom = PROVIDERS_CFG.providers["gemini-key"];
  try {
    PROVIDERS_CFG.providers["gemini-key"] = { ...(prevCustom || {}), apiKey: "test-key-123" };

    let r = await fetch(`${base}/api/settings`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ provider: "gemini-key" }),
    });
    assert.equal(r.status, 200);
    let j = await r.json();
    assert.equal(j.provider, "gemini-key");
    assert.equal(PROVIDER.id, "gemini-key");
    assert.equal(!!PROVIDER.login, false);

    r = await fetch(`${base}/api/settings`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ provider: "antigravity" }),
    });
    assert.equal(r.status, 200);
    j = await r.json();
    assert.equal(j.provider, "antigravity");
    assert.equal(PROVIDER.id, "antigravity");
    assert.equal(!!PROVIDER.login, true);
  } finally {
    if (prevCustom === undefined) delete PROVIDERS_CFG.providers["gemini-key"];
    else PROVIDERS_CFG.providers["gemini-key"] = prevCustom;
    await fetch(`${base}/api/settings`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ provider: prevId || "antigravity" }),
    });
    if (prevSettingsRaw === null) fs.rmSync(settingsFile, { force: true });
    else fs.writeFileSync(settingsFile, prevSettingsRaw);
    if (prevProvidersRaw === null) fs.rmSync(providersFile, { force: true });
    else fs.writeFileSync(providersFile, prevProvidersRaw);
  }
});
