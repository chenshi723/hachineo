import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFile } from "node:child_process";
import { LAST_LANG, PREFIX, log, tr, tz } from "./config.mjs";
import { toolEnv } from "./claude.mjs";
import { modulesInfo, modulesMissingFor } from "./module-catalog.mjs";
import { writeAtomic } from "./statefile.mjs";
import {
  COMP_DIR,
  RETIRED_COMPONENTS,
  UPSTREAM_PKG,
  compOlder,
  compVerCmp,
  devkitIdentity,
  ownPkgId,
  readSmall,
} from "./comp-store.mjs";

// 索引签名公钥（ed25519）：每份索引旁边都有 <索引>.sig（对原始字节的签名，base64），验不过整份不用。
const COMP_INDEX_PUBKEY = crypto.createPublicKey(
  "-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEA4u1V3UuRVZgXwqXXQaQIBaefPf2PCGqKqvsna9Pgzzs=\n-----END PUBLIC KEY-----\n");

// 只限某家 GPU 的组件：needs.gpu 写 "adreno" 或 "mali"
const GPU_NODE = { adreno: "/dev/kgsl-3d0", mali: "/dev/mali0" };

function compFetch(src, quick) {
  // quick：拉索引用——连不上 8 秒就放弃、只重试一次，好尽快换镜像
  const t = quick ? ["--connect-timeout", "8", "--max-time", "20", "--retry", "1"] : ["--max-time", "30", "--retry", "2"];
  return new Promise((resolve, reject) => {
    execFile(path.join(PREFIX, "bin", "curl"), ["-fsSL", ...t, src],
      { env: toolEnv(), maxBuffer: 4 << 20, encoding: "buffer" },
      (e, so, se) => (e ? reject(new Error(String(se || e.message).trim().slice(0, 200))) : resolve(so)));
  });
}

/** 两个来源合并：预置在前，社区在后；id 撞了以预置为准。 */
function compMerge(got) {
  const components = {};
  for (const g of got) {
    if (g.e) continue;
    for (const [id, e] of Object.entries(g.d.components || {})) if (!components[id]) components[id] = { ...e, source: g.source, signed: g.d.signed };
  }
  return components;
}

/** 当前工具包（全部已装与可装模块）包含的底座包集合；非模块化工具包或未读到 modules.json 时返回 null */
function devkitAllPackages() {
  const mj = modulesInfo();
  if (!mj || !Array.isArray(mj.modules)) return null;
  const pkgs = new Set();
  for (const m of mj.modules) for (const p of m.packages || []) if (p && p.name) pkgs.add(p.name);
  return pkgs.size ? pkgs : null;
}

function isUpstreamCompatBuild(b) {
  if (!b || typeof b !== "object") return false;
  if (b.compat === true) return true;
  const u = String(b.url || "");
  return /^https:\/\/github\.com\/greyoak111\/cccodroid(?:-components)?\//.test(u) ||
    /^https:\/\/(?:dl\.)?cccodroid\.net\/components\//.test(u);
}

export const compUnsupported = (e) => {
  const g = e && e.needs && e.needs.gpu;
  return GPU_NODE[g] && !fs.existsSync(GPU_NODE[g]) ? g : "";
};

export const compName = (rid, comps) => (comps[rid] && comps[rid].name) || { zh: rid, en: rid };

export const allowUnsigned = () => process.env.CCAPP_COMPONENTS_ALLOW_UNSIGNED === "1";

/**
 * 创建组件索引、签名校验、磁盘缓存、构建筛选与列表组装控制器。
 * env 由门面模块求值时快照传入，保证 `?i=` 重载时重新读取环境变量且清空内存缓存。
 */
export function createCompIndex({ env, store, jobs, getCache, setCache }) {
  const COMP_INDEX = env.indexUrl;
  const COMP_COMMUNITY_INDEX = env.communityUrl;
  const COMP_INDEX_MIRROR = env.mirror;
  const COMP_MIRROR_BASE = env.mirrorBase;
  const COMP_MIRROR_HOST = (() => {
    try { return COMP_MIRROR_BASE ? new URL(COMP_MIRROR_BASE).host : ""; }
    catch { return ""; }
  })();

  let compIndexRaw = null;
  let compIndexViaMirror = {};
  let compIndexInflight = null;
  let compMirrorFirst = false;

  const compCacheFile = () => COMP_DIR && path.join(COMP_DIR, "index.cache");

  async function compFetchIndex(src, mirror) {
    let body;
    const preferMirror = mirror && Date.now() - (compIndexViaMirror[mirror] || 0) < 24 * 3600e3;
    const order = preferMirror ? [mirror, src] : [src, mirror].filter(Boolean);
    let first;
    for (const u of order) {
      try { body = await compFetch(u, true); src = u; break; }
      catch (e) { first = first || e; }
    }
    if (body === undefined) throw first;
    if (mirror) {
      if ((src === mirror) !== !!compIndexViaMirror[mirror]) {
        log(src === mirror ? `组件索引改用镜像：${mirror}` : `组件索引回到主地址：${order.find((u) => u !== mirror)}`);
      }
      if (src !== mirror) delete compIndexViaMirror[mirror];
      else if (!preferMirror) compIndexViaMirror[mirror] = Date.now();
    }
    let sig = null;
    try {
      sig = Buffer.from(String(await compFetch(src + ".sig", true)).trim(), "base64");
    } catch (err) {
      log(`[comp] 拉取索引签名失败（${src}.sig）：${err?.message || err}`);
    }
    const ok = sig && sig.length === 64 && crypto.verify(null, body, COMP_INDEX_PUBKEY, sig);
    if (!ok && !allowUnsigned()) throw new Error(sig ? tz("索引签名不对，已拒绝") : tz("索引没有签名，已拒绝"));
    const parsed = JSON.parse(String(body));
    // 原始正文与签名一起带回去：磁盘缓存要按它们复核（195-V.3）
    return { ...parsed, signed: !!ok, _raw: String(body), _sig: sig && sig.length === 64 ? sig.toString("base64") : "" };
  }

  function compLoadDiskCache() {
    if (getCache().data || !compCacheFile()) return;
    try {
      const t = readSmall(compCacheFile()); if (t == null) return;
      const c = JSON.parse(t);
      const via = c && c.viaMirror && typeof c.viaMirror === "object" ? c.viaMirror : {};
      if (c && c.sources && typeof c.sources === "object") {
        const got = [], raw = {};
        let rejected = false;
        for (const source of ["preset", "community"]) {
          const v = c.sources[source];
          if (!v || typeof v.body !== "string" || !v.body) continue;
          let ok = false;
          try {
            const sig = v.sig ? Buffer.from(String(v.sig), "base64") : null;
            ok = !!(sig && sig.length === 64 && crypto.verify(null, Buffer.from(v.body), COMP_INDEX_PUBKEY, sig));
          } catch (err) {
            log(`[comp] 校验磁盘缓存签名异常（${source}）：${err?.message || err}`);
          }
          if (!ok && !allowUnsigned()) { rejected = true; continue; }
          let parsed = null;
          try { parsed = JSON.parse(v.body); } catch { rejected = true; continue; }
          if (!parsed || typeof parsed !== "object" || !parsed.components) { rejected = true; continue; }
          got.push({ source, d: { components: parsed.components, signed: ok } });
          raw[source] = { body: v.body, sig: v.sig ? String(v.sig) : "" };
        }
        if (got.length) {
          setCache({ at: rejected ? 0 : c.at || 0, data: { components: compMerge(got) }, error: "" });
          compIndexRaw = raw;
          compIndexViaMirror = via;
        }
        return;
      }
      if (c && c.data && c.data.components) {
        // 旧格式缓存（0.6.10 之前写的）：signed 一律 false，at 置 0
        const components = {};
        for (const [id, e] of Object.entries(c.data.components)) components[id] = { ...e, signed: false };
        setCache({ at: 0, data: { components }, error: "" });
        compIndexRaw = null;
        compIndexViaMirror = via;
      }
    } catch (err) {
      log(`[comp] 读取索引磁盘缓存失败：${err?.message || err}`);
    }
  }

  function compSaveDiskCache() {
    const cache = getCache();
    if (!compCacheFile() || !cache.data) return;
    writeAtomic(compCacheFile(), JSON.stringify({ at: cache.at, viaMirror: compIndexViaMirror, sources: compIndexRaw || {} }));
  }

  async function compIndexFetch() {
    const local = process.env.CCAPP_COMPONENTS_USE_LOCAL_INDEX === "1" && process.env.CCAPP_SHARED && COMP_DIR &&
      path.join(process.env.CCAPP_SHARED, "components", "components.json");
    const sources = [
      { source: "preset", url: local && fs.existsSync(local) ? "file://" + local : COMP_INDEX },
      { source: "community", url: COMP_COMMUNITY_INDEX },
    ].filter((s) => s.url);
    const got = await Promise.all(sources.map((s) => compFetchIndex(s.url, s.url.startsWith("file://") ? null : COMP_INDEX_MIRROR[s.source]).then((d) => ({ ...s, d }), (e) => ({ ...s, e }))));
    const components = compMerge(got), errors = [];
    for (const g of got) if (g.e) errors.push(`${g.source}: ${g.e.message}`);
    const cur = getCache();
    const prev = (cur.data && cur.data.components) || {};
    for (const g of got) if (g.e) for (const [id, e] of Object.entries(prev)) if (e.source === g.source && !components[id]) components[id] = e;
    const anyOk = got.some((g) => !g.e);
    setCache(anyOk || !cur.data
      ? { at: errors.length ? Date.now() - 9 * 60e3 : Date.now(), data: { components }, error: errors.join("；") }
      : { at: Date.now() - 9 * 60e3, data: cur.data, error: errors.join("；") });
    if (anyOk) {
      const raw = {};
      for (const g of got) if (!g.e && g.d._raw) raw[g.source] = { body: g.d._raw, sig: g.d._sig || "" };
      compIndexRaw = raw;
      compSaveDiskCache();
    }
    return getCache();
  }

  async function compIndex(force) {
    const maxAge = typeof force === "number" ? force : force ? -1 : 10 * 60e3;
    compLoadDiskCache();
    const cache = getCache();
    if (cache.data && Date.now() - cache.at < maxAge) return cache;
    if (!compIndexInflight) compIndexInflight = compIndexFetch().finally(() => { compIndexInflight = null; });
    if (cache.data && force !== true) {
      compIndexInflight.catch((err) => log(`[comp] 后台刷新组件索引失败：${err?.message || err}`));
      return { ...cache, refreshing: true };
    }
    return compIndexInflight;
  }

  /** 汇总索引里全部 base → baseTag 的映射 */
  function baseTagMap(comps) {
    const map = new Map();
    const cache = getCache();
    const src = comps || (cache.data && cache.data.components) || {};
    for (const e of Object.values(src)) {
      for (const b of (e && e.builds) || []) {
        if (b && b.base && b.baseTag && !map.has(b.base)) map.set(b.base, b.baseTag);
      }
    }
    return map;
  }

  /** 给当前工具包挑一个构建（优先精确匹配 base，其次挑兼容最新构建） */
  function compBuildFor(entry, dk, comps) {
    const sha = dk && dk.sha256;
    const builds = (entry && entry.builds) || [];
    if (!sha || !builds.length) return null;
    const exact = builds.find((b) => b.base === sha);
    if (exact) return exact;
    const pkg = ownPkgId();
    if (!pkg || pkg === UPSTREAM_PKG) return null;
    const allPkgs = devkitAllPackages();
    const tags = baseTagMap(comps);
    const cands = [];
    for (let i = 0; i < builds.length; i++) {
      const b = builds[i];
      if (!isUpstreamCompatBuild(b)) continue;
      if (allPkgs && Array.isArray(b.baseDeps)) {
        const deps = b.baseDeps.map((d) => (typeof d === "string" ? d : d && d.name)).filter(Boolean);
        if (deps.some((n) => !allPkgs.has(n))) continue;
      }
      cands.push({ b, idx: i, tag: b.baseTag || tags.get(b.base) || "" });
    }
    if (!cands.length) return null;
    cands.sort((x, y) => {
      if (x.tag !== y.tag) {
        if (!x.tag) return 1;
        if (!y.tag) return -1;
        const d = compVerCmp(y.tag.replace(/^devkit-/, ""), x.tag.replace(/^devkit-/, ""));
        if (d) return d;
      }
      if (x.b.version !== y.b.version) {
        const d = compVerCmp(y.b.version || "", x.b.version || "");
        if (d) return d;
      }
      return x.idx - y.idx;
    });
    return { ...cands[0].b, _compat: true };
  }

  function compState(id, entry, dk, comps) {
    const job = jobs.get(id);
    if (job && !job.finished) return job.phase;
    const { rec, bad } = store.compRecordInfo(id);
    if (!rec) {
      if (bad) return "damaged";
      return job && job.error ? "error" : "absent";
    }
    if (rec.state !== "ok") return "damaged";
    if (!dk || rec.base !== dk.sha256) return "outdated";
    for (const b of rec.bin || []) if (!fs.existsSync(path.join(PREFIX, "bin", b))) return "damaged";
    const man = `libexec/devkit/components/${id}/MANIFEST`;
    if ((rec.files || []).includes(man) && !fs.existsSync(path.join(PREFIX, man))) return "damaged";
    const build = entry && compBuildFor(entry, dk, comps);
    if (build && build.sha256 !== rec.sha256 && !compOlder(build, rec)) return "update";
    return "ok";
  }

  const compDepOk = (rid, comps, dk) => ["ok", "update"].includes(compState(rid, comps[rid] || null, dk, comps));

  /** 组件依赖链里由底座提供的包 */
  function compBaseDeps(id, sha, rec) {
    if (rec && Array.isArray(rec.baseDeps)) return rec.baseDeps.filter((d) => typeof d === "string");
    compLoadDiskCache();
    const cache = getCache();
    const e = cache.data && cache.data.components && cache.data.components[id];
    const b = e && (e.builds || []).find((x) => x.sha256 === sha);
    return b && Array.isArray(b.baseDeps) ? b.baseDeps.map((d) => (typeof d === "string" ? d : d.name)) : null;
  }

  async function compList(force) {
    if (!PREFIX) return { supported: false };
    const dk = devkitIdentity();
    const ix = await compIndex(force);
    const comps = (ix.data && ix.data.components) || {};
    const ids = new Set([...Object.keys(comps)].filter((id) => !RETIRED_COMPONENTS.has(id)));
    const recMap = new Map();
    try {
      for (const f of fs.readdirSync(COMP_DIR)) {
        if (!f.endsWith(".json")) continue;
        const cid = f.slice(0, -5);
        if (RETIRED_COMPONENTS.has(cid)) continue;
        ids.add(cid);
        const r = store.compRecord(cid);
        if (r) recMap.set(cid, r);
      }
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[comp] 读取组件记录目录失败：${err?.code || err?.message}`);
    }
    const items = [...ids].map((id) => {
      const e = comps[id] || null, b = e && compBuildFor(e, dk, comps), rec = recMap.get(id) || null, job = jobs.get(id);
      return {
        id, name: e ? e.name : { zh: id, en: id }, desc: e ? e.desc : null,
        version: b ? b.version : null, bytes: b ? b.bytes : 0, installed: b ? b.installed : 0,
        available: !!b, installedVersion: rec ? rec.version : null,
        state: compState(id, e, dk, comps),
        progress: job && !job.finished ? { phase: job.phase, done: job.done, total: job.total, files: !!job.files, via: job.phase === "downloading" ? job.via || "" : "" } : null,
        error: job && job.error ? tr(LAST_LANG, job.error) : "",
        bin: (b && b.bin) || (rec && rec.bin) || [],
        selftest: (b && b.selftest) || "",
        source: e ? e.source : (rec && rec.source) || "", signed: e ? !!e.signed : true,
        verified: e ? e.source === "preset" || !!(b && b.verified) : true,
        license: (e && e.license) || "", homepage: (e && e.homepage) || "", needs: (e && e.needs) || {},
        category: (e && e.category) || "",
        requires: [
          ...((e && e.requires) || (rec && rec.requires) || []).map((rid) => ({ id: rid, name: compName(rid, comps), ok: compDepOk(rid, comps, dk) })),
          ...(b ? modulesMissingFor(b.baseDeps).map((m) => ({ id: "module:" + m.id, name: m.name, ok: false })) : []),
        ],
        usedBy: rec ? store.compUsers(id, dk, recMap).map((rid) => ({ id: rid, name: compName(rid, comps) })) : [],
        unsupported: compUnsupported(e),
      };
    });
    return { supported: true, devkit: dk ? (dk.sha256 || "").slice(0, 12) : null, indexError: ix.error, refreshing: !!ix.refreshing, allowUnsigned: allowUnsigned(), items };
  }

  function compMirrorUrl(b) {
    if (!COMP_MIRROR_BASE) return "";
    const asset = b.asset || String(b.url || "").split("/").pop();
    if (!/^https:\/\/github\.com\//.test(b.url || "") || !/^[\w.+-]+$/.test(asset)) return "";
    return `${COMP_MIRROR_BASE}/${b.source === "community" ? "community" : "official"}/${asset}`;
  }

  return {
    getCache,
    compIndex,
    compLoadDiskCache,
    compBuildFor,
    compState,
    compDepOk,
    compBaseDeps,
    compList,
    compMirrorUrl,
    getMirrorHost: () => COMP_MIRROR_HOST,
    getMirrorFirst: () => compMirrorFirst,
    setMirrorFirst: (v) => { compMirrorFirst = !!v; },
    compUrls: () => ({ index: COMP_INDEX, community: COMP_COMMUNITY_INDEX, mirror: COMP_INDEX_MIRROR, mirrorBase: COMP_MIRROR_BASE }),
  };
}
