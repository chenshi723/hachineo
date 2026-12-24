import path from "node:path";
import { CFG } from "./config.mjs";
import { codexSkillsDir, engineProfile } from "./engine-catalog.mjs";
import { getEngineName } from "./engine-port.mjs";
import { readHeadFile } from "./saferead.mjs";

// ── 技能目录与 SKILL.md 元数据解析（纯叶模块，不反引组件/扩展/模块门面） ──
/** [40]+N15 统一按引擎解析技能根目录：Codex 主写 ~/.codex/skills，AGY 主写 ~/.gemini/config/skills，旧 ~/.claude/skills 等作只读来源 */
export function resolveSkillRoots(engine = getEngineName(), homeDir = CFG.home) {
  const baseHome = homeDir || CFG.home;
  const prof = engineProfile(engine);
  const tpl = prof.skillRootsTemplate;
  const primary = prof.isCodex
    ? (codexSkillsDir(baseHome) || path.join(baseHome, ...tpl.primaryRel.split("/")))
    : path.join(baseHome, ...tpl.primaryRel.split("/"));
  const extra = tpl.extraSpecs.map((spec) => ({
    dir: spec.underPrimary ? path.join(primary, ".system") : path.join(baseHome, ...spec.rel.split("/")),
    rel: spec.rel,
    source: spec.source,
    ...(spec.toggleable ? { toggleable: true } : {}),
    ...(spec.requireMeta ? { requireMeta: true } : {}),
  }));
  if (!prof.isCodex) {
    const codexDir = codexSkillsDir(baseHome);
    if (codexDir) extra.push({ dir: codexDir, rel: ".codex/skills", source: "codex" });
  }
  return {
    engine: prof.engine,
    primary,
    primaryRel: tpl.primaryRel,
    primarySource: tpl.primarySource,
    displayPath: tpl.displayPath,
    extra,
  };
}

export function activeSkillsDir(homeDir = CFG.home) {
  return resolveSkillRoots(getEngineName(), homeDir).primary;
}

export const skillsDir = activeSkillsDir;
export const SKILLS_DIR = activeSkillsDir();

// SKILL.md 开头的 YAML：只取顶层的单个键；支持 description: > / | 这类多行块
function fmField(md, k) {
  const fm = String(md).replace(/\r\n/g, "\n").match(/^---\n([\s\S]*?)\n---/);
  if (!fm) return "";
  const lines = fm[1].split("\n"), i = lines.findIndex((l) => l.startsWith(k + ":"));
  if (i < 0) return "";
  const v = lines[i].slice(k.length + 1).trim();
  if (!/^[>|][+-]?$/.test(v)) {
    // 双引号标量按转义解开（自定义组件的说明用 JSON.stringify 写，里面的 \" 不该显示成反斜杠）；单引号里 '' 是一个 '
    if (v.length >= 2 && v[0] === '"' && v.endsWith('"')) {
      try {
        return String(JSON.parse(v)).trim();
      } catch {
        /* 非法 JSON 引号标量回退到通用去引号路径 */
      }
    }
    if (v.length >= 2 && v[0] === "'" && v.endsWith("'")) return v.slice(1, -1).replace(/''/g, "'").trim();
    return v.replace(/^["']|["']$/g, "").trim();
  }
  const body = [];
  for (const l of lines.slice(i + 1)) { if (l.trim() && !/^\s/.test(l)) break; body.push(l.trim()); }
  return (v[0] === ">" ? body.join(" ") : body.join("\n")).replace(/\s+$/, "").trim();
}

export function skillMeta(dir) {
  try {
    const s = readHeadFile(path.join(dir, "SKILL.md"), 4000);
    if (s == null) return null;
    return { name: fmField(s, "name"), description: fmField(s, "description").slice(0, 300) };
  } catch {
    /* 技能目录不可读或 SKILL.md 异常时按无元数据处理 */
    return null;
  }
}
