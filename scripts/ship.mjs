#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  ship.mjs —— App 发版一条命令：改版本号 → 更新日志 → 提交 → 打包 → 核包 →（点头后）推送 → Release → 对账 → 装机
//
//  用法:  node scripts/ship.mjs <版本> [--engine agy|codex] [--title "一句话"]  本地走到核包为止（改版本号、提交、打包），不碰网络
//         node scripts/ship.mjs <版本> [--engine agy|codex] --publish [--dry-run] 接着推送、建 Release、下载核哈希、发签名静态清单
//         node scripts/ship.mjs <版本> … --install                              最后用 priv 覆盖安装到本机（会关掉正在用的对应 App）
//         node scripts/ship.mjs <版本> --from <步骤>                            从某步重来（之前的步骤视为已完成）
//         node scripts/ship.mjs <版本> --check                                  只对账：清单、包、提交、Release 逐项核一遍，不改东西
//         node scripts/ship.mjs dev [--engine agy|codex] [--install]            只打包当前工作树（不改版本号、不提交），给装机自测用
//  步骤:  preflight → bump → changelog → commit → build → verify ┃ push → release → check → feed → site ┃ install
//  状态记在 ~/.work/ship/<版本>[-codex]/state.json：断了再跑同一条命令，从没做完的那步接着来。
//
//  发版前要写好 android/assets/whatsnew[-codex]/v<版本>.zh.md 和 .en.md（App 里弹的、Release 正文都是它）。
//  推送和发布对外可见，所以必须显式给 --publish；按约定要先得到用户点头。
//  钥匙、令牌都在构建机私有目录，脚本只把路径交给 build.sh / release.sh，不读出来、不打印。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { cmpVer } from "./version-order.mjs";
import { buildReleaseManifest, computeFileDigest, defaultOutApkRelPath, releaseTargetsFor } from "./release-manifest.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const HOME = process.env.HOME;
// 旧开发端（li.dsh.claudecli）的工具链目录在就用它；否则是 HachiNeo 终端：aapt2 在 PATH，钥匙在 ~/.bldtools（和 build.sh 一致）
const F = "/data/user/0/li.dsh.claudecli/files", P = `${F}/toolchain/dshtc/prefix`, OLD = fs.existsSync(P);
const BLD = process.env.BLDTOOLS || (OLD ? `${F}/bldtools` : path.join(HOME, ".bldtools"));
const MANI = path.join(ROOT, "android/AndroidManifest.xml");
const STEPS = ["preflight", "bump", "changelog", "commit", "build", "verify", "push", "release", "check", "feed", "site", "install"];
const PUBLIC = ["push", "release", "check", "feed", "site"];
// 官网：HachiNeo 暂无独立站点（E-09）。HACHINEO_SITE 没配时 S.site() 直接跳过；
// 若误配 HACHINEO_SITE 则直接报错停下，待 HachiNeo 有自有站点后再接入。

const argv = process.argv.slice(2);
const opt = (k) => {
  const prefix = `${k}=`;
  const eq = argv.findIndex((a) => a.startsWith(prefix));
  if (eq >= 0) return argv.splice(eq, 1)[0].slice(prefix.length);
  const i = argv.indexOf(k);
  return i >= 0 ? argv.splice(i, 2)[1] : undefined;
};
const flag = (k) => { const i = argv.indexOf(k); return i >= 0 ? (argv.splice(i, 1), true) : false; };
const hasEngineFlag = argv.includes("--engine") || argv.some((a) => a.startsWith("--engine="));
const ENGINE_ARG = opt("--engine");
const ENGINE = String(hasEngineFlag ? (ENGINE_ARG ?? "") : (process.env.ENGINE || process.env.APP_ENGINE || "agy")).trim().toLowerCase();
if (ENGINE !== "agy" && ENGINE !== "codex") {
  console.error(`✗ 非法引擎：${ENGINE || "(空)"}（仅支持 agy | codex）`);
  process.exit(2);
}
const IS_CODEX = ENGINE === "codex";
const REPO = process.env.REPO || (IS_CODEX ? "chenshi723/codnexture" : "chenshi723/hachineo");
const PKG = IS_CODEX ? "ha.chi.codnexture" : "ha.chi.neo";
const APK_NAME = IS_CODEX ? "codnexture.apk" : "hachineo.apk";
const APK36_NAME = IS_CODEX ? "codnexture-36.apk" : "hachineo-36.apk";
const WN_REL = IS_CODEX ? "android/assets/whatsnew-codex" : "android/assets/whatsnew";
const CL_REL = IS_CODEX ? "gateway/web/changelog-codex" : "gateway/web/changelog";
const WN = path.join(ROOT, WN_REL);
const TARGETS = releaseTargetsFor(ENGINE);
const APK = path.join(ROOT, defaultOutApkRelPath(28, ENGINE));
// 双方案（Q4=A）：targetSdk 28（默认、兼容最好）与 targetSdk 36；正式发版双包均须验收通过
const APK36 = path.join(ROOT, defaultOutApkRelPath(36, ENGINE));

const TITLE = opt("--title"), FROM = opt("--from");
const PUBLISH = flag("--publish"), INSTALL = flag("--install"), CHECK_ONLY = flag("--check");
const DRY_RUN = flag("--dry-run") || flag("--dry");
const VER = argv[0];
const DEV = VER === "dev";
if (!DEV && !/^\d+\.\d+\.\d+(-[\w.]+)?$/.test(VER || "")) {
  console.error([
    "用法: node scripts/ship.mjs <版本，如 0.3.15> [--engine agy|codex] [--title …]",
    "      [--publish] [--dry-run] [--install] [--from 步骤] [--check]",
    "      node scripts/ship.mjs dev [--engine agy|codex] [--install]",
  ].join("\n"));
  process.exit(2);
}
if (FROM && !STEPS.includes(FROM)) { console.error(`✗ 没有步骤 ${FROM}；可选：${STEPS.join(" ")}`); process.exit(2); }

const W = path.join(HOME, ".work/ship", IS_CODEX ? `${VER}-codex` : VER);
fs.mkdirSync(W, { recursive: true });
const SF = path.join(W, "state.json");
const state = !DEV && fs.existsSync(SF) ? JSON.parse(fs.readFileSync(SF, "utf8")) : { ver: VER, engine: ENGINE, done: {} };
const save = () => { if (!DEV) fs.writeFileSync(SF, JSON.stringify(state, null, 1) + "\n"); };

// ── 小工具 ──
const sh = (cmd, args, o = {}) => execFileSync(cmd, args, { encoding: "utf8", maxBuffer: 64 << 20, stdio: ["ignore", "pipe", "pipe"], ...o }).trim();
const run = (cmd, args, o = {}) => { const r = spawnSync(cmd, args, { stdio: "inherit", ...o }); if (r.status !== 0) throw new Error(`${cmd} ${args.slice(0, 3).join(" ")} … 退出码 ${r.status}`); };
const git = (...a) => sh("git", ["-c", "safe.directory=*", "-C", ROOT, ...a]);
const gitc = (...a) => sh("git", ["-c", "safe.directory=*", "-C", ROOT, ...a]);
const shaFile = (f) => crypto.createHash("sha256").update(fs.readFileSync(f)).digest("hex");
const mani = () => { const s = fs.readFileSync(MANI, "utf8"); return { code: +s.match(/android:versionCode="(\d+)"/)[1], name: s.match(/android:versionName="([^"]*)"/)[1] }; };
const wn = (lang) => path.join(WN, `v${VER}.${lang}.md`);
// /sdcard 是 FUSE，刚写的小文件 stat 可能报旧大小：提交前逐个核 stat 与实际读到的字节数
function fuseOk(files) {
  const bad = files.filter((f) => fs.existsSync(f) && fs.statSync(f).size !== fs.readFileSync(f).length);
  if (bad.length) throw new Error("FUSE 报的大小和实际内容不一致（等几秒再跑）：\n  " + bad.join("\n  "));
}
const badging = (apk = APK) => {
  const out = OLD ? sh("env", [`LD_LIBRARY_PATH=${P}/lib`, `${P}/bin/aapt2`, "dump", "badging", apk]) : sh("aapt2", ["dump", "badging", apk]);
  const m = out.match(/versionCode='(\d+)' versionName='([^']*)'/);
  return { code: +m[1], name: m[2], pkg: (out.match(/package: name='([^']+)'/) || [])[1], sdk: +((out.match(/targetSdkVersion:'(\d+)'/) || [])[1] || 0) };
};

// ── 各步 ──
const S = {
  preflight() {
    const br = git("rev-parse", "--abbrev-ref", "HEAD");
    if (br !== "main") throw new Error(`当前分支是 ${br}，发版要在 main 上`);
    // 防未配 Git 身份把 @local 占位邮箱推上公开主干
    let unpushed = "";
    try { unpushed = git("log", "--format=%h %an <%ae> | %cn <%ce>", "origin/main..HEAD"); } catch {}
    const badAuthors = unpushed.split("\n").filter((l) => /@local\b|antigravity@local/i.test(l));
    if (badAuthors.length) {
      throw new Error("待推送提交含占位邮箱（@local），请先 git rebase 修正作者身份后再发版：\n  " + badAuthors.join("\n  "));
    }
    const cur = mani();
    if (cur.name !== VER && cmpVer(VER, cur.name) <= 0) throw new Error(`${VER} 不比当前 ${cur.name} 新`);
    for (const l of ["zh", "en"]) if (!fs.existsSync(wn(l)) || !fs.readFileSync(wn(l), "utf8").trim()) throw new Error(`缺更新说明 ${path.relative(ROOT, wn(l))}`);
    // 允许没提交的只有这次发版自己要提交的东西
    const allowed = (f) => f === "android/AndroidManifest.xml"
      || f.startsWith("android/assets/whatsnew/")
      || f.startsWith("android/assets/whatsnew-codex/")
      || f.startsWith("gateway/web/changelog/")
      || f.startsWith("gateway/web/changelog-codex/");
    // sh() 会 trim，第一行开头的空格没了，不能按固定 3 个字符切路径
    const dirty = git("status", "--porcelain").split("\n").filter(Boolean).map((l) => l.replace(/^[ MADRCUT?!]{1,2} /, "")).filter((f) => !allowed(f));
    if (dirty.length) throw new Error("工作区还有别的没提交的改动，先提交或收起：\n  " + dirty.join("\n  "));
    const keyFile = process.env.KEY || (IS_CODEX ? `${BLD}/codnexture-dev.json` : `${BLD}/hachineo-release.json`);
    if (!process.env.KS && !fs.existsSync(keyFile)) throw new Error(`缺 ${keyFile}`);
    // 与 .github/workflows/apk.yml 全套门禁完全对齐
    run("node", [path.join(ROOT, "scripts/docs-link-check.mjs")], { cwd: ROOT });
    run("node", [
      "--test",
      path.join(ROOT, "scripts/docs-link-check.test.mjs"),
      path.join(ROOT, "scripts/java-tests-registry.test.mjs"),
      path.join(ROOT, "scripts/native-host-lint.test.mjs"),
      path.join(ROOT, "scripts/gw-lint-rules.test.mjs"),
    ], { cwd: ROOT });
    run("node", [path.join(ROOT, "i18n/scan.mjs"), "--all"], { cwd: ROOT });
    run("node", [path.join(ROOT, "scripts/native-host-lint.mjs")], { cwd: ROOT });
    run("node", [path.join(ROOT, "scripts/native-lint.mjs")], { cwd: ROOT });
    run("node", ["--experimental-vm-modules", path.join(ROOT, "scripts/gw-lint.mjs")], { cwd: ROOT });
    run("node", [path.join(ROOT, "scripts/test-native-tools-browser.mjs")], { cwd: ROOT });
    run("node", [path.join(ROOT, "scripts/test.mjs")], { cwd: ROOT });      // 网关测试不过就不发
    run("sh", [path.join(ROOT, "scripts/java-tests.sh")], { cwd: ROOT });
    run("sh", [path.join(ROOT, "verify/pbt/run.sh"), "--strict"], { cwd: ROOT });
    console.log(`  当前 ${cur.name}（${cur.code}）→ ${VER}`);
  },
  bump() {
    const cur = mani();
    if (cur.name === VER) { console.log(`  已是 ${VER}（versionCode ${cur.code}）`); state.code = cur.code; return; }
    // 扫描所有历史标签的 versionCode 取最大值，避免预发布/测试包已占更高 versionCode 导致覆盖安装报降级
    let maxTagCode = cur.code;
    try {
      const tags = git("tag", "-l", "v*").split("\n").filter(Boolean);
      for (const t of tags) {
        try {
          const ms = git("show", `${t}:android/AndroidManifest.xml`);
          const m = ms.match(/android:versionCode="(\d+)"/);
          if (m && +m[1] > maxTagCode) maxTagCode = +m[1];
        } catch {}
      }
    } catch {}
    const code = maxTagCode + 1;
    let s = fs.readFileSync(MANI, "utf8");
    s = s.replace(/android:versionCode="\d+"/, `android:versionCode="${code}"`).replace(/android:versionName="[^"]*"/, `android:versionName="${VER}"`);
    fs.writeFileSync(MANI, s);
    state.code = code;
    console.log(`  versionCode ${cur.code} → ${code}，versionName → ${VER}`);
  },
  changelog() {
    run("node", [path.join(ROOT, "scripts/changelog.mjs"), "--engine", ENGINE], { cwd: ROOT });
    if (VER.includes("-")) { console.log(`  预发布版本 ${VER} 不写入正式更新日志`); return; }
    for (const l of ["zh", "en"]) {
      const j = JSON.parse(fs.readFileSync(path.join(ROOT, `${CL_REL}/${l}.json`), "utf8"));
      if (!j.some((x) => x.v === VER)) throw new Error(`更新日志 ${CL_REL}/${l}.json 里没有 ${VER}`);
    }
  },
  commit() {
    const files = ["android/AndroidManifest.xml", `${WN_REL}/v${VER}.zh.md`, `${WN_REL}/v${VER}.en.md`, `${CL_REL}/zh.json`, `${CL_REL}/en.json`];
    fuseOk(files.map((f) => path.join(ROOT, f)));
    git("add", ...files);
    if (!git("diff", "--cached", "--name-only")) { console.log("  没有要提交的（已提交过）"); state.commit = git("rev-parse", "HEAD"); return; }
    const title = TITLE || fs.readFileSync(wn("zh"), "utf8").split("\n").map((l) => l.replace(/^#+\s*/, "").trim()).find(Boolean) || "";
    gitc("commit", "-q", "-m", `v${VER}${title ? "：" + title : ""}`);
    state.commit = git("rev-parse", "HEAD");
    console.log("  " + git("log", "--oneline", "-1"));
  },
  build() {
    // 统一直写 OUT_APK，不再覆写默认文件后 rename（与 .github/workflows/apk.yml 及 build.sh 约定对齐）；dev 只出 28 供本地自测
    fs.rmSync(APK36, { force: true });
    const buildEnv = {
      ...process.env,
      ENGINE,
      APP_ENGINE: ENGINE,
    };
    if (!DEV) {
      run("sh", [path.join(ROOT, "scripts/build.sh")], { cwd: ROOT, env: { ...buildEnv, TARGET_SDK: "36", OUT_APK: APK36 } });
    }
    run("sh", [path.join(ROOT, "scripts/build.sh")], { cwd: ROOT, env: { ...buildEnv, OUT_APK: APK } });
  },
  verify() {
    const m = mani();
    if (DEV) {
      const b = badging(APK);
      if (b.pkg !== PKG) throw new Error(`包名是 ${b.pkg}，应为 ${PKG}`);
      if (b.code !== m.code || b.name !== m.name) throw new Error(`包里是 ${b.name}（${b.code}），清单是 ${m.name}（${m.code}）`);
      if (b.sdk !== 28) throw new Error(`${APK_NAME} 的 targetSdk 是 ${b.sdk}，应为 28`);
      const d = computeFileDigest(APK, { requireZipHeader: true });
      state.sha = d.sha256; state.size = d.size;
      state.head = git("rev-parse", "HEAD");
      console.log(`  ${b.name}（${b.code}） ${(state.size / 1048576).toFixed(2)} MB  sha256 ${state.sha}`);
      return;
    }
    const manifest = buildReleaseManifest({
      rootDir: ROOT,
      engine: ENGINE,
      expectedMetadata: { pkg: PKG, versionName: VER, versionCode: m.code },
      inspectApk: (filePath) => badging(filePath),
    });
    // 与 CI apk.yml 及 release-gate.mjs 对齐：公开发布前强制执行完整 apksigner 验签、完整证书指纹、无 DevBridge、16KB 对齐、引擎隔离与开源无门禁校验
    const gateArgs = [
      path.join(ROOT, "scripts/release-gate.mjs"),
      "--engine", ENGINE,
      "--verify-apks",
      ...(OLD && !process.env.AAPT2 ? [`--aapt2=${P}/bin/aapt2`] : []),
      ...(IS_CODEX
        ? [`--unlocked36=${APK36}`, `--unlocked28=${APK}`]
        : [`--apk36=${APK36}`, `--apk28=${APK}`]),
    ];
    const gateEnv = OLD
      ? { ...process.env, LD_LIBRARY_PATH: [process.env.LD_LIBRARY_PATH, `${P}/lib`].filter(Boolean).join(":") }
      : process.env;
    run(process.execPath, gateArgs, { cwd: ROOT, env: gateEnv });
    const a28 = manifest.byName[APK_NAME];
    const a36 = manifest.byName[APK36_NAME];
    state.sha = a28.sha256; state.size = a28.size;
    state.sha36 = a36.sha256; state.size36 = a36.size;
    state.verifyEngine = ENGINE;
    state.verifyLockMode = "unlocked";
    console.log(`  36 版 ${(state.size36 / 1048576).toFixed(2)} MB  sha256 ${state.sha36}`);
    // 包里的前端要和工作树一致（打包后又改了代码就不算数）
    if (git("status", "--porcelain")) throw new Error("打包后工作区又有改动，重打：--from build");
    state.head = git("rev-parse", "HEAD");
    console.log(`  ${a28.meta.name}（${a28.meta.code}） ${(state.size / 1048576).toFixed(2)} MB  sha256 ${state.sha}`);
  },
  push() {
    if (DRY_RUN) { console.log("  --dry-run：跳过 git push origin main"); return; }
    run("git", ["-c", "safe.directory=*", "-C", ROOT, "push", "origin", "main"]);
  },
  release() {
    if (DRY_RUN) { console.log(`  --dry-run：跳过发布 GitHub Release（${REPO} v${VER}）`); return; }
    run("sh", [path.join(ROOT, "scripts/release.sh")], { cwd: ROOT, env: { ...process.env, ENGINE, APP_ENGINE: ENGINE, REPO } });
  },
  async check() {
    if (DRY_RUN) { console.log(`  --dry-run：跳过远端 Release 对账（${REPO} v${VER}）`); return; }
    const tag = "v" + VER;
    const rel = JSON.parse(sh("gh", ["api", `repos/${REPO}/releases/tags/${tag}`]));
    const expectedByTarget = {
      [APK_NAME]: { size: state.size, sha: state.sha },
      [APK36_NAME]: { size: state.size36, sha: state.sha36 },
    };
    for (const target of TARGETS) {
      const name = target.assetName;
      const { size, sha } = expectedByTarget[name];
      const a = (rel.assets || []).find((x) => x.name === name);
      if (!a) throw new Error(`Release 上没有 ${name}`);
      if (a.size !== size) throw new Error(`Release 上的 ${name} ${a.size} 字节，本地 ${size}`);
      const tmp = path.join(W, "dl.apk");
      run("curl", ["-fsSL", "--retry", "3", "-o", tmp, a.browser_download_url]);
      const got = shaFile(tmp); fs.rmSync(tmp);
      if (got !== sha) throw new Error(`下载回来的 ${name} sha256 ${got} ≠ 本地 ${sha}`);
    }
    const originRepo = git("remote", "get-url", "origin").replace(/^.*github\.com[:/]([^/]+\/[^/.]+)(?:\.git)?$/, "$1");
    if (originRepo === REPO) {
      const tagSha = sh("gh", ["api", `repos/${REPO}/commits/${tag}`, "--jq", ".sha"]);
      if (tagSha !== git("rev-parse", "HEAD")) throw new Error(`tag 指向 ${tagSha.slice(0, 7)}，不是当前 HEAD`);
    } else {
      sh("gh", ["api", `repos/${REPO}/git/ref/tags/${tag}`, "--jq", ".object.sha"]);
    }
    if (!rel.prerelease) {
      const latest = JSON.parse(sh("gh", ["api", `repos/${REPO}/releases/latest`])).tag_name;
      if (latest !== tag) throw new Error(`Latest 是 ${latest}，不是 ${tag}`);
    }
    state.prerelease = !!rel.prerelease;
    console.log(`  ✓ ${rel.html_url}  下载哈希一致${rel.prerelease ? "（预发布）" : "，已是 Latest"}`);
  },
  feed() {
    if (DRY_RUN) {
      console.log(`  --dry-run：跳过签名静态发布清单推送（${REPO}）`);
      return;
    }
    run("node", [path.join(ROOT, "scripts/releases-feed.mjs"), "--publish-public", "--repo", REPO, "--out-dir", path.join(W, "feed")], { cwd: ROOT });
  },
  async site() {
    state.siteSkipped = false;   // 上次跳过不代表这次也跳过：每次都按当前有没有配 HACHINEO_SITE 重新定
    if (!process.env.HACHINEO_SITE) {
      console.log("  HachiNeo 暂无独立镜像站点，跳过 site 同步（更新直接走 GitHub Releases）");
      state.siteSkipped = true;   // 主流程把 done.site 记成 "skipped"，别让 --check 以为这步真做过
      return;
    }
    throw new Error("site 同步已停用：HachiNeo 暂无自有站点与镜像基础设施");
  },
};

Object.assign(S, {
  install() {
    // 本机装着哪套就装哪套：别因为发版把 36 的机器换回 28
    const cur = sh("priv", [`dumpsys package ${PKG} | grep -m1 -o 'targetSdk=[0-9]*' || true`]);
    const apk = /targetSdk=(\d+)/.test(cur) && +cur.match(/targetSdk=(\d+)/)[1] >= 29 && fs.existsSync(APK36) ? APK36 : APK;
    const size = fs.statSync(apk).size;
    console.log(`  装 ${path.basename(apk)}`);
    // 安装包从本进程经标准输入交给 priv：priv 是 shell 身份（uid 2000），读不到应用私有目录里的文件（0.6.8 发版时 cat 报 Permission denied）
    const fd = fs.openSync(apk, "r");
    try { run("priv", [`pm install -r -S ${size}`], { stdio: [fd, "inherit", "inherit"] }); } finally { fs.closeSync(fd); }
    const v = sh("priv", [`dumpsys package ${PKG} | grep -m1 versionName`]);
    console.log("  已装：" + v.trim());
    // 装完把应用打开（和应用内更新一样）：刚装完系统可能还在做安装后扫描、头一次启动会被丢掉，起不来就再拉
    // 必须使用显式全限定组件名 ${PKG}/ha.chi.neo.MainActivity，避免相对类名简写在 ha.chi.codnexture 下展开失败
    const resumedRe = new RegExp(`ResumedActivity.*${PKG.replace(/\./g, "\\.")}\\/`);
    for (let i = 1; i <= 3; i++) {
      spawnSync("sleep", ["2"]);
      sh("priv", [`am start -n ${PKG}/ha.chi.neo.MainActivity >/dev/null 2>&1`]);
      spawnSync("sleep", ["2"]);
      if (resumedRe.test(sh("priv", ["dumpsys activity activities | grep ResumedActivity"]))) { console.log("  已打开"); return; }
    }
    console.log("  没能自动打开，手动点开就好");
  },
});

// ── 主流程 ──
const plan = DEV ? ["build", "verify", ...(INSTALL ? ["install"] : [])]
  : STEPS.filter((s) => (PUBLIC.includes(s) ? PUBLISH : s === "install" ? INSTALL : true));
if (CHECK_ONLY) {
  let bad = 0;
  for (const s of ["verify", ...(state.done.release ? ["check"] : [])]) {
    try { await S[s](); console.log(`✓ ${s}`); } catch (e) { bad++; console.log(`✗ ${s}：${e.message}`); }
  }
  process.exit(bad ? 1 : 0);
}
if (FROM) { for (const s of STEPS.slice(0, STEPS.indexOf(FROM))) state.done[s] ||= "assumed"; for (const s of STEPS.slice(STEPS.indexOf(FROM))) delete state.done[s]; save(); }
for (const s of plan) {
  if (!DEV && state.done[s]) { console.log(`· ${s}（已完成）`); continue; }
  console.log(`▸ ${s}`);
  // --from 跳过了 verify（标成 assumed）：对外的步骤前照样核一遍包，别把没核过的产物传上去（审查 v0.5.9 D3）
  if (PUBLIC.includes(s) && state.done.verify === "assumed") {
    try { await S.verify(); state.done.verify = new Date().toISOString(); save(); }
    catch (e) { console.error(`✗ verify（${s} 之前补核）：${e.message}`); save(); process.exit(1); }
  }
  // 续跑时 verify 可能是上次的：对外之前核对提交、两个包以及引擎模式还是验过的那份，变了就作废 verify 及之后的步骤（审查 v0.5.20 10-002）
  if (PUBLIC.includes(s) && !DEV) {
    const why = state.head !== git("rev-parse", "HEAD") ? "提交变了"
      : !fs.existsSync(APK) || shaFile(APK) !== state.sha || fs.statSync(APK).size !== state.size ? `${APK_NAME} 变了`
      : !fs.existsSync(APK36) || shaFile(APK36) !== state.sha36 || fs.statSync(APK36).size !== state.size36 ? `${APK36_NAME} 变了`
      : state.verifyEngine && state.verifyEngine !== ENGINE ? `引擎变了（已验 ${state.verifyEngine}，当前 ${ENGINE}）`
      : state.verifyLockMode && state.verifyLockMode !== "unlocked" ? `锁版模式变了（已验 ${state.verifyLockMode}，当前要求 unlocked）`
      : git("status", "--porcelain") ? "工作区有改动" : "";
    if (why) {
      for (const k of STEPS.slice(STEPS.indexOf("verify"))) delete state.done[k];
      save();
      const engineHint = IS_CODEX ? " --engine=codex" : "";
      console.error(`✗ ${s} 之前核对：${why}，和验过的不是同一份。重跑 verify：node scripts/ship.mjs ${VER}${engineHint} --from verify${PUBLISH ? " --publish" : ""}`);
      process.exit(1);
    }
  }
  try { await S[s](); } catch (e) {
    console.error(`✗ ${s}：${e.message}\n  修好后再跑同一条命令，会从 ${s} 接着来`);
    save(); process.exit(1);
  }
  if (!(DRY_RUN && PUBLIC.includes(s))) {
    state.done[s] = s === "site" && state.siteSkipped ? "skipped" : new Date().toISOString();
    save();
  }
}
const engineHint = IS_CODEX ? " --engine=codex" : "";
if (!DEV && !PUBLISH) console.log(`\n本地已就绪：${APK}\n点头后推送发布：node scripts/ship.mjs ${VER}${engineHint} --publish${INSTALL ? "" : " [--install]"}`);
else console.log("\n✓ 完成");
