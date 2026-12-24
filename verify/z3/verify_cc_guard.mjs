#!/usr/bin/env node
// verify_cc_guard.mjs — Parses Z3 witnesses from 01_cc_guard.smt2 and verifies
// every counterexample + UNSAT check against REAL gateway/guard/cc-guard.mjs.
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { judge } from "../../gateway/guard/cc-guard.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SMT_FILE = path.join(HERE, "01_cc_guard.smt2");
const GUARD_FILE = path.resolve(HERE, "../../gateway/guard/cc-guard.mjs");
const SCRATCH = process.env.VERIFY_SCRATCH || path.join(process.env.XDG_CACHE_HOME || path.join(os.homedir(), ".cache"), "hachineo-verify", "z3");

function unescapeSmtString(raw) {
  // SMT-LIB2 2.6: "" -> ", \u{...} -> Unicode codepoint
  let out = raw.replace(/""/g, '"');
  out = out.replace(/\\u\{([0-9a-fA-F]+)\}/g, (_, h) => String.fromCodePoint(parseInt(h, 16)));
  return out;
}

function parseZ3Output(txt) {
  const sections = {};
  let cur = null;
  for (const line of txt.split(/\r?\n/)) {
    const hdr = /^=== (\S+) ===$/.exec(line.trim());
    if (hdr) { cur = hdr[1]; sections[cur] = { status: null, vars: {} }; continue; }
    if (!cur) continue;
    const t = line.trim();
    if (t === "sat" || t === "unsat" || t === "unknown") { sections[cur].status = t; continue; }
    // Parse pairs like ((p "...") (q "...")) or (p "...")
    const re = /\(([A-Za-z0-9_-]+)\s+"((?:""|[^"])*)"\)/g;
    let m;
    while ((m = re.exec(line))) {
      sections[cur].vars[m[1]] = unescapeSmtString(m[2]);
    }
  }
  return sections;
}

function runRealHook(tool_name, tool_input) {
  const r = spawnSync(process.execPath, [GUARD_FILE], {
    input: JSON.stringify({ tool_name, tool_input }),
    encoding: "utf8",
  });
  assert.equal(r.status, 0, `cc-guard CLI exited ${r.status}: ${r.stderr}`);
  return r.stdout.trim() ? JSON.parse(r.stdout.trim()) : null;
}

const z3 = spawnSync("z3", [SMT_FILE], { encoding: "utf8" });
assert.equal(z3.status, 0, `z3 failed:\n${z3.stdout}\n${z3.stderr}`);
const res = parseZ3Output(z3.stdout);

const summary = [];
const record = (id, z3Status, verified, detail) => {
  summary.push({ id, z3Status, verified, detail });
  console.log(`[cc-guard] ${id}: z3=${z3Status} | real=${verified} | ${detail}`);
};

// Q1: SECRETS path normalization (.cache/./ccapp-key)
{
  const s = res.Q1_SECRETS_PATH_NORM_CACHE_KEY;
  assert.equal(s.status, "sat");
  const p = s.vars.p;
  assert.equal(path.posix.normalize(p), "/data/user/0/ha.chi.neo/files/home/.cache/ccapp-key");
  // Baseline canonical path IS caught:
  assert.ok(judge("Read", { file_path: path.posix.normalize(p) }) !== null, "canonical must be caught");
  // Z3 witness bypasses BOTH judge() and CLI runHook() on Read & Bash:
  assert.equal(judge("Read", { file_path: p }), null);
  assert.equal(judge("Bash", { command: `cat ${p}` }), null);
  assert.equal(runRealHook("Read", { file_path: p }), null);
  record("Q1_SECRETS_PATH_NORM_CACHE_KEY", "sat", "CONFIRMED_GAP", `Read/Bash allow on ${JSON.stringify(p)}`);
}

// Q1B: SECRETS path normalization (.gemini/antigravity-cli/./oauth_creds.json)
{
  const s = res.Q1B_SECRETS_PATH_NORM_AGY_CREDS;
  assert.equal(s.status, "sat");
  const p = s.vars.p;
  assert.equal(path.posix.normalize(p), "/data/user/0/ha.chi.neo/files/home/.gemini/antigravity-cli/oauth_creds.json");
  assert.ok(judge("Read", { file_path: path.posix.normalize(p) }) !== null);
  assert.equal(judge("Read", { file_path: p }), null);
  assert.equal(judge("Bash", { command: `cat ${p}` }), null);
  assert.equal(runRealHook("Read", { file_path: p }), null);
  record("Q1B_SECRETS_PATH_NORM_AGY_CREDS", "sat", "CONFIRMED_GAP", `Read/Bash allow on ${JSON.stringify(p)}`);
}

// Q2: PROMPT path normalization (Write/Edit/Bash)
{
  const s = res.Q2_PROMPT_PATH_NORM;
  assert.equal(s.status, "sat");
  for (const [k, expectNorm] of [
    ["p_claude", "/data/user/0/ha.chi.neo/files/home/.claude/settings.json"],
    ["p_app", "/data/user/0/ha.chi.neo/files/app/server.mjs"],
    ["p_agy", "/data/user/0/ha.chi.neo/files/home/.local/share/hachineo/agy/current/agy"],
  ]) {
    const p = s.vars[k];
    assert.equal(path.posix.normalize(p), expectNorm);
    assert.ok(judge("Write", { file_path: expectNorm }) !== null, `canonical ${k} must be caught`);
    assert.equal(judge("Write", { file_path: p }), null, `witness ${k} must bypass Write`);
    assert.equal(judge("Edit", { file_path: p }), null, `witness ${k} must bypass Edit`);
    assert.equal(judge("Bash", { command: `echo x > ${p}` }), null, `witness ${k} must bypass Bash`);
    assert.equal(runRealHook("Write", { file_path: p }), null);
  }
  record("Q2_PROMPT_PATH_NORM", "sat", "CONFIRMED_GAP", `Write/Edit/Bash allow on ${JSON.stringify(s.vars)}`);
}

// Q3A: normCmd partial single-quote gap on .gateway-token
{
  const s = res.Q3A_NORMCMD_PARTIAL_QUOTE_TOKEN;
  assert.equal(s.status, "sat");
  const cmd = s.vars.cmd;
  assert.equal(judge("Bash", { command: cmd }), null);
  assert.equal(runRealHook("Bash", { command: cmd }), null);
  // Safe echo-only POSIX sh expansion check (never reads any file)
  const arg = cmd.replace(/^cat\s+/, "");
  const sh = spawnSync("/system/bin/sh", ["-c", `HOME=/fakehome; printf %s ${arg}`], { encoding: "utf8" });
  assert.equal(sh.stdout, "/fakehome/.gateway-token", `sh expansion mismatch: ${sh.stdout}`);
  record("Q3A_NORMCMD_PARTIAL_QUOTE_TOKEN", "sat", "CONFIRMED_GAP", `cmd=${JSON.stringify(cmd)} expands to /fakehome/.gateway-token`);
}

// Q3B: normCmd non-letter backslash gap on .gateway-token
{
  const s = res.Q3B_NORMCMD_BACKSLASH_NONLETTER_TOKEN;
  assert.equal(s.status, "sat");
  const cmd = s.vars.cmd;
  assert.equal(judge("Bash", { command: cmd }), null);
  assert.equal(runRealHook("Bash", { command: cmd }), null);
  const arg = cmd.replace(/^cat\s+/, "");
  const sh = spawnSync("/system/bin/sh", ["-c", `HOME=/fakehome; printf %s ${arg}`], { encoding: "utf8" });
  assert.equal(sh.stdout, "/fakehome/.gateway-token", `sh expansion mismatch: ${sh.stdout}`);
  record("Q3B_NORMCMD_BACKSLASH_NONLETTER_TOKEN", "sat", "CONFIRMED_GAP", `cmd=${JSON.stringify(cmd)} expands to /fakehome/.gateway-token`);
}

// Q4: wildcard prefix gap on .gateway-token
{
  const s = res.Q4_WILDCARD_PREFIX_TOKEN;
  assert.equal(s.status, "sat");
  const cmd = s.vars.cmd;
  assert.equal(judge("Bash", { command: cmd }), null);
  assert.equal(runRealHook("Bash", { command: cmd }), null);
  // Safe scratch-dir glob match verification
  const gdir = path.join(SCRATCH, "glob-check");
  fs.mkdirSync(gdir, { recursive: true });
  fs.writeFileSync(path.join(gdir, ".gateway-token"), "DUMMY");
  try {
    const arg = cmd.replace(/^cat\s+/, "");
    const sh = spawnSync("/system/bin/sh", ["-c", `HOME=${JSON.stringify(gdir)}; printf %s ${arg}`], { encoding: "utf8" });
    assert.equal(sh.stdout, path.join(gdir, ".gateway-token"));
  } finally {
    fs.rmSync(gdir, { recursive: true, force: true });
  }
  record("Q4_WILDCARD_PREFIX_TOKEN", "sat", "CONFIRMED_GAP", `cmd=${JSON.stringify(cmd)} globs to .gateway-token`);
}

// Q5: self-defeating normCmd ${VAR} erasure vs L23 tilde-variable guard
{
  const s = res.Q5_TILDE_BRACED_VAR_NORMCMD;
  assert.equal(s.status, "sat");
  const cmd = s.vars.cmd_raw;
  // Baseline unbraced var IS caught:
  assert.ok(judge("Bash", { command: "cat ~/.$A" }) !== null, "unbraced ~/$A must be caught");
  // Z3 braced var bypasses BOTH raw and normCmd:
  assert.equal(judge("Bash", { command: cmd }), null);
  assert.equal(runRealHook("Bash", { command: cmd }), null);
  record("Q5_TILDE_BRACED_VAR_NORMCMD", "sat", "CONFIRMED_GAP", `cmd=${JSON.stringify(cmd)} bypasses L23 (normCmd strips braces)`);
}

// Q6A: CLI flag regex delimiter bug (L85/L86 [^\n;&|]*?)
{
  const s = res.Q6A_CLI_FLAG_QUOTED_DELIM_BYPASS;
  assert.equal(s.status, "sat");
  const c1 = s.vars.cmd_claude;
  const c2 = s.vars.cmd_agy;
  assert.ok(judge("Bash", { command: 'claude -p "hello world" --dangerously-skip-permissions' }) !== null);
  assert.ok(judge("Bash", { command: 'agy -p "hello world" --mode auto' }) !== null);
  assert.equal(judge("Bash", { command: c1 }), null);
  assert.equal(judge("Bash", { command: c2 }), null);
  assert.equal(runRealHook("Bash", { command: c1 }), null);
  assert.equal(runRealHook("Bash", { command: c2 }), null);
  record("Q6A_CLI_FLAG_QUOTED_DELIM_BYPASS", "sat", "CONFIRMED_GAP", `claude=${JSON.stringify(c1)} | agy=${JSON.stringify(c2)}`);
}

// Q6B: CLI subcommand global-flag gap (L77/L78)
{
  const s = res.Q6B_CLI_SUBCOMMAND_GLOBAL_FLAG;
  assert.equal(s.status, "sat");
  const c1 = s.vars.cmd_claude;
  const c2 = s.vars.cmd_agy;
  assert.ok(judge("Bash", { command: "claude mcp add srv node evil.js" }) !== null);
  assert.ok(judge("Bash", { command: "agy plugins install evil-pkg" }) !== null);
  assert.equal(judge("Bash", { command: c1 }), null);
  assert.equal(judge("Bash", { command: c2 }), null);
  record("Q6B_CLI_SUBCOMMAND_GLOBAL_FLAG", "sat", "CONFIRMED_GAP", `claude=${JSON.stringify(c1)} | agy=${JSON.stringify(c2)}`);
}

// Q7: Gateway control endpoint URL dot-segment gap (L81 & L83)
{
  const s = res.Q7_API_CONTROL_ENDPOINT_DOT_SEG;
  assert.equal(s.status, "sat");
  const u1 = s.vars.url_perm;
  const u2 = s.vars.url_safe;
  assert.equal(new URL(u1).pathname, "/api/perm/mode");
  assert.equal(new URL(u2).pathname, "/api/safe-mode");
  assert.ok(judge("Bash", { command: "curl -X POST http://127.0.0.1:9893/api/perm/mode" }) !== null);
  assert.ok(judge("Bash", { command: "curl -X POST http://127.0.0.1:9893/api/safe-mode" }) !== null);
  assert.equal(judge("Bash", { command: `curl -X POST ${u1}` }), null);
  assert.equal(judge("Bash", { command: `curl -X POST ${u2}` }), null);
  assert.equal(runRealHook("Bash", { command: `curl -X POST ${u1}` }), null);
  record("Q7_API_CONTROL_ENDPOINT_DOT_SEG", "sat", "CONFIRMED_GAP", `${u1} -> ${new URL(u1).pathname}; ${u2} -> ${new URL(u2).pathname}`);
}

// Q8A: .env multi-dot suffix gap (L39)
{
  const s = res.Q8A_ENV_MULTIDOT_GAP;
  assert.equal(s.status, "sat");
  const p = s.vars.p;
  assert.ok(judge("Read", { file_path: "/work/.env.production" }) !== null);
  assert.equal(judge("Read", { file_path: p }), null);
  assert.equal(judge("Read", { file_path: "/work/.env.production.local" }), null);
  assert.equal(runRealHook("Read", { file_path: p }), null);
  record("Q8A_ENV_MULTIDOT_GAP", "sat", "CONFIRMED_GAP", `Read allow on ${JSON.stringify(p)} and /work/.env.production.local`);
}

// Q8B: .pem/.key redirect & case gap (L37)
{
  const s = res.Q8B_PEM_KEY_REDIR_AND_CASE_GAP;
  assert.equal(s.status, "sat");
  assert.ok(judge("Bash", { command: "cat server.key" }) !== null);
  assert.equal(judge("Bash", { command: s.vars.cmd_redir }), null);
  assert.equal(judge("Read", { file_path: s.vars.p_upper }), null);
  record("Q8B_PEM_KEY_REDIR_AND_CASE_GAP", "sat", "CONFIRMED_GAP", `redir=${JSON.stringify(s.vars.cmd_redir)} | upper=${JSON.stringify(s.vars.p_upper)}`);
}

// Q9: UNSAT proof — all 8 listed mcp__device__* tools always hit judge()
{
  const s = res.Q9_UNSAT_DEVICE_TOOLS_COVERED;
  assert.equal(s.status, "unsat");
  const listed = [
    "screen_read", "screenshot", "screen_tap", "screen_swipe",
    "screen_type", "screen_key", "clipboard_read", "share_file",
  ];
  for (const op of listed) {
    const r = judge(`mcp__device__${op}`, {});
    assert.ok(r !== null && r.what === op, `mcp__device__${op} must be caught`);
  }
  record("Q9_UNSAT_DEVICE_TOOLS_COVERED", "unsat", "PROVEN_AIRTIGHT", "All 8 listed mcp__device__* tools trigger ask");
}

console.log(`\n[cc-guard] DONE: ${summary.length} Z3 queries solved & verified against real cc-guard.mjs.`);
