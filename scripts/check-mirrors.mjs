#!/usr/bin/env node
// 核对 HachiNeo / Codnexture 双仓发布物是否齐全：
// - chenshi723/hachineo/releases/latest（hachineo.apk + hachineo-36.apk）及其签名静态清单 releases/releases.json(.sig)
// - chenshi723/codnexture/releases/latest（codnexture.apk + codnexture-36.apk）及其签名静态清单 releases/releases.json(.sig)
// - agy 官方 manifest、Codex 16KB manifest（404 只警告）、预置组件索引（404 只警告）
// 只读，不验签（验签由客户端和生成器负责），用来发版前或出问题时快速看一眼。用法：node scripts/check-mirrors.mjs
import path from "node:path";
import { fileURLToPath } from "node:url";

export const APK_ASSET_RE = /^(hachineo|codnexture)(-36)?\.apk$/i;
export const CODEX_MANIFEST_URL = "https://github.com/chenshi723/codex-android-16k/releases/latest/download/manifest.json";

export const RELEASE_REPOS = Object.freeze([
  Object.freeze({
    engine: "agy",
    label: "HachiNeo",
    repo: "chenshi723/hachineo",
    expectedAssets: Object.freeze(["hachineo.apk", "hachineo-36.apk"]),
    latestApiUrl: "https://api.github.com/repos/chenshi723/hachineo/releases/latest",
    feedJsonUrl: "https://raw.githubusercontent.com/chenshi723/hachineo/main/releases/releases.json",
    feedSigUrl: "https://raw.githubusercontent.com/chenshi723/hachineo/main/releases/releases.json.sig",
  }),
  Object.freeze({
    engine: "codex",
    label: "Codnexture",
    repo: "chenshi723/codnexture",
    expectedAssets: Object.freeze(["codnexture.apk", "codnexture-36.apk"]),
    latestApiUrl: "https://api.github.com/repos/chenshi723/codnexture/releases/latest",
    feedJsonUrl: "https://raw.githubusercontent.com/chenshi723/codnexture/main/releases/releases.json",
    feedSigUrl: "https://raw.githubusercontent.com/chenshi723/codnexture/main/releases/releases.json.sig",
  }),
]);

export function classifyReleaseApkAssets(assets) {
  const matched = (Array.isArray(assets) ? assets : []).filter((x) => x && APK_ASSET_RE.test(String(x.name || "")));
  const foundNames = new Set(matched.map((a) => String(a.name).toLowerCase()));
  const missingHachineo = ["hachineo.apk", "hachineo-36.apk"].filter((n) => !foundNames.has(n));
  const missingCodnexture = ["codnexture.apk", "codnexture-36.apk"].filter((n) => !foundNames.has(n));
  return { matched, missingHachineo, missingCodnexture };
}

export function classifyRepoReleaseAssets(assets, expectedAssets) {
  const wantSet = new Set((Array.isArray(expectedAssets) ? expectedAssets : []).map((n) => String(n).toLowerCase()));
  const matched = (Array.isArray(assets) ? assets : []).filter((x) => {
    const name = String(x?.name || "");
    return APK_ASSET_RE.test(name) && wantSet.has(name.toLowerCase());
  });
  const foundNames = new Set(matched.map((a) => String(a.name).toLowerCase()));
  const missing = [...wantSet].filter((n) => !foundNames.has(n));
  return { matched, missing };
}

export function validateSignedFeedPayload(jsonText, sigText, expectedRepo) {
  let parsed;
  try {
    parsed = JSON.parse(String(jsonText || ""));
  } catch (e) {
    return { ok: false, reason: `releases.json 解析失败：${e.message}` };
  }
  if (!parsed || typeof parsed !== "object" || parsed.v !== 1) {
    return { ok: false, reason: `releases.json 版本字段非法：${parsed?.v}` };
  }
  if (parsed.repo !== expectedRepo) {
    return { ok: false, reason: `releases.json repo 为 ${parsed.repo}，期望 ${expectedRepo}` };
  }
  if (!Array.isArray(parsed.releases)) {
    return { ok: false, reason: "releases.json 缺少 releases 数组" };
  }
  const sig = String(sigText || "").trim();
  if (!sig || !/^[A-Za-z0-9+/=]+$/.test(sig)) {
    return { ok: false, reason: "releases.json.sig 缺少合法 Base64 签名" };
  }
  const sigBytes = Buffer.from(sig, "base64");
  if (sigBytes.length !== 64) {
    return { ok: false, reason: `releases.json.sig Ed25519 长度异常（${sigBytes.length} 字节，应为 64）` };
  }
  return { ok: true, count: parsed.releases.length };
}

const get = async (url, method = "GET") => {
  const r = await fetch(url, { method, signal: AbortSignal.timeout(30000) });
  if (!r.ok) throw new Error(`${r.status} ${url}`);
  return r;
};

async function main() {
  let bad = 0;

  // 双仓最新正式版 APK 与签名静态发布清单（HachiNeo + Codnexture）
  for (const target of RELEASE_REPOS) {
    try {
      const rel = await (await get(target.latestApiUrl)).json();
      const { matched: want, missing } = classifyRepoReleaseAssets(rel.assets, target.expectedAssets);
      if (missing.length) {
        bad++;
        console.log(`✗ ${target.label} (${target.repo}) ${rel.tag_name}：缺 ${missing.join(" / ")}（已找到：${want.map((a) => a.name).join(" ") || "（无）"}）`);
      }
      for (const a of want) {
        const len = await get(a.browser_download_url, "HEAD").then((r) => +r.headers.get("content-length"), () => 0);
        const ok = len === a.size;
        if (!ok) bad++;
        console.log(`${ok ? "✓" : "✗"} ${target.label} ${rel.tag_name} ${a.name}：GitHub ${a.size} / 直链 ${len}`);
      }
    } catch (e) {
      bad++;
      console.log(`✗ ${target.label} (${target.repo}) APK：${e.message}`);
    }

    try {
      const [jsonRes, sigRes] = await Promise.all([get(target.feedJsonUrl), get(target.feedSigUrl)]);
      const [jsonText, sigText] = await Promise.all([jsonRes.text(), sigRes.text()]);
      const check = validateSignedFeedPayload(jsonText, sigText, target.repo);
      if (!check.ok) {
        bad++;
        console.log(`✗ ${target.label} (${target.repo}) 静态发布清单：${check.reason}`);
      } else {
        console.log(`✓ ${target.label} (${target.repo}) 静态发布清单：${check.count} 条 release + 64B .sig`);
      }
    } catch (e) {
      bad++;
      console.log(`✗ ${target.label} (${target.repo}) 静态发布清单：${e.message}`);
    }
  }

  // agy 官方 manifest：App 的 --check 拿它当 latest 来源，要能取到、里面要有能解析的版本号
  try {
    const m = await (await get("https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json")).json();
    const v = String(m.version || m.latest || m.tag || "").replace(/^v/, "");
    const ok = /^\d+\.\d+\.\d+/.test(v);
    if (!ok) bad++;
    console.log(`${ok ? "✓" : "✗"} agy manifest：${ok ? "版本 " + v : "没有可解析的版本号：" + JSON.stringify(m).slice(0, 120)}`);
  } catch (e) { bad++; console.log(`✗ agy manifest：${e.message}`); }

  // Codex 16KB manifest：404 只是“还没发布”，警告，不算失败
  try {
    const r = await fetch(CODEX_MANIFEST_URL, { signal: AbortSignal.timeout(30000) });
    if (r.status === 404) console.log("⚠ codex 16KB manifest：尚未发布（需发布方补 codex-android-16k Release），跳过");
    else if (!r.ok) { bad++; console.log(`✗ codex 16KB manifest：HTTP ${r.status}`); }
    else {
      const m = await r.json();
      const v = String(m.version || m.tag || m.codex_version || "").trim().replace(/^v/, "");
      const asset = String(m.asset || m.assetName || m.file || m.zst_filename || "").trim();
      const ok = Boolean(v && asset);
      if (!ok) bad++;
      console.log(`${ok ? "✓" : "✗"} codex 16KB manifest：${ok ? `版本 ${v} (${asset})` : "缺少有效 version / asset：" + JSON.stringify(m).slice(0, 120)}`);
    }
  } catch (e) { bad++; console.log(`✗ codex 16KB manifest：${e.message}`); }

  // 预置组件索引：404 只是“还没发布”，警告，不算失败
  try {
    const r = await fetch("https://github.com/chenshi723/hachineo/releases/download/components/components.json", { signal: AbortSignal.timeout(30000) });
    if (r.status === 404) console.log("⚠ 预置组件索引：尚未发布（需发布方补 components Release），跳过");
    else if (!r.ok) { bad++; console.log(`✗ 预置组件索引：HTTP ${r.status}`); }
    else {
      const j = await r.json();
      const comps = Array.isArray(j.components) ? j.components : Object.entries(j.components || {}).map(([id, c]) => ({ id, ...c }));
      let n = 0, miss = 0;
      for (const c of comps) for (const b of c.builds || []) {
        const asset = b.asset || String(b.url || "").split("/").pop();
        if (!/^https:\/\/github\.com\//.test(b.url || "") || !(b.bytes > 0)) continue;
        n++;
        try {
          const len = +(await get(b.url, "HEAD")).headers.get("content-length");
          if (len !== b.bytes) throw new Error(`大小 ${len} ≠ ${b.bytes}`);
        } catch (e) { miss++; console.log(`✗ ${c.id}/${asset}：${e.message}`); }
      }
      if (miss) bad++;
      console.log(`${miss ? "✗" : "✓"} 预置组件包：${n - miss}/${n}（${comps.length} 个组件）`);
    }
  } catch (e) { bad++; console.log(`✗ 预置组件索引：${e.message}`); }
  process.exit(bad ? 1 : 0);
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isMain) {
  await main();
}
