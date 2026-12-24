#!/usr/bin/env python3
import argparse
import os
import random
import subprocess
import sys
from collections import defaultdict

BASELINE_SPEC = "formal/PageWindowReducer.lean@v0.2.16"
BASELINE_BY_OP = {
    "TRIM_BOT": 0,
    "TRIM_TOP": 0,
    "REFRESH": 91,
    "APPEND": 78,
}
BASELINE_TOTAL_DIFFS = sum(BASELINE_BY_OP.values())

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

def fmt_blocks(bs):
    if not bs: return "EMPTY"
    return ";".join(f"{esc(b)},{esc(m)}" for b, m in bs)

def fmt_pages(ps):
    if not ps: return "EMPTY"
    return ";".join(f"{esc(c)},{cnt}" for c, cnt in ps)

def b1(v): return "1" if v else "0"

def make_blocks(rng, n, id_pool=None, allow_live=False):
    bs = []
    for i in range(n):
        if id_pool:
            bid = rng.choice(id_pool)
        else:
            bid = f"b{i}"
        mid = f"m{i // 2}"
        if allow_live and rng.random() < 0.2:
            if rng.random() < 0.5:
                bid = f"live:{bid}"
            else:
                mid = f"live:{mid}"
        bs.append((bid, mid))
    return bs

def make_consistent_state(rng, n_pages, max_per_page=3, allow_live=False, allow_zero_slice=False):
    blocks = []
    pages = []
    idx = 0
    base_off = rng.choice([0, 1024, 4096])
    for pi in range(n_pages):
        cnt = 0 if (allow_zero_slice and rng.random() < 0.2) else rng.randint(1, max_per_page)
        cur = f"{base_off + pi * 100}:0"
        pages.append((cur, cnt))
        for _ in range(cnt):
            bid = f"b{idx}"
            mid = f"m{idx}"
            if allow_live and pi == n_pages - 1 and rng.random() < 0.25:
                if rng.random() < 0.5: bid = f"live:{bid}"
                else: mid = f"live:{mid}"
            blocks.append((bid, mid))
            idx += 1
    oldest = pages[0][0] if pages else "0:0"
    return blocks, pages, oldest

def gen_cases(rng):
    cases = []

    # 1. trimPagesFromBottom (750 randomized + edge cases)
    # Edges: maxPages <= 0, negative blockCounts, empty blocks/pages, sum > len, sum < len
    edge_trims = [
        ("edge_bot_neg_cap", [("b0","m0"),("b1","m1")], [("10:0",1),("20:0",1)], "10:0", False, -5),
        ("edge_bot_zero_cap", [("b0","m0"),("b1","m1")], [("10:0",1),("20:0",1)], "10:0", True, 0),
        ("edge_bot_neg_cnt", [("b0","m0"),("b1","m1")], [("10:0",-2),("20:0",3),("30:0",1)], "10:0", False, 1),
        ("edge_bot_over_sum", [("b0","m0")], [("10:0",5),("20:0",5)], "10:0", False, 1),
        ("edge_bot_empty", [], [], "0:0", False, 3),
    ]
    for label, bs, ps, oc, hm, mp in edge_trims:
        cases.append((label, "TRIM_BOT", "\t".join(["TRIM_BOT", fmt_blocks(bs), fmt_pages(ps), esc(oc), b1(hm), str(mp)])))

    for i in range(750):
        n_pages = rng.randint(0, 12)
        ps = [(f"{j*100}:0", rng.randint(-1, 4)) for j in range(n_pages)]
        total = sum(max(0, c) for _, c in ps)
        # Sometimes exact, sometimes drifted
        nb = total if rng.random() < 0.7 else max(0, total + rng.randint(-3, 3))
        bs = make_blocks(rng, nb)
        oc = ps[0][0] if ps else "0:0"
        hm = rng.choice([True, False])
        mp = rng.choice([-2, 0, 1, 2, 3, 5, 10, 32])
        cases.append((f"rand_bot:{i}", "TRIM_BOT", "\t".join(["TRIM_BOT", fmt_blocks(bs), fmt_pages(ps), esc(oc), b1(hm), str(mp)])))

    # 2. trimPagesFromTop (750 randomized + edge cases)
    edge_tops = [
        ("edge_top_zero_drop", [("b0","m0")], [("10:0",0),("20:0",1)], "10:0", False, 1),
        ("edge_top_neg_cnt", [("b0","m0")], [("10:0",-3),("20:0",1)], "10:0", False, 1),
        ("edge_top_zero_cap", [("b0","m0"),("b1","m1")], [("10:0",1),("20:0",1)], "10:0", False, 0),
        ("edge_top_empty_blks", [], [("10:0",2),("20:0",2)], "10:0", False, 1),
    ]
    for label, bs, ps, oc, hm, mp in edge_tops:
        cases.append((label, "TRIM_TOP", "\t".join(["TRIM_TOP", fmt_blocks(bs), fmt_pages(ps), esc(oc), b1(hm), str(mp)])))

    for i in range(750):
        n_pages = rng.randint(0, 12)
        ps = [(f"{j*100}:0", rng.randint(-1, 4)) for j in range(n_pages)]
        total = sum(max(0, c) for _, c in ps)
        nb = total if rng.random() < 0.7 else max(0, total + rng.randint(-3, 3))
        bs = make_blocks(rng, nb)
        oc = ps[0][0] if ps else "0:0"
        hm = rng.choice([True, False])
        mp = rng.choice([-1, 0, 1, 2, 3, 5, 10, 32])
        cases.append((f"rand_top:{i}", "TRIM_TOP", "\t".join(["TRIM_TOP", fmt_blocks(bs), fmt_pages(ps), esc(oc), b1(hm), str(mp)])))

    # 3. refreshTailPage (750 randomized + edge cases, including >32 pages and gap branches)
    # Gap branch with live:* blocks
    cases.append(("edge_refresh_gap_live", "REFRESH", "\t".join([
        "REFRESH",
        fmt_blocks([("b0","m0"), ("b1","m1"), ("live:b2","live:m2")]),
        fmt_pages([("100:0",1), ("200:0",2)]),
        "100:0", "1", "1", "5", "0", "", "0",
        fmt_blocks([("b9","m9")]), "900:0", "1", "run1", "", "0"
    ])))
    # Single page partial overlap (CE-5)
    cases.append(("edge_refresh_single_partial", "REFRESH", "\t".join([
        "REFRESH",
        fmt_blocks([("b0","m0"), ("b1","m1")]),
        fmt_pages([("100:0",2)]),
        "100:0", "1", "0", "1", "0", "", "0",
        fmt_blocks([("b1","m1"), ("b2","m2")]), "200:0", "0", "", "", "0"
    ])))
    # >32 pages triggering trimPagesFromTop
    bs33, ps33, oc33 = make_consistent_state(rng, 34, max_per_page=1)
    cases.append(("edge_refresh_over32", "REFRESH", "\t".join([
        "REFRESH",
        fmt_blocks(bs33), fmt_pages(ps33), esc(oc33), "0", "0", "10", "0", "", "0",
        fmt_blocks([("b33","m33"), ("b_new","m_new")]), "3400:0", "1", "", "", "0"
    ])))

    for i in range(750):
        n_pages = rng.choice([0, 1, 1, 2, 3, 4, 33])
        bs, ps, oc = make_consistent_state(rng, n_pages, max_per_page=2 if n_pages > 10 else 3, allow_live=True, allow_zero_slice=(n_pages <= 5))
        s_hmo = rng.choice([True, False])
        s_live = rng.choice([True, False])
        s_bseq = rng.randint(0, 20)
        s_drop = rng.randint(0, 3)
        s_next = rng.choice(["", "500:0", "600:2"])
        s_hmn = rng.choice([True, False])
        # Build page blocks: sometimes overlapping existing non-live, sometimes disjoint same cursor, sometimes disjoint diff cursor
        mode = rng.random()
        if mode < 0.4 and bs:
            cut_pos = rng.randint(0, len(bs) - 1)
            p_bs = [(bs[cut_pos][0], bs[cut_pos][1]), (f"new_{i}_1", f"mn_{i}")]
            p_cur = f"{(n_pages+1)*100}:0"
        elif mode < 0.7 and ps:
            p_bs = [(f"new_{i}_a", f"mn_{i}"), (f"new_{i}_b", f"mn_{i}")]
            p_cur = ps[-1][0]
        else:
            p_bs = [(f"gap_{i}", f"mg_{i}")] if rng.random() < 0.8 else []
            p_cur = f"{(n_pages+5)*100}:0"
        p_hm = rng.choice([True, False])
        p_live = rng.choice(["", "run-1"])
        cases.append((f"rand_refresh:{i}", "REFRESH", "\t".join([
            "REFRESH",
            fmt_blocks(bs), fmt_pages(ps), esc(oc), b1(s_hmo), b1(s_live), str(s_bseq), str(s_drop), esc(s_next), b1(s_hmn),
            fmt_blocks(p_bs), esc(p_cur), b1(p_hm), esc(p_live), "", "0"
        ])))

    # 4. appendNewerPage (1,000 randomized + targeted cursor/boundary cases)
    # Targeted edge cases for appendNewerPage!
    # 4a. Exact string equality with non-compound cursor ("abc" == "abc")
    cases.append(("edge_append_noncompound_eq", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0")]), fmt_pages([("100:0",1)]), "100:0", "0", "0", "1", "2", "abc", "1",
        fmt_blocks([("b1","m1")]), "abc", "0", "", "", "0"
    ])))
    # 4b. Forward overlap when droppedFromBottom == 0, p2[0] < p1[0], hasMoreNewer = false
    cases.append(("edge_append_fwd_overlap_end", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0"), ("b1","m1")]), fmt_pages([("100:0",2)]), "100:0", "0", "0", "1", "0", "200:0", "1",
        fmt_blocks([("b1","m1"), ("b2","m2")]), "100:1", "0", "", "", "0"
    ])))
    # 4c. Forward overlap when droppedFromBottom == 0, p2[0] < p1[0], hasMoreNewer = true, newerNext >= expectedNext
    cases.append(("edge_append_fwd_overlap_more", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0"), ("b1","m1")]), fmt_pages([("100:0",2)]), "100:0", "0", "0", "1", "0", "200:0", "1",
        fmt_blocks([("b1","m1"), ("b2","m2")]), "100:1", "0", "", "300:0", "1"
    ])))
    # 4d. Zero-count slice in s.pages with 0 new blocks added -> checks blocksSeq!
    cases.append(("edge_append_zero_slice_seq", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0")]), fmt_pages([("100:0",0), ("200:0",1)]), "100:0", "0", "0", "5", "0", "", "0",
        fmt_blocks([("b0","m0")]), "200:0", "0", "", "", "0"
    ])))
    # 4e. Long overflow boundary in resolveAppendedSliceCursor: 0:9223372036854775799 + skippedPrefix=10
    blks10 = [(f"b{k}", f"m{k}") for k in range(10)]
    cases.append(("edge_append_long_overflow_idx_same_off", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks(blks10), fmt_pages([("0:0",10)]), "0:0", "0", "0", "1", "1", "0:9223372036854775799", "1",
        fmt_blocks(blks10 + [("b10","m10")]), "0:9223372036854775799", "0", "", "", "0"
    ])))
    cases.append(("edge_append_long_overflow_idx_neg_cursor", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks(blks10), fmt_pages([("0:0",10)]), "0:0", "0", "0", "1", "0", "", "0",
        fmt_blocks(blks10 + [("b10","m10")]), "0:9223372036854775799", "0", "", "", "0"
    ])))
    # 4f. Exact Long.MAX_VALUE boundary cursor 9223372036854775800:0 vs 9223372036854775799:0
    cases.append(("edge_append_long_max_div10_ok", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0")]), fmt_pages([("0:0",1)]), "0:0", "0", "0", "1", "1", "9223372036854775799:5", "1",
        fmt_blocks([("b1","m1")]), "9223372036854775799:2", "0", "", "", "0"
    ])))
    cases.append(("edge_append_long_max_div10_rej", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0")]), fmt_pages([("0:0",1)]), "0:0", "0", "0", "1", "1", "9223372036854775800:5", "1",
        fmt_blocks([("b1","m1")]), "9223372036854775800:5", "0", "", "", "0"
    ])))
    # 4g. Compound cursor with o1 != o2 and skippedPrefix > 0 when needGuard = false
    cases.append(("edge_append_diff_off_skip_noguard", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks([("b0","m0"), ("b1","m1")]), fmt_pages([("100:0",2)]), "100:0", "0", "0", "1", "0", "", "0",
        fmt_blocks([("b0","m0"), ("b2","m2")]), "200:0", "0", "", "", "0"
    ])))
    # 4h. >32 pages top-trim in appendNewerPage
    bs32, ps32, oc32 = make_consistent_state(rng, 32, max_per_page=1)
    cases.append(("edge_append_over32", "APPEND", "\t".join([
        "APPEND",
        fmt_blocks(bs32), fmt_pages(ps32), esc(oc32), "0", "0", "7", "2", "3200:0", "1",
        fmt_blocks([("b32","m32")]), "3200:0", "1", "run-live", "", "0"
    ])))

    CURSORS = ["", "0:0", "100:0", "100:2", "100:5", "200:0", "200:1", "300:0", "abc", "0:foo", "100:", ":5", "00:00"]
    for i in range(1000):
        n_pages = rng.choice([0, 1, 2, 3, 5, 32])
        bs, ps, oc = make_consistent_state(rng, n_pages, max_per_page=2 if n_pages > 10 else 3, allow_live=False, allow_zero_slice=(n_pages <= 5))
        s_hmo = rng.choice([True, False])
        s_live = rng.choice([True, False])
        s_bseq = rng.randint(0, 20)
        s_drop = rng.choice([0, 0, 1, 2, 5])
        s_next = rng.choice(CURSORS)
        s_hmn = rng.choice([True, False])
        # Build newer page
        p_cur = rng.choice([c for c in CURSORS if c != ""])
        p_next = rng.choice(CURSORS)
        p_hmn = rng.choice([True, False])
        p_hm = rng.choice([True, False])
        p_live = rng.choice(["", "run-2"])
        # Mix overlap prefix, internal dupes, and fresh blocks
        p_bs = []
        if bs and rng.random() < 0.5:
            p_bs.extend(bs[-rng.randint(1, min(2, len(bs))):])
        n_new = rng.randint(0, 3)
        for j in range(n_new):
            p_bs.append((f"n{i}_{j}", f"mn{i}_{j}"))
        if p_bs and rng.random() < 0.2:
            p_bs.append(p_bs[0])  # duplicate within newer page
        cases.append((f"rand_append:{i}", "APPEND", "\t".join([
            "APPEND",
            fmt_blocks(bs), fmt_pages(ps), esc(oc), b1(s_hmo), b1(s_live), str(s_bseq), str(s_drop), esc(s_next), b1(s_hmn),
            fmt_blocks(p_bs), esc(p_cur), b1(p_hm), esc(p_live), esc(p_next), b1(p_hmn)
        ])))

    return cases

def parse_args():
    ap = argparse.ArgumentParser(description="PageWindowReducer Lean 4 <-> Java differential verifier")
    ap.add_argument("--strict", action="store_true", help="Exit 1 if aligned ops regress or diffs exceed v0.2.16 baseline")
    ap.add_argument("--strict-all", action="store_true", help="Exit 1 on any divergence (> 0 diffs)")
    return ap.parse_args()

def main():
    args = parse_args()
    rng = random.Random(20261212)
    cases = gen_cases(rng)
    in_path = os.path.join(DATA_DIR, "page_window.in")
    lean_out = os.path.join(DATA_DIR, "page_window.lean.out")
    prod_out = os.path.join(DATA_DIR, "page_window.prod.out")

    with open(in_path, "w", encoding="utf-8") as f:
        for _, _, line in cases:
            f.write(line + "\n")

    lean_libdir = subprocess.check_output(["lean", "--print-libdir"], text=True).strip()
    env = os.environ.copy()
    env["LEAN_PATH"] = f"{SCRATCH}/olean:{lean_libdir}"

    subprocess.run(["lean", "--run", os.path.join(DIFF_DIR, "oracle_page_window.lean"), in_path, lean_out], check=True, env=env)
    subprocess.run(["java", "-cp", f"{SCRATCH}/jclasses", "PageWindowDriver", in_path, prod_out], check=True)

    with open(lean_out, encoding="utf-8") as f:
        l_lines = [x.rstrip("\n") for x in f]
    with open(prod_out, encoding="utf-8") as f:
        p_lines = [x.rstrip("\n") for x in f]
    if l_lines and l_lines[-1] == "": l_lines.pop()
    if p_lines and p_lines[-1] == "": p_lines.pop()

    assert len(l_lines) == len(cases), f"{len(l_lines)} vs {len(cases)}"
    assert len(p_lines) == len(cases), f"{len(p_lines)} vs {len(cases)}"

    by_op = defaultdict(lambda: [0, 0])
    diff_buckets = defaultdict(list)
    for (label, op, line), lv, pv in zip(cases, l_lines, p_lines):
        by_op[op][0] += 1
        if lv == pv:
            by_op[op][1] += 1
        else:
            lf = lv.split("|")
            pf = pv.split("|")
            if op in ("TRIM_BOT", "TRIM_TOP"):
                names = ["blocks", "pages", "oldestCursor", "hasMoreOlder", "droppedFromBottom"]
            else:
                names = ["blocks", "pages", "oldestCursor", "hasMoreOlder", "liveStreaming", "blocksSeq", "droppedFromBottom", "nextCursor", "hasMoreNewer"]
            diff_fields = [names[k] for k in range(len(names)) if lf[k] != pf[k]]
            sig = f"{op}|fields={','.join(diff_fields)}"
            diff_buckets[sig].append((label, line, lv, pv))

    tot = len(cases)
    matched = sum(v[1] for v in by_op.values())
    print(f"=== PageWindowReducer Differential Summary ===")
    print(f"Total: {tot}, Matched: {matched}/{tot} ({100*matched/tot:.2f}%)")
    for op, (n, m) in sorted(by_op.items()):
        print(f"  {op}: {m}/{n} ({100*m/n:.2f}%)")
    for sig, items in sorted(diff_buckets.items()):
        print(f"  [DIFF BUCKET] {sig} (count={len(items)})")
        for label, line, lv, pv in items[:3]:
            print(f"    ex={label}")
            print(f"      in  : {line[:220]}")
            print(f"      lean: {lv[:220]}")
            print(f"      java: {pv[:220]}")

    total_diffs = tot - matched
    print(f"Baseline spec: {BASELINE_SPEC} (expected_diffs={BASELINE_TOTAL_DIFFS}, actual_diffs={total_diffs})")

    regressions = []
    for op, (n, m) in sorted(by_op.items()):
        d = n - m
        exp = BASELINE_BY_OP.get(op, 0)
        if d > exp:
            regressions.append(f"{op}={d}>{exp}")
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
