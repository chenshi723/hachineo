// exports/ 导出产物只读下载放行与写路由/越界/硬链/软链防御回归测试
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { isExportArtifact, isPrivate, zoneOf } from "../gw/pathguard.mjs";
import { pathBlocked, routeFiles, safeFilePath, safeWritePath } from "../gw/files.mjs";
import { routePreview } from "../gw/preview.mjs";
import { routeProjects } from "../gw/projects.mjs";

async function serve(...routes) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    for (const r of routes) if ((await r(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  after(() => srv.close());
  return `http://127.0.0.1:${srv.address().port}`;
}

const base = await serve(routeFiles, routePreview, routeProjects);
const raw = (p, opts) => fetch(base + p, opts);
const q = (s) => encodeURIComponent(s);

fs.mkdirSync(CFG.home, { recursive: true });
fs.mkdirSync(CFG.workspace, { recursive: true });

const exportsDir = path.join(CFG.home, "exports");
const subDir = path.join(exportsDir, "sub");
const sharedDir = path.join(exportsDir, "shared");
const hiddenDir = path.join(exportsDir, ".hidden-dir");

for (const d of [subDir, sharedDir, hiddenDir]) {
  fs.mkdirSync(d, { recursive: true });
}

const exportZip = path.join(exportsDir, "session-1.zip");
const exportCsv = path.join(subDir, "usage-2026-12.csv");
const exportHtml = path.join(exportsDir, "report.html");
const sharedFile = path.join(sharedDir, "shared-item.txt");
const dotFile = path.join(exportsDir, ".hidden-export.txt");
const hiddenSubFile = path.join(hiddenDir, "secret.txt");
const gatewayToken = path.join(CFG.home, ".gateway-token");

const ZIP_BYTES = Buffer.from([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00, 0x01, 0x02]);
const CSV_BYTES = Buffer.from("date,tokens\n2026-12-01,1024\n", "utf8");
fs.writeFileSync(exportZip, ZIP_BYTES);
fs.writeFileSync(exportCsv, CSV_BYTES);
fs.writeFileSync(exportHtml, "<!doctype html><h1>Export Report</h1>\n");
fs.writeFileSync(sharedFile, "SHARED_EXPORT_BLOCKED\n");
fs.writeFileSync(dotFile, "DOTFILE_EXPORT_BLOCKED\n");
fs.writeFileSync(hiddenSubFile, "HIDDEN_DIR_EXPORT_BLOCKED\n");
fs.writeFileSync(gatewayToken, "TOP_SECRET_GW_TOKEN\n");

const outsideDir = fs.mkdtempSync(path.join(CFG.home, "export-sym-out-"));
const outsideLeak = path.join(outsideDir, "leak.txt");
fs.writeFileSync(outsideLeak, "OUTSIDE_LEAK_CONTENT\n");

const symToToken = path.join(exportsDir, "escape-token.txt");
const symToOutsideDir = path.join(exportsDir, "escape-dir");
fs.symlinkSync(gatewayToken, symToToken);
fs.symlinkSync(outsideDir, symToOutsideDir);

const wsFile = path.join(CFG.workspace, "normal-ws.txt");
fs.writeFileSync(wsFile, "workspace ok\n");

after(() => {
  fs.rmSync(exportsDir, { recursive: true, force: true });
  fs.rmSync(gatewayToken, { force: true });
  fs.rmSync(outsideDir, { recursive: true, force: true });
  fs.rmSync(wsFile, { force: true });
});

const realHome = fs.realpathSync(CFG.home);
const aliasMatch = /^\/data\/(user\/0|data)\/([^/]+)(\/.*)$/.exec(realHome);
const alias = (p) => (aliasMatch && aliasMatch[1] === "data"
  ? p.replace(/^\/data\/data\//, "/data/user/0/")
  : p.replace(/^\/data\/user\/0\//, "/data/data/"));
const haveAlias = !!aliasMatch && fs.existsSync(alias(realHome)) && alias(realHome) !== realHome;

async function withDataDir(dir, fn) {
  const old = process.env.CCAPP_DATA_DIR;
  process.env.CCAPP_DATA_DIR = dir;
  try { return await fn(); } finally {
    if (old == null) delete process.env.CCAPP_DATA_DIR;
    else process.env.CCAPP_DATA_DIR = old;
  }
}

test("1. isExportArtifact 对真实 exports/ 文件放行，并走 GET /api/file* 返回 readonly: true 与沙箱响应头", async () => {
  assert.equal(isExportArtifact(""), false);
  assert.equal(isExportArtifact(null), false);
  assert.equal(isExportArtifact(undefined), false);
  assert.equal(isExportArtifact(123), false);
  assert.equal(isExportArtifact(fs.realpathSync(wsFile)), false);

  for (const c of [
    { file: exportZip, body: ZIP_BYTES },
    { file: exportCsv, body: CSV_BYTES },
  ]) {
    const real = fs.realpathSync(c.file);
    assert.equal(isExportArtifact(real), true, `${real} 应被 isExportArtifact 放行`);

    const sr = await raw(`/api/file/stat?path=${q(c.file)}`);
    assert.equal(sr.status, 200, `${c.file} stat 应返回 200`);
    const sj = await sr.json();
    assert.equal(sj.dir, false);
    assert.equal(sj.readonly, true, `${c.file} stat 必须返回 readonly: true`);
    assert.equal(sj.path, real);
    assert.equal(sj.size, c.body.length);

    const fr = await raw(`/api/file?path=${q(c.file)}`);
    assert.equal(fr.status, 200, `${c.file} file 应返回 200`);
    assert.equal(fr.headers.get("content-security-policy"), "sandbox");
    assert.equal(fr.headers.get("x-content-type-options"), "nosniff");
    const got = Buffer.from(await fr.arrayBuffer());
    assert.deepEqual(got, c.body);
  }

  // file:// URL 形式读取同样生效
  const fileUrlRes = await raw(`/api/file?path=${q("file://" + fs.realpathSync(exportCsv))}`);
  assert.equal(fileUrlRes.status, 200);
  assert.deepEqual(Buffer.from(await fileUrlRes.arrayBuffer()), CSV_BYTES);
});

test("2. 绑定挂载别名一致性：/data/data/<pkg> 与 /data/user/0/<pkg> 行为一致", { skip: !haveAlias && "本机没有 /data/data 绑定挂载别名" }, async () => {
  await withDataDir(`/data/user/0/${aliasMatch[2]}`, async () => {
    const sr = await raw(`/api/file/stat?path=${q(alias(exportCsv))}`);
    assert.equal(sr.status, 200);
    assert.equal((await sr.json()).readonly, true);

    const fr = await raw(`/api/file?path=${q(alias(exportCsv))}`);
    assert.equal(fr.status, 200);
    assert.deepEqual(Buffer.from(await fr.arrayBuffer()), CSV_BYTES);

    for (const blocked of [sharedFile, dotFile, gatewayToken]) {
      assert.equal((await raw(`/api/file/stat?path=${q(alias(blocked))}`)).status, 403);
      assert.equal((await raw(`/api/file?path=${q(alias(blocked))}`)).status, 403);
    }
  });
});

test("3. 严格拦截 ../ 越界、exports/shared、隐藏文件/目录、目录本身与软链逃逸", async () => {
  const blockedTargets = [
    sharedFile,
    dotFile,
    hiddenSubFile,
    gatewayToken,
    symToToken,
    path.join(symToOutsideDir, "leak.txt"),
    path.join(exportsDir, "..", ".gateway-token"),
    `${exportsDir}/../.gateway-token`,
    `${exportsDir}/sub/../../.gateway-token`,
  ];

  for (const p of blockedTargets) {
    assert.equal(isExportArtifact(p), false, `isExportArtifact 不得放行原始路径 ${p}`);
    try { assert.equal(isExportArtifact(fs.realpathSync(p)), false, `isExportArtifact 不得放行 realpath ${p}`); } catch {}
    const sr = await raw(`/api/file/stat?path=${q(p)}`);
    assert.equal(sr.status, 403, `stat 必须返回 403: ${p}`);
    const fr = await raw(`/api/file?path=${q(p)}`);
    assert.equal(fr.status, 403, `file 必须返回 403: ${p}`);
    const body = await fr.text();
    assert.equal(body.includes("TOP_SECRET"), false);
    assert.equal(body.includes("SHARED_EXPORT_BLOCKED"), false);
    assert.equal(body.includes("DOTFILE_EXPORT_BLOCKED"), false);
    assert.equal(body.includes("OUTSIDE_LEAK"), false);
  }

  for (const d of [exportsDir, subDir, sharedDir, hiddenDir]) {
    assert.equal(isExportArtifact(d), false, `目录本身不得被 isExportArtifact 放行: ${d}`);
    assert.equal((await raw(`/api/file/stat?path=${q(d)}`)).status, 403, `目录 stat 必须 403: ${d}`);
    assert.equal((await raw(`/api/files?path=${q(d)}`)).status, 403, `/api/files 必须 403: ${d}`);
  }
});

test("4. exports 目录本身或软链子目录为符号链接时：isExportArtifact 与 /api/file* 一律 403", async () => {
  const realBackup = path.join(CFG.home, "exports-real-backup");
  const symTarget = path.join(CFG.home, "exports-sym-target");
  fs.mkdirSync(symTarget, { recursive: true });
  const targetFile = path.join(symTarget, "leak-export.csv");
  fs.writeFileSync(targetFile, "SYMLINK_EXPORT_SECRET\n");

  fs.renameSync(exportsDir, realBackup);
  try {
    fs.symlinkSync(symTarget, exportsDir);
    const viaSym = path.join(exportsDir, "leak-export.csv");
    assert.equal(isExportArtifact(viaSym), false);
    assert.equal(isExportArtifact(fs.realpathSync(viaSym)), false);
    assert.equal((await raw(`/api/file/stat?path=${q(viaSym)}`)).status, 403);
    const fr = await raw(`/api/file?path=${q(viaSym)}`);
    assert.equal(fr.status, 403);
    assert.equal((await fr.text()).includes("SYMLINK_EXPORT_SECRET"), false);
  } finally {
    fs.rmSync(exportsDir, { recursive: true, force: true });
    fs.renameSync(realBackup, exportsDir);
    fs.rmSync(symTarget, { recursive: true, force: true });
  }
});

test("5. 硬链（st.nlink > 1）拦截：isExportArtifact 与 /api/file* 均拒绝通过硬链读取私有文件", async (t) => {
  const hardSecret = path.join(CFG.home, "hard-export-secret.txt");
  const hardLink = path.join(exportsDir, "hard.csv");
  fs.writeFileSync(hardSecret, "HARDLINK_EXPORT_SECRET\n");
  let linked = false;
  try {
    fs.linkSync(hardSecret, hardLink);
    linked = true;
  } catch (e) {
    if (!/EPERM|EACCES|EXDEV|ENOTSUP/.test(String(e.code || ""))) throw e;
  }

  try {
    if (linked) {
      assert.equal(isExportArtifact(fs.realpathSync(hardLink)), false, "isExportArtifact 必须拒绝 nlink > 1 硬链");
      assert.equal((await raw(`/api/file/stat?path=${q(hardLink)}`)).status, 403);
      const fr = await raw(`/api/file?path=${q(hardLink)}`);
      assert.equal(fr.status, 403);
      assert.equal((await fr.text()).includes("HARDLINK_EXPORT_SECRET"), false);
    } else {
      const origLstat = fs.lstatSync;
      const origStat = fs.statSync;
      const realCsv = fs.realpathSync(exportCsv);
      const patchNlink = (fn) => (p, ...a) => {
        const s = fn(p, ...a);
        if (String(p) === realCsv) return Object.assign(Object.create(Object.getPrototypeOf(s)), s, { nlink: 2 });
        return s;
      };
      const mLstat = t.mock.method(fs, "lstatSync", patchNlink(origLstat));
      const mStat = t.mock.method(fs, "statSync", patchNlink(origStat));
      try {
        assert.equal(isExportArtifact(realCsv), false, "isExportArtifact 必须拒绝 nlink > 1");
        assert.equal((await raw(`/api/file/stat?path=${q(exportCsv)}`)).status, 403);
        assert.equal((await raw(`/api/file?path=${q(exportCsv)}`)).status, 403);
      } finally {
        mLstat.mock.restore();
        mStat.mock.restore();
      }
    }

    // fstatSync TOCTOU 复核：open 后 fstatSync 变成 nlink=2 → 403
    const origFstat = fs.fstatSync;
    let bumped = false;
    const mFstat = t.mock.method(fs, "fstatSync", (fd, ...a) => {
      const s = origFstat(fd, ...a);
      if (!bumped && s.isFile()) {
        bumped = true;
        return Object.assign(Object.create(Object.getPrototypeOf(s)), s, { nlink: 2 });
      }
      return s;
    });
    try {
      const fr = await raw(`/api/file?path=${q(exportCsv)}`);
      assert.equal(fr.status, 403);
      assert.equal(bumped, true);
    } finally {
      mFstat.mock.restore();
    }
  } finally {
    fs.rmSync(hardLink, { force: true });
    fs.rmSync(hardSecret, { force: true });
  }
});

test("6. 零写/列目录/预览/项目放宽：safeWritePath 与所有写路由均拒绝 exports/", async () => {
  const realCsv = fs.realpathSync(exportCsv);
  assert.equal(pathBlocked(realCsv), true);
  assert.equal(zoneOf(realCsv), "private");
  assert.equal(isPrivate(realCsv), true);

  // safeFilePath 默认不带 allowExportRead 时必须 403
  const def = safeFilePath(exportCsv);
  assert.equal(def.status, 403);
  assert.equal(def.error, "forbidden");

  // safeWritePath 对 exports/ 已有文件与新文件均必须 403
  assert.equal(safeWritePath(exportCsv).status, 403);
  assert.equal(safeWritePath(path.join(exportsDir, "fresh-write.csv")).status, 403);
  assert.equal(safeWritePath(path.join(subDir, "fresh-sub.csv")).status, 403);

  const mtime = fs.statSync(exportCsv).mtimeMs;

  // POST /api/file/save → 403 且内容不被改写
  const saveRes = await raw(`/api/file/save?path=${q(exportCsv)}&mtime=${mtime}&force=1`, {
    method: "POST",
    body: "TAMPERED_EXPORT",
  });
  assert.equal(saveRes.status, 403);
  assert.deepEqual(fs.readFileSync(exportCsv), CSV_BYTES);

  // POST /api/file/new → 403 且不建文件
  const freshFile = path.join(exportsDir, "fresh-new.csv");
  const newRes = await raw(`/api/file/new?path=${q(freshFile)}`, { method: "POST" });
  assert.equal(newRes.status, 403);
  assert.equal(fs.existsSync(freshFile), false);

  // POST /api/file/mkdir → 403 且不建目录
  const freshDir = path.join(exportsDir, "fresh-dir");
  const mkdirRes = await raw(`/api/file/mkdir?path=${q(freshDir)}`, { method: "POST" });
  assert.equal(mkdirRes.status, 403);
  assert.equal(fs.existsSync(freshDir), false);

  // POST /api/file/rename → 403 且原文件还在
  const renRes = await raw(`/api/file/rename?from=${q(exportCsv)}&name=renamed.csv`, { method: "POST" });
  assert.equal(renRes.status, 403);
  assert.equal(fs.existsSync(exportCsv), true);
  assert.equal(fs.existsSync(path.join(subDir, "renamed.csv")), false);

  // POST /api/file/delete → 403 且原文件还在
  const delRes = await raw(`/api/file/delete?path=${q(exportCsv)}`, { method: "POST" });
  assert.equal(delRes.status, 403);
  assert.equal(fs.existsSync(exportCsv), true);

  // POST /api/preview → 403
  const pvRes = await raw("/api/preview", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ path: exportHtml }),
  });
  assert.equal(pvRes.status, 403);

  // POST /api/projects → 403
  for (const dir of [exportsDir, subDir]) {
    const pjRes = await raw("/api/projects", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ name: "export-proj", mode: "dir", path: dir }),
    });
    assert.equal(pjRes.status, 403, `POST /api/projects 对 ${dir} 必须返回 403`);
  }
});
