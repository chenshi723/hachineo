#!/usr/bin/env python3
import argparse
import datetime
import os
import random
import subprocess
import sys
from collections import defaultdict

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DIFF_DIR = os.path.join(ROOT, "verify", "diff")
SCRATCH = os.environ.get("VERIFY_SCRATCH") or os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.join(os.path.expanduser("~"), ".cache"), "hachineo-verify", "diff")
DATA_DIR = os.path.join(SCRATCH, "data")
os.makedirs(DATA_DIR, exist_ok=True)

def utc_ms(y, m, d, hh=0, mm=0, ss=0, ms=0):
    dt = datetime.datetime(y, m, d, hh, mm, ss, tzinfo=datetime.timezone.utc)
    return int(dt.timestamp() * 1000) + ms

def gen_cron_case(rng):
    # Pick between interesting boundary patterns and random valid 5-field expressions
    r = rng.random()
    if r < 0.08:
        # Feb 29 leap day
        return ("0 9 29 2 *", [0], [9], [29], [2], list(range(7)), False, True)
    if r < 0.14:
        # Impossible date Feb 30 / Feb 31 (must return NULL!)
        dom = rng.choice([30, 31])
        return (f"0 9 {dom} 2 *", [0], [9], [dom], [2], list(range(7)), False, True)
    if r < 0.22:
        # DST fall-back / spring-forward critical dates in NY
        mon = rng.choice([3, 11])
        dom = rng.choice([1, 2, 5, 8, 9, 10])
        hr = rng.choice([0, 1, 2, 3, 9])
        mi = rng.choice([0, 15, 30, 59])
        return (f"{mi} {hr} {dom} {mon} *", [mi], [hr], [dom], [mon], list(range(7)), False, True)

    # Random valid cron
    def gen_field(lo, hi, allow_star=True, is_dow=False):
        mode = rng.random()
        if allow_star and mode < 0.35:
            return "*", list(range(lo, hi + 1)), True
        elif mode < 0.55:
            step = rng.choice([2, 3, 5, 10, 15, 20])
            vals = list(range(lo, hi + 1, step))
            if is_dow:
                vals = sorted(set(0 if x == 7 else x for x in vals))
            return f"*/{step}", vals, False
        elif mode < 0.78:
            a = rng.randint(lo, hi)
            b = rng.randint(a, hi)
            vals = list(range(a, b + 1))
            if is_dow:
                vals = sorted(set(0 if x == 7 else x for x in vals))
            return f"{a}-{b}", vals, False
        else:
            k = rng.randint(1, 3)
            raw = sorted(set(rng.randint(lo, hi) for _ in range(k)))
            vals = sorted(set(0 if (is_dow and x == 7) else x for x in raw))
            return ",".join(str(x) for x in raw), vals, False

    m_s, m_v, _ = gen_field(0, 59)
    h_s, h_v, _ = gen_field(0, 23)
    d_s, d_v, d_any = gen_field(1, 31)
    mo_s, mo_v, _ = gen_field(1, 12)
    w_s, w_v, w_any = gen_field(0, 7, is_dow=True)
    if w_any:
        w_v = list(range(7))
    return (f"{m_s} {h_s} {d_s} {mo_s} {w_s}", m_v, h_v, d_v, mo_v, w_v, d_any, w_any)

def gen_all(rng):
    utc_cases = []
    ny_cases = []

    # 1. NEXT_AT (once, daily, weekly, monthly, every) — 700 UTC + 500 NY = 1,200 cases!
    # Targeted edges first
    utc_edges = [
        # Invalid calendar date for `once` (tests CE-8 fix in sched.mjs vs unfixed Lean nextAt!)
        ("edge_once_feb31", f"NEXT_AT\tUTC\t{utc_ms(2026,1,1,0,0)}\tonce:2099:2:31:9:0"),
        ("edge_once_feb29_nonleap", f"NEXT_AT\tUTC\t{utc_ms(2025,1,1,0,0)}\tonce:2025:2:29:9:0"),
        ("edge_once_feb29_leap", f"NEXT_AT\tUTC\t{utc_ms(2024,2,28,0,0)}\tonce:2024:2:29:9:0"),
        # every with hours=0 (tests JS `+fq.hours || 2` vs Lean `if hrs < 1 then 1`)
        ("edge_every_hrs0", f"NEXT_AT\tUTC\t{utc_ms(2026,5,10,0,30)}\tevery:0:0:23:59:0"),
        # monthly day=31 in Feb / Apr, day=last, day=0
        ("edge_monthly_31_feb", f"NEXT_AT\tUTC\t{utc_ms(2026,2,1,0,0)}\tmonthly:31:9:0"),
        ("edge_monthly_last_leap", f"NEXT_AT\tUTC\t{utc_ms(2024,2,1,0,0)}\tmonthly:last:9:0"),
        ("edge_monthly_day0", f"NEXT_AT\tUTC\t{utc_ms(2026,5,1,0,0)}\tmonthly:0:9:0"),
        # Exact boundary equality (cand == fromMs must skip to next occurrence!)
        ("edge_daily_exact", f"NEXT_AT\tUTC\t{utc_ms(2026,5,10,9,0)}\tdaily:9:0"),
        ("edge_daily_1ms_before", f"NEXT_AT\tUTC\t{utc_ms(2026,5,10,9,0)-1}\tdaily:9:0"),
    ]
    for lbl, line in utc_edges:
        utc_cases.append((lbl, "NEXT_AT_UTC", line))

    ny_edges = [
        # Spring-forward nonexistent hour 02:30 on 2026-03-08
        ("edge_ny_spring_daily", f"NEXT_AT\tNY\t{utc_ms(2026,3,8,6,0)}\tdaily:2:30"),
        ("edge_ny_spring_every", f"NEXT_AT\tNY\t{utc_ms(2026,3,8,5,30)}\tevery:0:30:5:30:1"),
        # Fall-back repeated hour 01:30 on 2026-11-01 (from 05:30Z = first 01:30 EDT, and 06:00Z = second 01:00 EST)
        ("edge_ny_fall_before", f"NEXT_AT\tNY\t{utc_ms(2026,11,1,5,0)}\tdaily:1:30"),
        ("edge_ny_fall_between", f"NEXT_AT\tNY\t{utc_ms(2026,11,1,5,30)}\tdaily:1:30"),
        ("edge_ny_fall_after_1st", f"NEXT_AT\tNY\t{utc_ms(2026,11,1,6,0)}\tdaily:1:30"),
        ("edge_ny_fall_every", f"NEXT_AT\tNY\t{utc_ms(2026,11,1,5,0)}\tevery:0:30:4:30:1"),
    ]
    for lbl, line in ny_edges:
        ny_cases.append((lbl, "NEXT_AT_NY", line))

    def rand_from_ms(tz_tag):
        if tz_tag == "NY" and rng.random() < 0.45:
            # Concentrate around DST transitions 2024..2030
            y = rng.randint(2024, 2030)
            mon = rng.choice([3, 11])
            day = rng.randint(1, 14)
            return utc_ms(y, mon, day, rng.randint(0, 23), rng.randint(0, 59), rng.choice([0, 30, 59]), rng.choice([0, 1, 999]))
        y = rng.choice([2024, 2025, 2026, 2027, 2028, 2029, 2096, 2099, 2100])
        mon = rng.randint(1, 12)
        day = rng.randint(1, 28)
        return utc_ms(y, mon, day, rng.randint(0, 23), rng.randint(0, 59), rng.choice([0, 15, 59]), rng.choice([0, 500]))

    def rand_freq():
        k = rng.choice(["once", "daily", "weekly", "monthly", "every"])
        hh = rng.randint(0, 23)
        mm = rng.choice([0, 15, 30, 45, 59])
        if k == "once":
            y = rng.choice([2024, 2025, 2026, 2028, 2099])
            m = rng.randint(1, 12)
            d = rng.randint(1, 28) if rng.random() < 0.9 else rng.choice([29, 30, 31])
            return f"once:{y}:{m}:{d}:{hh}:{mm}"
        elif k == "daily":
            return f"daily:{hh}:{mm}"
        elif k == "weekly":
            ds = sorted(set(rng.randint(1, 7) for _ in range(rng.randint(1, 4))))
            return f"weekly:{','.join(str(x) for x in ds)}:{hh}:{mm}"
        elif k == "monthly":
            dayS = "last" if rng.random() < 0.25 else str(rng.choice([1, 15, 28, 29, 30, 31]))
            return f"monthly:{dayS}:{hh}:{mm}"
        else:
            h0 = rng.randint(0, 12)
            m0 = rng.choice([0, 15, 30])
            h1 = rng.randint(h0, 23)
            m1 = rng.choice([0, 30, 59])
            if h1 == h0 and m1 < m0:
                m1 = m0
            hrs = rng.choice([1, 2, 3, 4, 6, 12, 24])
            return f"every:{h0}:{m0}:{h1}:{m1}:{hrs}"

    for i in range(700):
        utc_cases.append((f"rand_na_utc:{i}", "NEXT_AT_UTC", f"NEXT_AT\tUTC\t{rand_from_ms('UTC')}\t{rand_freq()}"))
    for i in range(500):
        ny_cases.append((f"rand_na_ny:{i}", "NEXT_AT_NY", f"NEXT_AT\tNY\t{rand_from_ms('NY')}\t{rand_freq()}"))

    # 2. NEXT_CRON (nextAtCronFixed) — 500 UTC + 400 NY = 900 cases!
    # Targeted edges: leap-year + DST fall-back, Feb 29 (2024->2028 and 2096->2104!), Feb 30 impossible, DST fall-back repeated hour!
    utc_cron_edges = [
        ("edge_cron_feb29_2024", f"NEXT_CRON\tUTC\t{utc_ms(2024,2,29,9,0)}\t0 9 29 2 *\t0\t9\t29\t2\t0,1,2,3,4,5,6\t0\t1"),
        ("edge_cron_feb29_2096_century", f"NEXT_CRON\tUTC\t{utc_ms(2096,2,29,9,0)}\t0 9 29 2 *\t0\t9\t29\t2\t0,1,2,3,4,5,6\t0\t1"),
        ("edge_cron_feb30_never", f"NEXT_CRON\tUTC\t{utc_ms(2026,1,1,0,0)}\t0 9 30 2 *\t0\t9\t30\t2\t0,1,2,3,4,5,6\t0\t1"),
        ("edge_cron_dow7", f"NEXT_CRON\tUTC\t{utc_ms(2026,5,1,0,0)}\t0 9 * * 7\t0\t9\t{','.join(str(x) for x in range(1,32))}\t{','.join(str(x) for x in range(1,13))}\t0\t1\t0"),
        ("edge_cron_dom_or_dow", f"NEXT_CRON\tUTC\t{utc_ms(2026,5,1,0,0)}\t30 14 15 * 1\t30\t14\t15\t{','.join(str(x) for x in range(1,13))}\t1\t0\t0"),
    ]
    for lbl, line in utc_cron_edges:
        utc_cases.append((lbl, "NEXT_CRON_UTC", line))

    ny_cron_edges = [
        # CE-5a: leap-year + DST fall-back Nov 5 2027 -> Nov 5 2028
        ("edge_cron_ny_leap_dst", f"NEXT_CRON\tNY\t{utc_ms(2027,11,5,13,0)}\t0 9 5 11 *\t0\t9\t5\t11\t0,1,2,3,4,5,6\t0\t1"),
        # CE-5c: DST fall-back double fire at 01:30 (EDT then EST)
        ("edge_cron_ny_fallback_1st", f"NEXT_CRON\tNY\t{utc_ms(2026,11,1,5,29)}\t30 1 1 11 *\t30\t1\t1\t11\t0,1,2,3,4,5,6\t0\t1"),
        ("edge_cron_ny_fallback_2nd", f"NEXT_CRON\tNY\t{utc_ms(2026,11,1,5,30)}\t30 1 1 11 *\t30\t1\t1\t11\t0,1,2,3,4,5,6\t0\t1"),
        # Spring-forward 02:30 nonexistent on 2026-03-08 -> skips to 2026-03-09!
        ("edge_cron_ny_spring_skip", f"NEXT_CRON\tNY\t{utc_ms(2026,3,8,6,0)}\t30 2 * * *\t30\t2\t{','.join(str(x) for x in range(1,32))}\t{','.join(str(x) for x in range(1,13))}\t0,1,2,3,4,5,6\t1\t1"),
    ]
    for lbl, line in ny_cron_edges:
        ny_cases.append((lbl, "NEXT_CRON_NY", line))

    for i in range(500):
        expr, mv, hv, dv, mov, wv, da, wa = gen_cron_case(rng)
        fm = rand_from_ms("UTC")
        utc_cases.append((f"rand_cron_utc:{i}", "NEXT_CRON_UTC", "\t".join([
            "NEXT_CRON", "UTC", str(fm), expr,
            ",".join(map(str, mv)), ",".join(map(str, hv)), ",".join(map(str, dv)),
            ",".join(map(str, mov)), ",".join(map(str, wv)),
            "1" if da else "0", "1" if wa else "0"
        ])))
    for i in range(400):
        expr, mv, hv, dv, mov, wv, da, wa = gen_cron_case(rng)
        fm = rand_from_ms("NY")
        ny_cases.append((f"rand_cron_ny:{i}", "NEXT_CRON_NY", "\t".join([
            "NEXT_CRON", "NY", str(fm), expr,
            ",".join(map(str, mv)), ",".join(map(str, hv)), ",".join(map(str, dv)),
            ",".join(map(str, mov)), ",".join(map(str, wv)),
            "1" if da else "0", "1" if wa else "0"
        ])))

    # 3. CLEAN_DATE — 600 cases (300 once + 300 until)
    date_edges = [
        (2024, 2, 29), (2025, 2, 29), (2000, 2, 29), (2100, 2, 29), (2400, 2, 29),
        (2099, 2, 31), (2026, 4, 31), (2026, 6, 31), (2026, 9, 31), (2026, 11, 31),
        (2026, 99, 99), (2026, 0, 10), (2026, 13, 1), (2026, 1, 0), (2026, 1, 32),
        (0, 1, 1), (9999, 12, 31),
    ]
    for kind in ("once", "until"):
        for y, m, d in date_edges:
            utc_cases.append((f"edge_clean_{kind}_{y}_{m}_{d}", "CLEAN_DATE", f"CLEAN_DATE\t{kind}\t{y}\t{m}\t{d}"))
        for i in range(283):
            y = rng.choice([0, 1900, 1970, 2000, 2024, 2025, 2026, 2028, 2099, 2100, 2400, 9999])
            m = rng.choice([0, 1, 2, 3, 4, 6, 9, 11, 12, 13, 99])
            d = rng.choice([0, 1, 15, 28, 29, 30, 31, 32, 99])
            utc_cases.append((f"rand_clean_{kind}:{i}", "CLEAN_DATE", f"CLEAN_DATE\t{kind}\t{y}\t{m}\t{d}"))

    # 4. PUSH_NEXT (pushNextAtFixed) — 600 cases!
    push_edges = [
        # CE-6: disabled once task + active persisted retry
        ("edge_push_ce6_retry_only", "t1,0,NULL", "t1,1700000120000,1,1"),
        # Orphan retry for deleted task
        ("edge_push_orphan_retry", "t1,0,NULL", "t_gone,1700000120000,1,1"),
        # Both task and earlier retry
        ("edge_push_retry_earlier", "t1,1,1700000500000", "t1,1700000120000,1,0"),
        # Both task and later retry
        ("edge_push_task_earlier", "t1,1,1700000100000", "t1,1700000500000,1,0"),
        # Negative task nextAt boundary (JS truthy vs > 0!)
        ("edge_push_neg_task_next", "t1,1,-5000", "EMPTY"),
        # Zero nextAt & zero retry
        ("edge_push_zeros", "t1,1,0", "t1,0,1,0"),
        # Empty tasks & retries
        ("edge_push_empty", "EMPTY", "EMPTY"),
    ]
    for lbl, ts, rs in push_edges:
        utc_cases.append((lbl, "PUSH_NEXT", f"PUSH_NEXT\t{ts}\t{rs}"))
    for i in range(593):
        nt = rng.randint(0, 6)
        tasks = []
        ids = [f"t{k}" for k in range(nt)]
        for tid in ids:
            on = rng.choice(["0", "1"])
            nxt = rng.choice(["NULL", "0", str(1700000000000 + rng.randint(1, 9999999))])
            tasks.append(f"{tid},{on},{nxt}")
        nr = rng.randint(0, 4)
        retries = []
        for _ in range(nr):
            tid = rng.choice(ids + ["t_orphan"])
            at = rng.choice([-100, 0, 1700000000000 + rng.randint(1, 9999999)])
            retries.append(f"{tid},{at},{rng.randint(1,3)},{rng.choice(['0','1'])}")
        ts = ";".join(tasks) if tasks else "EMPTY"
        rs = ";".join(retries) if retries else "EMPTY"
        utc_cases.append((f"rand_push:{i}", "PUSH_NEXT", f"PUSH_NEXT\t{ts}\t{rs}"))

    # 5. ON_RUN_END (onRunEndFixed) — 600 cases!
    base_now = utc_ms(2026, 6, 15, 10, 0)
    # Targeted CE-1 & CE-2 cases
    ore_edges = [
        # CE-1: periodic task with due nextAt <= now must NOT be overwritten on run end!
        ("edge_ore_ce1_periodic_due", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tdue\t0\t0\t0\t0\t0\t1\tdaily:9:0\t{base_now-1000}\t0\tever\t0\t2\t1"),
        # CE-2a: manual run on future once task must NOT disable it!
        ("edge_ore_ce2a_manual_once", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tmanual\t0\t0\t0\t0\t0\t1\tonce:2026:6:20:9:0\t{base_now+86400000}\t0\tever\t0\t2\t1"),
        # CE-2b: due run on rescheduled future once task must NOT disable it!
        ("edge_ore_ce2b_resched_once", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tdue\t0\t0\t0\t0\t0\t1\tonce:2026:6:20:9:0\t{base_now+86400000}\t0\tever\t0\t2\t1"),
        # once task with past/null nextAt on due run -> auto-disable + allowAutoOff retry on fail
        ("edge_ore_once_fail_retry", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tdue\t0\t0\t1\t0\t0\t1\tonce:2026:6:15:9:0\tNULL\t0\tever\t0\t2\t1"),
        # count=1 fail -> auto-disable + allowAutoOff retry
        ("edge_ore_count1_fail_retry", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tdue\t0\t0\t1\t0\t0\t1\tdaily:9:0\t{base_now+86400000}\t0\tcount:1\t0\t2\t1"),
        # overBudget -> no retry
        ("edge_ore_overbudget_noretry", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tdue\t0\t0\t0\t0\t1\t1\tdaily:9:0\t{base_now+86400000}\t0\tever\t0\t3\t1"),
        # trial -> no state change
        ("edge_ore_trial", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tmanual\t0\t1\t1\t0\t0\t1\tonce:2026:6:15:9:0\tNULL\t0\tever\t0\t2\t1"),
        # userStopped -> no retry
        ("edge_ore_userstopped", f"ON_RUN_END\tUTC\t{base_now}\t{base_now-60000}\tdue\t0\t0\t0\t1\t0\t1\tdaily:9:0\t{base_now+86400000}\t0\tever\t0\t2\t1"),
    ]
    for lbl, line in ore_edges:
        utc_cases.append((lbl, "ON_RUN_END", line))

    for i in range(592):
        now = base_now + rng.randint(0, 1000000)
        started = now - rng.randint(1000, 120000)
        reason = rng.choice(["due", "missed", "retry", "manual", "recovered"])
        att = rng.randint(0, 3)
        trial = rng.choice([0, 0, 0, 1])
        failed = rng.choice([0, 1])
        stopped = rng.choice([0, 0, 1])
        over = rng.choice([0, 0, 1])
        on = rng.choice([0, 1, 1])
        freq = rng.choice(["daily:9:0", "once:2026:6:20:9:0", "once:2026:6:10:9:0"])
        nxt = rng.choice(["NULL", str(now - 5000), str(now), str(now + 3600000)])
        paused = rng.choice([0, 0, now - 1000, now + 60000])
        until = rng.choice(["ever", "ever", "count:1", "count:2", "count:3", "date:2026:12:31"])
        rd = rng.randint(0, 3)
        rmax = rng.randint(0, 3)
        epm = rng.choice([1, 1, 0])
        utc_cases.append((f"rand_ore:{i}", "ON_RUN_END", "\t".join(map(str, [
            "ON_RUN_END", "UTC", now, started, reason, att, trial, failed, stopped, over,
            on, freq, nxt, paused, until, rd, rmax, epm
        ]))))

    return utc_cases, ny_cases

def run_batch(tag, tz_env, cases):
    in_path = os.path.join(DATA_DIR, f"sched_{tag}.in")
    lean_out = os.path.join(DATA_DIR, f"sched_{tag}.lean.out")
    prod_out = os.path.join(DATA_DIR, f"sched_{tag}.prod.out")

    with open(in_path, "w", encoding="utf-8") as f:
        for _, _, line in cases:
            f.write(line + "\n")

    lean_libdir = subprocess.check_output(["lean", "--print-libdir"], text=True).strip()
    lean_env = os.environ.copy()
    lean_env["LEAN_PATH"] = f"{SCRATCH}/olean:{lean_libdir}"
    subprocess.run(["lean", "--run", os.path.join(DIFF_DIR, "oracle_sched.lean"), in_path, lean_out], check=True, env=lean_env)

    home_dir = os.path.join(SCRATCH, f"sched_env_{tag}", "home")
    ws_dir = os.path.join(SCRATCH, f"sched_env_{tag}", "ws")
    os.makedirs(home_dir, exist_ok=True)
    os.makedirs(ws_dir, exist_ok=True)
    # Clean old state files before run
    for fn in ("ccapp-sched.json", "ccapp-sched-runs.json", "ccapp-sched-next"):
        fp = os.path.join(home_dir, fn)
        if os.path.exists(fp): os.remove(fp)

    node_env = os.environ.copy()
    node_env["TZ"] = tz_env
    node_env["CCAPP_TEST"] = "1"
    node_env["CCAPP_HOME"] = home_dir
    node_env["CCAPP_WORKSPACE"] = ws_dir
    subprocess.run(["node", os.path.join(DIFF_DIR, "driver_sched.mjs"), in_path, prod_out], check=True, env=node_env)

    with open(lean_out, encoding="utf-8") as f: l_lines = f.read().splitlines()
    with open(prod_out, encoding="utf-8") as f: p_lines = f.read().splitlines()
    assert len(l_lines) == len(cases), f"{tag}: lean {len(l_lines)} vs {len(cases)}"
    assert len(p_lines) == len(cases), f"{tag}: node {len(p_lines)} vs {len(cases)}"
    return l_lines, p_lines

def parse_args():
    ap = argparse.ArgumentParser(description="Sched Lean 4 <-> sched.mjs differential verifier")
    ap.add_argument("--strict", action="store_true", help="Exit 1 on any divergence")
    ap.add_argument("--strict-all", action="store_true", help="Exit 1 on any divergence (same as --strict for aligned pair)")
    return ap.parse_args()

def main():
    args = parse_args()
    rng = random.Random(20261214)
    utc_cases, ny_cases = gen_all(rng)
    ul, up = run_batch("utc", "UTC", utc_cases)
    nl, np = run_batch("ny", "America/New_York", ny_cases)

    all_rows = list(zip(utc_cases, ul, up)) + list(zip(ny_cases, nl, np))
    by_op = defaultdict(lambda: [0, 0])
    diffs = defaultdict(list)

    for (label, op, line), lv, pv in all_rows:
        by_op[op][0] += 1
        if op == "CLEAN_DATE":
            lf, lpre = lv.split("@@")
            if lf == pv:
                by_op[op][1] += 1
            else:
                diffs[op].append((label, line, f"fixed={lf}/pre={lpre}", pv))
        else:
            if lv == pv:
                by_op[op][1] += 1
            else:
                diffs[op].append((label, line, lv, pv))

    tot = len(all_rows)
    ok = sum(v[1] for v in by_op.values())
    print(f"=== Sched Differential Summary ===")
    print(f"Total: {tot}, Matched: {ok}/{tot} ({100*ok/tot:.2f}%)")
    for op, (n, m) in sorted(by_op.items()):
        print(f"  {op:14s}: {m:4d}/{n:<4d} ({100*m/n:6.2f}%)")
    for op, items in sorted(diffs.items()):
        print(f"  [DIFF] {op} (count={len(items)})")
        for label, line, lv, pv in items[:6]:
            print(f"    ex={label}  in={line[:140]}")
            print(f"      lean={lv!r}  node={pv!r}")

    total_diffs = sum(len(v) for v in diffs.values())
    if total_diffs == 0:
        print("STATUS: ALIGNED_PASS")
    else:
        print(f"STATUS: DIVERGENCE_FAIL (diffs={total_diffs})")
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
