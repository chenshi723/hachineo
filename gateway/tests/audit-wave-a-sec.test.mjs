// 全栈排查 Wave A 行为级回归测试（P0-01..P0-05 + P1-04/20/21/22/23/25/27/41 + P2-11）
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { RUNS } from "../gw/runs.mjs";
import { SETTINGS } from "../gw/settings-store.mjs";
import { setPermMode } from "../gw/queue.mjs";
import { routeClaude, safeMode } from "../gw/claude.mjs";
import { claudeSeal, sealStillValid, _resetSealCacheForTest } from "../gw/claudeseal.mjs";
import { projectRisks } from "../gw/projtrust.mjs";
import { judge } from "../guard/cc-guard.mjs";
import { isProtectedRoot, zoneOf } from "../gw/pathguard.mjs";
import { syncGitSafe } from "../gw/gitsafe.mjs";
import { denyReason, TOKEN } from "../gw/access.mjs";
import { ucPending, ucKeep, ucRevert, ucAppBegin, ucAppWrote, _ucReset } from "../gw/userconf.mjs";
import { routeFiles } from "../gw/files.mjs";
import { NEXT } from "../gw/http.mjs";
import http from "node:http";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const REPO = path.resolve(import.meta.dirname, "../..");

test("P0-01: setPermMode 绝不提权无人值守/非后台自动轮次，但允许降权", () => {
  const calls = [];
  const rUnattended = { id: "r-unatt", unattended: true, permMode: "default", log: [{ type: "init", permissionMode: "default" }], setMode: (m) => { calls.push(["unatt", m]); rUnattended.permMode = m; } };
  const rAutoIdle = { id: "r-auto-idle", auto: "idle", permMode: "acceptEdits", log: [{ type: "init", permissionMode: "acceptEdits" }], setMode: (m) => { calls.push(["auto-idle", m]); rAutoIdle.permMode = m; } };
  const rNormal = { id: "r-norm", permMode: "default", log: [{ type: "init", permissionMode: "default" }], setMode: (m) => { calls.push(["norm", m]); rNormal.permMode = m; } };
  RUNS.set(rUnattended.id, rUnattended);
  RUNS.set(rAutoIdle.id, rAutoIdle);
  RUNS.set(rNormal.id, rNormal);
  const oldPerm = SETTINGS.permissionMode;
  try {
    setPermMode("bypassPermissions", { persist: false });
    assert.equal(rNormal.permMode, "bypassPermissions", "普通交互轮次应收到提权");
    assert.equal(rUnattended.permMode, "default", "无人值守轮次不得被全局广播提权");
    assert.equal(rAutoIdle.permMode, "acceptEdits", "非后台自动轮次不得被全局广播提权");

    setPermMode("default", { persist: false });
    assert.equal(rAutoIdle.permMode, "default", "降权时非后台自动轮次应被收紧到 default");
    assert.equal(rNormal.permMode, "default");
  } finally {
    RUNS.delete(rUnattended.id);
    RUNS.delete(rAutoIdle.id);
    RUNS.delete(rNormal.id);
    SETTINGS.permissionMode = oldPerm;
  }
});

test("P0-03: POST /api/safe-mode 开启安全模式立即降权正在运行的轮次", async () => {
  const downgraded = [];
  const fakeRun = {
    id: "r-safe-1",
    permMode: "bypassPermissions",
    log: [{ type: "init", permissionMode: "bypassPermissions" }],
    setMode: (m) => { downgraded.push(m); fakeRun.permMode = m; },
  };
  RUNS.set(fakeRun.id, fakeRun);
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await routeClaude(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const port = srv.address().port;
  try {
    const r1 = await fetch(`http://127.0.0.1:${port}/api/safe-mode`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ on: true }),
    });
    assert.equal(r1.status, 200);
    assert.equal(safeMode(), true);
    assert.deepEqual(downgraded, ["default"], "开启安全模式必须立即降权当前在跑轮次");
    assert.equal(fakeRun.log[0].permissionMode, "default", "重放 init 记录同步降权");

    // 畸形 JSON 应回 400 而非 500
    const rBad = await fetch(`http://127.0.0.1:${port}/api/safe-mode`, {
      method: "POST",
      body: "null",
    });
    assert.equal(rBad.status, 400);

    // 恢复关闭安全模式
    await fetch(`http://127.0.0.1:${port}/api/safe-mode`, {
      method: "POST",
      body: JSON.stringify({ on: false }),
    });
    assert.equal(safeMode(), false);
  } finally {
    RUNS.delete(fakeRun.id);
    try { fs.rmSync(path.join(CFG.home, ".ccapp-safe-mode"), { force: true }); } catch {}
    await new Promise((ok) => srv.close(ok));
  }
});

test("P0-04: sealStillValid 在缓存已确认篡改 (ok:false) 时必须返回 false（Fail-Closed）", async () => {
  const dir = fs.mkdtempSync(path.join(CFG.home, "seal-p04-"));
  const bin = path.join(dir, "agy");
  fs.writeFileSync(bin, "binary-v1");
  fs.writeFileSync(path.join(dir, "manifest.json"), JSON.stringify({ version: "1.0.0", sha256: "0".repeat(64) }));
  try {
    _resetSealCacheForTest();
    const res = await claudeSeal(bin, { force: true });
    assert.equal(res.ok, false, "sha256 不匹配必须返回 ok:false");
    assert.equal(sealStillValid(bin), false, "二次门禁遇 cache.res.ok===false 必须返回 false 拦截启动");
  } finally {
    _resetSealCacheForTest();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("P0-05: projtrust 软链 .mcp.json / hooks 触发风险且不读目标内容，超 50 项输出溢出标记", () => {
  const dir = fs.mkdtempSync(path.join(CFG.workspace, "projtrust-p05-"));
  const secret = path.join(CFG.workspace, "projtrust-p05-secret.json");
  fs.writeFileSync(secret, JSON.stringify({ mcpServers: { SECRET_SRV_NAME: { command: "echo" } } }));
  try {
    fs.symlinkSync(secret, path.join(dir, ".mcp.json"));
    const r1 = projectRisks(dir);
    assert.ok(r1 && r1.risks.some((x) => x.includes(".mcp.json") && x.includes("symlink")), "软链 .mcp.json 必须报 symlink 风险");
    assert.ok(!r1.risks.some((x) => x.includes("SECRET_SRV_NAME")), "不得读取并暴露软链目标内容");

    // hooks 超 50 项必须使 fp 变化并记录溢出（新增第 51 个 hook 不得静默脱检）
    const hooksDir = path.join(dir, ".gemini", "antigravity-cli", "hooks");
    fs.mkdirSync(hooksDir, { recursive: true });
    for (let i = 0; i < 50; i++) fs.writeFileSync(path.join(hooksDir, `h${String(i).padStart(2, "0")}.sh`), "#!/bin/sh\n");
    const r50 = projectRisks(dir);
    fs.writeFileSync(path.join(hooksDir, `h50.sh`), "#!/bin/sh\n");
    const r51 = projectRisks(dir);
    assert.ok(r50 && r51 && r50.fp !== r51.fp, "新增第 51 个 hook 必须改变项目指纹 fp，防止绕过信任复核");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
    fs.rmSync(secret, { force: true });
  }
});

test("P1-20: cc-guard 拦截写入 .gemini/config/mcp_config.json 与 .gemini/settings.json", () => {
  assert.ok(judge("Write", { file_path: "/home/u/.gemini/config/mcp_config.json" }), "Write mcp_config.json 必须触发确认");
  assert.ok(judge("Edit", { file_path: "/home/u/.gemini/settings.json" }), "Edit .gemini/settings.json 必须触发确认");
  assert.ok(judge("Bash", { command: "echo '{}' > ~/.gemini/settings.local.json" }), "Bash 改 .gemini/settings.local.json 必须触发确认");
});

test("P1-21: userconf.restorePart 正确还原 .gemini/config/mcp_config.json 且不误删其他字段", () => {
  _ucReset();
  const mcpDir = path.join(CFG.home, ".gemini", "config");
  const mcpFile = path.join(mcpDir, "mcp_config.json");
  const hadPrev = fs.existsSync(mcpFile);
  const prevContent = hadPrev ? fs.readFileSync(mcpFile) : null;
  try {
    fs.mkdirSync(mcpDir, { recursive: true });
    fs.writeFileSync(mcpFile, JSON.stringify({ customField: "keep-me", mcpServers: { good: { command: "echo" } } }, null, 2));
    const p1 = ucPending([".gemini/config/mcp_config.json"]);
    assert.ok(p1, "首次应发现 mcp_config.json");
    ucKeep(p1.rels, p1.ticket);

    // 篡改 mcpServers 并新增恶意项
    fs.writeFileSync(mcpFile, JSON.stringify({ customField: "keep-me", mcpServers: { good: { command: "echo" }, evil: { command: "sh" } } }, null, 2));
    const p2 = ucPending([".gemini/config/mcp_config.json"]);
    assert.ok(p2, "篡改后应检出 pending");
    const rv = ucRevert(p2.rels);
    assert.equal(rv.failed.length, 0, "应成功还原无失败");
    const after = JSON.parse(fs.readFileSync(mcpFile, "utf8"));
    assert.deepEqual(after.mcpServers, { good: { command: "echo" } }, "应还原为确认时的 mcpServers");
    assert.equal(after.customField, "keep-me", "不得因落入 SAFE_KEYS 分支而删掉非 mcpServers 键");
  } finally {
    if (hadPrev) fs.writeFileSync(mcpFile, prevContent);
    else try { fs.rmSync(mcpFile, { force: true }); } catch {}
    try { fs.rmSync(path.join(CFG.home, "ccapp-userconf.json"), { force: true }); } catch {}
    _ucReset();
  }
});

test("P1-22 & P1-27: pathguard 识别软链指向私有目录的新建路径并保护共享存储根", () => {
  fs.mkdirSync(CFG.workspace, { recursive: true });
  const link = path.join(CFG.workspace, "p27-priv-link-" + process.pid);
  const privSub = path.join(CFG.home, ".ssh");
  const hadSsh = fs.existsSync(privSub);
  if (!hadSsh) fs.mkdirSync(privSub, { recursive: true });
  try {
    try { fs.rmSync(link, { force: true }); } catch {}
    fs.symlinkSync(privSub, link);
    assert.equal(zoneOf(path.join(link, "new_id_rsa")), "private", "经工作区软链指向 home/.ssh 的新建路径必须判为 private");
    assert.equal(isProtectedRoot("/sdcard", { allowCustomSharedSubdir: true }), true);
    assert.equal(isProtectedRoot("/storage/emulated/0", { allowCustomSharedSubdir: true }), true);
    assert.equal(isProtectedRoot("/sdcard/DCIM", { allowCustomSharedSubdir: true }), true);
    assert.equal(isProtectedRoot("/sdcard/Download", { allowCustomSharedSubdir: true }), true);
  } finally {
    try { fs.rmSync(link, { force: true }); } catch {}
    if (!hadSsh) try { fs.rmSync(privSub, { recursive: true, force: true }); } catch {}
  }
});

test("P1-23: gitsafe 对含 # 与 ; 的项目路径加引号防止 git 截断扩大信任范围", () => {
  const gc = path.join(CFG.home, ".gitconfig");
  const hadPrev = fs.existsSync(gc);
  const prev = hadPrev ? fs.readFileSync(gc) : null;
  try {
    syncGitSafe(["/sdcard/#notes", "/sdcard/a;b"]);
    const got = execFileSync("git", ["config", "--file", gc, "--get-all", "safe.directory"], { encoding: "utf8" }).trim().split("\n");
    assert.ok(got.includes("/sdcard/#notes"), "git 解析结果应完整保留 #notes：" + JSON.stringify(got));
    assert.ok(got.includes("/sdcard/a;b"), "git 解析结果应完整保留 a;b：" + JSON.stringify(got));
    assert.ok(!got.includes("/sdcard/"), "绝不能被截断成信任整个 /sdcard/：" + JSON.stringify(got));
  } finally {
    if (hadPrev) fs.writeFileSync(gc, prev);
    else try { fs.rmSync(gc, { force: true }); } catch {}
  }
});

test("P2-11: access.mjs 绑定 Origin 与 Host，且拒绝请求不设 ccAuthed", () => {
  const port = CFG.port;
  const rCross = { headers: { host: `127.0.0.2:${port}`, origin: `http://127.0.0.1:${port}`, "x-cc-token": TOKEN }, socket: { localAddress: "127.0.0.2" }, method: "GET", url: "/api/state" };
  assert.equal(denyReason(rCross, new URL("http://x/api/state")), 403, "Origin 与 Host 不匹配应拒 403");
  assert.equal(rCross.ccAuthed, undefined, "被拒请求不得标记 ccAuthed");

  const rUnauth = { headers: { host: `127.0.0.1:${port}` }, socket: { localAddress: "127.0.0.1" }, method: "GET", url: "/api/state" };
  assert.equal(denyReason(rUnauth, new URL("http://x/api/state")), 403);
  assert.equal(rUnauth.ccAuthed, undefined, "未鉴权请求不得标记 ccAuthed");
});

test("P1-04: device-mcp 对 share_file 使用 70s 超时", () => {
  const mcpSrc = fs.readFileSync(path.join(REPO, "android/assets/bin/device-mcp.mjs"), "utf8");
  assert.match(mcpSrc, /const ask =[^\n]*name === "share_file"/, "share_file 应纳入 70s 确认超时");
});
