import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX, log, tz } from "./config.mjs";
import { writeAtomic } from "./statefile.mjs";

// ── git 的 safe.directory：只信任登记过的项目目录，不再一律 * ──
// /sdcard 上的文件属主是系统（media_rw），git 会以 dubious ownership 拒绝那里的仓库，所以以前往 ~/.gitconfig 写了 safe.directory = *。
// 代价：共享存储谁都能写，别的应用在那里放一个带 core.fsmonitor / hooks 之类配置的仓库，
// Claude 或终端在里面跑一句 git status 就以本应用的身份执行了它的命令（0.6.9 审计 P1-10）。
// 网关自己的 Git 面板另有一套（git.mjs：只读命令把会执行命令的配置覆盖掉），这里管的是 Claude 和终端里的 git。
// 现在只信任：用户登记过的项目目录（和它下面的子目录）。工作区、home 里的仓库属主就是本应用，git 本来就信任，不用列。
// 托管块用注释标出来，用户自己写在 ~/.gitconfig 里的别的设置不动。

const BEGIN = "# >>> cccodroid 托管：git 只信任登记过的项目目录（自动生成，别手改；见 gateway/gw/gitsafe.mjs）";
const END = "# <<< cccodroid 托管";
// 旧版网关写进去的那一段（原样认，用户自己写的 safe.directory 不碰）
const LEGACY = /(^|\n)\[safe\]\n\tdirectory = \*\n/;

/** 按项目目录重写托管块。dirs：项目目录（绝对路径） */
export function syncGitSafe(dirs) {
  if (!PREFIX) return;                      // 只管 HachiNeo 自己的 HOME
  const gc = path.join(CFG.home, ".gitconfig");
  let cur = "";
  try { cur = fs.readFileSync(gc, "utf8"); } catch (e) { if (e.code !== "ENOENT") return log(`[git] 读 .gitconfig 失败：${e.code || e.message}`); }
  let body = cur.replace(LEGACY, "$1");
  const i = body.indexOf(BEGIN), j = body.indexOf(END);
  if (i >= 0 && j > i) body = body.slice(0, i) + body.slice(j + END.length).replace(/^\n/, "");
  // G7：BEGIN 在、END 丢了（手改、损坏、写一半被中断）：旧块没有终点，上面那句切不掉它，旧的 safe.directory 永久残留，
  // 被移出登记表的项目仍被 git 信任，新块还追加在后面造成新旧并存。托管块总由 syncGitSafe 追加在文件末尾，
  // 所以 BEGIN 之后全是残块，整段去掉；BEGIN 之前用户自己的配置不动。
  else if (i >= 0) body = body.slice(0, i);
  const list = [...new Set(dirs.filter((d) => typeof d === "string" && path.isAbsolute(d)).map((d) => d.replace(/\/+$/, "")))]
    // 换行、引号、反斜杠、控制字符会把 git 配置写坏；# / ; 用双引号包裹防止 git 按注释截断路径（P1-23）
    .filter((d) => d && !/[\n\r"\\\x00-\x1f]/.test(d));
  let block = "";
  if (list.length) block = [BEGIN, "[safe]", ...list.flatMap((d) => [`\tdirectory = "${d}"`, `\tdirectory = "${d}/*"`]), END].join("\n") + "\n";
  const out = (body && !body.endsWith("\n") ? body + "\n" : body) + block;
  if (out === cur) return;
  if (!writeAtomic(gc, out, { mode: 0o644 })) log(`[git] 写 .gitconfig 失败`);
}

/** 分支名快筛 + git check-ref-format --branch 校验，并在切远端分支时拦截同名未关联本地分支冲突 */
export function isSafeBranchNameSyntax(name) {
  if (!name || name === "@" || name.startsWith("-") || name.startsWith("/") || name.startsWith(".")) return false;
  return !/[\x00-\x1f\x7f\s~^:?*\[\\]|\.\.|@\{|\/\/|\/\.|\.lock(?:\/|$)|\/$|\.$/.test(name);
}

export async function planGitBranchSwitch(gitFn, root, name, create) {
  if (!isSafeBranchNameSyntax(name)) return { ok: false, status: 400, body: { error: tz("分支名不合法") } };
  const refCheck = await gitFn(root, ["check-ref-format", "--branch", name]);
  if (refCheck.code) return { ok: false, status: 400, body: { error: tz("分支名不合法") } };
  if (create) return { ok: true, args: ["switch", "-c", name] };
  const local = await gitFn(root, ["rev-parse", "--verify", "-q", "refs/heads/" + name]);
  if (!local.code) return { ok: true, args: ["switch", name] };
  const isRemote = await gitFn(root, ["rev-parse", "--verify", "-q", "refs/remotes/" + name]);
  if (isRemote.code) return { ok: true, args: ["switch", name] };
  const remotes = (await gitFn(root, ["remote"])).out.split("\n").map((s) => s.trim()).filter(Boolean)
    .sort((a, b) => b.length - a.length);
  const matchedRemote = remotes.find((rm) => name.startsWith(rm + "/"));
  const shortName = matchedRemote ? name.slice(matchedRemote.length + 1) : (name.match(/^([^/]+)\/(.+)$/)?.[2] || "");
  if (shortName) {
    const shortLocal = await gitFn(root, ["rev-parse", "--verify", "-q", "refs/heads/" + shortName]);
    if (!shortLocal.code) {
      return {
        ok: false,
        status: 409,
        body: {
          error: tz("本地已经有名为 {b} 的分支，且尚未关联 {r}。请直接切到本地分支 {b}，或先删掉/重命名本地分支再检出远端分支。", { b: shortName, r: name }),
          code: "local_branch_exists",
          localBranch: shortName,
        },
      };
    }
  }
  return { ok: true, args: ["switch", "--track", name] };
}
