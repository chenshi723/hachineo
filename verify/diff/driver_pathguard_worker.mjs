import fs from "node:fs";
import path from "node:path";
import {
  holdsPrivate, zoneOf, isProtectedRoot,
  isBrainArtifact, isExportArtifact, sameFile,
  dataRoots, privateRoots,
} from "../../gateway/gw/pathguard.mjs";
import { CFG, PREFIX } from "../../gateway/gw/config.mjs";

function kindOf(st) {
  if (st.isDirectory()) return "dir";
  if (st.isFile()) return "reg";
  if (st.isSymbolicLink()) return "symlink";
  return "other";
}

function fmtStat(st) {
  return `${st.dev}:${st.ino}:${kindOf(st)}:${st.nlink}`;
}

function collectEntry(p, seen, entries) {
  const abs = path.resolve(p);
  if (seen.has(abs)) return;
  seen.add(abs);
  // Always collect parent ancestors up to /
  const up = path.dirname(abs);
  if (up !== abs) collectEntry(up, seen, entries);

  let lst = null;
  try { lst = fs.lstatSync(abs); } catch { return; }
  let st = null;
  try { st = fs.statSync(abs); } catch {}
  let rp = null;
  try { rp = fs.realpathSync(abs); } catch {}
  let symTgt = null;
  if (lst.isSymbolicLink()) {
    try {
      const rawTgt = fs.readlinkSync(abs);
      symTgt = path.resolve(path.dirname(abs), rawTgt);
    } catch {}
  }
  entries.push(`ENTRY\t${abs}\t${fmtStat(lst)}\t${st ? fmtStat(st) : "NONE"}\t${rp || "NONE"}\t${symTgt || "NONE"}`);
  if (rp && !seen.has(rp)) collectEntry(rp, seen, entries);
  if (symTgt && !seen.has(symTgt)) collectEntry(symTgt, seen, entries);
}

function walkDir(dir, seen, entries, depth = 0) {
  if (depth > 8) return;
  collectEntry(dir, seen, entries);
  let lst;
  try { lst = fs.lstatSync(dir); } catch { return; }
  if (!lst.isDirectory()) return;
  let names = [];
  try { names = fs.readdirSync(dir); } catch { return; }
  for (const name of names) {
    walkDir(path.join(dir, name), seen, entries, depth + 1);
  }
}

const specPath = process.argv[2];
const outJsonPath = process.argv[3];
const spec = JSON.parse(fs.readFileSync(specPath, "utf8"));

const seen = new Set();
const entries = [];

// Walk scenario roots (if under scratch) + collect all config roots & dataRoots aliases
for (const r of spec.walkRoots || []) walkDir(r, seen, entries);
for (const r of [CFG.home, CFG.runtime, PREFIX, CFG.workspace, ...dataRoots(), ...privateRoots()].filter(Boolean)) {
  collectEntry(r, seen, entries);
}

const prodOuts = [];
const leanQueryLines = [];

for (const q of spec.queries) {
  if (q.op === "HOLDS") {
    collectEntry(q.dir, seen, entries);
    const res = holdsPrivate(q.dir, { workspace: q.incWs });
    prodOuts.push(res ? "true" : "false");
    leanQueryLines.push(`HOLDS\t${path.resolve(q.dir)}\t${q.incWs ? 1 : 0}`);
  } else if (q.op === "ZONE") {
    collectEntry(q.p, seen, entries);
    const res = zoneOf(q.p);
    prodOuts.push(res);
    leanQueryLines.push(`ZONE\t${path.resolve(q.p)}`);
  } else if (q.op === "PROTECTED") {
    collectEntry(q.dir, seen, entries);
    const res = isProtectedRoot(q.dir, { allowCustomSharedSubdir: q.allowCust });
    prodOuts.push(res ? "true" : "false");
    leanQueryLines.push(`PROTECTED\t${path.resolve(q.dir)}\t${q.allowCust ? 1 : 0}`);
  } else if (q.op === "BRAIN") {
    collectEntry(q.p, seen, entries);
    const res = isBrainArtifact(q.p);
    prodOuts.push(res ? "true" : "false");
    leanQueryLines.push(`BRAIN\t${path.resolve(q.p)}`);
  } else if (q.op === "EXPORT") {
    collectEntry(q.p, seen, entries);
    const res = isExportArtifact(q.p);
    prodOuts.push(res ? "true" : "false");
    leanQueryLines.push(`EXPORT\t${path.resolve(q.p)}`);
  } else if (q.op === "SAME") {
    collectEntry(q.a, seen, entries);
    collectEntry(q.b, seen, entries);
    const res = sameFile(q.a, q.b);
    prodOuts.push(res ? "true" : "false");
    leanQueryLines.push(`SAME\t${path.resolve(q.a)}\t${path.resolve(q.b)}`);
  }
}

const cfgLine = [
  "SCENARIO",
  path.resolve(CFG.home),
  CFG.runtime ? path.resolve(CFG.runtime) : "NONE",
  PREFIX ? path.resolve(PREFIX) : "NONE",
  process.env.CCAPP_DATA_DIR ? path.resolve(process.env.CCAPP_DATA_DIR) : "NONE",
  path.resolve(CFG.workspace),
].join("\t");

fs.writeFileSync(outJsonPath, JSON.stringify({ cfgLine, entries, leanQueryLines, prodOuts }), "utf8");
process.exit(0);
