/**
 * Post-fix Property-Based Stateful Stress Testing for:
 *   1. gateway/gw/queue.mjs  (6,000+ stateful operations)
 *   2. gateway/gw/bus.mjs    (6,000+ stateful operations)
 *
 * Must be executed with CCAPP_TEST=1 and an isolated CCAPP_HOME inside scratch dir.
 */
import fs from "node:fs";
import path from "node:path";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath, pathToFileURL } from "node:url";
import { Rng, SuiteReport, categoryOf, parseCliArgs, shrinkAsync, shrinkSync } from "./pbt-core.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "../../../gateway/gw");

// Import config first under isolated CCAPP_HOME
const { CFG } = await import(pathToFileURL(path.join(GW_DIR, "config.mjs")).href);
const { bindAgyEnginePorts } = await import(pathToFileURL(path.join(GW_DIR, "engine-agy-adapter.mjs")).href);
bindAgyEnginePorts();
await import(pathToFileURL(path.join(GW_DIR, "providers.mjs")).href);
const Q = await import(pathToFileURL(path.join(GW_DIR, "queue.mjs")).href);
const B = await import(pathToFileURL(path.join(GW_DIR, "bus.mjs")).href);
const { RUNS, SESSIONS, maxParallel } = await import(pathToFileURL(path.join(GW_DIR, "runs.mjs")).href);
const { execIntent, noteAcpInit } = await import(pathToFileURL(path.join(GW_DIR, "run.mjs")).href);
const { SETTINGS } = await import(pathToFileURL(path.join(GW_DIR, "settings-store.mjs")).href);

// Helpers to invoke route handlers in-process
async function callRoute(routeFn, method, urlPath, bodyObj) {
  const chunks = bodyObj !== undefined ? [Buffer.from(JSON.stringify(bodyObj))] : [];
  const req = Object.assign(Readable.from(chunks), {
    method,
    headers: bodyObj !== undefined ? { "content-type": "application/json" } : {},
  });
  let status = 0;
  let raw = "";
  const res = {
    writeHead(c) { status = c; },
    setHeader() {},
    end(d) { raw = d ? String(d) : ""; },
  };
  const u = new URL("http://pbt.invalid" + urlPath);
  await routeFn(req, res, u, u.pathname);
  let json = null;
  try { json = raw ? JSON.parse(raw) : null; } catch {}
  return { status, json, raw };
}

function ensureSessionFile(sid) {
  const dir = path.join(CFG.home, ".claude", "projects", "pbt");
  fs.mkdirSync(dir, { recursive: true });
  const fp = path.join(dir, sid + ".jsonl");
  if (!fs.existsSync(fp)) fs.writeFileSync(fp, "{}\n");
  return fp;
}

// ═════════════════════════════════════════════════════════════════════════
// SUITE 1: gateway/gw/queue.mjs
// ═════════════════════════════════════════════════════════════════════════

const Q_SIDS = ["pbt-s1", "pbt-s2", "pbt-s3"];
const Q_MODES = ["default", "acceptEdits", "plan", "auto", "bypassPermissions"];

function resetQueueEnv() {
  for (const r of [...RUNS.values()]) {
    if (r.pendTimer) clearTimeout(r.pendTimer);
    if (r.limitTimer) clearTimeout(r.limitTimer);
  }
  RUNS.clear();
  SESSIONS.clear();
  Q.QUEUE.length = 0;
  Q.RUN_SESSIONS.clear();
  Q.RUN_LANE.clear();
  Q.IDEM.clear();
  Q.setInterrupted([]);
  Q._resetRunMarkForTest();
  SETTINGS.permissionMode = "default";
}

function installSlotBlockers() {
  const ids = [];
  const cap = maxParallel();
  for (let i = 0; i < cap; i++) {
    const id = "blk-" + i;
    ids.push(id);
    RUNS.set(id, { id, text: "", startedAt: 1, lane: "blk:" + id, log: [], ended: false });
  }
  return ids;
}

function genQueueOps(rng, len) {
  const ops = [];
  for (let i = 0; i < len; i++) {
    const r = rng.nextInt(100);
    if (r < 20) {
      // Enqueue normal/follow/inject/front/auto/unattended
      const sidChoice = rng.nextInt(4); // 0..2 -> Q_SIDS, 3 -> null (new/follow)
      ops.push({
        op: "enqueue",
        sid: sidChoice < 3 ? Q_SIDS[sidChoice] : null,
        followKind: rng.pick(["none", "lastRun", "lastQueued", "rootLane"]),
        mode: rng.chance(0.25) ? "inject" : "",
        front: rng.chance(0.15),
        auto: rng.pick([undefined, undefined, undefined, "autocompact", "bg"]),
        unattended: rng.chance(0.15),
        msg: rng.pick(["hello", "follow up", "/compact", "work " + i]),
      });
    } else if (r < 32) {
      // Simulate starting a runnable queued item into RUNS
      ops.push({
        op: "startRun",
        idle: rng.chance(0.45),
        restricted: rng.pick(["none", "none", "unattended", "auto_idle", "auto_bg"]),
        sameExec: rng.chance(0.7),
      });
    } else if (r < 40) {
      ops.push({ op: "noteInit", sid: rng.pick(Q_SIDS) });
    } else if (r < 50) {
      ops.push({ op: "promote", idx: rng.nextInt(5) });
    } else if (r < 57) {
      ops.push({ op: "holdLane" });
    } else if (r < 64) {
      ops.push({ op: "abortOrEnd", kind: rng.pick(["end", "abortPreSpawn", "abortHold", "abortNoHold", "forceEnd"]) });
    } else if (r < 72) {
      ops.push({ op: "setPermMode", mode: rng.pick(Q_MODES) });
    } else if (r < 80) {
      ops.push({
        op: "runEmit",
        evType: rng.pick(["run_start", "phase", "init", "delta", "text_delta", "usage", "run_tokens", "tool_use", "tool_update", "tool_result"]),
        toolId: "tool-" + rng.nextInt(3),
        side: rng.bool(),
        huge: rng.chance(0.05),
      });
    } else if (r < 87) {
      ops.push({ op: "queueMut", act: rng.pick(["remove", "edit", "clearIds"]), idx: rng.nextInt(5), text: rng.pick(["edited", ""]) });
    } else if (r < 93) {
      ops.push({
        op: "chatIdem",
        key: "idemkey00" + rng.nextInt(4),
        msg: rng.pick(["msgA", "msgB"]),
        sid: rng.pick(["", ...Q_SIDS]),
        mode: rng.pick(["", "inject"]),
      });
    } else {
      ops.push({ op: "checkPumpBlocked" });
    }
  }
  return ops;
}

async function runQueueSequence(ops, onlyCategory) {
  resetQueueEnv();
  for (const s of Q_SIDS) {
    ensureSessionFile(s);
    SESSIONS.set(s, { id: s });
  }
  const blockers = installSlotBlockers();
  const realRuns = []; // non-blocker active runs
  const knownIds = [];
  const idemSeen = new Map(); // key -> { hash, id }
  const checkCat = (m) => (!onlyCategory || categoryOf(m) === onlyCategory ? m : null);

  // Guard to prevent pump() from ever invoking real startRun subprocesses during checkPumpBlocked
  const pumpTrap = (q) => {
    // If pump reached START_GUARDS for a lane already running, that's a violation!
    const lane = Q.laneOfItem(q);
    const sid = Q.sidForItem(q);
    for (const r of realRuns) {
      if (!r.ended && (r.lane === lane || (sid && r.sessionId === sid))) {
        throw new Error(`PUMP_VIOLATION_SAME_LANE:${lane}:${sid}`);
      }
    }
    return true;
  };
  Q.START_GUARDS.push(pumpTrap);

  try {
    let baseIntent;
    try { baseIntent = execIntent({ sessionId: Q_SIDS[0] }); } catch { baseIntent = { P: { id: "antigravity" }, model: null, effort: null }; }

    for (let i = 0; i < ops.length; i++) {
      const op = ops[i];

      if (op.op === "enqueue") {
        let follow = null;
        if (!op.sid) {
          if (op.followKind === "lastRun" && realRuns.length) follow = realRuns[realRuns.length - 1].id;
          else if (op.followKind === "lastQueued" && Q.QUEUE.length) follow = Q.QUEUE[Q.QUEUE.length - 1].id;
          else if (op.followKind === "rootLane" && knownIds.length) follow = knownIds[0];
        }
        const beforeInjectedRuns = new Map(realRuns.map((r) => [r.id, r._injected.length]));
        const item = Q.enqueue({
          message: op.msg,
          sessionId: op.sid,
          follow,
          mode: op.mode || undefined,
          front: op.front,
          auto: op.auto,
          internal: op.unattended,
          unattended: op.unattended,
        });
        knownIds.push(item.id);
        // Check Queue-CE2: restricted runs MUST NEVER accept inject; unattended items MUST NEVER be injected!
        for (const r of realRuns) {
          if (r._injected.length > (beforeInjectedRuns.get(r.id) || 0)) {
            if (r.unattended || r.auto) {
              const hit = checkCat(`restricted_run_accepted_inject :: step=${i} run=${r.id} unatt=${!!r.unattended} auto=${r.auto}`);
              if (hit) return hit;
            }
            if (item.unattended) {
              const hit = checkCat(`restricted_item_was_injected :: step=${i} item=${item.id}`);
              if (hit) return hit;
            }
          }
        }
      } else if (op.op === "startRun") {
        // Pick first runnable, non-blocked queued item (mirroring pump semantics)
        const idx = Q.QUEUE.findIndex((q) => {
          if (q.held) return false;
          const l = Q.laneOfItem(q), s = Q.sidForItem(q);
          for (const r of realRuns) if (!r.ended && (r.lane === l || (s && r.sessionId === s))) return false;
          return true;
        });
        if (idx >= 0) {
          const it = Q.QUEUE.splice(idx, 1)[0];
          const lane = Q.laneOfItem(it);
          const sid = Q.sidForItem(it);
          let intent = baseIntent;
          try { intent = execIntent(it); } catch {}
          const r = {
            id: it.id,
            text: it.message,
            sessionId: sid,
            lane,
            startedAt: Date.now(),
            log: [],
            logBytes: 0,
            ended: false,
            idle: op.idle,
            preSpawn: true,
            permMode: "default",
            unattended: op.restricted === "unattended" || !!it.unattended,
            auto: op.restricted === "auto_idle" ? "idle" : op.restricted === "auto_bg" ? "bg" : it.auto || null,
            exec: op.sameExec ? { provider: intent.P.id, model: intent.model, effort: intent.effort } : { provider: "other", model: "other", effort: null },
            _injected: [],
            inject(msgItem) { this._injected.push(msgItem); return true; },
            setMode(m) { this.permMode = m; },
          };
          RUNS.set(r.id, r);
          Q.RUN_LANE.set(r.id, r.lane);
          if (r.sessionId) Q.RUN_SESSIONS.set(r.id, r.sessionId);
          realRuns.push(r);
        }
      } else if (op.op === "noteInit") {
        const uninit = realRuns.find((r) => !r.ended && !r.sessionId);
        // Only bind to a sid not already running on another active run
        const busySid = realRuns.some((r) => !r.ended && r.sessionId === op.sid);
        if (uninit && !busySid) {
          noteAcpInit(uninit, op.sid, { id: uninit.id, lane: uninit.lane });
        }
      } else if (op.op === "promote") {
        if (Q.QUEUE.length) {
          const target = Q.QUEUE[op.idx % Q.QUEUE.length];
          const beforeInj = new Map(realRuns.map((r) => [r.id, r._injected.length]));
          await callRoute(Q.routeQueue, "POST", "/api/queue/promote", { id: target.id });
          for (const r of realRuns) {
            if (r._injected.length > (beforeInj.get(r.id) || 0)) {
              if (r.unattended || r.auto) {
                const hit = checkCat(`promote_injected_into_restricted :: step=${i} run=${r.id}`);
                if (hit) return hit;
              }
              if (target.unattended) {
                const hit = checkCat(`promote_injected_restricted_item :: step=${i} item=${target.id}`);
                if (hit) return hit;
              }
            }
          }
        }
      } else if (op.op === "holdLane") {
        const r = realRuns.find((x) => !x.ended);
        if (r) {
          Q.holdLane(r);
          // Invariant: EVERY item on same lane or resolving to r.sessionId MUST now be held!
          for (const q of Q.QUEUE) {
            const ql = Q.laneOfItem(q), qsid = Q.sidForItem(q);
            if ((ql === r.lane || (r.sessionId && qsid === r.sessionId)) && !q.held) {
              const hit = checkCat(`holdLane_missed_item :: step=${i} run=${r.id} lane=${r.lane} sid=${r.sessionId} missed=${q.id} ql=${ql} qsid=${qsid}`);
              if (hit) return hit;
            }
          }
        }
      } else if (op.op === "abortOrEnd") {
        const r = realRuns.find((x) => !x.ended);
        if (r) {
          if (op.kind === "end") {
            Q.endRun(r, {});
          } else if (op.kind === "abortPreSpawn") {
            r.preSpawn = true;
            Q.abortRun(r, { hold: true, userStopped: true });
          } else if (op.kind === "abortHold") {
            r.preSpawn = false;
            Q.abortRun(r, { hold: true });
            Q.endRun(r, {});
          } else if (op.kind === "abortNoHold") {
            r.preSpawn = false;
            Q.abortRun(r, { hold: false });
            Q.endRun(r, {});
          } else {
            Q.forceEnd(r);
          }
          if (!r.ended || RUNS.has(r.id)) {
            const hit = checkCat(`run_not_cleaned_after_end :: step=${i} kind=${op.kind} run=${r.id}`);
            if (hit) return hit;
          }
        }
      } else if (op.op === "setPermMode") {
        const preModes = new Map(realRuns.filter((r) => !r.ended).map((r) => [r.id, r.permMode]));
        const isPermissive = (m) => m === "bypassPermissions" || m === "acceptEdits" || m === "auto";
        Q.setPermMode(op.mode, { persist: false });
        for (const r of realRuns) {
          if (r.ended) continue;
          const isRestricted = !!(r.unattended || (r.auto && r.auto !== "bg"));
          if (isRestricted && !isPermissive(preModes.get(r.id) || "default") && isPermissive(r.permMode)) {
            const hit = checkCat(`setPermMode_escalated_restricted_run :: step=${i} run=${r.id} mode=${r.permMode}`);
            if (hit) return hit;
          }
        }
      } else if (op.op === "runEmit") {
        const r = realRuns.find((x) => !x.ended);
        if (r) {
          let ev;
          if (op.evType === "run_start") ev = { type: "run_start", text: "hi" };
          else if (op.evType === "phase") ev = { type: "phase", phase: "boot" };
          else if (op.evType === "init") ev = { type: "init", permissionMode: r.permMode };
          else if (op.evType === "delta" || op.evType === "text_delta") ev = { type: op.evType, text: op.huge ? "x".repeat(200000) : "abc" };
          else if (op.evType === "usage") ev = { type: "usage", contextTokens: 1000 };
          else if (op.evType === "run_tokens") ev = { type: "run_tokens", out: i * 10 };
          else if (op.evType === "tool_use") ev = { type: "tool_use", id: op.toolId, name: op.side ? "Bash" : "Read", input: { command: "ls" } };
          else if (op.evType === "tool_update") ev = { type: "tool_update", id: op.toolId, output: op.huge ? "o".repeat(260000) : "part" };
          else ev = { type: "tool_result", id: op.toolId, ok: true, text: "done" };
          const hadStart = r.log.some((e) => e.type === "run_start");
          const hadInit = r.log.some((e) => e.type === "init");
          Q.runEmit(r, ev);
          Q.flushPend(r);
          // Verify pinned events preserved & indexes consistent
          if (hadStart && !r.log.some((e) => e.type === "run_start")) {
            const hit = checkCat(`runlog_dropped_run_start :: step=${i}`);
            if (hit) return hit;
          }
          if (hadInit && !r.log.some((e) => e.type === "init")) {
            const hit = checkCat(`runlog_dropped_init :: step=${i}`);
            if (hit) return hit;
          }
          if (r.tokAt != null && (r.tokAt < 0 || r.tokAt >= r.log.length || r.log[r.tokAt]?.type !== "run_tokens")) {
            const hit = checkCat(`runlog_corrupt_tokAt :: step=${i} tokAt=${r.tokAt} len=${r.log.length}`);
            if (hit) return hit;
          }
          if (r._toolUpdIdx) {
            for (const [tid, idx] of r._toolUpdIdx.entries()) {
              const e = r.log[idx];
              if (!e || e.type !== "tool_update" || e.id !== tid) {
                const hit = checkCat(`runlog_corrupt_toolUpdIdx :: step=${i} tid=${tid} idx=${idx}`);
                if (hit) return hit;
              }
            }
          }
        }
      } else if (op.op === "queueMut") {
        if (Q.QUEUE.length) {
          const target = Q.QUEUE[op.idx % Q.QUEUE.length];
          if (op.act === "remove") await callRoute(Q.routeQueue, "POST", "/api/queue/remove", { id: target.id });
          else if (op.act === "edit") await callRoute(Q.routeQueue, "POST", "/api/queue/edit", { id: target.id, text: op.text });
          else await callRoute(Q.routeQueue, "POST", "/api/queue/clear", { ids: [target.id] });
        }
      } else if (op.op === "chatIdem") {
        const body = {
          message: op.msg,
          ...(op.sid ? { sessionId: op.sid } : {}),
          ...(op.mode ? { mode: op.mode } : {}),
          idem: op.key,
        };
        const sig = JSON.stringify([body.message, body.sessionId || "", "", "", body.mode || ""]);
        const res = await callRoute(Q.routeQueue, "POST", "/api/chat", body);
        if (idemSeen.has(op.key)) {
          const prev = idemSeen.get(op.key);
          if (prev.sig !== sig) {
            if (res.status !== 409) {
              const hit = checkCat(`idem_conflict_not_409 :: step=${i} status=${res.status} key=${op.key}`);
              if (hit) return hit;
            }
          } else if (res.status === 200 && (!res.json?.duplicate || res.json?.id !== prev.id)) {
            const hit = checkCat(`idem_replay_not_deduped :: step=${i} prev=${prev.id} got=${res.json?.id} dup=${res.json?.duplicate}`);
            if (hit) return hit;
          }
        } else if (res.status === 200 && res.json?.id) {
          idemSeen.set(op.key, { sig, id: res.json.id });
        }
      } else if (op.op === "checkPumpBlocked") {
        // Verify runnableQueueCount() matches independent lane calculation (and is side-effect-free!)
        const expectedLanes = new Set();
        for (const q of Q.QUEUE) {
          if (q.held) continue;
          const lane = Q.laneOfItem(q), sid = Q.sidForItem(q), key = sid || lane;
          const blocked = realRuns.some((r) => !r.ended && (r.lane === lane || (sid && r.sessionId === sid)));
          if (!blocked) expectedLanes.add(key);
        }
        const got = Q.runnableQueueCount();
        if (got !== expectedLanes.size) {
          const hit = checkCat(`runnableQueueCount_mismatch :: step=${i} got=${got} want=${expectedLanes.size}`);
          if (hit) return hit;
        }
      }

      // Global queue invariants after EVERY step
      // A: No two active runs share a sessionId or lane
      const activeSids = new Set();
      const activeLanes = new Set();
      for (const r of RUNS.values()) {
        if (r.ended) {
          const hit = checkCat(`ended_run_still_in_RUNS :: step=${i} id=${r.id}`);
          if (hit) return hit;
        }
        if (r.sessionId) {
          if (activeSids.has(r.sessionId)) {
            const hit = checkCat(`duplicate_active_session_run :: step=${i} sid=${r.sessionId}`);
            if (hit) return hit;
          }
          activeSids.add(r.sessionId);
        }
        if (r.lane) {
          if (activeLanes.has(r.lane)) {
            const hit = checkCat(`duplicate_active_lane_run :: step=${i} lane=${r.lane}`);
            if (hit) return hit;
          }
          activeLanes.add(r.lane);
        }
      }
      // B: Unique IDs in QUEUE
      const qIds = new Set();
      for (const q of Q.QUEUE) {
        if (qIds.has(q.id)) {
          const hit = checkCat(`duplicate_queue_id :: step=${i} id=${q.id}`);
          if (hit) return hit;
        }
        qIds.add(q.id);
      }
      // C: IDEM bounded <= 200
      if (Q.IDEM.size > 200) {
        const hit = checkCat(`idem_exceeded_200 :: step=${i} size=${Q.IDEM.size}`);
        if (hit) return hit;
      }
    }
    return null;
  } catch (ex) {
    const msg = `queue_exception_${ex?.name || "Error"} :: ${ex?.message || ex}`;
    return checkCat(msg);
  } finally {
    const idx = Q.START_GUARDS.indexOf(pumpTrap);
    if (idx >= 0) Q.START_GUARDS.splice(idx, 1);
    for (const id of blockers) RUNS.delete(id);
    resetQueueEnv();
  }
}

async function testQueueSuite(report, baseSeed, trials, stepsPerTrial) {
  const propName = "queue_stateful_stress";
  const categories = [
    "restricted_run_accepted_inject",
    "restricted_item_was_injected",
    "promote_injected_into_restricted",
    "promote_injected_restricted_item",
    "holdLane_missed_item",
    "run_not_cleaned_after_end",
    "setPermMode_escalated_restricted_run",
    "runlog_dropped_run_start",
    "runlog_dropped_init",
    "runlog_corrupt_tokAt",
    "runlog_corrupt_toolUpdIdx",
    "idem_conflict_not_409",
    "idem_replay_not_deduped",
    "runnableQueueCount_mismatch",
    "ended_run_still_in_RUNS",
    "duplicate_active_session_run",
    "duplicate_active_lane_run",
    "duplicate_queue_id",
    "idem_exceeded_200",
  ];
  let totalSteps = 0;

  for (let t = 0; t < trials; t++) {
    const seed = baseSeed + t;
    const rng = new Rng(seed);
    const ops = genQueueOps(rng, stepsPerTrial);
    totalSteps += ops.length;

    const anyErr = await runQueueSequence(ops, null);
    if (anyErr) {
      const cat = categoryOf(anyErr);
      const key = `${propName}:${cat}`;
      if (!report.hasFailureKey(key)) {
        const shrunk = await shrinkAsync(ops, (seq) => runQueueSequence(seq, cat), cat);
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed,
          origSteps: ops.length,
          shrunkSteps: shrunk.length,
          message: await runQueueSequence(shrunk, cat),
          shrunkTrace: shrunk.map((o) => JSON.stringify(o)),
        });
      }
    }
    for (const cat of categories) {
      const key = `${propName}:${cat}`;
      if (report.hasFailureKey(key)) continue;
      if (anyErr && categoryOf(anyErr) === cat) continue;
      // Only re-run if anyErr occurred on another category (could mask this category)
      if (!anyErr) continue;
      const err = await runQueueSequence(ops, cat);
      if (err) {
        const shrunk = await shrinkAsync(ops, (seq) => runQueueSequence(seq, cat), cat);
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed,
          origSteps: ops.length,
          shrunkSteps: shrunk.length,
          message: await runQueueSequence(shrunk, cat),
          shrunkTrace: shrunk.map((o) => JSON.stringify(o)),
        });
      }
    }
  }

  // Dedicated Queue-CE4 + 32MB run.log trim stress (fast: 200 x 200KB = 40MB triggers trim!)
  {
    resetQueueEnv();
    const r = { id: "r-trim", sessionId: "s-trim", lane: "s:s-trim", log: [], logBytes: 0, ended: false };
    Q.runEmit(r, { type: "run_start", text: "go" });
    Q.runEmit(r, { type: "phase", phase: "boot" });
    Q.runEmit(r, { type: "init", permissionMode: "default" });
    Q.runEmit(r, { type: "run_tokens", out: 1 });
    for (let k = 0; k < 210; k++) {
      Q.runEmit(r, { type: "tool_update", id: "tu-" + k, output: "x".repeat(90000) });
      Q.flushPend(r);
    }
    Q.flushPend(r);
    totalSteps += 214;
    if (!r.log.some((e) => e.type === "run_start") || !r.log.some((e) => e.type === "init")) {
      report.recordFailure(`${propName}:trim_32mb_dropped_pinned`, {
        property: propName, category: "trim_32mb_dropped_pinned", seed: baseSeed, origSteps: 214, shrunkSteps: 214,
        message: `run_start or init dropped during 32MB trim (len=${r.log.length})`, shrunkTrace: ["210x 90KB tool_update"],
      });
    }
    if (r.logBytes > (32 << 20)) {
      report.recordFailure(`${propName}:trim_32mb_exceeded_cap`, {
        property: propName, category: "trim_32mb_exceeded_cap", seed: baseSeed, origSteps: 214, shrunkSteps: 214,
        message: `logBytes=${r.logBytes} > 32MB`, shrunkTrace: ["210x 90KB tool_update"],
      });
    }
    if (r._toolUpdIdx) {
      for (const [tid, idx] of r._toolUpdIdx.entries()) {
        if (r.log[idx]?.type !== "tool_update" || r.log[idx]?.id !== tid) {
          report.recordFailure(`${propName}:trim_32mb_corrupt_index`, {
            property: propName, category: "trim_32mb_corrupt_index", seed: baseSeed, origSteps: 214, shrunkSteps: 214,
            message: `index mismatch tid=${tid} idx=${idx}`, shrunkTrace: ["210x 90KB tool_update"],
          });
          break;
        }
      }
    }
    resetQueueEnv();
  }

  report.recordRun(trials + 1, totalSteps);
}

// ═════════════════════════════════════════════════════════════════════════
// SUITE 2: gateway/gw/bus.mjs
// ═════════════════════════════════════════════════════════════════════════

function makeMockRes({ slow = false, autoDrain = true } = {}) {
  const ee = new EventEmitter();
  const chunks = [];
  const res = Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead() {},
    setHeader() {},
    write(chunk) {
      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk));
      chunks.push(buf.toString("utf8"));
      if (slow) {
        this.writableLength += buf.length;
        if (autoDrain) {
          queueMicrotask(() => {
            if (!this.destroyed && !this.writableEnded) {
              this.writableLength = 0;
              ee.emit("drain");
            }
          });
        }
        return false;
      }
      return true;
    },
    end(chunk) {
      if (chunk) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() {
      this.destroyed = true;
      ee.emit("close");
    },
    chunks,
  });
  return res;
}

async function testBusSuite(report, baseSeed, totalOps) {
  const propName = "bus_ring_and_clients_stress";
  const rng = new Rng(baseSeed + 100_000);
  const RING_MAX = 4000;
  const RING_BYTES = 32 * 1024 * 1024;

  // Shadow model synchronized with live BUS via onPublish
  const shadowRing = [];
  let shadowBytes = 0;
  let lastSeq = B.currentSeq();
  const seenCids = new Set();
  const webClients = [];
  const nativeClients = [];

  // Register a throwing subscriber once to verify error isolation
  let throwCount = 0;
  const unsubThrow = B.onPublish(() => {
    throwCount++;
    if (throwCount % 50 === 0) throw new Error("synthetic subscriber boom");
  });
  const unsubTrack = B.onPublish((ev, seq) => {
    if (seq !== lastSeq + 1) {
      report.recordFailure(`${propName}:seq_not_monotonic`, {
        property: propName, category: "seq_not_monotonic", seed: baseSeed, origSteps: 1, shrunkSteps: 1,
        message: `expected seq=${lastSeq + 1} got=${seq}`, shrunkTrace: [`publish(${JSON.stringify(ev)})`],
      });
    }
    lastSeq = seq;
    const line = Buffer.from(`id: ${B.BOOT}.${seq}\ndata: ${JSON.stringify(ev)}\n\n`);
    shadowRing.push({
      seq,
      type: ev?.type || "",
      globalPermMode: ev?.type === "perm_mode" && !ev?.sessionId && !ev?.runId,
      ev,
      len: line.length,
    });
    shadowBytes += line.length;
    let drop = 0;
    while (drop < shadowRing.length - 1 && (shadowRing.length - drop > RING_MAX || shadowBytes > RING_BYTES)) {
      shadowBytes -= shadowRing[drop++].len;
    }
    if (drop) shadowRing.splice(0, drop);
  });

  // Prime with a known starting watermark so our shadow ring matches real BUS.ring from startSeq onward
  const startSeq = B.currentSeq();
  let stepsDone = 0;

  try {
    for (let i = 0; i < totalOps; i++) {
      stepsDone++;
      const r = rng.nextInt(100);

      if (r < 55) {
        // Publish various events (including occasional 40KB burst to exercise byte eviction if needed)
        const k = rng.nextInt(6);
        let ev;
        if (k === 0) ev = { type: "delta", text: "d" + i, runId: "r1" };
        else if (k === 1) ev = { type: "state", tick: i };
        else if (k === 2) ev = { type: "perm_mode", mode: rng.pick(["default", "plan"]) }; // unscoped global!
        else if (k === 3) ev = { type: "perm_mode", mode: "plan", sessionId: "s1", runId: "r1" }; // scoped!
        else if (k === 4) ev = { type: "tool_use", id: "t" + i, payload: rng.chance(0.03) ? "z".repeat(40000) : "small" };
        else ev = { type: "run_end", runId: "r1", i };
        B.publish(ev);
      } else if (r < 78) {
        // getBusReplay verification against shadow ring!
        const cur = B.currentSeq();
        const mode = rng.nextInt(5);
        let since, lastId;
        if (mode === 0) { since = cur; lastId = `${B.BOOT}.${since}`; }
        else if (mode === 1) { since = Math.max(startSeq, cur - rng.range(1, 30)); lastId = `${B.BOOT}.${since}`; }
        else if (mode === 2) { since = cur + rng.range(1, 5); lastId = `${B.BOOT}.${since}`; } // future seq
        else if (mode === 3) { since = -1; lastId = `wrongboot.${cur}`; }
        else { since = -1; lastId = rng.pick(["", "garbage", `${B.BOOT}.-1`, `${B.BOOT}.abc`]); }

        const rep = B.getBusReplay(lastId);
        // Only check exact shadow equivalence when since >= startSeq (where shadowRing has full history)
        if (since >= startSeq) {
          const first = shadowRing[0];
          const expResume = since >= 0 && since <= cur && (since === cur || (!!first && first.seq <= since + 1));
          if (rep.resume !== expResume) {
            report.recordFailure(`${propName}:replay_resume_mismatch`, {
              property: propName, category: "replay_resume_mismatch", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
              message: `since=${since} cur=${cur} first=${first?.seq} got=${rep.resume} want=${expResume}`,
              shrunkTrace: [`getBusReplay("${lastId}")`],
            });
          }
          if (expResume) {
            const expectedSeqs = shadowRing
              .filter((x) => x.seq > since && x.type !== "state" && !x.globalPermMode)
              .map((x) => x.seq);
            const gotSeqs = rep.catchupEvents.map((x) => x.seq);
            if (gotSeqs.length !== expectedSeqs.length || gotSeqs.some((s, idx) => s !== expectedSeqs[idx])) {
              report.recordFailure(`${propName}:replay_catchup_mismatch`, {
                property: propName, category: "replay_catchup_mismatch", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
                message: `since=${since} cur=${cur} gotLen=${gotSeqs.length} wantLen=${expectedSeqs.length}`,
                shrunkTrace: [`getBusReplay("${lastId}")`],
              });
            }
            // Bus-CE1: catchup must NEVER contain state or unscoped perm_mode
            for (const c of rep.catchupEvents) {
              if (c.ev?.type === "state" || (c.ev?.type === "perm_mode" && !c.ev?.sessionId && !c.ev?.runId)) {
                report.recordFailure(`${propName}:bus_ce1_leaked_state_or_global_perm`, {
                  property: propName, category: "bus_ce1_leaked_state_or_global_perm", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
                  message: `leaked ${JSON.stringify(c.ev)} at seq=${c.seq}`,
                  shrunkTrace: [`getBusReplay("${lastId}")`],
                });
              }
            }
          }
        } else if (since === -1 && rep.resume !== false) {
          report.recordFailure(`${propName}:invalid_lastId_resumed`, {
            property: propName, category: "invalid_lastId_resumed", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
            message: `lastId="${lastId}" returned resume=true`, shrunkTrace: [`getBusReplay("${lastId}")`],
          });
        }
      } else if (r < 88) {
        // Native client register / replay / write / unregister + quota <= 8
        const act = rng.nextInt(4);
        if (act === 0 || nativeClients.length === 0) {
          const autoDrain = rng.chance(0.8);
          const res = makeMockRes({ slow: rng.chance(0.3), autoDrain });
          const cid = B.registerNativeClient(res);
          if (seenCids.has(cid)) {
            report.recordFailure(`${propName}:cid_collision`, {
              property: propName, category: "cid_collision", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
              message: `duplicate cid=${cid}`, shrunkTrace: [`registerNativeClient()`],
            });
          }
          seenCids.add(cid);
          nativeClients.push({ cid, res });
          if (rng.bool()) {
            B.beginNativeReplay(res);
            B.writeNativeClient(res, `data: {"type":"hello","i":${i}}\n\n`);
            if (autoDrain) await B.finishNativeReplay(res);
            else B.finishNativeReplay(res).catch(() => {});
          }
        } else if (act === 1) {
          const c = rng.pick(nativeClients);
          B.writeNativeClient(c.res, `data: {"type":"ev","i":${i}}\n\n`);
        } else if (act === 2) {
          const idx = rng.nextInt(nativeClients.length);
          const [c] = nativeClients.splice(idx, 1);
          B.unregisterNativeClient(c.res);
          c.res.destroy();
        } else {
          // Ping a native client
          const c = rng.pick(nativeClients);
          const ping = await callRoute(B.routeBus, "GET", `/api/bus/ping?cid=${encodeURIComponent(c.cid)}&n=${rng.pick([0, 1, -5, "NaN", "1e30"])}`);
          if (ping.status !== 200 || typeof ping.json?.attached !== "boolean") {
            report.recordFailure(`${propName}:ping_invalid_response`, {
              property: propName, category: "ping_invalid_response", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
              message: `status=${ping.status} body=${ping.raw}`, shrunkTrace: [`GET /api/bus/ping?cid=${c.cid}`],
            });
          }
        }
        if (B.nativeClientCount() > 8) {
          report.recordFailure(`${propName}:native_clients_exceeded_8`, {
            property: propName, category: "native_clients_exceeded_8", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
            message: `count=${B.nativeClientCount()}`, shrunkTrace: ["registerNativeClient"],
          });
        }
      } else {
        // WebView SSE /api/events connect / disconnect / eviction
        if (webClients.length < 36 && rng.chance(0.65)) {
          const req = Object.assign(new EventEmitter(), { method: "GET", headers: {} });
          const res = makeMockRes({ slow: rng.chance(0.2), autoDrain: true });
          const url = rng.bool() ? `/api/events?since=${B.BOOT}.${Math.max(0, B.currentSeq() - 2)}` : "/api/events";
          await B.routeBus(req, res, new URL("http://pbt.invalid" + url), "/api/events");
          if (res.__cid) {
            if (seenCids.has(res.__cid)) {
              report.recordFailure(`${propName}:cid_collision`, {
                property: propName, category: "cid_collision", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
                message: `duplicate cid=${res.__cid}`, shrunkTrace: [`GET ${url}`],
              });
            }
            seenCids.add(res.__cid);
          }
          webClients.push({ req, res });
        } else if (webClients.length > 0) {
          const idx = rng.nextInt(webClients.length);
          const [c] = webClients.splice(idx, 1);
          c.res.destroy();
        }
      }
    }

    // Verify ring rollover (> 4000 events) explicitly if not yet rolled over
    const preRoll = B.currentSeq();
    for (let k = 0; k < 4050; k++) {
      B.publish({ type: "delta", text: "r" + k });
      stepsDone++;
    }
    const oldRep = B.getBusReplay(`${B.BOOT}.${preRoll}`);
    if (oldRep.resume !== false) {
      report.recordFailure(`${propName}:evicted_seq_still_resumed`, {
        property: propName, category: "evicted_seq_still_resumed", seed: baseSeed, origSteps: 4050, shrunkSteps: 4050,
        message: `seq=${preRoll} after +4050 events still returned resume=true`, shrunkTrace: ["4050x publish", `getBusReplay(${B.BOOT}.${preRoll})`],
      });
    }
    const edgeSeq = B.currentSeq() - 4000;
    const edgeRep = B.getBusReplay(`${B.BOOT}.${edgeSeq}`);
    if (edgeRep.resume !== true || edgeRep.catchupEvents.length !== 4000) {
      report.recordFailure(`${propName}:exact_ring_edge_mismatch`, {
        property: propName, category: "exact_ring_edge_mismatch", seed: baseSeed, origSteps: 4050, shrunkSteps: 1,
        message: `at exact edge seq=${edgeSeq}, resume=${edgeRep.resume} catchupLen=${edgeRep.catchupEvents.length}`,
        shrunkTrace: [`getBusReplay(${B.BOOT}.${edgeSeq})`],
      });
    }
    // Backpressure eviction & concurrent native replay ordering stress
    {
      // 1) Slow client exceeding LIVE_MAX (8MB) MUST be dropped & destroyed cleanly
      const slowRes = makeMockRes({ slow: true, autoDrain: false });
      const slowCid = B.registerNativeClient(slowRes);
      const chunk512k = Buffer.alloc(512 * 1024, "a");
      for (let k = 0; k < 20; k++) {
        B.writeNativeClient(slowRes, chunk512k);
        stepsDone++;
      }
      const pingSlow = await callRoute(B.routeBus, "GET", `/api/bus/ping?cid=${encodeURIComponent(slowCid)}&n=1`);
      if (!slowRes.destroyed || pingSlow.json?.attached !== false) {
        report.recordFailure(`${propName}:slow_client_not_evicted_at_LIVE_MAX`, {
          property: propName, category: "slow_client_not_evicted_at_LIVE_MAX", seed: baseSeed, origSteps: 20, shrunkSteps: 20,
          message: `destroyed=${slowRes.destroyed} attached=${pingSlow.json?.attached}`, shrunkTrace: ["20x 512KB writeNativeClient on non-draining client"],
        });
      }
      B.unregisterNativeClient(slowRes);

      // 2) Healthy draining native client under beginNativeReplay -> interleaved writes -> finishNativeReplay preserves exact FIFO order
      const okRes = makeMockRes({ slow: true, autoDrain: true });
      B.registerNativeClient(okRes);
      B.beginNativeReplay(okRes);
      for (let k = 0; k < 50; k++) {
        B.writeNativeClient(okRes, `data: {"seq":${k}}\n\n`);
        stepsDone++;
      }
      await B.finishNativeReplay(okRes);
      const gotSeqs = okRes.chunks.join("").match(/"seq":(\d+)/g)?.map((s) => Number(s.slice(6))) || [];
      const orderOk = gotSeqs.length === 50 && gotSeqs.every((v, idx) => v === idx);
      if (!orderOk) {
        report.recordFailure(`${propName}:native_replay_order_corrupted`, {
          property: propName, category: "native_replay_order_corrupted", seed: baseSeed, origSteps: 50, shrunkSteps: 50,
          message: `gotLen=${gotSeqs.length} sample=${JSON.stringify(gotSeqs.slice(0, 10))}`,
          shrunkTrace: ["beginNativeReplay -> 50x writeNativeClient -> finishNativeReplay"],
        });
      }
      B.unregisterNativeClient(okRes);
      okRes.destroy();
    }
  } catch (ex) {
    report.recordFailure(`${propName}:bus_exception_${ex?.name}`, {
      property: propName, category: `bus_exception_${ex?.name}`, seed: baseSeed, origSteps: stepsDone, shrunkSteps: 1,
      message: `${ex.name}: ${ex.message}`, shrunkTrace: ["bus stress loop"],
    });
  } finally {
    unsubThrow();
    unsubTrack();
    for (const c of webClients) { try { c.res.destroy(); } catch {} }
    for (const c of nativeClients) { B.unregisterNativeClient(c.res); try { c.res.destroy(); } catch {} }
  }
  report.recordRun(1, stepsDone);
}

// ── Main ─────────────────────────────────────────────────────────────────

const { seed, steps } = parseCliArgs(2026121122, 6000);
const report = new SuiteReport("Node.js: queue.mjs + bus.mjs", seed);

const qTrials = Math.max(150, Math.floor(steps / 40));
await testQueueSuite(report, seed, qTrials, 40);
await testBusSuite(report, seed, Math.max(6000, steps));

report.printSummary();
process.exit(0);
