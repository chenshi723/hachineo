import "../gw/config.mjs";
import test, { after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { CFG, PREFIX } from "../gw/config.mjs";
import { compFsExclusive, ghLoginEnv, parseGhDeviceOutput, routeComponents } from "../gw/components.mjs";
import { handleGh } from "../gw/gh-auth.mjs";

test("parseGhDeviceOutput: 兼容剪贴板复制失败与复制成功两种 gh 设备码输出", () => {
  const failOut = [
    "! Failed to copy one-time code to clipboard",
    "! First copy your one-time code: A1B2-C3D4",
    "Open this URL to continue in your web browser: https://github.com/login/device",
  ].join("\n");
  assert.deepEqual(parseGhDeviceOutput(failOut), {
    code: "A1B2-C3D4",
    url: "https://github.com/login/device",
  });

  // 接入 app/pre/termux-clipboard-set 或桌面 pbcopy/xclip 后，gh 复制成功会输出括号格式
  const okOut = [
    "✓ One-time code (9F8E-7D6C) copied to clipboard",
    "Open this URL to continue in your web browser: https://github.com/login/device",
  ].join("\n");
  assert.deepEqual(parseGhDeviceOutput(okOut), {
    code: "9F8E-7D6C",
    url: "https://github.com/login/device",
  });

  // 带 ANSI 颜色转义序列时仍能提取
  const ansiOut = "\x1b[32m✓\x1b[0m One-time code (\x1b[1mDEAD-BEEF\x1b[0m) copied to clipboard\nhttps://github.com/login/device\n";
  assert.deepEqual(parseGhDeviceOutput(ansiOut), {
    code: "DEAD-BEEF",
    url: "https://github.com/login/device",
  });
});

test("ghLoginEnv: 剥离 PATH 中的 app/pre 避免 gh auth login 弹窗写剪贴板", () => {
  const env = ghLoginEnv({
    CCAPP_RUNTIME: "/data/user/0/ha.chi.neo/files",
    CCAPP_BIN: "/data/user/0/ha.chi.neo/files/app/bin",
    PATH: "/data/user/0/ha.chi.neo/files/app/pre:/data/user/0/ha.chi.neo/files/usr/bin:/data/user/0/ha.chi.neo/files/app/bin:/system/bin",
  });
  assert.equal(env.NO_COLOR, "1");
  assert.equal(
    env.PATH,
    "/data/user/0/ha.chi.neo/files/usr/bin:/data/user/0/ha.chi.neo/files/app/bin:/system/bin",
  );
});

// ── 路由分派、并发去重、取消、切换与无安装锁争用回归测试（R-68） ──
const tmpDir = fs.mkdtempSync(path.join(CFG.workspace, "gh-auth-test-"));
const ghBinPath = PREFIX ? path.join(PREFIX, "bin", "gh") : "";
const savedGhBin = ghBinPath && fs.existsSync(ghBinPath) ? fs.readFileSync(ghBinPath) : null;
const loginCountFile = path.join(tmpDir, "login.count");
const cmdLogFile = path.join(tmpDir, "cmd.log");
const loginReleaseFile = path.join(tmpDir, "login.release");
const shBin = fs.existsSync("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";

function writeFakeGh() {
  fs.mkdirSync(path.dirname(ghBinPath), { recursive: true });
  fs.writeFileSync(
    ghBinPath,
    `#!${shBin}\n` +
      `printf '%s\\n' "$*" >> '${cmdLogFile}'\n` +
      `case "$1 $2" in\n` +
      `  "auth status")\n` +
      `    printf '{"hosts":{"github.com":[{"login":"alice","active":true,"state":"success"},{"login":"bob","active":false,"state":"error"}]}}\\n'\n` +
      `    exit 0\n` +
      `    ;;\n` +
      `  "auth login")\n` +
      `    printf '1\\n' >> '${loginCountFile}'\n` +
      `    printf '! First copy your one-time code: ABCD-5678\\nOpen this URL to continue in your web browser: https://github.com/login/device\\n' >&2\n` +
      `    i=0\n` +
      `    while [ ! -f '${loginReleaseFile}' ] && [ $i -lt 250 ]; do sleep 0.02; i=$((i+1)); done\n` +
      `    exit 0\n` +
      `    ;;\n` +
      `  "auth setup-git")\n` +
      `    exit 0\n` +
      `    ;;\n` +
      `  "auth switch"|"auth logout")\n` +
      `    for a in "$@"; do\n` +
      `      if [ "$a" = "failuser" ]; then printf 'account not found\\n' >&2; exit 1; fi\n` +
      `    done\n` +
      `    exit 0\n` +
      `    ;;\n` +
      `esac\n` +
      `exit 0\n`,
    { mode: 0o700 },
  );
}

async function callGh(method, pathname, body = null) {
  const req = Readable.from(body == null ? [] : [Buffer.from(JSON.stringify(body))]);
  req.method = method;
  req.headers = {};
  const res = {
    code: 0,
    body: null,
    writeHead(c) { this.code = c; },
    end(b) { this.body = b ? JSON.parse(String(b)) : null; },
  };
  await routeComponents(req, res, new URL("http://x" + pathname), pathname);
  return res;
}

after(async () => {
  try { await callGh("POST", "/api/gh/cancel", {}); } catch { /* 清理阶段忽略 */ }
  if (ghBinPath) {
    if (savedGhBin != null) fs.writeFileSync(ghBinPath, savedGhBin, { mode: 0o700 });
    else fs.rmSync(ghBinPath, { force: true });
  }
  fs.rmSync(tmpDir, { recursive: true, force: true });
});

test("handleGh 独立于安装锁：支持未安装态、并发登录去重、取消、切换与原返回体", async () => {
  assert.equal(typeof handleGh, "function");
  assert.ok(ghBinPath, "测试环境应提供隔离 PREFIX");

  // 1) 未装 gh 时的原返回体
  fs.rmSync(ghBinPath, { force: true });
  const absentAuth = await callGh("GET", "/api/gh/auth");
  assert.equal(absentAuth.code, 200);
  assert.deepEqual(absentAuth.body, { installed: false });
  const absentLogin = await callGh("POST", "/api/gh/login", {});
  assert.equal(absentLogin.code, 200);
  assert.equal(absentLogin.body.ok, false);
  assert.match(absentLogin.body.message, /gh/);

  // 2) 安装假 gh 后，故意占住组件安装锁 compFsExclusive，验证 /api/gh/* 完全不争用安装锁
  writeFakeGh();
  let releaseInstallLock;
  const installLockGate = new Promise((res) => { releaseInstallLock = res; });
  const lockHolder = compFsExclusive(() => installLockGate);
  try {
    const auth0 = await callGh("GET", "/api/gh/auth");
    assert.equal(auth0.code, 200);
    assert.deepEqual(auth0.body, {
      installed: true,
      accounts: [
        { login: "alice", active: true, ok: true },
        { login: "bob", active: false, ok: false },
      ],
      job: null,
    });

    // 并发两次 /api/gh/login：只启动一个子进程，均返回 { ok: true }
    const [l1, l2] = await Promise.all([
      callGh("POST", "/api/gh/login", {}),
      callGh("POST", "/api/gh/login", {}),
    ]);
    assert.deepEqual(l1.body, { ok: true });
    assert.deepEqual(l2.body, { ok: true });

    // 等设备码被解析进 GH.job，验证状态结构与单子进程计数
    let waiting = null;
    for (let i = 0; i < 100; i++) {
      const st = await callGh("GET", "/api/gh/auth");
      if (st.body?.job?.state === "waiting") { waiting = st.body; break; }
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.ok(waiting, "应进入 waiting 状态并解析出设备码");
    assert.deepEqual(waiting.job, {
      state: "waiting",
      code: "ABCD-5678",
      url: "https://github.com/login/device",
      error: "",
      git: null,
    });
    const spawns = fs.readFileSync(loginCountFile, "utf8").trim().split("\n").filter(Boolean).length;
    assert.equal(spawns, 1, "并发 login 不得重复拉起多个 gh 进程");

    // 取消登录：立刻杀子进程并清空 GH.job
    const cancelRes = await callGh("POST", "/api/gh/cancel", {});
    assert.equal(cancelRes.code, 200);
    assert.deepEqual(cancelRes.body, { ok: true });
    const afterCancel = await callGh("GET", "/api/gh/auth");
    assert.equal(afterCancel.body.job, null, "取消后 job 应立即清空");

    // 账号切换 / 退出与参数/方法校验
    const badMethod = await callGh("GET", "/api/gh/login");
    assert.equal(badMethod.code, 405);
    assert.deepEqual(badMethod.body, { error: "method" });

    const badUser = await callGh("POST", "/api/gh/switch", { user: "-bad" });
    assert.equal(badUser.code, 400);
    assert.deepEqual(badUser.body, { ok: false, message: "bad user" });

    const notFound = await callGh("POST", "/api/gh/unknown", { user: "alice" });
    assert.equal(notFound.code, 404);
    assert.deepEqual(notFound.body, { error: "not found" });

    const swOk = await callGh("POST", "/api/gh/switch", { user: "alice" });
    assert.equal(swOk.code, 200);
    assert.deepEqual(swOk.body, { ok: true });

    const swFail = await callGh("POST", "/api/gh/switch", { user: "failuser" });
    assert.equal(swFail.code, 200);
    assert.deepEqual(swFail.body, { ok: false, message: "account not found" });

    const loOk = await callGh("POST", "/api/gh/logout", { user: "bob" });
    assert.equal(loOk.code, 200);
    assert.deepEqual(loOk.body, { ok: true });

    const cmds = fs.readFileSync(cmdLogFile, "utf8");
    assert.match(cmds, /auth switch -h github\.com -u alice/);
    assert.match(cmds, /auth logout -h github\.com -u bob/);

    // 正常完成登录并跑 setup-git -> state="done", git=true，随后 switch 自动清理已完成的 GH.job
    fs.writeFileSync(loginReleaseFile, "ok\n");
    const l3 = await callGh("POST", "/api/gh/login", {});
    assert.deepEqual(l3.body, { ok: true });
    let doneStatus = null;
    for (let i = 0; i < 100; i++) {
      const st = await callGh("GET", "/api/gh/auth");
      if (st.body?.job?.state === "done") { doneStatus = st.body; break; }
      await new Promise((r) => setTimeout(r, 20));
    }
    assert.ok(doneStatus, "放行后登录应完成并置 state=done");
    assert.equal(doneStatus.job.git, true);
    assert.deepEqual((await callGh("POST", "/api/gh/switch", { user: "alice" })).body, { ok: true });
    assert.equal((await callGh("GET", "/api/gh/auth")).body.job, null, "已完成的历史 job 应在切换账号时清空");
  } finally {
    releaseInstallLock();
    await lockHolder;
  }
});
