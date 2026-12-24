#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  changelog.mjs —— 生成 App 里「更新日志」页的数据：
//    --engine agy   -> gateway/web/changelog/{zh,en}.json（来源 chenshi723/hachineo + android/assets/whatsnew）
//    --engine codex -> gateway/web/changelog-codex/{zh,en}.json（来源 chenshi723/codnexture + android/assets/whatsnew-codex）
//
//  内容就是对应仓库 GitHub Releases 的正文（tag v*，跳过预发布），按「---  ## English」拆成中英两份；
//  每版都一样的「安装 / Install」小节去掉，其余原样。还没发布的版本（whatsnew[-codex] 里比最新 Release 新的）
//  用 APK 自带的更新说明补在最前面（标 pre: 1）；正式发布后重跑即以 GitHub Release 覆写并清除 pre: 1。
//  拉不到 GitHub 时沿用上次生成的已发布部分，只补 whatsnew。
//
//  用法:  node scripts/changelog.mjs [--engine agy|codex]
//  格式:  [{ v: "0.3.12", date: "2026-10-22", md: "…" }, …]  新的在前。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

export function resolveChangelogConfig(engine = "agy", rootDir = ROOT) {
  const key = String(engine || "agy").trim().toLowerCase();
  if (key === "agy") {
    return Object.freeze({
      engine: "agy",
      repo: "chenshi723/hachineo",
      whatsnewDir: path.join(rootDir, "android/assets/whatsnew"),
      outDir: path.join(rootDir, "gateway/web/changelog"),
      userAgent: "hachineo-changelog",
    });
  }
  if (key === "codex") {
    return Object.freeze({
      engine: "codex",
      repo: "chenshi723/codnexture",
      whatsnewDir: path.join(rootDir, "android/assets/whatsnew-codex"),
      outDir: path.join(rootDir, "gateway/web/changelog-codex"),
      userAgent: "codnexture-changelog",
    });
  }
  throw new Error(`非法 --engine：${engine || "(空)"}（仅支持 agy | codex）`);
}

export function parseChangelogArgs(rawArgv = [], env = process.env, rootDir = ROOT) {
  const argv = [...rawArgv];
  let engine;
  let hasEngineFlag = false;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--engine") {
      hasEngineFlag = true;
      if (i + 1 >= argv.length) throw new Error("参数 --engine 缺少取值（仅支持 agy | codex）");
      engine = argv[++i];
    } else if (a.startsWith("--engine=")) {
      hasEngineFlag = true;
      engine = a.slice("--engine=".length);
    } else if (a === "--help" || a === "-h") {
      return { help: true, ...resolveChangelogConfig("agy", rootDir) };
    } else {
      throw new Error(`未知参数：${a}`);
    }
  }
  const resolved = hasEngineFlag ? (engine ?? "") : (env.ENGINE || env.APP_ENGINE || "agy");
  return { help: false, ...resolveChangelogConfig(resolved, rootDir) };
}

const cmpVer = (a, b) => {
  const x = a.split(/[.-]/).map(Number), y = b.split(/[.-]/).map(Number);
  for (let i = 0; i < Math.max(x.length, y.length); i++) { const d = (x[i] || 0) - (y[i] || 0); if (d) return d; }
  return 0;
};
// 去掉某个三级小节（到下一个同级或更高的标题、或分隔线为止）
const dropSec = (md, names) => md.replace(new RegExp(`^### (?:${names.join("|")})\\s*\\n[\\s\\S]*?(?=^#{1,3} |^-{3,}\\s*$|(?![\\s\\S]))`, "gm"), "");
const tidy = (md) => md.replace(/\r/g, "").replace(/\n{3,}/g, "\n\n").trim();

export function splitReleaseBody(body, opts = {}) {
  const b = String(body || "").replace(/\r/g, "").replace(/^\*\*简体中文\*\*[^\n]*\n+/, "");
  const [zh, en = ""] = b.split(/\n-{3,}\s*\n+## English[^\n]*\n/);
  const isCodex = String(opts?.engine || "").trim().toLowerCase() === "codex";
  const zhDrop = isCodex ? ["安装", "校验"] : ["安装"];
  const enDrop = isCodex ? ["Install", "Verification"] : ["Install"];
  return { zh: tidy(dropSec(zh, zhDrop)), en: tidy(dropSec(en || zh, enDrop)) };
}

// 日期按本机时区：GitHub 给的是 UTC，北京时间早上发的版会差一天，和包里自带的那版对不上
const ymd = (d) => [d.getFullYear(), d.getMonth() + 1, d.getDate()].map((n) => String(n).padStart(2, "0")).join("-");

export function mergeChangelogLanguage({ existingEntries = [], releasedEntries = null, whatsnewDir, lang, today = ymd(new Date()) }) {
  const existingRel = Array.isArray(existingEntries) ? existingEntries.filter((x) => x && x.v && !x.pre) : [];
  const byVer = new Map();
  // 保留本地既有的历史已发布版本（独立迁移新仓库后，新仓 Releases 仅从迁后版本起步，避免丢失历史记录）
  for (const x of existingRel) byVer.set(x.v, x);
  if (Array.isArray(releasedEntries)) {
    for (const x of releasedEntries) byVer.set(x.v, x);
  }
  const rel = [...byVer.values()];
  const top = rel.reduce((m, x) => (cmpVer(x.v, m) > 0 ? x.v : m), "0");
  const fresh = [];
  for (const f of whatsnewDir && fs.existsSync(whatsnewDir) ? fs.readdirSync(whatsnewDir) : []) {
    const m = f.match(/^v(\d+\.\d+\.\d+)\.(zh|en)\.md$/);
    if (!m || m[2] !== lang || cmpVer(m[1], top) <= 0) continue;
    fresh.push({ v: m[1], date: today, pre: 1, md: tidy(fs.readFileSync(path.join(whatsnewDir, f), "utf8")) });
  }
  return {
    all: [...fresh, ...rel].sort((a, b) => cmpVer(b.v, a.v)),
    freshCount: fresh.length,
  };
}

async function fetchGithubReleases(repo, userAgent) {
  const tokenFile = [
    process.env.TOKEN,
    path.join(process.env.BLDTOOLS || path.join(process.env.HOME || "", ".bldtools"), "gh-token-HachiNeo"),
  ].find((p) => p && fs.existsSync(p));
  const token = (process.env.GH_TOKEN || process.env.GITHUB_TOKEN || (tokenFile ? fs.readFileSync(tokenFile, "utf8") : "")).trim();
  const headers = {
    accept: "application/vnd.github+json",
    "x-github-api-version": "2022-11-28",
    "user-agent": userAgent,
    ...(token ? { authorization: "Bearer " + token } : {}),
  };
  const all = [];
  let url = `https://api.github.com/repos/${repo}/releases?per_page=100`;
  for (let page = 0; page < 20 && url; page++) {
    const r = await fetch(url, { headers, signal: AbortSignal.timeout(30000) });
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    const batch = await r.json();
    if (!Array.isArray(batch)) break;
    all.push(...batch);
    const link = r.headers.get("link") || "";
    const next = link.match(/<([^>]+)>;\s*rel="next"/);
    url = next ? next[1] : "";
  }
  return all;
}

async function main() {
  let cfg;
  try {
    cfg = parseChangelogArgs(process.argv.slice(2));
  } catch (e) {
    console.error(`✗ ${e.message}`);
    process.exit(2);
  }
  if (cfg.help) {
    console.log("用法: node scripts/changelog.mjs [--engine agy|codex]");
    process.exit(0);
  }

  let released = null;
  try {
    let list;
    try {
      // 每条 Release 一行 JSON。以前把各页的数组用正则 ][ → , 拼起来：正文里写了 [文字][引用] 这种 Markdown 就被拼坏了
      const raw = execFileSync(
        "gh",
        ["api", "--paginate", `repos/${cfg.repo}/releases?per_page=100`, "--jq", ".[] | {tag_name, prerelease, draft, published_at, created_at, body}"],
        { encoding: "utf8", maxBuffer: 64 << 20, stdio: ["ignore", "pipe", "pipe"] },
      );
      list = raw.split("\n").filter((l) => l.trim()).map((l) => JSON.parse(l));
    } catch {
      /* gh CLI 不可用或未登录，回落 HTTPS API 拉取 */
      list = await fetchGithubReleases(cfg.repo, cfg.userAgent);
    }
    released = { zh: [], en: [] };
    for (const r of list) {
      if (!/^v\d+\.\d+\.\d+$/.test(r.tag_name) || r.prerelease || r.draft) continue;
      const v = r.tag_name.slice(1), date = ymd(new Date(r.published_at || r.created_at)), s = splitReleaseBody(r.body || "", { engine: cfg.engine });
      released.zh.push({ v, date, md: s.zh });
      released.en.push({ v, date, md: s.en });
    }
    console.log(`  GitHub (${cfg.repo})：${released.zh.length} 个版本`);
  } catch (e) {
    console.log(`  ⚠ 拉不到 ${cfg.repo} GitHub Releases，沿用上次生成的：` + String(e.message || e).split("\n")[0]);
  }

  const today = ymd(new Date());
  fs.mkdirSync(cfg.outDir, { recursive: true });
  for (const lang of ["zh", "en"]) {
    const file = path.join(cfg.outDir, lang + ".json");
    let existing = [];
    try {
      existing = JSON.parse(fs.readFileSync(file, "utf8"));
    } catch {
      /* 首次生成或旧文件缺失时视为空数组 */
    }
    const { all, freshCount } = mergeChangelogLanguage({
      existingEntries: existing,
      releasedEntries: released ? released[lang] : null,
      whatsnewDir: cfg.whatsnewDir,
      lang,
      today,
    });
    fs.writeFileSync(file, JSON.stringify(all) + "\n");
    console.log(`  ✓ ${path.relative(ROOT, file)}  ${all.length} 版（未发布 ${freshCount}）  ${(fs.statSync(file).size / 1024).toFixed(0)} KB`);
  }
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isMain) {
  await main();
}
