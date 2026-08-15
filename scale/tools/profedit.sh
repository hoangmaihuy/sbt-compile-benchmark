#!/usr/bin/env bash
# CPU-profile one single-file-edit compile with async-profiler.
#   usage: tools/profedit.sh <output-name>     # writes local/<output-name>.collapsed
# The sbt server must already be running for this directory (any `sbt` command starts one).
# Set SBT_PID to skip pid discovery.
R=$(cd "$(dirname "$0")/.." && pwd)
cd "$R" || exit 1
. "$R/tools/lib.sh"

if [ -z "$1" ]; then
  echo "usage: tools/profedit.sh <output-name>   # writes local/<output-name>.collapsed"
  exit 2
fi
require_java
require python3
require asprof "https://github.com/async-profiler/async-profiler"
mkdir -p local

PID=$(sbt_pid) || true
if [ -z "$PID" ]; then
  echo "no sbt server found for $R — start one (e.g. 'sbt \"app/Compile/compile\"') or set SBT_PID"
  exit 1
fi
echo "profiling pid=$PID"

sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" m1/src/main/scala/Edit.scala
asprof -e "${PROF_EVENT:-cpu}" -d "${PROF_SECONDS:-60}" -o collapsed -f "local/$1.collapsed" "$PID" > /dev/null 2>&1 &
sleep 1
echo "elapsed: $(timed "local/$1-run.log" "$SBT" -batch -no-colors "app/Compile/compile") s"
wait
echo "modules recompiled: $(recompiled "local/$1-run.log")"
echo "samples written to local/$1.collapsed ($(wc -l < "local/$1.collapsed" | tr -d ' ') stacks)"
