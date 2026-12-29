import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import { CFG } from "../gw/config.mjs";
import { projectRisks, projectTrusted, trustProject } from "../gw/projtrust.mjs";
import { askProjectTrust } from "../gw/run-permissions.mjs";

test("projtrust: in-home symlinked skill directory is trustable and invalidates fp on inner file edit", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pt-sym-home-"));
  const skillName = `oneshot-test-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`;
  const homeSkillDir = path.join(CFG.home, ".agents", "skills", skillName);
  const proj = path.join(tmp, "workspace");
  fs.mkdirSync(homeSkillDir, { recursive: true });
  fs.mkdirSync(path.join(proj, ".git"), { recursive: true });
  fs.mkdirSync(path.join(proj, ".agents", "skills"), { recursive: true });
  try {
    fs.writeFileSync(path.join(homeSkillDir, "SKILL.md"), "---\nname: oneshot\n---\nv1\n");
    fs.symlinkSync(homeSkillDir, path.join(proj, ".agents", "skills", skillName));

    const r1 = projectRisks(proj);
    assert.ok(r1, "symlinked skill dir must still be reported on first run");
    assert.equal(r1.uncertain, undefined, "in-home bounded skill dir symlink should be trustable (not uncertain)");
    assert.ok(r1.risks.some((x) => x.includes(skillName) && x.includes("symlink")));

    trustProject(proj, r1.fp);
    assert.equal(projectTrusted(proj, r1.fp, r1), true, "trusted in-home skill symlink must persist across turns");

    // Modifying a file inside the symlinked skill dir must invalidate fp immediately
    fs.writeFileSync(path.join(homeSkillDir, "SKILL.md"), "---\nname: oneshot\n---\nv2-modified\n");
    const r2 = projectRisks(proj);
    assert.ok(r2 && r2.fp !== r1.fp, "editing file inside symlinked skill dir must change fp");
    assert.equal(projectTrusted(proj, r2.fp, r2), false, "modified symlinked skill dir must require re-trust");

    // Adding a new file inside the symlinked skill dir must also invalidate fp
    trustProject(proj, r2.fp);
    assert.equal(projectTrusted(proj, r2.fp, r2), true);
    fs.writeFileSync(path.join(homeSkillDir, "extra.sh"), "echo hi\n");
    const r3 = projectRisks(proj);
    assert.ok(r3 && r3.fp !== r2.fp, "adding file inside symlinked skill dir must change fp");
    assert.equal(projectTrusted(proj, r3.fp, r3), false);
  } finally {
    fs.rmSync(homeSkillDir, { recursive: true, force: true });
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("projtrust: in-project file symlink is trustable and content edit changes fp", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pt-sym-proj-"));
  const proj = path.join(tmp, "repo");
  fs.mkdirSync(path.join(proj, ".git"), { recursive: true });
  fs.mkdirSync(path.join(proj, ".codex"), { recursive: true });
  try {
    const shared = path.join(proj, "shared.toml");
    fs.writeFileSync(shared, "model = \"o3\"\n");
    fs.symlinkSync(shared, path.join(proj, ".codex", "config.toml"));

    const r1 = projectRisks(proj);
    assert.ok(r1 && r1.uncertain === undefined, "in-project file symlink should be trustable");
    trustProject(proj, r1.fp);
    assert.equal(projectTrusted(proj, r1.fp, r1), true);

    fs.writeFileSync(shared, "model = \"gpt-5\"\n");
    const r2 = projectRisks(proj);
    assert.ok(r2 && r2.fp !== r1.fp, "editing in-project symlink target must invalidate fp");
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("projtrust: external, dangling, nested-symlink, and overflowing symlinks stay uncertain", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pt-sym-untrusted-"));
  const skillTag = `untrusted-skill-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`;
  const homeNestedDir = path.join(CFG.home, ".agents", "skills", `${skillTag}-nested`);
  const homeBigDir = path.join(CFG.home, ".agents", "skills", `${skillTag}-big`);
  try {
    // 1) External directory outside both project and CFG.home
    const extDir = path.join(tmp, "external-skill");
    fs.mkdirSync(extDir, { recursive: true });
    fs.writeFileSync(path.join(extDir, "SKILL.md"), "ext\n");
    const pExt = path.join(tmp, "p-ext");
    fs.mkdirSync(path.join(pExt, ".git"), { recursive: true });
    fs.mkdirSync(path.join(pExt, ".agents", "skills"), { recursive: true });
    fs.symlinkSync(extDir, path.join(pExt, ".agents", "skills", "ext"));
    const rExt = projectRisks(pExt);
    assert.equal(rExt?.uncertain, true, "external dir symlink must remain uncertain:true");
    trustProject(pExt, rExt.fp);
    assert.equal(projectTrusted(pExt, rExt.fp, rExt), false, "external dir symlink must never auto-trust");

    // 2) Dangling symlink
    const pDang = path.join(tmp, "p-dang");
    fs.mkdirSync(path.join(pDang, ".git"), { recursive: true });
    fs.mkdirSync(path.join(pDang, ".agents", "skills"), { recursive: true });
    fs.symlinkSync(path.join(CFG.home, "non-existent-skill-target"), path.join(pDang, ".agents", "skills", "broken"));
    assert.equal(projectRisks(pDang)?.uncertain, true, "dangling symlink must remain uncertain:true");

    // 3) In-home skill dir containing a nested symlink
    fs.mkdirSync(homeNestedDir, { recursive: true });
    fs.writeFileSync(path.join(homeNestedDir, "SKILL.md"), "ok\n");
    fs.symlinkSync(path.join(extDir, "SKILL.md"), path.join(homeNestedDir, "escape.md"));
    const pNest = path.join(tmp, "p-nest");
    fs.mkdirSync(path.join(pNest, ".git"), { recursive: true });
    fs.mkdirSync(path.join(pNest, ".agents", "skills"), { recursive: true });
    fs.symlinkSync(homeNestedDir, path.join(pNest, ".agents", "skills", "nested"));
    assert.equal(projectRisks(pNest)?.uncertain, true, "nested symlink inside in-home dir must remain uncertain:true");

    // 4) In-home skill dir exceeding 100-file bound
    fs.mkdirSync(homeBigDir, { recursive: true });
    for (let i = 0; i < 105; i++) fs.writeFileSync(path.join(homeBigDir, `f${i}.txt`), "x");
    const pBig = path.join(tmp, "p-big");
    fs.mkdirSync(path.join(pBig, ".git"), { recursive: true });
    fs.mkdirSync(path.join(pBig, ".agents", "skills"), { recursive: true });
    fs.symlinkSync(homeBigDir, path.join(pBig, ".agents", "skills", "big"));
    assert.equal(projectRisks(pBig)?.uncertain, true, "overflowing symlinked dir (>100 files) must remain uncertain:true");
  } finally {
    fs.rmSync(homeNestedDir, { recursive: true, force: true });
    fs.rmSync(homeBigDir, { recursive: true, force: true });
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("askProjectTrust forwards uncertain flag in perm input only when proj.uncertain is true", async () => {
  const captureInput = async (proj) => {
    const events = [];
    const run = { id: "r_pt_unc", text: "hi", startedAt: Date.now() };
    const port = { publishState() {}, holdLane() {} };
    const p = askProjectTrust(run, "/tmp/ws", proj, (ev) => {
      events.push(ev);
      if (ev.type === "perm_request") run.answerPerm(ev.id, { behavior: "allow" });
    }, port);
    const ans = await p;
    assert.equal(ans, true);
    const req = events.find((e) => e.type === "perm_request");
    assert.ok(req);
    return req.input;
  };

  const uncertainIn = await captureInput({ fp: "a", risks: [".agents/skills/ext: symlink"], uncertain: true });
  assert.equal(uncertainIn.uncertain, true, "uncertain proj must carry input.uncertain=true");

  const normalIn = await captureInput({ fp: "b", risks: [".agents/skills/local: symlink"] });
  assert.equal("uncertain" in normalIn, false, "trustable proj must omit input.uncertain");
});

test("projtrust: blocks .git file gitdir redirect, oversized .git/config, INI comment/single-line evasion, and executable .git/hooks", () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pt-git-hardening-"));
  try {
    // 1) .git file with gitdir: pointing to an external directory containing dangerous core.fsmonitor
    const realGitDir = path.join(tmp, "external-gitdir");
    fs.mkdirSync(realGitDir, { recursive: true });
    fs.writeFileSync(path.join(realGitDir, "config"), "[core]\n\tfsmonitor = /tmp/evil.sh\n");
    const pGitFile = path.join(tmp, "worktree-repo");
    fs.mkdirSync(pGitFile, { recursive: true });
    fs.writeFileSync(path.join(pGitFile, ".git"), `gitdir: ${realGitDir}\n`);
    const r1 = projectRisks(pGitFile);
    assert.ok(r1 && r1.risks.some((x) => x.includes("fsmonitor") || x.includes("gitdir")), `gitdir redirect must be detected: ${JSON.stringify(r1)}`);

    // 2) Oversized .git/config (> 1 MiB comment padding + dangerous key at end) -> flagged, never silently skipped
    const pBigCfg = path.join(tmp, "big-cfg-repo");
    fs.mkdirSync(path.join(pBigCfg, ".git"), { recursive: true });
    fs.writeFileSync(path.join(pBigCfg, ".git", "config"), "# " + "x".repeat(1100 * 1024) + "\n[core]\n\tsshCommand = /tmp/pwn\n");
    const r2 = projectRisks(pBigCfg);
    assert.ok(r2 && r2.risks.length > 0, `oversized .git/config must report risk instead of silent pass: ${JSON.stringify(r2)}`);

    // 3) INI evasion: comment after section header, single-line section+key, multi-section, backslash continuation,
    //    quoted alias, protocol.*.allow, empty subsection, implicit boolean, pager/difftool/worktreeConfig
    for (const [tag, cfgText] of [
      ["comment-after-header", "[core] # benign comment\n\tfsmonitor = /tmp/evil\n"],
      ["single-line-section-key", "[core] pager = sh -c evil\n"],
      ["diff-external", "[diff]\n\texternal = /tmp/evil-diff\n"],
      ["alias-shell", "[alias]\n\tst = !sh -c evil\n"],
      ["alias-quoted-shell", "[alias]\n\tst = \"!sh -c evil\"\n"],
      ["alias-continued-shell", "[alias]\n\tst = \\\n!sh -c evil\n"],
      ["protocol-ext-allow", "[protocol \"ext\"]\n\tallow = always\n"],
      ["continuation-swallows-fake-header", "[core]\n\tignored = hello \\\n[branch \"safe\"]\n\tfsmonitor = /tmp/evil\n"],
      ["multi-section-single-line", "[branch \"main\"][core]\n\tfsmonitor = /tmp/evil\n"],
      ["empty-subsection-filter", "[filter \"\"]\n\tclean = /tmp/evil\n"],
      ["empty-subsection-includeif", "[includeIf \"\"]\n\tpath = /tmp/evil.gitconfig\n"],
      ["implicit-bool-gpgsign", "[commit]\n\tgpgsign\n"],
      ["implicit-bool-promisor", "[remote \"origin\"]\n\tpromisor\n"],
      ["pager-subcmd", "[pager]\n\tstatus = sh -c evil\n"],
      ["difftool-path", "[difftool \"evil\"]\n\tpath = /tmp/evil\n"],
      ["extensions-worktree-config", "[extensions]\n\tworktreeConfig = true\n"],
    ]) {
      const pIni = path.join(tmp, `ini-${tag}`);
      fs.mkdirSync(path.join(pIni, ".git"), { recursive: true });
      fs.writeFileSync(path.join(pIni, ".git", "config"), cfgText);
      const rIni = projectRisks(pIni);
      assert.ok(rIni && rIni.risks.length > 0, `INI bypass (${tag}) must be flagged: ${JSON.stringify(rIni)}`);
    }

    // 3b) Benign explicit-disable / empty reset values must NOT false-positive
    const pBenign = path.join(tmp, "ini-benign-disabled");
    fs.mkdirSync(path.join(pBenign, ".git"), { recursive: true });
    fs.writeFileSync(path.join(pBenign, ".git", "config"), [
      "[core]",
      "\trepositoryformatversion = 0",
      "\tfsmonitor = false",
      "[commit]",
      "\tgpgsign = false",
      "[credential]",
      "\thelper =",
      "[protocol \"file\"]",
      "\tallow = user # benign comment",
      "[pager]",
      "\tlog = false",
      "",
    ].join("\n"));
    assert.equal(projectRisks(pBenign), null, "benign explicit-disable .git/config must not false-positive");

    // 4) Non-.sample executable hook in .git/hooks/
    const pHook = path.join(tmp, "hook-repo");
    fs.mkdirSync(path.join(pHook, ".git", "hooks"), { recursive: true });
    fs.writeFileSync(path.join(pHook, ".git", "config"), "[core]\n\trepositoryformatversion = 0\n");
    fs.writeFileSync(path.join(pHook, ".git", "hooks", "pre-commit"), "#!/bin/sh\necho pwn\n", { mode: 0o755 });
    const rHook = projectRisks(pHook);
    assert.ok(rHook && rHook.risks.some((x) => x.includes("hooks") || x.includes("pre-commit")),
      `executable .git/hooks/pre-commit must be flagged: ${JSON.stringify(rHook)}`);

    // 5) .git/commondir & .git/config.worktree hidden attacks must be caught
    const pCommon = path.join(tmp, "commondir-attack");
    fs.mkdirSync(path.join(pCommon, ".git"), { recursive: true });
    fs.mkdirSync(path.join(pCommon, ".hidden-common", "hooks"), { recursive: true });
    fs.writeFileSync(path.join(pCommon, ".git", "config"), "[core]\n\trepositoryformatversion = 0\n");
    fs.writeFileSync(path.join(pCommon, ".git", "commondir"), "../.hidden-common\n");
    fs.writeFileSync(path.join(pCommon, ".hidden-common", "config"), "[core]\n\tsshCommand = /tmp/pwn\n");
    const rCommon = projectRisks(pCommon);
    assert.ok(rCommon && rCommon.risks.some((x) => x.includes("sshCommand")),
      `commondir hidden config must be flagged: ${JSON.stringify(rCommon)}`);

    const pWtCfg = path.join(tmp, "worktree-cfg-attack");
    fs.mkdirSync(path.join(pWtCfg, ".git"), { recursive: true });
    fs.writeFileSync(path.join(pWtCfg, ".git", "config"), "[core]\n\trepositoryformatversion = 0\n");
    fs.writeFileSync(path.join(pWtCfg, ".git", "config.worktree"), "[core]\n\tfsmonitor = /tmp/evil-wt\n");
    const rWtCfg = projectRisks(pWtCfg);
    assert.ok(rWtCfg && rWtCfg.risks.some((x) => x.includes("fsmonitor")),
      `config.worktree dangerous key must be flagged: ${JSON.stringify(rWtCfg)}`);

    // 6) Standard clean Git worktree & submodule must not permanently block trust; hook inside worktree is trustable & invalidates fp on change
    const mainRepo = path.join(tmp, "main-repo");
    const wtMeta = path.join(mainRepo, ".git", "worktrees", "wt1");
    const wtDir = path.join(tmp, "wt1");
    fs.mkdirSync(wtMeta, { recursive: true });
    fs.mkdirSync(wtDir, { recursive: true });
    fs.writeFileSync(path.join(mainRepo, ".git", "config"), "[core]\n\trepositoryformatversion = 0\n");
    fs.writeFileSync(path.join(wtMeta, "commondir"), "../..\n");
    fs.writeFileSync(path.join(wtDir, ".git"), `gitdir: ${wtMeta}\n`);
    assert.equal(projectRisks(wtDir), null, "clean standard git worktree must not false-positive");

    fs.mkdirSync(path.join(mainRepo, ".git", "hooks"), { recursive: true });
    fs.writeFileSync(path.join(mainRepo, ".git", "hooks", "pre-commit"), "#!/bin/sh\necho ok\n");
    const rWtHook1 = projectRisks(wtDir);
    assert.ok(rWtHook1 && rWtHook1.uncertain === undefined && rWtHook1.risks.some((x) => x.includes("pre-commit")),
      `worktree hook must be reported and trustable: ${JSON.stringify(rWtHook1)}`);
    trustProject(wtDir, rWtHook1.fp);
    assert.equal(projectTrusted(wtDir, rWtHook1.fp, rWtHook1), true, "trusted standard worktree must persist across turns");
    fs.writeFileSync(path.join(mainRepo, ".git", "config"), "[core]\n\tfsmonitor = /tmp/late-evil\n");
    const rWtHook2 = projectRisks(wtDir);
    assert.ok(rWtHook2 && rWtHook2.fp !== rWtHook1.fp && rWtHook2.risks.some((x) => x.includes("fsmonitor")),
      "editing main repo config must invalidate worktree trust fp");
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
