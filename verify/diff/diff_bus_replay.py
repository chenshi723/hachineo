#!/usr/bin/env python3
import argparse
import json
import os
import subprocess
import sys
from collections import defaultdict

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DIFF_DIR = os.path.join(ROOT, "verify", "diff")
SCRATCH = os.environ.get("VERIFY_SCRATCH") or os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache"), "hachineo-verify", "diff")
DATA_DIR = os.path.join(SCRATCH, "data")
os.makedirs(DATA_DIR, exist_ok=True)

def parse_args():
    ap = argparse.ArgumentParser(description="BusReplay Lean 4 <-> bus.mjs differential verifier")
    ap.add_argument("--strict", action="store_true", help="Exit 1 on any divergence or invariant failure")
    ap.add_argument("--strict-all", action="store_true", help="Exit 1 on any divergence (same as --strict for aligned pair)")
    return ap.parse_args()

def main():
    args = parse_args()
    in_path = os.path.join(DATA_DIR, "bus_replay.in")
    prod_out = os.path.join(DATA_DIR, "bus_replay.prod.out")
    lean_out = os.path.join(DATA_DIR, "bus_replay.lean.out")
    meta_path = os.path.join(DATA_DIR, "bus_replay.meta.json")

    home_dir = os.path.join(SCRATCH, "bus_env", "home")
    ws_dir = os.path.join(SCRATCH, "bus_env", "ws")
    os.makedirs(home_dir, exist_ok=True)
    os.makedirs(ws_dir, exist_ok=True)

    node_env = os.environ.copy()
    node_env["CCAPP_TEST"] = "1"
    node_env["CCAPP_HOME"] = home_dir
    node_env["CCAPP_WORKSPACE"] = ws_dir
    subprocess.run(["node", os.path.join(DIFF_DIR, "driver_bus.mjs"), in_path, prod_out, meta_path], check=True, env=node_env)

    lean_libdir = subprocess.check_output(["lean", "--print-libdir"], text=True).strip()
    lean_env = os.environ.copy()
    lean_env["LEAN_PATH"] = f"{SCRATCH}/olean:{lean_libdir}"
    subprocess.run(["lean", "--run", os.path.join(DIFF_DIR, "oracle_bus_replay.lean"), in_path, lean_out], check=True, env=lean_env)

    with open(meta_path, encoding="utf-8") as f: meta = json.load(f)
    with open(lean_out, encoding="utf-8") as f: l_lines = f.read().splitlines()
    with open(prod_out, encoding="utf-8") as f: p_lines = f.read().splitlines()

    labels = meta["labels"]
    assert len(l_lines) == len(labels), f"lean {len(l_lines)} vs {len(labels)}"
    assert len(p_lines) == len(labels), f"node {len(p_lines)} vs {len(labels)}"

    by_phase = defaultdict(lambda: [0, 0])
    diffs = defaultdict(list)
    quota_exact_counts = [0, 0]

    for lbl, lv, pv in zip(labels, l_lines, p_lines):
        phase = lbl.split(":", 1)[0]
        by_phase[phase][0] += 1
        if phase == "QUOTA":
            # Compare quota counts separately from CID syntax (-n- vs -w/-n)
            lp = lv.split("|")
            pp = pv.split("|")
            quota_exact_counts[0] += 1
            if lp[:2] == pp[:2]:
                quota_exact_counts[1] += 1
                by_phase[phase][1] += 1
            else:
                diffs[phase].append((lbl, lv, pv))
        else:
            if lv == pv:
                by_phase[phase][1] += 1
            else:
                diffs[phase].append((lbl, lv, pv))

    tot = len(labels)
    ok = sum(v[1] for v in by_phase.values())
    print("=== BusReplay Differential Summary ===")
    print(f"Total checked assertions: {tot}, Matched (semantic): {ok}/{tot} ({100*ok/tot:.2f}%)")
    for ph, (n, m) in sorted(by_phase.items()):
        print(f"  {ph:8s}: {m:4d}/{n:<4d} ({100*m/n:6.2f}%)")
    print(f"  CID check: web={meta['webCidCount']}, native={meta['nativeCidCount']}, collisions={meta['cidCollisions']} (bus.mjs uses '-n-' vs '-', Lean fixedCid uses '-n' vs '-w')")
    print(f"  CE-3a live drain inflight+qb cap: pingQueued={meta['ce3aPingQueued']} (expected >= 62914560), destroyed={meta['ce3aDestroyed']} (expected True)")
    for ph, items in sorted(diffs.items()):
        print(f"  [DIFF] {ph} (count={len(items)})")
        for lbl, lv, pv in items[:6]:
            print(f"    ex={lbl}")
            print(f"      lean={lv[:180]!r}")
            print(f"      node={pv[:180]!r}")

    total_diffs = sum(len(v) for v in diffs.values())
    reasons = []
    if total_diffs > 0:
        reasons.append(f"diffs={total_diffs}")
    if meta.get("cidCollisions") != 0:
        reasons.append(f"cidCollisions={meta.get('cidCollisions')}")
    if not meta.get("ce3aDestroyed"):
        reasons.append(f"ce3aDestroyed={meta.get('ce3aDestroyed')}")
    if (meta.get("ce3aPingQueued") or 0) < 62914560:
        reasons.append(f"ce3aPingQueued={meta.get('ce3aPingQueued')}<62914560")

    if not reasons:
        print("STATUS: ALIGNED_PASS")
    else:
        print(f"STATUS: DIVERGENCE_FAIL ({', '.join(reasons)})")
        if args.strict or args.strict_all:
            sys.exit(1)

if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:
        print(f"TOOL_ERROR: {type(e).__name__}: {e}", file=sys.stderr)
        sys.exit(2)
