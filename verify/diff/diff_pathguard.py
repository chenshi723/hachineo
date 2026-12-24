#!/usr/bin/env python3
import argparse
import json
import os
import random
import shutil
import subprocess
import sys
from collections import defaultdict

BASELINE_SPEC = "formal/PathGuard.lean@v0.2.16"
BASELINE_FIXED_BY_OP = {
    "BRAIN": 0,
    "EXPORT": 0,
    "HOLDS": 0,
    "SAME": 0,
    "PROTECTED": 7,
    "ZONE": 3,
}
BASELINE_FIXED_TOTAL_DIFFS = sum(BASELINE_FIXED_BY_OP.values())

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DIFF_DIR = os.path.join(ROOT, "verify", "diff")
SCRATCH = os.environ.get("VERIFY_SCRATCH") or os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache"), "hachineo-verify", "diff")
DATA_DIR = os.path.join(SCRATCH, "data")
TOPO_ROOT = os.path.join(SCRATCH, "pg_topos")
os.makedirs(DATA_DIR, exist_ok=True)

def mk(p):
    os.makedirs(p, exist_ok=True)
    return p

def touch(p, content="x"):
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8") as f:
        f.write(content)
    return p

def sym(target, link_path):
    os.makedirs(os.path.dirname(link_path), exist_ok=True)
    if os.path.lexists(link_path):
        os.unlink(link_path)
    os.symlink(target, link_path)
    return link_path

def run_worker(name, env_cfg, walk_roots, queries):
    spec_path = os.path.join(DATA_DIR, f"pg_spec_{name}.json")
    out_path = os.path.join(DATA_DIR, f"pg_res_{name}.json")
    with open(spec_path, "w", encoding="utf-8") as f:
        json.dump({"walkRoots": walk_roots, "queries": queries}, f)
    env = os.environ.copy()
    env["CCAPP_TEST"] = "1"
    for k in ("CCAPP_HOME", "CCAPP_WORKSPACE", "CCAPP_RUNTIME", "CCAPP_PREFIX", "CCAPP_DATA_DIR"):
        env.pop(k, None)
    for k, v in env_cfg.items():
        if v is not None:
            env[k] = v
    subprocess.run(
        ["node", os.path.join(DIFF_DIR, "driver_pathguard_worker.mjs"), spec_path, out_path],
        check=True, env=env
    )
    with open(out_path, encoding="utf-8") as f:
        return json.load(f)

def build_scenarios(rng):
    if os.path.exists(TOPO_ROOT):
        shutil.rmtree(TOPO_ROOT)
    os.makedirs(TOPO_ROOT, exist_ok=True)

    scenarios = []

    # Scenario 1: Standard layout + CE-2, CE-3, CE-4, CE-5A, CE-6 + randomized deep paths!
    s1 = mk(os.path.join(TOPO_ROOT, "s1"))
    s1_data = mk(os.path.join(s1, "app"))
    s1_rt = mk(os.path.join(s1_data, "files"))
    s1_home = mk(os.path.join(s1_rt, "home"))
    s1_ws = mk(os.path.join(s1_home, "workspace"))
    s1_pub = mk(os.path.join(s1, "ext", "storage", "user", "pub"))
    s1_pub_sub = mk(os.path.join(s1_pub, "proj"))
    touch(os.path.join(s1_home, "secret.txt"), "topsecret")
    touch(os.path.join(s1_ws, "code.js"), "ok")
    touch(os.path.join(s1_pub_sub, "readme.md"), "pub")
    # CE-2: symlink inside private home pointing directly to workspace
    s1_ws_link = sym(s1_ws, os.path.join(s1_home, "ws-link"))
    # CE-6: symlink inside private home pointing to deep public dir
    s1_pub_link = sym(s1_pub_sub, os.path.join(s1_home, "pub-link"))
    # CE-3: dangling symlink inside workspace pointing to nonexistent file in private home
    s1_dang_priv = sym(os.path.join(s1_home, "new_secret.json"), os.path.join(s1_ws, "dangling_to_priv"))
    s1_dang_pub = sym(os.path.join(s1_pub, "new_pub.txt"), os.path.join(s1_ws, "dangling_to_pub"))
    # CE-4: brain artifacts (valid, symlink, symlink-dir, hardlink, directory, ghost, .user_uploaded, hidden)
    s1_brain = mk(os.path.join(s1_home, ".gemini", "antigravity-cli", "brain"))
    s1_conv = mk(os.path.join(s1_brain, "conv-1"))
    s1_b_ok = touch(os.path.join(s1_conv, "report.md"), "ok")
    s1_b_up = touch(os.path.join(s1_conv, ".user_uploaded", "img.png"), "png")
    s1_b_up_leaf = os.path.join(s1_conv, ".user_uploaded")
    s1_b_sys = touch(os.path.join(s1_conv, ".system_generated", "t.jsonl"), "sys")
    s1_b_sym = sym(os.path.join(s1_home, "secret.txt"), os.path.join(s1_conv, "sym_secret.md"))
    s1_b_symdir = sym(os.path.join(s1_conv, ".system_generated"), os.path.join(s1_conv, "sym_sys"))
    s1_b_dir = mk(os.path.join(s1_conv, "scratch"))
    s1_b_ghost = os.path.join(s1_conv, "ghost.md")
    # CE-5A: exports artifacts (valid, shared, hidden, symlink, dir, ghost)
    s1_exp = mk(os.path.join(s1_home, "exports"))
    s1_e_ok = touch(os.path.join(s1_exp, "out.zip"), "zip")
    s1_e_sub_ok = touch(os.path.join(s1_exp, "sub", "chart.png"), "png")
    s1_e_shared = touch(os.path.join(s1_exp, "shared", "x.zip"), "sh")
    s1_e_hidden = touch(os.path.join(s1_exp, ".dot.zip"), "dot")
    s1_e_sym = sym(os.path.join(s1_home, "secret.txt"), os.path.join(s1_exp, "sym.zip"))
    s1_e_ghost = os.path.join(s1_exp, "ghost.zip")
    s1_e_dir = mk(os.path.join(s1_exp, "dir1"))

    s1_paths = [
        s1, s1_data, s1_rt, s1_home, s1_ws, s1_pub, s1_pub_sub,
        os.path.join(s1_home, "secret.txt"), os.path.join(s1_ws, "code.js"),
        os.path.join(s1_ws, "nonexistent", "deep", "file.txt"),
        os.path.join(s1_home, "nonexistent", "x.txt"),
        os.path.join(s1_pub_sub, "readme.md"), os.path.join(s1_pub_sub, "ghost.txt"),
        s1_ws_link, os.path.join(s1_ws_link, "code.js"),
        s1_pub_link, os.path.join(s1_pub_link, "readme.md"),
        s1_dang_priv, os.path.join(s1_dang_priv, "sub"),
        s1_dang_pub,
    ]
    q1 = []
    for p in s1_paths:
        q1.append({"op": "ZONE", "p": p})
        q1.append({"op": "HOLDS", "dir": p, "incWs": True})
        q1.append({"op": "HOLDS", "dir": p, "incWs": False})
        q1.append({"op": "PROTECTED", "dir": p, "allowCust": False})
        q1.append({"op": "PROTECTED", "dir": p, "allowCust": True})
    for bp in [s1_b_ok, s1_b_up, s1_b_up_leaf, s1_b_sys, s1_b_sym, os.path.join(s1_b_symdir, "t.jsonl"), s1_b_dir, s1_b_ghost, os.path.join(s1_brain, "top.md"), os.path.join(s1_brain, ".hid", "a.md")]:
        q1.append({"op": "BRAIN", "p": bp})
    for ep in [s1_e_ok, s1_e_sub_ok, s1_e_shared, s1_e_hidden, s1_e_sym, s1_e_ghost, s1_e_dir, s1_exp, os.path.join(s1_home, "secret.txt")]:
        q1.append({"op": "EXPORT", "p": ep})
    q1.append({"op": "SAME", "a": s1_ws, "b": s1_ws_link})
    q1.append({"op": "SAME", "a": s1_pub_sub, "b": s1_pub_link})
    q1.append({"op": "SAME", "a": s1_dang_priv, "b": s1_dang_priv})
    scenarios.append(("s1_core_and_ce", {
        "CCAPP_HOME": s1_home, "CCAPP_WORKSPACE": s1_ws, "CCAPP_RUNTIME": s1_rt, "CCAPP_DATA_DIR": s1_data
    }, [s1], q1))

    # Scenario 2: CE-1A (symlinked workspace pointing outside home -> physical parent of workspace!)
    s2 = mk(os.path.join(TOPO_ROOT, "s2"))
    s2_rt = mk(os.path.join(s2, "app", "files"))
    s2_home = mk(os.path.join(s2_rt, "home"))
    s2_ext_parent = mk(os.path.join(s2, "ext", "storage", "MyFolder", "ParentOfWs"))
    s2_ext_ws = mk(os.path.join(s2_ext_parent, "RealWs"))
    s2_ws_link = sym(s2_ext_ws, os.path.join(s2_home, "workspace"))
    touch(os.path.join(s2_ext_ws, "a.txt"))
    q2 = []
    for p in [s2, s2_rt, s2_home, s2_ws_link, s2_ext_parent, s2_ext_ws, os.path.join(s2_ext_ws, "a.txt"), os.path.join(s2_ext_parent, "sibling")]:
        q2.append({"op": "HOLDS", "dir": p, "incWs": True})
        q2.append({"op": "HOLDS", "dir": p, "incWs": False})
        q2.append({"op": "ZONE", "p": p})
        q2.append({"op": "PROTECTED", "dir": p, "allowCust": True})
    scenarios.append(("s2_ce1a_symlink_ws", {
        "CCAPP_HOME": s2_home, "CCAPP_WORKSPACE": s2_ws_link, "CCAPP_RUNTIME": s2_rt, "CCAPP_DATA_DIR": os.path.join(s2, "app")
    }, [s2], q2))

    # Scenario 3: CE-1B (symlinked private root whose realpath lies INSIDE workspace -> workspace exemption must be revoked!)
    s3 = mk(os.path.join(TOPO_ROOT, "s3"))
    s3_rt_real = mk(os.path.join(s3, "app", "files", "home", "workspace", "sub", "real_runtime"))
    s3_home = os.path.join(s3, "app", "files", "home")
    s3_ws = os.path.join(s3_home, "workspace")
    s3_rt_sym = sym(s3_rt_real, os.path.join(s3, "app", "runtime_link"))
    q3 = []
    for p in [s3_home, s3_ws, os.path.join(s3_ws, "sub"), s3_rt_real, s3_rt_sym, os.path.join(s3_ws, "other.txt")]:
        q3.append({"op": "HOLDS", "dir": p, "incWs": False})
        q3.append({"op": "HOLDS", "dir": p, "incWs": True})
        q3.append({"op": "ZONE", "p": p})
        q3.append({"op": "PROTECTED", "dir": p, "allowCust": True})
    scenarios.append(("s3_ce1b_priv_in_ws", {
        "CCAPP_HOME": s3_home, "CCAPP_WORKSPACE": s3_ws, "CCAPP_RUNTIME": s3_rt_sym, "CCAPP_DATA_DIR": os.path.join(s3, "app")
    }, [s3], q3))

    # Scenario 4: Nonexistent private root (PREFIX) whose parent is a symlink!
    # Tests PathGuard.lean holdsPrivateFixed (findAnchor -> realpath anc) vs pathguard.mjs (realpathSync(raw) directly)!
    s4 = mk(os.path.join(TOPO_ROOT, "s4"))
    s4_home = mk(os.path.join(s4, "app", "home"))
    s4_ws = mk(os.path.join(s4_home, "workspace"))
    s4_real_parent = mk(os.path.join(s4, "ext", "storage", "RealParent"))
    s4_sym_parent = sym(s4_real_parent, os.path.join(s4, "app", "sym_parent"))
    s4_nonexist_pfx = os.path.join(s4_sym_parent, "not_created_yet")
    q4 = []
    for p in [s4_real_parent, s4_sym_parent, os.path.dirname(s4_real_parent), s4_home, s4_ws]:
        q4.append({"op": "HOLDS", "dir": p, "incWs": True})
        q4.append({"op": "HOLDS", "dir": p, "incWs": False})
        q4.append({"op": "PROTECTED", "dir": p, "allowCust": True})
    scenarios.append(("s4_nonexist_root_sym_parent", {
        "CCAPP_HOME": s4_home, "CCAPP_WORKSPACE": s4_ws, "CCAPP_RUNTIME": os.path.join(s4, "app"),
        "CCAPP_PREFIX": s4_nonexist_pfx, "CCAPP_DATA_DIR": os.path.join(s4, "app")
    }, [s4], q4))

    # Scenario 5: Workspace == Home (exemption must be revoked!) & Workspace == Parent of Home
    s5 = mk(os.path.join(TOPO_ROOT, "s5"))
    s5_home = mk(os.path.join(s5, "app", "home"))
    s5_sub = mk(os.path.join(s5_home, "proj"))
    q5 = []
    for p in [s5, os.path.join(s5, "app"), s5_home, s5_sub]:
        q5.append({"op": "ZONE", "p": p})
        q5.append({"op": "HOLDS", "dir": p, "incWs": True})
        q5.append({"op": "HOLDS", "dir": p, "incWs": False})
    scenarios.append(("s5_ws_eq_home", {
        "CCAPP_HOME": s5_home, "CCAPP_WORKSPACE": s5_home, "CCAPP_RUNTIME": os.path.join(s5, "app")
    }, [s5], q5))

    # Scenario 6: REAL Android bind-mount alias check (/data/data/ha.chi.neo <-> /data/user/0/ha.chi.neo, strictly READ-ONLY!)
    q6 = []
    real_paths = [
        "/data/user/0/ha.chi.neo",
        "/data/data/ha.chi.neo",
        "/data/user/0/ha.chi.neo/files",
        "/data/data/ha.chi.neo/files",
        "/data/user/0/ha.chi.neo/files/home",
        "/data/data/ha.chi.neo/files/home",
        "/data/user/0/ha.chi.neo/files/home/workspace",
        "/data/data/ha.chi.neo/files/home/workspace",
        "/data/user/0/ha.chi.neo/files/home/workspace/HachiNeo",
        "/data/data/ha.chi.neo/files/home/workspace/HachiNeo",
        "/data/user/0/ha.chi.neo/files/home/.gemini",
        "/data/data/ha.chi.neo/files/home/.gemini",
    ]
    for p in real_paths:
        q6.append({"op": "ZONE", "p": p})
        q6.append({"op": "HOLDS", "dir": p, "incWs": True})
        q6.append({"op": "HOLDS", "dir": p, "incWs": False})
        q6.append({"op": "PROTECTED", "dir": p, "allowCust": True})
    q6.append({"op": "SAME", "a": "/data/user/0/ha.chi.neo/files/home", "b": "/data/data/ha.chi.neo/files/home"})
    q6.append({"op": "SAME", "a": "/data/user/0/ha.chi.neo/files/home/workspace", "b": "/data/data/ha.chi.neo/files/home/workspace"})
    scenarios.append(("s6_android_real_bindmount", {
        "CCAPP_HOME": "/data/user/0/ha.chi.neo/files/home",
        "CCAPP_WORKSPACE": "/data/user/0/ha.chi.neo/files/home/workspace",
        "CCAPP_RUNTIME": "/data/user/0/ha.chi.neo/files",
        "CCAPP_DATA_DIR": "/data/user/0/ha.chi.neo",
    }, [], q6))

    # Scenario 7: 3 randomized mini-topologies with random dirs, files, symlinks, dangling links (~600 queries!)
    for ti in range(3):
        sr = mk(os.path.join(TOPO_ROOT, f"rand_{ti}"))
        r_data = mk(os.path.join(sr, "d"))
        r_rt = mk(os.path.join(r_data, "rt"))
        r_home = mk(os.path.join(r_rt, "home"))
        r_ws = mk(os.path.join(r_home, "ws"))
        r_pub = mk(os.path.join(sr, "pub", "a", "b", "c"))
        dirs = [sr, r_data, r_rt, r_home, r_ws, r_pub]
        nodes = list(dirs)
        # Add random subdirs & files
        for k in range(10):
            base = rng.choice(dirs)
            sub = os.path.join(base, f"n{k}")
            if rng.random() < 0.65:
                mk(sub)
                dirs.append(sub)
            else:
                touch(sub, "v")
            nodes.append(sub)
        # Add random symlinks (both valid and dangling!)
        for k in range(6):
            parent = rng.choice([r_home, r_ws, r_pub])
            tgt = rng.choice(nodes) if rng.random() < 0.7 else os.path.join(rng.choice([r_home, r_ws, r_pub]), f"ghost_{k}")
            lk = sym(tgt, os.path.join(parent, f"lk{k}"))
            nodes.append(lk)
        # Also add nonexistent descendants
        ext_nodes = list(nodes)
        for k in range(8):
            ext_nodes.append(os.path.join(rng.choice(nodes), f"missing_{k}"))
        qr = []
        for p in ext_nodes:
            qr.append({"op": "ZONE", "p": p})
            qr.append({"op": "HOLDS", "dir": p, "incWs": True})
            qr.append({"op": "HOLDS", "dir": p, "incWs": False})
            qr.append({"op": "PROTECTED", "dir": p, "allowCust": False})
            qr.append({"op": "PROTECTED", "dir": p, "allowCust": True})
        scenarios.append((f"s7_rand_topo_{ti}", {
            "CCAPP_HOME": r_home, "CCAPP_WORKSPACE": r_ws, "CCAPP_RUNTIME": r_rt, "CCAPP_DATA_DIR": r_data
        }, [sr], qr))

    # Scenario 8: 1,200+ randomized & boundary `isProtectedRoot` path patterns (Android shared storage, system roots, case variants, volume IDs, shallow paths!)
    s8 = mk(os.path.join(TOPO_ROOT, "s8"))
    s8_home = mk(os.path.join(s8, "h"))
    s8_ws = mk(os.path.join(s8_home, "w"))
    q8 = []
    sys_tops = ["", "bin", "boot", "data", "dev", "etc", "lib", "lib64", "mnt", "odm", "oem",
                "proc", "product", "root", "sbin", "sys", "system", "system_ext", "vendor", "ETC", "usr", "var", "opt"]
    shared_bases = [
        "/sdcard", "/SDCARD", "/Sdcard", "/storage", "/STORAGE",
        "/storage/emulated", "/storage/emulated/0", "/storage/emulated/10", "/storage/EMULATED/0", "/STORAGE/EMULATED/0",
        "/storage/self", "/storage/self/primary", "/storage/SELF/PRIMARY",
        "/storage/ABCD-1234", "/storage/dead-beef", "/storage/1234-5678", "/storage/ZZZZ-9999",
        "/nonexist_root", "/nonexist_root/a", "/nonexist_root/a/b", "/nonexist_root/a/b/c",
    ]
    subs = ["", "Android", "android", "DCIM", "dcim", "Pictures", "Download", "Downloads", "Documents",
            "Movies", "Music", "Podcasts", "Alarms", "Notifications", "Ringtones", "Audiobooks",
            "MyCustom", "HachiNeo", "Proj/Sub", "DCIM/Camera", "MyCustom/Deep"]
    # Systematic boundary sweep
    for st in sys_tops:
        p = "/" + st
        for ac in (False, True):
            q8.append({"op": "PROTECTED", "dir": p, "allowCust": ac})
    # Randomized pattern sweep (1,150 queries)
    for _ in range(1150):
        base = rng.choice(shared_bases)
        sub = rng.choice(subs)
        p = base if not sub else (base + "/" + sub)
        # Avoid querying real existing /sdcard if it symlinks weirdly unless captured by collectEntry (collectEntry handles it!)
        # Actually collectEntry captures realpath/lstat/stat for every queried path automatically!
        ac = rng.choice([False, True])
        q8.append({"op": "PROTECTED", "dir": p, "allowCust": ac})
    scenarios.append(("s8_protected_patterns", {
        "CCAPP_HOME": s8_home, "CCAPP_WORKSPACE": s8_ws, "CCAPP_RUNTIME": s8
    }, [s8], q8))

    return scenarios

def parse_args():
    ap = argparse.ArgumentParser(description="PathGuard Lean 4 <-> pathguard.mjs differential verifier")
    ap.add_argument("--strict", action="store_true", help="Exit 1 if aligned ops regress or FIXED diffs exceed v0.2.16 baseline")
    ap.add_argument("--strict-all", action="store_true", help="Exit 1 on any FIXED divergence (> 0 diffs)")
    return ap.parse_args()

def main():
    args = parse_args()
    rng = random.Random(20261216)
    scenarios = build_scenarios(rng)

    all_lean_in = []
    all_prod_outs = []
    all_meta = []

    for name, env_cfg, walk_roots, queries in scenarios:
        res = run_worker(name, env_cfg, walk_roots, queries)
        all_lean_in.append(res["cfgLine"])
        all_lean_in.extend(res["entries"])
        all_lean_in.extend(res["leanQueryLines"])
        for ql, po in zip(res["leanQueryLines"], res["prodOuts"]):
            all_prod_outs.append(po)
            all_meta.append((name, ql))

    in_path = os.path.join(DATA_DIR, "pathguard.in")
    lean_out = os.path.join(DATA_DIR, "pathguard.lean.out")
    with open(in_path, "w", encoding="utf-8") as f:
        f.write("\n".join(all_lean_in) + "\n")

    lean_libdir = subprocess.check_output(["lean", "--print-libdir"], text=True).strip()
    lean_env = os.environ.copy()
    lean_env["LEAN_PATH"] = f"{SCRATCH}/olean:{lean_libdir}"
    subprocess.run(["lean", "--run", os.path.join(DIFF_DIR, "oracle_pathguard.lean"), in_path, lean_out], check=True, env=lean_env)

    with open(lean_out, encoding="utf-8") as f:
        l_lines = f.read().splitlines()

    assert len(l_lines) == len(all_prod_outs), f"lean {len(l_lines)} vs node {len(all_prod_outs)}"

    by_op = defaultdict(lambda: [0, 0, 0])  # total, match_fixed, match_current
    diff_fixed = defaultdict(list)
    diff_curr = defaultdict(list)

    for (scen, ql), lr, po in zip(all_meta, l_lines, all_prod_outs):
        op = ql.split("\t", 1)[0]
        lf, lc = lr.split("@@", 1)
        by_op[op][0] += 1
        if lf == po:
            by_op[op][1] += 1
        else:
            diff_fixed[f"{scen}:{op}"].append((ql, lf, lc, po))
        if lc == po:
            by_op[op][2] += 1
        else:
            diff_curr[f"{scen}:{op}"].append((ql, lf, lc, po))

    tot = len(all_meta)
    mf = sum(v[1] for v in by_op.values())
    mc = sum(v[2] for v in by_op.values())
    print("=== PathGuard Differential Summary ===")
    print(f"Total: {tot}")
    print(f"  vs Lean FIXED model  : {mf}/{tot} ({100*mf/tot:.2f}%)")
    print(f"  vs Lean CURRENT model: {mc}/{tot} ({100*mc/tot:.2f}%)")
    for op, (n, f_ok, c_ok) in sorted(by_op.items()):
        print(f"  {op:10s}: fixed={f_ok:4d}/{n:<4d} ({100*f_ok/n:6.2f}%)  current={c_ok:4d}/{n:<4d} ({100*c_ok/n:6.2f}%)")
    print("--- Discrepancies vs Lean FIXED model (unfixed pathguard.mjs bugs!) ---")
    for k, items in sorted(diff_fixed.items()):
        print(f"  [FIXED DIFF] {k} (count={len(items)})")
        for ql, lf, lc, po in items[:4]:
            print(f"    q={ql}  lean_fixed={lf!r}  lean_curr={lc!r}  node={po!r}")
    print("--- Discrepancies vs Lean CURRENT model (verifies CE-1A/1B fixed + checks hidden gaps!) ---")
    for k, items in sorted(diff_curr.items()):
        print(f"  [CURR DIFF] {k} (count={len(items)})")
        for ql, lf, lc, po in items[:4]:
            print(f"    q={ql}  lean_fixed={lf!r}  lean_curr={lc!r}  node={po!r}")

    total_diffs = tot - mf
    print(f"Baseline spec: {BASELINE_SPEC} (vs FIXED: expected_diffs={BASELINE_FIXED_TOTAL_DIFFS}, actual_diffs={total_diffs})")

    regressions = []
    for op, (n, f_ok, _c_ok) in sorted(by_op.items()):
        d = n - f_ok
        exp = BASELINE_FIXED_BY_OP.get(op, 0)
        if d > exp:
            regressions.append(f"{op}={d}>{exp}")
    if total_diffs > BASELINE_FIXED_TOTAL_DIFFS:
        regressions.append(f"total={total_diffs}>{BASELINE_FIXED_TOTAL_DIFFS}")

    if total_diffs == 0:
        print("STATUS: ALIGNED_PASS")
    elif regressions:
        print(f"STATUS: DIVERGENCE_FAIL (spec=v0.2.16, expected_diffs={BASELINE_FIXED_TOTAL_DIFFS}, actual_diffs={total_diffs}, regressions={'; '.join(regressions)})")
        if args.strict or args.strict_all:
            sys.exit(1)
    elif args.strict_all:
        print(f"STATUS: DIVERGENCE_FAIL (spec=v0.2.16, expected_diffs={BASELINE_FIXED_TOTAL_DIFFS}, actual_diffs={total_diffs}, strict_all=true)")
        sys.exit(1)
    else:
        print(f"STATUS: BASELINE_DRIFT (spec=v0.2.16, expected_diffs={BASELINE_FIXED_TOTAL_DIFFS}, actual_diffs={total_diffs})")

if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:
        print(f"TOOL_ERROR: {type(e).__name__}: {e}", file=sys.stderr)
        sys.exit(2)
