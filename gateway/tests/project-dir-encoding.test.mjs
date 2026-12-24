// R-86 回归：projects / session-meta(sessions) / sessionops / acp-store 共用 project-dir.mjs 纯编码，
// 覆盖短路径、200/201 边界、非 ASCII、同前缀长串与旧目录定位兼容性，同时保留各调用方独立的路径选择语义。
import { CFG, PATHS } from "../gw/config.mjs";
import { after, test } from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { PROJECT_SLUG_MAX, projectSlug } from "../gw/project-dir.mjs";
import { projectSlug as projectsSlug } from "../gw/projects.mjs";
import { findSessionFile } from "../gw/sessions.mjs";
import { acpSessionFile, encodeProjectDir } from "../gw/acp-store.mjs";
import { importSessions } from "../gw/sessionops.mjs";
import { zipToFile } from "../gw/bigfile.mjs";

const cleanupPaths = [];
const track = (p) => { cleanupPaths.push(p); return p; };
after(() => {
  for (const p of cleanupPaths) fs.rmSync(p, { recursive: true, force: true });
});

const sha8 = (s) => crypto.createHash("sha256").update(s).digest("hex").slice(0, 8);

test("projectSlug 纯编码向量：短名、200/201 边界、非 ASCII 与同前缀长串", () => {
  assert.equal(PROJECT_SLUG_MAX, 200);
  assert.strictEqual(projectsSlug, projectSlug, "projects.mjs 应直接复用 project-dir.mjs 的 projectSlug");

  // 1. 短路径与空串（纯转换不做默认目录回退）
  assert.equal(projectSlug(""), "");
  assert.equal(projectSlug("/sdcard/proj"), "-sdcard-proj");
  assert.equal(projectSlug("/data/user/0/ha.chi.neo/files/home/workspace/app_1"), "-data-user-0-ha-chi-neo-files-home-workspace-app-1");

  // 2. 精确 200 字符边界：不截断、不附加哈希
  const p200 = "/" + "a".repeat(199);
  assert.equal(p200.length, 200);
  assert.equal(projectSlug(p200), "-" + "a".repeat(199));
  assert.equal(projectSlug(p200).length, 200);

  // 3. 精确 201 字符边界：截断前 200 + '-' + 原始路径 SHA-256 前 8 位（总长 209）
  const p201a = "/" + "a".repeat(199) + "x";
  const p201b = "/" + "a".repeat(199) + "y";
  assert.equal(p201a.length, 201);
  assert.equal(projectSlug(p201a), "-" + "a".repeat(199) + "-" + sha8(p201a));
  assert.equal(projectSlug(p201b), "-" + "a".repeat(199) + "-" + sha8(p201b));
  assert.equal(projectSlug(p201a).length, 209);
  assert.notEqual(projectSlug(p201a), projectSlug(p201b), "同 200 前缀的不同 201 路径哈希不得碰撞");

  // 4. 非 ASCII（中文、空格、标点）：短路径逐字符替换为 '-'，长路径哈希基于原始字符串而非替换后字符串
  const zhShort = "/workspace/中文 项目/v1.0";
  assert.equal(projectSlug(zhShort), "-workspace-------v1-0");

  const zhLongA = "/" + "a".repeat(199) + "中";
  const zhLongB = "/" + "a".repeat(199) + "文";
  const slugA = projectSlug(zhLongA);
  const slugB = projectSlug(zhLongB);
  assert.equal(slugA, "-" + "a".repeat(199) + "-" + sha8(zhLongA));
  assert.equal(slugB, "-" + "a".repeat(199) + "-" + sha8(zhLongB));
  assert.notEqual(slugA, slugB, "同前缀非 ASCII 长路径必须按原始串哈希区分");
  assert.notEqual(
    slugA,
    "-" + "a".repeat(199) + "-" + sha8("-" + "a".repeat(199) + "-"),
    "长路径哈希必须对原路径计算，不能对替换后的 '-' 串计算"
  );
});

test("调用方保留各自路径选择语义：encodeProjectDir 默认 cwd 与 realpath，projectSlug 保持无 IO 纯转换", () => {
  fs.mkdirSync(CFG.workspace, { recursive: true });
  const base = track(fs.mkdtempSync(path.join(CFG.workspace, "r86-link-")));
  const realDir = path.join(base, "真实目录");
  const linkDir = path.join(base, "alias-link");
  fs.mkdirSync(realDir, { recursive: true });
  fs.symlinkSync(realDir, linkDir);

  // encodeProjectDir("") 回退到 CFG.workspace 的 realpath 编码
  const wsReal = fs.realpathSync(CFG.workspace);
  assert.equal(encodeProjectDir(""), projectSlug(wsReal));

  // encodeProjectDir 解析软链别名，而 projectSlug 纯转换原字符串不碰文件系统
  const resolvedReal = fs.realpathSync(realDir);
  assert.equal(encodeProjectDir(linkDir), projectSlug(resolvedReal));
  assert.notEqual(projectSlug(linkDir), projectSlug(resolvedReal));
});

test("旧目录仍可定位：findSessionFile 兼容软链别名、长路径与遗留目录回退；acpSessionFile 兼容未截断旧目录", () => {
  fs.mkdirSync(CFG.workspace, { recursive: true });
  const base = track(fs.mkdtempSync(path.join(CFG.workspace, "r86-find-")));
  const targetDir = path.join(base, "proj-real");
  const aliasLink = path.join(base, "proj-alias");
  fs.mkdirSync(targetDir, { recursive: true });
  fs.symlinkSync(targetDir, aliasLink);

  // 1) findSessionFile：优先匹配 realpath 编码目录，其次 unresolved 别名目录，最后回退扫描旧目录
  const sidAlias = crypto.randomUUID();
  const aliasEncDir = track(path.join(PATHS.projects, projectSlug(path.resolve(aliasLink))));
  fs.mkdirSync(aliasEncDir, { recursive: true });
  const aliasFile = path.join(aliasEncDir, `${sidAlias}.jsonl`);
  fs.writeFileSync(aliasFile, "{}\n");
  assert.equal(findSessionFile(sidAlias, aliasLink)?.file, aliasFile, "按未解析别名目录仍可定位旧会话");

  const sidLegacy = crypto.randomUUID();
  const legacyDir = track(path.join(PATHS.projects, "-legacy-manual-dir-" + Date.now()));
  fs.mkdirSync(legacyDir, { recursive: true });
  const legacyFile = path.join(legacyDir, `${sidLegacy}.jsonl`);
  fs.writeFileSync(legacyFile, "{}\n");
  assert.equal(findSessionFile(sidLegacy, targetDir)?.file, legacyFile, "非当前编码目录的旧会话仍可扫描定位");

  // 2) findSessionFile + acpSessionFile：201+ 长路径在两处落点一致
  const longCwd = "/data/user/0/ha.chi.neo/files/home/workspace/" + "seg-".repeat(45) + "中文结尾";
  assert.ok(longCwd.length > 200);
  const sidLong = crypto.randomUUID();
  const expectedSlug = projectSlug(longCwd);
  assert.equal(encodeProjectDir(longCwd), expectedSlug);
  const createdLongFile = acpSessionFile(longCwd, sidLong);
  track(path.dirname(createdLongFile));
  assert.equal(createdLongFile, path.join(PATHS.projects, expectedSlug, `${sidLong}.jsonl`));
  fs.writeFileSync(createdLongFile, "{}\n");
  assert.equal(findSessionFile(sidLong, longCwd)?.file, createdLongFile, "acpSessionFile 与 findSessionFile 长路径编码一致");

  // 3) acpSessionFile 兼容未截断旧目录（201..250 字符 rawEnc）
  const raw220 = "/" + "p".repeat(219);
  assert.equal(raw220.length, 220);
  const rawEnc = raw220.replace(/[^A-Za-z0-9]/g, "-");
  assert.notEqual(rawEnc, projectSlug(raw220));
  const sidRaw = crypto.randomUUID();
  const rawLegacyDir = track(path.join(PATHS.projects, rawEnc));
  fs.mkdirSync(rawLegacyDir, { recursive: true });
  const rawLegacyFile = path.join(rawLegacyDir, `${sidRaw}.jsonl`);
  fs.writeFileSync(rawLegacyFile, "{}\n");
  assert.equal(acpSessionFile(raw220, sidRaw), rawLegacyFile, "已存在的未截断旧目录会话不得分裂写入新目录");
});

test("sessionops importSessions 与 project-dir 编码一致：导入的会话落入 realWorkspace 对应项目目录", async () => {
  const sid = crypto.randomUUID();
  const tmpZip = track(path.join(process.env.CCAPP_TMP || os.tmpdir(), `r86-import-${sid}.zip`));
  const manifest = {
    format: "cccodroid-sessions",
    version: 1,
    exportedAt: Date.now(),
    sessions: [{ id: sid, title: "R-86 导入测试", renamed: false, cwd: "/old/path", mtime: Date.now() }],
  };
  const jsonl = JSON.stringify({
    type: "user",
    uuid: crypto.randomUUID(),
    parentUuid: null,
    sessionId: sid,
    cwd: "/old/path",
    message: { role: "user", content: "hello r86" },
  }) + "\n";
  await zipToFile(tmpZip, [
    { name: "manifest.json", data: JSON.stringify(manifest) },
    { name: `sessions/${sid}.jsonl`, data: jsonl },
  ]);
  const res = await importSessions(tmpZip);
  assert.deepEqual(res.imported, [sid]);

  const wsReal = fs.realpathSync(CFG.workspace);
  const expectedFile = path.join(PATHS.projects, projectSlug(wsReal), `${sid}.jsonl`);
  track(expectedFile);
  assert.equal(fs.existsSync(expectedFile), true, "importSessions 必须落入 projectSlug(realWorkspace) 目录");
  assert.equal(findSessionFile(sid, CFG.workspace)?.file, expectedFile);
});
