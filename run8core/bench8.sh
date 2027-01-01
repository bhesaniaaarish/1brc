#!/usr/bin/env bash
# 8-core run package for the 1BRC solver.  Author: Aarish Bhesania
#
#   ./bench8.sh <rows> [seed] [runs]
#
# Builds the solver, generates a fresh dataset, checks the output content against the reference
# (reference trailing newline removed before cmp), then times <runs> warm runs and reports median / min.  Prints PASS when
# the median is under the official winning time of 1.535 s, otherwise the gap.
set -euo pipefail

ROWS=${1:-1000000000}
SEED=${2:-12345}
RUNS=${3:-5}
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE"
mkdir -p build data out

JAVA=${JAVA:-java}
JAVAC=${JAVAC:-javac}
# -XX:-TieredCompilation skips the C1 profiling pass: measured 287 ms vs 356 ms on a
# 10 M-row run.  SerialGC and a small fixed heap keep start-up flat.
JVM_FLAGS=${JVM_FLAGS:-"-XX:-TieredCompilation -XX:+UseSerialGC -Xms256m -Xmx256m -XX:-UsePerfData"}

echo "== build"
$JAVAC -d build CalculateAverage.java Reference.java Generator.java

echo "== generate $ROWS rows (seed $SEED)"
$JAVA $JVM_FLAGS -cp build Generator "$ROWS" data/measurements.txt "$SEED" 413 default data/stations_short.txt

echo "== correctness"
$JAVA $JVM_FLAGS -cp build Reference data/measurements.txt > out/expected.txt
$JAVA $JVM_FLAGS -cp build CalculateAverage data/measurements.txt > out/actual.txt
# the reference prints a trailing newline, the solver does not
if ! cmp -s <(head -c -1 out/expected.txt) out/actual.txt; then
  echo "CORRECTNESS FAIL - not timing"; exit 1
fi
echo "output content matches the reference exactly, apart from its trailing newline"

echo "== timing ($RUNS runs, warm page cache)"
times=()
$JAVA $JVM_FLAGS -cp build CalculateAverage data/measurements.txt > /dev/null   # warm-up
for i in $(seq 1 "$RUNS"); do
  s=$(date +%s%N)
  $JAVA $JVM_FLAGS -cp build CalculateAverage data/measurements.txt > /dev/null
  e=$(date +%s%N)
  ms=$(( (e - s) / 1000000 ))
  times+=("$ms")
  echo "  run $i: $((ms / 1000)).$(printf '%03d' $((ms % 1000))) s"
done

printf '%s\n' "${times[@]}" | sort -n | awk -v rows="$ROWS" '
  { a[NR] = $1 }
  END {
    med = (NR % 2) ? a[(NR + 1) / 2] : (a[NR / 2] + a[NR / 2 + 1]) / 2
    printf "median %.3f s | min %.3f s | %.1f M rows/s overall\n", med/1000, a[1]/1000, rows / (med/1000) / 1e6
    if (rows != 1000000000) {
      printf "rows=%d: smoke run only, the 1.535 s threshold is for 1,000,000,000 rows\n", rows
    } else if (med < 1535) {
      printf "PASS: median %.3f s is under the 1.535 s target\n", med/1000
    } else {
      printf "NOT YET: median %.3f s, %.2fx the 1.535 s target\n", med/1000, med/1535
    }
  }'
