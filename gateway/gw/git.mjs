import fs from "node:fs";
import path from "node:path";
import { log, tz } from "./config.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { planGitBranchSwitch } from "./gitsafe.mjs";
import {
  EMPTY_TREE, EMPTY_TREE_256, GIT_MAX, GIT_STATUS_MAX_BYTES, GIT_TRUST_MAX, _gitTrustForTest,
  buildSafeGitSubprocessEnv, checkGitTrustReadOnly, git, gitGate, gitNet,
  gitNetHuman, gitPrivate, gitRel, gitRepo, recordGitTrust, runHardenedGitFetch,
} from "./git-exec.mjs";

export {
  GIT_TRUST_MAX, GIT_STATUS_MAX_BYTES, recordGitTrust, _gitTrustForTest,
  buildSafeGitSubprocessEnv, checkGitTrustReadOnly, runHardenedGitFetch,
};
/** 暂存的重命名：新路径 → 旧路径。不截断（状态列表最多 1000 项，这里要全量）；读不出来返回 null，别当成「没有重命名」 */
async function gitRenames(root) {
  const r = await git(root, ["status", "--porcelain=v1", "-z", "--untracked-files=no"], { max: 64 << 20 });
  const m = new Map(); if (r.code) return null;
  const parts = r.out.split("\0");
  for (let i = 0; i < parts.length; i++) {
    const s = parts[i]; if (!s) continue;
    if (s[0] === "R" || s[0] === "C") { const orig = parts[++i]; if (s[0] === "R") m.set(s.slice(3), orig); }
  }
  return m;
}

async function gitStatus(root) {
  // 未跟踪文件很多时 status 输出会超过默认 768KB，被当成“输出太长”整块失败（196 Git 域第 2 条）。
  // 这里放宽到 16MB，解析仍然只留前 1000 项并标 truncated
  const r = await git(root, ["status", "--porcelain=v1", "-z", "-b", "--untracked-files=all"], { max: GIT_STATUS_MAX_BYTES });
  if (r.code) return { error: r.err };
  const parts = r.out.split("\0");
  const out = { root, branch: "", upstream: "", ahead: 0, behind: 0, files: [] };
  for (let i = 0; i < parts.length; i++) {
    const s = parts[i]; if (!s) continue;
    if (s.startsWith("## ")) {
      const m = s.slice(3).match(/^(.+?)(?:\.\.\.(\S+))?(?: \[(.+)\])?$/);
      if (m) {
        out.branch = m[1].replace(/^No commits yet on /, "");
        out.upstream = m[2] || "";
        const a = (m[3] || "").match(/ahead (\d+)/), b = (m[3] || "").match(/behind (\d+)/);
        out.ahead = a ? +a[1] : 0; out.behind = b ? +b[1] : 0;
      }
      continue;
    }
    const x = s[0], y = s[1], file = s.slice(3);
    const f = { path: file, x, y };
    if (x === "R" || x === "C") f.orig = parts[++i];
    f.kind = x === "?" ? "new" : (x === "U" || y === "U" || (x === "A" && y === "A") || (x === "D" && y === "D")) ? "conflict"
      : (x === "D" || y === "D") ? "deleted" : (x === "A") ? "added" : (x === "R") ? "renamed" : "modified";
    f.staged = x !== " " && x !== "?";
    out.files.push(f);
    if (out.files.length >= 1000) { out.truncated = true; break; }
  }
  // 每个文件的增删行数（工作区对 HEAD；新文件按行数算；-z 下重命名条目为 "<add>\t<del>\t\0<old>\0<new>\0"）
  const ns = await git(root, ["diff", "HEAD", "--numstat", "-z"]);
  if (!ns.code) {
    const map = new Map();
    const parts = ns.out.split("\0");
    for (let i = 0; i < parts.length; i++) {
      const rec = parts[i];
      if (!rec) continue;
      const ren = rec.match(/^(\d+|-)\t(\d+|-)\t$/);
      if (ren) {
        const newPath = parts[i + 2];
        if (newPath) map.set(newPath, [ren[1], ren[2]]);
        i += 2;
        continue;
      }
      const m = rec.match(/^(\d+|-)\t(\d+|-)\t(.+)$/);
      if (m) map.set(m[3], [m[1], m[2]]);
    }
    for (const f of out.files) { const n = map.get(f.path); if (n) { f.add = n[0] === "-" ? null : +n[0]; f.del = n[1] === "-" ? null : +n[1]; } }
  }
  // 未跟踪文件的行数只用于 +N 展示。给总读取量封顶，别让浏览一个含很多大文件的目录把事件循环同步卡死
  // （审查 11-05：1000 个 2MB 文件 ≈ 2GB 同步读）
  let readBudget = 8 << 20;
  for (const f of out.files) if (f.kind === "new" && f.add == null && readBudget > 0) {
    // 只数普通文件、不跟软链：未跟踪的软链指向 /dev/zero 时 stat 报 0 字节，一读就读不完（11-03 审查 L-7）
    try {
      const st = fs.lstatSync(path.join(root, f.path));
      if (st.isFile() && st.size < 2 << 20 && st.size <= readBudget) {
        readBudget -= st.size;
        const t = fs.readFileSync(path.join(root, f.path));
        f.add = t.includes(0) ? null : (t.length ? t.toString("utf8").split("\n").length - (t[t.length - 1] === 10 ? 1 : 0) : 0);
        f.del = 0; f.binary = t.includes(0);
      }
    } catch (e) {
      if (e?.code !== "ENOENT") log(`[git] 统计未跟踪文件行数跳过 ${f.path}：${e?.message || e}`);
    }
  }
  return out;
}

async function handleGit(req, res, p, u) {
  const q = (k) => u.searchParams.get(k) || "";
  let body = {};
  if (req.method === "POST") {
    body = await readJsonObj(req, res);
    if (!body) return;
  }
  const act = p.slice("/api/git/".length);
  const repo = await gitRepo(req.method === "POST" ? body.dir : q("dir"));
  // 还不是仓库：只允许「建一个」（私有目录除外）
  if (repo.notRepo && act === "init" && req.method === "POST") {
    if (gitPrivate(repo.dir)) return sendJson(res, 403, { error: "forbidden" });
    const r = await git(repo.dir, ["init"]);
    log(`[git] 新建仓库 ${repo.dir}`);
    return sendJson(res, r.code ? 500 : 200, r.code ? { error: r.err } : { ok: true, root: repo.dir });
  }
  if (repo.error) {
    // status 照旧 200 + notRepo，面板好显示“在这里建仓库”；其它动作（推送/提交/丢弃/切换）回 409。
    // 以前一律 200，api() 当成成功，界面会提示“完成”（196 Git 域第 4 条）
    const code = repo.status || (repo.notRepo ? (act === "status" ? 200 : 409) : 400);
    return sendJson(res, code, { error: repo.error, notRepo: !!repo.notRepo, dir: repo.dir,
      message: repo.notRepo && act !== "status" ? tz("这个文件夹已经不是 git 仓库了") : undefined });
  }
  const root = repo.root;

  if (act === "status") return sendJson(res, 200, await gitStatus(root));

  if (act === "diff") {
    // file 为空 = 整个工作区；commit 有值 = 那次提交里的改动
    const commit = q("commit"), file = q("file") ? gitRel(root, q("file")) : "";
    if (q("file") && file == null) return sendJson(res, 400, { error: "outside repo" });
    let r;
    if (commit) {
      if (!/^[0-9a-f]{4,64}$/i.test(commit)) return sendJson(res, 400, { error: "bad commit" });
      // 与提交详情一样按第一父比较；单文件也要让 Git 在限制路径之前找出改名来源。
      r = await git(root, ["show", "--format=", "--patch", "--diff-merges=first-parent", "-M", ...(file ? ["--follow"] : []), commit, ...(file ? ["--", file] : [])]);
    } else {
      const st = file ? await git(root, ["status", "--porcelain=v1", "-z", "--", file]) : null;
      if (st && st.out.startsWith("??")) r = await git(root, ["diff", "--no-index", "--", "/dev/null", file]);
      else {
        const head = await git(root, ["rev-parse", "--verify", "-q", "HEAD"]);
        // 还没有第一次提交：和空树比（看的是工作区现在的样子）。以前用 --cached 只看暂存那份，暂存后又改过的文件
        // 对比里是旧的、提交时 add -A 进去的却是新的（#146-2）。sha256 仓库的空树是另一个哈希
        let base = "HEAD";
        if (head.code) { const fmt = await git(root, ["rev-parse", "--show-object-format"]); base = fmt.out.trim() === "sha256" ? EMPTY_TREE_256 : EMPTY_TREE; }
        const paths = file ? [file] : [];
        // 限定到新路径的 status 把暂存的改名报成 A。带上旧路径才能和整份对比得到同一组红绿行。
        if (st && /^[AR]/.test(st.out)) {
          const renames = await gitRenames(root);
          if (!renames) return sendJson(res, 500, { error: tz("读取失败") });
          if (renames.has(file)) paths.unshift(renames.get(file));
        }
        r = await git(root, ["diff", base, "-M", ...(file ? ["--", ...paths] : [])]);
      }
      if (r.code === 1 && r.out) r.code = 0;            // --no-index 有差异时退出码是 1
    }
    // 输出太大被中途杀掉时，把已经拿到的部分按截断返回：以前直接 500，“只显示前一部分”的提示永远走不到（196 Git 域第 10 条）
    if (r.code && !r.over) return sendJson(res, 500, { error: r.err });
    return sendJson(res, 200, { root, file, commit, diff: r.out.slice(0, GIT_MAX), truncated: !!r.over || r.out.length > GIT_MAX });
  }

  if (act === "log") {
    const n = Math.min(200, Math.max(1, +q("n") || 50)), skip = Math.max(0, +q("skip") || 0);
    const file = q("file") ? gitRel(root, q("file")) : "";
    if (q("file") && file == null) return sendJson(res, 400, { error: "outside repo" });
    const r = await git(root, ["log", `-n${n}`, `--skip=${skip}`, "--format=%H%x1f%h%x1f%an%x1f%at%x1f%s%x1f%D%x1e", ...(file ? ["--follow", "--", file] : [])]);
    if (r.code) {
      // 真的是还没有提交才回空列表；仓库坏了、没权限这类失败不能画成“还没有提交记录”（196 Git 域第 3 条）
      if (/does not have any commits|no commits yet/i.test(r.err)) return sendJson(res, 200, { root, commits: [], more: false });
      return sendJson(res, 500, { error: r.err || tz("读不出提交历史") });
    }
    const commits = r.out.split("\x1e").map((s) => s.trim()).filter(Boolean).map((s) => {
      const [hash, short, author, at, subject, refs] = s.split("\x1f");
      return { hash, short, author, at: +at * 1000, subject, refs: refs || "" };
    });
    return sendJson(res, 200, { root, commits, more: commits.length === n });
  }

  if (act === "show") {
    const c = q("commit");
    if (!/^[0-9a-f]{4,64}$/i.test(c)) return sendJson(res, 400, { error: "bad commit" });
    const meta = await git(root, ["show", "-s", "--format=%H%x1f%an%x1f%ae%x1f%at%x1f%B", c]);
    if (meta.code) return sendJson(res, 404, { error: meta.err });
    const [hash, author, email, at, message] = meta.out.split("\x1f");
    // 合并提交按第一父比较，与普通提交 show 等价（196 Git 域第 7 条）
    const par = await git(root, ["rev-parse", "-q", "--verify", c + "^1"]);
    const base = par.code ? "" : par.out.trim();
    const ns = base ? await git(root, ["diff", "--numstat", "-M", "-z", base, c]) : await git(root, ["show", "--format=", "--numstat", "-M", "-z", c]);
    const nm = base ? await git(root, ["diff", "--name-status", "-M", "-z", base, c]) : await git(root, ["show", "--format=", "--name-status", "-M", "-z", c]);
    if (ns.code || nm.code) return sendJson(res, 500, { error: tz("读不出这次提交的文件列表") });
    const files = [], a = nm.out.split("\0").filter((x) => x !== "");
    for (let i = 0; i < a.length; i++) {
      const s = a[i][0], f = { status: s, path: a[++i] };
      if (s === "R" || s === "C") { f.orig = f.path; f.path = a[++i]; }
      files.push(f);
    }
    const byPath = new Map(files.map((f) => [f.path, f])), nums = ns.out.split("\0");
    for (let i = 0; i < nums.length; i++) {
      const rec = nums[i]; if (!rec) continue;
      const m = rec.match(/^(\d+|-)\t(\d+|-)\t(.*)$/); if (!m) continue;
      let filePath = m[3];
      if (filePath === "") { i++; filePath = nums[++i] || ""; }
      const f = byPath.get(filePath);
      if (f) { f.add = m[1] === "-" ? null : +m[1]; f.del = m[2] === "-" ? null : +m[2]; }
    }
    return sendJson(res, 200, { root, hash, author, email, at: +at * 1000, message: (message || "").trim(), files });
  }

  if (act === "branches") {
    const r = await git(root, ["for-each-ref", "--sort=-committerdate",
      "--format=%(refname)%1f%(refname:short)%1f%(upstream:short)%1f%(upstream:track)%1f%(objectname:short)%1f%(committerdate:unix)%1f%(HEAD)%1f%(contents:subject)", "refs/heads", "refs/remotes"]);
    if (r.code) return sendJson(res, 500, { error: r.err });
    const local = [], remote = [];
    for (const l of r.out.split("\n")) {
      if (!l) continue;
      const [ref, name, upstream, track, hash, at, head, subject] = l.split("\x1f");
      const b = { name, upstream, hash, at: +at * 1000, subject: (subject || "").slice(0, 120) };
      if (ref.startsWith("refs/heads/")) {
        const a = (track || "").match(/ahead (\d+)/), be = (track || "").match(/behind (\d+)/);
        local.push({ ...b, current: head === "*", ahead: a ? +a[1] : 0, behind: be ? +be[1] : 0, gone: /gone/.test(track || "") });
      } else if (!ref.endsWith("/HEAD")) remote.push(b);
    }
    // 远端分支里已经有本地对应的就不重复列
    const tracked = new Set(local.map((b) => b.upstream).filter(Boolean));
    const rem = await git(root, ["remote"]);
    return sendJson(res, 200, { root, local, remote: remote.filter((b) => !tracked.has(b.name)), remotes: rem.out.split("\n").filter(Boolean) });
  }

  if (req.method !== "POST") return sendJson(res, 404, { error: "unknown" });

  // 下面都会照仓库配置执行命令（过滤器、钩子、sshCommand…）：仓库自己配了这类东西，先让用户确认
  if (["fetch", "pull", "push", "switch", "commit", "discard"].includes(act)) {
    const g = await gitGate(root, body);
    if (g) return sendJson(res, 409, g);
  }

  if (act === "fetch" || act === "pull" || act === "push") {
    const st = await gitStatus(root);
    if (st.error) return sendJson(res, 500, { error: st.error });
    let args;
    if (act === "fetch") args = ["fetch", "--prune", "--all"];
    else if (act === "pull") {
      if (!st.upstream) return sendJson(res, 409, { error: "no_upstream", message: tz("当前分支没有对应的远端分支，先推送一次建立关联。") });
      if (st.files.some((f) => f.kind === "conflict")) return sendJson(res, 409, { error: "conflict", message: tz("还有没解决的冲突，先处理完再拉取。") });
      args = ["pull", "--ff-only"];      // 只快进：分叉了就停下说清楚，不替用户做合并
    } else {
      if (!st.branch || st.branch === "HEAD (no branch)")     /* git status -b 游离时固定这么写；header、HEAD-notes 是正常分支（#148-4） */ return sendJson(res, 409, { error: "detached", message: tz("现在不在任何分支上，先切到一个分支再推送。") });
      if (st.upstream) args = ["push"];
      else {
        const rem = (await git(root, ["remote"])).out.split("\n").filter(Boolean);
        if (!rem.length) return sendJson(res, 409, { error: "no_remote", message: tz("这个仓库还没有设置远端（remote）。") });
        const to = rem.includes("origin") ? "origin" : rem[0];
        // 远端名来自仓库配置（别人给的仓库能手写成 --receive-pack=… 这种）：只收普通名字，再用 -- 隔开参数
        if (!/^[A-Za-z0-9._/-]+$/.test(to) || to.startsWith("-") || st.branch.startsWith("-")) return sendJson(res, 409, { error: "bad_remote", message: tz("远端名不合法") });
        args = ["push", "-u", "--", to, st.branch];       // 第一次推：顺便建立关联，以后直接推/拉
      }
    }
    const t0 = Date.now();
    const r = await gitNet(root, args);
    log(`[git] ${act} ${r.code ? "失败" : "完成"}（${Date.now() - t0}ms）@ ${root}`);
    if (r.code) {
      const human = gitNetHuman(r.err + "\n" + r.out);
      const code = /Not possible to fast-forward|diverg/i.test(r.err) ? "diverged" : /\[rejected\]|non-fast-forward|fetch first/i.test(r.err) ? "rejected" : "";
      return sendJson(res, 500, { error: human || r.err.split("\n").slice(-3).join("\n") || tz("失败"), code, detail: (r.err || r.out).slice(-2000) });
    }
    const after = await gitStatus(root);
    const msg = act === "fetch" ? (after.behind ? tz("已抓取：远端有 {n} 个新提交", { n: after.behind }) : tz("已抓取：没有新提交"))
      : act === "pull" ? (/Already up to date/i.test(r.out) ? tz("已经是最新的") : tz("已拉取"))
      : (/Everything up-to-date/i.test(r.err) ? tz("没有要推送的提交") : tz("已推送"));
    return sendJson(res, 200, { ok: true, message: msg, ahead: after.ahead, behind: after.behind, upstream: after.upstream });
  }

  if (act === "switch") {
    const name = String(body.branch || "").trim();
    const create = !!body.create;
    const plan = await planGitBranchSwitch(git, root, name, create);
    if (!plan.ok) return sendJson(res, plan.status, plan.body);
    const st = await gitStatus(root);
    // status 失败时 st.files 不存在，以前这里抛 TypeError 变成 500（196 Git 域第 9 条）
    if (st.error) return sendJson(res, 500, { error: st.error });
    if (st.files.some((f) => f.kind === "conflict")) return sendJson(res, 409, { error: tz("还有没解决的冲突，先处理完再切换。") });
    const r = await git(root, plan.args);
    if (r.code) return sendJson(res, 409, { error: gitNetHuman(r.err) || r.err.split("\n").slice(0, 4).join("\n") });
    const cur = await git(root, ["branch", "--show-current"]);
    log(`[git] ${create ? "新建并切到" : "切到"} ${cur.out.trim()} @ ${root}`);
    // 没提交的改动会跟着带过去（git 允许时）——告诉用户一声
    const carried = st.files.length;
    return sendJson(res, 200, { ok: true, branch: cur.out.trim(), message: carried ? tz("已切到 {b}（{n} 个没提交的改动一起带过来了）", { b: cur.out.trim(), n: carried }) : tz("已切到 {b}", { b: cur.out.trim() }) });
  }

  if (act === "commit") {
    const msg = String(body.message || "").trim();
    if (!msg) return sendJson(res, 400, { error: tz("写一句提交说明") });
    // 不给 files（null）= 全部提交；给了就只提交这些：有一项不在仓库里、或一项都没有，都直接拒绝，
    // 不能悄悄退化成全仓提交（#106 07-011）
    let files = null, olds = [];
    if (Array.isArray(body.files)) {
      files = body.files.map((f) => gitRel(root, String(f)));
      if (!files.length) return sendJson(res, 400, { error: tz("没选要提交的文件") });
      if (files.some((f) => !f)) return sendJson(res, 400, { error: tz("要提交的文件不在这个仓库里") });
      // 选了一个暂存的重命名：旧路径的删除要一起提交，不然旧文件留在提交里、删除还挂在暂存区（#106 07-003）
      const ren = await gitRenames(root);
      if (!ren) return sendJson(res, 500, { error: tz("读不出仓库的改动列表，没有提交") });
      olds = files.filter((f) => ren.has(f)).map((f) => ren.get(f)).filter((o) => !files.includes(o));
    }
    // 冲突没解决时不能提交：以前只有 pull/switch 查这道，提交路径会把 <<<<<<< 一起提交（0.6.10 审计 195-S.2）
    const st = await gitStatus(root);
    if (st.error) return sendJson(res, 500, { error: st.error });
    if (st.files.some((f) => f.kind === "conflict")) return sendJson(res, 409, { error: "conflict", message: tz("还有没解决的冲突，先处理完再提交。") });
    // 合并进行中不能带路径提交（git 会拒绝半截提交）。全选时按无路径提交，只选一部分则直接说清楚
    const merging = !(await git(root, ["rev-parse", "-q", "--verify", "MERGE_HEAD"])).code;
    if (files && merging) {
      const sel = new Set(files);
      if (st.files.some((f) => !sel.has(f.path))) return sendJson(res, 409, { error: "merge_partial", message: tz("合并还没提交：要么把全部改动一起提交，要么先撤销不想提交的改动。") });
    }
    const who = await git(root, ["config", "user.email"]);
    if (!who.out.trim()) return sendJson(res, 409, { error: "no_identity", message: tz("还没设置 git 的名字和邮箱（提交记录里署名用）。") });
    const add = files ? await git(root, ["add", "-A", "--", ...files]) : await git(root, ["add", "-A"]);
    if (add.code) return sendJson(res, 500, { error: add.err });
    const r = await git(root, ["commit", "-F", "-", ...(files && !merging ? ["--", ...files, ...olds] : [])], { input: msg + "\n" });
    if (r.code) return sendJson(res, 500, { error: r.err || r.out.trim() });
    const h = await git(root, ["rev-parse", "--short", "HEAD"]);
    log(`[git] 提交 ${h.out.trim()} @ ${root}`);
    return sendJson(res, 200, { ok: true, hash: h.out.trim(), message: tz("已提交 {hash}", { hash: h.out.trim() }) });
  }

  if (act === "identity") {
    const name = String(body.name || "").trim(), email = String(body.email || "").trim();
    if (!name || !/^[^@\s]+@[^@\s]+$/.test(email) || name.startsWith("-") || email.startsWith("-") || /[\r\n\x00-\x1f\x7f]/.test(name + email)) {
      return sendJson(res, 400, { error: tz("名字和邮箱都要填") });
    }
    const r1 = await git(root, ["config", "--global", "--", "user.name", name]);
    if (r1.code) return sendJson(res, 500, { error: r1.err || r1.out.trim() || "git config user.name failed" });
    const r2 = await git(root, ["config", "--global", "--", "user.email", email]);
    if (r2.code) return sendJson(res, 500, { error: r2.err || r2.out.trim() || "git config user.email failed" });
    return sendJson(res, 200, { ok: true });
  }
  if (act === "discard") {
    const file = gitRel(root, String(body.file || ""));
    if (!file) return sendJson(res, 400, { error: "file required" });
    const st = await git(root, ["status", "--porcelain=v1", "-z", "--", file]);
    if (st.code) return sendJson(res, 500, { error: st.err || tz("读不出这个文件的状态") });
    if (!st.out) return sendJson(res, 200, { ok: true, message: tz("没有改动") });
    if (st.out.startsWith("??")) {
      try { fs.rmSync(path.join(root, file), { recursive: true, force: true }); } catch (e) { return sendJson(res, 500, { error: e.message }); }
    } else {
      const inHead = !(await git(root, ["cat-file", "-e", "HEAD:" + file])).code;
      if (inHead) {
        const r = await git(root, ["checkout", "HEAD", "--", file]);
        if (r.code) return sendJson(res, 500, { error: r.err });
      } else {
        const ren = await gitRenames(root);
        if (!ren) return sendJson(res, 500, { error: tz("读不出仓库的改动列表，没有撤销") });
        const orig = ren.get(file);
        let isDir = false; try { isDir = fs.lstatSync(path.join(root, file)).isDirectory(); } catch { /* 无法 stat 按非目录处理 */ }
        if (isDir) return sendJson(res, 400, { error: tz("一次只能撤销一个文件") });
        if (orig && fs.existsSync(path.join(root, orig))) return sendJson(res, 409, { error: tz("{f} 那里已经有个文件了，先挪开再撤销", { f: orig }) });
        const r = await git(root, ["rm", "--cached", "-f", "-q", "--", file]);
        if (r.code) return sendJson(res, 500, { error: r.err });
        try { fs.rmSync(path.join(root, file), { recursive: true, force: true }); } catch (e) { return sendJson(res, 500, { error: e.message }); }
        if (orig) { const o = await git(root, ["checkout", "HEAD", "--", orig]); if (o.code) return sendJson(res, 500, { error: o.err }); }
      }
    }
    log(`[git] 撤销 ${file} @ ${root}`);
    return sendJson(res, 200, { ok: true, message: tz("已撤销") });
  }
  return sendJson(res, 404, { error: "unknown" });
}

// ── 路由：/api/git/ ──
export async function routeGit(req, res, u, p) {
  if (p.startsWith("/api/git/")) return handleGit(req, res, p, u);
  return NEXT;
}
export const _gitForTest = git;   // 只给测试用
