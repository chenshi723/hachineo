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
