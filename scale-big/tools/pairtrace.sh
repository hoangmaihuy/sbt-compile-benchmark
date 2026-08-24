#!/usr/bin/env bash
# Paired A/B on the instrumented builds: per repetition each version gets its own fresh cache
# keyspace, one cold build and the three incremental scenarios, with the order of the two versions
# alternating so session drift lands on both equally. Records wall time AND the exact time spent
# inside IO.jar / IO.zip, which is the component the change actually touches.
#   usage: tools/pairtrace.sh "<-D flags>" "<label>" <tag> <reps> [results-file]
R=$(cd "$(dirname "$0")/.." && pwd)
cd "$R" || exit 1
. "$R/tools/lib.sh"
. "$R/tools/parlib.sh"

FLAGS=$1
LABEL=$2
TAG=$3
REPS=${4:-4}
OUT=${5:-local/pairtrace-results.txt}
LOGS=$R/local/trace/$TAG
COUNTER=$R/local/cacheversion.counter
TRACE=$LOGS/trace.tsv
BASE=2.1.0-PZBASE-T
PAR=2.1.0-PZPAR-T

require_java
require python3
mkdir -p "$LOGS"
[ -f "$COUNTER" ] || echo 1000 > "$COUNTER"
next_cv() { local k; k=$(cat "$COUNTER"); echo $((k + 1)) > "$COUNTER"; echo "$k"; }

summarise() { # summarise <tsv> <scenario> <rep> <wall> <version> <extra>
  python3 - "$@" <<'PY'
import sys, collections
path, name, rep, wall, version, extra = sys.argv[1:7]
agg = collections.defaultdict(lambda: [0, 0.0, 0, 0])
bad = 0
for line in open(path, errors="replace"):
    f = line.rstrip("\n").split("\t")
    if len(f) != 4:
        bad += 1; continue
    try:
        kind, entries, ms, out = f[0], int(f[1]), float(f[2]), int(f[3])
    except ValueError:
        bad += 1; continue
    a = agg[kind]
    a[0] += 1; a[1] += ms; a[2] += entries; a[3] += out
parts = []
for kind in ("zip", "jar"):
    c, ms, ent, out = agg.get(kind, [0, 0.0, 0, 0])
    parts.append(f"{kind} {c:>3}call {ms:>8.0f}ms {out/1048576:>6.1f}MiB")
warn = f" [{bad} malformed]" if bad else ""
print(f"   rep{rep} {version:<18} {name:<5} wall={wall:>6}s  " + "  ".join(parts) + f"  {extra}{warn}")
PY
}

scenario() { # scenario <name> <rep> <version> [extra]
  local name=$1 rep=$2 version=$3 extra=${4:-} t
  : > "$TRACE"
  t=$(timed "$LOGS/$version-$rep-$name.log" "$SBT" -batch -no-colors $FLAGS "app/Compile/compile")
  cp "$TRACE" "$LOGS/$version-$rep-$name.tsv"
  summarise "$LOGS/$version-$rep-$name.tsv" "$name" "$rep" "$t" "$version" "$extra"
}

compiled_count() { grep -cE '^\[info\] \[[a-zA-Z0-9_-]+\] compiling ' "$1"; }

# One measurement: a fresh keyspace, a cold build that must genuinely build all 82 modules, then
# the three incremental scenarios. A cold build that hits the intermittent dotty unpickling crash
# leaves the rest of the work to spill into the "no-op", so such an attempt is thrown away whole.
measure() { # measure <version> <rep>
  local version=$1 rep=$2 K N attempt=0
  while [ "$attempt" -lt 4 ]; do
    attempt=$((attempt + 1))
    K=$(next_cv)
    use_version "$version" "$FLAGS -Dsbt.cacheversion=$K -Dparzip.trace.file=$TRACE" || return 1
    "$SBT" -batch -no-colors $FLAGS "clean" > "$LOGS/$version-$rep-clean.log" 2>&1
    scenario cold "$rep" "$version"
    N=$(compiled_count "$LOGS/$version-$rep-cold.log")
    if [ "$N" = "82" ]; then break; fi
    echo "   [discarded $version rep$rep attempt $attempt: cold compiled $N modules, not 82]"
    if [ "$attempt" = "4" ]; then echo "   FATAL: no clean cold build for $version rep$rep"; return 1; fi
  done
  [ "$(symlink_count)" = "0" ] || dereference_outputs > /dev/null
  scenario noop "$rep" "$version"
  N=$(compiled_count "$LOGS/$version-$rep-noop.log")
  [ "$N" = "0" ] || echo "   WARNING: no-op rep$rep $version recompiled $N modules; not a no-op"
  sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" app/src/main/scala/EditApp.scala
  scenario leaf "$rep" "$version"
  sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" m1/src/main/scala/Edit.scala
  scenario deep "$rep" "$version"
}

{
  echo "== $LABEL   [$FLAGS]  reps=$REPS"
  for rep in $(seq 1 "$REPS"); do
    if [ $((rep % 2)) -eq 1 ]; then measure "$BASE" "$rep"; measure "$PAR" "$rep"
    else measure "$PAR" "$rep"; measure "$BASE" "$rep"; fi
  done
  echo
} 2>&1 | tee -a "$OUT"
