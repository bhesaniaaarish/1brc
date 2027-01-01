#!/usr/bin/env bash
# Regression suite for the 1BRC solver. Author: Aarish Bhesania
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$HERE"
mkdir -p build out
JAVA=${JAVA:-java}; JAVAC=${JAVAC:-javac}
JVM_FLAGS=${JVM_FLAGS:-"-XX:-TieredCompilation -XX:+UseSerialGC -Xms256m -Xmx256m -XX:-UsePerfData"}
$JAVAC -d build CalculateAverage.java Reference.java Generator.java
check() {
  name=$1; rows=$2; seed=$3; stations=$4; mode=$5; csv=$6
  $JAVA $JVM_FLAGS -cp build Generator "$rows" "out/$name.txt" "$seed" "$stations" "$mode" "$csv"
  $JAVA $JVM_FLAGS -cp build Reference "out/$name.txt" > "out/$name.expected"
  $JAVA $JVM_FLAGS -cp build CalculateAverage "out/$name.txt" > "out/$name.actual"
  if cmp -s <(head -c -1 "out/$name.expected") "out/$name.actual"; then
    echo "PASS $name"
  else
    echo "FAIL $name"; exit 1
  fi
}
check official 1000000 42 413 default data/stations_short.txt
check heavy 1000000 43 413 default data/stations.txt
check long 200000 44 413 long data/stations_short.txt
check utf8 200000 45 413 utf8 data/stations_short.txt
check many 1000000 46 10000 default data/stations_short.txt
check fresh 1000000 20270105 413 default data/stations_short.txt
echo "ALL PASS"
