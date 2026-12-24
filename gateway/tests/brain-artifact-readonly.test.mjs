// Antigravity 产物目录（~/.gemini/antigravity-cli/brain/<conv-id>/）只读查看回归测试
import "../gw/config.mjs";   // 放最前：没走 scripts/test.mjs（没有临时 home）就在这里拦下
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { CFG } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import { isBrainArtifact, isPrivate, zoneOf } from "../gw/pathguard.mjs";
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

const agyRoot = path.join(CFG.home, ".gemini", "antigravity-cli");
const brainRoot = path.join(agyRoot, "brain");
const convDir = path.join(brainRoot, "conv-test-123");
const scratchDir = path.join(convDir, "scratch");
const uploadedDir = path.join(convDir, ".user_uploaded");
const sysGenDir = path.join(convDir, ".system_generated", "logs");
const hiddenDir = path.join(convDir, ".hidden");
const sshDir = path.join(convDir, ".ssh");
const topUploadedDir = path.join(brainRoot, ".user_uploaded");
const convFileUploadedDir = path.join(brainRoot, "conv-file-uploaded");

for (const d of [scratchDir, uploadedDir, sysGenDir, hiddenDir, sshDir, topUploadedDir, convFileUploadedDir]) {
  fs.mkdirSync(d, { recursive: true });
}

const walkthrough = path.join(convDir, "walkthrough.md");
const scratchMd = path.join(scratchDir, "a.md");
const picPng = path.join(uploadedDir, "pic.png");
const brainHtml = path.join(convDir, "index.html");
const brainApk = path.join(convDir, "app.apk");
const sysTranscript = path.join(sysGenDir, "transcript.jsonl");
const hiddenMd = path.join(hiddenDir, "x.md");
const fileAsUploaded = path.join(convFileUploadedDir, ".user_uploaded");
const topUploadedImg = path.join(topUploadedDir, "x.png");
const topMd = path.join(brainRoot, "top.md");
const settingsJson = path.join(agyRoot, "settings.json");
const gatewayToken = path.join(CFG.home, ".gateway-token");
const secretProvider = path.join(convDir, "ccapp-providers.json");
const sshKey = path.join(sshDir, "id_rsa");

const PNG_BYTES = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x00]);
fs.writeFileSync(walkthrough, "# Walkthrough\n\nAll checks passed.\n");
fs.writeFileSync(scratchMd, "# Scratch\n\nNote A\n");
fs.writeFileSync(picPng, PNG_BYTES);
fs.writeFileSync(brainHtml, "<!doctype html><h1>Brain HTML</h1>\n");
fs.writeFileSync(brainApk, Buffer.from([0x50, 0x4b, 0x03, 0x04, 0x14, 0x00]));
fs.writeFileSync(sysTranscript, "{\"secret\":\"INTERNAL_TRANSCRIPT\"}\n");
fs.writeFileSync(hiddenMd, "HIDDEN_SECRET\n");
fs.writeFileSync(fileAsUploaded, "NOT_A_DIR\n");
fs.writeFileSync(topUploadedImg, PNG_BYTES);
fs.writeFileSync(topMd, "TOP_LEVEL_MD\n");
fs.writeFileSync(settingsJson, "{\"apiKey\":\"TOP_SECRET_SETTINGS\"}\n");
fs.writeFileSync(gatewayToken, "TOP_SECRET_GW_TOKEN\n");
fs.writeFileSync(secretProvider, "{\"key\":\"PROVIDER_SECRET\"}\n");
fs.writeFileSync(sshKey, "PRIVATE_SSH_KEY\n");

// 外部逃逸软链目标（落在 CFG.home 私有目录内、brain/ 之外）
const outsideDir = fs.mkdtempSync(path.join(CFG.home, "brain-sym-out-"));
const outsideLeak = path.join(outsideDir, "leak.md");
fs.writeFileSync(outsideLeak, "OUTSIDE_LEAK_CONTENT\n");

const symToToken = path.join(convDir, "escape-token.md");
const symToOutsideDir = path.join(convDir, "escape-dir");
fs.symlinkSync(gatewayToken, symToToken);
fs.symlinkSync(outsideDir, symToOutsideDir);

const wsFile = path.join(CFG.workspace, "normal-ws.md");
fs.writeFileSync(wsFile, "# Workspace Note\n");

after(() => {
  fs.rmSync(agyRoot, { recursive: true, force: true });
  fs.rmSync(gatewayToken, { force: true });
  fs.rmSync(outsideDir, { recursive: true, force: true });
  fs.rmSync(wsFile, { force: true });
});

// 绑定挂载别名检查（/data/user/0/<pkg> <-> /data/data/<pkg>）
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

test("1. 正常只读放行：walkthrough.md / scratch/a.md / .user_uploaded/pic.png 走 stat + file 且带 readonly: true 与沙箱头", async () => {
  assert.equal(isBrainArtifact(""), false);
  assert.equal(isBrainArtifact(null), false);
  assert.equal(isBrainArtifact(undefined), false);
  assert.equal(isBrainArtifact(123), false);
  assert.equal(isBrainArtifact(fs.realpathSync(wsFile)), false);

  const cases = [
    { file: walkthrough, kind: "text", body: Buffer.from("# Walkthrough\n\nAll checks passed.\n") },
    { file: scratchMd, kind: "text", body: Buffer.from("# Scratch\n\nNote A\n") },
    { file: picPng, kind: "image", body: PNG_BYTES },
  ];

  for (const c of cases) {
    const real = fs.realpathSync(c.file);
    assert.equal(isBrainArtifact(real), true, `${real} 应被 isBrainArtifact 放行`);

    const sr = await raw(`/api/file/stat?path=${q(c.file)}`);
    assert.equal(sr.status, 200, `${c.file} stat 应为 200`);
    const sj = await sr.json();
    assert.equal(sj.dir, false);
    assert.equal(sj.readonly, true, `${c.file} stat 必须返回 readonly: true`);
    assert.equal(sj.path, real);
    assert.equal(sj.size, c.body.length);
    assert.equal(sj.kind, c.kind);

    const fr = await raw(`/api/file?path=${q(c.file)}`);
    assert.equal(fr.status, 200, `${c.file} file 应为 200`);
    assert.equal(fr.headers.get("content-security-policy"), "sandbox");
    assert.equal(fr.headers.get("x-content-type-options"), "nosniff");
    const got = Buffer.from(await fr.arrayBuffer());
    assert.deepEqual(got, c.body);
  }

  // file:// URL 形式读取同样生效
  const fileUrlRes = await raw(`/api/file?path=${q("file://" + fs.realpathSync(walkthrough))}`);
  assert.equal(fileUrlRes.status, 200);
  assert.equal(await fileUrlRes.text(), "# Walkthrough\n\nAll checks passed.\n");

  // 普通工作区文件 stat 不应带 readonly: true
  const wsStat = await (await raw(`/api/file/stat?path=${q(wsFile)}`)).json();
  assert.equal(wsStat.dir, false);
  assert.equal(wsStat.readonly, undefined);
});

test("2. 绑定挂载别名一致性：/data/data/<pkg> 与 /data/user/0/<pkg> 行为完全一致", { skip: !haveAlias && "本机没有 /data/data 绑定挂载别名" }, async () => {
  await withDataDir(`/data/user/0/${aliasMatch[2]}`, async () => {
    const sr = await raw(`/api/file/stat?path=${q(alias(walkthrough))}`);
    assert.equal(sr.status, 200);
    const sj = await sr.json();
    assert.equal(sj.readonly, true);

    const fr = await raw(`/api/file?path=${q(alias(walkthrough))}`);
    assert.equal(fr.status, 200);
    assert.equal(await fr.text(), "# Walkthrough\n\nAll checks passed.\n");

    for (const blocked of [sysTranscript, topMd, settingsJson]) {
      assert.equal((await raw(`/api/file/stat?path=${q(alias(blocked))}`)).status, 403, `别名 stat 必须拦截 ${blocked}`);
      assert.equal((await raw(`/api/file?path=${q(alias(blocked))}`)).status, 403, `别名 file 必须拦截 ${blocked}`);
    }
  });
});

test("3. 严格 403 拦截：隐藏目录、顶级文件、凭据文件、目录探测/列目录与软链逃逸", async () => {
  const blockedFiles = [
    sysTranscript,
    hiddenMd,
    fileAsUploaded,
    topUploadedImg,
    topMd,
    settingsJson,
    gatewayToken,
    secretProvider,
    sshKey,
    symToToken,
    path.join(symToOutsideDir, "leak.md"),
    path.join(convDir, "..", "..", "settings.json"),
  ];

  for (const p of blockedFiles) {
    try { assert.equal(isBrainArtifact(fs.realpathSync(p)), false, `isBrainArtifact 不得放行 ${p}`); } catch {}
    const sr = await raw(`/api/file/stat?path=${q(p)}`);
    assert.equal(sr.status, 403, `stat 必须返回 403: ${p}`);
    const fr = await raw(`/api/file?path=${q(p)}`);
    assert.equal(fr.status, 403, `file 必须返回 403: ${p}`);
    const body = await fr.text();
    assert.equal(body.includes("TOP_SECRET"), false);
    assert.equal(body.includes("OUTSIDE_LEAK"), false);
    assert.equal(body.includes("INTERNAL_TRANSCRIPT"), false);
  }

  // 目录 stat 与 /api/files 列目录在 brain/ 下全部 403
  for (const d of [brainRoot, convDir, scratchDir, uploadedDir]) {
    assert.equal((await raw(`/api/file/stat?path=${q(d)}`)).status, 403, `目录 stat 必须 403: ${d}`);
    assert.equal((await raw(`/api/files?path=${q(d)}`)).status, 403, `/api/files 必须 403: ${d}`);
  }
});

test("4. brain 目录本身是软链时：isBrainArtifact 与 /api/file* 一律 403", async () => {
  const realBrainSaved = path.join(agyRoot, "brain-real-backup");
  const symTarget = path.join(agyRoot, "brain-sym-target");
  const symConv = path.join(symTarget, "conv-sym");
  fs.mkdirSync(symConv, { recursive: true });
  const targetFile = path.join(symConv, "walkthrough.md");
  fs.writeFileSync(targetFile, "SYMLINK_BRAIN_SECRET\n");

  fs.renameSync(brainRoot, realBrainSaved);
  try {
    fs.symlinkSync(symTarget, brainRoot);
    const viaSym = path.join(brainRoot, "conv-sym", "walkthrough.md");
    assert.equal(isBrainArtifact(fs.realpathSync(viaSym)), false);
    assert.equal((await raw(`/api/file/stat?path=${q(viaSym)}`)).status, 403);
    const fr = await raw(`/api/file?path=${q(viaSym)}`);
    assert.equal(fr.status, 403);
    assert.equal((await fr.text()).includes("SYMLINK_BRAIN_SECRET"), false);
  } finally {
    fs.rmSync(brainRoot, { recursive: true, force: true });
    fs.renameSync(realBrainSaved, brainRoot);
    fs.rmSync(symTarget, { recursive: true, force: true });
  }
});

test("5. 硬链（st.nlink > 1）拦截：拒绝通过硬链读取私有文件", async (t) => {
  const hardSecret = path.join(CFG.home, "hard-secret.txt");
  const hardLink = path.join(convDir, "hard.md");
  fs.writeFileSync(hardSecret, "HARDLINK_SECRET\n");
  let linked = false;
  try {
    fs.linkSync(hardSecret, hardLink);
    linked = true;
  } catch (e) {
    if (!/EPERM|EACCES|EXDEV|ENOTSUP/.test(String(e.code || ""))) throw e;
  }

  try {
    if (linked) {
      const r = safeFilePath(hardLink, { allowBrainRead: true });
      assert.equal(r.status, 403);
      assert.equal(r.error, "forbidden");
      assert.equal((await raw(`/api/file/stat?path=${q(hardLink)}`)).status, 403);
      const fr = await raw(`/api/file?path=${q(hardLink)}`);
      assert.equal(fr.status, 403);
      assert.equal((await fr.text()).includes("HARDLINK_SECRET"), false);
    } else {
      // 文件系统禁止硬链时，模拟 statSync 返回 nlink > 1 验证防御分支
      const origStat = fs.statSync;
      const realWalkthrough = fs.realpathSync(walkthrough);
      const mStat = t.mock.method(fs, "statSync", (p, ...a) => {
        const s = origStat(p, ...a);
        if (String(p) === realWalkthrough) return Object.assign(Object.create(Object.getPrototypeOf(s)), s, { nlink: 2 });
        return s;
      });
      try {
        const r = safeFilePath(walkthrough, { allowBrainRead: true });
        assert.equal(r.status, 403);
        assert.equal(r.error, "forbidden");
        assert.equal((await raw(`/api/file/stat?path=${q(walkthrough)}`)).status, 403);
        assert.equal((await raw(`/api/file?path=${q(walkthrough)}`)).status, 403);
      } finally {
        mStat.mock.restore();
      }
    }

    // fstatSync TOCTOU 复核：statSync 时 nlink=1，open 后 fstatSync 变成 nlink=2 → 403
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
      const fr = await raw(`/api/file?path=${q(walkthrough)}`);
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

test("6. 零写/预览/项目放宽：pathBlocked/safeFilePath(默认)/save/new/mkdir/rename/delete/preview/projects 一律 403", async () => {
  const realWalk = fs.realpathSync(walkthrough);
  assert.equal(pathBlocked(realWalk), true);
  assert.equal(zoneOf(realWalk), "private");
  assert.equal(isPrivate(realWalk), true);

  // safeFilePath 默认不带 allowBrainRead 时必须 403
  const def = safeFilePath(walkthrough);
  assert.equal(def.status, 403);
  assert.equal(def.error, "forbidden");

  // safeWritePath 必须 403
  assert.equal(safeWritePath(walkthrough).status, 403);
  assert.equal(safeWritePath(path.join(convDir, "fresh.md")).status, 403);

  const origBody = fs.readFileSync(walkthrough, "utf8");
  const mtime = fs.statSync(walkthrough).mtimeMs;

  // POST /api/file/save → 403 且不改内容
  const saveRes = await raw(`/api/file/save?path=${q(walkthrough)}&mtime=${mtime}&force=1`, {
    method: "POST",
    body: "TAMPERED",
  });
  assert.equal(saveRes.status, 403);
  assert.equal(fs.readFileSync(walkthrough, "utf8"), origBody);

  // POST /api/file/new → 403 且不建文件
  const freshFile = path.join(convDir, "fresh-new.md");
  const newRes = await raw(`/api/file/new?path=${q(freshFile)}`, { method: "POST" });
  assert.equal(newRes.status, 403);
  assert.equal(fs.existsSync(freshFile), false);

  // POST /api/file/mkdir → 403 且不建目录
  const freshDir = path.join(convDir, "fresh-dir");
  const mkdirRes = await raw(`/api/file/mkdir?path=${q(freshDir)}`, { method: "POST" });
  assert.equal(mkdirRes.status, 403);
  assert.equal(fs.existsSync(freshDir), false);

  // POST /api/file/rename → 403 且原文件还在
  const renRes = await raw(`/api/file/rename?from=${q(walkthrough)}&name=renamed.md`, { method: "POST" });
  assert.equal(renRes.status, 403);
  assert.equal(fs.existsSync(walkthrough), true);
  assert.equal(fs.existsSync(path.join(convDir, "renamed.md")), false);

  // POST /api/file/delete → 403 且原文件还在
  const delRes = await raw(`/api/file/delete?path=${q(walkthrough)}`, { method: "POST" });
  assert.equal(delRes.status, 403);
  assert.equal(fs.existsSync(walkthrough), true);

  // POST /api/preview → 403
  const pvRes = await raw("/api/preview", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ path: brainHtml }),
  });
  assert.equal(pvRes.status, 403);

  // POST /api/projects → 403
  for (const dir of [convDir, brainRoot]) {
    const pjRes = await raw("/api/projects", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ name: "brain-proj", mode: "dir", path: dir }),
    });
    assert.equal(pjRes.status, 403, `POST /api/projects 对 ${dir} 必须返回 403`);
  }
});
