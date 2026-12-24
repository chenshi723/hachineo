#!/usr/bin/env python3
import argparse
import os
import random
import subprocess
import sys
from collections import defaultdict

BASELINE_SPEC = "formal/PermModeScopeTracker.lean@v0.2.16"
BASELINE_CORE_DIFFS = 1440
BASELINE_FULL_DIFFS = 143
BASELINE_TOTAL_DIFFS = BASELINE_CORE_DIFFS + BASELINE_FULL_DIFFS

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DIFF_DIR = os.path.join(ROOT, "verify", "diff")
SCRATCH = os.environ.get("VERIFY_SCRATCH") or os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache"), "hachineo-verify", "diff")
DATA_DIR = os.path.join(SCRATCH, "data")
os.makedirs(DATA_DIR, exist_ok=True)

def esc(s):
    out = []
    for ch in s:
        cp = ord(ch)
        if ch == '%' or cp < 32 or cp >= 127:
            out.append(f"%{cp:x};")
        else:
            out.append(ch)
    return "".join(out)

MODES = ["default", "plan", "acceptEdits", "bypassPermissions", "auto", "", "   ", "  plan\t\n ", "\x00plan", "\u00a0plan"]
SIDS = ["", "s1", "s2", "s3"]
RIDS = ["", "r1", "r2", "r3", "r-sched"]

def run_pair(suite_name, traces):
    in_path = os.path.join(DATA_DIR, f"perm_mode_{suite_name}.in")
    lean_out_path = os.path.join(DATA_DIR, f"perm_mode_{suite_name}.lean.out")
    prod_out_path = os.path.join(DATA_DIR, f"perm_mode_{suite_name}.prod.out")

    # Map each emitted output line index back to (trace_idx, step_idx, trace_cmds)
    out_meta = []
    lines = []
    for ti, (label, cmds) in enumerate(traces):
        lines.append("RESET")
        for si, cmd in enumerate(cmds):
            lines.append(cmd)
            op = cmd.split("\t", 1)[0]
            if op in ("PERM_EVENT", "Q_GLOBAL", "Q_EFF", "Q_EFF_RUN"):
                out_meta.append((ti, label, si, cmds[:si + 1]))

    with open(in_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

    lean_libdir = subprocess.check_output(["lean", "--print-libdir"], text=True).strip()
    env = os.environ.copy()
    env["LEAN_PATH"] = f"{SCRATCH}/olean:{lean_libdir}"

    subprocess.run(["lean", "--run", os.path.join(DIFF_DIR, "oracle_perm_mode.lean"), in_path, lean_out_path], check=True, env=env)
    subprocess.run(["java", "-cp", f"{SCRATCH}/jclasses", "PermModeDriver", in_path, prod_out_path], check=True)

    with open(lean_out_path, encoding="utf-8") as f:
        lean_lines = [l.rstrip("\n") for l in f if l.rstrip("\n") != "" or True]
    with open(prod_out_path, encoding="utf-8") as f:
        prod_lines = [l.rstrip("\n") for l in f if l.rstrip("\n") != "" or True]
    # Trim single trailing empty line if present
    if lean_lines and lean_lines[-1] == "": lean_lines.pop()
    if prod_lines and prod_lines[-1] == "": prod_lines.pop()

    assert len(lean_lines) == len(out_meta), f"Lean output count mismatch: {len(lean_lines)} vs {len(out_meta)}"
    assert len(prod_lines) == len(out_meta), f"Java output count mismatch: {len(prod_lines)} vs {len(out_meta)}"

    total_queries = len(out_meta)
    trace_mismatches = set()
    query_mismatches = 0
    examples = {}
    for i, (lv, pv) in enumerate(zip(lean_lines, prod_lines)):
        if lv != pv:
            query_mismatches += 1
            ti, label, si, prefix = out_meta[i]
            trace_mismatches.add(ti)
            op = prefix[-1].split("\t", 1)[0]
            # Categorize roughly by trace ops
            has_hello = any(c.startswith("SNAP_HELLO\t1") for c in prefix)
            has_glob_pm = any(c.startswith("PERM_EVENT\t") and c.split("\t")[2] == "" and c.split("\t")[3] == "" for c in prefix)
            has_multi_lg = sum(1 for c in prefix if c.startswith("LOCAL_GLOBAL\t")) >= 2
            sig = f"{label.split(':')[0]}|op={op}|hello={has_hello}|globPM={has_glob_pm}|multiLG={has_multi_lg}"
            if sig not in examples or len(prefix) < len(examples[sig]["prefix"]):
                examples[sig] = {"trace_idx": ti, "label": label, "lean": lv, "java": pv, "prefix": prefix}

    print(f"=== PermModeScopeTracker [{suite_name}] ===")
    print(f"Traces: {len(traces)}, Matched traces: {len(traces) - len(trace_mismatches)}/{len(traces)} ({100*(len(traces)-len(trace_mismatches))/len(traces):.2f}%)")
    print(f"Queries/Events: {total_queries}, Matched: {total_queries - query_mismatches}/{total_queries} ({100*(total_queries-query_mismatches)/total_queries:.2f}%)")
    for sig, ex in sorted(examples.items()):
        print(f"  [DIFF] sig={sig} label={ex['label']} lean={ex['lean']!r} java={ex['java']!r}")
        for c in ex["prefix"]:
            print(f"     {c}")
    return total_queries, query_mismatches, examples

def gen_core_traces(rng, n_traces=2500):
    traces = []
    # Targeted edge cases first
    # Edge 1: A -> B -> A -> C pending toggle then stale snapshot A
    traces.append(("edge_ABAC_toggle", [
        "SNAP_STATE\tdefault",
        "LOCAL_GLOBAL\tplan",
        "LOCAL_GLOBAL\tdefault",
        "LOCAL_GLOBAL\tbypassPermissions",
        "SNAP_STATE\tdefault",
        "Q_GLOBAL",
    ]))
    # Edge 2: Stale snapshots during normal switch with active scheduled run
    traces.append(("edge_stale_sched", [
        "SNAP_STATE\tdefault",
        "SYNC_RUNS\tr-sched,s1,default",
        "LOCAL_GLOBAL\tbypassPermissions",
        "SNAP_STATE\tdefault",
        "SYNC_RUNS\tr-sched,s1,default",
        "Q_EFF_RUN\ts1\t1\tr-sched\ts1\tdefault\tr-sched",
        "SNAP_STATE\tbypassPermissions",
        "SYNC_RUNS\tr-sched,s1,default",
        "Q_EFF_RUN\ts1\t1\tr-sched\ts1\tdefault\tr-sched",
    ]))
    # Edge 3: Whitespace & control char trimming
    for idx, m in enumerate(["", "   ", "\t\n\r ", "\x00", " \x1fplan\x00 ", "\u00a0plan", "plan\u00a0"]):
        traces.append((f"edge_trim_{idx}", [
            f"APPLY_GLOBAL\t{esc(m)}",
            "Q_GLOBAL",
            f"LOCAL_GLOBAL\t{esc(m)}",
            "Q_GLOBAL",
            f"SNAP_STATE\t{esc(m)}",
            "Q_GLOBAL",
        ]))
    # Edge 4: null vs "" trackedRunId in blank chat
    traces.append(("edge_blank_tracked", [
        "PERM_EVENT\tplan\t\tr1\t\tr1\t",
        "Q_EFF_RUN\t\t0\t\t\t\tNULL",
        "Q_EFF_RUN\t\t0\t\t\t\t",
        "Q_EFF_RUN\t\t0\t\t\t\tr1",
        "RUN_ENDED\tr1\t",
        "Q_EFF_RUN\t\t0\t\t\t\tNULL",
    ]))
    # Edge 5: Scoped perm_mode event with whitespace-only mode
    traces.append(("edge_scoped_ws", [
        "PERM_EVENT\t   \ts1\tr1\ts1\tr1\tr1",
        "Q_EFF\ts1\tr1",
        "Q_EFF_RUN\ts1\t1\tr1\ts1\tdefault\tr1",
    ]))

    # Randomized core traces (using FixedState operations; scoped PERM_EVENT only)
    for i in range(n_traces):
        cmds = []
        steps = rng.randint(6, 20)
        for _ in range(steps):
            r = rng.random()
            if r < 0.12:
                cmds.append(f"APPLY_GLOBAL\t{esc(rng.choice(MODES))}")
            elif r < 0.28:
                cmds.append(f"LOCAL_GLOBAL\t{esc(rng.choice(MODES))}")
            elif r < 0.44:
                cmds.append(f"SNAP_STATE\t{esc(rng.choice(MODES))}")
            elif r < 0.56:
                # Scoped perm_mode event (at least one of evSid or evRunId non-empty)
                evSid = rng.choice(SIDS)
                evRun = rng.choice(RIDS)
                if evSid == "" and evRun == "":
                    evSid = "s1"
                cmds.append("\t".join([
                    "PERM_EVENT", esc(rng.choice(MODES)), esc(evSid), esc(evRun),
                    esc(rng.choice(SIDS)), esc(rng.choice(RIDS)), esc(rng.choice(RIDS))
                ]))
            elif r < 0.70:
                n_runs = rng.randint(0, 3)
                items = []
                for _k in range(n_runs):
                    items.append(f"{esc(rng.choice(RIDS))},{esc(rng.choice(SIDS))},{esc(rng.choice(MODES[:6]))}")
                cmds.append("SYNC_RUNS\t" + (";".join(items) if items else "EMPTY"))
            elif r < 0.80:
                cmds.append(f"RUN_ENDED\t{esc(rng.choice(RIDS))}\t{esc(rng.choice(SIDS))}")
            elif r < 0.88:
                cmds.append(f"SESSION_GONE\t{esc(rng.choice(SIDS))}")
            else:
                # Query mid-trace
                cmds.append("Q_GLOBAL")
                cmds.append(f"Q_EFF\t{esc(rng.choice(SIDS))}\t{esc(rng.choice(RIDS))}")
                has_ar = "1" if rng.random() < 0.7 else "0"
                trk = "NULL" if rng.random() < 0.35 else esc(rng.choice(RIDS))
                cmds.append("\t".join([
                    "Q_EFF_RUN", esc(rng.choice(SIDS)), has_ar,
                    esc(rng.choice(RIDS)), esc(rng.choice(SIDS)), esc(rng.choice(MODES[:6])), trk
                ]))
        # Final queries on all sessions/runs
        cmds.append("Q_GLOBAL")
        for sid in ["", "s1", "s2"]:
            rid = rng.choice(["r1", "r-sched"])
            cmds.append(f"Q_EFF\t{sid}\t{rid}")
            cmds.append(f"Q_EFF_RUN\t{sid}\t1\t{rid}\t{sid}\tdefault\tNULL")
        traces.append((f"rand_core:{i}", cmds))
    return traces

def gen_full_api_traces(rng, n_traces=500):
    traces = []
    # CE-2 check: reselect confirmed global mode via global PermModeChanged
    traces.append(("ce2_global_pm", [
        "SNAP_STATE\tdefault",
        "PERM_EVENT\tplan\ts1\t\ts1\t\t",
        "PERM_EVENT\tdefault\t\t\ts1\t\t",
        "Q_EFF_RUN\ts1\t0\t\t\t\t",
    ]))
    # CE-2 whitespace global PermModeChanged
    traces.append(("ce2_global_pm_ws", [
        "PERM_EVENT\t   \t\t\ts1\t\t",
        "Q_GLOBAL",
    ]))
    # CE-4 check: onSnapshotHello(true) clearing runIdToSid
    traces.append(("ce4_hello_reset", [
        "PERM_EVENT\tacceptEdits\ts1\tr1\ts1\tr1\tr1",
        "SNAP_HELLO\t1\tdefault",
        "PERM_EVENT\tplan\ts1\t\ts1\t\t",
        "Q_EFF\ts2\tr1",
    ]))
    # BoundedScopeMap >128 entries LRU eviction check
    lru_cmds = []
    for k in range(140):
        lru_cmds.append(f"PERM_EVENT\tplan\ts{k}\tr{k}\ts{k}\tr{k}\tr{k}")
    lru_cmds.append("Q_EFF\ts0\tr0")
    lru_cmds.append("Q_EFF\ts139\tr139")
    traces.append(("lru_140_entries", lru_cmds))

    for i in range(n_traces):
        cmds = []
        for _ in range(rng.randint(5, 15)):
            r = rng.random()
            if r < 0.2:
                cmds.append(f"SNAP_HELLO\t{rng.choice(['0','1'])}\t{esc(rng.choice(MODES[:6]))}")
            elif r < 0.45:
                cmds.append("\t".join([
                    "PERM_EVENT", esc(rng.choice(MODES[:7])), esc(rng.choice(SIDS)), esc(rng.choice(RIDS)),
                    esc(rng.choice(SIDS)), esc(rng.choice(RIDS)), esc(rng.choice(RIDS))
                ]))
            elif r < 0.65:
                cmds.append(f"LOCAL_GLOBAL\t{esc(rng.choice(MODES[:7]))}")
            elif r < 0.85:
                cmds.append(f"SNAP_STATE\t{esc(rng.choice(MODES[:7]))}")
            else:
                cmds.append(f"SYNC_RUNS\tr1,s1,{esc(rng.choice(MODES[:5]))};r2,s2,{esc(rng.choice(MODES[:5]))}")
        cmds.append("Q_GLOBAL")
        cmds.append("Q_EFF\ts1\tr1")
        cmds.append("Q_EFF_RUN\ts1\t1\tr1\ts1\tdefault\tr1")
        traces.append((f"rand_full:{i}", cmds))
    return traces

def parse_args():
    ap = argparse.ArgumentParser(description="PermModeScopeTracker Lean 4 <-> Java differential verifier")
    ap.add_argument("--strict", action="store_true", help="Exit 1 if divergence exceeds v0.2.16 baseline")
    ap.add_argument("--strict-all", action="store_true", help="Exit 1 on any divergence (> 0 diffs)")
    return ap.parse_args()

def main():
    args = parse_args()
    rng = random.Random(20261211)
    core_traces = gen_core_traces(rng, 2500)
    core_total, core_diffs, _ = run_pair("core_fixed", core_traces)
    full_traces = gen_full_api_traces(rng, 500)
    full_total, full_diffs, _ = run_pair("full_api_and_bounds", full_traces)

    total_queries = core_total + full_total
    total_diffs = core_diffs + full_diffs
    print(f"Baseline spec: {BASELINE_SPEC} (total_queries={total_queries}, core_diffs={core_diffs}/{BASELINE_CORE_DIFFS}, full_diffs={full_diffs}/{BASELINE_FULL_DIFFS}, total_diffs={total_diffs}/{BASELINE_TOTAL_DIFFS})")

    regressions = []
    if core_diffs > BASELINE_CORE_DIFFS:
        regressions.append(f"core_fixed={core_diffs}>{BASELINE_CORE_DIFFS}")
    if full_diffs > BASELINE_FULL_DIFFS:
        regressions.append(f"full_api_and_bounds={full_diffs}>{BASELINE_FULL_DIFFS}")
    if total_diffs > BASELINE_TOTAL_DIFFS:
        regressions.append(f"total={total_diffs}>{BASELINE_TOTAL_DIFFS}")

    if total_diffs == 0:
        print("STATUS: ALIGNED_PASS")
    elif regressions:
        print(f"STATUS: DIVERGENCE_FAIL (spec=v0.2.16, expected_diffs={BASELINE_TOTAL_DIFFS}, actual_diffs={total_diffs}, regressions={'; '.join(regressions)})")
        if args.strict or args.strict_all:
            sys.exit(1)
    elif args.strict_all:
        print(f"STATUS: DIVERGENCE_FAIL (spec=v0.2.16, expected_diffs={BASELINE_TOTAL_DIFFS}, actual_diffs={total_diffs}, strict_all=true)")
        sys.exit(1)
    else:
        print(f"STATUS: BASELINE_DRIFT (spec=v0.2.16, expected_diffs={BASELINE_TOTAL_DIFFS}, actual_diffs={total_diffs})")

if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:
        print(f"TOOL_ERROR: {type(e).__name__}: {e}", file=sys.stderr)
        sys.exit(2)
