#!/usr/bin/env bash
# Wall times for the three scenarios (no-op, edit leaf, edit deep dep) in one configuration.
#   usage: tools/editbench2.sh <sbt-version> "<-D flags>" "<label>"
R=$(cd "$(dirname "$0")/.." && pwd)
cd "$R" || exit 1
. "$R/tools/lib.sh"

if [ -z "$1" ]; then
  echo "usage: tools/editbench2.sh <sbt-version> \"<-D flags>\" \"<label>\""
  echo "   e.g: tools/editbench2.sh 2.0.6 \"-Dscale.exportJars=true\" \"jars\""
  exit 2
fi
require_java
require python3
mkdir -p local

VERSION=$1
FLAGS=$2
LABEL=${3:-$1}

echo "sbt.version=$VERSION" > project/build.properties
"$SBT" shutdown > /dev/null 2>&1
"$SBT" -batch -no-colors $FLAGS "app/Compile/compile" > local/e2-warm.log 2>&1

echo "== $LABEL"
echo "   (symlinked class files: $(symlink_count), jars: $(jar_count), warm-run recompiled: $(recompiled local/e2-warm.log))"

echo -n "   no-op:                "
for i in 1 2 3; do
  printf "%s  " "$(timed local/e2-noop$i.log "$SBT" -batch -no-colors $FLAGS "app/Compile/compile")"
done
echo

echo -n "   edit app (leaf):      "
for i in 1 2 3; do
  sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" app/src/main/scala/EditApp.scala
  printf "%s  " "$(timed local/e2-leaf$i.log "$SBT" -batch -no-colors $FLAGS "app/Compile/compile")"
done
echo

echo -n "   edit m1 (deep dep):   "
for i in 1 2 3; do
  sed_i "s/def v: Int = [0-9]*/def v: Int = $((RANDOM))/" m1/src/main/scala/Edit.scala
  printf "%s  " "$(timed local/e2-deep$i.log "$SBT" -batch -no-colors $FLAGS "app/Compile/compile")"
done
echo
echo "   (modules recompiled on the last deep edit: $(recompiled local/e2-deep3.log))"
