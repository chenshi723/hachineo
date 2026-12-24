import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import { CFG, log, tz } from "./config.mjs";
import { claudeBlocked, killTree } from "./claude.mjs";
import { toFront } from "./devside.mjs";
import {
  SYS_SH,
  isVerificationRequiredText,
  loginBrowserEnv,
  pickAuthUrl,
  pickVerifyUrl,
} from "./login-parse.mjs";

const LOGIN_OUT_CAP = 256 << 10;

function safeKillChild(child, reason) {
  try {
    killTree(child);
  } catch (err) {
    if (err?.code !== "ESRCH") log(`登录：${reason}失败（${err?.code || err?.message}）`);
  }
}

function readUrlFile(urlFile) {
  try {
    return fs.readFileSync(urlFile, "utf8").trim();
  } catch (err) {
    if (err?.code !== "ENOENT") log(`登录：读取授权地址文件失败（${err?.code || err?.message}）`);
    return "";
  }
}

/**
 * Google Antigravity OAuth 登录子进程控制器（`agy acp --login`）：
 * 负责拉起子进程、拦截授权地址、安全转递 stdin 授权码、超时/取消清理及前台拉回。
 */
export function createLoginSessionController({ agyBin, authEnv, onLoginMethod, onVerificationRequired }) {
  let LOGIN = null;
  const LOGIN_DIR = path.join(CFG.home, ".cache", "hachineo-login");

  async function start(method = "personal") {
    const blocked = await claudeBlocked();
    if (blocked) return { ok: false, message: blocked };
    const bin = agyBin();
    if (!fs.existsSync(bin)) {
      return { ok: false, message: tz("Antigravity CLI (agy) 未安装。请先到 设置 → 更新 安装。") };
    }
    if (LOGIN && LOGIN.child.exitCode === null) safeKillChild(LOGIN.child, "结束旧登录进程");
    fs.mkdirSync(LOGIN_DIR, { recursive: true });
    const urlFile = path.join(LOGIN_DIR, "url");
    const browser = path.join(LOGIN_DIR, "browser.sh");
    try {
      fs.unlinkSync(urlFile);
    } catch (err) {
      if (err?.code !== "ENOENT") log(`登录：清理旧授权地址文件失败（${err?.code || err?.message}）`);
    }
    fs.writeFileSync(browser, `#!${SYS_SH}\nprintf "%s\\n" "$1" > "${urlFile}"\n`, { mode: 0o700 });

    const enterprise = method === "enterprise" || method === "console" || method === "business";
    const normMethod = enterprise ? "enterprise" : "personal";
    onLoginMethod(normMethod);
    const env = loginBrowserEnv(authEnv(enterprise), LOGIN_DIR, browser);
    // stdin 必须是 pipe：acp --login 打印授权地址后等在 stdin 上读授权码，
    // 以前设成 ignore，授权码无处可喂，登录永远完不成（登录态带不回来的根因）
    const child = spawn(bin, ["acp", "--login"], { cwd: CFG.home, env, stdio: ["pipe", "pipe", "pipe"], detached: true });
    const L = LOGIN = { child, out: "", startedAt: Date.now(), done: false, ok: false, method, urlFile, codeSent: false };

    const expire = setTimeout(() => {
      if (L.done) return;
      L.done = true; L.ok = false; L.out += "\n" + tz("登录超时（15 分钟）");
      safeKillChild(child, "超时结束登录进程");
      log("登录：超时");
    }, 15 * 60e3);
    expire.unref?.();

    const onData = (d) => {
      const s = String(d);
      if (L.out.length + s.length > LOGIN_OUT_CAP) L.out = (L.out + s).slice(-LOGIN_OUT_CAP);
      else L.out += s;
    };
    child.stdout.setEncoding("utf8"); child.stderr.setEncoding("utf8");
    child.stdout.on("data", onData); child.stderr.on("data", onData);
    // stdin 写失败（agy 已关读端）是异步错误：socket 上的 'error' 事件无人监听时，
    // 会以未捕获异常直接打死网关进程（A1）。这里只记下来、不改状态；
    // 真正的失败由 /api/login/code 里 write 回调确认后处理。
    child.stdin.on("error", (e) => {
      L.stdinError = e;
      log("登录：agy stdin 出错（" + (e.code || e.message) + "）");
    });

    let exitTimer = null;
    const finishLogin = (code) => {
      clearTimeout(expire);
      if (exitTimer) { clearTimeout(exitTimer); exitTimer = null; }
      if (L.done) return;
      L.done = true;
      L.verificationRequired = isVerificationRequiredText(L.out);
      L.verifyUrl = L.verificationRequired ? (pickVerifyUrl(L.out) || null) : null;
      L.ok = code === 0 && !L.verificationRequired;
      log("登录：" + (L.verificationRequired ? "需要额外账号验证（Verification Required）" : L.ok ? "结束（退出码 0）" : "结束（退出码 " + code + "）"));
      if (L.verificationRequired) onVerificationRequired(L.out);
      // 不在这里断言登录成功：是否真登上，以下一次 /api/login/status 的探测为准
      // （close 后 need=true 会强制重探）。退出码 0 只说明 agy 自己干净收尾。
      if (L.ok) {
        toFront("登录完成").then(
          (r) => log("登录：回到前台 → " + (r.via || r.message || "?")),
          (err) => log("登录：回到前台失败 → " + (err?.message || err)),
        );
      }
    };
    child.on("error", (e) => {
      clearTimeout(expire);
      if (exitTimer) { clearTimeout(exitTimer); exitTimer = null; }
      if (L.done) return;
      L.done = true; L.ok = false; L.out += "\n" + (e.code || e.message);
      log("登录：agy 没起来（" + (e.code || e.message) + "）");
    });
    child.on("exit", (code) => {
      if (L.done || exitTimer) return;
      exitTimer = setTimeout(() => {
        try { child.stdout?.destroy(); child.stderr?.destroy(); } catch (err) { log(`登录：关闭输出流失败（${err?.code || err?.message}）`); }
        safeKillChild(child, "退出宽限期结束进程");
        finishLogin(code);
      }, 2000);
      exitTimer.unref?.();
    });
    child.on("close", (code) => finishLogin(code));
    log("登录：已启动 agy acp --login（Google OAuth，" + method + "）");

    return new Promise((resolve) => {
      const tick = setInterval(() => {
        const auto = readUrlFile(urlFile);
        const manual = pickAuthUrl(L.out);
        if ((auto || manual) || L.done || Date.now() - L.startedAt > 20000) {
          clearInterval(tick);
          // 企业登录没有单独的 agy 参数（官方文档：`agy acp --login` 只有一个布尔 --login，
          // 企业选择在 ACP authenticate 的 methodId oauth-business 里，run.mjs 已按厂商传）；
          // 但至少把 method 带回给界面，并提示在浏览器里用公司账号完成登录（A12）。
          const entHint = enterprise ? { hint: tz("企业登录：请在浏览器里用公司 Google 账号完成登录") } : {};
          if (auto || manual) return resolve({ ok: true, url: auto || manual, manualUrl: manual, auto: !!auto, waitingCode: true, method: normMethod, ...entHint });
          if (!L.done) return resolve({ ok: true, pending: true, url: null, message: tz("登录还在进行，拿到授权地址后会打开"), method: normMethod, ...entHint });
          if (L.verificationRequired) return resolve({ ok: false, verificationRequired: true, verifyUrl: L.verifyUrl, message: tz("需要完成 Google 账号额外安全验证（Verification Required），验证完成前无法调用模型"), output: L.out.slice(-1500), method: normMethod });
          if (L.ok) return resolve({ ok: true, url: null, alreadyLoggedIn: true, method: normMethod });
          resolve({ ok: false, message: tz("没拿到登录地址"), output: L.out.slice(-1500), method: normMethod });
        }
      }, 200);
    });
  }

  async function submitCode(rawCode) {
    const code = String(rawCode || "").trim();
    const L = LOGIN;
    if (!L || L.done || !L.child.stdin || L.child.stdin.destroyed) {
      return { ok: false, message: tz("登录进程已经结束，请重新发起登录。") };
    }
    if (!code) return { ok: false, message: tz("授权码是空的。") };
    // 写 stdin 是异步操作：等 write 回调确认真的送达再报 ok。EPIPE 等失败要当场
    // 返回 ok:false、把 codeSent 复位并结束这轮登录（A1：以前无回调、无监听，EPIPE
    // 以未捕获异常打死网关，界面却还显示“已提交”）。
    const sent = await new Promise((resolve) => {
      L.child.stdin.write(code + "\n", (err) => resolve(!err));
    });
    if (!sent) {
      L.codeSent = false;
      if (!L.done) {
        L.done = true; L.ok = false;
        L.out += "\n" + tz("授权码没能写进 agy（stdin 已关闭），请重新发起登录。");
        safeKillChild(L.child, "授权码写失败后结束进程");
      }
      log("登录：授权码写不进 agy stdin，请重新发起登录");
      return { ok: false, message: tz("授权码没能写进 agy（登录进程的 stdin 已关闭），请重新发起登录。") };
    }
    L.codeSent = true;
    log("登录：收到授权码，已转交 agy");
    return { ok: true };
  }

  function cancel() {
    if (LOGIN && !LOGIN.done) safeKillChild(LOGIN.child, "取消登录结束进程");
    clearVerification();
  }

  function clearVerification() {
    if (LOGIN) { LOGIN.verificationRequired = false; LOGIN.verifyUrl = null; }
  }

  function consumeDoneReport() {
    const need = !!(LOGIN && LOGIN.done && !LOGIN.reported);
    if (LOGIN && LOGIN.done) LOGIN.reported = true;
    return need;
  }

  function readStatusFields() {
    let url = "";
    if (LOGIN && !LOGIN.done) {
      url = readUrlFile(LOGIN.urlFile) || pickAuthUrl(LOGIN.out);
    }
    return {
      pending: !!(LOGIN && !LOGIN.done),
      waitingCode: !!(LOGIN && !LOGIN.done && !LOGIN.codeSent && LOGIN.child.stdin && !LOGIN.child.stdin.destroyed),
      codeSent: !!(LOGIN && LOGIN.codeSent),
      url: url || null,
      last: LOGIN && LOGIN.done ? { ok: LOGIN.ok, verificationRequired: !!LOGIN.verificationRequired, verifyUrl: LOGIN.verifyUrl || null, output: LOGIN.ok ? "" : LOGIN.out.slice(-800) } : null,
    };
  }

  return {
    start,
    submitCode,
    cancel,
    clearVerification,
    consumeDoneReport,
    readStatusFields,
    isVerificationRequired: () => !!LOGIN?.verificationRequired,
    verifyUrl: () => LOGIN?.verifyUrl || null,
    output: () => LOGIN?.out || "",
  };
}
