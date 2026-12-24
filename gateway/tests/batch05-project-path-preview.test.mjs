// Wave 4 Batch 05 (#21, #22, #25, #26) gateway behavioral regression tests
import { CFG, PATHS, PREFIX } from "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import http from "node:http";
import crypto from "node:crypto";

const { PROJECTS, projectSlug, routeProjects } = await import("../gw/projects.mjs");
const { PINS, routeSessions } = await import("../gw/sessions.mjs");
const { routePreview } = await import("../gw/preview.mjs");
const { routeOffice, _officeForTest } = await import("../gw/office.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

fs.mkdirSync(CFG.workspace, { recursive: true });
const projA = fs.mkdtempSync(path.join(CFG.workspace, "b05-projA-"));
const projB = fs.mkdtempSync(path.join(CFG.workspace, "b05-projB-"));
const pvDir = fs.mkdtempSync(path.join(CFG.workspace, "b05-pv-"));
const docDir = fs.mkdtempSync(path.join(CFG.workspace, "b05-doc-"));

const savedProjects = [...PROJECTS];
const pA = { id: "b05-pA-" + Date.now(), name: "Proj A", path: fs.realpathSync(projA), color: "#c96442", model: "", effort: "", perm: "", created: Date.now() };
const pB = { id: "b05-pB-" + Date.now(), name: "Proj B", path: fs.realpathSync(projB), color: "#2f6aa8", model: "", effort: "", perm: "", created: Date.now() };
PROJECTS.push(pA, pB);

const sidActive = crypto.randomUUID();
const sidInactive = crypto.randomUUID();
const dirA = path.join(PATHS.projects, projectSlug(pA.path));
fs.mkdirSync(dirA, { recursive: true });
const writeSessionJsonl = (dir, sid, cwd) => {
  const f = path.join(dir, sid + ".jsonl");
  const lines = [
    JSON.stringify({ type: "user", uuid: crypto.randomUUID(), sessionId: sid, timestamp: new Date().toISOString(), cwd, message: { role: "user", content: "hello " + sid.slice(0, 6) } }),
    JSON.stringify({ type: "assistant", uuid: crypto.randomUUID(), sessionId: sid, timestamp: new Date().toISOString(), cwd, message: { role: "assistant", content: [{ type: "text", text: "ok" }] } }),
  ];
  fs.writeFileSync(f, lines.join("\n") + "\n");
  return f;
};
writeSessionJsonl(dirA, sidActive, pA.path);
writeSessionJsonl(dirA, sidInactive, pA.path);

const SOFFICE = path.join(PREFIX, "bin", "soffice");
const SYS_SH = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";

const gw = http.createServer(async (req, res) => {
  const u = new URL(req.url, "http://127.0.0.1");
  const p = u.pathname;
  for (const route of [routeProjects, routeSessions, routePreview, routeOffice]) {
    const r = await route(req, res, u, p);
    if (r !== Symbol.for("next") && res.writableEnded) return;
    if (res.headersSent) return;
  }
  res.writeHead(404).end("not found");
});
await new Promise((ok) => gw.listen(0, "127.0.0.1", ok));
const base = `http://127.0.0.1:${gw.address().port}`;

after(() => {
  gw.close();
  PROJECTS.length = 0;
  PROJECTS.push(...savedProjects);
  delete PINS[sidActive];
  delete PINS[sidInactive];
  fs.rmSync(SOFFICE, { force: true });
  fs.rmSync(_officeForTest.OFFICE_DIR, { recursive: true, force: true });
  for (const d of [projA, projB, pvDir, docDir, dirA, path.join(PATHS.projects, projectSlug(pB.path)), path.join(PATHS.projects, projectSlug(fs.realpathSync(CFG.workspace)))]) {
    fs.rmSync(d, { recursive: true, force: true });
  }
});

test("#21 移动活动会话到项目 B 返回目标 cwd 且更新列表与记录；非活动会话不受影响", async () => {
  const r = await (await fetch(`${base}/api/sessions/${sidActive}/move`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ projectId: pB.id }),
  })).json();
  assert.equal(r.ok, true);
  assert.equal(r.cwd, pB.path, "move response returns moved target cwd");

  const list = await (await fetch(`${base}/api/sessions`)).json();
  const activeEntry = list.sessions.find((s) => s.id === sidActive);
  const inactiveEntry = list.sessions.find((s) => s.id === sidInactive);
  assert.equal(activeEntry?.cwd, pB.path, "moved active session cwd updated to proj B");
  assert.equal(inactiveEntry?.cwd, pA.path, "unmoved inactive session stays in proj A");

  // 移出项目（不放进项目）时返回全局工作区 cwd
  const rOut = await (await fetch(`${base}/api/sessions/${sidActive}/move`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ projectId: null }),
  })).json();
  assert.equal(rOut.ok, true);
  assert.equal(rOut.cwd, fs.realpathSync(CFG.workspace));

  // 移回 proj A 供后续测试使用
  const rBack = await (await fetch(`${base}/api/sessions/${sidActive}/move`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ projectId: pA.id }),
  })).json();
  assert.equal(rBack.ok, true);
  assert.equal(rBack.cwd, pA.path);
});

test("#22 置顶项目会话后 /api/sessions 顶层返回全局 workspace，会话记录仍保留项目 cwd", async () => {
  const pinRes = await (await fetch(`${base}/api/session/${sidActive}/pin`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ pin: true }),
  })).json();
  assert.equal(pinRes.ok, true);
  assert.ok(pinRes.pinned > 0);

  const list = await (await fetch(`${base}/api/sessions`)).json();
  assert.equal(list.workspace, CFG.workspace);
  const s = list.sessions.find((x) => x.id === sidActive);
  assert.equal(s?.cwd, pA.path, "pinned session retains project P cwd");
});

test("#25 本地 HTML 预览：含普通空格与 %20 的同目录图片均正常返回同一资源", async () => {
  const pngBytes = Buffer.from(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    "base64"
  );
  fs.writeFileSync(path.join(pvDir, "index.html"), '<img src="cover photo.png"><img src="cover%20photo.png">');
  fs.writeFileSync(path.join(pvDir, "cover photo.png"), pngBytes);

  const pv = await (await fetch(`${base}/api/preview`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ path: path.join(pvDir, "index.html") }),
  })).json();
  const resourceBase = pv.url.replace(/index\.html$/, "");

  const resPct = await fetch(resourceBase + "cover%20photo.png");
  assert.equal(resPct.status, 200);
  assert.deepEqual(Buffer.from(await resPct.arrayBuffer()), pngBytes);

  // R2B-08 / R2B-07: query/fragment on preview resource (a.png?v=1.2 & icons.svg#logo.v1)
  fs.writeFileSync(path.join(pvDir, "a.png"), pngBytes);
  fs.writeFileSync(path.join(pvDir, "icons.svg"), "<svg><symbol id='logo.v1'/></svg>");
  const resQDot = await fetch(resourceBase + "a.png?v=1.2");
  assert.equal(resQDot.status, 200);
  assert.deepEqual(Buffer.from(await resQDot.arrayBuffer()), pngBytes);
  const resSvg = await fetch(resourceBase + "icons.svg");
  assert.equal(resSvg.status, 200);
  assert.ok((await resSvg.text()).includes("logo.v1"));
});

test("#26 /api/office/pdf 首次转换失败后，第二次 POST 重试成功并可 GET PDF", async () => {
  fs.mkdirSync(path.dirname(SOFFICE), { recursive: true });
  const marker = path.join(docDir, "attempt.txt");
  const pdfMagic = "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF\n";
  fs.writeFileSync(SOFFICE, [
    `#!${SYS_SH}`,
    `if [ ! -f "${marker}" ]; then`,
    `  echo "1" > "${marker}"`,
    '  echo "Error: transient failure" >&2',
    "  exit 1",
    "fi",
    'out=""',
    'prev=""',
    'for a in "$@"; do',
    '  if [ "$prev" = "--outdir" ]; then out="$a"; fi',
    '  prev="$a"',
    "done",
    `[ -n "$out" ] && printf '%s' '${pdfMagic}' > "$out/in.pdf"`,
    "exit 0",
    "",
  ].join("\n"), { mode: 0o755 });
  fs.chmodSync(SOFFICE, 0o755);

  const docx = path.join(docDir, "report.docx");
  fs.writeFileSync(docx, "fake-docx-content");

  const first = await (await fetch(`${base}/api/office/pdf`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ path: docx }),
  })).json();
  assert.equal(first.ok, false, "first conversion fails cleanly");

  const second = await (await fetch(`${base}/api/office/pdf`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ path: docx }),
  })).json();
  assert.equal(second.ok, true, "second POST retry succeeds");
  assert.match(second.url, /^\/api\/office\/pdf\?path=/);

  const pdfRes = await fetch(`${base}${second.url}`);
  assert.equal(pdfRes.status, 200);
  assert.equal(pdfRes.headers.get("content-type"), "application/pdf");
  assert.ok((await pdfRes.text()).startsWith("%PDF-1.4"));
});
