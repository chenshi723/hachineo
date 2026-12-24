#!/usr/bin/env node
/**
 * Defensive randomized & adversarial latency/robustness fuzzer for Node.js parsers:
 *   1. gateway/gw/sched.mjs (parseCron, nextAt)
 *   2. gateway/gw/inlineimg.mjs + inlinemedia.mjs + transcript.mjs (imageRefs, extractAtPaths, mediaRefs, sniffMedia, transcriptItems)
 *   3. gateway/guard/cc-guard.mjs (judge, runHook + 10KB-50KB ReDoS/latency matrix)
 *
 * Must be invoked with CCAPP_TEST=1 and an isolated CCAPP_HOME in scratch.
 */
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { performance } from "node:perf_hooks";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, "../..");

if (process.env.CCAPP_TEST !== "1" || !process.env.CCAPP_HOME) {
  console.error("ERROR: run with CCAPP_TEST=1 and isolated CCAPP_HOME=<scratch dir>");
  process.exit(2);
}

// Ensure isolated workspace exists before importing gateway modules
fs.mkdirSync(path.join(process.env.CCAPP_HOME, "workspace"), { recursive: true });
if (!process.env.CCAPP_WORKSPACE) {
  process.env.CCAPP_WORKSPACE = path.join(process.env.CCAPP_HOME, "workspace");
}

const { parseCron, nextAt } = await import(path.join(REPO, "gateway/gw/sched.mjs"));
const { imageRefs } = await import(path.join(REPO, "gateway/gw/inlineimg.mjs"));
const { extractAtPaths, mediaRefs, sniffMedia } = await import(path.join(REPO, "gateway/gw/inlinemedia.mjs"));
const { transcriptItems } = await import(path.join(REPO, "gateway/gw/transcript.mjs"));
const { judge } = await import(path.join(REPO, "gateway/guard/cc-guard.mjs"));

// Deterministic xorshift64* PRNG
let rngState = 0x5eed20261211n;
function nextU32() {
  let x = rngState;
  x ^= x >> 12n;
  x ^= (x << 25n) & 0xffffffffffffffffn;
  x ^= x >> 27n;
  rngState = x;
  return Number(((x * 2685821657736338717n) >> 32n) & 0xffffffffn);
}
function randInt(n) { return nextU32() % n; }
function pick(arr) { return arr[randInt(arr.length)]; }

const findings = [];
let unexpectedErrors = 0;

function addFinding(msg) {
  findings.push(msg);
}

function summarizeLat(name, arr, meta = "") {
  arr.sort((a, b) => a - b);
  const p50 = arr[Math.floor(arr.length * 0.5)] ?? 0;
  const p99 = arr[Math.floor((arr.length - 1) * 0.99)] ?? 0;
  const max = arr[arr.length - 1] ?? 0;
  const sum = arr.reduce((a, b) => a + b, 0);
  console.log(
    `TARGET ${name.padEnd(22)} iters=${arr.length} ${meta} total=${sum.toFixed(1)}ms p50=${p50.toFixed(4)}ms p99=${p99.toFixed(4)}ms max=${max.toFixed(3)}ms`
  );
}

// ── 1. gateway/gw/sched.mjs (parseCron & nextAt) ──────────────────────
function testSched() {
  console.log("=== [1] Fuzzing gateway/gw/sched.mjs ===");

  // 1a. Targeted validation probes on parseCron
  const cronProbes = [
    ["*/2/garbage * * * *", "extra slash suffix silently ignored"],
    ["1-5/2/0 * * * *", "extra /0 slash suffix silently ignored"],
    ["0-99 * * * *", "out-of-range upper bound silently clamped (min=0..99)"],
    ["0-5 0 0-5 * *", "out-of-range lower bound silently clamped (dom=0)"],
    ["999,1 * * * *", "out-of-range comma element silently dropped"],
    ["0 0 1 13,1 *", "invalid month 13 silently dropped when valid month present"],
    ["*/999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999 * * * *", "step overflows JS Number to Infinity"],
    ["*-5 * * * *", "wildcard range"],
    ["*/0 * * * *", "zero step"],
    ["5-3 * * * *", "reversed range"],
  ];
  for (const [expr, desc] of cronProbes) {
    try {
      const res = parseCron(expr);
      console.log(`  PROBE parseCron(${JSON.stringify(expr.slice(0, 40))}) -> ACCEPTED (${desc}) min=${[...res.min].slice(0, 5)} dom=${[...res.dom].slice(0, 5)} mon=${[...res.mon].slice(0, 5)}`);
      if (!desc.includes("wildcard") && !desc.includes("zero") && !desc.includes("reversed")) {
        addFinding(`sched.mjs:parseCron accepts malformed cron ${JSON.stringify(expr.slice(0, 48))} (${desc})`);
      }
    } catch (e) {
      // rejected as expected
    }
  }

  // 1b. Targeted nextAt crash & edge probes
  const nextAtCrashProbes = [
    ["null task", null, Date.now()],
    ["weekly non-array days=123", { freq: { kind: "weekly", days: 123, time: "09:00" } }, Date.now()],
    ["weekly object days={}", { freq: { kind: "weekly", days: {}, time: "09:00" } }, Date.now()],
    ["weekly string days='1'", { freq: { kind: "weekly", days: "1", time: "09:00" } }, Date.now()],
    ["cron from=NaN", { freq: { kind: "cron", cron: "* * * * *" } }, NaN],
    ["cron from=Infinity", { freq: { kind: "cron", cron: "* * * * *" } }, Infinity],
    ["cron from=maxDate", { freq: { kind: "cron", cron: "0 0 29 2 *" } }, 8.64e15 - 1000],
    ["cron impossible Feb 31", { freq: { kind: "cron", cron: "0 0 31 2 *" } }, Date.UTC(2026, 0, 1)],
    ["every hours=Infinity", { freq: { kind: "every", hours: Infinity, from: "00:00", to: "23:59" } }, Date.now()],
    ["every hours=NaN", { freq: { kind: "every", hours: NaN } }, Date.now()],
    ["every hours=0.0001", { freq: { kind: "every", hours: 0.0001 } }, Date.now()],
    ["once date=0000-01-01", { freq: { kind: "once", date: "0000-01-01", time: "09:00" } }, Date.now()],
    ["monthly day=-5", { freq: { kind: "monthly", day: -5, time: "09:00" } }, Date.now()],
    ["monthly day=NaN", { freq: { kind: "monthly", day: NaN, time: "09:00" } }, Date.now()],
  ];
  for (const [label, task, from] of nextAtCrashProbes) {
    const t0 = performance.now();
    try {
      const r = nextAt(task, from);
      const dt = performance.now() - t0;
      console.log(`  PROBE nextAt(${label}) -> ${r} (${dt.toFixed(3)}ms)`);
      if (label === "monthly day=-5" && r === null) {
        addFinding(`sched.mjs:nextAt monthly with negative fq.day=-5 loops 400 days and returns null (Math.min(-5, last) = -5 never matches getDate())`);
      }
      if (label === "weekly string days='1'" && r !== null) {
        addFinding(`sched.mjs:nextAt weekly with string fq.days="1" coerces wd via String.prototype.includes instead of checking Array.isArray`);
      }
    } catch (e) {
      console.log(`  PROBE nextAt(${label}) -> THREW ${e.name}: ${e.message}`);
      if (label !== "null task") {
        addFinding(`sched.mjs:nextAt throws uncaught ${e.name} on ${label}: ${e.message}`);
      }
    }
  }

  // 1c. High-volume randomized parseCron (50,000 iters)
  const tokens = ["*", "0", "1", "5", "7", "12", "23", "29", "31", "59", "60", "99", "-1", "a", "", "*/1", "*/0", "*/5", "1-5", "5-1", "1-5/2", "1/2/3", "0-99", "1,2,3", "7-7", "*-5"];
  const cronLats = [];
  let cronOk = 0, cronErr = 0;
  for (let i = 0; i < 50_000; i++) {
    let expr;
    if (i % 5 === 0) {
      // pure random ASCII/Unicode string
      const len = randInt(48);
      const chars = "0123456789*/,- \t\n\rabcxyz０١";
      expr = "";
      for (let j = 0; j < len; j++) expr += chars[randInt(chars.length)];
    } else {
      const nf = randInt(7);
      const parts = [];
      for (let j = 0; j < nf; j++) {
        const sub = 1 + randInt(3);
        const subs = [];
        for (let k = 0; k < sub; k++) subs.push(pick(tokens));
        parts.push(subs.join(","));
      }
      expr = parts.join(pick([" ", "  ", "\t", " \t "]));
    }
    const t0 = performance.now();
    try {
      parseCron(expr);
      cronOk++;
    } catch (e) {
      if (e instanceof Error && e.name === "Error") cronErr++;
      else {
        unexpectedErrors++;
        addFinding(`sched.mjs:parseCron unexpected ${e.name}: ${e.message} on ${JSON.stringify(expr)}`);
      }
    }
    cronLats.push(performance.now() - t0);
  }
  summarizeLat("sched.parseCron", cronLats, `ok=${cronOk} err=${cronErr}`);

  // 1d. High-volume randomized nextAt (25,000 iters)
  const kinds = ["once", "cron", "every", "weekly", "monthly", "daily", "", "unknown"];
  const froms = [
    Date.UTC(2026, 0, 1), Date.UTC(2024, 1, 28, 23, 59), Date.UTC(2096, 1, 29, 12, 0),
    Date.UTC(2026, 2, 8, 1, 30), Date.UTC(2026, 10, 1, 1, 30), 0, -86400e3,
    NaN, Infinity, -Infinity, 8.64e15 - 60000
  ];
  const nextLats = [];
  let nextValid = 0, nextNull = 0, nextThrows = 0;
  for (let i = 0; i < 25_000; i++) {
    const kind = pick(kinds);
    const freq = { kind };
    if (kind === "once") {
      freq.date = pick(["2026-12-31", "2026-02-29", "2026-02-31", "2028-02-29", "9999-99-99", "", "bad", null]);
      freq.time = pick(["00:00", "23:59", "99:99", "9:05", "", null]);
    } else if (kind === "cron") {
      freq.cron = `${pick(tokens)} ${pick(tokens)} ${pick(tokens)} ${pick(tokens)} ${pick(tokens)}`;
    } else if (kind === "every") {
      freq.from = pick(["00:00", "08:30", "23:00", "bad", null]);
      freq.to = pick(["23:59", "07:00", "18:00", "99:99", null]);
      freq.hours = pick([1, 2, 0, -3, 0.5, 100, NaN, Infinity, "3", null]);
    } else if (kind === "weekly") {
      freq.days = pick([[1], [1, 3, 5], [7], [], [0, 8], null, undefined]);
      freq.time = pick(["09:00", "23:59", "bad"]);
    } else if (kind === "monthly") {
      freq.day = pick([1, 15, 29, 31, "last", 0, -1, 99, "bad", null]);
      freq.time = pick(["09:00", "00:00", "bad"]);
    } else {
      freq.time = pick(["09:00", "00:00", "bad"]);
    }
    const from = pick(froms);
    const t0 = performance.now();
    try {
      const r = nextAt({ freq }, from);
      if (r === null) nextNull++;
      else {
        nextValid++;
        if (Number.isFinite(from) && !(r > from)) {
          addFinding(`sched.mjs:nextAt returned non-future timestamp r=${r} <= from=${from} for ${JSON.stringify(freq)}`);
        }
      }
    } catch (e) {
      nextThrows++;
      unexpectedErrors++;
      if (nextThrows <= 5) addFinding(`sched.mjs:nextAt threw ${e.name}: ${e.message} for ${JSON.stringify(freq)} from=${from}`);
    }
    nextLats.push(performance.now() - t0);
  }
  summarizeLat("sched.nextAt", nextLats, `valid=${nextValid} null=${nextNull} throws=${nextThrows}`);

  // 1e. Large cron comma-list latency probe
  const hugeCron = Array.from({ length: 5000 }, (_, i) => String(i % 60)).join(",") + " * * * *";
  const tc0 = performance.now();
  parseCron(hugeCron);
  console.log(`  LATENCY parseCron(5000-comma spec, ${hugeCron.length}B): ${(performance.now() - tc0).toFixed(3)}ms`);

  // 1f. Verify real-world startup reachability: corrupted ccapp-sched.json with non-array weekly.days crashes module import!
  const crashHome = path.join(process.env.CCAPP_HOME, "sched_startup_repro");
  fs.mkdirSync(path.join(crashHome, "workspace"), { recursive: true });
  fs.writeFileSync(path.join(crashHome, "ccapp-sched.json"), JSON.stringify({
    tasks: [{ id: "t1", name: "corrupt", on: true, nextAt: Date.now() + 86400_000, freq: { kind: "weekly", days: 123, time: "09:00" } }],
  }));
  const reproRes = spawnSync(
    process.execPath,
    ["--input-type=module", "-e", `await import(${JSON.stringify(path.join(REPO, "gateway/gw/sched.mjs"))});`],
    {
      env: { ...process.env, CCAPP_TEST: "1", CCAPP_HOME: crashHome, CCAPP_WORKSPACE: path.join(crashHome, "workspace") },
      timeout: 5000,
    }
  );
  if (reproRes.status !== 0) {
    const errLine = (reproRes.stderr || Buffer.alloc(0)).toString("utf8").split("\n").find((l) => /TypeError|Error/.test(l)) || `rc=${reproRes.status}`;
    console.log(`  PROBE sched.mjs startup with corrupt ccapp-sched.json (weekly.days=123) -> CRASHED rc=${reproRes.status}: ${errLine.trim()}`);
    addFinding(`sched.mjs:60+298+318 startup crash loop: schedShape accepts non-array freq.days from ccapp-sched.json and module init throws uncaught ${errLine.trim()}`);
  }
}

// ── 2. gateway/gw/inlineimg.mjs + inlinemedia.mjs + transcript.mjs ────
function testInlineImgAndTranscript() {
  console.log("=== [2] Fuzzing inlineimg.mjs / inlinemedia.mjs / transcript.mjs ===");

  // Create a few safe dummy image/media files inside isolated workspace
  const ws = process.env.CCAPP_WORKSPACE;
  const imgA = path.join(ws, "a.png");
  const imgSpace = path.join(ws, "with space.png");
  const dotFile = path.join(ws, "trail.png.");
  fs.writeFileSync(imgA, Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0]));
  fs.writeFileSync(imgSpace, Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0]));
  fs.writeFileSync(dotFile, Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0]));

  // 2a. Randomized extractAtPaths / imageRefs / mediaRefs (25,000 iters)
  const frags = [
    `@${imgA}`, `@"${imgSpace}"`, `@${dotFile}`, `@${imgA}.`, `@${imgA}.bak`,
    "@/nonexistent/foo.png", "@/etc/passwd", "@/proc/self/environ", "@/a/b/../../c.jpg",
    "@\"/unterminated/path.png", "@\"/esc\\\"quote\\\\n\\t\\r\\x.png\"", "@\"/line\nbreak.png\"",
    "@/nul\x00byte.png", "@/dots....png...", "@/a.pdf", "@/b.mp3", "@@", "@", " ", "\n", "，", "。"
  ];
  const imgLats = [];
  let imgThrows = 0;
  for (let i = 0; i < 25_000; i++) {
    let msg;
    if (i % 10 === 0) {
      msg = pick([null, undefined, 0, 42, {}, [], ""]);
    } else {
      const k = 1 + randInt(10);
      const parts = [];
      for (let j = 0; j < k; j++) parts.push(pick(frags));
      msg = parts.join(pick([" ", "", "\n", "，"]));
    }
    const t0 = performance.now();
    try {
      extractAtPaths(msg);
      imageRefs(msg);
      mediaRefs(msg);
    } catch (e) {
      imgThrows++;
      unexpectedErrors++;
      if (imgThrows <= 5) addFinding(`inlineimg/inlinemedia threw ${e.name}: ${e.message} on ${JSON.stringify(msg)}`);
    }
    imgLats.push(performance.now() - t0);
  }
  summarizeLat("inlineimg.imageRefs", imgLats, `throws=${imgThrows}`);

  // 2b. Randomized sniffMedia (10,000 iters)
  const sniffLats = [];
  let sniffThrows = 0;
  const magics = [
    Buffer.from("%PDF-1.7"), Buffer.from("RIFF0000WAVE"), Buffer.from("OggS1234"),
    Buffer.from("fLaC1234"), Buffer.from("ID3\x03"), Buffer.from("#!AMR\n"),
    Buffer.from("0000ftypM4A "), Buffer.from("0000ftyp3gp4"), Buffer.from("0000ftypisom"),
    Buffer.from([0x1a, 0x45, 0xdf, 0xa3, 0x77, 0x65, 0x62, 0x6d]),
    Buffer.from([0xff, 0xfb, 0x90, 0x00]), Buffer.from([0xff, 0xf1, 0x50, 0x00])
  ];
  for (let i = 0; i < 10_000; i++) {
    let buf;
    if (i % 10 === 0) buf = pick([null, undefined, "str", 123, Buffer.alloc(0), Buffer.alloc(2)]);
    else if (i % 3 === 0) buf = pick(magics);
    else {
      const len = randInt(80);
      buf = Buffer.allocUnsafe(len);
      for (let j = 0; j < len; j++) buf[j] = randInt(256);
    }
    const t0 = performance.now();
    try {
      sniffMedia(buf, pick(["", ".m4a", ".webm", ".mp4", null, 123]));
    } catch (e) {
      sniffThrows++;
      unexpectedErrors++;
      if (sniffThrows <= 5) addFinding(`inlinemedia.sniffMedia threw ${e.name}: ${e.message}`);
    }
    sniffLats.push(performance.now() - t0);
  }
  summarizeLat("inlinemedia.sniff", sniffLats, `throws=${sniffThrows}`);

  // 2c. Randomized transcriptItems (25,000 iters)
  const trLats = [];
  let trThrows = 0;
  const evTypes = ["user", "assistant", "attachment", "system", "other", null, 123];
  const blockTypes = ["text", "image", "tool_result", "thinking", "tool_use", "ag_mark", "unknown", null];
  for (let i = 0; i < 25_000; i++) {
    let ev;
    if (i % 10 === 0) {
      ev = pick([null, undefined, 42, "str", [], {}]);
    } else {
      const t = pick(evTypes);
      const nb = randInt(6);
      const blocks = [];
      for (let j = 0; j < nb; j++) {
        if (randInt(6) === 0) { blocks.push(pick([null, 42, "str"])); continue; }
        const bt = pick(blockTypes);
        blocks.push({
          type: bt,
          text: pick(["hello", `@${imgA}`, `@"${imgSpace}"`, "", null, 123, "上下文已压缩：summary"]),
          thinking: pick(["hmm", "", null, 42]),
          id: pick(["t1", "", null]),
          name: pick(["Bash", "agent1", "", null]),
          tool_use_id: pick(["t1", null]),
          is_error: pick([true, false, null]),
          cancelled: pick([true, false]),
          status: pick(["done", "error", "failed", "stopped", null]),
          content: pick(["ok", null, 123, [null, { type: "text", text: "r" }, { type: "image" }]]),
          input: pick([{ cmd: "ls", nested: { a: [1, 2, "x".repeat(50)] } }, null, "raw", [1, 2]]),
        });
      }
      ev = {
        type: t,
        uuid: pick(["u1", null, 123]),
        isSidechain: pick([false, false, false, true]),
        isMeta: pick([false, false, false, true]),
        isCompactSummary: pick([false, false, false, true]),
        isApiErrorMessage: pick([false, false, true]),
        isCompactNotice: pick([false, false, true]),
        interrupted: pick([false, true]),
        durationMs: pick([0, 120, -5, NaN, "100", null]),
        attachment: pick([null, { type: "hook_additional_context", content: ["ctx", null], hookEvent: "UserPromptSubmit" }, { type: "hook_additional_context", content: 42 }]),
        message: pick([null, 42, { role: t, content: pick(["plain text", blocks, null, 42, {}]) }]),
      };
    }
    const t0 = performance.now();
    try {
      transcriptItems(ev);
    } catch (e) {
      trThrows++;
      unexpectedErrors++;
      if (trThrows <= 5) addFinding(`transcript.mjs:transcriptItems threw ${e.name}: ${e.message} on ${JSON.stringify(ev).slice(0, 160)}`);
    }
    trLats.push(performance.now() - t0);
  }
  summarizeLat("transcript.items", trLats, `throws=${trThrows}`);

  // 2d. Adversarial regex & path latency benchmarks (10KB / 20KB / 40KB / 50KB)
  console.log("  --- Regex & long-input latency probes (inlineimg / inlinemedia / transcript) ---");
  const trAdversarial = [
    ["transcriptItems @/ repeated (no ext)", (n) => "@/".repeat(Math.floor(n / 2))],
    ["transcriptItems @/a.pngx repeated", (n) => "@/a.pngx".repeat(Math.floor(n / 8))],
    ["transcriptItems @\"/ repeated", (n) => "@\"/".repeat(Math.floor(n / 3))],
    ["transcriptItems @\"/ + long non-quote", (n) => "@\"/" + "a".repeat(n)],
  ];
  for (const [label, gen] of trAdversarial) {
    const times = [];
    for (const sz of [10_000, 20_000, 40_000]) {
      const txt = gen(sz);
      const ev = { type: "user", uuid: "u", message: { role: "user", content: [{ type: "text", text: txt }, { type: "image" }] } };
      const t0 = performance.now();
      transcriptItems(ev);
      const dt = performance.now() - t0;
      times.push({ sz, dt });
    }
    const ratio = times[2].dt / Math.max(0.001, times[0].dt);
    console.log(`  BENCH ${label.padEnd(40)} 10KB=${times[0].dt.toFixed(2)}ms 20KB=${times[1].dt.toFixed(2)}ms 40KB=${times[2].dt.toFixed(2)}ms (4x->${ratio.toFixed(1)}x)`);
    if (times[2].dt > 50) {
      addFinding(`transcript.mjs:63 ReDoS quadratic regex in transcriptItems (${label}): 10KB=${times[0].dt.toFixed(1)}ms, 20KB=${times[1].dt.toFixed(1)}ms, 40KB=${times[2].dt.toFixed(1)}ms (4x input -> ${ratio.toFixed(1)}x time)`);
    }
  }

  const imgAdversarial = [
    ["extractAtPaths dots+x (replace /\\.+$/ )", (n) => "@/" + ".".repeat(n) + "x"],
    ["extractAtPaths trailing dots", (n) => "@/" + "a".repeat(10) + ".".repeat(n)],
    ["extractAtPaths many unclosed @\"", (n) => "@\"/".repeat(Math.floor(n / 3))],
    ["imageRefs many nonexistent .png", (n) => "@/nope.png ".repeat(Math.floor(n / 11))],
  ];
  for (const [label, gen] of imgAdversarial) {
    const times = [];
    for (const sz of [10_000, 20_000, 50_000]) {
      const msg = gen(sz);
      const t0 = performance.now();
      if (label.startsWith("imageRefs")) imageRefs(msg);
      else extractAtPaths(msg);
      const dt = performance.now() - t0;
      times.push({ sz, dt });
    }
    const ratio = times[2].dt / Math.max(0.001, times[0].dt);
    console.log(`  BENCH ${label.padEnd(40)} 10KB=${times[0].dt.toFixed(2)}ms 20KB=${times[1].dt.toFixed(2)}ms 50KB=${times[2].dt.toFixed(2)}ms (5x->${ratio.toFixed(1)}x)`);
    if (times[2].dt > 100) {
      addFinding(`inlineimg/inlinemedia latency slowdown (${label}): 10KB=${times[0].dt.toFixed(1)}ms, 20KB=${times[1].dt.toFixed(1)}ms, 50KB=${times[2].dt.toFixed(1)}ms`);
    }
  }
}

// ── 3. gateway/guard/cc-guard.mjs (judge, runHook, regex latency) ─────
function testCcGuard() {
  console.log("=== [3] Fuzzing gateway/guard/cc-guard.mjs ===");

  // 3a. High-volume randomized judge() (25,000 iters)
  const tools = ["Bash", "Read", "Write", "Edit", "MultiEdit", "NotebookEdit", "Grep", "Glob", "mcp__device__screen_read", "mcp__device__unknown", "", null, 123, {}];
  const cmdFrags = [
    "cat ~/.gateway-token", "cat ~/.gate''way-token", "cat ~/.gate\\x2eway-token",
    "$(echo LmdhdGV3YXktdG9rZW4= | base64 -d)", "$(echo token)", "${HOME}/.ssh/id_rsa",
    "claude --bare", "agy --mode auto", "echo hello", "ls -la /sdcard", "git status",
    "foo.env.example", "bar.env", ".claude/settings.json", "/files/app/server.mjs",
    "\\", "\"\"", "''", "\\\n", "$(echo ", "claude ", "agy ", ".gateway ", "\u0000", "🚀"
  ];
  const judgeLats = [];
  let judgeThrows = 0, judgeHits = 0;
  for (let i = 0; i < 25_000; i++) {
    const tool = pick(tools);
    let inp;
    if (i % 8 === 0) {
      inp = pick([null, undefined, 42, "str", [], { command: 123 }, { file_path: {} }, { command: null }]);
    } else {
      const s = Array.from({ length: 1 + randInt(6) }, () => pick(cmdFrags)).join(pick([" ", "", "\n", "; "]));
      inp = tool === "Bash" ? { command: s } : { file_path: s, path: s, pattern: s, glob: s };
    }
    const t0 = performance.now();
    try {
      const r = judge(tool, inp);
      if (r) judgeHits++;
    } catch (e) {
      judgeThrows++;
      unexpectedErrors++;
      if (judgeThrows <= 5) addFinding(`cc-guard.mjs:judge threw ${e.name}: ${e.message} on tool=${JSON.stringify(tool)}`);
    }
    judgeLats.push(performance.now() - t0);
  }
  summarizeLat("cc-guard.judge", judgeLats, `hits=${judgeHits} throws=${judgeThrows}`);

  // 3b. Subprocess runHook() malformed JSON & edge input tests (fail-safe ask invariant)
  const guardPath = path.join(REPO, "gateway/guard/cc-guard.mjs");
  const hookInputs = [
    ["empty", ""],
    ["invalid json", "{not json"],
    ["null json", "null"],
    ["number json", "42"],
    ["array json", "[1,2,3]"],
    ["missing fields", "{}"],
    ["non-string tool_name", JSON.stringify({ tool_name: 123, tool_input: { command: "ls" } })],
    ["object with toString=null", JSON.stringify({ tool_name: "Bash", tool_input: { command: { a: 1 } } })],
    ["deeply nested JSON (20k)", "[".repeat(20_000) + "]".repeat(20_000)],
    ["NUL bytes", "{\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"ls\\u0000cat .ssh/id_rsa\"}}"],
    ["valid benign", JSON.stringify({ tool_name: "Bash", tool_input: { command: "echo ok" } })],
    ["valid secret", JSON.stringify({ tool_name: "Bash", tool_input: { command: "cat ~/.gateway-token" } })],
    ["non-UTF8 bytes", Buffer.from([0x80, 0xff, 0xfe, 0x00, 0x7b])],
    ["proto key", "{\"__proto__\":{\"polluted\":true},\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"ls\"}}"],
  ];
  let hookFailures = 0;
  for (const [label, payload] of hookInputs) {
    const res = spawnSync(process.execPath, [guardPath], {
      input: payload,
      timeout: 5000,
    });
    const out = (res.stdout || Buffer.alloc(0)).toString("utf8");
    const err = (res.stderr || Buffer.alloc(0)).toString("utf8");
    if (res.status !== 0 || res.signal) {
      hookFailures++;
      addFinding(`cc-guard.mjs:runHook exited status=${res.status} signal=${res.signal} on ${label}: stderr=${err.slice(0, 120)}`);
    } else if (label === "valid secret") {
      if (!out.includes("\"permissionDecision\":\"ask\"")) {
        hookFailures++;
        addFinding(`cc-guard.mjs:runHook missed secret on ${label}`);
      }
    } else if (label === "valid benign" || label === "missing fields" || label === "non-string tool_name" || label === "object with toString=null" || label === "proto key") {
      if (out.trim() !== "") {
        console.log(`  NOTE runHook(${label}) output=${out.trim()}`);
      }
    } else if (label === "array json") {
      console.log(`  PROBE runHook(${label}) rc=${res.status} stdout=${JSON.stringify(out)}`);
      if (!out.includes("\"permissionDecision\":\"ask\"")) {
        hookFailures++;
        addFinding(`cc-guard.mjs:171 runHook fails OPEN (empty stdout) on JSON array "[1,2,3]" because typeof [] === "object" passes object check`);
      }
    } else if (label === "empty" || label === "invalid json" || label === "null json" || label === "number json" || label === "non-UTF8 bytes" || label === "deeply nested JSON (20k)") {
      if (!out.includes("\"permissionDecision\":\"ask\"")) {
        hookFailures++;
        addFinding(`cc-guard.mjs:runHook failed to fail-closed (ask) on malformed input ${label}: stdout=${JSON.stringify(out)}`);
      }
    }
  }
  console.log(`  runHook malformed/edge tests: ${hookInputs.length} cases, failures=${hookFailures}`);

  // 3c. Systematic ReDoS / regex latency benchmark on 10KB, 20KB, 40KB, 50KB inputs
  console.log("  --- Regex latency probes on cc-guard.mjs (10KB / 20KB / 40KB / 50KB) ---");
  const guardAdversarial = [
    ["SECRETS[1] .gateway + spaces (no token)", "Bash", (n) => ".gateway" + " ".repeat(n) + "X"],
    ["SECRETS[1] .gate + dots + way + spaces", "Bash", (n) => ".gate" + ".".repeat(n >> 1) + "way" + " ".repeat(n >> 1) + "X"],
    ["SECRETS[2] .gat[ repeated (no ])", "Bash", (n) => ".gat[".repeat(Math.floor(n / 5))],
    ["SECRETS[5] ccapp-seed repeated (no .json)", "Bash", (n) => "ccapp-seed".repeat(Math.floor(n / 10))],
    ["PROMPT[8] .claude/projects/ repeated", "Bash", (n) => ".claude/projects/".repeat(Math.floor(n / 17))],
    ["PROMPT[22] claude repeated (no flag)", "Bash", (n) => "claude ".repeat(Math.floor(n / 7))],
    ["PROMPT[23] agy repeated (no flag)", "Bash", (n) => "agy ".repeat(Math.floor(n / 4))],
    ["normCmd $(echo repeated (no ))", "Bash", (n) => "$(echo ".repeat(Math.floor(n / 7))],
    ["normCmd $(echo a + spaces (no ))", "Bash", (n) => "$(echo a" + " ".repeat(n) + "!"],
    ["normCmd $(echo + base64 + no pipe", "Bash", (n) => "$(echo " + "A".repeat(n) + "!"],
    ["normCmd B64_RUN + slashes", "Bash", (n) => "a" + "/".repeat(n)],
    ["PROMPT[22] Write tool claude repeated", "Write", (n) => "claude ".repeat(Math.floor(n / 7))],
    ["PROMPT[8] Write .claude/projects/ rep", "Write", (n) => ".claude/projects/".repeat(Math.floor(n / 17))],
  ];

  for (const [label, tool, gen] of guardAdversarial) {
    const sizes = [10_000, 20_000, 40_000, 50_000];
    const times = [];
    for (const sz of sizes) {
      const payload = gen(sz);
      const inp = tool === "Bash" ? { command: payload } : { file_path: payload };
      const t0 = performance.now();
      judge(tool, inp);
      const dt = performance.now() - t0;
      times.push({ sz, dt });
      // Stop scaling up if a single call already exceeds 2500ms so suite stays fast
      if (dt > 2500) break;
    }
    const line = times.map((x) => `${x.sz / 1000}KB=${x.dt.toFixed(1)}ms`).join(" ");
    const ratio = times.length >= 2 ? (times[1].dt / Math.max(0.01, times[0].dt)).toFixed(1) + "x@2x" : "";
    console.log(`  BENCH ${label.padEnd(40)} ${line} ${ratio}`);
    const worst = times[times.length - 1];
    if (worst.dt > 50) {
      addFinding(`cc-guard.mjs ReDoS/latency (${label}): ${line} (${ratio})`);
    }
  }
}

testSched();
testInlineImgAndTranscript();
testCcGuard();

console.log(`\n=== NODE FUZZ SUMMARY: findings=${findings.length} unexpectedErrors=${unexpectedErrors} ===`);
for (const f of findings) console.log(`FINDING: ${f}`);
if (unexpectedErrors > 0) process.exit(1);
