// ─────────────────────────────────────────────────────────────────────
//  project-instr.mjs —— 多目标项目说明解析、只读来源巡检与乐观锁原子写入（L2）
//
//  [37] 对齐 AGY 1.6.1 / Codex 真实发现口径：
//    - AGY 默认主目标 GEMINI.md，支持共享目标 AGENTS.md，旧 CLAUDE.md 为只读迁移来源
//    - Codex 默认主目标 AGENTS.md，AGENTS.override.md 为只读覆盖来源
//    - 仅接受服务端分配的 targetId 白名单，不接受任意路径；支持 expectedRevision → 409
//    - 严格 O_NOFOLLOW + fstat 普通文件复查 + 4 MiB 上限
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { tz } from "./config.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { writeNoFollow } from "./files.mjs";

const MAX_INSTR_BYTES = 4 << 20;
const NOFOLLOW = fs.constants.O_NOFOLLOW || 0;
const NONBLOCK = fs.constants.O_NONBLOCK || 0;

function sha16(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex").slice(0, 16);
}

function targetSpecsForEngine(engine) {
  return engineProfile(engine).projectInstrSpecs;
}

function notRegularMessage(fileName) {
  if (fileName === "AGENTS.md") return tz("这个项目的 AGENTS.md 不是普通文件（可能是软链接），不在这里读写");
  if (fileName === "GEMINI.md") return tz("这个项目的 GEMINI.md 不是普通文件（可能是软链接），不在这里读写");
  return tz("这个项目的 CLAUDE.md 不是普通文件（可能是软链接），不在这里读写");
}

function tooLargeMessage(fileName) {
  if (fileName === "AGENTS.md") return tz("AGENTS.md 太大了（超过 4 MB）");
  if (fileName === "GEMINI.md") return tz("GEMINI.md 太大了（超过 4 MB）");
  return tz("CLAUDE.md 太大了（超过 4 MB）");
}

function inspectInstrFile(filePath, { readText = false } = {}) {
  let lst = null;
  try {
    lst = fs.lstatSync(filePath);
  } catch (e) {
    if (e && e.code === "ENOENT") {
      return { status: "missing", exists: false, revision: "absent", text: "", size: 0 };
    }
    return { status: "error", exists: false, revision: "", text: "", error: e?.code || e?.message || "stat_failed", httpStatus: 500 };
  }
  if (!lst.isFile()) {
    return { status: "non_regular", exists: true, revision: "", text: "", httpStatus: 409 };
  }
  if (lst.size > MAX_INSTR_BYTES) {
    return { status: "too_large", exists: true, revision: "", text: "", size: lst.size, httpStatus: 413 };
  }
  let fd;
  try {
    fd = fs.openSync(filePath, fs.constants.O_RDONLY | NOFOLLOW | NONBLOCK);
    const fst = fs.fstatSync(fd);
    if (!fst.isFile()) {
      return { status: "non_regular", exists: true, revision: "", text: "", httpStatus: 409 };
    }
    if (fst.size > MAX_INSTR_BYTES) {
      return { status: "too_large", exists: true, revision: "", text: "", size: fst.size, httpStatus: 413 };
    }
    const buf = fs.readFileSync(fd);
    return {
      status: "ok",
      exists: true,
      revision: sha16(buf),
      text: readText ? buf.toString("utf8") : undefined,
      size: buf.length,
    };
  } catch (e) {
    if (e && e.code === "ENOENT") {
      return { status: "missing", exists: false, revision: "absent", text: "", size: 0 };
    }
    if (e && e.code === "ELOOP") {
      return { status: "non_regular", exists: true, revision: "", text: "", httpStatus: 409 };
    }
    return { status: "error", exists: false, revision: "", text: "", error: e?.code || e?.message || "read_failed", httpStatus: 500 };
  } finally {
    if (fd != null) {
      try { fs.closeSync(fd); } catch { /* 关闭只读句柄失败可忽略 */ }
    }
  }
}

/** 解析当前引擎的项目说明候选列表与只读/可写元信息 */
export function resolveProjectInstructions({ engine = getEngineName(), projectPath = "", cwd = "" } = {}) {
  const specs = targetSpecsForEngine(engine);
  const targets = specs.map((s) => ({
    ...s,
    path: projectPath ? path.join(projectPath, s.name) : s.name,
  }));
  const defaultTarget = targets.find((t) => t.isDefault) || targets[0];
  const sources = targets.map((t) => {
    const info = projectPath ? inspectInstrFile(t.path, { readText: false }) : { status: "missing", exists: false, revision: "absent" };
    return {
      targetId: t.targetId,
      kind: t.kind,
      scope: t.scope,
      name: t.name,
      path: t.path,
      editable: t.editable,
      exists: info.exists,
      revision: info.revision || "",
      status: info.status,
    };
  });
  return {
    engine: engineProfile(engine).engine,
    defaultTargetId: defaultTarget.targetId,
    defaultFileName: defaultTarget.name,
    discovery: "candidate",
    cwd: cwd || projectPath || "",
    targets,
    sources,
  };
}

/** 规范化并校验项目说明最终字节上限（与编辑接口共享同一规则，确保写入后绝不立即触发读 413） */
export function normalizeProjectInstructionText(rawInstr, { engine = getEngineName() } = {}) {
  const specs = targetSpecsForEngine(engine);
  const primary = specs.find((s) => s.isDefault) || specs[0];
  const raw = typeof rawInstr === "string" ? rawInstr : "";
  if (!raw.trim()) return { ok: true, empty: true, normalized: "", fileName: primary.name };
  const normalized = raw.endsWith("\n") ? raw : raw + "\n";
  if (Buffer.byteLength(normalized, "utf8") > MAX_INSTR_BYTES) {
    return { ok: false, status: 413, error: "too_large", message: tooLargeMessage(primary.name), fileName: primary.name };
  }
  return { ok: true, empty: false, normalized, fileName: primary.name };
}

/** 创建项目时独占写入初始说明：若目录里已存在任一引擎/遗留说明文件则跳过，并复用与编辑相同的规范化与 4 MiB 上限 */
export function createInitialProjectInstruction(dir, rawInstr, { engine = getEngineName() } = {}) {
  const norm = normalizeProjectInstructionText(rawInstr, { engine });
  if (!norm.ok) return { ok: false, status: norm.status, error: norm.error, message: norm.message, written: false, instrSkipped: false, fileName: norm.fileName };
  const specs = targetSpecsForEngine(engine);
  const primary = specs.find((s) => s.isDefault) || specs[0];
  const checkNames = engineProfile(engine).projectInitCheckNames;
  let existingFound = false;
  for (const name of checkNames) {
    try {
      fs.lstatSync(path.join(dir, name));
      existingFound = true;
      break;
    } catch (e) {
      if (e && e.code !== "ENOENT") {
        existingFound = true;
        break;
      }
    }
  }
  const targetPath = path.join(dir, primary.name);
  if (!norm.empty && !existingFound) {
    fs.writeFileSync(targetPath, norm.normalized, { flag: "wx" });
    return { ok: true, written: true, instrSkipped: false, fileName: primary.name, path: targetPath };
  }
  return {
    ok: true,
    written: false,
    instrSkipped: Boolean(!norm.empty && existingFound),
    fileName: primary.name,
    path: targetPath,
  };
}

/** 读取项目说明（支持 ?target=<targetId> 只读预览旧 CLAUDE.md 或共享 AGENTS.md） */
export function readProjectInstruction(proj, { engine = getEngineName(), targetId = "", readMemoryFile = null } = {}) {
  const resolved = resolveProjectInstructions({ engine, projectPath: proj.path });
  const wantId = String(targetId || "").trim() || resolved.defaultTargetId;
  const target = resolved.targets.find((t) => t.targetId === wantId);
  if (!target) {
    return { status: 400, body: { error: "invalid_target", message: tz("不支持的指令目标") } };
  }
  const info = inspectInstrFile(target.path, { readText: true });
  if (info.status === "non_regular") {
    return { status: 409, body: { error: "not_regular_file", message: notRegularMessage(target.name), targetId: target.targetId, path: target.path } };
  }
  if (info.status === "too_large") {
    return { status: 413, body: { error: "too_large", message: tooLargeMessage(target.name), targetId: target.targetId, path: target.path } };
  }
  if (info.status === "error") {
    return { status: 500, body: { error: "read_failed", message: info.error || "read_failed", targetId: target.targetId, path: target.path } };
  }
  let overrideText = null;
  if (engineProfile(engine).supportInstrOverrideRead && typeof readMemoryFile === "function") {
    const ov = readMemoryFile(proj, "AGENTS.override.md");
    if (ov && ov.status === 200) overrideText = ov.body.text;
  }
  return {
    status: 200,
    body: {
      text: info.text || "",
      exists: info.exists,
      targetId: target.targetId,
      name: target.name,
      path: target.path,
      editable: target.editable,
      revision: info.revision,
      discovery: resolved.discovery,
      requiresNewSession: true,
      sources: resolved.sources,
      ...(overrideText != null ? { overrideExists: true, overrideText } : {}),
    },
  };
}

/** 写入/删除项目说明：仅接受服务端 targetId 白名单，强制有效 expectedRevision（缺省/过期均 409）、显式 delete:true 与写前 4 MiB 校验 */
export function writeProjectInstruction(proj, body = {}, { engine = getEngineName() } = {}) {
  const resolved = resolveProjectInstructions({ engine, projectPath: proj.path });
  const wantId = String(body.targetId || "").trim() || resolved.defaultTargetId;
  const target = resolved.targets.find((t) => t.targetId === wantId);
  if (!target) {
    return { status: 400, body: { ok: false, error: "invalid_target", message: tz("不支持的指令目标") } };
  }
  if (!target.editable) {
    return { status: 403, body: { ok: false, error: "readonly_target", targetId: target.targetId, message: tz("该说明文件为只读来源，不能直接覆盖") } };
  }
  const cur = inspectInstrFile(target.path, { readText: false });
  if (cur.status === "non_regular") {
    return { status: 409, body: { ok: false, error: "not_regular_file", message: notRegularMessage(target.name), targetId: target.targetId } };
  }
  if (cur.status === "too_large") {
    return { status: 413, body: { ok: false, error: "too_large", message: tooLargeMessage(target.name), targetId: target.targetId } };
  }
  if (cur.status === "error") {
    return { status: 500, body: { ok: false, error: "read_failed", message: cur.error || "read_failed" } };
  }
  const explicitDelete = body.delete === true;
  let normalized = "";
  if (!explicitDelete) {
    if (typeof body.text !== "string") {
      return {
        status: 400,
        body: { ok: false, error: "missing_text", targetId: target.targetId, message: tz("缺少指令内容；如需删除请明确传 delete: true") },
      };
    }
    if (!body.text.trim()) {
      return {
        status: 400,
        body: { ok: false, error: "delete_requires_confirmation", targetId: target.targetId, message: tz("清空说明会删除文件，请明确传 delete: true 确认删除") },
      };
    }
    normalized = body.text.endsWith("\n") ? body.text : body.text + "\n";
    if (Buffer.byteLength(normalized, "utf8") > MAX_INSTR_BYTES) {
      return { status: 413, body: { ok: false, error: "too_large", targetId: target.targetId, message: tooLargeMessage(target.name) } };
    }
  }
  const expectedRev = typeof body.expectedRevision === "string" ? body.expectedRevision.trim() : "";
  if (!expectedRev) {
    return {
      status: 409,
      body: {
        ok: false,
        error: "revision_required",
        targetId: target.targetId,
        currentRevision: cur.revision,
        message: tz("保存或删除项目说明需要携带当前版本号，请刷新后重试"),
      },
    };
  }
  if (expectedRev !== cur.revision) {
    return {
      status: 409,
      body: {
        ok: false,
        error: "revision_conflict",
        targetId: target.targetId,
        currentRevision: cur.revision,
        message: tz("项目说明已被外部修改，请刷新后再保存"),
      },
    };
  }
  if (explicitDelete) {
    if (cur.exists) {
      try {
        const lst = fs.lstatSync(target.path);
        if (!lst.isFile()) {
          return { status: 409, body: { ok: false, error: "not_regular_file", message: notRegularMessage(target.name), targetId: target.targetId } };
        }
        fs.unlinkSync(target.path);
      } catch (e) {
        if (e?.code !== "ENOENT") {
          return { status: 500, body: { ok: false, error: "delete_failed", message: e?.code || e?.message || "delete_failed" } };
        }
      }
    }
    const nextResolved = resolveProjectInstructions({ engine, projectPath: proj.path });
    return {
      status: 200,
      body: {
        ok: true,
        targetId: target.targetId,
        name: target.name,
        path: target.path,
        editable: target.editable,
        exists: false,
        revision: "absent",
        requiresNewSession: true,
        sources: nextResolved.sources,
      },
    };
  }
  try {
    writeNoFollow(target.path, normalized);
  } catch (e) {
    return {
      status: e?.code === "ELOOP" ? 409 : 500,
      body: { ok: false, error: e?.code === "ELOOP" ? "not_regular_file" : "write_failed", message: e?.code || e?.message || "write_failed" },
    };
  }
  const after = inspectInstrFile(target.path, { readText: false });
  const nextResolved = resolveProjectInstructions({ engine, projectPath: proj.path });
  return {
    status: 200,
    body: {
      ok: true,
      targetId: target.targetId,
      name: target.name,
      path: target.path,
      editable: target.editable,
      exists: true,
      revision: after.revision || sha16(Buffer.from(normalized, "utf8")),
      requiresNewSession: true,
      sources: nextResolved.sources,
    },
  };
}
