#!/usr/bin/env node
// ─────────────────────────────────────────────────────────────────────
//  releases-feed.mjs —— 生成并用 HachiNeo ed25519 私钥签名静态发布清单
//
//  用途：为 UpdateFeed.java 提供 raw.githubusercontent.com 静态兜底源
//  （不吃 api.github.com 60 次/小时未登录 IP 限流），格式与 Updater 兼容：
//    { v: 1, repo: "chenshi723/hachineo", updated: "...", releases: [...] }
//
//  用法：
//    node scripts/releases-feed.mjs --dry                         演练：拉取、裁剪、签名并自验，不落盘不推送
//    node scripts/releases-feed.mjs                               写入 releases/releases.json 与 .sig
//    node scripts/releases-feed.mjs --publish-public              写本地并同步推送至公开仓 main 分支
//    node scripts/releases-feed.mjs --repo <owner/repo>           指定目标公开仓（默认 chenshi723/hachineo；非默认仓未传 --out-dir 时写到 $TMPDIR，绝不污染本仓 releases/）
//    node scripts/releases-feed.mjs --out-dir <dir>               指定本地输出目录
//    node scripts/releases-feed.mjs --input <file>                使用本地 releases JSON 替代 gh api 拉取
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
export const DEFAULT_REPO = "chenshi723/hachineo";
const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
const KEYFILE = process.env.INDEX_SIGNING_KEY_FILE
  || path.join(process.env.BLDTOOLS || path.join(process.env.HOME || "", ".bldtools"), "hachineo-ed25519.pem");
const APP_TAG_RE = /^v\d+(?:\.\d+)*(?:-[0-9A-Za-z.+-]+)?$/;
export const APP_ASSET_NAMES = new Set(["hachineo.apk", "hachineo-36.apk", "codnexture.apk", "codnexture-36.apk"]);

const die = (msg) => { console.error("✗ " + msg); process.exit(1); };

export function validateRepo(repo) {
  if (typeof repo !== "string" || !REPO_RE.test(repo)) {
    throw new Error(`非法 --repo 格式：${repo}（应为 owner/repo）`);
  }
  const [owner, name] = repo.split("/");
  if (owner === "." || owner === ".." || name === "." || name === "..") {
    throw new Error(`非法 --repo 格式：${repo}（不能包含 . 或 .. 段）`);
  }
  return repo;
}

export function resolveOutDir(repo, outDirOpt, rootDir = ROOT, tmpDir = process.env.TMPDIR || os.tmpdir()) {
  if (outDirOpt !== undefined) {
    if (!String(outDirOpt).trim()) throw new Error("参数 --out-dir 不能为空");
    return path.resolve(outDirOpt);
  }
  if (repo === DEFAULT_REPO) return path.join(rootDir, "releases");
  return path.join(tmpDir, `releases-feed-${repo.replace("/", "_")}`);
}

export function parseFeedArgs(rawArgv) {
  const argv = [...rawArgv];
  const hasFlag = (k) => { const i = argv.indexOf(k); if (i >= 0) { argv.splice(i, 1); return true; } return false; };
  const getOpt = (k) => {
    for (let i = 0; i < argv.length; i++) {
      if (argv[i] === k) {
        if (i + 1 >= argv.length) throw new Error(`参数 ${k} 缺少取值`);
        return argv.splice(i, 2)[1];
      }
      if (argv[i].startsWith(k + "=")) {
        return argv.splice(i, 1)[0].slice(k.length + 1);
      }
    }
    return undefined;
  };
  const dry = hasFlag("--dry");
  const publishPublic = hasFlag("--publish-public");
  const inputFile = getOpt("--input");
  const repoOpt = getOpt("--repo");
  const outDirOpt = getOpt("--out-dir");
  if (argv.length > 0) throw new Error(`未知参数：${argv.join(" ")}`);
  const repo = validateRepo(repoOpt === undefined ? DEFAULT_REPO : repoOpt);
  return { dry, publishPublic, inputFile, repo, outDirOpt };
}

async function readRawReleases(inputFile, ghToken, repo = DEFAULT_REPO) {
  if (inputFile) {
    return JSON.parse(fs.readFileSync(path.resolve(inputFile), "utf8"));
  }
  try {
    const out = execFileSync("gh", ["api", `repos/${repo}/releases?per_page=30`], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
    return JSON.parse(out);
  } catch (e) {
    if (e?.code !== "ENOENT") {
      // gh 存在但调用失败时，若未配置 token 仍尝试匿名 fetch 公开仓库
      if (!ghToken) console.warn("⚠ gh api 失败，改用 HTTPS 拉取公开 releases：", e.message);
    }
  }
  const headers = {
    Accept: "application/vnd.github+json",
    "User-Agent": "HachiNeo",
    ...(ghToken ? { Authorization: `Bearer ${ghToken}` } : {}),
  };
  const r = await fetch(`https://api.github.com/repos/${repo}/releases?per_page=30`, {
    headers,
    signal: AbortSignal.timeout(20000),
  });
  if (!r.ok) throw new Error(`拉取 ${repo} releases 失败：HTTP ${r.status}`);
  return await r.json();
}

export function compactReleases(rawList) {
  if (!Array.isArray(rawList)) throw new Error("releases 输入必须是 JSON 数组");
  const out = [];
  for (const r of rawList) {
    if (!r || r.draft) continue;
    const tag = String(r.tag_name || "").trim();
    if (!tag) continue;
    const isApp = APP_TAG_RE.test(tag);
    const isDevkit = tag.startsWith("devkit-");
    if (!isApp && !isDevkit) continue;
    const assets = isApp && Array.isArray(r.assets)
      ? r.assets
          .filter((a) => a && APP_ASSET_NAMES.has(String(a.name || "")))
          .map((a) => ({
            name: String(a.name),
            size: Number(a.size) || 0,
            digest: String(a.digest || ""),
            browser_download_url: String(a.browser_download_url || ""),
          }))
      : [];
    out.push({
      tag_name: tag,
      draft: false,
      prerelease: Boolean(r.prerelease),
      assets,
    });
  }
  return out;
}

function loadAppPublicKey() {
  const noticesSrc = fs.readFileSync(path.join(ROOT, "gateway/gw/notices.mjs"), "utf8");
  const m = /-----BEGIN PUBLIC KEY-----\\n([A-Za-z0-9+/=]+)\\n/.exec(noticesSrc);
  if (!m) die("在 gateway/gw/notices.mjs 里找不到公钥");
  const pub = crypto.createPublicKey(`-----BEGIN PUBLIC KEY-----\n${m[1]}\n-----END PUBLIC KEY-----\n`);
  const javaSrc = fs.readFileSync(path.join(ROOT, "android/java/ha/chi/neo/Ed25519.java"), "utf8");
  const jm = /INDEX_PUBKEY_B64\s*=\s*"([A-Za-z0-9+/=]+)"/.exec(javaSrc);
  if (!jm) die("在 android/java/ha/chi/neo/Ed25519.java 里找不到 INDEX_PUBKEY_B64");
  const rawPub = pub.export({ type: "spki", format: "der" }).subarray(-32).toString("base64");
  if (rawPub !== jm[1]) die("notices.mjs 与 Ed25519.java 公钥不一致");
  return pub;
}

async function upsertPublicFile(relPath, contentBuf, message, ghToken, repo = DEFAULT_REPO) {
  let sha = null;
  const useGh = (() => {
    try { execFileSync("gh", ["--version"], { stdio: "ignore" }); return true; }
    catch { return false; }
  })();
  if (useGh) {
    try {
      const existing = JSON.parse(execFileSync("gh", ["api", `repos/${repo}/contents/${relPath}`], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }));
      if (existing && existing.sha) sha = existing.sha;
    } catch {
      // 文件首次创建时 GET 返回 404，跳过 sha 直接新建
    }
    const payload = {
      message,
      content: contentBuf.toString("base64"),
      branch: "main",
      ...(sha ? { sha } : {}),
    };
    execFileSync(
      "gh",
      ["api", "--method", "PUT", `repos/${repo}/contents/${relPath}`, "--input", "-"],
      { input: JSON.stringify(payload), encoding: "utf8", stdio: ["pipe", "pipe", "inherit"] },
    );
    return;
  }
  if (!ghToken) die("推送公开仓需要安装 gh CLI 或设置 GH_TOKEN / GITHUB_TOKEN 环境变量");
  const headers = {
    Accept: "application/vnd.github+json",
    Authorization: `Bearer ${ghToken}`,
    "User-Agent": "HachiNeo",
  };
  const getRes = await fetch(`https://api.github.com/repos/${repo}/contents/${relPath}`, { headers, signal: AbortSignal.timeout(20000) });
  if (getRes.ok) {
    const existing = await getRes.json();
    if (existing && existing.sha) sha = existing.sha;
  }
  const putRes = await fetch(`https://api.github.com/repos/${repo}/contents/${relPath}`, {
    method: "PUT",
    headers: { ...headers, "Content-Type": "application/json" },
    body: JSON.stringify({ message, content: contentBuf.toString("base64"), branch: "main", ...(sha ? { sha } : {}) }),
    signal: AbortSignal.timeout(20000),
  });
  if (!putRes.ok) die(`推送 ${repo}/${relPath} 失败：HTTP ${putRes.status} ${await putRes.text()}`);
}

async function main() {
  const { dry, publishPublic, inputFile, repo, outDirOpt } = parseFeedArgs(process.argv.slice(2));
  const ghToken = process.env.GH_TOKEN || process.env.GITHUB_TOKEN || "";

  const releases = compactReleases(await readRawReleases(inputFile, ghToken, repo));
  const payload = {
    v: 1,
    repo,
    updated: new Date().toISOString(),
    releases,
  };
  const body = Buffer.from(JSON.stringify(payload, null, 1) + "\n", "utf8");
  if (!fs.existsSync(KEYFILE)) die(`找不到签名私钥：${KEYFILE}`);
  const privKey = crypto.createPrivateKey(fs.readFileSync(KEYFILE, "utf8"));
  const sig = crypto.sign(null, body, privKey).toString("base64");
  const pubKey = loadAppPublicKey();
  if (!crypto.verify(null, body, pubKey, Buffer.from(sig, "base64"))) {
    die("签出的签名与 App 内置公钥对不上");
  }

  if (dry) {
    console.log(body.toString("utf8"));
    console.log(`✓ 静态清单签名自验通过（${releases.length} 条 release，repo=${repo}，--dry 不写盘不推送）`);
    process.exit(0);
  }

  const outDir = resolveOutDir(repo, outDirOpt);
  fs.mkdirSync(outDir, { recursive: true });
  const outJson = path.join(outDir, "releases.json");
  const outSig = path.join(outDir, "releases.json.sig");
  fs.writeFileSync(outJson, body);
  fs.writeFileSync(outSig, sig + "\n", "utf8");
  if (outDir === path.join(ROOT, "releases")) {
    console.log(`✓ 已写入 releases/releases.json 与 .sig（${releases.length} 条 release，自验通过）`);
  } else {
    console.log(`✓ 已写入 ${outJson} 与 .sig（${releases.length} 条 release，repo=${repo}，自验通过）`);
  }

  if (publishPublic) {
    const msg = `chore(releases): update signed static release feed (${releases.length} releases)`;
    await upsertPublicFile("releases/releases.json.sig", Buffer.from(sig + "\n", "utf8"), msg, ghToken, repo);
    await upsertPublicFile("releases/releases.json", body, msg, ghToken, repo);
    console.log(`✓ 已推送签名静态清单至 https://raw.githubusercontent.com/${repo}/main/releases/releases.json`);
  }
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isMain) {
  main().catch((e) => die(e?.message || String(e)));
}
