import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import crypto from "node:crypto";
import { CFG, PREFIX, log, tz } from "./config.mjs";
import { ensureShell, killTree } from "./claude.mjs";
import { NEXT, rangeOf, readJsonObj, sendJson } from "./http.mjs";
import { safeFilePath } from "./files.mjs";
import { termEnv } from "./terminal.mjs";
import { markChild, unmarkChild } from "./components.mjs";
import { writeAtomic } from "./statefile.mjs";
const OFFICE_ENV_DENY = /^(ANTHROPIC_|OPENAI_|GH_|GITHUB_|GITLAB_|GITEE_|AWS_|AZURE_|GOOGLE_|GCP_|HF_|HUGGING|NPM_|DEEPSEEK_|MOONSHOT_|DASHSCOPE_|ZHIPU|ARK_|XAI_|OPENROUTER_|CLAUDE_CODE_OAUTH)|_(KEY|KEYS|TOKEN|TOKENS|SECRET|SECRETS|PASSWORD|PASSWD|PWD|PASS|PASSPHRASE|AUTH|CREDENTIAL|CREDENTIALS|COOKIE|SESSION)(_FILE)?$|^(PASSWORD|PASSWD|TOKEN|SECRET|API_KEY|APIKEY)$/i;

// ── Office 文档：docx / xlsx 前端自己渲染；ppt / pptx / doc / odt… 交给 LibreOffice 转成 PDF 再看 ──
// LibreOffice 不在工具包里（装好约 830 MB），第一次要看时由用户点一下用 pkg 装。
// 转出来的 PDF 按「路径 + 大小 + 修改时间」缓存在 home/.cache/office-pdf，同一份文件第二次秒开。
const OFFICE_DIR = path.join(CFG.home, ".cache", "office-pdf");
const OFFICE_KEEP = 40;
const sofficePath = () => PREFIX ? path.join(PREFIX, "bin", "soffice") : "";
const officeHave = () => { const s = sofficePath(); return !!s && fs.existsSync(s); };
// 带上 inode 和 ctime：大小、修改时间都能伪造成一样的，ctime 改不了（审查 低21）
const officeKey = (file, st) => crypto.createHash("sha1").update(`${file}|${st.size}|${st.mtimeMs}|${st.ino}|${st.ctimeMs}`).digest("hex").slice(0, 20);

// 文档里写的多是 Windows 字体（宋体、微软雅黑…），本机没有；不配的话 fontconfig 会挑到 Noto CJK 的日文 / 韩文字形。
// 宋体一类映射到 Noto Serif CJK SC，黑体一类映射到 Noto Sans CJK SC（安卓系统自带这两套）
function officeFonts() {
  const f = path.join(OFFICE_DIR, "fonts.conf");
  const alias = (list, to) => list.map((n) => `  <alias binding="same"><family>${n}</family><prefer><family>${to}</family></prefer></alias>`).join("\n");
  const xml = `<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "fonts.dtd">
<fontconfig>
  <include ignore_missing="yes">${PREFIX}/etc/fonts/fonts.conf</include>
  <cachedir>${path.join(OFFICE_DIR, "fc-cache")}</cachedir>
${alias(["SimSun", "宋体", "NSimSun", "新宋体", "FangSong", "仿宋", "仿宋_GB2312", "KaiTi", "楷体", "楷体_GB2312", "STSong", "华文宋体", "STFangsong", "华文仿宋", "STKaiti", "华文楷体", "Songti SC", "方正书宋_GBK", "方正仿宋_GBK", "方正楷体_GBK", "MingLiU", "PMingLiU", "新細明體"], "Noto Serif CJK SC")}
${alias(["Microsoft YaHei", "微软雅黑", "Microsoft YaHei UI", "SimHei", "黑体", "DengXian", "等线", "PingFang SC", "STHeiti", "华文黑体", "华文细黑", "Heiti SC", "思源黑体", "Source Han Sans SC", "方正黑体_GBK", "Microsoft JhengHei", "微軟正黑體"], "Noto Sans CJK SC")}
  <alias><family>serif</family><prefer><family>Noto Serif CJK SC</family></prefer></alias>
  <alias><family>sans-serif</family><prefer><family>Noto Sans CJK SC</family></prefer></alias>
  <match target="pattern"><test name="lang" compare="contains"><string>zh</string></test>
    <edit name="family" mode="append"><string>Noto Sans CJK SC</string></edit></match>
</fontconfig>
`;
  let cur = ""; try { cur = fs.readFileSync(f, "utf8"); } catch (e) { if (e?.code !== "ENOENT") log(`[office] 读取配置文件失败：${e?.message || e}`); }
  if (cur !== xml) writeAtomic(f, xml);
  return f;
}

// 一次只转一个（LibreOffice 吃内存，同一个配置目录也不能两个实例同时用）；同一份文件重复请求合并成一个
const officeJobs = new Map();
// 转完交出去的是哪一版：key → 源文件。转换途中源文件被别的应用存了一次，读的时候按现在的源文件算出来的是另一个 key，
// 刚转好的那份就找不到了（#145-3）。POST 回执把 key 带给前端，GET 认这张表里同一个文件的 key；只留最近几十条
const officeDone = new Map();
let officeQ = Promise.resolve();
const OFFICE_MAX_SRC_BYTES = 128 << 20;
const OFFICE_MIN_FREE_BYTES = 32 << 20;

function officeCopyNoFollow(file, dst, expected = null) {
  const C = fs.constants;
  const srcFd = fs.openSync(file, C.O_RDONLY | (C.O_NOFOLLOW || 0) | (C.O_NONBLOCK || 0));
  let dstFd = -1;
  try {
    const st = fs.fstatSync(srcFd);
    if (!st.isFile()) throw Object.assign(new Error(tz("不是普通文件，不能转换")), { code: "EINVAL" });
    if (expected && (st.dev !== expected.dev || st.ino !== expected.ino)) {
      throw Object.assign(new Error(tz("文件在转换排队期间发生了变更，请重试")), { code: "EAGAIN" });
    }
    if (st.size > OFFICE_MAX_SRC_BYTES) throw Object.assign(new Error(tz("文档太大（超过 128 MB），不支持在线转 PDF")), { code: "EFBIG" });
    try {
      const sf = fs.statfsSync(path.dirname(dst));
      const free = sf.bavail * sf.bsize;
      if (free < OFFICE_MIN_FREE_BYTES || free - st.size < (16 << 20)) {
        throw Object.assign(new Error(tz("存储空间不够了")), { code: "ENOSPC" });
      }
    } catch (e) { if (e?.code === "ENOSPC") throw e; }
    dstFd = fs.openSync(dst, C.O_WRONLY | C.O_CREAT | C.O_EXCL | (C.O_NOFOLLOW || 0), 0o600);
    const buf = Buffer.allocUnsafe(64 << 10);
    let total = 0;
    for (;;) {
      const n = fs.readSync(srcFd, buf, 0, buf.length, null);
      if (n <= 0) break;
      total += n;
      if (total > OFFICE_MAX_SRC_BYTES) throw Object.assign(new Error(tz("文档太大（超过 128 MB），不支持在线转 PDF")), { code: "EFBIG" });
      let off = 0;
      while (off < n) off += fs.writeSync(dstFd, buf, off, n - off);
    }
  } finally {
    try { fs.closeSync(srcFd); } catch { /* 忽略源 fd 关闭错误 */ }
    if (dstFd >= 0) { try { fs.closeSync(dstFd); } catch { /* 忽略目标 fd 关闭错误 */ } }
  }
}

function officePdf(file, expected = null) {
  const st = fs.statSync(file);
  if (expected && (st.dev !== expected.dev || st.ino !== expected.ino)) {
    return Promise.reject(Object.assign(new Error(tz("文件在转换排队期间发生了变更，请重试")), { code: "EAGAIN" }));
  }
  const key = officeKey(file, st), out = path.join(OFFICE_DIR, key + ".pdf");
  if (fs.existsSync(out)) { try { const n = new Date(); fs.utimesSync(out, n, n); } catch (e) { log(`[office] 刷新预览缓存时间失败：${e?.message || e}`); } return Promise.resolve(out); }
  if (officeJobs.has(key)) return officeJobs.get(key);
  const pin = expected || { dev: st.dev, ino: st.ino };
  const job = (officeQ = officeQ.catch(() => { /* 前序转换任务已由各自调用方接住失败，保持串行队列不断链 */ }).then(() => officeConvert(file, key, out, pin)));
  officeJobs.set(key, job);
  job.finally(() => officeJobs.delete(key)).catch(() => { /* 转换失败已由返回给调用方的 job Promise 承载，此处仅清理在途索引 */ });
  return job;
}
/** 上一次网关被杀 / 转换早期失败留下的 work-*（里面有用户文档副本）：超过 2 小时的一律清掉（200-8-09） */
function officeCleanWork() {
  try {
    const now = Date.now();
    for (const f of fs.readdirSync(OFFICE_DIR)) {
      if (!/^work-/.test(f)) continue;
      const p = path.join(OFFICE_DIR, f);
      try { if (now - fs.statSync(p).mtimeMs > 2 * 3600e3) fs.rmSync(p, { recursive: true, force: true }); } catch (e) { if (e?.code !== "ENOENT") log(`[office] 清理过期临时目录失败 (${f})：${e?.message || e}`); }
    }
  } catch (e) { if (e?.code !== "ENOENT") log(`[office] 扫描预览临时目录失败：${e?.message || e}`); }
}
function officeConvert(file, key, out, expected = null) {
  return new Promise((resolve, reject) => {
    fs.mkdirSync(OFFICE_DIR, { recursive: true });
    const work = path.join(OFFICE_DIR, "work-" + key);
    // 文件名可能带空格、中文、奇怪符号：先按 O_NOFOLLOW + dev/ino 校验分块拷成固定名字再转，防排队期软链替换 TOCTOU
    const ext = path.extname(file).toLowerCase().replace(/[^.a-z0-9]/g, "") || ".bin";
    const src = path.join(work, "in" + ext);
    try {
      officeCleanWork();
      fs.rmSync(work, { recursive: true, force: true });
      fs.mkdirSync(work);
      officeCopyNoFollow(file, src, expected);
    } catch (e) {
      // 早期失败（源文件读不了、空间不够）：把已建的 work 目录收掉，别留文档副本（200-8-09）
      try { fs.rmSync(work, { recursive: true, force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[office] 清理失败任务目录异常：${rmErr?.message || rmErr}`); }
      return reject(e);
    }
    // 解析的是外来文档，LibreOffice 又是出过不少漏洞的解析器（审查 10-30 第九份 后端低6）：HOME / TMPDIR 指到这次的工作目录，
    // 不让它顺手碰到真 home 里的令牌和配置；指向密钥、令牌的环境变量一个不给。字体缓存放 office 自己的目录，免得每次重建
    const env = { ...termEnv(), FONTCONFIG_FILE: officeFonts(), SAL_USE_VCLPLUGIN: "svp", HOME: work, TMPDIR: work, XDG_CACHE_HOME: path.join(OFFICE_DIR, "cache"), XDG_CONFIG_HOME: path.join(work, ".config") };
    // CCAPP_LD / CCAPP_SELF_EXE / CCAPP_GLIBC_* 是 exec 垫片要的（36 版靠它起程序），别整个前缀删
    // 名字像凭据的都删：前缀按常见厂商 / 平台，后缀按 KEY、TOKEN、密码一类（以前漏了 *_PASSWORD、GITLAB_* 等，审查 v0513b 低-15）
    for (const k of Object.keys(env)) if (OFFICE_ENV_DENY.test(k)) delete env[k];
    const args = ["-env:UserInstallation=file://" + path.join(OFFICE_DIR, "profile"), "--headless", "--norestore", "--nologo",
      "--convert-to", "pdf", "--outdir", work, src];
    const nice = path.join(PREFIX, "bin", "nice");
    // 经 Claude 用的那个 shell 包装起：soffice 是 #!$PREFIX/bin/sh 脚本，里面还会调别的脚本
    const argv = [ensureShell(), "-c", 'exec "$0" "$@"', ...(fs.existsSync(nice) ? [nice, "-n", "5"] : []), sofficePath(), ...args];
    const t0 = Date.now();
    const c = spawn(argv[0], argv.slice(1), { env, cwd: work, detached: true, stdio: ["ignore", "pipe", "pipe"] });
    // 和组件安装共用同一套运行标记（0.6.9 审计 195-T.4）：网关被 SIGKILL 后这个 detached 的 soffice
    // 会被 init 收养、继续写 work 目录；下一任网关启动时 reapComponentRuns() 按标记把它清掉。
    // 标记里记 soffice 的路径（不是 shell 包装），reap 按 /proc/<pid>/cmdline 认领时才认得出
    const mark = markChild(c, sofficePath(), args);
    let log2 = "";
    const grab = (d) => { if (log2.length < 8192) log2 += d; };
    c.stdout.on("data", grab); c.stderr.on("data", grab);
    const timer = setTimeout(() => { try { killTree(c); } catch (e) { log(`[office] 超时终止转换进程失败：${e?.message || e}`); } }, 4 * 60e3);
    c.on("error", (e) => { clearTimeout(timer); unmarkChild(mark); try { fs.rmSync(work, { recursive: true, force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[office] 清理异常任务目录失败：${rmErr?.message || rmErr}`); } reject(e); });
    c.on("close", (code) => {
      clearTimeout(timer);
      unmarkChild(mark);
      // 这里跑在事件回调里：statSync/renameSync 抛错没人接，会直接带走整个网关（199-8-01）
      try {
        const pdf = path.join(work, "in.pdf");
        if (fs.existsSync(pdf) && fs.statSync(pdf).size > 0) {
          fs.renameSync(pdf, out);
          fs.rmSync(work, { recursive: true, force: true });
          log(`[office] ${path.basename(file)} → PDF ${Math.round((Date.now() - t0) / 100) / 10}s`);
          officePrune();
          return resolve(out);
        }
        fs.rmSync(work, { recursive: true, force: true });
        const why = log2.trim().split("\n").filter((l) => /error|fail|exception/i.test(l)).pop() || log2.trim().split("\n").pop() || "";
        log(`[office] 转换失败 rc=${code}：${log2.trim().slice(-400)}`);
        reject(new Error(tz("LibreOffice 没转出来") + (why ? "：" + why.slice(0, 200) : `（rc=${code}）`)));
      } catch (e) {
        try { fs.rmSync(work, { recursive: true, force: true }); } catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[office] 收尾清理工作目录失败：${rmErr?.message || rmErr}`); }
        log(`[office] 收尾失败：${e && (e.stack || e.message)}`);
        reject(e);
      }
    });
  });
}
function officePrune() {
  try {
    const list = fs.readdirSync(OFFICE_DIR).filter((f) => f.endsWith(".pdf"))
      .map((f) => ({ f: path.join(OFFICE_DIR, f), t: fs.statSync(path.join(OFFICE_DIR, f)).mtimeMs })).sort((a, b) => b.t - a.t);
    for (const x of list.slice(OFFICE_KEEP)) fs.rmSync(x.f, { force: true });
  } catch (e) { if (e?.code !== "ENOENT") log(`[office] 裁剪旧预览缓存失败：${e?.message || e}`); }
}

// ── 路由：/api/office/pdf ──
export async function routeOffice(req, res, u, p) {
  if (p === "/api/office/pdf") {
    let rawPath;
    if (req.method === "GET") rawPath = u.searchParams.get("path");
    else if (req.method === "POST") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      rawPath = b.path;
    } else return NEXT;
    const r = safeFilePath(rawPath);
    if (r.error) return sendJson(res, r.status || 404, { error: r.error });
    if (req.method === "GET") {
      const k = u.searchParams.get("k") || "";
      const key = /^[0-9a-f]{20}$/.test(k) && officeDone.get(k) === r.file ? k : officeKey(r.file, fs.statSync(r.file));
      const out = path.join(OFFICE_DIR, key + ".pdf");
      let st; try { st = fs.statSync(out); } catch { return sendJson(res, 404, { error: "not converted" }); }
      // PDF 也要支持 Range：阅读器按需取页，以前只能整份下载（195-C.2）
      const rg = rangeOf(req.headers.range, st.size);
      if (rg && rg.bad) { res.writeHead(416, { "content-range": `bytes */${st.size}` }); return res.end(); }
      const head = { "content-type": "application/pdf", "content-length": rg ? rg.end - rg.start + 1 : st.size, "accept-ranges": "bytes", "cache-control": "no-store" };
      if (rg) head["content-range"] = `bytes ${rg.start}-${rg.end}/${st.size}`;
      res.writeHead(rg ? 206 : 200, head);
      const rs = fs.createReadStream(out, rg ? { start: rg.start, end: rg.end } : undefined);
      rs.on("error", () => { try { res.destroy(); } catch { /* 读流出错时客户端连接可能已提前断开 */ } });
      res.on("close", () => { if (!res.writableFinished) rs.destroy(); });     // 客户端中途断开就关源（#148-1）
      rs.pipe(res);
      return;
    }
    if (!officeHave()) return sendJson(res, 200, { ok: false, missing: true, can: !!PREFIX });
    let out;
    try { out = await officePdf(r.file, { dev: r.dev, ino: r.ino }); } catch (e) { return sendJson(res, 200, { ok: false, message: e.message }); }
    const key = path.basename(out, ".pdf");
    officeDone.delete(key); officeDone.set(key, r.file);
    if (officeDone.size > 64) officeDone.delete(officeDone.keys().next().value);
    return sendJson(res, 200, { ok: true, url: "/api/office/pdf?path=" + encodeURIComponent(r.file) + "&k=" + key });
  }
  return NEXT;
}
export const _officeForTest = { officeKey, officeConvert, OFFICE_DIR, officeDone };   // 只给测试用
