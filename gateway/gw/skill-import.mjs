// ── 扩展域技能包导入：目录名校验、内存 ZIP 预检、Worker 隔离解压与原子落盘 ──
// 仅复用 zipcore.mjs 的内存 ZIP 目录尾定位（findEocd）；不反引 extensions/components/modules/sessionops。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { Worker } from "node:worker_threads";
import { CFG, tz } from "./config.mjs";
import { resolveSkillRoots } from "./skill-meta.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { findEocd } from "./zipcore.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";

export const SKILL_ZIP_MAX_ENTRIES = 4096;   // 技能包正常几十个文件；到几千个多半是整包，解压前就拒（196-供应链.5）
export const SKILL_ZIP_MAX_BYTES = 200 * 1024 * 1024;
const SKILL_NAME_RE = /^(?!\.)[A-Za-z0-9._-]{1,64}$/;

/** 技能目录名（0.6.9 审计 195-J.5）：技能目录可以是中文或带空格的目录名，列得出来却删不掉。
 *  SID_RE 是为会话 id / 会话文件定的 ASCII 形状，不能拿来卡技能名；这里另起一条：
 *  只收 skills/ 下这次真列出来的那个名字（精确匹配），且必须是单个目录名——
 *  路径分隔符、NUL、「.」「..」一律不收（拼进路径会跳出 skills 目录）。 */
export function skillDirOk(dir, listed) {
  const s = typeof dir === "string" ? dir : "";
  if (!s || s.length > 200 || s === "." || s === ".." || /[/\\\0]/.test(s)) return false;
  return Array.isArray(listed) && listed.includes(s);
}

/** 压缩包目录尾记录（EOCD）里写的条目总数；不是 zip / 找不到目录尾返回 -1。 */
export function zipEntryCount(buf) {
  const e = findEocd(buf);
  return e < 0 ? -1 : buf.readUInt16LE(e + 10);
}

// zip 读取本体在 zipcore.mjs（worker 线程里解）；这里只负责把错误码翻成界面语言
const ZIP_MSG = {
  tooBig: "压缩包解开后太大（超过 {n} MB），没有导入",
  notZip: "不是 zip 文件",
  badDir: "zip 目录损坏",
  method: "不支持的压缩方式：{name}",
};
const zipFail = (code, vars) => new Error(tz(ZIP_MSG[code], vars));

function makeAbortError(signal) {
  if (signal?.reason instanceof Error) return signal.reason;
  const err = new Error(signal?.reason != null ? String(signal.reason) : "aborted");
  err.name = "AbortError";
  err.code = "ABORT_ERR";
  return err;
}

/** 在 worker 线程里解 zip：解压期间网关别的请求照常处理（F7，导入技能包用）。
 *  支持可选 opts.signal（AbortSignal）取消：中止时立即终止 worker 并拒绝 Promise。 */
export function zipReadAsync(buf, max = 512 * 1024 * 1024, opts = {}) {
  const signal = opts && typeof opts === "object" ? opts.signal : undefined;
  if (signal?.aborted) return Promise.reject(makeAbortError(signal));
  return new Promise((resolve, reject) => {
    // 只把这个包的字节交过去：buf 可能是大块共用内存（Buffer 池）里的一段，拷成独立的一份再转移
    const own = new Uint8Array(buf.byteLength);
    own.set(buf);
    let w;
    try {
      w = new Worker(new URL("./zip-worker.mjs", import.meta.url), {
        workerData: { buf: own, max },
        transferList: [own.buffer],
      });
    } catch (err) {
      return reject(err);
    }
    let done = false;
    const cleanup = () => {
      if (signal) signal.removeEventListener("abort", onAbort);
    };
    const onAbort = () => {
      if (done) return;
      done = true;
      cleanup();
      w.terminate().catch(() => {
        /* 取消时终止 worker，忽略清理异常 */
      });
      reject(makeAbortError(signal));
    };
    if (signal) signal.addEventListener("abort", onAbort, { once: true });
    w.once("message", (m) => {
      if (done) return;
      done = true;
      cleanup();
      w.terminate().catch(() => {
        /* worker 已回传结果，终止清理失败可忽略 */
      });
      if (m.files) {
        resolve(m.files.map((f) => ({ name: f.name, data: Buffer.from(f.data.buffer, f.data.byteOffset, f.data.byteLength) })));
      } else {
        reject(m.err.code ? zipFail(m.err.code, m.err.vars) : new Error(m.err.message));
      }
    });
    w.once("error", (err) => {
      if (done) return;
      done = true;
      cleanup();
      reject(err);
    });
    w.once("exit", (code) => {
      if (done) return;
      done = true;
      cleanup();
      reject(new Error(tz("zip 目录损坏") + ` (worker ${code})`));
    });
  });
}

/** 从 zip 装技能：包里找 SKILL.md，它所在的目录就是技能根（兼容「包一层文件夹」和「直接打包」两种） */
function skillDirName(text, fallback) {
  const fm = /^\uFEFF?---\r?\n([\s\S]*?)\r?\n---/.exec(text);
  const nm = fm && (/^name:\s*(.+?)\s*$/m.exec(fm[1]) || [])[1];
  return String(nm || fallback || "skill").trim().replace(/^["']|["']$/g, "").replace(/[^A-Za-z0-9._-]/g, "-").replace(/^-+|-+$/g, "").slice(0, 64);
}

/** 导入技能：zip（含 .skill）里每个 SKILL.md 各算一个技能，一次全装；也接受单独一个 SKILL.md。
 *  同名已存在的跳过并说明，不覆盖。解出的文件逐条异步写，长包不整段卡住事件循环。 */
export async function importSkill(buf, opts = {}) {
  const signal = opts && typeof opts === "object" ? opts.signal : undefined;
  if (signal?.aborted) throw makeAbortError(signal);
  const codex = engineProfile(getEngineName()).isCodex;
  const rootsCfg = resolveSkillRoots(getEngineName(), CFG.home);
  const targetSkillsDir = rootsCfg.primary;
  const isZip = buf.length >= 4 && buf.readUInt32LE(0) === 0x04034b50;
  if (!isZip) {
    const text = buf.toString("utf8");
    if (!/^\uFEFF?---\r?\n[\s\S]*?\r?\n---/.test(text)) throw new Error(tz("不是 zip，也不是带 name 的 SKILL.md"));
    const dir = skillDirName(text, "");
    if (!dir || !SKILL_NAME_RE.test(dir)) throw new Error(tz("技能名不合法"));
    const dst = path.join(targetSkillsDir, dir);
    if (fs.existsSync(dst)) throw new Error(tz("已有同名技能「{name}」，先删掉旧的", { name: dir }));
    const tmp = path.join(path.dirname(targetSkillsDir), ".ccapp-skill-import-" + crypto.randomBytes(4).toString("hex"));
    const ucb = ucAppBegin();
    try {
      fs.mkdirSync(tmp, { recursive: true });
      fs.writeFileSync(path.join(tmp, "SKILL.md"), buf);
      fs.mkdirSync(targetSkillsDir, { recursive: true });
      fs.renameSync(tmp, dst);
      opts?.onCommitted?.(dir);
      ucAppWrote([`${rootsCfg.primaryRel}/${dir}/`], ucb);
    } catch (e) {
      try {
        fs.rmSync(tmp, { recursive: true, force: true });
      } catch {
        /* 清理单文件技能导入临时目录失败，不覆盖原始异常 */
      }
      throw e;
    }
    return { ok: true, dir, dirs: [dir], skipped: [] };
  }
  // 先按目录尾记录核对条目数再解压：几万个小条目的包光解出来就能占满内存/时间，别等解开才后悔
  const nEntries = zipEntryCount(buf);
  if (nEntries > SKILL_ZIP_MAX_ENTRIES) {
    throw new Error(tz("压缩包里的文件太多（{n} 个，最多 {max} 个），没有导入", { n: nEntries, max: SKILL_ZIP_MAX_ENTRIES }));
  }
  const files = (await zipReadAsync(buf, SKILL_ZIP_MAX_BYTES, { signal }))
    .filter((f) => !/(^|\/)(__MACOSX|\.git)\//.test(f.name) && !/(^|\/)\._/.test(f.name));
  // 浅的先占：一个技能目录里面再出现的 SKILL.md（示例、模板）归它自己，不另算
  const mds = files.filter((f) => /(^|\/)skill\.md$/i.test(f.name)).sort((a, b) => a.name.split("/").length - b.name.split("/").length);
  if (!mds.length) throw new Error(tz("压缩包里没有 SKILL.md"));
  const roots = [];
  for (const md of mds) {
    const root = md.name.slice(0, md.name.length - "SKILL.md".length);
    if (roots.some((r) => root.startsWith(r.root))) continue;
    roots.push({ root, md });
  }
  // 两阶段导入（M03）：先把全部有效根暂存到临时目录，全部写完且未断连再统一原子换名提交，
  // 避免中途断连留下半安装；一旦进入提交阶段，逐个上报 onCommitted 且绝不盲删已提交成果。
  const staged = [], skipped = [], planned = new Set(), dirs = [];
  let curTmp = "";
  try {
    for (const { root, md } of roots) {
      if (signal?.aborted) throw makeAbortError(signal);
      const dir = skillDirName(md.data.toString("utf8"), root.replace(/\/$/, "").split("/").pop());
      if (!dir || !SKILL_NAME_RE.test(dir)) { skipped.push({ name: root || md.name, why: tz("技能名不合法") }); continue; }
      const dst = path.join(targetSkillsDir, dir);
      if (fs.existsSync(dst) && !fs.existsSync(path.join(dst, "SKILL.md"))) {
        skipped.push({
          name: dir,
          why: codex
            ? tz("已有同名目录，但里面没有 SKILL.md（多半是以前导入到一半失败留下的）。到文件里删掉 ~/.codex/skills/{d} 再导入", { d: dir })
            : tz("已有同名目录，但里面没有 SKILL.md（多半是以前导入到一半失败留下的）。到文件里删掉 ~/.gemini/config/skills/{d} 再导入", { d: dir }),
        });
        continue;
      }
      if (fs.existsSync(dst) || planned.has(dir)) { skipped.push({ name: dir, why: tz("已有同名技能") }); continue; }
      planned.add(dir);
      const tmp = path.join(path.dirname(targetSkillsDir), ".ccapp-skill-import-" + crypto.randomBytes(4).toString("hex"));
      curTmp = tmp;
      for (const f of files) {
        if (signal?.aborted) throw makeAbortError(signal);
        if (!f.name.startsWith(root)) continue;
        let rel = f.name.slice(root.length);
        if (f === md) rel = "SKILL.md";       // 统一成大写文件名
        if (!rel || rel.split("/").some((x) => !x || x === "." || x === "..")) continue;
        if (rel === ".cc-source.json") continue;   // 来源记录只由官方目录安装时写（11-03 审查 I-13）
        const out = path.join(tmp, rel);
        await fs.promises.mkdir(path.dirname(out), { recursive: true });
        await fs.promises.writeFile(out, f.data);
      }
      curTmp = "";
      staged.push({ dir, tmp, dst, committed: false });
      opts?.onStaged?.(dir, tmp);
    }
    if (!staged.length) throw new Error(skipped.map((x) => `${x.name}：${x.why}`).join("；"));
    if (signal?.aborted) throw makeAbortError(signal);
    const ucb = ucAppBegin();
    let ucRecorded = false;
    fs.mkdirSync(targetSkillsDir, { recursive: true });
    try {
      for (const item of staged) {
        if (fs.existsSync(item.dst)) {
          skipped.push({ name: item.dir, why: tz("已有同名技能") });
          continue;
        }
        fs.renameSync(item.tmp, item.dst);
        item.committed = true;
        dirs.push(item.dir);
        opts?.onCommitted?.(item.dir);
      }
    } finally {
      if (dirs.length && !ucRecorded) {
        ucRecorded = true;
        ucAppWrote(dirs.map((d) => `${rootsCfg.primaryRel}/${d}/`), ucb);
      }
    }
    if (!dirs.length) throw new Error(skipped.map((x) => `${x.name}：${x.why}`).join("；"));
    return { ok: true, dir: dirs.join("、"), dirs, skipped };
  } catch (e) {
    if (dirs.length && e && typeof e === "object") e.committedDirs = [...dirs];
    throw e;
  } finally {
    if (curTmp) {
      try { fs.rmSync(curTmp, { recursive: true, force: true }); }
      catch { /* 清理进行中的临时目录失败，不覆盖原始异常 */ }
    }
    for (const item of staged) {
      if (item.committed) continue;
      try { fs.rmSync(item.tmp, { recursive: true, force: true }); }
      catch { /* 清理未提交或跳过项的暂存目录失败，不覆盖原始异常 */ }
    }
  }
}
