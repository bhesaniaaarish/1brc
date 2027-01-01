# 8-core run package — 1BRC solver

Author: Aarish Bhesania

Everything here runs with a JDK 21+ and nothing else. `CalculateAverage.java` is the
final solver (single file, JDK core library only, `sun.misc.Unsafe` is JDK).

## Files

| File | What it is |
|---|---|
| `CalculateAverage.java` | the solver: `java CalculateAverage [measurements.txt]` |
| `Generator.java` | dataset generator: `java Generator <rows> <out> <seed> [stations] [mode] [csv]` |
| `Reference.java` | slow reference (official baseline semantics), the correctness oracle |
| `bench8.sh` | build → generate → verify → time → PASS/NOT YET |
| `data/stations_short.txt` | 12,000 generated station names used by the generator |

## Run

```bash
bash bench8.sh 1000000000 12345 5     # 1e9 rows, fresh seed, 5 timed runs
```

or by hand:

```bash
javac -d build CalculateAverage.java Reference.java Generator.java
java -cp build Generator 1000000000 data/measurements.txt 12345 413 default data/stations_short.txt
java -XX:-TieredCompilation -XX:+UseSerialGC -Xms256m -Xmx256m -cp build CalculateAverage data/measurements.txt > out.txt
```

On a machine with 8 cores the solver starts `min(8, availableProcessors())` threads
automatically (`-Dthreads=N` overrides). A 1e9-row file is 13.3 GB; make sure the file
is in page cache before timing (run once untimed), and give the JVM enough heap for
8 × 512 KB tables (256 MB is ample).

## Expected result and pass threshold

| | |
|---|---|
| Pass threshold | **median wall time < 1.535 s** for 1,000,000,000 rows on 8 physical cores, warm page cache, exact output |
| Per-core rate measured on the build machine (1 vCPU, 2.7 GHz), official-length dataset 14.0 B/row | **115.9 M rows/s/core streaming** median of 5 (50 M rows, 23.3 cycles/row) |
| Modelled 8-core interval, scaling 1.00 / 0.90 / 0.80 | **1.12 / 1.24 / 1.39 s**, fully under 1.535 s, MODELLED only |
| Scaling assumption | 0.80 to 1.00 efficiency is assumed, not measured. An 8-core run must record scaling at 1, 2, 4 and 8 threads to establish it |
| Dataset | `bench8.sh` generates from `data/stations_short.txt`, the official-length basis (14.0 B/row). `data/stations.txt` is the heavier stress set (16.4 B/row) |

If the run lands outside 1.12 to 1.39 s, measure scaling at 1, 2, 4, 8 threads with
`taskset` and refit, and check the file is fully cached.

## Regression suite

```bash
bash verify.sh
```

Generates official-length, heavy, long-name, UTF-8, 10,000-station and fresh-seed
datasets and checks the solver against the reference on every one.

## Optional: PGO native image (Oracle GraalVM, free)

GraalVM CE has no PGO; Oracle GraalVM 21.0.12 does. The PGO build is the fastest
single-run variant (118.0 ms per 10 M rows vs 225.5 ms for the JVM) but its steady state
is a little slower (91.9 vs 100.0 M rows/s/core):

```bash
native-image -cp build -o calcavg-pgo-instr --no-fallback --pgo-instrument -march=native CalculateAverage
./calcavg-pgo-instr data/train.txt > /dev/null        # training file with a DIFFERENT seed
native-image -cp build -o calcavg-pgo --no-fallback --pgo=default.iprof -march=native CalculateAverage
./calcavg-pgo data/measurements.txt
```

## Notes

- On a pod where the JVM cannot reserve its default 1 GiB compressed class space, add
  `-XX:CompressedClassSpaceSize=64m -XX:ReservedCodeCacheSize=64m`.
- A GraalVM CE native image is faster on short runs (no JIT warm-up) but slower in
  steady state on this code: 52.5 vs 64.1 M rows/s/core. For a 1e9-row run the JVM is
  the better choice. Build it with:
  `native-image -cp build -o calcavg --no-fallback CalculateAverage` (needs a C
  toolchain; a `zig cc` wrapper named `gcc` works with `-H:-CheckToolchain`).
- Correctness is checked before any timing: any output difference is a fail, whatever
  the speed.
