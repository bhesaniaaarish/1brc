#!/bin/bash
# steady-state helper: min pass-2 work time over N runs (diagnostic, not the headline)
# usage: steady.sh <classpath> [runs] [extra java args...]
CP=$1; RUNS=${2:-3}; shift 2
source "$(dirname "$0")/env.sh"
cd "$(dirname "$0")/.."
JVMF="-XX:-TieredCompilation -XX:+UseSerialGC -Xms128m -Xmx128m -XX:-UsePerfData"
best=999999
for i in $(seq 1 $RUNS); do
  t=$(java $JOPTS $JVMF "$@" -Dtimer=true -Dpasses=3 -cp "$CP" CalculateAverage data/m10m.txt 2>&1 >/dev/null | grep "^pass 2" | sed 's/.*work \([0-9.]*\) ms/\1/')
  best=$(python3 -c "print(min($best,$t))")
done
python3 -c "print(f'steady min pass2 = $best ms -> {10_000_000/($best/1000)/1e6:.1f} M rows/s/core, {$best*1e6/10_000_000*2.7:.1f} cycles/row')"
