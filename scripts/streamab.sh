#!/bin/bash
# interleaved streaming A/B: streamab.sh <cpA> "<argsA>" <cpB> "<argsB>" [rounds]
CPA=$1; ARGA=$2; CPB=$3; ARGB=$4; ROUNDS=${5:-4}
source "$(dirname "$0")/env.sh"
cd "$(dirname "$0")/.."
JVMF="-XX:-TieredCompilation -XX:+UseSerialGC -Xms128m -Xmx128m -XX:-UsePerfData"
run() { java $JOPTS $JVMF $2 -Dtimer=true -Dpasses=3 -cp "$1" CalculateAverage data/o50m.txt 2>&1 >/dev/null | grep "^pass 2" | sed 's/.*work \([0-9.]*\) ms/\1/'; }
bestA=999999; bestB=999999
for i in $(seq 1 $ROUNDS); do
  a=$(run "$CPA" "$ARGA"); b=$(run "$CPB" "$ARGB")
  bestA=$(python3 -c "print(min($bestA,$a))"); bestB=$(python3 -c "print(min($bestB,$b))")
  echo "  round $i: A=$a B=$b"
done
python3 -c "
print(f'A min {$bestA} ms -> {50_000_000/($bestA/1000)/1e6:.1f} M rows/s ; B min {$bestB} ms -> {50_000_000/($bestB/1000)/1e6:.1f} M rows/s ; B/A {$bestB/$bestA:.3f}')"
