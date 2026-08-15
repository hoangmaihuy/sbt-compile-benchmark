#!/usr/bin/env bash
# The full measurement matrix: {cache-restored, real files} x {exportJars false, true}
# x {no-op, edit leaf, edit deep dep}, wall times plus a per-task timing pass for each cell.
# Every step is one of the commands documented in ../README.md.
#   usage: tools/matrix.sh [sbt-version]     (default 2.0.6)
R=$(cd "$(dirname "$0")/.." && pwd)
cd "$R" || exit 1
. "$R/tools/lib.sh"

require_java
require python3
mkdir -p local

V=${1:-2.0.6}
RES=local/matrix-results.txt
: > $RES
say() { echo "$@" | tee -a $RES; }
state() { echo "$(symlink_count) symlinks, $(file_count) files, $(jar_count) jars"; }

restore() { # README: "cache-restored: clean, then let the cache repopulate target/"
  local flags="$1" n
  "$SBT" -batch -no-colors $flags "clean" > local/restore-clean.log 2>&1
  "$SBT" -batch -no-colors $flags "app/Compile/compile" > local/restore1.log 2>&1
  n=$(recompiled local/restore1.log)
  if [ -n "$n" ]; then # the cache has no entry for the current sources yet; one more round is a pure restore
    "$SBT" -batch -no-colors $flags "clean" > local/restore-clean2.log 2>&1
    "$SBT" -batch -no-colors $flags "app/Compile/compile" > local/restore2.log 2>&1
    n=$(recompiled local/restore2.log)
  fi
  say "   restore recompiled: ${n:-none}; state: $(state)"
}

timings() { # README: "Attributing the time to tasks"
  local flags="$1" tag="$2"
  "$SBT" shutdown > /dev/null 2>&1
  "$SBT" -batch -no-colors $flags -Dsbt.task.timings=true "app/Compile/compile" > local/t-$tag-warm.log 2>&1
  "$SBT" -batch -no-colors $flags -Dsbt.task.timings=true "app/Compile/compile" > local/t-$tag-noop.log 2>&1
  sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" app/src/main/scala/EditApp.scala
  "$SBT" -batch -no-colors $flags -Dsbt.task.timings=true "app/Compile/compile" > local/t-$tag-leaf.log 2>&1
  sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" m1/src/main/scala/Edit.scala
  "$SBT" -batch -no-colors $flags -Dsbt.task.timings=true "app/Compile/compile" > local/t-$tag-deep.log 2>&1
  say "   timing logs: local/t-$tag-{noop,leaf,deep}.log"
}

say "sbt $V — matrix started"
say "=== initial build (README: sbt \"app/Compile/compile\")"
echo "sbt.version=$V" > project/build.properties
"$SBT" shutdown > /dev/null 2>&1
"$SBT" -batch -no-colors "app/Compile/compile" > local/initial.log 2>&1
say "   state: $(state)"

for cfg in "restored-false||cache-restored, exportJars=false" \
  "real-false||real files, exportJars=false" \
  "real-true|-Dscale.exportJars=true|real files, exportJars=true" \
  "restored-true|-Dscale.exportJars=true|cache-restored, exportJars=true"; do
  tag="${cfg%%|*}"
  rest="${cfg#*|}"
  flags="${rest%%|*}"
  label="${rest#*|}"
  say ""
  say "=== $label"
  case $tag in
    restored-*) restore "$flags" ;;
    real-false) dereference_outputs | tee -a $RES ;;
    real-true) say "   (same tree as the previous cell; jars are added by the warm run)" ;;
  esac
  tools/editbench2.sh "$V" "$flags" "$label" | tee -a $RES
  timings "$flags" "$tag"
done

say ""
say "=== per-task tables"
for tag in restored-false real-false real-true restored-true; do
  for s in noop leaf deep; do
    python3 tools/keymd.py local/t-$tag-$s.log "$tag / $s" 10 >> $RES 2>/dev/null
  done
done
say "MATRIX_DONE — results in $RES"
