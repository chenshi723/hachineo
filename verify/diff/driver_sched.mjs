import fs from "node:fs";
import path from "node:path";
import { Readable } from "node:stream";
import { nextAt, parseCron, routeSched, _schedForTest } from "../../gateway/gw/sched.mjs";
import { END_HOOKS, QUEUE } from "../../gateway/gw/queue.mjs";
import { RUNS, maxParallel } from "../../gateway/gw/runs.mjs";
import { CFG } from "../../gateway/gw/config.mjs";
import { bindAgyEnginePorts } from "../../gateway/gw/engine-agy-adapter.mjs";

bindAgyEnginePorts();

const { DB, clean, fire, cancelRetry, runlog } = _schedForTest;
const NEXT_FILE = path.join(CFG.home, "ccapp-sched-next");

const pad2 = (n) => String(n).padStart(2, "0");
const pad4 = (n) => String(n).padStart(4, "0");

function parseFreqJs(spec) {
  const f = spec.split(":");
  switch (f[0]) {
    case "once":
      return { kind: "once", date: `${pad4(Number(f[1]))}-${pad2(Number(f[2]))}-${pad2(Number(f[3]))}`, time: `${pad2(Number(f[4]))}:${pad2(Number(f[5]))}` };
    case "daily":
      return { kind: "daily", time: `${pad2(Number(f[1]))}:${pad2(Number(f[2]))}` };
    case "weekly":
      return { kind: "weekly", days: f[1] === "EMPTY" || !f[1] ? [] : f[1].split(",").map(Number), time: `${pad2(Number(f[2]))}:${pad2(Number(f[3]))}` };
    case "monthly":
      return { kind: "monthly", day: f[1] === "last" ? "last" : Number(f[1]), time: `${pad2(Number(f[2]))}:${pad2(Number(f[3]))}` };
    case "every":
      return { kind: "every", from: `${pad2(Number(f[1]))}:${pad2(Number(f[2]))}`, to: `${pad2(Number(f[3]))}:${pad2(Number(f[4]))}`, hours: Number(f[5]) };
    default:
      return { kind: "daily", time: "09:00" };
  }
}

function parseUntilJs(spec) {
  const f = spec.split(":");
  switch (f[0]) {
    case "ever": return { kind: "ever" };
    case "count": return { kind: "count", count: Number(f[1]) };
    case "date": return { kind: "date", date: `${pad4(Number(f[1]))}-${pad2(Number(f[2]))}-${pad2(Number(f[3]))}` };
    default: return { kind: "ever" };
  }
}

function mkReq(method, bodyObj) {
  const buf = Buffer.from(JSON.stringify(bodyObj));
  const req = Readable.from([buf]);
  req.method = method;
  req.headers = { "content-type": "application/json", "content-length": String(buf.length) };
  return req;
}

// Helper to trigger real save() -> pushNext() via PUT /api/sched/budget
async function triggerSaveViaRoute() {
  const req = mkReq("PUT", { daily: DB.dailyBudget || 0 });
  let status = 0;
  const res = {
    writeHead(s) { status = s; },
    end() {},
    setHeader() {},
  };
  const u = new URL("http://127.0.0.1/api/sched/budget");
  await routeSched(req, res, u, "/api/sched/budget");
  if (status !== 200) throw new Error("PUT /api/sched/budget failed: " + status);
  return status;
}

// Helper to bump cancelEpoch on task `t` via real PATCH /api/sched/:id { on: false }
async function bumpCancelEpochViaPatch(t) {
  const savedOn = t.on;
  const savedNext = t.nextAt;
  const savedPaused = t.pausedUntil;
  const savedPending = [...DB.pending];
  const req = mkReq("PATCH", { on: false });
  let status = 0;
  const res = { writeHead(s) { status = s; }, end() {}, setHeader() {} };
  const u = new URL(`http://127.0.0.1/api/sched/${t.id}`);
  await routeSched(req, res, u, `/api/sched/${t.id}`);
  if (status !== 200) throw new Error("PATCH /api/sched/:id failed: " + status);
  t.on = savedOn;
  t.nextAt = savedNext;
  t.pausedUntil = savedPaused;
  DB.pending = savedPending;
}

const origDateNow = Date.now;
const endHook = END_HOOKS[END_HOOKS.length - 1];

async function evalLine(line) {
  const p = line.split("\t");
  const op = p[0];
  if (op === "NEXT_AT") {
    const fromMs = Number(p[2]);
    const freq = parseFreqJs(p[3]);
    const res = nextAt({ freq }, fromMs);
    return res == null ? "NULL" : String(res);
  }
  if (op === "NEXT_CRON") {
    const fromMs = Number(p[2]);
    const expr = p[3];
    // Also verify parseCron matches expanded sets
    parseCron(expr);
    const res = nextAt({ freq: { kind: "cron", cron: expr } }, fromMs);
    return res == null ? "NULL" : String(res);
  }
  if (op === "CLEAN_DATE") {
    const kind = p[1];
    const dateStr = `${pad4(Number(p[2]))}-${pad2(Number(p[3]))}-${pad2(Number(p[4]))}`;
    try {
      if (kind === "once") {
        clean({ freq: { kind: "once", date: dateStr } }, {});
      } else {
        clean({ until: { kind: "date", date: dateStr } }, {});
      }
      return "true";
    } catch {
      return "false";
    }
  }
  if (op === "PUSH_NEXT") {
    const tasksS = p[1];
    const retriesS = p[2];
    DB.tasks = tasksS === "EMPTY" || !tasksS ? [] : tasksS.split(";").map((item) => {
      const [id, onS, nxtS] = item.split(",");
      return { id, on: onS === "1", nextAt: nxtS === "NULL" ? null : Number(nxtS), freq: { kind: "daily", time: "09:00" } };
    });
    DB.retries = retriesS === "EMPTY" || !retriesS ? [] : retriesS.split(";").map((item) => {
      const [taskId, atS, attS, aoS] = item.split(",");
      return { taskId, at: Number(atS), attempt: Number(attS), allowAutoOff: aoS === "1" };
    });
    await triggerSaveViaRoute();
    const raw = fs.existsSync(NEXT_FILE) ? fs.readFileSync(NEXT_FILE, "utf8").trim() : "0";
    return raw;
  }
  if (op === "ON_RUN_END") {
    const now = Number(p[2]);
    const started = Number(p[3]);
    const reason = p[4];
    const attempt = Number(p[5]);
    const trial = p[6] === "1";
    const failed = p[7] === "1";
    const userStopped = p[8] === "1";
    const overBudget = p[9] === "1";
    const taskOn = p[10] === "1";
    const freq = parseFreqJs(p[11]);
    const nxt = p[12] === "NULL" ? null : Number(p[12]);
    const pausedUntil = Number(p[13]);
    const until = parseUntilJs(p[14]);
    const runsDone = Number(p[15]);
    const retryMax = Number(p[16]);
    const epochMatch = p[17] === "1";

    // Clean state
    cancelRetry("t1");
    DB.tasks = [];
    DB.retries = [];
    DB.pending = [];
    DB.dailyBudget = 0;
    DB.allowLogin = true;
    QUEUE.length = 0;
    RUNS.clear();

    // Seed task cleanly so fire() registers exact ctx in sched.mjs's RUNNING map without skipping or spawning claude
    const t = {
      id: "t1", name: "T1", prompt: "hi", on: true, busy: "run",
      freq: { kind: "daily", time: "09:00" }, nextAt: started + 86400000,
      pausedUntil: 0, skipNext: false, skipAt: 0, until: { kind: "ever" },
      runsDone: 0, retry: retryMax, notify: "none", saveSession: true, session: "new",
      limitMin: 15, limitCost: 0,
    };
    DB.tasks = [t];
    // Block pump() from calling startRun() by filling RUNS with dummy placeholders
    const mp = maxParallel();
    for (let k = 0; k < mp; k++) RUNS.set(`dummy_${k}`, { id: `dummy_${k}` });

    Date.now = () => started;
    const item = await fire(t, { reason, attempt, trial });
    QUEUE.length = 0;
    RUNS.clear();

    if (!item || !item.sched) {
      Date.now = origDateNow;
      return "ERR_NO_ITEM";
    }

    // Now set the EXACT task state at the moment the run ends
    t.on = taskOn;
    t.freq = freq;
    t.nextAt = nxt;
    t.pausedUntil = pausedUntil;
    t.until = until;
    t.runsDone = runsDone;
    t.retry = retryMax;

    Date.now = () => now;
    if (!epochMatch) {
      await bumpCancelEpochViaPatch(t);
    }

    const logBeforeLen = runlog().length;
    endHook(
      { sched: item.sched, userStopped, overBudget, timedOut: false, aborted: false },
      { failed, isError: false, finalText: failed ? "err" : "ok", costRaw: 0 }
    );
    Date.now = origDateNow;

    const r = (DB.retries || []).find((x) => x.taskId === "t1");
    const retryStr = r ? `1|${r.attempt}|${r.at}|${r.allowAutoOff ? 1 : 0}` : "0|0|0|0";
    const rl = runlog();
    const logStr = rl.length > logBeforeLen ? rl[rl.length - 1].st : "NONE";

    // Cancel any real timer armed by scheduleRetry so Node exits cleanly
    cancelRetry("t1");
    DB.retries = [];

    return `${t.on ? 1 : 0}|${t.nextAt == null ? "NULL" : t.nextAt}|${t.runsDone}|${retryStr}|${logStr}`;
  }
  return `ERR_CMD:${line}`;
}

async function main() {
  const [inPath, outPath] = process.argv.slice(2);
  if (!inPath || !outPath) {
    console.error("Usage: driver_sched.mjs <inPath> <outPath>");
    process.exit(1);
  }
  const lines = fs.readFileSync(inPath, "utf8").split("\n").filter((l) => l.length > 0);
  const outs = [];
  for (const line of lines) {
    outs.push(await evalLine(line));
  }
  fs.writeFileSync(outPath, outs.join("\n") + "\n", "utf8");
  process.exit(0);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
