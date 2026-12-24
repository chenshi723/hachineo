// ─────────────────────────────────────────────────────────────────────
//  comp-skill-own.mjs —— 组件技能目录所有权校验与无损卸载（L0）
//
//  安全不变量（Stage 4.2 P0-5）：
//    · 绝不递归删除任何无归属标记、归属不匹配、软链或标记不可读的技能目录（含下线组件升级清理）
//    · 即使目录归属本组件，也仅删除组件清单内记录的文件与归属标记，并用 rmdir 自底向上清理空目录，
//      绝不误删用户在技能目录内手工新增的文件。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";

export const SKILL_OWNER = ".cccodroid-component";
export const SKILL_FILES_MANIFEST = ".cccodroid-component-files.json";

const safeRel = (r) => typeof r === "string" && r.length > 0 && !r.startsWith("/") && !r.includes("\\") && !r.split("/").includes("..") && !r.split("/").includes(".");

/** 严格读取技能目录归属标记（软链、非普通文件、不可读一律视作无归属） */
export function readSkillOwnerStrict(dir) {
  try {
    const dst = fs.lstatSync(dir);
    if (dst.isSymbolicLink() || !dst.isDirectory()) return { ok: false, owner: "" };
    const mf = path.join(dir, SKILL_OWNER);
    const st = fs.lstatSync(mf);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > 512) return { ok: false, owner: "" };
    const owner = fs.readFileSync(mf, "utf8").trim();
    return owner ? { ok: true, owner } : { ok: false, owner: "" };
  } catch {
    return { ok: false, owner: "" };
  }
}

/** 递归拷贝技能文件（拒绝软链，记录所有拷贝出的相对路径） */
export function copySkillDirNoLink(from, to, relBase = "", depth = 0, outFiles = []) {
  if (depth > 8) return outFiles;
  fs.mkdirSync(to, { recursive: true });
  for (const e of fs.readdirSync(from, { withFileTypes: true })) {
    const s = path.join(from, e.name), d = path.join(to, e.name);
    const rel = relBase ? `${relBase}/${e.name}` : e.name;
    const st = fs.lstatSync(s);
    if (st.isSymbolicLink()) continue;
    if (st.isDirectory()) copySkillDirNoLink(s, d, rel, depth + 1, outFiles);
    else if (st.isFile()) {
      fs.copyFileSync(s, d);
      outFiles.push(rel);
    }
  }
  return outFiles;
}

/** 写入组件归属标记与受管文件清单 */
export function writeSkillOwnershipFiles(stageDir, id, relFiles) {
  fs.writeFileSync(path.join(stageDir, SKILL_OWNER), id + "\n");
  const clean = [...new Set((Array.isArray(relFiles) ? relFiles : []).filter(safeRel))];
  fs.writeFileSync(path.join(stageDir, SKILL_FILES_MANIFEST), JSON.stringify({ owner: id, files: clean }) + "\n");
  return clean;
}

function readOwnedFileList(dir, id, rec) {
  try {
    const fp = path.join(dir, SKILL_FILES_MANIFEST);
    const st = fs.lstatSync(fp);
    if (!st.isSymbolicLink() && st.isFile() && st.size > 0 && st.size <= 262144) {
      const j = JSON.parse(fs.readFileSync(fp, "utf8"));
      if (j && j.owner === id && Array.isArray(j.files)) return j.files.filter(safeRel);
    }
  } catch { /* 旧版未写清单，降级检查 rec.skillFiles 或仅删 SKILL.md */ }
  if (Array.isArray(rec?.skillFiles) && rec.skillFiles.length) return rec.skillFiles.filter(safeRel);
  return ["SKILL.md"];
}

/** 安全卸载组件归属技能目录：仅删除本组件拥有的文件并保留用户新增文件；无归属标记一律不动 */
export function removeOwnedSkillDir(dir, id, rec = null) {
  const own = readSkillOwnerStrict(dir);
  if (!own.ok || own.owner !== id) {
    return { removed: false, skipped: true, reason: own.owner ? "owner_mismatch" : "unowned_or_unreadable" };
  }
  const files = readOwnedFileList(dir, id, rec);
  const dirs = new Set();
  let removedCount = 0;
  for (const rel of [...files, SKILL_FILES_MANIFEST, SKILL_OWNER]) {
    if (rel !== SKILL_OWNER && rel !== SKILL_FILES_MANIFEST && !safeRel(rel)) continue;
    const fp = path.join(dir, rel);
    try {
      const st = fs.lstatSync(fp);
      if (st.isSymbolicLink() || st.isDirectory()) continue;
      fs.unlinkSync(fp);
      removedCount++;
    } catch { /* 文件已被手动移除或不存在则跳过 */ }
    for (let d = path.dirname(rel); d && d !== "."; d = path.dirname(d)) dirs.add(d);
  }
  for (const d of [...dirs].sort((a, b) => b.length - a.length)) {
    try { fs.rmdirSync(path.join(dir, d)); } catch { /* 子目录仍有用户文件则保留 */ }
  }
  let dirRemoved = false;
  try { fs.rmdirSync(dir); dirRemoved = true; } catch { /* 目录仍有用户新增文件，保留目录 */ }
  return { removed: dirRemoved, skipped: false, keptUserFiles: !dirRemoved, removedCount };
}
