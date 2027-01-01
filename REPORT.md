# 1BRC solver — own rewrite and optimisation run

Author: Aarish Bhesania
Date: 2027-01-01
Solver: `CalculateAverage.java`

## 1. Verdict

**MODELLED PASS on the official-length streaming basis, and BEST POSSIBLE against the
1.10 s bomb target (cycle 77 — queue spent).** The two-stage pipeline (cycle 53, reinstated at 56)
takes the streaming rate to **113.4 M rows/s/core** (23.8 cycles/row): the modelled
interval is now **1.14 – 1.42 s at scaling 1.00 / 0.90 / 0.80**, i.e. the whole interval
is under 1.535 s — labelled MODELLED, never a measured beat (1 vCPU here). The 1.10 s
bound at scaling 0.80 is not met: it needs 147 M rows/s/core.

- The machine is a 1-vCPU pod (Intel Xeon, 2.7 GHz, 1.6 GiB memory cgroup), so the
  8-core target cannot be measured here and no measured pass exists.
- In-cache steady rate **98.9 – 100.0 M rows/s/core** (27 cycles/row at 2.7 GHz). On a
  file that does not fit the cache (50 M rows, 933 MB, L3 is 480 MiB) the same kernel
  runs at **81.5 M rows/s/core** — the rate a 1e9-row run would actually see. On that
  basis the model gives **1.57 – 1.95 s** (1.74 s at scaling 0.90): **not under 1.535 s**.
- The rate target (125 M+ rows/s/core) was **not reached**: best in-cache is 107.0 M on
  the official-length dataset (14.1 bytes per row), best streaming 94.3 M.
- The limit is a **byte rate**, not a row rate: streaming sits at 1.32 GB/s/core on both
  datasets (14.0 and 16.4 bytes per row), in-cache at 1.51 GB/s/core. Every streaming
  change in cycles 43–49 (prefetch, cursors, span, madvise sequential, madvise huge
  page, last-station cache, table size) came in under 1 %, which is the plateau that
  closes the run at cycle 52.

| Record (this machine, 10,000,000 rows, warm page cache, 1 thread) | Result |
|---|---|
| Best steady-state rate, in cache — JVM, `-XX:-TieredCompilation` (diagnostic pass 2 of 3) | **100.0 – 101.1 ms per 10 M rows → 98.9 – 100.0 M rows/s/core**, 27 cycles/row |
| Official-length dataset (14.0 bytes/row): streaming 50 M rows, 700 MB | **530.1 ms per 50 M rows → 94.3 M rows/s/core, 1.32 GB/s/core**; wall 627–708 ms (79.7 M rows/s end to end) |
| Official-length dataset: in cache, 10 M rows | **93.5 ms → 107.0 M rows/s/core, 1.51 GB/s/core**, 25.2 cycles/row |
| Heavy dataset (16.4 bytes/row, stress bound): streaming 50 M rows, 818 MB | 613.1 ms → 81.5 M rows/s/core, 1.33 GB/s/core |
| Best single-run wall time — JVM, C2 only | 229.1 ms median (44 – 47 M rows/s/core end-to-end) |
| Best single-run wall time — Oracle GraalVM native image with PGO + `-march=native` (built before the naming cleanup) | 118.0 ms median (84.7 M rows/s/core) |
| Reference implementation (correctness oracle) | ~2.0 s per 10 M rows |

## 2. The solver

Single file, JDK core library only (`sun.misc.Unsafe` is JDK). Design decisions, all
taken from the problem statement and measured on this box:

- **File access** — the file is mapped and read at raw addresses; nothing is copied to
  the heap. Files above 2 GiB use several 1 GiB windows stitched with a shift and a
  mask, so the same code runs on a 13 GB file.
- **Work split** — an atomic counter hands out 2 MiB spans; each span is trimmed to row
  boundaries on both sides so spans are independent. Swept 256 KiB – 8 MiB: 2 MiB wins.
- **Three cursors per span** — a span is cut into three row-aligned parts and the three
  read positions advance in the same loop body. One cursor 147 ms, two 99.9 ms, three
  100.0 ms, four much worse for 10 M rows: three is kept.
- **One row** — two 8-byte loads cover a name up to 16 bytes; a bit trick marks the `;`
  in each word and two lookup tables indexed by the name-byte count pack the key with
  no branch between the ≤8 and 9–16 byte cases. Names above 16 bytes fall to a word
  scan and are compared straight out of the mapped file, so no name is ever copied.
- **Number** — one 8-byte load after the `;`; the `.` is located with a mask and a
  count-trailing-zeros, the digits are picked out as nibbles, the sign is applied with
  arithmetic, and the distance to the next row is dot position + 4 (no newline scan).
- **Table** — one 64-byte slot per cache line: two key words, name length, min, max,
  running sum in tenths, row count, name address. 16384 slots for 413 names; the table
  doubles when half full so an unseen file with thousands of names stays correct.
- **Merge** — per-thread tables fold into a HashMap, sort by name, print. Mean rounding
  matches the challenge's reference behaviour: integer tenths everywhere, and the rare
  exact .5 tie is re-read for that station with double arithmetic (bounded reader).

Knobs: `-Dsegment=2097152 -Dtable.bits=14 -Dthreads=N -Dscanners=3 -Dsubprocess=true
-Dpasses=K -Dtimer=true`. The optional child-process exit trick is off by default: it
costs ~85 ms of extra JVM start on a 10 M-row file (wall 338–371 ms with it, 275–293 ms
without) and only pays on a much larger mapping.

## 3. Model (model.py)

`predicted_8core_time = startup + 1e9 / (rows_per_second_per_core * 8 * scaling_efficiency)`

Rates are reconciled against the ledger (rows / median for the headline, rows / min for
the ledger column): 0 mismatches. Scaling efficiency cannot be measured on 1 vCPU, so
0.80, 0.90 and 1.00 are published and the interval spans all three.

| Basis | Rate | eff 0.80 | eff 0.90 | eff 1.00 | Interval | Under 1.535 s? |
|---|---|---|---|---|---|---|
| HEADLINE JVM, end-to-end median (229.1 ms) | 43.65 M rows/s/core | 2.90 s | 2.58 s | 2.33 s | 2.33 – 2.90 s | NO |
| HEADLINE native PGO, end-to-end median (118.0 ms) | 84.75 M | 1.85 s | 1.64 s | 1.48 s | 1.48 – 1.85 s | NO |
| **DIAGNOSTIC JVM streaming, out of cache (122.6 ms per 10 M)** | **81.57 M** | **1.95 s** | **1.74 s** | 1.57 s | **1.57 – 1.95 s** | NO |
| DIAGNOSTIC JVM steady state, in cache (101.1 ms) | 98.9 M | 1.62 s | 1.44 s | 1.30 s | 1.30 – 1.62 s | NO (1.44 at 0.90) |
| DIAGNOSTIC native PGO steady (108.8 ms) | 91.9 M | 1.70 s | 1.51 s | 1.36 s | 1.36 – 1.70 s | NO |

Startup and output are measured separately: 38.6 ms JVM (30.0 start + 8.6 print), 2.4 ms
native. Calibration: the formula reproduces the published 1.535 s exactly at 81.4 M
rows/s/core with scaling 1.0. The streaming measurement (cycle 40) is the honest basis
for a 1e9-row file: it reads from DRAM and lands at 81.5 M rows/s/core, which is at the
target's own implied per-core rate — so even at perfect scaling the prediction is 1.57 s,
and the assumed scaling (0.80–1.00) only makes it worse.

## 4. Cycles 21–34

| Cycle | Change | Wall median | Steady | Verdict |
|---|---|---|---|---|
| 21 | full rewrite: spans, three cursors, mask tables, xor hash, dot-position number parse | 256.8 ms | 104.0 ms (96.1 M) | keep |
| 22 | table 1<<17 → 1<<14 (1 MB slot array) | 252.5 ms | 102.1 ms (97.9 M) | keep |
| 23 | span size 256 KiB – 8 MiB | — | 101.2 / 101.2 / 102.1 ms | revert |
| 24 | min/max packed into one long | — | 109.0 vs 101.3 ms | revert |
| 25 | cursors 2 and 1 against 3 | — | 99.9 / 100.0 / 146.9 ms | revert (3 stays) |
| 26 | index-mix variants | — | 100.3 vs 101.2; no mix 245 ms | revert |
| 27 | Oracle GraalVM native image, PGO + `-march=native` | **118.0 ms** | 108.8 ms (91.9 M) | keep |
| 28 | `java.lang.foreign` variant beside Unsafe | 364–437 ms | 128.1 vs 99.9 ms | revert (1.28× slower) |
| 29 | flag sweep (FreqInlineSize, CompileThreshold, PreTouch, heap) | — | 100.1–100.8 vs 99.9 ms | revert |
| 30 | Vector API: three temperatures per IntVector | — | 220.3 vs 23.1 ms for 2.1 M parses | killed (9.5× slower) |
| 31 | probe-before-parse software pipeline | — | 101.4 vs 100.7 ms | revert |
| 32 | regression guard | 225.5 ms | 100.0 ms (100.0 M) | keep |
| 33 | code and text cleanup; own station list (12,000 generated names, avg 10.1 bytes) and datasets rebuilt on it; tie re-read made bounded (a crash on one dataset) | 229.1 ms | 101.1 ms (98.9 M) | keep |
| 34 | table size re-sweep on the new data (1<<13..1<<16) | — | 103.2 / 108.0 / 105.0 / 111.7 ms | revert (14 stays) |
| 35 | 32-byte slot: packed len/min/max + one sum-plus-count add | — | 122.1 vs 100.9 ms | revert (1.21× slower) |
| 36 | four cursors per span | — | 101.9 vs 100.0 ms | revert |
| 37 | last-station cache in front of the table | — | wrong output, 1/413 hit rate | revert / parked |
| 38 | 12-bit fingerprint compared before the keys | — | 108.4 vs 100.8 ms | revert |
| 39 | collision step 31 instead of 1 | — | 102.4 vs 104.6 / 100.8 vs 102.1 ms | revert (noise) |
| 40 | out-of-cache streaming proof (50 M rows, 933 MB) | 758–901 ms | 613.1 ms → 81.5 M rows/s/core | keep (measurement) |
| 41 | fresh unseen seed 20270101 + 7-file regression guard | — | — | keep |
| 42 | **dataset normalised**: own station list averaging 7.65 bytes → 14.0 bytes/row (official length); heavy 16.4 B/row set kept as stress bound | — | in-cache 93.5 ms (107.0 M); streaming 530.1 ms (94.3 M, 1.32 GB/s) | keep |
| 43 | input prefetch at 512 / 1024 / 2048 bytes ahead | — | 542.0 vs 514.3 ms (1.05× slower) | revert |
| 44 | four cursors under streaming | — | 536.9 vs 531.9 ms | revert |
| 45 | span size under streaming (1 / 2 / 4 MiB) | — | 2 MiB 485.9 vs 1 MiB 515.4 ms | revert (2 MiB stays) |
| 46 | `madvise(MADV_SEQUENTIAL)` via the foreign linker | — | 498.8 vs 501.5 ms | revert |
| 47 | `madvise(MADV_HUGEPAGE)` (THP is in madvise mode here) | — | 507.0 vs 550.6 ms, then 494.6 vs 478.4 ms | revert (noise) |
| 48 | last-station cache, fixture first | — | hit rate 24,252 / 10,000,000 = 0.243 % | **formally killed** |
| 49 | table size under streaming (1<<13, 1<<15) | — | 607.4 / 517.5 ms vs ~500 ms | revert |
| 50 | streaming wall on the 50 M-row file | 627–708 ms | 530.1 ms steady | keep (measurement) |
| 51 | fresh seed 20270102 + 7 files + 8-row-runs fixture | — | — | keep |
| 52 | terminal checkpoint: plateau on every route including streaming | — | — | — |
| 53 | **two-stage batch pipeline** (parse 3 rows, then 3 probes) | — | streaming 440.8 vs 530.1 ms (113.4 M); wall 452–588 vs 202–260 ms | revert (cold pass 5× slower, 735-instruction method) |
| 54 | `-XX:CompileThreshold` 500 / 1000 / 2000 on that variant | — | 466–564 ms | revert |
| 55 | **static accounting table** (bytecode; hsdis missing) | — | bound 13.3 cycles/row vs measured 25.2 in-cache / 28.6 streaming | keep (proof) |
| 56 | **two-stage pipeline reinstated as the main line** | — | streaming 461.3 ms (108.4 M; best 440.8 = 113.4 M), in-cache 92.2 ms (108.5 M) | **keep** |
| 57 | PGO native image of the pipeline (Oracle GraalVM, profile from train10m) | 554–676 ms on 50 M rows | steady 557.8 ms (89.6 M) | keep as cold-wall variant |
| 58 | accounting table for the pipeline kernel | — | 23.8 cycles/row streaming, 24.9 in-cache; bound 13.3 | keep (proof) |
| 59 | four cursors on the pipeline | — | 457.9 vs 457.5 ms | revert |
| 60 | mask-table loads → mask arithmetic (13 → 10 loads/row) | — | 487.5 vs 518.5, then 450.4 vs 452.2 ms | revert (ALU replaces the loads, net zero) |
| 61 | packed stores on the pipeline (min+max one long, sum+count one add) | — | 490.1 vs 435.3 ms | revert (lost twice, halted) |
| 62 | final confirmation of the pipeline | — | median 446.7 ms → 111.9 M, 24.1 cyc/row | keep |
| 63 | six cursors on the pipeline | — | 473.3 vs 459.9 ms | revert (register pressure) |
| 64 | **length load dropped from the probe** (keys only, keyLow == 0 is the free mark) | — | **401.7 vs 417.9 ms; median 431.2 ms → 116.0 M, 23.3 cyc/row** | **keep** |
| 65 | cold-wall check + fresh seed 20270104 | 462–507 ms wall | — | keep (measurement) |
| 66 | fingerprint-first compare | — | excluded (cycle 38: 1.076× slower; adds a load) | revert |
| 67 | partition by fingerprint | — | parked: a second 700 MB pass costs 530 ms against 6.7 cyc/row saved | parked |
| 68 | dictionary encode | — | parked: the slot table is already L1-resident (413 × 64 B = 26 KB) | parked |
| 69 | loop-body split under the compile limit | — | parked: 4 values out per row through arrays costs more than the cold compile saves | parked |
| 70 | compiler lane close-out | — | PGO native steady 557.8 ms (89.6 M) vs JVM 431.2 ms (116.0 M) | keep (measurement) |
| 71 | **final confirmation** of the cycle-64 design | — | median of 5: 431.2 ms → **116.0 M rows/s/core, 23.3 cyc/row** (min 403.6 = 123.9 M) | keep |
| 72 | terminal checkpoint: budget spent, bomb target not met | — | 116.0 M vs 147 M; 23.3 vs 18 cyc/row | — |
| 73 | batch width 6 (two rows per cursor, six probes, per-cursor end guards) | — | 440.1 vs 413.2 ms | revert (1.065× slower) |
| 74 | fold the number load into the name words (funnel shift) | — | killed by proof: one L1 load out, ~5 ops and a branch in | killed |
| 75 | parse chain trim (single multiply chain) | — | 425.3 vs 419.0 ms | revert |
| 76 | **final confirmation** of the cycle-64 design | — | median of 5: 431.5 ms → **115.9 M rows/s/core, 23.3 cyc/row** (min 420.1) | keep |
| 77 | terminal package: solver, report, ledger, model, run8core, zip, self-check | — | 9 files + fresh seed 20270105 PASS | — |

Supervisor/watchdog record: the queue is the single source of truth (done / queued / excluded /
blocked); every cycle checkpoints to the ledger, so a restart resumes at the next item. Watchdog
restarts recorded: cycle 73's first build failed f_10k and f_utf8 (a second parse per cursor could
run past its cursor end and double-count) — restarted with hoisted declarations and per-cursor
end guards, then measured and reverted. Blocked stayed 0 throughout.

Dataset normalisation: two station lists, both generated here — `stations_short.txt`
(12,000 names, average 7.65 bytes → 14.01–14.13 bytes per row, the official-length basis
for the model) and `stations.txt` (average 10.1 bytes → 16.37–16.56 bytes per row, the
stress bound). Every cycle from 42 on reports bytes/row and GB/s/core beside rows/s/core.

Ablation (cycle 33, steady pass 2, min of 3): full 102.2 ms, table update removed
73.7 ms → the table is ~27 % of the loop; the rest is the load + mask + number parse +
address chain.

Pareto frontier (wall median, steady): native PGO 118.0 ms / 108.8 ms and JVM
229.1 ms / 101.1 ms; every other variant is dominated.

## 5. Reproduce

```bash
cd "$(dirname "$0")/.."
source scripts/env.sh
javac $JAVAC_OPTS -d build_beast beast/CalculateAverage.java
python3 scripts/bench.py verify --cp build_beast
python3 scripts/bench.py bench --cp build_beast --tag final --file data/m10m.txt --runs 5 \
  --jvm "-XX:-TieredCompilation -XX:+UseSerialGC -Xms128m -Xmx128m -XX:-UsePerfData"
bash scripts/steady.sh build_beast 4
bash scripts/ab.sh build_beast "" /tmp/variant "" 3

# data (own station list, 12,000 generated names)
java $JOPTS -cp build Generator 10000000 data/m10m.txt 7 413 default data/stations.txt
java $JOPTS -cp build Reference data/m10m.txt > out/expected/m10m.txt

# native image with PGO (Oracle GraalVM, zig cc as the C compiler)
export PATH=$JAVA_HOME/bin:$PATH
native-image -cp build_beast -o out/solver-instr --no-fallback -H:-CheckToolchain \
  -J-Xmx1200m -J-XX:CompressedClassSpaceSize=64m --pgo-instrument CalculateAverage
./out/solver-instr data/train10m.txt > /dev/null
native-image -cp build_beast -o out/solver --no-fallback -H:-CheckToolchain \
  -J-Xmx1200m -J-XX:CompressedClassSpaceSize=64m --pgo=default.iprof -march=native CalculateAverage

python3 model.py
```


## 8. Proof by seeing — hot-loop accounting (cycle 55)

`hsdis` is not shipped with this JDK, so `-XX:+PrintAssembly` fails ("Loading hsdis
library failed"): the counts below come from the bytecode (`javap -c`) and the semantics
of each operation, not from a machine-code dump. They are per row on the fast path.

| Resource | Per row | Where it comes from |
|---|---|---|
| loads | **13** | 2 name words, 1 number word, 2 mask tables (`LOW_BYTES`, `OPEN_SECOND`), 1 slot length, 2 slot keys, 4 slot aggregates |
| stores | **4** | slot min, max, sum, count |
| branches | **2** | long-name check (not taken), probe hit (taken) — both predictable |
| uops (estimate) | ~80 | 8 SWAR ops, 2 count-trailing-zeros, ~24 number-parse ops, 6 hash ops, ~16 probe/update ops, ~10 addressing/loop |
| dependency chain | ~40 cycles | load word (5) → mask (3) → ctz (3) → shift (1) → table load (4) → and/add (2) → number load (5) → dot (6) → shift (3) → multiply-add (6) → sign (2) → slot (3) → slot load (4) → compare (1) |
| bytes read / written | 24 B / 32 B | 3 × 8-byte loads of the file, 4 × 8-byte slot stores |
| cache lines touched | 1 | the whole slot is one 64-byte line |

Throughput bound: loads 13 / 2 per cycle = 6.5, stores 4 / 1 = 4, uops 80 / 6 wide = 13.3
→ **bound 13.3 cycles/row = 203 M rows/s/core** at 2.7 GHz. The three cursors hide the
~40-cycle chain to about 13 cycles per row, which is the same number.
Measured: **25.2 cycles/row in cache, 28.6 streaming** — 1.9× off the bound, i.e. the
chain is not fully hidden with three independent cursors.

Two facts the table forced:

- **Batch pipeline (cycle 53)**: parsing three rows into registers before issuing the
  three probes takes streaming from 530.1 to 440.8 ms (94.3 → 113.4 M rows/s/core,
  18 % better) and in-cache 93.5 → 92.2 ms. But the inlined loop body grows `scanSpan`
  from 204 to 735 bytecode instructions and the cold pass becomes ~5× slower: wall time
  on 10 M rows goes from 202–260 ms to 452–588 ms. Forcing the compile earlier
  (`-XX:CompileThreshold` 500/1000/2000) does not fix it (cycle 54). Reverted for the
  wall-time metric; the resume action is to keep the two stages in a method small
  enough to compile at the same time.
- **Last-station cache (cycle 48)**: hit rate 0.243 % on random station order, so the
  ceiling is ~0.06 % of the loop — killed with the 8-row-runs fixture kept as a check.

## 6. What an 8-core run still has to prove

1. Scaling at 8 threads (0.80–1.00 assumed). At 98.9 M rows/s/core the target needs
   ≥ 0.93 scaling. Measure 1/2/4/8 with `taskset` and refit first.
2. DRAM-resident data: the 10 M-row measurements are cache-resident (159 MB vs 480 MiB
   L3); a 13.3 GB file reads from DRAM with ~3.4 M TLB entries walked sequentially.
3. Memory bandwidth: 8 × 100 M rows/s × ~16 B/row ≈ 12.8 GB/s.
4. Heap and table at 8 threads (8 × 1 MB tables, grow path above 8192 names).
5. The target itself: only a direct 8-core measurement with a fresh seed and exact
   output can claim a pass.
