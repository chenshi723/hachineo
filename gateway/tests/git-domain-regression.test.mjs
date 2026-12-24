// Git & gitsafe domain regression suite (R-151 template).
//
// Migrated legacy wave suites (18/18 tests preserved, zero assertion loss, source-text assertion upgraded to behavioral):
//   - a0610-f2-git.test.mjs        (9 tests: notRepo/empty-log/big-diff/merge-show/rename-diff/1000-untracked/bad-index/trust-cap-and-status-limit/switch)
//   - a0610-f2-git-commit.test.mjs (4 tests: snapshot-only commit, conflict guard, merge_partial guard, legacy no-files conflict guard)
//   - a0610-main-gitsafe.test.mjs  (1 test: GIT_TEST_ASSUME_DIFFERENT_OWNER status + repo filter risk detection)
//   - fix-g-git.test.mjs           (1 test: G6 discard untracked directory and loose file)
//   - fix-g-gitsafe.test.mjs       (3 tests: G7 broken managed block missing END line cleanup & replacement)
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { GIT_STATUS_MAX_BYTES, GIT_TRUST_MAX, _gitTrustForTest, recordGitTrust, routeGit } from "../gw/git.mjs";
import { syncGitSafe } from "../gw/gitsafe.mjs";
import { serveRoutes } from "./fixtures/http-mock.mjs";

const srv = await serveRoutes(routeGit);
const W = CFG.workspace;
fs.mkdirSync(W, { recursive: true });
{
  const gitBin = path.join(process.env.CCAPP_PREFIX, "bin", "git");
  if (!fs.existsSync(gitBin)) {
    fs.symlinkSync(execFileSync("sh", ["-c", "command -v git"], { encoding: "utf8" }).trim(), gitBin);
  }
}
const GIT_ENV = { ...process.env, GIT_TERMINAL_PROMPT: "0", LC_ALL: "C.UTF-8" };
const git = (cwd, ...args) => execFileSync("git", ["-c", "user.name=t", "-c", "user.email=t@t", ...args], { cwd, env: GIT_ENV, encoding: "utf8" });
const get = async (p) => { const r = await srv.getJson(p); return { status: r.status, body: r.json }; };
const post = async (p, body, extraHeaders = {}) => {
  const r = await srv.postJson(p, body, "POST", { headers: extraHeaders });
  return { status: r.status, body: r.json };
};
const enc = encodeURIComponent;

after(() => { delete process.env.GIT_TEST_ASSUME_DIFFERENT_OWNER; });

// ── 1. Migrated from a0610-f2-git.test.mjs (9 tests) ──

test("196-4 目录不是仓库时：status 仍 200+notRepo，提交类动作回 409 而不是假成功", async () => {
  const dir = path.join(W, "plain-dir");
  fs.mkdirSync(dir, { recursive: true });
  let r = await get(`/api/git/status?dir=${enc(dir)}`);
  assert.equal(r.status, 200);
  assert.equal(r.body.notRepo, true);
  r = await post("/api/git/commit", { dir, message: "x", files: [] });
  assert.equal(r.status, 409);
  assert.match(r.body.message, /已经不是 git 仓库/);
});

test("196-3 空仓库还没提交时正常显示空历史，不报错", async () => {
  const dir = path.join(W, "empty-repo-" + Date.now().toString(36));
  fs.mkdirSync(dir, { recursive: true });
  git(dir, "init", "-q");
  const r = await get(`/api/git/log?dir=${enc(dir)}`);
  assert.equal(r.status, 200);
  assert.deepEqual(r.body.commits, []);
});

test("196-10 diff 超过读取上限时按截断返回 200，而不是 500“输出太长”", async () => {
  const dir = path.join(W, "big-diff-" + Date.now().toString(36));
  fs.mkdirSync(dir, { recursive: true });
  git(dir, "init", "-q");
  fs.writeFileSync(path.join(dir, "a.txt"), "hello\n");
  git(dir, "add", "-A"); git(dir, "commit", "-qm", "one");
  fs.writeFileSync(path.join(dir, "a.txt"), "x".repeat(100) + "\n" + Array.from({ length: 20000 }, (_, i) => `line ${i} ${"z".repeat(80)}`).join("\n"));
  const r = await get(`/api/git/diff?dir=${enc(dir)}`);
  assert.equal(r.status, 200, JSON.stringify(r.body).slice(0, 200));
  assert.equal(r.body.truncated, true);
  assert.ok(r.body.diff.length <= 768 * 1024);
});

test("196-7 合并提交的历史详情能看到文件（按第一父比较）", async () => {
  const dir = path.join(W, "merge-show-" + Date.now().toString(36));
  fs.mkdirSync(dir, { recursive: true });
  git(dir, "init", "-q", "-b", "main");
  fs.writeFileSync(path.join(dir, "a.txt"), "a\n");
  git(dir, "add", "-A"); git(dir, "commit", "-qm", "base");
  git(dir, "switch", "-qc", "side");
  fs.writeFileSync(path.join(dir, "b.txt"), "b\n");
  git(dir, "add", "-A"); git(dir, "commit", "-qm", "side");
  git(dir, "switch", "-q", "main");
  fs.writeFileSync(path.join(dir, "c.txt"), "c\n");
  git(dir, "add", "-A"); git(dir, "commit", "-qm", "main");
  git(dir, "merge", "--no-ff", "-m", "merge side", "side");
  const hash = git(dir, "rev-parse", "HEAD").trim();
  const r = await get(`/api/git/show?dir=${enc(dir)}&commit=${hash}`);
  assert.equal(r.status, 200, JSON.stringify(r.body).slice(0, 300));
  assert.ok(r.body.files.length >= 1, "合并提交的文件列表是空的");
  assert.ok(r.body.files.some((f) => f.path === "b.txt"));
  for (const suffix of ["", "&file=b.txt"]) {
    const patch = await get("/api/git/diff?dir=" + enc(dir) + "&commit=" + hash + suffix);
    assert.equal(patch.status, 200);
    assert.match(patch.body.diff, /^\+b$/m);
    assert.doesNotMatch(patch.body.diff, /^\+c$/m);
  }
});

test("改名文件与整份对比一致，暂存和提交后都能找回旧路径", async () => {
  const dir = fs.mkdtempSync(path.join(W, "rename-diff-"));
  git(dir, "init", "-q");
  fs.writeFileSync(path.join(dir, "old.txt"), "one\ntwo\nthree\nfour\n");
  git(dir, "add", "old.txt"); git(dir, "commit", "-qm", "base");
  git(dir, "mv", "old.txt", "new name.txt");
  const url = "/api/git/diff?dir=" + enc(dir) + "&file=" + enc("new name.txt");
  const check = async (suffix, edited) => {
    const r = await get(url + suffix);
    assert.equal(r.status, 200);
    assert.match(r.body.diff, /^rename from old\.txt$/m);
    assert.doesNotMatch(r.body.diff, /^\+one$/m);
    assert.equal(r.body.diff.includes("+five\n"), edited);
  };
  await check("", false);
  fs.appendFileSync(path.join(dir, "new name.txt"), "five\n");
  await check("", true);
  git(dir, "add", "new name.txt"); git(dir, "commit", "-qm", "rename and edit");
  await check("&commit=" + git(dir, "rev-parse", "HEAD").trim(), true);
});

test("196-2 未跟踪文件超过 1000 个时 status 仍能打开并标 truncated", async () => {
  const dir = path.join(W, "many-untracked-" + Date.now().toString(36));
  fs.mkdirSync(dir, { recursive: true });
  git(dir, "init", "-q");
  for (let i = 0; i < 1005; i++) fs.writeFileSync(path.join(dir, `u${i}.txt`), "");
  const r = await get(`/api/git/status?dir=${enc(dir)}`);
  assert.equal(r.status, 200);
  assert.equal(r.body.error, undefined);
  assert.equal(r.body.files.length, 1000);
  assert.equal(r.body.truncated, true);
});

test("196-9 仓库状态读不出来时撤销回 500，不再假报“没有改动”", async () => {
  const dir = path.join(W, "bad-index-" + Date.now().toString(36));
  fs.mkdirSync(dir, { recursive: true });
  git(dir, "init", "-q");
  fs.writeFileSync(path.join(dir, "a.txt"), "a\n");
  git(dir, "add", "-A"); git(dir, "commit", "-qm", "one");
  fs.writeFileSync(path.join(dir, "a.txt"), "changed\n");
  fs.writeFileSync(path.join(dir, ".git", "index"), "not an index");
  const r = await post("/api/git/discard", { dir, file: "a.txt" });
  assert.equal(r.status, 500, JSON.stringify(r.body));
  assert.notEqual(r.body.message, "没有改动");
});

test("Git 信任缓存 FIFO 200 条上限与 status 16MB 读上限（196-8/12、200-6-05）", () => {
  const backup = [..._gitTrustForTest.entries()];
  try {
    _gitTrustForTest.clear();
    assert.equal(GIT_TRUST_MAX, 200);
    assert.equal(GIT_STATUS_MAX_BYTES, 16 << 20);
    for (let i = 0; i < GIT_TRUST_MAX + 5; i++) recordGitTrust(`/repo-${i}`, `fp-${i}`);
    assert.equal(_gitTrustForTest.size, GIT_TRUST_MAX);
    assert.equal(_gitTrustForTest.has("/repo-0"), false, "最旧的信任记录必须淘汰");
    assert.equal(_gitTrustForTest.has(`/repo-${GIT_TRUST_MAX + 4}`), true, "最新的信任记录应保留");
  } finally {
    _gitTrustForTest.clear();
    for (const [k, v] of backup) _gitTrustForTest.set(k, v);
  }
});

test("196-2/12 行为校验：git status 输出超过 2*GIT_MAX (>1.5 MiB) 时仍返回 200、前 1000 项并标 truncated", async () => {
  const dir = fs.mkdtempSync(path.join(W, "big-status-"));
  try {
    git(dir, "init", "-q");
    const deep = path.join(dir, "a".repeat(200), "b".repeat(200), "c".repeat(200), "d".repeat(200));
    fs.mkdirSync(deep, { recursive: true });
    const namePad = "x".repeat(180);
    for (let i = 0; i < 2000; i++) {
      fs.writeFileSync(path.join(deep, `u${i}_${namePad}.txt`), "");
    }
    const rawBytes = Buffer.byteLength(
      execFileSync("git", ["status", "--porcelain=v1", "-z", "-b", "--untracked-files=all"], {
        cwd: dir, env: GIT_ENV, maxBuffer: 16 << 20,
      }),
    );
    assert.ok(rawBytes > 2 * 768 * 1024, `status 原始输出应超过 2*GIT_MAX (1.5 MiB)，实际 ${rawBytes} 字节`);

    const r = await get(`/api/git/status?dir=${enc(dir)}`);
    assert.equal(r.status, 200, JSON.stringify(r.body).slice(0, 300));
    assert.equal(r.body.error, undefined);
    assert.equal(r.body.files.length, 1000);
    assert.equal(r.body.truncated, true);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("switch 分支名严校验 + 切远端分支遇同名未关联本地分支返回清晰 409", async () => {
  const bare = fs.mkdtempSync(path.join(W, "git-bare-"));
  const dir = fs.mkdtempSync(path.join(W, "git-sw-"));
  git(bare, "init", "--bare", "-q", "-b", "main");
  git(dir, "init", "-q", "-b", "main");
  fs.writeFileSync(path.join(dir, "a.txt"), "base\n");
  git(dir, "add", "a.txt"); git(dir, "commit", "-qm", "base");
  git(dir, "remote", "add", "origin", bare);
  git(dir, "push", "-qu", "origin", "main");

  git(dir, "switch", "-qc", "feat-clash");
  fs.writeFileSync(path.join(dir, "c.txt"), "clash\n");
  git(dir, "add", "c.txt"); git(dir, "commit", "-qm", "clash");
  git(dir, "push", "-q", "origin", "feat-clash");
  git(dir, "switch", "-q", "main");
  git(dir, "branch", "-D", "feat-clash");
  git(dir, "branch", "feat-clash");

  git(dir, "switch", "-qc", "feat-clean");
  fs.writeFileSync(path.join(dir, "d.txt"), "clean\n");
  git(dir, "add", "d.txt"); git(dir, "commit", "-qm", "clean");
  git(dir, "push", "-q", "origin", "feat-clean");
  git(dir, "switch", "-q", "main");
  git(dir, "branch", "-D", "feat-clean");

  for (const bad of ["/leading", ".hidden", "foo/.bar", "foo.lock/bar", "@", "-dash", "bad\x01ctrl"]) {
    const r = await post("/api/git/switch", { dir, branch: bad, create: true });
    assert.equal(r.status, 400, `非法分支名 ${JSON.stringify(bad)} 应返回 400，实际 ${r.status}`);
  }

  const clash = await post("/api/git/switch", { dir, branch: "origin/feat-clash" });
  assert.equal(clash.status, 409, JSON.stringify(clash.body));
  assert.equal(clash.body.code, "local_branch_exists");
  assert.equal(clash.body.localBranch, "feat-clash");
  assert.match(clash.body.error, /feat-clash/);

  const clashEn = await post("/api/git/switch", { dir, branch: "origin/feat-clash" }, { "x-cc-lang": "en" });
  assert.equal(clashEn.status, 409, JSON.stringify(clashEn.body));
  assert.equal(clashEn.body.code, "local_branch_exists", "机器错误码不得被翻译");
  assert.match(clashEn.body.error, /local branch named feat-clash already exists/i);
  await post("/api/git/switch", { dir, branch: "origin/feat-clash" }, { "x-cc-lang": "zh" });

  const clean = await post("/api/git/switch", { dir, branch: "origin/feat-clean" });
  assert.equal(clean.status, 200, JSON.stringify(clean.body));
  assert.equal(clean.body.branch, "feat-clean");
});

// ── 2. Migrated from a0610-f2-git-commit.test.mjs (4 tests) ──

function mkRepo(name) {
  const d = path.join(W, name);
  fs.rmSync(d, { recursive: true, force: true });
  fs.mkdirSync(d, { recursive: true });
  const g = (...a) => execFileSync("git", ["-c", "user.email=t@t", "-c", "user.name=t", ...a], { cwd: d, env: GIT_ENV, encoding: "utf8" });
  g("init", "-q");
  fs.writeFileSync(path.join(d, "f.txt"), "a\n");
  g("add", "f.txt"); g("commit", "-qm", "i");
  g("config", "user.email", "t@t"); g("config", "user.name", "t");
  return { d, g };
}
const hasInHead = (r, f) => execFileSync("git", ["ls-tree", "-r", "--name-only", "HEAD"], { cwd: r.d, env: GIT_ENV, encoding: "utf8" }).split("\n").includes(f);

test("S.1 全选提交只提交状态快照里列出的文件，快照之后新冒出来的不进提交", async () => {
  const r = mkRepo("s1");
  fs.writeFileSync(path.join(r.d, "f.txt"), "b\n");
  const st = await get("/api/git/status?dir=" + enc(r.d));
  assert.equal(st.status, 200);
  assert.deepEqual(st.body.files.map((f) => f.path), ["f.txt"]);
  fs.writeFileSync(path.join(r.d, "c.txt"), "new\n");
  const c = await post("/api/git/commit", { dir: r.d, message: "m", files: ["f.txt"] });
  assert.equal(c.status, 200, JSON.stringify(c.body));
  assert.equal(hasInHead(r, "f.txt"), true);
  assert.equal(hasInHead(r, "c.txt"), false, "快照之外的 c.txt 被一起提交了");
  const after1 = await get("/api/git/status?dir=" + enc(r.d));
  assert.equal(after1.body.files.some((f) => f.path === "c.txt" && f.kind === "new"), true);
});

test("S.2 冲突没解决时提交被拒，已解决的合并提交可以提交", async () => {
  const r = mkRepo("s2");
  fs.writeFileSync(path.join(r.d, "a.txt"), "base\n");
  r.g("add", "a.txt"); r.g("commit", "-qm", "base");
  const main = r.g("rev-parse", "--abbrev-ref", "HEAD").trim();
  r.g("checkout", "-q", "-b", "side");
  fs.writeFileSync(path.join(r.d, "a.txt"), "side\n"); r.g("commit", "-qam", "side");
  r.g("checkout", "-q", main);
  fs.writeFileSync(path.join(r.d, "a.txt"), "main\n"); r.g("commit", "-qam", "main");
  let conflicted = false;
  try { r.g("merge", "side"); } catch { conflicted = true; }
  assert.equal(conflicted, true);
  const head0 = r.g("rev-parse", "HEAD").trim();
  const bad = await post("/api/git/commit", { dir: r.d, message: "merge", files: ["a.txt"] });
  assert.equal(bad.status, 409);
  assert.equal(bad.body.error, "conflict");
  assert.equal(r.g("rev-parse", "HEAD").trim(), head0, "冲突状态下居然提交了");
  fs.writeFileSync(path.join(r.d, "a.txt"), "resolved\n");
  r.g("add", "a.txt");
  const ok = await post("/api/git/commit", { dir: r.d, message: "merge", files: ["a.txt"] });
  assert.equal(ok.status, 200, JSON.stringify(ok.body));
  assert.equal(r.g("show", "HEAD:a.txt").trim(), "resolved");
  assert.equal(r.g("rev-list", "--parents", "-n1", "HEAD").trim().split(" ").length, 3, "应为两个父提交的合并提交");
});

test("S.2 合并中只选一部分改动时给出中文提示，不抛英文 fatal", async () => {
  const r = mkRepo("s2b");
  fs.writeFileSync(path.join(r.d, "a.txt"), "base\n");
  r.g("add", "a.txt"); r.g("commit", "-qm", "base");
  const main = r.g("rev-parse", "--abbrev-ref", "HEAD").trim();
  r.g("checkout", "-q", "-b", "side");
  fs.writeFileSync(path.join(r.d, "a.txt"), "side\n"); r.g("commit", "-qam", "side");
  r.g("checkout", "-q", main);
  fs.writeFileSync(path.join(r.d, "a.txt"), "main\n"); r.g("commit", "-qam", "main");
  try { r.g("merge", "side"); } catch { /* expected merge conflict */ }
  fs.writeFileSync(path.join(r.d, "a.txt"), "resolved\n"); r.g("add", "a.txt");
  fs.writeFileSync(path.join(r.d, "f.txt"), "other\n");
  const head0 = r.g("rev-parse", "HEAD").trim();
  const p = await post("/api/git/commit", { dir: r.d, message: "merge", files: ["a.txt"] });
  assert.equal(p.status, 409);
  assert.equal(p.body.error, "merge_partial");
  assert.match(p.body.message, /合并还没提交/);
  assert.equal(r.g("rev-parse", "HEAD").trim(), head0);
});

test("S.2 冲突检查也覆盖不带 files 的旧请求", async () => {
  const r = mkRepo("s2c");
  fs.writeFileSync(path.join(r.d, "a.txt"), "base\n");
  r.g("add", "a.txt"); r.g("commit", "-qm", "base");
  const main = r.g("rev-parse", "--abbrev-ref", "HEAD").trim();
  r.g("checkout", "-q", "-b", "side");
  fs.writeFileSync(path.join(r.d, "a.txt"), "side\n"); r.g("commit", "-qam", "side");
  r.g("checkout", "-q", main);
  fs.writeFileSync(path.join(r.d, "a.txt"), "main\n"); r.g("commit", "-qam", "main");
  try { r.g("merge", "side"); } catch { /* expected merge conflict */ }
  const bad = await post("/api/git/commit", { dir: r.d, message: "m" });
  assert.equal(bad.status, 409);
  assert.equal(bad.body.error, "conflict");
});

// ── 3. Migrated from a0610-main-gitsafe.test.mjs (1 test) ──

test("属主可疑的仓库：status 能开；仓库自带的过滤器照样被认出来、提交前要确认", async () => {
  const d = path.join(W, "gitsafe");
  fs.rmSync(d, { recursive: true, force: true });
  fs.mkdirSync(d, { recursive: true });
  const g = (...a) => execFileSync("git", ["-c", "user.email=t@t", "-c", "user.name=t", ...a], { cwd: d, env: GIT_ENV, encoding: "utf8" });
  g("init", "-q"); fs.writeFileSync(path.join(d, "f.txt"), "a\n"); g("add", "f.txt"); g("commit", "-qm", "i");
  g("config", "filter.px.clean", "cat");
  process.env.GIT_TEST_ASSUME_DIFFERENT_OWNER = "1";
  try {
    const st = await get("/api/git/status?dir=" + enc(d));
    assert.equal(st.status, 200, JSON.stringify(st.body));
    fs.writeFileSync(path.join(d, "f.txt"), "b\n");
    const c = await post("/api/git/commit", { dir: d, message: "m" });
    assert.equal(c.status, 409, JSON.stringify(c.body));
    assert.ok(c.body.risks.some((x) => x.startsWith("filter.px.clean")), "本地配置要读得到：" + JSON.stringify(c.body.risks));
  } finally {
    delete process.env.GIT_TEST_ASSUME_DIFFERENT_OWNER;
    fs.rmSync(d, { recursive: true, force: true });
  }
});

// ── 4. Migrated from fix-g-git.test.mjs (1 test) ──

test("G6：撤销未跟踪目录成功、目录消失；撤销未跟踪文件照旧成功", async () => {
  const d = path.join(W, "g6repo");
  fs.rmSync(d, { recursive: true, force: true });
  fs.mkdirSync(d, { recursive: true });
  const g = (...a) => execFileSync("git", ["-c", "user.email=t@t", "-c", "user.name=t", ...a], { cwd: d, env: GIT_ENV, encoding: "utf8" });
  g("init", "-q"); g("commit", "-q", "--allow-empty", "-m", "init");
  fs.mkdirSync(path.join(d, "newdir", "sub"), { recursive: true });
  fs.writeFileSync(path.join(d, "newdir", "sub", "f.txt"), "hello\n");
  fs.writeFileSync(path.join(d, "loose.txt"), "x\n");
  const r1 = await post("/api/git/discard", { dir: d, file: "newdir" });
  assert.equal(r1.status, 200, JSON.stringify(r1.body));
  assert.equal(fs.existsSync(path.join(d, "newdir")), false, "目录应被删掉");
  const r2 = await post("/api/git/discard", { dir: d, file: "loose.txt" });
  assert.equal(r2.status, 200, JSON.stringify(r2.body));
  assert.equal(fs.existsSync(path.join(d, "loose.txt")), false, "文件照旧删掉");
  fs.rmSync(d, { recursive: true, force: true });
});

// ── 5. Migrated from fix-g-gitsafe.test.mjs (3 tests) ──

const gc = () => path.join(CFG.home, ".gitconfig");
const BROKEN_GITSAFE = "[user]\n\tname = t\n# >>> cccodroid 托管：git 只信任登记过的项目目录（自动生成，别手改；见 gateway/gw/gitsafe.mjs）\n[safe]\n\tdirectory = /sdcard/evil-proj\n\tdirectory = /sdcard/evil-proj/*\n";
const readGc = () => fs.readFileSync(gc(), "utf8");

test("G7：缺 END 的残块，同步空表要清掉旧信任、用户配置保留", () => {
  fs.writeFileSync(gc(), BROKEN_GITSAFE);
  syncGitSafe([]);
  assert.equal(readGc().includes("/sdcard/evil-proj"), false, "旧信任应清掉：\n" + readGc());
  assert.ok(readGc().includes("[user]"), "用户自己的配置保留：\n" + readGc());
  assert.equal(readGc().includes("directory ="), false, "不应残留任何 directory 行");
});

test("G7：缺 END 的残块，同步新项目表只留新块、不新旧并存", () => {
  fs.writeFileSync(gc(), BROKEN_GITSAFE);
  syncGitSafe(["/tmp/g-ws2"]);
  assert.equal(readGc().includes("/sdcard/evil-proj"), false, "旧信任应清掉：\n" + readGc());
  assert.ok(readGc().includes("/tmp/g-ws2"), "新项目应写进去：\n" + readGc());
  assert.equal(readGc().indexOf("# >>> cccodroid"), readGc().lastIndexOf("# >>> cccodroid"), "只能有一个托管块：\n" + readGc());
});

test("G7 回归：完整块同步空表照旧清干净、同步新表照旧替换", () => {
  syncGitSafe(["/tmp/g-ws2"]);
  assert.ok(readGc().includes("/tmp/g-ws2"));
  syncGitSafe([]);
  assert.equal(readGc().includes("directory ="), false, "完整块同步空表应清干净：\n" + readGc());
});
