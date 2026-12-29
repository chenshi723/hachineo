// ─────────────────────────────────────────────────────────────────────
//  queue-log.mjs —— 运行轮次增量合批、事件日志裁剪与副作用工具台账（L2 层）
// ─────────────────────────────────────────────────────────────────────
import { publish } from "./bus.mjs";

const DELTA_FLUSH_MS = 16;
const LOG_STR_MAX = 64 << 10;
const LOG_OUT_MAX = 256 << 10;
const RUN_LOG_MAX_BYTES = 32 << 20;

const SIDE_TOOLS = new Set([
  "Bash", "PowerShell", "Write", "Edit", "MultiEdit", "NotebookEdit",
  "run_command", "run_shell", "write_file", "edit_file", "replace_file_content", "multi_replace_file_content",
]);
const SIDE_KINDS = new Set(["execute", "edit", "write"]);
const SIDE_DISPLAY_RE = /^(?:run command|run shell|write file|edit file|delete file|replace file)/i;

const isSideToolEvent = (ev) => SIDE_TOOLS.has(ev.name)
  || (ev.rawName && SIDE_TOOLS.has(ev.rawName))
  || SIDE_KINDS.has(String(ev.kind || "").toLowerCase())
  || SIDE_DISPLAY_RE.test(String(ev.name || "").trim());

function sideLabel(name, input) {
  const i = input && typeof input === "object" ? input : {};
  const v = (typeof i.toolSummary === "string" && i.toolSummary.trim())
    || (typeof i.description === "string" && i.description.trim())
    || i.CommandLine || i.command || i.Path || i.TargetFile || i.file_path || i.notebook_path || "";
  const s = typeof v === "string" ? v.replace(/\s+/g, " ").trim() : "";
  return name + (s ? " " + (s.length > 80 ? s.slice(0, 80) + "…" : s) : "");
}

function noteSide(run, ev) {
  if (!ev || typeof ev !== "object") return false;
  if (ev.type === "tool_use" && ev.id && isSideToolEvent(ev)) {
    const m = (run.sideTools ||= new Map());
    m.delete(ev.id); m.set(ev.id, sideLabel(ev.name, ev.input));
    if (m.size > 50) m.delete(m.keys().next().value);
    return true;
  }
  if (ev.type === "tool_result" && ev.id && run.sideTools?.has(ev.id)) { run.sideTools.delete(ev.id); return true; }
  return false;
}

function trimInput(v, st, d = 0) {
  if (typeof v === "string") { if (v.length <= LOG_STR_MAX) return v; st.cut = true; return v.slice(0, LOG_STR_MAX) + "…"; }
  if (!v || typeof v !== "object" || d > 8) return v;
  if (Array.isArray(v)) return v.map((x) => trimInput(x, st, d + 1));
  const o = {};
  for (const k of Object.keys(v)) o[k] = trimInput(v[k], st, d + 1);
  return o;
}

function approxBytes(v, d = 0) {
  if (typeof v === "string") return v.length * 2;
  if (!v || typeof v !== "object" || d > 6) return 16;
  let n = 32;
  if (Array.isArray(v)) {
    for (let i = 0; i < v.length; i++) n += approxBytes(v[i], d + 1);
    return n;
  }
  for (const k of Object.keys(v)) n += k.length * 2 + approxBytes(v[k], d + 1);
  return n;
}

function logCopy(ev) {
  const out = { ...ev };
  if ((ev.type === "tool_use" || ev.type === "tool_update") && ev.input && typeof ev.input === "object") {
    const st = { cut: false }, input = trimInput(ev.input, st);
    if (st.cut) { out.input = input; out.inputCut = true; }
  }
  if (ev.type === "tool_update" && typeof out.output === "string" && out.output.length > LOG_OUT_MAX) {
    out.output = "…" + out.output.slice(-LOG_OUT_MAX);
  }
  return out;
}

function rebuildLogIndexes(run) {
  run.tokAt = null;
  const idx = new Map();
  let bytes = 0;
  for (let i = 0; i < run.log.length; i++) {
    const e = run.log[i];
    if (!e) continue;
    bytes += approxBytes(e);
    if (e.type === "run_tokens") run.tokAt = i;
    else if (e.type === "tool_update" && e.id) idx.set(e.id, i);
  }
  run._toolUpdIdx = idx;
  run.logBytes = bytes;
}

function trimRunLogIfNeeded(run) {
  if ((run.logBytes || 0) <= RUN_LOG_MAX_BYTES) return;
  const target = (RUN_LOG_MAX_BYTES * 3) >> 2;
  let bytes = run.logBytes || 0;
  const kept = [];
  let dropped = 0;
  const lastIdx = run.log.length - 1;
  for (let i = 0; i < run.log.length; i++) {
    const e = run.log[i];
    const pinned = i === lastIdx || e?.type === "run_start" || e?.type === "init";
    if (!pinned && bytes > target) {
      bytes -= approxBytes(e);
      dropped++;
    } else {
      kept.push(e);
    }
  }
  if (dropped > 0) {
    run.log = kept;
    rebuildLogIndexes(run);
  }
}

function markDeltaFlushed(run, wallNow) {
  const doneAt = Date.now();
  const ts = doneAt > wallNow ? doneAt : wallNow;
  if (!(run.lastDeltaFlushAt > ts)) run.lastDeltaFlushAt = ts;
  run._lastDeltaMono = performance.now();
}

export function createQueueEventEmitter({ onSideChange }) {
  function record(run, ev) {
    const side = noteSide(run, ev);
    const last = run.log[run.log.length - 1];
    run.logBytes = run.logBytes || 0;
    if (last && last.type === ev.type && (ev.type === "delta" || ev.type === "text_delta" || ev.type === "thinking_delta")) {
      const t = String(ev.text || "");
      last.text = String(last.text || "") + t;
      run.logBytes += t.length * 2;
    } else if (last && last.type === "usage" && ev.type === "usage") {
      const next = { ...ev };
      run.logBytes += approxBytes(next) - approxBytes(last);
      run.log[run.log.length - 1] = next;
    } else if (last && last.type === "phase" && ev.type === "phase") {
      const next = { ...ev };
      run.logBytes += approxBytes(next) - approxBytes(last);
      run.log[run.log.length - 1] = next;
    } else if (ev.type === "run_tokens" && run.tokAt != null && run.log[run.tokAt]?.type === "run_tokens") {
      const next = { ...ev };
      run.logBytes += approxBytes(next) - approxBytes(run.log[run.tokAt]);
      run.log[run.tokAt] = next;
    } else if (ev.type === "tool_update" && ev.id && run._toolUpdIdx?.has(ev.id) && run.log[run._toolUpdIdx.get(ev.id)]?.type === "tool_update" && run.log[run._toolUpdIdx.get(ev.id)]?.id === ev.id) {
      const idx = run._toolUpdIdx.get(ev.id);
      const prev = run.log[idx];
      const next = logCopy(ev);
      const merged = {
        ...prev,
        ...next,
        ...(prev.input && !next.input ? { input: prev.input } : {}),
        ...(prev.output && !next.output ? { output: prev.output } : {}),
        ...(prev.inputCut || next.inputCut ? { inputCut: true } : {}),
      };
      run.logBytes += approxBytes(merged) - approxBytes(prev);
      run.log[idx] = merged;
    } else {
      const cp = logCopy(ev);
      if (ev.type === "run_tokens") run.tokAt = run.log.length;
      else if (ev.type === "tool_update" && ev.id) (run._toolUpdIdx ||= new Map()).set(ev.id, run.log.length);
      run.log.push(cp);
      run.logBytes += approxBytes(cp);
    }
    trimRunLogIfNeeded(run);
    if (side) onSideChange?.();
  }

  function flushPend(run) {
    if (run.pendTimer) { clearTimeout(run.pendTimer); run.pendTimer = null; }
    const p = run.pend; run.pend = null;
    if (p && !run.ended) {
      const now = Date.now();
      run.lastEvAt = now;
      run.lastDeltaFlushAt = now;
      run._lastDeltaMono = performance.now();
      if (run.sessionId && !p.sessionId) p.sessionId = run.sessionId;
      record(run, p);
      publish(p);
      markDeltaFlushed(run, now);
    }
  }

  function runEmit(run, ev) {
    if (run.ended || run._ending) return;
    const now = Date.now();
    run.lastEvAt = now;
    ev.runId = run.id;
    if (run.sessionId && !ev.sessionId) ev.sessionId = run.sessionId;
    if (ev.type === "delta" || ev.type === "text_delta" || ev.type === "thinking_delta") {
      const sinceFlush = now - (run.lastDeltaFlushAt || 0);
      if (!run.pend && (sinceFlush >= DELTA_FLUSH_MS || sinceFlush < 0)) {
        run.lastDeltaFlushAt = now;
        run._lastDeltaMono = performance.now();
        record(run, ev);
        publish(ev);
        markDeltaFlushed(run, now);
        return;
      }
      if (run.pend && run.pend.type === ev.type) {
        run.pend.text = (run.pend.text || "") + (ev.text || "");
        if (!run.pend.sessionId && (ev.sessionId || run.sessionId)) run.pend.sessionId = ev.sessionId || run.sessionId;
      } else {
        flushPend(run);
        if (run.ended || run._ending) return;
        let merged = false;
        for (let guard = 0; run.pend && guard < 8; guard++) {
          if (run.pend.type === ev.type) {
            run.pend.text = (run.pend.text || "") + (ev.text || "");
            if (!run.pend.sessionId && (ev.sessionId || run.sessionId)) run.pend.sessionId = ev.sessionId || run.sessionId;
            merged = true;
            break;
          }
          flushPend(run);
          if (run.ended || run._ending) return;
        }
        if (!merged) {
          if (!run.pend) {
            run.pend = { ...ev, text: ev.text || "" };
          } else {
            const fallbackEv = { ...ev, text: ev.text || "" };
            record(run, fallbackEv);
            publish(fallbackEv);
            markDeltaFlushed(run, now);
          }
        }
      }
      if (run.pend && !run.pendTimer && !run.ended && !run._ending) {
        const wallElapsed = Date.now() - (run.lastDeltaFlushAt || 0);
        const monoNow = performance.now();
        const monoElapsed = run._lastDeltaMono > 0 && run._lastDeltaMono <= monoNow ? (monoNow - run._lastDeltaMono) : wallElapsed;
        const elapsed = wallElapsed < 0 ? -1 : Math.min(wallElapsed, monoElapsed);
        const delay = elapsed < 0 ? 1 : Math.max(1, Math.min(DELTA_FLUSH_MS, Math.ceil(DELTA_FLUSH_MS - elapsed)));
        run.pendTimer = setTimeout(() => flushPend(run), delay);
        run.pendTimer.unref?.();
      }
      return;
    }
    for (let guard = 0; run.pend && guard < 8; guard++) {
      flushPend(run);
      if (run.ended || run._ending) return;
    }
    if (run.ended || run._ending) return;
    record(run, ev);
    publish(ev);
  }

  return { runEmit, flushPend };
}
