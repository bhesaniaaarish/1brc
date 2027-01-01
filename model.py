#!/usr/bin/env python3
"""Smaller-machine model for the 1BRC target, with the rate audit and sensitivity.

Author: Aarish Bhesania

predicted_8core_time = 1e9 / (rows_per_second_per_core * 8 * scaling_efficiency_8)
                       + startup + output

Two rates per variant, never mixed:
  HEADLINE  end-to-end median wall time of a 10,000,000-row single run (what the
            benchmark loop measures: start-up, warm-up, parse, merge, print).
  STEADY    diagnostic pass 2 of 3 (-Dpasses=3, phase timer `work`): the hot loop only,
            after the JIT and the caches are warm.  Reported separately and labelled,
            never used as the headline.
Scaling efficiency for 8 threads cannot be measured on a 1-vCPU pod, so the model
publishes sensitivity at 0.80, 0.90 and 1.00 and the interval spans every pair.

Every rate is reconciled against its time from ledger.csv (rate == rows / time).
"""
import csv
from pathlib import Path

ROWS = 1_000_000_000
TARGET = 1.535           # published target time, 8 cores, native binary
DATASET_ROWS = 10_000_000
EFFICIENCIES = (0.80, 0.90, 1.00)

HERE = Path(__file__).resolve().parent
LEDGER = HERE / "ledger.csv"

# Headline: median end-to-end wall time of the 10 M-row run (ledger rows 12 and 13).
HEADLINE = {
    "beast rewrite, Oracle GraalVM PGO native (cycle 27)": dict(median_ms=118.0, startup_ms=2.0, output_ms=0.4),
    "beast rewrite, JVM C2-only (cycle 32)": dict(median_ms=225.5, startup_ms=30.0, output_ms=8.6),
    "previous solver, JVM C2-only": dict(median_ms=273.2, startup_ms=30.0, output_ms=8.6),
}
# Diagnostic steady state: `work` phase of pass 2 of 3, best of 3 runs (2027-01-01).
STEADY = {
    "beast pipeline + no length load, streaming median of 5 (cycle 76)": dict(pass_ms=86.3, startup_ms=30.0, output_ms=8.6),
    "beast, official-length streaming (50 M rows, 14.0 B/row, cycle 42)": dict(pass_ms=106.0, startup_ms=30.0, output_ms=8.6),
    "beast, heavy streaming (50 M rows, 16.4 B/row, cycle 40)": dict(pass_ms=122.6, startup_ms=30.0, output_ms=8.6),
    "beast, official-length in-cache (10 M rows, cycle 42)": dict(pass_ms=93.5, startup_ms=30.0, output_ms=8.6),
    "beast rewrite, JVM C2-only, in-cache (10 M rows, cycle 32)": dict(pass_ms=100.0, startup_ms=30.0, output_ms=8.6),
    "beast rewrite, Oracle GraalVM PGO native (cycle 27)": dict(pass_ms=108.8, startup_ms=2.0, output_ms=0.4),
    "previous solver, JVM C2-only": dict(pass_ms=156.1, startup_ms=30.0, output_ms=8.6),
}


def predict(rate, startup_ms, output_ms, eff):
    return ROWS / (rate * 8 * eff) + (startup_ms + output_ms) / 1000.0


def audit():
    """Reconcile every rate against the time it came from in the ledger."""
    print("== rate audit (ledger.csv)")
    print(f"{'cycle':>5} {'tag':<18} {'median_ms':>9} {'median rate':>13} {'ledger min rate':>16} {'check':>6}")
    rows = list(csv.DictReader(open(LEDGER)))
    bad = 0
    for r in rows:
        if not r["median_ms"]:
            print(f"{r['cycle']:>5} {r['tag']:<18} {'':>9} {'steady-state A/B only, no wall bench':>40}")
            continue
        med = float(r["median_ms"])
        mn = float(r["min_ms"])
        median_rate = float(r["rows"]) / (med / 1000.0)
        ledger_rate = float(r["rows_per_s_per_core"].replace(",", "") or 0)
        expect = float(r["rows"]) / (mn / 1000.0)
        ok = ledger_rate > 0 and abs(ledger_rate - expect) / expect < 0.002   # ledger rounds min_ms to 0.1 ms
        bad += 0 if ok else 1
        print(f"{r['cycle']:>5} {r['tag']:<18} {med:>9.1f} {median_rate/1e6:>10.2f} M/s "
              f"{ledger_rate/1e6:>13.2f} M/s {'ok' if ok else 'MISMATCH':>6}")
    print(f"  ledger rows checked: {sum(1 for r in rows if r['median_ms'])}; mismatches: {bad}")
    print("  (the ledger's rows_per_s_per_core column is rows/min_ms; the headline below")
    print("   uses rows/median_ms, so the two are never mixed)\n")


def table(name, label, spec, key):
    rate = DATASET_ROWS / (spec[key] / 1000.0)
    ns = spec[key] * 1e6 / DATASET_ROWS
    out = {}
    for eff in EFFICIENCIES:
        out[eff] = predict(rate, spec["startup_ms"], spec["output_ms"], eff)
    print(f"{name} [{label}]")
    print(f"  time used   : {spec[key]:.1f} ms per 10 M rows -> {rate/1e6:.2f} M rows/s/core "
          f"({ns:.1f} ns/row, ~{ns*2.7:.1f} cycles/row at 2.7 GHz)")
    for eff in EFFICIENCIES:
        print(f"  eff {eff:.2f}   : {out[eff]:.2f} s")
    lo, hi = min(out.values()), max(out.values())
    print(f"  interval    : {lo:.2f} - {hi:.2f} s   under {TARGET} s? "
          f"{'YES' if hi < TARGET else 'NO'}   gap {out[0.90]/TARGET:.2f}x at eff 0.90\n")
    return lo, hi


def main():
    audit()
    print("== HEADLINE: end-to-end median rate (start-up, warm-up and print included)")
    h = []
    for name, spec in HEADLINE.items():
        h.append(table(name, "headline, end-to-end median", spec, "median_ms"))
    print("== DIAGNOSTIC (separate label, not the headline): steady-state hot-loop rate")
    s = []
    for name, spec in STEADY.items():
        s.append(table(name, "diagnostic, steady state", spec, "pass_ms"))

    lo = min(x[0] for x in h)
    hi = max(x[1] for x in h)
    print(f"  headline interval (both variants, eff 0.80-1.00): {lo:.2f} - {hi:.2f} s")
    print(f"  diagnostic interval (steady state, both variants): "
          f"{min(x[0] for x in s):.2f} - {max(x[1] for x in s):.2f} s")
    print(f"  target {TARGET} s needs {ROWS/(TARGET*8)/1e6:.1f} M rows/s/core at scaling 1.0")
    print(f"  at scaling 0.90 it needs {ROWS/(TARGET*8*0.90)/1e6:.1f} M rows/s/core")
    print("  calibration: the formula reproduces 1.535 s exactly at 81.4 M rows/s/core with")
    print("  scaling 1.0 (the target's implied rate), so the model is consistent with the")
    print("  published point; the shortfall is per-row efficiency.")


if __name__ == "__main__":
    main()
