#!/bin/bash
# streaming (out-of-cache) steady-state helper: min pass-2 work time on the 50M-row file
# usage: stream.sh <classpath> [runs] [extra java args...]
CP=$1; RUNS=${2:-3}; shift 2
source "$(dirname "$0")/env.sh"
cd "$(dirname "$0")/.."
JVMF="-XX:-TieredCompilation -XX:+UseSerialGC -Xms128m -Xmx128m -XX:-UsePerfData"
best=999999
for i in $(seq 1 $RUNS); do
  t=$(java $JOPTS $JVMF "$@" -Dtimer=true -Dpasses=3 -cp "$CP" CalculateAverage data/o50m.txt 2>&1 >/dev/null | grep "^pass 2" | sed 's/.*work \([0-9.]*\) ms/\1/')
  best=$(python3 -c "print(min($best,$t))")
done
python3 -c "print(f'stream min pass2 = $best ms per 50M rows -> {50_000_000/($best/1000)/1e6:.1f} M rows/s/core, {14.01*1e9/($best/1000)/1e9:.2f} GB/s/core')"
