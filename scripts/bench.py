#!/usr/bin/env python3
"""Benchmark loop for the 1BRC run. Author: Aarish Bhesania.

Usage:
  python3 scripts/bench.py verify
  python3 scripts/bench.py bench --tag v1 --change "..." [--file data/m10m.txt]
                                 [--runs 5] [--jvm ""] [--keep keep] [--reason "..."]
"""
import argparse
import csv
import hashlib
import os
import resource
import statistics
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
# The pod ships a 1.5 GiB soft RLIMIT_AS; the hard limit is unlimited, and a 765 MB
# mapping needs more address space than that. Raise the soft limit for this process tree.
resource.setrlimit(resource.RLIMIT_AS, (resource.RLIM_INFINITY, resource.RLIM_INFINITY))
JAVA = "java"
# The pod has a 1.6 GiB memory cgroup: the default 1 GiB compressed class space
# reservation fails at VM start, so both reservations are capped. Recorded in the report.
BASE_JVM = ["-XX:CompressedClassSpaceSize=64m", "-XX:ReservedCodeCacheSize=64m"]
CP = str(ROOT / "build")
CLASS = "CalculateAverage"
LEDGER = ROOT / "ledger.csv"

COLS = ["cycle", "date", "tag", "change", "dataset", "rows", "threads", "runs",
        "median_ms", "min_ms", "spread_ms", "rows_per_s_per_core", "cycles_per_row",
        "phase_map_ms", "phase_work_ms", "phase_merge_ms", "phase_print_ms", "ties",
        "keep", "reason", "notes"]

VERIFY_FILES = ["m1m", "m10m", "f_unseen", "f_utf8", "f_long", "f_10k", "m50m", "o10m", "o50m"]


def run_solver(file, jvm=(), timer=False, out_path=None, exe=None):
    cmd = [exe] if exe else [JAVA, *BASE_JVM, *jvm]
    if timer:
        cmd.append("-Dtimer=true")
    if not exe:
        cmd += ["-cp", CP, CLASS]
    cmd.append(str(file))
    t0 = time.perf_counter()
    p = subprocess.run(cmd, capture_output=True)
    dt = time.perf_counter() - t0
    if p.returncode != 0:
        sys.stderr.write(p.stderr.decode(errors="replace"))
        raise SystemExit(f"solver failed: {p.returncode}")
    return dt, p.stdout, p.stderr.decode(errors="replace")


def verify(files=None):
    ok = True
    for f in files or VERIFY_FILES:
        data = ROOT / "data" / f"{f}.txt"
        exp = (ROOT / "out" / "expected" / f"{f}.txt").read_bytes().rstrip(b"\n")
        _, out, _ = run_solver(data)
        got = out.rstrip(b"\n")
        same = got == exp
        ok &= same
        print(f"{'PASS' if same else 'FAIL'} {f} ({len(exp)} bytes)")
        if not same:
            a = exp.decode().strip("{}").split(", ")
            b = got.decode().strip("{}").split(", ")
            sa, sb = set(a), set(b)
            print("   only in reference:", list(sa - sb)[:3])
            print("   only in solver   :", list(sb - sa)[:3])
    print("VERIFY", "PASS" if ok else "FAIL")
    return ok


def bench(args):
    rows = {"m1m": 1_000_000, "m10m": 10_000_000, "m50m": 50_000_000,
            "f_unseen": 1_000_000, "f_utf8": 1_000_000, "f_long": 1_000_000,
            "f_10k": 1_000_000, "o10m": 10_000_000, "o50m": 50_000_000,
            "f_fresh": 1_000_000, "f_fresh2": 1_000_000, "f_fresh3": 1_000_000}[Path(args.file).stem]
    jvm = args.jvm.split() if args.jvm else []
    # correctness first
    exp = (ROOT / "out" / "expected" / f"{Path(args.file).stem}.txt").read_bytes().rstrip(b"\n")
    _, out, _ = run_solver(args.file, jvm, exe=args.exe)
    if out.rstrip(b"\n") != exp:
        raise SystemExit("CORRECTNESS FAIL - no timing run")
    # warm page cache (untimed warmup)
    run_solver(args.file, jvm, exe=args.exe)
    times = []
    for _ in range(args.runs):
        dt, _, _ = run_solver(args.file, jvm, exe=args.exe)
        times.append(dt * 1000)
    # one timed run with phase timers
    _, _, err = run_solver(args.file, jvm, timer=True, exe=args.exe)
    phases = {"map": "", "work": "", "merge": "", "print": "", "ties": ""}
    for part in err.strip().splitlines()[-1].split("|"):
        k, _, v = part.strip().partition(" ")
        phases[k] = v.replace(" ms", "")
    med = statistics.median(times)
    mn = min(times)
    spread = max(times) - mn
    rps = rows / (mn / 1000)
    cycles_per_row = 2.7e9 * (mn / 1000) / rows
    row = {
        "cycle": args.cycle, "date": time.strftime("%Y-%m-%d %H:%M"), "tag": args.tag,
        "change": args.change, "dataset": Path(args.file).name, "rows": rows,
        "threads": 1, "runs": args.runs,
        "median_ms": f"{med:.1f}", "min_ms": f"{mn:.1f}", "spread_ms": f"{spread:.1f}",
        "rows_per_s_per_core": f"{rps:,.0f}", "cycles_per_row": f"{cycles_per_row:.2f}",
        "phase_map_ms": phases["map"], "phase_work_ms": phases["work"],
        "phase_merge_ms": phases["merge"], "phase_print_ms": phases["print"],
        "ties": phases["ties"], "keep": args.keep, "reason": args.reason,
        "notes": args.notes,
    }
    new = not LEDGER.exists()
    with open(LEDGER, "a", newline="") as fh:
        w = csv.DictWriter(fh, fieldnames=COLS)
        if new:
            w.writeheader()
        w.writerow(row)
    print(f"{args.tag}: median {med:.1f} ms, min {mn:.1f} ms, spread {spread:.1f} ms, "
          f"{rps:,.0f} rows/s/core, {cycles_per_row:.2f} cycles/row")
    print(f"  phases: map {phases['map']} work {phases['work']} merge {phases['merge']} "
          f"print {phases['print']} ties {phases['ties']}")
    return row


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("verify")
    v.add_argument("--files", nargs="*")
    v.add_argument("--cp", default="")
    v.add_argument("--class", dest="klass", default="")
    b = sub.add_parser("bench")
    b.add_argument("--tag", required=True)
    b.add_argument("--change", default="")
    b.add_argument("--file", default=str(ROOT / "data" / "m10m.txt"))
    b.add_argument("--runs", type=int, default=5)
    b.add_argument("--jvm", default="")
    b.add_argument("--exe", default="")
    b.add_argument("--cp", default="")
    b.add_argument("--class", dest="klass", default="")
    b.add_argument("--cycle", default="")
    b.add_argument("--keep", default="")
    b.add_argument("--reason", default="")
    b.add_argument("--notes", default="")
    args = ap.parse_args()
    if args.cp:
        globals()["CP"] = str(ROOT / args.cp) if not args.cp.startswith("/") else args.cp
    if args.klass:
        globals()["CLASS"] = args.klass
    if args.cmd == "verify":
        sys.exit(0 if verify(args.files) else 1)
    bench(args)


if __name__ == "__main__":
    main()
